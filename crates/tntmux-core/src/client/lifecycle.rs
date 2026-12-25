//! Operation permits, suspension, and shutdown of the client.

use std::sync::atomic::{AtomicU8, AtomicU64, AtomicUsize, Ordering};
use std::sync::{Arc, Mutex};
use std::time::Duration;

use tokio::sync::{Notify, RwLock as AsyncRwLock};

use crate::failure::{BusyReason, Deadline, ProtocolFailure};

#[cfg(test)]
use super::TestPause;
use super::error::CoreError;
use super::{CoreClient, lock};

const LIFECYCLE_TIMEOUT: Duration = Duration::from_secs(5);

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
#[repr(u8)]
pub(super) enum LifecyclePhase {
    Open = 0,
    Suspending = 1,
    Failed = 2,
    Closing = 3,
    Closed = 4,
}

impl LifecyclePhase {
    fn from_u8(value: u8) -> Self {
        match value {
            0 => Self::Open,
            1 => Self::Suspending,
            2 => Self::Failed,
            3 => Self::Closing,
            _ => Self::Closed,
        }
    }
}

pub(super) struct LifecycleState {
    gate: AsyncRwLock<()>,
    pub(super) epoch: AtomicU64,
    pub(super) active: AtomicUsize,
    phase: AtomicU8,
    boundary_failure: Mutex<Option<Deadline>>,
    publication_gate: Mutex<()>,
    cancelled: Notify,
    idle: Notify,
    #[cfg(test)]
    pub(super) before_suspend_publish: Mutex<Option<Arc<TestPause>>>,
    #[cfg(test)]
    pub(super) after_suspend_publish: Mutex<Option<Arc<TestPause>>>,
    #[cfg(test)]
    pub(super) before_suspend_result_publish: Mutex<Option<Arc<TestPause>>>,
}

impl LifecycleState {
    pub(super) fn new() -> Arc<Self> {
        Arc::new(Self {
            gate: AsyncRwLock::new(()),
            epoch: AtomicU64::new(0),
            active: AtomicUsize::new(0),
            phase: AtomicU8::new(LifecyclePhase::Open as u8),
            boundary_failure: Mutex::new(None),
            publication_gate: Mutex::new(()),
            cancelled: Notify::new(),
            idle: Notify::new(),
            #[cfg(test)]
            before_suspend_publish: Mutex::new(None),
            #[cfg(test)]
            after_suspend_publish: Mutex::new(None),
            #[cfg(test)]
            before_suspend_result_publish: Mutex::new(None),
        })
    }

    pub(super) fn phase(&self) -> LifecyclePhase {
        LifecyclePhase::from_u8(self.phase.load(Ordering::SeqCst))
    }

    fn set_phase(&self, phase: LifecyclePhase) {
        self.phase.store(phase as u8, Ordering::SeqCst);
    }

    fn transition(
        &self,
        current: LifecyclePhase,
        next: LifecyclePhase,
    ) -> Result<(), LifecyclePhase> {
        self.phase
            .compare_exchange(
                current as u8,
                next as u8,
                Ordering::SeqCst,
                Ordering::SeqCst,
            )
            .map(|_| ())
            .map_err(LifecyclePhase::from_u8)
    }

    fn record_boundary_result(&self, result: &Result<(), CoreError>) {
        *lock(&self.boundary_failure) = match result {
            Err(CoreError::Timeout(deadline)) => Some(*deadline),
            _ => None,
        };
    }

    pub(super) fn previous_boundary_error(&self) -> CoreError {
        lock(&self.boundary_failure)
            .map(CoreError::Timeout)
            .unwrap_or(CoreError::Protocol(ProtocolFailure::LifecycleUnconfirmed))
    }

    async fn wait_until_idle(&self, deadline: tokio::time::Instant) -> bool {
        loop {
            let notified = self.idle.notified();
            if self.active.load(Ordering::SeqCst) == 0 {
                return true;
            }
            if tokio::time::timeout_at(deadline, notified).await.is_err() {
                return false;
            }
        }
    }
}

struct SuspendBoundaryOwner {
    lifecycle: Arc<LifecycleState>,
    armed: bool,
}

impl SuspendBoundaryOwner {
    fn new(lifecycle: Arc<LifecycleState>) -> Self {
        Self {
            lifecycle,
            armed: true,
        }
    }

    fn disarm(&mut self) {
        self.armed = false;
    }
}

impl Drop for SuspendBoundaryOwner {
    fn drop(&mut self) {
        if self.armed
            && self
                .lifecycle
                .transition(LifecyclePhase::Suspending, LifecyclePhase::Failed)
                .is_ok()
        {
            *lock(&self.lifecycle.boundary_failure) = None;
        }
    }
}

pub(super) struct OperationPermit {
    pub(super) lifecycle: Arc<LifecycleState>,
    pub(super) epoch: u64,
}

impl OperationPermit {
    pub(super) fn ensure_current(&self) -> Result<(), CoreError> {
        if self.lifecycle.phase() != LifecyclePhase::Open
            || self.lifecycle.epoch.load(Ordering::SeqCst) != self.epoch
        {
            Err(CoreError::Closed)
        } else {
            Ok(())
        }
    }

    pub(super) async fn cancelled(&self) {
        loop {
            let notified = self.lifecycle.cancelled.notified();
            if self.ensure_current().is_err() {
                return;
            }
            notified.await;
        }
    }

    pub(super) async fn commit<T>(
        &self,
        commit: impl FnOnce() -> Result<T, CoreError>,
    ) -> Result<T, CoreError> {
        let _gate = self.lifecycle.gate.read().await;
        let _publication = lock(&self.lifecycle.publication_gate);
        self.ensure_current()?;
        commit()
    }
}

impl Drop for OperationPermit {
    fn drop(&mut self) {
        if self.lifecycle.active.fetch_sub(1, Ordering::SeqCst) == 1 {
            self.lifecycle.idle.notify_waiters();
        }
    }
}

impl CoreClient {
    pub(super) fn ensure_open(&self) -> Result<(), CoreError> {
        if self.inner.lifecycle.phase() != LifecyclePhase::Open {
            Err(CoreError::Closed)
        } else {
            Ok(())
        }
    }

    pub(super) async fn begin_operation(&self) -> Result<OperationPermit, CoreError> {
        let lifecycle = Arc::clone(&self.inner.lifecycle);
        let _gate = lifecycle.gate.read().await;
        self.ensure_open()?;
        let epoch = lifecycle.epoch.load(Ordering::SeqCst);
        lifecycle.active.fetch_add(1, Ordering::SeqCst);
        drop(_gate);
        Ok(OperationPermit { lifecycle, epoch })
    }

    async fn drain_sessions_and_connections(
        &self,
        graceful_deadline: tokio::time::Instant,
        final_deadline: tokio::time::Instant,
    ) -> bool {
        let controls = lock(&self.inner.actors).clone();
        for control in &controls {
            control.begin_shutdown();
        }
        let mut terminated = true;
        // Every actor has already received Shutdown and therefore exits in
        // parallel. Await their owned task handles one by one against the same
        // absolute deadlines so cancellation cannot detach helper futures.
        for control in &controls {
            if !control.terminate(graceful_deadline, final_deadline).await {
                terminated = false;
            }
        }
        for control in &controls {
            if !control.is_finished() {
                control.force_abort();
                terminated = false;
            }
        }
        lock(&self.inner.sessions).clear();
        let mut actors = lock(&self.inner.actors);
        actors.retain(|control| !control.is_finished());
        if !actors.is_empty() {
            terminated = false;
        }
        drop(actors);
        lock(&self.inner.session_locks).clear();
        self.inner.connections.clear();
        terminated
    }

    async fn run_lifecycle_boundary(
        &self,
        final_deadline: tokio::time::Instant,
    ) -> Result<(), CoreError> {
        let remaining = final_deadline.saturating_duration_since(tokio::time::Instant::now());
        let abort_reserve = remaining.checked_div(5).unwrap_or_default();
        let graceful_deadline = final_deadline - abort_reserve;
        self.inner.lifecycle.epoch.fetch_add(1, Ordering::SeqCst);
        self.inner.lifecycle.cancelled.notify_waiters();
        // Actor leases/listeners must close immediately rather than waiting
        // behind an ordinary operation the client can't stop. Both drains
        // spend the same remaining aggregate budget.
        let (operations_idle, actors_terminated) = tokio::join!(
            self.inner.lifecycle.wait_until_idle(final_deadline),
            self.drain_sessions_and_connections(graceful_deadline, final_deadline),
        );
        if operations_idle && actors_terminated {
            Ok(())
        } else {
            Err(CoreError::Timeout(Deadline::Lifecycle))
        }
    }

    /// Drop live sessions and pooled transports while keeping this client
    /// reusable. Operations hold only short read guards around publication;
    /// the epoch cancellation boundary therefore cannot queue behind network
    /// I/O, and stale operations cannot repopulate actors or the old pool.
    pub async fn suspend(&self) -> Result<(), CoreError> {
        self.suspend_with_timeout(LIFECYCLE_TIMEOUT).await
    }

    pub(super) async fn suspend_with_timeout(&self, timeout: Duration) -> Result<(), CoreError> {
        let deadline = tokio::time::Instant::now() + timeout;
        let lifecycle = Arc::clone(&self.inner.lifecycle);
        let observed_epoch = lifecycle.epoch.load(Ordering::SeqCst);
        let observed_phase = lifecycle.phase();
        let _lifecycle = match tokio::time::timeout_at(deadline, lifecycle.gate.write()).await {
            Ok(guard) => guard,
            Err(_)
                if matches!(
                    lifecycle.phase(),
                    LifecyclePhase::Closing | LifecyclePhase::Closed
                ) =>
            {
                return Err(CoreError::Closed);
            }
            Err(_) => {
                return Err(CoreError::Timeout(Deadline::Lifecycle));
            }
        };
        let phase = lifecycle.phase();
        if matches!(phase, LifecyclePhase::Closing | LifecyclePhase::Closed) {
            return Err(CoreError::Closed);
        }
        if observed_phase == LifecyclePhase::Suspending
            || lifecycle.epoch.load(Ordering::SeqCst) != observed_epoch
        {
            return match phase {
                LifecyclePhase::Open => Ok(()),
                LifecyclePhase::Failed => Err(lifecycle.previous_boundary_error()),
                LifecyclePhase::Closing | LifecyclePhase::Closed => Err(CoreError::Closed),
                LifecyclePhase::Suspending => Err(CoreError::Busy(BusyReason::Lifecycle)),
            };
        }
        #[cfg(test)]
        let pause = { lock(&lifecycle.before_suspend_publish).take() };
        #[cfg(test)]
        if let Some(pause) = pause {
            pause.wait().await;
        }
        if let Err(current) = lifecycle.transition(phase, LifecyclePhase::Suspending) {
            return if matches!(current, LifecyclePhase::Closing | LifecyclePhase::Closed) {
                Err(CoreError::Closed)
            } else {
                Err(CoreError::Protocol(ProtocolFailure::LifecycleUnconfirmed))
            };
        }
        // Declared after the writer guard so cancellation publishes Failed
        // before releasing serialization. Its conditional Drop transition
        // cannot overwrite concurrent terminal Closing/Closed.
        let mut owner = SuspendBoundaryOwner::new(Arc::clone(&lifecycle));
        #[cfg(test)]
        let pause = { lock(&lifecycle.after_suspend_publish).take() };
        #[cfg(test)]
        if let Some(pause) = pause {
            pause.wait().await;
        }
        let result = self.run_lifecycle_boundary(deadline).await;
        #[cfg(test)]
        let pause = { lock(&lifecycle.before_suspend_result_publish).take() };
        #[cfg(test)]
        if let Some(pause) = pause {
            pause.wait().await;
        }
        let completed_phase = if result.is_ok() {
            LifecyclePhase::Open
        } else {
            LifecyclePhase::Failed
        };
        // Terminal shutdown may publish without waiting for this writer. A
        // conditional transition makes Closing/Closed sticky even in both
        // check-to-store race windows.
        match lifecycle.transition(LifecyclePhase::Suspending, completed_phase) {
            Ok(()) => {
                owner.disarm();
                lifecycle.record_boundary_result(&result);
                result
            }
            Err(LifecyclePhase::Closing | LifecyclePhase::Closed) => {
                owner.disarm();
                Err(CoreError::Closed)
            }
            Err(_) => Err(CoreError::Protocol(ProtocolFailure::LifecycleUnconfirmed)),
        }
    }

    pub async fn shutdown(&self) -> Result<(), CoreError> {
        self.shutdown_with_timeout(LIFECYCLE_TIMEOUT).await
    }

    pub(super) async fn shutdown_with_timeout(&self, timeout: Duration) -> Result<(), CoreError> {
        let deadline = tokio::time::Instant::now() + timeout;
        let lifecycle = Arc::clone(&self.inner.lifecycle);
        let prior_phase = lifecycle
            .phase
            .swap(LifecyclePhase::Closing as u8, Ordering::SeqCst);
        let prior_phase = LifecyclePhase::from_u8(prior_phase);
        if !matches!(
            prior_phase,
            LifecyclePhase::Closing | LifecyclePhase::Closed
        ) {
            lifecycle.epoch.fetch_add(1, Ordering::SeqCst);
            self.inner.lifecycle.cancelled.notify_waiters();
        }
        let _lifecycle = match tokio::time::timeout_at(deadline, lifecycle.gate.write()).await {
            Ok(guard) => guard,
            Err(_) => {
                let result = Err(CoreError::Timeout(Deadline::Lifecycle));
                lifecycle.record_boundary_result(&result);
                lifecycle.set_phase(LifecyclePhase::Closed);
                return result;
            }
        };
        let nothing_owned = lifecycle.active.load(Ordering::SeqCst) == 0
            && lock(&self.inner.actors).is_empty()
            && lock(&self.inner.sessions).is_empty()
            && lock(&self.inner.session_locks).is_empty()
            && lock(&self.inner.connections.entries).is_empty();
        if nothing_owned {
            let result = Ok(());
            lifecycle.record_boundary_result(&result);
            lifecycle.set_phase(LifecyclePhase::Closed);
            return result;
        }
        // Closing may represent either a concurrent owner or an abandoned
        // public future. Once this caller owns the writer it must perform any
        // retained cleanup itself; a completed predecessor has no ownership
        // and returned through the `nothing_owned` fast path.
        lifecycle.set_phase(LifecyclePhase::Closing);
        let result = self.run_lifecycle_boundary(deadline).await;
        lifecycle.record_boundary_result(&result);
        lifecycle.set_phase(LifecyclePhase::Closed);
        result
    }

    /// Enter a terminal state and synchronously release every core-owned
    /// registry/handle. This is the FFI fallback when graceful shutdown could
    /// not be entered or confirmed; it is deliberately idempotent.
    pub fn force_shutdown(&self) {
        let lifecycle = &self.inner.lifecycle;
        lifecycle.set_phase(LifecyclePhase::Closed);
        lifecycle.epoch.fetch_add(1, Ordering::SeqCst);
        lifecycle.cancelled.notify_waiters();

        // Every operation publication uses this gate and rechecks the phase
        // while holding it. Work that won the race is cleared below; work that
        // lost it cannot repopulate ownership after this point.
        let _publication = lock(&lifecycle.publication_gate);
        let controls = std::mem::take(&mut *lock(&self.inner.actors));
        for control in controls {
            control.force_abort_and_release();
        }
        lock(&self.inner.sessions).clear();
        lock(&self.inner.session_locks).clear();
        self.inner.connections.clear();
    }
}
