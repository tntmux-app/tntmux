# Releasing the Android app

TNTmux ships a signed APK through GitHub releases, signed with a self-managed
key
([devices and distribution](behavior/storage-and-hosts.md#devices-and-distribution)).
The key never comes to the machine that builds the APK. That machine drafts the
release unsigned, and the maintainer's Mac, which holds the key, signs it.

## The release key

The key lives on the maintainer's Mac, in `~/.local/share/tntmux/release-key/`,
a private directory that holds:

- `release.jks`: a PKCS12 keystore with the key under the alias `tntmux`
  (`CN=TNTmux`, RSA 4096);
- `password`: the keystore's random password, which the key shares.

Neither file is ever committed.

The certificate's SHA-256 fingerprint is:

```
B6:35:6D:E1:49:A4:6E:C9:1C:D7:06:A8:AB:0E:C5:6F:A5:C3:78:07:8B:52:30:71:5E:0D:FE:72:D6:C2:93:A8
```

`sign-release.py` signs only with the key that this fingerprint names, so keep
the fingerprint alone on its line.

- **Back it up.** Copy the directory to two places off the Mac. Every later
  release must be signed by this key to install over an earlier one. If the key
  is lost, users must uninstall the app, and lose its data, to take a newer
  build.
- **Keep it private.** Anyone who holds the key and its password can sign an
  update that installs over TNTmux. If it leaks, stop releasing with it, and say
  so in the next release.
- **A fork that releases its own builds** makes its own key of the same shape
  (`keytool -genkeypair -storetype PKCS12 -alias tntmux -keyalg RSA -keysize
  4096`), and records its fingerprint here.

## Versions

- **The version name** is `version.properties`' `versionName`, the next
  release's version. A release's pull request raises it.
- **The version code** is the number of commits in main's history at the built
  commit, plus 1000. A later commit always has a higher code, so each release
  upgrades the last. The 1000 keeps the codes above those of builds made before
  this repository's history began.
- **Development builds** read `developmentVersionCode` and
  `developmentVersionName` from `version.properties`. The values are 1 and
  0.0.1.

`scripts/android/version.sh` computes both, for `build-apk.py` and
`draft-release.py`.

## Making a release

**On a development machine,** which never holds the key:

1. Update `CHANGELOG.md` (date the release heading and keep an empty `##
   [Unreleased]` section above it) and raise `versionName` in
   `version.properties` on `main`. Check out a commit on `origin/main`'s
   first-parent history (main's own commits), with a clean tree. Distribution
   builds refuse other commits: a branch's commit count could take a version
   code that main hasn't reached, and block later releases.
2. Write the release notes as Markdown, in a file outside the tree, since the
   build needs a clean tree. Say what changed for users, and anything to do
   before upgrading.
3. Set `TNTMUX_SENTRY_DSN` in the environment if this release should enable
   opt-in Sentry crash reporting (unconfigured builds omit crash-upload UI and
   send nothing externally). Then run `scripts/android/draft-release.py
   NOTES.md` (add `--upload-sentry` to upload the native debug symbols to Sentry
   right after creating the draft, or upload them later with
   `scripts/android/upload-sentry-symbols.py vX.Y.Z`).
   - **It builds** with `scripts/android/build-apk.py --distribution`, which
     builds the release variant unsigned, and prints its version and SHA-256.
   - **It makes a draft release** `vX.Y.Z` on that commit, which holds:
     - the APK, as `tntmux-X.Y.Z-unsigned.apk`;
     - `THIRD_PARTY_NOTICES` beside it, as `THIRD_PARTY_NOTICES.txt`;
     - R8's mapping for the build, as `tntmux-X.Y.Z-mapping.txt`
       ([Reading a stack trace](#reading-a-stack-trace));
     - native debug symbols for the build, as
       `tntmux-X.Y.Z-native-debug-symbols.zip`
       ([Reading a stack trace](#reading-a-stack-trace)).
   - **Its notes end with a trailer** that gives the unsigned APK's SHA-256, its
     version code, and the commit.
   - **It refuses to start** when the release exists already, or when the
     notices aren't current.

4. Send the maintainer the SHA-256 that `draft-release.py` printed, through
   another channel than the draft.

**On the maintainer's Mac:**

5. Update the Mac's checkout of this repository. Read what changed in
   `scripts/android/sign-release.py` and `scripts/toolchain/pins.py` since the
   last release you signed, for example with `git log -p vA.B.C.. --
   scripts/android/sign-release.py scripts/toolchain/pins.py`. The script runs
   beside the key, so they're the code that could reach it.
6. Run `scripts/android/sign-release.py vX.Y.Z`. It:
   1. checks the key against the fingerprint in
      [The release key](#the-release-key);
   2. downloads the unsigned APK, and checks it against the trailer's SHA-256;
   3. shows that SHA-256, asks, then signs the APK with apksigner, and checks
      that the key is its one signer;
   4. uploads it as `tntmux-X.Y.Z.apk`;
   5. rewrites the trailer to give its SHA-256 and the certificate's;
   6. deletes the unsigned APK.

   Before you answer, check that the SHA-256 it shows is the one you were sent.
   The draft's trailer, which the script checks against, is only as trustworthy
   as everyone who can edit the draft. If the script stops partway, run it again
   to finish. `--dry-run` goes as far as the signer check, and changes nothing
   on GitHub.
7. Review the draft on GitHub, and publish it. Nothing is public until then.

`build-apk.py --distribution` on its own builds the same unsigned APK without a
release, and prints its version, its SHA-256, and its path. The script passes
the name from `version.properties` and the commit-derived code together to the
release variant, and inherits `TNTMUX_SENTRY_DSN` from the environment when set
(direct Gradle invocations also accept `-PtntmuxSentryDsn=<dsn>`).

## The signing Mac

- **A Mac with Apple silicon,** with macOS's own bash, python3 (Python 3.9 from
  Xcode Command Line Tools), curl, tar, and unzip, and a checkout of this
  repository.
- **Pinned tools.** `sign-release.py` installs its tools itself, in
  `~/.cache/tntmux/signing-tools`:
  - Temurin's JDK;
  - gh;
  - apksigner's jar, from the Android build-tools zip.

  Each comes from `scripts/toolchain/pins.py`, checked by SHA-256
  ([toolchain pins](toolchain-pins.md#a-machine-with-none-of-these)).
  `sign-release.py --tools` installs them ahead of a release, and says whether
  gh is signed in.
- **gh signed in with release rights.** Run the pinned gh's `auth login` (whose
  path the script prints) using an account or token that can write the
  repository's contents (releases are contents). gh keeps the token in the macOS
  keychain.
- **The key,** in `~/.local/share/tntmux/release-key/`. Set
  `TNTMUX_RELEASE_KEY_DIR` to use another directory.

## Installing

- **Over an earlier release:** install the new APK. Hosts, saved passwords and
  tokens, tiles, and settings stay.
- **Over a development build:** uninstall the development build first. Builds
  from `build-apk.py` and `build-apk.py --release` are signed with the build
  machine's debug key, so Android refuses to install a release over them, and
  the reverse. A development build, at versionCode 1, is refused as a downgrade
  first. Uninstalling removes the app's data, so note your hosts first; tmux
  sessions on the hosts are untouched.

To check an APK's signer, run `apksigner verify --print-certs tntmux-X.Y.Z.apk`.
Its `certificate SHA-256 digest` must equal the fingerprint in
[The release key](#the-release-key): the same hex, without the colons.

## Reading a stack trace

R8 shrinks and optimizes the release build. It keeps class and method names, but
it renumbers lines, and a trace names each source file by the mapping's id. To
read a Kotlin or Java release trace with its files and lines, run the SDK's
retrace (`cmdline-tools/<version>/bin/retrace`) with the release's
`tntmux-X.Y.Z-mapping.txt`: `retrace tntmux-X.Y.Z-mapping.txt trace.txt`.

AGP strips the release APK's native libraries (`libtntmux_ffi.so`,
`libjni_cb_term.so`, and `libtntmux_gl.so`) and archives their debug symbols in
`tntmux-X.Y.Z-native-debug-symbols.zip`. To symbolize a native crash report with
the NDK's `ndk-stack`, copy or link the archive as `native-debug-symbols.zip`
(the filename `ndk-stack` recognizes for `.so.dbg` lookup), or unzip it and pass
an address directly to `llvm-symbolizer`:

```sh
cp tntmux-X.Y.Z-native-debug-symbols.zip native-debug-symbols.zip
ndk-stack -sym native-debug-symbols.zip -dump crash-report.txt
unzip tntmux-X.Y.Z-native-debug-symbols.zip -d symbols/
llvm-symbolizer -e symbols/arm64-v8a/libtntmux_ffi.so.dbg 0x4a1bc
```

If the release was built with `TNTMUX_SENTRY_DSN`, upload
`tntmux-X.Y.Z-native-debug-symbols.zip` to Sentry with
`scripts/android/upload-sentry-symbols.py` so uploaded native crashes symbolize
automatically via ELF build ID:

```sh
scripts/android/upload-sentry-symbols.py --dry-run vX.Y.Z
scripts/android/upload-sentry-symbols.py vX.Y.Z
scripts/android/upload-sentry-symbols.py --file path/to/tntmux-X.Y.Z-native-debug-symbols.zip
```

The script downloads the symbols archive from the draft or published release
with `gh` (or reads a local archive with `--file`), validates every expected
`ABI` and `.so.dbg` entry against `android/ffi/rust-library.properties`, checks
authentication via `sentry-cli info`, and runs `sentry-cli debug-files upload`
(`--no-upload` for `--dry-run`, `--wait` for live uploads). Configure
`sentry-cli` with `SENTRY_AUTH_TOKEN` (or `sentry-cli login` / `~/.sentryclirc`)
and pass `--org` and `--project` or set `SENTRY_ORG` and `SENTRY_PROJECT` (or
defaults in `~/.sentryclirc`). You can also pass `--upload-sentry` to
`scripts/android/draft-release.py` to upload symbols immediately after drafting.
Keep `tntmux-X.Y.Z-mapping.txt` for offline `retrace` (the release build already
keeps Kotlin and Java class and method names via `-dontobfuscate`).
