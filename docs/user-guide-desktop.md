# Tiles and the desktop

This part of the [user guide](user-guide.md) explains how to arrange tiles on
the desktop, and how to scroll, select, copy, and run commands in a tile.

## Theme and title bar colors

The app follows the system's light or dark theme. The desktop background and the
terminals stay dark.

A title bar color comes from a palette that starts with the app icon's blue,
teal, and coral, or is any `#RRGGBB`. You can set one for a tile, for its tmux
session, or for its connection. The tile's own color shows first, then its
session's, and then its connection's. The focused tile shows its color in full,
and other tiles show it muted. A session's color follows the session's name:
**Rename session…** keeps it, and a rename outside the app doesn't.

## The drawer

The drawer, titled **Workspace**, holds the workspace controls. Open it in any
of these ways:

- Touch & hold the empty desktop (the space between and around the tiles).
- With no tile focused, tap the empty desktop, and then tap the shimmering
  circle that appears there for 5 seconds. Any other gesture dismisses it.
- Hold a finger still at the left edge for about 300 ms, drag right, and release
  past half the drawer's width. Android might take a quick edge swipe as Back.

To close the drawer, tap outside it, press Back, or drag it left.

From the top, the drawer has these items:

- **Add tile**, which opens **Connections** to pick a host and session.
- **Resume**, shown only when the workspace is exited or exiting, to reconnect
  your tiles.
- **Focused tile**: the focused tile's name and host, with **‹ ›** to step
  through the tiles of its session. Under them are **Locate** (outside
  fullscreen), which brings the tile into view, **Show keyboard** (or **Hide
  keyboard**), **Resize panes** and **Rearrange panes** (with two or more
  panes), and **Clear focus**. An action that the tile can't take says why, such
  as "Not connected." With nothing focused, the section says "Tap a tile to act
  on it."
- **Open tiles**: every tile on the desktop, with a status dot, title, host, and
  status (**Live**, **Connecting…**, **Reconnecting…**, **Disconnected**, or
  **Needs attention**). Tap a row to bring its tile into view, or tap its **⋮**
  menu for **Fullscreen**, **Choose session**
  ([Reconnect a tile](user-guide-sessions.md#reconnect-a-tile)), **Label
  tile…**, **Title bar color…**, and **Close tile**.
- **Connections** (your saved hosts) and **Settings**.
- **Exit** (or **Retry Exit**), set apart in red
  ([Exit](user-guide-sessions.md#exit)).

## Tiles and focus

Each tile has a title bar. Its chip shows your optional label and the window
name, and then the host, dimmer. Tap the chip to open the
[tile menu](#tile-menu). The bar also has a **Fullscreen** or **Restore**
button.

Title bar buttons, and buttons in a tile's body such as **Retry**, act on the
first tap, even on an unfocused tile. A scrolled-back pane's **Live** (or
**Bottom** on a disconnected tile) acts only after its tile is focused.

A tap on the terminal content of an unfocused tile focuses and raises the tile.
Only later taps reach the terminal. Only the focused tile's focused pane takes
keys, so tap a pane to focus it. To clear focus and hide the keyboard, tap the
empty desktop, tap **Clear focus** in the drawer, or bind the **Unfocus**
action.

## Move and resize tiles

The focused tile has a grip, three diagonal strokes, in its bottom-right corner.
Other tiles have no grip, so panning across them never resizes one.

- To move the focused tile, drag its title bar. By default, the tile snaps to
  nearby tile and screen edges; you can turn **Snap tiles when moving** off in
  **Settings** › **Tiles**. Push against any screen edge while dragging to pan
  the desktop with the tile.
- To resize the focused tile, drag the grip. By default, the columns and rows
  change, the text size stays, and a label shows the size. This needs a live
  tile. With **Scale content when resizing tiles** on, the text scales and the
  grid stays.
- To match the size of the most recently active other tmux client, double-tap
  the grip. Double-tap again for the next client. A notice reports the match,
  such as "Matched … (1/2) · 120×40."
- When the focused tile cuts off its grid, chevrons show on the clipped edges.
  Drag a chevron to pan the grid, or tap it to jump half a screen.
- While you type, the view follows the cursor. If you move the desktop, a tile,
  or the grid, it stops following until your next key.

## Resize and rearrange panes

To change the focused tile's panes, tap **Resize panes** or **Rearrange panes**
in the drawer. Drag a divider to resize panes. To rearrange, drag one pane onto
another, or choose a **Source** and a **Destination** pane in the bar over the
tile, and tap **Swap**. To finish, tap **Done resizing** or **Done rearranging**
in the drawer.

## Fullscreen

**Fullscreen** shows the focused tile alone, and resizes its tmux window to fit
the screen until you leave. **Restore**, or a three-finger gesture, returns the
tile to its saved size and shows the desktop again.

In fullscreen, swipe one finger sideways on the title bar, or two fingers
sideways over the terminal, to show the previous or next tile. Swipes stop at
the first and last tiles. A pinch, or **Bigger text** or **Smaller text**,
changes only that tile's text size, from 0.25× to 4×. Even when you swipe away
and back, the tile keeps that size until you leave fullscreen.

## Gestures

With one finger:

- On the desktop or on an unfocused tile, drag to pan the desktop.
- On the empty desktop, a blank title bar, or any tile when no tile is focused,
  tap once and immediately press and drag down to zoom in or up to zoom out.
- On the focused terminal, drag to scroll that pane's history. When the program
  takes the mouse, your finger is its mouse instead
  ([the program's mouse](#scrollback-and-the-programs-mouse)).
- On a title bar, drag to move the focused tile, or to pan the desktop from an
  unfocused tile.

With two fingers:

- Pinch to zoom the desktop, from 0.05× to 8×, over the focused terminal too.
- Outside the focused terminal, drag to pan the desktop.
- On the focused terminal, drag up or down to scroll the history of the pane
  under your fingers.
- While one finger moves or resizes the focused tile, or drags in a pane edit, a
  second finger cancels that drag instead of zooming.

With three fingers, anywhere, you can always pan and zoom the desktop.

For the exact rules, see [Desktop and tiles](behavior/desktop.md).

## Scrollback and the program's mouse

The app keeps 1,000 lines of history for each pane. To scroll it, drag one
finger in the focused pane, with fling, or drag two fingers on any pane of the
focused tile. New output keeps your place. Away from the bottom, a connected
pane shows **History · N lines back** with **Live** (or **Bottom** on a
disconnected tile). To return to the bottom, tap that button or type.

When the focused pane's program turns on mouse reporting, such as Vim with
`mouse=a`, one finger is the program's mouse. A tap clicks, a vertical drag
turns the wheel, a sideways drag drags, and a hold and then a drag drags in any
direction with a hold magnifier. A touch & hold or double-tap goes to the
program instead of selection. To select text once in a mouse-reporting program,
open the tile menu and then tap **Select text**. Two fingers always scroll the
app's own history.

With or without mouse reporting, a tap on a link that a program prints (an OSC 8
link) in the focused tile opens the **Open link?** dialog. The dialog shows the
link's address, with **Copy**, and with **Open** for a web link. A screen
reader's line actions include **Open Link**. Text that only looks like a URL
isn't a link.

## Selection and copy

On the focused terminal, touch & hold to select from a character, or double-tap
to select a word. A magnifier follows your finger during held drags and handle
drags so you can place endpoints near screen edges; dragging near the top or
bottom scrolls the history. Drag the handles to adjust the selection, and tap to
clear it. On a hardware keyboard, the arrows move the selection, Enter finishes
it, and Esc clears it.

The toolbar has **Copy**, **Paste**, and **⋮**. The **⋮** menu has **Select
All**, which includes the history, **Select All Visible**, **Share**, **Paste**,
and **Mode: Character**, **Mode: Word**, or **Mode: Line**, which you tap to
cycle. On Android 13 and later, copies are marked sensitive. A program can also
copy to the phone's clipboard
([A program's own copy](user-guide-programs.md#a-programs-own-copy)).

## Commands and the tile menu

### Command palette

**Commands…** in the tile menu opens a searchable list of commands for that
tile. **Cmds**, a keyboard shortcut, or the prefix chord `:` opens it for the
focused tile. Each word that you type must appear in a command's name, and Enter
runs the first match.

With a focused tile that takes keys, the list has the window, split, zoom, tile,
fullscreen, paste, and focus actions, and the tile menu's renames and kills.
Otherwise, it says "Focus a connected tile to see its commands." Each command
shows its shortcut, if it has one.

### Tile menu

Tap a tile's title chip to open its menu. It has these items:

- **Exit tmux mode**, at the top, when the pane taking keys is in one of tmux's
  own modes ([tmux modes](user-guide-programs.md#tmux-modes)).
- **Reconnect…**, for a tile whose session or window has gone
  ([Reconnect a tile](user-guide-sessions.md#reconnect-a-tile)).
- The session's windows, with **✓** on the current one. Choose a window to
  switch this tile to it, or to focus the tile that already shows it.
- **New window**: a new tmux window in the session, shown in this tile. The **+
  Win** key opens one in a new tile instead.
- **Commands…**: the [command palette](#command-palette), for this tile.
- **Select text**: shown when the focused pane has mouse reporting on; bypasses
  mouse reporting for one native text selection.
- **Bigger text** and **Smaller text**: text about a tenth bigger or smaller.
  The tile keeps its size, so it shows fewer or more columns and rows. The menu
  stays open for the next step. In fullscreen, see [Fullscreen](#fullscreen).
- **Fit to tile** or **Follow window size**: overrides the
  [**Window sizing**](user-guide-sessions.md#running-in-the-background) policy
  for this tile on the desktop, pinning tmux's window to the tile's grid or
  letting another client drive the window's size.
- **Label tile…**: a prefix for the tile's title, of up to 40 characters. A
  blank label removes it.
- **Title bar color…**: a color for **This tile**, its **Session**, or its
  **Connection** ([Theme and title bar colors](#theme-and-title-bar-colors)).
- **Program…**: which program the app recognizes in the pane that takes keys
  ([Choose the program](user-guide-programs.md#choose-the-program)).
- **Rename window…** and **Rename session…**: tmux keeps the name as given. A
  window rename turns off tmux's automatic renaming.
  <!-- The confirmation's button is labeled Kill, and the guide names it as shown. -->
  <!-- vale Google.WordListCase = NO -->
- **Kill pane…**, **Kill window…**, and **Kill session…**: each one asks you to
  confirm first. Tap **Kill** to go ahead, or **Cancel** to keep it. The tiles
  that showed what ended close.
  <!-- vale Google.WordListCase = YES -->
- **Close tile**: removes only the tile. The tmux window keeps running.

All items but **Reconnect…**, **Label tile…**, **Title bar color…**,
**Program…**, and **Close tile** need a live tile. **Rename window…**, **Kill
pane…**, and **Kill window…** also need the tile to show. On a hidden tile, they
say **Show this tile first**.
