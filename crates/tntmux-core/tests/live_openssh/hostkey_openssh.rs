//! Host-key verification conformance against real OpenSSH tooling.
//!
//! Ungated parts use only the local `ssh-keygen` (present on every
//! development machine and CI runner): fingerprints must be
//! byte-identical to `ssh-keygen -lf`, and hashed known_hosts entries
//! produced by `ssh-keygen -H` must match through the core's HMAC path.
//!
//! The live half is `#[ignore]`d and needs `TNTMUX_TEST_HOST`: every key
//! Tailscale distributes for the host must verify `Trusted` via
//! `TailnetVerifier` against the real `tailscale status --json`, and so
//! must every key `ssh-keyscan` returns.

use std::path::PathBuf;
use std::process::Command;

use tntmux_core::hostkey::{
    HostKey, HostKeyVerifier, KnownHostsVerifier, TailnetVerifier, VerifyOutcome,
};

fn scratch() -> tempdir::TempDir {
    tempdir::TempDir::new()
}

/// Minimal self-cleaning temp dir (std-only; no tempfile dep).
mod tempdir {
    use std::path::{Path, PathBuf};

    pub struct TempDir(PathBuf);

    impl TempDir {
        pub fn new() -> Self {
            let dir = std::env::temp_dir().join(format!(
                "tntmux-hostkey-{}-{:?}",
                std::process::id(),
                std::thread::current().id()
            ));
            std::fs::create_dir_all(&dir).unwrap();
            Self(dir)
        }

        pub fn path(&self) -> &Path {
            &self.0
        }
    }

    impl Drop for TempDir {
        fn drop(&mut self) {
            let _ = std::fs::remove_dir_all(&self.0);
        }
    }
}

fn keygen(dir: &std::path::Path, name: &str, ty: &str) -> (PathBuf, String) {
    let path = dir.join(name);
    let out = Command::new("ssh-keygen")
        .args(["-q", "-t", ty, "-N", "", "-C", "conformance", "-f"])
        .arg(&path)
        .output()
        .expect("ssh-keygen runs");
    assert!(out.status.success(), "ssh-keygen -t {ty} failed");
    let pub_line = std::fs::read_to_string(path.with_extension("pub")).unwrap();
    (path, pub_line.trim().to_string())
}

#[test]
fn fingerprints_match_ssh_keygen_for_all_key_types() {
    let dir = scratch();
    for ty in ["ed25519", "ecdsa", "rsa"] {
        let (path, pub_line) = keygen(dir.path(), &format!("k_{ty}"), ty);
        let ours = HostKey::from_openssh(&pub_line)
            .unwrap()
            .fingerprint_sha256();
        let theirs = Command::new("ssh-keygen")
            .args(["-l", "-E", "sha256", "-f"])
            .arg(path.with_extension("pub"))
            .output()
            .unwrap();
        let theirs = String::from_utf8(theirs.stdout).unwrap();
        // `ssh-keygen -lf` line: "<bits> SHA256:<b64> <comment> (<TYPE>)"
        let theirs_fp = theirs.split_whitespace().nth(1).unwrap();
        assert_eq!(ours, theirs_fp, "fingerprint disagreement for {ty}");
    }
}

#[test]
fn hashed_entries_from_ssh_keygen_dash_h_match() {
    let dir = scratch();
    let (_, pub_line) = keygen(dir.path(), "k_hash", "ed25519");
    let kh = dir.path().join("known_hosts");

    // Both a plain host and a bracketed non-22 port, then let the real
    // OpenSSH hash them.
    std::fs::write(
        &kh,
        format!("example.test {pub_line}\n[example.test]:2222 {pub_line}\n"),
    )
    .unwrap();
    let out = Command::new("ssh-keygen")
        .args(["-H", "-f"])
        .arg(&kh)
        .output()
        .unwrap();
    assert!(out.status.success());
    let hashed = std::fs::read_to_string(&kh).unwrap();
    assert!(
        hashed.starts_with("|1|"),
        "ssh-keygen -H did not hash: {hashed}"
    );

    let verifier = KnownHostsVerifier::new(vec![kh]);
    let key = HostKey::from_openssh(&pub_line).unwrap();
    assert_eq!(
        verifier.verify("example.test", 22, &key).unwrap(),
        VerifyOutcome::Trusted,
        "hashed plain-host entry"
    );
    assert_eq!(
        verifier.verify("example.test", 2222, &key).unwrap(),
        VerifyOutcome::Trusted,
        "hashed [host]:port entry"
    );
    // The hash binds the exact candidate string: other host/port must
    // NOT match either hashed line.
    assert!(matches!(
        verifier.verify("other.test", 22, &key).unwrap(),
        VerifyOutcome::Unknown { .. }
    ));
    assert!(matches!(
        verifier.verify("example.test", 2200, &key).unwrap(),
        VerifyOutcome::Unknown { .. }
    ));
}

#[test]
#[ignore = "live: set TNTMUX_TEST_HOST and run with --include-ignored"]
fn live_tailnet_pins_verify_against_the_test_host() {
    let host = std::env::var("TNTMUX_TEST_HOST")
        .ok()
        .filter(|host| !host.is_empty())
        .expect("set TNTMUX_TEST_HOST: this live test runs only against a configured host");

    // Ask tailscaled what it vouches for…
    let status = Command::new("tailscale")
        .args(["status", "--json"])
        .output()
        .expect("tailscale CLI available when TNTMUX_TEST_HOST is set");
    assert!(status.status.success());
    let status: serde_json::Value = serde_json::from_slice(&status.stdout).expect("status is JSON");
    let peer = status["Peer"]
        .as_object()
        .unwrap()
        .values()
        .find(|p| p["HostName"].as_str() == Some(host.as_str()))
        .unwrap_or_else(|| panic!("{host} not in tailnet status"));
    let pinned: Vec<&str> = peer["sshHostKeys"]
        .as_array()
        .expect("peer has sshHostKeys")
        .iter()
        .filter_map(|v| v.as_str())
        .collect();
    assert!(!pinned.is_empty());

    // …every distributed key must verify Trusted through the verifier…
    let verifier = TailnetVerifier::new();
    for line in &pinned {
        let key = HostKey::from_openssh(line).unwrap();
        assert_eq!(
            verifier.verify(&host, 22, &key).unwrap(),
            VerifyOutcome::Trusted,
            "distributed key {} should be trusted",
            key.fingerprint_sha256()
        );
    }

    // …and what the wire actually presents (ssh-keyscan against the
    // Tailscale SSH port) must be among them: control plane and data
    // plane agree.
    let scan = Command::new("ssh-keyscan")
        .args(["-T", "10", &host])
        .output()
        .expect("ssh-keyscan runs");
    let scanned = String::from_utf8_lossy(&scan.stdout);
    let scanned_keys: Vec<HostKey> = scanned
        .lines()
        .filter(|l| !l.starts_with('#'))
        .filter_map(|l| {
            // keyscan line: "<host> <alg> <b64>"
            let rest = l.split_once(' ')?.1;
            HostKey::from_openssh(rest).ok()
        })
        .collect();
    assert!(
        !scanned_keys.is_empty(),
        "ssh-keyscan returned nothing usable: {scanned}"
    );
    for key in &scanned_keys {
        assert_eq!(
            verifier.verify(&host, 22, key).unwrap(),
            VerifyOutcome::Trusted,
            "wire key {} not vouched for by the control plane",
            key.fingerprint_sha256()
        );
    }
}
