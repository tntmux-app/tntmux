use crate::links::{LinkTracker, PromptMarkKind};
use crate::scrollback::blank_default_cell;
use crate::vterm_sys::{VtCell, VtRect};

fn make_row(text: &str, cols: usize) -> Vec<VtCell> {
    let mut cells = vec![blank_default_cell(); cols];
    for (idx, ch) in text.chars().take(cols).enumerate() {
        cells[idx].chars[0] = u32::from(ch);
        cells[idx].width = 1;
    }
    cells
}

#[test]
fn records_osc8_links_and_osc133_prompt_marks_and_shifts_on_scroll() {
    let mut tracker = LinkTracker::new(5, 80);

    // Orphan non-initial fragment before any initial fragment is ignored.
    assert!(!tracker.on_osc_fragment(133, b"A", false, true, 0, 0));
    assert!(tracker.prompt_marks().is_empty());

    // Fragmented OSC 8 open and close on row 2.
    assert!(!tracker.on_osc_fragment(8, b"id=k1;https://ex", true, false, 2, 4));
    assert!(!tracker.on_osc_fragment(8, b"ample.com", false, true, 2, 4));
    assert!(tracker.on_osc_fragment(8, b";", true, true, 2, 15));
    tracker.reconcile_damage(&[], |row| {
        if row == 2 {
            make_row("    example.com", 80)
        } else {
            make_row("", 80)
        }
    });
    assert_eq!(tracker.links().len(), 1);
    let link = &tracker.links()[0];
    assert_eq!(link.row, 2);
    assert_eq!(link.start_col, 4);
    assert_eq!(link.end_col, 15);
    assert_eq!(link.id.as_deref(), Some("k1"));
    assert_eq!(link.uri, "https://example.com");

    // All four OSC 133 mark kinds plus an ignored command.
    assert!(tracker.on_osc_fragment(133, b"A", true, true, 1, 0));
    assert!(tracker.on_osc_fragment(133, b"B", true, true, 1, 2));
    assert!(tracker.on_osc_fragment(133, b"C", true, true, 2, 0));
    assert!(tracker.on_osc_fragment(133, b"D;0", true, true, 3, 0));
    assert!(!tracker.on_osc_fragment(133, b"Z", true, true, 3, 0));
    assert!(!tracker.on_osc_fragment(999, b"ignored", true, true, 0, 0));
    assert_eq!(tracker.prompt_marks().len(), 4);
    assert_eq!(tracker.prompt_marks()[0].kind, PromptMarkKind::PromptStart);
    assert_eq!(tracker.prompt_marks()[1].kind, PromptMarkKind::CommandStart);
    assert_eq!(
        tracker.prompt_marks()[2].kind,
        PromptMarkKind::CommandExecuted
    );
    assert_eq!(
        tracker.prompt_marks()[3].kind,
        PromptMarkKind::CommandFinished
    );

    // Scroll region 0..5 up by 2 drops row 1 marks and shifts row 2 -> 0, row 3 -> 1.
    tracker.shift_rows(0, 5, -2);
    assert_eq!(tracker.links()[0].row, 0);
    assert_eq!(tracker.prompt_marks().len(), 2);
    assert_eq!(tracker.prompt_marks()[0].row, 0);
    assert_eq!(tracker.prompt_marks()[1].row, 1);

    // Reconciling a merged bounding box whose link cells are unchanged preserves the link.
    let merged = [VtRect {
        start_row: 0,
        end_row: 2,
        start_col: 0,
        end_col: 80,
    }];
    tracker.reconcile_damage(&merged, |row| match row {
        0 => make_row("    example.com", 80),
        1 => make_row("done", 80),
        _ => make_row("", 80),
    });
    assert_eq!(tracker.links().len(), 1);
    assert_eq!(tracker.prompt_marks().len(), 2);

    // Overwriting link columns invalidates the overlapped link without removing non-blank prompts.
    let overwrite = [VtRect {
        start_row: 0,
        end_row: 1,
        start_col: 4,
        end_col: 15,
    }];
    tracker.reconcile_damage(&overwrite, |row| match row {
        0 => make_row("    REPLACED...", 80),
        _ => make_row("done", 80),
    });
    assert!(tracker.links().is_empty());
    assert_eq!(tracker.prompt_marks().len(), 2);

    // Full-screen erase with blank rows clears prompt marks and any dangling open link.
    assert!(!tracker.on_osc_fragment(8, b";https://open.example", true, true, 0, 0));
    let full = [VtRect {
        start_row: 0,
        end_row: 5,
        start_col: 0,
        end_col: 80,
    }];
    tracker.reconcile_damage(&full, |_| make_row("", 80));
    assert!(tracker.prompt_marks().is_empty());
    assert!(!tracker.on_osc_fragment(8, b";", true, true, 0, 5));

    tracker.resize(3, 40);
    assert!(tracker.links().is_empty());
    assert!(tracker.prompt_marks().is_empty());
}

#[test]
fn drops_oversized_or_malformed_osc_payloads() {
    let mut tracker = LinkTracker::new(4, 40);
    let huge = vec![b'a'; 5000];
    tracker.on_osc_fragment(8, &huge, true, true, 0, 0);
    tracker.on_osc_fragment(8, b"no-semicolon", true, true, 0, 0);
    tracker.on_osc_fragment(8, &[0xff, b';', b'a'], true, true, 0, 0);
    tracker.on_osc_fragment(133, b"", true, true, 0, 0);
    tracker.on_osc_fragment(133, b"A", true, true, 10, 0);
    assert!(tracker.links().is_empty());
    assert!(tracker.prompt_marks().is_empty());
}
