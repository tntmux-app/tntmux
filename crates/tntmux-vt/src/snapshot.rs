//! Immutable render snapshot types produced by [`crate::VtTerminal`] for GPU front ends.

use crate::links::{LinkSpan, PromptMark};
use crate::vterm_sys::VtCell;

/// DECSCUSR cursor shape.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Default)]
pub enum CursorShape {
    /// Solid or blinking cell block cursor.
    #[default]
    Block,
    /// Horizontal underline cursor.
    Underline,
    /// Vertical bar cursor at the cell's left edge.
    Bar,
}

impl CursorShape {
    pub(crate) fn from_vterm(raw: i32) -> Self {
        match raw {
            2 => Self::Underline,
            3 => Self::Bar,
            _ => Self::Block,
        }
    }
}

/// Cursor geometry and styling captured in a [`RenderSnapshot`].
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct CursorSnapshot {
    /// Zero-based screen row.
    pub row: u16,
    /// Zero-based screen column.
    pub col: u16,
    /// True when the cursor is visible (`DECTCEM`).
    pub visible: bool,
    /// True when DECSCUSR specifies a blinking cursor.
    pub blink: bool,
    /// DECSCUSR cursor shape.
    pub shape: CursorShape,
}

impl Default for CursorSnapshot {
    fn default() -> Self {
        Self {
            row: 0,
            col: 0,
            visible: true,
            blink: true,
            shape: CursorShape::Block,
        }
    }
}

/// Negotiated mouse tracking level reported by `libvterm`.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Default)]
pub enum MouseTrackingLevel {
    /// Mouse tracking is off.
    #[default]
    None,
    /// Report button press and release (`?1000`).
    Click,
    /// Report button events and button-down motion (`?1002`).
    Drag,
    /// Report all pointer motion (`?1003`).
    Move,
}

impl MouseTrackingLevel {
    pub(crate) fn from_vterm(raw: i32) -> Self {
        match raw {
            1 => Self::Click,
            2 => Self::Drag,
            3 => Self::Move,
            _ => Self::None,
        }
    }
}

/// One changed screen row packaged for GPU upload.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct SnapshotRow {
    /// Logical screen row index (`0..rows`).
    pub row: u16,
    /// GPU row-slot index assigned to this row (`row_slots[row]`).
    pub slot: u16,
    /// True when this row soft-wrapped onto the following row.
    pub soft_wrapped: bool,
    /// Packed cells for columns `0..cols`.
    pub cells: Vec<VtCell>,
}

/// Immutable snapshot of terminal state and changed rows for one frame.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct RenderSnapshot {
    /// Monotonically increasing revision incremented on every screen or property mutation.
    pub generation: u64,
    /// Screen height in cells.
    pub rows: u16,
    /// Screen width in cells.
    pub cols: u16,
    /// True when `dirty_rows` contains every screen row (initial render, resize, or reset).
    pub full_redraw: bool,
    /// GPU row-slot mapping for logical rows `0..rows`.
    pub row_slots: Vec<u16>,
    /// Rows whose cells changed since the previous snapshot.
    pub dirty_rows: Vec<SnapshotRow>,
    /// Current cursor position, visibility, and DECSCUSR style.
    pub cursor: CursorSnapshot,
    /// True when the alternate screen buffer is active.
    pub alt_screen: bool,
    /// True when screen-wide reverse video (`DECSCNM`) is active.
    pub reverse_video: bool,
    /// Negotiated mouse tracking level.
    pub mouse_tracking: MouseTrackingLevel,
    /// True when focus-in/focus-out reporting (`?1004`) is active.
    pub focus_reporting: bool,
    /// Current window title (`OSC 0` / `OSC 2`).
    pub title: String,
    /// Current icon name (`OSC 0` / `OSC 1`).
    pub icon_name: String,
    /// Number of lines currently stored in scrollback history.
    pub scrollback_len: u32,
    /// Monotonic count of terminal bells observed.
    pub bell_count: u64,
    /// Live-screen OSC 8 hyperlink spans.
    pub links: Vec<LinkSpan>,
    /// Live-screen OSC 133 prompt marks.
    pub prompt_marks: Vec<PromptMark>,
}
