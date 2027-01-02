//! Bounded scrollback history ring storing packed cells and soft-wrap flags.

use std::collections::VecDeque;

use crate::vterm_sys::{FLAG_DEFAULT_BG, FLAG_DEFAULT_FG, VtCell};

/// Default maximum scrollback lines retained per terminal pane beyond the live screen.
pub const DEFAULT_MAX_SCROLLBACK: usize = 4_000;

/// Creates an unwritten blank cell using default terminal foreground and background colors.
pub fn blank_default_cell() -> VtCell {
    VtCell {
        chars: [0; crate::vterm_sys::MAX_CHARS_PER_CELL],
        fg_rgb: 0,
        bg_rgb: 0,
        flags: FLAG_DEFAULT_FG | FLAG_DEFAULT_BG,
        width: 1,
        _pad: [0; 3],
    }
}

fn is_unwritten_default_blank(cell: &VtCell) -> bool {
    cell.chars[0] == 0 && cell.width == 1 && cell.flags == (FLAG_DEFAULT_FG | FLAG_DEFAULT_BG)
}

/// One historical line scrolled off the top of the primary screen.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ScrollbackLine {
    /// Packed cells captured when the line left the primary screen (trailing unwritten default
    /// blanks trimmed to keep memory bounded across multi-window workspaces).
    pub cells: Vec<VtCell>,
    /// True when this line soft-wrapped onto the following line.
    pub soft_wrapped: bool,
}

impl ScrollbackLine {
    /// Renders this line's cells as plain text with trailing spaces trimmed.
    pub fn plain_text(&self) -> String {
        cells_to_plain_text(&self.cells)
    }
}

/// Converts a slice of [`VtCell`] values into plain text, trimming all trailing spaces.
pub fn cells_to_plain_text(cells: &[VtCell]) -> String {
    let mut out = cells_to_text_raw(cells, false);
    let trimmed_len = out.trim_end_matches(' ').len();
    out.truncate(trimmed_len);
    out
}

/// Converts a slice of [`VtCell`] values into plain text, trimming only trailing unwritten cells
/// (`chars[0] == 0`) while preserving explicitly written spaces (`chars[0] == 0x20`).
pub fn cells_to_text_preserving_written_spaces(cells: &[VtCell]) -> String {
    cells_to_text_raw(cells, true)
}

fn cells_to_text_raw(cells: &[VtCell], trim_unwritten_tail: bool) -> String {
    let effective_len = if trim_unwritten_tail {
        cells
            .iter()
            .rposition(|cell| cell.chars[0] != 0)
            .map_or(0, |idx| idx + 1)
    } else {
        cells.len()
    };
    let mut out = String::with_capacity(effective_len);
    for cell in &cells[..effective_len] {
        if cell.width == 0 {
            continue;
        }
        if cell.chars[0] == 0 {
            out.push(' ');
            continue;
        }
        for &cp in &cell.chars {
            if cp == 0 {
                break;
            }
            if let Some(ch) = char::from_u32(cp) {
                out.push(ch);
            }
        }
    }
    out
}

/// Bounded FIFO ring of scrollback lines (`front` is oldest, `back` is newest).
#[derive(Debug, Clone)]
pub struct ScrollbackRing {
    max_lines: usize,
    lines: VecDeque<ScrollbackLine>,
}

impl ScrollbackRing {
    /// Creates an empty ring retaining at most `max_lines` lines.
    pub fn new(max_lines: usize) -> Self {
        Self {
            max_lines,
            lines: VecDeque::new(),
        }
    }

    /// Returns the number of stored history lines.
    pub fn len(&self) -> usize {
        self.lines.len()
    }

    /// Returns `true` when no history lines are stored.
    pub fn is_empty(&self) -> bool {
        self.lines.is_empty()
    }

    /// Appends one scrolled-off line, trimming trailing unwritten default blanks, and evicting the
    /// oldest line when at capacity.
    pub fn push(&mut self, cells: &[VtCell], soft_wrapped: bool) {
        if self.max_lines == 0 {
            return;
        }
        if self.lines.len() >= self.max_lines {
            self.lines.pop_front();
        }
        let trimmed_len = cells
            .iter()
            .rposition(|c| !is_unwritten_default_blank(c))
            .map_or(0, |idx| idx + 1);
        self.lines.push_back(ScrollbackLine {
            cells: cells[..trimmed_len].to_vec(),
            soft_wrapped,
        });
    }

    /// Pops the newest line into `out_cells`, padding with default-color blank cells and clearing
    /// any half-clipped wide glyph at the truncated right edge.
    pub fn pop_into(&mut self, out_cells: &mut [VtCell]) -> bool {
        let Some(line) = self.lines.pop_back() else {
            return false;
        };
        let blank = blank_default_cell();
        let count = line.cells.len().min(out_cells.len());
        out_cells[..count].copy_from_slice(&line.cells[..count]);
        for cell in &mut out_cells[count..] {
            *cell = blank;
        }
        if let Some(last) = out_cells.last_mut()
            && last.width == 2
        {
            *last = blank;
        }
        true
    }

    /// Discards every stored scrollback line.
    pub fn clear(&mut self) {
        self.lines.clear();
    }

    /// Returns the history line at oldest-first `index`.
    pub fn get(&self, index: usize) -> Option<&ScrollbackLine> {
        self.lines.get(index)
    }

    /// Returns up to `count` lines starting `from_bottom` lines before the newest entry, in
    /// top-to-bottom display order.
    pub fn slice_from_bottom(&self, from_bottom: usize, count: usize) -> Vec<ScrollbackLine> {
        if count == 0 || self.lines.is_empty() {
            return Vec::new();
        }
        let len = self.lines.len();
        let end = len.saturating_sub(from_bottom);
        let start = end.saturating_sub(count);
        self.lines.range(start..end).cloned().collect()
    }
}
