use std::sync::Arc;
use std::sync::atomic::{AtomicBool, AtomicUsize, Ordering};
use std::time::Duration;

use async_trait::async_trait;
use tokio::io::AsyncWriteExt;
use tokio::sync::oneshot;

use crate::control::frame::{FrameParser, PaneId, SessionId, WindowId};
use crate::control::model::SessionClient;
use crate::energy::EnergyStats;
use crate::failure::Rejection;
use crate::transport::{
    Connection, ConnectionActivity, ExecOutput, ExecStream, Host, TransportError,
};

use super::attach::StartedSession;
use super::delivery::Delivery;
use super::error::CoreError;
use super::events::SessionEvent;
use super::fixtures_tests::{CountingTransport, FakeConnection, REPLY, captured, seeded_model};
use super::output::{
    OutputDemands, OutputSnapshot, flush_output_snapshots, output_demand_active, output_union,
};
use super::task::start_session_actor;
use super::{CoreClient, SessionKey};

/// Whether `line` captures `pane` as a seed does: its input modes, then its content.
fn is_capture(line: &str, pane: u64) -> bool {
    line.starts_with(&format!("display-message -p -t %{pane} '"))
        && line.ends_with(&format!(" ; capture-pane -p -e -J -S -200 -t %{pane}"))
}

/// Checks `line` is `expected` (a capture of pane `%N`, written `capture %N`, or the start of
/// any other command) and gives tmux's reply: [`captured`]`(content)`, or else [`REPLY`].
fn respond(line: &str, expected: &str, content: &str) -> Vec<u8> {
    match expected.strip_prefix("capture %") {
        Some(pane) => {
            assert!(is_capture(line, pane.parse().unwrap()), "{line}");
            captured(content)
        }
        None => {
            assert!(line.starts_with(expected), "{line:?} is not {expected:?}");
            REPLY.to_vec()
        }
    }
}

#[derive(Default)]
struct VisibilityActivityConnection {
    active: AtomicBool,
    removed: AtomicUsize,
}

impl ConnectionActivity for VisibilityActivityConnection {
    fn set_activity(&self, _owner: u64, active: bool) {
        self.active.store(active, Ordering::SeqCst);
    }

    fn remove_activity(&self, _owner: u64) {
        self.active.store(false, Ordering::SeqCst);
        self.removed.fetch_add(1, Ordering::SeqCst);
    }
}

#[async_trait]
impl Connection for VisibilityActivityConnection {
    fn activity(&self) -> Option<&dyn ConnectionActivity> {
        Some(self)
    }

    async fn exec(&self, argv: &[String]) -> Result<ExecOutput, TransportError> {
        FakeConnection.exec(argv).await
    }

    async fn open_stream(&self, argv: &[String]) -> Result<ExecStream, TransportError> {
        FakeConnection.open_stream(argv).await
    }
}

#[test]
fn visibility_union_preserves_other_leases_and_pending_requests_fail_closed() {
    let mut demands = OutputDemands::from([(1, None), (2, Some(None))]);
    assert_eq!(
        output_union(&demands),
        None,
        "a lease that hasn't chosen a window keeps all output"
    );
    demands.insert(1, Some(Some(WindowId(2))));
    assert_eq!(
        output_union(&demands),
        Some([WindowId(2)].into_iter().collect())
    );
    demands.insert(2, Some(Some(WindowId(2))));
    demands.remove(&1);
    assert_eq!(
        output_union(&demands),
        Some([WindowId(2)].into_iter().collect())
    );
    let model = SessionClient::new(200);
    assert!(
        !output_demand_active(&demands, model.model()),
        "a removed window is not visible demand"
    );
    for (subscriber, window) in [(1, None), (2, None), (2, Some(WindowId(2)))] {
        let (reply, mut receiver) = oneshot::channel();
        let mut requests = vec![OutputSnapshot {
            subscriber,
            window,
            reply,
        }];
        flush_output_snapshots(&model, 5, &demands, &mut requests);
        assert!(requests.is_empty());
        let error = receiver.try_recv().unwrap().unwrap_err();
        assert!(
            matches!(
                (subscriber, window, &error),
                (1, None, CoreError::Closed)
                    | (
                        2,
                        None,
                        CoreError::Rejected(Rejection::OutputSelectionChanged)
                    )
                    | (2, Some(WindowId(2)), CoreError::WindowGone)
            ),
            "unexpected output snapshot error: {error:?}"
        );
    }
    demands.insert(2, Some(None));
    assert_eq!(output_union(&demands), Some(Default::default()));
}

#[tokio::test]
async fn energy_counts_lines_as_dormant_only_while_the_session_wants_no_output() {
    use tokio::io::{AsyncBufReadExt, BufReader};
    let energy = EnergyStats::new();
    let core = CoreClient::with_energy(
        Arc::new(CountingTransport {
            connects: AtomicUsize::new(0),
        }),
        Arc::clone(&energy),
    );
    let layout = "80x24,0,0,7";
    let layout = format!(
        "{:04x},{layout}",
        crate::control::layout::layout_checksum(layout)
    );
    let window = format!("@2\t2\t1\t{layout}\t{layout}\twork");
    let model = seeded_model(&window, &[(7, 2, "old")]);
    let (stdin, stdin_peer) = tokio::io::duplex(4096);
    let (stdout, mut stdout_peer) = tokio::io::duplex(4096);
    let mut parser = FrameParser::new();
    // Seed traffic parsed before the actor starts counts as active.
    parser.feed(b"%sessions-changed\n");
    let control = start_session_actor(
        SessionKey {
            host: Host::default(),
            socket_name: None,
            session: SessionId(0),
        },
        Arc::new(VisibilityActivityConnection::default()),
        Arc::clone(&core.inner.connections),
        StartedSession {
            stream: ExecStream::new(
                Box::new(stdin),
                Box::new(stdout),
                Box::new(tokio::io::empty()),
                std::future::ready(Ok(None)),
            ),
            parser,
            client: model,
        },
    );
    let (lease, _events) = control.register().await.unwrap();
    let lease = Arc::new(lease);
    let mut lines = BufReader::new(stdin_peer).lines();
    let counts = |kind: &str| {
        let snapshot = energy.snapshot(b"salt");
        snapshot.hosts[0]
            .notifications
            .iter()
            .find(|counts| counts.kind == kind)
            .map_or((0, 0), |counts| (counts.active_lines, counts.dormant_lines))
    };
    let settle = |kind: &'static str, expected: (u64, u64)| async move {
        tokio::time::timeout(Duration::from_secs(5), async {
            while counts(kind) != expected {
                tokio::time::sleep(Duration::from_millis(1)).await;
            }
        })
        .await
        .unwrap_or_else(|_| panic!("{kind}: {:?} != {expected:?}", counts(kind)));
    };

    let hide = {
        let lease = Arc::clone(&lease);
        tntmux_testkit::spawn(async move { lease.set_output_window(None).await })
    };
    for expected in [
        "refresh-client -A '%7:pause'",
        "refresh-client -f no-output",
        "refresh-client -B tntmux-ptitle",
        "refresh-client -B tntmux-pcmd",
    ] {
        assert_eq!(lines.next_line().await.unwrap().unwrap(), expected);
        stdout_peer.write_all(REPLY).await.unwrap();
    }
    hide.await.unwrap();
    // The hide acknowledgements were still active work.
    settle("reply", (8, 0)).await;
    stdout_peer
        .write_all(b"%sessions-changed\n%client-session-changed /dev/pts/3 $1 other\n")
        .await
        .unwrap();
    settle("client-session-changed", (0, 1)).await;
    assert_eq!(counts("sessions-changed"), (1, 1));

    // Waking queues commands first, so its replies are active again.
    let wake = {
        let lease = Arc::clone(&lease);
        tntmux_testkit::spawn(async move { lease.set_output_window(Some(WindowId(2))).await })
    };
    for _ in 0..2 {
        lines.next_line().await.unwrap().unwrap();
    }
    stdout_peer
        .write_all(
            format!("%begin 1 0 1\n{window}\n%end 1 0 1\n%begin 1 0 1\n%7\t@2\t\t\n%end 1 0 1\n")
                .as_bytes(),
        )
        .await
        .unwrap();
    for expected in [
        "refresh-client -f !no-output",
        "refresh-client -B 'tntmux-ptitle:%*:",
        "refresh-client -B 'tntmux-pcmd:%*:",
        "refresh-client -A '%7:continue'",
    ] {
        assert!(
            lines
                .next_line()
                .await
                .unwrap()
                .unwrap()
                .starts_with(expected)
        );
        stdout_peer.write_all(REPLY).await.unwrap();
    }
    assert!(is_capture(&lines.next_line().await.unwrap().unwrap(), 7));
    stdout_peer.write_all(&captured("")).await.unwrap();
    wake.await.unwrap();
    stdout_peer.write_all(b"%sessions-changed\n").await.unwrap();
    settle("sessions-changed", (2, 1)).await;
    // Four acknowledgements, the input modes, and an empty capture.
    assert_eq!(counts("reply"), (8 + 6 + 4 * 2 + 3 + 2, 0));
    let snapshot = energy.snapshot(b"salt");
    assert_eq!(snapshot.dormant_hours.iter().sum::<u64>(), 2);
    assert_eq!(snapshot.events.len(), 2);
    control.force_abort();
}

#[tokio::test]
async fn visibility_actor_acknowledges_suspension_resumes_without_sibling_resync_and_releases_demand()
 {
    use tokio::io::{AsyncBufReadExt, BufReader};
    let core = CoreClient::new(Arc::new(CountingTransport {
        connects: AtomicUsize::new(0),
    }));
    let layout = "80x24,0,0{39x24,0,0,7,40x24,40,0,8}";
    let layout = format!(
        "{:04x},{layout}",
        crate::control::layout::layout_checksum(layout)
    );
    let window = format!("@2\t2\t1\t{layout}\t{layout}\twork");
    let model = seeded_model(&window, &[(7, 2, "old left"), (8, 2, "old right")]);
    let (stdin, stdin_peer) = tokio::io::duplex(4096);
    let (stdout, mut stdout_peer) = tokio::io::duplex(4096);
    let connection = Arc::new(VisibilityActivityConnection::default());
    let control = start_session_actor(
        SessionKey {
            host: Host::default(),
            socket_name: None,
            session: SessionId(0),
        },
        connection.clone(),
        Arc::clone(&core.inner.connections),
        StartedSession {
            stream: ExecStream::new(
                Box::new(stdin),
                Box::new(stdout),
                Box::new(tokio::io::empty()),
                std::future::ready(Ok(None)),
            ),
            parser: FrameParser::new(),
            client: model,
        },
    );
    let (first, mut first_events) = control.register().await.unwrap();
    let (second, _second_events) = control.register().await.unwrap();
    let first = Arc::new(first);
    let second = Arc::new(second);
    let mut lines = BufReader::new(stdin_peer).lines();
    first.set_output_window(None).await.unwrap();
    second.set_output_window(Some(WindowId(2))).await.unwrap();
    assert!(matches!(
        first.set_output_window(Some(WindowId(99))).await,
        Err(CoreError::WindowGone)
    ));
    let hide = {
        let lease = Arc::clone(&second);
        tntmux_testkit::spawn(async move { lease.set_output_window(None).await })
    };
    for expected in [
        "refresh-client -A '%7:pause'",
        "refresh-client -A '%8:pause'",
        "refresh-client -f no-output",
        "refresh-client -B tntmux-ptitle",
        "refresh-client -B tntmux-pcmd",
    ] {
        assert_eq!(lines.next_line().await.unwrap().unwrap(), expected);
        assert!(!hide.is_finished(), "a write is not an acknowledged pause");
        assert!(
            connection.active.load(Ordering::SeqCst),
            "losing the last visible tile must not disarm the heartbeat before every hide ACK"
        );
    }
    hide.abort();
    hide.cancelled().await;
    stdout_peer.write_all(&REPLY.repeat(2)).await.unwrap();
    tokio::task::yield_now().await;
    assert!(
        connection.active.load(Ordering::SeqCst),
        "canceled caller and partial ACKs must not park the remaining protocol deadline"
    );
    stdout_peer.write_all(&REPLY.repeat(3)).await.unwrap();
    second.snapshot().await.unwrap();
    assert!(
        !connection.active.load(Ordering::SeqCst),
        "only an acknowledged idle stream may park liveness"
    );
    assert!(!control.closed.load(Ordering::SeqCst));
    stdout_peer
        .write_all(b"%output %7 hidden backlog\n")
        .await
        .unwrap();
    let wake = {
        let lease = Arc::clone(&first);
        tntmux_testkit::spawn(async move { lease.set_output_window(Some(WindowId(2))).await })
    };
    assert!(
        lines
            .next_line()
            .await
            .unwrap()
            .unwrap()
            .starts_with("list-windows")
    );
    assert!(
        connection.active.load(Ordering::SeqCst),
        "resume arms liveness before its first query"
    );
    assert!(
        lines
            .next_line()
            .await
            .unwrap()
            .unwrap()
            .starts_with("list-panes")
    );
    stdout_peer
        .write_all(
            format!(
                "%begin 1 0 1\n{window}\n%end 1 0 1\n%begin 1 0 1\n%7\t@2\t\t\n%8\t@2\t\t\n%end 1 0 1\n"
            )
            .as_bytes(),
        )
        .await
        .unwrap();
    for expected in [
        // `!no-output` clears tmux's per-pane pauses, so it goes first;
        // each continue carries its capture in the same batch.
        "refresh-client -f !no-output",
        "refresh-client -B 'tntmux-ptitle:%*:",
        "refresh-client -B 'tntmux-pcmd:%*:",
        "refresh-client -A '%7:continue'",
        "capture %7",
        "refresh-client -A '%8:continue'",
        "capture %8",
    ] {
        let line = lines.next_line().await.unwrap().unwrap();
        assert!(
            connection.active.load(Ordering::SeqCst),
            "resume retains liveness through capture ACKs"
        );
        assert!(!wake.is_finished());
        stdout_peer
            .write_all(&respond(&line, expected, "fresh"))
            .await
            .unwrap();
    }
    let resumed = wake.await.unwrap();
    assert_eq!(
        resumed.watermark, 0,
        "visibility does not synthesize a global resync"
    );
    assert!(
        resumed.windows[0]
            .panes
            .iter()
            .all(|pane| pane.seed_rows == [b"fresh".to_vec()]
                && pane.deltas.is_empty()
                && !pane.paused)
    );
    stdout_peer.write_all(b"%output %7 after\n").await.unwrap();
    match first_events.recv().await {
        Delivery::Event(event, _) => {
            assert_eq!(event.sequence, 1);
            assert_eq!(
                event.event,
                SessionEvent::PaneDelta {
                    pane: PaneId(7),
                    bytes: b"after".to_vec()
                }
            );
        }
        _ => panic!("resume must not poison delivery with a lag/resync"),
    }
    // Closing the only visible lease leaves the hidden lease and SSH alive,
    // but withdraws its output demand immediately.
    first.detach();
    for expected in [
        "refresh-client -A '%7:pause'",
        "refresh-client -A '%8:pause'",
        "refresh-client -f no-output",
        "refresh-client -B tntmux-ptitle",
        "refresh-client -B tntmux-pcmd",
    ] {
        assert_eq!(lines.next_line().await.unwrap().unwrap(), expected);
        assert!(
            connection.active.load(Ordering::SeqCst),
            "release has no waiting API caller but must retain heartbeat through its hide ACKs"
        );
        stdout_peer.write_all(REPLY).await.unwrap();
    }
    second.snapshot().await.unwrap();
    assert!(!connection.active.load(Ordering::SeqCst));
    assert!(!control.closed.load(Ordering::SeqCst));
    assert!(matches!(
        first.set_output_window(Some(WindowId(2))).await,
        Err(CoreError::Closed)
    ));
    control.force_abort();
    tokio::task::yield_now().await;
    assert_eq!(connection.removed.load(Ordering::SeqCst), 1);
}

#[tokio::test]
async fn a_skipping_lease_pauses_its_window_until_its_next_snapshot_unless_another_lease_shows_it()
{
    use tokio::io::{AsyncBufReadExt, BufReader};
    let core = CoreClient::new(Arc::new(CountingTransport {
        connects: AtomicUsize::new(0),
    }));
    let layout = "80x24,0,0{39x24,0,0,7,40x24,40,0,8}";
    let layout = format!(
        "{:04x},{layout}",
        crate::control::layout::layout_checksum(layout)
    );
    let window = format!("@2\t2\t1\t{layout}\t{layout}\twork");
    let model = seeded_model(&window, &[(7, 2, "old left"), (8, 2, "old right")]);
    let (stdin, stdin_peer) = tokio::io::duplex(4096);
    let (stdout, mut stdout_peer) = tokio::io::duplex(4096);
    let control = start_session_actor(
        SessionKey {
            host: Host::default(),
            socket_name: None,
            session: SessionId(0),
        },
        Arc::new(VisibilityActivityConnection::default()),
        Arc::clone(&core.inner.connections),
        StartedSession {
            stream: ExecStream::new(
                Box::new(stdin),
                Box::new(stdout),
                Box::new(tokio::io::empty()),
                std::future::ready(Ok(None)),
            ),
            parser: FrameParser::new(),
            client: model,
        },
    );
    let (skipper, _skipper_events) = control.register().await.unwrap();
    let (other, _other_events) = control.register().await.unwrap();
    let skipper = Arc::new(skipper);
    let mut lines = BufReader::new(stdin_peer).lines();
    skipper.set_output_window(Some(WindowId(2))).await.unwrap();
    other.set_output_window(None).await.unwrap();

    // Skipping pauses the window's panes, but the client stays live (no no-output).
    skipper.skip_output().await.unwrap();
    for expected in [
        "refresh-client -A '%7:pause'",
        "refresh-client -A '%8:pause'",
    ] {
        assert_eq!(lines.next_line().await.unwrap().unwrap(), expected);
        stdout_peer
            .write_all(b"%begin 1 0 1\n%end 1 0 1\n")
            .await
            .unwrap();
    }
    // A second skip changes nothing.
    skipper.skip_output().await.unwrap();

    // The next snapshot continues and re-captures, then answers live.
    let snapshot = {
        let lease = Arc::clone(&skipper);
        tntmux_testkit::spawn(async move { lease.snapshot().await })
    };
    for expected in [
        "refresh-client -A '%7:continue'",
        "capture %7",
        "refresh-client -A '%8:continue'",
        "capture %8",
    ] {
        let line = lines.next_line().await.unwrap().unwrap();
        assert!(
            !snapshot.is_finished(),
            "a snapshot waits for the fresh capture"
        );
        stdout_peer
            .write_all(&respond(&line, expected, "fresh"))
            .await
            .unwrap();
    }
    let resumed = snapshot.await.unwrap();
    assert!(
        resumed.windows[0]
            .panes
            .iter()
            .all(|pane| pane.seed_rows == [b"fresh".to_vec()] && !pane.paused),
        "{resumed:?}"
    );

    // Another lease showing the window keeps its output flowing.
    other.set_output_window(Some(WindowId(2))).await.unwrap();
    skipper.skip_output().await.unwrap();
    skipper
        .send_bytes(PaneId(7), b"x".to_vec(), Duration::ZERO)
        .await
        .unwrap();
    assert!(
        lines
            .next_line()
            .await
            .unwrap()
            .unwrap()
            .starts_with("send-keys"),
        "nothing paused while another lease shows the window"
    );
    // When that lease hides, only the skipping lease shows it: now it pauses.
    stdout_peer
        .write_all(b"%begin 1 0 1\n%end 1 0 1\n")
        .await
        .unwrap();
    let other = Arc::new(other);
    let hide = {
        let lease = Arc::clone(&other);
        tntmux_testkit::spawn(async move { lease.set_output_window(None).await })
    };
    for expected in [
        "refresh-client -A '%7:pause'",
        "refresh-client -A '%8:pause'",
    ] {
        assert_eq!(lines.next_line().await.unwrap().unwrap(), expected);
        stdout_peer
            .write_all(b"%begin 1 0 1\n%end 1 0 1\n")
            .await
            .unwrap();
    }
    hide.await.unwrap();
    // Choosing an output window ends skipping as a snapshot does.
    let shown = {
        let lease = Arc::clone(&skipper);
        tntmux_testkit::spawn(async move { lease.set_output_window(Some(WindowId(2))).await })
    };
    for expected in [
        "refresh-client -A '%7:continue'",
        "capture %7",
        "refresh-client -A '%8:continue'",
        "capture %8",
    ] {
        let line = lines.next_line().await.unwrap().unwrap();
        stdout_peer
            .write_all(&respond(&line, expected, "again"))
            .await
            .unwrap();
    }
    assert!(shown.await.is_ok());
}
