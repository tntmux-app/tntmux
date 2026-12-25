//! Combines leases' output demands and acknowledges fresh window snapshots.

use std::collections::{BTreeMap, BTreeSet};
use std::sync::atomic::{AtomicU64, Ordering};

use tokio::sync::oneshot;

use crate::control::frame::WindowId;
use crate::control::model::{SessionClient, SessionModel};
use crate::failure::Rejection;
use crate::transport::{Connection, ConnectionActivity};

use super::error::CoreError;
use super::snapshots::{SessionSnapshot, snapshot};

pub(super) struct SessionActivity<'a> {
    activity: Option<&'a dyn ConnectionActivity>,
    owner: u64,
}

impl<'a> SessionActivity<'a> {
    pub(super) fn new(connection: &'a dyn Connection) -> Self {
        static NEXT: AtomicU64 = AtomicU64::new(1);
        let owner = NEXT.fetch_add(1, Ordering::Relaxed);
        let activity = connection.activity();
        if let Some(activity) = activity {
            activity.set_activity(owner, true);
        }
        Self { activity, owner }
    }

    pub(super) fn set(&self, active: bool) {
        if let Some(activity) = self.activity {
            activity.set_activity(self.owner, active);
        }
    }
}

impl Drop for SessionActivity<'_> {
    fn drop(&mut self) {
        // Also runs if an actor is force-aborted during teardown.
        if let Some(activity) = self.activity {
            activity.remove_activity(self.owner);
        }
    }
}

pub(super) type OutputDemands = BTreeMap<u64, Option<Option<WindowId>>>;

pub(super) fn output_union(
    demands: &OutputDemands,
) -> Option<std::collections::BTreeSet<WindowId>> {
    if demands.values().any(Option::is_none) {
        None
    } else {
        Some(
            demands
                .values()
                .filter_map(|window| window.flatten())
                .collect(),
        )
    }
}

/// Windows only skipping leases show: no other lease wants their output.
pub(super) fn skipped_windows(
    demands: &OutputDemands,
    skipping: &BTreeSet<u64>,
) -> BTreeSet<WindowId> {
    let mut wanted = BTreeSet::new();
    for (subscriber, demand) in demands {
        if !skipping.contains(subscriber) {
            match demand {
                // A lease without a window wants every pane.
                None => return BTreeSet::new(),
                Some(window) => wanted.extend(*window),
            }
        }
    }
    skipping
        .iter()
        .filter_map(|subscriber| demands.get(subscriber).copied().flatten().flatten())
        .filter(|window| !wanted.contains(window))
        .collect()
}

pub(super) fn output_demand_active(demands: &OutputDemands, model: &SessionModel) -> bool {
    demands.values().any(|demand| match demand {
        None => true,
        Some(Some(window)) => model.windows.contains_key(window),
        Some(None) => false,
    })
}

pub(super) fn output_activity_active(demands: &OutputDemands, client: &SessionClient) -> bool {
    output_demand_active(demands, client.model())
        || !client.seed_complete()
        || client.output_error().is_some()
}

pub(super) struct OutputSnapshot {
    pub(super) subscriber: u64,
    pub(super) window: Option<WindowId>,
    pub(super) reply: oneshot::Sender<Result<SessionSnapshot, CoreError>>,
}

pub(super) fn flush_output_snapshots(
    client: &SessionClient,
    sequence: u64,
    demands: &OutputDemands,
    pending: &mut Vec<OutputSnapshot>,
) {
    let mut waiting = Vec::new();
    for request in std::mem::take(pending) {
        if request.reply.is_closed() {
            continue;
        }
        let result = match demands.get(&request.subscriber) {
            None => Err(CoreError::Closed),
            Some(current) if *current != Some(request.window) => {
                Err(CoreError::Rejected(Rejection::OutputSelectionChanged))
            }
            _ if request
                .window
                .is_some_and(|window| !client.model().windows.contains_key(&window)) =>
            {
                Err(CoreError::WindowGone)
            }
            _ if client.output_error().is_some() => {
                Err(CoreError::from(client.output_error().unwrap().clone()))
            }
            _ if client.seed_complete() => snapshot(client.model(), sequence),
            _ => {
                waiting.push(request);
                continue;
            }
        };
        let _ = request.reply.send(result);
    }
    *pending = waiting;
}
