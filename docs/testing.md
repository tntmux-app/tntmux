# Testing

To choose where a new test goes, follow
[the rules for tests](practices/code.md#tests). [CI](ci.md) says which tests CI
runs for a change, and when.

## Where tests live

| Kind                                 | Where                                                                                                                             | Needs                                                 |
| ------------------------------------ | --------------------------------------------------------------------------------------------------------------------------------- | ----------------------------------------------------- |
| Rust unit tests                      | `#[cfg(test)]` modules and `*_tests.rs` files in `crates/*/src/`                                                                  | the build                                             |
| Rust integration tests               | `crates/*/tests/`, one target per file                                                                                            | the build; some need Docker, tmux, or a live host     |
| Scripted transport and tmux fixtures | `crates/tntmux-testkit`                                                                                                           | the build                                             |
| Docker harness                       | `crates/tntmux-harness` and `scripts/harness/`                                                                                    | Docker                                                |
| JVM FFI proof                        | `crates/tntmux-ffi/tests/jvm/`                                                                                                    | a JDK; Docker for its runtime half                    |
| Android host tests                   | `src/test/` in modules selected by `:coverageHost`. Shared fixtures live in `:core:testing`.                                      | a JDK and the Android SDK                             |
| Device tests                         | `src/androidTest/` in `:app`, `:core:keyvault`, and `:core:secrets`                                                               | the emulator or a phone, and Docker for harness cases |
| Phone proofs and soak                | `scripts/energy/bench.py`                                                                                                         | a phone and an SSH host with tmux                     |
| Tooling tests                        | `scripts/ci/test_*.py`, `scripts/test-repo-policy.py`, `scripts/android/test-emulator-*.py`, `scripts/jvm/test-compiler-cache.sh` | Python 3 and bash                                     |

A module's host tests use its package. Most focused UI tests run in their
feature modules using shared test fixtures from `:core:testing`. The app tests
composition and lifecycle, terminal engine behavior, and GL rendering. It also
exercises the host editor's key-picker wiring, and About's packaged assets,
version, and diagnostics. The feature modules test host editing, key import,
host-key dialogs, and About's presentation. The renderer's core and scene suites
run on the JVM, and the terminal integration cases use native termlib.
Golden-file tests in `:core:model` and `:core:data` check stored JSON byte for
byte against `src/test/resources/`. [The keyboard doc](keyboard.md#tests)
describes the keyboard's tests, and the test tiers of
[program plugins](writing-program-plugins.md#test-tiers) describe the replay of
recorded program screens in `:programs`.

## Running each kind

- [Rust and host tests](rust-and-host-tests.md): the Rust workspace's tests and
  their ignored kinds, the Docker harness, the JVM proofs outside Gradle, and
  the Android host tests.
- [Device tests, phone proofs, and soak](device-and-phone-tests.md): the
  instrumented tests on the emulator or a phone and their single proofs, the
  Keystore and recovery proofs on a real phone, and the hour-long soak.
- [Coverage](coverage.md): what JaCoCo and llvm-cov measure, and the gate that
  fails a change on its changed lines or a floor.

## Nightly and release runs

[Full acceptance](ci.md#full-acceptance-acceptanceyml) runs every phase each
night, and the [live Gboard run](ci.md#live-gboard-gboard-liveyml) runs each
night after it. These run only by hand: the
[single device proofs](device-and-phone-tests.md#single-proofs) other than the
Keystore suites, the [phone proofs](device-and-phone-tests.md#phone-proofs), the
[soak](device-and-phone-tests.md#soak), the
[live Rust tests](rust-and-host-tests.md#ignored-tests),
[termlib renderer coverage](coverage.md#termlib-renderer-coverage), and the
smoke test.

A release has no test run of its own. `scripts/android/draft-release.py` builds
only a commit on `main`'s first-parent history, which `ci.yml` checked when it
was pushed, and refuses to start when `THIRD_PARTY_NOTICES` isn't current
([releasing](releasing.md)). Before a release, and when you change transport
behavior, run the smoke test, `scripts/smoke-exec.py -c <host>`, against a real
host. It drives a tmux control client over a plain SSH exec channel: it sends a
key, sees `%output`, and sees a clean `%exit`.
