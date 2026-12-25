#[cfg(doc)]
use crate::TntmuxCore;

/// A tmux session's generation.
///
/// tmux reuses numeric ids after its server restarts, so the core checks this identity wherever
/// an id alone could name the wrong session.
#[derive(uniffi::Record, Clone, Debug)]
pub struct SessionIdentity {
    /// The tmux server's process id.
    pub server_pid: u64,
    /// When the tmux server started, in Unix seconds.
    pub server_started: u64,
    /// When the session was created, in Unix seconds.
    pub session_created: u64,
}

impl From<tntmux_core::ops::SessionIdentity> for SessionIdentity {
    fn from(value: tntmux_core::ops::SessionIdentity) -> Self {
        Self {
            server_pid: value.server_pid,
            server_started: value.server_started,
            session_created: value.session_created,
        }
    }
}

impl From<SessionIdentity> for tntmux_core::ops::SessionIdentity {
    fn from(value: SessionIdentity) -> Self {
        Self {
            server_pid: value.server_pid,
            server_started: value.server_started,
            session_created: value.session_created,
        }
    }
}

/// A session, from [`TntmuxCore::list_sessions`].
#[derive(uniffi::Record, Clone, Debug)]
pub struct SessionInfo {
    /// The tmux session id: the number in `$<id>`.
    pub id: u64,
    /// Lossy UTF-8 display name, since Kotlin strings can't hold every tmux name. Open the
    /// session by its stable `$<id>` instead, which a non-UTF-8 name requires.
    pub name: String,
    /// The number of windows.
    pub windows: u32,
    /// The number of attached clients.
    pub attached: u32,
    /// When the session was created, in Unix seconds.
    pub created: u64,
    /// The server and session generation for a checked attach.
    pub identity: SessionIdentity,
}

impl From<tntmux_core::ops::SessionInfo> for SessionInfo {
    fn from(session: tntmux_core::ops::SessionInfo) -> Self {
        Self {
            id: session.id.0,
            name: String::from_utf8_lossy(&session.name).into_owned(),
            windows: session.windows,
            attached: session.attached,
            created: session.created,
            identity: session.identity.into(),
        }
    }
}

/// One window of a listed session.
#[derive(uniffi::Record, Clone, Debug)]
pub struct WindowInfo {
    /// The tmux window id: the number in `@<id>`.
    pub id: u64,
    /// The window's index in its session.
    pub index: u32,
    /// Lossy UTF-8 display name.
    pub name: String,
    /// Whether it's the session's current window.
    pub active: bool,
}

/// A session and its windows, listed in one server generation by
/// [`TntmuxCore::list_session_windows`].
#[derive(uniffi::Record, Clone, Debug)]
pub struct SessionWindows {
    /// The listed session.
    pub session: SessionInfo,
    /// The windows that belong to the session.
    pub windows: Vec<WindowInfo>,
}

impl From<tntmux_core::ops::SessionWindows> for SessionWindows {
    fn from(value: tntmux_core::ops::SessionWindows) -> Self {
        Self {
            session: value.session.into(),
            windows: value
                .windows
                .into_iter()
                .map(|window| WindowInfo {
                    id: window.id.0,
                    index: window.index,
                    name: String::from_utf8_lossy(&window.name).into_owned(),
                    active: window.active,
                })
                .collect(),
        }
    }
}

/// Another attached tmux client's usable window area, from [`TntmuxCore::list_client_sizes`].
#[derive(uniffi::Record, Clone, Debug, PartialEq, Eq)]
pub struct ClientSize {
    /// Lossy UTF-8 client name.
    pub name: String,
    /// Usable columns reported by the client.
    pub columns: u32,
    /// Usable rows reported by the client.
    pub rows: u32,
    /// When the client was last active, in Unix seconds.
    pub activity: u64,
}

impl From<tntmux_core::ops::ClientSize> for ClientSize {
    fn from(value: tntmux_core::ops::ClientSize) -> Self {
        Self {
            name: String::from_utf8_lossy(&value.name).into_owned(),
            columns: value.columns,
            rows: value.rows,
            activity: value.activity,
        }
    }
}

/// A session or window that [`TntmuxCore::new_session`] or [`TntmuxCore::new_window`] created.
#[derive(uniffi::Record, Clone, Debug)]
pub struct CreatedTarget {
    /// The id of the session that contains the new window.
    pub session_id: u64,
    /// The server and session generation containing the new target.
    pub identity: SessionIdentity,
    /// The new window, or the new session's first window.
    pub window_id: u64,
    /// The new window's index in the session.
    pub window_index: u32,
}

impl From<tntmux_core::ops::CreatedTarget> for CreatedTarget {
    fn from(value: tntmux_core::ops::CreatedTarget) -> Self {
        Self {
            session_id: value.session.0,
            identity: value.identity.into(),
            window_id: value.window.0,
            window_index: value.index,
        }
    }
}

/// A command's output, from [`TntmuxCore::exec`]. A nonzero exit is data, not an error.
#[derive(uniffi::Record, Clone, Debug)]
pub struct ExecResult {
    /// The remote exit status, or `None` when the process died to a signal.
    pub exit_code: Option<i32>,
    /// The command's standard output bytes.
    pub stdout: Vec<u8>,
    /// The command's standard error bytes.
    pub stderr: Vec<u8>,
}
