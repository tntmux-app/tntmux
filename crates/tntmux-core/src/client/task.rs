//! Owns session actor tasks through registration, cancellation, and shutdown.

use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Mutex, Weak};

use tokio::sync::{mpsc, oneshot};
use tokio::task::{AbortHandle, JoinHandle};

use crate::transport::Connection;

use super::actor::{ActorCommand, session_actor};
use super::attach::StartedSession;
use super::delivery::DeliveryState;
use super::events::CloseReason;
use super::pool::ConnectionPool;
use super::{SessionKey, lock};

#[cfg(test)]
pub(super) struct TaskRestorePause {
    pub(super) reached: AtomicBool,
    pub(super) resumed: AtomicBool,
}

#[cfg(test)]
impl TaskRestorePause {
    pub(super) fn new() -> Arc<Self> {
        Arc::new(Self {
            reached: AtomicBool::new(false),
            resumed: AtomicBool::new(false),
        })
    }

    fn wait(&self) {
        self.reached.store(true, Ordering::Release);
        while !self.resumed.load(Ordering::Acquire) {
            std::thread::yield_now();
        }
    }
}

pub(super) struct SessionControl {
    pub(super) tx: mpsc::UnboundedSender<ActorCommand>,
    pub(super) closed: Arc<AtomicBool>,
    pub(super) listeners: Mutex<Vec<Weak<DeliveryState>>>,
    pub(super) task: Mutex<SessionTaskState>,
}

pub(super) struct SessionTaskState {
    pub(super) task: Option<JoinHandle<()>>,
    pub(super) abort: Option<AbortHandle>,
    pub(super) revoked: bool,
    #[cfg(test)]
    pub(super) before_restore: Option<Arc<TaskRestorePause>>,
}

impl SessionTaskState {
    pub(super) fn new() -> Self {
        Self {
            task: None,
            abort: None,
            revoked: false,
            #[cfg(test)]
            before_restore: None,
        }
    }
}

struct SessionTaskOwner<'a> {
    state: &'a Mutex<SessionTaskState>,
    task: Option<JoinHandle<()>>,
    #[cfg(test)]
    before_restore: Option<Arc<TaskRestorePause>>,
}

impl SessionTaskOwner<'_> {
    fn task_mut(&mut self) -> &mut JoinHandle<()> {
        self.task.as_mut().expect("task owner must hold its task")
    }

    fn discard(mut self) {
        self.task.take();
    }
}

impl Drop for SessionTaskOwner<'_> {
    fn drop(&mut self) {
        if let Some(task) = self.task.take() {
            #[cfg(test)]
            if let Some(pause) = self.before_restore.take() {
                pause.wait();
            }
            let mut state = lock(self.state);
            if state.revoked {
                // Emergency terminal cleanup revoked ownership under this
                // same lock. Never republish behind that boundary.
                task.abort();
                return;
            }
            debug_assert!(
                state.task.is_none(),
                "session task ownership was duplicated"
            );
            if state.task.is_none() {
                state.task = Some(task);
            } else {
                task.abort();
            }
        }
    }
}

impl SessionControl {
    /// Spawns the session's task, which this control then owns: it keeps the task's handle, and aborts the task on
    /// close.
    pub(super) fn spawn_task(&self, task: impl Future<Output = ()> + Send + 'static) {
        #[expect(
            clippy::disallowed_methods,
            reason = "the session's control owns its task: install_task keeps the handle and aborts it on close"
        )]
        let handle = tokio::spawn(task);
        self.install_task(handle);
    }

    pub(super) fn install_task(&self, task: JoinHandle<()>) {
        let abort = task.abort_handle();
        let mut state = lock(&self.task);
        debug_assert!(!state.revoked, "task installed after emergency revocation");
        debug_assert!(
            state.task.is_none() && state.abort.is_none(),
            "session task ownership was installed twice"
        );
        if state.revoked || state.task.is_some() || state.abort.is_some() {
            task.abort();
            return;
        }
        state.abort = Some(abort);
        state.task = Some(task);
    }

    fn close_now(&self) {
        self.closed.store(true, Ordering::SeqCst);
        let mut listeners = lock(&self.listeners);
        listeners.retain(|listener| {
            if let Some(listener) = listener.upgrade() {
                listener.close(CloseReason::Detached);
                true
            } else {
                false
            }
        });
    }

    pub(super) fn begin_shutdown(&self) {
        self.close_now();
        let (tx, rx) = oneshot::channel();
        let _ = self.tx.send(ActorCommand::Shutdown { reply: tx });
        drop(rx);
    }

    pub(super) fn force_abort(&self) {
        if let Some(abort) = lock(&self.task).abort.as_ref() {
            abort.abort();
        }
    }

    pub(super) fn force_abort_and_release(&self) {
        self.close_now();
        let (task, abort) = {
            let mut state = lock(&self.task);
            state.revoked = true;
            (state.task.take(), state.abort.take())
        };
        if let Some(task) = task {
            task.abort();
        }
        if let Some(abort) = abort {
            abort.abort();
        }
    }

    pub(super) fn is_finished(&self) -> bool {
        lock(&self.task)
            .abort
            .as_ref()
            .is_some_and(AbortHandle::is_finished)
    }

    pub(super) async fn terminate(
        &self,
        graceful_deadline: tokio::time::Instant,
        final_deadline: tokio::time::Instant,
    ) -> bool {
        let (task, _before_restore) = {
            let mut state = lock(&self.task);
            let Some(task) = state.task.take() else {
                return state.abort.as_ref().is_some_and(AbortHandle::is_finished);
            };
            #[cfg(test)]
            let before_restore = state.before_restore.take();
            #[cfg(not(test))]
            let before_restore = ();
            (task, before_restore)
        };
        let mut owner = SessionTaskOwner {
            state: &self.task,
            task: Some(task),
            #[cfg(test)]
            before_restore: _before_restore,
        };
        if tokio::time::timeout_at(graceful_deadline, owner.task_mut())
            .await
            .is_ok()
        {
            owner.discard();
            return true;
        }
        self.force_abort();
        let terminated = tokio::time::timeout_at(final_deadline, owner.task_mut())
            .await
            .is_ok();
        if terminated {
            owner.discard();
        }
        terminated
    }
}

/// Makes the session actor's command channel, which stays unbounded.
///
/// A lease's detach, which its drop also runs, queues `Release` without
/// waiting, on whatever thread runs it, as the FFI's `detach` promises. With a
/// bound, a full channel would make that thread wait or lose the `Release`,
/// and a lost `Release` keeps the lease's windows sized and, for the session's
/// last lease, its tmux client attached. Each request waits up to
/// `REQUEST_TIMEOUT` for its reply, which paces its caller.
#[expect(
    clippy::disallowed_methods,
    reason = "a lease's detach must queue Release from any thread without waiting or losing it, so the channel can't have a bound"
)]
pub(super) fn command_channel() -> (
    mpsc::UnboundedSender<ActorCommand>,
    mpsc::UnboundedReceiver<ActorCommand>,
) {
    mpsc::unbounded_channel()
}

pub(super) fn start_session_actor(
    key: SessionKey,
    connection: Arc<dyn Connection>,
    pool: Arc<ConnectionPool>,
    started: StartedSession,
) -> Arc<SessionControl> {
    let (tx, rx) = command_channel();
    let closed = Arc::new(AtomicBool::new(false));
    let control = Arc::new(SessionControl {
        tx,
        closed: Arc::clone(&closed),
        listeners: Mutex::new(Vec::new()),
        task: Mutex::new(SessionTaskState::new()),
    });
    control.spawn_task(session_actor(key, connection, pool, started, rx, closed));
    control
}
