//! Transport-conformance behaviors shared by every `Transport`
//! implementation. `harness_openssh/transport_harness.rs` runs them against
//! `OpenSshTransport` + the sshd-in-Docker harness; `transport_russh.rs` points the same
//! functions at `RusshTransport`. That parity is the point of this
//! module. Keep the assertions implementation-agnostic.

use std::sync::Arc;

use tntmux_core::transport::Connection;
use tokio::io::{AsyncReadExt, AsyncWriteExt};

/// The quoting boundary is security-critical (ARCHITECTURE.md#remote-commands): these
/// must round-trip as *data* through `exec`, never as shell syntax.
pub const NASTY: &[&str] = &[
    "", " ", "a b", "'", "\"", "$HOME", "`id`", "$(id)", "a;id", "a|id", "a&id", "a>o", "a<i",
    "a\tb", "*", "~", "\\", "%pane", "--", "-n",
];

pub async fn exec_exit_codes(conn: &Arc<dyn Connection>) {
    assert!(conn.exec(&argv(&["true"])).await.unwrap().success());
    assert_eq!(
        conn.exec(&argv(&["false"])).await.unwrap().exit_code,
        Some(1)
    );
    assert_eq!(
        conn.exec(&argv(&["sh", "-c", "exit 42"]))
            .await
            .unwrap()
            .exit_code,
        Some(42)
    );
}

pub async fn exec_stream_separation(conn: &Arc<dyn Connection>) {
    let out = conn
        .exec(&argv(&["sh", "-c", "echo out; echo err >&2"]))
        .await
        .unwrap();
    assert!(out.success());
    assert_eq!(String::from_utf8_lossy(&out.stdout), "out\n");
    assert_eq!(String::from_utf8_lossy(&out.stderr), "err\n");
}

pub async fn exec_quoting_roundtrip(conn: &Arc<dyn Connection>) {
    for nasty in NASTY {
        let mut cmd = argv(&["printf", "%s"]);
        cmd.push((*nasty).to_string());
        let out = conn.exec(&cmd).await.unwrap();
        assert!(out.success(), "printf failed for {nasty:?}");
        assert_eq!(
            String::from_utf8_lossy(&out.stdout),
            *nasty,
            "argv must arrive as data, not shell syntax"
        );
    }
}

pub async fn stream_roundtrip_and_half_close(conn: &Arc<dyn Connection>) {
    let mut stream = conn.open_stream(&argv(&["cat"])).await.unwrap();
    stream.stdin().write_all(b"hello stream\n").await.unwrap();
    stream.stdin().flush().await.unwrap();

    let mut buf = [0u8; 64];
    let n = stream.stdout.read(&mut buf).await.unwrap();
    assert_eq!(&buf[..n], b"hello stream\n");

    // Half-close: EOF must reach `cat`, which then exits 0.
    stream.close_stdin();
    let mut rest = Vec::new();
    stream.stdout.read_to_end(&mut rest).await.unwrap();
    assert!(rest.is_empty());
    assert_eq!(stream.wait().await.unwrap(), Some(0));
}

pub async fn concurrent_exec_channels(conn: &Arc<dyn Connection>) {
    let mut handles = Vec::new();
    for i in 0..8 {
        let conn = Arc::clone(conn);
        handles.push(crate::spawn(async move {
            let out = conn
                .exec(&argv(&["sh", "-c", &format!("echo chan-{i}")]))
                .await
                .unwrap();
            (i, out)
        }));
    }
    for handle in handles {
        let (i, out) = handle.await;
        assert!(out.success());
        assert_eq!(String::from_utf8_lossy(&out.stdout), format!("chan-{i}\n"));
    }
}

pub fn argv(args: &[&str]) -> Vec<String> {
    args.iter().map(|s| s.to_string()).collect()
}
