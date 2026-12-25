# Sessions, recovery, and settings

This part of the [user guide](user-guide.md) explains how your tiles stay
connected in the background, how they reconnect, how to exit, and what each
setting does.

## Running in the background

Open tiles keep their SSH connections in a foreground service, so leaving the
app or locking the phone doesn't disconnect them. The service's notification,
**TNTmux workspace**, opens the desktop and has **Disconnect all / Exit**.

On Android 13 and later, the app asks to post notifications when you add your
first tile. Without them, connections still run, and the desktop offers to turn
them on.

To save battery, the app takes no output while it's in the background. A tile
that's covered, off-screen, or behind a fullscreen tile stops taking output
after 5 seconds. tmux keeps running. When you see the tile again, it shows
**Refreshing…** while it catches up. In the background, every tile releases its
tmux window size back to tmux so desktop clients can size the window. While in
the foreground, **Settings** › **Tiles** › **Window sizing** controls when tiles
pin their tmux window sizes. **Adaptive** (default) pins prominent, focused,
fullscreen, or explicitly resized tiles, holds pins while on screen, and
releases off-screen pins after the configured delay; **Always pinned** pins all
desktop tiles while foregrounded; and **Focus only** leaves unfocused tiles
following tmux's size until focused or resized.

When a flooding pane falls more than two seconds behind, tmux pauses it and the
app recovers automatically: first it pauses briefly and resumes output; during
sustained floods, it shows a compact **Throttled** / **Resume** pill, refreshes
the screen periodically, and resumes automatically once output settles (or as
soon as you tap **Resume** or type). The tile shows **Continue output** only if
automatic recovery fails. Skipped output isn't added to the app's history.

For the exact rules, see
[Workspace visibility, connection ownership, and recovery](behavior/workspace-lifecycle.md).

## Reconnection

Dropped connections, failed connects, and network changes reconnect on their own
while the tile shows and the app is in front. The app waits longer between
attempts, up to 30 seconds, and keeps trying for as long as it takes.

While a tile reconnects, it shows **Reconnecting terminal** over its last
screen, or **Reconnecting** with the cause. Under that, it shows **Next attempt
in N s**, **Connecting…**, or **Waiting for a network**. To skip the wait, tap
**Retry now**. The app doesn't replay input that you type meanwhile. When a
disconnected tile has cached output, tap **Hide** to view, scroll, and copy from
its last screen and history; tap **Show** in the tile's top status notice to
restore the prompt.

Only problems that you must fix wait for you: a failed sign-in, a host key, a
missing or unsupported tmux, or a saved password, SSH key, or host setting that
can't be used. Most of these show **Terminal unavailable** with **Retry**, or
with **Retry reconnect** over the tile's last screen. A host key has its own
screen
([First connection and host keys](user-guide-get-started.md#first-connection-and-host-keys)).

When a Tailscale sign-in wasn't finished in time or was refused, the tile says
so, and **Retry** gets a new link. When a Tailscale SSH host can't be reached,
or its connection is lost, the message adds that Tailscale must be on and signed
in on this phone.

The app never silently replaces a killed session or a missing window. The tile
says **Session gone** or **Window gone**, and names what went, with
**Reconnect…** and **Close tile**. A session killed while you're attached first
says **Terminal closed**. Its **Retry** then says that the session is gone.

### Reconnect a tile

**Reconnect…** (on the tile or its menu) and any **Choose session** open the
reconnect sheet. The sheet lists the host's sessions and windows, with its best
guess first, such as **Reattach to …** or **Start session “…”**. After a host
reboots, **Reconnect all N tiles by name** reconnects every gone tile of that
host that has a match.

You can also choose another window, unless another tile shows it. Or tap **New
session…**, **Another host…**, or **Close tile**. The tile keeps its place,
label, and text size.

## Exit

**Exit** disconnects all and closes the app. Your tmux sessions keep running. If
Exit fails, tap **Retry Exit**.

The next time that you open the app from the launcher or Recents, it restores
every saved tile. The tiles on screen connect at once, and the rest connect as
each one is first shown.

## Settings

To open **Settings**, tap it in the drawer. It has these sections:

- **Tiles** has
  [**Scale content when resizing tiles**](user-guide-desktop.md#move-and-resize-tiles),
  [**Snap tiles when moving**](user-guide-desktop.md#move-and-resize-tiles),
  **Whole-pixel rows** (makes every row the same whole number of pixels tall),
  and **Window sizing** (**Always pinned**, **Adaptive** with **Pin screen
  share** and **Off-screen release** controls, or **Focus only**).
- **Battery** has **Limit terminal output to 30 fps**, which caps the frame rate
  while tiles stream output. Typing, scrolling, and panning stay smooth.
- **Accessibility** has **Terminal text for all accessibility services**, not
  only screen readers.
- **Keyboard** has [**Extra keys**](user-guide-keyboard.md#edit-the-row),
  [**Keys while the keyboard is hidden**](user-guide-keyboard.md#extra-keys-row),
  **Show edit button on extra keys** (shows or hides the **…** key on the row;
  on by default),
  [**Keyboard shortcuts**](user-guide-keyboard.md#hardware-keyboard),
  [**Keyboard suggestions**](user-guide-keyboard.md#keyboard-suggestions), and
  [**Recognize programs**](user-guide-programs.md#choose-the-program). Tapping
  anywhere on a setting row toggles or opens it.
- **SSH keys** lists this phone's device key and your imported keys, each with
  its fingerprint and where it's kept. You can **Copy key-install command**,
  **Copy public key** (a key's `authorized_keys` line), **Delete…** a key, or
  **Import key…**. The hosts that used a deleted key ask for another.
- **Developer** has **Slow tiles nobody watches**, its tuning, and **Show
  frame-rate classes**.
- **Support** has **Diagnostics and bug reports**. **Copy diagnostics** copies a
  redacted report (versions, device details, workspace state, breadcrumbs, and
  diagnostic warnings), and **Export bug report…** opens a preview with copy and
  Android share, plus an off-by-default switch behind a confirmation dialog to
  include setup details (host aliases, ports, session names, window names,
  active programs, and default keyboard package). **Recent crash reports** lists
  locally captured crash reports to inspect, copy, or share (older reports prune
  automatically); after a crash on the current app version, the next launch
  shows **TNTmux closed unexpectedly** (pre-upgrade crashes don't trigger this
  prompt). In builds configured with a Sentry crash-reporting endpoint, the
  crash preview also offers **Send crash report**, and **Support** exposes an
  off-by-default **Automatically send crash reports** switch. Sentry uploads
  contain only sanitized crash and diagnostic data, never setup details. Nothing
  is sent without your action or opt-in; review any report before pasting,
  sharing, or sending it.
- **About** shows the app's version, its **MIT License**, its source code
  (**Open in browser**), and the **Third-party notices**.
