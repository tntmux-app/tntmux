"""Unit tests for `scripts/toolchain/pins.py` and `scripts/toolchain/install.py`."""

import ast
import hashlib
import importlib.util
import io
import os
from pathlib import Path
import shutil
import subprocess
import sys
import tarfile
import tempfile
import threading
import unittest
import zipfile

ROOT = Path(__file__).resolve().parents[2]
PINS_PATH = ROOT / "scripts/toolchain/pins.py"
INSTALL_PATH = ROOT / "scripts/toolchain/install.py"


def load_module(name, path):
    spec = importlib.util.spec_from_file_location(name, path)
    mod = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(mod)
    return mod


pins_mod = load_module("tntmux_test_toolchain_pins", PINS_PATH)
install_mod = load_module("tntmux_test_toolchain_install", INSTALL_PATH)


def sha256_bytes(data):
    return hashlib.sha256(data).hexdigest()


def make_zip(entries):
    """Builds a zip preserving executable bits on scripts."""
    buf = io.BytesIO()
    with zipfile.ZipFile(buf, "w", compression=zipfile.ZIP_DEFLATED) as zf:
        for name, content, mode in entries:
            info = zipfile.ZipInfo(name)
            info.external_attr = (mode & 0xFFFF) << 16
            zf.writestr(
                info,
                content.encode("utf-8")
                if isinstance(content, str)
                else content,
            )
    return buf.getvalue()


def make_tar_gz(entries):
    buf = io.BytesIO()
    with tarfile.open(fileobj=buf, mode="w:gz") as tf:
        for name, content, mode in entries:
            raw = (
                content.encode("utf-8") if isinstance(content, str) else content
            )
            info = tarfile.TarInfo(name)
            info.size = len(raw)
            info.mode = mode
            tf.addfile(info, io.BytesIO(raw))
    return buf.getvalue()


FAKE_CURL = r"""#!/usr/bin/env bash
set -eu
out=
while [ $# -gt 1 ]; do
    if [ "$1" = -o ]; then out=$2; shift; fi
    shift
done
url=$1
file=${url##*/}
printf '%s\n' "$file" >> "$SERVE/log"
if [ -n "${CURL_BARRIER:-}" ]; then
    case ",$CURL_BARRIER," in
        *,"$file",*)
            : > "$SERVE/arrived-$file"
            IFS=, read -ra peers <<< "$CURL_BARRIER"
            for _ in $(seq 1 500); do
                ready=1
                for peer in "${peers[@]}"; do
                    if [ ! -e "$SERVE/arrived-$peer" ]; then
                        ready=0
                        break
                    fi
                done
                if [ "$ready" -eq 1 ]; then break; fi
                sleep 0.01
            done
            for peer in "${peers[@]}"; do
                if [ ! -e "$SERVE/arrived-$peer" ]; then
                    echo "barrier timed out waiting for $peer" >&2
                    exit 99
                fi
            done
            ;;
    esac
fi
if [ ! -f "$SERVE/$file" ]; then
    echo "missing fixture file: $file" >&2
    exit 22
fi
cp "$SERVE/$file" "$out"
"""

FAKE_UNAME = r"""#!/usr/bin/env bash
case "${1:-}" in
    -s) echo Linux ;;
    -m) echo x86_64 ;;
    *) echo Linux ;;
esac
"""


class FakeToolchainRepo:
    """Throwaway checkout with `install.py`, synthetic `pins.py`, and archives."""

    def __init__(self, base):
        self.base = Path(base)
        self.repo = self.base / "repo"
        self.serve = self.base / "serve"
        self.bin_dir = self.base / "bin"
        self.root = self.base / "toolchain"
        self.downloads = self.base / "downloads"
        for folder in (
            self.repo / "scripts/toolchain/sdk",
            self.serve,
            self.bin_dir,
        ):
            folder.mkdir(parents=True, exist_ok=True)
        shutil.copy2(INSTALL_PATH, self.repo / "scripts/toolchain/install.py")
        (self.repo / "scripts/toolchain/install.py").chmod(0o755)
        (self.repo / "rust-toolchain.toml").write_text(
            '[toolchain]\nchannel = "1.99.0"\n', encoding="utf-8"
        )
        for name, body in (("curl", FAKE_CURL), ("uname", FAKE_UNAME)):
            tool = self.bin_dir / name
            tool.write_text(body, encoding="utf-8")
            tool.chmod(0o755)
        self.pins = {}
        self._build_default_archives()
        self.write_pins()

    def _add_archive(
        self, name, filename, data, top, path, version, sdk_xml=False
    ):
        (self.serve / filename).write_bytes(data)
        self.pins[name] = {
            "url": f"https://downloads.example/{filename}",
            "sha256": sha256_bytes(data),
            "file": filename,
            "top": top,
            "path": path,
            "version": version,
        }
        if sdk_xml:
            pkg_path = path.removeprefix("android-sdk/").replace("/", ";")
            (self.repo / f"scripts/toolchain/sdk/{name}.xml").write_text(
                f'<repo><localPackage path="{pkg_path}"/></repo>\n',
                encoding="utf-8",
            )

    def _add_raw(self, name, filename, data, path, version, executable=False):
        (self.serve / filename).write_bytes(data)
        rec = {
            "url": f"https://downloads.example/{filename}",
            "sha256": sha256_bytes(data),
            "file": filename,
            "path": path,
            "version": version,
        }
        if executable:
            rec["executable"] = True
        self.pins[name] = rec

    def _build_default_archives(self):
        self._add_archive(
            "jdk",
            "jdk.tar.gz",
            make_tar_gz(
                [
                    (
                        "jdk-top/bin/java",
                        '#!/bin/sh\necho "openjdk 21.0.12.1+1" >&2\n',
                        0o755,
                    )
                ]
            ),
            "jdk-top",
            "jdk",
            "21.0.12.1+1",
        )
        self._add_archive(
            "shellcheck",
            "shellcheck.tar.gz",
            make_tar_gz(
                [
                    (
                        "sc-top/shellcheck",
                        '#!/bin/sh\necho "version: 0.11.0"\n',
                        0o755,
                    )
                ]
            ),
            "sc-top",
            "shellcheck",
            "0.11.0",
        )
        self._add_raw(
            "shfmt",
            "shfmt-bin",
            b'#!/bin/sh\necho "v3.14.1"\n',
            "shfmt/shfmt",
            "v3.14.1",
            executable=True,
        )
        self._add_raw(
            "dprint-plugin-markdown",
            "markdown.wasm",
            b"wasm-bytes",
            "dprint-plugins/markdown.wasm",
            "0.29.0",
        )
        self._add_archive(
            "dprint",
            "dprint.zip",
            make_zip([("dprint", '#!/bin/sh\necho "dprint 0.65.0"\n', 0o755)]),
            ".",
            "dprint",
            "0.65.0",
        )
        rustup_init = (
            "#!/usr/bin/env bash\n"
            "set -eu\n"
            'mkdir -p "$CARGO_HOME/bin"\n'
            "cat > \"$CARGO_HOME/bin/rustup\" <<'EOF'\n"
            "#!/usr/bin/env bash\n"
            "set -eu\n"
            'if [ "${1:-}" = "--version" ]; then echo "rustup 1.29.2 (fake)"; exit 0; fi\n'
            'printf "rustup %s\\n" "$*" >> "$SERVE/rust-events"\n'
            'if [ "${1:-}" = "default" ]; then : > "$CARGO_HOME/rust-ready"; fi\n'
            "EOF\n"
            "cat > \"$CARGO_HOME/bin/rustc\" <<'EOF'\n"
            "#!/usr/bin/env bash\n"
            'echo "rustc 1.99.0 (fake)"\n'
            "EOF\n"
            "cat > \"$CARGO_HOME/bin/cargo\" <<'EOF'\n"
            "#!/usr/bin/env bash\n"
            "set -eu\n"
            'if [ "${1:-}" = "install" ] && [ "${2:-}" = "--list" ]; then\n'
            '  echo "cargo-ndk v4.1.2:"\n'
            "  exit 0\n"
            "fi\n"
            'if [ ! -f "$CARGO_HOME/rust-ready" ]; then\n'
            '  echo "cargo ran before rustup default" >&2\n'
            "  exit 88\n"
            "fi\n"
            'printf "cargo %s\\n" "$*" >> "$SERVE/rust-events"\n'
            'printf "#!/bin/sh\\necho cargo-ndk 4.1.2\\n" > "$CARGO_HOME/bin/cargo-ndk"\n'
            'chmod +x "$CARGO_HOME/bin/cargo-ndk"\n'
            "EOF\n"
            'chmod +x "$CARGO_HOME/bin/rustup" "$CARGO_HOME/bin/rustc" "$CARGO_HOME/bin/cargo"\n'
        ).encode("utf-8")
        (self.serve / "rustup-init-1.29.2").write_bytes(rustup_init)
        self.pins["rustup-init"] = {
            "url": "https://downloads.example/rustup-init-1.29.2",
            "sha256": sha256_bytes(rustup_init),
            "file": "rustup-init-1.29.2",
            "version": "1.29.2",
        }

        sdk_specs = (
            (
                "cmdline-tools",
                "cmdline-tools",
                "android-sdk/cmdline-tools/23.0",
                "23.0",
                [("cmdline-tools/bin/avdmanager", "#!/bin/sh\n", 0o755)],
            ),
            (
                "platform-tools",
                "platform-tools",
                "android-sdk/platform-tools",
                "37.0.1",
                [("platform-tools/adb", "#!/bin/sh\n", 0o755)],
            ),
            (
                "build-tools",
                "android-37.0",
                "android-sdk/build-tools/37.0.0",
                "37.0.0",
                [],
            ),
            (
                "platform",
                "android-37.2",
                "android-sdk/platforms/android-37.2",
                "1",
                [],
            ),
            ("ndk", "android-ndk-r30", "android-sdk/ndk/30.0.1", "30.0.1", []),
            ("cmake", ".", "android-sdk/cmake/4.1.2", "4.1.2", []),
            ("emulator", "emulator", "android-sdk/emulator", "37.2.12", []),
            (
                "system-image",
                "x86_64",
                "android-sdk/system-images/android-36/google_apis/x86_64",
                "7",
                [],
            ),
            (
                "system-image-37",
                "x86_64",
                "android-sdk/system-images/android-37.0/google_apis/x86_64",
                "7",
                [],
            ),
        )
        for name, top, rel_path, version, extra in sdk_specs:
            props_name = (
                "source.properties"
                if top == "."
                else f"{top}/source.properties"
            )
            entries = [(props_name, f"Pkg.Revision={version}\n", 0o644), *extra]
            self._add_archive(
                name,
                f"{name}.zip",
                make_zip(entries),
                top,
                rel_path,
                version,
                sdk_xml=True,
            )

    def write_pins(self):
        text = (
            "VALE_GRAMMARS = ()\n"
            f"ARCHIVES = {tuple(self.pins.keys())!r}\n"
            'RAW_FILES = ("shfmt", "dprint-plugin-markdown")\n'
            'UNPACKED = tuple(n for n in ARCHIVES if n not in ("rustup-init", *RAW_FILES))\n'
            'SDK_MINIMAL = ("cmdline-tools", "platform-tools", "build-tools", "platform")\n'
            'SDK_NATIVE = ("ndk", "cmake")\n'
            "SDK = SDK_MINIMAL + SDK_NATIVE\n"
            'EMULATOR_36 = ("emulator", "system-image")\n'
            'EMULATOR_37 = ("emulator", "system-image-37")\n'
            "EMULATOR = tuple(dict.fromkeys((*EMULATOR_36, *EMULATOR_37)))\n"
            'CRATES = {"cargo-ndk": "4.1.2"}\n'
            'RUST_TARGETS = ("aarch64-linux-android", "x86_64-linux-android")\n'
            f"ARCHIVE_PINS = {self.pins!r}\n"
        )
        (self.repo / "scripts/toolchain/pins.py").write_text(
            text, encoding="utf-8"
        )

    def run(self, *args, extra_env=None):
        env = dict(os.environ)
        env["PATH"] = f"{self.bin_dir}:{env.get('PATH', '')}"
        env["SERVE"] = str(self.serve)
        env["TNTMUX_TOOLCHAIN_ROOT"] = str(self.root)
        env["TNTMUX_TOOLCHAIN_DOWNLOADS"] = str(self.downloads)
        if extra_env:
            env.update(extra_env)
        return subprocess.run(
            [
                sys.executable,
                str(self.repo / "scripts/toolchain/install.py"),
                *args,
            ],
            cwd=self.repo,
            env=env,
            capture_output=True,
            text=True,
            timeout=30,
        )

    def fetched(self):
        log = self.serve / "log"
        if not log.is_file():
            return []
        return log.read_text(encoding="utf-8").splitlines()


class ToolchainPinsAndSetsTests(unittest.TestCase):
    def test_pins_define_slim_sets_compatible_with_full_sets(self):
        self.assertEqual(
            ("cmdline-tools", "platform-tools", "build-tools", "platform"),
            pins_mod.SDK_MINIMAL,
        )
        self.assertEqual(("ndk", "cmake"), pins_mod.SDK_NATIVE)
        self.assertEqual(
            pins_mod.SDK_MINIMAL + pins_mod.SDK_NATIVE, pins_mod.SDK
        )
        self.assertNotIn("ndk", pins_mod.SDK_MINIMAL)
        self.assertNotIn("cmake", pins_mod.SDK_MINIMAL)
        self.assertEqual(("emulator", "system-image"), pins_mod.EMULATOR_36)
        self.assertEqual(("emulator", "system-image-37"), pins_mod.EMULATOR_37)
        self.assertEqual(
            ("emulator", "system-image", "system-image-37"), pins_mod.EMULATOR
        )
        for name in (*pins_mod.SDK, *pins_mod.EMULATOR):
            self.assertIn(name, pins_mod.ARCHIVE_PINS)
            self.assertTrue(
                (ROOT / f"scripts/toolchain/sdk/{name}.xml").is_file(), name
            )

    def test_expand_sdk_packages_handles_slim_full_and_overlapping_sets(self):
        pins = install_mod.load_pins()
        cases = (
            ({"jdk"}, []),
            (
                {"sdk-minimal"},
                ["cmdline-tools", "platform-tools", "build-tools", "platform"],
            ),
            ({"sdk-native"}, ["ndk", "cmake"]),
            (
                {"sdk"},
                [
                    "cmdline-tools",
                    "platform-tools",
                    "build-tools",
                    "platform",
                    "ndk",
                    "cmake",
                ],
            ),
            (
                {"sdk-minimal", "sdk-native"},
                [
                    "cmdline-tools",
                    "platform-tools",
                    "build-tools",
                    "platform",
                    "ndk",
                    "cmake",
                ],
            ),
            (
                {"sdk", "platform", "build-tools"},
                [
                    "cmdline-tools",
                    "platform-tools",
                    "build-tools",
                    "platform",
                    "ndk",
                    "cmake",
                ],
            ),
            ({"platform", "build-tools"}, ["build-tools", "platform"]),
            ({"platform", "sdk-native"}, ["platform", "ndk", "cmake"]),
            ({"emulator-36"}, ["emulator", "system-image"]),
            ({"emulator-37"}, ["emulator", "system-image-37"]),
            ({"emulator"}, ["emulator", "system-image", "system-image-37"]),
            (
                {"emulator-36", "emulator-37"},
                ["emulator", "system-image", "system-image-37"],
            ),
            (
                {"sdk-minimal", "emulator-36"},
                [
                    "cmdline-tools",
                    "platform-tools",
                    "build-tools",
                    "platform",
                    "emulator",
                    "system-image",
                ],
            ),
        )
        for wanted, expected in cases:
            with self.subTest(wanted=sorted(wanted)):
                self.assertEqual(
                    expected, install_mod.expand_sdk_packages(wanted, pins)
                )

    def test_scripts_parse_for_macos_python_3_9(self):
        for path in (PINS_PATH, INSTALL_PATH):
            with self.subTest(path=path.name):
                ast.parse(
                    path.read_text(encoding="utf-8"),
                    filename=str(path),
                    feature_version=(3, 9),
                )


class ToolchainInstallParallelTests(unittest.TestCase):
    def test_parallel_install_overlaps_downloads_and_keeps_deterministic_output(
        self,
    ):
        with tempfile.TemporaryDirectory() as tmp:
            fixture = FakeToolchainRepo(tmp)
            # A serial installer deadlocks on this two-file download barrier.
            result = fixture.run(
                "--env",
                "jdk",
                "shellcheck",
                "shfmt",
                "sdk-minimal",
                extra_env={"CURL_BARRIER": "jdk.tar.gz,shellcheck.tar.gz"},
            )
            self.assertEqual(0, result.returncode, result.stderr)
            self.assertEqual(
                {
                    "jdk.tar.gz",
                    "shellcheck.tar.gz",
                    "shfmt-bin",
                    "cmdline-tools.zip",
                    "platform-tools.zip",
                    "build-tools.zip",
                    "platform.zip",
                },
                set(fixture.fetched()),
            )
            # Deterministic stderr order matches canonical task order.
            installing_lines = [
                line
                for line in result.stderr.splitlines()
                if ": installing " in line
            ]
            self.assertEqual(
                [
                    "jdk",
                    "shellcheck",
                    "shfmt",
                    "cmdline-tools",
                    "platform-tools",
                    "build-tools",
                    "platform",
                ],
                [
                    line.split(": installing ", 1)[1].split(" ", 1)[0]
                    for line in installing_lines
                ],
            )
            self.assertIn(
                "install.py: OK (jdk shellcheck shfmt sdk-minimal)",
                result.stderr,
            )
            # sdk-minimal exports ANDROID_HOME and platform-tools/cmdline-tools
            # PATH entries, without NDK variables.
            self.assertIn("export JAVA_HOME=", result.stdout)
            self.assertIn("export ANDROID_HOME=", result.stdout)
            self.assertIn("export ANDROID_SDK_ROOT=", result.stdout)
            self.assertNotIn("ANDROID_NDK_HOME", result.stdout)
            self.assertNotIn("ANDROID_NDK_ROOT", result.stdout)
            self.assertIn("android-sdk/platform-tools", result.stdout)
            self.assertIn("android-sdk/cmdline-tools/23.0/bin", result.stdout)
            self.assertFalse((fixture.root / "android-sdk/ndk").exists())
            self.assertFalse((fixture.root / "android-sdk/cmake").exists())
            for pkg in (
                "cmdline-tools",
                "platform-tools",
                "build-tools",
                "platform",
            ):
                dest = fixture.root / fixture.pins[pkg]["path"]
                self.assertTrue((dest / "package.xml").is_file(), pkg)
                self.assertEqual(
                    fixture.pins[pkg]["sha256"],
                    (fixture.root / ".stamps" / pkg).read_text().strip(),
                )
            # Warm re-run fetches nothing.
            before_count = len(fixture.fetched())
            warm = fixture.run(
                "--env", "jdk", "shellcheck", "shfmt", "sdk-minimal"
            )
            self.assertEqual(0, warm.returncode, warm.stderr)
            self.assertEqual(before_count, len(fixture.fetched()))
            self.assertEqual(result.stdout, warm.stdout)

    def test_slim_sdk_and_emulator_sets_install_only_requested_packages(self):
        cases = (
            (
                ("sdk-native",),
                {"ndk.zip", "cmake.zip"},
                {
                    "ANDROID_HOME",
                    "ANDROID_SDK_ROOT",
                    "ANDROID_NDK_HOME",
                    "ANDROID_NDK_ROOT",
                },
                [],
            ),
            (
                ("sdk",),
                {
                    "cmdline-tools.zip",
                    "platform-tools.zip",
                    "build-tools.zip",
                    "platform.zip",
                    "ndk.zip",
                    "cmake.zip",
                },
                {
                    "ANDROID_HOME",
                    "ANDROID_SDK_ROOT",
                    "ANDROID_NDK_HOME",
                    "ANDROID_NDK_ROOT",
                },
                [
                    "android-sdk/cmdline-tools/23.0/bin",
                    "android-sdk/platform-tools",
                ],
            ),
            (
                ("emulator-36",),
                {"emulator.zip", "system-image.zip"},
                {"ANDROID_HOME", "ANDROID_SDK_ROOT"},
                [],
            ),
            (
                ("emulator-37",),
                {"emulator.zip", "system-image-37.zip"},
                {"ANDROID_HOME", "ANDROID_SDK_ROOT"},
                [],
            ),
            (
                ("emulator",),
                {"emulator.zip", "system-image.zip", "system-image-37.zip"},
                {"ANDROID_HOME", "ANDROID_SDK_ROOT"},
                [],
            ),
            (
                ("emulator-36", "emulator-37"),
                {"emulator.zip", "system-image.zip", "system-image-37.zip"},
                {"ANDROID_HOME", "ANDROID_SDK_ROOT"},
                [],
            ),
        )
        for (
            sets,
            expected_files,
            expected_vars,
            expected_path_suffixes,
        ) in cases:
            with self.subTest(sets=sets):
                with tempfile.TemporaryDirectory() as tmp:
                    fixture = FakeToolchainRepo(tmp)
                    gh_env = Path(tmp) / "gh_env"
                    gh_path = Path(tmp) / "gh_path"
                    gh_env.write_text("", encoding="utf-8")
                    gh_path.write_text("", encoding="utf-8")
                    result = fixture.run(
                        "--github-env",
                        *sets,
                        extra_env={
                            "GITHUB_ENV": str(gh_env),
                            "GITHUB_PATH": str(gh_path),
                        },
                    )
                    self.assertEqual(0, result.returncode, result.stderr)
                    self.assertEqual(expected_files, set(fixture.fetched()))
                    # Duplicate package fetches must never happen even for overlapping sets.
                    self.assertEqual(
                        len(expected_files), len(fixture.fetched())
                    )
                    env_keys = {
                        line.split("=", 1)[0]
                        for line in gh_env.read_text(
                            encoding="utf-8"
                        ).splitlines()
                        if "=" in line
                    }
                    self.assertEqual(
                        expected_vars | {"TNTMUX_TOOLCHAIN_ROOT"}, env_keys
                    )
                    path_lines = gh_path.read_text(
                        encoding="utf-8"
                    ).splitlines()
                    self.assertEqual(
                        [str(fixture.root / s) for s in expected_path_suffixes],
                        path_lines,
                    )

    def test_refuses_bad_sha256_path_traversal_and_revision_mismatch(self):
        with tempfile.TemporaryDirectory() as tmp:
            fixture = FakeToolchainRepo(tmp)
            (fixture.serve / "shellcheck.tar.gz").write_bytes(b"tampered")
            result = fixture.run("jdk", "shellcheck")
            self.assertNotEqual(0, result.returncode)
            self.assertIn(
                "SHA-256 mismatch for shellcheck (download removed; refusing)",
                result.stderr,
            )
            self.assertFalse((fixture.downloads / "shellcheck.tar.gz").exists())
            self.assertEqual([], list(fixture.root.glob(".unpack.*")))

        for bad_entry in ("../escape", "/etc/escape", "other-dir/file"):
            with self.subTest(entry=bad_entry):
                with tempfile.TemporaryDirectory() as tmp:
                    fixture = FakeToolchainRepo(tmp)
                    bad_zip = make_zip(
                        [
                            (
                                "android-37.2/source.properties",
                                "Pkg.Revision=1\n",
                                0o644,
                            ),
                            (bad_entry, "bad", 0o644),
                        ]
                    )
                    (fixture.serve / "platform.zip").write_bytes(bad_zip)
                    fixture.pins["platform"]["sha256"] = sha256_bytes(bad_zip)
                    fixture.write_pins()
                    result = fixture.run("platform")
                    self.assertNotEqual(0, result.returncode)
                    self.assertIn(
                        "platform: archive entries outside 'android-37.2'",
                        result.stderr,
                    )
                    self.assertFalse(
                        (
                            fixture.root / fixture.pins["platform"]["path"]
                        ).exists()
                    )
                    self.assertEqual([], list(fixture.root.glob(".unpack.*")))

        with tempfile.TemporaryDirectory() as tmp:
            fixture = FakeToolchainRepo(tmp)
            (fixture.serve / "shellcheck.tar.gz").unlink()
            result = fixture.run("jdk", "shellcheck")
            self.assertNotEqual(0, result.returncode)
            self.assertIn(
                "could not fetch https://downloads.example/shellcheck.tar.gz",
                result.stderr,
            )
            self.assertEqual([], list(fixture.downloads.glob("*.tmp.*")))

        with tempfile.TemporaryDirectory() as tmp:
            fixture = FakeToolchainRepo(tmp)
            bad_rev = make_zip(
                [("android-37.2/source.properties", "Pkg.Revision=9\n", 0o644)]
            )
            (fixture.serve / "platform.zip").write_bytes(bad_rev)
            fixture.pins["platform"]["sha256"] = sha256_bytes(bad_rev)
            fixture.write_pins()
            result = fixture.run("platform")
            self.assertNotEqual(0, result.returncode)
            self.assertIn("is at revision '9', not 1", result.stderr)

    def test_rust_installs_before_crates_and_overlaps_with_independent_archives(
        self,
    ):
        with tempfile.TemporaryDirectory() as tmp:
            fixture = FakeToolchainRepo(tmp)
            result = fixture.run(
                "--env",
                "jdk",
                "rust",
                "cargo-ndk",
                extra_env={"CURL_BARRIER": "jdk.tar.gz,rustup-init-1.29.2"},
            )
            self.assertEqual(0, result.returncode, result.stderr)
            events = (
                (fixture.serve / "rust-events")
                .read_text(encoding="utf-8")
                .splitlines()
            )
            default_idx = next(
                i
                for i, line in enumerate(events)
                if line.startswith("rustup default ")
            )
            cargo_idx = next(
                i
                for i, line in enumerate(events)
                if line.startswith("cargo install ")
            )
            self.assertLess(default_idx, cargo_idx)
            self.assertIn("export RUSTUP_HOME=", result.stdout)
            self.assertIn("export CARGO_HOME=", result.stdout)
            self.assertIn("export JAVA_HOME=", result.stdout)

    def test_run_parallel_cancels_queued_tasks_and_reports_first_error_in_order(
        self,
    ):
        started = []
        started_lock = threading.Lock()
        a_started = threading.Event()
        release_first = threading.Event()
        logs = []

        def task_a(log):
            with started_lock:
                started.append("a")
            log("log-a")
            a_started.set()
            release_first.wait(5)
            raise install_mod.InstallError("error-a", code=3)

        def task_b(log):
            with started_lock:
                started.append("b")
            a_started.wait(5)
            log("log-b")
            release_first.set()
            raise install_mod.InstallError("error-b", code=4)

        def task_c(log):
            with started_lock:
                started.append("c")
            log("log-c")

        with self.assertRaises(install_mod.InstallError) as raised:
            install_mod.run_parallel(
                [("a", task_a), ("b", task_b), ("c", task_c)],
                max_workers=2,
                log=logs.append,
            )
        # Task 'a' precedes 'b' in submission order even though 'b' failed first.
        self.assertEqual("error-a", raised.exception.message)
        self.assertEqual(3, raised.exception.code)
        # Task 'c' was queued behind the 2 workers and cancelled before starting.
        self.assertEqual(["log-a", "log-b"], logs)
        self.assertNotIn("c", started)

    def test_rustup_archive_name_selects_platform_pin(self):
        from unittest.mock import patch

        with patch.object(
            install_mod, "host_platform", return_value="Linux-x86_64"
        ):
            self.assertEqual("rustup-init", install_mod.rustup_archive_name())
        with patch.object(
            install_mod, "host_platform", return_value="Darwin-arm64"
        ):
            self.assertEqual(
                "rustup-init-mac", install_mod.rustup_archive_name()
            )
        with patch.object(
            install_mod, "host_platform", return_value="Darwin-x86_64"
        ):
            with self.assertRaises(SystemExit):
                install_mod.rustup_archive_name()

    def test_darwin_arm64_installs_rustup_init_mac(self):
        with tempfile.TemporaryDirectory() as tmp:
            fixture = FakeToolchainRepo(tmp)
            mac_init = (fixture.serve / "rustup-init-1.29.2").read_bytes()
            (fixture.serve / "rustup-init-mac-1.29.2").write_bytes(mac_init)
            fixture.pins["rustup-init-mac"] = {
                "url": "https://downloads.example/rustup-init-mac-1.29.2",
                "sha256": sha256_bytes(mac_init),
                "file": "rustup-init-mac-1.29.2",
                "version": "1.29.2",
            }
            fixture.write_pins()
            (fixture.bin_dir / "uname").write_text(
                '#!/usr/bin/env bash\ncase "${1:-}" in\n  -s) echo Darwin ;;\n  -m) echo arm64 ;;\n  *) echo Darwin ;;\nesac\n',
                encoding="utf-8",
            )
            (fixture.bin_dir / "uname").chmod(0o755)
            result = fixture.run("--env", "rust")
            self.assertEqual(0, result.returncode, result.stderr)
            fetched = (
                (fixture.serve / "log").read_text(encoding="utf-8").splitlines()
            )
            self.assertIn("rustup-init-mac-1.29.2", fetched)
            self.assertNotIn("rustup-init-1.29.2", fetched)


if __name__ == "__main__":
    unittest.main()
