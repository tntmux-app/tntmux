import json
import copy
import contextlib
import io
import os
import posixpath
import re
from pathlib import Path
import subprocess
import sys
import tempfile
from types import SimpleNamespace
import unittest
from unittest.mock import patch

import feedback
import fixtures
import measure

# Tests that invoke `feedback.execute` or `feedback.run` with stub phases must remove (`pop`)
# `TNTMUX_CI_PARENT` and `TNTMUX_CI_RUN_DIR` inside `patch.dict` rather than setting them to `""`,
# because `measure.py` checks `parent is None` and treats non-None values as non-top-level.


def check_workflow_lanes(case, workflows):
    """Pull requests and pushes run feedback.py's selection (ci.yml), never the device tier; the full
    acceptance runs nightly and by hand, but never for a pull request or a push. Where
    ci.yml installs the pinned toolchains, feedback.py runs in the job that installed them: their
    TNTMUX_TOOLCHAIN_ROOT is how a pin change rebuilds everything there. An evidence upload takes what
    measure.py writes."""
    full = (workflows / "acceptance.yml").read_text()
    fast = (workflows / "ci.yml").read_text()
    case.assertIn("\n  schedule:", full)
    case.assertIn("workflow_dispatch:", full)
    case.assertNotIn("pull_request:", full)
    case.assertNotIn("  push:", full)
    case.assertIn("cancel-in-progress: false", full)
    if "public_feedback.py plan" in fast:
        for job in (
            "select",
            "policy",
            "rust",
            "macos",
            "android_host",
            "android_lint",
            "android_apk",
            "binding_fixtures",
            "android_r8",
            "ci",
        ):
            case.assertIn(f"\n  {job}:\n", fast)
        case.assertIn(
            "needs: [select, policy, rust, macos, android_host, android_lint, android_apk, binding_fixtures, android_r8]",
            fast,
        )
        case.assertIn("public_feedback.py gate", fast)
        case.assertNotIn("run-device-tests.sh", fast)
        return
    case.assertIn("feedback.py run", fast)
    case.assertNotIn("run-device-tests.sh", fast)
    jobs = fast.split("\njobs:\n", 1)[1]
    case.assertEqual(
        1,
        len(
            [
                line
                for line in jobs.splitlines()
                if line.startswith("  ") and line[2] not in " #"
            ]
        ),
        "ci.yml is one job",
    )
    commands = [
        line.strip()
        for line in fast.splitlines()
        if not line.strip().startswith("#")
    ]
    installs = [
        line.split("scripts/toolchain/install.py", 1)[1].split()
        for line in commands
        if "scripts/toolchain/install.py" in line
    ]
    if installs:
        case.assertEqual(1, len(installs))
        case.assertEqual("--github-env", installs[0][0])
        # No emulator on a pull request: the nightly runs it.
        case.assertFalse({"all", "emulator"} & set(installs[0][1:]))
        install = next(
            i
            for i, line in enumerate(commands)
            if "scripts/toolchain/install.py" in line
        )
        run = next(
            i
            for i, line in enumerate(commands)
            if "python3 scripts/ci/feedback.py run " in line
        )
        case.assertLess(install, run)
    # Where ci.yml keeps the run's evidence, it uploads the records measure.py writes. A hosted runner sets
    # no XDG_STATE_HOME, so they are under ~/.local/state.
    with patch.dict(os.environ):
        os.environ.pop("XDG_STATE_HOME", None)
        records = measure.state_root().relative_to(Path.home())
    for step in fast.split("uses: actions/upload-artifact@")[1:]:
        case.assertIn(
            f"\n          path: ~/{records}/\n", step.split("\n      - ", 1)[0]
        )


class FeedbackTests(unittest.TestCase):
    def test_format_selection_includes_kotlin_scripts_and_the_shared_wrapper_guard(
        self,
    ):
        for path in (
            "scripts/jvm/example.main.kts",
            "scripts/android/GradleWrapper.java",
            "scripts/ci/package_cycles.py",
        ):
            with self.subTest(path=path):
                self.assertIn(
                    "kotlin-format",
                    feedback.plan_for([path], "HEAD")["selected"],
                )

    def test_paste_inputs_name_files_that_exist(self):
        # A renamed or deleted input would silently stop PR CI from selecting the paste-faults lane.
        self.assertEqual(
            [],
            sorted(
                path
                for path in feedback.PASTE_INPUTS
                if not (feedback.ROOT / path).is_file()
            ),
        )

    def test_jvm_fetch_and_verification_changes_select_both_proofs(self):
        for path in feedback.rust_feedback.JVM_PIN_INPUTS:
            with self.subTest(path=path):
                plan = feedback.plan_for([path], "HEAD")
                self.assertTrue(
                    {"paste-contract-faults", "rust-harness"}
                    <= set(plan["selected"])
                )
                self.assertIn("jvm", plan["run_by_rust_coverage"])

    def test_host_overlaps_only_checks_after_policy_and_floor_preflight(self):
        selected = [
            *feedback.CHEAP,
            "logic-clippy",
            "logic-default",
            "deny",
            "host-coverage",
            "coverage",
            "feedback-budget",
        ]
        preflight, parallel = feedback.execution_groups(selected)
        self.assertEqual(["policy"], preflight)
        # The one Gradle run starts first; the cheap checks and the Rust checks share the pool's other worker.
        self.assertEqual("host-coverage", parallel[0])
        self.assertTrue(
            {"logic-clippy", "logic-default", "deny"} <= set(parallel)
        )
        self.assertNotIn("coverage", parallel)
        self.assertNotIn("feedback-budget", parallel)
        self.assertFalse(set(preflight) & set(parallel))
        self.assertEqual(
            set(selected),
            set(preflight) | set(parallel) | {"coverage", "feedback-budget"},
        )
        # Without a host lane, the lint run is the Gradle run that starts first.
        _, parallel = feedback.execution_groups(
            [*feedback.CHEAP, "logic-default", "android-lint", "rust-coverage"]
        )
        self.assertEqual("android-lint", parallel[0])
        self.assertNotIn("rust-coverage", parallel)
        # With both, the lint run waits for the host lane: never two Gradle builds of one project at once.
        _, parallel = feedback.execution_groups(
            [*feedback.CHEAP, "host-coverage", "coverage", "android-lint"]
        )
        self.assertEqual("host-coverage", parallel[0])
        self.assertNotIn("android-lint", parallel)

    @unittest.skipUnless(
        hasattr(os, "sched_getaffinity"), "Linux's CPU allocation (CI runs it)"
    )
    def test_failed_preflight_never_starts_host_or_other_checks(self):
        for failing in ("policy",):
            with (
                self.subTest(failing=failing),
                tempfile.TemporaryDirectory() as temp,
                patch.object(measure, "state_root", return_value=Path(temp)),
            ):
                plan = feedback.plan_for(
                    ["android/app/build.gradle.kts"], "HEAD"
                )
                plan["selected"] = [
                    "policy",
                    "logic-default",
                    "host-coverage",
                    "android-lint",
                    "feedback-budget",
                ]
                fake = {
                    phase: [
                        sys.executable,
                        "-c",
                        "raise SystemExit(%d)" % (7 if phase == failing else 0),
                    ]
                    for phase in plan["selected"]
                }
                with (
                    patch.object(feedback, "commands", return_value=fake),
                    patch.object(feedback.phase_pool, "run") as pool,
                    patch.dict(os.environ, {"GITHUB_STEP_SUMMARY": ""}),
                    contextlib.redirect_stdout(io.StringIO()),
                ):
                    self.assertEqual(7, feedback.execute(plan))
                    pool.assert_not_called()

    def test_energy_bench_fixtures_run_only_when_the_change_touches_them(self):
        everything = fixtures.modules()
        self.assertTrue(fixtures.ENERGY < set(everything))
        kotlin = fixtures.modules(
            [
                "android/feature/desktop/src/main/kotlin/com/tntmux/feature/desktop/TileBody.kt"
            ]
        )
        self.assertEqual(
            sorted(
                set(everything)
                - fixtures.ENERGY
                - fixtures.SIGNING
                - fixtures.WRAPPER
                - fixtures.LIBVTERM
            ),
            kotlin,
        )
        self.assertIn("test_coverage_gate.py", kotlin)
        for path in (
            "scripts/energy/bench.py",
            "scripts/energy-check.py",
            "scripts/ci/test_bench_loads.py",
        ):
            self.assertEqual(
                sorted(
                    set(everything)
                    - fixtures.SIGNING
                    - fixtures.WRAPPER
                    - fixtures.LIBVTERM
                ),
                fixtures.modules([path]),
            )
        # A PR's run gets its paths and records what it left out; a push to main runs every module.
        self.assertEqual(
            [sys.executable, "scripts/ci/fixtures.py", "--changed", "a.kt"],
            feedback.commands("base", changed=["a.kt"])["ci-fixtures"],
        )
        self.assertEqual(
            [sys.executable, "scripts/ci/fixtures.py"],
            feedback.commands("base")["ci-fixtures"],
        )
        self.assertEqual(
            [sys.executable, "scripts/ci/source_patches.py", "verify"],
            feedback.commands("base")["source-patch-provenance"],
        )
        with patch.object(feedback, "git", return_value="0" * 40):
            pr = feedback.plan_for(["scripts/ci/feedback.py"], "base")
            push = feedback.plan_for(
                ["scripts/ci/feedback.py"], "base", pull_request=False
            )
        self.assertEqual(
            (
                "changed",
                sorted(
                    fixtures.ENERGY
                    | fixtures.SIGNING
                    | fixtures.WRAPPER
                    | fixtures.LIBVTERM
                ),
            ),
            (pr["fixture_selection"], pr["deferred_fixtures"]),
        )
        self.assertEqual(["scripts/ci/feedback.py"], feedback.fixture_paths(pr))
        self.assertEqual(
            ("all", []), (push["fixture_selection"], push["deferred_fixtures"])
        )
        self.assertIsNone(feedback.fixture_paths(push))
        self.assertIn(
            "left to the main push (NOT passed): test_bench.py",
            feedback.render(pr),
        )

    def test_release_signing_fixtures_run_only_when_the_change_touches_them(
        self,
    ):
        everything = fixtures.modules()
        self.assertTrue(fixtures.SIGNING < set(everything))
        self.assertNotIn(
            "test_sign_release.py",
            fixtures.modules(["scripts/android/run-lint.sh"]),
        )
        for path in (
            *sorted(fixtures.SIGNING_PATHS),
            "scripts/ci/test_sign_release.py",
        ):
            self.assertTrue(
                (Path(fixtures.HERE).parents[1] / path).is_file(), path
            )
            left_out = fixtures.ENERGY | fixtures.LIBVTERM
            if path not in fixtures.WRAPPER_PATHS:
                left_out |= fixtures.WRAPPER
            self.assertEqual(
                sorted(set(everything) - left_out), fixtures.modules([path])
            )

    def test_the_wrapper_fixture_runs_on_wrapper_and_pin_changes(self):
        self.assertFalse(
            fixtures.WRAPPER.intersection(
                fixtures.modules(["android/app/build.gradle.kts"])
            )
        )
        for path in (
            *sorted(fixtures.WRAPPER_PATHS),
            "android/gradle/wrapper/gradle-wrapper.properties",
            "scripts/ci/test_gradle_wrapper.py",
        ):
            with self.subTest(path=path):
                self.assertTrue(
                    fixtures.WRAPPER.issubset(fixtures.modules([path]))
                )

    def test_the_libvterm_comparison_runs_only_when_the_change_touches_it(self):
        everything = fixtures.modules()
        self.assertTrue(fixtures.LIBVTERM < set(everything))
        self.assertNotIn(
            "test_libvterm_compare.py", fixtures.modules(["docs/rendering.md"])
        )
        self.assertNotIn(
            "test_termlib_queue.py", fixtures.modules(["docs/rendering.md"])
        )
        for path in (
            "scripts/android/libvterm-compare.py",
            "scripts/android/libvterm-compare.c",
            "scripts/android/termlib-queue.py",
            "scripts/android/gboard-trace.py",
            "third_party/termlib",
            "android/termlib/patches/series",
            "scripts/ci/termlib_sources.py",
            "scripts/ci/termlib_queue.py",
            "scripts/ci/patch_series.py",
            "scripts/ci/test_termlib_queue.py",
            "scripts/ci/test_libvterm_compare.py",
        ):
            self.assertTrue(
                (Path(fixtures.HERE).parents[1] / path).exists(), path
            )
            self.assertEqual(
                sorted(
                    set(everything)
                    - fixtures.ENERGY
                    - fixtures.SIGNING
                    - fixtures.WRAPPER
                ),
                fixtures.modules([path]),
            )

    def test_a_documentation_only_pull_request_runs_only_the_repo_policy(self):
        with patch.object(feedback, "git", return_value="0" * 40):
            pr = feedback.plan_for(["README.md", "docs/user-guide.md"], "base")
            push = feedback.plan_for(
                ["README.md", "docs/user-guide.md"], "base", pull_request=False
            )
            mixed = feedback.plan_for(
                ["README.md", "scripts/ci/feedback.py"], "base"
            )
        self.assertEqual(
            ["policy", "prose", "links", "markdown-format", "feedback-budget"],
            pr["selected"],
        )
        self.assertEqual(sorted(fixtures.modules()), pr["deferred_fixtures"])
        self.assertEqual(
            [
                p
                for p in feedback.CHEAP
                if p not in ("policy", "prose", "links", "markdown-format")
            ],
            pr["left_to_main"],
        )
        self.assertIn(
            "documentation only (NOT passed): ci-fixtures", feedback.render(pr)
        )
        self.assertFalse(
            set(pr["left_to_main"]) & {p["id"] for p in pr["deferred"]}
        )
        # The push to main, and any change touching more than Markdown, still runs every cheap check.
        for plan in (push, mixed):
            self.assertTrue(set(feedback.CHEAP) <= set(plan["selected"]))
            self.assertEqual([], plan["left_to_main"])
        self.assertEqual([], push["deferred_fixtures"])

    def test_module_readmes_neither_start_build_lanes_nor_escalate_plain_rust(
        self,
    ):
        readmes = [
            "android/core/workspace/README.md",
            "crates/tntmux-core/README.md",
            "crates/tntmux-ffi/README.md",
            "crates/tntmux-harness/README.md",
        ]
        with patch.object(feedback, "git", return_value="0" * 40):
            for path in readmes:
                with self.subTest(path=path):
                    pr = feedback.plan_for([path], "base")
                    self.assertEqual(["documentation"], pr["categories"])
                    self.assertEqual(
                        [
                            "policy",
                            "prose",
                            "links",
                            "markdown-format",
                            "feedback-budget",
                        ],
                        pr["selected"],
                    )
                    self.assertEqual(
                        [], pr["structural_budget"]["docker_harness"]
                    )
            mixed = feedback.plan_for(
                [*readmes, "crates/tntmux-core/src/client/actor.rs"], "base"
            )
            source = feedback.plan_for(
                ["crates/tntmux-core/src/client/actor.rs"], "base"
            )
        self.assertEqual(source["selected"], mixed["selected"])
        self.assertIn("rust-coverage", mixed["selected"])
        self.assertNotIn("rust-harness", mixed["selected"])

    def test_selection_and_deferral_categories(self):
        for paths, present, absent in (
            (
                ["docs/user-guide.md", "scripts/ci/feedback.py"],
                set(),
                {"host-coverage", "logic-default", "android-lint"},
            ),
            # Clippy's configuration, its report, and the script that runs it run clippy alone.
            *(
                (
                    (
                        [path],
                        {"logic-clippy"},
                        {
                            "logic-default",
                            "rust-coverage",
                            "android-lint",
                            "host-coverage",
                        },
                    )
                    for path in [
                        "clippy.toml",
                        "scripts/ci/clippy_report.py",
                        "scripts/ci/lint.py",
                    ]
                )
            ),
            # The linters' own configuration runs the cheap checks, theirs among them, and nothing built.
            (
                [
                    "sgconfig.yml",
                    "lint/ast-grep/rules/kotlin-ignore.yml",
                    ".vale.ini",
                    ".vale/styles/TNTmux/Todo.yml",
                    "lychee.toml",
                    "rustfmt.toml",
                    "ruff.toml",
                    "dprint.json",
                ],
                {
                    "code",
                    "prose",
                    "links",
                    "python-format",
                    "shell-format",
                    "markdown-format",
                    "fmt",
                },
                {
                    "host-coverage",
                    "logic-default",
                    "android-lint",
                    "rust-coverage",
                },
            ),
            # The host lane's Gradle run compiles the device tests and lints too (run-coverage.sh --lint).
            (
                [
                    "android/core/model/src/test/kotlin/com/tntmux/core/model/HostValidationTest.kt"
                ],
                {"host-coverage", "coverage"},
                {"logic-default", "rust-coverage", "android-lint"},
            ),
            (
                ["android/app/build.gradle.kts"],
                {"host-coverage", "coverage"},
                {"logic-default", "android-lint"},
            ),
            # Device tests compile and are linted on the pull request; they run nightly.
            (
                [
                    "android/app/src/androidTest/kotlin/com/tntmux/TerminalInstrumentationTest.kt"
                ],
                {"android-lint"},
                {"host-coverage", "coverage"},
            ),
            # A Rust change compiles and lints the app and its tests against the bindings it generates, and runs the plain
            # Rust tests instrumented.
            (
                ["crates/tntmux-core/src/control/model/notifications.rs"],
                {
                    "logic-clippy",
                    "logic-default",
                    "deny",
                    "android-lint",
                    "rust-coverage",
                    "coverage",
                },
                {
                    "host-coverage",
                    "logic-russh",
                    "logic-ffi",
                    "local-tmux",
                    "rust-harness",
                },
            ),
            (
                ["crates/tntmux-core/tests/local_tmux/control_live.rs"],
                {"rust-coverage", "coverage"},
                {"rust-harness", "android-lint"},
            ),
            # The sources the harness mostly reaches, its tests, the dependencies: every Rust test, with it.
            (
                ["crates/tntmux-core/src/transport/russh/handshake.rs"],
                {"rust-harness", "coverage"},
                {"rust-coverage"},
            ),
            (
                ["crates/tntmux-core/src/client/actor.rs"],
                {"rust-coverage", "coverage"},
                {"rust-harness"},
            ),
            (
                ["crates/tntmux-testkit/src/script.rs"],
                {"rust-coverage", "coverage"},
                {"rust-harness", "android-lint"},
            ),
            (
                [
                    "crates/tntmux-core/src/client/actor.rs",
                    "crates/tntmux-core/src/transport/russh/handshake.rs",
                ],
                {"rust-harness", "coverage"},
                {"rust-coverage"},
            ),
            (
                [
                    "crates/tntmux-core/src/client/actor.rs",
                    "crates/tntmux-core/tests/harness_openssh/output_visibility.rs",
                ],
                {"rust-harness", "coverage"},
                {"rust-coverage"},
            ),
            (
                ["patches/manifest.json"],
                {"rust-harness", "coverage", "source-patch-provenance"},
                {"rust-coverage"},
            ),
            (
                ["third_party/crates/askama_derive-0.16.1/src/config.rs"],
                {"rust-harness", "coverage", "source-patch-provenance"},
                {"rust-coverage"},
            ),
            (
                ["patches/library/fix.patch"],
                {"rust-harness", "coverage"},
                {"rust-coverage"},
            ),
            (
                ["scripts/ci/source_patches.py"],
                {"rust-harness", "coverage", "source-patch-provenance"},
                {"rust-coverage"},
            ),
            (
                ["scripts/ci/patch_series.py"],
                {
                    "host-coverage",
                    "rust-harness",
                    "coverage",
                    "source-patch-provenance",
                },
                {"rust-coverage"},
            ),
            (
                ["crates/tntmux-ffi/src/lib.rs"],
                {"rust-harness", "coverage"},
                {"rust-coverage"},
            ),
            (
                [
                    "crates/tntmux-core/tests/harness_openssh/transport_harness.rs"
                ],
                {"rust-harness"},
                {"rust-coverage", "android-lint"},
            ),
            (
                ["crates/tntmux-testkit/src/enter_gap.rs"],
                {"rust-harness"},
                {"rust-coverage"},
            ),
            (
                ["crates/tntmux-testkit/src/ops.rs"],
                {"rust-harness"},
                {"rust-coverage"},
            ),
            (
                ["crates/tntmux-testkit/src/transport_suite.rs"],
                {"rust-harness"},
                {"rust-coverage", "android-lint"},
            ),
            (
                ["Cargo.lock", "android/ffi/build.gradle.kts"],
                {
                    "host-coverage",
                    "logic-default",
                    "deny",
                    "rust-harness",
                    "coverage",
                },
                {"android-lint", "rust-coverage"},
            ),
            # What the crates' coverage runs with.
            (
                ["scripts/harness/Dockerfile"],
                {"rust-harness", "coverage"},
                {"host-coverage", "logic-default"},
            ),
            (
                [
                    "scripts/ci/run-rust-coverage.sh",
                    "scripts/ci/rust_targets.py",
                ],
                {"rust-harness", "coverage"},
                {
                    "host-coverage",
                    "logic-default",
                    "android-lint",
                    "rust-coverage",
                },
            ),
            (
                ["scripts/jvm/run-jvm-test.py"],
                {"rust-harness", "coverage"},
                {"host-coverage", "logic-default"},
            ),
            (["deny.toml"], {"deny"}, {"logic-default", "android-lint"}),
            # The lint run's script runs it alone, and after the host lane, which doesn't use it.
            (
                ["scripts/android/run-lint.sh"],
                {"android-lint"},
                {"host-coverage", "logic-default"},
            ),
            (
                ["scripts/ci/package_cycles.py"],
                {"android-lint"},
                {"host-coverage", "logic-default"},
            ),
            (
                ["scripts/android/run-lint.sh", "android/app/build.gradle.kts"],
                {"host-coverage", "android-lint"},
                {"logic-default"},
            ),
            (
                ["third_party/termlib", "scripts/android/pins.sh"],
                {"host-coverage", "rust-coverage", "macos-test"},
                set(),
            ),
            # The Android build's own plugins and termlib's host build are the app's: the host lane.
            (
                [
                    "android/build-logic/src/main/java/com/tntmux/buildlogic/HostJniLibrary.java"
                ],
                {"host-coverage", "coverage"},
                {"logic-default"},
            ),
            (
                ["android/termlib/host/CMakeLists.txt"],
                {"host-coverage", "coverage"},
                {"logic-default"},
            ),
            # The gate and its floors run it, on both lanes' reports.
            (
                ["scripts/ci/coverage_gate.py"],
                {"host-coverage", "rust-harness", "coverage"},
                {"logic-default"},
            ),
            # The JVM proof's bindings: the harness lane runs it.
            (
                ["scripts/jvm/gen-bindings.sh"],
                {"rust-harness", "coverage"},
                {"logic-default", "host-coverage"},
            ),
            # The data the Gradle plugin builds :ffi's Rust library from is the app's build.
            (
                ["android/ffi/rust-library.properties"],
                {"host-coverage", "coverage"},
                {"logic-default"},
            ),
            (
                ["scripts/ci/coverage-floors.json"],
                {"host-coverage", "rust-harness", "coverage"},
                {"logic-default"},
            ),
            (
                ["scripts/ci/coverage-exclusions.json"],
                {"host-coverage", "rust-harness", "coverage"},
                {"logic-default"},
            ),
            (
                [
                    "scripts/ci/allocation.py",
                    "scripts/ci/gradle_run.py",
                    "scripts/ci/host_run.py",
                ],
                {"host-coverage"},
                {"logic-default"},
            ),
            (
                [
                    "android/core/input/src/main/kotlin/com/tntmux/core/input/BracketedPasteModeTracker.kt"
                ],
                {"host-coverage", "paste-contract-faults"},
                {"logic-default"},
            ),
            (
                [
                    "android/core/input/src/main/kotlin/com/tntmux/core/input/ApplicationScroll.kt"
                ],
                {"host-coverage", "paste-contract-faults"},
                {"logic-default"},
            ),
            (
                [
                    "android/termlib/src/main/kotlin/com/tntmux/terminal/gl/TerminalGlRenderer.kt"
                ],
                {"host-coverage"},
                {"paste-contract-faults", "logic-default"},
            ),
            (
                ["scripts/ci/paste_faults.py"],
                {"paste-contract-faults"},
                {"logic-default"},
            ),
            # A runner with its own tools doesn't build on the toolchain pins: a pin change is tooling there.
            (
                ["scripts/toolchain/pins.py"],
                set(),
                {"host-coverage", "logic-default", "android-lint"},
            ),
            (
                [".gitmodules", ".gitattributes"],
                set(),
                {"host-coverage", "logic-default"},
            ),
            # A machine's own settings (lab.env.example) are the device and live tests' tooling.
            (
                ["lab.env", "lab.env.example"],
                set(),
                {"host-coverage", "logic-default"},
            ),
            # The app and the release scripts read the committed versions.
            (
                ["version.properties"],
                {"ci-fixtures", "host-coverage"},
                {"logic-default"},
            ),
            # The notices are generated; the fixtures' check that they're current runs on a change to them.
            (
                ["THIRD_PARTY_NOTICES"],
                {"ci-fixtures"},
                {"host-coverage", "logic-default"},
            ),
            # A submodule other than termlib is tooling, with no host lane.
            (
                ["third_party/example"],
                set(),
                {"host-coverage", "logic-default"},
            ),
        ):
            # As on a runner whose build doesn't run on the toolchain pins, wherever this runs.
            with (
                self.subTest(paths=paths),
                patch.dict("os.environ", {"TNTMUX_TOOLCHAIN_ROOT": ""}),
            ):
                plan = feedback.plan_for(paths, "HEAD")
                self.assertTrue(present <= set(plan["selected"]))
                self.assertFalse(absent & set(plan["selected"]))
                self.assertEqual("feedback-budget", plan["selected"][-1])
                self.assertTrue(set(feedback.CHEAP) <= set(plan["selected"]))
                self.assertFalse(feedback.FORBIDDEN & set(plan["selected"]))
                full = json.loads(
                    (feedback.ROOT / "scripts/ci/phases.json").read_text()
                )["phases"]
                lab = feedback.ROOT / "scripts/ci/lab-live-phases.json"
                full += (
                    json.loads(lab.read_text())["phases"]
                    if lab.is_file()
                    else []
                )
                self.assertEqual(
                    set(full),
                    set(full) & set(plan["selected"])
                    | {p["id"] for p in plan["deferred"]}
                    | set(plan["run_by_rust_coverage"]),
                )
                self.assertFalse(
                    set(plan["run_by_rust_coverage"])
                    & {p["id"] for p in plan["deferred"]}
                )
                crates = {"rust-coverage", "rust-harness"} & set(
                    plan["selected"]
                )
                self.assertLessEqual(len(crates), 1)
                self.assertEqual(
                    bool(plan["run_by_rust_coverage"]), bool(crates)
                )
                # A plain run leaves the harness's phases to full acceptance.
                if "rust-coverage" in crates:
                    self.assertIn(
                        "transport-openssh", {p["id"] for p in plan["deferred"]}
                    )
                self.assertEqual(
                    ["rust-harness"] if "rust-harness" in crates else [],
                    plan["structural_budget"]["docker_harness"],
                )
                self.assertIn("NOT passed", feedback.render(plan))

    def test_an_unmapped_path_selects_all_bounded_feedback(self):
        plan = feedback.plan_for(["new-language/example.xyz"], "HEAD")
        self.assertEqual(["unmapped"], plan["categories"])
        self.assertEqual("all", plan["fixture_selection"])
        self.assertTrue(set(feedback.CHEAP) <= set(plan["selected"]))
        self.assertTrue(
            {
                "host-coverage",
                "android-lint",
                "logic-clippy",
                "logic-default",
                "deny",
                "rust-harness",
                "coverage",
                "paste-contract-faults",
                "feedback-budget",
            }
            <= set(plan["selected"])
        )
        self.assertFalse(feedback.FORBIDDEN & set(plan["selected"]))

    def test_a_toolchain_pin_rebuilds_everything_where_the_build_runs_on_the_pins(
        self,
    ):
        with patch.dict("os.environ", {"TNTMUX_TOOLCHAIN_ROOT": "/toolchain"}):
            plan = feedback.plan_for(["scripts/toolchain/pins.py"], "HEAD")
        self.assertEqual(["toolchain"], plan["categories"])
        self.assertTrue(
            {
                "logic-clippy",
                "logic-default",
                "deny",
                "host-coverage",
                "rust-harness",
            }
            <= set(plan["selected"])
        )
        self.assertEqual(
            "--lint",
            feedback.plan_commands(plan, None)["host-coverage"][-1],
        )
        self.assertIn("coverage", plan["selected"])
        with patch.dict("os.environ", {"TNTMUX_TOOLCHAIN_ROOT": ""}):
            plan = feedback.plan_for(["scripts/toolchain/install.py"], "HEAD")
        self.assertFalse(
            {"logic-default", "host-coverage", "android-lint"}
            & set(plan["selected"])
        )

    def test_real_git_rename_deletion_and_diff_base(self):
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)

            def git(*args):
                return (
                    subprocess.check_output(
                        ["git", "-C", temp, *args], stderr=subprocess.DEVNULL
                    )
                    .decode()
                    .strip()
                )

            def commit():
                git("add", "-A")
                git(
                    "-c",
                    "user.name=Fixture",
                    "-c",
                    "user.email=fixture@example.invalid",
                    "commit",
                    "-qm",
                    "fixture",
                )
                return git("rev-parse", "HEAD")

            git("init", "-q")
            (root / "old.md").write_text("unchanged content for rename\n")
            (root / "deleted.md").write_text("deleted\n")
            base = commit()
            (root / "android").mkdir()
            git("mv", "old.md", "android/renamed.kt")
            (root / "deleted.md").unlink()
            commit()
            with patch.object(feedback, "ROOT", root):
                expected = ["android/renamed.kt", "deleted.md", "old.md"]
                self.assertEqual(expected, feedback.changed_paths(base))
                self.assertEqual(expected, feedback.changed_paths(base, False))
                with self.assertRaises(subprocess.CalledProcessError):
                    feedback.changed_paths("missing-history")

    @unittest.skipUnless(
        hasattr(os, "sched_getaffinity"), "Linux's CPU allocation (CI runs it)"
    )
    def test_local_runner_preserves_failure_and_missing_required_results(self):
        with (
            tempfile.TemporaryDirectory() as temp,
            patch.object(measure, "state_root", return_value=Path(temp)),
        ):
            plan = feedback.plan_for(["README.md"], "HEAD")
            plan["selected"] = ["first", "second"]
            fake = {
                "first": [sys.executable, "-c", "raise SystemExit(7)"],
                "second": [sys.executable, "-c", "raise SystemExit(0)"],
            }
            with (
                patch.object(feedback, "commands", return_value=fake),
                patch.dict(os.environ, {"GITHUB_STEP_SUMMARY": ""}),
                contextlib.redirect_stdout(io.StringIO()),
            ):
                self.assertEqual(7, feedback.execute(plan))
            run = next(Path(temp).glob("run-*"))
            summary = json.loads((run / "summary.json").read_text())
            self.assertFalse(summary["complete"])
            self.assertIn(
                "missing/duplicate required phase: second", summary["errors"]
            )
            self.assertEqual(
                plan, json.loads((run / "selection.json").read_text())
            )

    def test_budget_rejects_extra_duplicate_and_heavy_phases(self):
        with tempfile.TemporaryDirectory() as temp:
            run = Path(temp)
            (run / "phases").mkdir()
            plan = {"selected": ["policy", "feedback-budget"]}
            (run / "run.json").write_text(
                json.dumps({"allocation": {"cpus": [0, 1, 2, 3]}})
            )
            records = [
                {"id": "policy", "parent": None, "kind": "work"},
                {"id": "feedback-budget", "parent": None, "kind": "work"},
            ]
            for extra, error in (
                ([], None),
                (
                    [{"id": "policy", "parent": None, "kind": "work"}],
                    "inventory",
                ),
                (
                    [{"id": "unexpected", "parent": None, "kind": "work"}],
                    "inventory",
                ),
                (
                    [
                        {
                            "id": "android.emulator-boot",
                            "parent": "fixture",
                            "kind": "work",
                        }
                    ],
                    "budget",
                ),
                (
                    [
                        {
                            "id": "hold",
                            "parent": "fixture",
                            "kind": "required-hold",
                        }
                    ],
                    "budget",
                ),
            ):
                with self.subTest(extra=extra):
                    for p in (run / "phases").glob("*.json"):
                        p.unlink()
                    for index, value in enumerate(records + extra):
                        (run / "phases" / f"{index}.json").write_text(
                            json.dumps(dict(value, affinity_cpus=[0, 1]))
                        )
                    if error:
                        with self.assertRaisesRegex(ValueError, error):
                            feedback.structural_ratchet(run, plan)
                    else:
                        feedback.structural_ratchet(run, plan)

    def test_budget_rejects_cpu_escape_missing_or_borrowed_host_invocations(
        self,
    ):
        with tempfile.TemporaryDirectory() as temp:
            run = Path(temp)
            (run / "phases").mkdir()
            plan = {"selected": ["host-coverage", "feedback-budget"]}
            for index, name in enumerate(plan["selected"]):
                (run / "phases" / f"{index}.json").write_text(
                    json.dumps(
                        {
                            "id": name,
                            "parent": None,
                            "kind": "work",
                            "affinity_cpus": [0, 1, 2, 3],
                        }
                    )
                )
            (run / "run.json").write_text(
                json.dumps({"allocation": {"cpus": [0, 1, 2, 3]}})
            )
            receipt = run / "gradle-fixture.json"
            for value in (None, {}, {"complete": False}):
                if value is not None:
                    receipt.write_text(json.dumps(value))
                with self.assertRaisesRegex(
                    ValueError, "successful Gradle task receipt"
                ):
                    feedback.structural_ratchet(run, plan)
            receipt.write_text(
                json.dumps(
                    {
                        "complete": True,
                        "tasks": {":ffi:rustBindingsDebug": "FROM-CACHE"},
                    }
                )
            )
            feedback.structural_ratchet(run, plan)
            crossed = json.loads(receipt.read_text())
            crossed["tasks"][":ffi:rustJniLibsDebug"] = "EXECUTED"
            second = run / "gradle-duplicate.json"
            second.write_text(json.dumps(crossed))
            with self.assertRaisesRegex(
                ValueError,
                "cross-built the Rust library for Android: :ffi:rustJniLibsDebug",
            ):
                feedback.structural_ratchet(run, plan)
            second.unlink()
            for cpus in (
                [],
                [0, 1, 2],
                list(range(feedback.allocation.CEILING + 1)),
            ):
                (run / "run.json").write_text(
                    json.dumps({"allocation": {"cpus": cpus}})
                )
                with self.assertRaisesRegex(ValueError, "CPU allocation"):
                    feedback.structural_ratchet(run, plan)

    def test_input_catalog_paths_select_host_coverage(self):
        for name in (
            "ExtraKeys.kt",
            "ExtraKey.kt",
            "BindingAction.kt",
            "ExtraKeyMacros.kt",
            "KeyShortcuts.kt",
        ):
            with self.subTest(name=name):
                path = (
                    "android/core/input/src/main/kotlin/com/tntmux/core/input/"
                    + name
                )
                plan = feedback.plan_for([path], "HEAD")
                self.assertEqual(["kotlin"], plan["categories"])
                self.assertIn("host-coverage", plan["selected"])
                self.assertIn("coverage", plan["selected"])

    def test_saved_workspace_paths_select_host_coverage(self):
        for name in (
            "model/CollectionModels.kt",
            "model/CollectionCodec.kt",
            "model/DesktopGeometry.kt",
            "model/TerminalGrid.kt",
            "model/TileTextSize.kt",
            "data/CollectionStore.kt",
        ):
            with self.subTest(name=name):
                module = name.split("/", 1)[0]
                plan = feedback.plan_for(
                    [
                        f"android/core/{module}/src/main/kotlin/com/tntmux/core/{name}"
                    ],
                    "HEAD",
                )
                self.assertEqual(["kotlin"], plan["categories"])
                self.assertIn("host-coverage", plan["selected"])
                self.assertIn("coverage", plan["selected"])

    def test_host_coverage_accepts_standard_gradle_cached_task_results(self):
        with tempfile.TemporaryDirectory() as temp:
            run = Path(temp)
            (run / "phases").mkdir()
            plan = {"selected": ["host-coverage"]}
            (run / "phases/host.json").write_text(
                json.dumps(
                    {
                        "id": "host-coverage",
                        "parent": None,
                        "kind": "work",
                        "affinity_cpus": [0, 1, 2, 3],
                    }
                )
            )
            (run / "run.json").write_text(
                json.dumps({"allocation": {"cpus": [0, 1, 2, 3]}})
            )
            tasks = {
                ":app:testCoverageUnitTest": "FROM-CACHE",
                ":core:model:test": "UP-TO-DATE",
                ":feature:hosts:lintAnalyzeCoverage": "FROM-CACHE",
                ":coverageHost": "EXECUTED",
            }
            (run / "gradle-fixture.json").write_text(
                json.dumps({"complete": True, "tasks": tasks})
            )
            feedback.structural_ratchet(run, plan)

    def test_the_gate_reads_the_runs_report_and_diffs_from_the_plans_start(
        self,
    ):
        with patch.object(feedback, "git", return_value="0" * 40):
            plan = feedback.plan_for(
                [
                    "android/feature/hostkeys/src/main/kotlin/com/tntmux/feature/hostkeys/HostKeyDialogs.kt"
                ],
                "base",
                start="merge-base",
            )
            rust = feedback.plan_for(["crates/tntmux-core/src/lib.rs"], "base")
            both = feedback.plan_for(
                [
                    "crates/tntmux-core/src/lib.rs",
                    "android/app/src/main/kotlin/com/tntmux/A.kt",
                ],
                "base",
            )
            transport = feedback.plan_for(
                ["crates/tntmux-core/src/transport/russh/handshake.rs"], "base"
            )
            push = feedback.plan_for(
                ["crates/tntmux-core/src/client/actor.rs"], "base", False
            )
        # After the pool that holds the host lane, whose Gradle run compiles the device tests and lints too, and R8's list, a
        # Gradle run of its own.
        tail = [
            p
            for p in plan["selected"]
            if p not in sum(feedback.execution_groups(plan["selected"]), [])
        ]
        self.assertEqual(["coverage", "r8-unused", "feedback-budget"], tail)
        self.assertNotIn("android-lint", plan["selected"])
        self.assertEqual(
            [
                "bash",
                "scripts/android/run-coverage.sh",
                "host",
                "--lint",
            ],
            feedback.plan_commands(plan, Path("/run"))["host-coverage"],
        )
        self.assertEqual(("base", "base"), (rust["base"], rust["diff_start"]))
        command = feedback.plan_commands(plan, Path("/run"))["coverage"]
        self.assertEqual(
            [
                sys.executable,
                "scripts/ci/coverage_gate.py",
                "check",
                "--since",
                "merge-base",
                "--kotlin",
                "/run/coverage/kotlin.xml",
                "--out",
                "/run/coverage",
            ],
            command,
        )
        # The crates' coverage runs alone after the pool's Gradle run, and the gate once, after it, on both reports.
        for crates, gradle in ((rust, "android-lint"), (both, "host-coverage")):
            self.assertEqual(
                ["rust-coverage", "coverage", "feedback-budget"],
                crates["selected"][-3:],
            )
            self.assertEqual(
                gradle, feedback.execution_groups(crates["selected"])[1][0]
            )
            self.assertEqual(1, crates["selected"].count("coverage"))
        commands = feedback.plan_commands(both, Path("/run"))
        self.assertEqual(
            [
                "--kotlin",
                "/run/coverage/kotlin.xml",
                "--rust",
                "/run/coverage/rust-plain.json",
                "--out",
            ],
            commands["coverage"][5:10],
        )
        self.assertNotIn(
            "--kotlin", feedback.plan_commands(rust, Path("/run"))["coverage"]
        )
        self.assertEqual(
            ["bash", "scripts/ci/run-rust-coverage.sh", "/run/coverage"],
            commands["rust-coverage"],
        )
        self.assertEqual([], both["structural_budget"]["docker_harness"])
        self.assertEqual([], plan["structural_budget"]["docker_harness"])
        self.assertIn(
            "Run instrumented by rust-coverage: test, local-tmux, russh-unit.",
            feedback.render(rust),
        )
        # An adapter's change, and any push to main that changes the crates, runs every Rust test with the harness,
        # and the gate reads both reports.
        for harness in (transport, push):
            self.assertEqual(
                ["rust-harness", "coverage", "feedback-budget"],
                harness["selected"][-3:],
            )
            self.assertEqual(
                ["rust-harness"], harness["structural_budget"]["docker_harness"]
            )
            commands = feedback.plan_commands(harness, Path("/run"))
            self.assertEqual(
                [
                    "bash",
                    "scripts/ci/run-rust-coverage.sh",
                    "--harness",
                    "/run/coverage",
                ],
                commands["rust-harness"],
            )
            self.assertEqual(
                [
                    "--rust",
                    "/run/coverage/rust-plain.json",
                    "--rust",
                    "/run/coverage/rust.json",
                ],
                commands["coverage"][5:9],
            )
            self.assertIn(
                "Run instrumented by rust-harness: test, local-tmux, harness-build",
                feedback.render(harness),
            )

    def test_the_harness_list_names_every_harness_tests_support_module_and_existing_paths(
        self,
    ):
        root = feedback.ROOT
        for entry in [*feedback.HARNESS_SOURCES, *feedback.HARNESS_FILES]:
            self.assertTrue((root / entry).exists(), entry)
        for package, names in feedback.rust_targets.HARNESS.items():
            for name in names:
                source_path = feedback.rust_targets.target_source(
                    root, package, name
                )
                source = (root / source_path).read_text()
                for item in feedback.rust_targets.MODULE_ITEM.finditer(
                    feedback.rust_targets.without_comments(source)
                ):
                    if not (module := item["module"]):
                        continue
                    if explicit := feedback.rust_targets.MODULE_PATH.search(
                        item["attributes"]
                    ):
                        target = posixpath.normpath(
                            (
                                source_path.parent
                                / (explicit[1] or explicit[3])
                            ).as_posix()
                        )
                    else:
                        folder = (
                            source_path.parent / module / "mod.rs"
                        ).as_posix()
                        file = (source_path.parent / f"{module}.rs").as_posix()
                        target = folder if (root / folder).exists() else file
                    with self.subTest(target=name, module=module):
                        self.assertTrue((root / target).exists(), target)
                        self.assertTrue(feedback.harness_change([target]))

    def test_harness_selection_follows_a_new_support_module_declaration(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            tests = Path("crates/tntmux-core/tests")
            (root / tests).mkdir(parents=True)
            (root / tests / "transport_russh.rs").write_text(
                "pub(crate) mod shared_reader;\n"
            )
            with patch.object(feedback, "ROOT", root):
                self.assertTrue(
                    feedback.harness_change([str(tests / "shared_reader.rs")])
                )
                self.assertTrue(
                    feedback.harness_change(
                        [str(tests / "shared_reader" / "nested.rs")]
                    )
                )
                self.assertFalse(
                    feedback.harness_change([str(tests / "unrelated.rs")])
                )

    def test_harness_selection_follows_directory_target_submodules_and_helpers(
        self,
    ):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            tests = Path("crates/tntmux-core/tests")
            (root / tests / "harness_openssh").mkdir(parents=True)
            (root / tests / "enter_gap_support").mkdir(parents=True)
            (root / tests / "harness_openssh" / "main.rs").write_text(
                '#[path = "../enter_gap_support/mod.rs"]\n'
                "mod enter_gap_support;\n"
                "mod output_visibility;\n"
            )
            (
                root / tests / "harness_openssh" / "output_visibility.rs"
            ).write_text("fn helper() {}\n")
            (root / tests / "enter_gap_support" / "mod.rs").write_text(
                "pub fn assert_enter_gaps() {}\n"
            )
            with patch.object(feedback, "ROOT", root):
                self.assertTrue(
                    feedback.harness_change(
                        [
                            str(
                                tests
                                / "harness_openssh"
                                / "output_visibility.rs"
                            )
                        ]
                    )
                )
                self.assertTrue(
                    feedback.harness_change(
                        [str(tests / "harness_openssh" / "new_submodule.rs")]
                    )
                )
                self.assertTrue(
                    feedback.harness_change(
                        [str(tests / "enter_gap_support" / "mod.rs")]
                    )
                )
                self.assertTrue(
                    feedback.harness_change(
                        [str(tests / "enter_gap_support" / "extra.rs")]
                    )
                )
                self.assertFalse(
                    feedback.harness_change([str(tests / "unrelated.rs")])
                )

    def test_harness_support_modules_follow_attributes_and_explicit_paths(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            tests = Path("crates/tntmux-core/tests")
            (root / tests).mkdir(parents=True)
            (root / tests / "transport_russh.rs").write_text(
                "#[cfg(unix)] mod unix_reader; mod r#raw_reader;\n"
                '#[cfg(unix)]\n#[path = "shared/gap.rs"]\n/// Reader used by the gap proof.\n'
                "/* Outer /* inner */ comment. */ pub(crate) mod gap;\n"
                '#[path = r#"nested/mod.rs"#] mod nested_reader;\n'
                '#[path =\n    "../shared/other.rs"\n]\nmod other_reader;\n'
                '#[path = "../../../scripts/harness-reader.rs"] mod external_reader;\n'
                'const EXAMPLE: &str = r#"include!("example.rs"); mod dummy;"#;\n'
            )
            (root / "scripts/ci").mkdir(parents=True)
            (root / "scripts/ci/phases.json").write_text('{"phases": []}')
            with patch.object(feedback, "ROOT", root):
                self.assertTrue(
                    feedback.harness_change([str(tests / "unix_reader.rs")])
                )
                self.assertTrue(
                    feedback.harness_change([str(tests / "raw_reader.rs")])
                )
                self.assertTrue(
                    feedback.harness_change([str(tests / "shared" / "gap.rs")])
                )
                self.assertTrue(
                    feedback.harness_change([str(tests / "nested" / "mod.rs")])
                )
                self.assertTrue(
                    feedback.harness_change(
                        [str(tests / "nested" / "helper.rs")]
                    )
                )
                self.assertTrue(
                    feedback.harness_change(
                        [str(tests.parent / "shared" / "other.rs")]
                    )
                )
                with patch.object(feedback, "git", return_value="0" * 40):
                    plan = feedback.plan_for(
                        ["scripts/harness-reader.rs"], "base"
                    )
                self.assertIn("rust-harness", plan["selected"])
                self.assertFalse(
                    feedback.harness_change([str(tests / "gap.rs")])
                )
                self.assertFalse(
                    feedback.harness_change([str(tests / "dummy.rs")])
                )

    def test_harness_selection_includes_children_of_path_overrides(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            tests = Path("crates/tntmux-core/tests")
            shared = tests / "shared"
            (root / shared).mkdir(parents=True)
            (root / tests / "transport_russh.rs").write_text(
                '#[path = "shared/gap.rs"] mod gap;\n'
            )
            (root / shared / "gap.rs").write_text("mod child;\n")
            child = shared / "child.rs"
            (root / child).write_text("pub fn check_gap() {}\n")
            with patch.object(feedback, "ROOT", root):
                self.assertTrue(feedback.harness_change([child.as_posix()]))
                self.assertFalse(feedback.harness_change(["docs/ci.md"]))

    def test_unknown_module_lookup_routes_possible_support_changes_to_the_harness(
        self,
    ):
        cases = (
            ('#[cfg_attr(unix, path = "alternate.rs")] mod reader;', ""),
            (
                '#[cfg_attr(all(), doc = "]", path = "alternate.rs")] mod reader;',
                "",
            ),
            ('include!("alternate.rs");', ""),
            ('mod nested { #[path = "alternate.rs"] mod reader; }', ""),
            ("mod support;", '#[path = "../alternate.rs"] mod reader;'),
        )
        for source, helper in cases:
            with (
                self.subTest(source=source, helper=helper),
                tempfile.TemporaryDirectory() as directory,
            ):
                root = Path(directory)
                tests = root / "crates/tntmux-core/tests"
                (tests / "support").mkdir(parents=True)
                (tests / "transport_russh.rs").write_text(source)
                (tests / "support/mod.rs").write_text(helper)
                with patch.object(feedback, "ROOT", root):
                    self.assertTrue(
                        feedback.harness_change(
                            ["crates/tntmux-core/shared/alternate.rs"]
                        )
                    )
                    self.assertTrue(
                        feedback.harness_change(["scripts/alternate.rs"])
                    )

    def test_the_harness_image_is_built_only_inside_the_phase_the_plan_allows(
        self,
    ):
        with patch.object(feedback, "git", return_value="0" * 40):
            plain = feedback.plan_for(["crates/tntmux-core/src/lib.rs"], "base")
            harness = feedback.plan_for(
                ["crates/tntmux-core/src/transport/russh/handshake.rs"], "base"
            )
        for plan, phase, allowed in (
            (harness, "rust-harness", True),
            (plain, "rust-coverage", False),
        ):
            with (
                self.subTest(phase=phase),
                tempfile.TemporaryDirectory() as temp,
            ):
                run = Path(temp)
                (run / "phases").mkdir()
                (run / "run.json").write_text(
                    json.dumps({"allocation": {"cpus": [0, 1]}})
                )
                records = [
                    {
                        "id": p,
                        "parent": None,
                        "invocation": p,
                        "kind": "work",
                        "affinity_cpus": [0],
                    }
                    for p in plan["selected"]
                ]
                # Nested twice: the image's build under a step inside the crates' phase.
                records += [
                    {
                        "id": phase + ".step",
                        "parent": phase,
                        "invocation": "step",
                        "kind": "work",
                        "affinity_cpus": [0],
                    },
                    {
                        "id": "rust-harness.harness-image",
                        "parent": "step",
                        "invocation": "image",
                        "kind": "work",
                        "affinity_cpus": [0],
                    },
                ]
                for index, record in enumerate(records):
                    (run / "phases" / f"{index}.json").write_text(
                        json.dumps(record)
                    )
                with contextlib.redirect_stdout(io.StringIO()):
                    if allowed:
                        feedback.structural_ratchet(run, plan)
                    else:
                        with self.assertRaisesRegex(
                            ValueError,
                            "Docker harness outside .*: rust-harness.harness-image",
                        ):
                            feedback.structural_ratchet(run, plan)

    def test_workflows_keep_full_acceptance_separate_and_host_has_no_cross_build(
        self,
    ):
        root = feedback.ROOT
        check_workflow_lanes(self, root / ".github/workflows")
        # Gradle generates the bindings for both; the host lane's receipt is held to no cross-build (CROSS_BUILD).
        lint = (root / "scripts/android/run-lint.sh").read_text()
        self.assertIn("-x :ffi:" + feedback.CROSS_BUILD + "Debug", lint)
        # Lint doesn't compile the device tests on its own; both lint runs use the coverage build type, so they
        # share the host tests' compile and each other's cached results.
        tasks = (
            ":app:compileCoverageAndroidTestKotlin :core:keyvault:compileCoverageAndroidTestKotlin "
            ":core:secrets:compileCoverageAndroidTestKotlin"
        )
        self.assertIn(
            f"tasks=({tasks} :checkAllBindingConsumers)", " ".join(lint.split())
        )
        self.assertIn("lint=(:lintHost)", lint)
        self.assertIn("--compile-only) lint=() ;;", lint)
        self.assertIn("native=(-x :ffi:rustJniLibsDebug)", lint)
        self.assertIn(
            "--assemble) tasks+=(:app:checkCoverageIsolation :app:assembleDebug) native=() ;;",
            " ".join(lint.split()),
        )
        self.assertIn(
            "tasks=(:app:checkCoverageIsolation :app:assembleDebug)", lint
        )
        self.assertIn("--debug-lint) lint+=(:app:lintDebug) ;;", lint)
        self.assertIn(
            '${lint[@]+"${lint[@]}"} ${native[@]+"${native[@]}"}', lint
        )
        # Without lint, the dependency analysis doesn't compile the host tests: every module's are compiled here.
        self.assertIn(
            'host_tests=$(python3 "$ROOT/scripts/ci/host_test_tasks.py")', lint
        )
        self.assertIn(
            '*:testCoverageUnitTest) tasks+=("${task%:testCoverageUnitTest}:compileCoverageUnitTestKotlin") ;;',
            lint,
        )
        self.assertIn(
            '*:test) tasks+=("${task%:test}:compileTestKotlin") ;;', lint
        )
        self.assertIn("-PtntmuxCoverage=true", lint)
        coverage = " ".join(
            (root / "scripts/android/run-coverage.sh").read_text().split()
        )
        # Pull requests, pushes, and the nightly run --lint; --device-tests skips lint and dependency analysis.
        self.assertIn(
            f"--device-tests) lint=(--continue {tasks} :checkAllBindingConsumers) ;;",
            coverage,
        )
        self.assertIn(
            f"--lint) lint=(--continue {tasks} :lintHost :checkAllBindingConsumers) ;;",
            coverage,
        )
        build = (root / "android/build.gradle.kts").read_text()
        self.assertRegex(
            build,
            r'tasks\.register\("lintHost"\)\s*\{\s*'
            r'dependsOn\(tasks\.named\("buildHealth"\)\)',
        )
        self.assertRegex(
            build,
            r'tasks\.register\("checkAllBindingConsumers"\)\s*\{\s*'
            r'dependsOn\(gradle\.includedBuild\("build-logic"\)\.task\(":test"\)\)',
        )
        settings = (root / "android/settings.gradle.kts").read_text()
        for fixture in ("binding-consumers", "dependency-analysis"):
            self.assertNotIn(f"src/test/fixtures/{fixture}", settings)
        self.assertNotIn("verifyBindingConsumers", build)
        self.assertNotIn("verifyUnusedDependency", build)
        # The device run's coverage mode runs the host lane with every module's lint (:lintHost).
        device = (root / "scripts/android/run-device-tests.sh").read_text()
        self.assertIn(
            '"$ROOT/scripts/android/run-coverage.sh" host --lint 9>&-', device
        )
        commands = feedback.commands("HEAD")
        self.assertIn("--locked", commands["logic-default"])
        self.assertEqual(
            ["scripts/ci/lint.py", "clippy"], commands["logic-clippy"]
        )
        clippy = (
            (root / "scripts/ci/lint.py")
            .read_text()
            .split("def run_clippy():", 1)[1]
            .split("\ndef ", 1)[0]
        )
        self.assertNotIn("--workspace", commands["logic-default"])
        # Integration tests too: those that need the harness or this machine's tmux report as ignored.
        self.assertNotIn("--lib", commands["logic-default"])
        # Clippy covers every crate and target, as the nightly's does.
        for token in (
            '"cargo"',
            '"clippy"',
            '"--workspace"',
            '"--all-targets"',
            '"--features"',
            '"tntmux-core/desktop-tools,tntmux-ffi/desktop"',
            '"--locked"',
        ):
            self.assertIn(token, clippy)

    def test_r8_unused_runs_for_whatever_builds_the_app(self):
        for path, selected in (
            (
                "android/feature/settings/src/main/kotlin/com/tntmux/feature/settings/AboutScreen.kt",
                True,
            ),
            (
                "android/app/smoke/src/main/kotlin/com/tntmux/app/smoke/MinifiedAppSmokeTest.kt",
                True,
            ),
            ("android/app/src/main/AndroidManifest.xml", True),
            ("android/app/proguard-rules.pro", True),
            ("android/app/r8-unused-baseline.txt", True),
            ("android/feature/settings/build.gradle.kts", True),
            ("android/gradle/libs.versions.toml", True),
            ("android/gradle.properties", True),
            (
                "android/build-logic/src/main/java/com/tntmux/buildlogic/ModuleConventions.java",
                True,
            ),
            ("third_party/termlib", True),
            ("third_party/termlib/lib/src/main/cpp/Terminal.cpp", True),
            *((path, True) for path in sorted(feedback.R8_UNUSED_INPUTS)),
            (
                "android/feature/settings/src/test/kotlin/com/tntmux/feature/settings/AboutScreenTest.kt",
                False,
            ),
            (
                "android/app/src/androidTest/kotlin/com/tntmux/TerminalInstrumentationTest.kt",
                False,
            ),
            (
                "android/core/testing/src/main/kotlin/com/tntmux/core/testing/Fakes.kt",
                False,
            ),
            (
                "android/core/testing/build.gradle.kts",
                False,
            ),
            (
                "android/build-logic/src/test/java/com/tntmux/buildlogic/ModuleConventionsTest.java",
                False,
            ),
            ("android/build-logic/README.md", False),
            ("crates/tntmux-core/src/lib.rs", False),
            ("docs/ci.md", False),
        ):
            with self.subTest(path=path):
                self.assertEqual(
                    selected,
                    "r8-unused"
                    in feedback.plan_for([path], "HEAD")["selected"],
                )
        # The command leaves the base out, so a push to main can reuse its pull request's pass.
        self.assertEqual(
            ["bash", "scripts/android/run-r8-unused.sh"],
            feedback.commands("HEAD", None, False, None)["r8-unused"],
        )

    def test_binding_fixture_runs_only_for_gate_inputs(self):
        for path, selected in (
            ("scripts/dev/check-binding-fixture.py", True),
            (
                "android/build-logic/src/test/fixtures/binding-consumers/settings.gradle.kts",
                True,
            ),
            (
                "android/build-logic/src/main/java/com/tntmux/buildlogic/BindingConsumersPlugin.java",
                True,
            ),
            ("android/gradle/libs.versions.toml", True),
            ("android/gradle/verification-metadata.xml", True),
            ("android/build-logic/README.md", False),
            ("android/feature/settings/build.gradle.kts", False),
            (
                "android/feature/settings/src/main/kotlin/com/tntmux/feature/settings/AboutScreen.kt",
                False,
            ),
        ):
            with self.subTest(path=path):
                plan = feedback.plan_for([path], "HEAD")
                self.assertEqual(
                    selected, "binding-fixtures" in plan["selected"]
                )
                self.assertEqual(
                    not selected,
                    any(
                        p["id"] == "binding-fixtures" for p in plan["deferred"]
                    ),
                )
                self.assertNotIn("dependency-analysis-canary", plan["selected"])
                self.assertNotIn("jvm-robolectric", plan["selected"])

    def test_standalone_android_lint_uses_one_compile_graph(self):
        cases = (
            (["crates/tntmux-core/src/lib.rs"], False, True),
            (["crates/tntmux-ffi/src/lib.rs"], False, True),
            (["Cargo.lock", "docs/ci.md"], False, True),
            (
                [
                    "android/app/src/androidTest/kotlin/com/tntmux/TerminalInstrumentationTest.kt"
                ],
                False,
                False,
            ),
            (["scripts/android/run-lint.sh"], False, False),
            (["scripts/ci/host_test_tasks.py"], False, False),
            (["scripts/ci/module_packages.py"], False, False),
            (
                [
                    "android/core/workspace/src/test/kotlin/com/tntmux/core/workspace/TerminalControllerProtocolTest.kt"
                ],
                True,
                False,
            ),
            (
                [
                    "crates/tntmux-core/src/lib.rs",
                    "android/feature/hostkeys/src/main/kotlin/"
                    "com/tntmux/feature/hostkeys/HostKeyDialogs.kt",
                ],
                True,
                False,
            ),
        )
        for paths, host, compile_only in cases:
            with self.subTest(paths=paths):
                plan = feedback.plan_for(paths, "HEAD")
                self.assertEqual(host, "host-coverage" in plan["selected"])
                self.assertEqual(not host, "android-lint" in plan["selected"])
                self.assertEqual(
                    compile_only, plan["android_lint_compile_only"]
                )
                lint = feedback.plan_commands(plan, None)["android-lint"]
                expected = ["bash", "scripts/android/run-lint.sh"] + (
                    ["--compile-only"] if compile_only else []
                )
                self.assertEqual(expected, lint)
        # Pushes to main always run full lint, even for Rust-only changes.
        push_plan = feedback.plan_for(
            ["crates/tntmux-core/src/lib.rs"], "HEAD", pull_request=False
        )
        self.assertFalse(push_plan["android_lint_compile_only"])
        self.assertEqual(
            ["bash", "scripts/android/run-lint.sh"],
            feedback.plan_commands(push_plan, None)["android-lint"],
        )
        self.assertEqual(
            ["bash", "scripts/android/run-lint.sh"],
            feedback.commands("HEAD", None, False, None)["android-lint"],
        )

    def test_rust_test_only_prs_skip_android_lint_and_pushes_keep_it(self):
        cases = (
            (
                ["crates/tntmux-core/tests/local_tmux/control_live.rs"],
                "rust-coverage",
            ),
            (
                ["crates/tntmux-core/tests/harness_openssh/ops_harness.rs"],
                "rust-harness",
            ),
            (["crates/tntmux-harness/src/lib.rs"], "rust-harness"),
            (["crates/tntmux-testkit/src/script.rs"], "rust-coverage"),
            (["crates/tntmux-ffi/tests/ffi_walking.rs"], "rust-harness"),
            (
                [
                    "crates/tntmux-core/tests/local_tmux/control_live.rs",
                    "docs/testing.md",
                ],
                "rust-coverage",
            ),
        )
        for paths, rust_phase in cases:
            with self.subTest(paths=paths):
                for path in paths:
                    if feedback.category(path) == "rust":
                        self.assertTrue(feedback.rust_test_only(path), path)
                pr = feedback.plan_for(paths, "HEAD", pull_request=True)
                self.assertNotIn("android-lint", pr["selected"])
                self.assertFalse(pr["android_lint_compile_only"])
                self.assertIn(rust_phase, pr["selected"])
                self.assertIn("coverage", pr["selected"])
                push = feedback.plan_for(paths, "HEAD", pull_request=False)
                self.assertIn("android-lint", push["selected"])
                self.assertFalse(push["android_lint_compile_only"])
                self.assertEqual(
                    ["bash", "scripts/android/run-lint.sh"],
                    feedback.plan_commands(push, None)["android-lint"],
                )
        for path in (
            "crates/tntmux-core/src/lib.rs",
            "crates/tntmux-core/src/client/actor_tests.rs",
            "crates/tntmux-core/Cargo.toml",
            "crates/tntmux-ffi/src/lib.rs",
            "crates/tntmux-harness/../tntmux-core/src/lib.rs",
            "crates/tntmux-core/tests/../src/lib.rs",
            "Cargo.toml",
        ):
            self.assertFalse(feedback.rust_test_only(path), path)

    def test_pull_requests_and_pushes_lint_android_changes(self):
        notice = "Deferred (NOT passed): Android Lint, dependency analysis, and its canary."
        for paths, linted, compile_only in (
            (
                [
                    "android/app/src/test/kotlin/com/tntmux/HostValidationTest.kt"
                ],
                True,
                False,
            ),
            (
                ["crates/tntmux-core/src/control/model/notifications.rs"],
                True,
                True,
            ),
            (
                [
                    "android/app/src/androidTest/kotlin/com/tntmux/TerminalInstrumentationTest.kt"
                ],
                True,
                False,
            ),
            (
                ["scripts/android/run-lint.sh", "android/app/build.gradle.kts"],
                True,
                False,
            ),
            (["deny.toml"], False, False),
            (["docs/user-guide.md"], False, False),
        ):
            with self.subTest(paths=paths):
                plan = feedback.plan_for(paths, "HEAD")
                gradle = {"host-coverage", "android-lint"} & set(
                    plan["selected"]
                )
                self.assertEqual(linted, bool(gradle))
                commands = feedback.plan_commands(plan, None)
                if "host-coverage" in gradle:
                    self.assertEqual("--lint", commands["host-coverage"][-1])
                if "android-lint" in gradle:
                    expected = ["bash", "scripts/android/run-lint.sh"] + (
                        ["--compile-only"] if compile_only else []
                    )
                    self.assertEqual(expected, commands["android-lint"])
                self.assertNotIn(notice, feedback.render(plan))
        # A push always runs full lint.
        push = feedback.commands("HEAD", None, False, None)
        self.assertEqual("--lint", push["host-coverage"][-1])
        self.assertEqual(
            ["bash", "scripts/android/run-lint.sh"], push["android-lint"]
        )

    def test_run_lint_rejects_conflicting_mode_flags(self):
        script = str(feedback.ROOT / "scripts/android/run-lint.sh")
        conflicts = (
            ("--assemble-only", "--compile-only"),
            ("--assemble-only", "--debug-lint"),
            ("--compile-only", "--debug-lint"),
            ("--assemble", "--assemble-only"),
            ("--assemble", "--debug-lint"),
            ("--compile-only", "--assemble"),
        )
        for first, second in conflicts:
            for args in ((first, second), (second, first)):
                with self.subTest(args=args):
                    result = subprocess.run(
                        ["bash", script, *args],
                        capture_output=True,
                        text=True,
                        timeout=10,
                    )
                    self.assertEqual(2, result.returncode)
                    self.assertIn("cannot combine", result.stderr)
                    self.assertIn("usage: run-lint.sh", result.stderr)


class PushReuseTests(unittest.TestCase):
    """A push to main reruns nothing a passed pull request run of the same tree ran with the same command."""

    PULL_REQUEST = {
        "name": "pull_request",
        "ref": "refs/pull/1/merge",
        "run_id": "1",
    }
    MAIN = {"name": "push", "ref": "refs/heads/main", "run_id": "2"}

    def record(
        self,
        root,
        name,
        tree,
        plan,
        passed=True,
        dirty=False,
        commit="c" * 40,
        started="2026-11-14T10:00",
        event=PULL_REQUEST,
    ):
        directory = root / name
        (directory / "coverage").mkdir(parents=True)
        (directory / "coverage/kotlin.xml").write_text("<report/>")
        (directory / "coverage/gate.md").write_text("## Coverage")
        (directory / "run.json").write_text(
            json.dumps(
                {
                    "source_tree": tree,
                    "source_commit": commit,
                    "dirty": dirty,
                    "started_utc": started,
                }
            )
        )
        (directory / "selection.json").write_text(
            json.dumps(dict(plan, source_commit=commit, event=event))
        )
        (directory / "summary.json").write_text(
            json.dumps(
                {
                    "complete": passed,
                    "errors": [] if passed else ["failed phase: x"],
                }
            )
        )
        return directory

    def plans(self, paths, push_start="b" * 40):
        with patch.object(feedback, "git", return_value="t" * 40):
            pr = feedback.plan_for(paths, "b" * 40, True, "b" * 40)
            push = feedback.plan_for(paths, "b" * 40, False, push_start)
        return pr, push

    def test_a_push_reuses_what_the_pull_request_passed_with_the_same_command(
        self,
    ):
        pr, push = self.plans(
            [
                "android/feature/hostkeys/src/main/kotlin/com/tntmux/feature/hostkeys/HostKeyDialogs.kt"
            ]
        )
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            self.record(root, "run-" + "1" * 32, "t" * 40, pr, commit="m" * 40)
            plan = feedback.reuse(push, root)
        reused = plan["reused"]["phases"]
        self.assertEqual("m" * 40, plan["reused"]["commit"])
        self.assertTrue(
            {"host-coverage", "coverage", "policy", "shellcheck"} <= set(reused)
        )
        # The pull request ran only the fixture modules its change can affect; a push runs every one.
        self.assertNotIn("ci-fixtures", reused)
        self.assertNotIn("feedback-budget", reused)
        self.assertEqual(
            ["ci-fixtures", "feedback-budget"], feedback.to_run(plan)
        )
        self.assertIn(
            "Reused, passed by the pull request's run of this same tree",
            feedback.render(plan),
        )

    def test_a_gate_that_diffs_from_an_older_commit_runs_again(self):
        # The push diffs from an older main commit (a failed push run's parent), so the gate checks more lines.
        pr, push = self.plans(
            [
                "android/feature/hostkeys/src/main/kotlin/com/tntmux/feature/hostkeys/HostKeyDialogs.kt"
            ],
            "a" * 40,
        )
        with tempfile.TemporaryDirectory() as temp:
            self.record(Path(temp), "run-" + "1" * 32, "t" * 40, pr)
            plan = feedback.reuse(push, Path(temp))
        self.assertIn("host-coverage", plan["reused"]["phases"])
        self.assertEqual(
            ["ci-fixtures", "coverage", "feedback-budget"],
            feedback.to_run(plan),
        )

    def test_nothing_is_reused_from_another_tree_a_failed_or_dirty_run_or_another_event(
        self,
    ):
        pr, push = self.plans(
            [
                "android/feature/hostkeys/src/main/kotlin/com/tntmux/feature/hostkeys/HostKeyDialogs.kt"
            ]
        )
        local = {"name": None, "ref": None, "run_id": None}
        for tree, passed, dirty, event in (
            ("u" * 40, True, False, self.PULL_REQUEST),
            ("t" * 40, False, False, self.PULL_REQUEST),
            ("t" * 40, True, True, self.PULL_REQUEST),
            ("t" * 40, True, False, self.MAIN),
            ("t" * 40, True, False, local),
        ):
            with (
                self.subTest(
                    tree=tree[0],
                    passed=passed,
                    dirty=dirty,
                    event=event["name"],
                ),
                tempfile.TemporaryDirectory() as temp,
            ):
                self.record(
                    Path(temp),
                    "run-" + "1" * 32,
                    tree,
                    pr,
                    passed,
                    dirty,
                    event=event,
                )
                planned = feedback.reuse(push, Path(temp))
                self.assertNotIn("reused", planned)
                self.assertEqual(push["selected"], feedback.to_run(planned))

    def test_a_push_reuses_its_pull_requests_linter_passes_whatever_their_bases(
        self,
    ):
        for path, phases in (
            ("scripts/a.py", {"prose", "code"}),
            ("crates/tntmux-core/src/lib.rs", {"logic-clippy"}),
        ):
            with self.subTest(path=path):
                pr = feedback.plan_for([path], "a" * 40)
                push = feedback.plan_for([path], "b" * 40, pull_request=False)
                self.assertTrue(phases <= set(feedback.reusable(push, pr)))
        # A push to main never reuses a Rust-only pull request's compile-only `android-lint` pass.
        pr = feedback.plan_for(["crates/tntmux-core/src/lib.rs"], "a" * 40)
        push = feedback.plan_for(
            ["crates/tntmux-core/src/lib.rs"], "a" * 40, pull_request=False
        )
        self.assertNotIn("android-lint", feedback.reusable(push, pr))

    def test_only_the_trees_newest_pull_request_run_counts_and_deny_always_runs(
        self,
    ):
        pr, push = self.plans(["crates/tntmux-core/src/lib.rs"])
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            self.record(
                root,
                "run-" + "1" * 32,
                "t" * 40,
                pr,
                commit="o" * 40,
                started="2026-11-14T09:00",
            )
            self.record(
                root,
                "run-" + "2" * 32,
                "t" * 40,
                pr,
                commit="n" * 40,
                started="2026-11-14T11:00",
            )
            # A record that can't be read is skipped, not fatal.
            (root / ("run-" + "3" * 32)).mkdir()
            plan = feedback.reuse(push, root)
            self.assertEqual("n" * 40, plan["reused"]["commit"])
            self.assertIn("logic-clippy", plan["reused"]["phases"])
            # Its advisory database may have changed since.
            self.assertIn("deny", feedback.to_run(plan))
            # The tree's newest run was killed before its summary, or failed: nothing is reused from the older pass.
            killed = self.record(
                root,
                "run-" + "4" * 32,
                "t" * 40,
                pr,
                commit="k" * 40,
                started="2026-11-14T12:00",
            )
            (killed / "summary.json").unlink()
            self.assertNotIn("reused", feedback.reuse(push, root))
            self.record(
                root,
                "run-" + "5" * 32,
                "t" * 40,
                pr,
                passed=False,
                commit="f" * 40,
                started="2026-11-14T13:00",
            )
            self.assertNotIn("reused", feedback.reuse(push, root))
        self.assertIsNone(
            feedback.pull_request_run("t" * 40, Path("/nonexistent/ci-metrics"))
        )

    def test_a_reused_phase_is_left_out_of_the_executed_inventory_and_the_host_checks(
        self,
    ):
        pr, push = self.plans(
            [
                "android/feature/hostkeys/src/main/kotlin/com/tntmux/feature/hostkeys/HostKeyDialogs.kt"
            ]
        )
        plan = dict(
            push,
            reused={
                "run": "run-x",
                "commit": "m" * 40,
                "phases": [
                    p
                    for p in push["selected"]
                    if p not in ("ci-fixtures", "feedback-budget")
                ],
            },
        )
        with tempfile.TemporaryDirectory() as temp:
            run = Path(temp)
            (run / "phases").mkdir()
            (run / "run.json").write_text(
                json.dumps({"allocation": {"cpus": [0, 1]}})
            )
            for index, name in enumerate(["ci-fixtures", "feedback-budget"]):
                (run / "phases" / f"{index}.json").write_text(
                    json.dumps(
                        {
                            "id": name,
                            "parent": None,
                            "kind": "work",
                            "affinity_cpus": [0, 1],
                        }
                    )
                )
            # No Gradle receipt: the host lane ran in the pull request's run, whose own budget checked it.
            with contextlib.redirect_stdout(io.StringIO()):
                feedback.structural_ratchet(run, plan)
            (run / "phases/2.json").write_text(
                json.dumps(
                    {
                        "id": "host-coverage",
                        "parent": None,
                        "kind": "work",
                        "affinity_cpus": [0, 1],
                    }
                )
            )
            with self.assertRaisesRegex(ValueError, "inventory differs"):
                feedback.structural_ratchet(run, plan)

    @unittest.skipUnless(
        hasattr(os, "sched_getaffinity"), "Linux's CPU allocation (CI runs it)"
    )
    def test_execution_runs_only_the_unreused_phases_with_the_reused_reports(
        self,
    ):
        pr, push = self.plans(
            [
                "android/feature/hostkeys/src/main/kotlin/com/tntmux/feature/hostkeys/HostKeyDialogs.kt"
            ]
        )
        with (
            tempfile.TemporaryDirectory() as temp,
            patch.object(measure, "state_root", return_value=Path(temp)),
        ):
            source = self.record(
                Path(temp), "run-" + "1" * 32, "t" * 40, pr, commit="m" * 40
            )
            plan = feedback.reuse(push, Path(temp))
            started = []

            def fake_run(directory, phase, command, *args, **kwargs):
                started.append(phase)
                return 0

            with (
                patch.object(
                    feedback.measure, "run_phase", side_effect=fake_run
                ),
                patch.object(
                    feedback.phase_pool,
                    "run",
                    side_effect=lambda d, phases, c, w: (
                        started.extend(phases) or 0
                    ),
                ),
                patch.object(feedback.measure, "summarize", return_value=0),
                patch.dict(os.environ, {"GITHUB_STEP_SUMMARY": ""}),
                contextlib.redirect_stdout(io.StringIO()),
            ):
                self.assertEqual(0, feedback.execute(plan))
            self.assertEqual(
                ["ci-fixtures", "feedback-budget"], sorted(started)
            )
            runs = [d for d in Path(temp).glob("run-*") if d != source]
            self.assertEqual(1, len(runs))
            self.assertEqual(
                "<report/>", (runs[0] / "coverage/kotlin.xml").read_text()
            )
            self.assertFalse((runs[0] / "coverage/gate.md").exists())
            self.assertEqual(
                ["ci-fixtures", "feedback-budget"],
                json.loads((runs[0] / "run.json").read_text())["inventory"][
                    "phases"
                ],
            )

    def test_main_widens_only_a_pushs_base_and_reuses_only_for_a_push_with_history(
        self,
    ):
        def planned(event, fresh=False):
            resolved, reused = [], []

            def resolve(raw):
                resolved.append(raw)
                return feedback.base_ref.Base(
                    "e" * 40 if fresh else raw, raw, fresh
                )

            def reuse(plan):
                reused.append(plan)
                return plan

            out = io.StringIO()
            with (
                patch.object(
                    sys, "argv", ["feedback.py", "plan", "--base", "b" * 40]
                ),
                patch.dict(
                    os.environ,
                    {
                        "GITHUB_EVENT_NAME": event,
                        "GITHUB_REF": "refs/x",
                        "GITHUB_RUN_ID": "9",
                        "GITHUB_RUN_ATTEMPT": "1",
                    },
                ),
                patch.object(
                    feedback, "push_base", return_value="a" * 40
                ) as push_base,
                patch.object(feedback.base_ref, "resolve", side_effect=resolve),
                patch.object(
                    feedback, "changed_paths", return_value=["docs/ci.md"]
                ),
                patch.object(
                    feedback,
                    "diff_start",
                    side_effect=lambda base, pull_request: base,
                ),
                patch.object(feedback, "git", return_value="t" * 40),
                patch.object(feedback, "reuse", side_effect=reuse),
                contextlib.redirect_stdout(out),
            ):
                self.assertEqual(0, feedback.main())
            plan = json.loads(out.getvalue()[out.getvalue().index("{") :])
            return plan, resolved, bool(reused), push_base.called

        plan, resolved, reused, widened = planned("push")
        self.assertEqual((["a" * 40], True, True), (resolved, reused, widened))
        self.assertEqual(
            {"name": "push", "ref": "refs/x", "run_id": "9", "attempt": "1"},
            plan["event"],
        )
        self.assertEqual("all", plan["fixture_selection"])
        plan, resolved, reused, widened = planned("pull_request")
        self.assertEqual(
            (["b" * 40], False, False), (resolved, reused, widened)
        )
        self.assertEqual("pull_request", plan["event"]["name"])
        # A fresh history has nothing to reuse from.
        self.assertFalse(planned("push", fresh=True)[2])

    def test_a_push_diffs_from_the_nearest_main_commit_whose_push_run_passed(
        self,
    ):
        with (
            tempfile.TemporaryDirectory() as temp,
            tempfile.TemporaryDirectory() as state,
        ):
            root = Path(temp)

            def git(*args):
                return (
                    subprocess.check_output(
                        ["git", "-C", temp, *args], stderr=subprocess.DEVNULL
                    )
                    .decode()
                    .strip()
                )

            def commit(name):
                (root / name).write_text(name)
                git("add", "-A")
                git(
                    "-c",
                    "user.name=Fixture",
                    "-c",
                    "user.email=fixture@example.invalid",
                    "commit",
                    "-qm",
                    name,
                )
                return git("rev-parse", "HEAD")

            git("init", "-q")
            a, b, c = commit("a"), commit("b"), commit("c")
            # Nearer to c than a, but not one of its ancestors.
            git("checkout", "-q", "-b", "side", b)
            other = commit("other")
            plan, records = {"selected": []}, iter(range(1, 100))

            def record(at, **kwargs):
                self.record(
                    Path(state),
                    "run-%032d" % next(records),
                    "x",
                    plan,
                    commit=at,
                    **dict({"event": self.MAIN}, **kwargs),
                )

            with patch.object(feedback, "ROOT", root):
                self.assertEqual(c, feedback.push_base(c, Path(state)))
                self.assertEqual(
                    feedback.base_ref.ZERO,
                    feedback.push_base(feedback.base_ref.ZERO, Path(state)),
                )
                record(a)
                # b's push run failed and c's was replaced: the next push diffs from a, so b's and c's changes run.
                record(b, passed=False)
                # Not an ancestor of c; another event's or a dirty run's records never count.
                record(other)
                record(b, event=self.PULL_REQUEST)
                record(
                    b,
                    event={
                        "name": "push",
                        "ref": "refs/heads/scratch/proof",
                        "run_id": "3",
                    },
                )
                record(b, event={"name": None, "ref": None, "run_id": None})
                record(b, dirty=True)
                self.assertEqual(a, feedback.push_base(c, Path(state)))
                # A commit missing from the clone (a force push) is diffed from as given; base_ref resolves it.
                self.assertEqual(
                    "f" * 40, feedback.push_base("f" * 40, Path(state))
                )
                record(b)
                self.assertEqual(b, feedback.push_base(c, Path(state)))
                record(c)
                self.assertEqual(c, feedback.push_base(c, Path(state)))


if __name__ == "__main__":
    unittest.main()
