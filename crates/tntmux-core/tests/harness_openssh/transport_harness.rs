//! OpenSshTransport conformance against the sshd-in-Docker harness.
//! Proves harness fidelity with the transport that's already trusted;
//! `transport_russh.rs` runs `RusshTransport` through the same `transport_suite`.
//!
//! Gated on `TNTMUX_DOCKER_HARNESS=1`; the image must exist
//! (`scripts/harness/build-image.sh`). No live host, no shared state:
//! containers are per-test and torn down on drop.

use std::sync::Arc;

use tntmux_core::transport::{Connection, Host, OpenSshTransport, Transport};
use tntmux_harness::Sshd;
use tntmux_testkit::transport_suite;

fn transport_for(sshd: &Sshd, tag: &str) -> OpenSshTransport {
    let dir = std::env::temp_dir().join(format!(
        "tntmux-openssh-harness-{}-{tag}",
        std::process::id()
    ));
    OpenSshTransport::with_runtime_dir(dir)
        .expect("runtime dir")
        .with_extra_ssh_options(sshd.ssh_option_args())
}

async fn connect(sshd: &Sshd, tag: &str) -> Arc<dyn Connection> {
    transport_for(sshd, tag)
        .connect(&Host {
            name: "127.0.0.1".into(),
            ..Default::default()
        })
        .await
        .expect("connect")
}

/// The full behavior suite against one container (tmux 3.6 flavor:
/// the version is irrelevant to transport behavior; the matrix is
/// exercised by the harness smoke tests and by control-mode tests).
#[tokio::test]
#[ignore = "harness: needs Docker and TNTMUX_DOCKER_HARNESS=1; run with --include-ignored"]
async fn conformance_suite_vs_harness() {
    tntmux_harness::require();
    let sshd = Sshd::start("3.6").expect("start container");
    let conn = connect(&sshd, "suite").await;

    transport_suite::exec_exit_codes(&conn).await;
    transport_suite::exec_stream_separation(&conn).await;
    transport_suite::exec_quoting_roundtrip(&conn).await;
    transport_suite::stream_roundtrip_and_half_close(&conn).await;
    transport_suite::concurrent_exec_channels(&conn).await;
}

/// tmux in the container works end-to-end over the transport: start a
/// server on a dedicated socket, list it, and end it with `kill-server`.
/// This is the seam the russh and FFI tests build on (control mode over a
/// harness container).
#[tokio::test]
#[ignore = "harness: needs Docker and TNTMUX_DOCKER_HARNESS=1; run with --include-ignored"]
async fn tmux_lifecycle_over_transport() {
    tntmux_harness::require();
    let sshd = Sshd::start("3.6").expect("start container");
    let conn = connect(&sshd, "tmux").await;
    let argv = transport_suite::argv;

    let out = conn
        .exec(&argv(&[
            "tmux",
            "-L",
            "tntmux-openssh-harness",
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
        .exec(&argv(&["tmux", "-L", "tntmux-openssh-harness", "ls"]))
        .await
        .unwrap();
    assert!(String::from_utf8_lossy(&ls.stdout).contains("probe:"));

    let kill = conn
        .exec(&argv(&[
            "tmux",
            "-L",
            "tntmux-openssh-harness",
            "kill-server",
        ]))
        .await
        .unwrap();
    assert!(kill.success());
}
