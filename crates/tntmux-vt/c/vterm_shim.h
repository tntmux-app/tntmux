#ifndef TNTMUX_VTERM_SHIM_H
#define TNTMUX_VTERM_SHIM_H

#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>

#define TNTMUX_VT_MAX_CHARS 16
#define TNTMUX_VT_MAX_ROWS 1024
#define TNTMUX_VT_MAX_COLS 1024

/* Explicit bit positions for TntmuxVtCell.flags (no C bitfields across FFI). */
#define TNTMUX_VT_FLAG_BOLD (1u << 0)
#define TNTMUX_VT_FLAG_UNDERLINE_SHIFT 1u
#define TNTMUX_VT_FLAG_UNDERLINE_MASK (3u << 1)
#define TNTMUX_VT_FLAG_ITALIC (1u << 3)
#define TNTMUX_VT_FLAG_BLINK (1u << 4)
#define TNTMUX_VT_FLAG_REVERSE (1u << 5)
#define TNTMUX_VT_FLAG_CONCEAL (1u << 6)
#define TNTMUX_VT_FLAG_STRIKE (1u << 7)
#define TNTMUX_VT_FLAG_FONT_SHIFT 8u
#define TNTMUX_VT_FLAG_FONT_MASK (0xFu << 8)
#define TNTMUX_VT_FLAG_DWL (1u << 12)
#define TNTMUX_VT_FLAG_DHL_SHIFT 13u
#define TNTMUX_VT_FLAG_DHL_MASK (3u << 13)
#define TNTMUX_VT_FLAG_SMALL (1u << 15)
#define TNTMUX_VT_FLAG_BASELINE_SHIFT 16u
#define TNTMUX_VT_FLAG_BASELINE_MASK (3u << 16)
#define TNTMUX_VT_FLAG_DEFAULT_FG (1u << 18)
#define TNTMUX_VT_FLAG_DEFAULT_BG (1u << 19)

typedef struct TntmuxVt TntmuxVt;

typedef struct {
  uint32_t chars[TNTMUX_VT_MAX_CHARS];
  uint32_t fg_rgb;
  uint32_t bg_rgb;
  uint32_t flags;
  uint8_t width;
  uint8_t _pad[3];
} TntmuxVtCell;

typedef struct {
  void (*damage)(void *user, int start_row, int end_row, int start_col,
                 int end_col);
  int (*moverect)(void *user, int dest_sr, int dest_er, int dest_sc,
                  int dest_ec, int src_sr, int src_er, int src_sc, int src_ec);
  void (*movecursor)(void *user, int new_row, int new_col, int old_row,
                     int old_col, bool visible);
  void (*settermprop_bool)(void *user, int prop, bool value);
  void (*settermprop_int)(void *user, int prop, int value);
  void (*settermprop_string)(void *user, int prop, const uint8_t *data,
                             size_t len, bool initial, bool is_final);
  void (*bell)(void *user);
  void (*sb_pushline)(void *user, int cols, const TntmuxVtCell *cells,
                      bool soft_wrapped);
  int (*sb_popline)(void *user, int cols, TntmuxVtCell *out_cells);
  void (*sb_clear)(void *user);
  void (*osc_fallback)(void *user, int command, const uint8_t *data, size_t len,
                       bool initial, bool is_final, int cursor_row,
                       int cursor_col);
  void (*selection_set)(void *user, uint32_t mask, const uint8_t *data,
                        size_t len, bool initial, bool is_final);
  void (*output)(void *user, const uint8_t *data, size_t len);
} TntmuxVtCallbacks;

TntmuxVt *tntmux_vt_new(int rows, int cols, const TntmuxVtCallbacks *callbacks,
                        void *user);
void tntmux_vt_free(TntmuxVt *vt);

void tntmux_vt_set_user(TntmuxVt *vt, void *user);
void tntmux_vt_set_answer_queries(TntmuxVt *vt, bool enabled);
size_t tntmux_vt_write(TntmuxVt *vt, const uint8_t *data, size_t len);
void tntmux_vt_resize(TntmuxVt *vt, int rows, int cols);
void tntmux_vt_reset(TntmuxVt *vt, bool hard);

void tntmux_vt_set_default_colors(TntmuxVt *vt, uint32_t fg_rgb,
                                  uint32_t bg_rgb);
void tntmux_vt_set_palette_color(TntmuxVt *vt, int index, uint32_t rgb);
void tntmux_vt_set_bold_highbright(TntmuxVt *vt, bool enabled);

bool tntmux_vt_get_cell(const TntmuxVt *vt, int row, int col,
                        TntmuxVtCell *out_cell);
int tntmux_vt_get_row(const TntmuxVt *vt, int row, TntmuxVtCell *out_cells,
                      int max_cols);
void tntmux_vt_get_cursor(const TntmuxVt *vt, int *out_row, int *out_col);
void tntmux_vt_get_size(const TntmuxVt *vt, int *out_rows, int *out_cols);
bool tntmux_vt_line_continuation(const TntmuxVt *vt, int row);

void tntmux_vt_encode_key(TntmuxVt *vt, int key, int modifiers);
void tntmux_vt_encode_unichar(TntmuxVt *vt, uint32_t codepoint, int modifiers);
void tntmux_vt_paste_boundary(TntmuxVt *vt, bool is_start);

#endif
