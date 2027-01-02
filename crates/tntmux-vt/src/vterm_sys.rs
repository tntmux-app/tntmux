//! Safe Rust wrapper around the flat C99 `libvterm` shim (`c/vterm_shim.h`).
//!
//! This module is the crate's sole `unsafe` boundary, pinned to its exact `unsafe` count in
//! `scripts/ci/unsafe_policy.py`. All C bitfields and unions stay inside `c/vterm_shim.c`, so only
//! fixed-layout POD records and opaque handles cross the boundary.
//!
//! Invariants each `unsafe` block relies on:
//! 1. `RawVTerm.ptr` is a non-null `TntmuxVt` owned uniquely by `RawVTerm` (never cloned or shared
//!    across threads while borrowed) and freed exactly once in `Drop`.
//! 2. `CallbackScope` installs a raw pointer to `&mut dyn VtHandler` only for the duration of a
//!    single `&mut self` call into `libvterm` and clears it unconditionally on drop, preventing
//!    aliasing, dangling pointers, and synchronous re-entry.
//! 3. Every `extern "C"` callback catches Rust panics with `catch_unwind` before returning to C so
//!    unwinding never crosses FFI frames; a panicked handler suppresses further callbacks during
//!    the active call instead of continuing to mutate partially unwound state.
//! 4. Slice pointers passed from C (`data`/`len`, `cells`/`cols`) are converted only when non-null
//!    and `len > 0`, and are never retained past the callback return.
#![allow(
    unsafe_code,
    reason = "isolated C-FFI wrapper for libvterm, pinned in scripts/ci/unsafe_policy.py"
)]

use std::ffi::{c_int, c_void};
use std::panic::{AssertUnwindSafe, catch_unwind};
use std::ptr::{self, NonNull};

/// Maximum Unicode scalar values stored per terminal cell (`VTERM_MAX_CHARS_PER_CELL`).
pub const MAX_CHARS_PER_CELL: usize = 16;
/// Maximum terminal rows accepted by [`RawVTerm::new`] and [`RawVTerm::resize`].
pub const MAX_ROWS: u16 = 1024;
/// Maximum terminal columns accepted by [`RawVTerm::new`] and [`RawVTerm::resize`].
pub const MAX_COLS: u16 = 1024;

/// Explicit bit flags matching `TNTMUX_VT_FLAG_*` in `c/vterm_shim.h`.
pub const FLAG_BOLD: u32 = 1 << 0;
/// Bit shift for the 2-bit underline style in [`VtCell::flags`].
pub const FLAG_UNDERLINE_SHIFT: u32 = 1;
/// Bit mask for the 2-bit underline style in [`VtCell::flags`].
pub const FLAG_UNDERLINE_MASK: u32 = 3 << 1;
/// Italic attribute bit in [`VtCell::flags`].
pub const FLAG_ITALIC: u32 = 1 << 3;
/// Blink attribute bit in [`VtCell::flags`].
pub const FLAG_BLINK: u32 = 1 << 4;
/// Reverse-video attribute bit in [`VtCell::flags`].
pub const FLAG_REVERSE: u32 = 1 << 5;
/// Conceal attribute bit in [`VtCell::flags`].
pub const FLAG_CONCEAL: u32 = 1 << 6;
/// Strikethrough attribute bit in [`VtCell::flags`].
pub const FLAG_STRIKE: u32 = 1 << 7;
/// Bit shift for the 4-bit font index in [`VtCell::flags`].
pub const FLAG_FONT_SHIFT: u32 = 8;
/// Bit mask for the 4-bit font index in [`VtCell::flags`].
pub const FLAG_FONT_MASK: u32 = 0xf << 8;
/// Double-width line bit in [`VtCell::flags`].
pub const FLAG_DWL: u32 = 1 << 12;
/// Bit shift for the 2-bit double-height line mode in [`VtCell::flags`].
pub const FLAG_DHL_SHIFT: u32 = 13;
/// Bit mask for the 2-bit double-height line mode in [`VtCell::flags`].
pub const FLAG_DHL_MASK: u32 = 3 << 13;
/// Small-font attribute bit in [`VtCell::flags`].
pub const FLAG_SMALL: u32 = 1 << 15;
/// Bit shift for the 2-bit baseline mode in [`VtCell::flags`].
pub const FLAG_BASELINE_SHIFT: u32 = 16;
/// Bit mask for the 2-bit baseline mode in [`VtCell::flags`].
pub const FLAG_BASELINE_MASK: u32 = 3 << 16;
/// Foreground uses the terminal's default color.
pub const FLAG_DEFAULT_FG: u32 = 1 << 18;
/// Background uses the terminal's default color.
pub const FLAG_DEFAULT_BG: u32 = 1 << 19;

/// Flat, ABI-stable terminal cell matching `TntmuxVtCell` in `c/vterm_shim.h`.
#[repr(C)]
#[derive(Debug, Clone, Copy, PartialEq, Eq, Default)]
pub struct VtCell {
    /// Zero-terminated Unicode code points in this cell.
    pub chars: [u32; MAX_CHARS_PER_CELL],
    /// Resolved 24-bit RGB foreground color (`0xRRGGBB`).
    pub fg_rgb: u32,
    /// Resolved 24-bit RGB background color (`0xRRGGBB`).
    pub bg_rgb: u32,
    /// Packed attribute and default-color bits (`FLAG_*`).
    pub flags: u32,
    /// Column width of this cell (0 for trailing half of a wide glyph, 1 or 2 otherwise).
    pub width: u8,
    pub(crate) _pad: [u8; 3],
}

/// Rectangular region in screen coordinates (`end_*` exclusive).
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct VtRect {
    /// First affected row, inclusive.
    pub start_row: i32,
    /// Last affected row, exclusive.
    pub end_row: i32,
    /// First affected column, inclusive.
    pub start_col: i32,
    /// Last affected column, exclusive.
    pub end_col: i32,
}

/// Terminal property identifiers matching `VTermProp` in `vterm.h`.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
#[repr(i32)]
pub enum VtProp {
    /// Cursor visibility (`bool`).
    CursorVisible = 1,
    /// Cursor blink (`bool`).
    CursorBlink = 2,
    /// Alternate screen buffer active (`bool`).
    AltScreen = 3,
    /// Window title (`string`).
    Title = 4,
    /// Icon name (`string`).
    IconName = 5,
    /// Reverse video screen mode (`bool`).
    Reverse = 6,
    /// DECSCUSR cursor shape (`int`: 1 block, 2 underline, 3 bar).
    CursorShape = 7,
    /// Negotiated mouse tracking level (`int`: 0 none, 1 click, 2 drag, 3 move).
    Mouse = 8,
    /// Focus reporting enabled (`bool`).
    FocusReport = 9,
}

impl VtProp {
    pub(crate) fn from_raw(raw: c_int) -> Option<Self> {
        match raw {
            1 => Some(Self::CursorVisible),
            2 => Some(Self::CursorBlink),
            3 => Some(Self::AltScreen),
            4 => Some(Self::Title),
            5 => Some(Self::IconName),
            6 => Some(Self::Reverse),
            7 => Some(Self::CursorShape),
            8 => Some(Self::Mouse),
            9 => Some(Self::FocusReport),
            _ => None,
        }
    }
}

/// Key modifier bitmask matching `VTermModifier` in `vterm_keycodes.h`.
pub const MOD_NONE: i32 = 0x00;
/// Shift modifier bit.
pub const MOD_SHIFT: i32 = 0x01;
/// Alt / Option modifier bit.
pub const MOD_ALT: i32 = 0x02;
/// Control modifier bit.
pub const MOD_CTRL: i32 = 0x04;

/// Callback receiver invoked synchronously during [`RawVTerm`] operations.
pub trait VtHandler {
    /// Marks `rect` dirty on the screen.
    fn damage(&mut self, _rect: VtRect) {}

    /// Moves `src` to `dest` on screen; return `true` when handled without fallback damage.
    fn moverect(&mut self, _dest: VtRect, _src: VtRect) -> bool {
        false
    }

    /// Reports a cursor position or visibility change.
    fn movecursor(
        &mut self,
        _new_row: i32,
        _new_col: i32,
        _old_row: i32,
        _old_col: i32,
        _visible: bool,
    ) {
    }

    /// Reports a boolean terminal property change.
    fn set_prop_bool(&mut self, _prop: VtProp, _value: bool) {}

    /// Reports an integer terminal property change.
    fn set_prop_int(&mut self, _prop: VtProp, _value: i32) {}

    /// Reports a string fragment for a string terminal property.
    fn set_prop_string(&mut self, _prop: VtProp, _data: &[u8], _initial: bool, _is_final: bool) {}

    /// Reports a terminal bell (`BEL`).
    fn bell(&mut self) {}

    /// Pushes one row scrolled off the top of the primary screen into scrollback.
    fn push_scrollback(&mut self, _cells: &[VtCell], _soft_wrapped: bool) {}

    /// Pops one row from scrollback into `out_cells`; return `true` if a row was restored.
    fn pop_scrollback(&mut self, _out_cells: &mut [VtCell]) -> bool {
        false
    }

    /// Clears scrollback history (`ED 3`).
    fn clear_scrollback(&mut self) {}

    /// Receives an unrecognized OSC fragment (such as OSC 8 or OSC 133).
    fn osc_fallback(
        &mut self,
        _command: i32,
        _data: &[u8],
        _initial: bool,
        _is_final: bool,
        _cursor_row: i32,
        _cursor_col: i32,
    ) {
    }

    /// Receives a decoded OSC 52 selection fragment.
    fn selection_set(&mut self, _mask: u32, _data: &[u8], _initial: bool, _is_final: bool) {}

    /// Receives bytes emitted by `libvterm` (keyboard/paste encoding, or query replies if enabled).
    fn output(&mut self, _data: &[u8]) {}
}

#[repr(C)]
struct OpaqueVt {
    _private: [u8; 0],
}

#[repr(C)]
struct RawCallbacks {
    damage: extern "C" fn(*mut c_void, c_int, c_int, c_int, c_int),
    moverect:
        extern "C" fn(*mut c_void, c_int, c_int, c_int, c_int, c_int, c_int, c_int, c_int) -> c_int,
    movecursor: extern "C" fn(*mut c_void, c_int, c_int, c_int, c_int, bool),
    settermprop_bool: extern "C" fn(*mut c_void, c_int, bool),
    settermprop_int: extern "C" fn(*mut c_void, c_int, c_int),
    settermprop_string: extern "C" fn(*mut c_void, c_int, *const u8, usize, bool, bool),
    bell: extern "C" fn(*mut c_void),
    sb_pushline: extern "C" fn(*mut c_void, c_int, *const VtCell, bool),
    sb_popline: extern "C" fn(*mut c_void, c_int, *mut VtCell) -> c_int,
    sb_clear: extern "C" fn(*mut c_void),
    osc_fallback: extern "C" fn(*mut c_void, c_int, *const u8, usize, bool, bool, c_int, c_int),
    selection_set: extern "C" fn(*mut c_void, u32, *const u8, usize, bool, bool),
    output: extern "C" fn(*mut c_void, *const u8, usize),
}

// SAFETY: declarations match `crates/tntmux-vt/c/vterm_shim.h` linked statically by `build.rs`.
unsafe extern "C" {
    fn tntmux_vt_new(
        rows: c_int,
        cols: c_int,
        callbacks: *const RawCallbacks,
        user: *mut c_void,
    ) -> *mut OpaqueVt;
    fn tntmux_vt_free(vt: *mut OpaqueVt);
    fn tntmux_vt_set_user(vt: *mut OpaqueVt, user: *mut c_void);
    fn tntmux_vt_set_answer_queries(vt: *mut OpaqueVt, enabled: bool);
    fn tntmux_vt_write(vt: *mut OpaqueVt, data: *const u8, len: usize) -> usize;
    fn tntmux_vt_resize(vt: *mut OpaqueVt, rows: c_int, cols: c_int);
    fn tntmux_vt_reset(vt: *mut OpaqueVt, hard: bool);
    fn tntmux_vt_set_default_colors(vt: *mut OpaqueVt, fg_rgb: u32, bg_rgb: u32);
    fn tntmux_vt_set_palette_color(vt: *mut OpaqueVt, index: c_int, rgb: u32);
    fn tntmux_vt_set_bold_highbright(vt: *mut OpaqueVt, enabled: bool);
    fn tntmux_vt_get_cell(
        vt: *const OpaqueVt,
        row: c_int,
        col: c_int,
        out_cell: *mut VtCell,
    ) -> bool;
    fn tntmux_vt_get_row(
        vt: *const OpaqueVt,
        row: c_int,
        out_cells: *mut VtCell,
        max_cols: c_int,
    ) -> c_int;
    fn tntmux_vt_get_cursor(vt: *const OpaqueVt, out_row: *mut c_int, out_col: *mut c_int);
    fn tntmux_vt_get_size(vt: *const OpaqueVt, out_rows: *mut c_int, out_cols: *mut c_int);
    fn tntmux_vt_line_continuation(vt: *const OpaqueVt, row: c_int) -> bool;
    fn tntmux_vt_encode_key(vt: *mut OpaqueVt, key: c_int, modifiers: c_int);
    fn tntmux_vt_encode_unichar(vt: *mut OpaqueVt, codepoint: u32, modifiers: c_int);
    fn tntmux_vt_paste_boundary(vt: *mut OpaqueVt, is_start: bool);
}

struct HandlerSlot<'a> {
    handler: &'a mut dyn VtHandler,
    panicked: bool,
}

fn with_handler<R>(user: *mut c_void, default: R, f: impl FnOnce(&mut dyn VtHandler) -> R) -> R {
    if user.is_null() {
        return default;
    }
    // SAFETY: invariant 2 guarantees `user` points to a live `HandlerSlot` on the caller's stack
    // for the duration of the active `CallbackScope`, with exclusive access.
    let slot = unsafe { &mut *(user as *mut HandlerSlot<'_>) };
    if slot.panicked {
        return default;
    }
    // Invariant 3: never unwind across C frames; latch any panic to stop further callbacks.
    match catch_unwind(AssertUnwindSafe(|| f(slot.handler))) {
        Ok(value) => value,
        Err(_) => {
            slot.panicked = true;
            default
        }
    }
}

fn bytes_from_c<'a>(data: *const u8, len: usize) -> &'a [u8] {
    if data.is_null() || len == 0 {
        return &[];
    }
    // SAFETY: invariant 4 guarantees `data` is valid for `len` bytes during the callback.
    unsafe { std::slice::from_raw_parts(data, len) }
}

extern "C" fn tramp_damage(
    user: *mut c_void,
    start_row: c_int,
    end_row: c_int,
    start_col: c_int,
    end_col: c_int,
) {
    with_handler(user, (), |h| {
        h.damage(VtRect {
            start_row,
            end_row,
            start_col,
            end_col,
        });
    });
}

extern "C" fn tramp_moverect(
    user: *mut c_void,
    dest_sr: c_int,
    dest_er: c_int,
    dest_sc: c_int,
    dest_ec: c_int,
    src_sr: c_int,
    src_er: c_int,
    src_sc: c_int,
    src_ec: c_int,
) -> c_int {
    let handled = with_handler(user, false, |h| {
        h.moverect(
            VtRect {
                start_row: dest_sr,
                end_row: dest_er,
                start_col: dest_sc,
                end_col: dest_ec,
            },
            VtRect {
                start_row: src_sr,
                end_row: src_er,
                start_col: src_sc,
                end_col: src_ec,
            },
        )
    });
    c_int::from(handled)
}

extern "C" fn tramp_movecursor(
    user: *mut c_void,
    new_row: c_int,
    new_col: c_int,
    old_row: c_int,
    old_col: c_int,
    visible: bool,
) {
    with_handler(user, (), |h| {
        h.movecursor(new_row, new_col, old_row, old_col, visible);
    });
}

extern "C" fn tramp_settermprop_bool(user: *mut c_void, prop: c_int, value: bool) {
    if let Some(prop) = VtProp::from_raw(prop) {
        with_handler(user, (), |h| h.set_prop_bool(prop, value));
    }
}

extern "C" fn tramp_settermprop_int(user: *mut c_void, prop: c_int, value: c_int) {
    if let Some(prop) = VtProp::from_raw(prop) {
        with_handler(user, (), |h| h.set_prop_int(prop, value));
    }
}

extern "C" fn tramp_settermprop_string(
    user: *mut c_void,
    prop: c_int,
    data: *const u8,
    len: usize,
    initial: bool,
    is_final: bool,
) {
    if let Some(prop) = VtProp::from_raw(prop) {
        let bytes = bytes_from_c(data, len);
        with_handler(user, (), |h| {
            h.set_prop_string(prop, bytes, initial, is_final);
        });
    }
}

extern "C" fn tramp_bell(user: *mut c_void) {
    with_handler(user, (), |h| h.bell());
}

extern "C" fn tramp_sb_pushline(
    user: *mut c_void,
    cols: c_int,
    cells: *const VtCell,
    soft_wrapped: bool,
) {
    if cells.is_null() || cols <= 0 {
        return;
    }
    // SAFETY: invariant 4 guarantees `cells` points to `cols` initialized `VtCell` values.
    let slice = unsafe { std::slice::from_raw_parts(cells, cols as usize) };
    with_handler(user, (), |h| h.push_scrollback(slice, soft_wrapped));
}

extern "C" fn tramp_sb_popline(user: *mut c_void, cols: c_int, out_cells: *mut VtCell) -> c_int {
    if out_cells.is_null() || cols <= 0 {
        return 0;
    }
    // SAFETY: invariant 4 guarantees `out_cells` points to `cols` writable `VtCell` values.
    let slice = unsafe { std::slice::from_raw_parts_mut(out_cells, cols as usize) };
    c_int::from(with_handler(user, false, |h| h.pop_scrollback(slice)))
}

extern "C" fn tramp_sb_clear(user: *mut c_void) {
    with_handler(user, (), |h| h.clear_scrollback());
}

extern "C" fn tramp_osc_fallback(
    user: *mut c_void,
    command: c_int,
    data: *const u8,
    len: usize,
    initial: bool,
    is_final: bool,
    cursor_row: c_int,
    cursor_col: c_int,
) {
    let bytes = bytes_from_c(data, len);
    with_handler(user, (), |h| {
        h.osc_fallback(command, bytes, initial, is_final, cursor_row, cursor_col);
    });
}

extern "C" fn tramp_selection_set(
    user: *mut c_void,
    mask: u32,
    data: *const u8,
    len: usize,
    initial: bool,
    is_final: bool,
) {
    let bytes = bytes_from_c(data, len);
    with_handler(user, (), |h| {
        h.selection_set(mask, bytes, initial, is_final);
    });
}

extern "C" fn tramp_output(user: *mut c_void, data: *const u8, len: usize) {
    let bytes = bytes_from_c(data, len);
    with_handler(user, (), |h| h.output(bytes));
}

static RAW_CALLBACKS: RawCallbacks = RawCallbacks {
    damage: tramp_damage,
    moverect: tramp_moverect,
    movecursor: tramp_movecursor,
    settermprop_bool: tramp_settermprop_bool,
    settermprop_int: tramp_settermprop_int,
    settermprop_string: tramp_settermprop_string,
    bell: tramp_bell,
    sb_pushline: tramp_sb_pushline,
    sb_popline: tramp_sb_popline,
    sb_clear: tramp_sb_clear,
    osc_fallback: tramp_osc_fallback,
    selection_set: tramp_selection_set,
    output: tramp_output,
};

struct CallbackScope {
    vt: NonNull<OpaqueVt>,
}

impl CallbackScope {
    fn new(vt: NonNull<OpaqueVt>, slot: &mut HandlerSlot<'_>) -> Self {
        // SAFETY: invariant 1 and 2; `slot` outlives this scope and `Drop` clears the pointer.
        unsafe { tntmux_vt_set_user(vt.as_ptr(), ptr::from_mut(slot).cast::<c_void>()) };
        Self { vt }
    }
}

impl Drop for CallbackScope {
    fn drop(&mut self) {
        // SAFETY: invariant 1 and 2; clears the borrowed handler pointer before it ends.
        unsafe { tntmux_vt_set_user(self.vt.as_ptr(), ptr::null_mut()) };
    }
}

/// Owned `libvterm` instance exposing safe methods over the C99 shim.
pub struct RawVTerm {
    ptr: NonNull<OpaqueVt>,
}

// SAFETY: `TntmuxVt` holds no thread-local state and `RawVTerm` enforces exclusive `&mut self`
// access for every mutating call (moving between threads is safe; sharing without a lock is not).
unsafe impl Send for RawVTerm {}

impl RawVTerm {
    /// Creates a terminal with `rows` by `cols` cells (within `1..=MAX_ROWS`, `1..=MAX_COLS`),
    /// `answer_queries = false`, and reflow off.
    pub fn new(rows: u16, cols: u16) -> Option<Self> {
        if rows == 0 || cols == 0 || rows > MAX_ROWS || cols > MAX_COLS {
            return None;
        }
        // SAFETY: `RAW_CALLBACKS` is `'static` and `user` is null until `CallbackScope` runs.
        let raw = unsafe {
            tntmux_vt_new(
                c_int::from(rows),
                c_int::from(cols),
                &RAW_CALLBACKS,
                ptr::null_mut(),
            )
        };
        NonNull::new(raw).map(|ptr| Self { ptr })
    }

    fn with_scope<R>(
        &mut self,
        handler: &mut dyn VtHandler,
        f: impl FnOnce(*mut OpaqueVt) -> R,
    ) -> R {
        let mut slot = HandlerSlot {
            handler,
            panicked: false,
        };
        let _scope = CallbackScope::new(self.ptr, &mut slot);
        f(self.ptr.as_ptr())
    }

    /// Controls whether `libvterm` emits replies to terminal queries during [`Self::write`].
    pub fn set_answer_queries(&mut self, enabled: bool) {
        // SAFETY: invariant 1 guarantees `self.ptr` is live and exclusively borrowed.
        unsafe { tntmux_vt_set_answer_queries(self.ptr.as_ptr(), enabled) };
    }

    /// Feeds terminal output bytes and flushes merged damage to `handler`.
    pub fn write(&mut self, bytes: &[u8], handler: &mut dyn VtHandler) -> usize {
        if bytes.is_empty() {
            return 0;
        }
        self.with_scope(handler, |vt| {
            // SAFETY: invariant 1 and valid slice pointer/length for `bytes`.
            unsafe { tntmux_vt_write(vt, bytes.as_ptr(), bytes.len()) }
        })
    }

    /// Resizes the terminal without reflow (ignoring out-of-range sizes) and flushes damage.
    pub fn resize(&mut self, rows: u16, cols: u16, handler: &mut dyn VtHandler) {
        if rows == 0 || cols == 0 || rows > MAX_ROWS || cols > MAX_COLS {
            return;
        }
        self.with_scope(handler, |vt| {
            // SAFETY: invariant 1 guarantees `vt` is live and exclusively borrowed.
            unsafe { tntmux_vt_resize(vt, c_int::from(rows), c_int::from(cols)) };
        });
    }

    /// Resets the screen state (soft or hard) and flushes damage to `handler`.
    pub fn reset(&mut self, hard: bool, handler: &mut dyn VtHandler) {
        self.with_scope(handler, |vt| {
            // SAFETY: invariant 1 guarantees `vt` is live and exclusively borrowed.
            unsafe { tntmux_vt_reset(vt, hard) };
        });
    }

    /// Sets the default foreground and background 24-bit RGB colors (`0xRRGGBB`).
    pub fn set_default_colors(&mut self, fg_rgb: u32, bg_rgb: u32) {
        // SAFETY: invariant 1 guarantees `self.ptr` is live and exclusively borrowed.
        unsafe { tntmux_vt_set_default_colors(self.ptr.as_ptr(), fg_rgb, bg_rgb) };
    }

    /// Sets ANSI palette slot `index` (`0..=15`) to a 24-bit RGB color (`0xRRGGBB`).
    pub fn set_palette_color(&mut self, index: u8, rgb: u32) {
        if index > 15 {
            return;
        }
        // SAFETY: invariant 1 guarantees `self.ptr` is live and exclusively borrowed.
        unsafe { tntmux_vt_set_palette_color(self.ptr.as_ptr(), c_int::from(index), rgb) };
    }

    /// Controls whether bold text maps ANSI colors 0–7 to bright slots 8–15.
    pub fn set_bold_highbright(&mut self, enabled: bool) {
        // SAFETY: invariant 1 guarantees `self.ptr` is live and exclusively borrowed.
        unsafe { tntmux_vt_set_bold_highbright(self.ptr.as_ptr(), enabled) };
    }

    /// Reads one cell at `(row, col)`, returning `None` when out of bounds.
    pub fn cell(&self, row: i32, col: i32) -> Option<VtCell> {
        let mut cell = VtCell::default();
        // SAFETY: invariant 1 guarantees `self.ptr` is live and `cell` is valid writable storage.
        let ok = unsafe { tntmux_vt_get_cell(self.ptr.as_ptr(), row, col, &mut cell) };
        ok.then_some(cell)
    }

    /// Copies up to `out.len()` cells of `row` into `out` and returns how many cells were filled.
    pub fn read_row(&self, row: i32, out: &mut [VtCell]) -> usize {
        if out.is_empty() {
            return 0;
        }
        let max_cols = c_int::try_from(out.len()).unwrap_or(c_int::MAX);
        // SAFETY: invariant 1 guarantees `self.ptr` is live and `out` holds `max_cols` elements.
        let count =
            unsafe { tntmux_vt_get_row(self.ptr.as_ptr(), row, out.as_mut_ptr(), max_cols) };
        usize::try_from(count).unwrap_or(0)
    }

    /// Returns the current `(row, col)` cursor position.
    pub fn cursor_pos(&self) -> (i32, i32) {
        let mut row: c_int = 0;
        let mut col: c_int = 0;
        // SAFETY: invariant 1 guarantees `self.ptr` is live and stack outputs are valid.
        unsafe { tntmux_vt_get_cursor(self.ptr.as_ptr(), &mut row, &mut col) };
        (row, col)
    }

    /// Returns the current `(rows, cols)` screen dimensions.
    pub fn size(&self) -> (i32, i32) {
        let mut rows: c_int = 0;
        let mut cols: c_int = 0;
        // SAFETY: invariant 1 guarantees `self.ptr` is live and stack outputs are valid.
        unsafe { tntmux_vt_get_size(self.ptr.as_ptr(), &mut rows, &mut cols) };
        (rows, cols)
    }

    /// Returns whether `row` continues the previous row via soft wrap.
    pub fn line_continuation(&self, row: i32) -> bool {
        // SAFETY: invariant 1 guarantees `self.ptr` is live.
        unsafe { tntmux_vt_line_continuation(self.ptr.as_ptr(), row) }
    }

    /// Encodes a special key (`VTermKey`) and delivers resulting bytes to `handler.output`.
    pub fn encode_key(&mut self, key: i32, modifiers: i32, handler: &mut dyn VtHandler) {
        self.with_scope(handler, |vt| {
            // SAFETY: invariant 1 guarantees `vt` is live and exclusively borrowed.
            unsafe { tntmux_vt_encode_key(vt, key, modifiers) };
        });
    }

    /// Encodes a Unicode character and delivers resulting bytes to `handler.output`.
    pub fn encode_unichar(&mut self, ch: char, modifiers: i32, handler: &mut dyn VtHandler) {
        self.with_scope(handler, |vt| {
            // SAFETY: invariant 1 guarantees `vt` is live and exclusively borrowed.
            unsafe { tntmux_vt_encode_unichar(vt, u32::from(ch), modifiers) };
        });
    }

    /// Emits bracketed-paste start or end sequences to `handler.output` when active.
    pub fn paste_boundary(&mut self, is_start: bool, handler: &mut dyn VtHandler) {
        self.with_scope(handler, |vt| {
            // SAFETY: invariant 1 guarantees `vt` is live and exclusively borrowed.
            unsafe { tntmux_vt_paste_boundary(vt, is_start) };
        });
    }
}

impl Drop for RawVTerm {
    fn drop(&mut self) {
        // SAFETY: invariant 1 guarantees unique ownership and a single free.
        unsafe { tntmux_vt_free(self.ptr.as_ptr()) };
    }
}
