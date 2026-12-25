use std::sync::Arc;
use std::sync::atomic::{AtomicUsize, Ordering};
use std::time::Duration;

use tokio::io::AsyncWriteExt;

use crate::control::frame::{FrameParser, PaneId, SessionId};
use crate::transport::{Connection, ExecStream, Host};

use super::attach::StartedSession;
use super::delivery::{Delivery, EventReceiver};
use super::error::CoreError;
use super::events::CloseReason;
use super::fixtures_tests::{CountingTransport, REPLY, operation_permit, seeded_model};
use super::task::{SessionControl, start_session_actor};
use super::watchdog::REPLY_OVERDUE;
use super::{CoreClient, REQUEST_TIMEOUT, SessionKey};

/// A seeded actor (window @2, pane %7) over in-memory pipes, on its host's
/// pooled connection.
struct WatchdogActor {
    core: CoreClient,
    transport: Arc<CountingTransport>,
    connection: Arc<dyn Connection>,
    control: Arc<SessionControl>,
    /// What the actor writes to tmux, line by line.
    lines: tokio::io::Lines<tokio::io::BufReader<tokio::io::DuplexStream>>,
    /// What tmux writes back.
    tmux: tokio::io::DuplexStream,
}

impl WatchdogActor {
    async fn start() -> Self {
        use tokio::io::AsyncBufReadExt;
        let transport = Arc::new(CountingTransport {
            connects: AtomicUsize::new(0),
        });
        let core = CoreClient::new(transport.clone());
        let (connection, _) = pooled(&core, &transport).await;
        let layout = "80x24,0,0,7";
        let layout = format!(
            "{:04x},{layout}",
            crate::control::layout::layout_checksum(layout)
        );
        let window = format!("@2\t2\t1\t{layout}\t{layout}\twork");
        let model = seeded_model(&window, &[(7, 2, "old")]);
        let (stdin, stdin_peer) = tokio::io::duplex(4096);
        let (stdout, tmux) = tokio::io::duplex(4096);
        let control = start_session_actor(
            SessionKey {
                host: Host::default(),
                socket_name: None,
                session: SessionId(0),
            },
            Arc::clone(&connection),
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
        Self {
            core,
            transport,
            connection,
            control,
            lines: tokio::io::BufReader::new(stdin_peer).lines(),
            tmux,
        }
    }
}

/// The host's pooled connection now, and how many the pool has made.
async fn pooled(core: &CoreClient, transport: &CountingTransport) -> (Arc<dyn Connection>, usize) {
    let connection = core
        .inner
        .connections
        .get(&Host::default(), &operation_permit())
        .await
        .unwrap();
    (connection, transport.connects.load(Ordering::SeqCst))
}

async fn closed(events: &mut EventReceiver) -> CloseReason {
    let closed = async {
        loop {
            if let Delivery::Closed(reason) = events.recv().await {
                break reason;
            }
        }
    };
    tokio::time::timeout(REQUEST_TIMEOUT, closed).await.unwrap()
}

#[tokio::test(start_paused = true)]
async fn an_overdue_reply_on_a_silent_stream_ends_the_session_as_a_retryable_transport_loss() {
    let mut actor = WatchdogActor::start().await;
    let (lease, mut events) = actor.control.register().await.unwrap();
    let lease = Arc::new(lease);
    let started = tokio::time::Instant::now();
    // Going dormant over a wedged stream: neither reply ever comes.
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
        assert_eq!(actor.lines.next_line().await.unwrap().unwrap(), expected);
    }
    assert_eq!(closed(&mut events).await, CloseReason::TransportLost);
    let elapsed = started.elapsed();
    assert!(
        elapsed >= REPLY_OVERDUE && elapsed < REQUEST_TIMEOUT,
        "{elapsed:?}"
    );
    // The request waiting on the stream fails retryable before it would time out, as
    // does the next: the app's recovery reattaches instead of retrying this lease.
    assert!(matches!(hide.await, Err(CoreError::TransportLost(_))));
    assert!(matches!(
        lease.snapshot().await,
        Err(CoreError::TransportLost(_))
    ));
    assert!(actor.control.closed.load(Ordering::SeqCst));
    // Its SSH connection is healthy: the pool keeps it for the reattach.
    let (connection, connects) = pooled(&actor.core, &actor.transport).await;
    assert!(Arc::ptr_eq(&connection, &actor.connection));
    assert_eq!(connects, 1);
    // The teardown ends the stream (russh then kills its tmux client).
    assert_eq!(actor.lines.next_line().await.unwrap(), None);
}

#[tokio::test(start_paused = true)]
async fn a_reply_in_time_a_stream_still_delivering_or_nothing_in_flight_keeps_the_session() {
    let mut actor = WatchdogActor::start().await;
    let (lease, mut events) = actor.control.register().await.unwrap();
    let lease = Arc::new(lease);
    let flow = "refresh-client -f pause-after=1";

    // A slow reply, just inside the deadline.
    lease.enable_flow_control(1).await.unwrap();
    assert_eq!(actor.lines.next_line().await.unwrap().unwrap(), flow);
    tokio::time::sleep(REPLY_OVERDUE - Duration::from_secs(1)).await;
    actor.tmux.write_all(REPLY).await.unwrap();

    // A reply three deadlines late behind a backlog that keeps arriving.
    lease.enable_flow_control(1).await.unwrap();
    assert_eq!(actor.lines.next_line().await.unwrap().unwrap(), flow);
    for _ in 0..6 {
        tokio::time::sleep(REPLY_OVERDUE / 2).await;
        actor.tmux.write_all(b"%output %7 x\n").await.unwrap();
    }
    actor.tmux.write_all(REPLY).await.unwrap();

    // Nothing in flight: silence is no wedge.
    tokio::time::sleep(Duration::from_secs(600)).await;

    // The deadline passes while the actor is stuck writing a long paste, and stays
    // passed while it writes a second one, with the overdue reply already waiting to be
    // read: that is no wedge either.
    lease.enable_flow_control(1).await.unwrap();
    assert_eq!(actor.lines.next_line().await.unwrap().unwrap(), flow);
    let paste = vec![b'x'; 16 * 1024];
    let keys = crate::control::input::encode_keys(PaneId(7), &paste);
    let sends: Vec<_> = (0..2)
        .map(|_| {
            let lease = Arc::clone(&lease);
            let paste = paste.clone();
            tntmux_testkit::spawn(async move {
                lease.send_bytes(PaneId(7), paste, Duration::ZERO).await
            })
        })
        .collect();
    actor.tmux.write_all(REPLY).await.unwrap();
    tokio::time::sleep(REPLY_OVERDUE + Duration::from_secs(5)).await;
    assert!(
        sends.iter().all(|send| !send.is_finished()),
        "the pastes fill the stream's stdin"
    );
    for _ in 0..2 {
        for key in &keys {
            assert_eq!(&actor.lines.next_line().await.unwrap().unwrap(), key);
        }
        tokio::time::sleep(Duration::from_secs(2)).await;
    }
    for send in sends {
        send.await.unwrap();
    }
    actor
        .tmux
        .write_all(&REPLY.repeat(2 * keys.len()))
        .await
        .unwrap();

    tokio::time::sleep(Duration::from_secs(60)).await;
    assert!(!actor.control.closed.load(Ordering::SeqCst));
    lease.snapshot().await.unwrap();
    while let Ok(delivery) = tokio::time::timeout(Duration::ZERO, events.recv()).await {
        assert!(!matches!(delivery, Delivery::Closed(_)), "{delivery:?}");
    }

    // A stream that ends is a lost transport too, but that one drops its connection.
    drop(actor.tmux);
    assert_eq!(closed(&mut events).await, CloseReason::TransportLost);
    let (connection, connects) = pooled(&actor.core, &actor.transport).await;
    assert!(!Arc::ptr_eq(&connection, &actor.connection));
    assert_eq!(connects, 2);
}

#[tokio::test(start_paused = true)]
async fn reply_watchdog_overdue_ms_tracks_unarmed_and_silence_baseline() {
    use super::watchdog::ReplyWatchdog;

    let mut watchdog = ReplyWatchdog::new();
    assert_eq!(watchdog.overdue_ms(), 0);

    tokio::time::advance(Duration::from_secs(5)).await;
    watchdog.track(1);
    tokio::time::advance(Duration::from_secs(3)).await;
    // Armed at 5 s while heard at 0 s: baseline is 5 s, so 3,000 ms elapsed.
    assert_eq!(watchdog.overdue_ms(), 3_000);

    watchdog.heard();
    tokio::time::advance(Duration::from_secs(2)).await;
    // Heard at 8 s after arming at 5 s: baseline is 8 s, so 2,000 ms elapsed.
    assert_eq!(watchdog.overdue_ms(), 2_000);

    watchdog.track(0);
    assert_eq!(watchdog.overdue_ms(), 0);
}
