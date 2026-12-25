//! Per-listener leases on a shared session actor.

use std::sync::Arc;
use std::sync::atomic::{AtomicBool, Ordering};
use std::time::Duration;

use tokio::sync::oneshot;

use crate::control::frame::{PaneId, WindowId};
use crate::failure::{Deadline, InvalidArgument};

use super::actor::{ActorCommand, PaneEdit, SessionEdit};
use super::delivery::{DeliveryState, EventReceiver};
use super::error::CoreError;
use super::events::CloseReason;
use super::snapshots::SessionSnapshot;
use super::task::SessionControl;
use super::{REQUEST_TIMEOUT, lock};

impl SessionControl {
    pub(super) async fn register(
        self: &Arc<Self>,
    ) -> Result<(SessionLease, EventReceiver), CoreError> {
        if self.closed.load(Ordering::SeqCst) {
            return Err(CoreError::Closed);
        }
        let (tx, rx) = oneshot::channel();
        self.tx
            .send(ActorCommand::Register { reply: tx })
            .map_err(|_| CoreError::Closed)?;
        let (subscriber, receiver) = tokio::time::timeout(REQUEST_TIMEOUT, rx)
            .await
            .map_err(|_| {
                crate::diagnostics::control_register_timeout();
                CoreError::Timeout(Deadline::Register)
            })?
            .map_err(|_| CoreError::Closed)?;
        {
            let mut listeners = lock(&self.listeners);
            listeners.retain(|listener| listener.strong_count() != 0);
            if self.closed.load(Ordering::SeqCst) {
                receiver.state.close(CloseReason::Detached);
                return Err(CoreError::Closed);
            }
            listeners.push(Arc::downgrade(&receiver.state));
        }
        Ok((
            SessionLease {
                control: Arc::clone(self),
                subscriber,
                delivery: Arc::clone(&receiver.state),
                detached: AtomicBool::new(false),
            },
            receiver,
        ))
    }
}

/// One reference-counted lease on a shared session actor.
pub struct SessionLease {
    pub(super) control: Arc<SessionControl>,
    pub(super) subscriber: u64,
    pub(super) delivery: Arc<DeliveryState>,
    pub(super) detached: AtomicBool,
}

impl SessionLease {
    fn closure_error(&self) -> CoreError {
        if !self.detached.load(Ordering::SeqCst)
            && self.delivery.closed_reason() == Some(CloseReason::TransportLost)
        {
            CoreError::TransportLost(None)
        } else {
            CoreError::Closed
        }
    }

    async fn request<T>(
        &self,
        build: impl FnOnce(oneshot::Sender<Result<T, CoreError>>) -> ActorCommand,
    ) -> Result<T, CoreError> {
        if self.detached.load(Ordering::SeqCst) || self.control.closed.load(Ordering::SeqCst) {
            return Err(self.closure_error());
        }
        let (tx, rx) = oneshot::channel();
        self.control
            .tx
            .send(build(tx))
            .map_err(|_| self.closure_error())?;
        tokio::time::timeout(REQUEST_TIMEOUT, rx)
            .await
            .map_err(|_| {
                crate::diagnostics::control_request_timeout();
                CoreError::Timeout(Deadline::Request)
            })?
            .map_err(|_| self.closure_error())?
    }

    /// Keys for `pane`, a CR after text waiting `enter_gap` on the server first
    /// ([`crate::control::model::SessionClient::send_bytes`]).
    pub async fn send_bytes(
        &self,
        pane: PaneId,
        bytes: Vec<u8>,
        enter_gap: Duration,
    ) -> Result<(), CoreError> {
        self.request(|reply| ActorCommand::SendBytes {
            pane,
            bytes,
            enter_gap,
            reply,
        })
        .await
    }

    pub async fn send_paste(
        &self,
        pane: PaneId,
        bytes: Vec<u8>,
        bracketed: bool,
    ) -> Result<(), CoreError> {
        self.request(|reply| ActorCommand::SendPaste {
            pane,
            bytes,
            bracketed,
            reply,
        })
        .await
    }

    /// Claims edit ownership of `window` without resizing it, so a passively following tile can
    /// still run pane and window edits while leaving tmux's `window-size` unchanged.
    pub async fn claim_window(&self, window: WindowId) -> Result<(), CoreError> {
        self.request(|reply| ActorCommand::ClaimWindow {
            subscriber: self.subscriber,
            window,
            reply,
        })
        .await
    }

    pub async fn size_window(
        &self,
        window: WindowId,
        grid: Option<(u16, u16)>,
        acquire: bool,
    ) -> Result<(u16, u16), CoreError> {
        if acquire && grid.is_none() {
            return Err(CoreError::InvalidArgument(InvalidArgument::Grid));
        }
        if grid.is_some_and(|(cols, rows)| cols < 2 || rows < 2) {
            return Err(CoreError::InvalidArgument(InvalidArgument::Grid));
        }
        let request = self.request(|reply| ActorCommand::WindowSizing {
            subscriber: self.subscriber,
            window,
            grid,
            acquire,
            reply,
        });
        if grid.is_none() {
            tokio::time::timeout(Duration::from_secs(2), request)
                .await
                .map_err(|_| {
                    crate::diagnostics::sizing_release_timeout();
                    CoreError::Timeout(Deadline::ReleaseSizing)
                })?
        } else {
            request.await
        }
    }

    pub async fn swap_panes(
        &self,
        window: WindowId,
        token: String,
        source: PaneId,
        destination: PaneId,
    ) -> Result<(), CoreError> {
        self.pane_edit(
            window,
            token,
            PaneEdit::Swap {
                source,
                destination,
            },
        )
        .await
    }

    /// Splits `pane` of `window`, side by side when `beside`, else stacked; the new pane stays inactive.
    pub async fn split_pane(
        &self,
        window: WindowId,
        token: String,
        pane: PaneId,
        beside: bool,
    ) -> Result<(), CoreError> {
        self.pane_edit(window, token, PaneEdit::Split { pane, beside })
            .await
    }

    /// Toggles `window`'s zoom: zooms `pane` to the whole window, or unzooms the window if it is zoomed.
    pub async fn zoom_pane(
        &self,
        window: WindowId,
        token: String,
        pane: PaneId,
    ) -> Result<(), CoreError> {
        self.pane_edit(window, token, PaneEdit::Zoom { pane }).await
    }

    /// Renames `window`, which this lease shows, to `name` (taken literally).
    pub async fn rename_window(&self, window: WindowId, name: String) -> Result<(), CoreError> {
        self.session_edit(SessionEdit::RenameWindow { window, name })
            .await
    }

    /// Renames this lease's session to `name` (taken literally).
    pub async fn rename_session(&self, name: String) -> Result<(), CoreError> {
        self.session_edit(SessionEdit::RenameSession { name }).await
    }

    /// Kills `window`, which this lease shows, and its programs.
    pub async fn kill_window(&self, window: WindowId) -> Result<(), CoreError> {
        self.session_edit(SessionEdit::KillWindow { window }).await
    }

    /// Kills `pane`, in a window this lease shows, and its program; the window goes with its last pane.
    pub async fn kill_pane(&self, pane: PaneId) -> Result<(), CoreError> {
        self.session_edit(SessionEdit::KillPane { pane }).await
    }

    /// Kills this lease's session and its programs; every lease of it then ends.
    pub async fn kill_session(&self) -> Result<(), CoreError> {
        self.session_edit(SessionEdit::KillSession).await
    }

    /// A rename or a `kill-*` command, done once tmux has taken it.
    async fn session_edit(&self, edit: SessionEdit) -> Result<(), CoreError> {
        self.request(|reply| ActorCommand::SessionEdit {
            subscriber: self.subscriber,
            edit,
            reply,
        })
        .await
    }

    /// One of the window's pane edits, confirmed once tmux reports the window again (none of them resizes it).
    async fn pane_edit(
        &self,
        window: WindowId,
        token: String,
        edit: PaneEdit,
    ) -> Result<(), CoreError> {
        self.request(|reply| ActorCommand::PaneEdit {
            subscriber: self.subscriber,
            window,
            token,
            edit,
            reply,
        })
        .await
        .map(|_| ())
    }

    pub async fn resize_divider(
        &self,
        window: WindowId,
        token: String,
        divider: u32,
        cells: i32,
    ) -> Result<(), CoreError> {
        self.request(|reply| ActorCommand::DividerSizing {
            subscriber: self.subscriber,
            window,
            token,
            divider,
            cells,
            reply,
        })
        .await
        .map(|_| ())
    }

    pub async fn enable_flow_control(&self, pause_after_secs: u32) -> Result<(), CoreError> {
        self.request(|reply| ActorCommand::EnableFlowControl {
            pause_after_secs,
            reply,
        })
        .await
    }

    pub async fn continue_pane(&self, pane: PaneId) -> Result<(), CoreError> {
        self.request(|reply| ActorCommand::ContinuePane { pane, reply })
            .await
    }

    /// Captures a fresh screen of a flow-control-paused `pane` while keeping it paused in tmux,
    /// returning the updated snapshot once the capture lands.
    pub async fn refresh_paused_pane(&self, pane: PaneId) -> Result<SessionSnapshot, CoreError> {
        let subscriber = self.subscriber;
        self.request(|reply| ActorCommand::RefreshPausedPane {
            subscriber,
            pane,
            reply,
        })
        .await
    }

    pub async fn exit_pane_mode(&self, pane: PaneId) -> Result<(), CoreError> {
        self.request(|reply| ActorCommand::ExitPaneMode { pane, reply })
            .await
    }

    /// This lease is skipping a flood ahead to fresh captures: pause its window's
    /// output in tmux unless another lease still shows that window. The lease's
    /// next snapshot (or output window change) continues and re-captures it.
    pub async fn skip_output(&self) -> Result<(), CoreError> {
        let subscriber = self.subscriber;
        self.request(|reply| ActorCommand::SkipOutput { subscriber, reply })
            .await
    }

    pub async fn snapshot(&self) -> Result<SessionSnapshot, CoreError> {
        let subscriber = self.subscriber;
        self.request(|reply| ActorCommand::Snapshot { subscriber, reply })
            .await
    }

    /// Select the window this lease currently displays, or suppress its output
    /// demand while hidden. The returned snapshot is the resume sequence barrier;
    /// callers must replace retained terminal content, never replay hidden bytes.
    /// This does not detach the lease, change sizing, or close its pooled SSH.
    pub async fn set_output_window(
        &self,
        window: Option<WindowId>,
    ) -> Result<SessionSnapshot, CoreError> {
        self.request(|reply| ActorCommand::OutputWindow {
            subscriber: self.subscriber,
            window,
            reply,
        })
        .await
    }

    pub fn detach(&self) {
        if !self.detached.swap(true, Ordering::SeqCst) {
            let _ = self.control.tx.send(ActorCommand::Release {
                subscriber: self.subscriber,
            });
        }
    }
}

impl Drop for SessionLease {
    fn drop(&mut self) {
        self.detach();
    }
}
