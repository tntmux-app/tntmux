//! Session event delivery and SSH sign-in callbacks.

use std::panic::{AssertUnwindSafe, catch_unwind};
use std::sync::{Arc, RwLock};

use tntmux_core::client::{
    CloseReason as CoreCloseReason, Delivery, SessionEvent as CoreSessionEvent, StructureChange,
};
use tntmux_core::transport::SignInPrompts;

#[cfg(doc)]
use crate::TntmuxCore;
use crate::{PaneMetadata, raw_output};

/// What changed in a session's structure.
#[derive(uniffi::Enum, Clone, Copy, Debug, PartialEq, Eq)]
pub enum StructureKind {
    /// A window's layout changed.
    LayoutChange,
    /// A window was added.
    WindowAdd,
    /// A window closed.
    WindowClose,
    /// A window was renamed.
    WindowRenamed,
    /// tmux reported the control client's session (`%session-changed`).
    SessionChanged,
    /// The session was renamed.
    SessionRenamed,
    /// The session's current window changed.
    SessionWindowChanged,
    /// Flow control paused a pane's output.
    PanePaused,
    /// A paused pane's output continued.
    PaneContinued,
}

/// A change to a session's windows, panes, or flow control, as [`EventListener::on_structure`]
/// reports it.
#[derive(uniffi::Record, Clone, Debug)]
pub struct StructureEvent {
    /// The change that tmux reported.
    pub kind: StructureKind,
    /// The session, for `SessionChanged`, `SessionRenamed`, and `SessionWindowChanged`.
    pub session_id: Option<u64>,
    /// The window, for window changes, layout changes, and `SessionWindowChanged`.
    pub window_id: Option<u64>,
    /// The pane, for `PanePaused` and `PaneContinued`.
    pub pane_id: Option<u64>,
    /// The new name as lossy UTF-8, for `WindowRenamed`, `SessionChanged`, and `SessionRenamed`.
    pub name: Option<String>,
    /// An English description of the change, such as `window @3 added`.
    pub summary: String,
}

impl From<StructureChange> for StructureEvent {
    fn from(value: StructureChange) -> Self {
        match value {
            StructureChange::LayoutChanged { window } => Self::window(
                StructureKind::LayoutChange,
                window.0,
                format!("layout changed for @{}", window.0),
            ),
            StructureChange::WindowAdded { window } => Self::window(
                StructureKind::WindowAdd,
                window.0,
                format!("window @{} added", window.0),
            ),
            StructureChange::WindowRemoved { window } => Self::window(
                StructureKind::WindowClose,
                window.0,
                format!("window @{} closed", window.0),
            ),
            StructureChange::WindowRenamed { window, name } => Self {
                kind: StructureKind::WindowRenamed,
                session_id: None,
                window_id: Some(window.0),
                pane_id: None,
                name: Some(String::from_utf8_lossy(&name).into_owned()),
                summary: format!("window @{} renamed", window.0),
            },
            StructureChange::SessionChanged { session, name } => Self::session(
                StructureKind::SessionChanged,
                session.0,
                name,
                "session changed",
            ),
            StructureChange::SessionRenamed { session, name } => Self::session(
                StructureKind::SessionRenamed,
                session.0,
                name,
                "session renamed",
            ),
            StructureChange::SessionWindowChanged { session, window } => Self {
                kind: StructureKind::SessionWindowChanged,
                session_id: Some(session.0),
                window_id: Some(window.0),
                pane_id: None,
                name: None,
                summary: format!("session ${} selected @{}", session.0, window.0),
            },
            StructureChange::PanePaused { pane } => Self::pane(
                StructureKind::PanePaused,
                pane.0,
                format!("pane %{} paused", pane.0),
            ),
            StructureChange::PaneContinued { pane } => Self::pane(
                StructureKind::PaneContinued,
                pane.0,
                format!("pane %{} continued", pane.0),
            ),
        }
    }
}

impl StructureEvent {
    fn window(kind: StructureKind, window_id: u64, summary: String) -> Self {
        Self {
            kind,
            session_id: None,
            window_id: Some(window_id),
            pane_id: None,
            name: None,
            summary,
        }
    }

    fn pane(kind: StructureKind, pane_id: u64, summary: String) -> Self {
        Self {
            kind,
            session_id: None,
            window_id: None,
            pane_id: Some(pane_id),
            name: None,
            summary,
        }
    }

    fn session(kind: StructureKind, session_id: u64, name: Vec<u8>, summary: &str) -> Self {
        Self {
            kind,
            session_id: Some(session_id),
            window_id: None,
            pane_id: None,
            name: Some(String::from_utf8_lossy(&name).into_owned()),
            summary: format!("{summary} ${session_id}"),
        }
    }
}

/// Why a lease closed, as [`EventListener::on_closed`] reports it.
#[derive(uniffi::Enum, Clone, Copy, Debug, PartialEq, Eq)]
pub enum CloseReason {
    /// The lease detached, or its core suspended or shut down.
    Detached,
    /// tmux ended the control client (`%exit`), or the session ended.
    RemoteExit,
    /// The control stream or its SSH connection failed, or tmux stopped answering.
    TransportLost,
}

impl From<CoreCloseReason> for CloseReason {
    fn from(value: CoreCloseReason) -> Self {
        match value {
            CoreCloseReason::Detached => Self::Detached,
            CoreCloseReason::RemoteExit => Self::RemoteExit,
            CoreCloseReason::TransportLost => Self::TransportLost,
        }
    }
}

/// Receives one lease's session events, in sequence order, on one of the core's worker threads.
///
/// The app passes one to [`TntmuxCore::open_session`] for each lease. Each method must
/// return promptly and must never call into the core; post UI work to the main thread. A panic
/// or exception in a method is caught. A lease showing one window gets only that window's pane
/// output, and a hidden lease gets none. Structure and metadata events reach every lease of the
/// session.
///
/// Events can arrive before the lease's first snapshot. Buffer them, install the snapshot,
/// discard the buffered events at or below its watermark, and then apply only later events.
///
/// `previous_sequence` is the sequence of the event this listener received before, or 0 for
/// none. Sequences skip the events a listener doesn't get, so only a `previous_sequence` newer
/// than the listener's baseline means that a delivered event is missing.
#[uniffi::export(with_foreign)]
pub trait EventListener: Send + Sync {
    /// Delivers output bytes of the pane `pane_id`.
    ///
    /// The core has unescaped tmux's control framing and filtered tmux passthrough: an OSC 52
    /// copy arrives unwrapped, and every other passthrough payload is dropped. The pane output
    /// of a session opened with an output lease goes to the raw callback instead.
    fn on_pane_delta(&self, pane_id: u64, sequence: u64, bytes: Vec<u8>, previous_sequence: u64);
    /// Delivers a change to the session's windows, panes, or flow control.
    fn on_structure(&self, sequence: u64, event: StructureEvent, previous_sequence: u64);
    /// Delivers a pane's title or program. A notification the core ignores uses up a sequence
    /// number but never changes the listener's previous sequence.
    fn on_pane_metadata(&self, sequence: u64, metadata: PaneMetadata, previous_sequence: u64);
    /// Reports that this listener missed events, up to `latest_sequence`.
    ///
    /// The core sends it when this listener's queue overflows (256 events or 4 MiB). It also
    /// sends it when it replaces the content of a pane this listener shows with output the
    /// listener never got: a continued pane, or a pane whose delta log overflowed and whose
    /// fresh capture failed or missed output. Listeners that show other windows aren't told,
    /// and an overflowed delta log whose fresh capture succeeds needs no resync.
    ///
    /// Take a fresh snapshot outside the callback, and discard events at or below its watermark.
    fn on_resync_required(&self, latest_sequence: u64);
    /// Reports that the lease closed, once, after the events already queued. A forced shutdown
    /// can stop delivery before it arrives.
    fn on_closed(&self, reason: CloseReason);
}

/// Receives Tailscale SSH check-mode sign-in requests, while a connect waits for the user to sign
/// in through a browser.
///
/// Set it with [`TntmuxCore::set_sign_in_listener`]. The core calls it on the connecting thread
/// or on one of its worker threads. Each method must return promptly and must never call into
/// the core.
#[uniffi::export(with_foreign)]
pub trait SignInListener: Send + Sync {
    /// Reports that wait `wait` of `user@host:port` holds the login until the user opens `url`,
    /// an https link, and signs in. The login then continues by itself; Tailscale holds it for up
    /// to 30 minutes. Each connect has its own `wait`, and the numbers increase. A newer link
    /// for the same wait replaces the older one.
    fn on_sign_in_required(&self, wait: u64, host: String, port: u16, user: String, url: String);
    /// Reports that wait `wait` ended: signed in, refused, timed out, or cancelled. It arrives
    /// once, after the wait's last `on_sign_in_required`, whatever the outcome.
    fn on_sign_in_finished(&self, wait: u64);
}

/// Hands the transport's sign-in prompts to the app's listener, which
/// is set after the core is built.
#[derive(Default)]
pub(super) struct SignInRelay {
    pub(super) listener: RwLock<Option<Arc<dyn SignInListener>>>,
}

impl SignInRelay {
    fn listener(&self) -> Option<Arc<dyn SignInListener>> {
        self.listener.read().ok().and_then(|slot| slot.clone())
    }
}

impl SignInPrompts for SignInRelay {
    fn required(&self, wait: u64, host: &str, port: u16, user: &str, url: &str) {
        if let Some(listener) = self.listener() {
            shielded("on_sign_in_required", || {
                listener.on_sign_in_required(wait, host.into(), port, user.into(), url.into())
            });
        }
    }

    fn finished(&self, wait: u64) {
        if let Some(listener) = self.listener() {
            shielded("on_sign_in_finished", || listener.on_sign_in_finished(wait));
        }
    }
}

pub(super) fn shielded<F: FnOnce()>(what: &str, callback: F) {
    if catch_unwind(AssertUnwindSafe(callback)).is_err() {
        log::warn!(target: tntmux_core::diagnostics::TARGET, "ffi.listener_panic callback={what}");
    }
}

/// A session's raw output: its core's callback and the session's lease token.
type RawLease = Option<(Arc<raw_output::RawOutput>, u64)>;

pub(super) async fn dispatch_events(
    mut receiver: tntmux_core::client::EventReceiver,
    listener: Arc<dyn EventListener>,
    raw: RawLease,
) {
    loop {
        match receiver.recv().await {
            Delivery::Event(event, previous) => match &event.event {
                CoreSessionEvent::PaneDelta { pane, bytes } => {
                    deliver_delta(&raw, &listener, pane.0, event.sequence, bytes, previous);
                }
                CoreSessionEvent::Structure(change) => {
                    shielded("on_structure", || {
                        listener.on_structure(event.sequence, change.clone().into(), previous)
                    });
                }
                CoreSessionEvent::PaneMetadata(metadata) => {
                    shielded("on_pane_metadata", || {
                        listener.on_pane_metadata(event.sequence, metadata.clone().into(), previous)
                    });
                }
            },
            Delivery::ResyncRequired { latest_sequence } => {
                shielded("on_resync_required", || {
                    listener.on_resync_required(latest_sequence)
                });
            }
            Delivery::Closed(reason) => {
                shielded("on_closed", || listener.on_closed(reason.into()));
                break;
            }
        }
    }
}

/// One pane delta, through the session's raw output when it has one, else the listener;
/// either way from the dispatch task, in sequence with the other events.
pub(super) fn deliver_delta(
    raw: &RawLease,
    listener: &Arc<dyn EventListener>,
    pane: u64,
    sequence: u64,
    bytes: &[u8],
    previous: u64,
) {
    if let Some((output, lease)) = raw
        && output.deliver(*lease, pane, sequence, previous, bytes)
    {
        return;
    }
    shielded("on_pane_delta", || {
        listener.on_pane_delta(pane, sequence, bytes.to_vec(), previous)
    });
}
