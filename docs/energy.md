# Energy and responsiveness instrumentation

The app keeps always-on counters of what it costs in the background and how fast
its tiles come back. `scripts/energy-check.py` reads them from a phone and
reports PASS or FLAG for each of the ten items below. The rule they help enforce
is in [Performance and battery](../ARCHITECTURE.md#performance-and-battery). To
measure foreground cost, see [Benchmarking](benchmarking.md).

## Where the code lives

| Part                                                                       | Code                                                                                                                                      |
| -------------------------------------------------------------------------- | ----------------------------------------------------------------------------------------------------------------------------------------- |
| Core counters: control-mode lines, wire bytes, probes, and connection ends | `crates/tntmux-core/src/energy.rs`, fed by `control/frame.rs`, `client/`, and `transport/russh/`                                          |
| Snapshot across the FFI                                                    | [`TntmuxCore::energy_snapshot`](../crates/tntmux-ffi/src/core.rs) and the [energy records](../crates/tntmux-ffi/src/records/energy.rs)    |
| Recording interfaces the workspace calls                                   | `TileEnergy` and `WorkspaceEnergy` in `android/core/workspace/src/main/kotlin/com/tntmux/core/workspace/WorkspaceEnergy.kt`               |
| Recorder, ledger, and readout                                              | `android/diagnostics/`: `EnergyRecorder`, `EnergyTiles`, `EnergyCpu`, `EnergyPlatform`, `EnergyLedger`, `EnergyStore`, and `EnergyReport` |
| Wiring                                                                     | `AppGraph.energy`, `WorkspaceService.dump`, and the network callbacks in `AndroidWorkspaceNetwork`                                        |
| Analysis                                                                   | `scripts/energy-check.py` and `scripts/energy/energy_check.py`                                                                            |

## Constraints

- **No new wakeups.** Instrumentation never adds an alarm, wakelock, job, timer,
  or poll. It records only inside code that already runs: a chunk was parsed, a
  frame was drawn, a lifecycle or network callback fired, or a tile changed
  state. `scripts/check-repo-policy.py` enforces this with two checks:
  - Android main sources, termlib's patches, and Rust sources use none of the
    platform's wakeup and scheduling APIs, such as `AlarmManager`,
    `WorkManager`, wakelocks, `java.util.Timer`, scheduled executors, and
    `postDelayed`.
  - The recorder's sources (each `diagnostics` directory under
    `android/**/src/main/`, and `crates/tntmux-core/src/energy.rs`) never delay,
    sleep, launch, spawn, or schedule work, start a thread, or use a `Handler`
    or `Timer`.
- **Cheap and bounded.** Counters, histograms, and rings have fixed sizes, so
  memory stays constant. The frame and output hooks allocate nothing. The
  recorder works on one thread, `tntmux-energy`, one task at a time, so callers
  never wait on disk, `/proc`, or the core. A task that fails loses only its own
  record, and the readout counts it as a recorder failure.
- **No background I/O.** The counters live in memory. The recorder writes
  `files/diagnostics/energy.json` only when the app moves between the foreground
  and the background, when the service restores tiles with no UI, at Exit, and
  on a reset. Backups and device transfers exclude the file.
- **Private.** The readout holds no host names, addresses, users, session or
  window names, or terminal content. Hosts and tiles appear as the first 8 hex
  digits of an HMAC-SHA-1 keyed with a random 16-byte installation salt. The
  readout leaves the salt out, so you can attach it to a bug report.
- **Always on.** Release builds record everything, with no developer switch.

## What the app records

`energy-check.py` and the readout use the same item numbers. Each item's flag is
the reading at which `energy-check.py` reports FLAG. Every logged event carries
wall-clock time, so you can line it up with `batterystats` history.

The checks for notifications while dormant, CPU, and the platform read
background periods. A period opens when the app leaves the foreground with tiles
open, or when the service restores tiles with no UI. It ends with a return,
Exit, a reset, or the death of the process, and the ledger keeps the last 20.
The other checks read totals since the last reset and the bounded logs.

### 1. Notifications while dormant

tmux still sends some notifications to a control client that wants no output:
other clients attaching or switching windows, renames, layout changes, and
paste-buffer changes. Each one wakes the radio.

- The core tallies every control-mode line by kind, reply bodies included, so
  the kinds add up to the stream's bytes. A chunk counts as dormant when the
  session wants no output and has nothing in flight, the same test that parks
  the connection's heartbeat.
- Per host, the core counts lines and bytes by kind, and separates dormant from
  active. It also counts wire bytes, reads, payload bytes, window adjusts, key
  exchanges and how many of them negotiated compression, and dormant time. Wire
  bytes are the encrypted socket's, so compression shrinks them.
- The core keeps a histogram of dormant lines by UTC hour, leaving out command
  replies, and a ring of the last 500 dormant entries of every kind.
- Each host in each background period with at least 10 dormant minutes gives a
  rate of dormant notifications an hour. Every kind counts except command
  replies.
- **Flag:** the median of the rates from periods that started on one UTC day
  exceeds 4 an hour, on any day.

### 2. Return and reveal latency

A tile should show a current screen nearly at once after a real pause.

- The app times each return from the moment the tile's output is wanted again
  (the app's `onStart`, or a reveal after the hide grace) to its fresh screen
  going Live. It then times the first frame that draws a terminal's new screen.
- Each return records its kind, its path, the bytes refreshed, how long the tile
  was paused, and the network. The kind is `return` when the app came back and
  `reveal` when the tile came back into view.
- The path is `local` (back within the grace, with no refresh), `revalidated`
  (refreshed over the same connection), or `reconnected`.
- A tile's first presenter, and a presenter handoff within 50 ms, aren't
  returns.
- The ledger keeps latency histograms by path and network, and the last 200
  returns.
- **Flag:** the `revalidated` path's p90 exceeds 300 ms on any network, or more
  than 10% of refreshed returns reconnect.

The hide grace and the refresh are in the
[workspace specification](behavior/visibility-and-battery.md).

### 3. Connection ends

A dormant connection can die from a carrier NAT timeout, Doze, or a VPN path
change, which forces a reconnect on return.

- For each connection end, the core records how long the connection lived, its
  idle age (the time since it last read anything), and whether it was dormant.
  It also records how long after leaving dormancy it ended, how long that
  dormancy lasted, and the cause. The app adds the network.
- The ledger keeps the last 100 ends and counts failed connects per host by
  kind.
- **Flag:** three or more remote ends fall within 10% of the same idle age of at
  least a minute, which suggests a NAT timeout; or more than one end a day is
  found on return. An end is found on return when it comes within a minute of
  leaving at least a minute of dormancy. Remote ends are EOF, a disconnect, read
  and write errors, and failed probes.

### 4. Network

The phone moves between networks, such as from Wi-Fi to cellular when you leave
home.

- `AndroidWorkspaceNetwork` registers two callbacks for the readout, beside the
  default-network callback that drives recovery. Both report only networks
  coming up or going away.
  - One follows physical networks, which a VPN's default network hides.
  - The other follows VPNs that carry the app's traffic. It relabels the network
    (`wifi+vpn`) without counting a handover.
- A handover is a change of the network that carries traffic, which prefers
  Ethernet, then Wi-Fi, then cellular. A change from one Wi-Fi network to
  another counts.
- Reconnect attempts and results within five minutes of a handover count toward
  it, per host. The ledger logs the last 100 network events and 50 handovers.
- **Flag:** a host needs more than one reconnect attempt after a handover, or
  any recovery attempt starts while the app is in the background.

### 5. CPU: background periods and the foreground

Nothing in the process should wake while nothing arrives.

- At each move between the foreground and the background, the recorder reads the
  process's CPU time from `/proc/self`. For each thread, it reads user and
  system time and voluntary and involuntary context switches. It stores each
  period's growth by thread group, so pool and binder threads add up.
- Foreground spans add up the same way, and also count the frames drawn and
  snapshots built over those spans. `energy-check.py` prints CPU per foreground
  minute, the busiest thread groups, and frames and snapshots per second, with
  no flag.
- **Flag:** a background period uses more than 1.5 s of CPU an hour, after an
  allowance of 0.5 s for the app's own stop, start, and save at its edges. Or,
  in a period of at least 15 minutes, an app thread group wakes far more often
  than the system tries to suspend.
  - Every sleeping epoll thread wakes with each suspend attempt, so the suspend
    rate sets the floor. The script takes it from runtime threads the app
    doesn't control (`ADB-JDWP Connec`, `perfetto_hprof`, and `TracingMuxer`).
    Without them, it takes the median of three or more app groups that woke at
    least once a minute. The rate never counts below 1,000 an hour.
  - A group wakes far more often when it switches more than three times the
    suspend rate, plus 30 for the period's edges and two for each wire read. A 1
    Hz timer adds 3,600 wakes an hour.
  - Runtime threads count toward neither check, and the recorder's own thread
    never counts as a wake.

### 6. Reseeds

Each fresh screen a tile installs costs network bytes.

- The app records each reseed's reason, its bytes, the tile's visibility, and
  the network. The reasons are `attach`, `reconnect`, `return`, `reveal`,
  `window_switch`, `size`, `structure`, `pane_edit`, `resync`, and
  `flow_control`.
- The ledger counts reseeds and bytes by reason and network, keeps a size
  histogram, and keeps the last 200 reseeds.
- **Flag:** a reason's median reseed on a mobile network exceeds 100 KiB, or a
  tile in view is resynced. A resync of a tile in view should never happen.

### 7. Foreground output by visibility

Output shouldn't flow to tiles nobody can see while the app is open.

- The app counts each tile's output bytes, deliveries, and time in each
  visibility class. A closed tile stops counting.

  | Class        | Tile                                                           | On screen |
  | ------------ | -------------------------------------------------------------- | --------- |
  | `visible`    | Fully shown, at the full output rate                           | Yes       |
  | `partial`    | Partly exposed                                                 | Yes       |
  | `reduced`    | Shown but neither focused nor watched, so its output is slowed | Yes       |
  | `neighbour`  | A swipe neighbour of the fullscreen tile                       | No        |
  | `grace`      | Hidden, inside the hide grace                                  | No        |
  | `paused`     | Hidden past the grace                                          | No        |
  | `background` | Any tile while the app is in the background                    | No        |

  The readout counts `background` bytes too, but the share leaves them out.

- **Flag:** more than 25% of foreground output bytes go to tiles not on screen.
  The share of partly exposed tiles prints beside the flag.

### 8. Idle rendering

The desktop shouldn't draw, or hold a raised refresh rate, when nothing changes.

- The desktop's GL surface reports each frame it draws, from its render thread,
  with the pixels it repainted and whether the frame showed a terminal's new
  screen. The surface draws only to repaint what changed.
- Idle means no input, gestures, or output for a second. Idle begins no sooner
  than three seconds after the app comes to the foreground or window focus
  changes, so transition frames aren't idle. After that, a window that keeps
  redrawing draws idle frames.
- An idle frame that repainted nothing counts in `frames/idle_no_damage`. One
  that repainted after a cursor blink counts in `frames/idle_blink`, and any
  other in `frames/idle_other`.
- The recorder also banks idle time with the display over 60 Hz, and idle time
  with a terminal holding its 120 Hz frame-rate request, which follows
  interaction. It counts foreground time with Settings' 30 fps output limit on,
  screen snapshots built, and the display rate terminals last observed.
- Window frames, such as the extra-keys row, notices, and popups, aren't
  counted. The benchmark suite's gfxinfo frames include them.
- **Flag:** an idle frame repainted nothing, or the display ran over 60 Hz while
  idle. A repaint ticker shows up instead as `frames/idle_other`, which prints
  beside the flag. A fling that outlasts its second, a switching window's
  spinner, or a reconnect countdown makes a few.

Timers that draw nothing don't show here. Host tests cover them:
`DesktopOutputPresentationTest` checks that a settled desktop schedules nothing
on the main thread, and `TileBodyTest` checks that a reconnect countdown redraws
only when its shown second changes.

### 9. Keepalive probes

- The core counts each host's probes during active quiet time and on resume,
  their errors and timeouts, probes sent while dormant, and a histogram of
  round-trip times. The hook is the connection heartbeat in
  `crates/tntmux-core/src/transport/russh/heartbeat.rs`.
- **Flag:** any probe while dormant, or more than 5% of resume probes failing.

### 10. Platform

- When the recorder starts, it records new process exits from
  `ApplicationExitInfo` (reason, importance, PSS, and RSS; Android 11 and later)
  and keeps the last 20. It also logs each service start's cause.
- A period still open at the next start closes as `death`, at the first exit
  after it began, or else at the last save.
- The readout includes the standby bucket, background restriction, the
  battery-optimization exemption, and whether a VPN carries the active network.
  Each background period records the bucket and the restriction at its start.
- **Flag:** the platform ending the process (low memory, a signal, the freezer,
  excessive resource use, or another reason) during a background period that
  ended in death; or the restricted standby bucket (45) or background
  restriction at any time. Deaths without an exit record print beside the flag.

## The readout

`WorkspaceService.dump` serves the readout:

```sh
adb shell dumpsys activity service com.tntmux/.WorkspaceService          # text
adb shell dumpsys activity service com.tntmux/.WorkspaceService --json   # JSON
adb shell dumpsys activity service com.tntmux/.WorkspaceService --reset TOKEN
```

For local development builds (`com.tntmux.dev`), use the explicit component name
`com.tntmux.dev/com.tntmux.WorkspaceService`.

- The text has a short header, then one section per item, `[1]` to `[10]`.
- The JSON holds `live`, the state at the moment of the readout, and `ledger`,
  the whole record with its salt left out.
- Each readout prints a reset token. `--reset TOKEN` clears the counters,
  keeping the salt, only with the latest readout's token, so you reset only
  counters you collected.
- A readout waits up to 3 s for the recorder, and otherwise replies `energy:
  busy, try again`.
- The service runs only while tiles are open, so a release build has no readout
  after Exit. On a debuggable dev build, `adb shell run-as com.tntmux.dev cat
  files/diagnostics/energy.json` prints the saved file, which has no live state
  and holds the salt. Share only the `dump.json` that `energy-check.py` saves,
  which leaves the salt out.

The recorder also folds new counts into its record at each readout, without
saving. It saves only at the moments that "No background I/O" lists, and
replaces the file atomically. A process killed in the background loses the
counts since the last save. Core counters fold as growth past the highest value
seen in that process, so a new process starts again from zero. A file that fails
to parse is kept as `energy.json.corrupt`, and recording starts over.

## Matching tools to the installed build

`energy-check.py` and `profile_app.py` default to `--package com.tntmux`
(`com.tntmux/.WorkspaceService`), and `bench.py` defaults to `--package
com.tntmux.dev` (`com.tntmux.dev/com.tntmux.WorkspaceService`). Pass `--package`
to match the installed build. To measure an older build whose bench commands
differ, run the scripts from that build's checkout. "No services match" or an
empty readout means a component that doesn't match or a stopped service, such as
after Exit, and never zero energy use or a performance result.

## Reading a capture

Run `scripts/energy-check.py` with the phone attached. It changes nothing on the
phone unless you pass `--reset`.

```sh
scripts/energy-check.py [-s SERIAL] [-o DIR] [--package PKG] [--reset]
```

- It saves the JSON readout as `dump.json`, asking again while the recorder is
  busy. Without a running service, it reads a debuggable build's saved file
  instead and strips the salt before anything reaches your machine.
- It also saves the device's UTC offset, `dumpsys batterystats --history`,
  `batterystats` for the app, `netstats detail`, and the `alarm`,
  `jobscheduler`, and `power` dumps. The analysis reads the readout and the
  batterystats files. Read the others by hand.
- The capture goes to `-o DIR`, or by default to
  `${XDG_STATE_HOME:-~/.local/state}/tntmux/energy/<UTC time>/`.
- `--reset` clears the app's counters after the readout is saved, with the token
  that readout printed.
- It then runs `scripts/energy/energy_check.py` on the capture, which writes
  `summary.json` beside it. To read a saved capture again, run
  `scripts/energy/energy_check.py CAPTURE_DIR`.

Collect before you plug the phone in, since charging can reset batterystats.
Wireless adb avoids this. Note whether the app was running, dormant, or exited.

The output has three parts:

```
[ 1] PASS  worst daily median 1.0/h; overall 0a1b2c3d 1.0/h
[ 2] PASS  wifi p90 <200 ms; reconnected 0/10 (0%)
...
Foreground: 10.0 min, 1000 ms CPU/min, frames 5.0/s, snapshots 5.0/s, display now 60.0 Hz
  main 3000 ms, tntmux-gl 2000 ms, tntmux-core 1000 ms

Unplugged screen-off windows:
  YYYY-MM-DD HH:MMZ 8.0 h: 50.0 mA, radio 0.0 min, awake 10.0 min, 2 app events
```

1. One line per item: its number, PASS or FLAG, and the numbers behind the flag.
   Read a FLAG against the item's **Flag** in
   [What the app records](#what-the-app-records).
2. The foreground: its minutes, CPU per minute, frames per second, snapshots per
   second, the display rate now, and the busiest thread groups.
3. Unplugged screen-off windows, rebuilt from the batterystats history: the
   start in UTC, hours, average drain, cellular-radio-on minutes, CPU-awake
   minutes, and how many of the app's logged events fell inside. Drain comes
   from the charge counter, or from the battery level and capacity without one.
   Windows under a minute are dropped.

## Testing changes

Run the tests for the layer you change, set up as
[CONTRIBUTING.md](../CONTRIBUTING.md#build-test-and-review) describes:

```sh
cargo test --locked -p tntmux-core energy          # the core's counters
cargo test --locked -p tntmux-ffi energy_snapshot  # the snapshot across the FFI
scripts/dev/test.py EnergyRecorderTest EnergyLedgerTest \
  EnergyReportTest EnergyStoreTest EnergyCpuTest
python3 -m unittest discover -s scripts/ci -p test_energy_check.py
scripts/check-repo-policy.py                       # the wakeup checks
```

To check a change that could add background work, read a dormant hour with
`energy-check.py`.
