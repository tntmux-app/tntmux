//! Live local `tmux -C` tests for the session model + seed and the
//! input encoding, with no network. Ignored by a plain `cargo test` as
//! `local tmux:`; CI includes them (local-tmux).
//!
//! tmux hazard rules: dedicated `-L` sockets under a short private
//! `TMUX_TMPDIR` (Unix socket paths cap at ~108 bytes), `TMUX` removed
//! from the child env, teardown via `kill-server` on the test's socket
//! only.

use std::io::{Read, Write};
use std::path::PathBuf;
use std::process::{Child, Command, Stdio};
use std::sync::mpsc;
use std::time::{Duration, Instant};

use tntmux_core::control::frame::{Event, FrameParser, PaneId};
use tntmux_core::control::input::{encode_keys, encode_paste};
use tntmux_core::control::model::{
    Issue, MAX_PANE_DELTA_BYTES, ModelChange, PANE_COMMAND_FORMAT, PANE_COMMAND_SUBSCRIPTION,
    PaneCommand, PaneMetadata, SNAPSHOT_RECAPTURE_BYTES, SessionClient, SessionModel,
};
use tntmux_testkit::live::{eventually, poll};
use tntmux_testkit::terminal::text_lines;

mod enter_gap_support;

const STEP: Duration = Duration::from_millis(50);
const LIMIT: Duration = Duration::from_secs(20);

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

    fn run(&self, args: &[&str]) -> String {
        let out = self.tmux().args(args).output().expect("tmux");
        assert!(
            out.status.success(),
            "tmux {args:?}: {}",
            String::from_utf8_lossy(&out.stderr)
        );
        String::from_utf8(out.stdout).expect("utf8")
    }

    fn wait_until(&self, what: &str, mut f: impl FnMut() -> bool) {
        eventually(what, LIMIT, || f().then_some(()));
    }
}

impl Drop for Sandbox {
    fn drop(&mut self) {
        let _ = self.tmux().args(["kill-server"]).output();
        let _ = std::fs::remove_dir_all(&self.dir);
    }
}

/// A live `tmux -C attach` connection: writer on stdin, reader thread
/// parsing stdout into events on a channel.
struct Control {
    child: Child,
    stdin: std::process::ChildStdin,
    events: mpsc::Receiver<Event>,
}

impl Control {
    fn attach(sandbox: &Sandbox, session: &str) -> Self {
        let mut child = sandbox
            .tmux()
            .args(["-C", "attach-session", "-t", session])
            .stdin(Stdio::piped())
            .stdout(Stdio::piped())
            .stderr(Stdio::null())
            .spawn()
            .expect("spawn tmux -C attach");
        let stdin = child.stdin.take().expect("stdin");
        let mut stdout = child.stdout.take().expect("stdout");
        #[expect(
            clippy::disallowed_methods,
            reason = "the reader must never stall the tmux client: back-pressure would reach tmux's own flow control, which these tests observe"
        )]
        let (tx, events) = mpsc::channel();
        std::thread::spawn(move || {
            let mut parser = FrameParser::new();
            let mut buf = [0u8; 4096];
            loop {
                match stdout.read(&mut buf) {
                    Ok(0) | Err(_) => break,
                    Ok(n) => {
                        for event in parser.feed(&buf[..n]) {
                            if tx.send(event).is_err() {
                                return;
                            }
                        }
                    }
                }
            }
            for event in parser.finish() {
                let _ = tx.send(event);
            }
        });
        let control = Control {
            child,
            stdin,
            events,
        };
        // The stream opens with one reply for the attach command
        // itself (plus %session-changed and friends); drain up to and
        // including that reply so the model's queue starts at zero.
        let start = Instant::now();
        loop {
            assert!(start.elapsed() < LIMIT, "no attach reply");
            match control.events.recv_timeout(LIMIT) {
                Ok(Event::Reply(_)) => break,
                Ok(_) => continue,
                Err(e) => panic!("attach stream closed: {e}"),
            }
        }
        control
    }

    /// Write command lines. `SessionClient` output arrives
    /// newline-terminated (via `CommandQueue::send`); `encode_keys`/
    /// `encode_paste` return bare commands, so this method ends each with
    /// a newline.
    fn write_all(&mut self, commands: &[String]) {
        for cmd in commands {
            self.stdin.write_all(cmd.as_bytes()).expect("write command");
            if !cmd.ends_with('\n') {
                self.stdin.write_all(b"\n").expect("write newline");
            }
        }
        self.stdin.flush().expect("flush");
    }

    /// Suspend or resume the control client itself. Unlike pausing only the
    /// pipe-reader thread, this deterministically stops the client from
    /// draining tmux's control socket, which is the backlog `pause-after`
    /// actually measures.
    fn signal(&self, signal: &str) {
        let pid = self.child.id().to_string();
        let status = Command::new("kill")
            .args([signal, pid.as_str()])
            .status()
            .expect("signal control client");
        assert!(status.success(), "kill {signal} {pid} failed");
    }

    /// Feed events into `client` (writing any follow-up commands)
    /// until `done(client)` or timeout. Returns every follow-up
    /// command the client asked to send while pumping.
    fn pump(
        &mut self,
        client: &mut SessionClient,
        what: &str,
        done: impl Fn(&SessionClient) -> bool,
    ) -> Vec<String> {
        self.pump_observing(client, what, &mut (), |_, _| {}, |client, ()| done(client))
    }

    /// Observe wire events without retaining their values in the session model.
    fn pump_observing<S>(
        &mut self,
        client: &mut SessionClient,
        what: &str,
        observed: &mut S,
        mut observe: impl FnMut(&mut S, &Event),
        done: impl Fn(&SessionClient, &S) -> bool,
    ) -> Vec<String> {
        let mut written = Vec::new();
        let start = Instant::now();
        while !done(client, observed) {
            assert!(start.elapsed() < LIMIT, "timed out pumping until {what}");
            match self.events.recv_timeout(STEP) {
                Ok(event) => {
                    observe(observed, &event);
                    let follow_ups = client.handle_event_with_changes(event).0;
                    self.write_all(&follow_ups);
                    written.extend(follow_ups);
                }
                Err(mpsc::RecvTimeoutError::Timeout) => continue,
                Err(mpsc::RecvTimeoutError::Disconnected) => {
                    panic!("control stream closed while pumping until {what}")
                }
            }
        }
        written
    }

    /// [`Self::pump`], also keeping each model change in the order tmux's events brought them.
    fn pump_changes(
        &mut self,
        client: &mut SessionClient,
        what: &str,
        done: impl Fn(&SessionClient) -> bool,
    ) -> Vec<ModelChange> {
        let mut changes = Vec::new();
        let start = Instant::now();
        while !done(client) {
            assert!(start.elapsed() < LIMIT, "timed out pumping until {what}");
            match self.events.recv_timeout(STEP) {
                Ok(event) => {
                    let (follow_ups, more) = client.handle_event_with_changes(event);
                    self.write_all(&follow_ups);
                    changes.extend(more);
                }
                Err(mpsc::RecvTimeoutError::Timeout) => continue,
                Err(mpsc::RecvTimeoutError::Disconnected) => {
                    panic!("control stream closed while pumping until {what}")
                }
            }
        }
        changes
    }

    /// Detach cleanly and wait for the client process to exit.
    fn detach(mut self) {
        let _ = self.stdin.write_all(b"detach-client\n");
        let _ = self.stdin.flush();
        if poll(LIMIT, || self.child.try_wait().expect("try_wait")).is_none() {
            let _ = self.child.kill();
        }
    }
}

impl Drop for Control {
    fn drop(&mut self) {
        let _ = self.child.kill();
        let _ = self.child.wait();
    }
}

fn seed(control: &mut Control, client: &mut SessionClient) {
    let commands = client.start_seed();
    control.write_all(&commands);
    control.pump(client, "seed complete", SessionClient::seed_complete);
}

fn lines(text: &str) -> Vec<Vec<u8>> {
    let mut out: Vec<Vec<u8>> = text.lines().map(|l| l.as_bytes().to_vec()).collect();
    // capture-pane output may carry the blank rows below the cursor;
    // text_lines() trims them, so trim here too.
    while out.last().is_some_and(|l| l.is_empty()) {
        out.pop();
    }
    out
}

/// Pre-populated content arrives via the capture seed
/// (not deltas); appended output after the seed lands as deltas and
/// `text_lines()` matches a fresh `capture-pane` exactly; and
/// re-running the seed twice yields identical models (reconnect).
#[test]
#[ignore = "local tmux: needs tmux on PATH; run with --include-ignored"]
fn seed_deltas_and_reseed_match_capture_pane() {
    let sandbox = Sandbox::new("seed-deltas");
    // Controlled sink pane: known content before attach, no echo, no
    // prompt noise; cursor parked at the end of "MARK>" so deltas
    // continue that line (the text projection). No
    // trailing space in the marker: `capture-pane` trims line ends.
    sandbox.run(&[
        "new-session",
        "-d",
        "-s",
        "live",
        "-x",
        "80",
        "-y",
        "24",
        "sh -c 'stty -echo; printf \"seedA\\nseedB\\nMARK>\"; exec cat'",
    ]);
    sandbox.wait_until("pane content ready", || {
        sandbox
            .run(&["capture-pane", "-p", "-t", "live:0.0"])
            .contains("MARK>")
    });

    let mut control = Control::attach(&sandbox, "live");
    let mut client = SessionClient::new(200);
    seed(&mut control, &mut client);

    let pane = *client
        .model()
        .panes
        .keys()
        .next()
        .expect("one pane in the model");
    let content = &client.model().panes[&pane].content;
    let mut seed_lines = content.seed.clone();
    while seed_lines.last().is_some_and(|l| l.is_empty()) {
        seed_lines.pop();
    }
    assert_eq!(
        seed_lines,
        vec![b"seedA".to_vec(), b"seedB".to_vec(), b"MARK>".to_vec()],
        "pre-populated lines must arrive via the capture seed"
    );
    assert!(
        content.deltas.is_empty(),
        "nothing typed yet — deltas must be empty: {:?}",
        String::from_utf8_lossy(&content.deltas)
    );

    // Append-only workload AFTER seeding: cat writes what the test types.
    control.write_all(&encode_keys(pane, b"hello\nworld\n"));
    control.pump(&mut client, "deltas to land", |c| {
        text_lines(
            &c.model().panes[&pane].content.seed,
            &c.model().panes[&pane].content.deltas,
        )
        .contains(&b"world".to_vec())
    });

    // The seed + delta model matches capture-pane.
    let capture = sandbox.run(&[
        "capture-pane",
        "-p",
        "-e",
        "-J",
        "-S",
        "-200",
        "-t",
        "live:0.0",
    ]);
    assert_eq!(
        text_lines(
            &client.model().panes[&pane].content.seed,
            &client.model().panes[&pane].content.deltas
        ),
        lines(&capture),
        "model (seed+deltas) diverged from capture-pane"
    );

    // Reconnect path: re-seed twice on a fresh connection, which gives
    // identical models, and the once-delta content is now inside the seed.
    control.detach();
    let mut control = Control::attach(&sandbox, "live");
    client.reset();
    seed(&mut control, &mut client);
    let first = client.model().clone();
    client.reset();
    seed(&mut control, &mut client);
    // This client sizes itself, so list-windows doesn't ask for the visible layout (the seed leaves it
    // None) while a late %layout-change carries it: whichever lands last wins. Unzoomed, the visible
    // layout is the layout, so treat that as None; a zoomed difference still fails. (A known limitation:
    // client-sizing mode drops a zoomed window's visible layout on a re-seed.)
    let seeded = |model: &SessionModel| {
        let mut model = model.clone();
        for window in model.windows.values_mut() {
            if window.visible_layout == window.layout {
                window.visible_layout = None;
            }
        }
        model
    };
    assert_eq!(
        seeded(client.model()),
        seeded(&first),
        "re-seed must be deterministic"
    );
    assert_eq!(
        text_lines(
            &first.panes[&pane].content.seed,
            &first.panes[&pane].content.deltas
        ),
        lines(&capture),
        "re-seeded model must match the same capture"
    );
    assert!(
        first.panes[&pane]
            .content
            .seed
            .contains(&b"MARK>hello".to_vec()),
        "former deltas now inside the seed: {:?}",
        first.panes[&pane].content.seed
    );
}

/// A snapshot re-captures a pane whose delta log outgrew its seed: the model
/// restarts from that capture while output keeps flowing, and converges to
/// capture-pane truth with a short log.
#[test]
#[ignore = "local tmux: needs tmux on PATH; run with --include-ignored"]
fn snapshot_compaction_recaptures_a_long_log_while_output_flows() {
    let sandbox = Sandbox::new("compaction");
    sandbox.run(&[
        "new-session",
        "-d",
        "-s",
        "live",
        "-x",
        "80",
        "-y",
        "24",
        "sh -c 'stty -echo; echo ready; while read n; do seq 1 \"$n\"; done'",
    ]);
    sandbox.wait_until("echo off", || {
        sandbox
            .run(&["capture-pane", "-p", "-t", "live:0.0"])
            .contains("ready")
    });
    let mut control = Control::attach(&sandbox, "live");
    let mut client = SessionClient::new(50);
    seed(&mut control, &mut client);
    let pane = *client.model().panes.keys().next().expect("one pane");
    let last_line = |c: &SessionClient, want: &[u8]| {
        text_lines(
            &c.model().panes[&pane].content.seed,
            &c.model().panes[&pane].content.deltas,
        )
        .last()
        .map(Vec::as_slice)
            == Some(want)
    };

    // 20,000 lines is about 106 KiB, longer than a 50-line seed and the floor.
    control.write_all(&encode_keys(pane, b"20000\n"));
    control.pump(&mut client, "the long output", |c| last_line(c, b"20000"));
    let logged = client.model().panes[&pane].content.deltas.len();
    assert!(logged > SNAPSHOT_RECAPTURE_BYTES, "logged {logged} bytes");

    let commands = client.compact_for_snapshot(None);
    assert_eq!(commands.len(), 1, "{commands:?}");
    control.write_all(&commands);
    // More output races the capture in flight: it lands in the fresh seed or,
    // if it comes later, in the restarted log. (`text_lines` would join it to
    // the capture's last line, so check the parts.)
    control.write_all(&encode_keys(pane, b"3\n"));
    control.pump(&mut client, "the fresh capture and later output", |c| {
        let content = &c.model().panes[&pane].content;
        let mut seed = content.seed.clone();
        while seed.last().is_some_and(|line| line.is_empty()) {
            seed.pop();
        }
        c.seed_complete()
            && (content.deltas == b"1\r\n2\r\n3\r\n"
                || content.deltas.is_empty()
                    && seed.ends_with(&[b"1".to_vec(), b"2".to_vec(), b"3".to_vec()]))
    });
    let seed = &client.model().panes[&pane].content.seed;
    assert!(
        seed.len() <= 50 + 24,
        "a capture of the seed depth: {} lines",
        seed.len()
    );
    assert!(seed.contains(&b"20000".to_vec()) && seed.contains(&b"19990".to_vec()));
    assert!(client.compact_for_snapshot(None).is_empty());
    // The keys went around the model's queue, so only their replies are unmatched.
    let issues = client.drain_issues();
    assert!(
        issues
            .iter()
            .all(|issue| matches!(issue, Issue::OrphanReply)),
        "{issues:?}"
    );
}

/// Structure churn driven by an out-of-band client (`split-window`,
/// `new-window`, `rename-window`, `kill-pane`, and `move-window`)
/// converges to `list-windows`/`list-panes` truth, windows in tmux's
/// index order.
#[test]
#[ignore = "local tmux: needs tmux on PATH; run with --include-ignored"]
fn structure_churn_converges_to_list_truth() {
    let sandbox = Sandbox::new("structure-churn");
    sandbox.run(&["new-session", "-d", "-s", "live", "-x", "120", "-y", "40"]);

    let mut control = Control::attach(&sandbox, "live");
    let mut client = SessionClient::new(50);
    seed(&mut control, &mut client);

    sandbox.run(&["split-window", "-h", "-t", "live:0"]);
    sandbox.run(&["split-window", "-v", "-t", "live:0"]);
    sandbox.run(&["new-window", "-t", "live", "-n", "second window"]);
    sandbox.run(&["rename-window", "-t", "live:0", "renamed ☃"]);
    sandbox.run(&["kill-pane", "-t", "live:0.1"]);
    // The first window (the lower id) moves after the second.
    sandbox.run(&["move-window", "-s", "live:0", "-t", "live:5"]);

    // Panes as a set: tmux lists them by window index, the model by id.
    let sorted = |lines: String| {
        let mut lines: Vec<&str> = lines.lines().collect();
        lines.sort_unstable();
        lines.join("\n")
    };
    let truth = |sandbox: &Sandbox| {
        let windows = sandbox.run(&[
            "list-windows",
            "-t",
            "live",
            "-F",
            "#{window_id} #{window_index} #{window_name}",
        ]);
        let panes = sandbox.run(&[
            "list-panes",
            "-s",
            "-t",
            "live",
            "-F",
            "#{pane_id} #{window_id}",
        ]);
        (windows, sorted(panes))
    };
    let model_view = |client: &SessionClient| {
        let m = client.model();
        let mut ordered: Vec<_> = m.windows.iter().collect();
        ordered.sort_by_key(|(id, w)| (w.index, **id));
        let windows: String = ordered
            .iter()
            .map(|(id, w)| {
                format!(
                    "@{} {} {}\n",
                    id.0,
                    w.index.expect("listed"),
                    String::from_utf8_lossy(&w.name)
                )
            })
            .collect();
        let panes: String = m
            .panes
            .iter()
            .map(|(id, p)| format!("%{} @{}\n", id.0, p.window.0))
            .collect();
        (windows, sorted(panes))
    };

    let (want_windows, want_panes) = truth(&sandbox);
    control.pump(&mut client, "model to converge", |c| {
        c.seed_complete() && model_view(c) == (want_windows.clone(), want_panes.clone())
    });
    // Redundant with the pump predicate, but leaves a readable diff
    // if the predicate is ever loosened.
    assert_eq!(model_view(&client), truth(&sandbox));
}

/// Byte round-trip through `encode_keys` /
/// `encode_paste` is exact: every octet 0x00–0xff plus a 64 KiB
/// paste lands in a raw-mode sink file byte-for-byte. (tmux drops
/// nothing via `send-keys -H`; this test is the proof.)
#[test]
#[ignore = "local tmux: needs tmux on PATH; run with --include-ignored"]
fn input_round_trip_is_byte_exact() {
    let sandbox = Sandbox::new("input-bytes");
    let sink = sandbox.dir.join("sink");
    sandbox.run(&[
        "new-session",
        "-d",
        "-s",
        "live",
        "-x",
        "80",
        "-y",
        "24",
        &format!(
            "sh -c 'stty raw -echo; exec cat > {}'",
            sink.to_str().expect("utf8 path")
        ),
    ]);
    sandbox.wait_until("sink file to exist", || sink.exists());

    let mut control = Control::attach(&sandbox, "live");
    let mut client = SessionClient::new(50);
    seed(&mut control, &mut client);
    let pane = *client.model().panes.keys().next().expect("one pane");

    // Every octet: printable ASCII, all C0 controls, DEL, UTF-8
    // multibyte. Raw mode passes them all to the sink.
    let mut expected: Vec<u8> = (0..=255u8).collect();
    control.write_all(&encode_keys(pane, &expected.clone()));

    // 64 KiB unbracketed paste (the sink is raw cat, not an app that
    // negotiated bracketed paste; bracketed markers are unit-tested).
    let paste: Vec<u8> = (0..65536u32).map(|i| (i % 251) as u8).collect();
    control.write_all(&encode_paste(pane, &paste, false));
    expected.extend_from_slice(&paste);

    sandbox.wait_until("sink to fill", || {
        std::fs::metadata(&sink).map(|m| m.len()).unwrap_or(0) >= expected.len() as u64
    });
    // One settle step: catch trailing bytes beyond the expected size.
    let _ = poll(Duration::from_millis(200), || {
        let len = std::fs::metadata(&sink).map(|m| m.len()).unwrap_or(0);
        (len > expected.len() as u64).then_some(())
    });
    let got = std::fs::read(&sink).expect("read sink");
    assert_eq!(
        got.len(),
        expected.len(),
        "sink size mismatch (tmux dropped or added bytes)"
    );
    assert_eq!(got, expected, "byte round-trip must be exact");
    drop(control);
}

/// `yes` floods a pane while the consumer stalls —
/// `%pause` arrives, the delta log stays bounded the whole time, and
/// `continue_pane` resumes cleanly (the model re-seeds and converges
/// back to `capture-pane` truth).
#[test]
#[ignore = "local tmux: needs tmux on PATH; run with --include-ignored"]
fn flow_control_pauses_flooded_pane() {
    let sandbox = Sandbox::new("flow-control");
    sandbox.run(&["new-session", "-d", "-s", "live", "-x", "80", "-y", "24"]);

    let mut control = Control::attach(&sandbox, "live");
    let mut client = SessionClient::new(50);
    seed(&mut control, &mut client);
    let pane = *client.model().panes.keys().next().expect("one pane");

    // A zero threshold keeps the live test deterministic across Unix-socket
    // buffer sizes: as soon as any queued pane block ages into a later timer
    // tick, tmux takes the same pause-after path used by nonzero production
    // thresholds.
    let cmds = client.enable_flow_control(0);
    control.write_all(&cmds);
    control.pump(
        &mut client,
        "flow-control reply",
        SessionClient::seed_complete,
    );
    assert!(
        client.drain_issues().is_empty(),
        "tmux rejected pause-after"
    );
    let flags = sandbox.run(&["list-clients", "-F", "#{client_flags}"]);
    assert!(
        flags.lines().any(|line| line.contains("pause-after=0")),
        "control client did not retain pause-after=0: {flags:?}"
    );

    // Flood while the consumer is stalled. Stop the flood (input
    // still works on a paused pane) BEFORE resuming the consumer so
    // the queued backlog is finite. Under load `yes` can start late
    // enough that a single fixed-length flood ends before tmux's
    // pause-after age check trips, so flood in bounded rounds until
    // %pause arrives. While draining, the delta log must stay bounded
    // at every observation point (the overflow path re-seeds rather
    // than growing).
    let mut rounds = 0;
    loop {
        control.signal("-STOP");
        sandbox.run(&["send-keys", "-t", "live:0.0", "yes", "Enter"]);
        #[expect(
            clippy::disallowed_methods,
            reason = "the stopped client must stay stopped past tmux's own pause-after timer, which runs on tmux's clock"
        )]
        std::thread::sleep(Duration::from_millis(2500));
        sandbox.run(&["send-keys", "-t", "live:0.0", "C-c"]);
        control.signal("-CONT");
        // After the pane goes quiet, tmux can strand `%pause` behind a
        // control-client write event that is off. A cheap command on this
        // client is the known nudge (tmux's control.c) that makes the
        // pending notification writable again: re-issuing the threshold.
        let nudge = client.enable_flow_control(0);
        control.write_all(&nudge);

        let round = Instant::now();
        control.pump(&mut client, "%pause (this flood round)", |c| {
            let state = &c.model().panes[&pane];
            assert!(
                state.content.deltas.len() <= MAX_PANE_DELTA_BYTES,
                "delta log exceeded the bound while flooded"
            );
            state.paused || round.elapsed() > Duration::from_secs(5)
        });
        if client.model().panes[&pane].paused {
            break;
        }
        rounds += 1;
        assert!(
            rounds < 3,
            "pause-after never tripped across 3 flood rounds"
        );
    }

    // The pane keeps rendering while paused (pause only stops the
    // control-client stream), and the model is a byte-delta log, not a
    // terminal emulator: a re-seed whose capture lands between
    // the interrupt's "^C\r\n" and the prompt repaint leaves the model
    // joining the prompt onto the "^C" line (capture-pane trims the
    // trailing blank row, and a mid-line delta continues the last
    // line). Wait for the screen to quiesce so the re-seed captures a
    // stable pane and no further deltas race it.
    let mut prev = String::new();
    sandbox.wait_until("pane quiet after C-c", || {
        let cur = sandbox.run(&[
            "capture-pane",
            "-p",
            "-e",
            "-J",
            "-S",
            "-50",
            "-t",
            "live:0.0",
        ]);
        let quiet = !cur.is_empty() && cur == prev;
        prev = cur;
        quiet
    });

    // Resume: %continue clears the pause flag and re-seeds the pane
    // (tmux discarded output while paused, so a fresh capture is the
    // only honest content).
    // Restore the production-scale threshold before continuing; leaving the
    // deterministic zero threshold active would immediately pause again on
    // the capture/prompt output used for convergence below.
    let mut cmds = client.enable_flow_control(1);
    cmds.extend(client.continue_pane(pane));
    control.write_all(&cmds);
    control.pump(&mut client, "continue + re-seed", |c| {
        c.seed_complete() && !c.model().panes[&pane].paused
    });
    assert!(client.drain_issues().is_empty(), "continue must be clean");

    // Once the pane is quiet, model content converges to capture-pane
    // truth (re-run the capture each step: the shell prompt reappears
    // asynchronously after C-c).
    control.pump(&mut client, "content convergence", |c| {
        c.seed_complete()
            && text_lines(
                &c.model().panes[&pane].content.seed,
                &c.model().panes[&pane].content.deltas,
            ) == lines(&sandbox.run(&[
                "capture-pane",
                "-p",
                "-e",
                "-J",
                "-S",
                "-50",
                "-t",
                "live:0.0",
            ]))
    });
}

#[test]
#[ignore = "local tmux: needs tmux on PATH; run with --include-ignored"]
fn pane_titles_seed_and_change_without_polling_or_reseeding() {
    let sandbox = Sandbox::new("pane-titles");
    sandbox.run(&["new-session", "-d", "-s", "titles", "sleep 120"]);
    // The same authoritative pane title is written by shell OSC sequences and
    // select-pane -T. Literal backslashes/colons and UTF-8 are not shell quoted.
    let title = "shell café ☃ \\015 : literal";
    sandbox.run(&["select-pane", "-t", "titles:0.0", "-T", title]);
    let mut control = Control::attach(&sandbox, "titles");
    let mut client = SessionClient::new(50);
    seed(&mut control, &mut client);
    let pane = *client.model().panes.keys().next().unwrap();
    assert_eq!(client.model().panes[&pane].title, title.as_bytes());
    // tmux rejects ASCII controls before they can become title metadata; the
    // client's line-oriented seed/subscription format therefore preserves
    // framing.
    sandbox.run(&["select-pane", "-t", "titles:0.0", "-T", "bad\tline\nnext\r"]);
    assert_eq!(
        sandbox.run(&["display-message", "-p", "-t", "titles:0.0", "#{pane_title}"]),
        format!("{title}\n")
    );
    let content = client.model().panes[&pane].content.clone();
    for next in ["build λ \\133 : updated", ""] {
        sandbox.run(&["select-pane", "-t", "titles:0.0", "-T", next]);
        let commands = control.pump(&mut client, "changed pane title", |client| {
            client.model().panes[&pane].title == next.as_bytes()
        });
        assert!(
            commands.is_empty(),
            "title changes must be metadata-only: {commands:?}"
        );
        assert_eq!(client.model().panes[&pane].content, content);
        assert!(client.drain_issues().is_empty());
    }
    control.detach();
}

/// Each pane's program (docs/program-plugins.md, "Where it plugs in"): its command arrives with its title, cut to a
/// safe set by the format itself, and copy mode flips its first field, all without polling.
#[test]
#[ignore = "local tmux: needs tmux on PATH; run with --include-ignored"]
fn pane_commands_arrive_sanitised_and_follow_modes_without_polling() {
    let sandbox = Sandbox::new("pane-cmds");
    // A process name that would forge a control-mode line if it were sent as is.
    sandbox.run(&[
        "new-session",
        "-d",
        "-s",
        "cmds",
        "-x",
        "80",
        "-y",
        "24",
        "bash -c \"exec -a $'x\\n%exit; rm' sleep 120\"",
    ]);
    sandbox.run(&["split-window", "-t", "cmds:0", "sleep 120"]);
    let mut control = Control::attach(&sandbox, "cmds");
    let mut client = SessionClient::new(50);
    let commands = client.start_seed();
    control.write_all(&commands);
    let mut reported = std::collections::BTreeSet::new();
    let observe = |reported: &mut std::collections::BTreeSet<String>, event: &Event| {
        if let Event::SubscriptionChanged { name, args, .. } = event
            && name == PANE_COMMAND_SUBSCRIPTION
            && let Some(target) = args.iter().find(|arg| arg.starts_with('%'))
        {
            reported.insert(target.clone());
        }
    };
    control.pump_observing(
        &mut client,
        "seed complete",
        &mut reported,
        observe,
        |client, _| client.seed_complete(),
    );
    let panes: Vec<_> = client.model().panes.keys().copied().collect();
    assert_eq!(panes.len(), 2);
    let command =
        |client: &SessionClient, pane: PaneId| client.model().panes[&pane].command.clone();
    assert!(
        panes
            .iter()
            .all(|pane| command(&client, *pane).is_some_and(|command| !command.in_mode))
    );
    let targets = [format!("%{}", panes[0].0), format!("%{}", panes[1].0)];
    let post_seed = control.pump_observing(
        &mut client,
        "initial pane commands",
        &mut reported,
        observe,
        |client, reported| {
            targets.iter().all(|target| reported.contains(target))
                && command(client, panes[0]) == Some(program("", false))
                && command(client, panes[1]) == Some(program("sleep", false))
        },
    );
    // Two of tmux's modes at once are still one: in a mode.
    let target = format!("%{}", panes[1].0);
    sandbox.run(&["copy-mode", "-t", &target]);
    sandbox.run(&["choose-tree", "-t", &target]);
    let mut later = post_seed;
    later.extend(control.pump(&mut client, "two modes", |c| {
        command(c, panes[1]) == Some(program_mode("sleep", "tree-mode"))
    }));
    assert_eq!(
        sandbox
            .run(&["display-message", "-p", "-t", &target, "#{pane_in_mode}"])
            .trim(),
        "2"
    );
    assert!(
        !later
            .iter()
            .any(|c| c.contains("list-panes") || c.contains("display")),
        "commands must arrive by subscription, not polling: {later:?}"
    );
    control.detach();
}

/// docs/program-plugins.md, "Where it plugs in": a dead pane (`remain-on-exit`) reports no command, though tmux names
/// the command it started with, both by subscription and by the format a seed's `list-panes` uses. One of tmux's modes
/// still shows on it.
#[test]
#[ignore = "local tmux: needs tmux on PATH; run with --include-ignored"]
fn a_dead_pane_reports_no_command() {
    let sandbox = Sandbox::new("pane-dead");
    sandbox.run(&[
        "new-session",
        "-d",
        "-s",
        "dead",
        "-x",
        "80",
        "-y",
        "24",
        "sleep 120",
    ]);
    sandbox.run(&["set-option", "-g", "remain-on-exit", "on"]);
    let mut control = Control::attach(&sandbox, "dead");
    let mut client = SessionClient::new(50);
    seed(&mut control, &mut client);
    let pane = *client.model().panes.keys().next().unwrap();
    let target = format!("%{}", pane.0);
    let command = |client: &SessionClient| client.model().panes[&pane].command.clone();
    control.pump(&mut client, "the live pane's command", |c| {
        command(c) == Some(program("sleep", false))
    });
    let pid = sandbox.run(&["display-message", "-p", "-t", &target, "#{pane_pid}"]);
    let status = Command::new("kill")
        .arg(pid.trim())
        .status()
        .expect("kill the pane's program");
    assert!(status.success(), "kill {pid} failed");
    sandbox.wait_until("the pane to die", || {
        sandbox
            .run(&["display-message", "-p", "-t", &target, "#{pane_dead}"])
            .trim()
            == "1"
    });
    // tmux names a dead pane's start command, though nothing runs there.
    assert_eq!(
        sandbox
            .run(&[
                "display-message",
                "-p",
                "-t",
                &target,
                "#{pane_current_command}"
            ])
            .trim(),
        "sleep"
    );
    control.pump(&mut client, "the dead pane's command", |c| {
        command(c) == Some(program("", false))
    });
    let listed = sandbox.run(&["list-panes", "-t", &target, "-F", PANE_COMMAND_FORMAT]);
    let pid = listed
        .strip_prefix("0;")
        .and_then(|rest| rest.strip_suffix(" \n"))
        .unwrap_or_else(|| panic!("a seed's list-panes: {listed:?}"));
    assert!(
        !pid.is_empty() && pid.bytes().all(|b| b.is_ascii_digit()),
        "a seed's list-panes: {listed:?}"
    );
    sandbox.run(&["copy-mode", "-t", &target]);
    control.pump(&mut client, "a mode on the dead pane", |c| {
        command(c) == Some(program_mode("", "copy-mode"))
    });
    control.detach();
}

/// `exit_pane_mode` cancels `copy-mode`, `view-mode`, and stacked modes (`pane_in_mode > 1`),
/// updates `in_mode` to false via its paired query, and lets subsequent `send_bytes` reach the
/// pane's process.
#[test]
#[ignore = "local tmux: needs tmux on PATH; run with --include-ignored"]
fn exit_pane_mode_cancels_single_and_stacked_modes_and_unblocks_input() {
    let sandbox = Sandbox::new("exit-pane-mode");
    sandbox.run(&[
        "new-session",
        "-d",
        "-s",
        "modes",
        "-x",
        "80",
        "-y",
        "24",
        "cat",
    ]);
    let mut control = Control::attach(&sandbox, "modes");
    let mut client = SessionClient::new(50);
    seed(&mut control, &mut client);
    let pane = *client.model().panes.keys().next().unwrap();
    let target = format!("%{}", pane.0);
    let command = |client: &SessionClient| client.model().panes[&pane].command.clone();
    control.pump(&mut client, "initial cat command", |c| {
        command(c) == Some(program("cat", false))
    });

    // Stacked modes: copy-mode + choose-tree (pane_in_mode == 2).
    sandbox.run(&["copy-mode", "-t", &target]);
    sandbox.run(&["choose-tree", "-t", &target]);
    control.pump(&mut client, "stacked tmux modes", |c| {
        command(c) == Some(program_mode("cat", "tree-mode"))
    });
    let exit_cmds = client.exit_pane_mode(pane);
    control.write_all(&exit_cmds);
    control.pump(&mut client, "exit stacked modes", |c| {
        c.seed_complete() && command(c) == Some(program("cat", false))
    });
    assert_eq!(
        sandbox
            .run(&["display-message", "-p", "-t", &target, "#{pane_in_mode}"])
            .trim(),
        "0"
    );

    // View mode from run-shell output also exits cleanly.
    sandbox.run(&["run-shell", "-t", &target, "echo view-mode-line"]);
    control.pump(&mut client, "view-mode active", |c| {
        command(c) == Some(program_mode("cat", "view-mode"))
    });
    let exit_cmds = client.exit_pane_mode(pane);
    control.write_all(&exit_cmds);
    control.pump(&mut client, "exit view-mode", |c| {
        c.seed_complete() && command(c) == Some(program("cat", false))
    });

    // Input reaches cat again immediately after exiting the mode.
    let send_cmds = client.send_bytes(pane, b"unblocked\r", std::time::Duration::ZERO);
    control.write_all(&send_cmds);
    control.pump(&mut client, "input echoed by cat", |c| {
        c.model().panes[&pane]
            .content
            .deltas
            .windows(b"unblocked".len())
            .any(|w| w == b"unblocked")
    });
    assert!(client.drain_issues().is_empty());
    control.detach();
}

/// docs/program-plugins.md, "Where it plugs in": tmux checks a control client's subscriptions in name order on each
/// tick, so a pane's command (`tntmux-pcmd`) comes before its title (`tntmux-ptitle`) when both change in one tick,
/// though here the program sets its title before the command becomes its own. The app tells a title set since the
/// command started by that order, comparing values: tmux reports both again, unchanged, whenever it starts reporting a
/// pane afresh.
#[test]
#[ignore = "local tmux: needs tmux on PATH; run with --include-ignored"]
fn commands_come_before_titles_in_one_report() {
    let sandbox = Sandbox::new("pane-order");
    sandbox.run(&[
        "new-session",
        "-d",
        "-s",
        "order",
        "-x",
        "80",
        "-y",
        "24",
        "sleep 120",
    ]);
    let mut control = Control::attach(&sandbox, "order");
    let mut client = SessionClient::new(50);
    seed(&mut control, &mut client);
    let pane = *client.model().panes.keys().next().unwrap();
    let target = format!("%{}", pane.0);
    let facts = |client: &SessionClient| {
        let pane = &client.model().panes[&pane];
        (pane.command.clone(), pane.title.clone())
    };
    control.pump(&mut client, "the first command", |c| {
        facts(c).0 == Some(program("sleep", false))
    });
    // A tick has just passed once its report arrives: the next is about a second away.
    sandbox.run(&["select-pane", "-t", &target, "-T", "tick"]);
    control.pump(&mut client, "a tick", |c| facts(c).1 == b"tick");
    sandbox.run(&[
        "respawn-pane",
        "-k",
        "-t",
        &target,
        "printf '\\033]2;fresh\\033\\\\'; exec cat",
    ]);
    let changes = control.pump_changes(&mut client, "the new command and title", |c| {
        facts(c) == (Some(program("cat", false)), b"fresh".to_vec())
    });
    let report = |metadata| {
        let expected = ModelChange::PaneMetadata(Some(metadata));
        changes.iter().position(|change| *change == expected)
    };
    let command = report(PaneMetadata::Command {
        pane,
        command: program("cat", false),
    })
    .expect("the command's report");
    let title = report(PaneMetadata::Title {
        pane,
        title: b"fresh".to_vec(),
    })
    .expect("the title's report");
    // One tick's reports, back to back: the command's, then the title's.
    assert_eq!(command + 1, title, "{changes:?}");
    control.detach();
}

/// Verifies the Enter gap at dispatch when a single control write sends text and CR.
#[test]
#[ignore = "local tmux: needs tmux on PATH; run with --include-ignored"]
fn tmux_dispatches_cr_after_its_enter_gap() {
    let sandbox = Sandbox::new("enter-gap");
    let (log, ready) = (sandbox.dir.join("keys"), sandbox.dir.join("ready"));
    // Each byte the program reads, with the time it read it.
    let program = format!(
        "stty raw -echo; : > {ready}; while IFS= read -r -n1 -d '' c; do printf '%s %d\\n' \"$EPOCHREALTIME\" \"'$c\" >> {log}; done",
        ready = ready.display(),
        log = log.display()
    );
    let start = sandbox
        .tmux()
        .current_dir(&sandbox.dir)
        .args([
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
            &program,
        ])
        .output()
        .expect("start tmux with server logging");
    assert!(
        start.status.success(),
        "{}",
        String::from_utf8_lossy(&start.stderr)
    );
    sandbox.wait_until("the program", || ready.exists());
    let mut control = Control::attach(&sandbox, "gap");
    let mut client = SessionClient::new(50);
    seed(&mut control, &mut client);
    let pane = *client.model().panes.keys().next().unwrap();
    let commands = client.send_bytes(pane, b"hi\r", Duration::from_millis(50));
    assert_eq!(commands.len(), 3, "{commands:?}");
    control
        .stdin
        .write_all(commands.concat().as_bytes())
        .unwrap();
    control.stdin.flush().unwrap();
    let read = || std::fs::read_to_string(&log).unwrap_or_default();
    sandbox.wait_until("the CR", || read().lines().count() == 3);
    let trace = std::fs::read_dir(&sandbox.dir)
        .unwrap()
        .map(|entry| entry.unwrap())
        .find(|entry| {
            entry
                .file_name()
                .to_string_lossy()
                .starts_with("tmux-server-")
        })
        .expect("tmux server trace");
    let writes = std::fs::read_to_string(trace.path()).expect("read tmux server trace");
    enter_gap_support::assert_enter_gaps(pane, &writes, &read(), &[("idle", 1)], "local tmux");
    control.detach();
}

/// A `refresh-client -B` subscription on window flags: bell/activity
/// triggered by a second client arrives on the control wire without
/// polling (no `list-windows` after the seed).
#[test]
#[ignore = "local tmux: needs tmux on PATH; run with --include-ignored"]
fn subscription_reports_activity_without_polling() {
    let sandbox = Sandbox::new("subscriptions");
    sandbox.run(&["new-session", "-d", "-s", "live", "-x", "80", "-y", "24"]);
    sandbox.run(&["set-option", "-g", "monitor-activity", "on"]);
    // Second window becomes the active one; activity lands in @0.
    sandbox.run(&["new-window", "-t", "live"]);

    let mut control = Control::attach(&sandbox, "live");
    let mut client = SessionClient::new(50);
    seed(&mut control, &mut client);
    let windows: Vec<_> = client.model().windows.keys().copied().collect();
    assert_eq!(windows.len(), 2, "expected @0 and @1");
    let (quiet, active) = (windows[0], windows[1]);

    const FLAGS: &str = "live-flags";
    let cmds = client
        .subscribe(FLAGS, Some("@*"), "#{window_flags}")
        .expect("a valid subscription");
    control.write_all(&cmds);
    // tmux reports initial values for every window on subscribe.
    let active_target = format!("@{}", active.0);
    let quiet_target = format!("@{}", quiet.0);
    let mut flags = (false, false);
    let observe = |(current, activity): &mut (bool, bool), event: &Event| {
        if let Event::SubscriptionChanged { name, args, value } = event
            && name == FLAGS
        {
            if args.contains(&active_target) {
                *current = value.contains(&b'*');
            }
            if args.contains(&quiet_target) {
                *activity = value.contains(&b'#');
            }
        }
    };
    let mut post_seed = control.pump_observing(
        &mut client,
        "initial subscription values",
        &mut flags,
        observe,
        |_, (current, _)| *current,
    );
    // Activity from a second client (the `tmux` command), in the non-active
    // window: the '#' flag must arrive with no polling.
    sandbox.run(&["send-keys", "-t", "live:0.0", "echo activity", "Enter"]);
    post_seed.extend(control.pump_observing(
        &mut client,
        "activity flag",
        &mut flags,
        observe,
        |_, (_, activity)| *activity,
    ));
    assert!(
        !post_seed
            .iter()
            .any(|c| c.contains("list-windows") || c.contains("list-panes")),
        "flags must arrive via %subscription-changed, not polling: {post_seed:?}"
    );

    // Unsubscribe round-trip: tmux must accept the removal form.
    let cmds = client.unsubscribe(FLAGS).expect("valid name");
    control.write_all(&cmds);
    control.pump(
        &mut client,
        "unsubscribe reply",
        SessionClient::seed_complete,
    );
    assert!(
        client.drain_issues().is_empty(),
        "unsubscribe must be accepted"
    );
}

fn program(command: &str, in_mode: bool) -> PaneCommand {
    PaneCommand {
        command: command.into(),
        in_mode,
        mode: None,
    }
}

fn program_mode(command: &str, mode: &str) -> PaneCommand {
    PaneCommand {
        command: command.into(),
        in_mode: true,
        mode: Some(mode.into()),
    }
}
