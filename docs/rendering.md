# Rendering

A tmux pane's output travels from the Rust core, across the FFI, into a terminal
emulator, and onto one GL surface that draws the whole desktop.
[ADR 0004](adr/0004-render-the-desktop-on-one-gl-surface.md) records why.

## The pipeline

1. The core reads each pane's output from tmux's control stream, and each
   lease's dispatch task hands the bytes to the app through the raw output
   callback.
2. The tile's `TerminalController` checks each delta's sequence and writes its
   bytes into the pane's emulator.
3. libvterm parses the bytes, and termlib records which rows changed.
4. At the terminal's next paced time, termlib reads the changed rows into an
   immutable screen snapshot.
5. The GL thread takes the snapshot, updates the tile's instance data, and
   redraws only the pixels that changed.

## Output across the FFI

Session events reach Kotlin through uniffi's callback interface, which marshals
each call by reflection. Pane deltas, the hot path, skip it: the core calls one
C-ABI callback that `RawPaneOutput` registers, with a lease token, the pane, the
sequence numbers, and a pointer and a length for the bytes. The callback copies
the bytes and hands them to the session's listener. `RawPaneOutput`'s KDoc gives
the callback's lifetime, lease, and error rules. A core with no registered
callback delivers deltas through the uniffi listener.

The listener queues each delta in a bounded buffer that merges consecutive
deltas of one pane. A buffer that overflows drops its queue and asks for a fresh
screen.

### The `unsafe` exception

The workspace denies `unsafe_code`, with one exception:
[`raw_output.rs`](../crates/tntmux-ffi/src/raw_output.rs) turns the registered
address into a function pointer and calls it. Its module doc lists the
invariants, and each `unsafe` block names the ones it relies on.
[`unsafe_policy.py`](../scripts/ci/unsafe_policy.py), which
`scripts/check-repo-policy.py` runs, pins the module's count of `unsafe` uses,
refuses `unsafe` in every other source, and lets only `RawPaneOutput` register a
callback. Changing any of that is a reviewed change to `unsafe_policy.py`.

## The emulator

Each pane has a termlib emulator (`TerminalEmulatorImpl`) over libvterm, built
from the pinned `third_party/termlib` with the patches in
`android/termlib/patches/`. The [series](../android/termlib/patches/series)
lists the patches in build order, and
[upgrading termlib](termlib.md#upgrading-termlib) says how to upgrade it.

### Damage

libvterm reports what each write changes through callbacks, under the emulator's
lock:

- Changed cells add a damage region, and termlib merges regions that overlap or
  meet.
- A cursor move or a title change marks the screen as changed.
- A full-width scroll moves its rows' cells in termlib's line list, with the
  damage still pending on them, and libvterm skips its own damage for them.

A snapshot run, on termlib's `terminal-state` threads, reads only each row's
damaged columns, in one bulk copy. It also reads one cell of the row above each
changed row, since a row's wrap flag depends on the row below it. A row whose
cells read back the same keeps its `PackedCells` object, so a line keeps its
identity until its text changes. The run then publishes an immutable
`TerminalSnapshot` to the emulator's `StateFlow`.

### Terminal queries

tmux answers a program's queries itself, so a reply from the emulator would
reach the program a second time, as typed input. The app turns the emulator's
replies off with `answerQueries = false`. termlib dispatches keys under the lock
that writes hold, so only replies drop. A query that tmux doesn't answer, such
as a report of most modes (DECRQM), gets no answer, as under any tmux client.

### Link rows

termlib records OSC 8 link and OSC 133 prompt rows from libvterm's live cursor,
but libvterm defers scroll callbacks to the end of a write. The native screen
pushes a scrolled-out line to history only after the scroll before it is
delivered. The emulator starts each such OSC in a fresh write and moves pending
links with their rows. It drops the links of rows that a scroll vacates, every
link after a primary-screen erase-scroll or a resize that pushed or restored
rows, and any link that its text never confirms. A whole-screen scroll on the
alternate screen, and a pending link whose row is rewritten before termlib
processes it, can still mislabel a row.

## The GL desktop

`DesktopView` (`:feature:desktop`) is the desktop's View. It holds a
`TerminalGlDesktopView` (`:termlib`), whose `TerminalGlRenderer` owns an opaque
`SurfaceView` below the window, and the window leaves that area clear.

Each frame, `desktopScene` lays the desktop out as a `DesktopScene`: the tiles
that show, their panes and cells, and their bodies, notices, and selections.
`DesktopRenderer` then draws the scene, with what `DesktopView` adds to it
(`DesktopLook`), such as the tiles' titles and the keyboard pull. It keeps a GL
terminal on each shown pane's emulator, places it in its tile, and sets the
frame's chrome. `DesktopPresentation` presents each visible tile before
`DesktopFrameTiles` reads its terminal. After drawing, `DesktopPaneReader`
identifies the rendered panes that take keys and touches or supply text to the
accessibility tree. The [desktop module](../android/feature/desktop/README.md)
maps the interactions to their owners.

A frame draws the desktop's background first. It then draws each layer, lowest
first. Within a layer, it draws the chrome under the terminals, then the
terminals, and then the chrome over them. Opaque chrome hides the terminals of
every lower layer.

- **Chrome:** title bars, grips, borders, notices, and marks. On the main
  thread, `DesktopChromePainter` turns them into fills, and into images that it
  draws with a `Canvas` and caches by key (`TerminalGlChrome`).
- **Terminals:** a `TerminalGlTile` holds each placed terminal's cells as
  instance data in three lanes: backgrounds, glyphs, and decorations. Each row's
  instances sit in a slot of their own, in pixels relative to the row. A row
  table tells the GPU which row each slot draws at.
- **Glyphs:** the GL thread rasterizes each glyph with Android's `Paint`, as the
  Canvas reference renderer draws it, fallback fonts and emoji included, into
  one atlas texture (`TerminalGlAtlas`). Box-drawing and block characters
  rasterize to exactly their cells, so neighbors join. Rows that need
  complex-script shaping take each cell's cluster from termlib's shaping engine.
- **Camera moves:** during a pan, pinch, or one-finger tap-and-drag zoom, the
  renderer draws everything as placed and transforms it with a preview
  (`TerminalGlPreview`), so nothing is placed or rasterized again. When the
  gesture ends, the desktop places the settled camera, and each terminal whose
  text size changed is placed again at that size.
- **Popups:** the drawer, panels, menus, and dialogs are Compose views above the
  surface, shown only while open.

Android destroys the surface when the app leaves the screen, and the renderer
releases its GL resources and the atlas with it. It builds them again when a new
surface arrives.

### Surface changes and teardown

A change to the surface itself uses Android's asynchronous redraw-completion
protocol (`surfaceRedrawNeededAsync`):

- The renderer publishes a full frame at the new buffer size before it releases
  window synchronization.
- A buffer of the old size retries.
- Destruction, release, and repeated swap failures cancel pending callbacks
  exactly once.

Before a detach or a release, the renderer suspends presentation, and only then
clears terminals or chrome. The last complete buffer stays until Android removes
the surface. A release frees EGL, but leaves the desktop's surface child for the
window to detach, so route-disposal callbacks during Activity teardown can't
hide that old layer. A new or reattached desktop resumes only after it commits a
complete scene, and queued resumes can't cross a teardown. Together, these rules
keep cleanup from flashing a blank desktop during Activity recreation.

## Threads

| Thread                                                                         | Work                                                                                                                                                                                                  |
| ------------------------------------------------------------------------------ | ----------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| `tntmux-core`, the core's two Tokio workers                                    | SSH, tmux's control stream, and each lease's dispatch task, which calls the raw output callback                                                                                                       |
| The main thread                                                                | Each delta's sequence check and the other event checks in `TerminalController`; the desktop's layout, chrome, gestures, keys, and accessibility; frame-rate classes and each terminal's snapshot pace |
| A controller's terminal dispatcher, one `Dispatchers.Default` worker at a time | Writes into the emulator: libvterm's parsing and termlib's damage                                                                                                                                     |
| `terminal-state`, termlib's pool of two                                        | Snapshot runs, and each emulator's queued keys and resizes, in order per emulator                                                                                                                     |
| `tntmux-gl`, at display priority                                               | Snapshot collection, instance updates, glyph rasterizing, uploads, damage, drawing, and the cursor blink                                                                                              |

The emulator's lock covers each write and each snapshot run, so a snapshot never
shows half a write. The renderer's lock covers the terminals' placements, the
chrome, and the camera preview. Set them inside one
`TerminalGlDesktopView.update` block, so that no frame shows a tile's chrome
moved without its terminals.

## Frame scheduling

### Snapshots

`TerminalGlDesktopTerminal` sets each terminal's pace from the display's refresh
rate:

- The first change after a quiet period runs a snapshot at once. Sustained
  output runs one snapshot per display refresh, and no more than 120 a second.
- Under a cap, snapshot runs fall on a beat that every capped terminal shares
  (see [Frame rates by what is watched](#frame-rates-by-what-is-watched)).
- A terminal that isn't shown, or whose desktop has stopped, runs no snapshots.
  libvterm keeps parsing, and the next snapshot shows the result.

### GL frames

The GL thread draws a frame on its own `Choreographer` only when something
changed. One frame draws every tile that changed, and repaints only its damage
(`TerminalGlScenePlanner`):

- a tile's changed rows, as bands widened by their ink;
- the old and new rects of a terminal or chrome that came, went, or changed;
- the whole surface, for a new camera preview.

A snapshot that changes nothing visible draws no frame. Where the driver offers
`EGL_KHR_partial_update` and `EGL_KHR_swap_buffers_with_damage`, the frame tells
EGL its damage (`TerminalGlDamage`). Without them, every frame repaints the
whole surface.

### Display rate and the cursor

While you tap, drag, scroll, fling, pinch, or type, and for one second after,
the desktop's surface asks the display for 120 Hz (`TerminalFrameRateBoost`,
through `Surface.setFrameRate` on API 35 and later). Output alone leaves the
rate to the system.

A blinking cursor blinks only in the pane that takes keys, while the window has
focus. It toggles every 500 ms for 15 seconds after each snapshot, and then
holds solid, so an idle desktop draws no frames.

## Frame rates by what is watched

`TileFrameRates` classes each shown tile:

- **Focused:** full rate.
- **Watched:** full rate. A tile is watched when its left edge is in view or at
  most `leftSlopColumns` columns off it (3 by default), and at least
  `minVisibleArea` of its area shows (20% by default).
- **Other shown tiles:** `reducedFps` (10 by default).
- **Hidden tiles:** no frames, since their output pauses (see
  [Hidden tiles](behavior/visibility-and-battery.md#hidden-tiles)).

`DesktopView` classes the tiles each time it lays the desktop out. While a
gesture moves the camera, it classes them at most every 200 ms, and once more
200 ms after the camera stops. A class reaches the emulators only when it
changes, through `TerminalController.setOutputRate`.

A terminal's rate is the lowest of three (`TerminalOutputPacing.outputRate`):
the display's rate, the battery saver's 30 fps while nobody interacts (Settings
› Battery), and its tile's limit. Capped terminals publish on the beats of one
shared clock (`terminalOutputBeat`), so slowed tiles update in the same frames
instead of adding frames. Interaction lifts the battery saver's cap at once.

In Settings › Developer, you can edit the rule's parameters (`SavedFrameRates`).
The **Show frame-rate classes** switch outlines each tile in its class color. To
compare runs on one build, switch the rule off and on:

```sh
adb shell dumpsys activity service com.tntmux.dev/com.tntmux.WorkspaceService --tile-rates off
```

Use `com.tntmux/.WorkspaceService` for a production release build. The desktop
applies the change during its next layout or camera move.

## Row heights

A cell is as tall as the font's ascent plus its descent at the terminal's text
size (`TerminalFontGeometry`), which is a fractional number of pixels in
general. Each glyph rasterizes at the quarter pixel its cell starts on, and
hangs from its row's baseline rounded to a pixel, as Skia places text. Quads
snap to whole pixels, and each row ends where the next starts, so rows meet
without a seam.

The **Whole-pixel rows** setting (Settings › Tiles, off by default) snaps each
terminal's text size down until its cell is a whole number of pixels tall
(`TerminalFontGeometry.wholePixelFont`). Every row then has the same height, and
a thin band of background shows at the right and the bottom. The renderer reuses
a moved row's slot at any row height, so the setting changes how rows look, not
what a scroll costs.

## Scrolling by moving pixels

A line of shell output scrolls its pane, TUIs scroll regions, and you scroll
history. At each layer, a scroll costs only the rows it exposes:

- **libvterm:** a full-screen scroll rotates the screen's rows instead of moving
  every cell. Scrolls of one region in one write merge only when they go the
  same way.
- **termlib:** a full-width move keeps the moved rows' cells and their pending
  damage, so a snapshot reads only the rows that the scroll exposes. A line
  pushed to history reuses the screen line's cells while they match
  (`TerminalScrollOps`).
- **The renderer:** a row whose cells are the same `PackedCells` object as a
  slot's keeps that slot, so a moved row only changes its row-table entry. A
  scroll builds and uploads only the rows it exposes, and the GPU redraws the
  moved rows from the atlas without rasterizing anything.
- **History:** `TerminalGlHistory` moves the view a whole line at a time, and
  keeps the viewed line in place as output arrives. History lines keep their
  cells, so the renderer reuses their slots too.

A row builds again when its links or its shaped layout change, and some
box-drawing rows build again at each new row (`TerminalGlTile`).

## UI-thread rules

The main thread lays out the desktop and handles input, so keep output off it:

- **Snapshots never pass through the main thread.** A snapshot goes from a
  `terminal-state` thread straight to the GL thread, with no Compose, no hwui,
  and no View invalidation. Apart from each delta's sequence check, output
  reaches the main thread only where a feature asks for it:
  - the accessibility tree's terminal lines, while a screen reader runs;
  - a cursor that the desktop follows after a key;
  - a history notice, while a view sits back in history;
  - samples of the pane that takes keys for
    [program detection](program-plugins.md), at most one every 250 ms.
- **Queue work for an emulator.** Writes run on the controller's terminal
  dispatcher. Keyboard keys and resizes go to the emulator's command queue on
  the `terminal-state` threads. Extra keys wait for that queue, and a change to
  a terminal's pace or visibility takes the emulator's lock briefly. Add no
  other waits, and read a screen from its snapshot.
- **Rebuild at most once a frame.** `DesktopView` lays the desktop out and draws
  it on the next animation frame (`postOnAnimation`), and only when a flow that
  it watches changes.
- **Add no tickers.** A frame runs only when something changed. Class frame
  rates on layout, and at a bounded rate during gestures, never on every frame
  ([code practices](practices/code.md#changes)).
- **Keep Compose off the desktop's frames.** Compose draws only the popups over
  the desktop.

The main thread can still wait for the GL thread. It takes the renderer's lock
to place a terminal, set the chrome or the preview, change a cursor's focus, or
end an `update` block, and the GL thread holds that lock while it swaps buffers.
`surfaceDestroyed` also blocks until the GL thread has released the surface,
which Android requires before the callback returns.

## Where the code lives

| Path                                                                                                                                                                          | Contents                                                                                          |
| ----------------------------------------------------------------------------------------------------------------------------------------------------------------------------- | ------------------------------------------------------------------------------------------------- |
| [`crates/tntmux-ffi/src/raw_output.rs`](../crates/tntmux-ffi/src/raw_output.rs)                                                                                               | The raw output callback, and the `unsafe` exception                                               |
| [`android/ffi/src/main/kotlin/com/tntmux/ffi/RawPaneOutput.kt`](../android/ffi/src/main/kotlin/com/tntmux/ffi/RawPaneOutput.kt)                                               | The callback's registration and lease tokens                                                      |
| [`android/core/workspace/src/main/kotlin/com/tntmux/core/workspace/`](../android/core/workspace/src/main/kotlin/com/tntmux/core/workspace/)                                   | `TerminalController`, its inbound buffer (`TerminalInputBuffers.kt`), and the engine interface    |
| [`android/terminal/engine/`](../android/terminal/engine/)                                                                                                                     | The engine over termlib                                                                           |
| `third_party/termlib/`                                                                                                                                                        | Upstream termlib and its libvterm, pinned                                                         |
| [`android/termlib/patches/`](../android/termlib/patches/)                                                                                                                     | The patches to termlib, and their order (`series`)                                                |
| [`android/termlib/src/main/kotlin/com/tntmux/terminal/termlib/`](../android/termlib/src/main/kotlin/com/tntmux/terminal/termlib/)                                             | Code the patches call: output pacing, scroll ops, cell reads, and render totals                   |
| [`android/termlib/src/main/kotlin/com/tntmux/terminal/gl/`](../android/termlib/src/main/kotlin/com/tntmux/terminal/gl/)                                                       | The renderer: the surface, tiles, atlas, rasterizer, scene and damage, history, and selection     |
| [`android/termlib/src/test/kotlin/org/connectbot/terminal/TerminalCanvasReference.kt`](../android/termlib/src/test/kotlin/org/connectbot/terminal/TerminalCanvasReference.kt) | The Canvas reference renderer, for the pixel tests                                                |
| [`android/feature/desktop/src/main/kotlin/com/tntmux/feature/desktop/`](../android/feature/desktop/src/main/kotlin/com/tntmux/feature/desktop/)                               | `DesktopView`, its scene, renderer, chrome painter, state holder, gesture, and frame-rate classes |

## Testing

Run the renderer and desktop host tests:

| Test class                    | Coverage                                                                                                                                                                                                                  |
| ----------------------------- | ------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| `TerminalGlCoreTest`          | The renderer's CPU side: slots and scroll moves, instances, the atlas, box drawing, the cursor blink, damage, and presentation                                                                                            |
| `TerminalGlSceneTest`         | What the surface draws where, and what a frame repaints: occluders, damage, chrome, and previews                                                                                                                          |
| `TerminalRenderingTest`       | GL rasters against the Canvas reference, pixel for pixel; the desktop's layers and previews; shaped rows, cursors, and decorations; history scrolls; the snapshot interval; and kept scroll moves against rows read again |
| `TerminalEngineRenderingTest` | The engine's terminals: publication while their window is started, the shared beat, output limits, hidden terminals, the native screen, and replay                                                                        |
| `DesktopLayoutTest`           | Tiles under the camera, and panes at their cells                                                                                                                                                                          |
| `TileFrameRatesTest`          | Frame-rate classes, the dump switch, and classing during gestures                                                                                                                                                         |

Run all of them from the repository root after any change to the renderer, since
a change to damage can pass one class and fail another:

```sh
scripts/dev/test.py TerminalGlCoreTest TerminalGlSceneTest \
    TerminalRenderingTest TerminalEngineRenderingTest DesktopLayoutTest \
    TileFrameRatesTest
```

Robolectric can't run GL, so these tests drive the renderer's CPU side and a
software replay of each frame (`TerminalGlFramePlan`). On a device,
`TerminalInstrumentationTest.testGlDesktopSurfaceDrawsWhatItsSoftwareReplayDraws`
reads the real surface back and compares it with the replay, within one level
per channel. The nightly [full acceptance](ci.md#full-acceptance-acceptanceyml)
lane runs it on the emulator. `scripts/android/run-device-tests.sh` runs it
alone on an emulator or a device when you set `TNTMUX_ANDROID_LOCAL_CASE` to its
name.

For the raw output path, run the module's unit tests, and `TntmuxCoreTest.kt`
over the real JNA path against the SSH harness:

```sh
cargo test --locked -p tntmux-ffi raw_output
TNTMUX_DOCKER_HARNESS=1 scripts/jvm/run-jvm-test.py
```

## Measuring

[Benchmarking](benchmarking.md) shows how to measure what a change costs.
