# Tiles and layout

This document specifies what a tile shows, where tiles sit on the desktop, and
how the app sizes each tile's tmux window.
[Desktop gestures](desktop-gestures.md) specifies focus and the gestures, and
[Title bars, menus, and the drawer](menus-and-drawer.md) specifies the chrome
around the tiles.

## Tile model

A tile binds to one tmux window of one session on one host, and it renders all
of that window's panes. You change the window that a tile shows from the tile
menu, or with the next-window and previous-window bindings. Tiles can show
different hosts, different sessions on one host, and several windows of one
session.

The app uses one SSH connection per complete host identity. It shares one
control client and model per host identity, tmux socket, and session ID. You add
a window from **Connections** or the drawer's **Add tile**
([Connections and adding tiles](menus-and-drawer.md#connections-and-adding-tiles)).

Across the open collection, a window has at most one tile, which owns the
window's sizing. A window here means one host identity, socket, server
generation, and window ID. Selecting a window that already has a tile focuses
that tile instead of adding a duplicate. Choosing it from another tile's menu
leaves that tile as it was. Linked windows in different sessions of one saved
host refer to the same physical window owner. The app doesn't deduplicate
separate saved-host aliases of one host.

After a tmux server restarts, the same stable IDs may name different work.
Reconnecting therefore validates the session's identity, as part of
[recovery](session-identity-and-retry.md#checked-binding).

## Freeform layout

The workspace is a small window manager. Tiles have independent freeform
positions, bounds, stacking order, and focus, and they can overlap on one
infinite desktop. Bringing a tile to the front, moving, resizing, fullscreen and
restore, adding, and closing are explicit local operations. Snapping is a
convenience: it never limits where you can place a tile. No fixed layout of one,
two, or four tiles is part of the product.

The app saves bindings, geometry, stacking, focus, intended grids, and the
supported gesture and key preferences.

Tile rectangles use a virtual desktop's logical dp coordinates, including
negative positions. The app never reflows, clamps, or proportionally scales the
arrangement to fit the phone. The desktop's bounds are the union of the tiles'
edges, and they grow and shrink without shifting tile coordinates. A new tile,
or one saved without bounds, is 640×480, placed in a cascade of 32 units per
tile on the desktop. Normal bounds are at least 160×120.

The desktop saves its camera's logical top-left corner and zoom. Rotation alters
only the visible viewport's dimensions and keeps that corner and zoom. Opening
the soft keyboard (or switching focused tiles/panes while it is open) shifts a
transient, non-persisted keyboard camera—and pans clipped grids minimally—so the
active cursor stays visible above the keyboard without writing to disk; manual
camera movement suppresses automatic shifts until the keyboard hides or focus
changes, and hiding the keyboard restores the saved camera. The app fits the
camera to the tiles only when no camera is saved yet. After that, **Locate** and
desktop panning navigate explicitly.

Fullscreen is a separate saved presentation of the focused tile. Restore returns
to the untouched tiled arrangement, desktop camera, and saved grid.

A tile that is fully covered or off-screen needn't draw, but it keeps its model
and its session lease. Hit testing follows stacking order. Only the focused tile
and its focused pane receive keyboard input.

When **Snap tiles when moving** is on (default in **Settings** › **Tiles**),
moving a tile by its title bar snaps softly to nearby tile and viewport edges
with sticky release hysteresis so you can place a tile just past an edge without
fighting the snap, and re-arms once you drag farther away or start a new drag.
Turn **Snap tiles when moving** off to place tiles freely. Pushing a dragged
tile's pointer into any visible viewport edge band auto-pans the viewport and
moves the tile in lockstep (suppressing snapping on the panning axis, respecting
the extra-keys row, alerts strip, and soft keyboard, and disarming any edge the
drag started inside until you leave or push deeper). Auto-pan writes nothing
while dragging, saves tile bounds and camera atomically on release, and rolls
both back on cancel; grip resizes never auto-pan.

## Fullscreen fit

The title bar's **Fullscreen** button, or **Fullscreen** in an **Open tiles**
row's menu, shows the tile alone over the whole desktop, and its tmux window
really resizes. The app fits the grid to the visible viewport, at the tile's own
text size at camera zoom 1. That size is the tile's anchored text size, or else
its saved grid fitted to its saved bounds. The app fits the grid again when the
keyboard and its key row come or go, on rotation, and when the window
resizes—except that transient popup or window-focus interruptions temporarily
freeze fullscreen refitting (with a brief restore grace on focus return) so
popups don't cause resize flashes.

During a refit, rendering keeps the intended text size. It clips the old grid
until tmux's new grid arrives, rather than squeezing the old grid into the new
viewport. The requested fit and the rendered cells use the same whole-pixel-row
rule. The swipe neighbors' fits use it too, whatever the timing of tmux's resize
responses.

The fit is a temporary presentation. It holds across reconnects and window
switches, but the app never saves it. Restore sends the saved grid again, and so
does every other way out of fullscreen: a swipe, a change of focus, Locate,
closing the tile, and navigation. A failed save keeps the fit.

In fullscreen, a pinch scales only the temporary text size, from 0.25 to 4
times, and each tile keeps its own scale. The scale lasts through swipes away
and back, for as long as fullscreen lasts. Leaving fullscreen returns every tile
to its saved size, and Restore keeps the saved anchor.

The fullscreen tile's previous and next tiles stay pre-sized for its
[swipes](desktop-gestures.md#tile-swipes). Each gets its own temporary fit for
the same viewport, at its own zoom-1 text size times its own pinch scale. That
fit holds like the fullscreen fit, and the app releases it when the tile leaves
that set. A swipe therefore lands on a window that is already the right size,
and it needs no resize or refresh.

## Pane layout and window sizing

### In-tile layout

The layout inside a tile is tmux's, and the pane arrangement follows
`%layout-change`. Pane edits send `resize-pane` and `swap-pane`, and the
canonical layout comes back from the server. Placing and overlapping tiles never
changes that layout. The app's fullscreen isn't tmux's pane zoom.

Each pane keeps its own emulator and delta stream. One shared font size gives
the whole window uniform, crisp glyph geometry. The visible layout's geometry
handles tmux's pane zoom without deleting hidden panes. Tapping a pane durably
makes it the local input owner. Without a focused pane, focus falls back to the
top-left surviving visible pane.

### Sizing interactions

| Action                                        | Local presentation                                                                                                 | Remote columns × rows                                              |
| --------------------------------------------- | ------------------------------------------------------------------------------------------------------------------ | ------------------------------------------------------------------ |
| Move a tile                                   | New position                                                                                                       | Unchanged                                                          |
| Fullscreen                                    | The tile alone over the whole viewport, at its own zoom-1 text size                                                | Temporary fits for the tile and its swipe neighbors, never saved   |
| Restore                                       | The tiled arrangement                                                                                              | The exact saved grids                                              |
| Drag the resize grip                          | New bounds, at the same logical text size                                                                          | Columns and rows, each changed independently                       |
| Drag the resize grip, with Scale content on   | New bounds and a uniform glyph scale                                                                               | Unchanged                                                          |
| Double-tap the resize grip                    | Bounds in whole cells at the current text size; with Scale content on, the same bounds with a refitted glyph scale | The next other tmux client's size                                  |
| Rotation                                      | New visible viewport dimensions only; the same camera corner, zoom, and tile rectangles                            | Unchanged; in fullscreen, only the temporary fit follows           |
| Soft keyboard opens or closes                 | Transient, non-persisted keyboard camera and minimal grid pan reveal the active cursor; restored on hide           | Unchanged; in fullscreen, the temporary fit follows once debounced |
| Desktop pan or zoom, or Locate                | The desktop's saved camera, not tile geometry                                                                      | Unchanged                                                          |
| Tile menu text step, or a pinch in fullscreen | The same tile bounds                                                                                               | The tile's tmux window grid; in fullscreen, only the temporary fit |
| Drag a pane divider                           | The layout that the server returns                                                                                 | Pane geometry, through tmux, not tile geometry                     |

### Multi-client window sizing policy

**Settings** › **Tiles** › **Window sizing** controls when desktop tiles pin
their tmux window's size versus following tmux passively so other clients (such
as a desktop terminal) keep control:

- **Adaptive** (default): pins focused, fullscreen, explicitly resized, or
  prominent tiles (covering at least **Pin screen share**, default 50%), holds
  each pin while the tile stays on screen, and releases off-screen foreground
  pins after **Off-screen release** (default 120 s).
- **Always pinned**: keeps every desktop tile pinned while the app is in the
  foreground.
- **Focus only**: leaves unfocused desktop tiles following tmux's size until
  focused, fullscreen, or explicitly resized.

Backgrounding the app always releases all window-size pins immediately and
cancels off-screen release timers. Each live desktop tile's menu offers **Fit to
tile** / **Follow window size** to override the policy per tile. Passively
following tiles still claim edit ownership in the core without issuing
`resize-window`, so pane edits work without disturbing other clients.

### Resize grip and other clients' sizes

The focused tile's resize grip is three short diagonal strokes in its
bottom-right corner, with a 48 dp square target inside the tile. A tile stacked
over that corner hides the grip. Other tiles show no grip and take no resize
there: a tap focuses, and a drag pans the camera. TalkBack's **Focus tile**
action on a tile focuses it first. A gesture is on the grip only if its tile was
focused when the gesture began. The drawer's edge and the keyboard pull leave a
gesture on the grip alone.

Double-tapping the grip, or its accessibility action **Match other tmux client
size**, lists the clients attached to the tile's tmux server with one
`list-clients` exec. The app checks the result against the tile's server
generation, and a changed server asks for a reconnect. The app's own control
clients, which attach with `ignore-size`, and suspended clients are left out.
Other control clients never match, because tmux reports them without a height.

The rows leave out each client's status lines. The remaining clients are ordered
most recently active first. One lookup runs at a time per tile. Successive
applied matches on one tile step through that order, and wrap. A match that
can't apply offers the same client again. Another tile, a changed set of
clients, or a manual resize starts again from the first client.

The app reads bounds, zoom, mode, and render metrics when the lookup returns,
and it doesn't match a tile that went fullscreen meanwhile. A polite notice by
the grip reports the lookup, the match ("Matched <client> (i/n) · cols×rows"),
that there are no other clients, or the failure. Lookups run only for the
foreground workspace, and they stop on Exit.

### Grid resizing

With Scale content on, a grip drag fits the fixed grid by rendering glyphs
crisply again, not by scaling a bitmap. By default, a grip drag takes the actual
fractional cell geometry and the measured content viewport, and fits both grid
axes to the space requested. A default grip drag fills any letterbox gap with
cells at the same text size. The grip and the saved bounds snap to whole cells,
counting the measured chrome around the terminal, and pixel rounding leaves less
than one physical pixel. The minimum tile size, the maximum grid, and the layout
limits still apply when the font size makes them conflict. An already fitted
grid keeps its pixel-rounding remainder, so repeated resizes can't add cells on
the untouched axis at small zoom levels.

Transient terminal notices, the compact **Throttled** / **Resume** flow-control
pill, and the **Continue output** fallback overlay the content and own every
gesture that starts on them. Wrapping or dismissing them can't change the
viewport used for sizing.

A resize previews locally. It then saves the bounds, grid, and logical font size
atomically, before one coalesced remote resize. Canceling, or a failed save,
sends no resize. A default grip drag needs a live, reconciled owner with no
competing grid or pane edit. With Scale content on, the grip works offline,
without reconnecting. A save that a transient loss interrupts keeps its grid
intent through binding, recovery, and a same-connection refresh. An older pin
never overwrites the committed font and grid.

The app letterboxes, or clips and lets you pan, rather than distorting the
cells' aspect ratio. A clipped grid shows where it's clipped and can be panned
([Clipped grids, panning, and cursor following](#clipped-grids-panning-and-cursor-following)).
**Bigger text** makes cells larger by requesting fewer columns and rows, and
**Smaller text** requests more. Sizes clamp to the supported bounds. The app
coalesces resize commands and reconciles from server events, and output keeps
flowing throughout.

Desktop zoom and tile fitting share fractional font and cell geometry, including
row pitch and baseline, so small zoom changes scale text continuously. Cell
backgrounds and box and block glyphs share pixel boundaries, which prevents
seams. Layout bounds and native integer pixel reports never feed rounding back
into font fitting. A grid larger than its tile is cut at the edges of the tile's
terminal area, and so is the outline around each pane's grid. However large the
grid, each pane's drawn size stays within the tile's terminal area. The grid's
columns and rows, and the cell and input coordinates, stay canonical.

### Scale content and text steps

The app-wide **Scale content when resizing tiles** preference is in Settings. It
defaults to off when the app has no saved preference. The app acknowledges
changes after saving them. Changing it doesn't alter bounds, font, or grids; it
affects only the next grip gesture. A resize with Scale content on clears any
font anchor, and restores automatic fitting.

Outside fullscreen, the tile menu's text steps change the text size and the grid
in either setting. Once a default grip drag anchors a text size and its
reference grid, a step computes the font size afresh from that reference and the
desired grid, so rounded ratios never accumulate. A step keeps the tile's
bounds. Camera zoom scales only the presentation.

A new sizing gesture waits for a pending remote grid edit to reconcile, so it
never combines an old acknowledged grid with a newly saved font intent. A second
finger, after a first one on the focused tile's title or grip, cancels the local
edit instead of starting a terminal gesture. A pinch that started on the
terminal stays the desktop's zoom when a later finger lands on a title.
Three-finger desktop capture still always wins. Pointer origins stay latched, so
a finger that lands on content and moves onto chrome doesn't change its target.

## Clipped grids, panning, and cursor following

### Grid panning

A clipped grid's edge marks are its pan handles. They're visible and interactive
only on the focused tile.

- A first finger on a mark wins over terminal, edge, and camera gestures.
  Dragging the mark pans the grid with the finger, a whole cell at a time, as
  far as the grid's last cells. A tap jumps half the shown columns or rows
  toward the mark.
- Once panned, the grid is also cut at its left and top, and marks show there.
- The pan is presentation only. The grid, text size, sizing leases, saved state,
  and connections never change.
- Panes move by whole cells, so gestures, selection, and the program's mouse
  keep canonical cell coordinates.
- A pane edit shows the grid unpanned. A pan stays while its tile exists, and
  clamps as the grid or the tile changes.

### Cursor following

For two seconds after a key reaches a pane, the view follows that pane's cursor,
as long as the pane still takes keys. The key can come from a hardware keyboard,
the soft keyboard, or the extra-keys row, and the two seconds cover its echo's
round trip. Each time the cursor moves, if the program shows it and it lies out
of view, the view brings it into view. First a clipped grid pans to it, and then
the camera follows. Outside soft keyboard avoidance, the app saves the camera's
move as it saves a pan; while the soft keyboard is active, cursor following
updates the transient keyboard camera instead of writing to disk.

The target is the cursor and its Unicode word (segmented by Android ICU across
soft wraps, accounting for bidirectional text, wide cells, and graphemes), with
small surrounding column context and left-edge alignment to reveal prompt icons
or box borders when they fit without displacing the cursor or word. When a
confirmed program plugin input box is active, cursor following still reveals the
line even if the program hides the hardware cursor.

A new key can reveal clipped word context even while the cursor shows. The grid
and camera move minimally to show the target while maximizing visible tile area
(centering horizontally when typing forward on one row; never changing zoom).
The context comes from one snapshot and updates only on cursor movement or new
keys; terminal replies, macros, pastes, and plain output never move the view.

Nothing follows in these cases:

- in fullscreen once the grid fits the screen (opening the soft keyboard in
  fullscreen still pans the clipped grid immediately while waiting on tmux's
  debounced resize);
- while the pane's view is back in history;
- during a pane edit;
- for a tile wholly off the desktop, which **Locate** brings back.

Moving the desktop, a tile, or a grid's marks ends the two seconds, and so does
focus moving to another pane. A key typed while a finger is on the desktop
starts no following. The app watches the followed pane's screen updates apart
from the desktop's rebuilds. Only an update that moves the followed cursor lays
the desktop out again, at most once a frame. The app checks the cursor at the
end of each layout, against what that layout shows.

## Clipping feedback

The desktop shows clipping only for the focused tile, and only passively. Thin,
contrasting chevrons point out of each viewport edge that the focused tile's
actual pixel rectangle crosses, after rounding and clamping, including during
layout and camera previews. Accessibility descriptions tell a tile that is
wholly off-screen from one that is partly clipped, and name **Locate** as the
remedy. An empty or unmeasured viewport, or no focus, shows no indicator.
Fullscreen hides the desktop's clipping feedback, while its terminal grid can
still show its own.

Grid marks use the glyph and grid extents inside the terminal's viewport, and
their accessibility description names the remedy: enlarge the tile or choose
**Bigger text**. Neither kind of mark takes layout space or makes live
announcements. The desktop's chevrons take no touches. The focused tile's grid
marks are its [pan handles](#grid-panning). Clipping feedback never moves the
camera, changes focus or grids, saves state, or touches connections.
