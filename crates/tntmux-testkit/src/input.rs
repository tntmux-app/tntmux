//! Mouse input fixtures for the `harness_openssh::application_scroll` contract tests.

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum MouseKind {
    Down,
    Up,
    /// Motion with a button held: SGR sets the 32 bit.
    Drag,
    WheelUp,
    WheelDown,
}

/// One mouse event in pane-local cells. `col`/`row` are 0-based here;
/// SGR is 1-based and the encoder adds the offset. `button` is 0/1/2
/// (left/middle/right); ignored for wheel events.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct MouseEvent {
    pub kind: MouseKind,
    pub button: u8,
    pub col: u16,
    pub row: u16,
    pub shift: bool,
    pub alt: bool,
    pub ctrl: bool,
}

/// SGR (1006) encoding: `ESC [ < Cb ; Cx ; Cy M|m`. No coordinate
/// cap: unlike legacy X10 (col ≤ 223), SGR carries plain decimals,
/// which is what makes wide panes on large screens workable.
pub fn encode_sgr(ev: &MouseEvent) -> Vec<u8> {
    let mut cb: u16 = match ev.kind {
        MouseKind::Down | MouseKind::Up | MouseKind::Drag => u16::from(ev.button & 0b11),
        MouseKind::WheelUp => 64,
        MouseKind::WheelDown => 65,
    };
    if matches!(ev.kind, MouseKind::Drag) {
        cb += 32;
    }
    if ev.shift {
        cb += 4;
    }
    if ev.alt {
        cb += 8;
    }
    if ev.ctrl {
        cb += 16;
    }
    let terminator = if matches!(ev.kind, MouseKind::Up) {
        'm'
    } else {
        'M'
    };
    format!(
        "\x1b[<{cb};{};{}{terminator}",
        u32::from(ev.col) + 1,
        u32::from(ev.row) + 1
    )
    .into_bytes()
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn sgr_table() {
        let base = MouseEvent {
            kind: MouseKind::Down,
            button: 0,
            col: 0,
            row: 0,
            shift: false,
            alt: false,
            ctrl: false,
        };
        let cases: &[(MouseEvent, &[u8])] = &[
            (base, b"\x1b[<0;1;1M"),
            (
                MouseEvent {
                    kind: MouseKind::Up,
                    ..base
                },
                b"\x1b[<0;1;1m",
            ),
            (
                MouseEvent {
                    button: 2,
                    col: 79,
                    row: 23,
                    ..base
                },
                b"\x1b[<2;80;24M",
            ),
            (
                MouseEvent {
                    kind: MouseKind::Drag,
                    button: 1,
                    ..base
                },
                b"\x1b[<33;1;1M",
            ),
            (
                MouseEvent {
                    kind: MouseKind::WheelUp,
                    ..base
                },
                b"\x1b[<64;1;1M",
            ),
            (
                MouseEvent {
                    kind: MouseKind::WheelDown,
                    shift: true,
                    ctrl: true,
                    ..base
                },
                b"\x1b[<85;1;1M",
            ),
            (MouseEvent { alt: true, ..base }, b"\x1b[<8;1;1M"),
            // Past the legacy X10 223-column cap: SGR's raison d'être.
            (MouseEvent { col: 499, ..base }, b"\x1b[<0;500;1M"),
        ];
        for (ev, want) in cases {
            assert_eq!(encode_sgr(ev), *want, "{ev:?}");
        }
    }
}
