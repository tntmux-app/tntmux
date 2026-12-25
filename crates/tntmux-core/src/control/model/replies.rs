use super::rows::{
    LIST_WINDOWS, WindowLine, parse_capture_modes, parse_pane_command_with_pid, parse_pane_line,
    parse_session_line, parse_window_line,
};
use super::subscriptions::PANE_SUBSCRIPTIONS;
use super::{
    Issue, ModelChange, PaneContent, PaneMetadata, PaneState, SessionClient, SessionReply, Tag,
    WindowReply, WindowState,
};
use crate::control::frame::{PaneId, Reply, WindowId};
use crate::control::layout::{Layout, parse_layout};
use crate::failure::{ControlFailure, Rejection};
use std::collections::{BTreeMap, BTreeSet};

impl SessionClient {
    pub(super) fn on_reply(&mut self, tag: Tag, reply: Reply, out: &mut Vec<String>) {
        if let Tag::DividerCheck(request, window, token, divider, cells) = tag {
            if !self.divider_preflights.remove(&request) {
                return;
            }
            let result = if reply.error
                || !matches!(reply.body.as_slice(), [value] if value.is_empty() || value == b"off")
            {
                Err(ControlFailure::Rejected(Rejection::ScrollbarsEnabled))
            } else {
                self.checked_divider_command(window, &token, divider, cells)
            };
            match result {
                Ok(command) => self.push(out, command, Tag::WindowCommand(request, window)),
                Err(error) => self.window_replies.push(WindowReply {
                    request,
                    result: Err(error),
                }),
            }
            return;
        }
        if let Tag::SessionCommand(request, refresh, ends) = tag {
            let result = if reply.error {
                self.issues.push(Issue::CommandRejected);
                Err(ControlFailure::Rejected(Rejection::Command(
                    reply.body.join(&b'\n'),
                )))
            } else {
                // A killed window leaves now, ahead of its notification, so nothing more is asked of it.
                if let Some(window) = ends {
                    self.remove_window(window);
                }
                // Its notifications may lag; the refresh confirms what tmux now has.
                if refresh {
                    self.push_structure_refresh(out);
                }
                Ok(())
            };
            self.session_replies.push(SessionReply { request, result });
            return;
        }
        if let Tag::WindowCommand(request, _) | Tag::WindowRefresh(request, _) = tag
            && reply.error
        {
            self.issues.push(Issue::CommandRejected);
            self.window_replies.push(WindowReply {
                request,
                result: Err(ControlFailure::Rejected(Rejection::Command(
                    reply.body.join(&b'\n'),
                ))),
            });
            return;
        }
        if reply.error {
            let affects_visibility = match tag {
                Tag::OutputPause(pane) | Tag::OutputResume(pane) => {
                    self.model.panes.contains_key(&pane)
                }
                Tag::Capture(pane) | Tag::InputModes(pane) => {
                    self.output_windows.is_some() && self.model.panes.contains_key(&pane)
                }
                Tag::OutputFlag => true,
                Tag::ListWindows | Tag::ListPanes => self.output_refresh_pending,
                _ => false,
            };
            if affects_visibility {
                self.output_error = Some(ControlFailure::Rejected(Rejection::Visibility(
                    reply.body.join(&b'\n'),
                )));
            }
            let command = match tag {
                Tag::Input => "send-keys -H",
                Tag::Detach => "detach-client",
                Tag::SessionInfo => "display-message",
                Tag::ListWindows => "list-windows",
                Tag::ListPanes => "list-panes",
                Tag::InputModes(pane) => {
                    self.capture_modes.remove(&pane);
                    self.capture_pending.remove(&pane);
                    self.recapture_again.remove(&pane);
                    self.abandon_recapture(pane);
                    // tmux skips the remaining command in this same group.
                    let skipped = self.queue.discard_next();
                    debug_assert!(matches!(skipped, Some(Tag::Capture(id)) if id == pane));
                    "display-message (input modes)"
                }
                Tag::Capture(pane) => {
                    // Pane likely died between list and capture; a
                    // layout-change/close notification cleans it up.
                    self.capture_pending.remove(&pane);
                    self.capture_modes.remove(&pane);
                    self.recapture_again.remove(&pane);
                    self.abandon_recapture(pane);
                    "capture-pane"
                }
                Tag::Flow => "refresh-client -f",
                Tag::Resume(pane) => {
                    // Its batched capture still lands and replaces the pane's
                    // baseline, so subscribers must take a new snapshot.
                    if self.model.panes.contains_key(&pane) {
                        self.changes.push(ModelChange::ResyncRequired { pane });
                    }
                    "refresh-client -A"
                }
                Tag::ExitMode => "copy-mode -q",
                Tag::PaneCommand(_) => "display-message (pane program)",
                Tag::OutputPause(_) | Tag::OutputResume(_) => "refresh-client -A",
                Tag::OutputFlag => "refresh-client (visibility)",
                Tag::Subscribe => "refresh-client -B",
                Tag::WindowCommand(..)
                | Tag::WindowRefresh(..)
                | Tag::DividerCheck(..)
                | Tag::SessionCommand(..) => {
                    unreachable!()
                }
            };
            self.issues.push(Issue::CommandFailed { command });
            return;
        }
        match tag {
            Tag::DividerCheck(..) | Tag::SessionCommand(..) => unreachable!(),
            Tag::WindowCommand(request, window) => {
                self.push(
                    out,
                    LIST_WINDOWS.into(),
                    Tag::WindowRefresh(request, window),
                );
            }
            Tag::WindowRefresh(request, window) => {
                // Validate the actual reply, never an older retained layout.
                let confirmed = reply.body.iter().find_map(|line| {
                    let line = parse_window_line(line)?;
                    (line.window == window)
                        .then(|| parse_layout(&line.layout).ok())
                        .flatten()
                });
                self.apply_list_windows(&reply, out);
                let result = confirmed
                    .as_ref()
                    .map(|layout| {
                        let geom = layout.root.geom();
                        (geom.w, geom.h)
                    })
                    .ok_or(ControlFailure::Rejected(Rejection::LayoutUnavailable));
                self.window_replies.push(WindowReply { request, result });
            }
            // Successful flag/subscription replies carry no body.
            Tag::Input | Tag::Detach | Tag::Flow | Tag::Subscribe | Tag::ExitMode => {}
            Tag::PaneCommand(pane) => {
                let Some((command, pid)) = reply
                    .body
                    .first()
                    .filter(|_| reply.body.len() == 1)
                    .and_then(|line| parse_pane_command_with_pid(line))
                else {
                    self.issues.push(Issue::BadFormatLine {
                        line: reply.body.join(&b'\n'),
                    });
                    return;
                };
                if let Some(state) = self.model.panes.get_mut(&pane) {
                    let respawned =
                        matches!((state.pid, pid), (Some(old), Some(new)) if old != new);
                    if let Some(pid) = pid {
                        state.pid = Some(pid);
                    }
                    if state.command.as_ref() != Some(&command) {
                        state.command = Some(command.clone());
                        self.changes
                            .push(ModelChange::PaneMetadata(Some(PaneMetadata::Command {
                                pane,
                                command,
                            })));
                    }
                    if respawned {
                        self.on_pane_respawned(pane, out);
                    }
                }
            }
            Tag::OutputFlag => {}
            Tag::OutputPause(pane) => {
                if let Some(state) = self.model.panes.get_mut(&pane) {
                    state.paused = true;
                }
            }
            Tag::OutputResume(pane) => {
                if self.pane_output_wanted(pane) && !self.output_suspended.contains(&pane) {
                    if let Some(state) = self.model.panes.get_mut(&pane) {
                        state.paused = false;
                    }
                    self.seeded.remove(&pane);
                    self.passthrough.remove(&pane);
                    self.push_capture(out, pane);
                    // Visibility callers receive the new snapshot directly.
                    // Do not globally invalidate unrelated visible tiles.
                }
            }
            // A `-A pane:continue` this client sent succeeded. Up to 3.6
            // the `%continue` it triggers is written INSIDE the reply's
            // %begin/%end block, where the frame parser treats it as opaque
            // body; 3.8 writes it as a standalone notification, which the
            // `Event::Continue` arm recognizes as this client's. Either way
            // the resume is derived from the reply itself.
            Tag::Resume(pane) => self.resume_pane(pane, out),
            Tag::SessionInfo => match reply.body.first().and_then(|l| parse_session_line(l)) {
                Some((session, name, identity)) => {
                    self.model.session = Some((session, name));
                    self.model.identity = Some(identity);
                }
                None => self.issues.push(Issue::BadFormatLine {
                    line: reply.body.first().cloned().unwrap_or_default(),
                }),
            },
            Tag::ListWindows => self.apply_list_windows(&reply, out),
            Tag::ListPanes => self.apply_list_panes(&reply, out),
            Tag::InputModes(pane) => {
                if let Some(mode) = reply
                    .body
                    .first()
                    .filter(|_| reply.body.len() == 1)
                    .and_then(|line| parse_capture_modes(line))
                {
                    self.capture_modes.insert(pane, mode);
                } else {
                    self.issues.push(Issue::BadFormatLine {
                        line: reply.body.join(&b'\n'),
                    });
                }
            }
            Tag::Capture(pane) => {
                self.capture_pending.remove(&pane);
                let mode = self.capture_modes.remove(&pane);
                let recapture = self.recapturing.remove(&pane);
                // Pane death racing a capture is normal, not a session-wide
                // freshness failure; still drain its reply/correlated modes.
                if !self.model.panes.contains_key(&pane) {
                    self.recapture_again.remove(&pane);
                    self.respawn_resync.remove(&pane);
                    return;
                }
                if self.recapture_again.remove(&pane) {
                    self.push_capture(out, pane);
                    if !self.capture_pending.contains(&pane)
                        && self.respawn_resync.remove(&pane)
                        && self.pane_output_wanted(pane)
                    {
                        self.changes.push(ModelChange::ResyncRequired { pane });
                    }
                    return;
                }
                let respawn_resync = self.respawn_resync.remove(&pane);
                let Some(modes) = mode else {
                    if self.output_windows.is_some() {
                        self.output_error = Some(ControlFailure::MissingInputModes);
                    }
                    if (recapture || respawn_resync) && self.pane_output_wanted(pane) {
                        self.changes.push(ModelChange::ResyncRequired { pane });
                    }
                    return;
                };
                if !self.pane_output_wanted(pane)
                    || self.output_suspended.contains(&pane)
                    || self.output_refresh_pending
                {
                    // An overflow or respawn re-capture that is not applied leaves the pane
                    // unseeded, so subscribers still showing it must reseed. A
                    // hidden pane's next viewer gets a visibility snapshot anyway.
                    if (recapture || respawn_resync) && self.pane_output_wanted(pane) {
                        self.changes.push(ModelChange::ResyncRequired { pane });
                    }
                    return;
                }
                // The pane can vanish between issue and reply.
                if let Some(state) = self.model.panes.get_mut(&pane) {
                    state.content.seed = reply.body;
                    // Subscribers of an overflowed pane never lost the stream: a held
                    // passthrough prefix completes into both their output and the log.
                    if !recapture {
                        self.passthrough.remove(&pane);
                    }
                    state.mouse_mode = Some(modes.mouse);
                    state.cursor = Some(modes.cursor);
                    state.bracketed_paste = modes.bracketed_paste;
                    state.content.deltas.clear();
                    self.seeded.insert(pane);
                    if respawn_resync {
                        self.changes.push(ModelChange::ResyncRequired { pane });
                    }
                }
            }
        }
    }

    fn apply_list_windows(&mut self, reply: &Reply, out: &mut Vec<String>) {
        let before = self.model.windows.clone();
        let mut listed = BTreeSet::new();
        for line in &reply.body {
            let Some(WindowLine {
                window,
                index,
                active,
                layout: layout_str,
                visible_layout: visible_str,
                name,
            }) = parse_window_line(line)
            else {
                self.issues
                    .push(Issue::BadFormatLine { line: line.clone() });
                continue;
            };
            listed.insert(window);
            let layout = match parse_layout(&layout_str) {
                Ok(l) => Some(l),
                Err(_) => {
                    self.issues.push(Issue::BadLayout { window });
                    None
                }
            };
            let state = self.model.windows.entry(window).or_default();
            state.name = name;
            state.index = Some(index);
            state.active = active;
            if layout.is_some() {
                state.layout = layout;
                state.visible_layout = parse_layout(&visible_str).ok();
            }
        }
        // Upsert semantics: windows tmux no longer lists are gone.
        self.model.windows.retain(|id, _| listed.contains(id));
        self.model
            .panes
            .retain(|_, pane| listed.contains(&pane.window));
        self.recapture_again
            .retain(|id| self.model.panes.contains_key(id));
        self.respawn_resync
            .retain(|id| self.model.panes.contains_key(id));
        self.sync_panes_to_layouts(out);

        for window in before
            .keys()
            .filter(|id| !self.model.windows.contains_key(id))
        {
            self.changes
                .push(ModelChange::WindowRemoved { window: *window });
        }
        for (window, state) in &self.model.windows {
            match before.get(window) {
                None => self
                    .changes
                    .push(ModelChange::WindowAdded { window: *window }),
                Some(old) => {
                    if old.name != state.name {
                        self.changes.push(ModelChange::WindowRenamed {
                            window: *window,
                            name: state.name.clone(),
                        });
                    }
                    if old.layout != state.layout || old.visible_layout != state.visible_layout {
                        self.changes
                            .push(ModelChange::LayoutChanged { window: *window });
                    }
                }
            }
        }
        self.recapture_changed_geometry(&before, out);
    }

    pub(super) fn recapture_changed_geometry(
        &mut self,
        before: &BTreeMap<WindowId, WindowState>,
        out: &mut Vec<String>,
    ) {
        let changed: Vec<_> = self
            .model
            .panes
            .iter()
            .filter_map(|(pane, state)| {
                let old = before.get(&state.window)?;
                let geometry = |layout: &Layout| {
                    layout
                        .panes()
                        .into_iter()
                        .find_map(|(id, geom)| (id == *pane).then_some(geom))
                };
                let old_geom = old
                    .visible_layout
                    .as_ref()
                    .and_then(geometry)
                    .or_else(|| old.layout.as_ref().and_then(geometry));
                (old_geom != self.model.pane_geom(*pane)).then_some(*pane)
            })
            .collect();
        for pane in changed {
            self.seeded.remove(&pane);
            self.passthrough.remove(&pane);
            if let Some(state) = self.model.panes.get_mut(&pane) {
                state.content = PaneContent::default();
                state.cursor = None;
            }
            self.push_capture(out, pane);
        }
    }

    fn apply_list_panes(&mut self, reply: &Reply, out: &mut Vec<String>) {
        let mut listed = BTreeSet::new();
        let mut respawned = Vec::new();
        for line in &reply.body {
            let Some((pane, window, command, pid, title)) = parse_pane_line(line) else {
                self.issues
                    .push(Issue::BadFormatLine { line: line.clone() });
                continue;
            };
            listed.insert(pane);
            self.model
                .panes
                .entry(pane)
                .and_modify(|state| {
                    state.window = window;
                    state.title = title.clone();
                    state.command = command.clone();
                    if matches!((state.pid, pid), (Some(old), Some(new)) if old != new) {
                        respawned.push(pane);
                    }
                    if let Some(pid) = pid {
                        state.pid = Some(pid);
                    }
                })
                .or_insert(PaneState {
                    window,
                    title,
                    command,
                    pid,
                    content: PaneContent::default(),
                    mouse_mode: None,
                    cursor: None,
                    bracketed_paste: None,
                    paused: false,
                    last_input: None,
                });
        }
        self.drop_unlisted_panes(&listed);
        for pane in respawned {
            self.on_pane_respawned(pane, out);
        }
        let need: Vec<PaneId> = self
            .model
            .panes
            .keys()
            .filter(|pane| !self.seeded.contains(pane))
            .copied()
            .collect();
        for pane in need {
            self.push_capture(out, pane);
        }
        if self.output_refresh_pending {
            self.output_refresh_pending = false;
            if self.output_windows_idle() {
                // Nothing shown survived the quiet interval: stay quiet.
                self.output_idle = false;
                self.reconcile_output(out);
            } else {
                self.output_idle = false;
                // `!no-output` clears tmux's per-pane pause state (every
                // version 3.2a–3.8), so it goes first and every hidden pane
                // is paused again after it; continues sent after the reset
                // find nothing paused and draw no `%continue` echo.
                self.push(out, "refresh-client -f !no-output".into(), Tag::OutputFlag);
                for (name, format) in PANE_SUBSCRIPTIONS {
                    self.push(
                        out,
                        format!("refresh-client -B '{name}:%*:{format}'"),
                        Tag::OutputFlag,
                    );
                }
                let hidden: Vec<_> = self
                    .output_suspended
                    .iter()
                    .copied()
                    .filter(|pane| {
                        self.model.panes.contains_key(pane) && !self.pane_output_wanted(*pane)
                    })
                    .collect();
                for pane in hidden {
                    self.push(
                        out,
                        format!("refresh-client -A '%{}:pause'", pane.0),
                        Tag::OutputPause(pane),
                    );
                }
                // Continue the shown panes; pause panes hidden meanwhile.
                self.reconcile_output(out);
                // A pane discovered during the quiet interval is captured now;
                // the reset left nothing of it paused.
                for pane in self.model.panes.keys().copied().collect::<Vec<_>>() {
                    if self.pane_output_wanted(pane)
                        && !self.seeded.contains(&pane)
                        && !self.capture_pending.contains(&pane)
                    {
                        self.push_capture(out, pane);
                    }
                }
            }
        }
    }

    fn drop_unlisted_panes(&mut self, listed: &BTreeSet<PaneId>) {
        self.model.panes.retain(|id, _| listed.contains(id));
        self.seeded.retain(|id| listed.contains(id));
        self.passthrough.retain(|id, _| listed.contains(id));
        self.recapture_again.retain(|id| listed.contains(id));
        self.respawn_resync.retain(|id| listed.contains(id));
        // capture_pending entries stay: their replies are in flight
        // and on_reply drops results for vanished panes.
    }

    pub(super) fn sync_panes_to_layouts(&mut self, out: &mut Vec<String>) {
        // Panes present in a window's layout but unknown to the model
        // (split-window emits only %layout-change): adopt + capture.
        let mut fresh: Vec<(PaneId, WindowId)> = Vec::new();
        for (window, state) in &self.model.windows {
            if let Some(layout) = &state.layout {
                for (pane, _) in layout.panes() {
                    if !self.model.panes.contains_key(&pane) {
                        fresh.push((pane, *window));
                    }
                }
            }
        }
        for (pane, window) in fresh {
            self.model.panes.insert(
                pane,
                PaneState {
                    window,
                    title: Vec::new(),
                    command: None,
                    pid: None,
                    content: PaneContent::default(),
                    mouse_mode: None,
                    cursor: None,
                    bracketed_paste: None,
                    paused: false,
                    last_input: None,
                },
            );
            self.push_capture(out, pane);
        }
    }
}
