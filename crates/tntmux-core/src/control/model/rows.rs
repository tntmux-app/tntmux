use super::{CursorState, CursorStyle, MouseMode, MouseTracking, PaneCommand};
use crate::control::frame::{PaneId, SessionId, WindowId};

/// Input and cursor modes captured synchronously ahead of `capture-pane`.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub(super) struct CaptureModes {
    pub(super) mouse: MouseMode,
    pub(super) cursor: CursorState,
    /// `#{bracket_paste_flag}` on tmux 3.7+, or `None` when empty (tmux 3.2a–3.6).
    pub(super) bracketed_paste: Option<bool>,
}

/// The paired query's reply: five mouse flags, cursor x/y and three flags, `#{bracket_paste_flag}`
/// (empty on tmux 3.2a–3.6, `0` or `1` on tmux 3.7+), then `#{cursor_shape}` and
/// `#{cursor_blinking}` (both empty on tmux 3.2a–3.5a; shape + `0`/`1` on tmux 3.6+).
pub(super) fn parse_capture_modes(line: &[u8]) -> Option<CaptureModes> {
    let fields: Vec<_> = line.split(|b| *b == b'\t').collect();
    if fields.len() != 13 || fields[7..10].iter().any(|v| !matches!(*v, b"0" | b"1")) {
        return None;
    }
    let bracketed_paste = match fields[10] {
        b"" => None,
        b"0" => Some(false),
        b"1" => Some(true),
        _ => return None,
    };
    let style = match (fields[11], fields[12]) {
        (b"", b"") | (b"default", b"0" | b"1") => None,
        (b"block", b"1") => Some(CursorStyle::BlinkingBlock),
        (b"block", b"0") => Some(CursorStyle::SteadyBlock),
        (b"underline", b"1") => Some(CursorStyle::BlinkingUnderline),
        (b"underline", b"0") => Some(CursorStyle::SteadyUnderline),
        (b"bar", b"1") => Some(CursorStyle::BlinkingBar),
        (b"bar", b"0") => Some(CursorStyle::SteadyBar),
        _ => return None,
    };
    let coordinate = |v: &[u8]| std::str::from_utf8(v).ok()?.parse::<u16>().ok();
    Some(CaptureModes {
        mouse: parse_mouse_mode(&fields[..5])?,
        cursor: CursorState {
            x: coordinate(fields[5])?,
            y: coordinate(fields[6])?,
            visible: fields[7] == b"1",
            application_cursor: fields[8] == b"1",
            application_keypad: fields[9] == b"1",
            style,
        },
        bracketed_paste,
    })
}

pub(super) fn parse_mouse_mode(flags: &[&[u8]]) -> Option<MouseMode> {
    if flags.len() != 5 || flags.iter().any(|v| !matches!(*v, b"0" | b"1")) {
        return None;
    }
    Some(MouseMode {
        tracking: match (flags[0], flags[1], flags[2]) {
            (b"0", b"0", b"0") => MouseTracking::Off,
            (b"1", b"0", b"0") => MouseTracking::Press,
            (b"0", b"1", b"0") => MouseTracking::Drag,
            (b"0", b"0", b"1") => MouseTracking::Motion,
            _ => return None,
        },
        sgr: flags[3] == b"1",
        utf8: flags[4] == b"1",
    })
}

pub(super) fn parse_window_id(bytes: &[u8]) -> Option<WindowId> {
    let digits = bytes.strip_prefix(b"@")?;
    parse_u64(digits).map(WindowId)
}

pub(super) fn parse_pane_id(bytes: &[u8]) -> Option<PaneId> {
    let digits = bytes.strip_prefix(b"%")?;
    parse_u64(digits).map(PaneId)
}

fn parse_u64(digits: &[u8]) -> Option<u64> {
    if digits.is_empty() || !digits.iter().all(u8::is_ascii_digit) {
        return None;
    }
    std::str::from_utf8(digits).ok()?.parse().ok()
}

/// What [`parse_window_line`] reads: tab-separated, with the name last so a
/// name's own tabs stay its own.
pub(super) const LIST_WINDOWS: &str = "list-windows -F '#{window_id}\t#{window_index}\t#{window_active}\t#{window_layout}\t#{window_visible_layout}\t#{window_name}'";

/// `@id \t index \t 0|1 \t layout \t visible layout \t name`, with the
/// name last; it may contain tabs, so split at most 6 fields. Layout
/// strings never contain tabs.
pub(super) struct WindowLine {
    pub(super) window: WindowId,
    pub(super) index: u32,
    pub(super) active: bool,
    pub(super) layout: String,
    pub(super) visible_layout: String,
    pub(super) name: Vec<u8>,
}

pub(super) fn parse_window_line(line: &[u8]) -> Option<WindowLine> {
    let mut fields = line.splitn(6, |&b| b == b'\t');
    let window = parse_window_id(fields.next()?)?;
    let index = u32::try_from(parse_u64(fields.next()?)?).ok()?;
    let active = match fields.next()? {
        b"0" => false,
        b"1" => true,
        _ => return None,
    };
    let layout = String::from_utf8(fields.next()?.to_vec()).ok()?;
    let visible_layout = String::from_utf8(fields.next()?.to_vec()).ok()?;
    let name = fields.next()?.to_vec();
    Some(WindowLine {
        window,
        index,
        active,
        layout,
        visible_layout,
        name,
    })
}

/// `$id \t name`: the name is last and may contain tabs.
pub(super) fn parse_session_line(
    line: &[u8],
) -> Option<(SessionId, Vec<u8>, crate::ops::SessionIdentity)> {
    let mut fields = line.splitn(5, |&b| b == b'\t');
    let digits = fields.next()?.strip_prefix(b"$")?;
    let session = parse_u64(digits).map(SessionId)?;
    let identity = crate::ops::SessionIdentity {
        server_pid: parse_u64(fields.next()?).filter(|v| *v > 0)?,
        server_started: parse_u64(fields.next()?).filter(|v| *v > 0)?,
        session_created: parse_u64(fields.next()?)?,
    };
    Some((session, fields.next()?.to_vec(), identity))
}

/// A valid mode prefix (`0`, `1`, or `1:<mode>`, optionally followed by `;#{pane_pid}`) still
/// conveys a mode when tmux reports no safe command or no safe mode name.
#[cfg(test)]
pub(super) fn parse_pane_command(value: &[u8]) -> Option<PaneCommand> {
    parse_pane_command_with_pid(value).map(|(command, _)| command)
}

/// Parses [`PANE_COMMAND_FORMAT`](super::PANE_COMMAND_FORMAT) into the pane's command/mode and
/// optional positive `#{pane_pid}` (`None` when empty or `0`, such as on an empty pane or a tmux 3.8 dead pane).
pub(super) fn parse_pane_command_with_pid(value: &[u8]) -> Option<(PaneCommand, Option<u64>)> {
    let split = value.iter().position(|&b| b == b' ')?;
    let (prefix, command) = (&value[..split], &value[split + 1..]);
    let (mode_prefix, pid) = match prefix.iter().position(|&b| b == b';') {
        Some(semi) => {
            let pid_bytes = &prefix[semi + 1..];
            let pid = if pid_bytes.is_empty() {
                None
            } else {
                let parsed = parse_u64(pid_bytes)?;
                (parsed > 0).then_some(parsed)
            };
            (&prefix[..semi], pid)
        }
        None => (prefix, None),
    };
    let (in_mode, mode) = match mode_prefix {
        b"0" => (false, None),
        b"1" => (true, None),
        [b'1', b':', rest @ ..] => {
            let mode = (!rest.is_empty()
                && rest.len() <= 32
                && rest.iter().all(|byte| {
                    byte.is_ascii_lowercase()
                        || byte.is_ascii_digit()
                        || matches!(byte, b'_' | b'-')
                }))
            .then(|| String::from_utf8_lossy(rest).into_owned());
            (true, mode)
        }
        _ => return None,
    };
    let command = if command.len() <= 32
        && command
            .iter()
            .all(|byte| byte.is_ascii_alphanumeric() || b"._+-".contains(byte))
    {
        String::from_utf8_lossy(command).into_owned()
    } else {
        String::new()
    };
    Some((
        PaneCommand {
            command,
            in_mode,
            mode,
        },
        pid,
    ))
}

type PaneRow = (PaneId, WindowId, Option<PaneCommand>, Option<u64>, Vec<u8>);

/// A `list-panes` line, `%id \t @id \t program \t title`: its pane, window, program, pid, and title.
/// The title is the final field, so a tab in it stays its own; the program has none.
pub(super) fn parse_pane_line(line: &[u8]) -> Option<PaneRow> {
    let mut fields = line.splitn(4, |&b| b == b'\t');
    let pane = parse_pane_id(fields.next()?)?;
    let window = parse_window_id(fields.next()?)?;
    let (command, pid) = match parse_pane_command_with_pid(fields.next()?) {
        Some((command, pid)) => (Some(command), pid),
        None => (None, None),
    };
    Some((pane, window, command, pid, fields.next()?.to_vec()))
}
