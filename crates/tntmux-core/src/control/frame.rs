//! Incremental framing parser for the `tmux -C` output stream.
//!
//! Byte-oriented and line-based: `\n` terminates a line; the transport
//! has no pty, so no `\r\n` translation happens anywhere, and a `\r`
//! byte is data. Partial lines buffer across [`FrameParser::feed`]
//! calls, so the caller can hand over whatever chunk sizes the network
//! produced.
//!
//! The parser never fails as a whole: a line that claims a shape and
//! breaks it becomes [`Event::Malformed`] and the parser resyncs on the
//! next line; a well-formed `%name` the parser doesn't recognize becomes
//! [`Event::Unknown`] (tmux adds notifications across versions, so this
//! is forward-compatible, not an error).
//!
//! `%output` payloads are octal-escaped by tmux (VIS_OCTAL, verified
//! against tmux 3.6: `\015`, `\033`, and backslash itself as `\134`);
//! [`unescape_octal`] restores raw bytes before they reach a terminal
//! model. Anything else after a backslash is malformed: silently
//! guessing would corrupt a terminal stream.

/// A tmux pane id (`%0`).
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash, PartialOrd, Ord)]
pub struct PaneId(pub u64);

/// A tmux window id (`@0`).
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash, PartialOrd, Ord)]
pub struct WindowId(pub u64);

/// A tmux session id (`$0`).
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash, PartialOrd, Ord)]
pub struct SessionId(pub u64);

/// One paired `%begin … %end`/`%error` command reply.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Reply {
    pub time: u64,
    pub num: u64,
    pub flags: u64,
    /// Body lines, verbatim bytes, without their trailing newline.
    pub body: Vec<Vec<u8>>,
    /// Closed by `%error` instead of `%end`.
    pub error: bool,
}

/// Everything the stream can produce (docs/control-mode.md, "Framing").
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum Event {
    Reply(Reply),
    /// `%output %pane data`, with `data` already octal-unescaped.
    Output {
        pane: PaneId,
        data: Vec<u8>,
    },
    /// `%extended-output %pane age … : data` (flow control).
    ExtendedOutput {
        pane: PaneId,
        age_ms: u64,
        paused: bool,
        data: Vec<u8>,
    },
    LayoutChange {
        window: WindowId,
        layout: String,
        visible_layout: Option<String>,
        flags: Option<String>,
    },
    WindowAdd {
        window: WindowId,
    },
    WindowClose {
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
    /// `%session-renamed $id name`. The id is present on every supported
    /// tmux (verified 3.6; the man page's id-less form is stale).
    SessionRenamed {
        session: SessionId,
        name: Vec<u8>,
    },
    SessionWindowChanged {
        session: SessionId,
        window: WindowId,
    },
    Pause {
        pane: PaneId,
    },
    Continue {
        pane: PaneId,
    },
    /// `%subscription-changed name … : value`. The id fields between
    /// the name and the `:` vary by subscription scope; kept raw.
    SubscriptionChanged {
        name: String,
        args: Vec<String>,
        value: Vec<u8>,
    },
    Exit {
        reason: Option<Vec<u8>>,
    },
    /// A `%name` the parser doesn't know. Forward-compatible: not an error.
    Unknown {
        line: Vec<u8>,
    },
    /// A line that claims a shape and breaks it. The parser resyncs on
    /// the next line.
    Malformed {
        line: Vec<u8>,
        why: &'static str,
    },
}

/// What a received control-mode line was, for the energy counters
/// (docs/energy.md, "Notifications while dormant"). Every line,
/// including reply bodies and the untyped notifications
/// [`Event::Unknown`] carries, has exactly one kind.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum NotificationKind {
    /// `%begin`/`%end`/`%error` and everything between: a command reply.
    Reply,
    Output,
    ExtendedOutput,
    LayoutChange,
    WindowAdd,
    WindowClose,
    WindowRenamed,
    WindowPaneChanged,
    /// `%unlinked-window-add`/`-close`/`-renamed`.
    UnlinkedWindow,
    SessionChanged,
    SessionRenamed,
    SessionWindowChanged,
    SessionsChanged,
    ClientSessionChanged,
    ClientDetached,
    /// `%paste-buffer-changed`/`-deleted`.
    PasteBuffer,
    Pause,
    Continue,
    SubscriptionChanged,
    Exit,
    /// Any other `%name`, such as `%message` or a newer tmux's notification.
    Other,
    /// Not a `%` line, a stray `%end`, or an over-cap line.
    Malformed,
}

impl NotificationKind {
    pub const COUNT: usize = 22;
    pub const ALL: [NotificationKind; Self::COUNT] = [
        Self::Reply,
        Self::Output,
        Self::ExtendedOutput,
        Self::LayoutChange,
        Self::WindowAdd,
        Self::WindowClose,
        Self::WindowRenamed,
        Self::WindowPaneChanged,
        Self::UnlinkedWindow,
        Self::SessionChanged,
        Self::SessionRenamed,
        Self::SessionWindowChanged,
        Self::SessionsChanged,
        Self::ClientSessionChanged,
        Self::ClientDetached,
        Self::PasteBuffer,
        Self::Pause,
        Self::Continue,
        Self::SubscriptionChanged,
        Self::Exit,
        Self::Other,
        Self::Malformed,
    ];

    /// Stable readout name.
    pub fn name(self) -> &'static str {
        match self {
            Self::Reply => "reply",
            Self::Output => "output",
            Self::ExtendedOutput => "extended-output",
            Self::LayoutChange => "layout-change",
            Self::WindowAdd => "window-add",
            Self::WindowClose => "window-close",
            Self::WindowRenamed => "window-renamed",
            Self::WindowPaneChanged => "window-pane-changed",
            Self::UnlinkedWindow => "unlinked-window",
            Self::SessionChanged => "session-changed",
            Self::SessionRenamed => "session-renamed",
            Self::SessionWindowChanged => "session-window-changed",
            Self::SessionsChanged => "sessions-changed",
            Self::ClientSessionChanged => "client-session-changed",
            Self::ClientDetached => "client-detached",
            Self::PasteBuffer => "paste-buffer",
            Self::Pause => "pause",
            Self::Continue => "continue",
            Self::SubscriptionChanged => "subscription-changed",
            Self::Exit => "exit",
            Self::Other => "other",
            Self::Malformed => "malformed",
        }
    }

    fn of_name(name: &[u8]) -> Self {
        match name {
            b"%begin" => Self::Reply,
            b"%output" => Self::Output,
            b"%extended-output" => Self::ExtendedOutput,
            b"%layout-change" => Self::LayoutChange,
            b"%window-add" => Self::WindowAdd,
            b"%window-close" => Self::WindowClose,
            b"%window-renamed" => Self::WindowRenamed,
            b"%window-pane-changed" => Self::WindowPaneChanged,
            b"%unlinked-window-add" | b"%unlinked-window-close" | b"%unlinked-window-renamed" => {
                Self::UnlinkedWindow
            }
            b"%session-changed" => Self::SessionChanged,
            b"%session-renamed" => Self::SessionRenamed,
            b"%session-window-changed" => Self::SessionWindowChanged,
            b"%sessions-changed" => Self::SessionsChanged,
            b"%client-session-changed" => Self::ClientSessionChanged,
            b"%client-detached" => Self::ClientDetached,
            b"%paste-buffer-changed" | b"%paste-buffer-deleted" => Self::PasteBuffer,
            b"%pause" => Self::Pause,
            b"%continue" => Self::Continue,
            b"%subscription-changed" => Self::SubscriptionChanged,
            b"%exit" => Self::Exit,
            b"%end" | b"%error" => Self::Malformed,
            _ => Self::Other,
        }
    }
}

/// Lines and wire bytes (newlines included) per [`NotificationKind`]
/// since the last [`FrameParser::take_tally`]. Fixed size, no allocation.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct LineTally {
    pub lines: [u32; NotificationKind::COUNT],
    pub bytes: [u64; NotificationKind::COUNT],
}

impl Default for LineTally {
    fn default() -> Self {
        Self {
            lines: [0; NotificationKind::COUNT],
            bytes: [0; NotificationKind::COUNT],
        }
    }
}

impl LineTally {
    fn add(&mut self, kind: NotificationKind, lines: u32, bytes: usize) {
        let index = kind as usize;
        self.lines[index] = self.lines[index].saturating_add(lines);
        self.bytes[index] = self.bytes[index].saturating_add(bytes as u64);
    }

    pub fn is_empty(&self) -> bool {
        self.bytes.iter().all(|bytes| *bytes == 0)
    }
}

/// Bound on a single line; tmux's own lines are far smaller, so an
/// over-cap line means a broken or hostile stream. The over-cap data is
/// dropped (one `Malformed` per incident) and parsing resumes at the
/// next newline.
pub const MAX_LINE: usize = 1 << 20;

/// How much of an offending line a `Malformed` event carries: enough
/// to diagnose, bounded so a hostile stream can't make events huge.
const MALFORMED_KEEP: usize = 256;

#[derive(Debug)]
struct OpenBlock {
    time: u64,
    num: u64,
    flags: u64,
    body: Vec<Vec<u8>>,
}

/// Incremental parser; feed it byte chunks, get events out.
#[derive(Debug, Default)]
pub struct FrameParser {
    buf: Vec<u8>,
    /// Discarding an over-cap line until its newline shows up.
    dropping: bool,
    open: Option<OpenBlock>,
    tally: LineTally,
}

impl FrameParser {
    pub fn new() -> Self {
        Self::default()
    }

    /// What the lines completed since the last call were.
    pub fn take_tally(&mut self) -> LineTally {
        std::mem::take(&mut self.tally)
    }

    /// Consume a chunk, return every event completed by it.
    pub fn feed(&mut self, bytes: &[u8]) -> Vec<Event> {
        let mut out = Vec::new();
        let mut rest = bytes;
        while let Some(nl) = rest.iter().position(|&b| b == b'\n') {
            let (head, tail) = rest.split_at(nl);
            rest = &tail[1..];
            if self.dropping {
                self.dropping = false;
                self.tally
                    .add(NotificationKind::Malformed, 0, head.len() + 1);
                continue;
            }
            if self.buf.is_empty() {
                self.counted_line(head, 1, &mut out);
            } else {
                let mut line = std::mem::take(&mut self.buf);
                line.extend_from_slice(head);
                self.counted_line(&line, 1, &mut out);
            }
        }
        if self.dropping {
            self.tally.add(NotificationKind::Malformed, 0, rest.len());
            return out;
        }
        if self.buf.len() + rest.len() > MAX_LINE {
            self.tally
                .add(NotificationKind::Malformed, 1, self.buf.len() + rest.len());
            let mut line = std::mem::take(&mut self.buf);
            line.extend_from_slice(
                &rest[..MALFORMED_KEEP.saturating_sub(line.len()).min(rest.len())],
            );
            out.push(malformed(&line, "line exceeds MAX_LINE"));
            self.dropping = true;
        } else {
            self.buf.extend_from_slice(rest);
        }
        out
    }

    /// Signal end of stream: a pending partial line is parsed as if
    /// newline-terminated (streams can end mid-`kill-server`), and an
    /// unclosed `%begin` block surfaces as `Malformed`.
    pub fn finish(&mut self) -> Vec<Event> {
        let mut out = Vec::new();
        if self.dropping {
            self.dropping = false;
            self.buf.clear();
        } else if !self.buf.is_empty() {
            let line = std::mem::take(&mut self.buf);
            self.counted_line(&line, 0, &mut out);
        }
        if let Some(block) = self.open.take() {
            let head = format!("%begin {} {} {}", block.time, block.num, block.flags);
            out.push(malformed(head.as_bytes(), "eof inside a %begin block"));
        }
        out
    }

    /// Tally a complete line (plus its `newline` bytes) before parsing it.
    fn counted_line(&mut self, line: &[u8], newline: usize, out: &mut Vec<Event>) {
        let in_reply = self.open.is_some();
        let mut kind = if in_reply {
            NotificationKind::Reply
        } else if line.first() == Some(&b'%') {
            NotificationKind::of_name(Toks::new(line).next().unwrap_or_default())
        } else {
            NotificationKind::Malformed
        };
        self.line(line, out);
        // A `%begin` that opened no block was malformed.
        if kind == NotificationKind::Reply && !in_reply && self.open.is_none() {
            kind = NotificationKind::Malformed;
        }
        self.tally.add(kind, 1, line.len() + newline);
    }

    fn line(&mut self, line: &[u8], out: &mut Vec<Event>) {
        if let Some(block) = &mut self.open {
            // Inside a reply, everything except the matching terminator is
            // body, since command output is verbatim by definition.
            if let Some((is_error, time, num, flags)) = parse_block_end(line)
                && time == block.time
                && num == block.num
            {
                let block = self.open.take().expect("checked above");
                let _ = flags;
                out.push(Event::Reply(Reply {
                    time: block.time,
                    num: block.num,
                    flags: block.flags,
                    body: block.body,
                    error: is_error,
                }));
                return;
            }
            block.body.push(line.to_vec());
            return;
        }
        if let Some(event) = self.notification(line) {
            out.push(event);
        }
    }

    /// Parse a line outside any reply block. Returns `None` only for a
    /// well-formed `%begin`, which opens a block and emits its `Reply`
    /// when the matching `%end`/`%error` closes it.
    fn notification(&mut self, line: &[u8]) -> Option<Event> {
        if line.first() != Some(&b'%') {
            return Some(malformed(line, "expected a %-line outside a reply block"));
        }
        let mut toks = Toks::new(line);
        let name = toks.next().expect("line starts with %");
        Some(match name {
            b"%begin" => {
                let (Some(time), Some(num), Some(flags)) =
                    (toks.number(), toks.number(), toks.number())
                else {
                    return Some(malformed(line, "%begin needs numeric time/num/flags"));
                };
                self.open = Some(OpenBlock {
                    time,
                    num,
                    flags,
                    body: Vec::new(),
                });
                return None;
            }
            b"%end" | b"%error" => malformed(line, "%end/%error without an open %begin"),
            b"%output" => {
                let Some(pane) = toks.id(b'%') else {
                    return Some(malformed(line, "%output needs a %pane id"));
                };
                match unescape_octal(toks.rest()) {
                    Ok(data) => Event::Output {
                        pane: PaneId(pane),
                        data,
                    },
                    Err(why) => malformed(line, why),
                }
            }
            b"%extended-output" => {
                let (Some(pane), Some(age_ms)) = (toks.id(b'%'), toks.number()) else {
                    return Some(malformed(line, "%extended-output needs %pane and age"));
                };
                // Variable middle tokens end at the ` : ` separator;
                // the first one (when present) is the pause flag.
                let mut paused = false;
                let mut first = true;
                loop {
                    match toks.next() {
                        Some(b":") => break,
                        Some(tok) => {
                            if first {
                                paused = tok == b"1";
                                first = false;
                            }
                        }
                        None => {
                            return Some(malformed(
                                line,
                                "%extended-output has no ' : ' separator",
                            ));
                        }
                    }
                }
                match unescape_octal(toks.rest()) {
                    Ok(data) => Event::ExtendedOutput {
                        pane: PaneId(pane),
                        age_ms,
                        paused,
                        data,
                    },
                    Err(why) => malformed(line, why),
                }
            }
            b"%layout-change" => {
                let (Some(window), Some(layout)) = (toks.id(b'@'), toks.utf8()) else {
                    return Some(malformed(line, "%layout-change needs @window and a layout"));
                };
                Event::LayoutChange {
                    window: WindowId(window),
                    layout,
                    visible_layout: toks.utf8(),
                    flags: toks.utf8(),
                }
            }
            b"%window-add" => match toks.id(b'@') {
                Some(w) => Event::WindowAdd {
                    window: WindowId(w),
                },
                None => malformed(line, "%window-add needs an @window id"),
            },
            b"%window-close" => match toks.id(b'@') {
                Some(w) => Event::WindowClose {
                    window: WindowId(w),
                },
                None => malformed(line, "%window-close needs an @window id"),
            },
            b"%window-renamed" => {
                let Some(window) = toks.id(b'@') else {
                    return Some(malformed(line, "%window-renamed needs an @window id"));
                };
                let name = toks.rest();
                if name.is_empty() {
                    return Some(malformed(line, "%window-renamed needs a name"));
                }
                Event::WindowRenamed {
                    window: WindowId(window),
                    name: name.to_vec(),
                }
            }
            b"%session-changed" => {
                let Some(session) = toks.id(b'$') else {
                    return Some(malformed(line, "%session-changed needs a $session id"));
                };
                let name = toks.rest();
                if name.is_empty() {
                    return Some(malformed(line, "%session-changed needs a name"));
                }
                Event::SessionChanged {
                    session: SessionId(session),
                    name: name.to_vec(),
                }
            }
            b"%session-renamed" => {
                let Some(session) = toks.id(b'$') else {
                    return Some(malformed(line, "%session-renamed needs a $session id"));
                };
                let name = toks.rest();
                if name.is_empty() {
                    return Some(malformed(line, "%session-renamed needs a name"));
                }
                Event::SessionRenamed {
                    session: SessionId(session),
                    name: name.to_vec(),
                }
            }
            b"%session-window-changed" => {
                let (Some(session), Some(window)) = (toks.id(b'$'), toks.id(b'@')) else {
                    return Some(malformed(
                        line,
                        "%session-window-changed needs $session @window",
                    ));
                };
                Event::SessionWindowChanged {
                    session: SessionId(session),
                    window: WindowId(window),
                }
            }
            b"%pause" => match toks.id(b'%') {
                Some(p) => Event::Pause { pane: PaneId(p) },
                None => malformed(line, "%pause needs a %pane id"),
            },
            b"%continue" => match toks.id(b'%') {
                Some(p) => Event::Continue { pane: PaneId(p) },
                None => malformed(line, "%continue needs a %pane id"),
            },
            b"%subscription-changed" => {
                let Some(name) = toks.utf8() else {
                    return Some(malformed(line, "%subscription-changed needs a name"));
                };
                let mut args = Vec::new();
                loop {
                    match toks.next() {
                        Some(b":") => break,
                        Some(tok) => args.push(String::from_utf8_lossy(tok).into_owned()),
                        None => {
                            return Some(malformed(
                                line,
                                "%subscription-changed has no ' : ' separator",
                            ));
                        }
                    }
                }
                Event::SubscriptionChanged {
                    name,
                    args,
                    value: toks.rest().to_vec(),
                }
            }
            b"%exit" => {
                let reason = toks.rest();
                Event::Exit {
                    reason: if reason.is_empty() {
                        None
                    } else {
                        Some(reason.to_vec())
                    },
                }
            }
            _ => Event::Unknown {
                line: line.to_vec(),
            },
        })
    }
}

/// `%end`/`%error` header, or None if this line is neither.
fn parse_block_end(line: &[u8]) -> Option<(bool, u64, u64, u64)> {
    let mut toks = Toks::new(line);
    let is_error = match toks.next()? {
        b"%end" => false,
        b"%error" => true,
        _ => return None,
    };
    Some((is_error, toks.number()?, toks.number()?, toks.number()?))
}

fn malformed(line: &[u8], why: &'static str) -> Event {
    let keep = line.len().min(MALFORMED_KEEP);
    Event::Malformed {
        line: line[..keep].to_vec(),
        why,
    }
}

/// Undo tmux's VIS_OCTAL escaping: `\ooo` (three octal digits, value ≤
/// 255 so the first digit is 0–3) becomes one raw byte; every other
/// byte passes through. tmux escapes backslash itself as `\134`, so a
/// backslash followed by anything but three octal digits is an error.
pub fn unescape_octal(data: &[u8]) -> Result<Vec<u8>, &'static str> {
    let mut out = Vec::with_capacity(data.len());
    let mut i = 0;
    while i < data.len() {
        if data[i] != b'\\' {
            out.push(data[i]);
            i += 1;
            continue;
        }
        let Some(d) = data.get(i + 1..i + 4) else {
            return Err("truncated octal escape");
        };
        if !(b'0'..=b'3').contains(&d[0])
            || !(b'0'..=b'7').contains(&d[1])
            || !(b'0'..=b'7').contains(&d[2])
        {
            return Err("bad octal escape");
        }
        out.push((d[0] - b'0') * 64 + (d[1] - b'0') * 8 + (d[2] - b'0'));
        i += 4;
    }
    Ok(out)
}

/// Space-separated token scanner over one line's bytes.
struct Toks<'a> {
    rest: &'a [u8],
}

impl<'a> Toks<'a> {
    fn new(line: &'a [u8]) -> Self {
        Self { rest: line }
    }

    fn next(&mut self) -> Option<&'a [u8]> {
        if self.rest.is_empty() {
            return None;
        }
        match self.rest.iter().position(|&b| b == b' ') {
            Some(sp) => {
                let tok = &self.rest[..sp];
                self.rest = &self.rest[sp + 1..];
                Some(tok)
            }
            None => {
                let tok = self.rest;
                self.rest = &self.rest[self.rest.len()..];
                Some(tok)
            }
        }
    }

    /// Everything not yet consumed (the "rest of line" fields: names,
    /// payloads, reasons).
    fn rest(&self) -> &'a [u8] {
        self.rest
    }

    fn number(&mut self) -> Option<u64> {
        digits(self.next()?)
    }

    /// An id token with the given sigil (`%5`, `@2`, `$0`).
    fn id(&mut self, sigil: u8) -> Option<u64> {
        let tok = self.next()?;
        if tok.first() != Some(&sigil) {
            return None;
        }
        digits(&tok[1..])
    }

    fn utf8(&mut self) -> Option<String> {
        std::str::from_utf8(self.next()?).ok().map(str::to_owned)
    }
}

/// Strict ASCII-digits u64 (no sign and no whitespace: tmux never emits
/// those, and `u64::from_str` would accept a leading `+`).
fn digits(tok: &[u8]) -> Option<u64> {
    if tok.is_empty() || !tok.iter().all(u8::is_ascii_digit) {
        return None;
    }
    std::str::from_utf8(tok).ok()?.parse().ok()
}

#[cfg(test)]
mod tests {
    use super::*;

    /// Parse a full stream in one feed, appending finish() events.
    fn parse_all(stream: &[u8]) -> Vec<Event> {
        let mut p = FrameParser::new();
        let mut ev = p.feed(stream);
        ev.extend(p.finish());
        ev
    }

    fn only(stream: &[u8]) -> Event {
        let ev = parse_all(stream);
        assert_eq!(ev.len(), 1, "expected one event, got {ev:?}");
        ev.into_iter().next().unwrap()
    }

    fn is_malformed(e: &Event) -> bool {
        matches!(e, Event::Malformed { .. })
    }

    // -- every notification type: positive + negative ----------------

    #[test]
    fn output_positive_unescapes_octal() {
        let e = only(b"%output %3 a\\033[1mb\\015\\012c\\134d\n");
        assert_eq!(
            e,
            Event::Output {
                pane: PaneId(3),
                data: b"a\x1b[1mb\r\nc\\d".to_vec()
            }
        );
    }

    #[test]
    fn output_negative_bad_pane_and_bad_escape() {
        assert!(is_malformed(&only(b"%output @3 data\n"))); // wrong sigil
        assert!(is_malformed(&only(b"%output\n"))); // no pane
        assert!(is_malformed(&only(b"%output %1 bad\\9x\n"))); // 9 not octal
        assert!(is_malformed(&only(b"%output %1 short\\01\n"))); // 2 digits
        assert!(is_malformed(&only(b"%output %1 trail\\\n"))); // bare backslash
        assert!(is_malformed(&only(b"%output %1 big\\777\n"))); // > 0377
    }

    #[test]
    fn extended_output_positive_and_negative() {
        let e = only(b"%extended-output %7 1500 0 : pay\\033load\n");
        assert_eq!(
            e,
            Event::ExtendedOutput {
                pane: PaneId(7),
                age_ms: 1500,
                paused: false,
                data: b"pay\x1bload".to_vec()
            }
        );
        let e = only(b"%extended-output %7 9 1 : x\n");
        assert!(matches!(e, Event::ExtendedOutput { paused: true, .. }));
        assert!(is_malformed(&only(b"%extended-output %7 1500 0 no-sep\n")));
        assert!(is_malformed(&only(b"%extended-output %7 notanum 0 : x\n")));
    }

    #[test]
    fn extended_output_payload_may_contain_colons() {
        // Only ` : ` as its own token separates; colons in data stay.
        let e = only(b"%extended-output %1 5 0 : a : b\n");
        assert!(matches!(
            e,
            Event::ExtendedOutput { ref data, .. } if data == b"a : b"
        ));
    }

    #[test]
    fn layout_change_positive_and_negative() {
        let e = only(b"%layout-change @2 abcd,80x24,0,0,1 abcd,80x24,0,0,1 *Z\n");
        assert_eq!(
            e,
            Event::LayoutChange {
                window: WindowId(2),
                layout: "abcd,80x24,0,0,1".into(),
                visible_layout: Some("abcd,80x24,0,0,1".into()),
                flags: Some("*Z".into()),
            }
        );
        // Two-arg form (older tmux) still parses.
        let e = only(b"%layout-change @2 abcd,80x24,0,0,1\n");
        assert!(matches!(
            e,
            Event::LayoutChange {
                visible_layout: None,
                flags: None,
                ..
            }
        ));
        assert!(is_malformed(&only(b"%layout-change @2\n")));
        assert!(is_malformed(&only(b"%layout-change %2 abcd,80x24,0,0,1\n")));
    }

    #[test]
    fn window_add_close_renamed() {
        assert_eq!(
            only(b"%window-add @11\n"),
            Event::WindowAdd {
                window: WindowId(11)
            }
        );
        assert_eq!(
            only(b"%window-close @11\n"),
            Event::WindowClose {
                window: WindowId(11)
            }
        );
        assert_eq!(
            only(b"%window-renamed @4 spaces  and \xf0\x9f\xa6\x80\n"),
            Event::WindowRenamed {
                window: WindowId(4),
                name: "spaces  and 🦀".as_bytes().to_vec()
            }
        );
        assert!(is_malformed(&only(b"%window-add\n")));
        assert!(is_malformed(&only(b"%window-add @-1\n")));
        assert!(is_malformed(&only(b"%window-close $1\n")));
        assert!(is_malformed(&only(b"%window-renamed @4\n")));
    }

    #[test]
    fn session_events() {
        assert_eq!(
            only(b"%session-changed $9 it's \"weird\" $HOME\n"),
            Event::SessionChanged {
                session: SessionId(9),
                name: b"it's \"weird\" $HOME".to_vec()
            }
        );
        assert_eq!(
            only(b"%session-renamed $3 new name\n"),
            Event::SessionRenamed {
                session: SessionId(3),
                name: b"new name".to_vec()
            }
        );
        // The man page's id-less form: tmux ≥3.2 always sends the id.
        assert!(is_malformed(&only(b"%session-renamed new name\n")));
        assert_eq!(
            only(b"%session-window-changed $1 @5\n"),
            Event::SessionWindowChanged {
                session: SessionId(1),
                window: WindowId(5)
            }
        );
        assert!(is_malformed(&only(b"%session-changed $9\n")));
        assert!(is_malformed(&only(b"%session-renamed $3\n")));
        assert!(is_malformed(&only(b"%session-window-changed $1 %5\n")));
    }

    #[test]
    fn pause_continue() {
        assert_eq!(only(b"%pause %2\n"), Event::Pause { pane: PaneId(2) });
        assert_eq!(only(b"%continue %2\n"), Event::Continue { pane: PaneId(2) });
        assert!(is_malformed(&only(b"%pause @2\n")));
        assert!(is_malformed(&only(b"%continue\n")));
    }

    #[test]
    fn subscription_changed() {
        let e = only(b"%subscription-changed sub $1 @2 3 %4 : some value\n");
        assert_eq!(
            e,
            Event::SubscriptionChanged {
                name: "sub".into(),
                args: vec!["$1".into(), "@2".into(), "3".into(), "%4".into()],
                value: b"some value".to_vec()
            }
        );
        assert!(is_malformed(&only(b"%subscription-changed sub $1 @2\n")));
        assert!(is_malformed(&only(b"%subscription-changed\n")));
    }

    #[test]
    fn exit_with_and_without_reason() {
        assert_eq!(only(b"%exit\n"), Event::Exit { reason: None });
        assert_eq!(
            only(b"%exit server exited unexpectedly\n"),
            Event::Exit {
                reason: Some(b"server exited unexpectedly".to_vec())
            }
        );
    }

    #[test]
    fn unknown_notifications_are_not_errors() {
        for line in [
            &b"%client-detached client-1\n"[..],
            b"%paste-buffer-changed buffer0\n",
            b"%sessions-changed\n",
            b"%some-future-thing 1 2 3\n",
        ] {
            assert!(
                matches!(only(line), Event::Unknown { .. }),
                "{}",
                String::from_utf8_lossy(line)
            );
        }
    }

    // -- reply pairing ------------------------------------------------

    #[test]
    fn begin_end_pairs_with_verbatim_body() {
        let ev = parse_all(b"%begin 100 2 1\nline one\n%output %1 looks-like-a-notification\n%begin 999 9 9\n%end 100 3 1\n%end 100 2 1\n");
        assert_eq!(
            ev,
            vec![Event::Reply(Reply {
                time: 100,
                num: 2,
                flags: 1,
                body: vec![
                    b"line one".to_vec(),
                    b"%output %1 looks-like-a-notification".to_vec(),
                    b"%begin 999 9 9".to_vec(),
                    b"%end 100 3 1".to_vec(), // wrong num: body, not terminator
                ],
                error: false,
            })]
        );
    }

    #[test]
    fn begin_error_marks_reply_failed() {
        let ev = parse_all(b"%begin 5 1 0\nbad command\n%error 5 1 0\n");
        assert_eq!(
            ev,
            vec![Event::Reply(Reply {
                time: 5,
                num: 1,
                flags: 0,
                body: vec![b"bad command".to_vec()],
                error: true,
            })]
        );
    }

    #[test]
    fn stray_end_is_malformed_and_eof_in_block_surfaces() {
        assert!(is_malformed(&only(b"%end 1 2 3\n")));
        assert!(is_malformed(&only(b"%error 1 2 3\n")));
        let ev = parse_all(b"%begin 1 2 3\nnever closed\n");
        assert_eq!(ev.len(), 1);
        assert!(matches!(
            &ev[0],
            Event::Malformed { why, .. } if why.contains("eof")
        ));
    }

    #[test]
    fn begin_with_junk_args_is_malformed() {
        assert!(is_malformed(&only(b"%begin one two three\n")));
        assert!(is_malformed(&only(b"%begin 1 2\n")));
    }

    // -- resilience ---------------------------------------------------

    #[test]
    fn malformed_corpus_yields_events_and_keeps_sync() {
        let corpus: &[&[u8]] = &[
            b"",
            b"%",
            b"not a notification",
            b"%output",
            b"\x00\x01\x02",
            b"%output %1 \xff\xfe ok\\033",
            b"%window-renamed @999999999999999999999999 overflow",
        ];
        for junk in corpus {
            let mut stream = junk.to_vec();
            stream.push(b'\n');
            stream.extend_from_slice(b"%window-add @1\n");
            let ev = parse_all(&stream);
            assert_eq!(ev.len(), 2, "{}", String::from_utf8_lossy(junk));
            // Whatever the junk became, the next good line parses.
            assert_eq!(
                ev[1],
                Event::WindowAdd {
                    window: WindowId(1)
                }
            );
        }
    }

    #[test]
    fn thousand_stray_ends_never_panic() {
        let mut stream = Vec::new();
        for _ in 0..1000 {
            stream.extend_from_slice(b"%end 1 1 1\n");
        }
        let ev = parse_all(&stream);
        assert_eq!(ev.len(), 1000);
        assert!(ev.iter().all(is_malformed));
    }

    #[test]
    fn over_cap_line_is_dropped_and_stream_recovers() {
        let mut p = FrameParser::new();
        let mut ev = p.feed(b"%output %1 ");
        let chunk = vec![b'a'; 1 << 19];
        ev.extend(p.feed(&chunk));
        ev.extend(p.feed(&chunk)); // now past MAX_LINE, no newline yet
        assert_eq!(ev.iter().filter(|e| is_malformed(e)).count(), 1);
        ev.extend(p.feed(b"aaaa\n%window-add @2\n"));
        ev.extend(p.finish());
        assert_eq!(
            ev.last(),
            Some(&Event::WindowAdd {
                window: WindowId(2)
            })
        );
        assert_eq!(ev.len(), 2, "{ev:?}");
    }

    #[test]
    fn cr_bytes_survive_unmangled() {
        // \015 in the payload must come out as a raw CR, which proves no
        // line-ending translation anywhere in the parser.
        let Event::Output { data, .. } = only(b"%output %1 a\\015b\r\n".as_ref()) else {
            panic!("not Output");
        };
        // The \r before \n is payload too (the parser splits on \n only).
        assert_eq!(data, b"a\rb\r");
    }

    #[test]
    fn finish_parses_trailing_line_without_newline() {
        let mut p = FrameParser::new();
        assert!(p.feed(b"%exit").is_empty());
        assert_eq!(p.finish(), vec![Event::Exit { reason: None }]);
    }

    // -- split-point fuzz --------------------------------------------

    fn canned_stream() -> Vec<u8> {
        let mut s = Vec::new();
        s.extend_from_slice(b"%begin 1721300000 0 1\n%end 1721300000 0 1\n");
        s.extend_from_slice(b"%session-changed $0 main\n");
        s.extend_from_slice(b"%output %0 prompt\\033[1m$ \\015\\012\n");
        s.extend_from_slice(b"%begin 1721300001 1 1\n0: main* (1 panes)\n%end 1721300001 1 1\n");
        s.extend_from_slice(b"%window-add @1\n");
        s.extend_from_slice(b"%layout-change @1 abcd,80x24,0,0,1 abcd,80x24,0,0,1 *\n");
        s.extend_from_slice(b"%extended-output %1 12 0 : more\\134data\n");
        s.extend_from_slice(b"%begin 1721300002 2 1\nnope\n%error 1721300002 2 1\n");
        s.extend_from_slice(b"%exit\n");
        s
    }

    #[test]
    fn every_split_point_yields_identical_events() {
        let stream = canned_stream();
        let expected = parse_all(&stream);
        assert!(expected.iter().all(|e| !is_malformed(e)), "{expected:?}");

        // Two-chunk: every split point.
        for cut in 0..=stream.len() {
            let mut p = FrameParser::new();
            let mut ev = p.feed(&stream[..cut]);
            ev.extend(p.feed(&stream[cut..]));
            ev.extend(p.finish());
            assert_eq!(ev, expected, "split at {cut}");
        }

        // Byte-by-byte.
        let mut p = FrameParser::new();
        let mut ev = Vec::new();
        for b in &stream {
            ev.extend(p.feed(std::slice::from_ref(b)));
        }
        ev.extend(p.finish());
        assert_eq!(ev, expected, "byte-by-byte");
    }

    #[test]
    fn lcg_random_chunking_matches() {
        let stream = canned_stream();
        let expected = parse_all(&stream);
        // Fixed-seed LCG (numerical recipes constants): deterministic.
        let mut state: u64 = 0x5eed_cafe_f00d_1234;
        for _round in 0..50 {
            let mut p = FrameParser::new();
            let mut ev = Vec::new();
            let mut off = 0;
            while off < stream.len() {
                state = state
                    .wrapping_mul(6364136223846793005)
                    .wrapping_add(1442695040888963407);
                let len = ((state >> 33) as usize % 37 + 1).min(stream.len() - off);
                ev.extend(p.feed(&stream[off..off + len]));
                off += len;
            }
            ev.extend(p.finish());
            assert_eq!(ev, expected);
        }
    }

    // -- energy tally ------------------------------------------------

    #[test]
    fn tally_kinds_every_line_and_byte_at_every_split_point() {
        use NotificationKind as K;
        let lines: &[(K, &[u8])] = &[
            (K::Reply, b"%begin 1721300000 0 1\n"),
            (K::Reply, b"%end 1721300000 0 1\n"),
            (K::SessionChanged, b"%session-changed $0 main\n"),
            (K::Output, b"%output %0 prompt\\033[1m$ \\015\\012\n"),
            (K::Reply, b"%begin 1721300001 1 1\n"),
            (K::Reply, b"0: main* (1 panes)\n"),
            (K::Reply, b"%end 1721300001 1 1\n"),
            (K::WindowAdd, b"%window-add @1\n"),
            (
                K::LayoutChange,
                b"%layout-change @1 abcd,80x24,0,0,1 abcd,80x24,0,0,1 *\n",
            ),
            (
                K::ExtendedOutput,
                b"%extended-output %1 12 0 : more\\134data\n",
            ),
            (K::Reply, b"%begin 1721300002 2 1\n"),
            (K::Reply, b"nope\n"),
            (K::Reply, b"%error 1721300002 2 1\n"),
            (K::Exit, b"%exit\n"),
            (K::SessionsChanged, b"%sessions-changed\n"),
            (
                K::ClientSessionChanged,
                b"%client-session-changed /dev/pts/1 $1 other\n",
            ),
            (K::ClientDetached, b"%client-detached /dev/pts/1\n"),
            (K::PasteBuffer, b"%paste-buffer-changed buffer0\n"),
            (K::PasteBuffer, b"%paste-buffer-deleted buffer0\n"),
            (K::WindowPaneChanged, b"%window-pane-changed @1 %2\n"),
            (K::UnlinkedWindow, b"%unlinked-window-renamed @3 x\n"),
            (K::WindowRenamed, b"%window-renamed @1 editor\n"),
            (K::SessionWindowChanged, b"%session-window-changed $0 @1\n"),
            (K::Other, b"%message hello\n"),
            (K::Malformed, b"%end 1 2 3\n"),
            (K::Malformed, b"stray text\n"),
            (K::Malformed, b"%begin x y z\n"),
        ];
        let stream: Vec<u8> = lines
            .iter()
            .flat_map(|(_, line)| line.iter().copied())
            .collect();
        assert!(stream.starts_with(&canned_stream()));
        let mut expected = LineTally::default();
        for (kind, line) in lines {
            expected.add(*kind, 1, line.len());
        }
        assert_eq!(
            expected.bytes.iter().sum::<u64>(),
            stream.len() as u64,
            "every byte has a kind"
        );
        for cut in 0..=stream.len() {
            let mut p = FrameParser::new();
            p.feed(&stream[..cut]);
            let mut tally = p.take_tally();
            p.feed(&stream[cut..]);
            let rest = p.take_tally();
            for i in 0..NotificationKind::COUNT {
                tally.lines[i] += rest.lines[i];
                tally.bytes[i] += rest.bytes[i];
            }
            assert_eq!(tally, expected, "split at {cut}");
            assert!(p.take_tally().is_empty());
        }
        assert_eq!(NotificationKind::ALL.len(), NotificationKind::COUNT);
        for (index, kind) in NotificationKind::ALL.iter().enumerate() {
            assert_eq!(*kind as usize, index);
        }
    }

    #[test]
    fn tally_counts_over_cap_and_unterminated_lines_by_their_bytes() {
        let mut p = FrameParser::new();
        p.feed(b"%output %1 ");
        p.feed(&vec![b'a'; MAX_LINE]);
        p.feed(b"bbb");
        p.feed(b"cc\n%exit");
        let tally = p.take_tally();
        let malformed = NotificationKind::Malformed as usize;
        assert_eq!(tally.lines[malformed], 1);
        assert_eq!(tally.bytes[malformed], (11 + MAX_LINE + 3 + 3) as u64);
        assert!(tally.bytes[NotificationKind::Output as usize] == 0);
        // A final partial line counts without a newline.
        p.finish();
        let tally = p.take_tally();
        assert_eq!(tally.lines[NotificationKind::Exit as usize], 1);
        assert_eq!(tally.bytes[NotificationKind::Exit as usize], 5);
        let names: std::collections::BTreeSet<_> = NotificationKind::ALL
            .iter()
            .map(|kind| kind.name())
            .collect();
        assert_eq!(names.len(), NotificationKind::COUNT);
    }

    // -- unescape unit ------------------------------------------------

    #[test]
    fn unescape_octal_exact() {
        assert_eq!(
            unescape_octal(b"\\015\\033\\134").unwrap(),
            b"\r\x1b\\".to_vec()
        );
        assert_eq!(unescape_octal(b"").unwrap(), b"");
        assert_eq!(
            unescape_octal("utf8 🦀 stays".as_bytes()).unwrap(),
            "utf8 🦀 stays".as_bytes()
        );
        assert_eq!(unescape_octal(b"\\000\\377").unwrap(), vec![0u8, 0xff]);
        for bad in [
            &b"\\"[..],
            b"\\0",
            b"\\01",
            b"\\800",
            b"\\408",
            b"\\abc",
            b"x\\",
            b"\\\\",
        ] {
            assert!(unescape_octal(bad).is_err(), "{bad:?}");
        }
    }
}
