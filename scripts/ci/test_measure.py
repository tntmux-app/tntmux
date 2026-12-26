import contextlib
import io
import json
import os
from pathlib import Path
import re
import shutil
import signal
import subprocess
import sys
import tempfile
import time
import unittest
from unittest.mock import Mock, patch

import measure

ROOT = Path(measure.__file__).resolve().parents[2]


def workflow_jobs(text):
    """A workflow's jobs by id, each with its own text: from its `  <id>:` line under `jobs:` to the next."""
    parts = re.split(
        r"^  ([\w-]+):\n", text.split("\njobs:\n", 1)[1], flags=re.M
    )
    return dict(zip(parts[1::2], parts[2::2]))


def check_measured_steps(case, workflow):
    """Each measured step of a workflow execs measure.py: the runner signals only a cancelled step's bash, and
    a step that doesn't exec it never forwards the signal, so no cleanup trap runs. Each job that measures
    phases starts its run and summarizes it, and sweeps only this run's harness containers."""
    text = workflow.read_text()
    steps = [
        line.strip() for line in text.splitlines() if "measure.py run " in line
    ]
    case.assertTrue(steps, workflow)
    for (
        step
    ) in steps:  # one-line steps only: a script can exec just its last command
        case.assertRegex(
            step,
            r"^run: (?:\w+=\S+ )*exec (?:env (?:-u \w+ )*(?:\w+=\S+ )*)?python3 scripts/ci/measure\.py run ",
        )
    case.assertIn(
        "TNTMUX_HARNESS_RUN_ID: gha-${{ github.run_id }}-${{ github.run_attempt }}",
        text,
    )
    for name, job in workflow_jobs(text).items():
        if "measure.py run " in job:
            with case.subTest(workflow=workflow.name, job=name):
                case.assertEqual(
                    1,
                    len(
                        re.findall(
                            r"run: python3 scripts/ci/measure\.py init\b", job
                        )
                    ),
                )
                case.assertRegex(
                    job,
                    r"if: always\(\)\n\s+run: python3 scripts/ci/measure\.py summarize\n",
                )
                case.assertRegex(
                    job,
                    r"if: always\(\)\n\s+run: scripts/harness/sweep\.sh \"\$TNTMUX_HARNESS_RUN_ID\"\n",
                )


def check_acceptance_inventory(
    case, workflow, phases=ROOT / "scripts/ci/phases.json"
):
    """Every phase of phases.json has exactly one measured step, in the job whose run requires it: one job
    measuring each share. The final check and the nightly tracker account for every measured job."""
    text = workflow.read_text()
    inventory = json.loads(phases.read_text())
    jobs = workflow_jobs(text)
    measured, wrapped_all = [], []
    for name, job in jobs.items():
        wrapped = re.findall(
            r"measure\.py run (?:--require-env \w+ )?([\w.-]+) --", job
        )
        if not wrapped:
            continue
        measured.append(name)
        wrapped_all += wrapped
        with case.subTest(workflow=workflow.name, job=name):
            init = re.findall(
                r"measure\.py init --inventory scripts/ci/phases\.json(?: --job ([\w-]+))?\n",
                job,
            )
            case.assertEqual(1, len(init))
            if init[0]:
                case.assertEqual(
                    name, init[0]
                )  # each share is named for its job
            case.assertCountEqual(
                inventory["jobs"][name] if init[0] else inventory["phases"],
                wrapped,
            )
    case.assertCountEqual(inventory["phases"], wrapped_all)
    case.assertEqual(len(wrapped_all), len(set(wrapped_all)))
    final = jobs["acceptance"]
    needs = re.search(r"needs: \[([\w, -]+)\]\n", final).group(1)
    case.assertCountEqual(measured, [need.strip() for need in needs.split(",")])
    case.assertIn("if: always()\n", final)
    case.assertIn("JOBS: ${{ toJSON(needs) }}", final)
    case.assertIn("needs: acceptance\n", jobs["track-nightly"])
    case.assertIn("needs.acceptance.result", jobs["track-nightly"])
    case.assertIn(
        "apks: ${{ steps.upload.outputs.artifact-id }}", jobs["assembly"]
    )
    for name in ("device", "keystore"):
        job = jobs[name]
        case.assertIn("needs: assembly\n", job)
        case.assertIn(
            "artifact-ids: ${{ needs.assembly.outputs.apks || 'missing-assembly-id' }}",
            job,
        )
        case.assertIn('--prebuilt-apks "$RUNNER_TEMP/acceptance-apks"', job)
    case.assertIn("run-coverage.sh host\n", jobs["jvm-host-coverage"])
    case.assertIn("run-lint.sh --debug-lint\n", jobs["jvm-lint"])
    case.assertIn("run-keyboard-seeds.sh\n", jobs["jvm-keyboard-seeds"])
    case.assertIn("check-binding-fixture.py\n", jobs["jvm-policy-canaries"])
    case.assertIn("TNTMUX_FRESH_HOST_TESTS: '1'", text)


class MeasurementTests(unittest.TestCase):
    def setUp(self):
        environment = patch.dict(
            os.environ,
            {
                key: value
                for key, value in os.environ.items()
                if key
                not in (
                    "TNTMUX_CI_PARENT",
                    "TNTMUX_CI_RUN_DIR",
                    "GITHUB_STEP_SUMMARY",
                    "GITHUB_ENV",
                )
            },
            clear=True,
        )
        environment.start()
        self.addCleanup(environment.stop)
        self.temporary = tempfile.TemporaryDirectory()
        self.addCleanup(self.temporary.cleanup)
        self.directory = Path(self.temporary.name)
        (self.directory / "phases").mkdir()
        measure.write_json(
            self.directory / "run.json",
            {
                "schema_version": 1,
                "source_commit": "test",
                "started_monotonic_ns": time.monotonic_ns(),
                "inventory": {"phases": ["fixture"]},
                "queue_seconds": None,
                "admission_seconds": None,
            },
        )

    def records(self):
        return [
            json.loads(p.read_text())
            for p in (self.directory / "phases").glob("*.json")
        ]

    def test_success_and_no_secrets(self):
        self.assertEqual(
            0,
            measure.run_phase(
                self.directory,
                "fixture",
                [sys.executable, "-c", "pass", "secret-value"],
            ),
        )
        data = self.records()[0]
        self.assertEqual("passed", data["status"])
        self.assertGreaterEqual(data["duration_seconds"], 0)
        self.assertNotIn("secret-value", json.dumps(data))
        self.assertIsNone(data["test_counts"])
        self.assertEqual("unknown", data["cache"]["state"])

    def test_failure_and_missing_command(self):
        self.assertEqual(
            7,
            measure.run_phase(
                self.directory,
                "fixture",
                [sys.executable, "-c", "raise SystemExit(7)"],
            ),
        )
        self.assertEqual(
            125,
            measure.run_phase(
                self.directory, "missing", [str(self.directory / "absent")]
            ),
        )

    def test_android_result_not_adb_exit_drives_phase_status(self):
        helper = (
            Path(measure.__file__).parents[1]
            / "android/check-one-instrumentation.sh"
        )
        success = "INSTRUMENTATION_STATUS_CODE: 1\nINSTRUMENTATION_STATUS_CODE: 0\nOK (1 test)\nINSTRUMENTATION_CODE: -1\n"
        fixtures = [
            ("success", success, 0, 0),
            ("crlf", success.replace("\n", "\r\n"), 0, 0),
            (
                "junit-failure",
                "FAILURES!!!\nTests run: 1, Failures: 1\nINSTRUMENTATION_CODE: -1\n",
                0,
                1,
            ),
            ("absent", "", 0, 1),
            ("incomplete", "OK (1 test)\n", 0, 1),
            ("zero", success.replace("OK (1 test)", "OK (0 tests)"), 0, 1),
            ("multiple", success.replace("OK (1 test)", "OK (2 tests)"), 0, 1),
            (
                "skipped",
                success.replace("STATUS_CODE: 0", "STATUS_CODE: -3"),
                0,
                1,
            ),
            ("adb-failure", success, 7, 7),
            ("duplicate", "OK (1 test)\n" + success, 0, 1),
            ("contradictory", "FAILURES!!!\n" + success, 0, 1),
            ("conflicting-final", success + "INSTRUMENTATION_CODE: 0\n", 0, 1),
            (
                "missing-test-status",
                "OK (1 test)\nINSTRUMENTATION_CODE: -1\n",
                0,
                1,
            ),
            (
                "duplicate-test-status",
                "INSTRUMENTATION_STATUS_CODE: 1\nINSTRUMENTATION_STATUS_CODE: 0\n"
                + success,
                0,
                1,
            ),
            ("conflicting-count", "OK (2 tests)\n" + success, 0, 1),
        ]
        for name, output, adb_exit, expected in fixtures:
            with self.subTest(name=name):
                result = subprocess.run(
                    [
                        sys.executable,
                        str(Path(measure.__file__)),
                        "run",
                        name,
                        "--",
                        "bash",
                        str(helper),
                        sys.executable,
                        "-c",
                        "import sys; sys.stdout.write(sys.argv[1]); sys.exit(int(sys.argv[2]))",
                        output,
                        str(adb_exit),
                    ],
                    env=dict(os.environ, TNTMUX_CI_RUN_DIR=str(self.directory)),
                    capture_output=True,
                    text=True,
                )
                self.assertEqual(expected, result.returncode, result.stderr)
                record = next(p for p in self.records() if p["id"] == name)
                self.assertEqual(
                    "passed" if expected == 0 else "failed", record["status"]
                )
                self.assertIn(
                    output.strip().replace("\r\n", "\n"), result.stdout
                )
                if expected:
                    self.assertIn(output.strip(), result.stderr)
                self.assertNotIn("OK (1 test)", json.dumps(record))

    def test_the_device_runner_refuses_android_variables_it_does_not_know(self):
        scripts = Path(measure.__file__).resolve().parents[1]
        runner = scripts / "android/run-device-tests.sh"
        text = runner.read_text()
        listed = text[
            text.index('KNOWN_ANDROID_VARIABLES="') : text.index(
                'unknown_android_variables=""'
            )
        ]
        known = set(re.findall(r"TNTMUX_ANDROID_[A-Z0-9_]+", listed))
        # Every name that the scripts, the workflows, and lab.env set or read is on the list, so none
        # of them can be in the environment when the runner refuses it.
        root = scripts.parent
        sources = [
            *sorted(scripts.rglob("*.sh")),
            *sorted(scripts.rglob("*.py")),
            *sorted((root / ".github/workflows").glob("*.yml")),
            root / "lab.env.example",
        ]
        used = set()
        for path in sources:
            if path.name.startswith("test_") or not path.exists():
                continue
            content = path.read_text().replace(listed, "")
            used |= set(re.findall(r"TNTMUX_ANDROID_[A-Z0-9_]+", content))
        self.assertEqual(
            [], sorted(used - known), "names missing from the runner's list"
        )
        base = {
            k: v
            for k, v in os.environ.items()
            if not k.startswith("TNTMUX_ANDROID_") and k != "GITHUB_ACTIONS"
        }
        for value in ("1", ""):
            with self.subTest(value=value):
                result = subprocess.run(
                    ["bash", str(runner)],
                    env=dict(base, TNTMUX_ANDROID_NOT_A_SWITCH=value),
                    capture_output=True,
                    text=True,
                    timeout=5,
                )
                self.assertEqual(2, result.returncode)
                self.assertIn(
                    "unknown variables set: TNTMUX_ANDROID_NOT_A_SWITCH",
                    result.stderr,
                )
        # Every listed name passes the check: the run stops at a later, ordinary refusal.
        everything = dict(base, **{name: "" for name in known})
        everything["TNTMUX_ANDROID_LOCAL_REPEAT"] = "2"
        result = subprocess.run(
            ["bash", str(runner)],
            env=everything,
            capture_output=True,
            text=True,
            timeout=5,
        )
        self.assertEqual(1, result.returncode, result.stderr)
        self.assertIn("require an explicit local case", result.stderr)

    def test_local_device_case_admission_fails_before_fixture_mutation(self):
        runner = (
            Path(measure.__file__).parents[1] / "android/run-device-tests.sh"
        )
        allowed = "testImeTransactionBoundPreventsJniFanoutBehindBlockedSend"
        fixtures = [
            ({"TNTMUX_ANDROID_SIZING_ONLY": "2"}, "must be 0 or 1"),
            (
                {
                    "TNTMUX_ANDROID_SIZING_ONLY": "1",
                    "TNTMUX_ANDROID_WORKSPACE_ONLY": "1",
                },
                "choose only one",
            ),
            (
                {
                    "TNTMUX_ANDROID_SIZING_ONLY": "1",
                    "TNTMUX_ANDROID_RECOVERY_ONLY": "1",
                },
                "choose only one",
            ),
            (
                {
                    "TNTMUX_ANDROID_SIZING_ONLY": "1",
                    "TNTMUX_ANDROID_COLLECTION_ONLY": "1",
                },
                "choose only one",
            ),
            (
                {
                    "TNTMUX_ANDROID_SIZING_ONLY": "1",
                    "TNTMUX_ANDROID_RESTART_ONLY": "1",
                },
                "choose only one",
            ),
            (
                {"TNTMUX_ANDROID_SIZING_ONLY": "1", "GITHUB_ACTIONS": "true"},
                "manual",
            ),
            (
                {
                    "TNTMUX_ANDROID_SIZING_ONLY": "1",
                    "TNTMUX_ANDROID_LOCAL_CASE": allowed,
                },
                "cannot combine",
            ),
            ({"TNTMUX_ANDROID_RESTART_ONLY": "2"}, "must be 0 or 1"),
            (
                {
                    "TNTMUX_ANDROID_RESTART_ONLY": "1",
                    "TNTMUX_ANDROID_COLLECTION_ONLY": "1",
                },
                "choose only one",
            ),
            (
                {
                    "TNTMUX_ANDROID_RESTART_ONLY": "1",
                    "TNTMUX_ANDROID_RECOVERY_ONLY": "1",
                },
                "choose only one",
            ),
            (
                {
                    "TNTMUX_ANDROID_RESTART_ONLY": "1",
                    "TNTMUX_ANDROID_WORKSPACE_ONLY": "1",
                },
                "choose only one",
            ),
            (
                {"TNTMUX_ANDROID_RESTART_ONLY": "1", "GITHUB_ACTIONS": "true"},
                "manual",
            ),
            (
                {
                    "TNTMUX_ANDROID_RESTART_ONLY": "1",
                    "TNTMUX_ANDROID_LOCAL_CASE": allowed,
                },
                "cannot combine",
            ),
            ({"TNTMUX_ANDROID_COLLECTION_ONLY": "2"}, "must be 0 or 1"),
            (
                {
                    "TNTMUX_ANDROID_COLLECTION_ONLY": "1",
                    "TNTMUX_ANDROID_RECOVERY_ONLY": "1",
                },
                "choose only one",
            ),
            (
                {
                    "TNTMUX_ANDROID_COLLECTION_ONLY": "1",
                    "TNTMUX_ANDROID_WORKSPACE_ONLY": "1",
                },
                "choose only one",
            ),
            (
                {
                    "TNTMUX_ANDROID_COLLECTION_ONLY": "1",
                    "GITHUB_ACTIONS": "true",
                },
                "manual",
            ),
            (
                {"TNTMUX_ANDROID_HARNESS_CASE": "testUnknown"},
                "harness-backed case",
            ),
            (
                {
                    "TNTMUX_ANDROID_HARNESS_CASE": "session-routes",
                    "TNTMUX_ANDROID_SIZING_ONLY": "1",
                },
                "choose only one",
            ),
            (
                {
                    "TNTMUX_ANDROID_HARNESS_CASE": "session-routes",
                    "TNTMUX_ANDROID_RESTART_ONLY": "1",
                },
                "choose only one",
            ),
            (
                {
                    "TNTMUX_ANDROID_HARNESS_CASE": "testLiveAttachInputRotationAndFlowControl",
                    "TNTMUX_ANDROID_WORKSPACE_ONLY": "1",
                },
                "choose only one",
            ),
            (
                {
                    "TNTMUX_ANDROID_HARNESS_CASE": "session-routes",
                    "GITHUB_ACTIONS": "true",
                },
                "manual",
            ),
            (
                {
                    "TNTMUX_ANDROID_HARNESS_CASE": "hosts",
                    "GITHUB_ACTIONS": "true",
                },
                "manual",
            ),
            (
                {
                    "TNTMUX_ANDROID_HARNESS_CASE": "hosts",
                    "TNTMUX_ANDROID_COVERAGE": "1",
                },
                "cannot combine",
            ),
            (
                {
                    "TNTMUX_ANDROID_HARNESS_CASE": "session-routes",
                    "TNTMUX_ANDROID_LOCAL_CASE": allowed,
                },
                "cannot combine",
            ),
            ({"TNTMUX_ANDROID_DEVICE_ONLY": "2"}, "must be 0 or 1"),
            (
                {"TNTMUX_ANDROID_DEVICE_ONLY": "1", "GITHUB_ACTIONS": "true"},
                "runs alone",
            ),
            (
                {
                    "TNTMUX_ANDROID_DEVICE_ONLY": "1",
                    "TNTMUX_ANDROID_RECOVERY_ONLY": "1",
                },
                "runs alone",
            ),
            (
                {
                    "TNTMUX_ANDROID_DEVICE_ONLY": "1",
                    "TNTMUX_ANDROID_TERMINAL_ONLY": "1",
                },
                "runs alone",
            ),
            (
                {
                    "TNTMUX_ANDROID_DEVICE_ONLY": "1",
                    "TNTMUX_ANDROID_LIVE_HOST_CHECKLIST": "1",
                },
                "runs alone",
            ),
            (
                {
                    "TNTMUX_ANDROID_DEVICE_ONLY": "1",
                    "TNTMUX_ANDROID_COVERAGE": "1",
                },
                "cannot combine with coverage",
            ),
            ({"TNTMUX_ANDROID_WORKSPACE_ONLY": "2"}, "must be 0 or 1"),
            (
                {
                    "TNTMUX_ANDROID_WORKSPACE_ONLY": "1",
                    "GITHUB_ACTIONS": "true",
                },
                "manual",
            ),
            (
                {
                    "TNTMUX_ANDROID_WORKSPACE_ONLY": "1",
                    "TNTMUX_ANDROID_LOCAL_CASE": allowed,
                },
                "cannot combine",
            ),
            (
                {
                    "TNTMUX_ANDROID_LOCAL_CASE": allowed,
                    "GITHUB_ACTIONS": "true",
                },
                "forbidden in CI",
            ),
            ({"TNTMUX_ANDROID_LOCAL_CASE": "testUnknown"}, "allowlisted"),
            (
                {
                    "TNTMUX_ANDROID_LOCAL_CASE": allowed,
                    "TNTMUX_ANDROID_LOCAL_REPEAT": "6",
                },
                "1 through 5",
            ),
            (
                {"TNTMUX_ANDROID_LOCAL_REPEAT": "2"},
                "require an explicit local case",
            ),
        ]
        for key in (
            "TNTMUX_ANDROID_COVERAGE",
            "TNTMUX_ANDROID_TERMINAL_ONLY",
            "TNTMUX_ANDROID_BACKGROUND_ONLY",
            "TNTMUX_ANDROID_CLIPBOARD_ONLY",
            "TNTMUX_ANDROID_LIVE_HOST_CHECKLIST",
        ):
            fixtures.append(
                (
                    {"TNTMUX_ANDROID_LOCAL_CASE": allowed, key: "1"},
                    "cannot combine",
                )
            )
            fixtures.append(
                (
                    {"TNTMUX_ANDROID_WORKSPACE_ONLY": "1", key: "1"},
                    "cannot combine",
                )
            )
            fixtures.append(
                (
                    {"TNTMUX_ANDROID_COLLECTION_ONLY": "1", key: "1"},
                    "cannot combine",
                )
            )
            fixtures.append(
                (
                    {"TNTMUX_ANDROID_RESTART_ONLY": "1", key: "1"},
                    "cannot combine",
                )
            )
            fixtures.append(
                (
                    {"TNTMUX_ANDROID_SIZING_ONLY": "1", key: "1"},
                    "cannot combine",
                )
            )
            fixtures.append(
                (
                    {"TNTMUX_ANDROID_HARNESS_CASE": "session-routes", key: "1"},
                    "cannot combine",
                )
            )
        for switches, expected in fixtures:
            with self.subTest(switches=switches):
                environment = {
                    k: v
                    for k, v in os.environ.items()
                    if not k.startswith("TNTMUX_ANDROID_")
                    and k != "GITHUB_ACTIONS"
                }
                result = subprocess.run(
                    ["bash", str(runner)],
                    env=dict(environment, **switches),
                    capture_output=True,
                    text=True,
                    timeout=5,
                )
                self.assertEqual(1, result.returncode)
                self.assertIn(expected, result.stderr)

    def test_the_nightlys_host_lane_writes_into_the_runs_directory(self):
        scripts = Path(measure.__file__).resolve().parents[1]
        fixture_root = self.directory / "fake-root"
        (fixture_root / "scripts/ci").mkdir(parents=True)
        base = {
            k: v for k, v in os.environ.items() if not k.startswith("TNTMUX_")
        }
        # run-device-tests.sh hands the host lane one run, its own when it has none: the summary reads its report there.
        runner = (scripts / "android/run-device-tests.sh").read_text()
        start = runner.index("# The host lane writes its evidence")
        # After every mode check and the startup fixture's exit: a refused run leaves no run behind.
        self.assertLess(
            runner.index('[ -z "$STARTUP_FIXTURE_LOCK" ] || exit 0'), start
        )
        shared = runner[start : runner.index("GRADLE=", start)]
        (fixture_root / "scripts/ci/measure.py").write_text(
            'import sys\nassert sys.argv[1:] == ["init"]\nprint("/new-run")\n'
        )
        for enabled, given, expected in (
            ("1", None, "/new-run"),
            ("1", "/given", "/given"),
            ("0", None, ""),
        ):
            with self.subTest(enabled=enabled, given=given):
                environment = dict(
                    base, **({"TNTMUX_CI_RUN_DIR": given} if given else {})
                )
                result = subprocess.run(
                    [
                        "bash",
                        "-c",
                        "set -euo pipefail; ROOT=$1; COVERAGE_ENABLED=$2; "
                        + shared
                        + 'bash -c \'printf "%s" "${TNTMUX_CI_RUN_DIR:-}"\'',
                        "fixture",
                        str(fixture_root),
                        enabled,
                    ],
                    capture_output=True,
                    text=True,
                    timeout=10,
                    env=environment,
                )
                self.assertEqual(
                    (0, expected),
                    (result.returncode, result.stdout),
                    result.stderr,
                )

    def test_build_daemons_stop_only_in_ci_with_the_runners_gradle_home(self):
        runner = (
            Path(measure.__file__).parents[1] / "android/run-device-tests.sh"
        ).read_text()
        call = (
            '"$ROOT/scripts/android/stop-ci-gradle.sh" "before the device tier"'
        )
        first = runner.index(call)
        self.assertEqual(1, runner.count(call))
        # After the last build, before the emulator boots.
        self.assertLess(
            runner.index(
                ":app:lintDebug :app:assembleDebug :app:assembleDebugAndroidTest"
            ),
            first,
        )
        self.assertLess(first, runner.index("ci_phase android.emulator-boot"))
        cache = self.directory / "build-cache"
        ci_home = str(cache.resolve() / "ci" / "gradle")
        root = self.directory / "checkout"
        script = Path("scripts/android/stop-ci-gradle.sh")
        for checkout in (root, self.directory / "no-checkout"):
            (checkout / script.parent).mkdir(parents=True)
            shutil.copy2(ROOT / script, checkout / script)
        (root / "scripts/ci").symlink_to(
            ROOT / "scripts/ci", target_is_directory=True
        )
        (root / "android").mkdir()
        gradle = root / "android/gradlew"
        log = self.directory / "gradle.log"
        gradle.write_text(
            '#!/usr/bin/env bash\nprintf "%s\\n" "$*" >>"$TNTMUX_FIXTURE_GRADLE_LOG"\n'
            'printf "1 Daemon stopped\\n"\nexit "${TNTMUX_FIXTURE_GRADLE_EXIT:-0}"\n'
        )
        gradle.chmod(0o700)
        base = {
            k: v
            for k, v in os.environ.items()
            if k not in ("GITHUB_ACTIONS", "GRADLE_USER_HOME")
        }
        base.update(
            TNTMUX_BUILD_CACHE=str(cache), TNTMUX_FIXTURE_GRADLE_LOG=str(log)
        )
        ci = {"GITHUB_ACTIONS": "true", "GRADLE_USER_HOME": ci_home}
        missing_root = self.directory / "no-checkout"
        for extra, checkout, stopped in (
            ({}, root, False),
            ({"GITHUB_ACTIONS": "true"}, root, False),
            ({"GRADLE_USER_HOME": ci_home}, root, False),
            (
                dict(ci, GRADLE_USER_HOME=str(self.directory / ".gradle")),
                root,
                False,
            ),
            (ci, missing_root, False),
            (ci, root, True),
            (dict(ci, TNTMUX_FIXTURE_GRADLE_EXIT="3"), root, True),
        ):
            with self.subTest(extra=extra, checkout=checkout):
                log.unlink(missing_ok=True)
                result = subprocess.run(
                    [str(checkout / script), "fixture"],
                    capture_output=True,
                    text=True,
                    timeout=20,
                    env=dict(base, **extra),
                )
                self.assertEqual(0, result.returncode, result.stderr)
                self.assertEqual(stopped, log.exists())
                if stopped:
                    self.assertEqual("--stop\n", log.read_text())
                    self.assertIn(
                        "this job's idle Gradle daemons, fixture, with ",
                        result.stderr,
                    )
                    self.assertIn(
                        "MB available: 1 Daemon stopped", result.stderr
                    )
                elif extra.get("GITHUB_ACTIONS") == "true" and extra.get(
                    "GRADLE_USER_HOME"
                ):
                    # In CI a skipped stop says so, rather than looking like one never reached.
                    self.assertIn(
                        "not stopped, since GRADLE_USER_HOME is not CI's own",
                        result.stderr,
                    )

    def test_required_environment_fails_before_launch(self):
        sentinel = self.directory / "should-not-exist"
        with patch.dict(os.environ, {}, clear=True):
            code = measure.run_phase(
                self.directory,
                "fixture",
                ["touch", str(sentinel)],
                requires=["REQUIRED"],
            )
        self.assertEqual(125, code)
        self.assertFalse(sentinel.exists())

    def test_precondition_survives_telemetry_opt_out(self):
        sentinel = self.directory / "should-not-exist"
        result = subprocess.run(
            [
                sys.executable,
                str(Path(measure.__file__)),
                "run",
                "--require-env",
                "TNTMUX_DOCKER_HARNESS",
                "fixture",
                "--",
                "touch",
                str(sentinel),
            ],
            env=dict(os.environ, TNTMUX_DOCKER_HARNESS="0"),
            capture_output=True,
        )
        self.assertEqual(125, result.returncode)
        self.assertFalse(sentinel.exists())

    def test_invalid_duration_fails_summary_without_nonfinite_totals(self):
        measure.run_phase(
            self.directory, "fixture", [sys.executable, "-c", "pass"]
        )
        path = next((self.directory / "phases").glob("*.json"))
        data = json.loads(path.read_text())
        data["duration_seconds"] = float("nan")
        measure.write_json(path, data)
        with contextlib.redirect_stdout(io.StringIO()):
            self.assertEqual(1, measure.summarize(self.directory))
        self.assertEqual(
            0,
            json.loads((self.directory / "summary.json").read_text())[
                "top_level_seconds"
            ],
        )

    def test_summary_missing_and_nested(self):
        with contextlib.redirect_stdout(io.StringIO()):
            self.assertEqual(1, measure.summarize(self.directory))
        measure.run_phase(
            self.directory, "fixture", [sys.executable, "-c", "pass"]
        )
        parent = self.records()[0]["invocation"]
        with patch.dict(os.environ, {"TNTMUX_CI_PARENT": parent}):
            measure.run_phase(
                self.directory, "child", [sys.executable, "-c", "pass"]
            )
        with contextlib.redirect_stdout(io.StringIO()):
            self.assertEqual(0, measure.summarize(self.directory))
        summary = json.loads((self.directory / "summary.json").read_text())
        self.assertEqual(2, summary["phase_count"])
        self.assertEqual(
            next(p for p in self.records() if p["id"] == "fixture")[
                "duration_seconds"
            ],
            summary["top_level_seconds"],
        )

    def test_transparent_output(self):
        env = dict(os.environ, TNTMUX_CI_RUN_DIR=str(self.directory))
        result = subprocess.run(
            [
                sys.executable,
                str(Path(measure.__file__)),
                "run",
                "fixture",
                "--",
                sys.executable,
                "-c",
                "import sys; print('out'); print('err',file=sys.stderr);sys.exit(3)",
            ],
            env=env,
            capture_output=True,
            text=True,
        )
        self.assertEqual(
            (3, "out\n", "err\n"),
            (result.returncode, result.stdout, result.stderr),
        )

    def test_summary_exposes_gradle_configuration_and_test_task_reuse(self):
        measure.run_phase(
            self.directory, "fixture", [sys.executable, "-c", "pass"]
        )
        build = {
            "complete": True,
            "outcomes": {"FROM-CACHE": 1},
            "configuration_cache": {"state": "reused"},
        }
        measure.write_json(self.directory / "gradle-fixture.json", build)
        with contextlib.redirect_stdout(io.StringIO()):
            self.assertEqual(0, measure.summarize(self.directory))
        summary = json.loads((self.directory / "summary.json").read_text())
        self.assertEqual(["reused"], summary["gradle_configuration_cache"])
        self.assertEqual(
            {"FROM-CACHE": 1}, summary["build_reuse"]["gradle_tasks"]
        )
        rendered = (self.directory / "summary.md").read_text()
        self.assertIn(
            "Gradle configuration cache by invocation: reused", rendered
        )

    def test_summary_includes_the_coverage_gates_report(self):
        measure.run_phase(
            self.directory, "fixture", [sys.executable, "-c", "pass"]
        )
        (self.directory / "coverage").mkdir()
        (self.directory / "coverage/gate.md").write_text(
            "## Coverage\n\n**Patch:** 9 of 10 changed lines\n"
        )
        with contextlib.redirect_stdout(io.StringIO()):
            self.assertEqual(0, measure.summarize(self.directory))
        rendered = (self.directory / "summary.md").read_text()
        self.assertIn(
            "## Coverage\n\n**Patch:** 9 of 10 changed lines", rendered
        )

    def test_signal_forwarded_and_cleanup(self):
        marker = self.directory / "ready"
        cleanup = self.directory / "cleaned"
        code = (
            "import pathlib,signal,time,sys; "
            f"signal.signal(signal.SIGTERM,lambda *_:(pathlib.Path({str(cleanup)!r}).touch(),sys.exit(0))); "
            f"pathlib.Path({str(marker)!r}).touch(); time.sleep(20)"
        )
        process = subprocess.Popen(
            [
                sys.executable,
                str(Path(measure.__file__)),
                "run",
                "fixture",
                "--",
                sys.executable,
                "-c",
                code,
            ],
            env=dict(os.environ, TNTMUX_CI_RUN_DIR=str(self.directory)),
        )
        try:
            deadline = time.monotonic() + 5
            while not marker.exists() and time.monotonic() < deadline:
                time.sleep(0.01)
            self.assertTrue(marker.exists())
            process.send_signal(signal.SIGTERM)
            self.assertEqual(143, process.wait(timeout=5))
            self.assertTrue(cleanup.exists())
            self.assertEqual("interrupted", self.records()[0]["status"])
        finally:
            if process.poll() is None:
                process.kill()
                process.wait()

    def test_unavailable_host_metrics(self):
        with patch.object(Path, "read_text", side_effect=OSError):
            self.assertIsNotNone(measure.host_sample()["unavailable"])

    def test_cancellation_during_launch_reaches_child_before_wait(self):
        for parent in (None, "owned-parent"):
            with self.subTest(parent=parent):
                child = Mock(pid=123456789)

                def launch(*_args, **_kwargs):
                    os.kill(os.getpid(), signal.SIGTERM)
                    return child

                def wait():
                    if parent is None:
                        killpg.assert_called_once_with(
                            child.pid, signal.SIGTERM
                        )
                        child.send_signal.assert_not_called()
                    else:
                        child.send_signal.assert_called_once_with(
                            signal.SIGTERM
                        )
                        killpg.assert_not_called()
                    return 0

                child.wait.side_effect = wait
                with (
                    patch.dict(
                        os.environ,
                        {} if parent is None else {"TNTMUX_CI_PARENT": parent},
                    ),
                    patch.object(
                        measure.subprocess, "Popen", side_effect=launch
                    ),
                    patch.object(measure.os, "killpg") as killpg,
                ):
                    self.assertEqual(
                        143,
                        measure.run_phase(
                            self.directory, "fixture", ["mock-command"]
                        ),
                    )
        self.assertTrue(
            all(record["status"] == "interrupted" for record in self.records())
        )

    def test_pilot_helper_requires_parent_ownership_and_lock(self):
        root = Path(measure.__file__).resolve().parents[2]
        helper = root / "scripts/android/emulator-lifecycle.sh"
        foreign = subprocess.Popen(
            [sys.executable, "-c", "import time; time.sleep(20)"]
        )
        try:
            script = """set -euo pipefail
source "$1"
exec 9>"$2"
avd="tntmux-device-api$6-$$"
"$4" -c 'import pathlib,sys,time; pathlib.Path(sys.argv[1]).touch(); time.sleep(20)' "$5" -avd "$avd" -port 5556 9>&- &
owned=$!
sleep 20 9>&- &
unrelated=$!
trap 'kill "$owned" "$unrelated"; wait "$owned" "$unrelated" 2>/dev/null || true' EXIT
for _ in $(seq 1 100); do [ ! -e "$5" ] || break; sleep .01; done
[ -e "$5" ]
# Merely opening the descriptor must not authorize the fixture.
if tntmux_android_assert_fixture_parent "$owned" "$$" "$2" "$4" "$avd"; then exit 1; fi
flock -n 9
tntmux_android_assert_fixture_parent "$owned" "$$" "$2" "$4" "$avd"
if tntmux_android_assert_fixture_parent "$3" "$$" "$2" "$4" "$avd"; then exit 2; fi
if tntmux_android_assert_fixture_parent "$unrelated" "$$" "$2" "$4" "$avd"; then exit 3; fi
if tntmux_android_assert_fixture_parent "$owned" "$$" "$2" "$4" foreign-avd; then exit 4; fi
# The harness's AVD names only the images it runs.
if tntmux_android_assert_fixture_parent "$owned" "$$" "$2" "$4" "tntmux-device-api38-$$"; then exit 7; fi
# A known executable alone is insufficient: the child's AVD/port must match.
if tntmux_android_assert_fixture_parent "$unrelated" "$$" "$2" /usr/bin/sleep "$avd"; then exit 5; fi
exec 9>&-
if tntmux_android_assert_fixture_parent "$owned" "$$" "$2" "$4" "$avd"; then exit 6; fi
"""
            # The API 36 fixture's AVD, and the API 37 one's (run-device-tests.sh's TNTMUX_ANDROID_API).
            for api in ("36", "37"):
                ready = self.directory / f"owned-ready-{api}"
                result = subprocess.run(
                    [
                        "bash",
                        "-c",
                        script,
                        "bash",
                        str(helper),
                        str(self.directory / "lock"),
                        str(foreign.pid),
                        sys.executable,
                        str(ready),
                        api,
                    ],
                    capture_output=True,
                    text=True,
                    timeout=5,
                )
                self.assertEqual(
                    0, result.returncode, f"API {api}: {result.stderr}"
                )
            self.assertIsNone(foreign.poll())
        finally:
            foreign.terminate()
            foreign.wait()

    def test_workflow_inventory_has_exactly_one_wrapper_per_required_phase(
        self,
    ):
        check_acceptance_inventory(
            self, ROOT / ".github/workflows/acceptance.yml"
        )

    def test_final_acceptance_requires_every_job_to_succeed(self):
        final = workflow_jobs(
            (ROOT / ".github/workflows/acceptance.yml").read_text()
        )["acceptance"]
        command = final.split("        run: |\n", 1)[1].split("\n  #", 1)[0]
        summary = self.directory / "github-summary"
        for status in ("success", "failure", "skipped", "cancelled"):
            with self.subTest(status=status):
                summary.write_text("")
                jobs = {
                    "assembly": {
                        "result": "success",
                        "outputs": {"apks": "123"},
                    },
                    "device": {"result": status},
                }
                result = subprocess.run(
                    ["bash", "-e", "-c", command],
                    text=True,
                    capture_output=True,
                    timeout=5,
                    env=dict(
                        os.environ,
                        JOBS=json.dumps(jobs),
                        GITHUB_STEP_SUMMARY=str(summary),
                    ),
                )
                self.assertEqual(
                    status == "success", result.returncode == 0, result.stderr
                )
                self.assertIn(
                    "| device | " + status + " |", summary.read_text()
                )

    def test_prebuilt_device_tests_require_their_own_pair_before_using_the_sdk(
        self,
    ):
        runner = ROOT / "scripts/android/run-device-tests.sh"
        base = {
            k: v
            for k, v in os.environ.items()
            if not k.startswith("TNTMUX_ANDROID_")
        }
        for keystore, names in (
            (
                False,
                [
                    "app-debug.apk",
                    "app-debug-androidTest.apk",
                    "app-minified.apk",
                    "smoke-minified.apk",
                ],
            ),
            (
                True,
                [
                    "keyvault-debug-androidTest.apk",
                    "secrets-debug-androidTest.apk",
                ],
            ),
        ):
            with self.subTest(keystore=keystore):
                apks = self.directory / ("keystore" if keystore else "device")
                apks.mkdir()
                for name in names:
                    result = subprocess.run(
                        ["bash", str(runner), "--prebuilt-apks", str(apks)],
                        capture_output=True,
                        text=True,
                        timeout=5,
                        env=dict(
                            base,
                            ANDROID_HOME="/missing",
                            TNTMUX_ANDROID_KEYSTORE_ONLY=str(int(keystore)),
                        ),
                    )
                    self.assertNotEqual(0, result.returncode)
                    self.assertIn(
                        f"missing {apks / name}. Rerun the assembly job",
                        result.stderr,
                    )
                    (apks / name).write_bytes(b"fixture")

    def test_workflow_steps_exec_measure_py_and_sweep_only_this_run(self):
        for name in ("acceptance.yml", "gboard-live.yml"):
            check_measured_steps(self, ROOT / ".github/workflows" / name)

    def test_a_job_measures_its_share_of_the_inventory(self):
        phases = ROOT / "scripts/ci/phases.json"
        inventory = json.loads(phases.read_text())
        self.assertEqual(
            inventory["phases"], measure.load_inventory(phases)["phases"]
        )
        for job, share in inventory["jobs"].items():
            with self.subTest(job=job):
                self.assertEqual(
                    share, measure.load_inventory(phases, job)["phases"]
                )
        with self.assertRaisesRegex(ValueError, "no job 'emulator'"):
            measure.load_inventory(phases, "emulator")
        # Jobs that leave a phase out, list one twice, or add one would make a night pass without it, or never.
        fixture = self.directory / "phases.json"
        for jobs in (
            {"a": ["one"], "b": []},
            {"a": ["one", "two"], "b": ["two"]},
            {"a": ["one", "two", "three"]},
        ):
            fixture.write_text(
                json.dumps({"phases": ["one", "two"], "jobs": jobs})
            )
            with (
                self.subTest(jobs=jobs),
                self.assertRaisesRegex(ValueError, "split its phases exactly"),
            ):
                measure.load_inventory(fixture)
        fixture.write_text(json.dumps({"phases": ["one"]}))
        with self.assertRaisesRegex(ValueError, "no job 'a'"):
            measure.load_inventory(fixture, "a")
        # The command line: a job's run requires only its share, and a job needs an inventory to share.
        environment = dict(
            os.environ, XDG_STATE_HOME=str(self.directory / "state")
        )
        result = subprocess.run(
            [
                sys.executable,
                measure.__file__,
                "init",
                "--inventory",
                str(phases),
                "--job",
                "device",
            ],
            capture_output=True,
            text=True,
            env=environment,
            timeout=30,
        )
        self.assertEqual(0, result.returncode, result.stderr)
        run = json.loads((Path(result.stdout.strip()) / "run.json").read_text())
        self.assertEqual(["android"], run["inventory"]["phases"])
        result = subprocess.run(
            [sys.executable, measure.__file__, "init", "--job", "device"],
            capture_output=True,
            text=True,
            env=environment,
            timeout=30,
        )
        self.assertEqual(2, result.returncode)
        self.assertIn("--job needs --inventory", result.stderr)

    def test_runner_style_cancellation_reaches_an_exec_step_child(self):
        # As the Actions runner cancels a step: bash -e runs the step script, then
        # SIGINT and, 7.5 s later, SIGTERM go to that bash's PID only. The child
        # outlives SIGINT (as a cleanup still running would), so it needs both.
        import shlex

        marker = self.directory / "ready"
        received = self.directory / "received"
        code = (
            "import pathlib,signal,sys,time; "
            f"log=lambda name: open({str(received)!r}, 'a').write(name + ' '); "
            "signal.signal(signal.SIGINT, lambda *_: log('INT')); "
            "signal.signal(signal.SIGTERM, lambda *_: (log('TERM'), sys.exit(0))); "
            f"pathlib.Path({str(marker)!r}).touch(); time.sleep(20)"
        )
        command = [
            sys.executable,
            str(Path(measure.__file__)),
            "run",
            "fixture",
            "--",
            sys.executable,
            "-c",
            code,
        ]
        script = self.directory / "step.sh"
        script.write_text("exec " + shlex.join(command) + "\n")
        process = subprocess.Popen(
            ["bash", "-e", str(script)],
            env=dict(os.environ, TNTMUX_CI_RUN_DIR=str(self.directory)),
        )

        def wait_for(condition):
            deadline = time.monotonic() + 5
            while not condition() and time.monotonic() < deadline:
                time.sleep(0.01)
            self.assertTrue(condition())

        try:
            wait_for(marker.exists)
            process.send_signal(signal.SIGINT)
            wait_for(
                lambda: received.exists() and "INT" in received.read_text()
            )
            process.send_signal(signal.SIGTERM)
            self.assertEqual(130, process.wait(timeout=5))
            self.assertEqual("INT TERM ", received.read_text())
            self.assertEqual("interrupted", self.records()[0]["status"])
        finally:
            if process.poll() is None:
                process.kill()
                process.wait()

    def test_pilot_helper_supports_kvm_primary_group(self):
        # The emulator's launch (run-device-tests.sh) with its real device, then each of its two ways forced: a
        # device this user can open runs the command directly, one it can't through `sg kvm`.
        helper = (
            Path(measure.__file__).resolve().parents[2]
            / "scripts/android/emulator-lifecycle.sh"
        )
        script = """set -euo pipefail
source "$1"
exec 9>"$2"
flock -n 9
export TNTMUX_FIXTURE_AVD="tntmux-device-api36-$$"
tntmux_android_exec_with_kvm "$5" env TNTMUX_FIXTURE=1 "$3" -c "import pathlib,sys,time; pathlib.Path(sys.argv[1]).touch(); time.sleep(20)" "$4" -avd "$TNTMUX_FIXTURE_AVD" -port 5556 9>&- &
owned=$!
trap 'kill "$owned"; wait "$owned" 2>/dev/null || true' EXIT
for _ in $(seq 1 100); do [ ! -e "$4" ] || break; sleep .01; done
[ -e "$4" ]
tntmux_android_assert_fixture_parent "$owned" "$$" "$2" "$3" "$TNTMUX_FIXTURE_AVD"
# Matching group credentials must not turn a wrong executable into a match.
if tntmux_android_assert_fixture_parent "$owned" "$$" "$2" /usr/bin/sleep "$TNTMUX_FIXTURE_AVD"; then exit 1; fi
"""
        openable = self.directory / "openable-device"
        openable.touch()
        devices = [("direct", str(openable))]
        # Only util-linux's sg execs its command in place; shadow's (Ubuntu 24.04) forks it, and a user outside
        # the kvm group can't use it at all. There, the launch is direct (the public workflow's udev rule), or
        # this machine runs no emulator.
        sg = (
            subprocess.run(
                ["sg", "--version"], capture_output=True, text=True
            ).stdout
            if shutil.which("sg")
            else ""
        )
        sg_execs = (
            "util-linux" in sg
            and "kvm"
            in subprocess.check_output(["id", "-nG"], text=True).split()
        )
        if sg_execs:
            devices.append(("sg", str(self.directory / "no-such-device")))
        if sg_execs or os.access("/dev/kvm", os.R_OK | os.W_OK):
            devices.append(("real", "/dev/kvm"))
        for name, device in devices:
            with self.subTest(launch=name):
                ready = self.directory / ("kvm-ready-" + name)
                result = subprocess.run(
                    [
                        "bash",
                        "-c",
                        script,
                        "bash",
                        str(helper),
                        str(self.directory / "kvm-lock"),
                        sys.executable,
                        str(ready),
                        device,
                    ],
                    capture_output=True,
                    text=True,
                    timeout=5,
                )
                self.assertEqual(0, result.returncode, result.stderr)

    def test_nested_cancellation_does_not_strand_child_or_signal_foreign_process(
        self,
    ):
        marker = self.directory / "nested-ready"
        cleaned = self.directory / "nested-cleaned"
        measure_path = str(Path(measure.__file__))
        leaf = (
            "import pathlib,signal,time,sys; "
            f"signal.signal(signal.SIGTERM,lambda *_:(pathlib.Path({str(cleaned)!r}).touch(),sys.exit(0))); "
            f"pathlib.Path({str(marker)!r}).touch(); time.sleep(20)"
        )
        nested = [
            sys.executable,
            measure_path,
            "run",
            "child",
            "--",
            sys.executable,
            "-c",
            leaf,
        ]
        foreign = subprocess.Popen(
            [sys.executable, "-c", "import time; time.sleep(20)"]
        )
        outer = subprocess.Popen(
            [sys.executable, measure_path, "run", "fixture", "--", *nested],
            env=dict(os.environ, TNTMUX_CI_RUN_DIR=str(self.directory)),
        )
        try:
            deadline = time.monotonic() + 5
            while not marker.exists() and time.monotonic() < deadline:
                time.sleep(0.01)
            self.assertTrue(marker.exists())
            outer.terminate()
            self.assertEqual(143, outer.wait(timeout=5))
            self.assertTrue(cleaned.exists())
            self.assertIsNone(foreign.poll())
        finally:
            if outer.poll() is None:
                outer.kill()
            outer.wait()
            foreign.terminate()
            foreign.wait()

    def test_parallel_summary_uses_interval_union_not_summed_durations_for_gaps(
        self,
    ):
        run = json.loads((self.directory / "run.json").read_text())
        run["started_monotonic_ns"] = 1_000_000_000
        run["inventory"]["phases"] = ["one", "two"]
        measure.write_json(self.directory / "run.json", run)
        for name, start, parent in (
            ("one", 1, None),
            ("two", 6, None),
            ("nested", 6, "one"),
        ):
            measure.write_json(
                self.directory / "phases" / (name + ".json"),
                {
                    "schema_version": 1,
                    "id": name,
                    "invocation": name,
                    "parent": parent,
                    "started_monotonic_ns": start * 1_000_000_000,
                    "duration_seconds": 10,
                    "status": "passed",
                },
            )
        with (
            patch.object(
                measure.time, "monotonic_ns", return_value=21_000_000_000
            ),
            contextlib.redirect_stdout(io.StringIO()),
        ):
            self.assertEqual(0, measure.summarize(self.directory))
        summary = json.loads((self.directory / "summary.json").read_text())
        self.assertEqual(20, summary["top_level_seconds"])
        self.assertEqual(15, summary["active_top_level_seconds"])
        self.assertEqual(5, summary["top_level_overlap_seconds"])
        self.assertEqual(5, summary["unattributed_gap_seconds"])

    def test_pruning_does_not_follow_foreign_directory(self):
        foreign = self.directory / "foreign"
        foreign.mkdir()
        (foreign / "keep").touch()
        (self.directory / ("run-" + "a" * 32)).symlink_to(
            foreign, target_is_directory=True
        )
        measure.prune(self.directory, cap=0)
        self.assertTrue((foreign / "keep").exists())


if __name__ == "__main__":
    unittest.main()
