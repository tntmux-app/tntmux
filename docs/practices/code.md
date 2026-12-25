# Code

## Design

- **Keep the core pure.** Put protocol parsing and session policy in plain
  functions and state machines: bytes, commands, and the time go in, and
  commands and events come out. Keep threads, sockets, clocks, and Android in
  small adapters around them.
- **Send state down and events up.** Give each screen's state holder one
  immutable UI state, and send it events.
- **Inject through constructors.** Wire dependencies through constructors at the
  composition root, never through setters, test-only parameters, or global
  switches. The tree still has setters that wire a dependency after
  construction; don't add more.
- **Type the errors.** Below the UI, return a failure as a typed value that
  carries data. Turn it into words only in the UI. The tree still has English
  summaries in some events and errors; don't add more.
- **Register additions.** Where a kind of addition has a registry, such as the
  program plugins, add an entry there. Don't start a central switch that every
  addition has to edit. Where one already exists, such as
  `DesktopBindings.runAction`, follow CONTRIBUTING.md's recipe.
- **Keep program knowledge in plugins,** and the app code that uses them
  generic.
- **Prefer standard tools** that contributors already know, such as Gradle
  conventions, Android Lint, clippy, and rustfmt, to scripts of your own.

## Changes

- Look for an existing helper before you write one.
- Give each PR one purpose. Put moves and renames in a PR of their own.
- On the hot paths, measure before you add any per-frame, per-key, or per-line
  allocation, polling, timer, or wakeup
  ([performance and battery](../../ARCHITECTURE.md#performance-and-battery)).
- Put a timeout on every wait.
- Keep developer, policy, and release scripts compatible with macOS stock Python
  3.9, `/bin/bash` 3.2, and BSD command-line tools.

## Rust modules

Put each concern of a module in a named file such as `edits.rs`, and its unit
tests beside it in `edits_tests.rs`. Declare both from their common parent and
gate the test module with `#[cfg(test)]`. Shared test helpers go in
`fixtures_tests.rs`.

## Tests

- Test in the cheapest environment that can prove the behavior:
  1. Protocol and policy as plain functions, with no tokio, Android, JNI, or
     host
  2. Adapters against their shared contract suites
  3. Robolectric for Android behavior
  4. The emulator or a device for the platform itself
- Put a module's tests in that module when it can run them, not in `:app`.
- Test one behavior per test, and name the test for it. Assert what tells the
  new behavior from the old.
- Rename a test when its behavior changes.
- Don't wait without a bound or for a fixed real time. Wait for something
  specific to happen, with a timeout.
- Print the seed of a randomized test.
- Don't add coverage entries for renames, deletions, or new test classes; the
  gate needs none.
- Run `scripts/dev/test.py --profile` to see where a slow test spends its time,
  and `scripts/dev/coverage-map.sh` to see what each test class covers.
- See [Testing](../testing.md) for test tiers and prerequisites,
  [Rust and host tests](../rust-and-host-tests.md) for host-test helpers and
  pitfalls, and [Coverage](../coverage.md) for coverage gate details and Kotlin
  pitfalls.

## Names

- Name things in the domain's words, with one name per concept. The
  [glossary](../glossary.md) lists them.
