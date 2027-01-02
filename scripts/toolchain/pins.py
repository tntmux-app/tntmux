"""Pinned toolchains a machine with none of them needs (docs/practices/dependencies.md).

Imported, not executed. `scripts/toolchain/install.py` installs them, and
`scripts/check-repo-policy.py` validates every record. CI's hosted runners, and
anyone building from source, install them from here. The wrapper pins Gradle's
own distribution.

Archives: an https URL and its SHA-256, checked before use; the file it's cached
as; the single top-level directory it unpacks (`.` when it has none) and its
path under the toolchain root; and the version `install.py` checks it reports.
The Android SDK packages are Google's own zips, by URL: `sdkmanager`'s index
lists only the newest revision of some (platform 37.2 r1 and emulator 37.2.12
have left it), and records only SHA-1 hashes. Every SHA-1 was checked against
Google's index, the two that have left it against a saved copy of the index they
were installed from, before its SHA-256 was recorded here. `install.py` writes
each SDK package's `package.xml` from `scripts/toolchain/sdk/`, whose path and
revision the policy check holds to these pins; it never runs `sdkmanager`, whose
launcher fetches Google's newest command-line tool.

Crates: an exact version, built by `cargo install --locked`, which checks
crates.io's checksums. The Rust toolchain is `rust-toolchain.toml`'s, installed
by `rustup`, which checks every component against its channel manifest's
SHA-256.
"""

# Vetting (2026-11-05):
# - Temurin 21.0.12.1+1: from Eclipse Adoptium, GPLv2 with the Classpath
#   Exception; a build tool, never shipped. Published 2026-08-19. SHA-256 from
#   Adoptium's API and the release's sha256.txt.
# - ShellCheck 0.11.0: koalaman/shellcheck, GPL-3.0; CI's linter, downloaded
#   unmodified from upstream and run, never vendored, and never conveyed
#   (docs/practices/dependencies.md). Published 2025-08-04; SHA-256 from the
#   release asset's digest.
# - rustup-init 1.29.2: the Rust project, MIT/Apache-2.0. Published 2026-10-21
#   (1.29.3, of 2026-11-03, was inside the cooling-off period); SHA-256 from its
#   published .sha256.
# - Android SDK packages: from Google, under the Android SDK license; build and
#   test tools. The app ships only what AGP packages from them. Each is the
#   revision docs/toolchain-pins.md records. Some carry GPL parts, used as
#   docs/practices/dependencies.md allows: run from Google's unmodified zips and
#   never conveyed (the NDK's GNU make, GPL-3.0; the emulator's QEMU, GPL-2.0;
#   the system image's Linux kernel, GPL-2.0).
# - The API 37 Google APIs x86_64 system image (system-image-37): Android 17,
#   the first that imports Ed25519 keys into the Keystore, for the cases that
#   need it. Google's index lists it as revision 8 (x86_64-37.0_r08.zip),
#   published 2026-10-21, and its own source.properties records revision 7. It
#   needs emulator 37.2.11 or later. SHA-1 checked against Google's index before
#   its SHA-256 was recorded.
# - cargo-ndk 4.1.2 and cargo-deny 0.20.2: the versions docs/toolchain-pins.md
#   records.
# - Vale 3.28.1: vale-cli/vale, MIT; the prose linter, run on the tree, never
#   shipped. Published 2026-11-19; SHA-256 from the release's checksums file and
#   the asset's digest. Its tree-sitter grammars (WebAssembly, from the same
#   release) let it read comments by parsing code: `vale sync` would fetch them
#   unpinned, so each is pinned here, by the asset's digest, which the release's
#   checksums file doesn't list.
# - reviewdog 0.21.3: reviewdog/reviewdog, MIT; filters linters' findings to
#   the lines a change adds. Published 2026-11-07; SHA-256 from the release's
#   checksums file and the asset's digest.
# - ast-grep 0.51.3: ast-grep/ast-grep, MIT; finds code by its syntax tree
#   (sgconfig.yml's rules). Published 2026-11-16; SHA-256 from the asset's
#   digest (the release has no checksums file).
# - lychee 0.24.2: lycheeverse/lychee, MIT OR Apache-2.0; checks Markdown links
#   offline (lychee.toml). Published 2026-05-01; the static musl build, by the
#   SHA-256 its .sha256 asset and the asset's digest give.
# - Ruff 0.17.6: astral-sh/ruff, MIT; formats Python at 80 columns (ruff.toml).
#   Published 2026-11-19; SHA-256 from the release's .sha256 asset and the
#   asset's digest.
# - shfmt v3.14.1: mvdan/sh, BSD-3-Clause; formats shell scripts with Google's
#   Shell Style Guide flags (-i 2 -ci -bn). Published 2026-09-06 (v3.15.0, of
#   2026-12-01, was inside the cooling-off period); SHA-256 from the release
#   asset's digest.
# - dprint 0.65.0 and dprint-plugin-markdown 0.29.0: dprint/dprint and
#   dprint/dprint-plugin-markdown, MIT; format Markdown at 80 columns
#   (`dprint.json`) with the pinned local WebAssembly plugin and no runtime
#   network access. Published 2026-11-16 and 2026-11-06 (`0.66.0`/`0.66.1` of
#   2026-12-01 and `0.29.1` of 2026-11-30 were inside the cooling-off period);
#   SHA-256 from `SHASUMS256.txt` and each release asset's digest.
# - tmux 3.6b: tmux/tmux-builds, ISC; static musl Linux x86_64 binary for the
#   local-tmux Rust test suites on hosted CI runners, never shipped. Published
#   2026-05-20; SHA-256 from the release asset's digest. (3.7c changed
#   `pane_title` backslash escaping and 3.8 switched non-control
#   `#{window_layout}` to JSON; the Docker harness still tests 3.8 control
#   mode.)
# - gitleaks 8.30.1: gitleaks/gitleaks, MIT; scans git trees for leaked
#   secrets on demand, never shipped. Published 2026-03-21; SHA-256 from
#   `gitleaks_8.30.1_checksums.txt` and the release asset's digest.
# - For the signing Mac (`scripts/android/sign-release.py`; macOS on Apple
#   silicon only), with apksigner's jar from the pinned build-tools zip:
#   - Temurin 21.0.12.1+1 for macOS aarch64 (jdk-mac): the Linux pin's release,
#     vetted with the Temurin entry. SHA-256 from Adoptium's API and the
#     release's sha256.txt.
#   - gh 2.103.3 (gh-mac): from GitHub's cli/cli, MIT; a release tool, never
#     shipped. Published 2026-10-26; SHA-256 from the release's checksums file
#     and the asset's digest.

from pathlib import Path
import re

_ROOT = Path(__file__).resolve().parents[2]
_GOOGLE = "https://dl.google.com/android/repository"


def catalog_version(alias, root=None):
    """Reads one exact version from the Gradle catalog's `[versions]` table."""
    catalog = (
        Path(root) if root is not None else _ROOT
    ) / "android/gradle/libs.versions.toml"
    in_versions = False
    found = []
    for line in catalog.read_text(encoding="utf-8").splitlines():
        if re.match(r"^\s*\[", line):
            in_versions = bool(re.match(r"^\s*\[versions\]\s*(#.*)?$", line))
            continue
        if not in_versions or "=" not in line:
            continue
        key, _, rest = line.partition("=")
        if key.strip() != alias:
            continue
        match = re.match(r'^\s*"([0-9]+(?:\.[0-9]+)*)"\s*(#.*)?$', rest)
        if not match:
            raise ValueError(
                f"{catalog}: [versions] must pin {alias} to one exact version"
            )
        found.append(match.group(1))
    pattern = (
        r"^[0-9]+$"
        if alias in ("android-compile-sdk", "android-compile-sdk-minor")
        else r"^[0-9]+\.[0-9]+\.[0-9]+$"
    )
    if len(found) != 1 or not re.match(pattern, found[0]):
        raise ValueError(
            f"{catalog}: [versions] must pin {alias} to one exact version"
        )
    return found[0]


SDK_BUILD_TOOLS = catalog_version("android-build-tools")
SDK_CMAKE = catalog_version("android-cmake")
SDK_NDK = catalog_version("android-ndk")
SDK_COMPILE = catalog_version("android-compile-sdk")
SDK_COMPILE_MINOR = catalog_version("android-compile-sdk-minor")
SDK_PLATFORM = f"{SDK_COMPILE}.{SDK_COMPILE_MINOR}"

# The languages whose comments Vale reads, each a grammar archive
# (`vale-grammar-<language>`).
VALE_GRAMMARS = ("c", "java", "kotlin", "python", "rust")

ARCHIVES = (
    "jdk",
    "shellcheck",
    "zizmor",
    "vale",
    "vale-grammar-c",
    "vale-grammar-java",
    "vale-grammar-kotlin",
    "vale-grammar-python",
    "vale-grammar-rust",
    "reviewdog",
    "ast-grep",
    "lychee",
    "ruff",
    "shfmt",
    "dprint",
    "dprint-plugin-markdown",
    "tmux",
    "gitleaks",
    "rustup-init",
    "rustup-init-mac",
    "cmdline-tools",
    "platform-tools",
    "build-tools",
    "platform",
    "ndk",
    "cmake",
    "emulator",
    "system-image",
    "system-image-37",
    "jdk-mac",
    "gh-mac",
)

# Single-file downloads `install.py` places directly under the toolchain root
# without unpacking an archive.
RAW_FILES = ("shfmt", "dprint-plugin-markdown")

# The archives `install.py` or `sign-release.py` unpacks (`rustup-init` is run
# instead, and `RAW_FILES` are installed directly): each has a top-level
# directory and a path.
UNPACKED = tuple(
    name
    for name in ARCHIVES
    if name not in ("rustup-init", "rustup-init-mac", *RAW_FILES)
)

# `install.py`'s sdk and emulator sets.
SDK_MINIMAL = (
    "cmdline-tools",
    "platform-tools",
    "build-tools",
    "platform",
)
SDK_NATIVE = (
    "ndk",
    "cmake",
)
SDK = SDK_MINIMAL + SDK_NATIVE
EMULATOR_36 = ("emulator", "system-image")
EMULATOR_37 = ("emulator", "system-image-37")
EMULATOR = tuple(dict.fromkeys((*EMULATOR_36, *EMULATOR_37)))

CRATES = {
    "cargo-ndk": "4.1.2",
    "cargo-deny": "0.20.2",
    "cargo-about": "0.9.3",
}

RUST_TARGETS = ("aarch64-linux-android", "x86_64-linux-android")

_VALE_GRAMMAR_SHA256 = {
    "c": "d79b2c12b2314d91704a0a1959b3faa33176566d6bbfecc3c4029ed1b25bc8c7",
    "java": "a17cf883206363c84a00c6d1ef6bafc6cd6d66d2738ba96e4aec6c900a783d48",
    "kotlin": "4f6013064f62c2397f9d141c2105cab309f796ba8cfd5648dbe7cf789c6027df",
    "python": "48761749cbbe01305386fdcf8c44a628e9b61ab4f9dc4988d646b6a50f436e18",
    "rust": "0c0b7805d793ddbaadd199d6cde73fd4319f5688ee4dfee914e9aec7b44ed812",
}

# Each archive record carries: `url`, `sha256`, `file` (cache filename), and
# `version` (as reported by the tool or SDK package's `source.properties`).
# Unpacked archives add `top` (single top-level directory, or "." when entries
# sit at root) and `path` (destination under the toolchain root). `RAW_FILES`
# omit `top`, place `path` in a subdirectory under the toolchain root, and may
# set `executable` to `True`.
ARCHIVE_PINS = {
    "jdk": {
        "url": "https://github.com/adoptium/temurin21-binaries/releases/download/jdk-21.0.12.1%2B1/OpenJDK21U-jdk_x64_linux_hotspot_21.0.12.1_1.tar.gz",
        "sha256": "ce79869e1307ed8ee1e2baa86a412b1eb5b75d10a01006d788a6f968bcfaee94",
        "file": "OpenJDK21U-jdk_x64_linux_hotspot_21.0.12.1_1.tar.gz",
        "top": "jdk-21.0.12.1+1",
        "path": "jdk",
        "version": "21.0.12.1+1",
    },
    "shellcheck": {
        "url": "https://github.com/koalaman/shellcheck/releases/download/v0.11.0/shellcheck-v0.11.0.linux.x86_64.tar.xz",
        "sha256": "8c3be12b05d5c177a04c29e3c78ce89ac86f1595681cab149b65b97c4e227198",
        "file": "shellcheck-v0.11.0.linux.x86_64.tar.xz",
        "top": "shellcheck-v0.11.0",
        "path": "shellcheck",
        "version": "0.11.0",
    },
    "zizmor": {
        "url": "https://files.pythonhosted.org/packages/6f/b2/45f4fcb6f428e774750709ecf5320ba6d96393c03b941d9f37a4586f6924/zizmor-1.32.0-py3-none-manylinux_2_28_x86_64.whl",
        "sha256": "84a6acb975accc13408786a2bd274b572537ca19c933ebbc13e78f3988562071",
        "file": "zizmor-1.32.0-py3-none-manylinux_2_28_x86_64.whl",
        "top": ".",
        "path": "zizmor",
        "version": "1.32.0",
    },
    "vale": {
        "url": "https://github.com/vale-cli/vale/releases/download/v3.28.1/vale_3.28.1_Linux_64-bit.tar.gz",
        "sha256": "068954ad869ebec24b8dec6ebcd1cbb1fd5f5a83e966a35baedfae8b2cdc093a",
        "file": "vale_3.28.1_Linux_64-bit.tar.gz",
        "top": ".",
        "path": "vale",
        "version": "3.28.1",
    },
    "reviewdog": {
        "url": "https://github.com/reviewdog/reviewdog/releases/download/v0.21.3/reviewdog_0.21.3_Linux_x86_64.tar.gz",
        "sha256": "7029c2faf54e1237454cae8f1adf876c965b3d13d054f1a392206459091af4a1",
        "file": "reviewdog_0.21.3_Linux_x86_64.tar.gz",
        "top": ".",
        "path": "reviewdog",
        "version": "0.21.3",
    },
    "ast-grep": {
        "url": "https://github.com/ast-grep/ast-grep/releases/download/0.51.3/app-x86_64-unknown-linux-gnu.zip",
        "sha256": "22803eb0c5bf83164fb7fd76d4721d355ecf0c8466ef47342c1ec7d80897ca47",
        "file": "ast-grep-0.51.3-x86_64-unknown-linux-gnu.zip",
        "top": ".",
        "path": "ast-grep",
        "version": "0.51.3",
    },
    "lychee": {
        "url": "https://github.com/lycheeverse/lychee/releases/download/lychee-v0.24.2/lychee-x86_64-unknown-linux-musl.tar.gz",
        "sha256": "73657a111819a30c47c08352896796f23d64e4eb2b3ed39b6d32149241566fc5",
        "file": "lychee-0.24.2-x86_64-unknown-linux-musl.tar.gz",
        "top": "lychee-x86_64-unknown-linux-musl",
        "path": "lychee",
        "version": "0.24.2",
    },
    "ruff": {
        "url": "https://github.com/astral-sh/ruff/releases/download/0.17.6/ruff-x86_64-unknown-linux-gnu.tar.gz",
        "sha256": "94b33791f48cd54ab35ad673a443a5c001d3e6d87effeaba9899070b700d45f3",
        "file": "ruff-0.17.6-x86_64-unknown-linux-gnu.tar.gz",
        "top": "ruff-x86_64-unknown-linux-gnu",
        "path": "ruff",
        "version": "0.17.6",
    },
    "shfmt": {
        "url": "https://github.com/mvdan/sh/releases/download/v3.14.1/shfmt_v3.14.1_linux_amd64",
        "sha256": "76e77641faa025814b77f153b29796b8e6fa2fca03e0c76a691608b86c7ea7bf",
        "file": "shfmt_v3.14.1_linux_amd64",
        "path": "shfmt/shfmt",
        "executable": True,
        "version": "v3.14.1",
    },
    "dprint": {
        "url": "https://github.com/dprint/dprint/releases/download/0.65.0/dprint-x86_64-unknown-linux-gnu.zip",
        "sha256": "d1aaf0c6d015931b860804eda5bf7fac9d29e2253351b7d6b0177e6b03a8776d",
        "file": "dprint-0.65.0-x86_64-unknown-linux-gnu.zip",
        "top": ".",
        "path": "dprint",
        "version": "0.65.0",
    },
    "dprint-plugin-markdown": {
        "url": "https://github.com/dprint/dprint-plugin-markdown/releases/download/0.29.0/plugin.wasm",
        "sha256": "714aea7555dd9831861be466da8b26b2d92316d3cde550ef3e1f63b31f4ea302",
        "file": "dprint-plugin-markdown-0.29.0.wasm",
        "path": "dprint-plugins/markdown.wasm",
        "version": "0.29.0",
    },
    "tmux": {
        "url": "https://github.com/tmux/tmux-builds/releases/download/v3.6b/tmux-3.6b-linux-x86_64.tar.gz",
        "sha256": "002a6f4fd52212600fa0d72d865dcf328e5b8b6e83c179788144d8587b75677a",
        "file": "tmux-3.6b-linux-x86_64.tar.gz",
        "top": ".",
        "path": "tmux",
        "version": "3.6b",
    },
    "gitleaks": {
        "url": "https://github.com/gitleaks/gitleaks/releases/download/v8.30.1/gitleaks_8.30.1_linux_x64.tar.gz",
        "sha256": "551f6fc83ea457d62a0d98237cbad105af8d557003051f41f3e7ca7b3f2470eb",
        "file": "gitleaks_8.30.1_linux_x64.tar.gz",
        "top": ".",
        "path": "gitleaks",
        "version": "8.30.1",
    },
    "rustup-init": {
        "url": "https://static.rust-lang.org/rustup/archive/1.29.2/x86_64-unknown-linux-gnu/rustup-init",
        "sha256": "5be191e8c70a5007074254cb74d78dbfdd25cd5a61c27de7b8e5410122ec24f4",
        "file": "rustup-init-1.29.2",
        "version": "1.29.2",
    },
    "rustup-init-mac": {
        "url": "https://static.rust-lang.org/rustup/archive/1.29.2/aarch64-apple-darwin/rustup-init",
        "sha256": "f7c7e11eb2e07f006e532a8aaac77b32f4527d305ac386c0c633ca6133d35ca9",
        "file": "rustup-init-mac-1.29.2",
        "version": "1.29.2",
    },
    "cmdline-tools": {
        "url": f"{_GOOGLE}/commandlinetools-linux-16111833_latest.zip",
        "sha256": "0877a1d048fe4a24efe2eff536ca4223f7adeb58648bb81909d33c446918cfa8",
        "file": "commandlinetools-linux-16111833_latest.zip",
        "top": "cmdline-tools",
        "path": "android-sdk/cmdline-tools/23.0",
        "version": "23.0",
    },
    "platform-tools": {
        "url": f"{_GOOGLE}/platform-tools_r37.0.1-linux.zip",
        "sha256": "d230f13842f60f782a8645f9c813f8f845bf36089ea7289f28c48f17979313f1",
        "file": "platform-tools_r37.0.1-linux.zip",
        "top": "platform-tools",
        "path": "android-sdk/platform-tools",
        "version": "37.0.1",
    },
    "build-tools": {
        "url": f"{_GOOGLE}/build-tools_r37_linux.zip",
        "sha256": "01af179347cbcd9c208b7f8171f7b21f6dd1d2f85bcd15e88caa51d5d7b86060",
        "file": "build-tools_r37_linux.zip",
        "top": "android-37.0",
        "path": f"android-sdk/build-tools/{SDK_BUILD_TOOLS}",
        "version": SDK_BUILD_TOOLS,
    },
    "platform": {
        "url": f"{_GOOGLE}/platform-37.2_r01.zip",
        "sha256": "916410633df92a98da56aa7c87a1955f865f4d3b888373660794ef8173f72972",
        "file": "platform-37.2_r01.zip",
        "top": "android-37.2",
        "path": f"android-sdk/platforms/android-{SDK_PLATFORM}",
        "version": "1",
    },
    "ndk": {
        "url": f"{_GOOGLE}/android-ndk-r30-linux.zip",
        "sha256": "753611f410d002cfcd3f3dc2ef49aad532089d3180b436c060a90bf0fcb64df2",
        "file": "android-ndk-r30-linux.zip",
        "top": "android-ndk-r30",
        "path": f"android-sdk/ndk/{SDK_NDK}",
        "version": SDK_NDK,
    },
    "cmake": {
        "url": f"{_GOOGLE}/cmake-4.1.2-linux.zip",
        "sha256": "46bda18f0f3c28a55f88da4ba05fec21abe3d9bca0a78a8b18d444987b3dc817",
        "file": "cmake-4.1.2-linux.zip",
        "top": ".",
        "path": f"android-sdk/cmake/{SDK_CMAKE}",
        "version": SDK_CMAKE,
    },
    "emulator": {
        "url": f"{_GOOGLE}/emulator-linux_x64-16428233.zip",
        "sha256": "b08fc43d8608d2955f607f1b287beb525041e730086bdca3af152accac3af9c1",
        "file": "emulator-linux_x64-16428233.zip",
        "top": "emulator",
        "path": "android-sdk/emulator",
        "version": "37.2.12",
    },
    "system-image": {
        "url": f"{_GOOGLE}/sys-img/google_apis/x86_64-36_r07.zip",
        "sha256": "b1bb0769d0bed7698e61f203d7dc9bf6e7c37cd01a39d0d8788a11186bc78160",
        "file": "x86_64-36_r07.zip",
        "top": "x86_64",
        "path": "android-sdk/system-images/android-36/google_apis/x86_64",
        "version": "7",
    },
    "system-image-37": {
        "url": f"{_GOOGLE}/sys-img/google_apis/x86_64-37.0_r08.zip",
        "sha256": "75ed072b88f9bb7edde0e3d22427deddbdad8be168b058a79269b55de40f6f25",
        "file": "x86_64-37.0_r08.zip",
        "top": "x86_64",
        "path": "android-sdk/system-images/android-37.0/google_apis/x86_64",
        "version": "7",
    },
    "jdk-mac": {
        "url": "https://github.com/adoptium/temurin21-binaries/releases/download/jdk-21.0.12.1%2B1/OpenJDK21U-jdk_aarch64_mac_hotspot_21.0.12.1_1.tar.gz",
        "sha256": "3623232f33a9c3baadf304480b2535f9a3cba8a58d42ecbb438ba267315d9998",
        "file": "OpenJDK21U-jdk_aarch64_mac_hotspot_21.0.12.1_1.tar.gz",
        "top": "jdk-21.0.12.1+1",
        "path": "jdk-mac",
        "version": "21.0.12.1+1",
    },
    "gh-mac": {
        "url": "https://github.com/cli/cli/releases/download/v2.103.3/gh_2.103.3_macOS_arm64.zip",
        "sha256": "d700207eae9ae98fe2b89535c2c087c07823d4628c56364695a5a07ef311c062",
        "file": "gh_2.103.3_macOS_arm64.zip",
        "top": "gh_2.103.3_macOS_arm64",
        "path": "gh-mac",
        "version": "2.103.3",
    },
}

# The grammars' asset names carry no version, so each is cached under its
# Vale release version.
for _lang in VALE_GRAMMARS:
    ARCHIVE_PINS[f"vale-grammar-{_lang}"] = {
        "url": f"https://github.com/vale-cli/vale/releases/download/v3.28.1/grammar-{_lang}.zip",
        "sha256": _VALE_GRAMMAR_SHA256[_lang],
        "file": f"vale-3.28.1-grammar-{_lang}.zip",
        "top": f"grammar-{_lang}",
        "path": f"vale-grammars/{_lang}",
        "version": "3.28.1",
    }
