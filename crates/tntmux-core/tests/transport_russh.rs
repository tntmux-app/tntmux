//! `RusshTransport` conformance against the sshd-in-Docker harness.
//! Runs the SAME trait parity suite `OpenSshTransport` passes,
//! unchanged (that parity is the bar), plus russh-specific coverage:
//! host-key verification failure modes (docs/security/host-keys-and-auth.md) and the auth chain's
//! typed failure surface. The core's overdue-reply watchdog is
//! proven here too: releasing a wedged tmux client takes this transport's
//! kill path.
//!
//! The harness sshd is key-only auth for user `tntmux`, so every connect
//! walks the full chain: `none` fails, agent fails (no harness key is in
//! any agent), the host's own key succeeds: the harness key, which the
//! test credentials hold sealed, as the app holds a key its keystore can't. Host keys are learned
//! into `<dir>/known_hosts` by the harness's own accept-new probes.
//!
//! Gated on `TNTMUX_DOCKER_HARNESS=1`; the image must exist
//! (`scripts/harness/build-image.sh`). Containers are per-test and torn
//! down on drop.
#![cfg(feature = "transport-russh")]

use std::future::Future;
use std::path::{Path, PathBuf};
use std::pin::Pin;
use std::sync::atomic::{AtomicBool, AtomicUsize, Ordering};
use std::sync::{Arc, Mutex};
use std::task::{Context, Poll, Waker};
use std::time::Duration;

use async_trait::async_trait;
use tokio::io::{AsyncRead, AsyncReadExt, AsyncWriteExt, ReadBuf};

use tntmux_core::client::{CloseReason, CoreClient, Delivery};
use tntmux_core::control::frame::WindowId;
use tntmux_core::hostkey::{HostKeyVerifier, KnownHostsVerifier};
use tntmux_core::keys::generate_ed25519;
use tntmux_core::transport::{
    AuthMethod, Connection, CredentialError, CredentialKey, Credentials, DEVICE_KEY_ID, ExecOutput,
    ExecStream, Host, KeyHolding, Password, RusshTransport, Transport, TransportError,
};
use tntmux_harness::{PW_USER, Sshd, TMUX_VERSIONS, USER};
use tntmux_testkit::{DEVICE_KEY_COMMENT, transport_suite};

fn transport_for(verifier: impl HostKeyVerifier + 'static) -> RusshTransport {
    RusshTransport::new(Arc::new(verifier))
}

/// A saved password, id "pw"; the device key, held as a keystore would
/// hold it or sealed; and the host's own key, id [`OWN_KEY_ID`], sealed.
#[derive(Default)]
struct SavedPassword {
    password: Option<&'static str>,
    device: Option<(ssh_key::PrivateKey, KeyHolding)>,
    own: Option<ssh_key::PrivateKey>,
}

/// The id the test credentials hold the host's own key by.
const OWN_KEY_ID: &str = "harness";

impl SavedPassword {
    fn with_device(mut self, key: ssh_key::PrivateKey, holding: KeyHolding) -> Arc<Self> {
        self.device = Some((key, holding));
        Arc::new(self)
    }

    fn device(&self, key_id: &str) -> &ssh_key::PrivateKey {
        assert_eq!(key_id, DEVICE_KEY_ID);
        &self.device.as_ref().expect("a device key").0
    }
}

impl Credentials for SavedPassword {
    fn password(&self, password_id: &str) -> Result<Option<Password>, CredentialError> {
        assert_eq!(password_id, "pw");
        Ok(self.password.map(|secret| Password::new(secret.into())))
    }

    fn key(&self, key_id: &str) -> Result<Option<CredentialKey>, CredentialError> {
        if key_id == OWN_KEY_ID {
            return Ok(self.own.as_ref().map(|key| CredentialKey {
                public_key: key.public_key().clone(),
                holding: KeyHolding::Sealed,
            }));
        }
        assert_eq!(key_id, DEVICE_KEY_ID);
        Ok(self.device.as_ref().map(|(key, holding)| CredentialKey {
            public_key: key.public_key().clone(),
            holding: *holding,
        }))
    }

    fn sign(&self, key_id: &str, algorithm: &str, data: &[u8]) -> Result<Vec<u8>, CredentialError> {
        use russh::keys::signature::Signer as _;
        assert_eq!(algorithm, "ssh-ed25519");
        let signature: ssh_key::Signature = self.device(key_id).try_sign(data).unwrap();
        Ok(signature.as_bytes().to_vec())
    }

    fn unseal(&self, key_id: &str) -> Result<ssh_key::PrivateKey, CredentialError> {
        if key_id == OWN_KEY_ID {
            return Ok(self.own.clone().expect("the host's own key"));
        }
        Ok(self.device(key_id).clone())
    }
}

fn saved_password(secret: &'static str) -> SavedPassword {
    SavedPassword {
        password: Some(secret),
        ..Default::default()
    }
}

/// A new device key, as the app makes one.
fn device_key() -> ssh_key::PrivateKey {
    generate_ed25519(DEVICE_KEY_COMMENT).expect("generate device key")
}

/// The harness as an SSH-key host: its own key is [`OWN_KEY_ID`].
fn host_for(sshd: &Sshd) -> Host {
    Host {
        name: "127.0.0.1".into(),
        port: Some(sshd.port()),
        user: Some(USER.into()),
        key_id: Some(OWN_KEY_ID.into()),
        allow_device_key: false,
        password_id: None,
        identity_agent: None,
    }
}

/// A transport whose credentials hold the key at `identity` as the host's
/// own, sealed.
fn keyed_transport(verifier: impl HostKeyVerifier + 'static, identity: &Path) -> RusshTransport {
    let own = ssh_key::PrivateKey::read_openssh_file(identity).expect("key parses");
    transport_for(verifier).with_credentials(Arc::new(SavedPassword {
        own: Some(own),
        ..Default::default()
    }))
}

/// Verifier over the container's learned known_hosts (accept-new probes
/// during `wait_ready` wrote it).
fn learned_verifier(sshd: &Sshd) -> KnownHostsVerifier {
    KnownHostsVerifier::new(vec![sshd.dir().join("known_hosts")])
}

async fn connect(sshd: &Sshd) -> Arc<dyn Connection> {
    keyed_transport(learned_verifier(sshd), &sshd.key_path())
        .connect(&host_for(sshd))
        .await
        .expect("connect")
}

/// A scratch directory, removed on drop (even on panic).
struct TmpDir(PathBuf);

impl std::ops::Deref for TmpDir {
    type Target = Path;

    fn deref(&self) -> &Path {
        &self.0
    }
}

impl Drop for TmpDir {
    fn drop(&mut self) {
        let _ = std::fs::remove_dir_all(&self.0);
    }
}

fn tmpdir(tag: &str) -> TmpDir {
    let dir = std::env::temp_dir().join(format!("tntmux-transport-{}-{tag}", std::process::id()));
    std::fs::create_dir_all(&dir).expect("create tmpdir");
    TmpDir(dir)
}

/// Generate a throwaway key pair; returns the private key path.
fn keygen(dir: &Path, name: &str, kind: &str) -> PathBuf {
    let path = dir.join(name);
    let status = std::process::Command::new("ssh-keygen")
        .args(["-q", "-t", kind, "-N", "", "-f"])
        .arg(&path)
        .status()
        .expect("run ssh-keygen");
    assert!(status.success(), "ssh-keygen -t {kind} failed");
    path
}

/// The public-key base64 blob of a generated key.
fn pubkey_blob(private_key: &Path) -> String {
    let line = std::fs::read_to_string(private_key.with_extension("pub")).expect("read pubkey");
    line.split_whitespace()
        .nth(1)
        .expect("pubkey has a blob")
        .to_string()
}

fn keygen_kind(algorithm: &str) -> &str {
    match algorithm {
        "ssh-ed25519" => "ed25519",
        a if a.starts_with("ecdsa-") => "ecdsa",
        "ssh-rsa" => "rsa",
        other => panic!("unexpected host key algorithm {other}"),
    }
}

/// Every learned line, with each key blob swapped for a fresh same-
/// algorithm key: a mismatch whichever algorithm KEX negotiates.
fn tampered_known_hosts(learned: &str, dir: &Path) -> PathBuf {
    let mut out = String::new();
    for (i, line) in learned.lines().filter(|l| !l.trim().is_empty()).enumerate() {
        let fields: Vec<&str> = line.split_whitespace().collect();
        let (hosts, algorithm) = (fields[0], fields[1]);
        let bogus = pubkey_blob(&keygen(dir, &format!("bogus{i}"), keygen_kind(algorithm)));
        out.push_str(&format!("{hosts} {algorithm} {bogus}\n"));
    }
    let path = dir.join("known_hosts");
    std::fs::write(&path, out).expect("write tampered known_hosts");
    path
}

/// Read until `needle` appears in stdout; returns what was read.
async fn read_until(stream: &mut ExecStream, needle: &str, what: &str) -> String {
    let deadline = tokio::time::Instant::now() + Duration::from_secs(30);
    let mut acc = Vec::new();
    let mut buf = [0u8; 8192];
    loop {
        assert!(
            tokio::time::Instant::now() < deadline,
            "timed out waiting for {what}: {:?}",
            String::from_utf8_lossy(&acc)
        );
        match tokio::time::timeout(Duration::from_millis(200), stream.stdout.read(&mut buf)).await {
            Ok(Ok(0)) => panic!(
                "stream closed while waiting for {what}: {:?}",
                String::from_utf8_lossy(&acc)
            ),
            Ok(Ok(n)) => {
                acc.extend_from_slice(&buf[..n]);
                let text = String::from_utf8_lossy(&acc);
                if text.contains(needle) {
                    return text.into_owned();
                }
            }
            Ok(Err(e)) => panic!("read error waiting for {what}: {e}"),
            Err(_) => {} // poll timeout; re-check deadline
        }
    }
}

/// The full behavior suite against one container (tmux 3.6), the
/// parity bar: identical assertions to `harness_openssh/transport_harness.rs`,
/// driven through russh.
#[tokio::test]
#[ignore = "harness: needs Docker and TNTMUX_DOCKER_HARNESS=1; run with --include-ignored"]
async fn conformance_suite_vs_harness() {
    tntmux_harness::require();
    let sshd = Sshd::start("3.6").expect("start container");
    let conn = connect(&sshd).await;

    transport_suite::exec_exit_codes(&conn).await;
    transport_suite::exec_stream_separation(&conn).await;
    transport_suite::exec_quoting_roundtrip(&conn).await;
    transport_suite::stream_roundtrip_and_half_close(&conn).await;
    transport_suite::concurrent_exec_channels(&conn).await;
}

/// tmux lifecycle over russh, mirroring the OpenSSH harness test
/// (dedicated socket, `kill-server` on it only).
#[tokio::test]
#[ignore = "harness: needs Docker and TNTMUX_DOCKER_HARNESS=1; run with --include-ignored"]
async fn tmux_lifecycle_over_transport() {
    tntmux_harness::require();
    let sshd = Sshd::start("3.6").expect("start container");
    let conn = connect(&sshd).await;
    let argv = transport_suite::argv;

    let out = conn
        .exec(&argv(&[
            "tmux",
            "-L",
            "tntmux-transport",
            "new-session",
            "-d",
            "-s",
            "probe",
        ]))
        .await
        .unwrap();
    assert!(
        out.success(),
        "new-session failed: {}",
        String::from_utf8_lossy(&out.stderr)
    );

    let ls = conn
        .exec(&argv(&["tmux", "-L", "tntmux-transport", "ls"]))
        .await
        .unwrap();
    assert!(String::from_utf8_lossy(&ls.stdout).contains("probe:"));

    let kill = conn
        .exec(&argv(&["tmux", "-L", "tntmux-transport", "kill-server"]))
        .await
        .unwrap();
    assert!(kill.success());
}

/// The control-mode-shaped test, across the full tmux version matrix:
/// `tmux -C attach` over `open_stream`, a command/reply round trip,
/// clean detach, exit 0. Control mode is the reason `open_stream`
/// exists, and version-specific control-mode behavior is exactly what
/// the matrix is for.
#[tokio::test]
#[ignore = "harness: needs Docker and TNTMUX_DOCKER_HARNESS=1; run with --include-ignored"]
async fn control_stream_smoke_across_matrix() {
    tntmux_harness::require();
    let argv = transport_suite::argv;
    for version in TMUX_VERSIONS {
        let sshd = Sshd::start(version).expect("start container");
        let conn = connect(&sshd).await;
        let socket = format!("tntmux-transport-{version}");

        let out = conn
            .exec(&argv(&[
                "tmux",
                "-L",
                &socket,
                "new-session",
                "-d",
                "-s",
                "ctl",
            ]))
            .await
            .unwrap();
        assert!(
            out.success(),
            "{version}: new-session failed: {}",
            String::from_utf8_lossy(&out.stderr)
        );

        let mut stream = conn
            .open_stream(&argv(&[
                "tmux",
                "-L",
                &socket,
                "-C",
                "attach-session",
                "-t",
                "ctl",
            ]))
            .await
            .expect("open control stream");

        // Control mode answers the attach itself with a reply block.
        let ack = read_until(&mut stream, "%end", "attach reply").await;
        assert!(ack.contains("%begin"), "{version}: bad attach ack: {ack:?}");

        stream
            .stdin()
            .write_all(b"list-sessions\n")
            .await
            .expect("write");
        stream.stdin().flush().await.expect("flush");
        let reply = read_until(&mut stream, "%end", "list-sessions reply").await;
        assert!(
            reply.contains("ctl:"),
            "{version}: list-sessions reply missing session: {reply:?}"
        );

        stream
            .stdin()
            .write_all(b"detach\n")
            .await
            .expect("write detach");
        stream.stdin().flush().await.expect("flush");
        let mut rest = Vec::new();
        tokio::time::timeout(
            Duration::from_secs(10),
            stream.stdout.read_to_end(&mut rest),
        )
        .await
        .expect("stream should end after detach")
        .expect("read to end");
        assert_eq!(
            stream.wait().await.expect("wait"),
            Some(0),
            "{version}: tmux -C client exited non-zero after detach"
        );

        let kill = conn
            .exec(&argv(&["tmux", "-L", &socket, "kill-server"]))
            .await
            .unwrap();
        assert!(kill.success(), "{version}: kill-server failed");
    }
}

/// Well past the 2 MiB channel window: proves the window refills and
/// large seed-sized captures don't deadlock.
#[tokio::test]
#[ignore = "harness: needs Docker and TNTMUX_DOCKER_HARNESS=1; run with --include-ignored"]
async fn exec_large_output() {
    tntmux_harness::require();
    let sshd = Sshd::start("3.6").expect("start container");
    let conn = connect(&sshd).await;

    let out = conn
        .exec(&transport_suite::argv(&[
            "head",
            "-c",
            "5242880",
            "/dev/zero",
        ]))
        .await
        .unwrap();
    assert!(
        out.success(),
        "head failed: {}",
        String::from_utf8_lossy(&out.stderr)
    );
    assert_eq!(
        out.stdout.len(),
        5_242_880,
        "short read across the channel window"
    );
}

/// A pin that disagrees with the presented key is terminal:
/// `HostKeyMismatch`, never a prompt, never a fallback
/// (`docs/security/host-keys-and-auth.md`, "Rules for every policy").
#[tokio::test]
#[ignore = "harness: needs Docker and TNTMUX_DOCKER_HARNESS=1; run with --include-ignored"]
async fn host_key_mismatch_is_terminal() {
    tntmux_harness::require();
    let sshd = Sshd::start("3.6").expect("start container");
    let dir = tmpdir("mismatch");
    let learned = std::fs::read_to_string(sshd.dir().join("known_hosts")).expect("learned keys");
    let tampered = tampered_known_hosts(&learned, &dir);

    let transport = transport_for(KnownHostsVerifier::new(vec![tampered]));
    let err = match transport.connect(&host_for(&sshd)).await {
        Ok(_) => panic!("connect succeeded with a mismatched host key"),
        Err(e) => e,
    };
    match err {
        TransportError::HostKeyMismatch { expected, got, .. } => {
            assert!(!expected.is_empty() && !got.is_empty());
        }
        other => panic!("expected HostKeyMismatch, got {other:?}"),
    }
}

/// No pin at all: typed `HostKeyUnknown` carrying everything the
/// first-contact prompt needs (desktop: a typed error;
/// `docs/security/host-keys-and-auth.md`, "First-contact prompt" and
/// "Rules for every policy").
#[tokio::test]
#[ignore = "harness: needs Docker and TNTMUX_DOCKER_HARNESS=1; run with --include-ignored"]
async fn host_key_unknown_carries_first_contact() {
    tntmux_harness::require();
    let sshd = Sshd::start("3.6").expect("start container");
    let dir = tmpdir("unknown");
    let empty = dir.join("known_hosts");
    std::fs::write(&empty, "").expect("write empty known_hosts");

    let transport = transport_for(KnownHostsVerifier::new(vec![empty]));
    let err = match transport.connect(&host_for(&sshd)).await {
        Ok(_) => panic!("connect succeeded with an unknown host key"),
        Err(e) => e,
    };
    match err {
        TransportError::HostKeyUnknown { first_contact } => {
            assert_eq!(first_contact.host, "127.0.0.1");
            assert_eq!(first_contact.port, sshd.port());
            assert!(!first_contact.algorithm.is_empty());
            assert!(first_contact.fingerprint_sha256.starts_with("SHA256:"));
        }
        other => panic!("expected HostKeyUnknown, got {other:?}"),
    }
}

/// `@revoked` + matching key: terminal `HostKeyRevoked`
/// (`docs/security/host-keys-and-auth.md`, "Rules for every policy" and
/// "Desktop: other hosts").
#[tokio::test]
#[ignore = "harness: needs Docker and TNTMUX_DOCKER_HARNESS=1; run with --include-ignored"]
async fn host_key_revoked_is_terminal() {
    tntmux_harness::require();
    let sshd = Sshd::start("3.6").expect("start container");
    let dir = tmpdir("revoked");
    let learned = std::fs::read_to_string(sshd.dir().join("known_hosts")).expect("learned keys");
    let revoked: String = learned
        .lines()
        .filter(|l| !l.trim().is_empty())
        .map(|l| format!("@revoked {l}\n"))
        .collect();
    let path = dir.join("known_hosts");
    std::fs::write(&path, revoked).expect("write revoked known_hosts");

    let transport = transport_for(KnownHostsVerifier::new(vec![path]));
    let err = match transport.connect(&host_for(&sshd)).await {
        Ok(_) => panic!("connect succeeded with a revoked host key"),
        Err(e) => e,
    };
    assert!(
        matches!(err, TransportError::HostKeyRevoked { .. }),
        "expected HostKeyRevoked, got {err:?}"
    );
}

/// An unreadable trust source fails closed
/// (`docs/security/host-keys-and-auth.md`, "Rules for every policy"): the
/// connection aborts with `HostKeySource`, it is never treated as `Unknown`.
#[tokio::test]
#[ignore = "harness: needs Docker and TNTMUX_DOCKER_HARNESS=1; run with --include-ignored"]
async fn host_key_source_error_fails_closed() {
    tntmux_harness::require();
    let sshd = Sshd::start("3.6").expect("start container");
    // A directory is an existing-but-unreadable known_hosts.
    let transport = transport_for(KnownHostsVerifier::new(vec![sshd.dir().to_path_buf()]));
    let err = match transport.connect(&host_for(&sshd)).await {
        Ok(_) => panic!("connect succeeded with an unreadable trust source"),
        Err(e) => e,
    };
    assert!(
        matches!(err, TransportError::HostKeySource(_)),
        "expected HostKeySource, got {err:?}"
    );
}

/// Chain exhaustion (unauthorized key) surfaces the typed `AuthFailed`
/// listing exactly the methods tried, in the chain's order
/// (`docs/security/host-keys-and-auth.md`, "Authentication chain").
#[tokio::test]
#[ignore = "harness: needs Docker and TNTMUX_DOCKER_HARNESS=1; run with --include-ignored"]
async fn auth_failure_lists_methods_tried() {
    tntmux_harness::require();
    let sshd = Sshd::start("3.6").expect("start container");
    let dir = tmpdir("auth");
    let wrong_key = keygen(&dir, "wrong", "ed25519");

    let transport = keyed_transport(learned_verifier(&sshd), &wrong_key);
    let err = match transport.connect(&host_for(&sshd)).await {
        Ok(_) => panic!("connect succeeded with an unauthorized key"),
        Err(e) => e,
    };
    match err {
        TransportError::AuthFailed { methods_tried, .. } => {
            assert!(
                matches!(methods_tried.first(), Some(AuthMethod::None)),
                "chain must start at none: {methods_tried:?}"
            );
            assert!(
                matches!(methods_tried.last(), Some(AuthMethod::Key)),
                "chain must end at the host's own key: {methods_tried:?}"
            );
        }
        other => panic!("expected AuthFailed, got {other:?}"),
    }
}

/// Password auth against the harness's `tntmuxpw` user: the password is
/// the chain's last resort (`docs/security/host-keys-and-auth.md`,
/// "Authentication chain").
#[tokio::test]
#[ignore = "harness: needs Docker and TNTMUX_DOCKER_HARNESS=1; run with --include-ignored"]
async fn password_auth_succeeds() {
    tntmux_harness::require();
    const CHILD: &str = "TNTMUX_EXACT_PASSWORD_CHILD";
    if std::env::var_os(CHILD).is_none() {
        let status = tokio::process::Command::new(std::env::current_exe().unwrap())
            .args([
                "password_auth_succeeds",
                "--exact",
                "--include-ignored",
                "--nocapture",
            ])
            .env_remove("SSH_AUTH_SOCK")
            .env(CHILD, "1")
            .kill_on_drop(true)
            .status()
            .await
            .unwrap();
        assert!(status.success());
        return;
    }

    let sshd = Sshd::start_password_auth("3.6", " café exact ").expect("start container");
    let host = Host {
        name: "127.0.0.1".into(),
        port: Some(sshd.port()),
        user: Some(PW_USER.into()),
        key_id: None,
        allow_device_key: false,
        password_id: Some("pw".into()),
        identity_agent: None,
    };
    assert!(matches!(
        transport_for(learned_verifier(&sshd))
            .with_credentials(Arc::new(saved_password("café exact")))
            .connect(&host)
            .await,
        Err(TransportError::AuthFailed { .. })
    ));
    // Restrict this fixture before the successful login: an unsolicited
    // device key would spend the sole failed-auth allowance.
    let reload = std::process::Command::new("docker")
        .args([
            "exec",
            sshd.container_id(),
            "sh",
            "-c",
            "printf '\\nMaxAuthTries 1\\n' >> /etc/ssh/sshd_config; kill -HUP 1",
        ])
        .output()
        .unwrap();
    assert!(reload.status.success());
    let deadline = std::time::Instant::now() + std::time::Duration::from_secs(10);
    loop {
        let logs = std::process::Command::new("docker")
            .args(["logs", sshd.container_id()])
            .output()
            .unwrap();
        let text = format!(
            "{}{}",
            String::from_utf8_lossy(&logs.stdout),
            String::from_utf8_lossy(&logs.stderr)
        );
        if text.matches("Server listening on").count() >= 2 {
            break;
        }
        assert!(
            std::time::Instant::now() < deadline,
            "sshd did not finish reloading: {text}"
        );
        tokio::time::sleep(std::time::Duration::from_millis(25)).await;
    }
    let conn = transport_for(learned_verifier(&sshd))
        .with_credentials(
            saved_password(" café exact ").with_device(device_key(), KeyHolding::Sealed),
        )
        .connect(&host)
        .await
        .expect("password connect");
    let out = conn
        .exec(&["whoami".to_string()])
        .await
        .expect("exec whoami");
    assert!(out.success());
    assert_eq!(String::from_utf8_lossy(&out.stdout).trim(), PW_USER);
}

/// A wrong password fails the chain with the typed `AuthFailed`; the
/// error names the methods but never carries the secret.
#[tokio::test]
#[ignore = "harness: needs Docker and TNTMUX_DOCKER_HARNESS=1; run with --include-ignored"]
async fn wrong_password_is_typed_auth_failed() {
    tntmux_harness::require();
    let sshd = Sshd::start_password_auth("3.6", " café exact ").expect("start container");
    let host = Host {
        name: "127.0.0.1".into(),
        port: Some(sshd.port()),
        user: Some(PW_USER.into()),
        key_id: None,
        allow_device_key: false,
        password_id: Some("pw".into()),
        identity_agent: None,
    };
    let err = match transport_for(learned_verifier(&sshd))
        .with_credentials(
            saved_password("not-the-password").with_device(device_key(), KeyHolding::Held),
        )
        .connect(&host)
        .await
    {
        Ok(_) => panic!("connect succeeded with a wrong password"),
        Err(e) => e,
    };
    match &err {
        TransportError::AuthFailed { methods_tried, .. } => {
            assert!(
                !methods_tried
                    .iter()
                    .any(|m| matches!(m, AuthMethod::DeviceKey))
            );
            assert!(
                matches!(methods_tried.first(), Some(AuthMethod::None)),
                "chain must start at none: {methods_tried:?}"
            );
            assert!(
                matches!(methods_tried.last(), Some(AuthMethod::Password)),
                "chain must end at the password: {methods_tried:?}"
            );
        }
        other => panic!("expected AuthFailed, got {other:?}"),
    }
    assert!(!err.to_string().contains("not-the-password"), "{err}");
}

/// The app device key authenticates a password host once its public
/// half is installed: with no key of the host's own, the device key
/// is the only way in, and the (wrong) password is never reached.
#[tokio::test]
#[ignore = "harness: needs Docker and TNTMUX_DOCKER_HARNESS=1; run with --include-ignored"]
async fn device_key_authenticates_before_password() {
    tntmux_harness::require();
    let sshd = Sshd::start("3.6").expect("start container");
    let key = device_key();
    let public_line = key.public_key().to_openssh().unwrap();

    // Install the device key on the host the way the app's paste
    // command would: append the public line to authorized_keys.
    let install = std::process::Command::new("docker")
        .args(["exec", sshd.container_id()])
        .args(["sh", "-c"])
        .arg(format!(
            "echo '{public_line}' >> /home/tntmux/.ssh/authorized_keys"
        ))
        .output()
        .expect("docker exec");
    assert!(
        install.status.success(),
        "install failed: {}",
        String::from_utf8_lossy(&install.stderr)
    );

    let host = Host {
        name: "127.0.0.1".into(),
        port: Some(sshd.port()),
        user: Some(USER.into()),
        key_id: None,
        allow_device_key: true,
        password_id: Some("pw".into()),
        identity_agent: None,
    };
    let mut no_password = host.clone();
    no_password.password_id = None;
    // Held in a keystore that signs, or sealed and decrypted to sign.
    for holding in [KeyHolding::Held, KeyHolding::Sealed] {
        transport_for(learned_verifier(&sshd))
            .with_credentials(SavedPassword::default().with_device(key.clone(), holding))
            .connect(&no_password)
            .await
            .expect("installed key without password");
        transport_for(learned_verifier(&sshd))
            .with_credentials(saved_password("never-valid").with_device(key.clone(), holding))
            .connect(&host)
            .await
            .expect("device-key connect");
    }
}

/// RUSTSEC-2023-0071 mitigation: a valid, authorized RSA key must fail
/// through both local private-key paths (sealed as the host's own key, or
/// as the device key) but succeed through an external ssh-agent. No process-global environment mutation is needed.
#[tokio::test]
#[ignore = "harness: needs Docker and TNTMUX_DOCKER_HARNESS=1; run with --include-ignored"]
async fn sealed_rsa_keys_are_rejected_but_agent_auth_succeeds() {
    tntmux_harness::require();
    const CHILD_PORT: &str = "TNTMUX_RSA_AGENT_TEST_PORT";
    const CHILD_KNOWN_HOSTS: &str = "TNTMUX_RSA_AGENT_TEST_KNOWN_HOSTS";

    // Re-exec under a dedicated agent rather than mutating process-global
    // SSH_AUTH_SOCK while the other conformance tests run concurrently.
    if let Ok(port) = std::env::var(CHILD_PORT) {
        let verifier = KnownHostsVerifier::new(vec![PathBuf::from(
            std::env::var_os(CHILD_KNOWN_HOSTS).expect("child known_hosts"),
        )]);
        let host = Host {
            name: "127.0.0.1".into(),
            port: Some(port.parse().expect("child port")),
            user: Some(USER.into()),
            ..Default::default() // Agent only: no key of the app's.
        };
        let conn = transport_for(verifier)
            .connect(&host)
            .await
            .expect("external RSA agent authentication must remain supported");
        assert!(
            conn.exec(&transport_suite::argv(&["true"]))
                .await
                .unwrap()
                .success()
        );
        return;
    }

    let sshd = Sshd::start("3.6").expect("start container");
    let identity = keygen(sshd.dir(), "id_rsa", "rsa");
    let public_line = std::fs::read_to_string(identity.with_extension("pub")).unwrap();
    let install = std::process::Command::new("docker")
        .args(["exec", sshd.container_id(), "sh", "-c"])
        .arg("printf '%s\\n' \"$1\" > /home/tntmux/.ssh/authorized_keys")
        .args(["install-rsa-key", public_line.trim()])
        .output()
        .expect("install RSA fixture");
    assert!(install.status.success(), "{install:?}");

    // A successful OpenSSH login proves the RSA fixture is valid and is
    // authorized. The original Ed25519 key is no longer authorized.
    let probe = std::process::Command::new("ssh")
        .args(sshd.ssh_option_args())
        .arg("-i")
        .arg(&identity)
        .args(["--", "127.0.0.1", "true"])
        .env_remove("SSH_AUTH_SOCK")
        .output()
        .expect("RSA fixture OpenSSH probe");
    assert!(probe.status.success(), "{probe:?}");

    // A sealed RSA key is offered and refused before anything signs with it:
    // the host's own, or the device key. Each is the last method tried.
    fn last_tried(result: Result<Arc<dyn Connection>, TransportError>) -> Option<AuthMethod> {
        match result {
            Err(TransportError::AuthFailed { methods_tried, .. }) => methods_tried.last().cloned(),
            Err(other) => panic!("expected AuthFailed, got {other:?}"),
            Ok(_) => panic!("a sealed RSA key signed in"),
        }
    }
    let mut host = host_for(&sshd);
    let result = keyed_transport(learned_verifier(&sshd), &identity)
        .connect(&host)
        .await;
    assert_eq!(last_tried(result), Some(AuthMethod::Key));
    host.key_id = None;
    host.allow_device_key = true;
    let rsa = ssh_key::PrivateKey::read_openssh_file(&identity).expect("RSA fixture parses");
    let result = transport_for(learned_verifier(&sshd))
        .with_credentials(SavedPassword::default().with_device(rsa, KeyHolding::Sealed))
        .connect(&host)
        .await;
    assert_eq!(last_tried(result), Some(AuthMethod::DeviceKey));

    // Command-mode ssh-agent owns and cleans up the throwaway agent when
    // its child exits. Only this fresh RSA identity is loaded into it.
    let status = tokio::process::Command::new("ssh-agent")
        .args(["sh", "-c"])
        .arg("ssh-add \"$1\" >/dev/null && exec \"$2\" sealed_rsa_keys_are_rejected_but_agent_auth_succeeds --exact --include-ignored --nocapture")
        .arg("tntmux-rsa-agent")
        .arg(&identity)
        .arg(std::env::current_exe().unwrap())
        .env(CHILD_PORT, sshd.port().to_string())
        .env(CHILD_KNOWN_HOSTS, sshd.dir().join("known_hosts"))
        .kill_on_drop(true)
        .status()
        .await
        .expect("RSA agent child");
    assert!(status.success(), "RSA agent child failed");
}

/// Dropping a stream is the kill path (ARCHITECTURE.md, "Remote commands")
/// even for a SILENT remote command: the pump's cancel guard closes
/// the channel without needing output to fail a write. (Regression test
/// for a review finding: a `sleep` survived a dropped stream because the
/// pump only noticed dead readers on a failed write.)
#[tokio::test]
#[ignore = "harness: needs Docker and TNTMUX_DOCKER_HARNESS=1; run with --include-ignored"]
async fn dropped_stream_kills_silent_remote_command() {
    tntmux_harness::require();
    let sshd = Sshd::start("3.6").expect("start container");
    let conn = connect(&sshd).await;
    let argv = transport_suite::argv;

    let mut stream = conn
        .open_stream(&argv(&[
            "sh",
            "-c",
            "echo $$ > /tmp/tntmux-transport.pid; echo ready; exec sleep 30",
        ]))
        .await
        .expect("open stream");
    read_until(&mut stream, "ready", "ready marker").await;
    drop(stream);

    // The channel close must land even though `sleep` never writes;
    // poll the pid until sshd tears the command down.
    let pid = conn
        .exec(&argv(&["cat", "/tmp/tntmux-transport.pid"]))
        .await
        .expect("read pid");
    let pid = String::from_utf8(pid.stdout)
        .expect("pid utf8")
        .trim()
        .to_string();
    let deadline = tokio::time::Instant::now() + Duration::from_secs(5);
    loop {
        let probe = conn
            .exec(&argv(&["kill", "-0", &pid]))
            .await
            .expect("probe");
        if !probe.success() {
            break;
        }
        assert!(
            tokio::time::Instant::now() < deadline,
            "silent remote command (pid {pid}) survived stream drop"
        );
        tokio::time::sleep(Duration::from_millis(100)).await;
    }
    let _ = conn
        .exec(&argv(&["rm", "-f", "/tmp/tntmux-transport.pid"]))
        .await;
}

// ---------------------------------------------------------------------------
// Connection lifecycle: keepalive detection bounds, typed
// `ConnectionDead`, reconnect. Version-independent: every test uses one
// 3.6 container. The churn soaks live in their OWN test binary
// (tests/transport_russh_soak.rs): process-global fd/RSS sampling is
// only meaningful isolated from other tests' sockets and subprocesses.
//
// ---------------------------------------------------------------------------

/// Assertion window for the keepalive-bound detection case: the 45 s
/// bound (`(KEEPALIVE_MAX + 1) * KEEPALIVE_INTERVAL`, pinned by a unit
/// test) plus 5 s of CI-timing headroom. Detection futures are wrapped
/// in `tokio::time::timeout` at this value so a broken keepalive
/// mechanism FAILS the test instead of hanging CI.
const DETECTION_ASSERT: Duration = Duration::from_secs(50);

/// Assertion window for the fast-death cases (kernel RST: a network cut,
/// `docker stop`, or `docker kill`), far under the 45 s keepalive bound.
const FAST_ASSERT: Duration = Duration::from_secs(15);

/// Whole-test watchdog: any regression that parks a network await must
/// FAIL the test, never hang CI. Wrap the entire
/// body of every lifecycle test; the inner `timeout` calls stay as the
/// precise per-operation assertions. CI step `timeout-minutes` is the
/// final backstop.
async fn watchdog<T>(bound: Duration, what: &str, body: impl Future<Output = T>) -> T {
    tokio::time::timeout(bound, body)
        .await
        .unwrap_or_else(|_| panic!("{what}: watchdog expired after {bound:?}"))
}

async fn exec_true(conn: &Arc<dyn Connection>) {
    let out = conn
        .exec(&transport_suite::argv(&["true"]))
        .await
        .expect("exec true");
    assert!(
        out.success(),
        "true failed: {}",
        String::from_utf8_lossy(&out.stderr)
    );
}

/// False-positive guard: a healthy but silent connection must NOT be
/// ended by the client's own keepalives. 50 s > the 45 s detection bound,
/// so if the server failed to answer keepalives this exec would fail with
/// `ConnectionDead`.
#[tokio::test]
#[ignore = "harness: needs Docker and TNTMUX_DOCKER_HARNESS=1; run with --include-ignored"]
async fn healthy_idle_connection_is_not_killed() {
    // 60 s harness readiness + 50 s idle + slack.
    watchdog(
        Duration::from_secs(150),
        "healthy-idle",
        healthy_idle_body(),
    )
    .await
}

async fn healthy_idle_body() {
    tntmux_harness::require();
    let sshd = Sshd::start("3.6").expect("start container");
    let conn = connect(&sshd).await;
    tokio::time::sleep(Duration::from_secs(50)).await;
    exec_true(&conn).await;
}

/// Unfreeze-on-drop guard: a panicking assert must not strand a paused
/// container (Sshd::drop's `docker rm -f` would handle it, but unfrozen
/// is kinder to debugging).
struct Unpause<'s>(&'s Sshd);
impl Drop for Unpause<'_> {
    fn drop(&mut self) {
        let _ = self.0.unpause();
    }
}

/// The keepalive case proper: `docker pause` freezes sshd, but the kernel
/// still ACKs, so TCP looks alive and only the missing keepalive
/// replies give the death away. One pause window asserts the full typed
/// surface: an exec started *inside* the black-hole fails typed within
/// the bound (timeout-wrapped: a broken keepalive mechanism must FAIL
/// the test, not hang CI); an exec that produced partial output *before*
/// the cut fails typed instead of returning a bogus partial `Ok` (the
/// exec accumulator's incomplete-output branch); after detection, both
/// `exec` and `open_stream` fail fast; the in-flight silent stream
/// ends; reconnect after unpause works.
#[tokio::test]
#[ignore = "harness: needs Docker and TNTMUX_DOCKER_HARNESS=1; run with --include-ignored"]
async fn blackholed_peer_detected_within_bound_and_reconnects() {
    // 60 s harness readiness + 50 s detection + drains + reconnect.
    watchdog(Duration::from_secs(300), "black-hole", blackholed_body()).await
}

async fn blackholed_body() {
    tntmux_harness::require();
    let sshd = Sshd::start("3.6").expect("start container");
    let conn = connect(&sshd).await;
    let argv = transport_suite::argv;
    let mut stream = conn
        .open_stream(&argv(&["sleep", "300"]))
        .await
        .expect("open stream");

    // An exec that emits partial output and then blocks. The flag file
    // proves the command was ESTABLISHED (exec accepted, shell ran)
    // before the cut; without it, a race could leave the exec stalled
    // at channel-open and the in-flight classification would go
    // unexercised. `&&` chaining: no flag on early failure, so a broken
    // command fails the probe loudly. Client-side Data-consumption
    // proof lives in the ExecAccumulator unit tests (window sizing
    // cannot prove consumption end-to-end).
    let partial = {
        let conn = Arc::clone(&conn);
        tntmux_testkit::spawn(async move {
            conn.exec(&argv(&[
                "sh",
                "-c",
                "echo part && echo started > /tmp/tntmux-transport.flag && exec sleep 300",
            ]))
            .await
        })
    };
    // The probe loop as a whole is bounded: a regression that
    // black-holes fresh execs must fail the test, not hang CI.
    tokio::time::timeout(Duration::from_secs(5), async {
        loop {
            let probe = conn
                .exec(&argv(&["test", "-f", "/tmp/tntmux-transport.flag"]))
                .await
                .expect("flag probe");
            if probe.success() {
                break;
            }
            tokio::time::sleep(Duration::from_millis(100)).await;
        }
    })
    .await
    .expect("partial-output exec did not start within 5 s");

    sshd.pause().expect("pause container");
    let _unpause = Unpause(&sshd);

    let err = tokio::time::timeout(DETECTION_ASSERT, conn.exec(&argv(&["true"])))
        .await
        .expect("exec inside a black-hole hung past the detection bound")
        .expect_err("exec inside a black-hole must fail");
    assert!(
        matches!(err, TransportError::ConnectionDead),
        "expected ConnectionDead, got {err:?}"
    );

    // The in-flight partial-output exec dies with the session: typed
    // error, never partial output dressed up as a signal death.
    let err = tokio::time::timeout(Duration::from_secs(10), partial)
        .await
        .expect("in-flight exec hung past detection")
        .expect_err("in-flight exec must fail");
    assert!(
        matches!(err, TransportError::ConnectionDead),
        "expected ConnectionDead for partial-output exec, got {err:?}"
    );

    // Once dead, both entry points fail fast, without waiting out the
    // bound again. The PAIR is timeout-wrapped: an unwrapped await would
    // hang CI before any elapsed assertion could fire.
    tokio::time::timeout(Duration::from_secs(2), async {
        let err = conn
            .exec(&argv(&["true"]))
            .await
            .expect_err("dead connection must keep failing");
        assert!(matches!(err, TransportError::ConnectionDead));
        // ExecStream is not Debug, so no expect_err here.
        let err = match conn.open_stream(&argv(&["true"])).await {
            Ok(_) => panic!("dead connection must reject streams"),
            Err(e) => e,
        };
        assert!(matches!(err, TransportError::ConnectionDead));
    })
    .await
    .expect("post-detection calls hung past 2 s");

    // The in-flight silent stream ends: readers close, and `wait()`
    // reports no status (the typed surface is on `Connection` methods;
    // the control layer treats stream end as its reconnect trigger).
    let mut rest = Vec::new();
    tokio::time::timeout(
        Duration::from_secs(10),
        stream.stdout.read_to_end(&mut rest),
    )
    .await
    .expect("in-flight stream must end when the session dies")
    .expect("read to end");
    assert_eq!(stream.wait().await.expect("wait"), None);

    // Reconnect = a NEW Connection (caller's choice, no auto-resurrect).
    drop(_unpause); // unpause before reconnecting
    let conn2 = connect(&sshd).await;
    exec_true(&conn2).await;
}

/// The network cut: `docker network disconnect` mid-
/// stream, typed error, then `docker network connect` + successful exec.
/// The cut kills docker-proxy with the port binding, so detection is
/// RST-fast here (the keepalive-bound silence case is the pause test).
/// Docker re-publishes the port on reconnect; the harness refreshes it
/// and `wait_ready` re-learns the new port's host-key pin.
#[tokio::test]
#[ignore = "harness: needs Docker and TNTMUX_DOCKER_HARNESS=1; run with --include-ignored"]
async fn network_cut_detected_and_reconnect_works() {
    // 60 s readiness + 15 s detection + 60 s re-readiness + slack.
    watchdog(Duration::from_secs(240), "network-cut", network_cut_body()).await
}

async fn network_cut_body() {
    tntmux_harness::require();
    let mut sshd = Sshd::start("3.6").expect("start container");
    let conn = connect(&sshd).await;
    let argv = transport_suite::argv;
    let _stream = conn
        .open_stream(&argv(&["sleep", "300"]))
        .await
        .expect("open stream");

    sshd.network_disconnect().expect("network disconnect");
    assert_detected_within(&conn, FAST_ASSERT, "network cut").await;

    sshd.network_connect().expect("network connect");
    sshd.wait_ready().expect("sshd ready after reconnect");
    let conn2 = connect(&sshd).await;
    exec_true(&conn2).await;
}

/// Poll `exec` until the dead connection surfaces typed
/// `ConnectionDead`. Every call is timeout-wrapped and the total
/// detection time is asserted: a regression must fail the test, never
/// hang CI and never pass while exceeding the bound.
async fn assert_detected_within(conn: &Arc<dyn Connection>, bound: Duration, what: &str) {
    let start = tokio::time::Instant::now();
    loop {
        match tokio::time::timeout(bound, conn.exec(&transport_suite::argv(&["true"]))).await {
            Ok(Err(TransportError::ConnectionDead)) => break,
            Ok(Err(other)) => panic!("{what}: expected ConnectionDead, got {other:?}"),
            Ok(Ok(_)) => assert!(
                start.elapsed() < bound,
                "{what}: not detected within {bound:?}"
            ),
            Err(_) => panic!("{what}: exec hung past {bound:?}"),
        }
        tokio::time::sleep(Duration::from_millis(200)).await;
    }
    assert!(
        start.elapsed() < bound,
        "{what}: detection took {:?} (bound {bound:?})",
        start.elapsed()
    );
}

/// Graceful server stop (`docker stop`, which sends SIGTERM): sshd shuts
/// down and the network stack tears the connections down: the orderly
/// server-disconnect case. Typed error, far under the keepalive bound.
#[tokio::test]
#[ignore = "harness: needs Docker and TNTMUX_DOCKER_HARNESS=1; run with --include-ignored"]
async fn stopped_container_fails_fast_typed() {
    // 60 s readiness + 10 s stop grace + 15 s detection + slack.
    watchdog(Duration::from_secs(180), "docker-stop", stopped_body()).await
}

async fn stopped_body() {
    tntmux_harness::require();
    let sshd = Sshd::start("3.6").expect("start container");
    let conn = connect(&sshd).await;
    exec_true(&conn).await;

    sshd.stop().expect("stop container");
    assert_detected_within(&conn, FAST_ASSERT, "docker stop").await;
}

/// Abrupt death (`docker kill`, which sends SIGKILL): additional coverage
/// for the fast RST path, where the client never sleeps the full 45 s
/// once the kernel has told it.
#[tokio::test]
#[ignore = "harness: needs Docker and TNTMUX_DOCKER_HARNESS=1; run with --include-ignored"]
async fn killed_container_fails_fast_typed() {
    // 60 s readiness + 15 s detection + slack.
    watchdog(Duration::from_secs(180), "docker-kill", killed_body()).await
}

async fn killed_body() {
    tntmux_harness::require();
    let sshd = Sshd::start("3.6").expect("start container");
    let conn = connect(&sshd).await;
    exec_true(&conn).await;

    sshd.kill().expect("kill container");
    assert_detected_within(&conn, FAST_ASSERT, "docker kill").await;
}

/// A stream consumer that never
/// reads must not take down the whole session's liveness. `yes` fills
/// the unread 64 KiB duplex in milliseconds; russh's per-channel queue
/// then fills and its shared session loop would block on `chan.send`
/// (keepalive timer included) if the pump didn't bound its writes.
/// Asserts the stall escape hatch end to end: the wedged stream is
/// killed after `STREAM_STALL_TIMEOUT`, the connection stays live, and
/// peer-death detection still works afterwards.
#[tokio::test]
#[ignore = "harness: needs Docker and TNTMUX_DOCKER_HARNESS=1; run with --include-ignored"]
async fn stalled_stream_consumer_cannot_block_liveness() {
    // 60 s readiness + 30 s stall escape + 50 s detection + slack.
    watchdog(
        Duration::from_secs(240),
        "stalled-consumer",
        stalled_consumer_body(),
    )
    .await
}

async fn stalled_consumer_body() {
    tntmux_harness::require();
    let sshd = Sshd::start("3.6").expect("start container");
    let conn = connect(&sshd).await;
    let argv = transport_suite::argv;

    // Flood a stream nobody reads: the 64 KiB duplex fills instantly
    // and the stall timer starts. Without the bounded write, russh's
    // session loop would wedge here (keepalives frozen). Crucially, the
    // test must NOT read stdout: reading would drain the duplex and
    // prevent the very stall under test.
    let stream = conn
        .open_stream(&argv(&["yes"]))
        .await
        .expect("open stream");

    // Saturate russh's outbound session queue (capacity 10) with
    // concurrent channel opens BEFORE the stall timeout fires. This is
    // the round-5 deadlock shape: once the session loop is wedged on the
    // flooded channel's full queue, these opens pile up in the global
    // queue, and a kill path that awaited signal/close while still
    // holding the read half would never return. The 500 ms delay makes
    // the wedge certain (64 KiB duplex + 100-message channel queue are
    // flooded in well under that at loopback speed).
    tokio::time::sleep(Duration::from_millis(500)).await;
    let mut pending = Vec::new();
    for _ in 0..12 {
        let conn = Arc::clone(&conn);
        pending.push(tntmux_testkit::spawn(async move {
            conn.exec(&argv(&["true"])).await
        }));
    }

    // The stall escape hatch, observed client-side: `wait()` does not
    // read stdout, so the pump stays stalled on its write and the
    // `STREAM_STALL_TIMEOUT` (10 s) kill path fires, and the exit oneshot
    // then resolves (no status). The kill path drains concurrently with its
    // signals, so it cannot deadlock against the saturated global queue.
    let status = tokio::time::timeout(Duration::from_secs(30), stream.wait())
        .await
        .expect("wedged stream was not killed within 30 s")
        .expect("wait");
    assert_eq!(status, None);

    // The saturated queue drained once the loop unblocked: every
    // queued exec RESOLVES, and none hangs. Success is not required:
    // with the `yes` channel still closing, 12 simultaneous opens
    // trip sshd's MaxSessions (10), and a refusal is a typed
    // `ChannelOpenFailure`, which is itself proof the queue drained.
    for task in pending {
        let result = tokio::time::timeout(Duration::from_secs(30), task)
            .await
            .expect("queued exec hung — the session queue never drained");
        match result {
            Ok(out) => assert!(out.success()),
            Err(TransportError::Backend(source))
                if matches!(
                    source.downcast_ref::<russh::Error>(),
                    Some(russh::Error::ChannelOpenFailure(_))
                ) => {}
            Err(other) => panic!("queued exec failed unexpectedly: {other:?}"),
        }
    }

    // After the burst settles the session is fully healthy.
    exec_true(&conn).await;

    // And peer-death detection is intact after the stall: pause the
    // peer, then a fresh exec must fail typed within the bound.
    sshd.pause().expect("pause container");
    let _unpause = Unpause(&sshd);
    let err = tokio::time::timeout(DETECTION_ASSERT, conn.exec(&argv(&["true"])))
        .await
        .expect("exec after stall+pause hung past the detection bound")
        .expect_err("exec on dead peer must fail");
    assert!(
        matches!(err, TransportError::ConnectionDead),
        "expected ConnectionDead, got {err:?}"
    );
}

// ---------------------------------------------------------------------------
// The wedged stream over the app's transport: a control stream wedged by tmux
// 3.2a–3.6's stranded output. The core's overdue-reply watchdog ends the
// session, keeps the healthy connection pooled, and the stream's kill path
// releases the wedged tmux client.
//
// ---------------------------------------------------------------------------

/// Holds a stream's reads back, as an app that stops draining it: tmux then queues output
/// for that client.
#[derive(Default)]
struct Hold {
    held: AtomicBool,
    reader: Mutex<Option<Waker>>,
    streams: AtomicUsize,
}

impl Hold {
    fn set(&self, held: bool) {
        self.held.store(held, Ordering::SeqCst);
        if let Some(reader) = self.reader.lock().unwrap().take() {
            reader.wake();
        }
    }
}

struct HeldRead {
    inner: Box<dyn AsyncRead + Unpin + Send>,
    hold: Arc<Hold>,
}

impl AsyncRead for HeldRead {
    fn poll_read(
        mut self: Pin<&mut Self>,
        cx: &mut Context<'_>,
        buf: &mut ReadBuf<'_>,
    ) -> Poll<std::io::Result<()>> {
        if self.hold.held.load(Ordering::SeqCst) {
            *self.hold.reader.lock().unwrap() = Some(cx.waker().clone());
            if self.hold.held.load(Ordering::SeqCst) {
                return Poll::Pending;
            }
        }
        Pin::new(&mut self.inner).poll_read(cx, buf)
    }
}

struct HoldingTransport {
    inner: RusshTransport,
    hold: Arc<Hold>,
}

struct HoldingConnection {
    inner: Arc<dyn Connection>,
    hold: Arc<Hold>,
}

impl HoldingConnection {
    fn held(&self, mut stream: ExecStream) -> ExecStream {
        let inner = std::mem::replace(&mut stream.stdout, Box::new(tokio::io::empty()));
        stream.stdout = Box::new(HeldRead {
            inner,
            hold: Arc::clone(&self.hold),
        });
        self.hold.streams.fetch_add(1, Ordering::SeqCst);
        stream
    }
}

#[async_trait]
impl Transport for HoldingTransport {
    async fn connect(&self, host: &Host) -> Result<Arc<dyn Connection>, TransportError> {
        Ok(Arc::new(HoldingConnection {
            inner: self.inner.connect(host).await?,
            hold: Arc::clone(&self.hold),
        }))
    }
}

#[async_trait]
impl Connection for HoldingConnection {
    fn activity(&self) -> Option<&dyn tntmux_core::transport::ConnectionActivity> {
        self.inner.activity()
    }

    async fn exec(&self, argv: &[String]) -> Result<ExecOutput, TransportError> {
        self.inner.exec(argv).await
    }
    async fn open_stream(&self, argv: &[String]) -> Result<ExecStream, TransportError> {
        Ok(self.held(self.inner.open_stream(argv).await?))
    }
    async fn open_managed_stream(&self, argv: &[String]) -> Result<ExecStream, TransportError> {
        Ok(self.held(self.inner.open_managed_stream(argv).await?))
    }
}

async fn run(core: &CoreClient, host: &Host, args: &[&str]) -> String {
    let out = core
        .exec(host, &transport_suite::argv(args))
        .await
        .expect("exec");
    assert!(
        out.success(),
        "{args:?}: {}",
        String::from_utf8_lossy(&out.stderr)
    );
    String::from_utf8(out.stdout)
        .expect("utf8")
        .trim()
        .to_string()
}

/// tmux 3.2a–3.6 strand output queued for a control client when its `no-output` flag
/// changes, and every later line waits behind it for good. The core ends such a
/// session once a reply is long overdue, as a lost transport for the app to reattach. It
/// keeps the healthy connection pooled, so the stream's kill path reaches the wedged client
/// and tmux releases it. Here another client sets the flag while the stream is held back
/// mid-flood (a second tile keeps tmux reading the pane, so output queues for the held
/// one), standing in for a hide that races a pane the model doesn't know yet.
#[tokio::test]
#[ignore = "harness: needs Docker and TNTMUX_DOCKER_HARNESS=1; run with --include-ignored"]
async fn a_control_stream_wedged_by_stranded_output_ends_retryable_and_tmux_releases_its_client() {
    // 60 s readiness + 21 s watchdog + 6 s teardown + slack.
    watchdog(
        Duration::from_secs(240),
        "wedged-stream",
        wedged_stream_body(),
    )
    .await
}

async fn wedged_stream_body() {
    tntmux_harness::require();
    let sshd = Sshd::start("3.2a").expect("start container");
    let host = host_for(&sshd);
    let hold = Arc::new(Hold::default());
    let core = CoreClient::new(Arc::new(HoldingTransport {
        inner: keyed_transport(learned_verifier(&sshd), &sshd.key_path()),
        hold: Arc::clone(&hold),
    }));
    // Commands, and the second tile, on a connection of their own: a held stream stalls
    // the one it is on.
    let other = CoreClient::new(Arc::new(keyed_transport(
        learned_verifier(&sshd),
        &sshd.key_path(),
    )));
    run(
        &other,
        &host,
        &[
            "tmux",
            "new-session",
            "-d",
            "-s",
            "wedge",
            "-x",
            "80",
            "-y",
            "24",
            "sh",
            "-c",
            "while :; do if [ -e /tmp/tntmux-flood ]; then printf '%01000d\\n' 0; else sleep 0.05; fi; done",
        ],
    )
    .await;
    let (tile, mut events) = core
        .open_session(host.clone(), "$0", None, None)
        .await
        .expect("open the tile");
    tile.set_output_window(Some(WindowId(0)))
        .await
        .expect("show its window");
    let wedged = run(
        &other,
        &host,
        &["tmux", "list-clients", "-F", "#{client_name}"],
    )
    .await;
    let (second, _second_events) = other
        .open_session(host.clone(), "$0", None, None)
        .await
        .expect("open the second tile");
    second
        .set_output_window(Some(WindowId(0)))
        .await
        .expect("show the second tile's window");
    hold.set(true);
    run(&other, &host, &["touch", "/tmp/tntmux-flood"]).await;
    tokio::time::sleep(Duration::from_millis(1500)).await;
    run(
        &other,
        &host,
        &["tmux", "refresh-client", "-t", &wedged, "-f", "no-output"],
    )
    .await;
    run(&other, &host, &["rm", "/tmp/tntmux-flood"]).await;
    hold.set(false);
    let started = tokio::time::Instant::now();
    // Its reply is stranded with everything else.
    tile.enable_flow_control(1).await.expect("flow control");
    let reason = tokio::time::timeout(Duration::from_secs(40), async {
        loop {
            if let Delivery::Closed(reason) = events.recv().await {
                break reason;
            }
        }
    })
    .await
    .expect("the wedged session ends");
    let elapsed = started.elapsed();
    assert_eq!(reason, CloseReason::TransportLost);
    assert!(
        elapsed >= Duration::from_secs(20) && elapsed < Duration::from_secs(30),
        "{elapsed:?}"
    );
    tokio::time::timeout(Duration::from_secs(15), async {
        while run(
            &other,
            &host,
            &["tmux", "list-clients", "-F", "#{client_name}"],
        )
        .await
        .lines()
        .any(|client| client == wedged)
        {
            tokio::time::sleep(Duration::from_millis(200)).await;
        }
    })
    .await
    .unwrap_or_else(|_| panic!("tmux releases the wedged client {wedged}"));
    let released = started.elapsed();
    // The reattach gets a fresh control client that answers.
    let (fresh, _fresh_events) = core
        .open_session(host.clone(), "$0", None, None)
        .await
        .expect("reattach");
    assert_eq!(hold.streams.load(Ordering::SeqCst), 2);
    fresh
        .set_output_window(Some(WindowId(0)))
        .await
        .expect("show its window");
    fresh.enable_flow_control(1).await.expect("flow control");
    fresh.snapshot().await.expect("a snapshot once it replies");
    eprintln!(
        "the wedged session ended after {elapsed:?}; tmux released its client by {released:?}"
    );
    core.shutdown().await.expect("shutdown");
    other.shutdown().await.expect("shutdown");
}
