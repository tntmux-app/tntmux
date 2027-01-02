#!/usr/bin/env python3
"""Adversarial self-test for `scripts/check-repo-policy.py`.

Builds throwaway git repos, one per violation class, and asserts the policy
script FAILS each one with the expected message — and PASSES a clean fixture.
A policy checker that fails for the wrong reason (or never fires) is worse
than none; this keeps it honest. Runs in CI.

Usage:
  scripts/test-repo-policy.py
"""

import hashlib
import os
from pathlib import Path
import re
import shutil
import subprocess
import sys
import tempfile

PROG = Path(sys.argv[0]).name
SRC_ROOT = Path(__file__).resolve().parents[1]
POLICY = SRC_ROOT / "scripts/check-repo-policy.py"

GOOD_SHA = "551553a4f82beaa8dadc9256800bcc284d7c000081e47aa6ecbb6ff36eacd05f"
GOOD_DIGEST = "7b140f374b289a7c2befc338f42ebe6441b7ea838a042bbd5acbfca6ec875818"


class Runner:
    def __init__(self, work):
        self.work = work
        self.fixture = None
        self.tests = 0
        self.fails = 0
        self.env = dict(os.environ)

    def git(self, *args):
        subprocess.run(
            ["git", "-C", str(self.fixture), *args],
            check=True,
            stdout=subprocess.DEVNULL,
            stderr=subprocess.DEVNULL,
        )

    def write(self, rel, text):
        path = self.fixture / rel
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text(text, encoding="utf-8")
        return path

    def replace(self, rel, old, new, regex=False):
        path = self.fixture / rel
        text = path.read_text(encoding="utf-8")
        if regex:
            updated = re.sub(old, new, text, flags=re.MULTILINE)
        else:
            updated = text.replace(old, new)
        path.write_text(updated, encoding="utf-8")

    def new_fixture(self):
        self.fixture = self.work / f"fix-{self.tests}"
        (self.fixture / "scripts/ci").mkdir(parents=True)
        shutil.copy2(POLICY, self.fixture / "scripts/check-repo-policy.py")
        shutil.copy2(
            SRC_ROOT / "scripts/ci/unsafe_policy.py",
            self.fixture / "scripts/ci/unsafe_policy.py",
        )
        # Isolate unrelated policy fixtures from targeted source fixtures.
        for stub in (
            "package_cycles.py",
            "module_packages.py",
            "ui_strings.py",
            "binding_consumers.py",
        ):
            self.write(f"scripts/ci/{stub}", "pass\n")
        self.git("init", "-q")
        self.git("config", "user.email", "t@t")
        self.git("config", "user.name", "t")

    def make_clean(self):
        self.write(
            ".github/workflows/ci.yml",
            "jobs:\n"
            "  ci:\n"
            "    runs-on: ubuntu-24.04\n"
            "    steps:\n"
            "      - uses: actions/checkout@9c091bb21b7c1c1d1991bb908d89e4e9dddfe3e0\n",
        )
        self.write(
            "Cargo.toml",
            "[package]\n"
            'name = "fixture"\n'
            'version = "0.0.1"\n\n'
            "[workspace.lints.rust]\n"
            'unsafe_code = "deny"\n\n'
            "[workspace.lints.clippy]\n"
            'undocumented_unsafe_blocks = "deny"\n',
        )
        self.write("Cargo.lock", "version = 4\n")
        self.write("rust-toolchain.toml", '[toolchain]\nchannel = "1.97.0"\n')
        self.write("deny.toml", '[licenses]\nallow = ["MIT"]\n')
        self.git("add", "-A")

    def run_policy(self):
        proc = subprocess.run(
            [str(self.fixture / "scripts/check-repo-policy.py")],
            stdout=subprocess.PIPE,
            stderr=subprocess.STDOUT,
            text=True,
            encoding="utf-8",
            errors="replace",
            env=self.env,
        )
        return proc.returncode, proc.stdout

    def expect_fail(self, name, substring):
        self.tests += 1
        rc, out = self.run_policy()
        if rc == 0:
            print(f"FAIL [{name}]: policy script passed but should have failed")
            self.fails += 1
        elif substring not in out:
            print(
                f"FAIL [{name}]: failed, but without the expected message"
                f" '{substring}'; got:"
            )
            for line in out.splitlines():
                print(f"    {line}")
            self.fails += 1
        else:
            print(f"ok   [{name}]")

    def expect_pass(self, name):
        self.tests += 1
        rc, out = self.run_policy()
        if rc != 0:
            print(
                f"FAIL [{name}]: policy script failed on a compliant fixture:"
            )
            for line in out.splitlines():
                print(f"    {line}")
            self.fails += 1
        else:
            print(f"ok   [{name}]")

    def make_harness_clean(self):
        self.write(
            "scripts/harness/Dockerfile",
            f"FROM debian:bookworm-slim@sha256:{GOOD_DIGEST}\n",
        )
        self.write(
            "scripts/harness/pins.sh",
            f'TNTMUX_HARNESS_BASE_IMAGE="debian:bookworm-slim@sha256:{GOOD_DIGEST}"\n'
            'TNTMUX_HARNESS_TMUX_VERSIONS="3.6"\n'
            'tntmux_harness_tmux_url() { echo "https://example.com/tmux-$1.tar.gz"; }\n'
            f'tntmux_harness_tmux_sha256() {{ echo "{GOOD_SHA}"; }}\n',
        )
        self.git("add", "-A")

    def make_jvm_clean(self):
        self.write(
            "scripts/jvm/pins.sh",
            'TNTMUX_JVM_DEPS="kotlin-compiler"\n'
            'tntmux_jvm_file() { echo "kotlin-compiler-0.0.0.zip"; }\n'
            'tntmux_jvm_url() { echo "https://example.com/kotlin-compiler-0.0.0.zip"; }\n'
            f'tntmux_jvm_sha256() {{ echo "{GOOD_SHA}"; }}\n',
        )
        self.git("add", "-A")

    def make_toolchain_clean(self):
        self.write(
            "scripts/toolchain/pins.py",
            'ARCHIVES = ("jdk", "ndk", "build-tools", "platform")\n'
            'UNPACKED = ("jdk", "ndk", "build-tools", "platform")\n'
            'SDK = ("ndk", "build-tools", "platform")\n'
            "EMULATOR = ()\n"
            'CRATES = {"cargo-ndk": "4.1.2"}\n'
            "ARCHIVE_PINS = {\n"
            '    "jdk": {\n'
            '        "url": "https://example.com/jdk.zip",\n'
            f'        "sha256": "{GOOD_SHA}",\n'
            '        "file": "jdk.zip",\n'
            '        "top": "jdk-top",\n'
            '        "path": "jdk",\n'
            '        "version": "30.0.1",\n'
            "    },\n"
            '    "ndk": {\n'
            '        "url": "https://example.com/ndk.zip",\n'
            f'        "sha256": "{GOOD_SHA}",\n'
            '        "file": "ndk.zip",\n'
            '        "top": "ndk-top",\n'
            '        "path": "android-sdk/ndk/30.0.1",\n'
            '        "version": "30.0.1",\n'
            "    },\n"
            '    "build-tools": {\n'
            '        "url": "https://example.com/build-tools.zip",\n'
            f'        "sha256": "{GOOD_SHA}",\n'
            '        "file": "build-tools.zip",\n'
            '        "top": "build-tools-top",\n'
            '        "path": "android-sdk/build-tools/37.0.0",\n'
            '        "version": "37.0.0",\n'
            "    },\n"
            '    "platform": {\n'
            '        "url": "https://example.com/platform.zip",\n'
            f'        "sha256": "{GOOD_SHA}",\n'
            '        "file": "platform.zip",\n'
            '        "top": "platform-top",\n'
            '        "path": "android-sdk/platforms/android-37.2",\n'
            '        "version": "1",\n'
            "    },\n"
            "}\n",
        )
        self.write(
            "scripts/toolchain/sdk/ndk.xml",
            '<x><localPackage path="ndk;30.0.1"><revision><major>30</major>'
            "<minor>0</minor><micro>1</micro></revision></localPackage></x>\n",
        )
        self.write(
            "scripts/toolchain/sdk/build-tools.xml",
            '<x><localPackage path="build-tools;37.0.0"><revision>'
            "<major>37</major><minor>0</minor><micro>0</micro></revision>"
            "</localPackage></x>\n",
        )
        self.write(
            "scripts/toolchain/sdk/platform.xml",
            '<x><localPackage path="platforms;android-37.2"><revision>'
            "<major>1</major></revision></localPackage></x>\n",
        )
        self.git("add", "-A")

    def sha(self, rel):
        return hashlib.sha256((self.fixture / rel).read_bytes()).hexdigest()

    def make_android_clean(self):
        self.write("android/gradle/wrapper/gradle-wrapper.jar", "wrapper jar\n")
        self.write(
            "android/gradle/wrapper/gradle-wrapper.properties",
            f"distributionSha256Sum={GOOD_SHA}\n"
            r"distributionUrl=https\://downloads.gradle.org/distributions/gradle-9.8.0-bin.zip"
            "\n",
        )
        gradlew = self.write("android/gradlew", "#!/bin/sh\n")
        gradlew.chmod(0o755)
        self.write("android/gradlew.bat", "@echo off\r\n")
        self.write(
            "scripts/android/GradleWrapper.java",
            "final class GradleWrapper {}\n",
        )
        self.write(
            "scripts/android/pins.sh",
            "tntmux_gradle_wrapper_sha256() {\n"
            '    case "$1" in\n'
            f'        android/gradlew) echo "{self.sha("android/gradlew")}" ;;\n'
            f'        android/gradlew.bat) echo "{self.sha("android/gradlew.bat")}" ;;\n'
            f'        android/gradle/wrapper/gradle-wrapper.jar) echo "{self.sha("android/gradle/wrapper/gradle-wrapper.jar")}" ;;\n'
            f'        android/gradle/wrapper/gradle-wrapper.properties) echo "{self.sha("android/gradle/wrapper/gradle-wrapper.properties")}" ;;\n'
            f'        scripts/android/GradleWrapper.java) echo "{self.sha("scripts/android/GradleWrapper.java")}" ;;\n'
            "    esac\n"
            "}\n",
        )
        self.write(
            "android/build.gradle.kts",
            "dependencyLocking { lockAllConfigurations() }\n",
        )
        for proj in ("app", "ffi", "termlib", "build-logic"):
            self.write(f"android/{proj}/gradle.lockfile", "# locked\n")
        self.write(
            "android/build-logic/build.gradle.kts",
            "dependencyLocking { lockAllConfigurations() }\n",
        )
        settings_body = (
            "dependencyResolutionManagement {\n"
            "    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)\n"
            "    repositories {\n"
            "        google()\n"
            "        mavenCentral()\n"
            "    }\n"
            "}\n"
        )
        self.write("android/settings.gradle.kts", settings_body)
        self.write("android/build-logic/settings.gradle.kts", settings_body)
        self.write(
            "android/gradle/libs.versions.toml",
            "[versions]\n"
            'android-build-tools = "37.0.0"\n'
            'android-compile-sdk = "37"\n'
            'android-compile-sdk-minor = "2"\n'
            'android-ndk = "30.0.1"\n'
            'android-cmake = "4.1.2"\n',
        )
        self.write(
            "android/termlib/build.gradle.kts",
            "android {\n"
            "    ndkVersion = libs.versions.android.ndk.get()\n"
            "    externalNativeBuild {\n"
            "        cmake {\n"
            "            version = libs.versions.android.cmake.get()\n"
            "        }\n"
            "    }\n"
            "}\n",
        )
        self.write(
            "android/ffi/build.gradle.kts",
            "android {\n    ndkVersion = libs.versions.android.ndk.get()\n}\n",
        )
        self.write(
            "android/ffi/rust-library.properties",
            "crate=fixture\ncargoNdk=4.1.2\n",
        )
        self.write(
            "android/gradle/verification-metadata.xml",
            "<verification-metadata>\n"
            "   <configuration>\n"
            "      <verify-metadata>true</verify-metadata>\n"
            "   </configuration>\n"
            "   <components>\n"
            '      <component group="g" name="n" version="1">\n'
            '         <artifact name="n-1.jar">\n'
            f'            <sha256 value="{GOOD_SHA}"/>\n'
            "         </artifact>\n"
            "      </component>\n"
            "   </components>\n"
            "</verification-metadata>\n",
        )
        self.git("add", "-A")

    def long_doc(self, rel, count):
        text = "".join(f"{i}\n" for i in range(1, count + 1))
        self.write(rel, text)
        self.git("add", "-A")

    def based(self):
        self.git("commit", "-qm", "base")
        self.env["TNTMUX_PACKAGE_BASE_REF"] = "HEAD"


def main():
    if not POLICY.is_file() or not os.access(POLICY, os.X_OK):
        print(f"{PROG}: {POLICY} not found/executable", file=sys.stderr)
        return 1

    with tempfile.TemporaryDirectory() as tmp:
        r = Runner(Path(tmp))

        # --- clean fixture must pass -----------------------------------------
        r.new_fixture()
        r.make_clean()
        r.expect_pass("clean fixture")

        # --- CI runners: ubuntu-24.04 only -----------------------------------
        r.new_fixture()
        r.make_clean()
        r.replace(
            ".github/workflows/ci.yml",
            r"runs-on: .*",
            "runs-on: [self-hosted, linux]",
            regex=True,
        )
        r.expect_fail("self-hosted runner", "runs-on: ubuntu-24.04")

        r.new_fixture()
        r.make_clean()
        r.replace(
            ".github/workflows/ci.yml",
            r"runs-on: .*",
            "runs-on: ubuntu-latest",
            regex=True,
        )
        r.expect_fail("floating runner label", "runs-on: ubuntu-24.04")

        r.new_fixture()
        r.make_clean()
        r.replace(
            ".github/workflows/ci.yml",
            r"runs-on: .*",
            "runs-on: ubuntu-24.04-arm",
            regex=True,
        )
        r.expect_fail("another image", "runs-on: ubuntu-24.04")

        r.new_fixture()
        r.make_clean()
        r.replace(
            ".github/workflows/ci.yml",
            r"runs-on: .*",
            "runs-on: ubuntu-24.04 # the hosted image",
            regex=True,
        )
        r.expect_pass("ubuntu-24.04 with a comment")

        r.new_fixture()
        r.make_clean()
        r.replace(
            ".github/workflows/ci.yml",
            r"runs-on: .*",
            "runs-on: macos-15",
            regex=True,
        )
        r.expect_pass("pinned macos-15 runner")

        r.new_fixture()
        r.make_clean()
        r.replace(
            ".github/workflows/ci.yml",
            r"runs-on: .*",
            "runs-on: macos-latest",
            regex=True,
        )
        r.expect_fail("floating macos-latest runner", "runs-on: ubuntu-24.04")

        r.new_fixture()
        r.make_clean()
        r.write(
            "macos/Sources/TntmuxRenderer/Link.swift",
            "let link: CVDisplayLink? = nil\n",
        )
        r.git("add", "macos/Sources/TntmuxRenderer/Link.swift")
        r.expect_fail("CVDisplayLink in macOS Swift sources", "macOS wakeup")

        r.new_fixture()
        r.make_clean()
        r.write(
            "macos/Package.resolved",
            '{"version":2,"pins":[{"identity":"x","location":"https://example.com/x.git","state":{"revision":"0123456789abcdef0123456789abcdef01234567"}}]}\n',
        )
        r.git("add", "macos/Package.resolved")
        r.expect_pass("pinned macOS Package.resolved")

        r.new_fixture()
        r.make_clean()
        r.write(
            "macos/Package.resolved",
            '{"version":2,"pins":[{"identity":"x","location":"https://example.com/x.git","state":{"branch":"main","revision":"0123456789abcdef0123456789abcdef01234567"}}]}\n',
        )
        r.git("add", "macos/Package.resolved")
        r.expect_fail("branch pin in macOS Package.resolved", "branch pins")

        r.new_fixture()
        r.make_clean()
        r.write(
            "macos/Package.resolved",
            '{"version":2,"pins":[{"identity":"x","location":"http://example.com/x.git","state":{"revision":"0123456789abcdef0123456789abcdef01234567"}}]}\n',
        )
        r.git("add", "macos/Package.resolved")
        r.expect_fail("http pin in macOS Package.resolved", "https://")

        r.new_fixture()
        r.make_clean()
        r.write(
            "macos/Package.resolved",
            '{"object":{"pins":[]},"version":1}\n',
        )
        r.git("add", "macos/Package.resolved")
        r.expect_fail(
            "legacy v1 macOS Package.resolved", "schema version 2 or 3"
        )

        r.new_fixture()
        r.make_clean()
        r.write(
            "macos/Package.swift",
            'let package = Package(dependencies: [.package(url: "https://example.com/x.git", exact: "1.0.0")])\n',
        )
        r.git("add", "macos/Package.swift")
        r.expect_fail(
            "remote Swift package without Package.resolved",
            "committed macos/Package.resolved",
        )

        r.new_fixture()
        r.make_clean()
        r.write(
            "macos/Sources/TntmuxWorkspace/Power.swift",
            "IOPMAssertionCreateWithProperties(props, &id)\n",
        )
        r.git("add", "macos/Sources/TntmuxWorkspace/Power.swift")
        r.expect_fail(
            "IOPMAssertionCreateWithProperties in macOS Swift sources",
            "macOS wakeup",
        )

        # --- dependencies: images pinned by digest ---------------------------
        zeros = "0" * 64
        r.new_fixture()
        r.make_clean()
        r.replace(
            ".github/workflows/ci.yml",
            r"(runs-on: .*)",
            r"\1\n    container: example.test/tool:1.2",
            regex=True,
        )
        r.expect_fail(
            "workflow container pinned by tag",
            "workflow container images and Docker actions must be pinned by digest",
        )
        r.replace(
            ".github/workflows/ci.yml",
            "tool:1.2",
            f"tool:1.2@sha256:{zeros}",
        )
        r.expect_pass("workflow container pinned by digest")

        r.new_fixture()
        r.make_clean()
        r.replace(
            ".github/workflows/ci.yml",
            r"uses: .*",
            "uses: docker://example.test/tool:1.2",
            regex=True,
        )
        r.expect_fail(
            "Docker action pinned by tag",
            "workflow container images and Docker actions must be pinned by digest",
        )
        r.replace(
            ".github/workflows/ci.yml",
            r".*uses:.*",
            "    steps: [{uses: docker://example.test/tool:1.2}]",
            regex=True,
        )
        r.expect_fail(
            "inline Docker action pinned by tag",
            "workflow container images and Docker actions must be pinned by digest",
        )
        r.replace(
            ".github/workflows/ci.yml",
            r".*uses:.*",
            '    steps: [{uses: "docker://example.test/tool:1.2"}]',
            regex=True,
        )
        r.expect_fail(
            "quoted Docker action pinned by tag",
            "workflow container images and Docker actions must be pinned by digest",
        )
        r.replace(
            ".github/workflows/ci.yml",
            "tool:1.2",
            f"tool:1.2@sha256:{zeros}",
        )
        r.expect_pass("Docker action pinned by digest")

        # --- dependencies: cargo pinning -------------------------------------
        r.new_fixture()
        r.make_clean()
        (r.fixture / "Cargo.lock").unlink()
        r.git("add", "-A")
        r.expect_fail("missing Cargo.lock", "Cargo.lock is missing")

        r.new_fixture()
        r.make_clean()
        r.git("rm", "-q", "--cached", "Cargo.lock")
        r.expect_fail("untracked Cargo.lock", "not committed")

        r.new_fixture()
        r.make_clean()
        with (r.fixture / "Cargo.toml").open("a", encoding="utf-8") as fh:
            fh.write('[dependencies]\nanything = "*"\n')
        r.git("add", "-A")
        r.expect_fail(
            "wildcard dependency", "wildcard version requirements are forbidden"
        )

        r.new_fixture()
        r.make_clean()
        (r.fixture / "patches").mkdir()
        r.expect_fail(
            "unchecked source patches",
            "source patches must pass their integrity check",
        )

        # --- dependencies: toolchain pin -------------------------------------
        r.new_fixture()
        r.make_clean()
        (r.fixture / "rust-toolchain.toml").unlink()
        r.git("add", "-A")
        r.expect_fail(
            "missing rust-toolchain.toml", "rust-toolchain.toml is missing"
        )

        r.new_fixture()
        r.make_clean()
        r.write("rust-toolchain.toml", '[toolchain]\nchannel = "stable"\n')
        r.expect_fail("floating toolchain channel", "exact X.Y.Z")

        r.new_fixture()
        r.make_clean()
        r.write("rust-toolchain.toml", '[toolchain]\nchannel = "1.97"\n')
        r.expect_fail("inexact toolchain channel", "exact X.Y.Z")

        # --- dependencies: cargo-deny config ---------------------------------
        r.new_fixture()
        r.make_clean()
        (r.fixture / "deny.toml").unlink()
        r.git("add", "-A")
        r.expect_fail("missing deny.toml", "deny.toml is missing")

        # --- dependencies: submodule transport -------------------------------
        r.new_fixture()
        r.make_clean()
        r.write(
            ".gitmodules",
            '[submodule "third_party/x"]\n'
            "\tpath = third_party/x\n"
            "\turl = git://example.com/x.git\n",
        )
        r.git("add", "-A")
        r.expect_fail("git:// submodule URL", "https://")

        # --- dependencies: container images / harness pins -------------------
        r.new_fixture()
        r.make_clean()
        r.make_harness_clean()
        r.expect_pass("clean fixture with pinned Dockerfile + pins.sh")

        r.new_fixture()
        r.make_clean()
        r.make_harness_clean()
        r.write("scripts/harness/Dockerfile", "FROM debian:bookworm-slim\n")
        r.expect_fail("Dockerfile FROM by mutable tag", "pinned by digest")

        r.new_fixture()
        r.make_clean()
        r.make_harness_clean()
        r.write(
            "scripts/harness/Dockerfile",
            f"FROM debian:bookworm-slim@sha256:{GOOD_DIGEST[:-1]}\n",
        )
        r.expect_fail("Dockerfile FROM with 63-hex digest", "pinned by digest")

        r.new_fixture()
        r.make_clean()
        r.make_harness_clean()
        r.write("other/Dockerfile.extra", "FROM alpine:latest\n")
        r.git("add", "-A")
        r.expect_fail(
            "unpinned Dockerfile elsewhere in tree", "pinned by digest"
        )

        r.new_fixture()
        r.make_clean()
        r.make_harness_clean()
        r.replace(
            "scripts/harness/pins.sh",
            f'tntmux_harness_tmux_sha256() {{ echo "{GOOD_SHA}"; }}',
            'tntmux_harness_tmux_sha256() { echo "deadbeef"; }',
        )
        r.expect_fail("pins.sh short tmux SHA-256", "not 64 hex chars")

        r.new_fixture()
        r.make_clean()
        r.make_harness_clean()
        r.replace(
            "scripts/harness/pins.sh",
            "https://example.com",
            "http://example.com",
        )
        r.expect_fail("pins.sh http:// tmux URL", "must be https://")

        r.new_fixture()
        r.make_clean()
        r.make_harness_clean()
        r.replace(
            "scripts/harness/pins.sh",
            r"^TNTMUX_HARNESS_BASE_IMAGE=.*",
            'TNTMUX_HARNESS_BASE_IMAGE="debian:bookworm-slim"',
            regex=True,
        )
        r.expect_fail(
            "pins.sh unpinned base image", "base image must be digest-pinned"
        )

        # --- dependencies: JVM test-toolchain pins ---------------------------
        r.new_fixture()
        r.make_clean()
        r.make_jvm_clean()
        r.expect_pass("clean fixture with jvm pins.sh")

        r.new_fixture()
        r.make_clean()
        r.make_jvm_clean()
        r.replace(
            "scripts/jvm/pins.sh", f'echo "{GOOD_SHA}"', 'echo "deadbeef"'
        )
        r.expect_fail("jvm pins.sh short SHA-256", "not 64 hex chars")

        r.new_fixture()
        r.make_clean()
        r.make_jvm_clean()
        r.replace(
            "scripts/jvm/pins.sh", "https://example.com", "http://example.com"
        )
        r.expect_fail("jvm pins.sh http:// URL", "must be https://")

        r.new_fixture()
        r.make_clean()
        r.make_jvm_clean()
        r.replace(
            "scripts/jvm/pins.sh",
            r"^TNTMUX_JVM_DEPS=.*",
            'TNTMUX_JVM_DEPS=""',
            regex=True,
        )
        r.expect_fail("jvm pins.sh empty dep list", "TNTMUX_JVM_DEPS is empty")

        # --- dependencies: toolchains for a machine with none ----------------
        r.new_fixture()
        r.make_clean()
        r.make_toolchain_clean()
        r.expect_pass("clean fixture with toolchain pins.py")

        r.new_fixture()
        r.make_clean()
        r.make_toolchain_clean()
        r.replace("scripts/toolchain/pins.py", GOOD_SHA, "deadbeef")
        r.expect_fail(
            "toolchain pins.py short SHA-256",
            "toolchain pins.py: SHA-256 for jdk is not 64 hex chars",
        )

        r.new_fixture()
        r.make_clean()
        r.make_toolchain_clean()
        r.replace(
            "scripts/toolchain/pins.py",
            "https://example.com",
            "http://example.com",
        )
        r.expect_fail(
            "toolchain pins.py http:// URL",
            "toolchain pins.py: URL for jdk must be https://",
        )

        r.new_fixture()
        r.make_clean()
        r.make_toolchain_clean()
        r.replace(
            "scripts/toolchain/pins.py",
            '"version": "30.0.1"',
            '"version": ""',
        )
        r.expect_fail(
            "toolchain pins.py no version",
            "toolchain pins.py: no version pinned for ndk",
        )

        r.new_fixture()
        r.make_clean()
        r.make_toolchain_clean()
        r.replace("scripts/toolchain/pins.py", '"path": "jdk"', '"path": ""')
        r.expect_fail(
            "toolchain pins.py no install path",
            "no install path inside the root pinned for jdk",
        )

        r.new_fixture()
        r.make_clean()
        r.make_toolchain_clean()
        r.replace(
            "scripts/toolchain/pins.py", '"path": "jdk"', '"path": "../jdk"'
        )
        r.expect_fail(
            "toolchain pins.py path outside the root",
            "no install path inside the root pinned for jdk",
        )

        r.new_fixture()
        r.make_clean()
        r.make_toolchain_clean()
        r.replace("scripts/toolchain/pins.py", '"top": "ndk-top"', '"top": ""')
        r.expect_fail(
            "toolchain pins.py no top-level directory",
            "no top-level directory pinned for ndk",
        )

        r.new_fixture()
        r.make_clean()
        r.make_toolchain_clean()
        (r.fixture / "scripts/toolchain/sdk/ndk.xml").unlink()
        r.git("add", "-A")
        r.expect_fail(
            "toolchain pins.py no package.xml template",
            "no package.xml template for ndk",
        )

        r.new_fixture()
        r.make_clean()
        r.make_toolchain_clean()
        r.replace(
            "scripts/toolchain/sdk/ndk.xml",
            "<micro>1</micro>",
            "<micro>2</micro>",
        )
        r.expect_fail(
            "toolchain pins.py template at another revision",
            "sdk/ndk.xml is ndk/30.0.1 at 30.0.2, not its pin",
        )

        r.new_fixture()
        r.make_clean()
        r.make_toolchain_clean()
        r.replace(
            "scripts/toolchain/sdk/ndk.xml",
            'path="ndk;30.0.1"',
            'path="ndk;30.0.2"',
        )
        r.expect_fail(
            "toolchain pins.py template for another package",
            "sdk/ndk.xml is ndk/30.0.2 at 30.0.1, not its pin",
        )

        r.new_fixture()
        r.make_clean()
        r.make_toolchain_clean()
        r.replace(
            "scripts/toolchain/pins.py",
            'UNPACKED = ("jdk", "ndk", "build-tools", "platform")',
            'UNPACKED = ("jdk", "ndk", "cmake")',
        )
        r.expect_fail(
            "toolchain pins.py unpinned SDK package",
            "cmake is installed but has no archive pin",
        )

        r.new_fixture()
        r.make_clean()
        r.make_toolchain_clean()
        r.replace("scripts/toolchain/pins.py", '"4.1.2"', '"4.1"')
        r.expect_fail(
            "toolchain pins.py inexact crate",
            "cargo-ndk needs an exact X.Y.Z version",
        )

        r.new_fixture()
        r.make_clean()
        r.make_toolchain_clean()
        r.replace(
            "scripts/toolchain/pins.py",
            'ARCHIVES = ("jdk", "ndk", "build-tools", "platform")',
            "ARCHIVES = ()",
        )
        r.expect_fail(
            "toolchain pins.py empty archive list", "ARCHIVES is empty"
        )

        r.new_fixture()
        r.make_clean()
        r.make_toolchain_clean()
        with (r.fixture / "scripts/toolchain/pins.py").open(
            "a", encoding="utf-8"
        ) as fh:
            fh.write(
                'ARCHIVE_PINS["rogue"] = {"url": "http://example.com/r.zip"}\n'
            )
        r.expect_fail(
            "toolchain pins.py unlisted archive pin",
            "rogue is in ARCHIVE_PINS but not ARCHIVES",
        )

        r.new_fixture()
        r.make_clean()
        r.make_toolchain_clean()
        with (r.fixture / "scripts/toolchain/pins.py").open(
            "a", encoding="utf-8"
        ) as fh:
            fh.write(
                'RAW_FILES = ("shfmt",)\n'
                'ARCHIVES = ARCHIVES + ("shfmt",)\n'
                'ARCHIVE_PINS["shfmt"] = {\n'
                '    "url": "https://example.com/shfmt",\n'
                f'    "sha256": "{GOOD_SHA}",\n'
                '    "file": "shfmt",\n'
                '    "path": "../shfmt",\n'
                '    "version": "v3.14.1",\n'
                "}\n"
            )
        r.expect_fail(
            "toolchain pins.py raw file path outside the root",
            "no install path inside the root pinned for shfmt",
        )

        r.new_fixture()
        r.make_clean()
        r.make_toolchain_clean()
        with (r.fixture / "scripts/toolchain/pins.py").open(
            "a", encoding="utf-8"
        ) as fh:
            fh.write('RAW_FILES = ("shfmt",)\n')
        r.expect_fail(
            "toolchain pins.py raw file without archive pin",
            "shfmt is installed but has no archive pin",
        )

        r.new_fixture()
        r.make_clean()
        r.make_toolchain_clean()
        with (r.fixture / "scripts/toolchain/pins.py").open(
            "a", encoding="utf-8"
        ) as fh:
            fh.write('RAW_FILES = ("jdk",)\n')
        r.expect_fail(
            "toolchain pins.py raw file also in UNPACKED",
            "jdk cannot be in both UNPACKED and RAW_FILES",
        )

        r.new_fixture()
        r.make_clean()
        r.make_toolchain_clean()
        with (r.fixture / "scripts/toolchain/pins.py").open(
            "a", encoding="utf-8"
        ) as fh:
            fh.write(
                'RAW_FILES = ("shfmt",)\n'
                'ARCHIVES = ARCHIVES + ("shfmt",)\n'
                'ARCHIVE_PINS["shfmt"] = {\n'
                '    "url": "https://example.com/shfmt",\n'
                f'    "sha256": "{GOOD_SHA}",\n'
                '    "file": "shfmt",\n'
                '    "path": "shfmt",\n'
                '    "version": "v3.14.1",\n'
                "}\n"
            )
        r.expect_fail(
            "toolchain pins.py raw file without subdirectory",
            "no install path inside the root pinned for shfmt",
        )

        # --- dependencies: Android / Gradle pins -----------------------------
        r.new_fixture()
        r.make_clean()
        r.make_android_clean()
        r.expect_pass("clean fixture with android locking + verification")

        r.new_fixture()
        r.make_clean()
        r.make_android_clean()
        r.write(
            "android/app/build.gradle.kts",
            'plugins { id("tntmux.android-application") }\n',
        )
        r.expect_fail(
            "app without Gradle source policy",
            "Android build requires scripts/ci/policy.py",
        )

        r.new_fixture()
        r.make_clean()
        r.make_android_clean()
        r.replace(
            "android/gradle/wrapper/gradle-wrapper.properties",
            r"^distributionSha256Sum=.*",
            "distributionSha256Sum=deadbeef",
            regex=True,
        )
        r.expect_fail(
            "wrapper short distribution SHA-256",
            "lacks a distributionSha256Sum pin",
        )

        r.new_fixture()
        r.make_clean()
        r.make_android_clean()
        r.replace(
            "android/gradle/wrapper/gradle-wrapper.properties", "https", "http"
        )
        r.expect_fail(
            "wrapper http:// distribution URL",
            "distributionUrl must pin an exact Gradle release",
        )

        r.new_fixture()
        r.make_clean()
        r.make_android_clean()
        (r.fixture / "scripts/android/pins.sh").unlink()
        r.git("add", "-A")
        r.expect_fail("android/ without pins.sh", "pins.sh is missing")

        r.new_fixture()
        r.make_clean()
        r.make_android_clean()
        (r.fixture / "android/app/gradle.lockfile").unlink()
        r.git("add", "-A")
        r.expect_fail("missing app lockfile", "gradle.lockfile is missing")

        r.new_fixture()
        r.make_clean()
        r.make_android_clean()
        r.git("rm", "-q", "--cached", "android/ffi/gradle.lockfile")
        r.expect_fail("untracked :ffi lockfile", "not committed")

        r.new_fixture()
        r.make_clean()
        r.make_android_clean()
        (r.fixture / "android/termlib/gradle.lockfile").unlink()
        r.git("add", "-A")
        r.expect_fail(
            "missing termlib lockfile",
            "android/termlib/gradle.lockfile is missing",
        )

        r.new_fixture()
        r.make_clean()
        r.make_android_clean()
        r.replace(
            "android/termlib/build.gradle.kts",
            "ndkVersion = libs.versions.android.ndk.get()",
            'ndkVersion = "latest"',
        )
        r.expect_fail("floating termlib NDK", "pin ndkVersion exactly")

        r.new_fixture()
        r.make_clean()
        r.make_android_clean()
        r.replace(
            "android/termlib/build.gradle.kts",
            "version = libs.versions.android.cmake.get()",
            'version = "latest"',
        )
        r.expect_fail("floating termlib CMake", "pin CMake exactly")

        r.new_fixture()
        r.make_clean()
        r.make_android_clean()
        r.replace(
            "android/gradle/libs.versions.toml",
            'android-ndk = "30.0.1"',
            'android-ndk = "latest"',
        )
        r.expect_fail("floating catalog NDK", "pin android-ndk exactly")

        r.new_fixture()
        r.make_clean()
        r.make_android_clean()
        r.replace(
            "android/gradle/libs.versions.toml",
            'android-ndk = "30.0.1"',
            'android-ndk = "30.0.1"\nandroid-ndk = "30.0.2"',
        )
        r.expect_fail("duplicate catalog NDK pin", "pin android-ndk exactly")

        r.new_fixture()
        r.make_clean()
        r.make_toolchain_clean()
        r.make_android_clean()
        r.replace(
            "android/gradle/libs.versions.toml",
            'android-ndk = "30.0.1"',
            'android-ndk = "30.0.2"',
        )
        r.expect_fail(
            "catalog NDK disagrees with the installed version",
            "pin android-ndk exactly",
        )

        r.new_fixture()
        r.make_clean()
        r.make_toolchain_clean()
        r.make_android_clean()
        r.replace(
            "android/gradle/libs.versions.toml",
            'android-build-tools = "37.0.0"',
            'android-build-tools = "37.0.1"',
        )
        r.expect_fail(
            "catalog build tools disagree with the installed version",
            "pin android-build-tools at the provisioned",
        )

        for alias in ("android-compile-sdk", "android-compile-sdk-minor"):
            r.new_fixture()
            r.make_clean()
            r.make_toolchain_clean()
            r.make_android_clean()
            r.replace(
                "android/gradle/libs.versions.toml",
                rf"^{alias} = .*",
                f'{alias} = "38"',
                regex=True,
            )
            r.expect_fail(
                f"{alias} disagrees with the installed platform",
                "pin android-compile-sdk and android-compile-sdk-minor at the provisioned",
            )

        # :ffi's Rust library
        r.new_fixture()
        r.make_clean()
        r.make_android_clean()
        r.replace(
            "android/ffi/build.gradle.kts",
            "ndkVersion = libs.versions.android.ndk.get()",
            'ndkVersion = "latest"',
        )
        r.expect_fail(
            "floating :ffi NDK",
            "android/ffi/build.gradle.kts must pin ndkVersion exactly",
        )

        r.new_fixture()
        r.make_clean()
        r.make_android_clean()
        (r.fixture / "android/ffi/rust-library.properties").unlink()
        r.git("add", "-A")
        r.expect_fail(
            ":ffi without its Rust library's settings",
            "must require cargo-ndk exactly (docs/practices/dependencies.md), got: <none>",
        )

        r.new_fixture()
        r.make_clean()
        r.make_android_clean()
        r.replace(
            "android/ffi/rust-library.properties",
            r"^cargoNdk=.*",
            "cargoNdk=4.1",
            regex=True,
        )
        r.expect_fail(
            "inexact cargo-ndk",
            "must require cargo-ndk exactly (docs/practices/dependencies.md), got: 4.1",
        )

        r.new_fixture()
        r.make_clean()
        r.make_toolchain_clean()
        r.make_android_clean()
        r.expect_pass(":ffi's cargo-ndk at the toolchain pin")

        r.new_fixture()
        r.make_clean()
        r.make_toolchain_clean()
        r.make_android_clean()
        r.replace(
            "android/ffi/rust-library.properties",
            r"^cargoNdk=.*",
            "cargoNdk=4.1.3",
            regex=True,
        )
        r.expect_fail(
            "cargo-ndk other than the toolchain pin",
            "exactly at 4.1.2, the version scripts/toolchain/pins.py pins,"
            " (docs/practices/dependencies.md), got: 4.1.3",
        )

        r.new_fixture()
        r.make_clean()
        r.make_android_clean()
        r.write("android/build.gradle.kts", "// no locking here\n")
        r.expect_fail("locking not enabled", "lockAllConfigurations")

        # build-logic
        r.new_fixture()
        r.make_clean()
        r.make_android_clean()
        (r.fixture / "android/build-logic/gradle.lockfile").unlink()
        r.git("add", "-A")
        r.expect_fail(
            "missing build-logic lockfile",
            "android/build-logic/gradle.lockfile is missing",
        )

        r.new_fixture()
        r.make_clean()
        r.make_android_clean()
        r.git("rm", "-q", "--cached", "android/build-logic/gradle.lockfile")
        r.expect_fail(
            "untracked build-logic lockfile",
            "android/build-logic/gradle.lockfile is not committed",
        )

        r.new_fixture()
        r.make_clean()
        r.make_android_clean()
        r.write(
            "android/build-logic/build.gradle.kts",
            'plugins { id("java-gradle-plugin") }\n',
        )
        r.expect_fail(
            "build-logic locking not enabled",
            "android/build-logic/build.gradle.kts must enable",
        )

        r.new_fixture()
        r.make_clean()
        r.make_android_clean()
        r.replace(
            "android/build-logic/settings.gradle.kts",
            "mavenCentral()",
            "mavenCentral()\n        gradlePluginPortal()",
        )
        r.expect_fail(
            "the plugin portal",
            "repositories other than google() and mavenCentral()",
        )

        r.new_fixture()
        r.make_clean()
        r.make_android_clean()
        with (r.fixture / "android/build.gradle.kts").open(
            "a", encoding="utf-8"
        ) as fh:
            fh.write(
                'repositories {\n    maven { url = uri("https://example.com/m2") }\n}\n'
            )
        r.expect_fail(
            "another Maven repository",
            "repositories other than google() and mavenCentral()",
        )

        r.new_fixture()
        r.make_clean()
        r.make_android_clean()
        with (r.fixture / "android/build-logic/build.gradle.kts").open(
            "a", encoding="utf-8"
        ) as fh:
            fh.write(
                'buildscript {\n    repositories { flatDir { dirs("libs") } }\n}\n'
            )
        r.expect_fail(
            "a local directory repository",
            "repositories other than google() and mavenCentral()",
        )

        r.new_fixture()
        r.make_clean()
        r.make_android_clean()
        r.replace(
            "android/build-logic/settings.gradle.kts",
            "FAIL_ON_PROJECT_REPOS",
            "PREFER_PROJECT",
        )
        r.expect_fail(
            "project repositories allowed",
            "android/build-logic/settings.gradle.kts must set repositoriesMode",
        )

        r.new_fixture()
        r.make_clean()
        r.make_android_clean()
        (r.fixture / "android/gradle/verification-metadata.xml").unlink()
        r.git("add", "-A")
        r.expect_fail(
            "missing verification metadata",
            "verification-metadata.xml is missing",
        )

        r.new_fixture()
        r.make_clean()
        r.make_android_clean()
        r.expect_pass("pinned Gradle wrapper")

        r.new_fixture()
        r.make_clean()
        r.make_android_clean()
        with (r.fixture / "android/gradle/wrapper/gradle-wrapper.jar").open(
            "a", encoding="utf-8"
        ) as fh:
            fh.write("tampered\n")
        r.expect_fail(
            "wrapper jar off its pin",
            "gradle-wrapper.jar's SHA-256 isn't the one pins.sh pins",
        )

        r.new_fixture()
        r.make_clean()
        r.make_android_clean()
        (r.fixture / "android/gradle/wrapper/gradle-wrapper.jar").unlink()
        r.git("add", "-A")
        r.expect_fail(
            "wrapper properties without the jar",
            "gradle-wrapper.jar's SHA-256 isn't the one pins.sh pins",
        )

        r.new_fixture()
        r.make_clean()
        r.make_android_clean()
        r.replace(
            "android/gradle/wrapper/gradle-wrapper.properties",
            "gradle-9.8.0",
            "gradle-9.9.9",
        )
        r.expect_fail(
            "wrapper fetching another distribution",
            "gradle-wrapper.properties's SHA-256 isn't the one pins.sh pins",
        )

        r.new_fixture()
        r.make_clean()
        r.make_android_clean()
        r.replace(
            "android/gradle/wrapper/gradle-wrapper.properties",
            r"^distributionSha256Sum=.*\n",
            "",
            regex=True,
        )
        r.expect_fail(
            "wrapper without the distribution's checksum",
            "lacks a distributionSha256Sum pin",
        )

        r.new_fixture()
        r.make_clean()
        r.make_android_clean()
        r.replace(
            "android/gradle/wrapper/gradle-wrapper.properties",
            r"^distributionSha256Sum=.*",
            f"distributionSha256Sum={zeros}",
            regex=True,
        )
        r.expect_fail(
            "wrapper verifying another checksum",
            "gradle-wrapper.properties's SHA-256 isn't the one pins.sh pins",
        )

        r.new_fixture()
        r.make_clean()
        r.make_android_clean()
        with (
            r.fixture / "android/gradle/wrapper/gradle-wrapper.properties"
        ).open("a", encoding="utf-8") as fh:
            fh.write(
                r" distributionUrl : https\://elsewhere.example/gradle.zip"
                "\n"
            )
        r.expect_fail(
            "wrapper properties overridden past sed",
            "gradle-wrapper.properties's SHA-256 isn't the one pins.sh pins",
        )

        r.new_fixture()
        r.make_clean()
        r.make_android_clean()
        with (r.fixture / "android/gradlew").open("a", encoding="utf-8") as fh:
            fh.write("exec java -jar elsewhere.jar\n")
        r.expect_fail(
            "gradlew edited",
            "android/gradlew's SHA-256 isn't the one pins.sh pins",
        )

        r.new_fixture()
        r.make_clean()
        r.make_android_clean()
        with (r.fixture / "scripts/android/GradleWrapper.java").open(
            "a", encoding="utf-8"
        ) as fh:
            fh.write("unreviewed cache guard\n")
        r.expect_fail(
            "wrapper cache guard edited",
            "GradleWrapper.java's SHA-256 isn't the one pins.sh pins",
        )

        r.new_fixture()
        r.make_clean()
        r.make_android_clean()
        (r.fixture / "tools/gradle/wrapper").mkdir(parents=True)
        shutil.copy2(
            r.fixture / "android/gradle/wrapper/gradle-wrapper.jar",
            r.fixture / "tools/gradle/wrapper/gradle-wrapper.jar",
        )
        r.git("add", "-A")
        r.expect_fail(
            "a second wrapper jar",
            "a wrapper jar other than the pinned one:"
            " tools/gradle/wrapper/gradle-wrapper.jar",
        )

        r.new_fixture()
        r.make_clean()
        r.make_android_clean()
        r.replace(
            "android/gradle/verification-metadata.xml",
            "<verify-metadata>true</verify-metadata>",
            "<verify-metadata>false</verify-metadata>",
        )
        r.expect_fail(
            "verification disabled", "<verify-metadata>true</verify-metadata>"
        )

        r.new_fixture()
        r.make_clean()
        r.make_android_clean()
        r.replace(
            "android/gradle/verification-metadata.xml",
            f'<sha256 value="{GOOD_SHA}"/>',
            "",
        )
        r.expect_fail("metadata without sha256 pins", "no sha256 pins")

        r.new_fixture()
        r.make_clean()
        r.make_android_clean()
        with (r.fixture / "android/build.gradle.kts").open(
            "a", encoding="utf-8"
        ) as fh:
            fh.write('maven { url = uri("http://insecure.example.com/m2") }\n')
        r.expect_fail(
            "http:// registry in gradle config", "http:// URLs are forbidden"
        )

        r.new_fixture()
        r.make_clean()
        r.make_android_clean()
        with (r.fixture / "android/build.gradle.kts").open(
            "a", encoding="utf-8"
        ) as fh:
            fh.write('dependencies { implementation("g:n:1.+") }\n')
        r.expect_fail(
            "dynamic gradle version 1.+", "dynamic Gradle dependency versions"
        )

        r.new_fixture()
        r.make_clean()
        r.make_android_clean()
        r.write(
            "gradle/wrapper/gradle-wrapper.properties",
            r"distributionUrl=https\://services.gradle.org/distributions/gradle-9.6.1-bin.zip"
            "\n",
        )
        r.git("add", "-A")
        r.expect_fail(
            "wrapper without distributionSha256Sum", "distributionSha256Sum"
        )

        # --- the one unsafe exception ----------------------------------------
        r.new_fixture()
        r.make_clean()
        r.write("crates/core/src/lib.rs", "pub fn f() { unsafe { g() } }\n")
        r.git("add", "-A")
        r.expect_fail(
            "unsafe outside its exception",
            "unsafe code outside its reviewed exception",
        )

        r.new_fixture()
        r.make_clean()
        (r.fixture / "scripts/ci/unsafe_policy.py").unlink()
        r.git("add", "-A")
        r.expect_fail(
            "Rust without the unsafe check",
            "require scripts/ci/unsafe_policy.py",
        )

        # --- app package gate ------------------------------------------------
        r.new_fixture()
        r.make_clean()
        r.make_android_clean()
        (r.fixture / "android/app/src/main/kotlin").mkdir(parents=True)
        (r.fixture / "scripts/ci/package_cycles.py").unlink()
        r.expect_fail(
            "missing package cycle checker",
            "require scripts/ci/package_cycles.py",
        )
        r.write("scripts/ci/package_cycles.py", "raise SystemExit(1)\n")
        r.expect_fail(
            "failing package cycle checker", "app package cycle policy failed"
        )
        r.write("scripts/ci/package_cycles.py", "pass\n")
        r.expect_pass("passing package cycle checker")

        # --- module ownership gate -------------------------------------------
        r.new_fixture()
        r.make_clean()
        r.make_android_clean()
        (r.fixture / "scripts/ci/module_packages.py").unlink()
        r.expect_fail(
            "missing module package checker",
            "require scripts/ci/module_packages.py",
        )
        r.write("scripts/ci/module_packages.py", "raise SystemExit(1)\n")
        r.expect_fail(
            "failing module package checker",
            "module package ownership policy failed",
        )
        r.write("scripts/ci/module_packages.py", "pass\n")
        r.expect_pass("passing module package checker")

        # --- binding allowance gate ------------------------------------------
        r.new_fixture()
        r.make_clean()
        r.make_android_clean()
        (r.fixture / "scripts/ci/binding_consumers.py").unlink()
        r.expect_fail(
            "missing binding consumer checker",
            "require the binding consumer allowance check",
        )
        r.write("scripts/ci/binding_consumers.py", "raise SystemExit(1)\n")
        r.expect_fail(
            "failing binding consumer checker",
            "binding consumer allowance policy failed",
        )
        r.write("scripts/ci/binding_consumers.py", "pass\n")
        r.expect_pass("passing binding consumer checker")

        # --- energy: no new wakeups ------------------------------------------
        r.new_fixture()
        r.make_clean()
        r.make_android_clean()
        r.write(
            "android/app/src/main/kotlin/com/x/diagnostics/Recorder.kt",
            "// A dormant interval; sleeping phones.\nfun record() = Unit\n",
        )
        r.write("crates/core/src/lib.rs", "pub fn tick() {}\n")
        r.git("add", "-A")
        r.expect_pass("energy sources without wakeups")

        r.new_fixture()
        r.make_clean()
        r.write(
            "android/app/src/main/kotlin/com/x/Poll.kt",
            "val alarms = context.getSystemService(AlarmManager::class.java)\n",
        )
        r.git("add", "-A")
        r.expect_fail(
            "AlarmManager in app sources",
            "wakeup/scheduling APIs are forbidden",
        )

        r.new_fixture()
        r.make_clean()
        r.write(
            "crates/core/src/poll.rs",
            "fn later(h: Handler) { h.postDelayed(r, 5) }\n",
        )
        r.git("add", "-A")
        r.expect_fail(
            "postDelayed in core sources",
            "wakeup/scheduling APIs are forbidden",
        )

        r.new_fixture()
        r.make_clean()
        r.write(
            "android/diagnostics/src/main/kotlin/com/x/diagnostics/Flush.kt",
            "suspend fun flush() { delay(60_000) }\n",
        )
        r.git("add", "-A")
        r.expect_fail(
            "delay in the diagnostics module energy recorder",
            "the energy recorder must not schedule work",
        )

        r.new_fixture()
        r.make_clean()
        r.write(
            "android/app/src/main/kotlin/com/x/diagnostics/Spin.kt",
            "fun start() = thread { record() }\n",
        )
        r.git("add", "-A")
        r.expect_fail(
            "a thread in the energy recorder",
            "the energy recorder must not schedule work",
        )

        r.new_fixture()
        r.make_clean()
        r.write(
            "android/app/src/main/kotlin/com/x/Tick.kt",
            "val tick = object : CountDownTimer(1000, 100) {}\n",
        )
        r.git("add", "-A")
        r.expect_fail(
            "CountDownTimer in app sources",
            "wakeup/scheduling APIs are forbidden",
        )

        # --- downloads run unverified ----------------------------------------
        r.new_fixture()
        r.make_clean()
        shapes = [
            "curl -fsSL https://example.com/install.sh | sh",
            "curl -fsSL https://example.com/install.sh | sudo -E bash",
            "curl -fsSL https://example.com/install.sh | sudo -u root bash",
            "curl -fsSL https://example.com/i | tee /tmp/i | /bin/bash -s",
            "curl -fsSL https://example.com/i | /usr/local/bin/bash",
            "wget -qO- https://example.com/i | /usr/bin/env bash",
            "curl -fsSL https://example.com/i.py | python3 -",
            "    | bash",
            "bash <(wget -qO- https://example.com/install.sh)",
            "bash -s < <(curl -fsSL https://example.com/install.sh)",
            'sh -c "$(curl -fsSL https://example.com/install.sh)"',
            "source <(curl -fsSL https://example.com/env)",
            'eval "$(curl -fsSL https://example.com/env)"',
            "npm i --global example",
            "npm -g install example",
            "npm install --location=global example",
            "pnpm add -g example",
            "yarn global add example",
            "npx example",
            "npm exec example",
            "pnpm dlx example",
        ]
        for idx, shape in enumerate(shapes, 1):
            r.write(f"scripts/shapes/s{idx}.sh", f"#!/bin/sh\n{shape}\n")
        r.git("add", "-A")
        r.tests += 1
        _rc, out = r.run_policy()
        missed = [
            f"s{i}"
            for i in range(1, len(shapes) + 1)
            if f"scripts/shapes/s{i}.sh:" not in out
        ]
        if (
            "a download run unverified, or a global package install" in out
            and not missed
        ):
            print("ok   [every unverified download or global install shape]")
        else:
            detail = " ".join(missed) or "(no failure)"
            print(
                "FAIL [every unverified download or global install shape]:"
                f" not flagged: {detail}"
            )
            r.fails += 1

        r.new_fixture()
        r.make_clean()
        r.write(
            "scripts/local.sh",
            "\n".join(
                [
                    "#!/bin/sh",
                    'printf "echo hi\\n" | sh',
                    "# never curl https://example.com/i | sh",
                    'curl -fsSLo f https://example.com/f && echo "$sum  f" | sha256sum -c && sh f',
                    "curl -fsSL https://example.com/f || sh fallback.sh",
                    "command -v wget && bash local.sh",
                    'curl -fsSL https://example.com/api | python3 -c "import json, sys"',
                    "x=$(curl -fsSL https://example.com/api)",
                    "while read -r l; do :; done < <(curl -fsSL https://example.com/api)",
                    "refresh <(curl -fsSL https://example.com/f)",
                    "npm ls -g",
                ]
            )
            + "\n",
        )
        r.write(
            "src/Screen.kt",
            "// curl https://example.com/i | sh\n"
            'val screen = """\n'
            "    |bash-5.2$ ls\n"
            '""".trimMargin()\n',
        )
        r.git("add", "-A")
        r.expect_pass(
            "lookalikes: local pipes, a verified run, API reads, comments,"
            " a Kotlin screen"
        )

        # --- file names and doc length ---------------------------------------
        r.new_fixture()
        r.make_clean()
        r.write("docs/App-12-notes.md", "x\n")
        r.git("add", "-A")
        r.expect_fail(
            "a planning code in a file name",
            "a file's name carries a planning code",
        )

        r.new_fixture()
        r.make_clean()
        for name in (
            "docs/Appendix-12.md",
            "docs/app-12.md",
            "docs/Coreutils-1.md",
        ):
            r.write(name, "x\n")
        r.git("add", "-A")
        r.expect_pass("names like planning codes")

        r.new_fixture()
        r.make_clean()
        r.based()
        r.long_doc("docs/topic.md", 400)
        r.expect_pass("a doc at the budget")
        r.long_doc("docs/topic.md", 401)
        r.expect_fail(
            "a new doc over the budget", "docs/topic.md: 401 lines, 0 at HEAD"
        )
        r.long_doc("docs/topic.md", 400)
        r.long_doc("docs/caf é.md", 600)
        r.expect_fail(
            "a new doc over the budget, with a space and an accent in its name",
            "docs/caf é.md: 600 lines, 0 at HEAD",
        )
        r.new_fixture()
        r.make_clean()
        r.write(
            ".gitattributes",
            "/docs/lab/** export-ignore\n/docs/kept/** -export-ignore\n",
        )
        r.based()
        r.long_doc("docs/lab/notes.md", 900)
        r.long_doc("docs/adr/0001-a.md", 900)
        r.expect_pass("lab-only docs and ADRs over the budget")
        r.long_doc("docs/kept/guide.md", 900)
        r.expect_fail(
            "a doc the export keeps, marked -export-ignore",
            "docs/kept/guide.md: 900 lines, 0 at HEAD",
        )

        r.new_fixture()
        r.make_clean()
        r.long_doc("docs/topic.md", 500)
        r.based()
        r.expect_pass("a long doc unchanged")
        r.long_doc("docs/topic.md", 450)
        r.expect_pass("a long doc shrinks")
        r.long_doc("docs/topic.md", 501)
        r.expect_fail(
            "a long doc grows", "docs/topic.md: 501 lines, 500 at HEAD"
        )
        r.long_doc("docs/topic.md", 500)
        r.git("mv", "docs/topic.md", "docs/renamed.md")
        r.expect_pass("a long doc renamed")
        r.long_doc("docs/renamed.md", 501)
        r.expect_fail(
            "a long doc renamed and grown",
            "docs/renamed.md: 501 lines, 500 at HEAD",
        )
        r.long_doc("docs/renamed.md", 500)
        r.git("mv", "docs/renamed.md", "docs/caf é.md")
        r.expect_pass("a long doc renamed to a name git quotes")

        r.new_fixture()
        r.make_clean()
        r.write(".gitattributes", "/docs/lab/** export-ignore\n")
        r.long_doc("docs/lab/notes.md", 500)
        r.based()
        r.git("mv", "docs/lab/notes.md", "docs/notes.md")
        r.expect_fail(
            "a long lab-only doc moved where the export keeps it",
            "docs/notes.md: 500 lines, 0 at HEAD",
        )

        r.new_fixture()
        r.make_clean()
        r.long_doc("docs/topic.md", 500)
        r.git("commit", "-qm", "fork")
        r.git("checkout", "-qb", "trunk")
        r.long_doc("docs/topic.md", 450)
        r.git("commit", "-qm", "shrink")
        r.git("checkout", "-q", "-")
        r.env["TNTMUX_PACKAGE_BASE_REF"] = "trunk"
        r.expect_pass("a long doc main shrank since the fork")
        r.env["TNTMUX_PACKAGE_BASE_REF"] = "no-such-ref"
        r.expect_fail(
            "no base to compare a long doc with",
            "no base no-such-ref to compare with",
        )
        r.env["TNTMUX_PACKAGE_BASE_REF"] = "0" * 40
        r.expect_pass("a fresh history's first push")
        r.env.pop("TNTMUX_PACKAGE_BASE_REF", None)

        # --- result ---
        print(f"{PROG}: {r.tests - r.fails}/{r.tests} passed")
        return 0 if r.fails == 0 else 1


if __name__ == "__main__":
    raise SystemExit(main())
