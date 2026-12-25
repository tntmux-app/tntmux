//! Session/window listing and explicit creation against a real local
//! tmux through the same argv quoting the SSH transports use. Each test
//! owns a private socket and `TMUX_TMPDIR`; hostile names prove that
//! neither the shell nor tmux format expansion rewrites user text.

mod ops_support;

use std::path::PathBuf;
use std::process::Command;

use ops_support::HOSTILE;
use tntmux_core::client::CoreError;
use tntmux_core::control::frame::SessionId;
use tntmux_core::ops::{self, SessionIdentity};
use tntmux_core::transport::{ExecOutput, remote_command};

struct Sandbox {
    dir: PathBuf,
    socket: &'static str,
}

impl Sandbox {
    fn new(socket: &'static str) -> Self {
        let dir = std::env::temp_dir().join(format!("tntmux-ops-{}-{socket}", std::process::id()));
        let _ = std::fs::remove_dir_all(&dir);
        std::fs::create_dir_all(&dir).expect("sandbox dir");
        Sandbox { dir, socket }
    }

    fn tmux_command(&self) -> Command {
        let mut command = Command::new("tmux");
        command
            .args(["-L", self.socket])
            .env_remove("TMUX")
            .env("TMUX_TMPDIR", &self.dir);
        command
    }

    /// The remote side of an exec channel: one shell command line, exactly as ssh sends it.
    async fn exec(&self, argv: Vec<String>) -> Result<ExecOutput, CoreError> {
        let output = Command::new("sh")
            .arg("-c")
            .arg(remote_command(&argv))
            .env_remove("TMUX")
            .env("TMUX_TMPDIR", &self.dir)
            .output()
            .expect("run sh");
        Ok(ExecOutput {
            exit_code: output.status.code(),
            stdout: output.stdout,
            stderr: output.stderr,
        })
    }
}

impl Drop for Sandbox {
    fn drop(&mut self) {
        let _ = Command::new("tmux")
            .args(["-L", self.socket, "kill-server"])
            .env_remove("TMUX")
            .env("TMUX_TMPDIR", &self.dir)
            .output();
        let _ = std::fs::remove_dir_all(&self.dir);
    }
}

#[tokio::test]
#[ignore = "local tmux: needs tmux on PATH; run with --include-ignored"]
async fn created_sessions_and_windows_list_by_literal_name_in_one_generation() {
    let sandbox = Sandbox::new("ops-create");
    let exec = async |argv| sandbox.exec(argv).await;
    let socket = Some(sandbox.socket);

    assert!(
        ops::list_session_windows(&exec, socket)
            .await
            .unwrap()
            .is_empty()
    );

    let first = ops::new_session(&exec, socket, HOSTILE).await.unwrap();
    let second = ops::new_session(&exec, socket, "a b").await.unwrap();
    assert_eq!(first.identity.server_pid, second.identity.server_pid);
    assert!(matches!(
        ops::new_session(&exec, socket, "a b").await,
        Err(CoreError::Remote { .. })
    ));
    // A user hook printing after the -P row must not hide the created window.
    let hook = sandbox
        .tmux_command()
        .args([
            "set-hook",
            "-g",
            "after-new-window",
            "display-message -p hooked",
        ])
        .output()
        .unwrap();
    assert!(hook.status.success());

    let window = ops::new_window(
        &exec,
        socket,
        first.session,
        first.identity,
        Some("logs #{x}"),
    )
    .await
    .unwrap();
    assert_eq!(window.session, first.session);
    let unnamed = ops::new_window(&exec, socket, first.session, first.identity, None)
        .await
        .unwrap();

    // tmux keeps a raw newline in a name given at creation; listing still works.
    let newline = sandbox
        .tmux_command()
        .args(["new-window", "-d", "-t", "a b:", "-n", "two\nlines"])
        .output()
        .unwrap();
    assert!(newline.status.success());
    let listed = ops::list_session_windows(&exec, socket).await.unwrap();
    let hostile = listed
        .iter()
        .find(|entry| entry.session.id == first.session)
        .unwrap();
    assert_eq!(hostile.session.name, HOSTILE.as_bytes());
    assert_eq!(hostile.session.identity, first.identity);
    let ids: Vec<_> = hostile.windows.iter().map(|w| w.id).collect();
    assert_eq!(ids, [first.window, window.window, unnamed.window]);
    assert_eq!(hostile.windows[1].name, b"logs #{x}");
    assert_eq!(hostile.windows[1].index, window.index);
    // -d leaves the session's current window alone.
    assert!(hostile.windows[0].active && !hostile.windows[1].active);
    let other = listed
        .iter()
        .find(|entry| entry.session.id == second.session)
        .unwrap();
    assert_eq!(other.session.name, b"a b");
    assert_eq!(other.windows.len(), 2);
    assert_eq!(other.windows[1].name, b"two");
    assert!(!sandbox.dir.join("pwned").exists());
    assert!(!std::path::Path::new("pwned").exists());
}

#[tokio::test]
#[ignore = "local tmux: needs tmux on PATH; run with --include-ignored"]
async fn other_clients_list_usable_sizes_without_our_ignore_size_clients() {
    use std::process::Stdio;
    let sandbox = Sandbox::new("ops-clients");
    let exec = async |argv| sandbox.exec(argv).await;
    let socket = Some(sandbox.socket);
    for args in [
        &["new-session", "-d", "-s", "work", "-x", "80", "-y", "24"][..],
        &["set", "-g", "status", "2"],
    ] {
        assert!(
            sandbox
                .tmux_command()
                .args(args)
                .status()
                .unwrap()
                .success()
        );
    }
    let identity = ops::list_session_windows(&exec, socket).await.unwrap()[0]
        .session
        .identity;
    let attach = |extra: &[&str]| {
        sandbox
            .tmux_command()
            .args(["-C", "attach"])
            .args(extra)
            .args(["-t", "work"])
            .stdin(Stdio::piped())
            .stdout(Stdio::null())
            .spawn()
            .unwrap()
    };
    // A control client like TNTmux's never drives sizes. One like iTerm2 publishes 120x40, but
    // tmux reports no height for control clients, so it cannot be matched either.
    let mut ours = attach(&["-f", "ignore-size"]);
    let mut other = attach(&[]);
    std::io::Write::write_all(other.stdin.as_mut().unwrap(), b"refresh-client -C 120x40\n")
        .unwrap();
    // A terminal in a 100x30 pty: two status lines leave 28 rows.
    let mut terminal = Command::new("script")
        .args([
            "-qfc",
            &format!(
                "stty cols 100 rows 30; exec tmux -L {} attach -t work",
                sandbox.socket
            ),
            "/dev/null",
        ])
        .env_remove("TMUX")
        // A terminal names its type; tmux won't attach without one. A CI runner's service
        // may set no TERM, so the test sets its own.
        .env("TERM", "xterm-256color")
        .env("TMUX_TMPDIR", &sandbox.dir)
        .stdin(Stdio::piped())
        .stdout(Stdio::null())
        .spawn()
        .unwrap();
    let mut sizes = Vec::new();
    for _ in 0..100 {
        sizes = ops::list_other_client_sizes(
            &exec,
            socket,
            identity.server_pid,
            identity.server_started,
        )
        .await
        .unwrap();
        if !sizes.is_empty() {
            break;
        }
        tokio::time::sleep(std::time::Duration::from_millis(50)).await;
    }
    let mut found: Vec<(u32, u32)> = sizes.iter().map(|size| (size.columns, size.rows)).collect();
    found.sort_unstable();
    assert_eq!(found, [(100, 28)], "{sizes:?}");
    assert!(matches!(
        ops::list_other_client_sizes(
            &exec,
            socket,
            identity.server_pid + 1,
            identity.server_started
        )
        .await,
        Err(CoreError::TargetChanged)
    ));
    for child in [&mut ours, &mut other, &mut terminal] {
        let _ = child.kill();
        let _ = child.wait();
    }
}

#[tokio::test]
#[ignore = "local tmux: needs tmux on PATH; run with --include-ignored"]
async fn window_for_a_stale_generation_is_removed_and_missing_sessions_fail() {
    let sandbox = Sandbox::new("ops-stale");
    let exec = async |argv| sandbox.exec(argv).await;
    let socket = Some(sandbox.socket);
    let created = ops::new_session(&exec, socket, "main").await.unwrap();
    let stale = SessionIdentity {
        session_created: created.identity.session_created + 1,
        ..created.identity
    };
    assert!(matches!(
        ops::new_window(&exec, socket, created.session, stale, Some("ghost")).await,
        Err(CoreError::TargetChanged)
    ));
    let listed = ops::list_session_windows(&exec, socket).await.unwrap();
    assert_eq!(listed[0].windows.len(), 1);
    assert!(matches!(
        ops::new_window(
            &exec,
            socket,
            SessionId(created.session.0 + 50),
            created.identity,
            None
        )
        .await,
        Err(CoreError::Remote { .. })
    ));
}
