# The control-mode client

The Rust core speaks tmux's control-mode text protocol to `tmux -C` on each
host, over an SSH exec channel. This doc gives the protocol's rules: how the
core pairs replies with commands, seeds a session, and handles layouts, flow
control, input, subscriptions, passthrough, terminal queries, and scrollback. It
ends with how the app sizes each tile's window.
[ARCHITECTURE.md](../ARCHITECTURE.md#control-mode-client) says where the
client's code lives.

## Framing

`%begin`, `%end`, and `%error` blocks pair with commands in the order they were
sent. Notifications carry output, layouts, changes to windows and sessions, flow
control, subscriptions, and exit. `%output` payloads are octal-escaped, and the
parser unescapes them. The parser survives lines split across reads, and
malformed input.

## Attach and seed

A client attaches with `ignore-size`, and never sets a client size.
`list-windows` and `list-panes` build the session model. Then one command list
queries each visible pane's input modes and captures its content (`capture-pane
-p -e -J`); `%output` applies deltas after that. The mode query also carries the
cursor's position, visibility, DECSCUSR style (`#{cursor_shape}` and
`#{cursor_blinking}` on tmux 3.6 and later; older servers report empty and leave
the terminal's default cursor style), and the application cursor and keypad
modes, which the seed replays after the rows, plus `#{bracket_paste_flag}` (on
tmux 3.7 and later; older servers report empty and the app falls back to
bracketed paste enabled until the program resets it), which initializes the
app's bracketed-paste tracker. The seed doesn't restore the alternate screen or
the scroll region.

## Layouts and order

A dedicated parser turns tmux's checksummed layout string into the pane tree.
Snapshots list windows by `#{window_index}`; tmux sends no notification when
`swap-window` exchanges two indexes, so the order catches up at the next
structure refresh.

## Flow control

The app turns on flow control at every attach with a two-second pause limit
(`refresh-client -f pause-after=2`), and the core handles `%pause`, `%continue`,
and `%extended-output`. Without it, a slow client makes tmux buffer without
bound.

When tmux pauses a flooding pane, the app recovers automatically in two phases:
first it waits briefly for output to settle and sends `:continue`; if the pane
pauses again, it shows a compact **Throttled** / **Resume** pill, refreshes the
screen periodically through `refresh_paused_pane` (which captures a fresh view
without issuing `:continue` or forcing `ResyncRequired`), and probes `:continue`
with bounded backoff until output settles or the user types. The app falls back
to manual **Continue output** only if automatic recovery hits a non-retryable
failure.

## Input

Keys, pastes, and mouse events reach panes through `send-keys -H`, as hex, so
user bytes never meet tmux's command-line quoting. A large paste is chunked, and
bracketed when the program asked for bracketed paste. Mouse wheels use the
pane's negotiated mouse protocol.

`send-keys` bypasses the server's key bindings, so the app runs prefix chords
(`C-b %`) from its own table, as commands.

## Subscriptions

`refresh-client -B` format subscriptions keep pane titles, programs, and
`#{pane_pid}` current, with no polling. When `respawn-pane` replaces a pane's
process while keeping its `%pane_id`, the `#{pane_pid}` change clears the pane's
retained state, triggers a fresh capture (re-capturing again if an older capture
was already in flight), and asks visible tiles to resync.

On tmux 3.2a through 3.7c, running `respawn-pane -k` while a control client lags
on that pane can crash the tmux server (`tmux/tmux#5498`, fixed in tmux 3.8).
The benchmark harness (`scripts/energy/loads/gen.py`) stops each workload's
process group, waits for `#{pane_dead} == 1`, and drains attached control
clients before respawning.

## Passthrough and remote copy

The core filters live output
([`passthrough.rs`](../crates/tntmux-core/src/control/passthrough.rs)) before
the model sees it. It unwraps only OSC 52 copies, and drops every other
passthrough payload. A lone ESC abandons an unfinished envelope and is rendered,
so output never vanishes. A cut copy, or one over 1 MiB, is cancelled with CAN.
The app filters again
([`TmuxPassthrough`](../android/core/input/src/main/kotlin/com/tntmux/core/input/TmuxPassthrough.kt))
before emulation, replays included. A copy reaches the clipboard only from the
focused pane of the visible app
([ADR 0008](adr/0008-accept-remote-clipboard-writes.md)).

## Terminal queries

tmux answers programs' queries itself, so the emulator sends no replies
([rendering](rendering.md#terminal-queries)).

## Scrollback

The seed captures 1,000 lines of history, and the app's terminal keeps adding
output after that. Its history can differ from the server's, after
`clear-history` for example.

## Window sizing

- The app never sets a client size, which would drive every window the client is
  on. When a tile pins its window, it uses `resize-window`, which switches that
  window to `window-size manual`.
- Multi-client window sizing is configurable in Settings › Tiles:
  - **Adaptive** (default): pins focused, fullscreen, explicitly resized, or
    prominent tiles (covering at least the configured share of the screen,
    default 50%), holds each pin while the tile stays on screen, releases
    off-screen foreground pins after the configured delay (default 120 s), and
    always releases immediately in the background.
  - **Always pinned**: keeps every desktop tile pinned while the app is in the
    foreground, releasing all pins in the background.
  - **Focus only**: leaves unfocused desktop tiles following tmux's size until
    focused, resized, or explicitly fitted.
- Each tile menu also offers **Fit to tile** and **Follow window size** to
  override the policy per tile.
- A tile restores `latest` when it closes and whenever the app moves to the
  background ([visibility](behavior/visibility-and-battery.md#hidden-tiles)).
  All off-screen release timers cancel immediately on backgrounding (zero
  background timers or wakeups).
- Passively following tiles claim edit ownership in the session actor without
  calling `resize-window`, so pane and window edits still enforce ownership
  without disturbing other tmux clients.
- Sizing is a lease on one window. A resize is confirmed only by its reply and a
  fresh geometry query. A release waits 2 s for confirmation, and the next pin
  waits up to 10 s for an unconfirmed release.
- The app saves a tile's grid before it sends it. It debounces edits by 250 ms,
  and sends one at a time; the latest pending edit wins. User edits clamp to
  2–512 columns and 2–256 rows.
- The pinned grid is independent of the tile's rectangle on screen. The
  desktop's sizing behavior is in
  [tiles and layout](behavior/tiles-and-layout.md#pane-layout-and-window-sizing)
  and [ADR 0003](adr/0003-focus-and-freeform-tiles.md).
