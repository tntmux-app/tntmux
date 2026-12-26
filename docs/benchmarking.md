# Benchmarking

`scripts/energy/bench.py` measures the app's foreground cost on an attached
phone with synthetic, repeatable workloads, and compares two builds.
`scripts/energy/profile_app.py` measures one window of whatever the phone runs.
The rule these measurements back is in
[Performance and battery](../ARCHITECTURE.md#performance-and-battery), and the
background counters are in
[Energy and responsiveness instrumentation](energy.md).

Captures of real use carry too many uncontrolled variables, such as content,
network, temperature, and what you did, to show a 5% difference. Battery current
can't be measured while the phone is on USB, so CPU cycles and GPU time stand in
for it. Use a slow phone where you can: a CPU saving there is very likely a
saving everywhere.

## What you need

- A phone on adb, with Android's `uinput` tool for multi-finger gestures.
- A test host that you reach by ssh, which has tmux and Python 3. The workloads
  run there, in tmux.
- The same host saved in the app, with a tile of it open. The app's bench
  commands answer only while its workspace service runs, and the service runs
  while a tile's session is open.

`scripts/energy/bench.py doctor --host TARGET` checks the phone, the app with
its bench commands, the `uinput` tool, the battery temperature reading, and tmux
on the host.

## Builds to measure

- Measure the optimized build. `scripts/android/build-apk.py --release` builds
  the `minified` variant (`com.tntmux.dev`), which R8 shrinks and optimizes just
  like a release. It isn't debuggable but is profileable, and it's signed with
  your machine's debug key, so it installs alongside a production `com.tntmux`
  release and over your debug build and back while keeping dev app data. A
  debuggable build overstates the UI thread with CheckJNI and the debug JIT.
- `bench.py` defaults to `--package com.tntmux.dev`; pass `--package com.tntmux`
  to target a production release build.
- Cycle counts need a debuggable or profileable build.
- After an install, ART compiles the app in the background over the following
  hours. `bench.py run` compiles each build fully before it measures. Before a
  profile by hand, run `adb shell cmd package compile -m speed -f
  com.tntmux.dev` (or `com.tntmux` for a release build).
- The optimized build isn't debuggable, so `energy-check.py` can't read its
  saved readout. Take the readout while the service runs.
- To measure a build whose service component or bench commands differ from the
  scripts', see
  [Matching tools to the installed build](energy.md#matching-tools-to-the-installed-build).

## The benchmark suite

`scripts/energy/bench/suite.json` defines layouts of the desktop camera and five
tiles, mixes of a layout and a workload for each slot (`w0` to `w4`), scenarios
of a mix and an optional interaction, and subsets of scenarios for `--suite` to
select, where `full` holds every scenario except the whole-pixel-row ones.

`bench.py scenarios [--suite NAME]` lists the scenarios with their mixes and
interactions.

| Scenarios                                                                                                              | Measure                                                                       |
| ---------------------------------------------------------------------------------------------------------------------- | ----------------------------------------------------------------------------- |
| `ink_alone`, `codex_alone`, `scroll_2`, `scroll_20`, `build`, `flood`, `pager`, `vim`                                  | One workload in one large tile                                                |
| `ink_alone_f`, `codex_alone_f`, `scroll_20_f`, `build_f`, `flood_f`                                                    | The same with whole-pixel rows on                                             |
| `focused_idle`                                                                                                         | Five idle shells, one of them focused                                         |
| `agents_overview`                                                                                                      | Three agent tiles, a log, and a shell, all in view                            |
| `agents_zoomed`                                                                                                        | The same, zoomed in on one agent's bottom-left corner                         |
| `agents_peek`                                                                                                          | Half zoom, with the left column partly off screen, where its output is slowed |
| `dashboards`                                                                                                           | Four dashboard tiles                                                          |
| `pan`, `pinch`, `history_scroll`, `window_switch`, `pane_split`, `tile_resize`, `fullscreen_swipe`, `typing`, `return` | An interaction through the window, over an agents mix                         |

### Workloads

`scripts/energy/loads/gen.py` generates the workloads. Each is a pure function
of its kind, seed, size, and 20 ms tick, so runs compare on identical bytes.

| Kind             | Workload                                                                                                                 |
| ---------------- | ------------------------------------------------------------------------------------------------------------------------ |
| `scroll`         | A shell printing colored log lines at `--lps` lines a second, one in eight wrapping                                      |
| `flood`          | Output as fast as a `cat` of a large log, at `--bps` bytes a second                                                      |
| `ink`            | Claude Code style (Ink): a status block redrawn about 10 times a second, while messages and tool output scroll above it  |
| `ratatui`        | Codex style (ratatui): an inline view whose status word shimmers, with history inserted above it through a scroll region |
| `top`, `btop`    | Dashboards repainted every second; `btop` has boxed panels, graphs, and many colors                                      |
| `pager`, `vim`   | Full-screen programs that scroll; `vim` through a scroll region, under a status-line clock                               |
| `idle`, `prompt` | A quiet shell, and a shell running a short command every few seconds                                                     |

- `gen.py run KIND` turns off the pane's output processing, so tmux receives
  exactly the generated bytes. Each run first resets what an earlier workload
  left in the pane.
- `gen.py session [--session NAME] ensure` gives the session (default `perf`)
  five slot windows, `w0` to `w4`, that stay when a workload exits.
- `gen.py session run SLOT KIND …` checks the options, then swaps the slot's
  workload with `respawn-pane -k`. That keeps the tmux ids that the phone's
  tiles are pinned to.
- `scripts/ci/test_bench_loads.py` holds a hash of each kind's bytes, so any
  change to a workload shows.

### Interactions

| Kind             | Interaction                                                                                      |
| ---------------- | ------------------------------------------------------------------------------------------------ |
| `swipe`          | One-finger swipes through `adb shell input swipe`                                                |
| `pinch`, `drag2` | Two-finger gestures through the platform's `uinput` tool, as a virtual touchscreen, with no root |
| `bench`          | The app's bench commands                                                                         |
| `tmux`           | tmux commands on the host                                                                        |
| `text`           | Typing through `adb shell input text`                                                            |
| `return`         | The app goes home for 90 s and comes back                                                        |

Arguments can name `{tile:N}`, `{window:NAME}`, `{layout:NAME}`, and
`{session}`, which the runner fills in.

Keep interaction points, which are fractions of the screen, above its bottom
fifth. The desktop shows its alerts strip there, which holds the notifications
banner and the workspace's error. A swipe on the banner taps it, and the
system's notification prompt or settings then cover the app.

## Running the suite

```sh
scripts/energy/bench.py run --build main=main.apk --build pr=pr.apk \
  --suite full --host TARGET --app-host NAME --rounds 4
scripts/energy/bench.py compare RUN_DIR
```

`--host` is the test host's ssh destination. `--app-host` is its name or address
as saved in the app, which the app matches but never repeats.

Each build's turn starts the same way. The runner installs the APK if the phone
has another, stops the app, compiles it fully, and starts it in a cleared task,
so no other app's screen that the app opened, such as the notification settings,
comes back on top. It then seeds the app's desktop with exactly one tile for
each window of the host's session. Then, for each scenario:

1. Every slot goes quiet, the five tiles are shown and Live, and the scenario's
   layout applies.
2. The phone cools to a battery temperature of 32 °C and thermal status 0
   (`--cool`, `--cool-timeout`). Cooling under quiet slots keeps its length
   independent of the build.
3. The workloads start, with any extra windows, and the runner waits for the
   tiles to be Live.
4. After a 20 s warm-up (`--warmup`), `profile_app.py` measures a 40 s window
   (`--seconds`; the `return` scenario sets its own). The interaction starts as
   the window opens.
5. Teardown puts back what the interaction changed, and the next setup removes
   any window the scenario added.

A measurement counts only when:

- the phone cooled first;
- no interaction step failed, including bench actions nobody waited for;
- gfxinfo's stats didn't restart during the window;
- the app was still in front after the window, with no other app's screen over
  it;
- the five tiles were still Live at the end.

Every adb and ssh call has a timeout. A scenario that fails is recorded with its
error, and the run goes on. Errors say which call failed and how, never what a
tool printed, which can name the host.

- `--scenario NAME`, repeated, measures only those scenarios. During
  development, pass only the scenarios your change affects (about 2 rounds on
  one phone), and reserve `--suite full` for acceptance or checkpoints. On tmux
  3.2a through 3.7c, `respawn-pane -k` while a control client lags can stop the
  tmux server (`tmux/tmux#5498`, fixed in tmux 3.8); `gen.py` stops each
  workload's process group, waits for `#{pane_dead} == 1`, and drains attached
  control clients before respawning.
- Avoid `uiautomator dump` during idle-frame windows (each dump triggers 2–3
  no-damage Compose frames), and avoid UiAutomation accessibility services
  during gesture profiles (termlib composes per-line accessibility lists that
  skew pan and pinch rates). API 34 devices don't exercise the API 35+
  `Surface.setFrameRate` 120 Hz boost
  ([Display rate and the cursor](rendering.md#display-rate-and-the-cursor)).
- `--resume RUN_DIR` continues an interrupted run with its own builds, suite,
  scenarios, and rounds, and measures again what failed or doesn't count.
- `--session NAME` gives a phone its own tmux session on the host and its own
  copy of the generator, so two phones can measure at once. They still share the
  host's CPU and network, so don't run floods on both at the same time. Keep
  each A/B on one phone.
- On builds that have whole-pixel rows, every layout sets the setting, off
  unless the layout turns it on. The run puts the setting back as it found it,
  also after Ctrl-C or a signal.

Results go to `${XDG_STATE_HOME:-~/.local/state}/tntmux/bench/<UTC
time>-<name>/`: `run.json`, `measurements.jsonl` with one row per measurement,
and each window's profile under `profiles/`. They hold build names, APK hashes,
and the device model, but never the host or terminal content.

## Comparing two builds

| Metric               | Meaning                                                                         |
| -------------------- | ------------------------------------------------------------------------------- |
| `cycles_per_s`       | The app's CPU cycles a second, from `simpleperf stat`: the battery proxy        |
| `app_cpu_per_s`      | The app's CPU seconds a second, from `/proc`                                    |
| `system_cpu_per_s`   | SurfaceFlinger's and the display composer's CPU seconds a second                |
| `gpu_ms_per_s`       | GPU time a second, from gfxinfo's GPU histogram                                 |
| `frames_per_s`       | Frames a second, from gfxinfo                                                   |
| `cycles_per_frame`   | Cycles per frame                                                                |
| `p90_ms`             | The frame time that 90% of frames stay within                                   |
| `repainted_px_per_s` | Pixels the desktop repainted a second, from the readout's `frames/repainted_px` |
| `deltas_per_s`       | Output deliveries a second, from the readout's `output/<class>/deltas`          |

- `compare` shows the first five metrics unless you pass `--all`.
- Compare light loads by cycles, not CPU time. They run on slow cores at low
  clocks, where CPU time overstates their cost. Check per-measurement app clocks
  (`cycles / task time` from `simpleperf-stat.txt`) before trusting absolute
  light-load cycle verdicts: transient OS scheduler-boost (`schedtune.boost`)
  states can hold light loads at elevated clocks.
- GPU time runs from a frame's swap to its GPU fence, so on light loads it's
  mostly the GPU waking and queueing. A difference between builds at the same
  frame rate still reflects work, but the figure isn't GPU energy.

Builds alternate across rounds (AB, BA, …), so drift cancels. Use an even number
of rounds.

- `compare` takes each build's latest measurement in a round, and drops the
  round unless both are valid. For each scenario and metric, it gives the
  geometric-mean ratio of the second build to the first, with a 95% Student-t
  interval. It marks the ratio **changed** when the interval excludes 1.
- It lists the measurements it left out and why, reports a metric that drops to
  zero in some rounds as **zero**, and writes the table to `compare.md` in the
  run directory.
- Run one APK as both builds, an A/A run, to measure the noise. `compare RUN_DIR
  --noise A_A_RUN_DIR` counts a change only beyond the A/A interval for the same
  scenario and metric. It marks a scenario **noisy** when that interval reaches
  past 3%, or when the A/A run lacks it.
- At 95%, about one comparison in twenty is marked by chance. Decide before the
  run which metrics and scenarios the change should affect, and read those.
- Eight rounds make the intervals about half as wide as four, which small
  changes need.

## The app's bench commands

The runner drives the app through `dumpsys` at the workspace service, the same
entry point as the energy readout. The
[workspace specification](behavior/visibility-and-battery.md#benchmark-commands-and-energy-counters)
states what the commands may do. The code is in
`android/core/workspace/src/main/kotlin/com/tntmux/core/workspace/BenchCommands.kt`.

```sh
adb shell dumpsys activity service com.tntmux.dev/com.tntmux.WorkspaceService --bench tiles
```

Use `com.tntmux/.WorkspaceService` for a production release build.

| Command                               | Reply or action                                                                                                                       |
| ------------------------------------- | ------------------------------------------------------------------------------------------------------------------------------------- |
| `tiles`                               | Each tile on the desktop, with its id, tmux window id, state, and grid                                                                |
| `status`                              | The latest action's outcome, the failed-action count, and whether whole-pixel rows are on                                             |
| `seed HOST SESSION`                   | The desktop holding exactly one tile for each window of a saved host's session                                                        |
| `layout BASE64_JSON`                  | The desktop's camera, focus, and fullscreen, and each tile's bounds, grid, and text size by window id, with optional whole-pixel rows |
| `window TILE WINDOW`                  | A desktop tile switched to another window                                                                                             |
| `focus TILE` or `focus none`          | A desktop tile focused, or none                                                                                                       |
| `fullscreen TILE` or `fullscreen off` | A desktop tile in fullscreen, or none                                                                                                 |

- `tiles` and `status` reply at once. The other commands reply `queued N`, run
  in order on the main thread, and report `ok N` or `failed N: …` in `status`.
- `seed` keeps the session's tiles, opens missing ones, and closes the desktop's
  other tiles. After a tmux server restart, it rebinds the old tiles to the new
  server's windows.

`--tile-rates on|off`, at the same entry point, turns the watched-tile output
rates on or off at runtime, so both sides of an A/B run the same install. The
desktop applies the change during its next layout or camera move. On is the
default, and off overrides Settings › Developer. The reply names the rule, such
as `tile rates on: left edge 3 columns, 20% shown, 10 fps`. The energy readout
records neither the switch nor the Settings values, so keep Settings at their
defaults for a capture, and keep the reply with it.

## Foreground profiling

`profile_app.py` measures one window, for the runner or by hand:

```sh
scripts/energy/profile_app.py [-s SERIAL] [-o DIR] [--package PKG] [--seconds N] [--perf] [--symbols DIR] LABEL
```

`--package` defaults to `com.tntmux`; pass `--package com.tntmux.dev` for local
development builds.

- Before and after the window (30 s by default), it reads the app's per-thread
  CPU from `/proc`, SurfaceFlinger's and the display composer's CPU, and
  gfxinfo's frames, frame-time percentiles, and GPU histogram. CPU of threads
  that exited during the window counts as `(exited threads)`.
- During the window, it samples SurfaceFlinger's render rate and the app's
  frame-rate vote three times.
- Around the window, it reads the battery and thermal-HAL temperatures and the
  energy readout's `frames/`, `display/`, and `output/` totals. It never copies
  totals keyed by host.
- Without `--perf`, it counts each thread's CPU cycles, instructions, and task
  clock with `simpleperf stat`. Counting adds no measurable load. A thread
  created during the window counts under its creator.
- `--perf` records `simpleperf record --app` with call graphs at 1 kHz instead.
  It adds load while it runs, and the report says so. The recording comes back
  to DIR and is deleted from the phone. It holds call chains, thread names, and
  library paths, but no stack memory or terminal content.
- With `--symbols DIR`, the NDK's simpleperf makes the reports on your machine,
  and they name Rust functions too. Without an NDK, the phone makes them. Pass
  the unstripped libraries:
  `android/app/build/intermediates/merged_native_libs/minified/mergeMinifiedNativeLibs/out/lib/arm64-v8a`.
  The Rust libraries carry a GNU build ID (`.cargo/config.toml`), so simpleperf
  can match them to the stripped copies on the phone.
- Output goes to `-o DIR`, or by default to
  `${XDG_STATE_HOME:-~/.local/state}/tntmux/profile/<UTC time>-LABEL/`. It holds
  `report.txt`, `result.json` with every figure, and the raw readings.

## Scripted loads

`scripts/energy/loads/` also holds loads for quick profiles by hand. Copy the
directory to the test host and run `loads.sh` there. It recreates the tmux
session `perf` with a box-drawn spinner, `top`, a slow log, an idle shell, and a
clock that prints `date` ten times a second while `clock.on` exists. `rate.py
BYTES_PER_SECOND` writes numbered lines at a fixed rate, for floods the link can
carry.

| Load | Setup                                                             |
| ---- | ----------------------------------------------------------------- |
| L1   | The `loads.sh` session's tiles, untouched                         |
| L2   | L1 with the clock on (`touch clock.on`)                           |
| L3   | Scrolling in tmux and full-screen programs, panning, and pinching |
| L4   | Resizing a busy tile three or four times                          |
| L5   | A single unchanging tile                                          |
| L6   | L2 with `rate.py 3000` in both the log and the idle shell         |

`bench.py` also uses the session `perf` by default. Recreating it discards the
window ids that the Bench tiles are pinned to, so the next run seeds them again.
tmux sends `SIGCONT` to stopped pane process groups (`kill -STOP` won't quiet a
load); swap the command with `tmux respawn-pane -k` instead, and use `tmux
refresh-client -t <client> -A '%<pane>:pause'` to pause a pane manually.

## Lifecycle checks

`bench.py proofs` and `bench.py soak` check returns, recoveries, and an hour of
mixed use on the phone, against the same test host.
[Phone proofs](device-and-phone-tests.md#phone-proofs) and
[Soak](device-and-phone-tests.md#soak) describe them.

## Tests

```sh
python3 -m unittest discover -s scripts/ci -p 'test_bench*.py'
python3 -m unittest discover -s scripts/ci -p test_profile_app.py
```
