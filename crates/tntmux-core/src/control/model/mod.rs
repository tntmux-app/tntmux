//! Session model + attach/seed sequence, flow control, and format
//! subscriptions.
//!
//! `SessionClient` is the sans-I/O heart of an attach: it emits the
//! command lines to write to `tmux -C` stdin and consumes the
//! [`Event`]s parsed from stdout, maintaining a [`SessionModel`] of
//! windows, panes, layouts, and per-pane content. Callers own the
//! transport; every method returns the follow-up commands to send.
//!
//! Seed sequence (docs/control-mode.md, "Attach and seed"; also the
//! reconnect sequence, reconnect is not a special case): the session's
//! identity, then
//! `list-windows -F` / `list-panes -sF` to build the structure, then
//! each pane's input modes and `capture-pane -p -e -J -S -<depth>` to
//! seed content. The client never sizes itself: it attaches with
//! `ignore-size`, and leases size windows ([`SessionClient::size_window`]).
//! `%output` deltas apply only to panes whose capture reply has landed:
//! a capture reflects everything tmux already wrote to the stream, so
//! pre-capture `%output` for that pane is already inside the snapshot
//! and MUST be dropped, never buffered: applying it too would double
//! bytes (`seed_replays_are_deterministic` and the live suite pin this
//! down).

mod edits;
mod input;
mod notifications;
mod output;
mod replies;
mod rows;
mod seed;
mod state;
mod subscriptions;

#[cfg(test)]
mod edits_tests;
#[cfg(test)]
mod fixtures_tests;
#[cfg(test)]
mod flow_tests;
#[cfg(test)]
mod input_tests;
#[cfg(test)]
mod mouse_tests;
#[cfg(test)]
mod notifications_tests;
#[cfg(test)]
mod rows_tests;
#[cfg(test)]
mod seed_tests;
#[cfg(test)]
mod subscriptions_tests;
#[cfg(test)]
mod visibility_tests;

pub use edits::{SessionReply, WindowReply};
pub use state::{
    CursorState, CursorStyle, Issue, ModelChange, MouseMode, MouseTracking, PaneCommand,
    PaneContent, PaneMetadata, PaneState, SessionModel, WindowState,
};
pub use subscriptions::{
    PANE_COMMAND_FORMAT, PANE_COMMAND_SUBSCRIPTION, PANE_TITLE_SUBSCRIPTION, SubscribeError,
};

use crate::control::commands::{CommandQueue, Correlated};
use crate::control::frame::{Event, PaneId, WindowId};
use crate::failure::ControlFailure;
use std::collections::{BTreeMap, BTreeSet};

/// Scrollback depth to seed (`capture-pane -S -<depth>`), in lines: as much
/// as termlib's terminal keeps (its `maxScrollbackLines`), so a reseed never
/// replays lines the terminal then drops.
pub const DEFAULT_SEED_DEPTH: u32 = 1000;

/// Per-pane delta-log cap (flow control's bounded memory). Renderers normally
/// consume deltas and re-seed long before this; if nothing drains a
/// flooding pane, the client self-heals by re-seeding it from a fresh
/// capture instead of growing without bound (a capture covers at
/// least the seed depth, so no content the model promises is lost).
pub const MAX_PANE_DELTA_BYTES: usize = 4 * 1024 * 1024;

/// A snapshot re-captures a pane whose delta log is longer than this and than
/// its own seed ([`SessionClient::compact_for_snapshot`]).
pub const SNAPSHOT_RECAPTURE_BYTES: usize = 64 * 1024;

#[derive(Debug, Clone, PartialEq, Eq)]
enum Tag {
    DividerCheck(u64, WindowId, String, u32, i32),
    Input,
    Detach,
    SessionInfo,
    ListWindows,
    ListPanes,
    Capture(PaneId),
    InputModes(PaneId),
    Flow,
    Resume(PaneId),
    ExitMode,
    PaneCommand(PaneId),
    OutputPause(PaneId),
    OutputResume(PaneId),
    OutputFlag,
    Subscribe,
    WindowCommand(u64, WindowId),
    WindowRefresh(u64, WindowId),
    /// A rename or a `kill-*` command; `refresh` re-lists the structure once tmux takes it (not
    /// after a `kill-session`), and a killed window leaves the model then.
    SessionCommand(u64, bool, Option<WindowId>),
}

/// Sans-I/O control-mode session client (seed + steady state).
#[derive(Debug)]
pub struct SessionClient {
    model: SessionModel,
    queue: CommandQueue<Tag>,
    /// Panes whose capture reply has landed: only these take deltas.
    seeded: BTreeSet<PaneId>,
    /// Captures issued but not yet answered (no double-issue when a
    /// refresh overlaps a layout change).
    capture_pending: BTreeSet<PaneId>,
    /// Panes whose delta log overflowed: subscribers are still in sync and keep
    /// receiving output while the model's own copy waits for its fresh capture.
    recapturing: BTreeSet<PaneId>,
    /// Panes respawned while an older capture was already in flight: discard that
    /// stale capture when it lands and issue a fresh one for the new process.
    recapture_again: BTreeSet<PaneId>,
    /// Panes whose post-respawn capture should emit [`ModelChange::ResyncRequired`]
    /// once it finishes (or fails), rather than on the subscription line itself.
    respawn_resync: BTreeSet<PaneId>,
    capture_modes: BTreeMap<PaneId, rows::CaptureModes>,
    /// Per-pane tmux passthrough unwrapping of seeded output; restarts with each seed.
    passthrough: BTreeMap<PaneId, super::passthrough::PassthroughUnwrap>,
    /// None delivers every pane's output; Some is the union of the leases' windows.
    output_windows: Option<BTreeSet<WindowId>>,
    /// Windows whose every viewer is skipping a flood ahead to fresh captures:
    /// their panes are paused like hidden ones, without the client going quiet.
    skipped_windows: BTreeSet<WindowId>,
    output_suspended: BTreeSet<PaneId>,
    output_idle: bool,
    output_refresh_pending: bool,
    output_error: Option<ControlFailure>,
    depth: u32,
    issues: Vec<Issue>,
    changes: Vec<ModelChange>,
    window_replies: Vec<WindowReply>,
    session_replies: Vec<SessionReply>,
    divider_preflights: BTreeSet<u64>,
}

impl SessionClient {
    /// A client that seeds `depth` lines of each pane's scrollback. tmux sizes
    /// the session's windows, and [`Self::size_window`] sizes one.
    pub fn new(depth: u32) -> Self {
        SessionClient {
            model: SessionModel::default(),
            queue: CommandQueue::new(),
            seeded: BTreeSet::new(),
            capture_pending: BTreeSet::new(),
            recapturing: BTreeSet::new(),
            recapture_again: BTreeSet::new(),
            respawn_resync: BTreeSet::new(),
            capture_modes: BTreeMap::new(),
            passthrough: BTreeMap::new(),
            output_windows: None,
            skipped_windows: BTreeSet::new(),
            output_suspended: BTreeSet::new(),
            output_idle: false,
            output_refresh_pending: false,
            output_error: None,
            depth,
            issues: Vec::new(),
            changes: Vec::new(),
            window_replies: Vec::new(),
            session_replies: Vec::new(),
            divider_preflights: BTreeSet::new(),
        }
    }

    pub fn model(&self) -> &SessionModel {
        &self.model
    }

    /// Commands written and still awaiting their reply.
    pub fn in_flight(&self) -> usize {
        self.queue.in_flight()
    }

    /// Unexpected-but-survivable protocol events since the last drain.
    pub fn drain_issues(&mut self) -> Vec<Issue> {
        std::mem::take(&mut self.issues)
    }

    /// Request an orderly tmux detach.
    pub fn detach(&mut self) -> Vec<String> {
        let mut out = Vec::new();
        self.push(&mut out, "detach-client".to_string(), Tag::Detach);
        out
    }

    fn push(&mut self, out: &mut Vec<String>, cmd: String, tag: Tag) {
        let line = self
            .queue
            .send(&cmd, tag)
            .expect("internally built commands contain no newline");
        out.push(line);
    }

    #[cfg(test)]
    pub(crate) fn handle_event(&mut self, event: Event) -> Vec<String> {
        self.handle_event_with_changes(event).0
    }

    /// Feed one event and atomically take its protocol-ordered domain changes.
    pub fn handle_event_with_changes(&mut self, event: Event) -> (Vec<String>, Vec<ModelChange>) {
        let mut out = Vec::new();
        // Terminal output is the hot path: visibility has not changed, so it
        // must not allocate or scan every pane for every incoming byte batch.
        let reconcile = !matches!(
            event,
            Event::Output { .. } | Event::ExtendedOutput { .. } | Event::SubscriptionChanged { .. }
        );
        match self.queue.on_event(event) {
            Correlated::Reply(tag, reply) => self.on_reply(tag, reply, &mut out),
            Correlated::Orphan(_) => self.issues.push(Issue::OrphanReply),
            // A hook's reply (`after-split-window` and the like): nothing this client sent.
            Correlated::Foreign(_) => {}
            Correlated::Notification(event) => self.on_notification(event, &mut out),
        }
        if reconcile {
            self.reconcile_output(&mut out);
        }
        (out, std::mem::take(&mut self.changes))
    }
}
