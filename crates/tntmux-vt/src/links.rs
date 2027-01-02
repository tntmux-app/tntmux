//! Live-screen OSC 8 hyperlink and OSC 133 shell prompt mark tracking.

use crate::scrollback::cells_to_plain_text;
use crate::vterm_sys::{VtCell, VtRect};

/// Maximum byte length accepted for an accumulated OSC 8 or OSC 133 payload.
const MAX_OSC_PAYLOAD_BYTES: usize = 4096;
/// Maximum OSC 8 link spans retained on the active screen.
const MAX_LINKS: usize = 512;
/// Maximum OSC 133 prompt marks retained on the active screen.
const MAX_PROMPT_MARKS: usize = 512;

/// One OSC 8 hyperlink span recorded on a live screen row.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct LinkSpan {
    /// Zero-based screen row.
    pub row: u16,
    /// Inclusive starting column.
    pub start_col: u16,
    /// Exclusive ending column.
    pub end_col: u16,
    /// Optional `id=...` grouping attribute from OSC 8 parameters.
    pub id: Option<String>,
    /// Target URI carried by the OSC 8 sequence.
    pub uri: String,
}

/// Shell integration mark kind from OSC 133 (`A` prompt, `B` command start, `C` output, `D` done).
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum PromptMarkKind {
    /// Prompt start (`OSC 133;A`).
    PromptStart,
    /// Command input start (`OSC 133;B`).
    CommandStart,
    /// Command output start (`OSC 133;C`).
    CommandExecuted,
    /// Command finished (`OSC 133;D`).
    CommandFinished,
}

/// One OSC 133 semantic prompt mark recorded on a live screen row.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct PromptMark {
    /// Zero-based screen row.
    pub row: u16,
    /// Zero-based column where the mark was emitted.
    pub col: u16,
    /// Semantic kind of this mark.
    pub kind: PromptMarkKind,
}

#[derive(Debug, Clone)]
struct OpenLink {
    row: u16,
    start_col: u16,
    id: Option<String>,
    uri: String,
}

/// Tracks OSC 8 links and OSC 133 prompt marks across live screen rows.
#[derive(Debug, Clone, Default)]
pub struct LinkTracker {
    rows: u16,
    cols: u16,
    osc_active: bool,
    osc_cmd: i32,
    osc_buf: Vec<u8>,
    osc_overflow: bool,
    osc_pos: (u16, u16),
    open_link: Option<OpenLink>,
    links: Vec<LinkSpan>,
    link_texts: Vec<Option<String>>,
    prompt_marks: Vec<PromptMark>,
    prompt_fresh: Vec<bool>,
}

impl LinkTracker {
    /// Creates an empty tracker for a `rows` by `cols` screen.
    pub fn new(rows: u16, cols: u16) -> Self {
        Self {
            rows,
            cols,
            ..Self::default()
        }
    }

    /// Clears all pending and confirmed marks (for resize, reset, or alternate-screen switch).
    pub fn clear(&mut self) {
        self.osc_active = false;
        self.osc_cmd = 0;
        self.osc_buf.clear();
        self.osc_overflow = false;
        self.open_link = None;
        self.links.clear();
        self.link_texts.clear();
        self.prompt_marks.clear();
        self.prompt_fresh.clear();
    }

    /// Updates screen dimensions and clears marks that no longer match resized rows.
    pub fn resize(&mut self, rows: u16, cols: u16) {
        self.rows = rows;
        self.cols = cols;
        self.clear();
    }

    /// Reconciles live-screen OSC 8 links and OSC 133 prompt marks against the cells inside
    /// `damaged` rects after a `libvterm` chunk completes.
    ///
    /// Under `VTERM_DAMAGE_SCROLL`, `libvterm` merges edits within a chunk into one bounding box,
    /// so verifying actual cell content preserves untouched links and wrapped prompts while still
    /// clearing overwritten links and erased rows.
    pub fn reconcile_damage(
        &mut self,
        damaged: &[VtRect],
        mut read_row: impl FnMut(u16) -> Vec<VtCell>,
    ) {
        if self.links.is_empty() && self.prompt_marks.is_empty() && self.open_link.is_none() {
            return;
        }
        let mut row_cache: Vec<Option<Vec<VtCell>>> = vec![None; usize::from(self.rows)];
        fn cached_row<'a>(
            cache: &'a mut [Option<Vec<VtCell>>],
            row: u16,
            read_row: &mut impl FnMut(u16) -> Vec<VtCell>,
        ) -> &'a [VtCell] {
            let idx = usize::from(row);
            if idx >= cache.len() {
                return &[];
            }
            cache[idx].get_or_insert_with(|| read_row(row)).as_slice()
        }

        let full_screen_damaged = damaged.iter().any(|rect| {
            rect.start_row <= 0
                && rect.end_row >= i32::from(self.rows)
                && rect.start_col <= 0
                && rect.end_col >= i32::from(self.cols)
        });
        let row_damaged = |row: u16| -> bool {
            let r = i32::from(row);
            damaged
                .iter()
                .any(|rect| r >= rect.start_row && r < rect.end_row)
        };
        let span_damaged = |span: &LinkSpan| -> bool {
            let r = i32::from(span.row);
            damaged.iter().any(|rect| {
                r >= rect.start_row
                    && r < rect.end_row
                    && i32::from(span.start_col) < rect.end_col
                    && i32::from(span.end_col) > rect.start_col
            })
        };

        let mut kept_links = Vec::with_capacity(self.links.len());
        let mut kept_texts = Vec::with_capacity(self.link_texts.len());
        for (span, expected) in self.links.drain(..).zip(self.link_texts.drain(..)) {
            if expected.is_some() && !span_damaged(&span) {
                kept_links.push(span);
                kept_texts.push(expected);
                continue;
            }
            let cells = cached_row(&mut row_cache, span.row, &mut read_row);
            let start = usize::from(span.start_col).min(cells.len());
            let end = usize::from(span.end_col).min(cells.len());
            let text = cells_to_plain_text(&cells[start..end]);
            match expected {
                None => {
                    if !text.trim().is_empty() {
                        kept_links.push(span);
                        kept_texts.push(Some(text));
                    }
                }
                Some(prev) => {
                    if text == prev {
                        kept_links.push(span);
                        kept_texts.push(Some(prev));
                    }
                }
            }
        }
        self.links = kept_links;
        self.link_texts = kept_texts;

        let mut kept_marks = Vec::with_capacity(self.prompt_marks.len());
        let mut kept_fresh = Vec::with_capacity(self.prompt_fresh.len());
        for (mark, fresh) in self.prompt_marks.drain(..).zip(self.prompt_fresh.drain(..)) {
            let drop_if_blank = row_damaged(mark.row) && (!fresh || full_screen_damaged);
            let keep = if drop_if_blank {
                cached_row(&mut row_cache, mark.row, &mut read_row)
                    .iter()
                    .any(|cell| cell.chars[0] != 0)
            } else {
                true
            };
            if keep {
                kept_marks.push(mark);
                kept_fresh.push(false);
            }
        }
        self.prompt_marks = kept_marks;
        self.prompt_fresh = kept_fresh;

        if full_screen_damaged
            && let Some(open) = &self.open_link
            && cached_row(&mut row_cache, open.row, &mut read_row)
                .iter()
                .all(|cell| cell.chars[0] == 0)
        {
            self.open_link = None;
        }
    }

    /// Shifts recorded row indices when rows in `start_row..end_row` scroll vertically by `delta`
    /// (negative shifts up, positive shifts down), dropping entries that leave the region.
    pub fn shift_rows(&mut self, start_row: i32, end_row: i32, delta: i32) {
        if delta == 0 {
            return;
        }
        let shift_row = |row: u16| -> Option<u16> {
            let r = i32::from(row);
            if r < start_row || r >= end_row {
                return Some(row);
            }
            let next = r + delta;
            if next < start_row || next >= end_row {
                None
            } else {
                u16::try_from(next).ok()
            }
        };

        let mut shifted_links = Vec::with_capacity(self.links.len());
        let mut shifted_texts = Vec::with_capacity(self.link_texts.len());
        for (mut span, text) in self.links.drain(..).zip(self.link_texts.drain(..)) {
            if let Some(next) = shift_row(span.row) {
                span.row = next;
                shifted_links.push(span);
                shifted_texts.push(text);
            }
        }
        self.links = shifted_links;
        self.link_texts = shifted_texts;

        let mut shifted_marks = Vec::with_capacity(self.prompt_marks.len());
        let mut shifted_fresh = Vec::with_capacity(self.prompt_fresh.len());
        for (mut mark, fresh) in self.prompt_marks.drain(..).zip(self.prompt_fresh.drain(..)) {
            if let Some(next) = shift_row(mark.row) {
                mark.row = next;
                shifted_marks.push(mark);
                shifted_fresh.push(fresh);
            }
        }
        self.prompt_marks = shifted_marks;
        self.prompt_fresh = shifted_fresh;
        if let Some(open) = &mut self.open_link {
            match shift_row(open.row) {
                Some(next) => open.row = next,
                None => self.open_link = None,
            }
        }
    }

    /// Feeds one OSC fallback fragment from `libvterm`. Returns `true` when a visible link or
    /// prompt mark was recorded.
    pub fn on_osc_fragment(
        &mut self,
        command: i32,
        data: &[u8],
        initial: bool,
        is_final: bool,
        cursor_row: i32,
        cursor_col: i32,
    ) -> bool {
        if command != 8 && command != 133 {
            return false;
        }
        if initial {
            self.osc_active = true;
            self.osc_cmd = command;
            self.osc_buf.clear();
            self.osc_overflow = false;
            self.osc_pos = (
                u16::try_from(cursor_row.max(0)).unwrap_or(0),
                u16::try_from(cursor_col.max(0)).unwrap_or(0),
            );
        }
        if !self.osc_active {
            return false;
        }
        if self.osc_buf.len().saturating_add(data.len()) > MAX_OSC_PAYLOAD_BYTES {
            self.osc_overflow = true;
            self.osc_buf.clear();
        } else if !self.osc_overflow {
            self.osc_buf.extend_from_slice(data);
        }

        if is_final {
            let overflow = self.osc_overflow;
            let payload = std::mem::take(&mut self.osc_buf);
            let cmd = self.osc_cmd;
            self.osc_active = false;
            self.osc_overflow = false;
            if overflow {
                return false;
            }
            let (row, col) = self.osc_pos;
            if row >= self.rows {
                return false;
            }
            return match cmd {
                8 => self.handle_osc8(&payload, row, col),
                133 => self.handle_osc133(&payload, row, col),
                _ => false,
            };
        }
        false
    }

    fn handle_osc8(&mut self, payload: &[u8], row: u16, col: u16) -> bool {
        let Ok(text) = std::str::from_utf8(payload) else {
            return false;
        };
        let Some((params, uri)) = text.split_once(';') else {
            return false;
        };
        if uri.is_empty() {
            if let Some(open) = self.open_link.take()
                && open.row == row
                && col > open.start_col
            {
                self.push_link(LinkSpan {
                    row: open.row,
                    start_col: open.start_col,
                    end_col: col.min(self.cols),
                    id: open.id,
                    uri: open.uri,
                });
                return true;
            }
            return false;
        }
        let id = params
            .split(':')
            .find_map(|pair| pair.strip_prefix("id="))
            .filter(|v| !v.is_empty())
            .map(str::to_owned);
        self.open_link = Some(OpenLink {
            row,
            start_col: col.min(self.cols),
            id,
            uri: uri.to_owned(),
        });
        false
    }

    fn handle_osc133(&mut self, payload: &[u8], row: u16, col: u16) -> bool {
        let Some(&tag) = payload.first() else {
            return false;
        };
        let kind = match tag {
            b'A' => PromptMarkKind::PromptStart,
            b'B' => PromptMarkKind::CommandStart,
            b'C' => PromptMarkKind::CommandExecuted,
            b'D' => PromptMarkKind::CommandFinished,
            _ => return false,
        };
        // Replace an existing identical mark at the same row and kind to avoid duplicate buildup.
        let mut i = 0;
        while i < self.prompt_marks.len() {
            if self.prompt_marks[i].row == row && self.prompt_marks[i].kind == kind {
                self.prompt_marks.remove(i);
                self.prompt_fresh.remove(i);
            } else {
                i += 1;
            }
        }
        if self.prompt_marks.len() >= MAX_PROMPT_MARKS {
            self.prompt_marks.remove(0);
            self.prompt_fresh.remove(0);
        }
        self.prompt_marks.push(PromptMark {
            row,
            col: col.min(self.cols),
            kind,
        });
        self.prompt_fresh.push(true);
        true
    }

    fn push_link(&mut self, span: LinkSpan) {
        // Deduplicate repeated spans at the exact same coordinates.
        let mut i = 0;
        while i < self.links.len() {
            let existing = &self.links[i];
            if existing.row == span.row
                && existing.start_col == span.start_col
                && existing.end_col == span.end_col
            {
                self.links.remove(i);
                self.link_texts.remove(i);
            } else {
                i += 1;
            }
        }
        if self.links.len() >= MAX_LINKS {
            self.links.remove(0);
            self.link_texts.remove(0);
        }
        self.links.push(span);
        self.link_texts.push(None);
    }

    /// Returns recorded live-screen OSC 8 hyperlinks.
    pub fn links(&self) -> &[LinkSpan] {
        &self.links
    }

    /// Returns recorded live-screen OSC 133 prompt marks.
    pub fn prompt_marks(&self) -> &[PromptMark] {
        &self.prompt_marks
    }
}
