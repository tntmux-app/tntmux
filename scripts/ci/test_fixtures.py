"""Unit tests for parallel execution and reporting in `scripts/ci/fixtures.py`."""

import ast
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile
import unittest

import fixtures

FIXTURES_PATH = Path(__file__).resolve().with_name("fixtures.py")


class FixturesParallelTests(unittest.TestCase):
    def make_suite_dir(self, base, files):
        directory = Path(base)
        directory.mkdir(parents=True, exist_ok=True)
        shutil.copy2(FIXTURES_PATH, directory / "fixtures.py")
        for name, body in files.items():
            (directory / name).write_text(body, encoding="utf-8")
        return directory

    def run_fixtures(self, directory, *args):
        return subprocess.run(
            [sys.executable, str(directory / "fixtures.py"), *args],
            cwd=directory,
            capture_output=True,
            text=True,
            timeout=30,
        )

    def test_parallel_workers_run_independent_modules_concurrently(self):
        # Two modules complete a file handshake that a serial runner would deadlock on.
        template = """\
import os
from pathlib import Path
import time
import unittest

class HandshakeTest(unittest.TestCase):
    def test_overlap(self):
        root = Path({root!r})
        (root / {own!r}).touch()
        deadline = time.monotonic() + 5
        while not (root / {other!r}).exists():
            self.assertLess(time.monotonic(), deadline, "sibling module did not run in parallel")
            time.sleep(0.01)
"""
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp) / "sync"
            root.mkdir()
            suite = self.make_suite_dir(
                Path(tmp) / "suite",
                {
                    "test_alpha.py": template.format(
                        root=str(root), own="alpha", other="beta"
                    ),
                    "test_beta.py": template.format(
                        root=str(root), own="beta", other="alpha"
                    ),
                },
            )
            result = self.run_fixtures(suite, "--jobs", "2")
            self.assertEqual(
                0, result.returncode, result.stdout + result.stderr
            )
            self.assertEqual("", result.stdout)
            self.assertIn("Ran 2 tests in ", result.stderr)
            self.assertTrue(result.stderr.rstrip().endswith("OK"))

    def test_failure_output_is_deterministic_with_full_tracebacks_and_exact_counts(
        self,
    ):
        files = {
            "test_a_pass.py": """\
import sys
import unittest

class PassTests(unittest.TestCase):
    def test_quiet_on_pass(self):
        print("passing-stdout-noise")
        print("passing-stderr-noise", file=sys.stderr)
        self.assertEqual(1, 1)

    @unittest.skip("demo skip")
    def test_skipped(self):
        pass
""",
            "test_b_fail.py": """\
import unittest

class FailTests(unittest.TestCase):
    def test_assertion(self):
        print("failing-module-diagnostic")
        self.assertEqual(1, 2)

    def test_subtest_and_error(self):
        with self.subTest(case="bad"):
            self.assertEqual("a", "b")
        raise RuntimeError("boom-error")
""",
            "test_c_broken.py": "import nonexistent_module_for_fixtures_test\n",
            "test_d_exit.py": "raise SystemExit(9)\n",
        }
        with tempfile.TemporaryDirectory() as tmp:
            suite = self.make_suite_dir(tmp, files)
            serial = self.run_fixtures(suite, "--jobs", "1")
            parallel = self.run_fixtures(suite, "--jobs", "3")
            for mode, res in (("serial", serial), ("parallel", parallel)):
                with self.subTest(mode=mode):
                    self.assertEqual(1, res.returncode)
                    self.assertNotIn("passing-stdout-noise", res.stderr)
                    self.assertNotIn("passing-stderr-noise", res.stderr)
                    self.assertIn("failing-module-diagnostic", res.stderr)
                    self.assertIn("FAIL: test_assertion", res.stderr)
                    self.assertIn("AssertionError: 1 != 2", res.stderr)
                    self.assertIn("case='bad'", res.stderr)
                    self.assertIn("RuntimeError: boom-error", res.stderr)
                    self.assertIn(
                        "ModuleNotFoundError: No module named 'nonexistent_module_for_fixtures_test'",
                        res.stderr,
                    )
                    self.assertIn("ERROR: test_d_exit.py", res.stderr)
                    self.assertIn("SystemExit: 9", res.stderr)
                    # Modules report in deterministic alphabetical order.
                    self.assertLess(
                        res.stderr.index("test_b_fail"),
                        res.stderr.index("test_c_broken"),
                    )
                    self.assertLess(
                        res.stderr.index("test_c_broken"),
                        res.stderr.index("test_d_exit"),
                    )
                    self.assertIn("Ran 5 tests in ", res.stderr)
                    self.assertIn(
                        "FAILED (failures=2, errors=3, skipped=1)", res.stderr
                    )

    def test_jobs_validation_default_bounds_and_scheduling_order(self):
        self.assertGreaterEqual(fixtures.default_jobs(), 1)
        self.assertLessEqual(
            fixtures.default_jobs(), fixtures.DEFAULT_MAX_WORKERS
        )
        names = [
            "test_a.py",
            "test_sign_release.py",
            "test_lint.py",
            "test_z.py",
        ]
        ordered = fixtures.execution_order(names)
        self.assertEqual(
            ["test_lint.py", "test_sign_release.py", "test_a.py", "test_z.py"],
            ordered,
        )
        with tempfile.TemporaryDirectory() as tmp:
            suite = self.make_suite_dir(tmp, {})
            for bad in ("0", "-1", "abc"):
                with self.subTest(jobs=bad):
                    res = self.run_fixtures(suite, "--jobs", bad)
                    self.assertEqual(2, res.returncode)

    def test_fixtures_parses_for_macos_python_3_9(self):
        ast.parse(
            FIXTURES_PATH.read_text(encoding="utf-8"),
            filename=str(FIXTURES_PATH),
            feature_version=(3, 9),
        )


if __name__ == "__main__":
    unittest.main()
