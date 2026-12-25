"""Fixtures for the binding consumer allowance."""

import os
import subprocess
import tempfile
import unittest
from pathlib import Path
from unittest import mock

import binding_consumers


class BindingConsumersTest(unittest.TestCase):
    def setUp(self):
        temporary = tempfile.TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        self.root = Path(temporary.name)
        self.git("init", "-q")
        self.write(
            "android/app/build.gradle.kts",
            'dependencies { implementation(project(":ffi")) }\n',
        )
        self.commit()

    def git(self, *args):
        return subprocess.check_output(
            [
                "git",
                "-c",
                "user.name=Fixture",
                "-c",
                "user.email=fixture@example.com",
                *args,
            ],
            cwd=self.root,
            text=True,
        )

    def commit(self):
        self.git("add", ".")
        self.git("commit", "-qm", "Fixture")

    def write(self, name, text):
        path = self.root / name
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text(text, encoding="utf-8")

    def allow(self, *entries):
        self.write(
            binding_consumers.ALLOWANCE,
            "".join(f"{entry}\n" for entry in entries),
        )

    def test_initial_production_allowance_comes_from_base_declarations(self):
        self.allow("test :app")
        binding_consumers.check(self.root, "HEAD")
        self.allow("main :app", "test :core:data")
        with self.assertRaisesRegex(
            ValueError, "may only shrink.*test :core:data"
        ):
            binding_consumers.check(self.root, "HEAD")
        self.allow("main :app", "main :core:data")
        with self.assertRaisesRegex(
            ValueError, "may only shrink.*main :core:data"
        ):
            binding_consumers.check(self.root, "HEAD")

    def test_initial_allowance_cannot_promote_test_only_or_commented_edges(
        self,
    ):
        self.write(
            "android/core/data/build.gradle.kts",
            'dependencies { testImplementation(project(":ffi")) }\n',
        )
        self.write(
            "android/core/model/build.gradle.kts",
            '// implementation(project(":ffi"))\n',
        )
        self.commit()
        for module in ("data", "model"):
            with self.subTest(module=module):
                self.allow("main :app", f"main :core:{module}")
                with self.assertRaisesRegex(ValueError, "may only shrink"):
                    binding_consumers.check(self.root, "HEAD")

    def test_after_introduction_neither_scope_can_grow(self):
        self.allow("main :app", "test :core:data")
        self.commit()
        self.allow("main :app")
        binding_consumers.check(self.root, "HEAD")
        self.allow("main :app", "test :core:input")
        with self.assertRaisesRegex(
            ValueError, "may only shrink.*test :core:input"
        ):
            binding_consumers.check(self.root, "HEAD")

    def test_main_can_narrow_to_test_but_test_cannot_widen_to_main(self):
        self.write("android/feature/desktop/build.gradle.kts", "plugins {}\n")
        self.allow("main :app", "main :feature:desktop")
        self.commit()
        self.allow("main :app", "test :feature:desktop")
        binding_consumers.check(self.root, "HEAD")
        self.commit()
        self.allow("main :app", "main :feature:desktop")
        with self.assertRaisesRegex(
            ValueError, "may only shrink.*main :feature:desktop"
        ):
            binding_consumers.check(self.root, "HEAD")

    def test_bootstrap_bounds_test_and_variant_declarations(self):
        self.write(
            "android/core/data/build.gradle.kts",
            """dependencies {
    testDebugImplementation(project(":ffi"))
    androidTestCoverageCompileOnly(project(":ffi"))
    // implementation(project(":ffi"))
    val ignored = "runtimeOnly(project(\\\":ffi\\\"))"
}""",
        )
        self.write(
            "android/core/workspace/build.gradle.kts",
            'dependencies { debugImplementation(project(":ffi")) }',
        )
        self.commit()
        self.allow("test :app", "test :core:data", "test :core:workspace")
        binding_consumers.check(self.root, "HEAD")
        self.allow("main :app", "main :core:data")
        with self.assertRaisesRegex(
            ValueError, "may only shrink.*main :core:data"
        ):
            binding_consumers.check(self.root, "HEAD")

    def test_bootstrap_does_not_guess_unknown_suite_or_variant_permissions(
        self,
    ):
        for name in ("smokeImplementation", "testFakeRuntimeOnly"):
            with self.subTest(name=name):
                self.write(
                    "android/core/data/build.gradle.kts",
                    f'dependencies {{ {name}(project(":ffi")) }}',
                )
                (self.root / binding_consumers.ALLOWANCE).unlink(
                    missing_ok=True
                )
                self.commit()
                self.allow("main :app", "main :core:data")
                with self.assertRaisesRegex(
                    ValueError, "cannot bootstrap.*" + name
                ):
                    binding_consumers.check(self.root, "HEAD")

    def test_rejects_unsorted_duplicate_and_malformed_entries(self):
        for malformed in (
            "test :app\nmain :app\n",
            "main :app\nmain :app\n",
            "production :app\n",
            "test :\n",
        ):
            with (
                self.subTest(malformed=malformed),
                self.assertRaises(ValueError),
            ):
                binding_consumers.entries(malformed)

    def test_allowance_rejects_removed_or_unregistered_modules(self):
        self.write(
            "android/settings.gradle.kts", 'include(":app", ":core:data")\n'
        )
        self.write("android/core/data/build.gradle.kts", "plugins {}\n")
        self.allow("main :app", "test :core:data")
        self.commit()
        for missing in ("include", "build"):
            with self.subTest(missing=missing):
                self.write(
                    "android/settings.gradle.kts",
                    'include(":app", ":core:data")\n',
                )
                self.write("android/core/data/build.gradle.kts", "plugins {}\n")
                if missing == "include":
                    self.write(
                        "android/settings.gradle.kts", 'include(":app")\n'
                    )
                else:
                    (self.root / "android/core/data/build.gradle.kts").unlink()
                with self.assertRaisesRegex(
                    ValueError,
                    "stale entries for missing modules.*test :core:data",
                ):
                    binding_consumers.check(self.root, "HEAD")

    def test_empty_base_variables_use_origin_main(self):
        with (
            mock.patch.dict(
                os.environ, TNTMUX_PACKAGE_BASE_REF="", TNTMUX_CI_BASE=""
            ),
            mock.patch.object(binding_consumers, "check") as check,
            mock.patch("builtins.print"),
        ):
            self.assertEqual(binding_consumers.main(), 0)
        check.assert_called_once_with(binding_consumers.ROOT, "origin/main")
