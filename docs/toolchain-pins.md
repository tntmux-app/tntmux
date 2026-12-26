# Toolchain and dependency pins

Every toolchain and dependency has an exact pin and an integrity check. Each
version stays public upstream for at least three days before TNTmux adopts it,
unless a fix for a security advisory takes the exception.
[Dependencies](practices/dependencies.md) gives the rules.

Exact versions live in the build and lockfiles rather than repeated tables here:

- **Rust crates and compiler:** `rust-toolchain.toml`, `Cargo.toml`, and
  `Cargo.lock`.
- **Android, JVM, Gradle, and test libraries:**
  [the version catalog](../android/gradle/libs.versions.toml),
  `android/gradle/wrapper/gradle-wrapper.properties`, per-project
  `gradle.lockfile` files, and `android/gradle/verification-metadata.xml`.
- **Shipped dependency audit and publication dates:**
  [dependency-audit.csv](dependency-audit.csv).
- **CI, linter, formatter, SDK, and macOS release tools:**
  `scripts/toolchain/pins.py`, `scripts/android/pins.sh`,
  `scripts/harness/pins.sh`, and `scripts/jvm/pins.sh`.
- **Source-integrated submodules:** `third_party/termlib.metadata.json`.

The [vetting record](dependency-vetting.md) explains the dependency audit,
third-party notices, and non-obvious vetting notes. [termlib](termlib.md) covers
the terminal library's upstream behavior, patches, and upgrade procedure.

## Rust

- **Exact pins and locking:** direct crate constraints in `Cargo.toml` are exact
  (`=x.y.z`), `Cargo.lock` records each registry artifact's SHA-256, and every
  build, test, and `cargo-deny` run uses `--locked`. Transitive crates stay at
  the compatible releases in `Cargo.lock`; an upgrade doesn't raise them just to
  be newest.
- **Compiler and components:** `rust-toolchain.toml` pins the Rust compiler,
  matching `workspace.package.rust-version`, with `rustfmt`, `clippy`, both
  Android targets, and `llvm-tools` verified against Rust's channel manifest.
- **Rust coverage:** `scripts/ci/rust_coverage.py` uses `llvm-tools` from the
  same toolchain (Apache-2.0 with LLVM exceptions; analysis tooling that never
  ships). Its line and region counts aren't branch coverage;
  `scripts/ci/probe_rust_coverage.py` probes what it reports.
- **Cargo command-line tools:** `cargo-ndk`, `cargo-deny`, and `cargo-about`
  install with `cargo install --locked` at the exact versions in
  `scripts/toolchain/pins.py`.
- **Scoped license exception:** the UniFFI bindings crate uses MPL-2.0 under the
  bindings-tooling exception ([licenses](practices/dependencies.md#licenses)).

## JVM and Android

Two integrity layers fail closed:

1. **Gradle wrapper and standalone tools:** `android/gradlew` uses the pinned
   HTTPS URL and `distributionSha256Sum` in
   `android/gradle/wrapper/gradle-wrapper.properties`, and verifies that
   `distributionPath` and `zipStorePath` include that checksum before running.
   `android/settings.gradle.kts` enforces the same rule for Android Studio.
   `scripts/android/pins.sh` pins the wrapper launchers, cache check, JAR, and
   properties by SHA-256, and `scripts/jvm/pins.sh` pins the standalone FFI
   proof's Kotlin compiler and JNA archives by SHA-256.
2. **Artifacts and plugins:** resolution from Google Maven and Maven Central
   uses committed per-project `gradle.lockfile` files and
   `android/gradle/verification-metadata.xml` (SHA-256). Normal builds never
   pass `--write-*` flags.

When you update `distributionSha256Sum`, update both cache paths and refresh the
wrapper file hashes in `scripts/android/pins.sh` in the same change. Run
`android/gradlew --version` from the repository root before syncing in Android
Studio so the wrapper verifies the distribution first.

- **Compatibility choices:** `targetSdk`, `minSdk`, `applicationId`
  (`com.tntmux` for releases, `com.tntmux.dev` for local development builds),
  and the API 36 device-test runtime fixture are compatibility choices, not
  library dependencies.
- **Formatting build:** root `build.gradle.kts` runs Spotless and ktfmt in an
  isolated build with its own buildscript lock and verification metadata.
- **JNA and JUnit Platform:** JNA is dual LGPL-2.1/Apache-2.0 and is used under
  Apache-2.0. JUnit Platform (EPL-2.0, test-only exception) appears only in
  AGP's `unified-test-platform-gradle-work-action` configuration, never on the
  app classpath.
- **SDK packages and emulators:** `scripts/toolchain/pins.py` pins the Android
  NDK, CMake, build-tools, platform-tools, compile platform, command-line tools,
  emulator, and API 36 / API 37 system images by Google zip URL and SHA-256.
  `run-device-tests.sh` refuses mismatched emulator or image revisions, and
  `gboard-trace.py live` refuses mismatched Gboard builds.

### Updating the Gradle catalog

Update every affected build's locks—including standalone builds and gate
fixtures that import
[the version catalog](../android/gradle/libs.versions.toml)—and refresh
`android/gradle/verification-metadata.xml`. Check strict resolution in each
affected build.

### Robolectric and host tests

Host tests run Compose semantics and callback contracts on Robolectric at API 37
without an emulator (`targetSdk` and `minSdk` stay unchanged; window, focus, and
IME contracts still need device tests).

- **Offline and verified:** Gradle locks and SHA-256 verification cover both the
  test graph and the `robolectricSdk` configuration. The test runner sets
  `robolectric.offline=true` and reads only that verified directory so
  Robolectric can't download an unverified SDK jar.
- **No test activity:** no manifest declares an extra test activity;
  Robolectric's `ActivityController` and Compose's empty rule own the host
  Activity.
- **Nothing ships:** no test dependency enters an APK, and none is GPL or AGPL
  (JUnit uses EPL-1.0, ICU4J uses Unicode-3.0, and `javax.annotation-api` is
  used under CDDL in tests only).

Update host-test locks with `resolveHostTestDependencies`. Because AGP adds the
JaCoCo coverage agent to `coverageRuntimeClasspath` only under
`-PtntmuxCoverage=true`, always resolve the debug graph first and then finish
with the coverage graph:

```sh
android/gradlew -p android --write-locks --write-verification-metadata sha256 :app:resolveHostTestDependencies
android/gradlew -p android -PtntmuxCoverage=true --write-locks --write-verification-metadata sha256 :app:resolveHostTestDependencies
```

Run `scripts/check-repo-policy.py` afterwards: it rejects a coverage lock
missing the coverage agent before Gradle runs.

### Dependency analysis, JaCoCo, and Renovate

- **Dependency analysis:** the Autonomous Apps `buildHealth` plugin checks
  unused, mis-scoped, and undeclared dependencies across Android coverage
  variants, JVM modules, and `:core:testing`'s `coverage` build type. Run the
  standalone canary with `python3
  scripts/dev/check-dependency-analysis-fixture.py`.
- **JaCoCo:** this EPL-2.0 test and analysis tool is pinned in
  `libs.versions.toml` and locked per project. `scripts/ci/policy.py`,
  `:app:checkCoverageIsolation`, and `policy.py --apk` verify that no ordinary
  APK carries JaCoCo. Never publish the coverage variant as an app release.
- **Renovate:** the **Dependency updates** workflow runs the upstream Renovate
  container image pinned by digest (AGPL-3.0-only; stays on the runner and never
  ships) using `actions/create-github-app-token` pinned by commit SHA.

## Source-integrated submodules

`third_party/termlib` (`connectbot/termlib`, Apache-2.0, with bundled libvterm
under MIT) is pinned at the commit recorded in
`third_party/termlib.metadata.json`. TNTmux builds termlib from source with its
own pinned Gradle build, compiling only its Kotlin, resources, and C++ without
running upstream's Gradle scripts, wrapper, or plugins. See
[termlib](termlib.md) and the [vetting record](dependency-vetting.md#termlib).

## A machine with none of these

`scripts/toolchain/install.py` installs every pinned Linux x86-64 build, lint,
format, and test tool from `scripts/toolchain/pins.py` by URL and SHA-256
(Temurin JDK, rustup, Cargo tools, Android SDK/emulator zips, ShellCheck,
zizmor, Vale, reviewdog, ast-grep, lychee, Ruff, shfmt, dprint +
`dprint-plugin-markdown`, static `tmux`, and `gitleaks`).

- **GPL build tools:** the Temurin JDK (GPLv2 with Classpath Exception) and
  ShellCheck (GPL-3.0) are downloaded unmodified from upstream and run only as
  build/lint tools; neither is modified, vendored, or shipped
  ([licenses](practices/dependencies.md#licenses)).
- **SDK `package.xml` without `sdkmanager`:** `install.py` unpacks Google's
  exact SDK zips and writes each package's `package.xml` from
  `scripts/toolchain/sdk/`. It never invokes `sdkmanager`, which in
  cmdline-tools 23.0 self-updates to an unpinned tool.
  `android.builder.sdkDownload=false` (`android/gradle.properties`) keeps AGP
  from downloading missing packages on its own.
- **Installer checks:** each archive's paths stay inside its pinned root, each
  tool resolves inside the install root at its pinned version, and each SDK
  package's `source.properties` matches its pin.
- **Signing Mac tools:** `scripts/android/sign-release.py` installs macOS Apple
  silicon Temurin JDK, `gh`, and `apksigner` (from the pinned build-tools zip)
  using `scripts/toolchain/pins.py` and refuses other platforms
  ([releasing](releasing.md#the-signing-mac)).

## Building

On Linux x86-64 and Apple silicon macOS, Gradle and CMake use Git and Python 3.9
or newer (`python3`) to prepare termlib's patched sources. After installing the
tools, open `android/` in Android Studio or run `android/gradlew -p android
:app:assembleDebug` from the repository root. Studio's Run builds the Rust
library for the connected device's ABI only; a release build, or a build without
a device, builds both ABIs.

- **Linux:** install Git and Python 3, then install the pinned tools:

  ```sh
  env=$(scripts/toolchain/install.py --env jdk rust cargo-ndk sdk) && eval "$env"
  ```

- **macOS:** `scripts/toolchain/pins.py` pins only Linux build tools (installed
  by `scripts/toolchain/install.py`) and the signing Mac's release tools
  (installed by `scripts/android/sign-release.py`). For development on Apple
  silicon macOS, install the standard tools at the versions pinned in
  `rust-toolchain.toml`, `android/gradle/libs.versions.toml`, and
  `scripts/toolchain/pins.py`:
  - Xcode command-line tools (`xcode-select --install`) for Git, `python3`, and
    Clang (which builds termlib's host-test library);
  - JDK 21 as `JAVA_HOME` or Android Studio's Gradle JDK;
  - the pinned Android SDK packages (`platforms`, `build-tools`, `ndk`, `cmake`,
    and `platform-tools`), with `sdk.dir` in `android/local.properties` or
    `ANDROID_HOME`;
  - `rustup` from `static.rust-lang.org`'s `rustup-init` verified against its
    published `.sha256` (never `curl | sh`), then `rustup toolchain install` in
    the checkout to install `rust-toolchain.toml` with both Android targets;
  - `cargo-ndk` at the version in `scripts/toolchain/pins.py` with `cargo
    install --locked`.

`scripts/dev/check.py` and `scripts/dev/test.py` run on macOS's bash 3.2 and
Python 3.9. There, `check.py` skips linters it lacks, and fixtures skip tests
that require Linux or Python 3.11's `tomllib`. CI runs them all.

## CI and the harness

- **GitHub Actions:** `.github/workflows/*.yml` pins every action by full commit
  SHA (enforced by zizmor).
- **Docker harness:** `scripts/harness/pins.sh` pins the Debian base image by
  digest and every tmux release tarball by SHA-256 (`scripts/harness/Dockerfile`
  installs `libevent-dev`, `libncurses-dev`, and pinned `vim-tiny` packages from
  Debian bookworm).
