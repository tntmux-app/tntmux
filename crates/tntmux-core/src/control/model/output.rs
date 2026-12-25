use super::subscriptions::{PANE_COMMAND_FORMAT, PANE_SUBSCRIPTIONS};
use super::{ModelChange, SessionClient, Tag};
use crate::control::frame::{PaneId, WindowId};
use crate::failure::ControlFailure;
use std::collections::BTreeSet;

impl SessionClient {
    /// Enable flow control: tmux pauses a pane (`%pause`) once this
    /// client falls `pause_after_secs` behind accepting its output, and
    /// output switches to `%extended-output` (carrying its buffered
    /// age). Resume via [`Self::continue_pane`].
    ///
    /// tmux 3.6 caveat (root-caused against its source): when the
    /// pause decision happens inside tmux's own write callback, the
    /// `%pause` line can be stored behind an empty output queue with
    /// the write event off, and is then not delivered until the
    /// next line written to this client, indefinitely later. If a
    /// previously chatty pane goes silent right after the consumer
    /// drains a large backlog, send any cheap command (re-issuing
    /// this one is idempotent): its reply forces the flush.
    pub fn enable_flow_control(&mut self, pause_after_secs: u32) -> Vec<String> {
        let mut out = Vec::new();
        self.push(
            &mut out,
            format!("refresh-client -f pause-after={pause_after_secs}"),
            Tag::Flow,
        );
        out
    }

    /// Resume a paused pane. tmux DISCARDS a paused pane's output for
    /// this client, so resuming re-seeds the pane from a fresh
    /// capture. Resume policy (when to call this) stays with the
    /// caller; auto-resuming would defeat flow control.
    ///
    /// The argument is quoted: a bare `%0:continue` is a tmux command
    /// parse error (verified on 3.6).
    pub fn continue_pane(&mut self, pane: PaneId) -> Vec<String> {
        if !self.pane_output_wanted(pane) {
            return Vec::new();
        }
        let mut out = Vec::new();
        self.push(
            &mut out,
            format!("refresh-client -A '%{}:continue'", pane.0),
            Tag::Resume(pane),
        );
        self.capture_after_continue(&mut out, pane);
        out
    }

    /// Capture a fresh screen of a flow-control-paused `pane` without resuming live `%output`
    /// (no `:continue`, no resize, no `ResyncRequired`). Returns an empty command list when the
    /// pane is not wanted, is locally suspended, is mid-refresh, already has a capture in flight,
    /// or is not flow-control-paused.
    pub fn refresh_paused_pane(&mut self, pane: PaneId) -> Vec<String> {
        if !self.pane_output_wanted(pane)
            || self.output_suspended.contains(&pane)
            || self.output_refresh_pending
            || self.capture_pending.contains(&pane)
            || !self
                .model
                .panes
                .get(&pane)
                .is_some_and(|state| state.paused)
        {
            return Vec::new();
        }
        let mut out = Vec::new();
        self.seeded.remove(&pane);
        self.passthrough.remove(&pane);
        self.push_capture(&mut out, pane);
        out
    }

    /// Exit any active tmux modes on `pane` (`copy-mode -q`) and immediately query its updated
    /// program/mode state so the UI clears its tmux-mode banner in one round-trip.
    pub fn exit_pane_mode(&mut self, pane: PaneId) -> Vec<String> {
        if !self.model.panes.contains_key(&pane) {
            return Vec::new();
        }
        let mut out = Vec::new();
        self.push(
            &mut out,
            format!("copy-mode -q -t %{}", pane.0),
            Tag::ExitMode,
        );
        self.push(
            &mut out,
            format!("display-message -p -t %{} '{PANE_COMMAND_FORMAT}'", pane.0),
            Tag::PaneCommand(pane),
        );
        out
    }

    /// tmux runs a batch in order, so a capture sent right after a continue
    /// sees everything up to it, and output in between is pre-seed (dropped):
    /// the fresh screen costs no second round trip after the continue's reply.
    fn capture_after_continue(&mut self, out: &mut Vec<String>, pane: PaneId) {
        self.seeded.remove(&pane);
        self.passthrough.remove(&pane);
        self.push_capture(out, pane);
    }

    /// Reconcile the union of visible lease windows without detaching or
    /// affecting window sizing. `pause`, unlike `off`, never asks tmux to
    /// stop reading a remote process. A resumed pane is authoritative only
    /// after its continue acknowledgement and fresh capture have arrived.
    pub fn set_output_windows(&mut self, windows: Option<BTreeSet<WindowId>>) -> Vec<String> {
        self.output_windows = windows;
        let mut out = Vec::new();
        if self.output_error.take().is_some() {
            // Reapply the complete policy after a rejected command.
            self.output_idle = true;
            self.output_refresh_pending = false;
            // Force a confirmed flag/subscription update even if still idle.
            if self.output_windows_idle() {
                self.output_idle = false;
                self.output_suspended.clear();
            } else {
                // The refresh's `!no-output` resets tmux's per-pane state, which
                // strands queued output on tmux 3.2a–3.6 just as `no-output` does
                // (see `reconcile_output`), and tmux may still be streaming here.
                // So every pane pauses first; the refresh continues the shown ones.
                self.output_suspended.clear();
                for pane in self.model.panes.keys().copied().collect::<Vec<_>>() {
                    self.output_suspended.insert(pane);
                    self.seeded.remove(&pane);
                    self.passthrough.remove(&pane);
                    self.push(
                        &mut out,
                        format!("refresh-client -A '%{}:pause'", pane.0),
                        Tag::OutputPause(pane),
                    );
                }
            }
        }
        self.reconcile_output(&mut out);
        out
    }

    pub fn output_error(&self) -> Option<&ControlFailure> {
        self.output_error.as_ref()
    }

    /// Pause the panes of `windows` while their viewers skip a flood ahead
    /// (they replace the output with fresh captures anyway), and continue and
    /// re-capture the panes of windows that leave the set.
    pub fn set_skipped_windows(&mut self, windows: BTreeSet<WindowId>) -> Vec<String> {
        let mut out = Vec::new();
        if windows != self.skipped_windows {
            self.skipped_windows = windows;
            self.reconcile_output(&mut out);
        }
        out
    }

    pub(super) fn pane_output_wanted(&self, pane: PaneId) -> bool {
        let state = self.model.panes.get(&pane);
        let window = state.map(|pane| pane.window);
        // A pane tmux's flow control paused (not the client's own pause) stays for the user's
        // Continue: ending a skip must not resume it.
        let flow_paused =
            state.is_some_and(|state| state.paused) && !self.output_suspended.contains(&pane);
        if window.is_some_and(|window| self.skipped_windows.contains(&window)) && !flow_paused {
            return false;
        }
        self.output_windows
            .as_ref()
            .is_none_or(|windows| window.is_some_and(|window| windows.contains(&window)))
    }

    /// No window this client shows exists, so it can go fully quiet.
    pub(super) fn output_windows_idle(&self) -> bool {
        self.output_windows.as_ref().is_some_and(|windows| {
            !self
                .model
                .windows
                .keys()
                .any(|window| windows.contains(window))
        })
    }

    pub(super) fn reconcile_output(&mut self, out: &mut Vec<String>) {
        let idle = self.output_windows_idle();
        let going_idle = idle && !self.output_idle;
        if !idle && self.output_idle && !self.output_refresh_pending {
            // Background topology notifications need no queries. Refresh once
            // on wake, while no-output still protects newly created panes.
            self.output_refresh_pending = true;
            self.push_structure_refresh_now(out);
            return;
        }
        self.output_suspended
            .retain(|pane| self.model.panes.contains_key(pane));
        for pane in self.model.panes.keys().copied().collect::<Vec<_>>() {
            if !self.pane_output_wanted(pane) {
                if self.output_suspended.insert(pane) {
                    self.seeded.remove(&pane);
                    self.passthrough.remove(&pane);
                    self.push(
                        out,
                        format!("refresh-client -A '%{}:pause'", pane.0),
                        Tag::OutputPause(pane),
                    );
                }
            } else if !self.output_refresh_pending && self.output_suspended.remove(&pane) {
                self.push(
                    out,
                    format!("refresh-client -A '%{}:continue'", pane.0),
                    Tag::OutputResume(pane),
                );
                self.capture_after_continue(out, pane);
            }
        }
        if going_idle {
            // After the pauses: on tmux 3.2a–3.6 setting `no-output` frees the
            // client's per-pane state but leaves any output it had queued in
            // the client's write queue, which then blocks every later line for
            // good (replies included). A pause drops a pane's queued output, so
            // pausing every known pane first leaves nothing of theirs to strand.
            // A pane the model doesn't know yet can still strand some: the
            // session actor's overdue-reply watchdog ends that session for a
            // reattach.
            self.output_idle = true;
            self.push(out, "refresh-client -f no-output".into(), Tag::OutputFlag);
            for (name, _) in PANE_SUBSCRIPTIONS {
                self.push(out, format!("refresh-client -B {name}"), Tag::OutputFlag);
            }
        }
    }

    /// A pane resumed (this client's `-A continue` reply, or another
    /// client's standalone `%continue`). tmux discarded the pane's output
    /// while it was paused, so the content is stale: re-seed from a
    /// fresh capture (output racing ahead of the capture reply is
    /// dropped by the pre-seed rule, as during attach). Unknown panes
    /// (removed in a race) are ignored; both paths may fire for one
    /// resume and `push_capture`'s pending guard keeps it to one capture.
    pub(super) fn resume_pane(&mut self, pane: PaneId, out: &mut Vec<String>) {
        if !self.pane_output_wanted(pane) {
            return;
        }
        if let Some(state) = self.model.panes.get_mut(&pane) {
            let was_paused = state.paused;
            state.paused = false;
            self.seeded.remove(&pane);
            self.passthrough.remove(&pane);
            self.push_capture(out, pane);
            if was_paused {
                self.changes.push(ModelChange::PaneContinued { pane });
            }
            // tmux discarded output while this control client was paused.
            // The capture reply replaces the pane's retained baseline,
            // so every event consumer must reconcile against a new snapshot
            // even when the continue came from another client.
            self.changes.push(ModelChange::ResyncRequired { pane });
        }
    }
}
