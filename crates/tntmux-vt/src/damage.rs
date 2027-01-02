//! Screen damage tracking and full-width row-slot rotation for incremental GPU uploads.

use crate::vterm_sys::VtRect;

/// Result returned when draining pending damage for a render snapshot.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct DirtyPlan {
    /// True when the renderer must treat every row as replaced (initial frame, resize, or reset).
    pub full_redraw: bool,
    /// Current GPU row-slot index for each screen row `0..rows`.
    pub row_slots: Vec<u16>,
    /// Sorted screen row indices whose cells changed since the last snapshot.
    pub dirty_rows: Vec<u16>,
}

/// Tracks which rows need cell uploads and rotates GPU row slots on full-width scrolls.
#[derive(Debug, Clone)]
pub struct DamageTracker {
    rows: usize,
    cols: usize,
    full_redraw: bool,
    dirty: Vec<bool>,
    row_slots: Vec<u16>,
}

impl DamageTracker {
    /// Creates a tracker sized for `rows` by `cols`, initially marked for a full redraw.
    pub fn new(rows: u16, cols: u16) -> Self {
        let row_count = usize::from(rows);
        Self {
            rows: row_count,
            cols: usize::from(cols),
            full_redraw: true,
            dirty: vec![true; row_count],
            row_slots: (0..rows).collect(),
        }
    }

    /// Resets geometry and marks the entire screen dirty for the next snapshot.
    pub fn resize(&mut self, rows: u16, cols: u16) {
        let row_count = usize::from(rows);
        self.rows = row_count;
        self.cols = usize::from(cols);
        self.full_redraw = true;
        self.dirty = vec![true; row_count];
        self.row_slots = (0..rows).collect();
    }

    /// Marks every row dirty and flags a full redraw.
    pub fn mark_all(&mut self) {
        self.full_redraw = true;
        self.dirty.fill(true);
    }

    /// Marks every row covered by `rect` as dirty, plus the row immediately before `start_row`
    /// because a row's `soft_wrapped` flag depends on the following row's continuation bit.
    pub fn mark_rect(&mut self, rect: VtRect) {
        if self.rows == 0 {
            return;
        }
        let start = rect.start_row.max(0) as usize;
        let end = rect.end_row.max(0).min(self.rows as i32) as usize;
        if start < end && start > 0 {
            self.dirty[start - 1] = true;
        }
        for row in start..end {
            self.dirty[row] = true;
        }
    }

    /// Applies a `moverect` scroll by rotating `row_slots` and `dirty` flags in lockstep when the
    /// move is a pure full-width vertical shift inside the screen.
    ///
    /// Returns `true` if handled via row-slot rotation, or `false` after marking `dest` dirty so
    /// the caller falls back to normal damage.
    pub fn record_moverect(&mut self, dest: VtRect, src: VtRect) -> bool {
        let in_bounds = dest.start_row >= 0
            && src.start_row >= 0
            && dest.end_row <= self.rows as i32
            && src.end_row <= self.rows as i32
            && dest.end_row > dest.start_row
            && src.end_row > src.start_row;
        if !in_bounds {
            self.mark_rect(dest);
            return false;
        }

        let full_width = dest.start_col == 0
            && src.start_col == 0
            && dest.end_col == self.cols as i32
            && src.end_col == self.cols as i32;
        let same_height = (dest.end_row - dest.start_row) == (src.end_row - src.start_row);
        let vertical_only = dest.start_row != src.start_row && same_height;

        if !(full_width && vertical_only) {
            self.mark_rect(dest);
            return false;
        }

        let d_start = dest.start_row as usize;
        let d_end = dest.end_row as usize;
        let s_start = src.start_row as usize;
        let s_end = src.end_row as usize;

        // Rotate the contiguous region spanning both `src` and `dest` so `row_slots` always stays
        // a strict permutation of `0..rows` with zero duplicate or lost GPU slots.
        let region_start = d_start.min(s_start);
        let region_end = d_end.max(s_end);
        let count = region_end - region_start;
        if s_start > d_start {
            // Scroll up: rows move toward smaller indices (`s_start..s_end` -> `d_start..d_end`).
            let shift = s_start - d_start;
            if shift < count {
                self.row_slots[region_start..region_end].rotate_left(shift);
                self.dirty[region_start..region_end].rotate_left(shift);
                for row in d_end..region_end {
                    self.dirty[row] = true;
                }
                if region_start > 0 {
                    self.dirty[region_start - 1] = true;
                }
                if d_end > 0 {
                    self.dirty[d_end - 1] = true;
                }
                return true;
            }
        } else {
            // Scroll down: rows move toward larger indices (`s_start..s_end` -> `d_start..d_end`).
            let shift = d_start - s_start;
            if shift < count {
                self.row_slots[region_start..region_end].rotate_right(shift);
                self.dirty[region_start..region_end].rotate_right(shift);
                for row in region_start..d_start {
                    self.dirty[row] = true;
                }
                if region_start > 0 {
                    self.dirty[region_start - 1] = true;
                }
                if d_end > 0 && d_end < self.rows {
                    self.dirty[d_end - 1] = true;
                }
                return true;
            }
        }

        self.mark_rect(dest);
        false
    }

    /// Returns whether any row or full-redraw flag is pending.
    pub fn has_damage(&self) -> bool {
        self.full_redraw || self.dirty.iter().any(|&flag| flag)
    }

    /// Returns the current GPU slot table without clearing pending damage.
    pub fn row_slots(&self) -> &[u16] {
        &self.row_slots
    }

    /// Drains pending damage into a [`DirtyPlan`] and clears dirty bits.
    pub fn take(&mut self, force_full: bool) -> DirtyPlan {
        let full_redraw = self.full_redraw || force_full;
        let dirty_rows: Vec<u16> = if full_redraw {
            (0..self.rows as u16).collect()
        } else {
            self.dirty
                .iter()
                .enumerate()
                .filter_map(|(idx, &flag)| flag.then_some(idx as u16))
                .collect()
        };
        self.full_redraw = false;
        self.dirty.fill(false);
        DirtyPlan {
            full_redraw,
            row_slots: self.row_slots.clone(),
            dirty_rows,
        }
    }
}
