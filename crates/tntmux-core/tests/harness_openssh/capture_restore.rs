//! Focused cursor/keypad seed and tmux passthrough proof; no emulator or transport matrix.
use std::sync::Arc;
use std::time::Duration;
use tntmux_core::client::{CoreClient, Delivery};
use tntmux_core::control::frame::PaneId;
use tntmux_core::control::model::{CursorState, CursorStyle};
use tntmux_core::transport::{Host, OpenSshTransport};
use tntmux_harness::Sshd;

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
async fn seed_carries_hidden_cursor_and_keypad_and_unwraps_passthrough_on_minimum_and_current_tmux()
{
    tntmux_harness::require();
    for version in ["3.2a", "3.6", "3.8"] {
        let sshd = Sshd::start(version).unwrap();
        let transport = OpenSshTransport::new()
            .unwrap()
            .with_extra_ssh_options(sshd.ssh_option_args());
        let core = CoreClient::new(Arc::new(transport));
        let host = Host {
            name: "127.0.0.1".into(),
            ..Default::default()
        };
        // Like a TUI: hide the cursor, set a steady block cursor (as Neovim does in normal mode),
        // park it, and enable bracketed paste BEFORE attach. After one key it copies through tmux
        // passthrough, as Claude Code does.
        let app = r#"stty raw -echo; printf '\033[4;6H\033[?25l\033[?1h\033=\033[?2004h\033[2 qREADY'; IFS= read -r -N 1 go; printf '\033Ptmux;\033\033]52;c;aGk=\007\033\\DONE'; sleep 300"#;
        command(
            &core,
            &host,
            &[
                "tmux",
                "new-session",
                "-d",
                "-s",
                "cursor",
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
        let (client, mut events) = core
            .open_session(host.clone(), "$0", None, Some(identity))
            .await
            .unwrap();
        let initial = client.snapshot().await.unwrap();
        let expected_style = if version == "3.2a" {
            None
        } else {
            Some(CursorStyle::SteadyBlock)
        };
        assert_eq!(
            initial.windows[0].panes[0].cursor,
            Some(CursorState {
                x: 10,
                y: 3,
                visible: false,
                application_cursor: true,
                application_keypad: true,
                style: expected_style,
            }),
            "{version}"
        );
        let expected_paste = if version == "3.8" { Some(true) } else { None };
        assert_eq!(
            initial.windows[0].panes[0].bracketed_paste, expected_paste,
            "{version}: bracketed_paste at seed"
        );
        client
            .send_bytes(PaneId(0), b"x".to_vec(), Duration::ZERO)
            .await
            .unwrap();
        wait_text(&core, &host, "DONE").await;
        let deltas = tokio::time::timeout(Duration::from_secs(5), async {
            loop {
                let deltas = client.snapshot().await.unwrap().windows[0].panes[0]
                    .deltas
                    .clone();
                if deltas.ends_with(b"DONE") {
                    break deltas;
                }
                tokio::time::sleep(Duration::from_millis(20)).await;
            }
        })
        .await
        .unwrap_or_else(|_| panic!("{version}: passthrough output never arrived"));
        assert_eq!(deltas, b"\x1b]52;c;aGk=\x07DONE", "{version}");

        // `respawn-pane -k` keeps `%0` while replacing `#{pane_pid}`; the subscription detects
        // the new pid, emits ResyncRequired, and reseeds the pane's fresh screen and modes.
        command(
            &core,
            &host,
            &[
                "tmux",
                "respawn-pane",
                "-k",
                "-t",
                "%0",
                "bash",
                "-c",
                "printf 'RESPAWNED_OK'; sleep 300",
            ],
        )
        .await;
        wait_text(&core, &host, "RESPAWNED_OK").await;
        tokio::time::timeout(Duration::from_secs(5), async {
            loop {
                match events.recv().await {
                    Delivery::ResyncRequired { .. } => break,
                    Delivery::Closed(reason) => {
                        panic!("{version}: session closed before respawn resync: {reason:?}")
                    }
                    Delivery::Event(_, _) => {}
                }
            }
        })
        .await
        .unwrap_or_else(|_| panic!("{version}: respawn-pane never triggered ResyncRequired"));
        let respawned = client.snapshot().await.unwrap();
        let pane = &respawned.windows[0].panes[0];
        let seed_text = pane
            .seed_rows
            .iter()
            .map(|row| String::from_utf8_lossy(row))
            .collect::<Vec<_>>()
            .join("\n");
        assert!(
            !seed_text.contains("READY") && !seed_text.contains("DONE"),
            "{version}: respawn seed retained pre-respawn text: {seed_text:?}"
        );
        assert_eq!(
            pane.cursor
                .map(|c| (c.visible, c.application_cursor, c.application_keypad)),
            Some((true, false, false)),
            "{version}: respawned pane should reset cursor/keypad modes"
        );
        assert_eq!(
            pane.bracketed_paste,
            if version == "3.8" { Some(false) } else { None },
            "{version}: respawned pane should reset bracketed_paste"
        );
        // The respawn capture may run before or after bash writes `RESPAWNED_OK`, so the marker
        // appears either in `seed_rows` or in post-seed `deltas`.
        tokio::time::timeout(Duration::from_secs(5), async {
            loop {
                let snap = client.snapshot().await.unwrap();
                let p = &snap.windows[0].panes[0];
                let mut combined = p
                    .seed_rows
                    .iter()
                    .map(|row| String::from_utf8_lossy(row))
                    .collect::<Vec<_>>()
                    .join("\n");
                combined.push_str(&String::from_utf8_lossy(&p.deltas));
                if combined.contains("RESPAWNED_OK") {
                    break;
                }
                tokio::time::sleep(Duration::from_millis(20)).await;
            }
        })
        .await
        .unwrap_or_else(|_| panic!("{version}: respawned pane never delivered RESPAWNED_OK"));

        // Regression test for upstream tmux/tmux#5498 (fixed in tmux 3.8): `respawn-pane -k`
        // while a control client lags on an actively flooding pane leaves tmux and the control
        // client alive.
        if version == "3.8" {
            client.enable_flow_control(1).await.unwrap();
            command(
                &core,
                &host,
                &[
                    "tmux",
                    "respawn-pane",
                    "-k",
                    "-t",
                    "%0",
                    "bash",
                    "-c",
                    "exec yes 'FLOOD_LINE_0123456789abcdef'",
                ],
            )
            .await;
            tokio::time::sleep(Duration::from_millis(150)).await;
            command(
                &core,
                &host,
                &[
                    "tmux",
                    "respawn-pane",
                    "-k",
                    "-t",
                    "%0",
                    "bash",
                    "-c",
                    "printf 'SURVIVED_5498'; sleep 300",
                ],
            )
            .await;
            wait_text(&core, &host, "SURVIVED_5498").await;
            let survived = client.snapshot().await.unwrap();
            assert_eq!(survived.windows.len(), 1, "control client stayed live");
        }
        core.shutdown().await.unwrap();
    }
}
