"""Cheap checks for the native fixture boundary; actual JNI runs in components.

Gradle builds the host library (`android/build-logic`'s `hostJniLibrary`) from `android/termlib/host/CMakeLists.txt`."""

from pathlib import Path
import re
import unittest

ROOT = Path(__file__).resolve().parents[2]


class HostTerminalTests(unittest.TestCase):
    def test_host_fixture_uses_exact_upstream_native_sources_and_definitions(
        self,
    ):
        upstream = (
            ROOT / "third_party/termlib/lib/src/main/cpp/CMakeLists.txt"
        ).read_text()
        host = (ROOT / "android/termlib/host/CMakeLists.txt").read_text()
        native = lambda text: set(
            re.findall(r"libvterm/src/\w+\.c|Terminal\.cpp", text)
        )
        self.assertEqual(10, len(native(upstream)))
        self.assertEqual(native(upstream), native(host))
        for setting in (
            "VTERM_STATIC",
            "POSITION_INDEPENDENT_CODE ON",
            "cxx_std_17",
        ):
            self.assertIn(setting, upstream)
            self.assertIn(setting, host)
        self.assertIn("find_package(JNI REQUIRED COMPONENTS JVM)", host)


if __name__ == "__main__":
    unittest.main()
