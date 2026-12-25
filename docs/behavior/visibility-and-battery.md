# Visibility and battery

This doc specifies how a workspace saves power: when hidden tiles pause their
output, how a revealed tile catches up, which frames the desktop draws, the
commands and counters that measure it, and how sessions share one connection.
[Performance and battery](../../ARCHITECTURE.md#performance-and-battery) lists
what these rules protect, and the [workspace lifecycle](workspace-lifecycle.md)
links the rest of the workspace's rules.

## Hidden tiles

Open tiles keep their shared SSH and control connection. While hidden, they
don't consume output indefinitely, and window-size pins release on backgrounding
and according to **Settings** › **Tiles** › **Window sizing**
([window sizing](../control-mode.md#window-sizing)).

- Backgrounding the app pauses output at once.
- A tile pauses after five seconds when it's wholly outside the viewport, fully
  covered by the union of opaque tiles, or hidden by fullscreen. Revealing the
  tile within those five seconds cancels the pause, which avoids protocol churn
  during quick navigation.
- A partly exposed tile stays live. So do the fullscreen tile's two swipe
  neighbors, whose renderers stay dormant until a swipe reveals them.
- Hiding a tile stops its renderer's snapshot and draw work at once.
- There's no idle frame ticker.

## Pausing output

Output demand is aggregated per control-session lease.

- A pause uses tmux's `refresh-client -A %pane:pause`, never `:off`, which can
  make tmux stop reading a remote process.
- A wholly dormant client also turns off output, and its title and flags
  subscriptions.
- Either form of the `no-output` flag clears tmux's per-pane pauses. So waking
  sends `!no-output` first, and then pauses the hidden panes again.
- On tmux 3.2a–3.6, either form also strands output already queued for the
  client, and every later line, replies included, waits behind it for good. So
  going dormant pauses every pane that the client knows before `no-output`. A
  retry after a rejected command also pauses them before its `!no-output`. A
  plain wake needs no pauses, since nothing queues under `no-output`.
- A pane that the model doesn't know yet, or one killed with output queued,
  can't be paused. So the core also ends a session whose stream says nothing for
  20 s while a command awaits its reply. The session closes as a lost transport,
  which the app recovers with a fresh control client. russh's kill path releases
  the wedged client, and the SSH connection stays pooled. A stream that still
  delivers is a backlog draining, not a wedge.
- tmux 3.8 echoes `%pause` and `%continue` outside the command's reply. An echo
  of the app's own command changes nothing.

While a pane is paused, tmux keeps running jobs and keeps its own bounded
history. Dormant panes don't trigger capture polling. Rare topology and closure
notifications may still arrive, since stock tmux control mode doesn't promise
absolute silence on the wire. Sibling events that a hidden Android model doesn't
need don't rebuild it.

## Revealing a tile

- Revealing a tile within the grace is local: no detach, no open-session, and no
  reseed.
- After a real pause, the app draws the retained last frame without input. It
  validates and refreshes through the existing connection, and installs one
  current screen at its event watermark before it enables input.
- The app doesn't replay missed output or uncertain input.
- A refresh must not reseed a sibling that's still visible.
- Window switching keeps the durable destination and its independent grid.
  Presentation never derives a remote grid from viewport bounds.
- Layout and identity changes during a pause stay authoritative.

## Frames

- The GL desktop publishes frames on demand, with display-aligned scheduling,
  scene damage, and cached glyphs.
- It asks for 120 Hz during taps, scrolls, flings, pinches, and key or IME
  input, and for one second after. Output alone uses the system refresh rate.
- Only the focused pane of a focused window blinks its cursor, and only when the
  program's DECSCUSR cursor style is blinking (steady cursor styles stay solid).
  A blinking cursor blinks for 15 s after output or a cursor move, and then
  holds solid.
- Settings › Battery › **Limit terminal output to 30 fps** caps output-driven
  snapshots at 30 a second while nobody interacts. Interaction releases a held
  snapshot at once, and its frames stay at 120 Hz. The output cap doesn't vote
  for a display refresh rate.
- Output frame rates follow what you watch. The focused tile draws output at the
  full rate, and so does a watched tile. A tile is watched when its left edge is
  in view or at most a few columns off it (three by default), and at least 20%
  of its area shows. Other visible tiles draw output at a reduced rate (10 fps
  by default), on one shared beat.
- The thresholds are one policy, which you can edit in Settings › Developer. A
  switch there also marks each tile with its current class
  ([frame rates by what is watched](../rendering.md#frame-rates-by-what-is-watched)).
- Whole-pixel row heights, which give every row the same height, are an opt-in
  setting, Settings › Tiles › **Whole-pixel rows**
  ([row heights](../rendering.md#row-heights)).

The app builds terminal text for accessibility only while a screen reader runs,
which means touch exploration, as with TalkBack. With Settings › Accessibility ›
**Terminal text for all accessibility services**, it builds the text for any
enabled accessibility service. That setting is off by default, because password
managers, automation apps, and launchers enable accessibility services too.

## Benchmark commands and energy counters

The benchmark suite drives the normal APK through `dumpsys` `--bench` commands
([the app's bench commands](../benchmarking.md#the-apps-bench-commands)). The
commands can:

- Set a fixed layout.
- Switch windows, focus, fullscreen, and tile size.
- Open tiles for a session of an already-saved host.

Only adb or the shell can reach them. They act only as a user could, never
create hosts or credentials, and reply with ids and states, never names. Host
work counters can prove reduced work, but not a phone's frame rate or battery
life.

Always-on energy counters ([energy instrumentation](../energy.md#constraints))
record only inside paths that already run, and keep salted hashes instead of
names. The app writes them only at foreground and background changes and at
Exit, and they schedule nothing.

These rules follow Android's
[adaptive refresh-rate guidance](https://developer.android.com/develop/ui/views/animations/adaptive-refresh-rate)
and
[network wakeup guidance](https://developer.android.com/develop/connectivity/network-ops/network-access-optimization):
ask for a frame rate only for presented work, pool connections, and remove idle
traffic rather than hide its radio cost behind a slower polling timer.

## Sessions and leases

- Handles are reference-counted. Closing a tile releases only its window's
  sizing ownership and its leases. The last reference to a session detaches that
  control client.
- When the host is reachable, releasing a tile's pin (on tile close,
  backgrounding, **Window sizing** off-screen/unfocus policy, or **Follow window
  size**) restores that window to `window-size latest` without unpinning sibling
  windows. Passively following tiles still claim edit ownership without calling
  `resize-window`.
- A flooding session must not stall another session's input or rendering on the
  same SSH connection. Event delivery and flow control stay bounded and
  independent.
- Visibility pausing and backpressure pausing are distinct. Backpressure uses
  tmux's two-second pause limit (`pause-after=2`) with automated two-phase
  recovery: a brief settle and `:continue` probe first, then a compact
  **Throttled** / **Resume** pill with periodic screen refreshes and bounded
  backoff probes (resetting on settled output or typing), falling back to
  **Continue output** only on a non-retryable failure. Both stay bounded, and
  neither needs unlimited local history or continuous UI redraws.
