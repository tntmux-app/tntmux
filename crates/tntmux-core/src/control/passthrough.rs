//! tmux passthrough filtering for pane output.
//!
//! Control mode forwards a pane's raw bytes. A program inside tmux wraps a
//! sequence meant for the outer terminal as `ESC P tmux; <payload> ESC \`,
//! doubling every ESC in the payload. Codex's `/copy` sends its OSC 52 copy
//! this way, as the Codex copy recordings in
//! `android/programs/src/test/resources/programs/codex/` show. A renderer that
//! doesn't know the wrapper cancels the DCS at the inner `ESC ]` and prints
//! the rest as text.
//!
//! tmux never applies a payload to the pane, and neither does this filter. It
//! unwraps only an OSC 52 copy, for the app's remote-copy rule, up to the
//! copy's own BEL or ST. It drops every other payload, and anything after the
//! copy in the same wrapper, and passes all other bytes through unchanged.
//! Inside a payload, ESC ESC is an ESC and ESC `\` ends it. A well-formed
//! payload has no other ESC, so a lone one, from a program killed mid-payload
//! that is now printing again, abandons the wrapper and is rendered: tmux
//! recovers with a timer instead, and output must never vanish. Like tmux,
//! the filter discards a payload over tmux's 1 MiB input limit to its end. A
//! copy that exceeds the limit, or is abandoned, is cancelled with CAN and
//! never delivered. Payloads stream, so the filter only ever holds a partial
//! wrapper prefix or copy introducer.
//!
//! The control model keeps one filter for each pane, runs it on the pane's
//! live output before the output enters the model or reaches the app, and
//! restarts it with each seed. The app filters the output again before
//! emulation, with `TmuxPassthrough`
//! (`android/core/input/src/main/kotlin/com/tntmux/core/input/TmuxPassthrough.kt`).
//! That filter is also the only one that the program recordings pass through
//! in the app's replay test. It reads tmux's rules differently from this one:
//! - ESC followed by any byte but `\` is that byte, as tmux's own parser reads
//!   it, so a lone ESC never abandons the envelope.
//! - It buffers each envelope whole, and gives up on an unfinished one 30
//!   seconds after it began.
//! - It passes a copy on only when the envelope holds exactly one OSC 52, and
//!   then only the copy's printable ASCII, ended by BEL.
//! - It drops an oversized envelope whole, where this filter cancels a copy
//!   in progress with CAN.

const ESC: u8 = 0x1b;
const PREFIX: &[u8] = b"\x1bPtmux;";
const COPY: &[u8] = b"\x1b]52;";
/// tmux's input buffer limit: the rest of a longer payload is discarded.
const MAX_PAYLOAD: usize = 1024 * 1024;
/// Cancels an unfinished OSC string in the renderer, so a cut copy is never delivered.
const CAN: u8 = 0x18;
const BEL: u8 = 0x07;

#[derive(Debug, Default, Clone, Copy, PartialEq, Eq)]
enum State {
    #[default]
    Normal,
    /// The first `n` bytes of [`PREFIX`] are held, undecided.
    Prefix(usize),
    Payload,
    /// A payload ESC: ESC is a literal ESC, `\` ends the wrapper.
    PayloadEscape,
}

/// Per-pane streaming state; reset whenever the pane's output restarts.
#[derive(Debug, Default, Clone, PartialEq, Eq)]
pub struct PassthroughUnwrap {
    state: State,
    /// The payload's start while it may still be a copy, ESCs un-doubled.
    head: Vec<u8>,
    /// Whether the payload is a forwarded copy; `None` until [`COPY`] decides.
    copy: Option<bool>,
    payload: usize,
    /// The last forwarded copy byte, to find its ST.
    last: u8,
}

impl PassthroughUnwrap {
    /// Returns the bytes to render for this chunk. A trailing partial prefix
    /// is held until the next chunk decides it.
    pub fn feed(&mut self, input: &[u8]) -> Vec<u8> {
        let mut out = Vec::with_capacity(input.len());
        for &byte in input {
            self.byte(byte, &mut out);
        }
        out
    }

    fn byte(&mut self, byte: u8, out: &mut Vec<u8>) {
        match self.state {
            State::Normal if byte == ESC => self.state = State::Prefix(1),
            State::Normal => out.push(byte),
            State::Prefix(held) if byte == PREFIX[held] => {
                self.state = if held + 1 == PREFIX.len() {
                    State::Payload
                } else {
                    State::Prefix(held + 1)
                };
            }
            State::Prefix(held) => {
                // Not a wrapper: release what was held, then decide this byte afresh.
                out.extend_from_slice(&PREFIX[..held]);
                self.state = State::Normal;
                self.byte(byte, out);
            }
            State::Payload if byte == ESC => self.state = State::PayloadEscape,
            State::Payload => self.payload_byte(byte, out),
            State::PayloadEscape if byte == b'\\' => self.end(),
            State::PayloadEscape if byte == ESC => {
                self.state = State::Payload;
                self.payload_byte(ESC, out);
            }
            State::PayloadEscape => {
                self.abandon(out);
                self.byte(ESC, out);
                self.byte(byte, out);
            }
        }
    }

    fn payload_byte(&mut self, byte: u8, out: &mut Vec<u8>) {
        self.payload += 1;
        if self.payload > MAX_PAYLOAD && self.copy != Some(false) {
            self.cancel(out);
            self.copy = Some(false);
            self.head.clear();
        }
        match self.copy {
            Some(true) => {
                out.push(byte);
                // The copy is complete; the rest of the wrapper is not a copy.
                if byte == BEL || (self.last == ESC && byte == b'\\') {
                    self.copy = Some(false);
                }
                self.last = byte;
            }
            Some(false) => {}
            None => {
                self.head.push(byte);
                if !COPY.starts_with(&self.head) {
                    self.copy = Some(false);
                    self.head.clear();
                } else if self.head.len() == COPY.len() {
                    self.copy = Some(true);
                    self.last = byte;
                    out.append(&mut self.head);
                }
            }
        }
    }

    fn end(&mut self) {
        *self = Self::default();
    }

    /// Leaves an unterminated wrapper; a forwarded copy is cancelled, not completed.
    fn abandon(&mut self, out: &mut Vec<u8>) {
        self.cancel(out);
        self.end();
    }

    fn cancel(&mut self, out: &mut Vec<u8>) {
        if self.copy == Some(true) {
            out.push(CAN);
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn unwrap_split(input: &[u8], split: usize) -> Vec<u8> {
        let mut state = PassthroughUnwrap::default();
        let mut out = state.feed(&input[..split]);
        out.extend(state.feed(&input[split..]));
        out
    }

    #[test]
    fn wrapped_osc52_is_unwrapped_at_every_chunk_boundary() {
        let wrapped = b"before\x1bPtmux;\x1b\x1b]52;c;aGk=\x07\x1b\\after";
        let expected = b"before\x1b]52;c;aGk=\x07after".to_vec();
        for split in 0..=wrapped.len() {
            assert_eq!(unwrap_split(wrapped, split), expected, "split at {split}");
        }
        // Byte-at-a-time delivery holds at most a partial prefix or copy introducer.
        let mut state = PassthroughUnwrap::default();
        let bytewise: Vec<u8> = wrapped.iter().flat_map(|b| state.feed(&[*b])).collect();
        assert_eq!(bytewise, expected);
        assert_eq!(state, PassthroughUnwrap::default());
    }

    #[test]
    fn ordinary_sequences_and_other_dcs_strings_pass_through_unchanged() {
        for input in [
            b"\x1b[31mred\x1b[0m\x1b]8;;https://x\x1b\\x\x1b]8;;\x1b\\".as_slice(),
            b"\x1bP1$r0m\x1b\\",
            b"\x1bPtmu\x1b[A",
            b"\x1b\x1bPtmux",
            b"\x1bP",
        ] {
            for split in 0..=input.len() {
                let mut state = PassthroughUnwrap::default();
                let mut out = state.feed(&input[..split]);
                out.extend(state.feed(&input[split..]));
                // A trailing partial prefix is only held, never altered.
                if let State::Prefix(held) = state.state {
                    out.extend_from_slice(&PREFIX[..held]);
                }
                assert_eq!(out, input, "{input:?} split at {split}");
            }
        }
    }

    #[test]
    fn non_copy_payloads_are_dropped_and_broken_wrappers_never_hide_later_output() {
        let mut state = PassthroughUnwrap::default();
        // Anything else meant for the outer terminal never reaches the pane, as in tmux.
        assert_eq!(
            state.feed(b"a\x1bPtmux;\x1b\x1b[2J\x1b\x1b]0;title\x07\x1b\\b"),
            b"ab"
        );
        assert_eq!(state.feed(b"\x1bPtmux;\x1b\x1b]5\x1b\\c"), b"c");
        // A copy's doubled ESC is an ESC.
        assert_eq!(
            state.feed(b"\x1bPtmux;\x1b\x1b]52;c;aGk=\x1b\x1b\\\x1b\\d"),
            b"\x1b]52;c;aGk=\x1b\\d"
        );
        assert_eq!(state, PassthroughUnwrap::default());
        // Only the copy itself, up to its BEL or ST, leaves a wrapper; nothing after it does.
        assert_eq!(
            state.feed(b"\x1bPtmux;\x1b\x1b]52;c;aGk=\x07\x1b\x1b[2J\x1b\\e"),
            b"\x1b]52;c;aGk=\x07e"
        );
        assert_eq!(
            state.feed(b"\x1bPtmux;\x1b\x1b]52;c;aGk=\x1b\x1b\\\x1b\x1b]0;t\x07\x1b\\f"),
            b"\x1b]52;c;aGk=\x1b\\f"
        );
        // Neither a lone ESC nor an oversized remainder cancels a completed copy.
        assert_eq!(
            state.feed(b"\x1bPtmux;\x1b\x1b]52;c;aGk=\x07more"),
            b"\x1b]52;c;aGk=\x07"
        );
        assert!(state.feed(&vec![b'C'; MAX_PAYLOAD]).is_empty());
        assert_eq!(state.feed(b"\x1b[Kg"), b"\x1b[Kg");
        assert_eq!(state, PassthroughUnwrap::default());
        // A program killed mid-payload: its next output's ESC abandons the wrapper and is
        // rendered, so nothing after it vanishes; a cut copy is cancelled, never delivered.
        assert_eq!(state.feed(b"\x1bPtmux;image data"), b"");
        assert_eq!(state.feed(b"\x1b[1mprompt"), b"\x1b[1mprompt");
        assert_eq!(state.feed(b"\x1bPtmux;\x1b\x1b]52;c;abc"), b"\x1b]52;c;abc");
        assert_eq!(state.feed(b"\x1b[Kmore"), b"\x18\x1b[Kmore");
        assert_eq!(state, PassthroughUnwrap::default());
        // Like tmux, an oversized payload is discarded to its end; a copy is cancelled first.
        state.feed(b"\x1bPtmux;\x1b\x1b]52;c;");
        let out = state.feed(&vec![b'A'; MAX_PAYLOAD]);
        let forwarded = MAX_PAYLOAD - b"\x1b]52;c;".len();
        assert_eq!(out.len(), forwarded + 1);
        assert_eq!(out[forwarded], CAN);
        assert!(out[..forwarded].iter().all(|b| *b == b'A'));
        assert!(state.feed(b"more image data").is_empty());
        assert_eq!(state.feed(b"\x1b\\after"), b"after");
        state.feed(b"\x1bPtmux;");
        assert!(state.feed(&vec![b'B'; MAX_PAYLOAD + 1]).is_empty());
        assert_eq!(state.feed(b"\x1b[1mprompt"), b"\x1b[1mprompt");
        assert_eq!(state, PassthroughUnwrap::default());
    }
}
