use super::{SessionClient, Tag};
use crate::control::frame::PaneId;
use crate::control::input::{PASTE_END, encode_keys, encode_paste};
use std::time::Duration;

impl SessionClient {
    /// Send literal bytes to one pane through the same correlated
    /// command queue as seed and structure operations.
    ///
    /// With an `enter_gap` (a program plugin's, docs/program-plugins.md,
    /// "Where it plugs in"), a CR that follows a printable byte, this
    /// call's or the last one sent the pane, waits that long first, on the
    /// server: tmux's `run-shell -d` holds this client's commands (not its
    /// output), so the network can't close the gap as it can one kept by
    /// the phone.
    /// Codex, for one, takes a CR within 8 ms of text for a pasted newline.
    pub fn send_bytes(&mut self, pane: PaneId, bytes: &[u8], enter_gap: Duration) -> Vec<String> {
        let mut out = Vec::new();
        let mut last = self
            .model
            .panes
            .get(&pane)
            .and_then(|state| state.last_input);
        let mut start = 0;
        for (index, &byte) in bytes.iter().enumerate() {
            if byte == b'\r' && !enter_gap.is_zero() && last.is_some_and(printable) {
                for command in encode_keys(pane, &bytes[start..index]) {
                    self.push(&mut out, command, Tag::Input);
                }
                let millis = enter_gap.as_millis();
                let wait = format!("run-shell -d {}.{:03}", millis / 1000, millis % 1000);
                self.push(&mut out, wait, Tag::Input);
                start = index;
            }
            last = Some(byte);
        }
        for command in encode_keys(pane, &bytes[start..]) {
            self.push(&mut out, command, Tag::Input);
        }
        self.sent(pane, bytes);
        out
    }

    /// Send a bounded/chunked paste through the correlated queue.
    pub fn send_paste(&mut self, pane: PaneId, bytes: &[u8], bracketed: bool) -> Vec<String> {
        let mut out = Vec::new();
        for command in encode_paste(pane, bytes, bracketed) {
            self.push(&mut out, command, Tag::Input);
        }
        // A bracketed paste's last byte is its closing marker's.
        self.sent(
            pane,
            if bracketed && !bytes.is_empty() {
                PASTE_END
            } else {
                bytes
            },
        );
        out
    }

    /// Remembers the last byte sent `pane`, for the next call's gap before Enter.
    fn sent(&mut self, pane: PaneId, bytes: &[u8]) {
        if let (Some(&byte), Some(state)) = (bytes.last(), self.model.panes.get_mut(&pane)) {
            state.last_input = Some(byte);
        }
    }
}

/// Text, as a program reads it: not a C0 control or DEL (UTF-8's bytes count).
fn printable(byte: u8) -> bool {
    byte >= 0x20 && byte != 0x7f
}
