use crate::control::frame::{PaneId, SessionId, WindowId};
use crate::control::layout::{Divider, Layout};
use std::collections::BTreeMap;

/// Per-pane content: the capture-pane snapshot plus the raw `%output`
/// byte log appended since. The deltas CONTINUE the last seed line
/// (the capture ends wherever the cursor sat, mid-line for a prompt)
/// and carry pty semantics (`\r\n` line ends). Turning this into a
/// grid is a renderer's job; core stays UI-free.
#[derive(Debug, Clone, Default, PartialEq, Eq)]
pub struct PaneContent {
    /// Snapshot lines, verbatim from the capture reply body.
    pub seed: Vec<Vec<u8>>,
    /// Raw unescaped `%output` bytes appended after the snapshot.
    pub deltas: Vec<u8>,
}

#[derive(Debug, Clone, Copy, Default, PartialEq, Eq)]
pub enum MouseTracking {
    #[default]
    Off,
    Press,
    Drag,
    Motion,
}

/// The program's input modes at the capture boundary, not tmux's `mouse` option.
#[derive(Debug, Clone, Copy, Default, PartialEq, Eq)]
pub struct MouseMode {
    pub tracking: MouseTracking,
    pub sgr: bool,
    pub utf8: bool,
}

/// DECSCUSR cursor style at the capture boundary (tmux 3.6+).
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum CursorStyle {
    BlinkingBlock,
    SteadyBlock,
    BlinkingUnderline,
    SteadyUnderline,
    BlinkingBar,
    SteadyBar,
}

/// Cursor position, DECTCEM visibility, DECSCUSR style, and keypad modes at the capture boundary.
/// A capture carries none of them, so a replay restores them before later deltas.
#[derive(Debug, Clone, Copy, Default, PartialEq, Eq)]
pub struct CursorState {
    pub x: u16,
    pub y: u16,
    pub visible: bool,
    pub application_cursor: bool,
    pub application_keypad: bool,
    pub style: Option<CursorStyle>,
}

#[derive(Debug, Clone, Default, PartialEq, Eq)]
pub struct WindowState {
    pub name: Vec<u8>,
    /// `#{window_index}`: tmux's order for the session's windows; none until
    /// `list-windows` lists the window (a notification may name it first).
    pub index: Option<u32>,
    pub layout: Option<Layout>,
    pub visible_layout: Option<Layout>,
    pub active: bool,
}

impl WindowState {
    /// Full structural identity, not the collision-prone 16-bit tmux checksum.
    pub fn layout_token(&self) -> String {
        format!("{:?}/{:?}", self.layout, self.visible_layout)
    }

    pub fn dividers(&self) -> Vec<Divider> {
        match &self.layout {
            Some(layout) if self.visible_layout.as_ref().is_none_or(|v| v == layout) => {
                layout.dividers()
            }
            _ => Vec::new(), // Never unzoom a tmux-zoomed pane as a resize side effect.
        }
    }
}

/// A pane's foreground program and whether tmux has put the pane in a mode.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct PaneCommand {
    pub command: String,
    pub in_mode: bool,
    /// tmux's active `pane_mode` (such as `copy-mode` or `view-mode`) while `in_mode` is true,
    /// when reported and valid.
    pub mode: Option<String>,
}

/// One subscription's contribution to the sequenced metadata stream.
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum PaneMetadata {
    Title { pane: PaneId, title: Vec<u8> },
    Command { pane: PaneId, command: PaneCommand },
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct PaneState {
    pub window: WindowId,
    /// Single-line shell title from tmux, independent of terminal capture data.
    pub title: Vec<u8>,
    /// None until tmux reports the program and mode.
    pub command: Option<PaneCommand>,
    /// `#{pane_pid}` as last reported; a change on an existing pane marks a `respawn-pane`.
    pub pid: Option<u64>,
    pub content: PaneContent,
    pub mouse_mode: Option<MouseMode>,
    /// Restored after the seed so deltas continue from tmux's real cursor.
    pub cursor: Option<CursorState>,
    /// DEC mode 2004 (`#{bracket_paste_flag}`) at the capture boundary on tmux 3.7+, else `None`.
    pub bracketed_paste: Option<bool>,
    /// tmux paused this pane's output for this client (`%pause`).
    /// Renderers show an indicator; resume via
    /// [`super::SessionClient::continue_pane`].
    pub paused: bool,
    /// The last byte this client sent the pane, for [`super::SessionClient::send_bytes`]'s quiet gap before Enter.
    pub last_input: Option<u8>,
}

/// The mirrored session: structure + content. Geometry is always
/// derived from the window's parsed layout (single source of truth).
#[derive(Debug, Clone, Default, PartialEq, Eq)]
pub struct SessionModel {
    pub session: Option<(SessionId, Vec<u8>)>,
    pub identity: Option<crate::ops::SessionIdentity>,
    pub windows: BTreeMap<WindowId, WindowState>,
    pub panes: BTreeMap<PaneId, PaneState>,
}

impl SessionModel {
    /// Geometry of `pane` per its window's current layout.
    pub fn pane_geom(&self, pane: PaneId) -> Option<crate::control::layout::Geom> {
        let window = self.panes.get(&pane)?.window;
        let layout = self.windows.get(&window)?.layout.as_ref()?;
        if let Some(visible) = self.windows.get(&window)?.visible_layout.as_ref()
            && let Some((_, geom)) = visible.panes().into_iter().find(|(id, _)| *id == pane)
        {
            return Some(geom);
        }
        layout
            .panes()
            .into_iter()
            .find(|(id, _)| *id == pane)
            .map(|(_, geom)| geom)
    }
}

/// Anything unexpected the client absorbed without dying. Drained by
/// the caller; the model never panics on protocol weirdness.
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum Issue {
    /// A reply arrived with no command in flight.
    OrphanReply,
    /// A control command came back `%error`.
    CommandFailed { command: &'static str },
    /// A user-requested control edit or its verification returned `%error`.
    CommandRejected,
    /// A `list-windows`/`list-panes` body line that didn't parse
    /// (skipped; the rest of the reply still applies).
    BadFormatLine { line: Vec<u8> },
    /// A layout string that didn't parse (window keeps its old one).
    BadLayout { window: WindowId },
}

/// Typed changes emitted by [`super::SessionClient`]. Transport and FFI
/// adapters consume these instead of interpreting raw tmux events or
/// diffing the model themselves.
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum ModelChange {
    /// A pane's retained baseline was replaced by output its subscribers never
    /// received: tmux discarded it while the pane was paused, or an overflowed
    /// log's re-capture failed or was not applied. Consumers that show the pane
    /// must obtain a fresh atomic snapshot.
    ResyncRequired {
        pane: PaneId,
    },
    PaneDelta {
        pane: PaneId,
        bytes: Vec<u8>,
    },
    LayoutChanged {
        window: WindowId,
    },
    WindowAdded {
        window: WindowId,
    },
    WindowRemoved {
        window: WindowId,
    },
    WindowRenamed {
        window: WindowId,
        name: Vec<u8>,
    },
    SessionChanged {
        session: SessionId,
        name: Vec<u8>,
    },
    SessionRenamed {
        session: SessionId,
        name: Vec<u8>,
    },
    SessionWindowChanged {
        session: SessionId,
        window: WindowId,
    },
    PanePaused {
        pane: PaneId,
    },
    PaneContinued {
        pane: PaneId,
    },
    PaneMetadata(Option<PaneMetadata>),
}
