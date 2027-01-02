//! OSC 52 remote clipboard accumulation, size bounding, and replay suppression (ADR 0008).

use std::collections::VecDeque;

/// Maximum Unicode scalar values accepted per OSC 52 clipboard write (256 Ki-characters, ADR 0008).
pub const MAX_CLIPBOARD_CHARS: usize = 256 * 1024;
/// Maximum raw UTF-8 bytes buffered for one OSC 52 payload (`4 * MAX_CLIPBOARD_CHARS`).
const MAX_CLIPBOARD_BYTES: usize = MAX_CLIPBOARD_CHARS * 4;
/// Maximum completed clipboard writes buffered before draining.
const MAX_PENDING_WRITES: usize = 8;

/// Accumulates decoded OSC 52 selection fragments and enforces ADR 0008 gating.
#[derive(Debug, Default)]
pub struct Osc52Tracker {
    replaying: bool,
    active: bool,
    cancelled: bool,
    buf: Vec<u8>,
    pending: VecDeque<String>,
}

impl Osc52Tracker {
    /// Enables or turns off replay suppression (seed captures and replays must never copy).
    pub fn set_replaying(&mut self, replaying: bool) {
        self.replaying = replaying;
        if replaying {
            self.cancel_in_flight();
        }
    }

    /// Cancels any unfinished OSC 52 envelope and releases its buffer capacity.
    pub fn cancel_in_flight(&mut self) {
        self.active = false;
        self.cancelled = false;
        self.buf = Vec::new();
    }

    /// Clears both in-flight fragments and queued completed writes.
    pub fn clear_all(&mut self) {
        self.cancel_in_flight();
        self.pending.clear();
    }

    /// Feeds one decoded selection fragment from `libvterm`.
    pub fn on_fragment(&mut self, _mask: u32, data: &[u8], initial: bool, is_final: bool) {
        if self.replaying {
            return;
        }
        if initial {
            self.active = true;
            self.cancelled = false;
            self.buf.clear();
        }
        if !self.active {
            return;
        }
        if !self.cancelled {
            if self.buf.len().saturating_add(data.len()) > MAX_CLIPBOARD_BYTES {
                self.cancelled = true;
                self.buf = Vec::new();
            } else {
                self.buf.extend_from_slice(data);
            }
        }
        if is_final {
            let cancelled = self.cancelled;
            let bytes = std::mem::take(&mut self.buf);
            self.active = false;
            self.cancelled = false;
            if cancelled || bytes.is_empty() {
                return;
            }
            if let Ok(text) = String::from_utf8(bytes)
                && !text.is_empty()
                && text.chars().count() <= MAX_CLIPBOARD_CHARS
            {
                if self.pending.len() >= MAX_PENDING_WRITES {
                    self.pending.pop_front();
                }
                self.pending.push_back(text);
            }
        }
    }

    /// Drains all completed live clipboard writes in arrival order.
    pub fn take_writes(&mut self) -> Vec<String> {
        self.pending.drain(..).collect()
    }
}
