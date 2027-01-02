//! High-level safe terminal emulator state over [`crate::vterm_sys::RawVTerm`].

use crate::damage::DamageTracker;
use crate::links::LinkTracker;
use crate::osc52::Osc52Tracker;
use crate::scrollback::{
    DEFAULT_MAX_SCROLLBACK, ScrollbackLine, ScrollbackRing, cells_to_plain_text,
    cells_to_text_preserving_written_spaces,
};
use crate::snapshot::{
    CursorShape, CursorSnapshot, MouseTrackingLevel, RenderSnapshot, SnapshotRow,
};
use crate::vterm_sys::{MAX_COLS, MAX_ROWS, RawVTerm, VtCell, VtHandler, VtProp, VtRect};

/// Result returned by [`VtTerminal::write`].
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct WriteOutcome {
    /// True when the screen, cursor, properties, or scrollback changed.
    pub dirty: bool,
    /// Monotonic state generation after this write.
    pub generation: u64,
    /// True when at least one bell occurred during this write.
    pub bell_rang: bool,
    /// Live OSC 52 clipboard writes completed during this write (empty during replays).
    pub clipboard_writes: Vec<String>,
}

/// Parameters for seeding a terminal from a tmux `capture-pane` snapshot.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct SeedState<'a> {
    /// Captured rows as raw bytes in top-to-bottom order (history lines followed by visible rows).
    pub rows: &'a [Vec<u8>],
    /// Zero-based cursor row on the visible screen.
    pub cursor_row: u16,
    /// Zero-based cursor column on the visible screen.
    pub cursor_col: u16,
    /// Cursor visibility (`DECTCEM`).
    pub cursor_visible: bool,
    /// DECSCUSR cursor shape.
    pub cursor_shape: CursorShape,
    /// DECSCUSR cursor blink flag.
    pub cursor_blink: bool,
    /// `DECCKM` cursor keys mode (`?1h`).
    pub application_cursor: bool,
    /// `DECKPAM` keypad mode (`ESC =`).
    pub application_keypad: bool,
}

struct TerminalState {
    rows: u16,
    cols: u16,
    damage: DamageTracker,
    scrollback: ScrollbackRing,
    links: LinkTracker,
    osc52: Osc52Tracker,
    cursor: CursorSnapshot,
    alt_screen: bool,
    reverse_video: bool,
    mouse_tracking: MouseTrackingLevel,
    focus_reporting: bool,
    title: String,
    title_buf: Vec<u8>,
    icon_name: String,
    icon_buf: Vec<u8>,
    bell_count: u64,
    generation: u64,
    dirty: bool,
    bell_in_call: bool,
    scrollback_pushes_in_chunk: usize,
    moverects_in_chunk: usize,
    chunk_damage_rects: Vec<VtRect>,
}

impl TerminalState {
    fn new(rows: u16, cols: u16, max_scrollback: usize) -> Self {
        Self {
            rows,
            cols,
            damage: DamageTracker::new(rows, cols),
            scrollback: ScrollbackRing::new(max_scrollback),
            links: LinkTracker::new(rows, cols),
            osc52: Osc52Tracker::default(),
            cursor: CursorSnapshot::default(),
            alt_screen: false,
            reverse_video: false,
            mouse_tracking: MouseTrackingLevel::None,
            focus_reporting: false,
            title: String::new(),
            title_buf: Vec::new(),
            icon_name: String::new(),
            icon_buf: Vec::new(),
            bell_count: 0,
            generation: 1,
            dirty: true,
            bell_in_call: false,
            scrollback_pushes_in_chunk: 0,
            moverects_in_chunk: 0,
            chunk_damage_rects: Vec::new(),
        }
    }

    fn mark_mutated(&mut self) {
        self.dirty = true;
        self.generation = self.generation.wrapping_add(1);
    }

    fn reset_modes(&mut self, clear_titles: bool) {
        self.cursor = CursorSnapshot::default();
        self.alt_screen = false;
        self.reverse_video = false;
        self.mouse_tracking = MouseTrackingLevel::None;
        self.focus_reporting = false;
        self.links.clear();
        self.osc52.clear_all();
        self.title_buf.clear();
        self.icon_buf.clear();
        if clear_titles {
            self.title.clear();
            self.icon_name.clear();
        }
    }
}

impl VtHandler for TerminalState {
    fn damage(&mut self, rect: VtRect) {
        self.damage.mark_rect(rect);
        self.chunk_damage_rects.push(rect);
        self.mark_mutated();
    }

    fn moverect(&mut self, dest: VtRect, src: VtRect) -> bool {
        self.moverects_in_chunk += 1;
        let rotated = self.damage.record_moverect(dest, src);
        if rotated {
            let start = dest.start_row.min(src.start_row);
            let end = dest.end_row.max(src.end_row);
            let delta = dest.start_row - src.start_row;
            self.links.shift_rows(start, end, delta);
        } else {
            self.chunk_damage_rects.push(dest);
        }
        self.mark_mutated();
        rotated
    }

    fn movecursor(
        &mut self,
        new_row: i32,
        new_col: i32,
        _old_row: i32,
        _old_col: i32,
        visible: bool,
    ) {
        self.cursor.row = u16::try_from(new_row.max(0)).unwrap_or(0);
        self.cursor.col = u16::try_from(new_col.max(0)).unwrap_or(0);
        self.cursor.visible = visible;
        self.mark_mutated();
    }

    fn set_prop_bool(&mut self, prop: VtProp, value: bool) {
        match prop {
            VtProp::CursorVisible => self.cursor.visible = value,
            VtProp::CursorBlink => self.cursor.blink = value,
            VtProp::AltScreen => {
                if self.alt_screen != value {
                    self.alt_screen = value;
                    self.links.clear();
                    self.damage.mark_all();
                }
            }
            VtProp::Reverse => self.reverse_video = value,
            VtProp::FocusReport => self.focus_reporting = value,
            _ => return,
        }
        self.mark_mutated();
    }

    fn set_prop_int(&mut self, prop: VtProp, value: i32) {
        match prop {
            VtProp::CursorShape => self.cursor.shape = CursorShape::from_vterm(value),
            VtProp::Mouse => self.mouse_tracking = MouseTrackingLevel::from_vterm(value),
            _ => return,
        }
        self.mark_mutated();
    }

    fn set_prop_string(&mut self, prop: VtProp, data: &[u8], initial: bool, is_final: bool) {
        let (buf, target) = match prop {
            VtProp::Title => (&mut self.title_buf, &mut self.title),
            VtProp::IconName => (&mut self.icon_buf, &mut self.icon_name),
            _ => return,
        };
        if initial {
            buf.clear();
        }
        // Bound title and icon buffers at 4 KiB to prevent unbounded growth from malformed escapes.
        let remaining = 4096usize.saturating_sub(buf.len());
        let take = data.len().min(remaining);
        buf.extend_from_slice(&data[..take]);
        if is_final {
            *target = String::from_utf8_lossy(buf).into_owned();
            buf.clear();
            self.mark_mutated();
        }
    }

    fn bell(&mut self) {
        self.bell_count = self.bell_count.wrapping_add(1);
        self.bell_in_call = true;
        self.mark_mutated();
    }

    fn push_scrollback(&mut self, cells: &[VtCell], soft_wrapped: bool) {
        self.scrollback_pushes_in_chunk += 1;
        self.scrollback.push(cells, soft_wrapped);
        self.mark_mutated();
    }

    fn pop_scrollback(&mut self, out_cells: &mut [VtCell]) -> bool {
        let popped = self.scrollback.pop_into(out_cells);
        if popped {
            self.mark_mutated();
        }
        popped
    }

    fn clear_scrollback(&mut self) {
        self.scrollback.clear();
        self.mark_mutated();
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
        if self
            .links
            .on_osc_fragment(command, data, initial, is_final, cursor_row, cursor_col)
        {
            self.mark_mutated();
        }
    }

    fn selection_set(&mut self, mask: u32, data: &[u8], initial: bool, is_final: bool) {
        self.osc52.on_fragment(mask, data, initial, is_final);
    }
}

struct OutputCollector {
    bytes: Vec<u8>,
}

impl VtHandler for OutputCollector {
    fn output(&mut self, data: &[u8]) {
        self.bytes.extend_from_slice(data);
    }
}

/// Finds the earliest split boundary immediately before `\x1b]8;` or `\x1b]133;` after index 0.
///
/// Flushing bytes before a row-recording OSC delivers any deferred `VTERM_DAMAGE_SCROLL`
/// `moverect` first so the OSC records against the final scrolled row (matching Android patch
/// 0008).
fn next_semantic_osc_offset(bytes: &[u8]) -> Option<usize> {
    if bytes.len() < 4 {
        return None;
    }
    let mut i = 1;
    while i + 3 < bytes.len() {
        if bytes[i] == 0x1b && bytes[i + 1] == b']' {
            if bytes[i + 2] == b'8' && bytes[i + 3] == b';' {
                return Some(i);
            }
            if i + 5 < bytes.len()
                && bytes[i + 2] == b'1'
                && bytes[i + 3] == b'3'
                && bytes[i + 4] == b'3'
                && bytes[i + 5] == b';'
            {
                return Some(i);
            }
        }
        i += 1;
    }
    None
}

/// Safe, self-contained terminal emulator over TNTmux's pinned, patched `libvterm`.
pub struct VtTerminal {
    raw: RawVTerm,
    state: TerminalState,
    default_colors: Option<(u32, u32)>,
    palette: [Option<u32>; 16],
    bold_highbright: Option<bool>,
}

impl VtTerminal {
    /// Creates a terminal with `rows` by `cols` cells and [`DEFAULT_MAX_SCROLLBACK`] history.
    pub fn new(rows: u16, cols: u16) -> Option<Self> {
        Self::with_max_scrollback(rows, cols, DEFAULT_MAX_SCROLLBACK)
    }

    /// Creates a terminal with a custom scrollback line limit.
    pub fn with_max_scrollback(rows: u16, cols: u16, max_scrollback: usize) -> Option<Self> {
        let raw = RawVTerm::new(rows, cols)?;
        Some(Self {
            raw,
            state: TerminalState::new(rows, cols, max_scrollback),
            default_colors: None,
            palette: [None; 16],
            bold_highbright: None,
        })
    }

    fn apply_saved_appearance(&mut self) {
        if let Some((fg, bg)) = self.default_colors {
            self.raw.set_default_colors(fg, bg);
        }
        for (idx, color) in self.palette.iter().enumerate() {
            if let Some(rgb) = color {
                self.raw.set_palette_color(idx as u8, *rgb);
            }
        }
        if let Some(enabled) = self.bold_highbright {
            self.raw.set_bold_highbright(enabled);
        }
    }

    fn recreate_raw(&mut self) {
        if let Some(fresh) = RawVTerm::new(self.state.rows, self.state.cols) {
            self.raw = fresh;
            self.apply_saved_appearance();
        }
    }

    fn write_chunk(&mut self, chunk: &[u8]) {
        if chunk.is_empty() {
            return;
        }
        self.state.scrollback_pushes_in_chunk = 0;
        self.state.moverects_in_chunk = 0;
        self.state.chunk_damage_rects.clear();
        self.raw.write(chunk, &mut self.state);
        // A full-height scroll (>= rows) takes libvterm's erase-all path with pushes and no
        // moverect; every previous row left the screen so clear stale live-screen links.
        if self.state.scrollback_pushes_in_chunk > 0 && self.state.moverects_in_chunk == 0 {
            self.state.links.clear();
        } else {
            let damaged = std::mem::take(&mut self.state.chunk_damage_rects);
            let cols = usize::from(self.state.cols);
            self.state.links.reconcile_damage(&damaged, |row| {
                let mut cells = vec![VtCell::default(); cols];
                self.raw.read_row(i32::from(row), &mut cells);
                cells
            });
        }
    }

    /// Returns `(rows, cols)` of the live screen.
    pub fn size(&self) -> (u16, u16) {
        (self.state.rows, self.state.cols)
    }

    /// Returns the monotonic mutation generation.
    pub fn generation(&self) -> u64 {
        self.state.generation
    }

    /// Returns `true` when mutations occurred since the last [`Self::take_snapshot`].
    pub fn is_dirty(&self) -> bool {
        self.state.dirty || self.state.damage.has_damage()
    }

    /// Sets the default foreground and background 24-bit RGB colors (`0xRRGGBB`).
    pub fn set_default_colors(&mut self, fg_rgb: u32, bg_rgb: u32) {
        self.default_colors = Some((fg_rgb, bg_rgb));
        self.raw.set_default_colors(fg_rgb, bg_rgb);
        self.state.damage.mark_all();
        self.state.mark_mutated();
    }

    /// Sets ANSI palette slot `index` (`0..=15`) to a 24-bit RGB color (`0xRRGGBB`).
    pub fn set_palette_color(&mut self, index: u8, rgb: u32) {
        if index > 15 {
            return;
        }
        self.palette[usize::from(index)] = Some(rgb);
        self.raw.set_palette_color(index, rgb);
        self.state.damage.mark_all();
        self.state.mark_mutated();
    }

    /// Controls whether bold text maps ANSI colors 0–7 to bright slots 8–15.
    pub fn set_bold_highbright(&mut self, enabled: bool) {
        self.bold_highbright = Some(enabled);
        self.raw.set_bold_highbright(enabled);
        self.state.damage.mark_all();
        self.state.mark_mutated();
    }

    /// Feeds live terminal output bytes into `libvterm` and returns what changed.
    pub fn write(&mut self, bytes: &[u8]) -> WriteOutcome {
        self.state.bell_in_call = false;
        let before_gen = self.state.generation;
        let mut rest = bytes;
        while !rest.is_empty() {
            if let Some(split) = next_semantic_osc_offset(rest) {
                self.write_chunk(&rest[..split]);
                rest = &rest[split..];
            } else {
                self.write_chunk(rest);
                break;
            }
        }
        WriteOutcome {
            dirty: self.state.generation != before_gen,
            generation: self.state.generation,
            bell_rang: self.state.bell_in_call,
            clipboard_writes: self.state.osc52.take_writes(),
        }
    }

    /// Feeds replayed terminal output bytes (such as post-capture snapshot deltas) into `libvterm`
    /// while suppressing OSC 52 clipboard writes (including cut sequences) and bell increments.
    pub fn write_replay(&mut self, bytes: &[u8]) {
        if bytes.is_empty() {
            return;
        }
        let saved_bells = self.state.bell_count;
        self.state.osc52.set_replaying(true);
        let _ = self.write(bytes);
        self.state.osc52.set_replaying(false);
        self.state.bell_count = saved_bells;
        self.state.bell_in_call = false;
    }

    /// Resets the terminal to a fresh baseline and replays a tmux `capture-pane` seed with OSC 52
    /// clipboard writes suppressed.
    pub fn seed(&mut self, seed: &SeedState<'_>) {
        self.recreate_raw();
        self.state.scrollback.clear();
        self.state.reset_modes(true);
        self.state.osc52.set_replaying(true);

        for (idx, row) in seed.rows.iter().enumerate() {
            if idx > 0 {
                self.write_chunk(b"\r\n");
            }
            if !row.is_empty() {
                self.write_chunk(row);
            }
        }

        // Replay tmux's authoritative cursor position, DECSCUSR style, and `DECCKM`/`DECKPAM` modes.
        let r = seed.cursor_row.min(self.state.rows.saturating_sub(1)) + 1;
        let c = seed.cursor_col.min(self.state.cols.saturating_sub(1)) + 1;
        let vis = if seed.cursor_visible { "h" } else { "l" };
        let decscusr = match (seed.cursor_shape, seed.cursor_blink) {
            (CursorShape::Block, true) => 1,
            (CursorShape::Block, false) => 2,
            (CursorShape::Underline, true) => 3,
            (CursorShape::Underline, false) => 4,
            (CursorShape::Bar, true) => 5,
            (CursorShape::Bar, false) => 6,
        };
        let app_cursor = if seed.application_cursor {
            "\x1b[?1h"
        } else {
            "\x1b[?1l"
        };
        let app_keypad = if seed.application_keypad {
            "\x1b="
        } else {
            "\x1b>"
        };
        let suffix = format!("\x1b[{r};{c}H\x1b[?25{vis}\x1b[{decscusr} q{app_cursor}{app_keypad}");
        self.write_chunk(suffix.as_bytes());
        self.state.cursor = CursorSnapshot {
            row: r - 1,
            col: c - 1,
            visible: seed.cursor_visible,
            blink: seed.cursor_blink,
            shape: seed.cursor_shape,
        };
        self.state.osc52.set_replaying(false);
        self.state.damage.mark_all();
        self.state.mark_mutated();
    }

    /// Resizes the terminal without reflow (ignoring invalid dimensions) and marks a full redraw.
    pub fn resize(&mut self, rows: u16, cols: u16) {
        if rows == 0 || cols == 0 || rows > MAX_ROWS || cols > MAX_COLS {
            return;
        }
        if (rows, cols) == (self.state.rows, self.state.cols) {
            return;
        }
        self.raw.resize(rows, cols, &mut self.state);
        self.state.rows = rows;
        self.state.cols = cols;
        self.state.damage.resize(rows, cols);
        self.state.links.resize(rows, cols);
        let (cr, cc) = self.raw.cursor_pos();
        self.state.cursor.row = u16::try_from(cr.max(0))
            .unwrap_or(0)
            .min(rows.saturating_sub(1));
        self.state.cursor.col = u16::try_from(cc.max(0))
            .unwrap_or(0)
            .min(cols.saturating_sub(1));
        self.state.mark_mutated();
    }

    /// Resets the screen (soft or hard) and synchronizes mirrored modes and cursor state.
    pub fn reset(&mut self, hard: bool) {
        if hard {
            // Recreate a fresh RawVTerm so alt screen, global reverse, and parser state cannot
            // stay split-brained inside libvterm.
            self.recreate_raw();
            self.state.reset_modes(true);
        } else {
            // Leave alt screen and clear reverse video before soft reset because
            // vterm_state_reset(state, 0) clears state flags without syncing screen buffer
            // selection or global_reverse.
            if self.state.alt_screen {
                self.raw.write(b"\x1b[?1047l", &mut self.state);
            }
            if self.state.reverse_video {
                self.raw.write(b"\x1b[?5l", &mut self.state);
            }
            self.state.reset_modes(false);
            self.raw.reset(false, &mut self.state);
            let (cr, cc) = self.raw.cursor_pos();
            self.state.cursor.row = u16::try_from(cr.max(0))
                .unwrap_or(0)
                .min(self.state.rows.saturating_sub(1));
            self.state.cursor.col = u16::try_from(cc.max(0))
                .unwrap_or(0)
                .min(self.state.cols.saturating_sub(1));
        }
        self.state.damage.mark_all();
        self.state.mark_mutated();
    }

    /// Produces a [`RenderSnapshot`] containing only dirty rows (or all rows if `force_full` or a
    /// resize/reset occurred) and clears pending damage.
    pub fn take_snapshot(&mut self, force_full: bool) -> RenderSnapshot {
        let plan = self.state.damage.take(force_full);
        let cols = usize::from(self.state.cols);
        let rows = self.state.rows;
        let mut dirty_rows = Vec::with_capacity(plan.dirty_rows.len());
        for &row in &plan.dirty_rows {
            let mut cells = vec![VtCell::default(); cols];
            let filled = self.raw.read_row(i32::from(row), &mut cells);
            cells.truncate(filled);
            let next_row = i32::from(row) + 1;
            let soft_wrapped = next_row < i32::from(rows) && self.raw.line_continuation(next_row);
            let slot = plan.row_slots.get(usize::from(row)).copied().unwrap_or(row);
            dirty_rows.push(SnapshotRow {
                row,
                slot,
                soft_wrapped,
                cells,
            });
        }
        self.state.dirty = false;
        RenderSnapshot {
            generation: self.state.generation,
            rows: self.state.rows,
            cols: self.state.cols,
            full_redraw: plan.full_redraw,
            row_slots: plan.row_slots,
            dirty_rows,
            cursor: self.state.cursor,
            alt_screen: self.state.alt_screen,
            reverse_video: self.state.reverse_video,
            mouse_tracking: self.state.mouse_tracking,
            focus_reporting: self.state.focus_reporting,
            title: self.state.title.clone(),
            icon_name: self.state.icon_name.clone(),
            scrollback_len: u32::try_from(self.state.scrollback.len()).unwrap_or(u32::MAX),
            bell_count: self.state.bell_count,
            links: self.state.links.links().to_vec(),
            prompt_marks: self.state.links.prompt_marks().to_vec(),
        }
    }

    /// Returns the number of scrollback history lines currently retained.
    pub fn scrollback_len(&self) -> usize {
        self.state.scrollback.len()
    }

    /// Returns up to `count` scrollback lines starting `from_bottom` lines before the newest entry.
    pub fn scrollback_slice(&self, from_bottom: usize, count: usize) -> Vec<ScrollbackLine> {
        self.state.scrollback.slice_from_bottom(from_bottom, count)
    }

    /// Returns plain text for every visible row on screen (for on-demand VoiceOver accessibility).
    pub fn visible_lines_text(&self) -> Vec<String> {
        let cols = usize::from(self.state.cols);
        let mut scratch = vec![VtCell::default(); cols];
        let mut lines = Vec::with_capacity(usize::from(self.state.rows));
        for row in 0..self.state.rows {
            let filled = self.raw.read_row(i32::from(row), &mut scratch);
            lines.push(cells_to_plain_text(&scratch[..filled]));
        }
        lines
    }

    /// Extracts plain text for a selection spanning unified line coordinates `0..(scrollback_len +
    /// rows)` (inclusive of both endpoints), joining soft-wrapped rows without losing written
    /// trailing spaces and snapping wide-glyph trailing halves to their leading cell.
    pub fn extract_text(
        &self,
        start_line: usize,
        start_col: usize,
        end_line: usize,
        end_col: usize,
    ) -> String {
        let total_lines = self.state.scrollback.len() + usize::from(self.state.rows);
        if total_lines == 0 {
            return String::new();
        }
        let ((l0, c0), (l1_raw, c1_raw)) = if (start_line, start_col) <= (end_line, end_col) {
            ((start_line, start_col), (end_line, end_col))
        } else {
            ((end_line, end_col), (start_line, start_col))
        };
        if l0 >= total_lines {
            return String::new();
        }
        let clamped_end = l1_raw >= total_lines;
        let l1 = l1_raw.min(total_lines - 1);
        let cols = usize::from(self.state.cols);
        let mut scratch = vec![VtCell::default(); cols];
        let mut out = String::new();

        for line_idx in l0..=l1 {
            let (cells, soft_wrapped) = self.read_unified_line(line_idx, &mut scratch);
            let mut col_start = if line_idx == l0 {
                c0.min(cells.len())
            } else {
                0
            };
            // Snap left if the selection starts on the trailing half of a wide glyph.
            if col_start > 0 && col_start < cells.len() && cells[col_start].width == 0 {
                col_start -= 1;
            }
            let col_end = if line_idx == l1 && !clamped_end {
                c1_raw.saturating_add(1).min(cells.len())
            } else {
                cells.len()
            };
            if col_start < col_end {
                let slice = &cells[col_start..col_end];
                if line_idx < l1 && soft_wrapped {
                    out.push_str(&cells_to_text_preserving_written_spaces(slice));
                } else {
                    out.push_str(&cells_to_plain_text(slice));
                }
            }
            if line_idx < l1 && !soft_wrapped {
                out.push('\n');
            }
        }
        out
    }

    fn read_unified_line<'a>(
        &'a self,
        line_idx: usize,
        scratch: &'a mut [VtCell],
    ) -> (&'a [VtCell], bool) {
        let sb_len = self.state.scrollback.len();
        if line_idx < sb_len {
            let line = self.state.scrollback.get(line_idx).expect("checked index");
            (&line.cells, line.soft_wrapped)
        } else {
            let row = (line_idx - sb_len) as i32;
            let filled = self.raw.read_row(row, scratch);
            let soft_wrapped =
                (row + 1) < i32::from(self.state.rows) && self.raw.line_continuation(row + 1);
            (&scratch[..filled], soft_wrapped)
        }
    }

    /// Encodes a special key (`VTermKey`) into terminal input bytes.
    pub fn encode_key(&mut self, key: i32, modifiers: i32) -> Vec<u8> {
        let mut collector = OutputCollector { bytes: Vec::new() };
        self.raw.encode_key(key, modifiers, &mut collector);
        collector.bytes
    }

    /// Encodes a Unicode character into terminal input bytes.
    pub fn encode_unichar(&mut self, ch: char, modifiers: i32) -> Vec<u8> {
        let mut collector = OutputCollector { bytes: Vec::new() };
        self.raw.encode_unichar(ch, modifiers, &mut collector);
        collector.bytes
    }

    /// Emits bracketed-paste start or end sequences when bracketed paste mode is active.
    pub fn paste_boundary(&mut self, is_start: bool) -> Vec<u8> {
        let mut collector = OutputCollector { bytes: Vec::new() };
        self.raw.paste_boundary(is_start, &mut collector);
        collector.bytes
    }
}
