use crate::damage::DamageTracker;
use crate::vterm_sys::VtRect;

#[test]
fn tracks_rect_damage_including_preceding_row_and_clears_after_take() {
    let mut tracker = DamageTracker::new(4, 10);
    assert!(tracker.has_damage());
    let first = tracker.take(false);
    assert!(first.full_redraw);
    assert_eq!(first.dirty_rows, vec![0, 1, 2, 3]);
    assert_eq!(first.row_slots, vec![0, 1, 2, 3]);
    assert!(!tracker.has_damage());

    // Damaging rows 2..3 also marks row 1 so its soft_wrapped flag stays current.
    tracker.mark_rect(VtRect {
        start_row: 2,
        end_row: 3,
        start_col: 0,
        end_col: 5,
    });
    assert!(tracker.has_damage());
    let delta = tracker.take(false);
    assert!(!delta.full_redraw);
    assert_eq!(delta.dirty_rows, vec![1, 2]);
    assert!(!tracker.has_damage());

    let forced = tracker.take(true);
    assert!(forced.full_redraw);
    assert_eq!(forced.dirty_rows, vec![0, 1, 2, 3]);
}

#[test]
fn rotates_row_slots_on_full_width_vertical_scroll_up_and_down() {
    let mut tracker = DamageTracker::new(5, 10);
    let _ = tracker.take(false);

    // Mark row 1 dirty before scrolling rows 0..4 up by 1; its dirty bit rotates to row 0 while
    // vacated row 3 and boundary row 2 also mark dirty.
    tracker.mark_rect(VtRect {
        start_row: 1,
        end_row: 2,
        start_col: 0,
        end_col: 3,
    });
    let handled = tracker.record_moverect(
        VtRect {
            start_row: 0,
            end_row: 3,
            start_col: 0,
            end_col: 10,
        },
        VtRect {
            start_row: 1,
            end_row: 4,
            start_col: 0,
            end_col: 10,
        },
    );
    assert!(handled);
    let up = tracker.take(false);
    assert_eq!(up.row_slots, vec![1, 2, 3, 0, 4]);
    assert_eq!(up.dirty_rows, vec![0, 2, 3]);

    // Sub-region scroll down inside rows 1..4 by 1; boundary row 0, vacated row 1, and bottom
    // moved row 3 (preceding untouched row 4) mark dirty.
    let handled_down = tracker.record_moverect(
        VtRect {
            start_row: 2,
            end_row: 4,
            start_col: 0,
            end_col: 10,
        },
        VtRect {
            start_row: 1,
            end_row: 3,
            start_col: 0,
            end_col: 10,
        },
    );
    assert!(handled_down);
    let down = tracker.take(false);
    assert_eq!(down.dirty_rows, vec![0, 1, 3]);
}

#[test]
fn falls_back_safely_for_partial_width_and_out_of_bounds_moves() {
    let mut tracker = DamageTracker::new(4, 10);
    let _ = tracker.take(false);

    // Extreme i32 coordinates must fail bounds check without signed overflow.
    assert!(!tracker.record_moverect(
        VtRect {
            start_row: i32::MIN,
            end_row: i32::MAX,
            start_col: 0,
            end_col: 10,
        },
        VtRect {
            start_row: 0,
            end_row: 2,
            start_col: 0,
            end_col: 10,
        },
    ));
    let _ = tracker.take(false);

    let partial = tracker.record_moverect(
        VtRect {
            start_row: 0,
            end_row: 2,
            start_col: 1,
            end_col: 9,
        },
        VtRect {
            start_row: 1,
            end_row: 3,
            start_col: 1,
            end_col: 9,
        },
    );
    assert!(!partial);
    let plan = tracker.take(false);
    assert_eq!(plan.row_slots, vec![0, 1, 2, 3]);
    assert_eq!(plan.dirty_rows, vec![0, 1]);

    tracker.resize(2, 5);
    assert_eq!(tracker.row_slots(), &[0, 1]);
    tracker.mark_all();
    assert_eq!(tracker.take(false).dirty_rows, vec![0, 1]);
}
