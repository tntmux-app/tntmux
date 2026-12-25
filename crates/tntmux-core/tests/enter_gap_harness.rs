//! Measures server dispatch of text and CR on every supported tmux while idle and while one
//! busy worker loads the server's CPU. The pane's reader checks byte order and reports the
//! observed gaps. The metadata tests cover live panes, dead panes, and a pane's foreground
//! command and title changing in the same tick.
//!
//! Gated on `TNTMUX_DOCKER_HARNESS=1` (acceptance.yml's transport-openssh step); the image must exist
//! (`scripts/harness/build-image.sh`).
use std::sync::Arc;
use std::time::Duration;
use tntmux_core::client::{CoreClient, Delivery, EventReceiver, SessionEvent};
use tntmux_core::control::frame::PaneId;
use tntmux_core::control::model::{PANE_COMMAND_FORMAT, PaneCommand, PaneMetadata};
use tntmux_core::transport::{Host, OpenSshTransport};
use tntmux_harness::Sshd;

mod enter_gap_support;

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
        "{args:?}: {}",
        String::from_utf8_lossy(&result.stderr)
    );
    String::from_utf8(result.stdout).unwrap()
}

/// Each byte the pane's program reads, with the time it read it (bash's `$EPOCHREALTIME`).
const PROGRAM: &str = "stty raw -echo; : > /tmp/gap-ready; \
    while IFS= read -r -n1 -d '' c; do printf '%s %d\\n' \"$EPOCHREALTIME\" \"'$c\" >> /tmp/gap-keys; done";

#[tokio::test]
#[ignore = "harness: needs Docker and TNTMUX_DOCKER_HARNESS=1; run with --include-ignored"]
async fn a_cr_after_text_waits_its_enter_gap_on_every_tmux() {
    tntmux_harness::require();
    for &version in tntmux_harness::TMUX_VERSIONS {
        let sshd = Sshd::start(version).unwrap();
        let transport = OpenSshTransport::new()
            .unwrap()
            .with_extra_ssh_options(sshd.ssh_option_args());
        let core = CoreClient::new(Arc::new(transport));
        let host = Host {
            name: "127.0.0.1".into(),
            ..Default::default()
        };
        // The tmux server and its panes inherit this CPU, including the busy worker.
        let cpu = command(
            &core,
            &host,
            &[
                "awk",
                "/^Cpus_allowed_list:/ {split($2, cpu, /[,-]/); print cpu[1]}",
                "/proc/self/status",
            ],
        )
        .await;
        command(
            &core,
            &host,
            &[
                "taskset",
                "-c",
                cpu.trim(),
                "tmux",
                "-v",
                "new-session",
                "-d",
                "-s",
                "gap",
                "-x",
                "80",
                "-y",
                "24",
                "bash",
                "-c",
                PROGRAM,
            ],
        )
        .await;
        command(
            &core,
            &host,
            &[
                "sh",
                "-c",
                "for i in $(seq 200); do [ -e /tmp/gap-ready ] && exit 0; sleep 0.05; done; exit 1",
            ],
        )
        .await;
        let (tile, _events) = core
            .open_session(host.clone(), "$0", None, None)
            .await
            .unwrap();
        let pane = tile.snapshot().await.unwrap().windows[0].panes[0].id;
        const SAMPLES: usize = 20;
        let phases = [("idle", SAMPLES), ("loaded", SAMPLES)];
        for (index, (phase, count)) in phases.iter().enumerate() {
            if *phase == "loaded" {
                // The timeout bounds the worker even if the test process stops.
                command(
                    &core,
                    &host,
                    &[
                        "tmux",
                        "new-window",
                        "-d",
                        "-t",
                        "gap:",
                        "-n",
                        "load",
                        "timeout",
                        "30",
                        "sh",
                        "-c",
                        ": > /tmp/load-ready; while :; do :; done",
                    ],
                )
                .await;
                command(&core, &host, &[
                    "sh", "-c", "for i in $(seq 100); do [ -e /tmp/load-ready ] && exit 0; sleep 0.05; done; exit 1",
                ]).await;
            }
            tokio::time::timeout(Duration::from_secs(20), async {
                for _ in 0..*count {
                    tile.send_bytes(pane, b"hi\r".to_vec(), Duration::from_millis(50)).await.unwrap();
                }
                // The final CR has reached the pane before the test changes the load.
                command(&core, &host, &[
                    "sh", "-c", &format!(
                        "for i in $(seq 200); do [ \"$(wc -l < /tmp/gap-keys)\" -ge {} ] && exit 0; sleep 0.05; done; exit 1",
                        3 * SAMPLES * (index + 1)),
                ]).await;
            }).await.unwrap_or_else(|_| panic!("tmux {version} {phase}: samples timed out"));
        }
        // This also checks that the worker was still running at the last sample.
        command(&core, &host, &["tmux", "kill-window", "-t", "gap:load"]).await;
        let reads = command(&core, &host, &["cat", "/tmp/gap-keys"]).await;
        // The server log timestamps each dispatch independently of when Bash wakes to read it.
        let writes = command(
            &core,
            &host,
            &[
                "sh",
                "-c",
                "grep -hF ' writing key ' \"$HOME\"/tmux-server-*.log",
            ],
        )
        .await;
        enter_gap_support::assert_enter_gaps(
            pane,
            &writes,
            &reads,
            &phases,
            &format!("tmux {version}"),
        );
        tile.detach();
    }
}

#[tokio::test]
#[ignore = "harness: needs Docker and TNTMUX_DOCKER_HARNESS=1; run with --include-ignored"]
async fn the_pane_command_format_names_no_dead_pane_on_every_tmux() {
    tntmux_harness::require();
    for &version in tntmux_harness::TMUX_VERSIONS {
        let sshd = Sshd::start(version).unwrap();
        let transport = OpenSshTransport::new()
            .unwrap()
            .with_extra_ssh_options(sshd.ssh_option_args());
        let core = CoreClient::new(Arc::new(transport));
        let host = Host {
            name: "127.0.0.1".into(),
            ..Default::default()
        };
        let tmux = |args: &'static [&'static str]| {
            let core = &core;
            let host = &host;
            async move {
                let mut argv = vec!["tmux"];
                argv.extend_from_slice(args);
                command(core, host, &argv).await
            }
        };
        tmux(&[
            "new-session",
            "-d",
            "-s",
            "cmds",
            "-x",
            "80",
            "-y",
            "24",
            "sleep 120",
        ])
        .await;
        tmux(&["set-option", "-g", "remain-on-exit", "on"]).await;
        tmux(&["new-window", "-d", "-t", "cmds:", "sh -c 'exit 0'"]).await;
        let mut dead = String::new();
        for _ in 0..200 {
            dead = tmux(&["display-message", "-p", "-t", "cmds:1", "#{pane_dead}"]).await;
            if dead.trim() == "1" {
                break;
            }
            tokio::time::sleep(Duration::from_millis(50)).await;
        }
        assert_eq!(dead.trim(), "1", "tmux {version}: the pane didn't die");
        let format = |target: &'static str| {
            let core = &core;
            let host = &host;
            async move {
                command(
                    core,
                    host,
                    &[
                        "tmux",
                        "display-message",
                        "-p",
                        "-t",
                        target,
                        PANE_COMMAND_FORMAT,
                    ],
                )
                .await
            }
        };
        let check_format = |actual: &str, prefix: &str, suffix: &str, label: &str| {
            let pid = actual
                .strip_prefix(prefix)
                .and_then(|rest| rest.strip_suffix(suffix))
                .unwrap_or_else(|| panic!("tmux {version}: {label}: unexpected {actual:?}"));
            assert!(
                !pid.is_empty() && pid.bytes().all(|b| b.is_ascii_digit()),
                "tmux {version}: {label}: bad pid in {actual:?}"
            );
        };
        check_format(&format("cmds:0").await, "0;", " sleep\n", "a live pane");
        check_format(&format("cmds:1").await, "0;", " \n", "a dead pane");
        tmux(&["copy-mode", "-t", "cmds:1"]).await;
        check_format(
            &format("cmds:1").await,
            "1:copy-mode;",
            " \n",
            "a mode on a dead pane",
        );
        tmux(&["copy-mode", "-q", "-t", "cmds:1"]).await;
        check_format(
            &format("cmds:1").await,
            "0;",
            " \n",
            "copy-mode -q clears a mode on a dead pane",
        );
    }
}

// The next metadata report for this pane.
async fn report(events: &mut EventReceiver, pane: PaneId) -> PaneMetadata {
    let event = async {
        loop {
            let delivery = events.recv().await;
            if let Delivery::Closed(reason) = delivery {
                panic!("session closed before pane metadata arrived: {reason:?}");
            }
            if let Delivery::Event(event, _) = delivery
                && let SessionEvent::PaneMetadata(metadata) = &event.event
                && matches!(metadata, PaneMetadata::Title { pane: id, .. } | PaneMetadata::Command { pane: id, .. } if *id == pane)
            {
                return metadata.clone();
            }
        }
    };
    tokio::time::timeout(Duration::from_secs(10), event)
        .await
        .expect("a pane metadata report")
}

/// `docs/program-plugins.md`, "Where it plugs in," on every tmux the harness builds: in one tick, a pane's command is
/// reported before its title, though its program set the title before the command became its own (tmux 3.8 moved this
/// code).
#[tokio::test]
#[ignore = "harness: needs Docker and TNTMUX_DOCKER_HARNESS=1; run with --include-ignored"]
async fn a_panes_command_is_reported_before_its_title_on_every_tmux() {
    tntmux_harness::require();
    for &version in tntmux_harness::TMUX_VERSIONS {
        let sshd = Sshd::start(version).unwrap();
        let transport = OpenSshTransport::new()
            .unwrap()
            .with_extra_ssh_options(sshd.ssh_option_args());
        let core = CoreClient::new(Arc::new(transport));
        let host = Host {
            name: "127.0.0.1".into(),
            ..Default::default()
        };
        command(
            &core,
            &host,
            &[
                "tmux",
                "new-session",
                "-d",
                "-s",
                "order",
                "-x",
                "80",
                "-y",
                "24",
                "sleep 120",
            ],
        )
        .await;
        let (tile, mut events) = core
            .open_session(host.clone(), "$0", None, None)
            .await
            .unwrap();
        let pane = tile.snapshot().await.unwrap().windows[0].panes[0].id;
        let target = format!("%{}", pane.0);
        // A tick has just passed once its report arrives: the next is about a second away.
        command(
            &core,
            &host,
            &["tmux", "select-pane", "-t", &target, "-T", "tick"],
        )
        .await;
        let title = |title: &[u8]| PaneMetadata::Title {
            pane,
            title: title.to_vec(),
        };
        while report(&mut events, pane).await != title(b"tick") {}
        command(
            &core,
            &host,
            &[
                "tmux",
                "respawn-pane",
                "-k",
                "-t",
                &target,
                "printf '\\033]2;fresh\\033\\\\'; exec cat",
            ],
        )
        .await;
        let mut reports = Vec::new();
        while !reports.contains(&title(b"fresh")) {
            reports.push(report(&mut events, pane).await);
        }
        let title = reports.len() - 1;
        assert!(
            title > 0
                && reports[title - 1]
                    == PaneMetadata::Command {
                        pane,
                        command: PaneCommand {
                            command: "cat".into(),
                            in_mode: false,
                            mode: None,
                        }
                    },
            "tmux {version}: {reports:?}"
        );
        tile.detach();
    }
}
