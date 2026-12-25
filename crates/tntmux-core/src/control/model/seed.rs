use super::rows::LIST_WINDOWS;
use super::subscriptions::{PANE_SUBSCRIPTIONS, PANE_TITLE_FORMAT};
use super::{
    ModelChange, PANE_COMMAND_FORMAT, PaneContent, SNAPSHOT_RECAPTURE_BYTES, SessionClient,
    SessionModel, Tag,
};
use crate::control::frame::{PaneId, WindowId};

impl SessionClient {
    /// Before a snapshot, re-capture each seeded pane (of `window`, or all when
    /// `None`) whose delta log outgrew [`SNAPSHOT_RECAPTURE_BYTES`] and its own seed:
    /// a renderer replays the seed and then every logged byte, and a busy pane's
    /// log grows to [`MAX_PANE_DELTA_BYTES`](super::MAX_PANE_DELTA_BYTES), seconds of parsing on a slow phone,
    /// while a capture holds at most the seed depth. Subscribers stay in sync on
    /// deltas, as after an overflow; the snapshot waits for the captures
    /// ([`Self::seed_complete`]). Write the returned lines.
    pub fn compact_for_snapshot(&mut self, window: Option<WindowId>) -> Vec<String> {
        let large: Vec<PaneId> = self
            .model
            .panes
            .iter()
            .filter(|(pane, state)| {
                window.is_none_or(|window| state.window == window)
                    && self.seeded.contains(pane)
                    && state.content.deltas.len()
                        > SNAPSHOT_RECAPTURE_BYTES
                            .max(state.content.seed.iter().map(Vec::len).sum())
            })
            .map(|(pane, _)| *pane)
            .collect();
        let mut out = Vec::new();
        for pane in large {
            if self.pane_output_wanted(pane)
                && !self.output_suspended.contains(&pane)
                && !self.output_refresh_pending
            {
                self.recapture_in_sync(pane, &mut out);
            }
        }
        out
    }

    /// Restart a seeded pane's model copy from a fresh capture, whose reply
    /// becomes its seed, while subscribers keep receiving its output.
    pub(super) fn recapture_in_sync(&mut self, pane: PaneId, out: &mut Vec<String>) {
        if let Some(state) = self.model.panes.get_mut(&pane) {
            state.content = PaneContent::default();
            state.cursor = None;
        }
        self.seeded.remove(&pane);
        self.recapturing.insert(pane);
        self.push_capture(out, pane);
    }

    /// Seed (or re-seed) is complete: structure listed, every known
    /// pane's capture landed, nothing in flight.
    pub fn seed_complete(&self) -> bool {
        self.queue.in_flight() == 0
            && self.capture_pending.is_empty()
            && self
                .model
                .panes
                .keys()
                .all(|pane| !self.pane_output_wanted(*pane) || self.seeded.contains(pane))
    }

    /// Begin the attach/seed sequence; write the returned lines in
    /// order. Also the reconnect entry point via [`Self::reset`]. Every
    /// seed subscribes each pane's title and program
    /// ([`PANE_COMMAND_SUBSCRIPTION`](super::PANE_COMMAND_SUBSCRIPTION)) and captures its input modes.
    pub fn start_seed(&mut self) -> Vec<String> {
        let mut out = Vec::new();
        // Session identity is fetched, not inferred from the
        // attach-time %session-changed: a re-seed must rebuild the
        // FULL model from scratch (reconnect determinism).
        self.push(
            &mut out,
            "display-message -p '#{session_id}\t#{pid}\t#{start_time}\t#{session_created}\t#{session_name}'".to_string(),
            Tag::SessionInfo,
        );
        self.push_structure_refresh(&mut out);
        for (name, format) in PANE_SUBSCRIPTIONS {
            out.extend(
                self.subscribe(name, Some("%*"), format)
                    .expect("static subscription arguments are valid"),
            );
        }
        out
    }

    /// Forget everything (reconnect: the old connection's state and
    /// replies are stale). Follow with [`Self::start_seed`].
    pub fn reset(&mut self) {
        self.model = SessionModel::default();
        self.queue.clear();
        self.seeded.clear();
        self.capture_pending.clear();
        self.recapturing.clear();
        self.recapture_again.clear();
        self.respawn_resync.clear();
        self.capture_modes.clear();
        self.passthrough.clear();
        self.issues.clear();
        self.changes.clear();
        self.window_replies.clear();
        self.session_replies.clear();
        self.divider_preflights.clear();
        self.output_windows = None;
        self.skipped_windows.clear();
        self.output_suspended.clear();
        self.output_idle = false;
        self.output_refresh_pending = false;
        self.output_error = None;
    }

    pub(super) fn push_structure_refresh(&mut self, out: &mut Vec<String>) {
        if self.output_idle {
            return;
        }
        self.push_structure_refresh_now(out);
    }

    pub(super) fn push_structure_refresh_now(&mut self, out: &mut Vec<String>) {
        // Literal tabs as separators, name LAST so any tab-bearing
        // name stays parseable via splitn. The program has no tab.
        self.push(out, LIST_WINDOWS.into(), Tag::ListWindows);
        self.push(
            out,
            format!(
                "list-panes -s -F '#{{pane_id}}\t#{{window_id}}\t{PANE_COMMAND_FORMAT}\t{PANE_TITLE_FORMAT}'"
            ),
            Tag::ListPanes,
        );
    }

    /// An overflowed or respawned pane's capture failed: the model has no copy of it, so
    /// subscribers must take a snapshot (which surfaces the failure).
    pub(super) fn abandon_recapture(&mut self, pane: PaneId) {
        let resync = self.recapturing.remove(&pane) | self.respawn_resync.remove(&pane);
        if resync && self.pane_output_wanted(pane) {
            self.changes.push(ModelChange::ResyncRequired { pane });
        }
    }

    /// Discards stale pre-respawn state when `#{pane_pid}` changes on an existing pane,
    /// re-captures its fresh screen and input modes (deferring via `recapture_again` if an
    /// older capture is still in flight), and schedules a subscriber resync once that fresh
    /// capture lands.
    pub(super) fn on_pane_respawned(&mut self, pane: PaneId, out: &mut Vec<String>) {
        if let Some(state) = self.model.panes.get_mut(&pane) {
            state.content = PaneContent::default();
            state.mouse_mode = None;
            state.cursor = None;
            state.bracketed_paste = None;
            state.last_input = None;
        }
        self.seeded.remove(&pane);
        self.passthrough.remove(&pane);
        self.recapturing.remove(&pane);
        if self.capture_pending.contains(&pane) {
            self.recapture_again.insert(pane);
        } else {
            self.push_capture(out, pane);
        }
        // Emit ResyncRequired when the post-respawn capture finishes (or fails), not on the
        // subscription line itself: marking a subscriber lagged immediately would drop same-tick
        // PaneMetadata updates (such as the respawned pane's title) that follow in the same read.
        if self.capture_pending.contains(&pane) && self.pane_output_wanted(pane) {
            self.respawn_resync.insert(pane);
        }
    }

    pub(super) fn push_capture(&mut self, out: &mut Vec<String>, pane: PaneId) {
        if !self.pane_output_wanted(pane)
            || self.output_suspended.contains(&pane)
            || self.output_refresh_pending
            || self.seeded.contains(&pane)
            || !self.capture_pending.insert(pane)
        {
            return;
        }
        self.capture_modes.remove(&pane);
        let capture = format!("capture-pane -p -e -J -S -{} -t %{}", self.depth, pane.0);
        let modes = format!(
            "display-message -p -t %{} '#{{mouse_standard_flag}}\t#{{mouse_button_flag}}\t#{{mouse_all_flag}}\t#{{mouse_sgr_flag}}\t#{{mouse_utf8_flag}}\t#{{cursor_x}}\t#{{cursor_y}}\t#{{cursor_flag}}\t#{{keypad_cursor_flag}}\t#{{keypad_flag}}\t#{{bracket_paste_flag}}\t#{{cursor_shape}}\t#{{cursor_blinking}}'",
            pane.0
        );
        out.push(
            self.queue
                .send_pair(&modes, Tag::InputModes(pane), &capture, Tag::Capture(pane))
                .expect("static query and capture form one synchronous command list"),
        );
    }
}
