# Android build conventions

The included build owns the Android and JVM conventions and the Rust and termlib
build tasks. Its plugins use Gradle and the pinned Android and Kotlin Gradle
APIs. Keep the convention plugins in Java (`java-gradle-plugin`) rather than
Kotlin to avoid Gradle Plugin Portal dependencies and Kotlin compilation during
Gradle's own build-logic compilation. The included build and app build share the
[version catalog](../gradle/libs.versions.toml).

Choose the convention that matches the module:

- `tntmux.android-application` configures the app, including the coverage
  variant.
- `tntmux.android-library` configures an Android library's SDK and Java target.
  Apply `tntmux.coverage` to publish an owned library's host coverage.
- `tntmux.feature` configures an Android library with Compose and coverage.
  Apply `tntmux.compose` to enable Compose and align an Android library's
  AndroidX dependencies with the app. The termlib adapter applies the Compose
  compiler directly to use its own locked AndroidX versions.
- `tntmux.jvm-library` configures a Kotlin JVM library and publishes its host
  coverage.
- `tntmux.android-test` configures the minified black-box smoke test module
  (`:app:smoke`).
- `tntmux.module-layers` enforces `ARCHITECTURE.md`'s module layers on the root
  Android build.
- `tntmux.rust-library` and `tntmux.termlib-host` build the Rust FFI bindings /
  JNI libraries (`:ffi`) and termlib's host-test native library (`:termlib`).

The root build collects host coverage and lint inputs from each module's
convention declaration. The coverage plugin publishes the report inputs when the
Android or JVM plugin becomes available.

For host tests that need Android framework behavior, apply `tntmux.robolectric`
in the module's `plugins` block. Gradle prepares the pinned offline SDK for both
Android and JVM tests. JVM tests also use the installed Android SDK's stubs. Set
`sdk.dir` or `ANDROID_HOME` to the pinned SDK. The convention instruments
Robolectric sandbox classes in the coverage test task by default. Set
`robolectric.instrumentSandboxClasses` to `false` when the test suite uses
JaCoCo's ordinary probes. Use `robolectric.excludedProbePackages` for packages
covered by a separate report: `:app` reads its list from
`scripts/ci/coverage-exclusions.json`. For tests that load a native library,
apply `tntmux.host-tests` and name the library's project in `hostJni`.

Declare Maven dependencies in the version catalog and use its library aliases
directly in the `dependencies` block. Use named project paths for internal
dependencies. In Java conventions, add dependencies directly through
`project.getDependencies()` with the configuration name and
`ModuleConventions.library(project, "alias")`.

The binding gate checks registered Gradle configurations. Use project
dependencies and named source sets. Detached configurations and file
dependencies on other projects' outputs fall outside the gate.

Gradle's `:checkAllBindingConsumers` runs the ProjectBuilder tests and checks
the app build's modules. The stand-alone fixture exercises a lazily registered
Java compile classpath, inherited Java and Android API exports, and Android
main, unit-test, device-test, and fixture dependencies with configuration-cache
reuse. It uses the pinned AGP and needs the SDK, but only compiles the Java
preview. To run it from the repository root, set `ANDROID_HOME` and run `python3
scripts/dev/check-binding-fixture.py`. CI runs it when its inputs change and
during full acceptance.

Run a focused build-logic test from the repository root, for example
`android/gradlew -p android/build-logic :test --tests '*BindingConsumersTest'`.

Full acceptance runs the stand-alone JVM Robolectric fixture. It boots the
pinned API 37 sandbox offline and initializes AndroidX Test from a JVM module.
When changing the convention or its pins, run the fixture with the SDK
installed. Use `--offline` once Gradle has cached its verified artifacts.

```sh
python3 scripts/ci/jvm_robolectric.py --offline
```
