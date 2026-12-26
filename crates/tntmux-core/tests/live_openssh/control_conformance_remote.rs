//! Live conformance run: the control-mode stack (seed, input,
//! structure churn, subscriptions, flow control) against a REAL remote
//! tmux over the real `OpenSshTransport` exec channel.
//!
//! `#[ignore]`d: it runs with `--include-ignored` and `TNTMUX_TEST_HOST`,
//! and fails without it. Serialized against every other live-host test (in-process
//! mutex + cross-binary flock) and kept light: one session, one short
//! flood window. All remote state lives on a dedicated `-L` socket,
//! torn down with `kill-server` on that socket only (never the
//! default socket), and teardown runs even when the scenario panics.
//!
//! The invariants asserted here are the SAME ones the local live suite
//! (`local_tmux/control_model_live.rs`) pins down: local and live results must be
//! identical.

use std::collections::VecDeque;
use std::sync::Arc;
use std::time::Duration;

use tokio::io::{AsyncReadExt, AsyncWriteExt};

use tntmux_core::control::frame::{Event, FrameParser};
use tntmux_core::control::input::encode_keys;
use tntmux_core::control::model::{Issue, MAX_PANE_DELTA_BYTES, SessionClient};
use tntmux_core::transport::{Connection, ExecStream, Host, OpenSshTransport, Transport};
use tntmux_testkit::terminal::text_lines;

const SOCKET: &str = "tntmux-conformance";
const SESSION: &str = "conf";
const LIMIT: Duration = Duration::from_secs(30);
const STEP: Duration = Duration::from_millis(100);

/// A subscription of each window's `#{window_flags}` (`*` current, `#` activity).
const FLAGS: &str = "conf-flags";

fn test_host() -> String {
    std::env::var("TNTMUX_TEST_HOST")
        .ok()
        .filter(|host| !host.is_empty())
        .expect("set TNTMUX_TEST_HOST: this live test runs only against a configured host")
}

/// Same serialization discipline as `transport_remote.rs`: in-process
/// mutex for sibling tests, advisory flock for sibling test BINARIES.
static REMOTE_HOST: tokio::sync::Mutex<()> = tokio::sync::Mutex::const_new(());

struct RemoteGuard {
    _thread: tokio::sync::MutexGuard<'static, ()>,
    _cross_process: std::fs::File,
}

async fn lock_remote() -> RemoteGuard {
    let thread = REMOTE_HOST.lock().await;
    let path = std::env::temp_dir().join("tntmux-live-host.lock");
    let file = std::fs::File::create(&path).expect("create live-host lock file");
    file.lock().expect("flock live-host lock file");
    RemoteGuard {
        _thread: thread,
        _cross_process: file,
    }
}

fn control_exit(transport: &OpenSshTransport, host: &str) {
    let _ = std::process::Command::new("ssh")
        .arg("-o")
        .arg(format!(
            "ControlPath={}/cm-%C",
            transport.runtime_dir().display()
        ))
        .arg("-O")
        .arg("exit")
        .arg("--")
        .arg(host)
        .output();
}

/// Run a `tmux -L <SOCKET> …` command line on the remote host (the
/// "second client" for churn/activity, and the capture-pane oracle).
async fn tmux(conn: &Arc<dyn Connection>, args: &[&str]) -> String {
    let mut argv = vec!["tmux".to_string(), "-L".to_string(), SOCKET.to_string()];
    argv.extend(args.iter().map(|s| s.to_string()));
    let out = conn.exec(&argv).await.expect("exec remote tmux");
    assert!(
        out.success(),
        "remote tmux {args:?}: {}",
        String::from_utf8_lossy(&out.stderr)
    );
    String::from_utf8(out.stdout).expect("remote tmux output utf8")
}

fn lines(text: &str) -> Vec<Vec<u8>> {
    let mut out: Vec<Vec<u8>> = text.lines().map(|l| l.as_bytes().to_vec()).collect();
    while out.last().is_some_and(|l| l.is_empty()) {
        out.pop();
    }
    out
}

/// Sequential control-mode harness over the transport's exec channel.
/// No reader task: reads happen only in `pump`, which makes "stop
/// reading" (flow control's slow consumer) the natural state between calls.
struct RemoteControl {
    stream: ExecStream,
    parser: FrameParser,
    queued: VecDeque<Event>,
    buf: Vec<u8>,
}

impl RemoteControl {
    async fn attach(conn: &Arc<dyn Connection>) -> Self {
        let argv: Vec<String> = ["tmux", "-L", SOCKET, "-C", "attach-session", "-t", SESSION]
            .iter()
            .map(|s| s.to_string())
            .collect();
        let stream = conn.open_stream(&argv).await.expect("open control stream");
        let mut control = RemoteControl {
            stream,
            parser: FrameParser::new(),
            queued: VecDeque::new(),
            buf: vec![0u8; 8192],
        };
        // Drain up to and including the attach command's own reply so
        // the model's queue starts at zero (same as the local suite).
        loop {
            if let Event::Reply(_) = control.next_event("attach reply").await {
                break;
            }
        }
        control
    }

    async fn write_all(&mut self, commands: &[String]) {
        for cmd in commands {
            let stdin = self.stream.stdin();
            stdin.write_all(cmd.as_bytes()).await.expect("write");
            if !cmd.ends_with('\n') {
                stdin.write_all(b"\n").await.expect("write newline");
            }
        }
        self.stream.stdin().flush().await.expect("flush");
    }

    async fn next_event(&mut self, what: &str) -> Event {
        let deadline = tokio::time::Instant::now() + LIMIT;
        loop {
            if let Some(event) = self.queued.pop_front() {
                return event;
            }
            assert!(
                tokio::time::Instant::now() < deadline,
                "timed out waiting for {what}"
            );
            match tokio::time::timeout(STEP, self.stream.stdout.read(&mut self.buf)).await {
                Err(_) => continue, // poll timeout; re-check deadline
                Ok(Ok(0)) => panic!("control stream closed while waiting for {what}"),
                Ok(Ok(n)) => {
                    let chunk = self.buf[..n].to_vec();
                    self.queued.extend(self.parser.feed(&chunk));
                }
                Ok(Err(e)) => panic!("control stream read error while waiting for {what}: {e}"),
            }
        }
    }

    /// Process events for (at most) `window` wall-clock time, writing
    /// any follow-ups; returns early with `true` the moment
    /// `done(client)` holds. Unlike `pump`, running out of time is a
    /// normal outcome (`false`), not a panic: the flow-control leg
    /// uses this to probe between deliberate no-read stalls.
    async fn drain_until(
        &mut self,
        client: &mut SessionClient,
        window: Duration,
        done: impl Fn(&SessionClient) -> bool,
    ) -> bool {
        let end = tokio::time::Instant::now() + window;
        loop {
            while let Some(event) = self.queued.pop_front() {
                let follow_ups = client.handle_event_with_changes(event).0;
                self.write_all(&follow_ups).await;
                if done(client) {
                    return true;
                }
            }
            if done(client) {
                return true;
            }
            let left = end.saturating_duration_since(tokio::time::Instant::now());
            if left.is_zero() {
                return false;
            }
            match tokio::time::timeout(left.min(STEP), self.stream.stdout.read(&mut self.buf)).await
            {
                Err(_) => continue,
                Ok(Ok(0)) => panic!("control stream closed while draining"),
                Ok(Ok(n)) => {
                    let chunk = self.buf[..n].to_vec();
                    self.queued.extend(self.parser.feed(&chunk));
                }
                Ok(Err(e)) => panic!("control stream read error while draining: {e}"),
            }
        }
    }

    /// Feed events into `client` until `done(client)`; returns every
    /// follow-up command the client asked to send while pumping.
    async fn pump(
        &mut self,
        client: &mut SessionClient,
        what: &str,
        done: impl Fn(&SessionClient) -> bool,
    ) -> Vec<String> {
        self.pump_observing(client, what, &mut (), |_, _| {}, |client, ()| done(client))
            .await
    }

    /// Observe wire events without retaining their values in the session model.
    async fn pump_observing<S>(
        &mut self,
        client: &mut SessionClient,
        what: &str,
        observed: &mut S,
        mut observe: impl FnMut(&mut S, &Event),
        done: impl Fn(&SessionClient, &S) -> bool,
    ) -> Vec<String> {
        let mut written = Vec::new();
        let deadline = tokio::time::Instant::now() + LIMIT;
        while !done(client, observed) {
            assert!(
                tokio::time::Instant::now() < deadline,
                "timed out pumping until {what}"
            );
            let event = self.next_event(what).await;
            observe(observed, &event);
            let follow_ups = client.handle_event_with_changes(event).0;
            self.write_all(&follow_ups).await;
            written.extend(follow_ups);
        }
        written
    }
}

#[tokio::test]
#[ignore = "live: set TNTMUX_TEST_HOST and run with --include-ignored"]
async fn live_conformance_against_remote_tmux() {
    let host = test_host();
    let _serial = lock_remote().await;
    let dir = std::env::temp_dir().join(format!("tntmux-conformance-{}", std::process::id()));
    let transport = OpenSshTransport::with_runtime_dir(dir).expect("runtime dir");
    let conn = transport
        .connect(&Host {
            name: host.clone(),
            ..Default::default()
        })
        .await
        .expect("connect");

    // The scenario runs in a task so teardown ALWAYS runs: the suite
    // must leave the host clean even on assertion failure.
    let result = tntmux_testkit::spawn(conformance(conn.clone()))
        .outcome()
        .await;

    let _ = conn
        .exec(&[
            "tmux".to_string(),
            "-L".to_string(),
            SOCKET.to_string(),
            "kill-server".to_string(),
        ])
        .await;
    // Clean-host bar: the test socket's server must be gone.
    let check = conn
        .exec(&[
            "tmux".to_string(),
            "-L".to_string(),
            SOCKET.to_string(),
            "list-sessions".to_string(),
        ])
        .await
        .expect("exec post-teardown list-sessions");
    control_exit(&transport, &host);

    if let Err(panic) = result {
        std::panic::resume_unwind(panic);
    }
    assert!(
        !check.success() || check.stdout.is_empty(),
        "server still running on our socket after teardown: {:?}",
        String::from_utf8_lossy(&check.stdout)
    );
}

async fn conformance(conn: Arc<dyn Connection>) {
    // Controlled sink pane (window @0): known content, no echo, cursor
    // parked at `MARK>`, identical to the local seed test.
    tmux(
        &conn,
        &[
            "new-session",
            "-d",
            "-s",
            SESSION,
            "-x",
            "100",
            "-y",
            "30",
            "sh -c 'stty -echo; printf \"remoteA\\nremoteB\\nMARK>\"; exec cat'",
        ],
    )
    .await;
    tmux(&conn, &["set-option", "-g", "monitor-activity", "on"]).await;
    // Second window becomes the active one; @0 can then accrue '#'.
    tmux(&conn, &["new-window", "-t", SESSION]).await;
    // The seed asserts on the pane's content, so wait until the pane
    // command has actually printed it (same as the local suite).
    let deadline = tokio::time::Instant::now() + LIMIT;
    loop {
        let cap = tmux(&conn, &["capture-pane", "-p", "-t", "conf:0.0"]).await;
        if cap.contains("MARK>") {
            break;
        }
        assert!(
            tokio::time::Instant::now() < deadline,
            "remote pane content never appeared"
        );
        tokio::time::sleep(Duration::from_millis(200)).await;
    }

    let mut control = RemoteControl::attach(&conn).await;
    let mut client = SessionClient::new(100);
    let commands = client.start_seed();
    control.write_all(&commands).await;
    control
        .pump(&mut client, "seed complete", SessionClient::seed_complete)
        .await;

    // --- 4.3 conformance: seed matches reality -------------------
    let (_, session_name) = client.model().session.clone().expect("session identity");
    assert_eq!(session_name, SESSION.as_bytes());
    assert_eq!(client.model().windows.len(), 2, "two windows seeded");
    let mark_pane = *client.model().panes.keys().next().expect("mark pane");
    let mut seed = client.model().panes[&mark_pane].content.seed.clone();
    while seed.last().is_some_and(|l| l.is_empty()) {
        seed.pop();
    }
    assert_eq!(
        seed,
        vec![b"remoteA".to_vec(), b"remoteB".to_vec(), b"MARK>".to_vec()],
        "remote seed content"
    );

    // --- 4.4 conformance: input lands, model == capture-pane -----
    control.write_all(&encode_keys(mark_pane, b"hello\n")).await;
    control
        .pump(&mut client, "input delta", |c| {
            text_lines(
                &c.model().panes[&mark_pane].content.seed,
                &c.model().panes[&mark_pane].content.deltas,
            )
            .contains(&b"MARK>hello".to_vec())
        })
        .await;
    let capture = tmux(
        &conn,
        &[
            "capture-pane",
            "-p",
            "-e",
            "-J",
            "-S",
            "-100",
            "-t",
            "conf:0.0",
        ],
    )
    .await;
    assert_eq!(
        text_lines(
            &client.model().panes[&mark_pane].content.seed,
            &client.model().panes[&mark_pane].content.deltas
        ),
        lines(&capture),
        "model (seed+deltas) diverged from remote capture-pane"
    );

    // --- 4.3 conformance: structure churn from a second client ---
    tmux(&conn, &["split-window", "-h", "-t", "conf:0"]).await;
    let truth = tmux(
        &conn,
        &["list-panes", "-s", "-t", SESSION, "-F", "#{pane_id}"],
    )
    .await;
    // `list-panes` orders by window and the model by pane id, so
    // compare as sets.
    let mut want: Vec<String> = truth.lines().map(|l| l.to_string()).collect();
    want.sort();
    control
        .pump(&mut client, "split adopted", |c| {
            let mut got: Vec<String> = c
                .model()
                .panes
                .keys()
                .map(|p| format!("%{}", p.0))
                .collect();
            got.sort();
            c.seed_complete() && got == want
        })
        .await;

    // --- 4.6: a subscription delivers values, no polling ---------
    let commands = client
        .subscribe(FLAGS, Some("@*"), "#{window_flags}")
        .expect("a valid subscription");
    control.write_all(&commands).await;
    let quiet = *client.model().windows.keys().next().expect("window @0");
    let active = *client.model().windows.keys().last().expect("window @1");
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
    let mut post_seed = control
        .pump_observing(
            &mut client,
            "initial subscription values",
            &mut flags,
            observe,
            |_, (current, _)| *current,
        )
        .await;
    // Activity from the second client in the non-active window.
    tmux(&conn, &["send-keys", "-t", "conf:0.0", "activity", "Enter"]).await;
    post_seed.extend(
        control
            .pump_observing(
                &mut client,
                "activity flag",
                &mut flags,
                observe,
                |_, (_, activity)| *activity,
            )
            .await,
    );
    assert!(
        !post_seed
            .iter()
            .any(|c| c.contains("list-windows") || c.contains("list-panes")),
        "flags must arrive via %subscription-changed, not polling: {post_seed:?}"
    );

    // --- 4.5: flood + slow consumer → %pause, bounded, resume ----
    let flood_pane = *client.model().panes.keys().last().expect("split pane");
    let flood_target = format!("%{}", flood_pane.0);
    let commands = client.enable_flow_control(1);
    control.write_all(&commands).await;
    control
        .pump(
            &mut client,
            "flow-control reply",
            SessionClient::seed_complete,
        )
        .await;

    // Slow consumer = simply not reading (sequential harness). tmux
    // pauses once THIS CLIENT (through the whole ssh/TCP buffer chain)
    // sits more than `pause-after` behind, so the flood uses long
    // lines: the byte rate must outrun megabytes of network buffering
    // within one stall. Reading in between is predicate-bounded, not
    // continuous, since steady drains ack the backlog and reset the
    // age clock, and tmux then never pauses (seen in practice).
    //
    // tmux 3.6 quirk (root-caused against its source with -vv server
    // logs): when the pause decision happens inside tmux's own write
    // callback, the "%pause %N" line is stored on the block queue,
    // and the callback's tail then disables the write event because
    // the output buffer is empty and no pane output is pending. The
    // only thing that would flush the stored line is the callback
    // itself, so the notification is stranded (observed for 108
    // seconds, until teardown). Writing ANY line to the client unwedges
    // it, so after each quiet probe the test re-issues the (idempotent)
    // `pause-after` flag purely to force a flush. Real consumers need
    // the same discipline: if a previously chatty pane goes silent
    // right after a large backlog, send any cheap command.
    //
    // tmux discards the pane's output while paused, and blocks the
    // flooder's pty writes once its buffers fill, so the host stays
    // light throughout; the flood stops only after %pause arrives.
    let flood_cmd = format!("yes {}", "x".repeat(400));
    tmux(
        &conn,
        &["send-keys", "-t", &flood_target, &flood_cmd, "Enter"],
    )
    .await;
    let deadline = tokio::time::Instant::now() + Duration::from_secs(150);
    let is_paused = |c: &SessionClient| {
        let state = &c.model().panes[&flood_pane];
        assert!(
            state.content.deltas.len() <= MAX_PANE_DELTA_BYTES,
            "delta log exceeded the bound while flooded"
        );
        state.paused
    };
    let mut stall = Duration::from_secs(3);
    loop {
        tokio::time::sleep(stall).await; // no reads: fall behind
        if control
            .drain_until(&mut client, Duration::from_secs(10), is_paused)
            .await
        {
            break;
        }
        // Quiet probe: `%pause` may be stranded (see the tmux 3.6 quirk
        // before the flood), so nudge.
        let nudge = client.enable_flow_control(1);
        control.write_all(&nudge).await;
        if control
            .drain_until(&mut client, Duration::from_secs(10), is_paused)
            .await
        {
            break;
        }
        assert!(
            tokio::time::Instant::now() < deadline,
            "tmux never paused the flooded pane"
        );
        stall = (stall * 2).min(Duration::from_secs(20));
    }
    tmux(&conn, &["send-keys", "-t", &flood_target, "C-c"]).await;
    let commands = client.continue_pane(flood_pane);
    control.write_all(&commands).await;
    control
        .pump(&mut client, "continue + re-seed", |c| {
            c.seed_complete() && !c.model().panes[&flood_pane].paused
        })
        .await;

    // --- final conformance: model == capture truth, issues clean --
    let capture = tmux(
        &conn,
        &[
            "capture-pane",
            "-p",
            "-e",
            "-J",
            "-S",
            "-100",
            "-t",
            "conf:0.0",
        ],
    )
    .await;
    assert_eq!(
        text_lines(
            &client.model().panes[&mark_pane].content.seed,
            &client.model().panes[&mark_pane].content.deltas
        ),
        lines(&capture),
        "MARK pane diverged from remote capture-pane at the end"
    );
    // Raw-written input commands (encode_keys) produce replies the
    // model has no tag for. Those orphans are expected; anything
    // else is a real protocol problem.
    let issues = client.drain_issues();
    assert!(
        issues.iter().all(|i| *i == Issue::OrphanReply),
        "unexpected issues during conformance: {issues:?}"
    );
}
