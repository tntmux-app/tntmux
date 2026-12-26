"""The exported workflow selects tools and requires exactly its selected jobs."""

import contextlib
import json
import os
from pathlib import Path
import sys
import tempfile
import unittest
from unittest.mock import patch

import feedback
import public_feedback
import test_measure


class PublicFeedbackTest(unittest.TestCase):
    def plan(self, *paths, pull_request=True):
        return feedback.plan_for(
            paths, "HEAD", pull_request=pull_request, using_pins=True
        )

    def test_documentation_needs_no_sdk_rust_jdk_or_shellcheck(self):
        outputs = public_feedback.plan_outputs(self.plan("docs/user-guide.md"))
        self.assertEqual(
            {"policy"}, {name for name, selected in outputs.items() if selected}
        )

    def test_rust_and_kotlin_each_select_only_the_coverage_they_supply(self):
        rust_plan = self.plan("crates/tntmux-core/src/client/actor.rs")
        rust = public_feedback.lanes_for(rust_plan)
        self.assertIn("rust-coverage", rust["rust"])
        self.assertTrue(
            public_feedback.plan_outputs(rust_plan)["rust_coverage"]
        )
        self.assertFalse(rust["android_host"])
        self.assertEqual({"android-lint"}, rust["android_lint"])
        self.assertEqual({"android-apk"}, rust["android_apk"])
        self.assertFalse(rust["binding_fixtures"])
        android = public_feedback.lanes_for(
            self.plan("android/app/src/main/kotlin/com/tntmux/AppNavigation.kt")
        )
        self.assertFalse(android["rust"])
        self.assertEqual({"host-coverage"}, android["android_host"])
        self.assertEqual({"android-lint"}, android["android_lint"])
        self.assertEqual({"android-apk"}, android["android_apk"])
        self.assertFalse(android["binding_fixtures"])
        # R8's unused list runs in a job of its own, beside the host lane.
        self.assertEqual({"r8-unused"}, android["android_r8"])
        binding_only = public_feedback.lanes_for(
            self.plan("scripts/dev/check-binding-fixture.py")
        )
        self.assertEqual({"binding-fixtures"}, binding_only["binding_fixtures"])
        self.assertFalse(binding_only["android_lint"])
        self.assertFalse(binding_only["android_apk"])
        self.assertFalse(binding_only["android_host"])
        self.assertTrue(
            public_feedback.plan_outputs(
                self.plan("scripts/ci/cargo_artifact.py")
            )["policy_rust"]
        )
        formatter = public_feedback.plan_outputs(self.plan(".editorconfig"))
        self.assertEqual(
            {
                "policy",
                "policy_formatter",
                "policy_jdk",
                "policy_rust",
                "policy_shellcheck",
            },
            {name for name, selected in formatter.items() if selected},
        )
        rustfmt = public_feedback.lanes_for(self.plan("rustfmt.toml"))
        self.assertEqual({"fmt"}, rustfmt["rust"])
        self.assertEqual(
            {
                "policy",
                "policy_rust",
                "policy_shellcheck",
                "rust",
                "rust_compiler",
            },
            {
                name
                for name, selected in public_feedback.plan_outputs(
                    self.plan("rustfmt.toml")
                ).items()
                if selected
            },
        )

    def test_wrapper_guard_selects_the_jdk_for_its_real_wrapper_fixture(self):
        plan = self.plan("scripts/android/GradleWrapper.java")
        self.assertTrue(public_feedback.plan_outputs(plan)["policy_jdk"])

    def test_signing_fixture_selects_the_signing_sdk_tools_and_jdk(self):
        pr_outputs = public_feedback.plan_outputs(
            self.plan("scripts/android/sign-release.py")
        )
        self.assertTrue(pr_outputs["policy_signing"])
        self.assertTrue(pr_outputs["policy_jdk"])
        self.assertFalse(pr_outputs["policy_formatter"])
        self.assertFalse(pr_outputs["android_lint"])
        self.assertFalse(pr_outputs["android_apk"])
        self.assertFalse(pr_outputs["binding_fixtures"])
        main_outputs = public_feedback.plan_outputs(
            self.plan("docs/user-guide.md", pull_request=False)
        )
        self.assertTrue(main_outputs["policy_signing"])
        self.assertTrue(main_outputs["policy_jdk"])
        jobs = test_measure.workflow_jobs(
            (feedback.ROOT / ".github/workflows/ci.yml").read_text()
        )
        self.assertIn(
            "policy_signing: ${{ steps.select.outputs.policy_signing }}",
            jobs["select"],
        )
        policy = jobs["policy"]
        platform = "scripts/toolchain/install.py --github-env platform"
        build_tools = "scripts/toolchain/install.py --github-env build-tools"
        self.assertIn(
            "if: needs.select.outputs.policy_formatter == 'true'"
            " || needs.select.outputs.policy_signing == 'true'\n        run: "
            + platform,
            policy,
        )
        self.assertIn(
            "if: needs.select.outputs.policy_signing == 'true'\n        run: "
            + build_tools,
            policy,
        )
        run_step = policy.index("public_feedback.py run --lane policy")
        self.assertLess(policy.index(platform), run_step)
        self.assertLess(policy.index(build_tools), run_step)

    def test_wire_changes_and_unknown_paths_use_harness_and_known_pins(self):
        wire = public_feedback.plan_outputs(
            self.plan("crates/tntmux-core/src/transport/russh/handshake.rs")
        )
        self.assertTrue(wire["rust_deny"])
        self.assertTrue(wire["rust_jdk"])
        self.assertTrue(wire["rust_coverage"])
        self.assertFalse(
            public_feedback.plan_outputs(self.plan("deny.toml"))[
                "rust_coverage"
            ]
        )
        unknown = public_feedback.lanes_for(
            self.plan("folder/new-tool.unknown")
        )
        self.assertTrue(all(unknown.values()))
        self.assertIn("rust-harness", unknown["rust"])
        self.assertIn("workflow-security", unknown["policy"])
        self.assertIn("source-patch-provenance", unknown["policy"])
        self.assertEqual({"android-lint"}, unknown["android_lint"])
        self.assertEqual({"android-apk"}, unknown["android_apk"])
        self.assertEqual({"binding-fixtures"}, unknown["binding_fixtures"])
        self.assertIn("kotlin-format", unknown["policy"])
        tools = public_feedback.lanes_for(
            self.plan("scripts/toolchain/install.py")
        )
        self.assertTrue(all(tools.values()))

    def test_public_lint_requires_a_complete_device_compile_receipt(self):
        tasks = {
            ":app:compileCoverageAndroidTestKotlin",
            ":core:keyvault:compileCoverageAndroidTestKotlin",
            ":core:secrets:compileCoverageAndroidTestKotlin",
        }
        with tempfile.TemporaryDirectory() as scratch:
            directory = Path(scratch)
            receipt = directory / "gradle-lint.json"
            for missing in sorted(tasks):
                for outcome in ("SKIPPED", "NO-SOURCE", "PLANNED", None):
                    with self.subTest(missing=missing, outcome=outcome):
                        results = dict.fromkeys(tasks, "UP-TO-DATE")
                        if outcome is None:
                            del results[missing]
                        else:
                            results[missing] = outcome
                        receipt.write_text(
                            json.dumps({"complete": True, "tasks": results})
                        )
                        with self.assertRaisesRegex(ValueError, missing):
                            public_feedback.require_android_lint(directory)
            for complete in (False, True):
                receipt.write_text(
                    json.dumps(
                        {
                            "complete": complete,
                            "tasks": dict.fromkeys(tasks, "FROM-CACHE"),
                        }
                    )
                )
                if complete:
                    public_feedback.require_android_lint(directory)
                else:
                    with self.assertRaises(ValueError):
                        public_feedback.require_android_lint(directory)

    def test_public_assembly_requires_a_complete_native_packaging_and_isolation_receipt(
        self,
    ):
        tasks = {
            ":app:checkCoverageIsolation",
            ":app:assembleDebug",
            ":app:packageDebug",
            ":ffi:rustJniLibsDebug",
        }
        with tempfile.TemporaryDirectory() as scratch:
            directory = Path(scratch)
            receipt = directory / "gradle-build.json"
            for missing in sorted(tasks):
                for outcome in ("SKIPPED", "NO-SOURCE", "PLANNED", None):
                    with self.subTest(missing=missing, outcome=outcome):
                        results = dict.fromkeys(tasks, "UP-TO-DATE")
                        if outcome is None:
                            del results[missing]
                        else:
                            results[missing] = outcome
                        receipt.write_text(
                            json.dumps({"complete": True, "tasks": results})
                        )
                        with self.assertRaisesRegex(ValueError, missing):
                            public_feedback.require_android_assembly(directory)
            for complete in (False, True):
                receipt.write_text(
                    json.dumps(
                        {
                            "complete": complete,
                            "tasks": dict.fromkeys(tasks, "FROM-CACHE"),
                        }
                    )
                )
                if complete:
                    public_feedback.require_android_assembly(directory)
                else:
                    with self.assertRaises(ValueError):
                        public_feedback.require_android_assembly(directory)

    def test_aggregate_flags_failed_cancelled_and_unexpectedly_skipped_jobs(
        self,
    ):
        plan = self.plan("README.md")
        results = {
            name: {"result": state}
            for name, state in {
                "select": "success",
                "policy": "success",
                "rust": "skipped",
                "android_host": "skipped",
                "android_lint": "skipped",
                "android_apk": "skipped",
                "binding_fixtures": "skipped",
                "android_r8": "skipped",
            }.items()
        }
        self.assertEqual([], public_feedback.failures(plan, results))
        for state in ("failure", "cancelled", "skipped"):
            with self.subTest(state=state):
                results["policy"]["result"] = state
                self.assertEqual(
                    [f"policy: expected success, got {state}"],
                    public_feedback.failures(plan, results),
                )

    def test_heavy_jobs_run_alongside_policy_and_gate_still_requires_policy(
        self,
    ):
        jobs = test_measure.workflow_jobs(
            (feedback.ROOT / ".github/workflows/ci.yml").read_text()
        )
        for name in (
            "rust",
            "android_host",
            "android_lint",
            "android_apk",
            "binding_fixtures",
            "android_r8",
        ):
            with self.subTest(job=name):
                self.assertIn("needs: [select]\n", jobs[name])
                self.assertNotIn("policy", jobs[name].splitlines()[1])
        self.assertIn(
            "needs: [select, policy, rust, android_host, android_lint, android_apk, binding_fixtures, android_r8]\n",
            jobs["ci"],
        )
        plan = self.plan(
            "android/app/build.gradle.kts",
            "crates/tntmux-core/src/transport/russh/handshake.rs",
        )
        lanes = public_feedback.lanes_for(plan)
        results = {
            "select": {"result": "success"},
            **{
                name: {
                    "result": (
                        "failure"
                        if name == "policy"
                        else ("success" if phases else "skipped")
                    )
                }
                for name, phases in lanes.items()
            },
        }
        self.assertEqual(
            ["policy: expected success, got failure"],
            public_feedback.failures(plan, results),
        )

    def test_workflows_keep_per_lane_gradle_and_main_only_cargo_caches(self):
        workflows = feedback.ROOT / ".github/workflows"
        for name in ("ci.yml", "acceptance.yml", "gboard-live.yml"):
            with self.subTest(workflow=name):
                self.assertIn(
                    "CARGO_INCREMENTAL: '0'\n",
                    (workflows / name).read_text(),
                )
        host_key = (
            "cargo-host-v1-${{ hashFiles('Cargo.lock', 'rust-toolchain.toml', "
            "'.cargo/config.toml', 'patches/manifest.json', 'third_party/crates/**') }}"
        )
        rust_ci_key = host_key.replace("cargo-host-v1-", "cargo-rust-ci-v1-")
        cov_key = host_key.replace("cargo-host-v1-", "cargo-cov-v1-")
        ci_jobs = test_measure.workflow_jobs((workflows / "ci.yml").read_text())
        for job, lane in (
            ("android_host", "host"),
            ("android_lint", "lint"),
            ("android_apk", "apk"),
            ("android_r8", "r8"),
        ):
            with self.subTest(job=job):
                self.assertIn(
                    f"key: gradle-build-cache-v1-{lane}-${{{{ github.sha }}}}",
                    ci_jobs[job],
                )
                self.assertIn(f"gradle-build-cache-v1-{lane}-\n", ci_jobs[job])
                self.assertIn(f"key: {host_key}\n", ci_jobs[job])
                self.assertNotIn("actions/cache@", ci_jobs[job])
        self.assertIn(
            "install.py --github-env jdk rust sdk\n", ci_jobs["android_lint"]
        )
        self.assertNotIn("cargo-android-v1-", ci_jobs["android_lint"])
        self.assertIn(
            "install.py --github-env jdk rust sdk cargo-ndk",
            ci_jobs["android_apk"],
        )
        self.assertIn(
            "install.py --github-env jdk sdk-minimal\n",
            ci_jobs["binding_fixtures"],
        )
        self.assertNotIn("cargo-host-v1-", ci_jobs["binding_fixtures"])
        self.assertNotIn("actions/cache@", ci_jobs["binding_fixtures"])
        self.assertNotIn("actions/cache/save@", ci_jobs["binding_fixtures"])
        # ci.yml rust runs with line-tables-only debuginfo, so it uses its own cache key.
        self.assertIn(f"key: {rust_ci_key}\n", ci_jobs["rust"])
        self.assertNotIn("cargo-host-v1-", ci_jobs["rust"])
        self.assertIn(f"key: {cov_key}\n", ci_jobs["rust"])
        self.assertIn("prune_cargo_cache.py target/debug", ci_jobs["rust"])
        self.assertIn(
            "prune_cargo_cache.py .ci/rust-coverage/target/debug",
            ci_jobs["rust"],
        )
        self.assertIn(
            "prune_cargo_cache.py target/aarch64-linux-android/release "
            "target/x86_64-linux-android/release target/release",
            ci_jobs["android_apk"],
        )
        self.assertNotIn("actions/cache@", ci_jobs["rust"])
        acc_jobs = test_measure.workflow_jobs(
            (workflows / "acceptance.yml").read_text()
        )
        self.assertIn(f"key: {host_key}\n", acc_jobs["rust"])
        self.assertIn("prune_cargo_cache.py target/debug", acc_jobs["rust"])
        self.assertIn(
            "if: github.ref == 'refs/heads/main' && steps.cargo-host-cache.outputs.cache-hit != 'true'",
            acc_jobs["rust"],
        )
        self.assertIn(
            "install.py --github-env jdk shellcheck rust sdk-minimal\n",
            acc_jobs["jvm-policy-canaries"],
        )
        self.assertNotIn("actions/cache@", acc_jobs["jvm-policy-canaries"])
        for job in ("jvm-host-coverage", "jvm-lint", "jvm-keyboard-seeds"):
            with self.subTest(acceptance_job=job):
                self.assertIn(f"key: {host_key}\n", acc_jobs[job])
                self.assertIn(
                    "install.py --github-env jdk rust sdk\n", acc_jobs[job]
                )
        self.assertIn("actions/cache@", acc_jobs["jvm-host-coverage"])
        self.assertNotIn("actions/cache@", acc_jobs["jvm-lint"])
        self.assertNotIn("actions/cache@", acc_jobs["jvm-keyboard-seeds"])
        self.assertIn(f"key: {host_key}\n", acc_jobs["assembly"])
        self.assertIn(
            "prune_cargo_cache.py target/aarch64-linux-android/release "
            "target/x86_64-linux-android/release target/release",
            acc_jobs["assembly"],
        )
        self.assertIn(
            "if: github.ref == 'refs/heads/main' && steps.cargo-android-cache.outputs.cache-hit != 'true'",
            acc_jobs["assembly"],
        )
        self.assertIn(
            "install.py --github-env jdk sdk-minimal emulator-36\n",
            acc_jobs["device"],
        )
        self.assertIn(
            "install.py --github-env jdk sdk-minimal emulator-37\n",
            acc_jobs["keystore"],
        )
        gboard = (workflows / "gboard-live.yml").read_text()
        self.assertIn(f"key: {host_key}\n", gboard)
        self.assertIn("cargo-android-v1-", gboard)
        self.assertIn(
            "install.py --github-env jdk rust cargo-ndk sdk emulator-36\n",
            gboard,
        )
        self.assertNotIn("actions/cache/save@", gboard)
        self.assertNotIn("actions/cache@", gboard)

    def test_gate_combines_all_required_source_reports_in_one_call(self):
        plan = self.plan(
            "android/app/build.gradle.kts",
            "crates/tntmux-core/src/transport/russh/handshake.rs",
        )
        lanes = public_feedback.lanes_for(plan)
        results = {
            "select": {"result": "success"},
            **{
                name: {"result": "success" if phases else "skipped"}
                for name, phases in lanes.items()
            },
        }
        with patch.object(public_feedback.os, "execv") as execute:
            public_feedback.gate(plan, results, Path("evidence"))
        execute.assert_called_once_with(
            sys.executable,
            [
                sys.executable,
                "scripts/ci/coverage_gate.py",
                "check",
                "--since",
                "HEAD",
                "--kotlin",
                "evidence/android_host-coverage/kotlin.xml",
                "--rust",
                "evidence/rust-coverage/rust-plain.json",
                "--rust",
                "evidence/rust-coverage/rust.json",
            ],
        )

    def test_run_lane_splits_host_coverage_and_android_lint_assembly_commands(
        self,
    ):
        cases = (
            (
                "android_host",
                ("android/app/src/main/kotlin/com/tntmux/AppNavigation.kt",),
                [
                    (
                        "host-coverage",
                        ["bash", "scripts/android/run-coverage.sh", "host"],
                    )
                ],
                False,
                False,
            ),
            (
                "android_lint",
                ("android/app/src/main/kotlin/com/tntmux/AppNavigation.kt",),
                [
                    (
                        "android-lint",
                        ["bash", "scripts/android/run-lint.sh"],
                    )
                ],
                True,
                False,
            ),
            (
                "android_apk",
                ("android/app/src/main/kotlin/com/tntmux/AppNavigation.kt",),
                [
                    (
                        "android-apk",
                        [
                            "bash",
                            "scripts/android/run-lint.sh",
                            "--assemble-only",
                        ],
                    )
                ],
                False,
                True,
            ),
            (
                "android_apk",
                ("crates/tntmux-core/src/client/actor.rs",),
                [
                    (
                        "android-apk",
                        [
                            "bash",
                            "scripts/android/run-lint.sh",
                            "--assemble-only",
                        ],
                    )
                ],
                False,
                True,
            ),
            (
                "binding_fixtures",
                ("scripts/dev/check-binding-fixture.py",),
                [
                    (
                        "binding-fixtures",
                        [
                            sys.executable,
                            "scripts/dev/check-binding-fixture.py",
                        ],
                    )
                ],
                False,
                False,
            ),
        )
        for lane, paths, expected_calls, checks_lint, checks_assembly in cases:
            with (
                self.subTest(lane=lane, paths=paths),
                tempfile.TemporaryDirectory() as scratch,
            ):
                run_dir = Path(scratch) / "run"
                run_dir.mkdir()
                (run_dir / "run.json").write_text("{}")
                executed = []

                def fake_run_phase(_directory, phase, command):
                    executed.append((phase, list(command)))
                    return 0

                with (
                    patch.object(
                        public_feedback.allocation,
                        "scope",
                        return_value=contextlib.nullcontext({"cpus": [0]}),
                    ),
                    patch.object(
                        public_feedback.measure,
                        "initialize",
                        return_value=run_dir,
                    ),
                    patch.object(public_feedback.build_cache, "configure"),
                    patch.object(
                        public_feedback.measure,
                        "run_phase",
                        side_effect=fake_run_phase,
                    ),
                    patch.object(
                        public_feedback, "require_android_lint"
                    ) as lint_check,
                    patch.object(
                        public_feedback, "require_android_assembly"
                    ) as assembly_check,
                    patch.object(
                        public_feedback.feedback, "structural_ratchet"
                    ),
                    patch.object(
                        public_feedback.measure, "summarize", return_value=0
                    ),
                ):
                    result = public_feedback.run_lane(
                        self.plan(*paths), lane, None
                    )
                self.assertEqual(0, result)
                self.assertEqual(expected_calls, executed)
                self.assertEqual(checks_lint, lint_check.called)
                self.assertEqual(checks_assembly, assembly_check.called)

    def test_run_lane_sets_line_tables_only_debuginfo_only_for_rust_lane(self):
        cases = (
            (
                "rust",
                ("crates/tntmux-core/src/client/actor.rs",),
                {},
                ("line-tables-only", "line-tables-only"),
            ),
            (
                "rust",
                ("crates/tntmux-core/src/client/actor.rs",),
                {"CARGO_PROFILE_DEV_DEBUG": "2"},
                ("2", "line-tables-only"),
            ),
            (
                "policy",
                ("docs/user-guide.md",),
                {},
                (None, None),
            ),
        )
        for lane, paths, initial, expected in cases:
            with (
                self.subTest(lane=lane, initial=initial),
                tempfile.TemporaryDirectory() as scratch,
            ):
                run_dir = Path(scratch) / "run"
                run_dir.mkdir()
                (run_dir / "run.json").write_text("{}")
                observed = []

                def fake_run_phase(_directory, _phase, _command):
                    observed.append(
                        (
                            os.environ.get("CARGO_PROFILE_DEV_DEBUG"),
                            os.environ.get("CARGO_PROFILE_TEST_DEBUG"),
                        )
                    )
                    return 0

                base_env = {
                    k: v
                    for k, v in os.environ.items()
                    if k not in public_feedback.RUST_DEBUGINFO_ENV
                }
                base_env.update(initial)
                with (
                    patch.dict(os.environ, base_env, clear=True),
                    patch.object(
                        public_feedback.allocation,
                        "scope",
                        return_value=contextlib.nullcontext({"cpus": [0]}),
                    ),
                    patch.object(
                        public_feedback.measure,
                        "initialize",
                        return_value=run_dir,
                    ),
                    patch.object(public_feedback.build_cache, "configure"),
                    patch.object(
                        public_feedback.measure,
                        "run_phase",
                        side_effect=fake_run_phase,
                    ),
                    patch.object(
                        public_feedback.feedback, "structural_ratchet"
                    ),
                    patch.object(
                        public_feedback.measure, "summarize", return_value=0
                    ),
                ):
                    result = public_feedback.run_lane(
                        self.plan(*paths), lane, None
                    )
                    self.assertEqual(0, result)
                    self.assertTrue(observed)
                    self.assertEqual([expected] * len(observed), observed)
                    self.assertEqual(
                        initial.get("CARGO_PROFILE_DEV_DEBUG"),
                        os.environ.get("CARGO_PROFILE_DEV_DEBUG"),
                    )
                    self.assertEqual(
                        initial.get("CARGO_PROFILE_TEST_DEBUG"),
                        os.environ.get("CARGO_PROFILE_TEST_DEBUG"),
                    )
