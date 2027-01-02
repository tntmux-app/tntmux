#include "vterm_shim.h"

#include <stdint.h>
#include <stdlib.h>
#include <string.h>
#include <vterm.h>

#define SELECTION_BUFFER_BYTES 8192

typedef char tntmux_vt_chars_check
    [(TNTMUX_VT_MAX_CHARS == VTERM_MAX_CHARS_PER_CELL) ? 1 : -1];

struct TntmuxVt {
  VTerm *vt;
  VTermScreen *screen;
  VTermState *state;
  TntmuxVtCallbacks callbacks;
  void *user;
  VTermScreenCallbacks screen_cbs;
  VTermStateFallbacks state_fallbacks;
  VTermSelectionCallbacks selection_cbs;
  char selection_buf[SELECTION_BUFFER_BYTES];
  TntmuxVtCell *sb_scratch;
  int sb_scratch_cap;
  int rows;
  int cols;
  VTermPos osc_cursor;
  bool answer_queries;
  bool writing;
};

static uint32_t resolve_rgb(const TntmuxVt *vt, const VTermColor *color) {
  VTermColor resolved = *color;
  if (VTERM_COLOR_IS_DEFAULT_FG(&resolved)) {
    VTermColor fg;
    VTermColor bg;
    vterm_state_get_default_colors(vt->state, &fg, &bg);
    resolved = fg;
  } else if (VTERM_COLOR_IS_DEFAULT_BG(&resolved)) {
    VTermColor fg;
    VTermColor bg;
    vterm_state_get_default_colors(vt->state, &fg, &bg);
    resolved = bg;
  }
  if (VTERM_COLOR_IS_INDEXED(&resolved)) {
    vterm_state_get_palette_color(vt->state, resolved.indexed.idx, &resolved);
  }
  return ((uint32_t)resolved.rgb.red << 16) |
         ((uint32_t)resolved.rgb.green << 8) | (uint32_t)resolved.rgb.blue;
}

static void pack_cell(const TntmuxVt *vt, const VTermScreenCell *src,
                      TntmuxVtCell *dst) {
  memset(dst, 0, sizeof(*dst));
  if (src->chars[0] == UINT32_MAX) {
    /* Trailing half of a double-width glyph stays empty with width 0. */
    dst->width = 0;
  } else {
    for (int i = 0; i < TNTMUX_VT_MAX_CHARS && src->chars[i] != 0; i++) {
      dst->chars[i] = src->chars[i];
    }
    dst->width = src->width > 0 ? (uint8_t)src->width : 0;
  }
  dst->fg_rgb = resolve_rgb(vt, &src->fg);
  dst->bg_rgb = resolve_rgb(vt, &src->bg);

  uint32_t flags = 0;
  if (src->attrs.bold) flags |= TNTMUX_VT_FLAG_BOLD;
  flags |= ((uint32_t)(src->attrs.underline & 3u)
            << TNTMUX_VT_FLAG_UNDERLINE_SHIFT);
  if (src->attrs.italic) flags |= TNTMUX_VT_FLAG_ITALIC;
  if (src->attrs.blink) flags |= TNTMUX_VT_FLAG_BLINK;
  if (src->attrs.reverse) flags |= TNTMUX_VT_FLAG_REVERSE;
  if (src->attrs.conceal) flags |= TNTMUX_VT_FLAG_CONCEAL;
  if (src->attrs.strike) flags |= TNTMUX_VT_FLAG_STRIKE;
  flags |= ((uint32_t)(src->attrs.font & 0xFu) << TNTMUX_VT_FLAG_FONT_SHIFT);
  if (src->attrs.dwl) flags |= TNTMUX_VT_FLAG_DWL;
  flags |= ((uint32_t)(src->attrs.dhl & 3u) << TNTMUX_VT_FLAG_DHL_SHIFT);
  if (src->attrs.small) flags |= TNTMUX_VT_FLAG_SMALL;
  flags |=
      ((uint32_t)(src->attrs.baseline & 3u) << TNTMUX_VT_FLAG_BASELINE_SHIFT);
  if (VTERM_COLOR_IS_DEFAULT_FG(&src->fg)) flags |= TNTMUX_VT_FLAG_DEFAULT_FG;
  if (VTERM_COLOR_IS_DEFAULT_BG(&src->bg)) flags |= TNTMUX_VT_FLAG_DEFAULT_BG;
  dst->flags = flags;
}

static void unpack_cell(const TntmuxVtCell *src, VTermScreenCell *dst) {
  memset(dst, 0, sizeof(*dst));
  for (int i = 0; i < TNTMUX_VT_MAX_CHARS && src->chars[i] != 0; i++) {
    dst->chars[i] = src->chars[i];
  }
  /* Always supply a positive step (1 or 2) so libvterm's resize loop never
   * stalls on 0 or underflows on a negative signed char. */
  dst->width = (src->width == 2 && dst->chars[0] != 0) ? 2 : 1;
  vterm_color_rgb(&dst->fg, (uint8_t)((src->fg_rgb >> 16) & 0xFFu),
                  (uint8_t)((src->fg_rgb >> 8) & 0xFFu),
                  (uint8_t)(src->fg_rgb & 0xFFu));
  if (src->flags & TNTMUX_VT_FLAG_DEFAULT_FG) {
    dst->fg.type |= VTERM_COLOR_DEFAULT_FG;
  }
  vterm_color_rgb(&dst->bg, (uint8_t)((src->bg_rgb >> 16) & 0xFFu),
                  (uint8_t)((src->bg_rgb >> 8) & 0xFFu),
                  (uint8_t)(src->bg_rgb & 0xFFu));
  if (src->flags & TNTMUX_VT_FLAG_DEFAULT_BG) {
    dst->bg.type |= VTERM_COLOR_DEFAULT_BG;
  }
  dst->attrs.bold = (src->flags & TNTMUX_VT_FLAG_BOLD) ? 1u : 0u;
  dst->attrs.underline = (src->flags & TNTMUX_VT_FLAG_UNDERLINE_MASK) >>
                         TNTMUX_VT_FLAG_UNDERLINE_SHIFT;
  dst->attrs.italic = (src->flags & TNTMUX_VT_FLAG_ITALIC) ? 1u : 0u;
  dst->attrs.blink = (src->flags & TNTMUX_VT_FLAG_BLINK) ? 1u : 0u;
  dst->attrs.reverse = (src->flags & TNTMUX_VT_FLAG_REVERSE) ? 1u : 0u;
  dst->attrs.conceal = (src->flags & TNTMUX_VT_FLAG_CONCEAL) ? 1u : 0u;
  dst->attrs.strike = (src->flags & TNTMUX_VT_FLAG_STRIKE) ? 1u : 0u;
  dst->attrs.font =
      (src->flags & TNTMUX_VT_FLAG_FONT_MASK) >> TNTMUX_VT_FLAG_FONT_SHIFT;
  dst->attrs.dwl = (src->flags & TNTMUX_VT_FLAG_DWL) ? 1u : 0u;
  dst->attrs.dhl =
      (src->flags & TNTMUX_VT_FLAG_DHL_MASK) >> TNTMUX_VT_FLAG_DHL_SHIFT;
  dst->attrs.small = (src->flags & TNTMUX_VT_FLAG_SMALL) ? 1u : 0u;
  dst->attrs.baseline = (src->flags & TNTMUX_VT_FLAG_BASELINE_MASK) >>
                        TNTMUX_VT_FLAG_BASELINE_SHIFT;
}

static bool ensure_sb_scratch(TntmuxVt *vt, int cols) {
  if (cols <= 0 || (size_t)cols > SIZE_MAX / sizeof(TntmuxVtCell)) return false;
  if (cols <= vt->sb_scratch_cap) return true;
  TntmuxVtCell *next =
      (TntmuxVtCell *)realloc(vt->sb_scratch, (size_t)cols * sizeof(*next));
  if (!next) return false;
  vt->sb_scratch = next;
  vt->sb_scratch_cap = cols;
  return true;
}

static int cb_damage(VTermRect rect, void *user) {
  TntmuxVt *vt = (TntmuxVt *)user;
  if (vt->user && vt->callbacks.damage) {
    vt->callbacks.damage(vt->user, rect.start_row, rect.end_row, rect.start_col,
                         rect.end_col);
  }
  return 1;
}

static int cb_moverect(VTermRect dest, VTermRect src, void *user) {
  TntmuxVt *vt = (TntmuxVt *)user;
  if (vt->user && vt->callbacks.moverect) {
    return vt->callbacks.moverect(vt->user, dest.start_row, dest.end_row,
                                  dest.start_col, dest.end_col, src.start_row,
                                  src.end_row, src.start_col, src.end_col);
  }
  return 0;
}

static int cb_movecursor(VTermPos pos, VTermPos oldpos, int visible,
                         void *user) {
  TntmuxVt *vt = (TntmuxVt *)user;
  if (vt->user && vt->callbacks.movecursor) {
    vt->callbacks.movecursor(vt->user, pos.row, pos.col, oldpos.row, oldpos.col,
                             visible != 0);
  }
  return 1;
}

static int cb_settermprop(VTermProp prop, VTermValue *val, void *user) {
  TntmuxVt *vt = (TntmuxVt *)user;
  if (!vt->user || !val) return 1;
  switch (vterm_get_prop_type(prop)) {
    case VTERM_VALUETYPE_BOOL:
      if (vt->callbacks.settermprop_bool) {
        vt->callbacks.settermprop_bool(vt->user, (int)prop, val->boolean != 0);
      }
      break;
    case VTERM_VALUETYPE_INT:
      if (vt->callbacks.settermprop_int) {
        vt->callbacks.settermprop_int(vt->user, (int)prop, val->number);
      }
      break;
    case VTERM_VALUETYPE_STRING:
      if (vt->callbacks.settermprop_string) {
        vt->callbacks.settermprop_string(
            vt->user, (int)prop, (const uint8_t *)val->string.str,
            (size_t)val->string.len, val->string.initial, val->string.final);
      }
      break;
    default:
      break;
  }
  return 1;
}

static int cb_bell(void *user) {
  TntmuxVt *vt = (TntmuxVt *)user;
  if (vt->user && vt->callbacks.bell) {
    vt->callbacks.bell(vt->user);
  }
  return 1;
}

static int cb_sb_pushline(int cols, const VTermScreenCell *cells, void *user) {
  TntmuxVt *vt = (TntmuxVt *)user;
  if (!vt->user || !vt->callbacks.sb_pushline || cols <= 0 || !cells) {
    return 1;
  }
  if (!ensure_sb_scratch(vt, cols)) return 0;
  for (int c = 0; c < cols; c++) {
    pack_cell(vt, &cells[c], &vt->sb_scratch[c]);
  }
  bool soft_wrapped = vterm_screen_sb_push_wrapped(vt->screen);
  vt->callbacks.sb_pushline(vt->user, cols, vt->sb_scratch, soft_wrapped);
  return 1;
}

static int cb_sb_popline(int cols, VTermScreenCell *cells, void *user) {
  TntmuxVt *vt = (TntmuxVt *)user;
  if (!vt->user || !vt->callbacks.sb_popline || cols <= 0 || !cells) {
    return 0;
  }
  if (!ensure_sb_scratch(vt, cols)) return 0;
  memset(vt->sb_scratch, 0, (size_t)cols * sizeof(TntmuxVtCell));
  int popped = vt->callbacks.sb_popline(vt->user, cols, vt->sb_scratch);
  if (!popped) return 0;
  for (int c = 0; c < cols; c++) {
    unpack_cell(&vt->sb_scratch[c], &cells[c]);
  }
  return 1;
}

static int cb_sb_clear(void *user) {
  TntmuxVt *vt = (TntmuxVt *)user;
  if (vt->user && vt->callbacks.sb_clear) {
    vt->callbacks.sb_clear(vt->user);
  }
  return 1;
}

static int cb_osc_fallback(int command, VTermStringFragment frag, void *user) {
  TntmuxVt *vt = (TntmuxVt *)user;
  if (frag.initial) {
    vterm_state_get_cursorpos(vt->state, &vt->osc_cursor);
  }
  if (vt->user && vt->callbacks.osc_fallback) {
    vt->callbacks.osc_fallback(vt->user, command, (const uint8_t *)frag.str,
                               (size_t)frag.len, frag.initial, frag.final,
                               vt->osc_cursor.row, vt->osc_cursor.col);
  }
  return 1;
}

static int cb_selection_set(VTermSelectionMask mask, VTermStringFragment frag,
                            void *user) {
  TntmuxVt *vt = (TntmuxVt *)user;
  if (vt->user && vt->callbacks.selection_set) {
    vt->callbacks.selection_set(vt->user, (uint32_t)mask,
                                (const uint8_t *)frag.str, (size_t)frag.len,
                                frag.initial, frag.final);
  }
  return 1;
}

static int cb_selection_query(VTermSelectionMask mask, void *user) {
  (void)mask;
  (void)user;
  /* Clipboard queries stay off (ADR 0008). */
  return 0;
}

static void cb_output(const char *data, size_t len, void *user) {
  TntmuxVt *vt = (TntmuxVt *)user;
  if (vt->writing && !vt->answer_queries) {
    return;
  }
  if (vt->user && vt->callbacks.output && len > 0) {
    vt->callbacks.output(vt->user, (const uint8_t *)data, len);
  }
}

TntmuxVt *tntmux_vt_new(int rows, int cols, const TntmuxVtCallbacks *callbacks,
                        void *user) {
  if (rows <= 0 || cols <= 0 || rows > TNTMUX_VT_MAX_ROWS ||
      cols > TNTMUX_VT_MAX_COLS || !callbacks) {
    return NULL;
  }
  TntmuxVt *vt = (TntmuxVt *)calloc(1, sizeof(*vt));
  if (!vt) return NULL;

  vt->vt = vterm_new(rows, cols);
  if (!vt->vt) {
    free(vt);
    return NULL;
  }
  vt->rows = rows;
  vt->cols = cols;
  vt->callbacks = *callbacks;
  vt->user = user;
  vt->answer_queries = false;
  vt->writing = false;

  vterm_set_utf8(vt->vt, 1);
  vterm_output_set_callback(vt->vt, cb_output, vt);

  vt->screen = vterm_obtain_screen(vt->vt);
  vt->state = vterm_obtain_state(vt->vt);
  if (!vt->screen || !vt->state) {
    vterm_free(vt->vt);
    free(vt);
    return NULL;
  }

  vterm_screen_enable_altscreen(vt->screen, 1);
  /* tmux owns reflow and reseeds on resize. */
  vterm_screen_enable_reflow(vt->screen, false);

  vt->screen_cbs.damage = cb_damage;
  vt->screen_cbs.moverect = cb_moverect;
  vt->screen_cbs.movecursor = cb_movecursor;
  vt->screen_cbs.settermprop = cb_settermprop;
  vt->screen_cbs.bell = cb_bell;
  vt->screen_cbs.sb_pushline = cb_sb_pushline;
  vt->screen_cbs.sb_popline = cb_sb_popline;
  vt->screen_cbs.sb_clear = cb_sb_clear;
  vterm_screen_set_callbacks(vt->screen, &vt->screen_cbs, vt);

  vt->state_fallbacks.osc = cb_osc_fallback;
  vterm_state_set_unrecognised_fallbacks(vt->state, &vt->state_fallbacks, vt);

  vt->selection_cbs.set = cb_selection_set;
  vt->selection_cbs.query = cb_selection_query;
  vterm_state_set_selection_callbacks(vt->state, &vt->selection_cbs, vt,
                                      vt->selection_buf,
                                      sizeof(vt->selection_buf));

  vterm_screen_set_damage_merge(vt->screen, VTERM_DAMAGE_SCROLL);
  vterm_screen_reset(vt->screen, 1);
  return vt;
}

void tntmux_vt_free(TntmuxVt *vt) {
  if (!vt) return;
  if (vt->vt) {
    vterm_free(vt->vt);
  }
  free(vt->sb_scratch);
  free(vt);
}

void tntmux_vt_set_user(TntmuxVt *vt, void *user) {
  if (vt) vt->user = user;
}

void tntmux_vt_set_answer_queries(TntmuxVt *vt, bool enabled) {
  if (vt) vt->answer_queries = enabled;
}

size_t tntmux_vt_write(TntmuxVt *vt, const uint8_t *data, size_t len) {
  if (!vt || !data || len == 0) return 0;
  vt->writing = true;
  size_t written = vterm_input_write(vt->vt, (const char *)data, len);
  vterm_screen_flush_damage(vt->screen);
  vt->writing = false;
  return written;
}

void tntmux_vt_resize(TntmuxVt *vt, int rows, int cols) {
  if (!vt || rows <= 0 || cols <= 0 || rows > TNTMUX_VT_MAX_ROWS ||
      cols > TNTMUX_VT_MAX_COLS) {
    return;
  }
  vterm_set_size(vt->vt, rows, cols);
  vt->rows = rows;
  vt->cols = cols;
  vterm_screen_flush_damage(vt->screen);
}

void tntmux_vt_reset(TntmuxVt *vt, bool hard) {
  if (!vt) return;
  vterm_screen_reset(vt->screen, hard ? 1 : 0);
  vterm_screen_flush_damage(vt->screen);
}

void tntmux_vt_set_default_colors(TntmuxVt *vt, uint32_t fg_rgb,
                                  uint32_t bg_rgb) {
  if (!vt) return;
  VTermColor fg;
  VTermColor bg;
  vterm_color_rgb(&fg, (uint8_t)((fg_rgb >> 16) & 0xFFu),
                  (uint8_t)((fg_rgb >> 8) & 0xFFu), (uint8_t)(fg_rgb & 0xFFu));
  vterm_color_rgb(&bg, (uint8_t)((bg_rgb >> 16) & 0xFFu),
                  (uint8_t)((bg_rgb >> 8) & 0xFFu), (uint8_t)(bg_rgb & 0xFFu));
  vterm_screen_set_default_colors(vt->screen, &fg, &bg);
}

void tntmux_vt_set_palette_color(TntmuxVt *vt, int index, uint32_t rgb) {
  if (!vt || index < 0 || index > 15) return;
  VTermColor color;
  vterm_color_rgb(&color, (uint8_t)((rgb >> 16) & 0xFFu),
                  (uint8_t)((rgb >> 8) & 0xFFu), (uint8_t)(rgb & 0xFFu));
  vterm_state_set_palette_color(vt->state, index, &color);
}

void tntmux_vt_set_bold_highbright(TntmuxVt *vt, bool enabled) {
  if (!vt) return;
  vterm_state_set_bold_highbright(vt->state, enabled ? 1 : 0);
}

bool tntmux_vt_get_cell(const TntmuxVt *vt, int row, int col,
                        TntmuxVtCell *out_cell) {
  if (!vt || !out_cell || row < 0 || row >= vt->rows || col < 0 ||
      col >= vt->cols) {
    return false;
  }
  VTermScreenCell raw;
  memset(&raw, 0, sizeof(raw));
  VTermPos pos = {row, col};
  if (!vterm_screen_get_cell(vt->screen, pos, &raw)) return false;
  pack_cell(vt, &raw, out_cell);
  return true;
}

int tntmux_vt_get_row(const TntmuxVt *vt, int row, TntmuxVtCell *out_cells,
                      int max_cols) {
  if (!vt || !out_cells || row < 0 || row >= vt->rows || max_cols <= 0) {
    return 0;
  }
  int count = vt->cols < max_cols ? vt->cols : max_cols;
  for (int col = 0; col < count; col++) {
    VTermScreenCell raw;
    memset(&raw, 0, sizeof(raw));
    VTermPos pos = {row, col};
    if (!vterm_screen_get_cell(vt->screen, pos, &raw)) {
      memset(&out_cells[col], 0, sizeof(TntmuxVtCell));
    } else {
      pack_cell(vt, &raw, &out_cells[col]);
    }
  }
  return count;
}

void tntmux_vt_get_cursor(const TntmuxVt *vt, int *out_row, int *out_col) {
  if (!vt) return;
  VTermPos pos = {0, 0};
  vterm_state_get_cursorpos(vt->state, &pos);
  if (out_row) *out_row = pos.row;
  if (out_col) *out_col = pos.col;
}

void tntmux_vt_get_size(const TntmuxVt *vt, int *out_rows, int *out_cols) {
  if (!vt) return;
  if (out_rows) *out_rows = vt->rows;
  if (out_cols) *out_cols = vt->cols;
}

bool tntmux_vt_line_continuation(const TntmuxVt *vt, int row) {
  if (!vt || row < 0 || row >= vt->rows) return false;
  const VTermLineInfo *info = vterm_state_get_lineinfo(vt->state, row);
  return info ? (info->continuation != 0) : false;
}

void tntmux_vt_encode_key(TntmuxVt *vt, int key, int modifiers) {
  if (!vt || key <= 0 || key >= VTERM_N_KEYS) return;
  vterm_keyboard_key(vt->vt, (VTermKey)key,
                     (VTermModifier)(modifiers & VTERM_ALL_MODS_MASK));
}

void tntmux_vt_encode_unichar(TntmuxVt *vt, uint32_t codepoint, int modifiers) {
  if (!vt) return;
  vterm_keyboard_unichar(vt->vt, codepoint,
                         (VTermModifier)(modifiers & VTERM_ALL_MODS_MASK));
}

void tntmux_vt_paste_boundary(TntmuxVt *vt, bool is_start) {
  if (!vt) return;
  if (is_start) {
    vterm_keyboard_start_paste(vt->vt);
  } else {
    vterm_keyboard_end_paste(vt->vt);
  }
}
