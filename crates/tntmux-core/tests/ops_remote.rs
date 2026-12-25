//! Explicit session and window creation against a live host, through the same `CoreClient::exec`
//! path the FFI uses.

mod ops_support;

use std::sync::Arc;

use ops_support::HOSTILE;
use tntmux_core::client::CoreClient;
use tntmux_core::ops;
use tntmux_core::transport::{Host, OpenSshTransport};

/// A live host (`TNTMUX_TEST_HOST`, `#[ignore]`d) through the same exec path, on a private
/// socket torn down with `kill-server` on that socket only.
#[tokio::test]
#[ignore = "live: set TNTMUX_TEST_HOST and run with --include-ignored"]
async fn live_host_creation_lists_literal_names_on_a_private_socket() {
    let name = std::env::var("TNTMUX_TEST_HOST")
        .ok()
        .filter(|host| !host.is_empty())
        .expect("set TNTMUX_TEST_HOST: this live test runs only against a configured host");
    let lock = std::fs::File::create(std::env::temp_dir().join("tntmux-live-host.lock")).unwrap();
    lock.lock().unwrap();
    let runtime = std::env::temp_dir().join(format!("tntmux-ops-{}", std::process::id()));
    let transport = OpenSshTransport::with_runtime_dir(runtime).unwrap();
    let core = CoreClient::new(Arc::new(transport));
    let host = Host {
        name,
        ..Default::default()
    };
    let exec = async |argv: Vec<String>| core.exec(&host, &argv).await;
    let socket = Some("tntmux-ops-test");
    let _ = exec(vec![
        "tmux".into(),
        "-L".into(),
        "tntmux-ops-test".into(),
        "kill-server".into(),
    ])
    .await;
    let result = async {
        assert!(
            ops::list_session_windows(&exec, socket)
                .await
                .unwrap()
                .is_empty()
        );
        let created = ops::new_session(&exec, socket, HOSTILE).await.unwrap();
        let window = ops::new_window(
            &exec,
            socket,
            created.session,
            created.identity,
            Some("w #{x}"),
        )
        .await
        .unwrap();
        let listed = ops::list_session_windows(&exec, socket).await.unwrap();
        assert_eq!(listed.len(), 1);
        assert_eq!(listed[0].session.name, HOSTILE.as_bytes());
        let ids: Vec<_> = listed[0].windows.iter().map(|w| w.id).collect();
        assert_eq!(ids, [created.window, window.window]);
        assert_eq!(listed[0].windows[1].name, b"w #{x}");
    }
    .await;
    let _ = exec(vec![
        "tmux".into(),
        "-L".into(),
        "tntmux-ops-test".into(),
        "kill-server".into(),
    ])
    .await;
    result
}
