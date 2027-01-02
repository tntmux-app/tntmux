//! Connection churn soaks, deliberately in their OWN test binary: the fd/RSS
//! sampling is process-global, so it is only meaningful isolated from
//! other tests' sockets, channels, and subprocess pipes. One serialized
//! test, and every measured stage is compared against the same
//! post-warmup baseline (never stage-to-stage: chained comparisons let
//! cumulative leaks slip through under the per-stage slack).
//!
//! Gated on `TNTMUX_DOCKER_HARNESS=1` like the rest of the harness
//! suite; the image must exist (`scripts/harness/build-image.sh`).
#![cfg(feature = "transport-russh")]

use std::sync::Arc;
use std::time::Duration;

use tntmux_core::hostkey::KnownHostsVerifier;
use tntmux_core::transport::{
    Connection, CredentialError, CredentialKey, Credentials, Host, KeyHolding, Password,
    RusshTransport, Transport,
};
use tntmux_harness::{Sshd, USER};

fn argv(args: &[&str]) -> Vec<String> {
    args.iter().map(|s| s.to_string()).collect()
}

/// Whole-test watchdog: a regression that parks a network await must
/// FAIL the test, never hang CI. The CI step's
/// `timeout-minutes` is the final backstop.
async fn watchdog<T>(bound: Duration, what: &str, body: impl std::future::Future<Output = T>) -> T {
    tokio::time::timeout(bound, body)
        .await
        .unwrap_or_else(|_| panic!("{what}: watchdog expired after {bound:?}"))
}

/// Slack above which the soak calls a leak. In this isolated binary the
/// only noise left is the tokio runtime's own transients; a real leak
/// over 1000 channels is monotonic and dwarfs these bounds.
const FD_SLACK: usize = 8;
const RSS_SLACK: u64 = 16 * 1024 * 1024;

fn fd_count() -> usize {
    std::fs::read_dir("/proc/self/fd")
        .expect("read /proc/self/fd")
        .count()
}

fn vm_rss_bytes() -> u64 {
    let status = std::fs::read_to_string("/proc/self/status").expect("read /proc/self/status");
    let line = status
        .lines()
        .find(|l| l.starts_with("VmRSS:"))
        .expect("VmRSS line");
    line.split_whitespace()
        .nth(1)
        .expect("VmRSS value")
        .parse::<u64>()
        .expect("VmRSS parse")
        * 1024
}

/// Sample (fds, RSS) as the min of 5 readings spaced 1 s apart: pump
/// teardown and runtime transients lag the churn loop slightly, and a
/// leak is what *persists*, so the minimum is the robust signal.
async fn settled_sample() -> (usize, u64) {
    let mut fds = usize::MAX;
    let mut rss = u64::MAX;
    for _ in 0..5 {
        tokio::time::sleep(Duration::from_secs(1)).await;
        fds = fds.min(fd_count());
        rss = rss.min(vm_rss_bytes());
    }
    (fds, rss)
}

/// The harness key as the host's own, sealed, as the app holds a key its
/// keystore can't.
struct HarnessKey(ssh_key::PrivateKey);

impl Credentials for HarnessKey {
    fn password(&self, _password_id: &str) -> Result<Option<Password>, CredentialError> {
        Ok(None)
    }

    fn key(&self, key_id: &str) -> Result<Option<CredentialKey>, CredentialError> {
        assert_eq!(key_id, "harness");
        Ok(Some(CredentialKey {
            public_key: self.0.public_key().clone(),
            holding: KeyHolding::Sealed,
        }))
    }

    fn sign(&self, _key_id: &str, _alg: &str, _data: &[u8]) -> Result<Vec<u8>, CredentialError> {
        unreachable!("a sealed key is unsealed, never signed by the credentials")
    }

    fn unseal(&self, _key_id: &str) -> Result<ssh_key::PrivateKey, CredentialError> {
        Ok(self.0.clone())
    }
}

async fn connect(sshd: &Sshd) -> Arc<dyn Connection> {
    let key = ssh_key::PrivateKey::read_openssh_file(sshd.key_path()).expect("harness key");
    RusshTransport::new(Arc::new(KnownHostsVerifier::new(vec![
        sshd.dir().join("known_hosts"),
    ])))
    .with_credentials(Arc::new(HarnessKey(key)))
    .connect(&Host {
        name: "127.0.0.1".into(),
        port: Some(sshd.port()),
        user: Some(USER.into()),
        key_id: Some("harness".into()),
        allow_device_key: false,
        password_id: None,
        identity_agent: None,
    })
    .await
    .expect("connect")
}

/// The churn bar: 1000 sequential open/exec/close cycles plus 200
/// stream drops (each through the kill path) on one connection leak
/// neither fds nor memory. Each phase warms up to allocator steady state
/// first; every measured stage is then compared against THAT phase's
/// baseline.
#[tokio::test]
#[ignore = "harness: needs Docker and TNTMUX_DOCKER_HARNESS=1; run with --include-ignored"]
async fn churn_soaks_are_leak_free() {
    // 60 s readiness + churn (1000 exec + 200 streams + 6 sample
    // windows) on a slow CI runner + slack; under the 10-min CI step.
    watchdog(Duration::from_secs(480), "churn-soak", churn_body()).await
}

async fn churn_body() {
    tntmux_harness::require();
    let sshd = Sshd::start("3.6").expect("start container");
    let conn = connect(&sshd).await;

    // Phase 1: one-shot exec channels (1000 total).
    for _ in 0..50 {
        let out = conn.exec(&argv(&["true"])).await.expect("exec true");
        assert!(out.success());
    }
    let (fd0, rss0) = settled_sample().await;
    for stage in 1..=2 {
        for _ in 0..500 {
            let out = conn.exec(&argv(&["true"])).await.expect("exec true");
            assert!(out.success());
        }
        let (fd, rss) = settled_sample().await;
        assert!(
            fd <= fd0 + FD_SLACK && rss <= rss0 + RSS_SLACK,
            "exec stage {stage} vs baseline: fd {fd0} → {fd}, RSS {rss0} → {rss}"
        );
    }

    // Phase 2: the drop-kill path (200 streams opened and immediately
    // dropped). A leak would hide in the pump task, duplex pair,
    // oneshot, cancel guard, or the SIGKILL-then-close kill path.
    for _ in 0..20 {
        drop(
            conn.open_stream(&argv(&["sleep", "30"]))
                .await
                .expect("open stream"),
        );
    }
    let (fd0, rss0) = settled_sample().await;
    for _ in 0..200 {
        drop(
            conn.open_stream(&argv(&["sleep", "30"]))
                .await
                .expect("open stream"),
        );
    }
    let (fd, rss) = settled_sample().await;
    assert!(
        fd <= fd0 + FD_SLACK && rss <= rss0 + RSS_SLACK,
        "stream-drop stage vs baseline: fd {fd0} → {fd}, RSS {rss0} → {rss}"
    );
    // Local fd/RSS bounds alone miss orphaned remote commands. In this
    // dedicated container every `sleep` belongs to a stream that phase 2
    // dropped.
    let sleepers = conn.exec(&argv(&["pgrep", "-x", "sleep"])).await.unwrap();
    assert_eq!(
        sleepers.exit_code,
        Some(1),
        "dropped streams left remote sleepers: {:?}",
        String::from_utf8_lossy(&sleepers.stdout)
    );
}
