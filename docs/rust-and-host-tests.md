# Rust and host tests

This doc describes the tests that run on your computer: the Rust workspace's
tests, the Docker harness that gives them a real SSH server, the JVM proofs that
run outside Gradle, and the Android host tests. [Testing](testing.md) lists
where each kind of test lives.

## Rust tests

Cargo uses the [committed dependency sources](dependency-patches.md). Run the
workspace tests from the repository root:

```sh
cargo test --workspace --features tntmux-core/desktop-tools --locked
```

This run needs `ssh-keygen`. In a workspace build, `tntmux-ffi` enables
`transport-russh`. The explicit `desktop-tools` feature builds OpenSSH,
Tailscale CLI discovery, and tailnet host-key verification for host testing.
`cargo test --locked -p tntmux-core` runs the core with neither feature.
`scripts/capture-control-stream.sh` and `scripts/gen-layout-fixtures.sh` record
the control-mode and layout fixtures from real tmux.

### Ignored tests

A test that needs more than the build is `#[ignore]`d, with a reason that starts
with its kind, so a plain run reports it as ignored rather than passing it. Each
test file holds one kind, so including a file's ignored tests never pulls in
another kind.

| Kind          | Needs                                                    | Files                                                                                                                                                                                                                                           |
| ------------- | -------------------------------------------------------- | ----------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| `harness:`    | Docker, the harness image, and `TNTMUX_DOCKER_HARNESS=1` | core: `transport_harness`, `output_visibility`, `enter_gap_harness`, `application_scroll`, `capture_restore`, `window_sizing`, `ops_harness`, `transport_russh`, `transport_russh_soak`; `tntmux-harness`: `smoke`; `tntmux-ffi`: `ffi_walking` |
| `local tmux:` | tmux on `PATH`, and util-linux's `script`                | core: `control_live`, `control_model_live`, `ops_live`                                                                                                                                                                                          |
| `live:`       | a real SSH host with tmux, named by `TNTMUX_TEST_HOST`   | core: `transport_remote`, `transport_russh_live`, `hostkey_openssh`, `control_conformance_remote`, `discovery_live`, `ops_remote`                                                                                                               |

To run a kind, name its files and add `--include-ignored`:

```sh
cargo test -p tntmux-core --locked \
    --test control_live --test control_model_live --test ops_live \
    -- --include-ignored

scripts/harness/build-image.sh
TNTMUX_DOCKER_HARNESS=1 cargo test -p tntmux-core --locked \
    --features desktop-tools --test transport_harness -- --include-ignored
TNTMUX_DOCKER_HARNESS=1 cargo test -p tntmux-core --locked \
    --features transport-russh --test transport_russh -- --include-ignored
```

An included harness test fails without `TNTMUX_DOCKER_HARNESS=1`, and an
included live test fails without `TNTMUX_TEST_HOST`. The russh files need
`--features transport-russh` when you name only the core. Hosts and transports
that use the system OpenSSH or Tailscale CLI also need `desktop-tools`. For live
host setup, see
[Live tests against your own host](ci.md#live-tests-against-your-own-host).
`scripts/ci/rust_targets.py` lists the harness and local tmux files, and its
test checks them against the sources and the nightly.

## The Docker harness

The harness runs sshd in Docker, so the transports meet a real SSH server and
real tmux without touching a real host.

- **The image:** OpenSSH, and every tmux version that `scripts/harness/pins.sh`
  pins, from 3.2a up. A test picks its version.
- **The build:** `scripts/harness/build-image.sh` checks each download against
  its pinned SHA-256, and tags the image with a hash of the harness's sources.
  The first build compiles the tmux matrix, which takes a few minutes; an
  unchanged harness builds nothing. `--print-id` prints the image's ID.
- **Containers:** `crates/tntmux-harness` starts each one with fresh keys, and
  removes it when its test is done. A test can cut the connection by pausing,
  stopping, or disconnecting its container, or with `docker kill`. The JVM FFI
  proof and the device tests start their own containers.
- **Labels:** every container carries `tntmux-harness=<run id>`, from
  `TNTMUX_HARNESS_RUN_ID` or a fresh ID per process. `scripts/harness/sweep.sh
  <run id>` removes the containers that one cancelled run left, and no others.
- **The image ID:** set `TNTMUX_HARNESS_IMAGE` to an ID from `--print-id` to
  hold a run to one image.

## JVM proofs outside Gradle

`scripts/jvm/run-jvm-test.py` builds the FFI library, generates its Kotlin
bindings, compiles them with `TntmuxCoreTest.kt` using the pinned kotlinc, and
runs the test over JNA against a harness container. Without
`TNTMUX_DOCKER_HARNESS=1`, it stops after the compile, prints `SKIP`, and
exits 0.

`scripts/jvm/run-paste-faults.sh` compiles six designated faults into copies of
the bracketed-paste tracker, and checks that the shared paste-mode contract
catches each one. It needs no Android build, emulator, or Docker.

## Android host tests

Share general fakes through `:core:testing`. Keep helpers that need a module's
internal API in that module's `src/testFixtures` and enable Gradle test fixtures
there. Put host JUnit cases in `src/test` in a module selected by
`:coverageHost`. Put device cases in `:app` or `:core:keyvault` under
`src/androidTest`. The feedback checks compile both device suites. Register each
device case in `scripts/android/run-device-tests.sh` to run it in acceptance
([device tests](device-and-phone-tests.md#device-tests)). Keep shared helpers
and test fixtures free of JUnit cases.

Host tests run on the JVM with JUnit 4, and with Robolectric where they need
Android. A module opts into Robolectric, and declares the host JNI libraries its
tests load. Robolectric runs offline, from a pinned `android-all-instrumented`
jar that Gradle resolves and verifies like any other dependency. Gradle also
builds termlib's JNI library for your computer (`:termlib:hostJniLibrary`), so
host tests run the real libvterm and termlib's renderer. Tests that measure text
use Robolectric's native graphics (`@GraphicsMode(NATIVE)`); its legacy mode has
no real font metrics.

Run the tests you're working on with `scripts/dev/test.py`:

```sh
scripts/dev/test.py TerminalRenderingTest
scripts/dev/test.py 'TileSizingTest.handle*'
```

It prepares `:ffi`'s Kotlin bindings and termlib's host library, then runs only
the named tests, in whichever modules hold them, under the `coverage` build
type. It prints each class's time and any failure. After `TNTMUX_TEST_TIMEOUT`
seconds (600 by default), it saves the stuck test JVMs' stacks and stops the
run. `--profile` records the test JVM with Java Flight Recorder and prints where
its CPU went. The rest of the loop, from changed-line coverage to the pre-push
check, is in [running CI yourself](ci.md#running-them-yourself).

To run every host test, use `android/gradlew -p android :testHostDebug`, or
`scripts/android/run-coverage.sh host` for the same tests under JaCoCo.
`scripts/android/run-host-test.sh [--debug] FILTER` runs one filter on a
single-use Gradle, as the nightly does (`--debug` skips JaCoCo). Set
`TNTMUX_FRESH_HOST_TESTS=1` with a focused test script or `run-coverage.sh` to
rerun the selected test tasks. Gradle still reuses their compile inputs. Custom
keyboard seeds and program recordings are inputs to the modules that read them.
Each module's tests run in one JVM, and a test task stops after 12 minutes.

### Host test pitfalls

- **Compose roots.** Call `ComposeHostTest.onMain {}` before a Compose root
  exists (before `content {}` or before a desktop creates its `ComposeView`);
  `compose.runOnIdle` and `waitForIdle` wait 2 s each for a missing root. Find
  waits with `scripts/dev/test.py --profile`.
- **Dialogs.** `InPlaceDialogHost` renders `AppDialog` inside the activity
  window with no separate dialog window. Simulate Back or an outside tap with
  `compose.runOnIdle { dialogHost!!.requestDismiss() }`, and test text-field
  dialogs in plain `content {}`.
- **IME and window focus.** Robolectric fakes IME insets (they never hide
  automatically) and never grants window focus. Model device behavior explicitly
  with `WorkspaceComposeHostTest.keyboard(false)` and `textEditor()` input
  connection helpers.
- **Resize debouncing and fake reseeds.** `WindowSizing` debounces grid resizes
  by 250 ms (`RESIZE_DEBOUNCE_MS`), after which `FakeConnection.sizeWindow`
  replaces the snapshot and reseeds the pane screen, moving cursors. Call
  `WorkspaceComposeHostTest.settleGrid` before asserting or rewriting screen
  state, and wait on visible state or the camera rather than a single frame for
  cursor follow.
- **Stand-alone terminal engines.** Call `engine.onEmulatorPresented(emulator)`
  when a host test drives a `TerminalEngine` outside the desktop view.
- **Single-JVM test order.** JUnit 4 orders test methods by `String.hashCode`
  within each module's shared JVM. Renaming a test reorders methods and can
  expose leaked process-wide singletons.
