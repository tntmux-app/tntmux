//! Live local `tmux -C` round-trip for the framing and layout parsers. No
//! network: it drives a real control-mode session over pipes (byte-for-byte
//! the exec-channel shape; ARCHITECTURE.md, "Testing"). Ignored
//! by a plain `cargo test` as `local tmux:`; CI includes them (local-tmux).
//!
//! tmux hazard rules: dedicated `-L` sockets under a short private
//! `TMUX_TMPDIR` (Unix socket paths have a ~108-byte limit, so never the
//! long per-session scratch dirs), `TMUX` removed from the child env,
//! teardown via `kill-server` on the test's socket only.

use std::io::{Read, Write};
use std::path::PathBuf;
use std::process::{Child, Command, Stdio};
use std::sync::mpsc;
use std::time::{Duration, Instant};

use tntmux_core::control::frame::{Event, FrameParser};
use tntmux_core::control::layout::parse_layout;
use tntmux_testkit::live::poll;

struct Sandbox {
    dir: PathBuf,
    socket: &'static str,
}

impl Sandbox {
    fn new(socket: &'static str) -> Self {
        let dir = std::env::temp_dir().join(format!("tntmux-{}-{socket}", std::process::id()));
        let _ = std::fs::remove_dir_all(&dir);
        std::fs::create_dir_all(&dir).expect("sandbox dir");
        Sandbox { dir, socket }
    }

    fn tmux(&self) -> Command {
        let mut cmd = Command::new("tmux");
        cmd.arg("-L")
            .arg(self.socket)
            .env_remove("TMUX")
            .env("TMUX_TMPDIR", &self.dir);
        cmd
    }
}

impl Drop for Sandbox {
    fn drop(&mut self) {
        let _ = self.tmux().args(["kill-server"]).output();
        let _ = std::fs::remove_dir_all(&self.dir);
    }
}

/// `send-keys -H` hex line typing `text` + Enter into pane 0.0.
fn send_keys_hex(text: &str) -> String {
    let mut line = String::from("send-keys -t live:0.0 -H");
    for b in text.as_bytes() {
        line.push_str(&format!(" {b:02x}"));
    }
    line.push_str(" 0d\n");
    line
}

/// Watchdog: if the control client hasn't exited in `limit`, stop the
/// server with `kill-server` so the reader can't hang the test run
/// forever.
fn watchdog(sandbox: &Sandbox, child: &mut Child, limit: Duration) -> bool {
    if poll(limit, || child.try_wait().expect("try_wait")).is_some() {
        return true;
    }
    let _ = sandbox.tmux().args(["kill-server"]).output();
    let _ = poll(Duration::from_millis(200), || {
        child.try_wait().expect("try_wait")
    });
    let _ = child.kill();
    false
}

/// The control stream as it arrives: the reader thread's chunks, parsed.
struct Stream {
    chunks: mpsc::Receiver<Vec<u8>>,
    parser: FrameParser,
    events: Vec<Event>,
}

impl Stream {
    /// Reads the stream until an event `matches`, for at most 10 s.
    fn wait_for(&mut self, what: &str, matches: impl Fn(&Event) -> bool) {
        let deadline = Instant::now() + Duration::from_secs(10);
        while !self.events.iter().any(&matches) {
            let left = deadline.saturating_duration_since(Instant::now());
            match self.chunks.recv_timeout(left) {
                Ok(chunk) => self.events.extend(self.parser.feed(&chunk)),
                Err(error) => panic!("no {what} in the control stream: {error}"),
            }
        }
    }

    /// Every event, once tmux has closed the stream.
    fn finish(mut self) -> Vec<Event> {
        for chunk in self.chunks.iter() {
            self.events.extend(self.parser.feed(&chunk));
        }
        self.events.extend(self.parser.finish());
        self.events
    }
}

/// The pane's output from `printf`, its CR, backslash, and TAB intact.
const ESCAPED: &[u8] = b"X c:\r b:\\ t:\t>";

#[test]
#[ignore = "local tmux: needs tmux on PATH; run with --include-ignored"]
fn live_control_stream_parses_clean_end_to_end() {
    let sandbox = Sandbox::new("control-live");

    let mut child = sandbox
        .tmux()
        .args(["-C", "new-session", "-s", "live"])
        .stdin(Stdio::piped())
        .stdout(Stdio::piped())
        .stderr(Stdio::piped())
        .spawn()
        .expect("spawn tmux -C");

    let mut stdin = child.stdin.take().expect("stdin");
    let mut stdout = child.stdout.take().expect("stdout");

    // Reader drains concurrently so tmux can't block on a full pipe. The
    // test reads as it waits, and the few lines after `kill-server` fit in the
    // room the channel has.
    let (chunks_tx, chunks) = mpsc::sync_channel(64);
    let reader = std::thread::spawn(move || {
        let mut buf = [0u8; 4096];
        loop {
            match stdout.read(&mut buf) {
                Ok(0) => break,
                Ok(n) => {
                    if chunks_tx.send(buf[..n].to_vec()).is_err() {
                        break;
                    }
                }
                Err(error) if error.kind() == std::io::ErrorKind::Interrupted => continue,
                Err(_) => break,
            }
        }
    });
    let mut stream = Stream {
        chunks,
        parser: FrameParser::new(),
        events: Vec::new(),
    };

    let mut drive = move |cmd: &str| {
        stdin.write_all(cmd.as_bytes()).expect("write command");
        stdin.flush().expect("flush");
    };
    stream.wait_for("shell prompt", |event| {
        matches!(event, Event::Output { .. })
    });
    drive("list-sessions\n");
    stream.wait_for(
        "list-sessions reply",
        |event| matches!(event, Event::Reply(r) if r.body.iter().any(|l| l.starts_with(b"live:"))),
    );
    drive("not-a-real-command\n");
    stream.wait_for(
        "%error reply",
        |event| matches!(event, Event::Reply(r) if r.error),
    );
    // Raw ESC/CR/backslash/TAB out of the pane, via printf so the
    // bytes come from the program, not the test's `send-keys -H` encoding.
    drive(&send_keys_hex(r"printf '<e:\033[1mX c:\015 b:\\ t:\011>'"));
    stream.wait_for("printf output", |event| {
        matches!(event, Event::Output { data, .. }
            if data.windows(ESCAPED.len()).any(|w| w == ESCAPED))
    });
    drive("split-window -h -t live:0\n");
    stream.wait_for("two-pane layout", |event| {
        matches!(event, Event::LayoutChange { layout, .. }
            if parse_layout(layout).is_ok_and(|parsed| parsed.panes().len() == 2))
    });
    drive("kill-server\n");
    drop(drive); // closes stdin

    assert!(
        watchdog(&sandbox, &mut child, Duration::from_secs(30)),
        "tmux -C did not exit; killed by watchdog"
    );
    let events = stream.finish();
    reader.join().expect("reader thread");
    assert!(!events.is_empty(), "no control output captured");

    let mut ok_replies = 0;
    let mut error_replies = 0;
    let mut listed_live = false;
    let mut escaped_round_trip = false;
    let mut layout_panes = 0;
    for event in &events {
        match event {
            Event::Malformed { line, why } => {
                panic!("Malformed ({why}): {:?}", String::from_utf8_lossy(line))
            }
            Event::Reply(r) => {
                if r.error {
                    error_replies += 1;
                } else {
                    ok_replies += 1;
                }
                if r.body.iter().any(|l| l.starts_with(b"live:")) {
                    listed_live = true;
                }
            }
            Event::Output { data, .. } => {
                if data.windows(ESCAPED.len()).any(|w| w == ESCAPED) {
                    escaped_round_trip = true;
                }
            }
            Event::LayoutChange { layout, .. } => {
                layout_panes = parse_layout(layout).expect("layout parses").panes().len();
            }
            _ => {}
        }
    }

    assert!(ok_replies >= 2, "wanted ≥2 ok replies, got {ok_replies}");
    assert_eq!(error_replies, 1, "exactly one %error reply");
    assert!(listed_live, "list-sessions body missing the live session");
    assert!(escaped_round_trip, "ESC/CR/\\/TAB did not round-trip");
    assert_eq!(layout_panes, 2, "%layout-change after split shows 2 panes");
    assert_eq!(
        events.last(),
        Some(&Event::Exit { reason: None }),
        "stream must end with %exit"
    );
}

/// Live cross-check: every preset layout applied to a
/// real 5-pane window parses to exactly `list-panes` geometry.
#[test]
#[ignore = "local tmux: needs tmux on PATH; run with --include-ignored"]
fn live_layouts_cross_check_against_list_panes() {
    let sandbox = Sandbox::new("control-layout");

    let run = |args: &[&str]| {
        let out = sandbox.tmux().args(args).output().expect("tmux");
        assert!(
            out.status.success(),
            "tmux {args:?}: {}",
            String::from_utf8_lossy(&out.stderr)
        );
        String::from_utf8(out.stdout).expect("utf8")
    };

    run(&["new-session", "-d", "-s", "lay", "-x", "173", "-y", "43"]);
    for _ in 0..4 {
        run(&["split-window", "-t", "lay:0"]);
        run(&["select-layout", "-t", "lay:0", "tiled"]);
    }

    for preset in [
        "even-horizontal",
        "even-vertical",
        "main-horizontal",
        "main-vertical",
        "tiled",
    ] {
        run(&["select-layout", "-t", "lay:0", preset]);
        let layout = run(&["display-message", "-p", "-t", "lay:0", "#{window_layout}"]);
        let truth = run(&[
            "list-panes",
            "-t",
            "lay:0",
            "-F",
            "#{pane_id},#{pane_left},#{pane_top},#{pane_width},#{pane_height}",
        ]);

        let parsed = parse_layout(layout.trim()).unwrap_or_else(|e| panic!("{preset}: {e}"));
        let mut got: Vec<String> = parsed
            .panes()
            .iter()
            .map(|(id, g)| format!("%{},{},{},{},{}", id.0, g.x, g.y, g.w, g.h))
            .collect();
        got.sort();
        let mut want: Vec<String> = truth.lines().map(str::to_owned).collect();
        want.sort();
        assert_eq!(got, want, "{preset}: parsed tree != list-panes");
    }
}
