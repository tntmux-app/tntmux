"""Host-resource isolation without starting Android, Docker, or app tests."""

import fcntl
from contextlib import ExitStack
import os
from pathlib import Path
import signal
import socket
import subprocess
import sys
import tempfile
import time
import unittest
import xml.etree.ElementTree as ET

ROOT = Path(__file__).resolve().parents[2]
RUNNER = ROOT / "scripts/android/run-device-tests.sh"


def stop_fixture(process):
    if process.poll() is None:
        process.terminate()
    try:
        process.communicate(timeout=5)
    except subprocess.TimeoutExpired:
        # Each wrapper has its own session. End only that owned group if its
        # signal cleanup failed; ExitStack still runs all other cleanups.
        try:
            os.killpg(process.pid, signal.SIGKILL)
        except ProcessLookupError:
            pass
        process.communicate(timeout=5)


def fake_sdk(root, emulator="37.2.12", native_tools=("cmake", "ndk"), api=36):
    """An Android SDK whose package metadata is the pinned packages' and whose tools only record a call: the
    harness's environment for it, and the file a call would make. The API 36 image needs emulator 35.4.9."""
    sdk = root / "sdk"
    major, minor, micro = emulator.split(".")
    image_level = "android-37.0" if api == 37 else "android-36"
    metadata = {
        f"system-images/{image_level}/google_apis/x86_64/package.xml": f'<localPackage path="system-images;{image_level};google_apis;x86_64">'
        '<revision><major>7</major></revision><dependencies><dependency path="emulator"><min-revision>'
        "<major>35</major><minor>4</minor><micro>9</micro></min-revision></dependency></dependencies></localPackage>",
        "emulator/package.xml": '<localPackage path="emulator" obsolete="false">'
        f"<revision><major>{major}</major><minor>{minor}</minor><micro>{micro}</micro></revision></localPackage>",
        "emulator/lib64/qt/lib/libX11-xcb.so.1": "",
    }
    for tool in native_tools:
        template = (ROOT / "scripts/toolchain/sdk" / f"{tool}.xml").read_text()
        package = ET.fromstring(template).find("{*}localPackage")
        relative = package.attrib["path"].replace(";", "/") + "/package.xml"
        metadata[relative] = template
    for relative, contents in metadata.items():
        path = sdk / relative
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text(contents)
    called = root / "sdk-called"
    for relative in (
        "platform-tools/adb",
        "cmdline-tools/23.0/bin/avdmanager",
        "emulator/emulator",
        "fixture-bin/df",
    ):
        path = sdk / relative
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text(
            '#!/usr/bin/env bash\n: >"$TNTMUX_ISOLATION_CALLED"\nexit 99\n'
        )
        path.chmod(0o700)
    env = dict(
        os.environ, ANDROID_HOME=str(sdk), TNTMUX_ISOLATION_CALLED=str(called)
    )
    env["PATH"] = str(sdk / "fixture-bin") + os.pathsep + env["PATH"]
    return env, called


class HostIsolationTests(unittest.TestCase):
    def test_an_image_needing_a_newer_emulator_is_refused_before_any_sdk_tool_runs(
        self,
    ):
        with tempfile.TemporaryDirectory() as temp:
            env, called = fake_sdk(Path(temp), emulator="35.4.8")
            result = subprocess.run(
                [RUNNER, "--startup-fixture", str(Path(temp) / "private.lock")],
                env=env,
                capture_output=True,
                text=True,
                timeout=10,
            )
            self.assertEqual(
                1, result.returncode, result.stdout + result.stderr
            )
            self.assertIn(
                "API 36 image needs emulator 35.4.9; installed is 35.4.8",
                result.stderr,
            )
            self.assertFalse(called.exists())

    def test_startup_fixture_cannot_invoke_sdk_tools_or_hold_its_lock_after_exit(
        self,
    ):
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            env, called = fake_sdk(root)
            lock = root / "private.lock"
            result = subprocess.run(
                [RUNNER, "--startup-fixture", str(lock)],
                env=env,
                capture_output=True,
                text=True,
                timeout=10,
            )
            self.assertEqual(
                0, result.returncode, result.stdout + result.stderr
            )
            self.assertFalse(
                called.exists(), "fixture touched a real-device boundary"
            )
            with lock.open("a") as stream:
                fcntl.flock(stream, fcntl.LOCK_EX | fcntl.LOCK_NB)
            for arguments in (
                ("--startup-fixture", "relative.lock"),
                ("--unknown", str(lock)),
            ):
                rejected = subprocess.run(
                    [RUNNER, *arguments],
                    env=env,
                    capture_output=True,
                    text=True,
                    timeout=10,
                )
                self.assertEqual(1, rejected.returncode)
                self.assertFalse(called.exists())

    def test_prebuilt_apks_skips_cmake_and_ndk_preflight_while_local_builds_require_them(
        self,
    ):
        base = {
            k: v
            for k, v in os.environ.items()
            if not k.startswith("TNTMUX_ANDROID_")
        }
        for missing, present in (("cmake", ("ndk",)), ("ndk", ("cmake",))):
            with (
                self.subTest(missing=missing),
                tempfile.TemporaryDirectory() as temp,
            ):
                root = Path(temp)
                env, called = fake_sdk(root, native_tools=present)
                run_env = {
                    **base,
                    "ANDROID_HOME": env["ANDROID_HOME"],
                    "PATH": env["PATH"],
                    "TNTMUX_ISOLATION_CALLED": env["TNTMUX_ISOLATION_CALLED"],
                }
                result = subprocess.run(
                    [RUNNER, "--startup-fixture", str(root / "private.lock")],
                    env=run_env,
                    capture_output=True,
                    text=True,
                    timeout=10,
                )
                self.assertEqual(1, result.returncode)
                self.assertIn(
                    f"expected SDK metadata for {missing};", result.stderr
                )
                self.assertFalse(called.exists())

        cases = (
            (
                36,
                "0",
                (
                    "app-debug.apk",
                    "app-debug-androidTest.apk",
                    "app-minified.apk",
                    "smoke-minified.apk",
                ),
            ),
            (
                37,
                "1",
                (
                    "keyvault-debug-androidTest.apk",
                    "secrets-debug-androidTest.apk",
                ),
            ),
        )
        for api, keystore_only, names in cases:
            with (
                self.subTest(api=api, keystore_only=keystore_only),
                tempfile.TemporaryDirectory() as temp,
            ):
                root = Path(temp)
                env, called = fake_sdk(root, native_tools=(), api=api)
                apks = root / "apks"
                apks.mkdir()
                for name in names:
                    (apks / name).write_bytes(b"fixture")
                lock = root / "private.lock"
                run_env = {
                    **base,
                    "ANDROID_HOME": env["ANDROID_HOME"],
                    "PATH": env["PATH"],
                    "TNTMUX_ISOLATION_CALLED": env["TNTMUX_ISOLATION_CALLED"],
                    "TNTMUX_ANDROID_API": str(api),
                    "TNTMUX_ANDROID_KEYSTORE_ONLY": keystore_only,
                }
                result = subprocess.run(
                    [
                        RUNNER,
                        "--prebuilt-apks",
                        str(apks),
                        "--startup-fixture",
                        str(lock),
                    ],
                    env=run_env,
                    capture_output=True,
                    text=True,
                    timeout=10,
                )
                self.assertEqual(
                    0, result.returncode, result.stdout + result.stderr
                )
                self.assertFalse(called.exists())
                with lock.open("a") as stream:
                    fcntl.flock(stream, fcntl.LOCK_EX | fcntl.LOCK_NB)

    def test_concurrent_fixtures_leave_unrelated_process_and_listener_usable(
        self,
    ):
        with ExitStack() as cleanup:
            foreign = subprocess.Popen(
                [sys.executable, "-c", "import time; time.sleep(30)"],
                start_new_session=True,
            )
            cleanup.callback(stop_fixture, foreign)
            fixtures = []
            with socket.socket() as listener:
                listener.bind(("127.0.0.1", 0))
                listener.listen()
                for script in (
                    "test-emulator-lock.py",
                    "test-emulator-lifecycle.py",
                ):
                    process = subprocess.Popen(
                        [ROOT / "scripts/android" / script],
                        stdout=subprocess.PIPE,
                        stderr=subprocess.PIPE,
                        text=True,
                        start_new_session=True,
                    )
                    cleanup.callback(stop_fixture, process)
                    fixtures.append(process)
                for process in fixtures:
                    stdout, stderr = process.communicate(timeout=10)
                    self.assertEqual(0, process.returncode, stdout + stderr)
                self.assertIsNone(foreign.poll())
                with socket.create_connection(
                    listener.getsockname(), timeout=1
                ):
                    accepted, _ = listener.accept()
                    accepted.close()

    def test_cancelled_lifecycle_fixture_reaps_blocked_runner_and_grep(self):
        for mode in ("shell", "group"):
            with (
                self.subTest(mode=mode),
                tempfile.TemporaryDirectory() as temp,
                ExitStack() as cleanup,
            ):
                ready = Path(temp) / "ready"
                env = dict(
                    os.environ,
                    TNTMUX_LIFECYCLE_TEST_MODE=mode,
                    TNTMUX_LIFECYCLE_TEST_READY=str(ready),
                )
                process = subprocess.Popen(
                    [ROOT / "scripts/android/test-emulator-lifecycle.py"],
                    env=env,
                    stdout=subprocess.PIPE,
                    stderr=subprocess.PIPE,
                    text=True,
                    start_new_session=True,
                )
                cleanup.callback(stop_fixture, process)
                deadline = time.monotonic() + 10
                while (
                    not ready.exists()
                    or len(ready.read_text().splitlines()) != 2
                ) and process.poll() is None:
                    self.assertLess(
                        time.monotonic(),
                        deadline,
                        "fixture did not reach cancellation gate",
                    )
                    time.sleep(0.01)
                self.assertIsNone(
                    process.poll(), "fixture exited before cancellation gate"
                )
                children = [int(pid) for pid in ready.read_text().splitlines()]
                process.terminate()
                stdout, stderr = process.communicate(timeout=5)
                self.assertEqual(143, process.returncode, stdout + stderr)
                self.assertTrue(
                    all(not Path(f"/proc/{pid}").exists() for pid in children),
                    f"cancelled fixture left a runner/grep alive: {children}",
                )
