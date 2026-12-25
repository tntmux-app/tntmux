"""scripts/ci/coverage-exclusions.json: each entry names what it leaves out, which exists, and why."""

from pathlib import Path
import unittest

import android_sources
import rust_coverage

ROOT = Path(__file__).resolve().parents[2]


class CoverageExclusionsTest(unittest.TestCase):
    def test_each_exclusion_gives_its_reason(self):
        for kind, entries in android_sources.EXCLUSIONS.items():
            if kind == "about":
                continue
            for entry, reason in entries.items():
                with self.subTest(kind=kind, entry=entry):
                    self.assertRegex(reason, r"\w.*\.$")

    def test_each_left_out_module_and_crate_exists(self):
        for directory in sorted(android_sources.SEPARATE_BUILDS):
            with self.subTest(directory=directory):
                self.assertTrue(
                    (ROOT / directory / "build.gradle.kts").is_file()
                )
        for crate in sorted(rust_coverage.TEST_CRATES):
            with self.subTest(crate=crate):
                self.assertTrue(
                    (ROOT / "crates" / crate / "Cargo.toml").is_file()
                )

    def test_each_left_out_app_package_exists(self):
        for package in android_sources.EXCLUSIONS["app_probe_packages"]:
            with self.subTest(package=package):
                directory = package.removesuffix(".*").replace(".", "/")
                self.assertTrue(
                    (
                        ROOT / "android/termlib/src/main/kotlin" / directory
                    ).is_dir()
                )

    def test_the_rust_test_modules_name_at_least_one_pattern(self):
        self.assertTrue(android_sources.EXCLUSIONS["rust_test_modules"])
        self.assertTrue(
            rust_coverage.MEASURED.fullmatch("crates/tntmux-core/src/a.rs")
        )
        self.assertFalse(
            rust_coverage.MEASURED.fullmatch(
                "crates/tntmux-core/src/a_tests.rs"
            )
        )

    def test_every_other_crate_is_measured(self):
        crates = {
            path.parent.name for path in (ROOT / "crates").glob("*/Cargo.toml")
        }
        self.assertEqual(
            crates - rust_coverage.TEST_CRATES, set(rust_coverage.CRATES)
        )
        self.assertTrue(rust_coverage.CRATES)


if __name__ == "__main__":
    unittest.main()
