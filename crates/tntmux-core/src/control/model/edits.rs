use super::{SessionClient, Tag};
use crate::control::frame::{PaneId, WindowId};
use crate::failure::{ControlFailure, InvalidArgument, Rejection};

#[derive(Debug)]
pub struct WindowReply {
    pub request: u64,
    pub result: Result<(u16, u16), ControlFailure>,
}

/// The outcome of a rename or a `kill-*` command: tmux's error, or success once tmux has taken it
/// (the structure is refreshed after).
#[derive(Debug)]
pub struct SessionReply {
    pub request: u64,
    pub result: Result<(), ControlFailure>,
}

impl SessionClient {
    pub fn drain_window_replies(&mut self) -> Vec<WindowReply> {
        std::mem::take(&mut self.window_replies)
    }

    pub fn drain_session_replies(&mut self) -> Vec<SessionReply> {
        std::mem::take(&mut self.session_replies)
    }

    pub fn size_window(
        &mut self,
        request: u64,
        window: WindowId,
        grid: Option<(u16, u16)>,
    ) -> Vec<String> {
        let command = match grid {
            Some((cols, rows)) => format!("resize-window -t @{} -x {cols} -y {rows}", window.0),
            None => format!("set-window-option -t @{} window-size latest", window.0),
        };
        let mut out = Vec::new();
        self.push(&mut out, command, Tag::WindowCommand(request, window));
        out
    }

    pub fn resize_divider(
        &mut self,
        request: u64,
        window: WindowId,
        token: &str,
        divider: u32,
        cells: i32,
    ) -> Result<Vec<String>, ControlFailure> {
        self.checked_divider_command(window, token, divider, cells)?;
        self.divider_preflights.insert(request);
        let mut out = Vec::new();
        // Query on every edit: scrollbar width is configurable and is not part
        // of window_layout. Do not guess its minimum width from pane rectangles.
        self.push(
            &mut out,
            format!("display-message -p -t @{} '#{{pane-scrollbars}}'", window.0),
            Tag::DividerCheck(request, window, token.to_owned(), divider, cells),
        );
        Ok(out)
    }

    pub fn swap_panes(
        &mut self,
        request: u64,
        window: WindowId,
        token: &str,
        source: PaneId,
        destination: PaneId,
    ) -> Result<Vec<String>, ControlFailure> {
        let state = self
            .model
            .windows
            .get(&window)
            .ok_or(ControlFailure::WindowGone)?;
        if state.layout_token() != token {
            return Err(ControlFailure::Rejected(Rejection::LayoutChanged));
        }
        let layout = state
            .layout
            .as_ref()
            .ok_or(ControlFailure::Rejected(Rejection::LayoutUnavailable))?;
        if state
            .visible_layout
            .as_ref()
            .is_some_and(|visible| visible != layout)
        {
            return Err(ControlFailure::Rejected(Rejection::UnzoomRequired));
        }
        if source == destination
            || ![source, destination].iter().all(|id| {
                self.model
                    .panes
                    .get(id)
                    .is_some_and(|pane| pane.window == window)
                    && layout.panes().iter().any(|(pane, _)| pane == id)
            })
        {
            return Err(ControlFailure::InvalidArgument(
                InvalidArgument::PaneSelection,
            ));
        }
        let mut out = Vec::new();
        self.push(
            &mut out,
            format!("swap-pane -d -s %{} -t %{}", source.0, destination.0),
            Tag::WindowCommand(request, window),
        );
        Ok(out)
    }

    /// Splits `pane` of `window` in two, side by side when `beside` (tmux's prefix `%`), else
    /// stacked (`"`). The new pane stays inactive (`-d`): the app keeps its own focus by pane ID.
    pub fn split_pane(
        &mut self,
        request: u64,
        window: WindowId,
        token: &str,
        pane: PaneId,
        beside: bool,
    ) -> Result<Vec<String>, ControlFailure> {
        self.checked_window_pane(window, token, pane)?;
        let mut out = Vec::new();
        self.push(
            &mut out,
            format!(
                "split-window -d{} -t %{}",
                if beside { " -h" } else { "" },
                pane.0
            ),
            Tag::WindowCommand(request, window),
        );
        Ok(out)
    }

    /// Toggles `window`'s zoom (tmux's prefix `z`): zooms `pane` to the whole window, or unzooms the window if it is
    /// zoomed, whichever pane it shows.
    pub fn zoom_pane(
        &mut self,
        request: u64,
        window: WindowId,
        token: &str,
        pane: PaneId,
    ) -> Result<Vec<String>, ControlFailure> {
        self.checked_window_pane(window, token, pane)?;
        let mut out = Vec::new();
        self.push(
            &mut out,
            format!("resize-pane -Z -t %{}", pane.0),
            Tag::WindowCommand(request, window),
        );
        Ok(out)
    }

    /// Renames `window` (tmux's prefix `,`) to `name`, taken literally (tmux would expand formats in it).
    pub fn rename_window(
        &mut self,
        request: u64,
        window: WindowId,
        name: &str,
    ) -> Result<Vec<String>, ControlFailure> {
        if !self.model.windows.contains_key(&window) {
            return Err(ControlFailure::WindowGone);
        }
        let name = literal_command_name(name, false)?;
        // `--`: a name starting with `-` is not an option.
        Ok(self.session_command(
            request,
            format!("rename-window -t @{} -- {name}", window.0),
            true,
            None,
        ))
    }

    /// Renames the session (tmux's prefix `$`) to `name`, taken literally.
    pub fn rename_session(
        &mut self,
        request: u64,
        name: &str,
    ) -> Result<Vec<String>, ControlFailure> {
        let (session, _) = self
            .model
            .session
            .as_ref()
            .ok_or(ControlFailure::SessionGone)?;
        let name = literal_command_name(name, true)?;
        Ok(self.session_command(
            request,
            format!("rename-session -t ${} -- {name}", session.0),
            true,
            None,
        ))
    }

    /// Kills `window` (tmux's prefix `&`) and every program in it.
    pub fn kill_window(
        &mut self,
        request: u64,
        window: WindowId,
    ) -> Result<Vec<String>, ControlFailure> {
        if !self.model.windows.contains_key(&window) {
            return Err(ControlFailure::WindowGone);
        }
        Ok(self.session_command(
            request,
            format!("kill-window -t @{}", window.0),
            true,
            Some(window),
        ))
    }

    /// Kills `pane` (tmux's prefix `x`) and its program; its window goes with its last pane.
    pub fn kill_pane(&mut self, request: u64, pane: PaneId) -> Result<Vec<String>, ControlFailure> {
        if !self.model.panes.contains_key(&pane) {
            return Err(ControlFailure::PaneGone);
        }
        // A window its last pane takes along leaves at its notification: the model may not know of a newer pane yet.
        Ok(self.session_command(request, format!("kill-pane -t %{}", pane.0), true, None))
    }

    /// Kills the session and every program in it. This control client then leaves, or (with `detach-on-destroy off`)
    /// moves to another session, so its caller ends the session's actor; nothing is refreshed.
    pub fn kill_session(&mut self, request: u64) -> Result<Vec<String>, ControlFailure> {
        let (session, _) = self
            .model
            .session
            .as_ref()
            .ok_or(ControlFailure::SessionGone)?;
        let command = format!("kill-session -t ${}", session.0);
        Ok(self.session_command(request, command, false, None))
    }

    fn session_command(
        &mut self,
        request: u64,
        command: String,
        refresh: bool,
        ends: Option<WindowId>,
    ) -> Vec<String> {
        let mut out = Vec::new();
        self.push(
            &mut out,
            command,
            Tag::SessionCommand(request, refresh, ends),
        );
        out
    }

    /// `pane` lies in `window`, whose layout is still the one the caller saw (`token`).
    fn checked_window_pane(
        &self,
        window: WindowId,
        token: &str,
        pane: PaneId,
    ) -> Result<(), ControlFailure> {
        let state = self
            .model
            .windows
            .get(&window)
            .ok_or(ControlFailure::WindowGone)?;
        if state.layout_token() != token {
            return Err(ControlFailure::Rejected(Rejection::LayoutChanged));
        }
        let layout = state
            .layout
            .as_ref()
            .ok_or(ControlFailure::Rejected(Rejection::LayoutUnavailable))?;
        if !self
            .model
            .panes
            .get(&pane)
            .is_some_and(|state| state.window == window)
            || !layout.panes().iter().any(|(id, _)| *id == pane)
        {
            return Err(ControlFailure::InvalidArgument(
                InvalidArgument::PaneSelection,
            ));
        }
        Ok(())
    }

    pub fn cancel_divider(&mut self, request: u64) {
        self.divider_preflights.remove(&request);
    }

    pub(super) fn checked_divider_command(
        &self,
        window: WindowId,
        token: &str,
        divider: u32,
        cells: i32,
    ) -> Result<String, ControlFailure> {
        let state = self
            .model
            .windows
            .get(&window)
            .ok_or(ControlFailure::WindowGone)?;
        if state.layout_token() != token {
            return Err(ControlFailure::Rejected(Rejection::LayoutChanged));
        }
        let boundary = state
            .dividers()
            .into_iter()
            .find(|d| d.id == divider)
            .ok_or(ControlFailure::Rejected(Rejection::DividerGone))?;
        let pane = boundary
            .target
            .ok_or(ControlFailure::Rejected(Rejection::DividerNotResizable))?;
        if cells == 0 || cells.unsigned_abs() > u16::MAX.into() {
            return Err(ControlFailure::InvalidArgument(
                InvalidArgument::DividerDisplacement,
            ));
        }
        let cells = cells.min(i32::from(boundary.forward_capacity));
        if cells == 0 {
            return Err(ControlFailure::Rejected(Rejection::DividerAtLimit));
        }
        let direction = match (boundary.vertical, cells > 0) {
            (true, true) => 'R',
            (true, false) => 'L',
            (false, true) => 'D',
            (false, false) => 'U',
        };
        Ok(format!(
            "resize-pane -t %{} -{direction} {}",
            pane.0,
            cells.unsigned_abs()
        ))
    }
}

/// `name` as one literal argument of a control-mode command: format-escaped (`##`), as creation does, then quoted
/// for tmux's command parser, which takes POSIX single quotes (`'\''` for a quote).
fn literal_command_name(name: &str, session: bool) -> Result<String, ControlFailure> {
    crate::ops::literal_name(name, session)
        .map(|literal| crate::transport::quote(&literal))
        .map_err(|_| ControlFailure::InvalidArgument(InvalidArgument::Name))
}
