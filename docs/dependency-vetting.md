# Dependency vetting

This record explains how TNTmux audits every shipped dependency, generates
third-party notices, and documents non-obvious vetting notes that lockfiles
don't capture. Exact pins live in the lockfiles and pin scripts
([toolchain pins](toolchain-pins.md)), and per-upgrade diff reviews live in Git
commits and pull requests. [Dependencies](practices/dependencies.md) gives the
rules.

## The dependency audit

[dependency-audit.csv](dependency-audit.csv) lists:

- every crate in `Cargo.lock`;
- every artifact the app ships (`releaseRuntimeClasspath` and
  `coreLibraryDesugaring` in `android/app/gradle.lockfile`);
- termlib's pinned commit.

Each row records the upstream publication time (crates.io, POM `Last-Modified`,
or termlib release tag), license metadata, metadata source, and verifying pin
(`Cargo.lock` checksum, `patches/manifest.json` upstream checksum for a patched
crate, `android/gradle/verification-metadata.xml` SHA-256, or commit SHA).

**After any dependency change,** run `python3 scripts/ci/dependency_audit.py`:

- it keeps rows that still match and are complete, fetches new or changed rows,
  and drops removed ones;
- `--all` refreshes every row.

**What a fetch checks:**

- **Crates:** crates.io's checksum must match `Cargo.lock` (or the source-patch
  manifest), and the run fails on any yanked crate. For a source-patch
  replacement, it also checks the committed files and Cargo override.
- **Android artifacts:** the `.module` or `.pom` file must match its pinned
  SHA-256. Where Gradle pins only `.module`, POM license metadata relies on
  HTTPS from the repository that served the pinned file.

**`scripts/ci/test_dependency_audit.py` fails when:**

- `dependency-audit.csv` doesn't match the lockfiles;
- a row's evidence disagrees with its source;
- a submodule other than termlib isn't explicitly accounted for as non-shipping;
- an artifact's license is outside `deny.toml`'s allowlist (JNA is dual
  LGPL-2.1-or-later or Apache-2.0 and is used under Apache-2.0).

The nightly `deny` phase refreshes the crates.io index before running `cargo
deny`, so yank checks never read a stale cache. `cargo deny` checks licenses
over the complete feature graph; lockfile entries that no feature or target
enables (such as `flate2`'s optional `zlib-rs`) aren't linked.

Package metadata doesn't describe bundled C code: AWS-LC in `aws-lc-sys`, libffi
in JNA's native library, and libvterm in termlib. `THIRD_PARTY_NOTICES` does.

## Third-party notices

[THIRD_PARTY_NOTICES](../THIRD_PARTY_NOTICES) includes the license texts and
notices required for everything the app ships:

- **Crates in `libtntmux_ffi.so`:** linked crates and proc-macros generating
  code into it. `cargo-about` reads their license files, selecting from `OR`
  expressions by `deny.toml`'s allowlist (Apache-2.0 first), verified against
  `cargo tree` for the ABIs in `android/ffi/rust-library.properties`.
- **Shipped Android artifacts:** all Apache-2.0, including any bundled `NOTICE`
  files.
- **termlib:** named as modified, listing the files changed by
  `android/termlib/patches/`.
- **Bundled and non-standard notices:** AWS-LC (`aws-lc-sys`), `aws-lc-rs`
  (ISC), libvterm (`termlib`), libffi (`docs/notices/libffi-LICENSE`, copied
  from the pinned JNA release), and any crate `NOTICE` files.
- **UniFFI source location:** satisfies MPL-2.0 section 3.2 for UniFFI crates
  and generated Kotlin bindings.
- **Rust standard library:** names its license and points to the pinned Rust
  release's `COPYRIGHT-library.html`.

**After any dependency change,** once `dependency-audit.csv` is updated, run
`python3 scripts/ci/third_party_notices.py` (requires the pinned `cargo-about`).
Its fingerprint covers both its inputs and output, so
`scripts/ci/test_third_party_notices.py` fails if either drifts.

**It fails until reviewed when:**

- a crate builds native code (`cc`, `cmake`, `pkg-config`, `bindgen`, or
  `links`) and isn't listed in `NATIVE`;
- a packaged Android artifact ships a native library not listed in
  `ANDROID_NATIVE` (JNA, `graphics-path`, and `datastore-core` are reviewed);
- a crate falls back to a template license with no copyright holder outside
  `CRATE_FILES`;
- a shipped Android artifact isn't Apache-2.0;
- JNA upgrades without re-verifying `docs/notices/libffi-LICENSE`;
- termlib's `LICENSE` stops matching Apache-2.0;
- `rust-library.properties` changes build flags that affect the linked crate
  graph, or `dependency-audit.csv` is stale.

## Standing vetting notes

### Rust

- **`russh` and `ssh-key`:** host-certificate negotiation stays off and the
  handler rejects certificates (covered by regression tests). Compression
  negotiates `zlib@openssh.com`, `zlib`, or `none` through
  `flate2`/`miniz_oxide`, bounded per packet by russh's
  `MAXIMUM_DECOMPRESSED_PACKET_LEN`. RSA signing delegates to Android Keystore
  or an external `ssh-agent`, while RSA host keys verify in Rust (minimum
  1024-bit host keys; minimum 2048-bit imported user keys). `russh-util`'s
  `web-time` dependency targets WebAssembly only and is unused on Linux, macOS,
  and Android.
- **Askama derive source patch (`RUSTSEC-2026-0374`):** `askama_derive` 0.16.1
  uses a committed source patch under `patches/` that replaces unmaintained
  `basic-toml` with the locked `toml` crate while keeping UniFFI's template
  configuration feature ([dependency patches](dependency-patches.md)). Retire
  the patch once an upstream Askama release compatible with UniFFI includes the
  change.
- **UniFFI:** builds Kotlin bindings from the compiled desktop `cdylib` before
  Android compilation; covered by the scoped MPL-2.0 exception.

### JVM, Android, and test tooling

- **JNA:** artifact SHA-256 in `android/gradle/verification-metadata.xml` was
  cross-checked against Maven Central's published SHA-1, and
  `docs/notices/libffi-LICENSE` matches the pinned JNA release.
- **Robolectric, JaCoCo, and Dependency Analysis:** all run strictly in host
  test or build-analysis configurations and never enter the APK. Robolectric
  runs offline against verified Gradle caches (`robolectric.offline=true`).
  Autonomous Apps' relocated ANTLR/ASM artifacts include upstream BSD-3-Clause
  code alongside Apache-2.0/MIT POMs. JaCoCo (EPL-2.0) and JUnit (EPL-1.0/2.0)
  are isolated under the test-tooling license exception.
- **Android SDK packages:** `sdkmanager`'s repository index publishes SHA-1
  hashes; each pinned SDK zip's SHA-1 was verified against Google's index before
  pinning its SHA-256 in `scripts/toolchain/pins.py`.

### termlib

`connectbot/termlib` is pinned to release `0.3.15` (libvterm revision `847`),
verified from its release tag date rather than its committer date. Upstream
borrows JNI callbacks per call instead of global references, provides an
explicit `close()`, and keeps inline images off by default. Every upgrade is
reviewed with `scripts/android/termlib-queue.py` and verified under sanitizers
with `scripts/android/libvterm-compare.py` ([termlib](termlib.md)).
