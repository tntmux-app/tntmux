# Saved workspace, hosts, and distribution

See also the
[host key and authentication policy](../security/host-keys-and-auth.md), and the
decision to
[keep sessions across activity lifecycles](../adr/0005-keep-the-workspace-alive.md).

## Deliberate-open persistence

### Saved collection

The app saves one versioned collection. It holds the desktop camera, the tiles
with their stable IDs, and focus. Each tile stores these:

- the host ID and a fingerprint of the connection settings you selected;
- the expected tmux server generation, the session ID, the resolved window, and
  the preferred pane;
- its optional label, optional tile title bar color (alongside collection-level
  session colors), independent grid intent, and fixed logical rectangle.

The host catalog supplies the connection details when you reconnect. The app
saves preferences, including keyboard shortcuts and frame rates, in their own
file. Changing a preference leaves the collection untouched. Local crash reports
and diagnostic logs stay under non-backed-up app storage and leave the device
only when you explicitly copy, share, or opt in to crash uploads.

The collection stores the desktop camera, and the app saves fullscreen
separately from that arrangement
([Freeform layout](tiles-and-layout.md#freeform-layout)).

The collection never holds a password, a native handle, terminal content, or
uncertain input. DataStore serializes durable changes. A failed write is a
visible failure, never a successful command. An unknown schema or corrupt data
fails visibly, without replacing the original file. The initial Open resolves
the tile's window from a checked seed, and commits that binding before the tile
goes Live.

### Restoring tiles

A deliberate cold launch restores every saved tile, off-screen tiles too, once
per app process. It restores them again on the first deliberate entry after each
completed Exit. A restored tile never attaches until it's visible: until
something shows it, a tile wants no output. A cold launch therefore attaches
only the tiles it shows, as a service restart does. If reading the collection
takes until the app is in the background, connecting waits until the app comes
back to the foreground. Recreation, a notification, or navigation alone can't
reconnect.

A tile stays saved, and needs you to choose its target again, when any of these
happen:

- you edit its host's connection settings;
- its host is missing;
- its session was replaced;
- its window is missing.

Editing a host's other details, such as its name, is harmless. Choosing a target
again retires the old owner before it replaces the tile's stable binding.
Checked, accepted window catalogs admit picker additions in attached sessions,
and an explicit choice of a sibling window. Selecting a window that already has
a tile focuses that tile.

Routes and local lease keys identify stable tiles, unresolved windows included,
not only numeric window targets. The per-host SSH actors and the per-session
actors stay shared. Focus changes never detach or reopen a tile. Only a return
after an actual output pause needs a fresh screen, rather than keeping obsolete
hidden deltas.

### Closing tiles and exiting

**Close tile** durably removes the tile, then releases only its controller.

Exit keeps the collection, invalidates pending admissions at once, and commits
auto-resume off after any older writes. Exit completes only when that commit
lands and resources have actually drained. After six seconds, Exit shows a
failure and keeps the app open with **Retry Exit**. Exit still owns the delayed
disk and native work, and **Retry Exit** joins it without overlapping it.

Exit turns auto-resume off only for service restarts. A deliberate activity
entry, from the launcher or from Recents, turns it back on with one write and
reconnects, even for a task that the notification started. The notification's
Open and a service restart never do. A failed write to turn auto-resume back on
shows, and the next entry or **Resume** retries it.

Each activity remembers the count of completed Exits that it has seen, across
recreation but not across process death. It closes itself once a later Exit
completes, so recreation around an Exit can't reconnect. An activity opened
during an Exit closes when the Exit completes.

## Managing sessions and hosts

You can do all of this from the app alone:

- create and rename sessions and windows, and end them with **Kill session…**
  and **Kill window…**;
- run pane commands;
- set each host's address, port, user, authentication, and favorite flag.

Password, device key, and trust-on-first-use behavior follow the
[host key and authentication policy](../security/host-keys-and-auth.md). You
install a key yourself, by running a copied command on the host; the app doesn't
write the remote file. Destructive tmux operations ask for confirmation,
separately from the harmless **Close tile**.

## Renames and kills

The tile menu and the command palette rename the tile's tmux window or session,
and end its focused pane, its window, or its session with **Kill pane…**, **Kill
window…**, or **Kill session…**. Each edit goes over the tile's own control-mode
connection, so it reaches the right server by construction.

A rename takes the name as given, and creation's rules apply:

- no spaces at the start or end;
- at most 160 characters;
- no control characters;
- no final `;`;
- for a session, not empty, and no `:` or `.`.

The app escapes `#`, and quotes the name for tmux's parser. **Kill pane…**,
**Kill window…**, and **Kill session…** each ask first, with **Cancel**. A
refusal says why and closes nothing. Once tmux ends the target, the tiles that
showed it close:

- a killed window's tile;
- a pane's tile, when the pane was its window's last;
- for a killed session, every tile showing it, on the same host, server, and
  session.

## Tailscale and notifications

Manually entered SSH hosts work without Tailscale. The app supports configured
and favorite hosts, MagicDNS names, and optional Tailscale peer suggestions from
an API token. The Tailscale app handles optional OS-level routing. When
notifications are allowed, the workspace service's ongoing notification shows
its status and an Exit action, **Disconnect all / Exit**.

## Configuration export and import

In **Settings › Backup & restore**, you can export and import a single JSON file
(`tntmux-config`, schema 1) holding all three non-secret stores:

- saved hosts (including display names, connection targets, authentication
  flavors, favorites, bar colors, and opaque SSH key references);
- the open workspace collection (tiles in z-order with bounds, grids, labels,
  title bar colors, viewport, focus, fullscreen state, and session colors);
- preferences (tile sizing, window sizing, extra keys and macros, hardware
  keyboard shortcuts, frame-rate limits, and accessibility toggles).

Passwords, SSH private keys, Android Keystore keys, the Tailscale API token,
host-key pins, energy logs, crash reports, and notification preferences never
leave the device in a backup. Re-enter passwords and import SSH keys on a new
device.

Before applying a backup, the import preview lets you choose **Merge with
existing** or **Replace existing**:

- **Merge with existing** keeps local hosts, open tiles, and your local
  automatic crash-reporting opt-in. Imported hosts matching an existing target
  reuse the local host, newly added tiles shift right past existing tiles to
  avoid overlap (or adopt the imported viewport when the desktop is empty), and
  non-conflicting session colors, keyboard shortcuts, and macros are added.
- **Replace existing** retires active tile connections before replacing hosts,
  preferences, and the workspace layout, turns automatic crash reporting off,
  prunes saved passwords for removed host IDs, and reconnects imported tiles.

Both modes normalize `autoResume` on so imported tiles do not stay paused, and
reject the reserved `device` SSH key ID. Imported password hosts keep an
existing host ID only on a same-host, same-authentication **Replace**; otherwise
they receive a fresh host ID (as do non-password hosts whose ID collides with a
different local host) so saved or orphaned passwords never bind to another host.

## Devices and distribution

The app's `minSdk` is 26. Production releases use `applicationId` `com.tntmux`,
and local development builds (`debug`, `coverage`, and `minified`) add the
`.dev` suffix (`com.tntmux.dev`, "TNTmux Dev") so they install alongside a
release. The layout adapts to rotation, insets, and font scale, and the
workspace restores saved tiles. Releases are APKs signed with a key that the
project manages itself; see [releasing and installing](../releasing.md). Device
tests run on the pinned emulator or on a phone.
