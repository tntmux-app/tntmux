//! Explicit session and window creation over real SSH, through the same `CoreClient::exec_tmux` path the
//! FFI uses, on the oldest and newest tmux the Docker harness builds. Hostile names prove that neither
//! the shell nor tmux format expansion rewrites user text.

mod ops_support;

use std::sync::Arc;

use ops_support::HOSTILE;
use tntmux_core::client::CoreClient;
use tntmux_core::ops;
use tntmux_core::transport::{Host, OpenSshTransport};
use tntmux_harness::Sshd;

/// The FFI path: `CoreClient::exec_tmux` over real SSH on minimum/current tmux.
#[tokio::test]
#[ignore = "harness: needs Docker and TNTMUX_DOCKER_HARNESS=1; run with --include-ignored"]
async fn ssh_creation_escapes_formats_on_minimum_and_current_tmux() {
    tntmux_harness::require();
    for version in ["3.2a", "3.8"] {
        let sshd = Sshd::start(version).unwrap();
        let transport = OpenSshTransport::new()
            .unwrap()
            .with_extra_ssh_options(sshd.ssh_option_args());
        let core = CoreClient::new(Arc::new(transport));
        let host = Host {
            name: "127.0.0.1".into(),
            ..Default::default()
        };
        let exec = async |argv: Vec<String>| core.exec_tmux(&host, &argv).await;
        assert!(
            ops::list_session_windows(&exec, None)
                .await
                .unwrap()
                .is_empty(),
            "{version}"
        );
        let created = ops::new_session(&exec, None, HOSTILE).await.unwrap();
        let window = ops::new_window(
            &exec,
            None,
            created.session,
            created.identity,
            Some("w #{x}"),
        )
        .await
        .unwrap();
        let listed = ops::list_session_windows(&exec, None).await.unwrap();
        assert_eq!(listed.len(), 1, "{version}");
        assert_eq!(listed[0].session.name, HOSTILE.as_bytes(), "{version}");
        assert_eq!(listed[0].session.identity, created.identity, "{version}");
        let names: Vec<_> = listed[0]
            .windows
            .iter()
            .map(|w| (w.id, w.name.clone()))
            .collect();
        assert_eq!(names[1], (window.window, b"w #{x}".to_vec()), "{version}");
        assert_eq!(names[0].0, created.window, "{version}");
    }
}
