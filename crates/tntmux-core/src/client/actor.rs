//! Drives one attached session and serializes its lease commands.

use std::collections::{BTreeMap, BTreeSet};
use std::sync::Arc;
use std::sync::atomic::{AtomicBool, Ordering};
use std::time::Duration;

use tokio::io::AsyncReadExt;
use tokio::sync::{mpsc, oneshot};

use crate::control::frame::{Event, PaneId, WindowId};
use crate::failure::{BusyReason, Rejection};
use crate::transport::{Connection, ExecStream};

use super::SessionKey;
use super::attach::{StartedSession, apply_event, write_commands};
use super::delivery::{
    DeliveryState, EventReceiver, SUBSCRIBER_MAX_EVENTS, Subscriber, publish_changes,
};
use super::error::CoreError;
use super::events::CloseReason;
use super::output::{
    OutputSnapshot, SessionActivity, flush_output_snapshots, output_activity_active, output_union,
    skipped_windows,
};
use super::pool::ConnectionPool;
use super::snapshots::{SessionSnapshot, flush_snapshots, snapshot};
use super::watchdog::{ReplyWatchdog, read_or_wedged};

pub(super) enum ActorCommand {
    OutputWindow {
        subscriber: u64,
        window: Option<WindowId>,
        reply: oneshot::Sender<Result<SessionSnapshot, CoreError>>,
    },
    PaneEdit {
        subscriber: u64,
        window: WindowId,
        token: String,
        edit: PaneEdit,
        reply: oneshot::Sender<Result<(u16, u16), CoreError>>,
    },
    SessionEdit {
        subscriber: u64,
        edit: SessionEdit,
        reply: oneshot::Sender<Result<(), CoreError>>,
    },
    DividerSizing {
        subscriber: u64,
        window: WindowId,
        token: String,
        divider: u32,
        cells: i32,
        reply: oneshot::Sender<Result<(u16, u16), CoreError>>,
    },
    WindowSizing {
        subscriber: u64,
        window: WindowId,
        grid: Option<(u16, u16)>,
        acquire: bool,
        reply: oneshot::Sender<Result<(u16, u16), CoreError>>,
    },
    ClaimWindow {
        subscriber: u64,
        window: WindowId,
        reply: oneshot::Sender<Result<(), CoreError>>,
    },
    Register {
        reply: oneshot::Sender<(u64, EventReceiver)>,
    },
    SendBytes {
        pane: PaneId,
        bytes: Vec<u8>,
        enter_gap: Duration,
        reply: oneshot::Sender<Result<(), CoreError>>,
    },
    SendPaste {
        pane: PaneId,
        bytes: Vec<u8>,
        bracketed: bool,
        reply: oneshot::Sender<Result<(), CoreError>>,
    },
    EnableFlowControl {
        pause_after_secs: u32,
        reply: oneshot::Sender<Result<(), CoreError>>,
    },
    ContinuePane {
        pane: PaneId,
        reply: oneshot::Sender<Result<(), CoreError>>,
    },
    RefreshPausedPane {
        subscriber: u64,
        pane: PaneId,
        reply: oneshot::Sender<Result<SessionSnapshot, CoreError>>,
    },
    ExitPaneMode {
        pane: PaneId,
        reply: oneshot::Sender<Result<(), CoreError>>,
    },
    SkipOutput {
        subscriber: u64,
        reply: oneshot::Sender<Result<(), CoreError>>,
    },
    Snapshot {
        subscriber: u64,
        reply: oneshot::Sender<Result<SessionSnapshot, CoreError>>,
    },
    Release {
        subscriber: u64,
    },
    Shutdown {
        reply: oneshot::Sender<()>,
    },
}

/// A window's pane edit: a swap of two panes, a split of one, or its zoom's toggle.
#[derive(Clone, Copy, Debug)]
pub(super) enum PaneEdit {
    Swap { source: PaneId, destination: PaneId },
    Split { pane: PaneId, beside: bool },
    Zoom { pane: PaneId },
}

/// A rename or a `kill-*` command: of the lease's own window or pane, or of its session.
pub(super) enum SessionEdit {
    RenameWindow { window: WindowId, name: String },
    RenameSession { name: String },
    KillWindow { window: WindowId },
    KillPane { pane: PaneId },
    KillSession,
}

struct WindowRequest {
    window: WindowId,
    subscriber: u64,
    grid: Option<(u16, u16)>,
    reply: oneshot::Sender<Result<(u16, u16), CoreError>>,
}

pub(super) async fn session_actor(
    key: SessionKey,
    connection: Arc<dyn Connection>,
    pool: Arc<ConnectionPool>,
    mut started: StartedSession,
    mut commands: mpsc::UnboundedReceiver<ActorCommand>,
    closed: Arc<AtomicBool>,
) {
    let mut subscribers: BTreeMap<u64, Subscriber> = BTreeMap::new();
    let mut next_subscriber = 1u64;
    let mut sequence = 0u64;
    let mut saw_exit = false;
    let mut detach_requested = false;
    let mut shutdown_waiters = Vec::new();
    let mut pending_snapshots = Vec::new();
    let mut stdout_buf = [0u8; 16_384];
    let mut stderr_buf = [0u8; 4096];
    let mut stderr_open = true;
    let mut stderr_seen = false;

    let mut stream_failed = false;
    let mut window_owners = BTreeMap::<WindowId, u64>::new();
    // Subset of `window_owners` that this client actually pinned with `resize-window` (and must
    // restore to `window-size latest` on release/shutdown). Passively claimed windows stay in
    // `window_owners` so pane/window edits work without resizing tmux.
    let mut window_sized = BTreeSet::<WindowId>::new();
    let mut window_requests = BTreeMap::<u64, WindowRequest>::new();
    let mut next_window_request = 0u64;
    // Each pending rename or `kill-*` command, and whether it kills the session.
    let mut session_requests =
        BTreeMap::<u64, (oneshot::Sender<Result<(), CoreError>>, bool)>::new();
    let mut next_session_request = 0u64;
    // A new lease starts at None, which gets every pane's output until the
    // lease chooses a window. Some(None) is explicitly hidden, Some(Some) one
    // window.
    let mut output_demands = BTreeMap::<u64, Option<Option<WindowId>>>::new();
    // Leases skipping a flood ahead (skip_output) until their next snapshot.
    let mut skipping = BTreeSet::<u64>::new();
    let mut pending_output = Vec::new();
    let activity = SessionActivity::new(connection.as_ref());
    // Attach and seed lines were active work. Afterwards a chunk counts as
    // dormant when it arrives while the session wants no output and has
    // nothing in flight: exactly when it would not hold the connection active.
    let energy_slot = pool.energy.slot(&key.host);
    pool.energy
        .lines(energy_slot, false, &started.parser.take_tally());
    let mut dormant = false;
    let mut watchdog = ReplyWatchdog::new();
    let mut wedged = false;

    'actor: loop {
        watchdog.track(started.client.in_flight());
        tokio::select! {
            read = read_or_wedged(&mut started.stream.stdout, &mut stdout_buf, &mut watchdog) => {
                let Some(read) = read else {
                    // Ends as a lost transport, so leases close retryable and the app reattaches.
                    crate::diagnostics::reply_watchdog_overdue(watchdog.overdue_ms());
                    wedged = true;
                    break 'actor;
                };
                let Ok(read) = read else {
                    stream_failed = true;
                    break 'actor;
                };
                if read == 0 { break 'actor; }
                watchdog.heard();
                let events = started.parser.feed(&stdout_buf[..read]);
                pool.energy.lines(energy_slot, dormant, &started.parser.take_tally());
                for event in events {
                    if matches!(event, Event::Exit { .. }) {
                        saw_exit = true;
                    }
                    // tmux moved this client to another session: its own is gone (killed, with detach-on-destroy off).
                    let moved = matches!(&event, Event::SessionChanged { session, .. } if *session != key.session);
                    let (outgoing, changes) = apply_event(&mut started.client, event);
                    // Answer renames and kills before writing what follows them: a failing write can't lose an answer
                    // tmux gave.
                    let mut session_killed = moved;
                    for completed in started.client.drain_session_replies() {
                        if let Some((reply, kills_session)) = session_requests.remove(&completed.request) {
                            session_killed |= kills_session && completed.result.is_ok();
                            let _ = reply.send(completed.result.map_err(CoreError::from));
                        }
                    }
                    if session_killed {
                        // Gone, the session ends its leases as at its %exit. The client leaves with it, or (with
                        // detach-on-destroy off) has moved to another session, which it must not stay on; so does a
                        // session whose last window or pane went, or that another client killed.
                        publish_changes(changes, &subscribers, &mut sequence, &output_demands, started.client.model());
                        saw_exit = true;
                        let _ = write_session_commands(&activity, &mut started.stream, started.client.detach()).await;
                        break 'actor;
                    }
                    if write_session_commands(&activity, &mut started.stream, outgoing).await.is_err() {
                        stream_failed = true;
                        break 'actor;
                    }
                    publish_changes(changes, &subscribers, &mut sequence, &output_demands, started.client.model());
                    for completed in started.client.drain_window_replies() {
                        if let Some(WindowRequest { window, subscriber, grid, reply }) = window_requests.remove(&completed.request) {
                            let result = completed.result.map_err(CoreError::from).and_then(|actual| {
                                if window_owners.get(&window) != Some(&subscriber) {
                                    Err(CoreError::Closed)
                                } else if grid.is_some_and(|expected| expected != actual) {
                                    Err(CoreError::Rejected(Rejection::GridNotApplied))
                                } else { Ok(actual) }
                            });
                            // Keep failed resize ownership until explicit release/detach:
                            // the server may have applied the edit before a query failed.
                            if grid.is_none() && result.is_ok() && window_owners.get(&window) == Some(&subscriber) {
                                window_owners.remove(&window);
                                window_sized.remove(&window);
                            }
                            let _ = reply.send(result);
                        }
                    }
                }
                flush_snapshots(
                    &started.client,
                    sequence,
                    &mut pending_snapshots,
                );
                flush_output_snapshots(&started.client, sequence, &output_demands, &mut pending_output);
            }
            read = started.stream.stderr.read(&mut stderr_buf), if stderr_open => {
                if matches!(read, Ok(read) if read > 0) {
                    stderr_seen = true;
                } else {
                    stderr_open = false;
                }
            }
            command = commands.recv() => {
                let Some(command) = command else {
                    detach_requested = true;
                    stream_failed = write_session_commands(&activity, &mut started.stream, started.client.detach()).await.is_err();
                    break 'actor;
                };
                match command {
                    ActorCommand::OutputWindow { subscriber, window, reply } => {
                        if !subscribers.contains_key(&subscriber) {
                            let _ = reply.send(Err(CoreError::Closed));
                            continue;
                        }
                        if window.is_some_and(|window| !started.client.model().windows.contains_key(&window)) {
                            let _ = reply.send(Err(CoreError::WindowGone));
                            continue;
                        }
                        output_demands.insert(subscriber, Some(window));
                        skipping.remove(&subscriber);
                        pending_output.push(OutputSnapshot { subscriber, window, reply });
                        let mut outgoing = started.client.set_output_windows(output_union(&output_demands));
                        outgoing.extend(started.client.set_skipped_windows(skipped_windows(&output_demands, &skipping)));
                        if window.is_some() {
                            outgoing.extend(started.client.compact_for_snapshot(window));
                        }
                        if write_session_commands(&activity, &mut started.stream, outgoing).await.is_err() {
                            stream_failed = true; break 'actor;
                        }
                        flush_output_snapshots(&started.client, sequence, &output_demands, &mut pending_output);
                    }
                    ActorCommand::PaneEdit { subscriber, window, token, edit, reply } => {
                        if reply.is_closed() { continue; }
                        if !subscribers.contains_key(&subscriber) {
                            let _ = reply.send(Err(CoreError::Closed));
                            continue;
                        }
                        if !started.client.model().windows.contains_key(&window) {
                            let _ = reply.send(Err(CoreError::WindowGone));
                            continue;
                        }
                        if window_owners.get(&window) != Some(&subscriber) {
                            let _ = reply.send(Err(CoreError::Rejected(Rejection::NotWindowOwner)));
                            continue;
                        }
                        if window_requests.values().any(|pending| pending.window == window) {
                            let _ = reply.send(Err(CoreError::Busy(BusyReason::Geometry)));
                            continue;
                        }
                        next_window_request += 1;
                        let request = next_window_request;
                        let edited = match edit {
                            PaneEdit::Swap { source, destination } =>
                                started.client.swap_panes(request, window, &token, source, destination),
                            PaneEdit::Split { pane, beside } => started.client.split_pane(request, window, &token, pane, beside),
                            PaneEdit::Zoom { pane } => started.client.zoom_pane(request, window, &token, pane),
                        };
                        let outgoing = match edited {
                            Ok(outgoing) => outgoing,
                            Err(error) => { let _ = reply.send(Err(CoreError::from(error))); continue; }
                        };
                        let geom = started.client.model().windows[&window].layout.as_ref().unwrap().root.geom();
                        window_requests.insert(next_window_request, WindowRequest {
                            window, subscriber, grid: Some((geom.w, geom.h)), reply,
                        });
                        if write_session_commands(&activity, &mut started.stream, outgoing).await.is_err() {
                            stream_failed = true; break 'actor;
                        }
                    }
                    ActorCommand::SessionEdit { subscriber, edit, reply } => {
                        if reply.is_closed() { continue; }
                        // A window or pane edit needs the lease's own window.
                        if !subscribers.contains_key(&subscriber) {
                            let _ = reply.send(Err(CoreError::Closed));
                            continue;
                        }
                        let model = started.client.model();
                        let edit_window = match &edit {
                            SessionEdit::RenameWindow { window, .. } | SessionEdit::KillWindow { window } =>
                                model.windows.contains_key(window).then_some(Some(*window)).ok_or(CoreError::WindowGone),
                            SessionEdit::KillPane { pane } =>
                                model.panes.get(pane).map(|state| Some(state.window)).ok_or(CoreError::PaneGone),
                            SessionEdit::RenameSession { .. } | SessionEdit::KillSession => Ok(None),
                        };
                        match edit_window {
                            Err(error) => {
                                let _ = reply.send(Err(error));
                                continue;
                            }
                            Ok(Some(window)) if window_owners.get(&window) != Some(&subscriber) => {
                                let _ = reply.send(Err(CoreError::Rejected(Rejection::NotWindowOwner)));
                                continue;
                            }
                            Ok(_) => {}
                        }
                        next_session_request += 1;
                        let request = next_session_request;
                        let edited = match &edit {
                            SessionEdit::RenameWindow { window, name } => started.client.rename_window(request, *window, name),
                            SessionEdit::RenameSession { name } => started.client.rename_session(request, name),
                            SessionEdit::KillWindow { window } => started.client.kill_window(request, *window),
                            SessionEdit::KillPane { pane } => started.client.kill_pane(request, *pane),
                            SessionEdit::KillSession => started.client.kill_session(request),
                        };
                        let outgoing = match edited {
                            Ok(outgoing) => outgoing,
                            Err(error) => { let _ = reply.send(Err(CoreError::from(error))); continue; }
                        };
                        session_requests.insert(request, (reply, matches!(edit, SessionEdit::KillSession)));
                        if write_session_commands(&activity, &mut started.stream, outgoing).await.is_err() {
                            stream_failed = true; break 'actor;
                        }
                    }
                    ActorCommand::DividerSizing { subscriber, window, token, divider, cells, reply } => {
                        if !subscribers.contains_key(&subscriber) {
                            let _ = reply.send(Err(CoreError::Closed));
                            continue;
                        }
                        if !started.client.model().windows.contains_key(&window) {
                            let _ = reply.send(Err(CoreError::WindowGone));
                            continue;
                        }
                        if window_owners.get(&window) != Some(&subscriber) {
                            let _ = reply.send(Err(CoreError::Rejected(Rejection::NotWindowOwner)));
                            continue;
                        }
                        if window_requests.values().any(|pending| pending.window == window) {
                            let _ = reply.send(Err(CoreError::Busy(BusyReason::Geometry)));
                            continue;
                        }
                        next_window_request += 1;
                        let outgoing = match started.client.resize_divider(next_window_request, window, &token, divider, cells) {
                            Ok(outgoing) => outgoing,
                            Err(error) => { let _ = reply.send(Err(CoreError::from(error))); continue; }
                        };
                        let geom = started.client.model().windows[&window].layout.as_ref().unwrap().root.geom();
                        window_requests.insert(next_window_request, WindowRequest {
                            window, subscriber, grid: Some((geom.w, geom.h)), reply,
                        });
                        if write_session_commands(&activity, &mut started.stream, outgoing).await.is_err() {
                            stream_failed = true; break 'actor;
                        }
                    }
                    ActorCommand::ClaimWindow { subscriber, window, reply } => {
                        if !subscribers.contains_key(&subscriber) {
                            let _ = reply.send(Err(CoreError::Closed));
                            continue;
                        }
                        if !started.client.model().windows.contains_key(&window) {
                            let _ = reply.send(Err(CoreError::WindowGone));
                            continue;
                        }
                        if window_owners.get(&window).is_some_and(|owner| *owner != subscriber) {
                            let _ = reply.send(Err(CoreError::Rejected(Rejection::NotWindowOwner)));
                            continue;
                        }
                        // Wait out any pending release/resize/edit on this window so a delayed
                        // release reply cannot clear the newly established claim.
                        if window_requests.values().any(|pending| pending.window == window) {
                            let _ = reply.send(Err(CoreError::Busy(BusyReason::Sizing)));
                            continue;
                        }
                        // Drop any previous passive claim for this subscriber so switching windows
                        // without pinning never strands edit ownership on the old window.
                        window_owners.retain(|existing, owner| {
                            *owner != subscriber || *existing == window || window_sized.contains(existing)
                        });
                        window_owners.insert(window, subscriber);
                        let _ = reply.send(Ok(()));
                    }
                    ActorCommand::WindowSizing { subscriber, window, grid, acquire, reply } => {
                        let owner = window_owners.get(&window).copied();
                        // A killed window's release has nothing left to restore.
                        if grid.is_none()
                            && !acquire
                            && owner == Some(subscriber)
                            && !started.client.model().windows.contains_key(&window)
                        {
                            window_owners.remove(&window);
                            window_sized.remove(&window);
                            let _ = reply.send(Ok((0, 0)));
                            continue;
                        }
                        if !subscribers.contains_key(&subscriber) {
                            let _ = reply.send(Err(CoreError::Closed));
                            continue;
                        }
                        if !started.client.model().windows.contains_key(&window) {
                            let _ = reply.send(Err(CoreError::WindowGone));
                            continue;
                        }
                        if owner.is_some_and(|owner| owner != subscriber) || (!acquire && owner != Some(subscriber)) {
                            let _ = reply.send(Err(CoreError::Rejected(Rejection::NotWindowOwner)));
                            continue;
                        }
                        // A canceled waiter does not cancel a remote geometry edit.
                        // Keep it serialized until the acknowledgement/refresh arrives.
                        if window_requests.values().any(|pending| pending.window == window) {
                            let _ = reply.send(Err(CoreError::Busy(BusyReason::Sizing)));
                            continue;
                        }
                        // Releasing a passively claimed window that was never pinned drops
                        // ownership cleanly without writing `window-size latest` to tmux.
                        if grid.is_none() && !acquire && !window_sized.contains(&window) {
                            window_owners.remove(&window);
                            let _ = reply.send(Ok((0, 0)));
                            continue;
                        }
                        if grid.is_some() {
                            // Drop any previous passive claim when acquiring/sizing another window.
                            window_owners.retain(|existing, owner| {
                                *owner != subscriber || *existing == window || window_sized.contains(existing)
                            });
                            window_sized.insert(window);
                        }
                        window_owners.insert(window, subscriber);
                        next_window_request += 1;
                        window_requests.insert(next_window_request, WindowRequest { window, subscriber, grid, reply });
                        let outgoing = started.client.size_window(next_window_request, window, grid);
                        if write_session_commands(&activity, &mut started.stream, outgoing).await.is_err() {
                            stream_failed = true; break 'actor;
                        }
                    }
                    ActorCommand::Register { reply } => {
                        let id = next_subscriber;
                        next_subscriber = next_subscriber.saturating_add(1);
                        let state = DeliveryState::new();
                        let (tx, rx) = mpsc::channel(SUBSCRIBER_MAX_EVENTS);
                        subscribers.insert(id, Subscriber { tx, state: Arc::clone(&state) });
                        output_demands.insert(id, None);
                        let mut outgoing = started.client.set_output_windows(output_union(&output_demands));
                        // It wants all output until it chooses a window.
                        outgoing.extend(started.client.set_skipped_windows(skipped_windows(&output_demands, &skipping)));
                        activity.set(true);
                        if write_session_commands(&activity, &mut started.stream, outgoing).await.is_err() {
                            stream_failed = true; break 'actor;
                        }
                        let _ = reply.send((id, EventReceiver { rx, state }));
                    }
                    ActorCommand::SendBytes { pane, bytes, enter_gap, reply } => {
                        let result = write_session_commands(&activity, &mut started.stream, started.client.send_bytes(pane, &bytes, enter_gap)).await;
                        let failed = result.is_err();
                        let _ = reply.send(result);
                        if failed { stream_failed = true; break 'actor; }
                    }
                    ActorCommand::SendPaste { pane, bytes, bracketed, reply } => {
                        let result = write_session_commands(&activity, &mut started.stream, started.client.send_paste(pane, &bytes, bracketed)).await;
                        let failed = result.is_err();
                        let _ = reply.send(result);
                        if failed { stream_failed = true; break 'actor; }
                    }
                    ActorCommand::EnableFlowControl { pause_after_secs, reply } => {
                        let outgoing = started.client.enable_flow_control(pause_after_secs);
                        let result = write_session_commands(&activity, &mut started.stream, outgoing).await;
                        let failed = result.is_err();
                        let _ = reply.send(result);
                        if failed { stream_failed = true; break 'actor; }
                    }
                    ActorCommand::SkipOutput { subscriber, reply } => {
                        if !subscribers.contains_key(&subscriber) {
                            let _ = reply.send(Err(CoreError::Closed));
                            continue;
                        }
                        skipping.insert(subscriber);
                        let outgoing = started.client.set_skipped_windows(skipped_windows(&output_demands, &skipping));
                        let result = write_session_commands(&activity, &mut started.stream, outgoing).await;
                        let failed = result.is_err();
                        let _ = reply.send(result);
                        if failed { stream_failed = true; break 'actor; }
                    }
                    ActorCommand::ContinuePane { pane, reply } => {
                        let outgoing = started.client.continue_pane(pane);
                        let result = write_session_commands(&activity, &mut started.stream, outgoing).await;
                        let failed = result.is_err();
                        let _ = reply.send(result);
                        if failed { stream_failed = true; break 'actor; }
                    }
                    ActorCommand::RefreshPausedPane { subscriber, pane, reply } => {
                        if !subscribers.contains_key(&subscriber) {
                            let _ = reply.send(Err(CoreError::Closed));
                            continue;
                        }
                        if let Some(error) = started.client.output_error() {
                            let _ = reply.send(Err(CoreError::from(error.clone())));
                            continue;
                        }
                        let outgoing = started.client.refresh_paused_pane(pane);
                        if write_session_commands(&activity, &mut started.stream, outgoing).await.is_err() {
                            let _ = reply.send(Err(CoreError::TransportLost(None)));
                            stream_failed = true;
                            break 'actor;
                        }
                        if started.client.seed_complete() {
                            let _ = reply.send(snapshot(started.client.model(), sequence));
                        } else {
                            pending_snapshots.push(reply);
                        }
                    }
                    ActorCommand::ExitPaneMode { pane, reply } => {
                        let outgoing = started.client.exit_pane_mode(pane);
                        let result = write_session_commands(&activity, &mut started.stream, outgoing).await;
                        let failed = result.is_err();
                        let _ = reply.send(result);
                        if failed { stream_failed = true; break 'actor; }
                    }
                    ActorCommand::Snapshot { subscriber, reply } => {
                        // A lease that skipped a flood ahead takes this snapshot live:
                        // its window continues and is captured afresh first.
                        let mut outgoing = Vec::new();
                        if skipping.remove(&subscriber) {
                            // Reapplying the policy also clears an error a skip's pause got.
                            outgoing = started.client.set_output_windows(output_union(&output_demands));
                            outgoing.extend(started.client.set_skipped_windows(skipped_windows(&output_demands, &skipping)));
                        }
                        // Bound the replay of what this lease shows; a hidden one
                        // takes a fresh snapshot when it is shown again.
                        outgoing.extend(match output_demands.get(&subscriber) {
                            Some(Some(None)) => Vec::new(),
                            Some(Some(window)) => started.client.compact_for_snapshot(*window),
                            _ => started.client.compact_for_snapshot(None),
                        });
                        if write_session_commands(&activity, &mut started.stream, outgoing).await.is_err() {
                            stream_failed = true; break 'actor;
                        }
                        if let Some(error) = started.client.output_error() {
                            let _ = reply.send(Err(CoreError::from(error.clone())));
                        } else if started.client.seed_complete() {
                            let _ = reply.send(snapshot(started.client.model(), sequence));
                        } else {
                            pending_snapshots.push(reply);
                        }
                    }
                    ActorCommand::Release { subscriber } => {
                        window_requests.retain(|id, request| {
                            if request.subscriber == subscriber {
                                started.client.cancel_divider(*id);
                                false
                            } else { true }
                        });
                        let windows: Vec<_> = window_owners.iter().filter_map(|(window, owner)| (*owner == subscriber).then_some(*window)).collect();
                        for window in windows {
                            window_owners.remove(&window);
                            // Only windows actually pinned via `resize-window` need restoring to `latest`.
                            if !window_sized.remove(&window) || !started.client.model().windows.contains_key(&window) { continue; }
                            next_window_request += 1;
                            let outgoing = started.client.size_window(next_window_request, window, None);
                            if write_session_commands(&activity, &mut started.stream, outgoing).await.is_err() { stream_failed = true; break 'actor; }
                        }
                        if let Some(subscriber) = subscribers.remove(&subscriber) {
                            subscriber.state.close(CloseReason::Detached);
                        }
                        output_demands.remove(&subscriber);
                        skipping.remove(&subscriber);
                        if subscribers.is_empty() {
                            detach_requested = true;
                            if write_session_commands(&activity, &mut started.stream, started.client.detach()).await.is_err() {
                                stream_failed = true;
                            }
                            break 'actor;
                        }
                        let mut outgoing = started.client.set_output_windows(output_union(&output_demands));
                        outgoing.extend(started.client.set_skipped_windows(skipped_windows(&output_demands, &skipping)));
                        if write_session_commands(&activity, &mut started.stream, outgoing).await.is_err() {
                            stream_failed = true; break 'actor;
                        }
                        flush_output_snapshots(&started.client, sequence, &output_demands, &mut pending_output);
                    }
                    ActorCommand::Shutdown { reply } => {
                        shutdown_waiters.push(reply);
                        if !detach_requested {
                            for window in window_sized.iter().copied().collect::<Vec<_>>() {
                                if !started.client.model().windows.contains_key(&window) {
                                    continue;
                                }
                                next_window_request += 1;
                                let outgoing = started.client.size_window(next_window_request, window, None);
                                if write_session_commands(&activity, &mut started.stream, outgoing).await.is_err() { stream_failed = true; break; }
                            }
                            window_owners.clear();
                            window_sized.clear();
                            detach_requested = true;
                            for subscriber in subscribers.values() {
                                subscriber.state.close(CloseReason::Detached);
                            }
                            subscribers.clear();
                            if write_session_commands(&activity, &mut started.stream, started.client.detach()).await.is_err() {
                                stream_failed = true;
                            }
                        }
                        break 'actor;
                    }
                }
            }
        }
        let active = output_activity_active(&output_demands, &started.client);
        activity.set(active);
        dormant = !active;
    }

    let events = started.parser.finish();
    pool.energy
        .lines(energy_slot, dormant, &started.parser.take_tally());
    for event in events {
        let (_, changes) = apply_event(&mut started.client, event);
        publish_changes(
            changes,
            &subscribers,
            &mut sequence,
            &output_demands,
            started.client.model(),
        );
    }
    drop(activity);
    let reason = if detach_requested || closed.load(Ordering::SeqCst) {
        CloseReason::Detached
    } else if saw_exit {
        CloseReason::RemoteExit
    } else {
        CloseReason::TransportLost
    };
    for subscriber in subscribers.values() {
        subscriber.state.close(reason);
    }
    // Publish the cause before terminal state and before awaited teardown.
    // Operations racing the close callback must retain its retryability.
    closed.store(true, Ordering::SeqCst);
    // A wedged tmux client leaves its SSH connection healthy (the transport's heartbeat
    // judges that): the pool keeps it for the reattach, and keeps it open while the
    // stream's teardown below kills the client (russh signals it), releasing it in tmux.
    if !wedged && (stream_failed || matches!(reason, CloseReason::TransportLost)) {
        pool.invalidate_if_same(&key.host, &connection).await;
    }
    subscribers.clear();
    for pending in pending_output {
        let error = if reason == CloseReason::TransportLost {
            CoreError::TransportLost(None)
        } else {
            CoreError::Closed
        };
        let _ = pending.reply.send(Err(error));
    }
    for reply in pending_snapshots {
        let error = if reason == CloseReason::TransportLost {
            CoreError::TransportLost(None)
        } else {
            CoreError::Closed
        };
        let _ = reply.send(Err(error));
    }
    // `wait` is the graceful path. Dropping its timed-out future drops the
    // stream and activates the transport's explicit kill path
    // (`kill_on_drop` for OpenSSH, the cancel guard for russh), so a remote
    // that ignores detach cannot retain an actor indefinitely.
    let exit = tokio::time::timeout(Duration::from_secs(4), started.stream.wait()).await;
    if reason != CloseReason::Detached
        && let Ok(Ok(status)) = exit
        && (status.is_some_and(|code| code != 0) || stderr_seen)
    {
        crate::diagnostics::remote_exit("control-stream", None, status, stderr_seen);
    }
    for waiter in shutdown_waiters {
        let _ = waiter.send(());
    }
}

async fn write_session_commands(
    activity: &SessionActivity<'_>,
    stream: &mut ExecStream,
    commands: Vec<String>,
) -> Result<(), CoreError> {
    if !commands.is_empty() {
        // Keep liveness armed until the protocol queue confirms completion,
        // even if the command withdraws the final visible lease's demand or
        // its caller cancels. A blocked write also needs that same deadline.
        activity.set(true);
    }
    write_commands(stream, commands).await
}
