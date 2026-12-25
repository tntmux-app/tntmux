//! Bounded, ordered event delivery to each lease's listener.

use std::collections::BTreeMap;
use std::sync::atomic::{AtomicU8, AtomicU64, AtomicUsize, Ordering};
use std::sync::{Arc, Mutex};

use tokio::sync::{Notify, mpsc};

use crate::control::frame::{PaneId, WindowId};
use crate::control::model::{ModelChange, SessionModel};

#[cfg(test)]
use super::TestPause;
use super::events::{CloseReason, SequencedEvent, SessionEvent, model_event};
use super::lock;
use super::output::OutputDemands;

pub(super) const SUBSCRIBER_MAX_EVENTS: usize = 256;
const SUBSCRIBER_MAX_BYTES: usize = 4 * 1024 * 1024;

/// One receive result for a foreign listener adapter.
#[derive(Debug)]
pub enum Delivery {
    /// An event and the sequence of the event this listener received before it
    /// (0 for none). A listener showing one window does not get other windows'
    /// pane output, so its sequences can skip; the previous one shows that no
    /// delivered event is missing.
    Event(Arc<SequencedEvent>, u64),
    /// At least one event was dropped for this listener. Obtain a new
    /// snapshot outside the callback and apply only later sequences.
    ResyncRequired {
        latest_sequence: u64,
    },
    Closed(CloseReason),
}

pub(super) struct DeliveryState {
    pub(super) queued_bytes: AtomicUsize,
    pub(super) lagged_at: AtomicU64,
    /// Sequence of the last event queued for this listener.
    delivered: AtomicU64,
    close_reason: AtomicU8,
    producer_gate: Mutex<()>,
    resync_ready: Notify,
    #[cfg(test)]
    pub(super) after_empty: Mutex<Option<Arc<TestPause>>>,
}

impl DeliveryState {
    pub(super) fn new() -> Arc<Self> {
        Arc::new(Self {
            queued_bytes: AtomicUsize::new(0),
            lagged_at: AtomicU64::new(0),
            delivered: AtomicU64::new(0),
            close_reason: AtomicU8::new(0),
            producer_gate: Mutex::new(()),
            resync_ready: Notify::new(),
            #[cfg(test)]
            after_empty: Mutex::new(None),
        })
    }

    pub(super) fn mark_lagged(&self, sequence: u64) {
        let _producer = lock(&self.producer_gate);
        if self.closed_reason().is_some() {
            return;
        }
        self.mark_lagged_while_open(sequence);
    }

    fn mark_lagged_while_open(&self, sequence: u64) {
        self.lagged_at.store(sequence, Ordering::SeqCst);
        // `notify_one` retains one permit when no receiver is currently
        // waiting, closing the check-before-sleep race in EventReceiver.
        self.resync_ready.notify_one();
    }

    pub(super) fn close(&self, reason: CloseReason) {
        // Linearize close after every event/resync marker already accepted by
        // a producer. Once the reason is published, no producer can enqueue
        // more work and the receiver may safely drain before reporting it.
        let _producer = lock(&self.producer_gate);
        let encoded = match reason {
            CloseReason::Detached => 1,
            CloseReason::RemoteExit => 2,
            CloseReason::TransportLost => 3,
        };
        let _ = self
            .close_reason
            .compare_exchange(0, encoded, Ordering::SeqCst, Ordering::SeqCst);
        self.resync_ready.notify_waiters();
    }

    pub(super) fn closed_reason(&self) -> Option<CloseReason> {
        match self.close_reason.load(Ordering::SeqCst) {
            0 => None,
            1 => Some(CloseReason::Detached),
            2 => Some(CloseReason::RemoteExit),
            _ => Some(CloseReason::TransportLost),
        }
    }

    fn reason(&self) -> CloseReason {
        self.closed_reason().unwrap_or(CloseReason::TransportLost)
    }
}

pub(super) struct QueuedEvent {
    event: Arc<SequencedEvent>,
    bytes: usize,
    previous: u64,
}

/// Ordered event receiver owned by one FFI listener dispatcher.
pub struct EventReceiver {
    pub(super) rx: mpsc::Receiver<QueuedEvent>,
    pub(super) state: Arc<DeliveryState>,
}

impl EventReceiver {
    fn drain_before_closed(&mut self) -> Delivery {
        // Close and every accepted producer publication use this same gate.
        // Once it is held after observing close/disconnect, no accepted item
        // can appear between this final drain and `Closed`.
        let _producer = lock(&self.state.producer_gate);
        let lagged = self.state.lagged_at.swap(0, Ordering::SeqCst);
        if lagged != 0 {
            return Delivery::ResyncRequired {
                latest_sequence: lagged,
            };
        }
        if let Ok(queued) = self.rx.try_recv() {
            self.state
                .queued_bytes
                .fetch_sub(queued.bytes, Ordering::SeqCst);
            return Delivery::Event(queued.event, queued.previous);
        }
        Delivery::Closed(self.state.reason())
    }

    pub async fn recv(&mut self) -> Delivery {
        loop {
            let state = Arc::clone(&self.state);
            let notified = state.resync_ready.notified();
            let lagged = self.state.lagged_at.swap(0, Ordering::SeqCst);
            if lagged != 0 {
                return Delivery::ResyncRequired {
                    latest_sequence: lagged,
                };
            }
            match self.rx.try_recv() {
                Ok(queued) => {
                    self.state
                        .queued_bytes
                        .fetch_sub(queued.bytes, Ordering::SeqCst);
                    return Delivery::Event(queued.event, queued.previous);
                }
                Err(mpsc::error::TryRecvError::Disconnected) => {
                    return self.drain_before_closed();
                }
                Err(mpsc::error::TryRecvError::Empty) => {
                    #[cfg(test)]
                    let pause = { lock(&self.state.after_empty).take() };
                    #[cfg(test)]
                    if let Some(pause) = pause {
                        pause.wait().await;
                    }
                }
            }
            if self.state.closed_reason().is_some() {
                return self.drain_before_closed();
            }
            tokio::select! {
                _ = notified => continue,
                queued = self.rx.recv() => match queued {
                    Some(queued) => {
                        self.state
                            .queued_bytes
                            .fetch_sub(queued.bytes, Ordering::SeqCst);
                        return Delivery::Event(queued.event, queued.previous);
                    }
                    None => return self.drain_before_closed(),
                }
            }
        }
    }
}

pub(super) struct Subscriber {
    pub(super) tx: mpsc::Sender<QueuedEvent>,
    pub(super) state: Arc<DeliveryState>,
}

impl Subscriber {
    pub(super) fn send(&self, event: &Arc<SequencedEvent>) {
        let _producer = lock(&self.state.producer_gate);
        if self.state.closed_reason().is_some() {
            return;
        }
        if self.state.lagged_at.load(Ordering::SeqCst) != 0 {
            self.state.mark_lagged_while_open(event.sequence);
            return;
        }
        let bytes = event.event.byte_len();
        let queued = self.state.queued_bytes.load(Ordering::SeqCst);
        if queued.saturating_add(bytes) > SUBSCRIBER_MAX_BYTES {
            self.state.mark_lagged_while_open(event.sequence);
            return;
        }
        self.state.queued_bytes.fetch_add(bytes, Ordering::SeqCst);
        let previous = self.state.delivered.load(Ordering::SeqCst);
        if self
            .tx
            .try_send(QueuedEvent {
                event: Arc::clone(event),
                bytes,
                previous,
            })
            .is_err()
        {
            self.state.queued_bytes.fetch_sub(bytes, Ordering::SeqCst);
            self.state.mark_lagged_while_open(event.sequence);
        } else {
            self.state.delivered.store(event.sequence, Ordering::SeqCst);
        }
    }
}

/// A listener showing one window gets only that window's pane output; a hidden
/// one gets none. Everything else (structure, subscriptions) reaches every listener.
fn delivers(
    demand: Option<&Option<Option<WindowId>>>,
    event: &SessionEvent,
    model: &SessionModel,
) -> bool {
    match event {
        SessionEvent::PaneDelta { pane, .. } => shows_pane(demand, *pane, model),
        _ => true,
    }
}

/// Whether a subscriber with `demand` receives `pane`'s output: one that chose a
/// window gets only that window's panes, and a hidden one none.
fn shows_pane(
    demand: Option<&Option<Option<WindowId>>>,
    pane: PaneId,
    model: &SessionModel,
) -> bool {
    match demand {
        Some(Some(window)) => window.is_some_and(|window| {
            model
                .panes
                .get(&pane)
                .is_some_and(|pane| pane.window == window)
        }),
        _ => true,
    }
}

pub(super) fn publish_changes(
    changes: Vec<ModelChange>,
    subscribers: &BTreeMap<u64, Subscriber>,
    sequence: &mut u64,
    demands: &OutputDemands,
    model: &SessionModel,
) {
    for change in changes {
        *sequence = sequence.saturating_add(1);
        if let ModelChange::ResyncRequired { pane } = change {
            // Others never received this pane's output, so nothing they show changed.
            for (id, subscriber) in subscribers {
                if shows_pane(demands.get(id), pane, model) {
                    subscriber.state.mark_lagged(*sequence);
                }
            }
            continue;
        }
        let Some(event) = model_event(change) else {
            continue;
        };
        let event = Arc::new(SequencedEvent {
            sequence: *sequence,
            event,
        });
        for (id, subscriber) in subscribers {
            if delivers(demands.get(id), &event.event, model) {
                subscriber.send(&event);
            }
        }
    }
}
