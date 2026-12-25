use std::sync::atomic::{AtomicBool, AtomicUsize, Ordering};
use std::sync::{Arc, Mutex};
use std::time::Duration;

use async_trait::async_trait;
use tokio::sync::{Mutex as AsyncMutex, Notify, mpsc};

use crate::control::frame::{FrameParser, PaneId, SessionId};
use crate::control::model::{DEFAULT_SEED_DEPTH, SessionClient};
use crate::failure::Deadline;
use crate::transport::{Connection, ExecOutput, ExecStream, Host, Transport, TransportError};

use super::actor::ActorCommand;
use super::attach::StartedSession;
use super::delivery::{Delivery, DeliveryState, EventReceiver};
use super::error::CoreError;
use super::events::CloseReason;
use super::fixtures_tests::{CountingTransport, TrackedConnection};
use super::lease::SessionLease;
use super::lifecycle::LifecyclePhase;
use super::task::{
    SessionControl, SessionTaskState, TaskRestorePause, command_channel, start_session_actor,
};
use super::{CoreClient, SessionKey, TestPause, lock};

struct LifecycleConnection {
    block_next: Arc<AtomicBool>,
    started: Arc<Notify>,
    release: Arc<Notify>,
}

#[async_trait]
impl Connection for LifecycleConnection {
    async fn exec(&self, _argv: &[String]) -> Result<ExecOutput, TransportError> {
        if self.block_next.swap(false, Ordering::SeqCst) {
            self.started.notify_one();
            self.release.notified().await;
        }
        Ok(ExecOutput {
            exit_code: Some(0),
            stdout: Vec::new(),
            stderr: Vec::new(),
        })
    }

    async fn open_stream(&self, _argv: &[String]) -> Result<ExecStream, TransportError> {
        unreachable!("lifecycle gate test does not open streams")
    }
}

struct LifecycleTransport {
    connects: AtomicUsize,
    block_next: Arc<AtomicBool>,
    started: Arc<Notify>,
    release: Arc<Notify>,
}

#[async_trait]
impl Transport for LifecycleTransport {
    async fn connect(&self, _host: &Host) -> Result<Arc<dyn Connection>, TransportError> {
        self.connects.fetch_add(1, Ordering::SeqCst);
        Ok(Arc::new(LifecycleConnection {
            block_next: Arc::clone(&self.block_next),
            started: Arc::clone(&self.started),
            release: Arc::clone(&self.release),
        }))
    }
}

struct DropCounter(Arc<AtomicUsize>);

impl Drop for DropCounter {
    fn drop(&mut self) {
        self.0.fetch_add(1, Ordering::SeqCst);
    }
}

/// A blocking task that cancelling can't stop, like a stuck actor or operation. It runs until the test releases it or ends.
struct Held {
    release: std::sync::mpsc::SyncSender<()>,
    ended: tokio::sync::oneshot::Receiver<()>,
}

impl Held {
    /// Starts the task on a blocking thread, and returns once it waits. On release, it runs `then` and ends.
    fn start(then: impl FnOnce() + Send + 'static) -> (tokio::task::JoinHandle<()>, Held) {
        let (release, released) = std::sync::mpsc::sync_channel(1);
        let (started_tx, started_rx) = std::sync::mpsc::sync_channel(1);
        let (ended_tx, ended) = tokio::sync::oneshot::channel::<()>();
        let task = tokio::task::spawn_blocking(move || {
            let _ended = ended_tx;
            started_tx.send(()).unwrap();
            let _ = released.recv();
            then();
        });
        started_rx
            .recv_timeout(Duration::from_secs(1))
            .expect("the held task did not start");
        (task, Held { release, ended })
    }

    /// Lets the task end.
    fn release(&self) {
        let _ = self.release.send(());
    }

    /// Lets the task end, and waits until it has.
    async fn finish(self) {
        self.release();
        let _ = self.ended.await;
    }
}

struct BlockingWriteState {
    started: Notify,
    released: AtomicBool,
    waiter: Mutex<Option<std::task::Waker>>,
    completed_writes: AtomicUsize,
    writer_drops: AtomicUsize,
}

impl BlockingWriteState {
    fn new() -> Arc<Self> {
        Arc::new(Self {
            started: Notify::new(),
            released: AtomicBool::new(false),
            waiter: Mutex::new(None),
            completed_writes: AtomicUsize::new(0),
            writer_drops: AtomicUsize::new(0),
        })
    }

    fn release(&self) {
        self.released.store(true, Ordering::SeqCst);
        if let Some(waiter) = lock(&self.waiter).take() {
            waiter.wake();
        }
    }
}

struct BlockingWriter(Arc<BlockingWriteState>);

impl tokio::io::AsyncWrite for BlockingWriter {
    fn poll_write(
        self: std::pin::Pin<&mut Self>,
        cx: &mut std::task::Context<'_>,
        bytes: &[u8],
    ) -> std::task::Poll<std::io::Result<usize>> {
        self.0.started.notify_one();
        if self.0.released.load(Ordering::SeqCst) {
            self.0.completed_writes.fetch_add(1, Ordering::SeqCst);
            std::task::Poll::Ready(Ok(bytes.len()))
        } else {
            *lock(&self.0.waiter) = Some(cx.waker().clone());
            std::task::Poll::Pending
        }
    }

    fn poll_flush(
        self: std::pin::Pin<&mut Self>,
        _cx: &mut std::task::Context<'_>,
    ) -> std::task::Poll<std::io::Result<()>> {
        std::task::Poll::Ready(Ok(()))
    }

    fn poll_shutdown(
        self: std::pin::Pin<&mut Self>,
        _cx: &mut std::task::Context<'_>,
    ) -> std::task::Poll<std::io::Result<()>> {
        std::task::Poll::Ready(Ok(()))
    }
}

impl Drop for BlockingWriter {
    fn drop(&mut self) {
        self.0.writer_drops.fetch_add(1, Ordering::SeqCst);
    }
}

struct BlockingConnectTransport {
    connects: AtomicUsize,
    started: Arc<Notify>,
    dropped: Arc<AtomicUsize>,
}

#[async_trait]
impl Transport for BlockingConnectTransport {
    async fn connect(&self, _host: &Host) -> Result<Arc<dyn Connection>, TransportError> {
        self.connects.fetch_add(1, Ordering::SeqCst);
        let _drop = DropCounter(Arc::clone(&self.dropped));
        self.started.notify_one();
        std::future::pending::<()>().await;
        unreachable!("blocked connect must be cancelled by the lifecycle boundary")
    }
}

#[tokio::test]
async fn suspend_cancels_hung_exec_clears_pool_and_keeps_client_reusable() {
    let block_next = Arc::new(AtomicBool::new(true));
    let started = Arc::new(Notify::new());
    let release = Arc::new(Notify::new());
    let transport = Arc::new(LifecycleTransport {
        connects: AtomicUsize::new(0),
        block_next,
        started: Arc::clone(&started),
        release: Arc::clone(&release),
    });
    let client = CoreClient::new(transport.clone());
    let host = Host {
        name: "host".into(),
        ..Host::default()
    };

    let executing = {
        let client = client.clone();
        let host = host.clone();
        tntmux_testkit::spawn(async move { client.exec(&host, &["true".into()]).await })
    };
    started.notified().await;
    let suspending = {
        let client = client.clone();
        tntmux_testkit::spawn(async move { client.suspend().await })
    };
    tokio::time::timeout(Duration::from_secs(1), suspending)
        .await
        .expect("suspend queued behind a hung exec")
        .unwrap();
    assert!(matches!(executing.await, Err(CoreError::Closed)));
    assert!(lock(&client.inner.connections.entries).is_empty());
    assert_eq!(client.inner.lifecycle.active.load(Ordering::SeqCst), 0);

    client.exec(&host, &["true".into()]).await.unwrap();
    assert_eq!(transport.connects.load(Ordering::SeqCst), 2);

    client.suspend().await.unwrap();
    client.suspend().await.unwrap();
    client.shutdown().await.unwrap();
    assert!(matches!(client.suspend().await, Err(CoreError::Closed)));
    assert!(matches!(
        client.exec(&host, &["true".into()]).await,
        Err(CoreError::Closed)
    ));
}

#[tokio::test]
async fn suspend_cancels_one_connect_and_all_queued_operations_without_publication() {
    let started = Arc::new(Notify::new());
    let dropped = Arc::new(AtomicUsize::new(0));
    let transport = Arc::new(BlockingConnectTransport {
        connects: AtomicUsize::new(0),
        started: Arc::clone(&started),
        dropped: Arc::clone(&dropped),
    });
    let client = CoreClient::new(transport.clone());
    let host = Host {
        name: "blocked".into(),
        ..Host::default()
    };
    let mut operations = Vec::new();
    for _ in 0..4 {
        let client = client.clone();
        let host = host.clone();
        operations.push(tntmux_testkit::spawn(async move {
            client.exec(&host, &["true".into()]).await
        }));
    }
    started.notified().await;

    tokio::time::timeout(Duration::from_secs(1), client.suspend())
        .await
        .expect("suspend did not cancel blocked connect")
        .unwrap();
    for operation in operations {
        assert!(matches!(operation.await, Err(CoreError::Closed)));
    }
    assert_eq!(transport.connects.load(Ordering::SeqCst), 1);
    assert_eq!(dropped.load(Ordering::SeqCst), 1);
    assert_eq!(client.inner.lifecycle.active.load(Ordering::SeqCst), 0);
    assert!(lock(&client.inner.connections.entries).is_empty());
    assert!(lock(&client.inner.actors).is_empty());
}

#[tokio::test]
async fn suspend_marks_leases_closed_and_force_aborts_a_stalled_actor() {
    let transport = Arc::new(CountingTransport {
        connects: AtomicUsize::new(0),
    });
    let client = CoreClient::new(transport.clone());
    let key = SessionKey {
        host: Host {
            name: "stalled".into(),
            ..Host::default()
        },
        socket_name: None,
        session: SessionId(1),
    };
    let writer = BlockingWriteState::new();
    let (stdout, stdout_peer) = tokio::io::duplex(64);
    let (stderr, stderr_peer) = tokio::io::duplex(64);
    let started = StartedSession {
        stream: ExecStream::new(
            Box::new(BlockingWriter(Arc::clone(&writer))),
            Box::new(stdout),
            Box::new(stderr),
            std::future::ready(Ok(None)),
        ),
        parser: FrameParser::new(),
        client: SessionClient::new(DEFAULT_SEED_DEPTH),
    };
    let connection_drops = Arc::new(AtomicUsize::new(0));
    let old_connection: Arc<dyn Connection> =
        Arc::new(TrackedConnection(Arc::clone(&connection_drops)));
    let weak_connection = Arc::downgrade(&old_connection);
    lock(&client.inner.connections.entries).insert(
        key.host.clone(),
        Arc::new(AsyncMutex::new(Some(
            super::pool::PooledConnection::checked(Arc::clone(&old_connection)),
        ))),
    );
    let control = start_session_actor(
        key.clone(),
        old_connection,
        Arc::clone(&client.inner.connections),
        started,
    );
    lock(&client.inner.sessions).insert(key.clone(), Arc::downgrade(&control));
    lock(&client.inner.actors).push(Arc::clone(&control));
    let (lease, mut receiver) = control.register().await.unwrap();
    let request = tntmux_testkit::spawn(async move {
        lease
            .send_bytes(PaneId(1), b"late".to_vec(), Duration::ZERO)
            .await
    });
    tokio::time::timeout(Duration::from_secs(1), writer.started.notified())
        .await
        .expect("session actor did not enter its real control-stream write");

    client
        .suspend_with_timeout(Duration::from_millis(150))
        .await
        .unwrap();
    assert!(matches!(request.await, Err(CoreError::Closed)));
    assert!(matches!(
        receiver.recv().await,
        Delivery::Closed(CloseReason::Detached)
    ));
    assert_eq!(writer.writer_drops.load(Ordering::SeqCst), 1);
    assert_eq!(connection_drops.load(Ordering::SeqCst), 1);
    assert!(weak_connection.upgrade().is_none());
    assert!(lock(&client.inner.actors).is_empty());

    // Releasing the previously blocked side effect after the boundary
    // cannot resurrect the old actor or complete stale bytes.
    writer.release();
    tokio::task::yield_now().await;
    assert_eq!(writer.completed_writes.load(Ordering::SeqCst), 0);

    client.exec(&key.host, &["true".into()]).await.unwrap();
    assert_eq!(transport.connects.load(Ordering::SeqCst), 1);
    assert_eq!(lock(&client.inner.connections.entries).len(), 1);
    drop((stdout_peer, stderr_peer));
    client.shutdown().await.unwrap();
}

#[tokio::test]
async fn failed_drain_retains_abort_resistant_task_until_a_confirmed_retry() {
    let client = CoreClient::new(Arc::new(CountingTransport {
        connects: AtomicUsize::new(0),
    }));
    let (tx, _commands) = command_channel();
    let control = Arc::new(SessionControl {
        tx,
        closed: Arc::new(AtomicBool::new(false)),
        listeners: Mutex::new(Vec::new()),
        task: Mutex::new(SessionTaskState::new()),
    });
    let (task, held) = Held::start(|| {});
    control.install_task(task);
    lock(&client.inner.actors).push(Arc::clone(&control));

    let first = client.suspend_with_timeout(Duration::from_millis(40)).await;
    assert!(matches!(
        first,
        Err(CoreError::Timeout(Deadline::Lifecycle))
    ));
    assert!(control.closed.load(Ordering::SeqCst));
    assert_eq!(lock(&client.inner.actors).len(), 1);
    assert!(lock(&control.task).task.is_some());
    assert_eq!(client.inner.lifecycle.phase(), LifecyclePhase::Failed);
    assert!(matches!(
        client.inner.lifecycle.previous_boundary_error(),
        CoreError::Timeout(Deadline::Lifecycle)
    ));
    assert!(matches!(
        client.exec(&Host::default(), &["true".into()]).await,
        Err(CoreError::Closed)
    ));

    held.finish().await;
    client
        .suspend_with_timeout(Duration::from_millis(100))
        .await
        .unwrap();
    assert!(lock(&client.inner.actors).is_empty());
    assert!(lock(&control.task).task.is_none());
    assert_eq!(client.inner.lifecycle.phase(), LifecyclePhase::Open);
    assert!(
        client
            .exec(&Host::default(), &["true".into()])
            .await
            .unwrap()
            .success()
    );
}

#[tokio::test]
async fn concurrent_suspends_coalesce_onto_one_epoch_boundary() {
    let client = CoreClient::new(Arc::new(CountingTransport {
        connects: AtomicUsize::new(0),
    }));
    let lifecycle = Arc::clone(&client.inner.lifecycle);
    let permit = client.begin_operation().await.unwrap();
    let first = {
        let client = client.clone();
        tntmux_testkit::spawn(async move {
            client
                .suspend_with_timeout(Duration::from_millis(100))
                .await
        })
    };
    while lifecycle.phase() != LifecyclePhase::Suspending {
        tokio::task::yield_now().await;
    }
    let second = {
        let client = client.clone();
        tntmux_testkit::spawn(async move {
            client
                .suspend_with_timeout(Duration::from_millis(100))
                .await
        })
    };
    tokio::task::yield_now().await;
    drop(permit);

    first.await.unwrap();
    second.await.unwrap();
    assert_eq!(lifecycle.epoch.load(Ordering::SeqCst), 1);
    assert_eq!(lifecycle.phase(), LifecyclePhase::Open);
}

#[tokio::test]
async fn shutdown_wins_before_suspension_publishes_suspending() {
    let client = CoreClient::new(Arc::new(CountingTransport {
        connects: AtomicUsize::new(0),
    }));
    let pause = TestPause::new();
    *lock(&client.inner.lifecycle.before_suspend_publish) = Some(Arc::clone(&pause));
    let suspending = {
        let client = client.clone();
        tntmux_testkit::spawn(
            async move { client.suspend_with_timeout(Duration::from_secs(1)).await },
        )
    };
    pause.reached.notified().await;
    let shutting_down = {
        let client = client.clone();
        tntmux_testkit::spawn(
            async move { client.shutdown_with_timeout(Duration::from_secs(1)).await },
        )
    };
    while client.inner.lifecycle.phase() != LifecyclePhase::Closing {
        tokio::task::yield_now().await;
    }
    pause.resume.notify_one();

    assert!(matches!(suspending.await, Err(CoreError::Closed)));
    shutting_down.await.unwrap();
    assert_eq!(client.inner.lifecycle.phase(), LifecyclePhase::Closed);
    assert!(matches!(
        client.exec(&Host::default(), &["true".into()]).await,
        Err(CoreError::Closed)
    ));
}

#[tokio::test]
async fn shutdown_wins_before_suspension_publishes_its_reusable_result() {
    let client = CoreClient::new(Arc::new(CountingTransport {
        connects: AtomicUsize::new(0),
    }));
    let pause = TestPause::new();
    *lock(&client.inner.lifecycle.before_suspend_result_publish) = Some(Arc::clone(&pause));
    let suspending = {
        let client = client.clone();
        tntmux_testkit::spawn(
            async move { client.suspend_with_timeout(Duration::from_secs(1)).await },
        )
    };
    pause.reached.notified().await;
    let shutting_down = {
        let client = client.clone();
        tntmux_testkit::spawn(
            async move { client.shutdown_with_timeout(Duration::from_secs(1)).await },
        )
    };
    while client.inner.lifecycle.phase() != LifecyclePhase::Closing {
        tokio::task::yield_now().await;
    }
    pause.resume.notify_one();

    assert!(matches!(suspending.await, Err(CoreError::Closed)));
    shutting_down.await.unwrap();
    assert_eq!(client.inner.lifecycle.phase(), LifecyclePhase::Closed);
    assert!(matches!(
        client.exec(&Host::default(), &["true".into()]).await,
        Err(CoreError::Closed)
    ));
}

#[tokio::test]
async fn cancelled_suspension_after_phase_publication_is_retryable() {
    let client = CoreClient::new(Arc::new(CountingTransport {
        connects: AtomicUsize::new(0),
    }));
    let pause = TestPause::new();
    *lock(&client.inner.lifecycle.after_suspend_publish) = Some(Arc::clone(&pause));
    let suspending = {
        let client = client.clone();
        tntmux_testkit::spawn(
            async move { client.suspend_with_timeout(Duration::from_secs(1)).await },
        )
    };
    pause.reached.notified().await;
    assert_eq!(client.inner.lifecycle.phase(), LifecyclePhase::Suspending);

    suspending.abort();
    suspending.cancelled().await;
    assert_eq!(client.inner.lifecycle.phase(), LifecyclePhase::Failed);
    assert!(matches!(
        client.exec(&Host::default(), &["true".into()]).await,
        Err(CoreError::Closed)
    ));

    client
        .suspend_with_timeout(Duration::from_millis(100))
        .await
        .unwrap();
    assert_eq!(client.inner.lifecycle.phase(), LifecyclePhase::Open);
    assert!(
        client
            .exec(&Host::default(), &["true".into()])
            .await
            .unwrap()
            .success()
    );
}

#[tokio::test]
async fn cancelled_suspension_during_drain_is_retryable() {
    let client = CoreClient::new(Arc::new(CountingTransport {
        connects: AtomicUsize::new(0),
    }));
    let permit = client.begin_operation().await.unwrap();
    let suspending = {
        let client = client.clone();
        tntmux_testkit::spawn(
            async move { client.suspend_with_timeout(Duration::from_secs(1)).await },
        )
    };
    while client.inner.lifecycle.epoch.load(Ordering::SeqCst) == 0 {
        tokio::task::yield_now().await;
    }
    assert_eq!(client.inner.lifecycle.phase(), LifecyclePhase::Suspending);

    suspending.abort();
    suspending.cancelled().await;
    assert_eq!(client.inner.lifecycle.phase(), LifecyclePhase::Failed);
    drop(permit);

    client
        .suspend_with_timeout(Duration::from_millis(100))
        .await
        .unwrap();
    assert_eq!(client.inner.lifecycle.phase(), LifecyclePhase::Open);
    assert!(
        client
            .exec(&Host::default(), &["true".into()])
            .await
            .unwrap()
            .success()
    );
}

#[tokio::test]
async fn cancelled_suspension_owner_cannot_regress_concurrent_shutdown() {
    let client = CoreClient::new(Arc::new(CountingTransport {
        connects: AtomicUsize::new(0),
    }));
    let pause = TestPause::new();
    *lock(&client.inner.lifecycle.after_suspend_publish) = Some(Arc::clone(&pause));
    let suspending = {
        let client = client.clone();
        tntmux_testkit::spawn(
            async move { client.suspend_with_timeout(Duration::from_secs(1)).await },
        )
    };
    pause.reached.notified().await;
    let shutting_down = {
        let client = client.clone();
        tntmux_testkit::spawn(
            async move { client.shutdown_with_timeout(Duration::from_secs(1)).await },
        )
    };
    while client.inner.lifecycle.phase() != LifecyclePhase::Closing {
        tokio::task::yield_now().await;
    }

    suspending.abort();
    suspending.cancelled().await;
    shutting_down.await.unwrap();
    assert_eq!(client.inner.lifecycle.phase(), LifecyclePhase::Closed);
    assert!(matches!(
        client.exec(&Host::default(), &["true".into()]).await,
        Err(CoreError::Closed)
    ));
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn cancelled_actor_drain_cannot_republish_a_task_after_force_shutdown() {
    let client = CoreClient::new(Arc::new(CountingTransport {
        connects: AtomicUsize::new(0),
    }));
    let (tx, _commands) = command_channel();
    let control = Arc::new(SessionControl {
        tx,
        closed: Arc::new(AtomicBool::new(false)),
        listeners: Mutex::new(Vec::new()),
        task: Mutex::new(SessionTaskState::new()),
    });
    let retained_lease = SessionLease {
        control: Arc::clone(&control),
        subscriber: 91,
        delivery: DeliveryState::new(),
        detached: AtomicBool::new(false),
    };
    let restore_pause = TaskRestorePause::new();
    lock(&control.task).before_restore = Some(Arc::clone(&restore_pause));
    let actor_drops = Arc::new(AtomicUsize::new(0));
    let actor_drops_in_task = Arc::clone(&actor_drops);
    let (started_tx, started_rx) = std::sync::mpsc::sync_channel(1);
    let (release_tx, release_rx) = std::sync::mpsc::sync_channel(1);
    control.install_task(tokio::task::spawn_blocking(move || {
        let _drop = DropCounter(actor_drops_in_task);
        started_tx.send(()).unwrap();
        let _ = release_rx.recv();
    }));
    started_rx
        .recv_timeout(Duration::from_secs(1))
        .expect("abort-resistant actor did not start");
    lock(&client.inner.actors).push(Arc::clone(&control));

    let suspending = {
        let client = client.clone();
        tntmux_testkit::spawn(
            async move { client.suspend_with_timeout(Duration::from_secs(1)).await },
        )
    };
    while lock(&control.task).task.is_some() {
        tokio::task::yield_now().await;
    }

    // Cancel after `terminate` has taken the join handle. Its owner pauses
    // immediately before the one-lock restore/revocation decision.
    suspending.abort();
    tokio::time::timeout(Duration::from_secs(1), async {
        while !restore_pause.reached.load(Ordering::Acquire) {
            tokio::task::yield_now().await;
        }
    })
    .await
    .expect("cancelled task owner did not reach its restore boundary");

    // Emergency cleanup completes entirely through that former race
    // window while an old lease keeps the control allocation alive.
    client.force_shutdown();
    assert_eq!(client.inner.lifecycle.phase(), LifecyclePhase::Closed);
    assert!(lock(&client.inner.actors).is_empty());
    assert!(retained_lease.control.closed.load(Ordering::SeqCst));
    {
        let state = lock(&retained_lease.control.task);
        assert!(state.revoked);
        assert!(state.task.is_none());
        assert!(state.abort.is_none());
    }
    client.force_shutdown();
    assert!(lock(&client.inner.actors).is_empty());

    restore_pause.resumed.store(true, Ordering::Release);
    suspending.cancelled().await;
    {
        let state = lock(&retained_lease.control.task);
        assert!(state.revoked);
        assert!(state.task.is_none());
        assert!(state.abort.is_none());
    }

    release_tx.send(()).unwrap();
    tokio::time::timeout(Duration::from_secs(1), async {
        while actor_drops.load(Ordering::SeqCst) == 0 {
            tokio::task::yield_now().await;
        }
    })
    .await
    .expect("abort-resistant actor did not release after the test gate opened");
    assert_eq!(actor_drops.load(Ordering::SeqCst), 1);
    assert!(matches!(
        client.exec(&Host::default(), &["true".into()]).await,
        Err(CoreError::Closed)
    ));
}

#[tokio::test]
async fn one_shutdown_retry_drains_ownership_after_the_first_future_is_cancelled() {
    let client = CoreClient::new(Arc::new(CountingTransport {
        connects: AtomicUsize::new(0),
    }));
    let key = SessionKey {
        host: Host {
            name: "cancelled-terminal-boundary".into(),
            ..Host::default()
        },
        socket_name: None,
        session: SessionId(32),
    };
    let connection_drops = Arc::new(AtomicUsize::new(0));
    let connection: Arc<dyn Connection> =
        Arc::new(TrackedConnection(Arc::clone(&connection_drops)));
    lock(&client.inner.connections.entries).insert(
        key.host.clone(),
        Arc::new(AsyncMutex::new(Some(
            super::pool::PooledConnection::checked(Arc::clone(&connection)),
        ))),
    );
    drop(connection);

    let listener = DeliveryState::new();
    let (event_tx, event_rx) = mpsc::channel(1);
    let mut receiver = EventReceiver {
        rx: event_rx,
        state: Arc::clone(&listener),
    };
    let (tx, _commands) = command_channel();
    let control = Arc::new(SessionControl {
        tx,
        closed: Arc::new(AtomicBool::new(false)),
        listeners: Mutex::new(vec![Arc::downgrade(&listener)]),
        task: Mutex::new(SessionTaskState::new()),
    });
    let actor_drops = Arc::new(AtomicUsize::new(0));
    let actor_drop = DropCounter(Arc::clone(&actor_drops));
    let (task, held) = Held::start(move || drop(actor_drop));
    control.install_task(task);
    lock(&client.inner.sessions).insert(key.clone(), Arc::downgrade(&control));
    lock(&client.inner.session_locks).insert(key, Arc::new(AsyncMutex::new(())));
    lock(&client.inner.actors).push(Arc::clone(&control));

    let first = {
        let client = client.clone();
        tntmux_testkit::spawn(
            async move { client.shutdown_with_timeout(Duration::from_secs(1)).await },
        )
    };
    assert!(matches!(
        tokio::time::timeout(Duration::from_secs(1), receiver.recv())
            .await
            .expect("shutdown did not close the live listener"),
        Delivery::Closed(CloseReason::Detached)
    ));
    while lock(&control.task).task.is_some() {
        tokio::task::yield_now().await;
    }
    first.abort();
    first.cancelled().await;
    assert_eq!(client.inner.lifecycle.phase(), LifecyclePhase::Closing);
    assert!(lock(&control.task).task.is_some());
    assert_eq!(lock(&client.inner.actors).len(), 1);
    assert_eq!(lock(&client.inner.connections.entries).len(), 1);

    // The retry takes the task while it still runs, and drains it once it ends.
    let retry = {
        let client = client.clone();
        tntmux_testkit::spawn(
            async move { client.shutdown_with_timeout(Duration::from_secs(1)).await },
        )
    };
    tokio::time::timeout(Duration::from_secs(1), async {
        while lock(&control.task).task.is_some() {
            tokio::task::yield_now().await;
        }
    })
    .await
    .expect("the retry did not take the task");
    held.release();
    retry.await.unwrap();
    assert_eq!(client.inner.lifecycle.phase(), LifecyclePhase::Closed);
    assert!(lock(&client.inner.actors).is_empty());
    assert!(lock(&client.inner.sessions).is_empty());
    assert!(lock(&client.inner.session_locks).is_empty());
    assert!(lock(&client.inner.connections.entries).is_empty());
    assert!(lock(&control.task).task.is_none());
    assert_eq!(connection_drops.load(Ordering::SeqCst), 1);
    assert_eq!(actor_drops.load(Ordering::SeqCst), 1);
    assert!(matches!(
        client.exec(&Host::default(), &["true".into()]).await,
        Err(CoreError::Closed)
    ));
    drop(event_tx);
}

#[tokio::test]
async fn emergency_shutdown_from_open_releases_live_actor_listener_gate_and_pool() {
    let client = CoreClient::new(Arc::new(CountingTransport {
        connects: AtomicUsize::new(0),
    }));
    let key = SessionKey {
        host: Host {
            name: "rejected-graceful-entry".into(),
            ..Host::default()
        },
        socket_name: None,
        session: SessionId(30),
    };
    let connection_drops = Arc::new(AtomicUsize::new(0));
    let connection: Arc<dyn Connection> =
        Arc::new(TrackedConnection(Arc::clone(&connection_drops)));
    let weak_connection = Arc::downgrade(&connection);
    lock(&client.inner.connections.entries).insert(
        key.host.clone(),
        Arc::new(AsyncMutex::new(Some(
            super::pool::PooledConnection::checked(Arc::clone(&connection)),
        ))),
    );
    drop(connection);

    let listener = DeliveryState::new();
    let (event_tx, event_rx) = mpsc::channel(1);
    let mut receiver = EventReceiver {
        rx: event_rx,
        state: Arc::clone(&listener),
    };
    let (tx, _commands) = command_channel();
    let control = Arc::new(SessionControl {
        tx,
        closed: Arc::new(AtomicBool::new(false)),
        listeners: Mutex::new(vec![Arc::downgrade(&listener)]),
        task: Mutex::new(SessionTaskState::new()),
    });
    let actor_drops = Arc::new(AtomicUsize::new(0));
    let actor_drops_in_task = Arc::clone(&actor_drops);
    control.spawn_task(async move {
        let _drop = DropCounter(actor_drops_in_task);
        std::future::pending::<()>().await;
    });
    lock(&client.inner.sessions).insert(key.clone(), Arc::downgrade(&control));
    lock(&client.inner.session_locks).insert(key, Arc::new(AsyncMutex::new(())));
    lock(&client.inner.actors).push(Arc::clone(&control));
    tokio::task::yield_now().await;

    // This is the state seen by FFI when RuntimeOwner rejects graceful
    // entry before the core shutdown future is ever polled.
    client.force_shutdown();
    assert_eq!(client.inner.lifecycle.phase(), LifecyclePhase::Closed);
    assert!(lock(&client.inner.actors).is_empty());
    assert!(lock(&client.inner.sessions).is_empty());
    assert!(lock(&client.inner.session_locks).is_empty());
    assert!(lock(&client.inner.connections.entries).is_empty());
    assert!(lock(&control.task).task.is_none());
    assert!(lock(&control.task).abort.is_none());
    assert!(matches!(
        receiver.recv().await,
        Delivery::Closed(CloseReason::Detached)
    ));
    assert!(matches!(
        client.exec(&Host::default(), &["true".into()]).await,
        Err(CoreError::Closed)
    ));
    assert_eq!(connection_drops.load(Ordering::SeqCst), 1);
    assert!(weak_connection.upgrade().is_none());
    tokio::task::yield_now().await;
    assert_eq!(actor_drops.load(Ordering::SeqCst), 1);
    drop(event_tx);
}

#[tokio::test]
async fn emergency_shutdown_releases_ownership_after_an_actual_failed_terminal_drain() {
    let client = CoreClient::new(Arc::new(CountingTransport {
        connects: AtomicUsize::new(0),
    }));
    let key = SessionKey {
        host: Host {
            name: "emergency-cleanup".into(),
            ..Host::default()
        },
        socket_name: None,
        session: SessionId(31),
    };
    let connection_drops = Arc::new(AtomicUsize::new(0));
    let connection: Arc<dyn Connection> =
        Arc::new(TrackedConnection(Arc::clone(&connection_drops)));
    let weak_connection = Arc::downgrade(&connection);
    lock(&client.inner.connections.entries).insert(
        key.host.clone(),
        Arc::new(AsyncMutex::new(Some(
            super::pool::PooledConnection::checked(Arc::clone(&connection)),
        ))),
    );
    drop(connection);

    let listener = DeliveryState::new();
    let (event_tx, event_rx) = mpsc::channel(1);
    let mut receiver = EventReceiver {
        rx: event_rx,
        state: Arc::clone(&listener),
    };
    let (tx, _commands) = command_channel();
    let control = Arc::new(SessionControl {
        tx,
        closed: Arc::new(AtomicBool::new(false)),
        listeners: Mutex::new(vec![Arc::downgrade(&listener)]),
        task: Mutex::new(SessionTaskState::new()),
    });
    let actor_drops = Arc::new(AtomicUsize::new(0));
    let actor_drop = DropCounter(Arc::clone(&actor_drops));
    let (task, held) = Held::start(move || drop(actor_drop));
    control.install_task(task);
    lock(&client.inner.sessions).insert(key.clone(), Arc::downgrade(&control));
    lock(&client.inner.session_locks).insert(key, Arc::new(AsyncMutex::new(())));
    lock(&client.inner.actors).push(Arc::clone(&control));

    let graceful = client
        .shutdown_with_timeout(Duration::from_millis(40))
        .await;
    assert!(matches!(
        graceful,
        Err(CoreError::Timeout(Deadline::Lifecycle))
    ));
    assert!(lock(&control.task).task.is_some());

    client.force_shutdown();
    assert_eq!(client.inner.lifecycle.phase(), LifecyclePhase::Closed);
    assert!(lock(&client.inner.actors).is_empty());
    assert!(lock(&client.inner.sessions).is_empty());
    assert!(lock(&client.inner.session_locks).is_empty());
    assert!(lock(&client.inner.connections.entries).is_empty());
    assert!(lock(&control.task).task.is_none());
    assert!(lock(&control.task).abort.is_none());
    assert!(matches!(
        receiver.recv().await,
        Delivery::Closed(CloseReason::Detached)
    ));
    assert!(matches!(
        client.exec(&Host::default(), &["true".into()]).await,
        Err(CoreError::Closed)
    ));
    assert_eq!(connection_drops.load(Ordering::SeqCst), 1);
    assert!(weak_connection.upgrade().is_none());

    held.finish().await;
    assert_eq!(actor_drops.load(Ordering::SeqCst), 1);
    client.force_shutdown();
    assert!(matches!(
        client.exec(&Host::default(), &["true".into()]).await,
        Err(CoreError::Closed)
    ));
    drop(event_tx);
}

#[tokio::test]
async fn queued_suspend_and_terminal_shutdown_share_one_aggregate_deadline() {
    let client = CoreClient::new(Arc::new(CountingTransport {
        connects: AtomicUsize::new(0),
    }));
    let permit = client.begin_operation().await.unwrap();
    let (operation, held) = Held::start(move || drop(permit));

    let (tx, mut commands) = command_channel();
    let listener = DeliveryState::new();
    let (event_tx, event_rx) = mpsc::channel(1);
    let control = Arc::new(SessionControl {
        tx,
        closed: Arc::new(AtomicBool::new(false)),
        listeners: Mutex::new(vec![Arc::downgrade(&listener)]),
        task: Mutex::new(SessionTaskState::new()),
    });
    control.spawn_task(async move {
        while let Some(command) = commands.recv().await {
            if matches!(command, ActorCommand::Shutdown { .. }) {
                break;
            }
        }
        drop(event_tx);
    });
    lock(&client.inner.actors).push(control);
    let mut receiver = EventReceiver {
        rx: event_rx,
        state: listener,
    };

    let started = tokio::time::Instant::now();
    let suspending = {
        let client = client.clone();
        tntmux_testkit::spawn(async move {
            client
                .suspend_with_timeout(Duration::from_millis(120))
                .await
        })
    };
    while client.inner.lifecycle.phase() == LifecyclePhase::Open {
        tokio::task::yield_now().await;
    }
    let shutting_down = {
        let client = client.clone();
        tntmux_testkit::spawn(async move {
            client
                .shutdown_with_timeout(Duration::from_millis(120))
                .await
        })
    };

    assert!(matches!(
        tokio::time::timeout(Duration::from_millis(30), receiver.recv())
            .await
            .expect("live actor listener was not closed immediately"),
        Delivery::Closed(CloseReason::Detached)
    ));
    let (suspend_result, shutdown_result) =
        tokio::time::timeout_at(started + Duration::from_millis(180), async {
            tokio::join!(suspending, shutting_down)
        })
        .await
        .expect("queued lifecycle calls exceeded one aggregate window");
    assert!(matches!(suspend_result, Err(CoreError::Closed)));
    assert!(matches!(
        shutdown_result,
        Err(CoreError::Timeout(Deadline::Lifecycle))
    ));
    assert!(started.elapsed() < Duration::from_millis(180));
    assert!(matches!(
        client.exec(&Host::default(), &["true".into()]).await,
        Err(CoreError::Closed)
    ));

    held.release();
    operation.await.unwrap();
    client
        .shutdown_with_timeout(Duration::from_millis(100))
        .await
        .unwrap();
    client
        .shutdown_with_timeout(Duration::from_millis(100))
        .await
        .unwrap();
    assert_eq!(client.inner.lifecycle.phase(), LifecyclePhase::Closed);
}

#[tokio::test]
async fn last_lease_release_cannot_hide_a_draining_actor_from_suspend() {
    let client = CoreClient::new(Arc::new(CountingTransport {
        connects: AtomicUsize::new(0),
    }));
    let (tx, mut commands) = command_channel();
    let control = Arc::new(SessionControl {
        tx,
        closed: Arc::new(AtomicBool::new(false)),
        listeners: Mutex::new(Vec::new()),
        task: Mutex::new(SessionTaskState::new()),
    });
    let release_seen = Arc::new(Notify::new());
    let task_dropped = Arc::new(AtomicUsize::new(0));
    {
        let release_seen = Arc::clone(&release_seen);
        let task_dropped = Arc::clone(&task_dropped);
        control.spawn_task(async move {
            let _drop = DropCounter(task_dropped);
            assert!(matches!(
                commands.recv().await,
                Some(ActorCommand::Release { subscriber: 9 })
            ));
            release_seen.notify_one();
            std::future::pending::<()>().await;
        });
    }
    let key = SessionKey {
        host: Host {
            name: "release-race".into(),
            ..Host::default()
        },
        socket_name: None,
        session: SessionId(9),
    };
    lock(&client.inner.sessions).insert(key.clone(), Arc::downgrade(&control));
    lock(&client.inner.actors).push(Arc::clone(&control));
    let weak = Arc::downgrade(&control);
    drop(SessionLease {
        control: Arc::clone(&control),
        subscriber: 9,
        delivery: DeliveryState::new(),
        detached: AtomicBool::new(false),
    });
    tokio::time::timeout(Duration::from_secs(5), release_seen.notified())
        .await
        .expect("the fake actor did not see the release");
    drop(control);

    client.prune_session_registry();
    assert!(weak.upgrade().is_some(), "live actor lost its strong owner");
    assert!(lock(&client.inner.sessions).contains_key(&key));
    client
        .suspend_with_timeout(Duration::from_millis(150))
        .await
        .unwrap();
    assert!(weak.upgrade().is_none());
    assert_eq!(task_dropped.load(Ordering::SeqCst), 1);
}
