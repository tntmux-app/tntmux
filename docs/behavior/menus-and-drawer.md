# Title bars, menus, and the drawer

This document specifies the desktop's chrome: each tile's title bar and its
colors, the tile menu, **Connections** and host session picking, the workspace
drawer with its **Open tiles** section, and tile navigation.
[Tiles and layout](tiles-and-layout.md) specifies the tiles themselves, and
[Desktop gestures](desktop-gestures.md) specifies the gestures that reach this
chrome.

## Title bar

Every tile's title bar is 32 dp tall and has one shape:

- a rounded chip with the tile's title and, dimmer, its host's friendly name,
  which ellipsizes first;
- one 48 dp **Fullscreen** or **Restore** button.

The rest of the bar drags the tile. On the desktop, the bar scales with its tile
at the camera's zoom, including its text, buttons, and gesture area. The content
area therefore keeps its shape, and an anchored text size fits it at every zoom.
Fullscreen shows the bar at 32 dp.

## Tile titles

Every tile's title is "[label · ]window":

- The label is your optional prefix. It is display-safe, at most 40 characters,
  and saved with the tile. You can also set it from the drawer's **Open tiles**
  section. It stays when the tile's window changes, and a new tile never copies
  it.
- The window part is the first available of these: the tmux window name, the
  focused or visible pane's shell title, the session name, and the host's
  friendly name.

The host is never part of the title. The bar shows the host beside the title,
and the tile's accessibility description includes it, unless the title fell back
to the host.

Only titles that are identical on one host get ordinals. The ordinals are
deterministic, and independent of focus and stacking. Literal names are
reserved, so a generated annotation can't collide with one. IDs stay internal
routing keys and invisible test tags, never labels that you see.

Pane titles are seeded with the session model. tmux format subscriptions then
update them, and the app neither polls nor recaptures terminal content for them.
Offline, the chrome uses the session and window names that you last chose
explicitly, on a host's sessions screen, **Choose session**, or a sibling add,
and then the hostname. A window name is dropped when the bound window changes. A
name that a save would reject isn't remembered.

## Theme and title bar colors

The system theme applies to the Compose roots and their window backgrounds, the
system bar icons, and the desktop chrome. Tiles, title bars, tile bodies,
notices, and the extra-keys row use the same Material colors, with text contrast
of at least 4.5:1. The desktop background and the terminals stay dark in both
themes.

A title bar can take a chosen color: one from a palette that starts with the app
icon's blue, teal, and coral, or any `#RRGGBB`. You can choose a color at three
levels:

- for a tile;
- for the tile's tmux session, keyed by the connection and the session's name,
  so the color outlasts a reboot;
- for the tile's connection, in the saved host.

The bar shows the most specific color that is set. With none set, the bar keeps
the theme's colors. The tile menu's **Title bar color…** sets each level, and so
does the same item in an **Open tiles** row's ⋮ menu.

A session's color is keyed by the session name that its tile's title shows. That
session's tiles remember the name, for use while offline. **Rename session…**,
from the tile menu or the command palette, moves the color to the new name, and
drops any color that an ended session left on that name. A rename made outside
the app leaves the color on the old name. A tile keeps its own color when you
choose its session again, and a new window's tile starts without one.

The focused tile's bar shows its color in full. The other bars show 45% of it
over the theme's unfocused bar, so the focused tile stands out among tiles of
one color. The bar's text is black or white, whichever reads better. The chip
behind the title is tinted away from that text, with white or black at 20%.
Every color then keeps the title and its dimmer host name at 4.5:1 in both
themes, so the app draws a custom color as typed.

A color is presentation only. Tiles and recovery buckets keep their host without
it, and editing a color never disturbs a binding or an attach in progress.

## Tile menu

The chip opens the tile's menu. Its items, in order, are:

- **Exit tmux mode**, at the top while the pane taking keys is in one of tmux's
  own modes (`pane_in_mode`);
- **Reconnect…**, only for a tile whose target has gone
  ([reconnect sheet](session-identity-and-retry.md#reconnect-sheet));
- the session's windows, with the current one checked, and **New window**;
- **Commands…**, which opens the tile's
  [command palette](extra-keys-and-commands.md#command-palette-and-prefix-chords);
- **Select text**, while the tile is live and its active pane has mouse
  reporting enabled, for a one-shot bypass into native text selection;
- **Bigger text** and **Smaller text**;
- **Fit to tile** or **Follow window size**, while the tile is live on the
  desktop, to override the **Window sizing** policy for that tile;
- **Label tile…**;
- **Title bar color…**, for the tile's color, its session's, or its connection's
  ([Theme and title bar colors](#theme-and-title-bar-colors));
- **Program…**, only while the tile is live
  ([program plugins](../program-plugins.md));
- **Rename window…**, **Rename session…**, **Kill pane…**, **Kill window…**, and
  **Kill session…**
  ([Renames and kills](storage-and-hosts.md#renames-and-kills));
- **Close tile**.

While a tile is offline, only **Reconnect…**, **Label tile…**, **Title bar
color…**, and **Close tile** act. Only live windows can be chosen.

**New window** makes a tmux window in the tile's session. The tile shows the new
window once the live catalog lists it and the tile can switch, as choosing a
window does. The **+ Win** action opens a new window in a new tile instead.

A text step makes the text about a tenth bigger or smaller in the same bounds,
with at least one cell fewer or more in each direction
([Scale content and text steps](tiles-and-layout.md#scale-content-and-text-steps)).
The menu stays open for the next step. In fullscreen, a step scales that tile's
temporary text, as a pinch there does.

Selecting a window that has no tile rebinds this tile, and keeps its bounds,
text size, and intended grid. It doesn't open another SSH connection or control
client. The new binding is durable before the sizing lease transfers. Input
waits for reconciliation, and a failure keeps a recoverable durable target.

## Connections and adding tiles

The drawer's **Add tile** and **Connections** both open **Connections**, which
lists every saved host with a prominent **Add host** button at the top.
Secondary **Discover** and **API token** (labeled **API token ✓** when a token
is saved) controls sit below it. Each host card shows a subtle badge when that
host has open tiles on the desktop, and its ⋮ menu holds **Edit**, **Host
keys**, **Favorite** or **Unfavorite**, and **Delete**.

Tapping a host opens that host's sessions screen, which lists its tmux sessions
and their windows by name from one exec of `list-sessions` and `list-windows
-a`, so the listing comes from one server generation. The sessions screen header
also provides **Refresh** and a ⋮ menu with **Edit host**, **Host keys**, and
(when rebinding an existing tile) **Choose another host**. Connection failures
also offer **Edit host** inline.

- A window that already has a tile is marked with ✓ and **Open**. Selecting it
  reveals (focuses and locates) its tile and never attaches again.
- A session card header opens that session's current window.
- A listed window of an unattached session binds directly, and its attach checks
  the listed generation.
- A window of an attached session is admitted through that session's live,
  checked catalog.

**+ New session…** (shown at the top of the sessions list and inside the empty
state when a host has no tmux sessions) and **+ New window** (inside each
session card) create targets explicitly, with `new-session -d` and `new-window
-d`. Both layers validate a name first, including that it has no trailing `;`,
and escape it against tmux's format expansion. The app checks a created window
against the listed generation afterward, and removes it again on a mismatch. A
failed removal is reported. Creation and listing survive hook output around the
created row, and window names that contain newlines. Recovery never creates
targets.

**Add host** opens the host editor. The editor's state outlives a covering route
and a recreated activity: whether it's open or canceled, and its draft, but
never the password.

One app-owned picker runs one action at a time. A create completes, and its
error stays visible, when you leave the host's sessions screen. Creation shares
listing admission and Exit draining.

## Workspace drawer

No fixed toolbar or navigation rows take up the screen. Workspace controls live
in a drawer, in the style of Termux's. The desktop's left edge opens it
([Drawer edge gesture](desktop-gestures.md#drawer-edge-gesture)), and so does
the empty desktop via a hold or its target
([Empty desktop](desktop-gestures.md#empty-desktop)). The only chrome at the
bottom is the
[extra-keys row](extra-keys-and-commands.md#extra-keys-and-macros). It sits
above the keyboard or, by default, at the bottom while a focused tile's keyboard
is hidden.

### Open drawer

An open drawer is a scrim and a panel above the tiles. A tap on the scrim, Back,
or a drag left past half closes it. Vertical motion on the panel scrolls it, and
covered tiles never receive input. Accessibility actions open and close it. It
closes immediately, and opens with a short settle. Most actions close the
drawer, while the window stepper and **Close tile** in **Open tiles** keep it
open.

The panel's sections, from top to bottom, are:

1. **Add tile**, which opens **Connections** to pick a host and session.
2. When the workspace is exited or exiting, a status card with **Resume** to
   reconnect saved tiles.
3. The focused tile, named with its host. The section holds the tile's window
   steps and what it can do. That's **Locate** (outside fullscreen), **Show
   keyboard** (or **Hide keyboard**,
   [soft keyboard](keyboard-and-ime.md#showing-the-soft-keyboard)), **Resize
   panes** and **Rearrange panes** (only with two or more panes, or while an
   edit runs), and **Clear focus**. An action that the tile can't take says why
   when the reason lasts: "Not connected" or "Finish the pane edit first" shows
   under it. With nothing focused, the section says "Tap a tile to act on it"
   instead.
4. **Open tiles** (shown when at least one tile exists), listing every open tile
   with a status dot, its title, and its host and readable status. Tapping a row
   closes the drawer and locates the tile. Each row's ⋮ menu offers
   **Fullscreen**, **Choose session**
   ([the tile's reconnect sheet](session-identity-and-retry.md#reconnect-sheet)),
   **Label tile…**, **Title bar color…**, and **Close tile**. The drawer
   collects per-tile connection status only while open or peeking.
5. **Connections** and **Settings**.
6. **Exit** (or **Retry Exit** while exiting), set apart in the error color.

The drawer's icons are the app's own line drawings, with no icon library.

### Menu routes

Every full-screen menu screen (**Connections**, host editor, choose host, host
sessions, host keys, **Settings**, **Support**, bug/crash report preview,
**About**, packaged legal documents, and **SSH keys**) lives on one Navigation 3
back stack with a 56 dp top bar holding **Back** on the left, a centered title
with an optional subtitle, screen actions beside it, and **Done** on the right.

- Android Back and the top-bar **Back** button step up one screen at a time.
  When a flow starts from the workspace drawer (**Add tile**, **Connections**,
  or **Settings**), backing out of its root screen reopens the drawer
  immediately so another Back closes the drawer to the desktop. Both the back
  stack and this drawer-return state survive Activity recreation.
- When a flow starts directly from a tile or launch prompt (the reconnect
  sheet's **Another host…**, **Choose session** for a removed host, a host-key
  failure's **Host key settings**, or the next-launch **TNTmux closed
  unexpectedly** prompt), backing out of its root screen returns directly to the
  bare desktop without opening the drawer.
- **Done**, picking or creating a tile, and tapping the workspace notification
  jump directly to the bare desktop with the drawer closed.
- **Settings** holds the app-wide preferences (including **Window sizing** under
  **Tiles** and **Show edit button on extra keys** under **Keyboard**), the
  extra-keys and keyboard shortcut editors (whose dialogs survive Activity
  recreation and dismiss back to **Settings**), **SSH keys**, **Support**, and
  **About** (the version, the MIT License, the source code link, and the
  third-party notices). Tapping anywhere on a settings row toggles its switch or
  opens its editor or sub-screen.
- **Support** holds **Copy diagnostics**, **Export bug report…**, and **Recent
  crash reports**. Opening an export or crash preview shows the exact sanitized
  report with **Copy**, **Share**, and an off-by-default **Include setup details
  (hosts, sessions, IME)** switch gated by a confirmation dialog. In builds
  configured with `TNTMUX_SENTRY_DSN`, **Support** also shows an off-by-default
  **Automatically send crash reports** switch (uploading sanitized crashes on
  next launch and suppressing the launch prompt) and each crash preview offers
  **Send crash report** (recording **Sent** status and never sending setup
  details); unconfigured builds omit all Sentry UI and make no upload requests.
  Pre-upgrade crashes are ignored by the next-launch prompt and historical exit
  scan while older JVM crash files remain readable in **Recent crash reports**.
- Editing a host from its sessions screen opens its host editor without
  **Delete** (which stays on the host list), and **Save** or **Cancel** returns
  to the sessions screen.

## Tile navigation

The drawer has the focused tile's window steps (a pair of previous and next
buttons) and **Locate**. Steps don't wrap. Window steps turn off while a
navigation save is pending. A failed save keeps the old selection and shows an
error.

Window steps go to existing bound tiles that match the focused tile's saved host
and connection settings, session, and session identity. They're ordered by
numeric tmux window ID, not by stacking. Tiles with unresolved bindings are left
out. Disconnected saved tiles stay reachable, without connecting.

A window step raises and focuses the destination tile. It moves fullscreen only
if a tile was already fullscreen. The desktop camera, tile geometry, and grids
stay unchanged. **Locate** reveals an off-screen focused window, with the usual
camera operation. You add a remote window that has no tile from **Connections**
(or **Add tile** in the drawer).

The app revalidates the source and the destination when the serialized save
runs, so a stale gesture can't redirect. Exit revokes pending navigation.
Navigation never replaces bindings, reconnects, reseeds, resizes, or sends
terminal input.
