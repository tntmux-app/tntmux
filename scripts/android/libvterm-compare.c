/* libvterm-compare.c: the harness `scripts/android/libvterm-compare.py` builds against one termlib's libvterm (its
 * native patches applied) and runs, to compare two of them at an upgrade.
 *
 *   harness seeds FIRST COUNT   one line per seed: what a seeded stream of writes and resizes leaves
 *   harness cases               the named cases' names, one per line
 *   harness case NAME           what that case's callbacks saw
 *
 * It sets the screen up as termlib's Terminal.cpp does (UTF-8, the alternate screen, reflow off, scroll damage
 * merged), and its moverect returns 1 for a full-width move, as termlib's does with its scroll ops on. Each seed
 * frees its terminal before printing its line, and lines are flushed as they're printed, so a seed or case that
 * hangs or crashes is the one after the last line. */
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#include "vterm.h"

/* FNV-1a, over ints. */
typedef unsigned long long hash;
static void mix(hash *h, int value) { *h = (*h ^ (unsigned)value) * 1099511628211ULL; }
#define HASH_START 1469598103934665603ULL

static struct {
  hash events;               /* pushes and moves, in order */
  hash pushes, nonblank;     /* every pushed line; the lines with text */
  int pushed, pushed_text;
  int trace;                 /* print each callback (named cases) */
} seen;

static int screen_cols;

static int cell_char(const VTermScreenCell *cell) { return cell->chars[0] ? (int)cell->chars[0] : ' '; }

static int on_moverect(VTermRect dest, VTermRect src, void *user) {
  mix(&seen.events, 'm'); mix(&seen.events, src.start_row); mix(&seen.events, dest.start_row);
  mix(&seen.events, src.end_row - src.start_row);
  if(seen.trace)
    printf("move %d-%d to %d-%d\n", src.start_row, src.end_row, dest.start_row, dest.end_row);
  return dest.start_col == 0 && src.start_col == 0 && dest.end_col == screen_cols && src.end_col == screen_cols &&
         dest.end_row - dest.start_row == src.end_row - src.start_row;
}

static int on_pushline(int cols, const VTermScreenCell *cells, void *user) {
  int text = 0;
  hash line = HASH_START;
  for(int col = 0; col < cols; col++) {
    mix(&line, cell_char(&cells[col]));
    text |= cell_char(&cells[col]) != ' ';
  }
  mix(&seen.events, 'p');
  mix(&seen.pushes, (int)line); mix(&seen.pushes, (int)(line >> 32));
  seen.pushed++;
  if(text) {
    mix(&seen.nonblank, (int)line); mix(&seen.nonblank, (int)(line >> 32));
    seen.pushed_text++;
  }
  if(seen.trace) {
    printf("push \"");
    for(int col = 0; col < cols; col++)
      putchar(cell_char(&cells[col]) < 128 ? cell_char(&cells[col]) : '?');
    printf("\"\n");
  }
  return 1;
}

static int on_popline(int cols, VTermScreenCell *cells, void *user) { return 0; }

static VTerm *terminal(int rows, int cols) {
  static VTermScreenCallbacks callbacks;
  callbacks.moverect = on_moverect;
  callbacks.sb_pushline = on_pushline;
  callbacks.sb_popline = on_popline;
  VTerm *vt = vterm_new(rows, cols);
  screen_cols = cols;
  vterm_set_utf8(vt, 1);
  VTermScreen *screen = vterm_obtain_screen(vt);
  vterm_screen_enable_altscreen(screen, 1);
  vterm_screen_set_callbacks(screen, &callbacks, NULL);
  vterm_screen_set_damage_merge(screen, VTERM_DAMAGE_SCROLL);
  vterm_screen_enable_reflow(screen, 0);
  vterm_screen_reset(screen, 1);
  seen.events = seen.pushes = seen.nonblank = HASH_START;
  seen.pushed = seen.pushed_text = 0;
  seen.trace = 0;
  return vt;
}

static void write_text(VTerm *vt, const char *bytes, size_t length) {
  vterm_input_write(vt, bytes, length);
  vterm_screen_flush_damage(vterm_obtain_screen(vt));
}

/* A 64-bit LCG, so a seed means the same stream everywhere. */
static unsigned long long state;
static unsigned next(unsigned n) {
  state = state * 6364136223846793005ULL + 1442695040888963407ULL;
  return (unsigned)((state >> 33) % n);
}

static void seed(int number) {
  state = (unsigned long long)number * 7919 + 1;
  int rows = 3 + next(10), cols = 4 + next(30);
  VTerm *vt = terminal(rows, cols);
  /* A character first: REP before any is a named case, since a library that hangs on it would stop every seed. */
  write_text(vt, "x", 1);
  for(int round = 0; round < 40; round++) {
    char bytes[2048];
    int n = 0;
    for(int token = 0; token < 12 && n < 1900; token++) {
      /* Each token's draws, in order: a call's arguments are evaluated in no set order. */
      unsigned kind = next(18), a = next(64), b = next(64);
      switch(kind) {
        case 0: case 1: case 2: for(unsigned i = 0; i <= a % 8; i++) bytes[n++] = 'a' + next(26); break;
        case 3: case 4: n += sprintf(bytes + n, "\r\n"); break;
        case 5: n += sprintf(bytes + n, "\n"); break;
        case 6: n += sprintf(bytes + n, "\x1bM"); break;                                   /* RI */
        case 7: n += sprintf(bytes + n, "\x1b[%u;%uH", 1 + a % (rows + 2), 1 + b % (cols + 2)); break;
        case 8: n += sprintf(bytes + n, "\x1b[%u;%ur", 1 + a % rows, 1 + b % (rows + 1)); break;  /* DECSTBM */
        case 9: if(a % 2) n += sprintf(bytes + n, "\x1b[?69h\x1b[%u;%us", 1 + a / 2 % cols, 1 + b % (cols + 1));
                else n += sprintf(bytes + n, "\x1b[?69l"); break;                      /* DECLRMM, DECSLRM */
        case 10: n += sprintf(bytes + n, a % 2 ? "\x1b" "7" : "\x1b" "8"); break;        /* DECSC, DECRC */
        case 11: n += sprintf(bytes + n, "\x1b[%uJ", a % 3); break;
        case 12: n += sprintf(bytes + n, "\x1b[%u%c", 1 + a % 3, "LMSTK"[b % 5]); break;
        case 13: n += sprintf(bytes + n, "\x1b[%ub", 1 + a % 4); break;                /* REP */
        case 14: n += sprintf(bytes + n, "\x1b[r"); break;
        case 15: n += sprintf(bytes + n, "\x1b[%u%s", 1 + a % (cols + 2),               /* ICH, DCH, DECIC, DECDC */
                              (const char *[]){"@", "P", "'}", "'~"}[b % 4]); break;
        case 16: n += sprintf(bytes + n, a % 2 ? "\x1b[?1049h" : "\x1b[?1049l"); break;
        default: break;
      }
    }
    write_text(vt, bytes, n);
    if(next(6) == 0) {
      rows = 2 + next(12); cols = 3 + next(32);
      screen_cols = cols;
      vterm_set_size(vt, rows, cols);
      vterm_screen_flush_damage(vterm_obtain_screen(vt));
    }
  }
  hash screen = HASH_START;
  VTermPos pos;
  for(pos.row = 0; pos.row < rows; pos.row++)
    for(pos.col = 0; pos.col < cols; pos.col++) {
      VTermScreenCell cell;
      vterm_screen_get_cell(vterm_obtain_screen(vt), pos, &cell);
      mix(&screen, cell_char(&cell));
    }
  VTermPos cursor;
  vterm_state_get_cursorpos(vterm_obtain_state(vt), &cursor);
  mix(&screen, cursor.row); mix(&screen, cursor.col);
  vterm_free(vt);
  printf("seed %d screen %016llx pushes %d %016llx text %d %016llx events %016llx\n", number, screen,
         seen.pushed, seen.pushes, seen.pushed_text, seen.nonblank, seen.events);
}

static const struct { const char *name, *fill, *write; int rows, cols; } cases[] = {
  /* REP with no character before it has nothing to repeat. */
  {"rep-first", "", "\x1b[b", 5, 10},
  /* The scrolls don't merge: the line feed's push must come after the reverse index's move. */
  {"ri-then-lf", "l1\r\nl2\r\nl3\r\nl4\r\nl5", "\x1b[H\x1bM\x1b[5;1H\n", 5, 10},
  /* Scrolls past the region's height: up sends its lines to history, down sends them out the bottom. */
  {"su-past-height", "l1\r\nl2\r\nl3\r\nl4\r\nl5", "\x1b[9S", 5, 10},
  {"sd-past-height", "l1\r\nl2\r\nl3\r\nl4\r\nl5", "\x1b[9T", 5, 10},
  {"il-past-height", "l1\r\nl2\r\nl3\r\nl4\r\nl5", "\x1b[H\x1b[9L", 5, 10},
  /* A sideways shift by the full width empties a row: nothing scrolled off the top. */
  {"dch-full-width", "l1\r\nl2\r\nl3\r\nl4\r\nl5", "\x1b[H\x1b[99P", 5, 10},
  /* A cursor saved below a smaller screen, restored, then erasing there. */
  {"saved-cursor-shrink", "\x1b[6;9H\x1b" "7", "\x1b[2J\x1b" "8Z\x1b[K", 6, 10},
};

int main(int argc, char **argv) {
  setvbuf(stdout, NULL, _IOLBF, 0);
  size_t count = sizeof cases / sizeof cases[0];
  if(argc == 4 && strcmp(argv[1], "seeds") == 0) {
    int first = atoi(argv[2]), seeds = atoi(argv[3]);
    for(int number = first; number < first + seeds; number++)
      seed(number);
    return 0;
  }
  if(argc == 2 && strcmp(argv[1], "cases") == 0) {
    for(size_t i = 0; i < count; i++)
      printf("%s\n", cases[i].name);
    return 0;
  }
  if(argc == 3 && strcmp(argv[1], "case") == 0) {
    for(size_t i = 0; i < count; i++) {
      if(strcmp(argv[2], cases[i].name) != 0)
        continue;
      VTerm *vt = terminal(cases[i].rows, cases[i].cols);
      write_text(vt, cases[i].fill, strlen(cases[i].fill));
      if(strcmp(cases[i].name, "saved-cursor-shrink") == 0) {
        vterm_set_size(vt, 2, 5);
        screen_cols = 5;
      }
      seen.trace = 1;
      write_text(vt, cases[i].write, strlen(cases[i].write));
      VTermPos cursor;
      vterm_state_get_cursorpos(vterm_obtain_state(vt), &cursor);
      printf("cursor %d,%d\n", cursor.row, cursor.col);
      vterm_free(vt);
      return 0;
    }
    fprintf(stderr, "no case %s\n", argv[2]);
    return 2;
  }
  fprintf(stderr, "usage: %s seeds FIRST COUNT | cases | case NAME\n", argv[0]);
  return 2;
}
