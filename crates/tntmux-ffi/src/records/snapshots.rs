use tntmux_core::client::SessionSnapshot as CoreSessionSnapshot;
use tntmux_core::control::model::{
    PaneCommand as CorePaneCommand, PaneMetadata as CorePaneMetadata,
};

use crate::SessionIdentity;
#[cfg(doc)]
use crate::{EventListener, SessionHandle};

/// The mouse modes that a pane's program set, as of the capture, rather than tmux's `mouse`
/// option.
#[derive(uniffi::Record, Clone, Debug)]
pub struct MouseMode {
    /// The mouse events that the program asked to receive.
    pub tracking: MouseTracking,
    /// Whether the program asked for SGR-encoded reports.
    pub sgr: bool,
    /// Whether the program asked for UTF-8-encoded reports.
    pub utf8: bool,
}

/// Which mouse events a pane's program asked to receive.
#[derive(uniffi::Enum, Clone, Debug)]
pub enum MouseTracking {
    /// No mouse events.
    Off,
    /// Button presses and releases.
    Press,
    /// Presses, releases, and motion while a button is held.
    Drag,
    /// All mouse events, motion included.
    Motion,
}

impl From<tntmux_core::control::model::MouseMode> for MouseMode {
    fn from(value: tntmux_core::control::model::MouseMode) -> Self {
        use tntmux_core::control::model::MouseTracking as Core;
        Self {
            tracking: match value.tracking {
                Core::Off => MouseTracking::Off,
                Core::Press => MouseTracking::Press,
                Core::Drag => MouseTracking::Drag,
                Core::Motion => MouseTracking::Motion,
            },
            sgr: value.sgr,
            utf8: value.utf8,
        }
    }
}

/// DECSCUSR cursor style at the capture boundary, when set by the pane's program (tmux 3.6+).
#[derive(uniffi::Enum, Clone, Copy, Debug, PartialEq, Eq)]
pub enum CursorStyle {
    /// DECSCUSR 1: blinking block.
    BlinkingBlock,
    /// DECSCUSR 2: steady block.
    SteadyBlock,
    /// DECSCUSR 3: blinking underline.
    BlinkingUnderline,
    /// DECSCUSR 4: steady underline.
    SteadyUnderline,
    /// DECSCUSR 5: blinking bar.
    BlinkingBar,
    /// DECSCUSR 6: steady bar.
    SteadyBar,
}

impl From<tntmux_core::control::model::CursorStyle> for CursorStyle {
    fn from(value: tntmux_core::control::model::CursorStyle) -> Self {
        use tntmux_core::control::model::CursorStyle as Core;
        match value {
            Core::BlinkingBlock => Self::BlinkingBlock,
            Core::SteadyBlock => Self::SteadyBlock,
            Core::BlinkingUnderline => Self::BlinkingUnderline,
            Core::SteadyUnderline => Self::SteadyUnderline,
            Core::BlinkingBar => Self::BlinkingBar,
            Core::SteadyBar => Self::SteadyBar,
        }
    }
}

/// Cursor and keypad state at the capture boundary. A capture carries none of it, so replay it
/// after the seed rows and before the deltas.
#[derive(uniffi::Record, Clone, Debug, PartialEq, Eq)]
pub struct CursorState {
    /// The cursor's column, from 0.
    pub x: u16,
    /// The cursor's row, from 0.
    pub y: u16,
    /// Whether the cursor shows (DECTCEM).
    pub visible: bool,
    /// Whether the cursor keys are in application cursor mode (DECCKM).
    pub application_cursor: bool,
    /// Whether the keypad is in DECKPAM mode rather than numeric mode (DECKPNM).
    pub application_keypad: bool,
    /// The cursor's DECSCUSR style when set by the program (tmux 3.6+), else `None`.
    #[uniffi(default = None)]
    pub style: Option<CursorStyle>,
}

impl From<tntmux_core::control::model::CursorState> for CursorState {
    fn from(value: tntmux_core::control::model::CursorState) -> Self {
        Self {
            x: value.x,
            y: value.y,
            visible: value.visible,
            application_cursor: value.application_cursor,
            application_keypad: value.application_keypad,
            style: value.style.map(Into::into),
        }
    }
}

/// One pane in a [`SessionSnapshot`]: its geometry, content, and modes.
#[derive(uniffi::Record, Clone, Debug)]
pub struct PaneSnapshot {
    /// The tmux pane id: the number in `%<id>`.
    pub id: u64,
    /// The pane's left column in its window.
    pub x: u16,
    /// The pane's top row in its window.
    pub y: u16,
    /// The pane's width in cells.
    pub width: u16,
    /// The pane's height in cells.
    pub height: u16,
    /// Whether tmux's flow control has paused the pane's output.
    pub paused: bool,
    /// The captured rows that the pane's content starts from, verbatim from tmux.
    pub seed_rows: Vec<Vec<u8>>,
    /// The pane's output since the capture, which continues from the capture's cursor.
    pub deltas: Vec<u8>,
    /// Whether the pane is in its window's visible layout: false while another pane is zoomed.
    #[uniffi(default = true)]
    pub visible: bool,
    /// The program's mouse modes at the capture, once known.
    #[uniffi(default = None)]
    pub mouse_mode: Option<MouseMode>,
    /// Single-line shell title from tmux; empty when no title is available.
    #[uniffi(default = "")]
    pub title: String,
    /// The cursor and keypad state at the capture, once known.
    #[uniffi(default = None)]
    pub cursor: Option<CursorState>,
    /// The foreground program and tmux mode, once reported.
    #[uniffi(default = None)]
    pub command: Option<PaneCommand>,
    /// DEC mode 2004 (`#{bracket_paste_flag}`) at the capture boundary on tmux 3.7+, else `None`.
    #[uniffi(default = None)]
    pub bracketed_paste: Option<bool>,
}

/// A pane's foreground program and whether tmux has put the pane in a mode.
#[derive(uniffi::Record, Clone, Debug, PartialEq, Eq)]
pub struct PaneCommand {
    /// The program's command name, or empty when there's none or it fails validation.
    pub command: String,
    /// Whether the pane is in one of tmux's modes, such as copy mode.
    pub in_mode: bool,
    /// tmux's active mode name (such as `copy-mode` or `view-mode`) while `in_mode` is true, when
    /// reported and valid.
    #[uniffi(default = None)]
    pub mode: Option<String>,
}

impl From<CorePaneCommand> for PaneCommand {
    fn from(value: CorePaneCommand) -> Self {
        Self {
            command: value.command,
            in_mode: value.in_mode,
            mode: value.mode,
        }
    }
}

/// A pane's title or program, as [`EventListener::on_pane_metadata`] reports it.
#[derive(uniffi::Enum, Clone, Debug, PartialEq, Eq)]
pub enum PaneMetadata {
    /// tmux reported the pane's shell title, as lossy UTF-8.
    Title {
        /// The tmux pane id.
        pane_id: u64,
        /// The shell title, as lossy UTF-8.
        title: String,
    },
    /// tmux reported the pane's program and mode.
    Command {
        /// The tmux pane id.
        pane_id: u64,
        /// The foreground program and tmux mode.
        command: PaneCommand,
    },
}

impl From<CorePaneMetadata> for PaneMetadata {
    fn from(value: CorePaneMetadata) -> Self {
        match value {
            CorePaneMetadata::Title { pane, title } => Self::Title {
                pane_id: pane.0,
                title: String::from_utf8_lossy(&title).into_owned(),
            },
            CorePaneMetadata::Command { pane, command } => Self::Command {
                pane_id: pane.0,
                command: command.into(),
            },
        }
    }
}

/// One window in a [`SessionSnapshot`].
#[derive(uniffi::Record, Clone, Debug)]
pub struct WindowSnapshot {
    /// The tmux window id: the number in `@<id>`.
    pub id: u64,
    /// Lossy UTF-8 display name.
    pub name: String,
    /// Whether it's the session's current window.
    pub active: bool,
    /// The window's panes, including any panes hidden by a zoom.
    pub panes: Vec<PaneSnapshot>,
    /// The window's width in cells; 0 until its layout is known.
    #[uniffi(default = 0)]
    pub width: u16,
    /// The window's height in cells; 0 until its layout is known.
    #[uniffi(default = 0)]
    pub height: u16,
    /// The window's whole layout, as a token that pane edits and divider moves take. An edit
    /// with a stale token fails with `Rejected` (`LayoutChanged`).
    #[uniffi(default = "")]
    pub layout_token: String,
    /// The dividers between the window's panes; empty while a pane is zoomed.
    #[uniffi(default = [])]
    pub dividers: Vec<PaneDivider>,
}

/// A boundary between panes, which [`SessionHandle::resize_divider`] moves.
#[derive(uniffi::Record, Clone, Debug)]
pub struct PaneDivider {
    /// The divider's id in its window's layout.
    pub id: u32,
    /// Whether the divider runs top to bottom, between panes side by side.
    pub vertical: bool,
    /// The divider's first column, in window cells.
    pub x: u16,
    /// The divider's first row, in window cells.
    pub y: u16,
    /// The divider's length in cells.
    pub length: u16,
    /// Whether a pane can be resized to move the divider.
    pub available: bool,
}

/// A window size in cells.
#[derive(uniffi::Record, Clone, Debug)]
pub struct WindowGrid {
    /// The number of columns.
    pub columns: u16,
    /// The number of rows.
    pub rows: u16,
}

/// A complete, server-canonical view of a session at one point in its event sequence.
///
/// Install the snapshot, then apply only events whose sequence is greater than its `watermark`.
#[derive(uniffi::Record, Clone, Debug)]
pub struct SessionSnapshot {
    /// The sequence of the last event that the snapshot includes.
    pub watermark: u64,
    /// The tmux session id: the number in `$<id>`.
    pub session_id: u64,
    /// Lossy UTF-8 display name.
    pub session_name: String,
    /// The session's windows, in tmux's order (by window index).
    pub windows: Vec<WindowSnapshot>,
    /// The session's generation, once known.
    pub identity: Option<SessionIdentity>,
}

impl From<CoreSessionSnapshot> for SessionSnapshot {
    fn from(value: CoreSessionSnapshot) -> Self {
        Self {
            watermark: value.watermark,
            session_id: value.session_id.0,
            session_name: String::from_utf8_lossy(&value.session_name).into_owned(),
            identity: value.identity.map(Into::into),
            windows: value
                .windows
                .into_iter()
                .map(|window| WindowSnapshot {
                    layout_token: window.layout_token,
                    dividers: window
                        .dividers
                        .into_iter()
                        .map(|d| PaneDivider {
                            id: d.id,
                            vertical: d.vertical,
                            x: d.x,
                            y: d.y,
                            length: d.length,
                            available: d.target.is_some(),
                        })
                        .collect(),
                    id: window.id.0,
                    name: String::from_utf8_lossy(&window.name).into_owned(),
                    active: window.active,
                    width: window.width,
                    height: window.height,
                    panes: window
                        .panes
                        .into_iter()
                        .map(|pane| PaneSnapshot {
                            id: pane.id.0,
                            x: pane.x,
                            y: pane.y,
                            width: pane.width,
                            height: pane.height,
                            paused: pane.paused,
                            seed_rows: pane.seed_rows,
                            deltas: pane.deltas,
                            visible: pane.visible,
                            mouse_mode: pane.mouse_mode.map(Into::into),
                            title: String::from_utf8_lossy(&pane.title).into_owned(),
                            cursor: pane.cursor.map(Into::into),
                            command: pane.command.map(Into::into),
                            bracketed_paste: pane.bracketed_paste,
                        })
                        .collect(),
                })
                .collect(),
        }
    }
}
