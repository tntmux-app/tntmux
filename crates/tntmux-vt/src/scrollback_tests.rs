use crate::scrollback::{
    ScrollbackRing, blank_default_cell, cells_to_plain_text,
    cells_to_text_preserving_written_spaces,
};
use crate::vterm_sys::{FLAG_DEFAULT_BG, FLAG_DEFAULT_FG, VtCell};

fn make_cells(text: &str) -> Vec<VtCell> {
    text.chars()
        .map(|ch| {
            let mut c = blank_default_cell();
            c.chars[0] = u32::from(ch);
            c.width = 1;
            c
        })
        .collect()
}

#[test]
fn evicts_oldest_trims_trailing_blanks_and_slices_from_bottom() {
    let mut ring = ScrollbackRing::new(3);
    assert!(ring.is_empty());
    assert!(ring.slice_from_bottom(0, 2).is_empty());

    let mut padded = make_cells("L1");
    padded.extend(vec![blank_default_cell(); 20]);
    ring.push(&padded, false);
    assert_eq!(ring.get(0).unwrap().cells.len(), 2);

    ring.push(&make_cells("L2"), true);
    ring.push(&make_cells("L3"), false);
    ring.push(&make_cells("L4"), false);

    assert_eq!(ring.len(), 3);
    assert_eq!(ring.get(0).unwrap().plain_text(), "L2");
    assert!(ring.get(0).unwrap().soft_wrapped);
    assert_eq!(ring.get(2).unwrap().plain_text(), "L4");

    let latest_two: Vec<String> = ring
        .slice_from_bottom(0, 2)
        .into_iter()
        .map(|l| l.plain_text())
        .collect();
    assert_eq!(latest_two, vec!["L3", "L4"]);

    let scrolled_up: Vec<String> = ring
        .slice_from_bottom(1, 2)
        .into_iter()
        .map(|l| l.plain_text())
        .collect();
    assert_eq!(scrolled_up, vec!["L2", "L3"]);
    assert!(ring.slice_from_bottom(0, 0).is_empty());
}

#[test]
fn pops_with_default_color_padding_and_clears_split_wide_glyph_at_edge() {
    let mut zero = ScrollbackRing::new(0);
    zero.push(&make_cells("ignored"), false);
    assert!(zero.is_empty());

    let mut ring = ScrollbackRing::new(4);
    ring.push(&make_cells("hi"), false);

    let mut out = vec![VtCell::default(); 5];
    out[4].chars[0] = u32::from('Z');
    out[4].width = 1;
    assert!(ring.pop_into(&mut out));
    assert_eq!(cells_to_plain_text(&out), "hi");
    assert_eq!(out[4].chars[0], 0);
    assert_eq!(out[4].flags, FLAG_DEFAULT_FG | FLAG_DEFAULT_BG);
    assert!(!ring.pop_into(&mut out));

    // Wide glyph at col 2..4 truncated to 3 cols clears half-clipped col 2.
    let mut wide_row = make_cells("AB");
    let mut lead = blank_default_cell();
    lead.chars[0] = u32::from('中');
    lead.width = 2;
    let mut trail = blank_default_cell();
    trail.width = 0;
    wide_row.push(lead);
    wide_row.push(trail);
    ring.push(&wide_row, false);
    let mut narrow = vec![blank_default_cell(); 3];
    assert!(ring.pop_into(&mut narrow));
    assert_eq!(narrow[2].chars[0], 0);
    assert_eq!(narrow[2].width, 1);

    // Written space vs unwritten trailing cell.
    let mut row = make_cells("hi ");
    row.push(blank_default_cell());
    assert_eq!(cells_to_plain_text(&row), "hi");
    assert_eq!(cells_to_text_preserving_written_spaces(&row), "hi ");

    ring.push(&make_cells("a"), false);
    ring.clear();
    assert!(ring.is_empty());
}
