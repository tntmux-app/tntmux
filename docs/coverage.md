# Coverage

This doc describes how the tests' coverage is measured, and the gate that fails
a change whose tests leave too much of it uncovered. [Testing](testing.md) lists
where each kind of test lives.

JaCoCo measures every JVM host test, in the `coverage` build type, and the
pinned Rust toolchain's llvm-cov measures the Rust tests. Device tests aren't
measured. `:app:checkCoverageIsolation` checks that no coverage or Robolectric
runtime reaches the debug or release app.

## The gate

`scripts/ci/coverage_gate.py check` reads the reports and fails a change when:

- **The patch** is under 90% (`patch` in `scripts/ci/coverage-floors.json`). It
  counts as Codecov does: a Kotlin line with branches when every branch ran, any
  other line when it ran.
- **A floor** in `coverage-floors.json` is missed. The app has line and branch
  floors for its total and its critical packages (`hosts`, `keys`, and
  `sessions`). The crates have line and region floors for their total and for
  `client/`, `control/`, `hostkey/`, `keys.rs`, and `transport/`. The Rust
  floors come in two sets: `rust` for the plain tests, and `rust_harness` for
  every test.
- **A critical module matches no file:** after a move, point it at the new path.

The gate measures the whole pull request's patch against its merge base, even
when a Rust coverage phase supplies its reports from an earlier run with
matching inputs.

Lowering a floor, shrinking a critical group, or leaving code out of coverage
needs a maintainer. `coverage_gate.py propose` prints floors a point under a
measurement, for raising them by hand. To measure the app yourself, run
`scripts/android/run-coverage.sh host`. It writes the XML report to
`android/build/reports/coverage/host.xml`, and a copy with its summary to the
folder it prints.

## Kotlin and Compose coverage pitfalls

Because the patch gate counts a Kotlin line with any missed branch as uncovered,
compiler-generated branches and asynchronous timing races can cause unexpected
misses:

- **Compose lambda memoization.** Strong skipping adds `changed()` branches
  around capturing lambdas inside composables. Build callbacks in top-level
  functions or `Modifier` helpers when tests can't cover those generated
  branches.
- **Unstable `remember` keys.** Passing unstable parameters to `remember(...)`
  adds `changed()` or `changedInstance()` branches at the call site; key on a
  plain value such as an ID pair instead.
- **Inline standard library helpers.** `use {}` inlines a close-failure branch
  (prefer `try`/`finally`) and `bufferedReader()` inlines an `is BufferedReader`
  branch (prefer `reader().readText()`).
- **Unused default arguments.** An unused default parameter generates an
  uncovered `$default` branch.
- **Coroutine fast-path races.** Suspend calls on real dispatchers
  (`withContext(Dispatchers.IO)`, DataStore writes) can finish before suspending
  and flip changed-line coverage across runs. Pin timing by running the fake or
  store on the test event loop with an explicit `yield()`, or wait on Compose
  semantics.

Run `scripts/dev/changed-coverage.py` after a focused `scripts/dev/test.py` run
to inspect missed changed lines, and `scripts/dev/coverage-map.sh <Classes>` to
see what each test class covers alone.

## Rust coverage

`scripts/ci/run-rust-coverage.sh [--harness] [DIR]` runs
`scripts/ci/rust_coverage.py measure` against one instrumented build, in a
target directory of its own. `DIR` defaults to `$TNTMUX_CI_RUN_DIR/coverage`,
and the script exits when neither is set.

- **Without `--harness`:** the workspace's tests and the local tmux tests, into
  `DIR/rust-plain.json`. It needs no Docker.
- **With `--harness`:** those, then the harness tests and the JVM FFI proof,
  into `DIR/rust.json`, keeping the plain report apart. It builds and pins the
  harness image first, and removes its own containers however it ends.

It merges the profiles with the pinned toolchain's `llvm-profdata`, and exports
every crate with its `llvm-cov`, but the test crates and modules
[its exclusions](../scripts/ci/coverage-exclusions.json) list, integration
tests, and `#[cfg(test)]` modules. Any other test-only `cfg` form fails the
measurement. Stable Rust measures lines and regions, but no branches. rustc maps
none of an `#[async_trait]` method's top-level statements, so the gate lists
changed lines there for review instead of counting them. The measured build has
the `transport-russh` feature, so code built only without it isn't measured.

## termlib renderer coverage

`scripts/android/termlib-coverage.sh OUT.json` runs the host suites in their
owning modules and merges their termlib coverage. Pass one `--tests PATTERN` per
Gradle test filter. For example, select `WorkspaceCoordinatorTest` and
`DesktopLayoutTest` to run the matching workspace and desktop cases.
`scripts/android/termlib-coverage.init.gradle` records termlib's classes in
separate probe files. The report gives line and branch counts per file and
prints totals for project and upstream sources. Run it by hand for analysis. The
device test `testGlDesktopSurfaceDrawsWhatItsSoftwareReplayDraws` checks the GL
surface on the emulator, where `TerminalGlRenderer.kt` has a GL context.
