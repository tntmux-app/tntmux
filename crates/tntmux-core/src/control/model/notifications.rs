use super::rows::parse_window_id;
use super::{Issue, MAX_PANE_DELTA_BYTES, ModelChange, SessionClient, Tag};
use crate::control::frame::{Event, PaneId, WindowId};
use crate::control::layout::parse_layout;
use std::collections::BTreeSet;

impl SessionClient {
    pub(super) fn on_notification(&mut self, event: Event, out: &mut Vec<String>) {
        match event {
            Event::Output { pane, data } | Event::ExtendedOutput { pane, data, .. } => {
                if !self.pane_output_wanted(pane) {
                    return;
                }
                // Only seeded panes take deltas: pre-capture output is
                // already inside the capture snapshot (module docs).
                if self.seeded.contains(&pane)
                    && let Some(state) = self.model.panes.get_mut(&pane)
                {
                    let data = self.passthrough.entry(pane).or_default().feed(&data);
                    if data.is_empty() {
                        return; // Only a partial passthrough prefix is held.
                    }
                    state.content.deltas.extend_from_slice(&data);
                    if state.content.deltas.len() > MAX_PANE_DELTA_BYTES {
                        // Nothing drained a flooding pane: subscribers keep this
                        // chunk and stay in sync, while the model's bounded copy
                        // restarts from a fresh capture (bounded memory).
                        self.changes
                            .push(ModelChange::PaneDelta { pane, bytes: data });
                        self.recapture_in_sync(pane, out);
                        if !self.capture_pending.contains(&pane) {
                            // No capture could be issued (output paused, a refresh
                            // pending): subscribers reseed instead, as before.
                            self.recapturing.remove(&pane);
                            self.changes.push(ModelChange::ResyncRequired { pane });
                        }
                    } else {
                        self.changes
                            .push(ModelChange::PaneDelta { pane, bytes: data });
                    }
                } else if self.recapturing.contains(&pane) && self.capture_pending.contains(&pane) {
                    // The capture in flight holds this output for the model;
                    // subscribers, still in sync, get it as a delta.
                    let data = self.passthrough.entry(pane).or_default().feed(&data);
                    if !data.is_empty() {
                        self.changes
                            .push(ModelChange::PaneDelta { pane, bytes: data });
                    }
                }
            }
            Event::LayoutChange {
                window,
                layout,
                visible_layout,
                ..
            } => match parse_layout(&layout) {
                Ok(parsed) => {
                    let before = self.model.windows.clone();
                    let in_layout: BTreeSet<PaneId> =
                        parsed.panes().into_iter().map(|(id, _)| id).collect();
                    let state = self.model.windows.entry(window).or_default();
                    state.layout = Some(parsed);
                    state.visible_layout =
                        visible_layout.and_then(|layout| parse_layout(&layout).ok());
                    let layout_changed = before.get(&window).is_none_or(|old| {
                        old.layout != state.layout || old.visible_layout != state.visible_layout
                    });
                    // `kill-pane`: gone from the layout means gone.
                    let gone: Vec<PaneId> = self
                        .model
                        .panes
                        .iter()
                        .filter(|(id, state)| state.window == window && !in_layout.contains(id))
                        .map(|(id, _)| *id)
                        .collect();
                    for pane in gone {
                        self.model.panes.remove(&pane);
                        self.seeded.remove(&pane);
                        self.passthrough.remove(&pane);
                        self.recapture_again.remove(&pane);
                        self.respawn_resync.remove(&pane);
                    }
                    self.sync_panes_to_layouts(out);
                    self.recapture_changed_geometry(&before, out);
                    // tmux also emits layout-change for flag/manual-size updates
                    // with identical geometry. They must not reset renderers.
                    if layout_changed {
                        self.changes.push(ModelChange::LayoutChanged { window });
                    }
                }
                Err(_) => self.issues.push(Issue::BadLayout { window }),
            },
            Event::WindowAdd { .. } => {
                // Name/active/layout come from a structure refresh:
                // the notification itself carries only the id.
                self.push_structure_refresh(out);
            }
            Event::WindowClose { window } => self.remove_window(window),
            Event::WindowRenamed { window, name } => {
                let state = self.model.windows.entry(window).or_default();
                if state.name != name {
                    state.name = name.clone();
                    self.changes
                        .push(ModelChange::WindowRenamed { window, name });
                }
            }
            Event::SessionChanged { session, name } => {
                self.model.session = Some((session, name.clone()));
                self.changes
                    .push(ModelChange::SessionChanged { session, name });
                // A different session means a different world.
                self.push_structure_refresh(out);
            }
            Event::SessionRenamed { session, name } => {
                self.model.session = Some((session, name.clone()));
                self.changes
                    .push(ModelChange::SessionRenamed { session, name });
            }
            Event::SessionWindowChanged { session, window } => {
                for (id, state) in self.model.windows.iter_mut() {
                    state.active = *id == window;
                }
                self.changes
                    .push(ModelChange::SessionWindowChanged { session, window });
            }
            Event::Pause { pane } => {
                // tmux 3.8 echoes the client's own `-A pane:pause` outside the
                // reply; while a visibility pause/continue is in flight the
                // pane's state follows that command's reply instead.
                if !self.pane_output_wanted(pane)
                    || self.queue.pending().any(|tag| {
                        matches!(tag, Tag::OutputPause(p) | Tag::OutputResume(p) if *p == pane)
                    })
                {
                    return;
                }
                // Unknown pane (removed in a race): nothing to mark.
                if let Some(state) = self.model.panes.get_mut(&pane)
                    && !state.paused
                {
                    state.paused = true;
                    self.changes.push(ModelChange::PanePaused { pane });
                }
            }
            Event::Continue { pane } => {
                // tmux 3.8 writes the `%continue` for the client's own
                // `-A pane:continue` straight after that command's reply, by
                // which time the fresh capture sent with the continue is still
                // pending; a duplicate continue may still be in flight. Either
                // way the reply resumes the pane once, so the echo changes
                // nothing.
                if self
                    .queue
                    .pending()
                    .any(|tag| matches!(tag, Tag::OutputResume(p) | Tag::Resume(p) if *p == pane))
                {
                    return;
                }
                if self.capture_pending.contains(&pane) {
                    // The pending capture already covers output tmux discarded
                    // while paused; only the paused state needs clearing. An
                    // overflowed pane's subscribers missed that output, though.
                    if self.recapturing.contains(&pane) {
                        self.changes.push(ModelChange::ResyncRequired { pane });
                    }
                    if self.pane_output_wanted(pane)
                        && let Some(state) = self.model.panes.get_mut(&pane)
                        && state.paused
                    {
                        state.paused = false;
                        self.changes.push(ModelChange::PaneContinued { pane });
                    }
                    return;
                }
                self.resume_pane(pane, out);
            }
            Event::SubscriptionChanged { name, args, value } => {
                let metadata = self.on_subscription(&name, &args, value, out);
                self.changes.push(ModelChange::PaneMetadata(metadata));
            }
            Event::Unknown { line } => self.on_unknown(&line, out),
            // Exit and malformed lines are the caller's concern.
            Event::Reply(_) | Event::Exit { .. } | Event::Malformed { .. } => {}
        }
    }

    /// Real tmux 3.6 signals some structure changes only via
    /// notifications that [`Event`] doesn't type (found in real captures —
    /// `kill-window` emits `%unlinked-window-close`, never
    /// `%window-close`). Recognize the structural ones; anything else
    /// stays ignored.
    fn on_unknown(&mut self, line: &[u8], out: &mut Vec<String>) {
        let mut words = line.split(|&b| b == b' ');
        let name = words.next().unwrap_or_default();
        match name {
            b"%unlinked-window-close" => {
                if let Some(window) = parse_window_id(words.next().unwrap_or_default()) {
                    self.remove_window(window);
                }
            }
            b"%unlinked-window-add" => self.push_structure_refresh(out),
            _ => {}
        }
    }

    pub(super) fn remove_window(&mut self, window: WindowId) {
        let removed = self.model.windows.remove(&window).is_some();
        let gone: Vec<PaneId> = self
            .model
            .panes
            .iter()
            .filter(|(_, state)| state.window == window)
            .map(|(id, _)| *id)
            .collect();
        for pane in gone {
            self.model.panes.remove(&pane);
            self.seeded.remove(&pane);
            self.passthrough.remove(&pane);
            self.recapture_again.remove(&pane);
            self.respawn_resync.remove(&pane);
        }
        if removed {
            self.changes.push(ModelChange::WindowRemoved { window });
        }
    }
}
