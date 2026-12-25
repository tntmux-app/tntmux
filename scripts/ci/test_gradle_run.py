from contextlib import redirect_stdout
import io
import json
import os
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile
import textwrap
import unittest
from unittest.mock import patch

import allocation
import gradle_run


class GradleRunTests(unittest.TestCase):
    def test_the_host_lane_admits_standalone_and_existing_allocated_callers(
        self,
    ):
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            android = root / "scripts/android"
            ci = root / "scripts/ci"
            android.mkdir(parents=True)
            ci.mkdir()
            shutil.copy2(
                Path(__file__).parents[1] / "android/run-coverage.sh",
                android / "run-coverage.sh",
            )
            (ci / "phase.sh").write_text('ci_phase() { shift; "$@"; }\n')
            (ci / "host_run.py").write_text(
                "import sys; print('ENTER-ALLOCATION:' + sys.argv[-1]); raise SystemExit(71)\n"
            )
            (ci / "gradle_run.py").write_text(
                "import os, sys; print('GRADLE:' + os.environ['TNTMUX_CI_WORKERS']); print(sys.argv[1:]); raise SystemExit(72)\n"
            )
            (ci / "host_test_tasks.py").write_text(
                "import sys\nassert sys.argv[1:] == ['--coverage-options']\n"
                "print('-PtntmuxKeyboardSeed=42\\n:core:model:test\\n--rerun')\n"
            )
            for allocated, fresh in (
                (False, False),
                (True, False),
                (True, True),
            ):
                with self.subTest(allocated=allocated, fresh=fresh):
                    env = dict(
                        os.environ,
                        TNTMUX_CI_RUN_DIR=temp,
                        TNTMUX_GRADLE_PROJECT_CACHE_DIR=temp,
                    )
                    for name in (
                        "TNTMUX_CI_WORKERS",
                        "TNTMUX_FRESH_HOST_TESTS",
                        "TNTMUX_KEYBOARD_SEEDS",
                        "TNTMUX_KEYBOARD_SEED_COUNT",
                        "TNTMUX_PROGRAM_RECORDINGS",
                    ):
                        env.pop(name, None)
                    if allocated:
                        env["TNTMUX_CI_WORKERS"] = "4"
                    if fresh:
                        env.update(
                            TNTMUX_FRESH_HOST_TESTS="1",
                            TNTMUX_KEYBOARD_SEEDS="42",
                        )
                    result = subprocess.run(
                        ["bash", str(android / "run-coverage.sh"), "host"],
                        env=env,
                        text=True,
                        capture_output=True,
                        timeout=3,
                    )
                    self.assertEqual(
                        72 if allocated else 71,
                        result.returncode,
                        result.stderr,
                    )
                    self.assertIn(
                        "GRADLE:4" if allocated else "ENTER-ALLOCATION:host",
                        result.stdout,
                    )
                    self.assertNotIn(
                        "ENTER-ALLOCATION", result.stdout if allocated else ""
                    )
                    if allocated:
                        self.assertIn(
                            repr(str(root / "android/gradlew")), result.stdout
                        )
                        self.assertIn("'--no-daemon'", result.stdout)
                        self.assertIn("'--max-workers=4'", result.stdout)
                        self.assertIn("':coverageHost'", result.stdout)
                        # Gradle builds termlib's host library itself (`android/build-logic`).
                        self.assertNotIn(
                            "coverageNativeLibraryDir", result.stdout
                        )
                        self.assertEqual(
                            fresh,
                            "'-PtntmuxKeyboardSeed=42', ':core:model:test', '--rerun'"
                            in result.stdout,
                        )
            for action in ("host-direct", "all", "pilot"):
                with self.subTest(action=action):
                    result = subprocess.run(
                        ["bash", str(android / "run-coverage.sh"), action],
                        env=dict(os.environ, TNTMUX_CI_RUN_DIR=temp),
                        text=True,
                        capture_output=True,
                        timeout=3,
                    )
                    self.assertEqual(2, result.returncode)

    def test_standard_gradle_receipt_records_configuration_reuse(self):
        with tempfile.TemporaryDirectory() as temp:
            result = subprocess.run(
                [
                    sys.executable,
                    gradle_run.__file__,
                    "--",
                    sys.executable,
                    "-c",
                    "print('> Task :programs:testCoverageUnitTest FROM-CACHE'); "
                    "print('Configuration cache entry reused.')",
                ],
                env=dict(os.environ, TNTMUX_CI_RUN_DIR=temp),
                capture_output=True,
                text=True,
                timeout=3,
            )
            self.assertEqual(0, result.returncode, result.stderr)
            self.assertIn("Gradle configuration cache: reused", result.stdout)
            receipt = json.loads(
                next(Path(temp).glob("gradle-*.json")).read_text()
            )
            self.assertEqual(
                {"state": "reused"}, receipt["configuration_cache"]
            )
            self.assertEqual(
                {":programs:testCoverageUnitTest": "FROM-CACHE"},
                receipt["tasks"],
            )

    def test_aggregate_checks_require_every_convention_owned_producer(self):
        with (
            tempfile.TemporaryDirectory() as temp,
            patch.dict(os.environ, {"TNTMUX_CI_RUN_DIR": temp}),
        ):
            root = Path(temp)
            for module, conventions in (
                ("app", 'id("tntmux.android-application")'),
                ("feature/hosts", 'id("tntmux.feature")'),
                ("core/input", 'id("tntmux.jvm-library")'),
                ("core/testing", 'id("tntmux.android-library")'),
                (
                    "ffi",
                    'id("tntmux.android-library") // id("tntmux.coverage")',
                ),
            ):
                directory = root / "android" / module
                sources = directory / "src/test/kotlin"
                sources.mkdir(parents=True)
                if module not in {"feature/hosts", "core/testing"}:
                    (sources / "HostTest.kt").touch()
                (directory / "build.gradle.kts").write_text(
                    "plugins { " + conventions + "\n}\n"
                )
            for relative in (
                "app/src/androidTest/kotlin",
                "feature/hosts/src/testFixtures/kotlin",
            ):
                sources = root / "android" / relative
                sources.mkdir(parents=True)
                (sources / "TestSupport.kt").touch()
            (root / "android/settings.gradle.kts").write_text(
                'include(":app", ":feature:hosts", ":core:input", ":core:testing", ":ffi")\n'
            )
            tasks = {
                ":testHostDebug": {
                    ":app:checkHostDebug",
                    ":app:testDebugUnitTest",
                    ":feature:hosts:checkHostDebug",
                    ":core:input:checkHostDebug",
                    ":core:input:test",
                },
                ":coverageHost": {
                    ":app:collectHostCoverageClasses",
                    ":app:testCoverageUnitTest",
                    ":feature:hosts:collectHostCoverageClasses",
                    ":core:input:collectHostCoverageClasses",
                    ":core:input:test",
                },
                ":lintHost": {
                    ":app:lintCoverage",
                    ":feature:hosts:lintCoverage",
                    ":buildHealth",
                    ":app:computeActualUsageCoverage",
                    ":feature:hosts:computeActualUsageCoverage",
                    ":app:computeActualUsageCoverageTest",
                    ":app:computeActualUsageCoverageAndroidTest",
                    ":feature:hosts:computeActualUsageCoverageTestFixtures",
                    ":core:input:computeActualUsageMain",
                    ":core:input:computeActualUsageTest",
                    ":core:testing:computeActualUsageAnalysis",
                    ":core:testing:computeActualUsageAnalysisTestFixtures",
                    ":verifyDependencyAnalysisScope",
                    ":verifyCompileOnlyDependencies",
                    ":verifyTestFixturesCompileOnlyDependencies",
                },
                ":checkAllBindingConsumers": {
                    ":app:checkBindingConsumers",
                    ":feature:hosts:checkBindingConsumers",
                    ":core:input:checkBindingConsumers",
                    ":core:testing:checkBindingConsumers",
                    ":build-logic:test",
                },
            }
            for root_task, producers in tasks.items():
                with self.subTest(aggregate=root_task):
                    scheduled = {root_task, *producers}
                    self.assertEqual(
                        scheduled,
                        gradle_run.expected_aggregate_tasks(root, {root_task}),
                    )
                    for missing in (None, *sorted(producers)):
                        output = "\n".join(
                            task + " SKIPPED"
                            for task in sorted(scheduled - {missing})
                        )
                        command = [
                            sys.executable,
                            "-c",
                            f"print({output!r})",
                            "--dry-run",
                            root_task,
                        ]
                        with redirect_stdout(io.StringIO()) as log:
                            self.assertEqual(
                                1 if missing else 0,
                                gradle_run.run(command, root),
                            )
                        if missing:
                            self.assertIn(
                                "missing Gradle aggregate tasks: " + missing,
                                log.getvalue(),
                            )

            scheduled = {":lintHost", *tasks[":lintHost"]}
            for usage in (
                ":core:input:computeActualUsageMain",
                *sorted(gradle_run.COMPILE_ONLY_CHECKS),
            ):
                for outcome in (
                    "SKIPPED",
                    "NO-SOURCE",
                    "UP-TO-DATE",
                    "FROM-CACHE",
                ):
                    with self.subTest(usage=usage, outcome=outcome):
                        output = "\n".join(
                            f"> Task {name}"
                            + (f" {outcome}" if name == usage else "")
                            for name in sorted(scheduled)
                        )
                        command = [
                            sys.executable,
                            "-c",
                            f"print({output!r})",
                            ":lintHost",
                        ]
                        skipped = outcome in {"SKIPPED", "NO-SOURCE"}
                        with redirect_stdout(io.StringIO()) as log:
                            self.assertEqual(
                                int(skipped), gradle_run.run(command, root)
                            )
                        if skipped:
                            self.assertIn(
                                "Gradle usage analysis did not run: " + usage,
                                log.getvalue(),
                            )

    def test_allocation_inherits_to_threads_children_and_restores(self):
        original = os.sched_getaffinity(0)
        with patch.dict(
            os.environ, {"CARGO_BUILD_JOBS": "99", "TNTMUX_CI_WORKERS": "99"}
        ):
            with allocation.scope(2) as allocated:
                self.assertEqual(sorted(original)[:2], allocated["cpus"])
                self.assertEqual(
                    len(allocated["cpus"]), allocated["cargo_workers"]
                )
                output = subprocess.check_output(
                    [
                        sys.executable,
                        "-c",
                        textwrap.dedent("""
                    import json, os, threading
                    observed = []
                    thread = threading.Thread(target=lambda: observed.append(sorted(os.sched_getaffinity(0))))
                    thread.start()
                    thread.join()
                    print(json.dumps([sorted(os.sched_getaffinity(0)), observed[0]]))
                """),
                    ],
                    text=True,
                )
                self.assertEqual(
                    [allocated["cpus"], allocated["cpus"]], json.loads(output)
                )
                self.assertFalse(allocated["load_qualified"])
            self.assertEqual(original, os.sched_getaffinity(0))
            self.assertEqual("99", os.environ["CARGO_BUILD_JOBS"])
            self.assertEqual("99", os.environ["TNTMUX_CI_WORKERS"])

    def test_allocation_exception_restores_and_caps_existing_cargo_limit(self):
        original = os.sched_getaffinity(0)
        with patch.dict(os.environ, {"CARGO_BUILD_JOBS": "1"}):
            with self.assertRaisesRegex(RuntimeError, "fixture"):
                with allocation.scope() as allocated:
                    self.assertEqual(1, allocated["cargo_workers"])
                    raise RuntimeError("fixture")
        self.assertEqual(original, os.sched_getaffinity(0))
