# Device tests, phone proofs, and soak

This doc describes the tests that need a device: the instrumented tests on the
emulator or a phone, the proofs on a real phone against a real host, and the
hour-long soak. [Testing](testing.md) lists where each kind of test lives.

## Device tests

`scripts/android/run-device-tests.sh` runs the app's instrumented tests in
`android/app/src/androidTest/` against the Docker harness. It runs them on the
emulator or a phone. They drive the UI through Android accessibility and input,
as `:app:smoke` does for the minified app. The key vault and secrets device
suites each run from their own test APK. In acceptance the host job runs the
first group and the assembly job builds the APKs. The device jobs pass
`--prebuilt-apks <directory>` to install the corresponding pair on the pinned
emulator. A local run builds its own APKs by default.

The full app run exercises these groups in order.

1. **Host coverage, Android Lint, and dependency analysis.** With
   `TNTMUX_ANDROID_COVERAGE=1`, run the host tests under JaCoCo, lint the app
   and modules, and run dependency analysis with its unused-dependency fixture.
2. **Hosts.** A saved host connects through the harness. Discovery's suggestions
   survive process death. A new host's token is stored encrypted, and a new
   process reloads the host list.
3. **The session list.** The list loads and refreshes from the harness. A
   refused port ends without a spinner, and an untrusted host fails closed until
   it's trusted. The Sessions route comes back after process death.
4. **The terminal.** Native termlib parses a fixture, and the GL surface draws
   what its software replay draws. A live tile takes input through rotation and
   flow control. The host-key trust prompts handle first contact, a downgraded
   algorithm, a revoked key, and a mismatch.
5. **The clipboard.** The paste-mode policy follows the terminal's published
   state. A 128 KiB paste arrives whole, and a paste into vim works.
6. **The background.** A tile keeps its Live frame in the background, and Exit
   leaves tmux running.
7. **The minified app.** From its own APK, `:app:smoke` adds the harness host to
   a fresh minified build, runs a command in tmux, and backgrounds the app.

With `TNTMUX_ANDROID_TERMINAL_ONLY=1`, `TNTMUX_ANDROID_CLIPBOARD_ONLY=1`, or
`TNTMUX_ANDROID_BACKGROUND_ONLY=1`, the run does the host tests and lint, and
then only the terminal, clipboard, or background group. A failed case fails the
run, even where adb exits 0 (`scripts/android/check-one-instrumentation.sh`).

## Single proofs

Use these switches to run focused device proofs. The nightly uses the Keystore
switch.

| Switch                                 | What it proves                                                                                                                                                                                                     |
| -------------------------------------- | ------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------ |
| `TNTMUX_ANDROID_WORKSPACE_ONLY=1`      | A tile's SSH attachment through backgrounding, recreation, and the notification's Open, and Exit leaving remote tmux running                                                                                       |
| `TNTMUX_ANDROID_RECOVERY_ONLY=1`       | Recovery of a connection dropped in the background, with the same tmux session, then a shown tile's own recovery from 8 s of killed connections                                                                    |
| `TNTMUX_ANDROID_COLLECTION_ONLY=1`     | Three tiles (one visible, two off-screen) restored after a force stop, off-screen sessions attached only once located into view, and Exit kept across a second process death                                       |
| `TNTMUX_ANDROID_RESTART_ONLY=1`        | Android's restart of a killed process's service without SSH, one new client per session as its tile shows, and then the collection checks                                                                          |
| `TNTMUX_ANDROID_SIZING_ONLY=1`         | Each tile's own grid size through rotation, the keyboard, fullscreen, and recreation                                                                                                                               |
| `TNTMUX_ANDROID_HARNESS_CASE=<case>`   | One harness-backed case: `hosts` (the hosts group), `session-routes` (the Sessions route after process death), `smoke` (the minified app's black-box smoke), or a terminal or clipboard case that the script names |
| `TNTMUX_ANDROID_LOCAL_CASE=<case>`     | One self-contained terminal case that the script names, without the harness, up to five times (`TNTMUX_ANDROID_LOCAL_REPEAT`)                                                                                      |
| `TNTMUX_ANDROID_DEVICE_ONLY=1`         | Every default device group, but not the host tests and lint                                                                                                                                                        |
| `TNTMUX_ANDROID_KEYSTORE_ONLY=1`       | Imported Ed25519, RSA, and ECDSA keys and device-key signing in `:core:keyvault`, plus token encryption and tamper rejection in `:core:secrets`                                                                    |
| `TNTMUX_ANDROID_LIVE_HOST_CHECKLIST=1` | A vim and htop checklist against the real host that `TNTMUX_ANDROID_LIVE_HOST_SSH_TARGET`, `_ADDRESS`, and `_USER` name, after the default groups                                                                  |

`TNTMUX_ANDROID_API=37` runs on the Android 17 emulator instead of API 36, alone
or with any switch but the live Gboard run. The nightly runs the Keystore suites
there. `TNTMUX_ANDROID_GBOARD_LIVE` runs the live Gboard cases on the emulator
([the keyboard's tests](keyboard.md#tests)).

The script stops at once if a `TNTMUX_ANDROID_*` variable that it doesn't know
is set, so a misspelled switch can't pass without running its proof.

## Which device

- **The emulator** is the default. The script uses the exact pinned system image
  (API 36 Google APIs x86_64, revision 7, or the API 37 one), which
  `scripts/toolchain/install.py` installs
  ([running CI yourself](ci.md#running-them-yourself)). Each run creates a fresh
  virtual device with wiped data, starts an adb server of its own, and waits up
  to 10 minutes for the boot. It needs `/dev/kvm` and 12 GiB free under `.ci/`.
- **A phone** runs the same cases. `TNTMUX_ANDROID_SERIAL` names a phone, or
  `emulator`. Without it, the run uses the phone that
  `TNTMUX_ANDROID_DEFAULT_SERIAL` names whenever adb lists it, except in
  coverage mode. API 37 and the live Gboard run always use the emulator.
- **On a phone,** the run installs and clears the development package
  (`com.tntmux.dev`), leaving a production `com.tntmux` release untouched, and
  still refuses a phone that `TNTMUX_ANDROID_PROTECTED_SERIALS` lists. It
  reaches the harness through `adb reverse`, or through
  `scripts/android/adb-relay.py` when the adb server is on another machine.
- **Settings** come from the environment, or else from the settings file that
  `lab.env.example` describes.

A run locks its device's serial, so a second run on the same phone or emulator
refuses to start.

When driving manual end-to-end checks on an emulator or phone, use one `adb
shell input draganddrop` command for edge gestures rather than separate
`motionevent` commands so gesture navigation doesn't take the edge as system
Back. Also note that `docker restart` closes SSH sockets with a polite TCP FIN;
to simulate a silent half-open network hang, place a forwarding proxy between
the device and container that stops forwarding without sending FIN or RST.

## Phone proofs

### Hardware Keystore

Run the Keystore suites on an unprotected test phone after changes to Keystore
storage, signing, or token encryption. Set `test_phone_serial` to the phone's
adb serial.

```sh
TNTMUX_ANDROID_API=36 TNTMUX_ANDROID_SERIAL="${test_phone_serial:?set the test phone serial}" \
  TNTMUX_ANDROID_KEYSTORE_ONLY=1 TNTMUX_ANDROID_COVERAGE=0 \
  scripts/android/run-device-tests.sh
```

This route installs and clears the key vault and secrets test APKs. It checks
signing for keys the phone holds in secure hardware and verifies the vault's
storage policy for the other algorithms. It also checks token cipher
round-trips, fresh IVs, and tamper rejection on the phone. To see which RSA and
ECDSA signatures the test verified in hardware, read the `KeystoreSigningTest`
messages from that run in logcat.

### Workspace and recovery

`scripts/energy/bench.py proofs` checks the app's background, radio, and
recovery behavior on a phone against a real SSH host with tmux. Run it when a
change touches those paths:

```sh
scripts/energy/bench.py proofs --host <ssh destination> --app-host <saved name>
```

The phone needs the app with the host saved and one of its tiles open. It must
reach its host over adb on USB, which airplane mode doesn't cut. Over wireless
adb, airplane mode drops the connection, and the airplane proof fails. The
proofs lay out five tiles in a tmux session of their own (`--session`, `proof`
by default). The warm-recovery bar is 2 s.

- **Background hold:** the proof sends the app home, makes the phone act
  unplugged, turns the screen off, and forces deep idle for `--hold` seconds
  (600 by default). Every 30 s, it checks that the app keeps its process, its
  workspace service stays in the foreground, its tmux clients stay the same, and
  the screen stays off. Back in the app, every tile returns without reconnecting
  and is Live within the bar. The proof fails if the phone doesn't go into deep
  idle.
- **Airplane mode:** the proof turns airplane mode on for 20 s, then off. The
  same tmux clients then serve Live tiles, with no recovery attempt.
- **A dropped connection:** the proof kills the app's tmux clients with SIGKILL,
  so the stream ends without tmux's `%exit`, as a dropped connection's does.
  Every tile is Live again on new clients, and the median over `--cycles` (3 by
  default) is within the bar. Each cycle starts 11 s after the last recovery,
  past the app's 10 s relapse window.
- **Reconnect churn:** for `--churn` seconds (10 by default), the proof kills
  each new app tmux client as it appears. At least one reconnect must die. Then
  every tile is Live on a new client by itself, with no failure waiting for the
  user.

Since airplane mode can't cut the phone's path to its host, the emulator's
recovery proof (`TNTMUX_ANDROID_RECOVERY_ONLY`) covers network loss itself. The
command prints the `<UTC>-proofs` folder that holds its results.

`bench.py proofs` tests whatever build is already installed and doesn't start
it: after `adb install -r`, stop the app, speed-compile it (`cmd package compile
-m speed -f com.tntmux.dev`), and launch it before running proofs (pass
`--package com.tntmux` to target a release build). Hidden tiles still report
`Live` in `--bench tiles`, so judge background recovery from the energy ledger's
return entries and total `recovery/attempts`. Recovery medians quantize in
roughly 0.45 s polling steps (`ssh` plus `dumpsys`).

## Soak

`scripts/energy/bench.py soak` is an hour of mixed use on a phone. It needs the
same setup as the proofs, and uses the `perf` tmux session by default
(`--session`). It cycles through the benchmark suite's `full` subset. Each
scenario runs its workload and interaction for `--step` seconds (90 by default),
with no cooling between scenarios. The soak runs for at least `--minutes` (60 by
default), then finishes the cycle under way.

After each scenario, the soak checks that the app is in front, every tile is
Live, and the process is the same. After each cycle, it goes home for 20 s,
reads the app's memory with `dumpsys meminfo`, and returns to the app. It fails
on any of these:

- a changed process, the app not in front, or tiles not Live after a step;
- a failed step, interaction, bench action, or teardown;
- an app crash or ANR in logcat;
- a failed memory checkpoint, or fewer than two;
- the last checkpoint's PSS more than 20% above the first's;
- a p95 over 50 ms for warm switches, timed to each one's first drawn frame, or
  to Live.

A warm switch is a `local` return: a return within the grace period, which needs
no refresh. Foreground PSS isn't judged, since most of it is the renderer's GPU
caches, which go when the app is hidden. The command prints the `<UTC>-soak`
folder, which holds `result.json` and each step in `steps.jsonl`.
