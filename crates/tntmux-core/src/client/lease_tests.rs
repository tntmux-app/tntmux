use std::sync::Arc;
use std::sync::atomic::AtomicUsize;
use std::time::Duration;

use crate::control::frame::{FrameParser, PaneId, SessionId};
use crate::control::model::{DEFAULT_SEED_DEPTH, SessionClient};
use crate::transport::{ExecStream, Host};

use super::attach::StartedSession;
use super::delivery::Delivery;
use super::error::CoreError;
use super::events::CloseReason;
use super::fixtures_tests::{CountingTransport, TrackedConnection};
use super::task::start_session_actor;
use super::{CoreClient, SessionKey};

#[tokio::test]
async fn actor_operation_closure_preserves_transport_loss_but_not_explicit_shutdown() {
    for explicit_shutdown in [false, true] {
        let client = CoreClient::new(Arc::new(CountingTransport {
            connects: AtomicUsize::new(0),
        }));
        let key = SessionKey {
            host: Host::default(),
            socket_name: None,
            session: SessionId(1),
        };
        let (stdout, stdout_peer) = tokio::io::duplex(64);
        let (stderr, _stderr_peer) = tokio::io::duplex(64);
        let mut seeding = SessionClient::new(DEFAULT_SEED_DEPTH);
        seeding.start_seed();
        let started = StartedSession {
            stream: ExecStream::new(
                Box::new(tokio::io::sink()),
                Box::new(stdout),
                Box::new(stderr),
                std::future::ready(Ok(None)),
            ),
            parser: FrameParser::new(),
            client: seeding,
        };
        let control = start_session_actor(
            key,
            Arc::new(TrackedConnection(Arc::new(AtomicUsize::new(0)))),
            Arc::clone(&client.inner.connections),
            started,
        );
        let (lease, mut receiver) = control.register().await.unwrap();
        let pending = lease.snapshot();
        tokio::pin!(pending);
        assert!(
            std::future::poll_fn(|cx| std::task::Poll::Ready(std::future::Future::poll(
                pending.as_mut(),
                cx
            )))
            .await
            .is_pending()
        );
        // FIFO registration acknowledges that the unseeded snapshot has
        // entered the actual actor, not a fake error-injection boundary.
        let (_sibling, _events) = control.register().await.unwrap();
        if explicit_shutdown {
            control.begin_shutdown();
        }
        drop(stdout_peer);
        let expected = if explicit_shutdown {
            CloseReason::Detached
        } else {
            CloseReason::TransportLost
        };
        assert!(matches!(
            tokio::time::timeout(Duration::from_secs(1), receiver.recv()).await.unwrap(),
            Delivery::Closed(reason) if reason == expected
        ));
        let pending_error = pending.await.unwrap_err();
        let later_error = lease
            .send_bytes(PaneId(1), b"uncertain".to_vec(), Duration::ZERO)
            .await
            .unwrap_err();
        for error in [pending_error, later_error] {
            if explicit_shutdown {
                assert!(matches!(error, CoreError::Closed), "{error:?}");
            } else {
                assert!(matches!(error, CoreError::TransportLost(_)), "{error:?}");
            }
        }
        lease.detach();
        assert!(matches!(lease.snapshot().await, Err(CoreError::Closed)));
        client.suspend().await.unwrap();
    }
}

#[tokio::test(start_paused = true)]
async fn register_request_and_release_sizing_timeouts_return_typed_deadlines() {
    use std::sync::Mutex;
    use std::sync::atomic::AtomicBool;
    use tokio::sync::mpsc;

    use crate::control::frame::WindowId;
    use crate::failure::Deadline;

    use super::actor::ActorCommand;
    use super::delivery::{DeliveryState, EventReceiver};
    use super::task::{SessionControl, SessionTaskState, command_channel};

    let (tx, mut rx) = command_channel();
    let control = Arc::new(SessionControl {
        tx,
        closed: Arc::new(AtomicBool::new(false)),
        listeners: Mutex::new(Vec::new()),
        task: Mutex::new(SessionTaskState::new()),
    });

    // Unanswered Register times out with Deadline::Register.
    let register_err = match control.register().await {
        Ok(_) => panic!("register should time out when actor never replies"),
        Err(err) => err,
    };
    assert!(
        matches!(register_err, CoreError::Timeout(Deadline::Register)),
        "{register_err:?}"
    );
    let _ = rx.recv().await;

    // Answer Register once to exercise Request and ReleaseSizing timeouts on the lease.
    let register_control = Arc::clone(&control);
    let register_task = tntmux_testkit::spawn(async move { register_control.register().await });
    let Some(ActorCommand::Register { reply }) = rx.recv().await else {
        panic!("expected Register command");
    };
    let (_event_tx, event_rx) = mpsc::channel(1);
    let receiver = EventReceiver {
        rx: event_rx,
        state: DeliveryState::new(),
    };
    let _ = reply.send((1, receiver));
    let (lease, _events) = register_task.await.unwrap();

    let request_err = lease
        .send_bytes(PaneId(7), b"x".to_vec(), Duration::ZERO)
        .await
        .unwrap_err();
    assert!(
        matches!(request_err, CoreError::Timeout(Deadline::Request)),
        "{request_err:?}"
    );

    let release_err = lease
        .size_window(WindowId(2), None, false)
        .await
        .unwrap_err();
    assert!(
        matches!(release_err, CoreError::Timeout(Deadline::ReleaseSizing)),
        "{release_err:?}"
    );
}
