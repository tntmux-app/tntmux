# Desktop gestures

This document specifies how focus moves, and what each gesture on the desktop
and in a terminal does. [Tiles and layout](tiles-and-layout.md) specifies the
tiles that these gestures move and size, and
[Title bars, menus, and the drawer](menus-and-drawer.md) specifies the drawer
that the edge gesture opens.

## Focus and gestures

Desktop navigation is focus-driven, and there is no navigation mode.

### Focus

- A completed tap on an inactive tile durably focuses and raises it, without
  forwarding terminal input.
- Only terminal content needs that first tap. On any tile, the title chip,
  **Fullscreen**, and the buttons in the tile's body and notices act on the
  first tap. A completed tap on any of those controls also focuses the tile.
- A scrolled-back pane's **Live** (or **Bottom** on a disconnected tile) button
  is the exception. It sits over the content, where a focusing tap lands, so on
  an unfocused tile the first tap only focuses.
- Only the focused tile has a resize grip and grid pan marks. On another tile,
  that corner is part of its body.
- A drag that starts on an unfocused tile's title pans the camera. Moving a tile
  needs focus.

A tap on the empty desktop clears focus and hides the keyboard, and so does the
accessibility action **Clear focus**. Clearing focus in fullscreen restores the
desktop.

### Empty desktop

The empty desktop also opens the drawer. That doesn't disturb a tap that clears
focus, or a drag from the same point, which still pans.

- One finger held still on the empty desktop for the system's long-press timeout
  opens the drawer and keeps focus. The edges' shorter holds come first.
- With nothing focused, a finger's tap on the empty desktop shows a target
  there. The target is a shimmering ring, drawn on a small view of its own above
  the GL surface, never in the desktop's frames. A tap within 36 dp of the
  target opens the drawer, even over a tile's edge, and so does a hold on it.
- Any other gesture dismisses the target with a short animation. That's a press
  elsewhere, whose own tap may show a new target, or a gesture on the target
  that pans, zooms, pinches, or adds a finger. Focus, a size change, an exit, a
  popup, hiding, and the 5 seconds after it shows also dismiss it, and then
  nothing stays running.
- A mouse or stylus never shows the target or holds for the drawer.
- A popup that opens during a hold ends the hold.

### Desktop and terminal gestures

- A drag that starts outside the focused tile pans the camera, and two fingers
  there pan and zoom it. With no tile focused, these gestures work over every
  tile.
- One-finger tap-and-drag zooms the desktop camera about the viewport center
  without delaying single taps: after a quick finger tap on the empty desktop,
  the blank area of a title bar, or any tile while no tile is focused (including
  a second press on the tile that tap 1 just focused), pressing again within the
  system double-tap window and dragging vertically past touch slop zooms in
  (down) or out (up) smoothly. Lifting within slop stays a normal tap (including
  opening the drawer target), dragging horizontally falls through to panning or
  moving a tile, a long-press selection or edge peek claims first, and adding a
  second finger mid-zoom hands off to multi-finger pan and pinch without a jump.
  One-finger zoom ignores mouse/stylus input, fullscreen, pane editing, tile
  controls, grips, pan marks, and focused terminal content.
- Gestures inside focused content belong to its terminal. Title bars keep their
  explicit actions, and the focused tile's resize grip keeps its action except
  when an active selection handle within reach takes the finger first.
- A recognized two-finger pinch over focused content zooms the desktop. In
  fullscreen, it scales only the temporary text.
- A horizontal two-finger swipe over a fullscreen terminal changes tile.
- When one finger is on the focused terminal and one is on another tile, the two
  pan and zoom the desktop. Two fingers across panes of one tile pinch as any
  two fingers do.
- Three-finger pan and zoom are always available. A three-finger gesture
  restores the saved desktop camera from fullscreen before it applies, and it
  captures input until every finger lifts. Dropping to two fingers can't turn it
  into a terminal gesture.

The drawer at the left edge stays reachable while the keyboard shows, at any
tile zoom. A gesture previews its change locally, and commits it once, when the
gesture completes. Cancellation or a failed write rolls the change back, and a
save error shows. Exit revokes queued layout edits.

## Tile swipes

In [fullscreen](tiles-and-layout.md#fullscreen-fit), two swipes move to the
previous or next tile:

- one finger moving horizontally on the title bar;
- two fingers moving horizontally over the terminal.

The order is by left edge, then top, then ID, not by stacking. Swipes stop at
the ends. Title-bar taps keep working, TalkBack gets **Previous tile** and
**Next tile** actions, and vertical two-finger history scrolling stays with the
terminal. Choosing a window that another tile shows moves fullscreen to that
tile.

The fullscreen tile and its neighbors form a horizontal strip, one viewport wide
per tile. A mostly horizontal swipe past touch slop tracks the finger one to one
and resists at the ends. On release, either a fast fling or crossing half the
width commits with a critically damped spring.

A committed swipe saves the neighbor as fullscreen at release, so focus and the
keyboard move while the strip slides. The strip lands once both the save and the
slide finish. A refused or failed save slides back. TalkBack's steps slide the
same way. Swipes are off while a save is in flight. A later swipe catches a
strip that is still sliding, where it is.

## Selection, scrolling, and links

When you touch & hold text (or double-tap a word), the app selects it with
draggable handles, edge-reach mapping, a magnifier loupe kept above the
extra-keys row during held drags and handle drags, and edge auto-scrolling into
scrollback history. The selection toolbar offers **Copy**, **Paste** (omitted on
disconnected tiles), and **⋮** (**Select All**, **Select All Visible**,
**Share**, **Paste**, and character/word/line mode cycling). Paste sends the
bytes unchanged, in chunks, with `send-keys -H`, and respects bracketed paste.
The palette and bindings can zoom a pane with `resize-pane -Z`.
[Terminal input](terminal-input.md) covers the extra-keys row, hardware keys,
the palette, and prefix chords.

Gesture arbitration tells apart terminal mouse reporting, selection, scrollback,
pinch, the edge's drawer hold, and pane and tile handles. Chrome, and
discoverable palette and button alternatives, avoid ambiguous terminal drags.

### One-finger scrolling and mouse input

One-finger vertical scrolling goes to the program only when its pane is live,
focused, at Live, and the program has mouse tracking on. Otherwise (including on
a disconnected tile whose reconnect overlay is hidden), it scrolls local history
without taking focus or sending remote mouse input. Two fingers always scroll
local history, even while a program captures the mouse.

A recognized one-finger swipe latches its route, starting cell, focus revision,
renderer and write generation, and mouse-mode revision. A change to any of them,
including focus moving away and back between pointer events, drains the
sequence. The sequence is never redirected or replayed. Moving the finger down
sends WheelUp, and moving it up sends WheelDown. Fractional rendered rows
accumulate, with at most 32 wheel ticks per event, and the excess is discarded.
The app generates no fling for the program, and no remote copy-mode or arrow-key
fallback. Local history keeps its one-finger fling.

Focused content at Live, with mouse reporting on, also receives primary-button
clicks and drags:

- A completed tap clicks.
- Moving past the slop horizontally starts a drag. Moving past it vertically
  keeps wheel scrolling.
- Holding starts a drag in any direction, triggers long-press haptic feedback,
  vetoes edge pulls, applies edge-reach mapping, and displays the magnifier
  loupe while the finger moves until the drag ends or cancels.

As everywhere on the terminal, a gesture waits 40 ms for a second finger before
it acts on a move. With reporting off, gestures make renderer-local selections.
To use renderer-local selection and handles while a program reports the mouse,
choose **Select text** in the tile menu for a one-shot bypass until the
selection clears or focus leaves the tile.

The sequence latches its pane, renderer, geometry, focus and mode revisions, and
write generation. Cancellation balances an admitted press once, on its original
pane and connection, never on a replacement connection. Cleanup uses the
program's current mouse encoding, clamped only if the new protocol can't
represent the last cell. If the program turned tracking off, it gets one
best-effort release in the original encoding. Typed releases share the bounded
input queue, and survive local focus and editor changes. Other queued input
keeps its focus and generation guards. The app sends no hover reports, has no
remote copy-mode fallback, and doesn't scale a mouse bitmap.

### Links

A tap on a link that a program printed with OSC 8 shows the link's URL first,
and offers **Open** and **Copy**. The link's text needn't show its URL. The
terminal library, termlib, records these links per row, and tmux adds its own
`id=` parameter. The link wins the tap whether or not the program takes the
mouse: the app sends no click, and the tap neither focuses the link's pane nor
clears anything else. While a selection shows, a tap still clears it, but a
click for a program that takes the mouse still shows the link.

- Only a web link, http or https, opens, in the browser. The app lowercases its
  scheme for the browser's intent filter.
- Any other scheme, such as `file:` or `ssh:`, only copies, since it names the
  remote host's resources.
- The app shows only the start of a URL of more than 4,096 characters, too long
  to show whole, and only copies it, so what opens is always what shows. A
  program's URL can be a megabyte.
- For screen readers, a line with a link offers **Open Link**, for its first
  link.
- Only OSC 8 links count. A URL printed as plain text isn't a link.

A link whose text wraps onto another row isn't recorded as it prints. After a
reseed, such as a reconnect or a hidden tile showing again, the link's first row
is recorded, because tmux's capture closes each link at its row's end.

### Two-finger history and pinch

The renderer keeps history per pane. A second finger takes over or cancels the
one-finger gesture, and the original pointer IDs and pane origins stay fixed.
The motion of the fingers' centroid chooses the action:

- Scroll, when both fingers are on one pane, and the vertical displacement
  exceeds Android's touch slop, 1.25 times the horizontal displacement, and 1.5
  times the change in half the span.
- Swipe, in fullscreen only, when the horizontal displacement passes the same
  tests against the vertical displacement.
- Pinch, when the change in half the span exceeds the slop and 1.5 times the
  centroid's displacement. Outside fullscreen, the desktop's camera then takes
  the gesture.

Ambiguous motion does nothing, and the chosen action stays latched. Fingers on
different panes can pinch but can't scroll. Three-finger desktop capture, and
the focus-only tap on an inactive tile, keep priority.

Moving two fingers down reveals older lines, and moving them up returns toward
live output. Fractional rows accumulate, the offset clamps, and incoming output
keeps the viewed history anchor. Release stops without a fling. Cancellation
keeps the local scroll already applied, but discards an uncommitted grid
preview. Losing a pointer drains the sequence until all pointers lift. Replacing
or disposing of the renderer never transfers a gesture to the new buffer.

Each pane shows a History indicator and a **Live** action (or **Bottom** on a
disconnected tile) only while it's away from live output. Neither scrolling an
unfocused pane nor tapping that button changes keyboard focus. History scrolling
sends no terminal bytes, and no resize, reseed, or connection requests. Empty
history, including an empty alternate-screen history, does nothing. Local
history doesn't fetch deeper history from the remote host.

## Drawer edge gesture

Holding one finger still, within the touch slop, for 300 ms within 32 dp of the
desktop's left edge shows a 24 dp peek of the
[workspace drawer](menus-and-drawer.md#workspace-drawer). Dragging right reveals
the panel, which is at most 320 dp wide and 85% of the desktop. Release opens it
from half its width, with no velocity shortcut or fling. The 300 ms hold is
longer than gesture navigation's hold cutoff for Back, and shorter than
Android's shortest long-press timeout, 400 ms. The system may still take quick
edge swipes as Back. On API 29 and later, active selection handles near the left
or right screen edges register bounded system gesture exclusion rectangles
(within Android's 200 dp per-edge limit) until the selection clears or the
desktop hides.

The edge watches each gesture alongside the desktop, and takes it only once it
claims it, so edge taps and early drags keep their terminal or desktop meaning.
A claim ends whatever the terminal made of the gesture, so the terminal's
timers, such as a long-press selection or a program's hold-to-drag, never act on
it. While a selection is active, edge pulls (both the left-edge drawer pull and
the bottom-edge keyboard pull) stay suppressed so dragging near screen edges
adjusts the selection instead. A selection that a double tap or a selection
handle starts as the finger comes down vetoes the claim. So does a gesture that
the focused tile's grip or a pan mark takes first. Two exceptions:

- touch & hold in column 0 opens the drawer;
- a still edge tap held from 300 to 400 ms is consumed.

Mouse and stylus presses never claim. Another finger before the claim leaves the
gesture alone. After the claim, another finger makes the drawer drop its claim
and its peek, so three-finger desktop navigation still applies. The desktop
skips claimed events, and the claimed final up is consumed and completes
nothing.

## Pane divider resizing and rearranging

### Resize panes

**Resize panes** is a temporary mode for the focused tile while it's connected.
Its handles use the terminal's shared cell transform. A drag previews only a
guide, and commits one resize, in whole cells, on release. A labeled divider
selector and one-cell direction buttons give precise, accessible alternatives.
The mode suppresses normal terminal input, selection, and history, while output
continues. **Done** or Back, navigation, viewport changes, focus changes, and
connection-generation changes cancel uncommitted work. A changed server layout
invalidates the current gesture. Canceling the local caller can't undo an edit
already sent, and pending geometry stays serialized until its reply.

The Rust layout tree supplies each divider's identity, orientation, and extent,
and the app never infers the layout from pane rectangles. A typed lease
operation checks the full expected layout and the current window owner, and
sends at most one `resize-pane`. After the acknowledgment, it refreshes the
server's geometry. A pane resize changes no tile bounds, window grid, or saved
schema. An error refreshes, rather than automatically replaying an edit whose
remote outcome may be uncertain.

A resize targets the nearest ancestor along the divider's axis, so the app
disables a custom boundary that this can't represent. A window that tmux has
zoomed shows no dividers. The trailing subtree's capacity bounds a positive
move, so tmux's fallback to the opposite side never moves another boundary. The
vertical limit conservatively reserves a status row. Resizing needs tmux's
`pane-scrollbars` option to be absent or off. The app doesn't guess configurable
scrollbar minimums, and it reports this limitation without changing server
options.

### Rearrange panes

**Rearrange panes** can't run at the same time as divider resizing. Dragging
from one visible pane to another previews the source and destination outlines.
Release after the touch slop sends one swap within the window. Accessible source
and destination selectors need an explicit **Swap** action. Selection alone, a
drop on the same pane or outside, multitouch, and canceled or stale gestures
never change tmux. The edit mode stays available after an attempt, but the
selections clear.

**Done** or Back cancels uncommitted work, and so do Exit, a reconnect, and a
change of focus, navigation, or viewport. A viewport change of height alone
doesn't count, since the soft keyboard and its key row cause it, and a pane edit
closes the keyboard when it starts. Other height-only shifts, such as an error
line or a split-screen resize, leave the edit open, and edits still revalidate
their frame. Errors reconcile rather than replay. Pending pane edits serialize
with grid and divider changes, even when a local waiter is canceled. Layout
reconciliation blocks edit admission, and queued edits recheck the current frame
before they're sent.

A typed `swap_panes` checks the owning lease, the expected layout, and two
distinct pane IDs in one window. It then sends `swap-pane -d`, waits for the
acknowledgment, and refreshes the server's geometry. The app keeps focus, and
engine and output ownership, by pane ID, not by screen slot or tmux's
active-pane side effects. Unequal panes take their destination's dimensions.
Tile bounds, the window grid, and the saved collection don't change. A window
that tmux has zoomed can't enter rearrangement. Moving panes across windows,
breaking and joining panes, and layout presets are outside this mode.
