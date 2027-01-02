//! `RusshTransport` against the live tailnet:
//! - Tailscale SSH on the test host's port 22, with auth `none` (the
//!   normal tailnet path). Run this file with `env -u SSH_AUTH_SOCK` and
//!   no key of the app's, so success is only possible through auth
//!   `none`, which is the "verified against Tailscale SSH specifically"
//!   bar. The login user is the one OpenSSH would use (`ssh -G`): the
//!   tailnet policy admits the host's configured user, not the local one.
//! - the OpenSSH sidecar on port 2222, with agent auth. A throwaway
//!   command-mode `ssh-agent` re-executes the test under it (the
//!   workspace lints forbid `unsafe`, so in-process env mutation is not
//!   available) and exits with it, even when a cancelled run kills the
//!   test; the identity is resolved from the `<host>-openssh` ssh-config
//!   alias, the same one the OpenSSH binary uses.
//!
//! Host-key pins: the tailnet flavor uses the desktop composition
//! (`TailnetVerifier` → user `known_hosts`); the sidecar flavor learns
//! the presented key via `ssh-keyscan` into a scratch file first:
//! test-only TOFU, mirroring `StrictHostKeyChecking=accept-new` in the
//! harness. The production path never does this.
//!
//! Its live tests are `#[ignore]`d: they run with `--include-ignored` and
//! `TNTMUX_TEST_HOST`, and fail without it. Live-host serialization matches
//! `live_openssh/transport_remote.rs` (in-process mutex + cross-binary flock).
//! Remote tmux state lives on dedicated `-L tntmux-transport-*` sockets, torn
//! down with `kill-server` on that socket only.
use std::path::{Path, PathBuf};
use std::process::Command;
use std::sync::Arc;

use tokio::io::{AsyncReadExt, AsyncWriteExt};

use tntmux_core::energy::EnergyStats;
use tntmux_core::hostkey::{ChainVerifier, KnownHostsVerifier, TailnetVerifier};
use tntmux_core::transport::{Connection, Host, RusshTransport, Transport};

const REMOTE_SOCKET: &str = "tntmux-transport-live";
const SIDECAR_SOCKET: &str = "tntmux-transport-sidecar";
const SIDECAR_PORT: u16 = 2222;
/// Set in the re-executed child of the sidecar test: the marker that
/// the real test body (not the agent-wrapping parent) is running.
const SIDECAR_CHILD: &str = "TNTMUX_SIDECAR_CHILD";

fn test_host() -> String {
    std::env::var("TNTMUX_TEST_HOST")
        .ok()
        .filter(|host| !host.is_empty())
        .expect("set TNTMUX_TEST_HOST: this live test runs only against a configured host")
}

/// Same serialization discipline as `live_openssh/transport_remote.rs`.
static REMOTE_HOST: tokio::sync::Mutex<()> = tokio::sync::Mutex::const_new(());

struct RemoteGuard {
    _thread: tokio::sync::MutexGuard<'static, ()>,
    _cross_process: std::fs::File,
}

async fn lock_remote() -> RemoteGuard {
    let thread = REMOTE_HOST.lock().await;
    let path = std::env::temp_dir().join("tntmux-live-host.lock");
    let file = std::fs::File::create(&path).expect("create live-host lock file");
    // try_lock + yield, never a blocking flock: a synchronous lock()
    // would park the tokio worker beyond the outer watchdog's reach.
    while let Err(e) = file.try_lock() {
        match e {
            std::fs::TryLockError::WouldBlock => {
                tokio::time::sleep(std::time::Duration::from_millis(100)).await;
            }
            std::fs::TryLockError::Error(ioe) => panic!("flock live-host lock file: {ioe}"),
        }
    }
    RemoteGuard {
        _thread: thread,
        _cross_process: file,
    }
}

/// A scratch directory, removed on drop (even on panic).
struct ScratchDir(PathBuf);

impl ScratchDir {
    fn new(prefix: &str) -> Self {
        let dir = std::env::temp_dir().join(format!("{prefix}-{}", std::process::id()));
        std::fs::create_dir_all(&dir).expect("create scratch dir");
        Self(dir)
    }
}

impl Drop for ScratchDir {
    fn drop(&mut self) {
        let _ = std::fs::remove_dir_all(&self.0);
    }
}

/// One field from `ssh -G <alias>` (the effective ssh config).
fn ssh_config(alias: &str, field: &str) -> Option<String> {
    let out = Command::new("ssh")
        .args(["-G", alias])
        .output()
        .expect("run ssh -G");
    if !out.status.success() {
        return None;
    }
    let text = String::from_utf8_lossy(&out.stdout);
    text.lines()
        .find_map(|l| l.strip_prefix(&format!("{field} ")))
        .map(str::to_string)
}

fn expand_tilde(path: &str) -> PathBuf {
    if let Some(rest) = path.strip_prefix("~/") {
        let home = std::env::var("HOME").expect("HOME is set");
        return Path::new(&home).join(rest);
    }
    PathBuf::from(path)
}

fn argv(args: &[&str]) -> Vec<String> {
    args.iter().map(|s| s.to_string()).collect()
}

/// exec + stream smoke over an established connection: an echo round
/// trip, then a `cat` stream with half-close and exit status.
async fn exec_and_stream_smoke(conn: &Arc<dyn Connection>) {
    let marker = format!("tntmux-transport-{}", std::process::id());
    let out = conn
        .exec(&argv(&["printf", "%s", &marker]))
        .await
        .expect("exec printf");
    assert!(
        out.success(),
        "printf failed: {}",
        String::from_utf8_lossy(&out.stderr)
    );
    assert_eq!(out.stdout, marker.as_bytes());

    let mut stream = conn
        .open_stream(&argv(&["cat"]))
        .await
        .expect("open_stream");
    let payload = b"russh live \x1b[1m bytes 'it'\\''s' \xf0\x9f\xa6\x80\n";
    stream.stdin().write_all(payload).await.expect("write");
    stream.stdin().flush().await.expect("flush");
    stream.close_stdin(); // EOF must reach cat: fd-level half-close
    let mut echoed = Vec::new();
    tokio::time::timeout(
        std::time::Duration::from_secs(30),
        stream.stdout.read_to_end(&mut echoed),
    )
    .await
    .expect("cat stream timed out")
    .expect("read stdout");
    assert_eq!(echoed, payload, "cat did not echo bytes verbatim");
    assert_eq!(stream.wait().await.expect("wait"), Some(0));
}

/// tmux lifecycle on a dedicated socket, torn down with `kill-server`
/// on that socket only (never the default socket).
async fn tmux_lifecycle(conn: &Arc<dyn Connection>, socket: &str) {
    let result = async {
        let out = conn
            .exec(&argv(&[
                "tmux",
                "-L",
                socket,
                "new-session",
                "-d",
                "-s",
                "probe",
            ]))
            .await
            .map_err(|e| e.to_string())?;
        if !out.success() {
            return Err(format!(
                "new-session failed: {}",
                String::from_utf8_lossy(&out.stderr)
            ));
        }
        let out = conn
            .exec(&argv(&["tmux", "-L", socket, "has-session", "-t", "probe"]))
            .await
            .map_err(|e| e.to_string())?;
        if !out.success() {
            return Err(format!(
                "has-session failed: {}",
                String::from_utf8_lossy(&out.stderr)
            ));
        }
        Ok(())
    }
    .await;
    let _ = conn
        .exec(&argv(&["tmux", "-L", socket, "kill-server"]))
        .await;
    if let Err(e) = result {
        panic!("{e}");
    }
}

/// Tailscale SSH on the test host's port 22. With `env -u SSH_AUTH_SOCK`
/// (CI) and no key of the app's, the *only* method in the chain is `none`.
#[tokio::test]
#[ignore = "live: set TNTMUX_TEST_HOST and run with --include-ignored"]
async fn tailnet_none_auth_exec_and_stream() {
    let host = test_host();
    let _serial = lock_remote().await;

    // The desktop composition (`docs/security/host-keys-and-auth.md`,
    // "Desktop: tailnet hosts"): tailnet pins first,
    // known_hosts for everything Unknown there.
    let verifier = ChainVerifier::new(TailnetVerifier::new(), user_known_hosts());
    let energy = EnergyStats::new();
    let transport = RusshTransport::new(Arc::new(verifier)).with_energy(Arc::clone(&energy));
    let conn = transport
        .connect(&Host {
            user: ssh_config(&host, "user"),
            name: host,
            ..Default::default() // port 22, no key
        })
        .await
        .expect("connect via tailnet (auth none)");

    exec_and_stream_smoke(&conn).await;
    tmux_lifecycle(&conn, REMOTE_SOCKET).await;

    // Energy counters see the real encrypted socket: Tailscale SSH offers no
    // compression, so wire bytes exceed the channel payload they carry; the
    // test's own close is the recorded end.
    let snapshot = energy.snapshot(b"salt");
    let host = &snapshot.hosts[0];
    let wire_in = host.wire.in_active + host.wire.in_dormant;
    let payload = host.wire.payload_in_active + host.wire.payload_in_dormant;
    assert_eq!((host.connections_opened, host.live_connections), (1, 1));
    assert!(payload > 0 && wire_in > payload, "{:?}", host.wire);
    assert!(host.wire.out_active + host.wire.out_dormant > 0);
    assert!(host.wire.key_exchanges >= 1);
    assert_eq!(
        host.wire.compressed_key_exchanges, 0,
        "Tailscale SSH negotiates none"
    );
    assert!(snapshot.ends.is_empty());
    drop(conn);
    let snapshot = energy.snapshot(b"salt");
    assert_eq!(snapshot.ends.len(), 1);
    assert_eq!(snapshot.ends[0].cause, "local-close");
    eprintln!("russh energy: {:?}", snapshot.hosts[0].wire);
}

/// The `<host>-openssh` alias on port 2222: the OpenSSH sidecar, with
/// agent auth. The parent test runs this binary again under a throwaway
/// command-mode agent, which sets `SSH_AUTH_SOCK` for it and exits when it
/// does; the child (marked by [`SIDECAR_CHILD`]) runs the actual test. Only
/// the child takes the live-host lock; the parent must not, or it would
/// deadlock waiting for its own child.
#[tokio::test]
#[ignore = "live: set TNTMUX_TEST_HOST and run with --include-ignored"]
async fn openssh_sidecar_agent_auth() {
    let host = test_host();

    if std::env::var_os(SIDECAR_CHILD).is_none() {
        // Parent: resolve the sidecar identity, start the agent,
        // re-exec this exact test under it.
        let alias = format!("{host}-openssh");
        let identity = expand_tilde(&ssh_config(&alias, "identityfile").unwrap_or_else(|| {
            panic!("ssh config alias {alias} must exist for the sidecar flavor")
        }));
        // Command-mode ssh-agent: it owns its socket and exits once the
        // child does, so no agent outlives the test (an `-a` agent
        // ignores the SIGINT a cancelled CI step delivers). Only this
        // identity is loaded into it.
        let status = Command::new("ssh-agent")
            .args(["sh", "-c"])
            .arg("ssh-add \"$1\" && exec \"$2\" openssh_sidecar_agent_auth --exact --include-ignored --nocapture")
            .arg("tntmux-transport-agent")
            .arg(&identity)
            .arg(std::env::current_exe().expect("current exe"))
            .env(SIDECAR_CHILD, "1")
            .status()
            .expect("run sidecar child under ssh-agent");
        assert!(status.success(), "sidecar child failed");
        return;
    }

    let _serial = lock_remote().await;

    // Resolve the sidecar like the OpenSSH binary would (the
    // `<host>-openssh` alias exists deliberately on the test infra).
    let alias = format!("{host}-openssh");
    let hostname =
        ssh_config(&alias, "hostname").unwrap_or_else(|| panic!("{alias} must set HostName"));
    let user = ssh_config(&alias, "user").expect("sidecar user");

    // Test-only TOFU: learn the sidecar's host key via ssh-keyscan,
    // then verify a fresh connection against that pin.
    let dir = ScratchDir::new("tntmux-transport-kh");
    let kh = dir.0.join("known_hosts");
    let scan = Command::new("ssh-keyscan")
        .args(["-p", &SIDECAR_PORT.to_string(), &hostname])
        .output()
        .expect("run ssh-keyscan");
    assert!(
        scan.status.success() && !scan.stdout.is_empty(),
        "ssh-keyscan -p {SIDECAR_PORT} {hostname} failed: {}",
        String::from_utf8_lossy(&scan.stderr)
    );
    std::fs::write(&kh, &scan.stdout).expect("write scan");

    let energy = EnergyStats::new();
    let transport = RusshTransport::new(Arc::new(KnownHostsVerifier::new(vec![kh])))
        .with_energy(Arc::clone(&energy));
    let conn = transport
        .connect(&Host {
            name: hostname,
            port: Some(SIDECAR_PORT),
            user: Some(user),
            key_id: None, // agent only: proves the agent link of the chain
            allow_device_key: false,
            password_id: None,
            identity_agent: None,
        })
        .await
        .expect("connect via sidecar (agent auth)");

    exec_and_stream_smoke(&conn).await;
    tmux_lifecycle(&conn, SIDECAR_SOCKET).await;
    // OpenSSH's default `Compression yes` negotiates zlib@openssh.com.
    let wire = &energy.snapshot(b"salt").hosts[0].wire;
    assert!(wire.compressed_key_exchanges >= 1, "{wire:?}");
}

fn user_known_hosts() -> KnownHostsVerifier {
    let home = PathBuf::from(std::env::var_os("HOME").expect("HOME is set"));
    KnownHostsVerifier::new(vec![home.join(".ssh").join("known_hosts")])
}

/// The desktop composition (`docs/security/host-keys-and-auth.md`,
/// "Desktop: tailnet hosts") connected to the tailnet flavor,
/// as in `tailnet_none_auth_exec_and_stream`.
async fn connect_tailnet(host: String) -> Arc<dyn Connection> {
    let verifier = ChainVerifier::new(TailnetVerifier::new(), user_known_hosts());
    RusshTransport::new(Arc::new(verifier))
        .connect(&Host {
            user: ssh_config(&host, "user"),
            name: host,
            ..Default::default()
        })
        .await
        .expect("connect via tailnet (auth none)")
}

/// Reconnect-after-idle against the tailnet flavor (the connection
/// lifecycle's live check). One idle window proves two things: Tailscale
/// SSH (a non-OpenSSH server, so the keepalive-reply risk is real) answers
/// client keepalives (a healthy silent connection survives past the
/// 45 s detection bound), and reconnect-by-new-`Connection` works (the
/// only reconnect pattern the transport allows).
#[tokio::test]
#[ignore = "live: set TNTMUX_TEST_HOST and run with --include-ignored"]
async fn tailnet_reconnect_after_idle() {
    // Whole-test watchdog: the lock, both connects,
    // the 50 s idle, and every exec are bounded, so a regression fails
    // instead of hanging the live step (CI's 10-minute backstop wraps
    // this one).
    tokio::time::timeout(std::time::Duration::from_secs(240), async {
        let host = test_host();
        let _serial = lock_remote().await;

        let conn = connect_tailnet(host.clone()).await;
        let out = conn.exec(&argv(&["true"])).await.expect("exec before idle");
        assert!(out.success());

        // 50 s > the 45 s keepalive detection bound: if Tailscale SSH did
        // not answer keepalives, the connection would be killed here and
        // this exec would fail with ConnectionDead.
        tokio::time::sleep(std::time::Duration::from_secs(50)).await;
        let out = conn
            .exec(&argv(&["true"]))
            .await
            .expect("exec after idle — healthy connection must survive keepalives");
        assert!(out.success());
        drop(conn);

        // Reconnect is a NEW Connection; the old one is discarded, never
        // resurrected in place.
        let conn2 = connect_tailnet(host).await;
        let out = conn2
            .exec(&argv(&["true"]))
            .await
            .expect("exec after reconnect");
        assert!(out.success());
    })
    .await
    .expect("live reconnect-after-idle hung past 240 s");
}

/// The async flock acquisition really waits for a held lock and then
/// succeeds, without ever blocking the runtime. Runs
/// without `TNTMUX_TEST_HOST`: the lock file is local.
#[tokio::test]
async fn flock_acquisition_waits_for_the_holder() {
    let path = std::env::temp_dir().join(format!("tntmux-transport-flock-{}", std::process::id()));
    let holder = std::fs::File::create(&path).expect("create lock file");
    holder.lock().expect("hold lock");

    let contender_path = path.clone();
    let contender = tntmux_testkit::spawn(async move {
        let file = std::fs::File::create(&contender_path).expect("create contender file");
        while let Err(e) = file.try_lock() {
            match e {
                std::fs::TryLockError::WouldBlock => {
                    tokio::time::sleep(std::time::Duration::from_millis(20)).await;
                }
                std::fs::TryLockError::Error(ioe) => panic!("try_lock: {ioe}"),
            }
        }
    });

    // Still held: the contender must not have won (and must not have
    // panicked) after several retry windows.
    tokio::time::sleep(std::time::Duration::from_millis(150)).await;
    assert!(
        !contender.is_finished(),
        "contender acquired the lock while it was still held"
    );

    holder.unlock().expect("release lock");
    tokio::time::timeout(std::time::Duration::from_secs(5), contender)
        .await
        .expect("contender never acquired the released lock");
    let _ = std::fs::remove_file(&path);
}
