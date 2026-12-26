//! Focused proof of a program's wheel modes and their seed; no emulator or broad transport matrix.
use std::sync::Arc;
use std::time::Duration;
use tntmux_core::client::CoreClient;
use tntmux_core::control::frame::PaneId;
use tntmux_core::control::model::{MouseMode, MouseTracking};
use tntmux_core::transport::{Host, OpenSshTransport};
use tntmux_harness::Sshd;
use tntmux_testkit::input::{MouseEvent, MouseKind, encode_sgr};

async fn command(core: &CoreClient, host: &Host, args: &[&str]) -> String {
    let result = core
        .exec(
            host,
            &args.iter().map(|arg| (*arg).into()).collect::<Vec<_>>(),
        )
        .await
        .unwrap();
    assert_eq!(
        result.exit_code,
        Some(0),
        "{}",
        String::from_utf8_lossy(&result.stderr)
    );
    String::from_utf8(result.stdout).unwrap()
}

async fn wait_text(core: &CoreClient, host: &Host, text: &str) {
    tokio::time::timeout(Duration::from_secs(5), async {
        loop {
            if command(core, host, &["tmux", "capture-pane", "-p", "-t", "%0"])
                .await
                .contains(text)
            {
                break;
            }
            tokio::time::sleep(Duration::from_millis(20)).await;
        }
    })
    .await
    .unwrap_or_else(|_| panic!("Fixture did not print {text}"));
}

#[tokio::test]
#[ignore = "harness: needs Docker and TNTMUX_DOCKER_HARNESS=1; run with --include-ignored"]
async fn application_wheel_modes_restore_before_attach_and_after_reconnect_on_minimum_and_current_tmux()
 {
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
        // The deterministic app enables reporting BEFORE the test's control client attaches.
        // Raw input is printed as hex so an injected escape cannot fake the assertion.
        let app = r#"stty raw -echo; printf '\033[?1002;1006hREADY\r\n'; IFS= read -r -N 10 first; printf '\033[?1002;1006lOFF:'; printf %s "$first" | od -An -tx1 | tr -d ' \n'; printf '\r\n'; IFS= read -r -N 1 go; printf '\033[?1000;1006hREADY2\r\n'; IFS= read -r -N 10 last; printf '\033[?1000;1006lDONE:'; printf %s "$last" | od -An -tx1 | tr -d ' \n'; printf '\r\n\033[?1002;1006hREADY3\r\n'; IFS= read -r -N 28 pointer; printf 'POINTER:'; printf %s "$pointer" | od -An -tx1 | tr -d ' \n'; printf '\r\n'; sleep 300"#;
        command(
            &core,
            &host,
            &[
                "tmux",
                "new-session",
                "-d",
                "-s",
                "wheel",
                "-x",
                "80",
                "-y",
                "24",
                "bash",
                "-c",
                app,
            ],
        )
        .await;
        wait_text(&core, &host, "READY").await;
        let identity = core.list_sessions(&host, None).await.unwrap()[0].identity;
        let (first, _) = core
            .open_session(host.clone(), "$0", None, Some(identity))
            .await
            .unwrap();
        let initial = first.snapshot().await.unwrap();
        assert_eq!(
            initial.windows[0].panes[0].mouse_mode,
            Some(MouseMode {
                tracking: MouseTracking::Drag,
                sgr: true,
                utf8: false
            }),
            "{version}"
        );
        let mut wheel = MouseEvent {
            kind: MouseKind::WheelUp,
            button: 0,
            col: 0,
            row: 0,
            shift: false,
            alt: false,
            ctrl: false,
        };
        first
            .send_bytes(PaneId(0), encode_sgr(&wheel), Duration::ZERO)
            .await
            .unwrap();
        wait_text(&core, &host, "OFF:1b5b3c36343b313b314d").await;
        let changed = first.snapshot().await.unwrap();
        assert!(
            changed.windows[0].panes[0]
                .deltas
                .windows(b"\x1b[?1002;1006l".len())
                .any(|bytes| bytes == b"\x1b[?1002;1006l")
        );
        first
            .send_bytes(PaneId(0), b"x".to_vec(), Duration::ZERO)
            .await
            .unwrap();
        wait_text(&core, &host, "READY2").await;
        core.suspend().await.unwrap();
        let (second, _) = core
            .open_session(host.clone(), "$0", None, Some(identity))
            .await
            .unwrap();
        assert_eq!(
            second.snapshot().await.unwrap().windows[0].panes[0].mouse_mode,
            Some(MouseMode {
                tracking: MouseTracking::Press,
                sgr: true,
                utf8: false
            }),
            "reconnect {version}"
        );
        wheel.kind = MouseKind::WheelDown;
        second
            .send_bytes(PaneId(0), encode_sgr(&wheel), Duration::ZERO)
            .await
            .unwrap();
        wait_text(&core, &host, "DONE:1b5b3c36353b313b314d").await;
        wait_text(&core, &host, "READY3").await;
        wheel.kind = MouseKind::Down;
        second
            .send_bytes(PaneId(0), encode_sgr(&wheel), Duration::ZERO)
            .await
            .unwrap();
        wheel.kind = MouseKind::Drag;
        wheel.col = 1;
        wheel.row = 2;
        second
            .send_bytes(PaneId(0), encode_sgr(&wheel), Duration::ZERO)
            .await
            .unwrap();
        wheel.kind = MouseKind::Up;
        second
            .send_bytes(PaneId(0), encode_sgr(&wheel), Duration::ZERO)
            .await
            .unwrap();
        wait_text(
            &core,
            &host,
            "POINTER:1b5b3c303b313b314d1b5b3c33323b323b334d1b5b3c303b323b336d",
        )
        .await;
        core.shutdown().await.unwrap();
    }
}
