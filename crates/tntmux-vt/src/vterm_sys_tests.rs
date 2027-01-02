use std::collections::VecDeque;

use crate::vterm_sys::{
    FLAG_BOLD, FLAG_DEFAULT_BG, FLAG_DEFAULT_FG, FLAG_ITALIC, FLAG_REVERSE, FLAG_STRIKE,
    FLAG_UNDERLINE_MASK, FLAG_UNDERLINE_SHIFT, MAX_COLS, MAX_ROWS, MOD_CTRL, MOD_NONE, RawVTerm,
    VtCell, VtHandler, VtProp, VtRect,
};

#[derive(Default)]
struct RecordingHandler {
    damages: Vec<VtRect>,
    moverects: Vec<(VtRect, VtRect)>,
    handle_moverect: bool,
    cursor_moves: Vec<(i32, i32, bool)>,
    bool_props: Vec<(VtProp, bool)>,
    int_props: Vec<(VtProp, i32)>,
    string_props: Vec<(VtProp, Vec<u8>)>,
    bells: usize,
    scrollback: VecDeque<(Vec<VtCell>, bool)>,
    cleared_scrollback: usize,
    osc_events: Vec<(i32, Vec<u8>, i32, i32)>,
    osc_buf: Vec<u8>,
    osc_cmd: i32,
    osc_pos: (i32, i32),
    selection_events: Vec<(u32, Vec<u8>)>,
    selection_buf: Vec<u8>,
    outputs: Vec<u8>,
}

impl VtHandler for RecordingHandler {
    fn damage(&mut self, rect: VtRect) {
        self.damages.push(rect);
    }

    fn moverect(&mut self, dest: VtRect, src: VtRect) -> bool {
        self.moverects.push((dest, src));
        self.handle_moverect
    }

    fn movecursor(
        &mut self,
        new_row: i32,
        new_col: i32,
        _old_row: i32,
        _old_col: i32,
        visible: bool,
    ) {
        self.cursor_moves.push((new_row, new_col, visible));
    }

    fn set_prop_bool(&mut self, prop: VtProp, value: bool) {
        self.bool_props.push((prop, value));
    }

    fn set_prop_int(&mut self, prop: VtProp, value: i32) {
        self.int_props.push((prop, value));
    }

    fn set_prop_string(&mut self, prop: VtProp, data: &[u8], initial: bool, is_final: bool) {
        if initial {
            self.string_props.push((prop, data.to_vec()));
        } else if let Some((_, buf)) = self.string_props.last_mut() {
            buf.extend_from_slice(data);
        }
        let _ = is_final;
    }

    fn bell(&mut self) {
        self.bells += 1;
    }

    fn push_scrollback(&mut self, cells: &[VtCell], soft_wrapped: bool) {
        self.scrollback.push_back((cells.to_vec(), soft_wrapped));
    }

    fn pop_scrollback(&mut self, out_cells: &mut [VtCell]) -> bool {
        let Some((line, _)) = self.scrollback.pop_back() else {
            return false;
        };
        let n = line.len().min(out_cells.len());
        out_cells[..n].copy_from_slice(&line[..n]);
        true
    }

    fn clear_scrollback(&mut self) {
        self.scrollback.clear();
        self.cleared_scrollback += 1;
    }

    fn osc_fallback(
        &mut self,
        command: i32,
        data: &[u8],
        initial: bool,
        is_final: bool,
        cursor_row: i32,
        cursor_col: i32,
    ) {
        if initial {
            self.osc_buf.clear();
            self.osc_cmd = command;
            self.osc_pos = (cursor_row, cursor_col);
        }
        self.osc_buf.extend_from_slice(data);
        if is_final {
            self.osc_events.push((
                self.osc_cmd,
                self.osc_buf.clone(),
                self.osc_pos.0,
                self.osc_pos.1,
            ));
        }
    }

    fn selection_set(&mut self, mask: u32, data: &[u8], initial: bool, is_final: bool) {
        if initial {
            self.selection_buf.clear();
        }
        self.selection_buf.extend_from_slice(data);
        if is_final {
            self.selection_events
                .push((mask, self.selection_buf.clone()));
        }
    }

    fn output(&mut self, data: &[u8]) {
        self.outputs.extend_from_slice(data);
    }
}

struct DefaultHandler;

impl VtHandler for DefaultHandler {}

struct PanickingHandler {
    post_panic_calls: usize,
}

impl VtHandler for PanickingHandler {
    fn bell(&mut self) {
        panic!("intentional test panic inside callback");
    }

    fn damage(&mut self, _rect: VtRect) {
        self.post_panic_calls += 1;
    }
}

struct BadWidthPopHandler {
    popped: bool,
}

impl VtHandler for BadWidthPopHandler {
    fn pop_scrollback(&mut self, out_cells: &mut [VtCell]) -> bool {
        if self.popped {
            return false;
        }
        self.popped = true;
        // Exercise zero width and negative signed-char width (>= 128) in safe Rust.
        if let Some(first) = out_cells.first_mut() {
            first.chars[0] = u32::from('X');
            first.width = 0xff;
        }
        // Remaining cells stay width == 0.
        true
    }
}

fn row_text(cells: &[VtCell]) -> String {
    let mut s = String::new();
    for cell in cells {
        if cell.width == 0 {
            continue;
        }
        if cell.chars[0] == 0 {
            s.push(' ');
        } else {
            for &cp in &cell.chars {
                if cp == 0 {
                    break;
                }
                if let Some(ch) = char::from_u32(cp) {
                    s.push(ch);
                }
            }
        }
    }
    s.trim_end().to_string()
}

#[test]
fn rejects_invalid_dimensions_and_reads_cells_and_attributes() {
    assert!(RawVTerm::new(0, 80).is_none());
    assert!(RawVTerm::new(24, 0).is_none());
    assert!(RawVTerm::new(MAX_ROWS + 1, 80).is_none());
    assert!(RawVTerm::new(24, MAX_COLS + 1).is_none());
    assert_eq!(VtProp::from_raw(99), None);

    let mut vt = RawVTerm::new(4, 10).expect("create vterm");
    assert_eq!(vt.size(), (4, 10));
    vt.set_default_colors(0xeceff4, 0x101418);
    vt.set_palette_color(1, 0xd04040);
    vt.set_palette_color(200, 0x123456);
    vt.set_bold_highbright(true);

    let mut h = RecordingHandler::default();
    assert_eq!(vt.write(b"", &mut h), 0);
    vt.write(b"\x1b[1;3;4;7;9;31mHi\x1b[0m", &mut h);
    assert!(!h.damages.is_empty());
    assert_eq!(vt.cursor_pos(), (0, 2));

    let cell = vt.cell(0, 0).expect("cell (0,0)");
    assert_eq!(cell.chars[0], u32::from('H'));
    assert_eq!(cell.chars[1..], [0; 15]);
    assert_eq!(cell.width, 1);
    assert_ne!(cell.flags & FLAG_BOLD, 0);
    assert_ne!(cell.flags & FLAG_ITALIC, 0);
    assert_eq!(
        (cell.flags & FLAG_UNDERLINE_MASK) >> FLAG_UNDERLINE_SHIFT,
        1
    );
    assert_ne!(cell.flags & FLAG_REVERSE, 0);
    assert_ne!(cell.flags & FLAG_STRIKE, 0);
    assert_eq!(cell.flags & FLAG_DEFAULT_FG, 0);
    assert_ne!(cell.flags & FLAG_DEFAULT_BG, 0);
    assert_eq!(cell.bg_rgb, 0x101418);

    assert!(vt.cell(-1, 0).is_none());
    assert!(vt.cell(4, 0).is_none());
    assert!(vt.cell(0, 10).is_none());

    let mut empty = [];
    assert_eq!(vt.read_row(0, &mut empty), 0);
    let mut row = vec![VtCell::default(); 10];
    assert_eq!(vt.read_row(0, &mut row), 10);
    assert_eq!(row_text(&row), "Hi");
}

#[test]
fn packs_wide_glyph_trailing_cells_as_zero_width_and_empty() {
    let mut vt = RawVTerm::new(2, 6).expect("create vterm");
    let mut h = RecordingHandler::default();
    vt.write("中A".as_bytes(), &mut h);

    let lead = vt.cell(0, 0).expect("lead wide cell");
    let trail = vt.cell(0, 1).expect("trailing wide cell");
    let next = vt.cell(0, 2).expect("cell after wide glyph");
    assert_eq!(lead.chars[0], u32::from('中'));
    assert_eq!(lead.width, 2);
    assert_eq!(trail.width, 0);
    assert_eq!(trail.chars, [0; 16]);
    assert_eq!(next.chars[0], u32::from('A'));
    assert_eq!(next.width, 1);
}

#[test]
fn suppresses_terminal_queries_by_default_while_encoding_keys_and_paste() {
    let mut vt = RawVTerm::new(4, 20).expect("create vterm");
    let mut h = RecordingHandler::default();

    // Primary Device Attributes (DA1) produces no output when answer_queries is false.
    vt.write(b"\x1b[c", &mut h);
    assert!(h.outputs.is_empty());

    // Keyboard encoding still emits output even when answer_queries is off.
    vt.encode_unichar('c', MOD_CTRL, &mut h);
    assert_eq!(h.outputs, b"\x03");
    h.outputs.clear();

    // Out-of-range keys are ignored, and extreme modifier bits are masked cleanly.
    vt.encode_key(-1, i32::MAX, &mut h);
    vt.encode_key(99_999, i32::MAX, &mut h);
    assert!(h.outputs.is_empty());
    vt.encode_unichar('a', i32::MAX, &mut h);
    assert!(!h.outputs.is_empty());
    h.outputs.clear();

    // VTERM_KEY_ENTER == 1.
    vt.encode_key(1, MOD_NONE, &mut h);
    assert_eq!(h.outputs, b"\r");
    h.outputs.clear();

    // Enable bracketed paste and verify boundaries emit markers.
    vt.write(b"\x1b[?2004h", &mut h);
    vt.paste_boundary(true, &mut h);
    vt.paste_boundary(false, &mut h);
    assert_eq!(h.outputs, b"\x1b[200~\x1b[201~");
    h.outputs.clear();

    // Enabling answer_queries allows DA1 responses through.
    vt.set_answer_queries(true);
    vt.write(b"\x1b[c", &mut h);
    assert!(h.outputs.starts_with(b"\x1b[?"));
}

#[test]
fn tracks_scrollback_soft_wrap_resize_and_clear() {
    let mut vt = RawVTerm::new(3, 5).expect("create vterm");
    let mut h = RecordingHandler {
        handle_moverect: true,
        ..Default::default()
    };

    // Soft-wrapped 8-char line across rows 0 and 1, then hard lines to scroll row 0 off top.
    vt.write(b"12345678\r\nAAA\r\nBBB\r\n", &mut h);
    assert!(!h.moverects.is_empty());
    assert!(!h.scrollback.is_empty());
    let (first_line, wrapped) = &h.scrollback[0];
    assert_eq!(row_text(first_line), "12345");
    assert!(*wrapped);

    // Trigger line_continuation check on a wrapped screen row.
    vt.reset(true, &mut h);
    vt.write(b"abcdef", &mut h);
    assert!(!vt.line_continuation(0));
    assert!(vt.line_continuation(1));
    assert!(!vt.line_continuation(99));

    // Resize ignores invalid dimensions, grows without reflow, and pops scrollback.
    vt.resize(0, 5, &mut h);
    vt.resize(MAX_ROWS + 1, 5, &mut h);
    assert_eq!(vt.size(), (3, 5));
    vt.write(b"\r\nL1\r\nL2\r\nL3\r\n", &mut h);
    let pushed_before = h.scrollback.len();
    assert!(pushed_before > 0);
    vt.resize(5, 5, &mut h);
    assert_eq!(vt.size(), (5, 5));
    assert!(h.scrollback.len() < pushed_before);

    // ED 3 clears scrollback.
    vt.write(b"\x1b[3J", &mut h);
    assert_eq!(h.cleared_scrollback, 1);
}

#[test]
fn clamps_invalid_widths_returned_by_pop_scrollback() {
    let mut vt = RawVTerm::new(2, 6).expect("create vterm");
    let mut bad = BadWidthPopHandler { popped: false };
    vt.write(b"a\r\nb\r\nc\r\n", &mut bad);
    // Growing rows invokes pop_scrollback; shim must clamp width 0 and 0xFF safely.
    vt.resize(4, 6, &mut bad);
    assert!(bad.popped);
    assert_eq!(
        vt.cell(0, 0).expect("restored cell").chars[0],
        u32::from('X')
    );
}

#[test]
fn delivers_props_bell_osc_fallback_and_osc52_without_query_reply() {
    let mut vt = RawVTerm::new(4, 20).expect("create vterm");
    let mut h = RecordingHandler::default();

    // Title, icon name, reverse, cursor visible/blink, focus report, bell, DECSCUSR bar cursor (6),
    // alt screen, mouse click, OSC 133, OSC 52 set & query.
    vt.write(b"\x1b]2;demo\x07\x1b]1;icon\x07\x07", &mut h);
    vt.write(b"\x1b[?25l\x1b[?25h\x1b[?12h\x1b[?5h\x1b[?1004h", &mut h);
    vt.write(b"\x1b[6 q\x1b[?1049h\x1b[?1000h", &mut h);
    vt.write(b"\x1b]133;A\x07", &mut h);
    vt.write(b"\x1b]52;c;aGVsbG8=\x07", &mut h);
    vt.write(b"\x1b]52;c;?\x07", &mut h);

    assert!(h.bells >= 1);
    assert!(
        h.string_props
            .iter()
            .any(|(p, v)| *p == VtProp::Title && v == b"demo")
    );
    assert!(
        h.string_props
            .iter()
            .any(|(p, v)| *p == VtProp::IconName && v == b"icon")
    );
    assert!(
        h.bool_props
            .iter()
            .any(|(p, v)| *p == VtProp::CursorVisible && !*v)
    );
    assert!(
        h.bool_props
            .iter()
            .any(|(p, v)| *p == VtProp::CursorBlink && *v)
    );
    assert!(
        h.bool_props
            .iter()
            .any(|(p, v)| *p == VtProp::Reverse && *v)
    );
    assert!(
        h.bool_props
            .iter()
            .any(|(p, v)| *p == VtProp::FocusReport && *v)
    );
    assert!(
        h.int_props
            .iter()
            .any(|(p, v)| *p == VtProp::CursorShape && *v == 3)
    );
    assert!(
        h.bool_props
            .iter()
            .any(|(p, v)| *p == VtProp::AltScreen && *v)
    );
    assert!(
        h.int_props
            .iter()
            .any(|(p, v)| *p == VtProp::Mouse && *v == 1)
    );
    assert!(
        h.osc_events
            .iter()
            .any(|(cmd, data, _, _)| *cmd == 133 && data == b"A")
    );
    assert!(
        h.selection_events
            .iter()
            .any(|(mask, data)| (*mask & 1) != 0 && data == b"hello")
    );
    // OSC 52 query must never emit a response.
    assert!(h.outputs.is_empty());
}

#[test]
fn default_handler_methods_are_safe_noops() {
    let mut vt = RawVTerm::new(2, 8).expect("create vterm");
    let mut noop = DefaultHandler;
    vt.write(
        b"line1\r\nline2\r\nline3\r\n\x1b]2;\x07\x07\x1b[6 q\x1b[?25l\x1b]133;A\x07\x1b]52;c;YQ==\x07\x1b[3J",
        &mut noop,
    );
    vt.resize(4, 8, &mut noop);
    vt.encode_key(1, MOD_NONE, &mut noop);
    assert_eq!(vt.size(), (4, 8));
}

#[test]
fn catches_handler_panic_and_suppresses_follow_up_callbacks_in_same_call() {
    let mut vt = RawVTerm::new(2, 10).expect("create vterm");
    let mut panicking = PanickingHandler {
        post_panic_calls: 0,
    };
    vt.write(b"\x07ok", &mut panicking);
    assert_eq!(panicking.post_panic_calls, 0);
    assert_eq!(vt.cursor_pos(), (0, 2));
}
