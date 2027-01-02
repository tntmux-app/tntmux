use std::collections::HashSet;

use crate::scrollback::cells_to_plain_text;
use crate::snapshot::{CursorShape, MouseTrackingLevel};
use crate::terminal::{SeedState, VtTerminal};
use crate::vterm_sys::{MOD_CTRL, MOD_NONE};

#[test]
fn incremental_snapshots_carry_only_dirty_rows_and_rotate_slots_on_scroll() {
    assert!(VtTerminal::new(0, 80).is_none());
    let mut term = VtTerminal::new(4, 10).expect("create terminal");
    assert_eq!(term.size(), (4, 10));
    assert!(term.is_dirty());

    let initial = term.take_snapshot(false);
    assert!(initial.full_redraw);
    assert_eq!(initial.dirty_rows.len(), 4);
    assert!(!term.is_dirty());

    // Empty write leaves state clean.
    let noop = term.write(b"");
    assert!(!noop.dirty);

    // Single-row write dirties only row 0.
    let out = term.write(b"hello");
    assert!(out.dirty);
    assert!(!out.bell_rang);
    let snap = term.take_snapshot(false);
    assert!(!snap.full_redraw);
    assert_eq!(snap.dirty_rows.len(), 1);
    assert_eq!(snap.dirty_rows[0].row, 0);
    assert_eq!(cells_to_plain_text(&snap.dirty_rows[0].cells), "hello");
    assert_eq!((snap.cursor.row, snap.cursor.col), (0, 5));

    // Scroll off top pushes row 0 into scrollback and rotates GPU row slots.
    term.write(b"\r\nL1\r\nL2\r\nL3\r\nL4");
    let scrolled = term.take_snapshot(false);
    assert_eq!(scrolled.scrollback_len, 1);
    assert_eq!(term.scrollback_len(), 1);
    assert_eq!(term.scrollback_slice(0, 1)[0].plain_text(), "hello");
    let unique_slots: HashSet<u16> = scrolled.row_slots.iter().copied().collect();
    assert_eq!(unique_slots.len(), 4);
    assert_eq!(term.visible_lines_text(), vec!["L1", "L2", "L3", "L4"]);
}

#[test]
fn seed_recovers_cleanly_from_altscreen_reverse_and_mid_escape_and_suppresses_osc52() {
    let mut term = VtTerminal::new(3, 12).expect("create terminal");
    term.set_default_colors(0xeceff4, 0x101418);
    term.set_palette_color(1, 0xcc3333);
    term.set_palette_color(200, 0x111111);
    term.set_bold_highbright(true);

    // Leave libvterm in alt screen, reverse video, and an unfinished OSC sequence.
    term.write(b"\x1b[?1049h\x1b[?5hALT\x1b]2;unterminated");
    assert!(term.take_snapshot(false).alt_screen);

    let rows = vec![
        b"hist0".to_vec(),
        b"row0".to_vec(),
        b"row1\x1b]52;c;c2VjcmV0\x07".to_vec(),
        b"row2".to_vec(),
    ];
    term.seed(&SeedState {
        rows: &rows,
        cursor_row: 1,
        cursor_col: 3,
        cursor_visible: false,
        cursor_shape: CursorShape::Bar,
        cursor_blink: true,
        application_cursor: true,
        application_keypad: true,
    });

    let snap = term.take_snapshot(false);
    assert!(snap.full_redraw);
    assert!(!snap.alt_screen);
    assert!(!snap.reverse_video);
    assert_eq!(snap.scrollback_len, 1);
    assert_eq!(snap.cursor.row, 1);
    assert_eq!(snap.cursor.col, 3);
    assert!(!snap.cursor.visible);
    assert_eq!(snap.cursor.shape, CursorShape::Bar);
    assert!(snap.cursor.blink);
    assert_eq!(term.visible_lines_text(), vec!["row0", "row1", "row2"]);
    // Preserved default colors survive the fresh RawVTerm created during seed.
    assert_eq!(snap.dirty_rows[0].cells[0].bg_rgb, 0x101418);
    // `DECCKM` cursor key (VTERM_KEY_UP == 5) encodes as SS3 A.
    assert_eq!(term.encode_key(5, MOD_NONE), b"\x1bOA");

    // Primary-screen scrollback keeps working after seeding from alt screen.
    term.write(b"\r\n\r\nmore\r\nlines");
    assert!(term.scrollback_len() > 1);

    // Live OSC 52 delivers valid text and rejects malformed/empty payloads.
    let bad = term.write(b"\x1b]52;c;!!!\x07\x1b]52;c;\x07");
    assert!(bad.clipboard_writes.is_empty());
    let live = term.write(b"\x1b]52;c;bGl2ZQ==\x07");
    assert_eq!(live.clipboard_writes, vec!["live"]);

    // Replay suppresses complete AND cut OSC 52 sequences plus replayed BELs.
    let bells_before = term.take_snapshot(false).bell_count;
    term.write_replay(b"\x07\x1b]52;c;c2VjcmV0");
    let after_cut = term.write(b"\x07");
    assert!(after_cut.clipboard_writes.is_empty());
    // Only the live BEL (not the replayed BEL) counts if emitted outside OSC; no clipboard copy.
    assert!(term.take_snapshot(false).bell_count <= bells_before + 1);
}

#[test]
fn scroll_plus_osc_in_one_write_records_final_row_and_clear_screen_drops_links() {
    let mut term = VtTerminal::new(3, 20).expect("create terminal");
    let _ = term.take_snapshot(false);

    // Fill all 3 rows, then scroll and emit OSC 133 + OSC 8 in the same write.
    term.write(b"L0\r\nL1\r\nL2");
    let _ = term.take_snapshot(false);
    let out = term.write(b"\r\n\x1b]133;A\x07\x1b]8;;https://example.org\x07ok\x1b]8;;\x07");
    assert!(out.dirty);
    let snap = term.take_snapshot(false);
    assert_eq!(snap.prompt_marks.len(), 1);
    assert_eq!(snap.prompt_marks[0].row, 2);
    assert_eq!(snap.links.len(), 1);
    assert_eq!(snap.links[0].row, 2);
    assert_eq!(snap.links[0].start_col, 0);
    assert_eq!(snap.links[0].end_col, 2);

    // Standalone OSC 133 write marks dirty.
    let mark_only = term.write(b"\x1b]133;B\x07");
    assert!(mark_only.dirty);
    let _ = term.take_snapshot(false);

    // Full-screen clear drops stale links and prompt marks.
    term.write(b"\x1b[2J");
    let cleared = term.take_snapshot(false);
    assert!(cleared.links.is_empty());
    assert!(cleared.prompt_marks.is_empty());
}

#[test]
fn multiline_output_and_wrapped_commands_preserve_osc8_links_and_osc133_prompts() {
    // Regression: under `VTERM_DAMAGE_SCROLL`, `libvterm` merges multi-row output into one
    // bounding box; untouched OSC 8 links and wrapped OSC 133 prompts must survive while real
    // overwrites clear them.
    let mut term = VtTerminal::new(4, 20).expect("create terminal");
    let _ = term.take_snapshot(false);

    term.write(b"See \x1b]8;;https://example.org\x07docs\x1b]8;;\x07.\r\nNext line");
    let snap = term.take_snapshot(false);
    assert_eq!(snap.links.len(), 1);
    assert_eq!(snap.links[0].row, 0);
    assert_eq!(snap.links[0].start_col, 4);
    assert_eq!(snap.links[0].end_col, 8);
    assert_eq!(snap.links[0].uri, "https://example.org");

    // A later multi-row write whose bounding box spans row 0 keeps the untouched link intact.
    term.write(b"\x1b[1;10H!\r\nMore output");
    assert_eq!(term.take_snapshot(false).links.len(), 1);

    // Overwriting the link cells drops the stale link.
    term.write(b"\x1b[1;5HXXXX");
    assert!(term.take_snapshot(false).links.is_empty());

    // Wrapped command after OSC 133;A on a narrow 10-column terminal keeps the prompt mark.
    let mut narrow = VtTerminal::new(4, 10).expect("create narrow terminal");
    let _ = narrow.take_snapshot(false);
    narrow.write(b"\x1b]133;A\x07$ echo 1234567890");
    let wrapped = narrow.take_snapshot(false);
    assert_eq!(wrapped.prompt_marks.len(), 1);
    assert_eq!(wrapped.prompt_marks[0].row, 0);
    assert_eq!(wrapped.prompt_marks[0].col, 0);

    // Erasing row 0 clears its prompt mark.
    narrow.write(b"\x1b[1;1H\x1b[2K");
    assert!(narrow.take_snapshot(false).prompt_marks.is_empty());
}

#[test]
fn handles_properties_altscreen_resize_reset_and_input() {
    let mut term = VtTerminal::new(4, 10).expect("create terminal");
    let _ = term.take_snapshot(false);
    let gen0 = term.generation();

    term.set_default_colors(0xffffff, 0x000000);
    term.set_palette_color(2, 0x00aa00);
    term.set_bold_highbright(true);
    assert!(term.generation() > gen0);
    let _ = term.take_snapshot(false);

    // Properties, bell, DECSCUSR underline, mouse drag, focus reporting.
    let outcome = term
        .write(b"\x1b]2;mytitle\x07\x1b]1;myicon\x07\x07\x1b[4 q\x1b[?5h\x1b[?1002h\x1b[?1004h");
    assert!(outcome.bell_rang);
    let snap = term.take_snapshot(false);
    assert_eq!(snap.title, "mytitle");
    assert_eq!(snap.icon_name, "myicon");
    assert_eq!(snap.bell_count, 1);
    assert_eq!(snap.cursor.shape, CursorShape::Underline);
    assert!(!snap.cursor.blink);
    assert!(snap.reverse_video);
    assert_eq!(snap.mouse_tracking, MouseTrackingLevel::Drag);
    assert!(snap.focus_reporting);

    // Move cursor away from (0, 0), enter alt screen, then verify hard reset restores (0, 0)
    // and primary scrollback.
    term.write(b"\x1b[?1049h\x1b[3;5H\x1b[?1003h");
    let alt = term.take_snapshot(false);
    assert!(alt.alt_screen);
    assert_eq!(alt.mouse_tracking, MouseTrackingLevel::Move);
    assert_eq!((alt.cursor.row, alt.cursor.col), (2, 4));

    term.reset(true);
    let after_reset = term.take_snapshot(false);
    assert!(after_reset.full_redraw);
    assert!(!after_reset.alt_screen);
    assert_eq!((after_reset.cursor.row, after_reset.cursor.col), (0, 0));

    // Soft reset from alt screen and reverse video restores primary scrollback and clears modes.
    term.write(b"\x1b[?1049h\x1b[?5hALT");
    assert!(term.take_snapshot(false).alt_screen);
    term.reset(false);
    let after_soft = term.take_snapshot(false);
    assert!(!after_soft.alt_screen);
    assert!(!after_soft.reverse_video);
    term.write(b"\r\n\r\n\r\n\r\n\r\nafter-soft");
    assert!(term.scrollback_len() > 0);

    // Resize ignores zero/unchanged sizes and updates non-reflow dimensions cleanly.
    term.resize(0, 10);
    term.resize(4, 10);
    term.resize(6, 12);
    assert_eq!(term.size(), (6, 12));
    let resized = term.take_snapshot(false);
    assert!(resized.full_redraw);
    assert_eq!((resized.rows, resized.cols), (6, 12));

    // Input encoding and bracketed paste.
    assert_eq!(term.encode_unichar('d', MOD_CTRL), b"\x04");
    assert_eq!(term.encode_key(1, MOD_NONE), b"\r");
    term.write(b"\x1b[?2004h");
    assert_eq!(term.paste_boundary(true), b"\x1b[200~");
    assert_eq!(term.paste_boundary(false), b"\x1b[201~");
}

#[test]
fn extracts_selection_preserving_soft_wrap_spaces_and_wide_glyph_snapping() {
    let mut term = VtTerminal::new(3, 6).expect("create terminal");
    // Written trailing space at soft wrap (`hello ` on row 0, `world` on row 1).
    term.write("hello world\r\nXY\r\n中Z".as_bytes());
    let _ = term.take_snapshot(false);
    assert_eq!(term.scrollback_len(), 1);

    // Push `world` into scrollback too.
    term.write(b"\r\nEND");
    assert_eq!(term.scrollback_len(), 2);

    // Selecting across soft-wrapped `hello ` + `world` keeps the written space.
    assert_eq!(term.extract_text(0, 0, 1, 4), "hello world");
    // Reversed endpoints normalize identically.
    assert_eq!(term.extract_text(1, 4, 0, 0), "hello world");
    // Hard break inserts a newline and preserves CJK wide glyph.
    assert_eq!(term.extract_text(2, 0, 3, 2), "XY\n中Z");
    // Starting selection on the trailing half of `中` (col 1) snaps left to include `中`.
    assert_eq!(term.extract_text(3, 1, 3, 2), "中Z");
    // Out-of-bounds end line clamps cleanly to the last line's end.
    assert_eq!(term.extract_text(4, 0, 99, 0), "END");
    // Out-of-bounds start line returns empty.
    assert_eq!(term.extract_text(999, 0, 1000, 0), "");
}

#[test]
fn deterministic_seeded_fuzz_preserves_slot_permutation_and_bounds() {
    let mut term = VtTerminal::with_max_scrollback(8, 20, 64).expect("create terminal");
    let mut state: u64 = 0x5eed_cafe_1234_5678;
    let mut next_u64 = || {
        state ^= state << 13;
        state ^= state >> 7;
        state ^= state << 17;
        state
    };

    let fragments: &[&[u8]] = &[
        b"hello world 123456789012345\r\n",
        b"\x1b[1;32mcolor\x1b[0m ",
        b"\x1b[2J\x1b[H",
        b"\x1b[1;6r\x1b[6;1H\n\n",
        b"\x1b[?1049hALT\x1b[?1049l",
        b"\x1b[5 q\x1b[?25l\x1b[?25h",
        b"\x1b]2;title\x07\x1b]133;A\x07",
        b"\x1b]8;;https://example.org\x07url\x1b]8;;\x07",
        b"\x1b]52;c;Zm9v\x07",
        b"\x1b[3J",
        "\u{4E2D}\u{6587}\u{1F600}\r\n".as_bytes(),
    ];

    for step in 0..120 {
        let r = next_u64();
        if r % 19 == 0 {
            let new_rows = 4 + (r % 12) as u16;
            let new_cols = 8 + ((r >> 8) % 32) as u16;
            term.resize(new_rows, new_cols);
        } else {
            let frag = fragments[(r as usize) % fragments.len()];
            let _ = term.write(frag);
        }
        if step % 3 == 0 {
            let snap = term.take_snapshot(false);
            let unique: HashSet<u16> = snap.row_slots.iter().copied().collect();
            assert_eq!(unique.len(), usize::from(snap.rows));
            assert!(snap.scrollback_len <= 64);
        }
    }
}
