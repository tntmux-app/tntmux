# Connection loss and the service

This doc specifies who owns a workspace's connections, and what happens when one
drops: the foreground service, automatic reconnect, the SSH connection, the
workspace coordinator's cleanup, and the service's restarts and Exit. The
[workspace ownership decision](../adr/0005-keep-the-workspace-alive.md) explains
why the app keeps the workspace alive.
[Checked session identity and retry](session-identity-and-retry.md) specifies
how a tile finds its session again, and when a retry waits for you.

## Foreground service

Opening a workspace starts a user-visible foreground service that owns its
sessions.

- Leaving the Activity, locking the phone, or visiting host settings doesn't
  detach the sessions.
- The ongoing notification opens the workspace and offers **Disconnect all /
  Exit**.
- Disconnect never kills remote tmux sessions.
- Exit cancels reconnects, and cleans up local actors and connections under a
  bounded deadline. It stops the service, and keeps late callbacks and retries
  from reopening it. Once Exit completes, the Activity finishes.
- The next deliberate open, from the launcher or recents, restores every saved
  tile. Each tile connects once it shows.
- Closing the last open tile leaves no idle session service running.

## Automatic reconnect

After transient SSH or channel loss, or Wi-Fi↔cellular roaming, the app opens a
new SSH connection when it must. It reattaches the surviving sessions and
windows, and runs the ordinary seed path.

- The workspace coordinator owns this policy, not `RusshTransport`.
- Attempts to the same host coalesce. Each session's retries, state, and flow
  control stay isolated.
- Retries use bounded exponential backoff with jitter
  ([retry worker](session-identity-and-retry.md#retry-worker)). A
  network-available event can bring a retry forward without starting parallel
  loops.
- With no network, nothing loops busily.
- The tile keeps its last frame, visibly stale. It shows Live only after a seed
  of the current generation.
- The app doesn't replay input or a paste whose delivery was uncertain at the
  disconnect.
- Automatic retries wait while every interested tile is dormant, and run at once
  when one is revealed.

## The SSH connection

- A pooled SSH connection has one activity-aware heartbeat. While dormant, the
  app sends no probes of its own. On reactivation, it runs an immediate bounded
  health check, and while active, it keeps bounded silent-peer detection.
- The client doesn't rekey on a timer. Keys renew after 1 GiB each way, so a
  dormant connection sends nothing on its own.
- The client offers compression first: `zlib@openssh.com`, enabled only after
  authentication, then `zlib`, and then `none`, for servers without compression
  such as Tailscale SSH. Captures and output are escape-heavy text.
- One compression context per direction spans all panes. So after many observed
  repeats, packet sizes could in principle leak a secret shown beside
  attacker-controlled text, a CRIME-style attack. OpenSSH has the same exposure
  with `Compression yes`, and the app accepts it.
- The app adds no alarms, wake locks, or periodic background retries.
- Carrier NAT, server keepalives, and an optional Tailscale VPN can still affect
  socket survival and radio activity.
- An idle socket that expired recovers normally when needed. The app doesn't
  keep it open with frequent wakeups only to avoid a future reconnect.

## Workspace coordinator

The workspace coordinator runs on the main dispatcher. It owns the in-memory
controllers, keyed by host, session, window, and an optional stable tile id.
Activity ViewModels only present them.

- Opening an existing entry reuses it.
- Back and settings don't close entries. **Close tile** closes one, and
  **Disconnect all** closes the workspace.
- The coordinator controls shared-core suspension, which can't run behind live
  entries.
- Backgrounding with no open entries releases the SSH pool that only session
  lists use. Backgrounding with an open workspace leaves that pool and its
  entries intact.

### Session lists

- The same coordinator admits session-list requests before credentials or IO
  dispatch.
- Hidden UI can't admit new list work. Activity start re-enables deliberate
  foreground requests.
- An interrupted listing offers Retry, not a loading spinner that never ends.
- Exit invalidates and cancels list requests, and owns them until they actually
  finish. That includes work that resists cancellation, and presenters that were
  canceled.

### Cleanup

Cleanup can't report idle while delayed work can reopen SSH. The cleanup drain
runs in this order:

1. Window releases that the app already owns are confirmed, or reach their
   bounded failure.
2. The first native suspension runs. Late opens don't block reaching it.
3. Admitted listings, retiring controllers, and the host recovery workers join,
   with the workers' host checks, credentials, late opens, and seeds. The
   disposal of late opens joins too.
4. A final native suspension closes an entry that raced the first one. A late
   lease's normal detach alone would leave its pooled SSH connection open.

- Each native suspension has a five-second bound.
- The six-second presentation deadline reports a failed cleanup, but doesn't
  abandon the drain or the late-open disposal, which the coordinator owns
  separately.
- An unconfirmed cleanup boundary blocks new opens and offers an explicit retry.
  A retry joins an active drain, and never overlaps it. New opens stay blocked
  until an explicit cleanup retry succeeds.

## Service lifecycle

The service uses Android's `specialUse` type, with a manifest explanation for
user-controlled interactive SSH terminals. It declares `FOREGROUND_SERVICE` and
`FOREGROUND_SERVICE_SPECIAL_USE`, and promotes itself before SSH starts.

### Notifications

- On Android 13 and later, the app asks for `POST_NOTIFICATIONS` in context.
  Denial doesn't turn off background connections. It hides the notification and
  its controls, so **Disconnect all** stays reachable in the app.
- While notifications are off, a banner offers to turn them on. Its tap shows
  Android's prompt while Android may still show it, and otherwise opens the
  app's notification settings.
- Permission results update observable UI state at once. Activity resume also
  refreshes that state, to reflect changes made in Settings, independently of
  notification Open.
- Android drops a notification posted while notifications are off. So turning
  them on posts the service's notification again: on that refresh, or on
  Android's block-state broadcast while the app is in the background.
- Notification updates are guarded by current foreground ownership: retiring or
  destroying a service cancels its collectors before releasing ownership and
  removes the notification if no replacement holds the foreground.
- Notification Open brings the existing Activity task forward with `NEW_TASK |
  SINGLE_TOP | CLEAR_TOP`, and then opens the collection of existing entries. It
  never creates a connection implicitly, and Activity recreation after opening
  from a notification preserves the active Navigation 3 back stack.

### Restarts

- The service uses `START_STICKY` for an active workspace or an admitted
  restoration.
- A null restart intent, or a pending start that carries a previous process's
  identifier, promotes the service before disk, credential, or SSH work. The
  service then restores the saved collection without the Activity.
- An initial empty runtime doesn't stop the service while restoration is
  pending.
- A promoted-owner handshake acknowledges new workspace epochs directly, without
  a background `startForegroundService`.
- Activity and service restoration share serialized loading and stable tile
  owners. Service admission never authorizes session-list work, which only the
  UI may start.
- Destruction revokes pending restoration, and an obsolete service can't
  disconnect its replacement.
- A collection whose automatic resume is off, an empty one, or a failed load
  stops the idle service without opening SSH or scheduling retries. Corrupt
  stores stay intact for an explicit retry in the app.

### Process loss

After Android kills the process, the app restores saved bindings on a permitted
service restart or a deliberate app open. A background-only restart restores
local ownership and intent without opening SSH. The app validates identities and
reconnects when the tiles are presented. An automatic restart must not defeat a
forced stop or your Exit.

### Exit

Exit invalidates admission at once. Its durable guarantee begins only after the
write that turns off automatic resume commits, so a process death before that
commit isn't a successful Exit. A completed Exit stops the service and closes
the app. Automatic restarts stay off until a deliberate app entry, or an
explicit connection action such as tile Open or Resume. Notification Open is
navigation only.

### Platform limits

Android decides whether and when to recreate a killed service. The app has no
boot receiver, alarm, wake lock, battery exemption, or force-stop workaround.
Platform stops, Doze, and battery restrictions still apply. The service type
doesn't imply an immortal socket or Play Store approval.

These rules follow Android's documentation:

- [Foreground service types](https://developer.android.com/develop/background-work/services/fgs/service-types)
- [Foreground service timeouts](https://developer.android.com/develop/background-work/services/fgs/timeout)
- [Restrictions on starting a foreground service from the background](https://developer.android.com/develop/background-work/services/fgs/restrictions-bg-start)
- [`PendingIntent.getActivity`](https://developer.android.com/reference/android/app/PendingIntent#getActivity(android.content.Context,int,android.content.Intent,int)),
  for the notification's Activity intent
- [`START_STICKY`](https://developer.android.com/reference/android/app/Service#START_STICKY),
  for the restart semantics
