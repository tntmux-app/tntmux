# Checked session identity and retry

This doc specifies how a tile finds its tmux session again: which failures need
you, the reconnect sheet where you choose a session, the checked binding that
keeps a tile off reused ids, and the retry worker's policy and status.
[Connection loss and the service](connection-and-service.md) specifies what owns
the connections and when the app reconnects.

## Failures that need you

Authentication, trust, missing-tmux, and unsupported-tmux (`< 3.2`) failures
need your attention, not blind retries. A killed session, a missing window, or a
restarted tmux server leaves an explicit recovery choice. The app never silently
attaches to reused ids or creates a replacement session.

- Such a tile says what went. **Session gone** names the session and host: the
  session has ended, or another generation replaced it under its ids. **Window
  gone** names the window and session.
- The tile offers **Reconnect…** and **Close tile**, and no Retry, which can't
  bring its target back. The drawer's **Open tiles** row says **Session gone**
  or **Window gone**.
- A tile learns this when it attaches, or when a live session's snapshot or tmux
  refuses its window.
- A session killed while attached first ends its tmux client, which tmux reports
  as an exit. The tile keeps its last screen and scrollback behind a **Terminal
  closed** overlay with **Retry**, **Choose session**, and **Hide**, and that
  Retry finds the session gone.
- The store keeps one tile per window of one tmux server, keyed by host, server
  PID and start time, and session and window ids. So a tile rebound to a
  restarted server may take the numbers that a stale tile of the old server
  still holds.
- Recovery keeps the snapshot and event watermark, generation, cancellation, and
  close-once guarantees.

## Reconnect sheet

Every **Choose session** for a tile opens one Compose dialog over the desktop
for that tile, on its host as saved. **Choose session** comes from these places:

- The tile's body, a gone tile's **Reconnect…** included
- The tile menu's **Reconnect…**
- The tile's row in the drawer's **Open tiles** section

A tile whose saved host was deleted picks a host on the session route instead.

The sheet's title names the tile, then the host and what went. The sheet lists
the host's sessions in one call, as the session route does. When it can't, it
says why, with **Try again**.

For a tile that isn't live, one suggestion comes first, from the first rule that
applies:

1. The tile's own window, when it still runs with the same window id and server
   generation. The suggestion reattaches it, even if it moved to another
   session.
2. The one window with the tile's saved session and window names that no other
   tile shows. With no window name saved, it's that session's active window.
3. A new window of that name in the tile's session, when the session runs
   without that window.
4. The tile's session, started again.

When two or more of the host's gone tiles each have such a match, unique and
untiled, one row names those tiles. The row reconnects them in turn. It stops at
the first failure and says how many it reconnected.

Then the sheet lists each session over its windows:

- Tapping a session takes its active window.
- A window that another tile shows names that tile, and you can't choose it.
- The tile's own window says **Shown here**, and you can't choose it while the
  tile is live. Otherwise, it says **This tile's**.
- **New session…** takes a name. It starts from the tile's old name while that's
  free, and checks the name as tmux does.

Below the list, and always in view however long the list is, come **Another
host…** and **Close tile**, and then **Cancel**. **Another host…** opens the
host chooser, and then that host's sessions for the tile. Each of these closes
the sheet.

- One choice runs at a time, across every tile's sheet. Its failure shows above
  **Another host…** and **Close tile**, and success closes the sheet.
- Every choice, reattaching included, rebinds the tile in place with the host as
  saved now. The tile keeps its ID, place, label, grid, and text size. Its new
  window is sized to the tile's grid.
- Nothing is created or attached without a tap: the sheet suggests, and you
  choose.
- The sheet closes with its tile, when the desktop hides, and at Exit. It stays
  open over an Activity recreation.

## Checked binding

Session selection carries the tmux server's PID and start time and the session's
creation time into a checked binding.

- The core compares that identity before attach, and again in the attached seed
  before it publishes the actor. The controller also validates the session and
  window before it publishes Live.
- Recovery keeps the displayed window and its pane when they survive. Otherwise,
  it chooses a surviving pane in the same window.
- Renames are harmless. Missing or reused identities or windows require **Choose
  session** (the [reconnect sheet](#reconnect-sheet)), never a silent
  replacement.
- Host edits that matter to the connection invalidate the binding. Label and
  favorite edits don't.
- **Choose session** closes the old binding, and waits for its final cleanup
  before it refreshes.

## Retry worker

The workspace owns one retry worker per complete host and credential binding.
Each due round runs one shared SSH `true` check, and each session keeps its own
checked lease.

- Visible first attempts, initial Open included, are immediate.
- Failures retry indefinitely, with caps of 1, 2, 4, 8, 16, and 30 seconds and
  50–100% jitter.
- A failure after the tile has been Live resets the backoff. The exception is a
  failure within 10 seconds of the Live that ended a recovery, and later reseeds
  don't restart that time. Such a relapse keeps backing off, so a tile that
  fails as soon as it reattaches can't loop.
- A failure that waits for you also resets the backoff, so your Retry starts
  from the first delay.
- Retry and network hints bring the worker forward at most once a second, and
  never create parallel loops. Within that second, a hint is dropped, but a
  Retry waits for the second to end.
- A Retry shows its attempt on the tile at once, even while another tile's host
  check holds the worker, which a held Tailscale sign-in can do for up to 30
  minutes. A closed tile shows the attempt as Attaching.
- Recovery restores the saved window grid before a fresh Live.
- Recovery duration measures from the host check's start to a fresh Live,
  separately from the outage, detection, and backoff.

## Retry policy

A failure retries automatically, however long it takes, unless you must act on
it (`recoversByItself`). These failures need your attention:

- Sign-in, host keys, and the pin store
- A missing or unsupported (`< 3.2`) tmux, or a missing session
- A changed target
- A closed core
- A saved password or SSH key that's gone for good (the core's
  `CredentialUnavailable` with `lost`)
- Host settings that need an edit (no user, or no SSH key)

These failures retry:

- Lost and unreachable hosts, and other connect errors
- Protocol errors, such as a timed-out request or tmux exiting during a seed
- Internal errors
- A busy keystore
- A host check that doesn't exit 0
- An interrupted attempt
- Any other unexpected exception

## Operation errors

Typed operation errors distinguish invalid arguments, oversized input included,
contention, and a refused edit. These outcomes don't start a reconnect.

- Rust carries the native retry class across the FFI.
- Android classifies local failures and schedules the backoff, which waits on
  visibility.
- Actor operations keep their transport-loss cause when their failure races the
  close callback.
- Uncertain queued input is cleared, and reconnect never replays an unconfirmed
  tmux edit or creation.

## Retry status

A retrying tile shows its cause, and then what its retry is doing:

- **Next attempt in N s.** counts whole seconds, rounded up, to the tile's own
  due time on the workspace's monotonic clock
- **Connecting…** while an attempt runs
- **Waiting for a network.** while offline

**Retry now** brings the attempt forward while the retry counts down. Otherwise,
it stays in place but is unavailable.

- A failure that recovers by itself shows **Reconnecting**, never **Terminal
  unavailable**.
- Other failures show **Terminal unavailable**, over a stale screen too, and
  **Failed** in the drawer's **Open tiles** section, with **Retry**. A gone
  target is the exception ([failures that need you](#failures-that-need-you)).
- A stale screen says when it was last live, in local time, as **Last updated
  8:12 AM**, with the date on another day.
- Every reconnect or closed-session overlay over a stale screen offers **Hide**.
  Tapping **Hide** removes the scrim and reveals the cached terminal and its
  scrollback beneath a compact top status notice with a **Show** button.
  Dismissal lasts for that disconnect epoch and automatically clears when the
  tile returns live or enters a new disconnect.
- While the overlay is hidden, one-finger scrolling, flinging, clipped-grid
  panning, fullscreen pinch/swipe, local text selection (**Copy** and **Share**,
  without **Paste**), OSC 8 links, and a **Bottom** scrollback button all work
  locally while sending no remote input or mouse events.
- The desktop redraws for the countdown only when a shown tile's second changes.
  One coroutine delay drives it, and stops once no shown tile counts down.
- TalkBack reads the status line under one name as it ticks on both the overlay
  and the compact disconnected notice.

## Network

While the workspace owns entries, it keeps one default-network observer, and it
releases the observer afterward.

- A conclusive offline state pauses pending work. An available network brings it
  forward, and an unknown state keeps the timer.
- The app needs no public-Internet validation, no socket binding, and no
  disconnect of a healthy session when the network changes.
- Callbacks return to the main thread and reject obsolete epochs.
