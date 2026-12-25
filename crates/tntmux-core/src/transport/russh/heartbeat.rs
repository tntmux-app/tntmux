//! Connection activity and the demand-driven heartbeat.

use std::collections::BTreeMap;
use std::future::Future;
use std::sync::{Arc, Mutex};
use std::time::Duration;

use tokio::sync::watch;
use tokio::time::Instant;

use crate::energy::{ConnectionStats, ProbeKind};

/// Only active connections schedule probes. Fully hidden connections keep
/// the SSH socket open without periodic client keepalive traffic. Resume
/// checks immediately; an unanswered active probe ends the connection.
pub(super) const KEEPALIVE_INTERVAL: Duration = Duration::from_secs(15);
pub(super) const KEEPALIVE_TIMEOUT: Duration = Duration::from_secs(30);

#[derive(Clone, Copy)]
pub(super) struct ActivityState {
    pub(super) active: bool,
    /// Retain a hide/resume edge even if the worker observes only the
    /// latest value. Such an edge always requires an immediate check.
    resumed: u64,
}

#[derive(Default)]
struct Owners {
    owners: BTreeMap<u64, bool>,
    temporary: usize,
}

pub(super) struct ActivityDemand {
    owners: Mutex<Owners>,
    pub(super) state: watch::Sender<ActivityState>,
    last_received: Mutex<Instant>,
    /// Energy counters; mirrors the active/dormant edge.
    pub(super) stats: Arc<ConnectionStats>,
}

impl ActivityDemand {
    #[cfg(test)]
    pub(super) fn new() -> Self {
        Self::with_stats(ConnectionStats::detached())
    }

    pub(super) fn with_stats(stats: Arc<ConnectionStats>) -> Self {
        stats.set_dormant(true);
        Self {
            stats,
            owners: Mutex::new(Owners::default()),
            last_received: Mutex::new(Instant::now()),
            // Browsing-only pooled connections become quiet after exec.
            // Unmanaged streams retain their own lifetime activity guard.
            state: watch::channel(ActivityState {
                active: false,
                resumed: 0,
            })
            .0,
        }
    }

    fn update(&self, change: impl FnOnce(&mut Owners)) {
        let mut owners = self.owners.lock().expect("activity lock poisoned");
        change(&mut owners);
        let active = owners.temporary > 0 || owners.owners.values().any(|v| *v);
        self.state.send_if_modified(|state| {
            if state.active == active {
                return false;
            }
            state.active = active;
            if active {
                state.resumed = state.resumed.wrapping_add(1);
            }
            self.stats.set_dormant(!active);
            true
        });
    }

    pub(super) fn received(&self) {
        // No notification/timer per packet. The active worker checks the
        // timestamp at its next deadline; idle traffic never wakes it.
        *self.last_received.lock().expect("activity lock poisoned") = Instant::now();
    }

    pub(super) fn temporary(self: &Arc<Self>) -> ActivityGuard {
        self.update(|owners| owners.temporary += 1);
        ActivityGuard(Arc::clone(self))
    }

    pub(super) fn set(&self, owner: u64, active: bool) {
        self.update(|owners| {
            owners.owners.insert(owner, active);
        });
    }

    pub(super) fn remove(&self, owner: u64) {
        self.update(|owners| {
            owners.owners.remove(&owner);
        });
    }
}

pub(super) struct ActivityGuard(Arc<ActivityDemand>);

impl Drop for ActivityGuard {
    fn drop(&mut self) {
        self.0.update(|owners| owners.temporary -= 1);
    }
}

pub(super) async fn closed(mut state: watch::Receiver<bool>) {
    while !*state.borrow_and_update() {
        if state.changed().await.is_err() {
            break;
        }
    }
}

/// One worker per connection, one ping at a time. A ping already in flight
/// when hidden may complete, but has no idle timeout and is never replaced
/// by another queued ping on resume. Only active time carries a deadline.
pub(super) async fn heartbeat<F, P>(
    ping: F,
    demand: Arc<ActivityDemand>,
    disconnected: watch::Receiver<bool>,
) -> bool
where
    F: Fn() -> P,
    P: Future<Output = bool>,
{
    let mut activity = demand.state.subscribe();
    let disconnected = closed(disconnected);
    tokio::pin!(disconnected);
    let mut resumed = 0;
    let mut next = Instant::now() + KEEPALIVE_INTERVAL;
    loop {
        let state = *activity.borrow_and_update();
        let resumed_now = state.resumed != resumed;
        if resumed_now {
            next = Instant::now();
        }
        tokio::select! {
            biased;
            _ = &mut disconnected => return false,
            changed = activity.changed() => {
                if changed.is_err() { return false; }
                continue;
            }
            _ = tokio::time::sleep_until(next), if state.active => {}
        }
        if !resumed_now {
            let quiet_until =
                *demand.last_received.lock().expect("activity lock poisoned") + KEEPALIVE_INTERVAL;
            if quiet_until > Instant::now() {
                next = quiet_until;
                continue;
            }
        }
        resumed = state.resumed;
        let mut kind = if resumed_now {
            ProbeKind::Resume
        } else {
            ProbeKind::Quiet
        };
        let active = demand.state.borrow().active;
        demand.stats.probe_started(kind, active);
        let mut started = Instant::now();
        let probe = ping();
        tokio::pin!(probe);
        let mut deadline = Instant::now() + KEEPALIVE_TIMEOUT;
        loop {
            let state = *activity.borrow_and_update();
            if state.resumed != resumed {
                // A resume re-arms the in-flight probe: it is now a resume check.
                resumed = state.resumed;
                deadline = Instant::now() + KEEPALIVE_TIMEOUT;
                kind = ProbeKind::Resume;
                started = Instant::now();
                // A re-arm sends nothing: never a probe while dormant.
                demand.stats.probe_started(kind, true);
            }
            tokio::select! {
                biased;
                _ = &mut disconnected => {
                    demand.stats.probe_interrupted(kind);
                    return false;
                }
                changed = activity.changed() => {
                    if changed.is_err() { return false; }
                }
                alive = &mut probe => {
                    if !alive {
                        crate::diagnostics::keepalive_failed(kind, false);
                        demand.stats.probe_failed(kind, false);
                        return true;
                    }
                    demand.stats.probe_answered(started.elapsed());
                    break;
                }
                _ = tokio::time::sleep_until(deadline), if state.active => {
                    crate::diagnostics::keepalive_failed(kind, true);
                    demand.stats.probe_failed(kind, true);
                    return true;
                }
            }
        }
        next = Instant::now() + KEEPALIVE_INTERVAL;
    }
}
