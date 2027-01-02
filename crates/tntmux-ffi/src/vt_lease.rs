//! Per-lease `tntmux-vt` terminal consumer and snapshot FFI for desktop callers.
//!
//! Each desktop session lease runs its own background delivery task outside `tntmux-core`'s
//! session actors. Seed captures and live `EventReceiver` pane deltas stay inside Rust and feed
//! per-pane [`VtTerminal`] instances directly, so raw pane bytes never cross the FFI boundary.
//! Foreign callers receive coalesced dirty signals and pull compact packed-cell row snapshots on
//! demand.

use std::collections::{HashMap, HashSet, VecDeque};
use std::sync::{Arc, Mutex};

use tntmux_core::client::{
    Delivery, EventReceiver, SessionEvent as CoreSessionEvent,
    SessionSnapshot as CoreSessionSnapshot,
};
use tntmux_core::control::frame::PaneId;
use tntmux_core::control::model::{
    CursorStyle as CoreCursorStyle, MouseTracking as CoreMouseTracking,
};
use tntmux_core::transport::Host;
use tntmux_vt::vterm_sys::{MAX_COLS, MAX_ROWS, VtCell};
use tntmux_vt::{
    CursorShape, CursorSnapshot, LinkSpan, MouseTrackingLevel, PromptMark, PromptMarkKind,
    RenderSnapshot, SeedState, VtTerminal,
};

use crate::core::nonempty_owned;
use crate::errors::map_error;
use crate::events::shielded;
use crate::{
    CloseReason, CursorState, HostConfig, MouseMode, PaneCommand, PaneDivider, PaneMetadata,
    RetryClass, SessionHandle, SessionIdentity, StructureEvent, TntmuxCore, TntmuxError,
};

/// Fixed byte stride of one packed cell in [`VtSnapshotRow::cells_packed`] and
/// [`VtScrollbackRow::cells_packed`].
///
/// Little-endian layout (80 bytes, matching `MAX_CHARS_PER_CELL = 16`):
/// - `0..64`: sixteen `u32` UTF-32 codepoints (zero-terminated, supporting ZWJ emoji).
/// - `64..68`: `u32` foreground RGB (`0x00RRGGBB`).
/// - `68..72`: `u32` background RGB (`0x00RRGGBB`).
/// - `72..76`: `u32` cell attribute bitmask (`tntmux_vt::vterm_sys::FLAG_*`).
/// - `76`: `u8` display column width (`0` trailing half of wide glyph, `1` narrow, `2` wide).
/// - `77..80`: three zero padding bytes.
pub const VT_CELL_STRIDE: usize = tntmux_vt::vterm_sys::MAX_CHARS_PER_CELL * 4 + 16;

/// Returns [`VT_CELL_STRIDE`] across UniFFI so Swift never hardcodes the packed-cell byte stride.
#[uniffi::export]
pub fn vt_cell_stride() -> u32 {
    VT_CELL_STRIDE as u32
}

const MAX_BUFFERED_DELTAS: usize = 256;
const MAX_BUFFERED_BYTES: usize = 4 * 1024 * 1024;

/// Cursor shape reported by a pane's terminal snapshot.
#[derive(uniffi::Enum, Clone, Copy, Debug, PartialEq, Eq)]
pub enum VtCursorShape {
    /// Block cursor (DECSCUSR 1 or 2).
    Block,
    /// Underline cursor (DECSCUSR 3 or 4).
    Underline,
    /// Vertical bar cursor (DECSCUSR 5 or 6).
    Bar,
}

impl From<CursorShape> for VtCursorShape {
    fn from(value: CursorShape) -> Self {
        match value {
            CursorShape::Block => Self::Block,
            CursorShape::Underline => Self::Underline,
            CursorShape::Bar => Self::Bar,
        }
    }
}

/// Cursor position, visibility, and DECSCUSR style in a [`VtRenderSnapshot`].
#[derive(uniffi::Record, Clone, Copy, Debug, PartialEq, Eq)]
pub struct VtCursorSnapshot {
    /// Zero-based screen row.
    pub row: u16,
    /// Zero-based screen column.
    pub col: u16,
    /// Whether the cursor is visible (`DECTCEM`).
    pub visible: bool,
    /// Whether the cursor blinks.
    pub blink: bool,
    /// Cursor shape.
    pub shape: VtCursorShape,
}

impl From<CursorSnapshot> for VtCursorSnapshot {
    fn from(value: CursorSnapshot) -> Self {
        Self {
            row: value.row,
            col: value.col,
            visible: value.visible,
            blink: value.blink,
            shape: value.shape.into(),
        }
    }
}

/// Mouse reporting level negotiated by a pane's foreground program.
#[derive(uniffi::Enum, Clone, Copy, Debug, PartialEq, Eq)]
pub enum VtMouseTracking {
    /// No mouse reporting requested.
    None,
    /// Button press and release reporting (`?1000h`).
    Click,
    /// Button press, release, and drag motion (`?1002h`).
    Drag,
    /// All mouse events including pointer motion (`?1003h`).
    Move,
}

impl From<MouseTrackingLevel> for VtMouseTracking {
    fn from(value: MouseTrackingLevel) -> Self {
        match value {
            MouseTrackingLevel::None => Self::None,
            MouseTrackingLevel::Click => Self::Click,
            MouseTrackingLevel::Drag => Self::Drag,
            MouseTrackingLevel::Move => Self::Move,
        }
    }
}

/// One live-screen OSC 8 hyperlink span.
#[derive(uniffi::Record, Clone, Debug, PartialEq, Eq)]
pub struct VtLinkSpan {
    /// Zero-based screen row.
    pub row: u16,
    /// Inclusive starting column.
    pub start_col: u16,
    /// Exclusive ending column.
    pub end_col: u16,
    /// Optional OSC 8 `id=` grouping attribute.
    pub id: Option<String>,
    /// Target URI.
    pub uri: String,
}

impl From<LinkSpan> for VtLinkSpan {
    fn from(value: LinkSpan) -> Self {
        Self {
            row: value.row,
            start_col: value.start_col,
            end_col: value.end_col,
            id: value.id,
            uri: value.uri,
        }
    }
}

/// Semantic kind of an OSC 133 shell prompt mark.
#[derive(uniffi::Enum, Clone, Copy, Debug, PartialEq, Eq)]
pub enum VtPromptMarkKind {
    /// Prompt start (`OSC 133;A`).
    PromptStart,
    /// Command input start (`OSC 133;B`).
    CommandStart,
    /// Command execution start (`OSC 133;C`).
    CommandExecuted,
    /// Command finished (`OSC 133;D`).
    CommandFinished,
}

impl From<PromptMarkKind> for VtPromptMarkKind {
    fn from(value: PromptMarkKind) -> Self {
        match value {
            PromptMarkKind::PromptStart => Self::PromptStart,
            PromptMarkKind::CommandStart => Self::CommandStart,
            PromptMarkKind::CommandExecuted => Self::CommandExecuted,
            PromptMarkKind::CommandFinished => Self::CommandFinished,
        }
    }
}

/// One live-screen OSC 133 shell prompt mark.
#[derive(uniffi::Record, Clone, Copy, Debug, PartialEq, Eq)]
pub struct VtPromptMark {
    /// Zero-based screen row.
    pub row: u16,
    /// Zero-based column.
    pub col: u16,
    /// Semantic kind of this mark.
    pub kind: VtPromptMarkKind,
}

impl From<PromptMark> for VtPromptMark {
    fn from(value: PromptMark) -> Self {
        Self {
            row: value.row,
            col: value.col,
            kind: value.kind.into(),
        }
    }
}

/// One dirty live-screen row with packed fixed-stride cell bytes ([`VT_CELL_STRIDE`]).
#[derive(uniffi::Record, Clone, Debug, PartialEq, Eq)]
pub struct VtSnapshotRow {
    /// Zero-based screen row index.
    pub row: u16,
    /// GPU row-slot index corresponding to `row_slots[row]`.
    pub slot: u16,
    /// True when this row soft-wraps onto the next row.
    pub soft_wrapped: bool,
    /// Packed cell array of length `cols * VT_CELL_STRIDE`.
    pub cells_packed: Vec<u8>,
}

/// One scrollback history row with packed fixed-stride cell bytes ([`VT_CELL_STRIDE`]).
#[derive(uniffi::Record, Clone, Debug, PartialEq, Eq)]
pub struct VtScrollbackRow {
    /// True when this line soft-wraps onto the next line.
    pub soft_wrapped: bool,
    /// Packed cell array of length `cell_count * VT_CELL_STRIDE`.
    pub cells_packed: Vec<u8>,
}

/// Incremental damaged-row render snapshot pulled from one pane's Rust VT engine.
#[derive(uniffi::Record, Clone, Debug, PartialEq, Eq)]
pub struct VtRenderSnapshot {
    /// Monotonic mutation generation for this pane.
    pub generation: u64,
    /// Screen row count.
    pub rows: u16,
    /// Screen column count.
    pub cols: u16,
    /// True when the renderer must replace every row (initial frame, resize, or reset).
    pub full_redraw: bool,
    /// Current GPU row-slot permutation (`len == rows`).
    pub row_slots: Vec<u16>,
    /// Changed rows to upload into their respective GPU slots.
    pub dirty_rows: Vec<VtSnapshotRow>,
    /// Current cursor state.
    pub cursor: VtCursorSnapshot,
    /// True when the alternate screen buffer is active.
    pub alt_screen: bool,
    /// True when global reverse video (`DECSCNM`) is active.
    pub reverse_video: bool,
    /// Active mouse reporting level.
    pub mouse_tracking: VtMouseTracking,
    /// True when focus-in/out reporting (`?1004h`) is active.
    pub focus_reporting: bool,
    /// Terminal title from OSC 0 / OSC 2.
    pub title: String,
    /// Terminal icon name from OSC 0 / OSC 1.
    pub icon_name: String,
    /// Total bell count observed on this pane.
    pub bell_count: u64,
    /// Number of retained scrollback history lines.
    pub scrollback_len: u32,
    /// Active live-screen OSC 8 hyperlinks.
    pub links: Vec<VtLinkSpan>,
    /// Active live-screen OSC 133 prompt marks.
    pub prompt_marks: Vec<VtPromptMark>,
}

/// Lean pane layout metadata returned by desktop VT snapshots (with no raw terminal bytes).
#[derive(uniffi::Record, Clone, Debug)]
pub struct VtPaneLayout {
    /// The tmux pane id (`%<id>`).
    pub id: u64,
    /// Left column in the window.
    pub x: u16,
    /// Top row in the window.
    pub y: u16,
    /// Width in cells.
    pub width: u16,
    /// Height in cells.
    pub height: u16,
    /// True when tmux flow control paused this pane.
    pub paused: bool,
    /// True when the pane is visible in the window layout.
    pub visible: bool,
    /// Mouse mode at capture, once known.
    pub mouse_mode: Option<MouseMode>,
    /// Single-line shell title from tmux.
    pub title: String,
    /// Cursor state at capture, once known.
    pub cursor: Option<CursorState>,
    /// Foreground program and tmux mode, once reported.
    pub command: Option<PaneCommand>,
    /// Bracketed paste mode (`?2004h`) at capture on tmux 3.7+, else `None`.
    pub bracketed_paste: Option<bool>,
}

/// Lean window layout metadata returned by desktop VT snapshots.
#[derive(uniffi::Record, Clone, Debug)]
pub struct VtWindowLayout {
    /// The tmux window id (`@<id>`).
    pub id: u64,
    /// Lossy UTF-8 display name.
    pub name: String,
    /// True when this window is the session's active window.
    pub active: bool,
    /// Window width in cells; 0 until layout is known.
    pub width: u16,
    /// Window height in cells; 0 until layout is known.
    pub height: u16,
    /// Opaque layout token required for pane edits and divider moves.
    pub layout_token: String,
    /// Draggable dividers between panes.
    pub dividers: Vec<PaneDivider>,
    /// Pane geometries and metadata.
    pub panes: Vec<VtPaneLayout>,
}

/// Lean session layout returned by [`SessionHandle::vt_snapshot`],
/// [`SessionHandle::set_vt_output_window`], and [`SessionHandle::refresh_vt_paused_pane`].
#[derive(uniffi::Record, Clone, Debug)]
pub struct VtSessionLayout {
    /// Sequence watermark included in the seeded VT state.
    pub watermark: u64,
    /// The tmux session id (`$<id>`).
    pub session_id: u64,
    /// Lossy UTF-8 display name.
    pub session_name: String,
    /// Session generation identity, once known.
    pub identity: Option<SessionIdentity>,
    /// Windows in tmux index order.
    pub windows: Vec<VtWindowLayout>,
}

/// Receives coalesced VT dirty notifications, live OSC 52 clipboard writes, and session structure
/// events for a desktop lease opened with [`TntmuxCore::open_vt_session`].
///
/// Each method must return promptly and must never call back into the core.
#[uniffi::export(with_foreign)]
pub trait VtEventListener: Send + Sync {
    /// Reports that pane `pane_id` has new visual damage at `generation`.
    ///
    /// Coalesced per pane until [`SessionHandle::take_pane_snapshot`] reads that pane.
    fn on_pane_dirty(&self, pane_id: u64, generation: u64);
    /// Delivers a validated live OSC 52 clipboard write from `pane_id` (suppressed during seed
    /// replay and bounded to 256 Ki characters per ADR 0008).
    fn on_clipboard_write(&self, pane_id: u64, text: String);
    /// Reports a terminal bell (`BEL`) emitted by live output on `pane_id`.
    fn on_bell(&self, pane_id: u64);
    /// Delivers a change to the session's windows, panes, or flow control.
    fn on_structure(&self, sequence: u64, event: StructureEvent, previous_sequence: u64);
    /// Delivers a pane's updated title or foreground program.
    fn on_pane_metadata(&self, sequence: u64, metadata: PaneMetadata, previous_sequence: u64);
    /// Reports that this lease missed events up to `latest_sequence`; call
    /// [`SessionHandle::vt_snapshot`] off the callback thread to reseed.
    fn on_resync_required(&self, latest_sequence: u64);
    /// Reports that the lease closed.
    fn on_closed(&self, reason: CloseReason);
}

#[derive(Clone, Default)]
struct VtAppearance {
    default_colors: Option<(u32, u32)>,
    palette: Vec<u32>,
    bold_highbright: Option<bool>,
}

impl VtAppearance {
    fn apply(&self, term: &mut VtTerminal) {
        if let Some((fg, bg)) = self.default_colors {
            term.set_default_colors(fg, bg);
        }
        for (idx, &rgb) in self.palette.iter().take(16).enumerate() {
            term.set_palette_color(idx as u8, rgb);
        }
        if let Some(enabled) = self.bold_highbright {
            term.set_bold_highbright(enabled);
        }
    }
}

struct BufferedDelta {
    pane_id: u64,
    sequence: u64,
    bytes: Vec<u8>,
}

#[derive(Default)]
struct VtLeaseState {
    installed_watermark: Option<u64>,
    pending_snapshots: usize,
    resync_min_watermark: Option<u64>,
    buffered: VecDeque<BufferedDelta>,
    buffered_bytes: usize,
    buffer_overflowed: bool,
    panes: HashMap<u64, VtTerminal>,
    dirty_notified: HashSet<u64>,
    appearance: VtAppearance,
}

impl VtLeaseState {
    fn flush_buffered_replay(&mut self) {
        if self.pending_snapshots > 0 || self.resync_min_watermark.is_some() {
            return;
        }
        let Some(watermark) = self.installed_watermark else {
            return;
        };
        self.buffered_bytes = 0;
        let pending = std::mem::take(&mut self.buffered);
        for delta in pending {
            if delta.sequence > watermark
                && let Some(term) = self.panes.get_mut(&delta.pane_id)
            {
                // Replay buffered post-watermark bytes safely with OSC 52 suppression.
                term.write_replay(&delta.bytes);
            }
        }
        self.dirty_notified.clear();
    }
}

/// Per-lease VT state shared between one desktop [`SessionHandle`] and its delivery task.
#[derive(Default)]
pub(super) struct VtLeaseStore {
    state: Mutex<VtLeaseState>,
}

/// RAII guard keeping live deltas buffered while a snapshot RPC is in flight so concurrent
/// `EventReceiver` deliveries cannot be overwritten by an older snapshot reply.
pub(super) struct SnapshotPendingGuard {
    store: Arc<VtLeaseStore>,
    active: bool,
}

impl SnapshotPendingGuard {
    pub(super) fn complete(
        mut self,
        snapshot: CoreSessionSnapshot,
        seed_window: Option<Option<u64>>,
    ) -> VtSessionLayout {
        self.active = false;
        self.store
            .install_snapshot_inner(snapshot, seed_window, true)
    }
}

impl Drop for SnapshotPendingGuard {
    fn drop(&mut self) {
        if !self.active {
            return;
        }
        if let Ok(mut state) = self.store.state.lock() {
            state.pending_snapshots = state.pending_snapshots.saturating_sub(1);
            state.flush_buffered_replay();
        }
    }
}

pub(super) struct DeltaDispatchEffects {
    pub(super) dirty_generation: Option<u64>,
    pub(super) bell_rang: bool,
    pub(super) clipboard_writes: Vec<String>,
    pub(super) overflow_resync: Option<u64>,
}

impl VtLeaseStore {
    pub(super) fn new() -> Arc<Self> {
        Arc::new(Self::default())
    }

    pub(super) fn begin_snapshot(self: &Arc<Self>) -> SnapshotPendingGuard {
        if let Ok(mut state) = self.state.lock() {
            state.pending_snapshots += 1;
            // Reset overflow state at RPC start so post-snapshot deltas (> snapshot.watermark)
            // buffer cleanly rather than advancing resync_min_watermark past the recovery snapshot.
            if state.buffer_overflowed {
                state.buffer_overflowed = false;
                state.buffered.clear();
                state.buffered_bytes = 0;
            }
        }
        SnapshotPendingGuard {
            store: Arc::clone(self),
            active: true,
        }
    }

    pub(super) fn apply_live_delta(
        &self,
        pane_id: u64,
        sequence: u64,
        bytes: &[u8],
    ) -> DeltaDispatchEffects {
        let mut effects = DeltaDispatchEffects {
            dirty_generation: None,
            bell_rang: false,
            clipboard_writes: Vec::new(),
            overflow_resync: None,
        };
        let Ok(mut state) = self.state.lock() else {
            return effects;
        };
        let must_buffer = state.installed_watermark.is_none()
            || state.pending_snapshots > 0
            || state.resync_min_watermark.is_some();
        if must_buffer {
            if state.buffer_overflowed {
                state.resync_min_watermark = Some(
                    state
                        .resync_min_watermark
                        .map_or(sequence, |prev| prev.max(sequence)),
                );
                return effects;
            }
            if state.buffered.len() >= MAX_BUFFERED_DELTAS
                || state.buffered_bytes.saturating_add(bytes.len()) > MAX_BUFFERED_BYTES
            {
                state.buffered.clear();
                state.buffered_bytes = 0;
                state.buffer_overflowed = true;
                state.resync_min_watermark = Some(
                    state
                        .resync_min_watermark
                        .map_or(sequence, |prev| prev.max(sequence)),
                );
                effects.overflow_resync = Some(sequence);
                return effects;
            }
            state.buffered_bytes += bytes.len();
            state.buffered.push_back(BufferedDelta {
                pane_id,
                sequence,
                bytes: bytes.to_vec(),
            });
            return effects;
        }
        let watermark = state
            .installed_watermark
            .expect("checked installed_watermark");
        if sequence <= watermark {
            return effects;
        }
        let Some(term) = state.panes.get_mut(&pane_id) else {
            return effects;
        };
        let outcome = term.write(bytes);
        effects.bell_rang = outcome.bell_rang;
        effects.clipboard_writes = outcome.clipboard_writes;
        if outcome.dirty && state.dirty_notified.insert(pane_id) {
            effects.dirty_generation = Some(outcome.generation);
        }
        effects
    }

    pub(super) fn on_resync(&self, latest_sequence: u64) {
        if let Ok(mut state) = self.state.lock() {
            state.buffered.clear();
            state.buffered_bytes = 0;
            state.buffer_overflowed = false;
            state.resync_min_watermark = Some(
                state
                    .resync_min_watermark
                    .map_or(latest_sequence, |prev| prev.max(latest_sequence)),
            );
        }
    }

    pub(super) fn on_closed(&self) {
        if let Ok(mut state) = self.state.lock() {
            state.buffered.clear();
            state.buffered_bytes = 0;
            state.buffer_overflowed = false;
            state.resync_min_watermark = None;
            state.panes.clear();
            state.dirty_notified.clear();
        }
    }

    #[cfg(test)]
    pub(super) fn install_snapshot(&self, snapshot: CoreSessionSnapshot) -> VtSessionLayout {
        self.install_snapshot_inner(snapshot, None, false)
    }

    fn install_snapshot_inner(
        &self,
        snapshot: CoreSessionSnapshot,
        seed_window: Option<Option<u64>>,
        from_pending_guard: bool,
    ) -> VtSessionLayout {
        let layout = snapshot_to_layout(&snapshot);
        let Ok(mut state) = self.state.lock() else {
            return layout;
        };
        if from_pending_guard {
            state.pending_snapshots = state.pending_snapshots.saturating_sub(1);
        }

        let meets_resync = state
            .resync_min_watermark
            .is_none_or(|min| snapshot.watermark >= min);
        let newer = state
            .installed_watermark
            .is_none_or(|prev| snapshot.watermark >= prev);

        if meets_resync && newer {
            // Hiding the lease (`Some(None)`) skips reseeding hidden panes (ADR 0007).
            if seed_window == Some(None) {
                state.installed_watermark = Some(snapshot.watermark);
                state.resync_min_watermark = None;
                state.buffer_overflowed = false;
                if state.pending_snapshots == 0 {
                    state.buffered.clear();
                    state.buffered_bytes = 0;
                }
                state.dirty_notified.clear();
                return layout;
            }

            let target_window = seed_window.flatten();
            let mut active_panes = HashSet::new();
            for window in &snapshot.windows {
                if target_window.is_some_and(|want| want != window.id.0) {
                    continue;
                }
                for pane in &window.panes {
                    let pane_id = pane.id.0;
                    active_panes.insert(pane_id);
                    let rows = pane.height.clamp(1, MAX_ROWS);
                    let cols = pane.width.clamp(1, MAX_COLS);
                    let recreate = state
                        .panes
                        .get(&pane_id)
                        .is_none_or(|existing| existing.size() != (rows, cols));
                    if recreate && let Some(mut fresh) = VtTerminal::new(rows, cols) {
                        state.appearance.apply(&mut fresh);
                        state.panes.insert(pane_id, fresh);
                    }
                    if let Some(term) = state.panes.get_mut(&pane_id) {
                        let (
                            cursor_row,
                            cursor_col,
                            cursor_visible,
                            app_cursor,
                            app_keypad,
                            shape,
                            blink,
                        ) = match &pane.cursor {
                            Some(c) => {
                                let (shape, blink) = map_core_cursor_style(c.style);
                                (
                                    c.y,
                                    c.x,
                                    c.visible,
                                    c.application_cursor,
                                    c.application_keypad,
                                    shape,
                                    blink,
                                )
                            }
                            None => (0, 0, true, false, false, CursorShape::Block, true),
                        };
                        let seed = SeedState {
                            rows: &pane.seed_rows,
                            cursor_row,
                            cursor_col,
                            cursor_visible,
                            cursor_shape: shape,
                            cursor_blink: blink,
                            application_cursor: app_cursor,
                            application_keypad: app_keypad,
                        };
                        term.seed(&seed);
                        if pane.bracketed_paste == Some(true) {
                            term.write_replay(b"\x1b[?2004h");
                        }
                        if let Some(mouse) = &pane.mouse_mode {
                            replay_initial_mouse_mode(term, mouse);
                        }
                        if !pane.deltas.is_empty() {
                            // ADR 0008: suppress both complete and cut OSC 52 sequences during
                            // snapshot delta replay, and avoid counting replayed bells.
                            term.write_replay(&pane.deltas);
                        }
                    }
                }
            }

            state
                .panes
                .retain(|pane_id, _| active_panes.contains(pane_id));
            state.installed_watermark = Some(snapshot.watermark);
            state.resync_min_watermark = None;
            state.buffer_overflowed = false;
            state.flush_buffered_replay();
        } else {
            state.flush_buffered_replay();
        }

        layout
    }

    pub(super) fn take_pane_snapshot(
        &self,
        pane_id: u64,
        force_full: bool,
    ) -> Option<VtRenderSnapshot> {
        let mut state = self.state.lock().ok()?;
        state.dirty_notified.remove(&pane_id);
        let snap = state.panes.get_mut(&pane_id)?.take_snapshot(force_full);
        Some(convert_render_snapshot(snap))
    }

    pub(super) fn scrollback_slice(
        &self,
        pane_id: u64,
        from_bottom: u32,
        count: u32,
    ) -> Vec<VtScrollbackRow> {
        let Ok(state) = self.state.lock() else {
            return Vec::new();
        };
        let Some(term) = state.panes.get(&pane_id) else {
            return Vec::new();
        };
        term.scrollback_slice(from_bottom as usize, count as usize)
            .into_iter()
            .map(|line| VtScrollbackRow {
                soft_wrapped: line.soft_wrapped,
                cells_packed: pack_cells(&line.cells),
            })
            .collect()
    }

    pub(super) fn extract_text(
        &self,
        pane_id: u64,
        start_line: u32,
        start_col: u16,
        end_line: u32,
        end_col: u16,
    ) -> String {
        let Ok(state) = self.state.lock() else {
            return String::new();
        };
        let Some(term) = state.panes.get(&pane_id) else {
            return String::new();
        };
        term.extract_text(
            start_line as usize,
            usize::from(start_col),
            end_line as usize,
            usize::from(end_col),
        )
    }

    pub(super) fn visible_lines(&self, pane_id: u64) -> Vec<String> {
        let Ok(state) = self.state.lock() else {
            return Vec::new();
        };
        let Some(term) = state.panes.get(&pane_id) else {
            return Vec::new();
        };
        term.visible_lines_text()
    }

    pub(super) fn encode_key(&self, pane_id: u64, key: u32, modifiers: u32) -> Vec<u8> {
        let Ok(mut state) = self.state.lock() else {
            return Vec::new();
        };
        let Some(term) = state.panes.get_mut(&pane_id) else {
            return Vec::new();
        };
        term.encode_key(key as i32, modifiers as i32)
    }

    pub(super) fn encode_unichar(&self, pane_id: u64, codepoint: u32, modifiers: u32) -> Vec<u8> {
        let Some(ch) = char::from_u32(codepoint) else {
            return Vec::new();
        };
        let Ok(mut state) = self.state.lock() else {
            return Vec::new();
        };
        let Some(term) = state.panes.get_mut(&pane_id) else {
            return Vec::new();
        };
        term.encode_unichar(ch, modifiers as i32)
    }

    pub(super) fn paste_boundary(&self, pane_id: u64, is_start: bool) -> Vec<u8> {
        let Ok(mut state) = self.state.lock() else {
            return Vec::new();
        };
        let Some(term) = state.panes.get_mut(&pane_id) else {
            return Vec::new();
        };
        term.paste_boundary(is_start)
    }

    pub(super) fn set_appearance(
        &self,
        fg_rgb: u32,
        bg_rgb: u32,
        palette: Vec<u32>,
        bold_highbright: bool,
    ) {
        let Ok(mut state) = self.state.lock() else {
            return;
        };
        state.appearance = VtAppearance {
            default_colors: Some((fg_rgb, bg_rgb)),
            palette,
            bold_highbright: Some(bold_highbright),
        };
        let appearance = state.appearance.clone();
        for term in state.panes.values_mut() {
            appearance.apply(term);
        }
        state.dirty_notified.clear();
    }
}

pub(super) async fn dispatch_vt_events(
    mut receiver: EventReceiver,
    store: Arc<VtLeaseStore>,
    listener: Arc<dyn VtEventListener>,
) {
    loop {
        match receiver.recv().await {
            Delivery::Event(event, previous) => match &event.event {
                CoreSessionEvent::PaneDelta { pane, bytes } => {
                    let effects = store.apply_live_delta(pane.0, event.sequence, bytes);
                    if let Some(seq) = effects.overflow_resync {
                        shielded("on_resync_required", || listener.on_resync_required(seq));
                    }
                    for text in effects.clipboard_writes {
                        shielded("on_clipboard_write", || {
                            listener.on_clipboard_write(pane.0, text)
                        });
                    }
                    if effects.bell_rang {
                        shielded("on_bell", || listener.on_bell(pane.0));
                    }
                    if let Some(generation) = effects.dirty_generation {
                        shielded("on_pane_dirty", || {
                            listener.on_pane_dirty(pane.0, generation)
                        });
                    }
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
                store.on_resync(latest_sequence);
                shielded("on_resync_required", || {
                    listener.on_resync_required(latest_sequence)
                });
            }
            Delivery::Closed(reason) => {
                store.on_closed();
                shielded("on_closed", || listener.on_closed(reason.into()));
                break;
            }
        }
    }
}

/// Encodes a slice of [`VtCell`] values into fixed-stride little-endian bytes ([`VT_CELL_STRIDE`]).
pub(super) fn pack_cells(cells: &[VtCell]) -> Vec<u8> {
    let mut out = Vec::with_capacity(cells.len() * VT_CELL_STRIDE);
    for cell in cells {
        for &cp in &cell.chars {
            out.extend_from_slice(&cp.to_le_bytes());
        }
        out.extend_from_slice(&cell.fg_rgb.to_le_bytes());
        out.extend_from_slice(&cell.bg_rgb.to_le_bytes());
        out.extend_from_slice(&cell.flags.to_le_bytes());
        out.push(cell.width);
        out.extend_from_slice(&[0u8; 3]);
    }
    out
}

fn convert_render_snapshot(snap: RenderSnapshot) -> VtRenderSnapshot {
    VtRenderSnapshot {
        generation: snap.generation,
        rows: snap.rows,
        cols: snap.cols,
        full_redraw: snap.full_redraw,
        row_slots: snap.row_slots,
        dirty_rows: snap
            .dirty_rows
            .into_iter()
            .map(|row| VtSnapshotRow {
                row: row.row,
                slot: row.slot,
                soft_wrapped: row.soft_wrapped,
                cells_packed: pack_cells(&row.cells),
            })
            .collect(),
        cursor: snap.cursor.into(),
        alt_screen: snap.alt_screen,
        reverse_video: snap.reverse_video,
        mouse_tracking: snap.mouse_tracking.into(),
        focus_reporting: snap.focus_reporting,
        title: snap.title,
        icon_name: snap.icon_name,
        bell_count: snap.bell_count,
        scrollback_len: snap.scrollback_len,
        links: snap.links.into_iter().map(Into::into).collect(),
        prompt_marks: snap.prompt_marks.into_iter().map(Into::into).collect(),
    }
}

pub(super) fn map_core_cursor_style(style: Option<CoreCursorStyle>) -> (CursorShape, bool) {
    match style {
        None | Some(CoreCursorStyle::BlinkingBlock) => (CursorShape::Block, true),
        Some(CoreCursorStyle::SteadyBlock) => (CursorShape::Block, false),
        Some(CoreCursorStyle::BlinkingUnderline) => (CursorShape::Underline, true),
        Some(CoreCursorStyle::SteadyUnderline) => (CursorShape::Underline, false),
        Some(CoreCursorStyle::BlinkingBar) => (CursorShape::Bar, true),
        Some(CoreCursorStyle::SteadyBar) => (CursorShape::Bar, false),
    }
}

pub(super) fn replay_initial_mouse_mode(
    term: &mut VtTerminal,
    mouse: &tntmux_core::control::model::MouseMode,
) {
    match mouse.tracking {
        CoreMouseTracking::Off => {}
        CoreMouseTracking::Press => term.write_replay(b"\x1b[?1000h"),
        CoreMouseTracking::Drag => term.write_replay(b"\x1b[?1002h"),
        CoreMouseTracking::Motion => term.write_replay(b"\x1b[?1003h"),
    }
    if mouse.sgr {
        term.write_replay(b"\x1b[?1006h");
    }
}

fn snapshot_to_layout(snapshot: &CoreSessionSnapshot) -> VtSessionLayout {
    VtSessionLayout {
        watermark: snapshot.watermark,
        session_id: snapshot.session_id.0,
        session_name: String::from_utf8_lossy(&snapshot.session_name).into_owned(),
        identity: snapshot.identity.map(Into::into),
        windows: snapshot
            .windows
            .iter()
            .map(|window| VtWindowLayout {
                id: window.id.0,
                name: String::from_utf8_lossy(&window.name).into_owned(),
                active: window.active,
                width: window.width,
                height: window.height,
                layout_token: window.layout_token.clone(),
                dividers: window
                    .dividers
                    .iter()
                    .map(|d| PaneDivider {
                        id: d.id,
                        vertical: d.vertical,
                        x: d.x,
                        y: d.y,
                        length: d.length,
                        available: d.target.is_some(),
                    })
                    .collect(),
                panes: window
                    .panes
                    .iter()
                    .map(|pane| VtPaneLayout {
                        id: pane.id.0,
                        x: pane.x,
                        y: pane.y,
                        width: pane.width,
                        height: pane.height,
                        paused: pane.paused,
                        visible: pane.visible,
                        mouse_mode: pane.mouse_mode.map(Into::into),
                        title: String::from_utf8_lossy(&pane.title).into_owned(),
                        cursor: pane.cursor.map(Into::into),
                        command: pane.command.clone().map(Into::into),
                        bracketed_paste: pane.bracketed_paste,
                    })
                    .collect(),
            })
            .collect(),
    }
}

#[uniffi::export]
impl TntmuxCore {
    /// Opens a desktop session lease whose pane bytes are consumed inside Rust by `tntmux-vt`.
    ///
    /// Call [`SessionHandle::vt_snapshot`] or [`SessionHandle::set_vt_output_window`] after
    /// opening to seed the per-lease VT engines, then pull damaged-row snapshots via
    /// [`SessionHandle::take_pane_snapshot`] whenever `listener` signals `on_pane_dirty`.
    pub fn open_vt_session(
        &self,
        host: HostConfig,
        session: String,
        socket_name: String,
        expected: Option<SessionIdentity>,
        listener: Arc<dyn VtEventListener>,
    ) -> Result<Arc<SessionHandle>, TntmuxError> {
        let (lease, receiver) = self
            .runtime
            .block_on(self.client.open_session(
                Host::from(&host),
                &session,
                nonempty_owned(socket_name),
                expected.map(Into::into),
            ))?
            .map_err(map_error)?;
        let store = VtLeaseStore::new();
        let dispatcher =
            self.runtime
                .spawn(dispatch_vt_events(receiver, Arc::clone(&store), listener))?;
        let mut dispatchers = self.dispatchers.lock().map_err(|_| TntmuxError::Internal {
            retry: RetryClass::Transient,
        })?;
        dispatchers.retain(|task| !task.is_finished());
        dispatchers.push(dispatcher);
        Ok(Arc::new(SessionHandle {
            runtime: Arc::clone(&self.runtime),
            lease: Arc::new(lease),
            vt: Some(store),
        }))
    }
}

#[uniffi::export]
impl SessionHandle {
    /// Takes a session snapshot, seeds every pane's Rust VT engine inside `tntmux-ffi`, replays
    /// post-watermark buffered deltas, and returns the lean layout without raw terminal bytes.
    pub fn vt_snapshot(&self) -> Result<VtSessionLayout, TntmuxError> {
        let guard = self.vt.as_ref().map(VtLeaseStore::begin_snapshot);
        let snapshot = self
            .runtime
            .block_on(self.lease.snapshot())?
            .map_err(map_error)?;
        Ok(match guard {
            Some(g) => g.complete(snapshot, None),
            None => snapshot_to_layout(&snapshot),
        })
    }

    /// Selects which window's pane output this lease receives, seeds that window's Rust VT engines
    /// from the resulting snapshot, and returns the lean layout without raw terminal bytes.
    pub fn set_vt_output_window(
        &self,
        window: Option<u64>,
    ) -> Result<VtSessionLayout, TntmuxError> {
        let guard = self.vt.as_ref().map(VtLeaseStore::begin_snapshot);
        let snapshot = self
            .runtime
            .block_on(
                self.lease
                    .set_output_window(window.map(tntmux_core::control::frame::WindowId)),
            )?
            .map_err(map_error)?;
        Ok(match guard {
            Some(g) => g.complete(snapshot, Some(window)),
            None => snapshot_to_layout(&snapshot),
        })
    }

    /// Refreshes a flow-control-paused pane's capture without resuming live output, updates the
    /// Rust VT engine, and returns the lean layout.
    pub fn refresh_vt_paused_pane(&self, pane_id: u64) -> Result<VtSessionLayout, TntmuxError> {
        let guard = self.vt.as_ref().map(VtLeaseStore::begin_snapshot);
        let snapshot = self
            .runtime
            .block_on(self.lease.refresh_paused_pane(PaneId(pane_id)))?
            .map_err(map_error)?;
        Ok(match guard {
            Some(g) => g.complete(snapshot, None),
            None => snapshot_to_layout(&snapshot),
        })
    }

    /// Pulls an incremental (or full when `force_full` is `true`) damaged-row render snapshot for
    /// `pane_id` and re-arms coalesced dirty notifications for that pane.
    pub fn take_pane_snapshot(&self, pane_id: u64, force_full: bool) -> Option<VtRenderSnapshot> {
        self.vt
            .as_ref()
            .and_then(|store| store.take_pane_snapshot(pane_id, force_full))
    }

    /// Reads up to `count` scrollback lines for `pane_id`, starting `from_bottom` lines above the
    /// bottom of history, in top-to-bottom order.
    pub fn pane_scrollback_slice(
        &self,
        pane_id: u64,
        from_bottom: u32,
        count: u32,
    ) -> Vec<VtScrollbackRow> {
        self.vt
            .as_ref()
            .map(|store| store.scrollback_slice(pane_id, from_bottom, count))
            .unwrap_or_default()
    }

    /// Extracts selected plain text from `pane_id` across scrollback and visible rows using
    /// zero-based combined line indices (`0..scrollback_len + rows`).
    pub fn pane_extract_text(
        &self,
        pane_id: u64,
        start_line: u32,
        start_col: u16,
        end_line: u32,
        end_col: u16,
    ) -> String {
        self.vt
            .as_ref()
            .map(|store| store.extract_text(pane_id, start_line, start_col, end_line, end_col))
            .unwrap_or_default()
    }

    /// Returns the visible screen rows of `pane_id` as plain text (used on demand for VoiceOver).
    pub fn pane_visible_lines(&self, pane_id: u64) -> Vec<String> {
        self.vt
            .as_ref()
            .map(|store| store.visible_lines(pane_id))
            .unwrap_or_default()
    }

    /// Encodes a `VTermKey` and modifier mask using `pane_id`'s live terminal modes (`DECCKM`,
    /// `DECKPAM`, and so on).
    pub fn pane_encode_key(&self, pane_id: u64, key: u32, modifiers: u32) -> Vec<u8> {
        self.vt
            .as_ref()
            .map(|store| store.encode_key(pane_id, key, modifiers))
            .unwrap_or_default()
    }

    /// Encodes a Unicode scalar value and modifier mask using `pane_id`'s live terminal modes.
    pub fn pane_encode_unichar(&self, pane_id: u64, codepoint: u32, modifiers: u32) -> Vec<u8> {
        self.vt
            .as_ref()
            .map(|store| store.encode_unichar(pane_id, codepoint, modifiers))
            .unwrap_or_default()
    }

    /// Returns the bracketed-paste start or end escape sequence when `pane_id` has DEC mode 2004
    /// enabled, or empty bytes otherwise.
    pub fn pane_paste_boundary(&self, pane_id: u64, is_start: bool) -> Vec<u8> {
        self.vt
            .as_ref()
            .map(|store| store.paste_boundary(pane_id, is_start))
            .unwrap_or_default()
    }

    /// Configures default terminal foreground/background colors, up to 16 ANSI palette colors, and
    /// bold-as-bright behavior across all panes on this lease.
    pub fn set_vt_appearance(
        &self,
        fg_rgb: u32,
        bg_rgb: u32,
        palette: Vec<u32>,
        bold_highbright: bool,
    ) {
        if let Some(store) = &self.vt {
            store.set_appearance(fg_rgb, bg_rgb, palette, bold_highbright);
        }
    }
}
