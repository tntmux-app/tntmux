//! Operations on one session lease.

use std::sync::Arc;
use std::time::Duration;

use tntmux_core::client::SessionLease;
use tntmux_core::control::frame::PaneId;

use crate::errors::map_error;
use crate::runtime::RuntimeOwner;
#[cfg(doc)]
use crate::{EventListener, TntmuxCore};
use crate::{InvalidArgumentReason, RetryClass, SessionSnapshot, TntmuxError, WindowGrid};

pub(super) const MAX_INPUT_BYTES: usize = 1024 * 1024;

/// One lease on a session, from [`TntmuxCore::open_session`].
///
/// Leases on one session share its session actor and control stream, and sessions on one host
/// share an SSH connection over separate channels. Detaching one lease never affects the others;
/// when the last one detaches, the core detaches its tmux client. The core encodes all input and
/// builds every tmux command. Its methods block until the work is done, so call the ones that can
/// wait off the UI thread.
///
/// Edits to a window (pane swaps, splits, zooms, and kills, divider moves, and window renames
/// and kills) need this lease to hold the window's size, through [`SessionHandle::size_window`].
/// Otherwise they fail with `Rejected` (`NotWindowOwner`). Pane swaps, splits, and zooms and
/// divider moves also take the window's `layout_token` from a snapshot, and fail with `Rejected`
/// (`LayoutChanged`) when the layout has changed since. A window runs one of those or one sizing
/// request at a time, and another fails with [`TntmuxError::Busy`] until it's confirmed.
#[derive(uniffi::Object)]
pub struct SessionHandle {
    pub(super) runtime: Arc<RuntimeOwner>,
    pub(super) lease: Arc<SessionLease>,
    #[cfg(feature = "desktop")]
    pub(super) vt: Option<Arc<crate::vt_lease::VtLeaseStore>>,
}

#[uniffi::export]
impl SessionHandle {
    /// Swaps the panes `source_pane_id` and `destination_pane_id` of window `window_id`.
    /// Confirmed once tmux reports the window again. Fails with `Rejected` (`UnzoomRequired`)
    /// while the window is zoomed.
    pub fn swap_panes(
        &self,
        window_id: u64,
        layout_token: String,
        source_pane_id: u64,
        destination_pane_id: u64,
    ) -> Result<(), TntmuxError> {
        self.runtime
            .block_on(self.lease.swap_panes(
                tntmux_core::control::frame::WindowId(window_id),
                layout_token,
                tntmux_core::control::frame::PaneId(source_pane_id),
                tntmux_core::control::frame::PaneId(destination_pane_id),
            ))?
            .map_err(map_error)
    }

    /// Splits pane `pane_id` of window `window_id` in two: side by side when `beside`, and
    /// otherwise stacked. The new pane stays inactive. Confirmed once tmux reports the window
    /// again.
    pub fn split_pane(
        &self,
        window_id: u64,
        layout_token: String,
        pane_id: u64,
        beside: bool,
    ) -> Result<(), TntmuxError> {
        self.runtime
            .block_on(self.lease.split_pane(
                tntmux_core::control::frame::WindowId(window_id),
                layout_token,
                tntmux_core::control::frame::PaneId(pane_id),
                beside,
            ))?
            .map_err(map_error)
    }

    /// Zooms pane `pane_id` to fill window `window_id`, or unzooms the window when it's zoomed.
    pub fn zoom_pane(
        &self,
        window_id: u64,
        layout_token: String,
        pane_id: u64,
    ) -> Result<(), TntmuxError> {
        self.runtime
            .block_on(self.lease.zoom_pane(
                tntmux_core::control::frame::WindowId(window_id),
                layout_token,
                tntmux_core::control::frame::PaneId(pane_id),
            ))?
            .map_err(map_error)
    }

    /// Renames window `window_id` to `name`, taken literally. Fails with `InvalidArgument`
    /// (`InvalidName`) for a name that tmux can't take literally.
    pub fn rename_window(&self, window_id: u64, name: String) -> Result<(), TntmuxError> {
        self.runtime
            .block_on(
                self.lease
                    .rename_window(tntmux_core::control::frame::WindowId(window_id), name),
            )?
            .map_err(map_error)
    }

    /// Renames this lease's session to `name`, taken literally. Fails with `InvalidArgument`
    /// (`InvalidName`) for a name that tmux can't take literally.
    pub fn rename_session(&self, name: String) -> Result<(), TntmuxError> {
        self.runtime
            .block_on(self.lease.rename_session(name))?
            .map_err(map_error)
    }

    /// Kills window `window_id` and its programs.
    pub fn kill_window(&self, window_id: u64) -> Result<(), TntmuxError> {
        self.runtime
            .block_on(
                self.lease
                    .kill_window(tntmux_core::control::frame::WindowId(window_id)),
            )?
            .map_err(map_error)
    }

    /// Kills pane `pane_id` and its program. The window closes with its last pane. Fails with
    /// `Rejected` (`NotWindowOwner`) unless this lease holds the size of the pane's window.
    pub fn kill_pane(&self, pane_id: u64) -> Result<(), TntmuxError> {
        self.runtime
            .block_on(
                self.lease
                    .kill_pane(tntmux_core::control::frame::PaneId(pane_id)),
            )?
            .map_err(map_error)
    }

    /// Kills this lease's session and its programs. Every lease on the session then closes.
    pub fn kill_session(&self) -> Result<(), TntmuxError> {
        self.runtime
            .block_on(self.lease.kill_session())?
            .map_err(map_error)
    }

    /// Moves divider `divider_id` of window `window_id` by `cells`: positive `cells` move it
    /// right or down, and negative `cells` left or up.
    ///
    /// Fails with `InvalidArgument` (`InvalidDisplacement`) for 0 cells or more than 65,535.
    /// Fails with `Rejected` when the window shows pane scrollbars, the divider is gone or can't
    /// move, or it's already at its limit.
    pub fn resize_divider(
        &self,
        window_id: u64,
        layout_token: String,
        divider_id: u32,
        cells: i32,
    ) -> Result<(), TntmuxError> {
        self.runtime
            .block_on(self.lease.resize_divider(
                tntmux_core::control::frame::WindowId(window_id),
                layout_token,
                divider_id,
                cells,
            ))?
            .map_err(map_error)
    }
    /// Claims edit ownership of `window_id` without resizing it, so a passively following tile
    /// can split, swap, zoom, resize dividers, rename, or close without changing tmux's
    /// `window-size` option. Fails with `Rejected` (`NotWindowOwner`) when another lease owns
    /// the window, or `WindowGone` if the window no longer exists.
    pub fn claim_window(&self, window_id: u64) -> Result<(), TntmuxError> {
        self.runtime
            .block_on(
                self.lease
                    .claim_window(tntmux_core::control::frame::WindowId(window_id)),
            )?
            .map_err(map_error)
    }

    /// Acquires, updates, or releases this lease's hold on the size of window `window_id`, and
    /// returns the size tmux confirmed.
    ///
    /// With a `grid` and `acquire`, the lease takes the window's size and resizes it. With a
    /// `grid` and no `acquire`, it resizes a window whose size it already holds. With neither,
    /// it releases the window to tmux's own sizing; releasing a window that's gone returns a 0
    /// by 0 grid. Detaching releases every window the lease holds.
    ///
    /// Fails with `Rejected` (`NotWindowOwner`) when another lease holds the size, or when this
    /// lease updates or releases a size it doesn't hold. Fails with `Rejected`
    /// (`GridNotApplied`) when tmux applies a different size, with `InvalidArgument`
    /// (`InvalidGrid`) for fewer than 2 columns or rows or an acquire without a `grid`, and with
    /// `Busy` (`SizingPending`) while another request on the window is unconfirmed. A release
    /// waits at most 2 seconds, then fails with `Timeout` (`ReleaseSizingDeadline`).
    pub fn size_window(
        &self,
        window_id: u64,
        grid: Option<WindowGrid>,
        acquire: bool,
    ) -> Result<WindowGrid, TntmuxError> {
        let (columns, rows) = self
            .runtime
            .block_on(self.lease.size_window(
                tntmux_core::control::frame::WindowId(window_id),
                grid.map(|grid| (grid.columns, grid.rows)),
                acquire,
            ))?
            .map_err(map_error)?;
        Ok(WindowGrid { columns, rows })
    }
    /// Returns a complete snapshot of the session, with the sequence watermark it includes.
    ///
    /// The session actor serializes it with protocol events and waits for any reseed in
    /// progress. First, the core re-captures each pane the lease shows whose delta log outgrew
    /// both 64 KiB and the pane's own seed, so a replay covers about one capture's worth of
    /// output. The lease shows its window's panes, or every pane before it chooses a window. A
    /// lease that was skipping output continues its window first, with a fresh capture.
    pub fn snapshot(&self) -> Result<SessionSnapshot, TntmuxError> {
        let snapshot = self
            .runtime
            .block_on(self.lease.snapshot())?
            .map_err(map_error)?;
        Ok(snapshot.into())
    }

    /// Sets which window's pane output this lease receives, and returns a fresh snapshot.
    ///
    /// `Some` shows that window: the lease gets only its panes' output. `None` hides the lease,
    /// which then gets no pane output. Until the first call, a lease gets every window's output.
    /// The call doesn't detach the lease, change any window's size, or close its SSH connection.
    ///
    /// Before you resume input or rendering, install the returned snapshot in place of the
    /// content the lease kept, and apply only events after its watermark. Never replay hidden
    /// output. Fails with [`TntmuxError::WindowGone`] when the window doesn't exist, and with
    /// `Rejected` (`OutputSelectionChanged`) when a later call replaces this one first.
    pub fn set_output_window(&self, window: Option<u64>) -> Result<SessionSnapshot, TntmuxError> {
        let snapshot = self
            .runtime
            .block_on(
                self.lease
                    .set_output_window(window.map(tntmux_core::control::frame::WindowId)),
            )?
            .map_err(map_error)?;
        Ok(snapshot.into())
    }

    /// Sends `bytes` to pane `pane_id` as keys, byte for byte.
    ///
    /// With `enter_gap_millis`, a CR that follows printable text waits that long on the server
    /// first. Fails with `InvalidArgument` (`InputTooLarge`) for more than 1 MiB.
    #[uniffi::method(default(enter_gap_millis = 0))]
    pub fn send_bytes(
        &self,
        pane_id: u64,
        bytes: Vec<u8>,
        enter_gap_millis: u32,
    ) -> Result<(), TntmuxError> {
        validate_input_len(bytes.len())?;
        let enter_gap = Duration::from_millis(enter_gap_millis.into());
        self.runtime
            .block_on(self.lease.send_bytes(PaneId(pane_id), bytes, enter_gap))?
            .map_err(map_error)
    }

    /// Pastes `bytes` into pane `pane_id`, byte for byte, in chunks of 256 bytes, between
    /// bracketed-paste markers when `bracketed`. Fails with `InvalidArgument` (`InputTooLarge`)
    /// for more than 1 MiB.
    pub fn send_paste(
        &self,
        pane_id: u64,
        bytes: Vec<u8>,
        bracketed: bool,
    ) -> Result<(), TntmuxError> {
        validate_input_len(bytes.len())?;
        self.runtime
            .block_on(self.lease.send_paste(PaneId(pane_id), bytes, bracketed))?
            .map_err(map_error)
    }

    /// Turns on tmux's flow control for the session's control client. tmux then pauses a pane
    /// once the client falls `pause_after_secs` seconds behind its output, and listeners get a
    /// `PanePaused` structure event. Resume the pane with [`SessionHandle::continue_pane`].
    pub fn enable_flow_control(&self, pause_after_secs: u32) -> Result<(), TntmuxError> {
        self.runtime
            .block_on(self.lease.enable_flow_control(pause_after_secs))?
            .map_err(map_error)
    }

    /// Continues pane `pane_id` after flow control paused it. tmux discarded the pane's output
    /// meanwhile, so the core re-captures the pane, and the listeners that show it get
    /// [`EventListener::on_resync_required`].
    pub fn continue_pane(&self, pane_id: u64) -> Result<(), TntmuxError> {
        self.runtime
            .block_on(self.lease.continue_pane(PaneId(pane_id)))?
            .map_err(map_error)
    }

    /// Captures a fresh screen of a flow-control-paused pane without resuming live output, and
    /// returns the updated snapshot once the capture completes.
    pub fn refresh_paused_pane(&self, pane_id: u64) -> Result<SessionSnapshot, TntmuxError> {
        let snapshot = self
            .runtime
            .block_on(self.lease.refresh_paused_pane(PaneId(pane_id)))?
            .map_err(map_error)?;
        Ok(snapshot.into())
    }

    /// Cancels tmux's active modes on pane `pane_id` (`copy-mode -q`) and queries its updated
    /// program/mode state so listeners receive [`PaneMetadata::Command`] without waiting for the
    /// next subscription tick.
    pub fn exit_pane_mode(&self, pane_id: u64) -> Result<(), TntmuxError> {
        self.runtime
            .block_on(self.lease.exit_pane_mode(PaneId(pane_id)))?
            .map_err(map_error)
    }

    /// Pauses tmux's output of this lease's window while the app skips a flood ahead to fresh
    /// captures, unless another lease shows the window.
    ///
    /// The paused output doesn't cross SSH either. The lease's next snapshot or output-window
    /// change continues the window with a fresh capture. Unlike flow control's pause, it marks
    /// no pane as paused.
    pub fn skip_output(&self) -> Result<(), TntmuxError> {
        self.runtime
            .block_on(self.lease.skip_output())?
            .map_err(map_error)
    }

    /// Releases this lease, once; a second call does nothing, and dropping the handle does the
    /// same. It never blocks.
    ///
    /// The core releases the windows whose size this lease holds to tmux's own sizing, closes
    /// the listener after its queued events, and detaches the tmux client when this was the
    /// session's last lease.
    pub fn detach(&self) {
        self.lease.detach();
    }
}

pub(super) fn validate_input_len(len: usize) -> Result<(), TntmuxError> {
    if len > MAX_INPUT_BYTES {
        Err(TntmuxError::InvalidArgument {
            reason: InvalidArgumentReason::InputTooLarge,
            retry: RetryClass::Fatal,
        })
    } else {
        Ok(())
    }
}
