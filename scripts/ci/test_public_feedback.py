"""The exported workflow selects tools and requires exactly its selected jobs."""

import contextlib
import json
import os
from pathlib import Path
import re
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
            {"policy"},
            {name for name, value in outputs.items() if value is True},
        )
        self.assertEqual("none", outputs["android_apk_mode"])

    def test_rust_and_kotlin_each_select_only_the_coverage_they_supply(self):
        rust_plan = self.plan("crates/tntmux-core/src/client/actor.rs")
        rust = public_feedback.lanes_for(rust_plan)
        rust_outputs = public_feedback.plan_outputs(rust_plan)
        self.assertIn("rust-coverage", rust["rust"])
        self.assertTrue(rust_outputs["rust_coverage"])
        self.assertFalse(rust["android_host"])
        self.assertEqual({"android-lint"}, rust["android_lint"])
        self.assertTrue(rust_plan["android_lint_compile_only"])
        self.assertEqual({"android-apk"}, rust["android_apk"])
        self.assertEqual("cross-check", rust_outputs["android_apk_mode"])
        self.assertFalse(rust["binding_fixtures"])
        android_plan = self.plan(
            "android/app/src/main/kotlin/com/tntmux/AppNavigation.kt"
        )
        android = public_feedback.lanes_for(android_plan)
        self.assertFalse(android["rust"])
        self.assertEqual({"host-coverage"}, android["android_host"])
        self.assertEqual({"android-lint"}, android["android_lint"])
        self.assertFalse(android_plan["android_lint_compile_only"])
        self.assertEqual({"android-apk"}, android["android_apk"])
        self.assertEqual("full", public_feedback.apk_mode(android_plan))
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
            {name for name, value in formatter.items() if value is True},
        )
        self.assertEqual("none", formatter["android_apk_mode"])
        rustfmt = public_feedback.lanes_for(self.plan("rustfmt.toml"))
        self.assertEqual({"fmt"}, rustfmt["rust"])
        rustfmt_outputs = public_feedback.plan_outputs(
            self.plan("rustfmt.toml")
        )
        self.assertEqual(
            {
                "policy",
                "policy_rust",
                "policy_shellcheck",
                "rust",
                "rust_compiler",
            },
            {name for name, value in rustfmt_outputs.items() if value is True},
        )
        self.assertEqual("none", rustfmt_outputs["android_apk_mode"])

    def test_pr_vs_main_scope_and_three_mode_android_apk(self):
        # Rust test-only PRs skip Android lint and APK, while main runs both full.
        for path in (
            "crates/tntmux-core/tests/control_live.rs",
            "crates/tntmux-core/tests/harness_openssh/ops_harness.rs",
            "crates/tntmux-harness/src/lib.rs",
            "crates/tntmux-harness/Cargo.toml",
            "crates/tntmux-testkit/src/script.rs",
            "crates/tntmux-ffi/tests/ffi_walking.rs",
        ):
            with self.subTest(rust_test_only=path):
                pr = self.plan(path, pull_request=True)
                pr_out = public_feedback.plan_outputs(pr)
                self.assertTrue(pr_out["rust"])
                self.assertFalse(pr_out["android_lint"])
                self.assertFalse(pr_out["android_apk"])
                self.assertEqual("none", pr_out["android_apk_mode"])
                main = self.plan(path, pull_request=False)
                main_out = public_feedback.plan_outputs(main)
                self.assertTrue(main_out["rust"])
                self.assertTrue(main_out["android_lint"])
                self.assertFalse(main["android_lint_compile_only"])
                self.assertTrue(main_out["android_apk"])
                self.assertEqual("full", main_out["android_apk_mode"])

        # Rust core PRs run compile-only lint and arm64-v8a cross-check; main runs full.
        for paths in (
            ("crates/tntmux-core/src/client/actor.rs",),
            ("crates/tntmux-core/src/transport/russh/handshake.rs",),
            (
                "crates/tntmux-core/src/lib.rs",
                "crates/tntmux-ffi/tests/ffi_walking.rs",
            ),
            (
                "crates/tntmux-core/src/lib.rs",
                "crates/tntmux-ffi/README.md",
            ),
        ):
            with self.subTest(rust_core=paths):
                pr = self.plan(*paths, pull_request=True)
                pr_out = public_feedback.plan_outputs(pr)
                self.assertTrue(pr_out["rust"])
                self.assertTrue(pr_out["android_lint"])
                self.assertTrue(pr["android_lint_compile_only"])
                self.assertTrue(pr_out["android_apk"])
                self.assertEqual("cross-check", pr_out["android_apk_mode"])
                main = self.plan(*paths, pull_request=False)
                main_out = public_feedback.plan_outputs(main)
                self.assertFalse(main["android_lint_compile_only"])
                self.assertEqual("full", main_out["android_apk_mode"])

        # Rust FFI, production crate manifests/build scripts, and Cargo/patch pins run full APK on PR.
        for path in (
            "crates/tntmux-ffi/src/lib.rs",
            "crates/tntmux-ffi/Cargo.toml",
            "crates/tntmux-core/Cargo.toml",
            "crates/tntmux-core/build.rs",
            "Cargo.toml",
            "Cargo.lock",
            "rust-toolchain.toml",
            ".cargo/config.toml",
            "patches/manifest.json",
            "third_party/crates/askama_derive-0.16.1/src/config.rs",
        ):
            with self.subTest(rust_full_apk=path):
                pr = self.plan(path, pull_request=True)
                pr_out = public_feedback.plan_outputs(pr)
                self.assertTrue(pr_out["android_lint"])
                self.assertTrue(pr["android_lint_compile_only"])
                self.assertTrue(pr_out["android_apk"])
                self.assertEqual("full", pr_out["android_apk_mode"])

        # Android unit-test and fixture PRs run host tests + full lint and skip APK until main.
        for path in (
            "android/core/model/src/test/kotlin/com/tntmux/core/model/HostValidationTest.kt",
            "android/core/testing/src/main/kotlin/com/tntmux/core/testing/Fakes.kt",
            "android/core/data/src/testFixtures/kotlin/com/tntmux/core/data/Fixture.kt",
        ):
            with self.subTest(android_unit_test=path):
                pr = self.plan(path, pull_request=True)
                pr_out = public_feedback.plan_outputs(pr)
                self.assertTrue(pr_out["android_host"])
                self.assertTrue(pr_out["android_lint"])
                self.assertFalse(pr_out["macos"])
                self.assertFalse(pr["android_lint_compile_only"])
                self.assertFalse(pr_out["android_apk"])
                self.assertEqual("none", pr_out["android_apk_mode"])
                self.assertFalse(pr_out["android_r8"])
                main = self.plan(path, pull_request=False)
                main_out = public_feedback.plan_outputs(main)
                self.assertTrue(main_out["android_apk"])
                self.assertEqual("full", main_out["android_apk_mode"])

        # macOS-only PRs select only policy and macOS (neither Android nor Rust).
        for path in (
            "macos/Package.swift",
            "macos/Sources/TntmuxApp/App.swift",
            "scripts/macos/ci-test.py",
        ):
            with self.subTest(macos_only=path):
                pr = self.plan(path, pull_request=True)
                pr_out = public_feedback.plan_outputs(pr)
                self.assertTrue(pr_out["policy"])
                self.assertTrue(pr_out["macos"])
                self.assertFalse(pr_out["rust"])
                self.assertFalse(pr_out["android_host"])
                self.assertFalse(pr_out["android_lint"])
                self.assertFalse(pr_out["android_apk"])
                self.assertEqual("none", pr_out["android_apk_mode"])

        # crates/tntmux-vt PRs select Rust and macOS without triggering Android lint or APK.
        for path in (
            "crates/tntmux-vt/src/vterm_sys.rs",
            "crates/tntmux-vt/tests/vt_integration.rs",
        ):
            with self.subTest(vt_path=path):
                vt_pr = self.plan(path, pull_request=True)
                vt_out = public_feedback.plan_outputs(vt_pr)
                self.assertTrue(vt_out["rust"])
                self.assertTrue(vt_out["macos"])
                self.assertFalse(vt_out["android_lint"])
                self.assertFalse(vt_out["android_apk"])
                self.assertEqual("none", vt_out["android_apk_mode"])

        # termlib/libvterm patch changes trigger Rust and macOS alongside Android.
        for path in (
            "third_party/termlib",
            "android/termlib/patches/0020-record-pre-shift-history-soft-wrap.patch",
            "scripts/ci/termlib_sources.py",
        ):
            with self.subTest(termlib_path=path):
                tl_pr = self.plan(path, pull_request=True)
                tl_out = public_feedback.plan_outputs(tl_pr)
                self.assertTrue(tl_out["rust"])
                self.assertTrue(tl_out["macos"])
                self.assertTrue(tl_out["android_host"])

        # Non-Linux platforms without os.sched_getaffinity run allocation.scope and measure cleanly.
        import allocation
        import measure

        saved_get = getattr(os, "sched_getaffinity", None)
        saved_set = getattr(os, "sched_setaffinity", None)
        try:
            if saved_get is not None:
                delattr(os, "sched_getaffinity")
            if saved_set is not None:
                delattr(os, "sched_setaffinity")
            with allocation.scope() as alloc:
                self.assertTrue(alloc["cpus"])
                with (
                    tempfile.TemporaryDirectory() as tmp,
                    patch.object(measure, "state_root", return_value=Path(tmp)),
                ):
                    d = measure.initialize(None)
                    rc = measure.run_phase(
                        d, "macos-test", [sys.executable, "-c", "pass"]
                    )
                    self.assertEqual(0, rc)
                    phase_files = list((d / "phases").glob("*.json"))
                    self.assertEqual(1, len(phase_files))
                    rec = json.loads(phase_files[0].read_text())
                    self.assertEqual(alloc["cpus"], rec["affinity_cpus"])
        finally:
            if saved_get is not None:
                os.sched_getaffinity = saved_get
            if saved_set is not None:
                os.sched_setaffinity = saved_set

        # Instrumented test-only PRs run full lint and skip APK until main.
        device_test = "android/app/src/androidTest/kotlin/com/tntmux/TerminalInstrumentationTest.kt"
        device_pr = self.plan(device_test, pull_request=True)
        device_pr_out = public_feedback.plan_outputs(device_pr)
        self.assertFalse(device_pr_out["android_host"])
        self.assertTrue(device_pr_out["android_lint"])
        self.assertFalse(device_pr["android_lint_compile_only"])
        self.assertFalse(device_pr_out["android_apk"])
        self.assertEqual("none", device_pr_out["android_apk_mode"])
        device_main_out = public_feedback.plan_outputs(
            self.plan(device_test, pull_request=False)
        )
        self.assertTrue(device_main_out["android_apk"])
        self.assertEqual("full", device_main_out["android_apk_mode"])

        # Mixing an Android unit test with Rust core runs full lint + host coverage + cross-check APK.
        mixed = self.plan(
            "android/core/model/src/test/kotlin/com/tntmux/core/model/HostValidationTest.kt",
            "crates/tntmux-core/src/lib.rs",
            pull_request=True,
        )
        mixed_out = public_feedback.plan_outputs(mixed)
        self.assertTrue(mixed_out["android_host"])
        self.assertTrue(mixed_out["android_lint"])
        self.assertFalse(mixed["android_lint_compile_only"])
        self.assertTrue(mixed_out["android_apk"])
        self.assertEqual("cross-check", mixed_out["android_apk_mode"])
        self.assertTrue(mixed_out["rust"])

        # Standalone policy.py stays on the fast policy lane, while mixing it with Android or Rust runs full APK.
        standalone_policy = public_feedback.plan_outputs(
            self.plan("scripts/ci/policy.py", pull_request=True)
        )
        self.assertTrue(standalone_policy["policy"])
        self.assertFalse(standalone_policy["android_lint"])
        self.assertFalse(standalone_policy["android_apk"])
        self.assertEqual("none", standalone_policy["android_apk_mode"])
        for paired in (
            "crates/tntmux-core/src/lib.rs",
            "android/core/model/src/test/kotlin/com/tntmux/core/model/HostValidationTest.kt",
        ):
            with self.subTest(policy_with=paired):
                mixed_policy = public_feedback.plan_outputs(
                    self.plan("scripts/ci/policy.py", paired, pull_request=True)
                )
                self.assertTrue(mixed_policy["android_apk"])
                self.assertEqual("full", mixed_policy["android_apk_mode"])

        # Android main sources, run-lint.sh, toolchain pins, and unmapped paths run full APK.
        for path in (
            "android/app/src/main/kotlin/com/tntmux/AppNavigation.kt",
            "android/ffi/rust-library.properties",
            "scripts/android/run-lint.sh",
            "scripts/toolchain/pins.py",
            "folder/new-tool.unknown",
        ):
            with self.subTest(full_apk=path):
                pr_out = public_feedback.plan_outputs(
                    self.plan(path, pull_request=True)
                )
                self.assertTrue(pr_out["android_apk"])
                self.assertEqual("full", pr_out["android_apk_mode"])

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
                "macos": "skipped",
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
            "macos",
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
            "needs: [select, policy, rust, macos, android_host, android_lint, android_apk, binding_fixtures, android_r8]\n",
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
            "android_apk_mode: ${{ steps.select.outputs.android_apk_mode }}",
            ci_jobs["select"],
        )
        self.assertIn(
            "if: needs.select.outputs.android_apk_mode == 'cross-check'\n",
            ci_jobs["android_apk"],
        )
        self.assertIn(
            "install.py --github-env rust cargo-ndk sdk-native\n",
            ci_jobs["android_apk"],
        )
        self.assertIn(
            "TNTMUX_CI_ANDROID_APK_MODE: ${{ needs.select.outputs.android_apk_mode }}",
            ci_jobs["android_apk"],
        )
        self.assertIn(
            "if: needs.select.outputs.android_apk_mode == 'full' && github.event_name == 'push' && github.ref == 'refs/heads/main' && steps.gradle-build-cache.outputs.cache-hit != 'true'",
            ci_jobs["android_apk"],
        )
        self.assertIn(
            "if: needs.select.outputs.android_apk_mode == 'full' && steps.cargo-android-cache.outputs.cache-hit != 'true' && github.event_name == 'push' && github.ref == 'refs/heads/main'",
            ci_jobs["android_apk"],
        )
        # android_host saves the Gradle dependency cache on main pushes when it misses.
        gradle_deps_key = (
            "gradle-deps-v1-${{ hashFiles('android/**/*.lockfile', "
            "'android/gradle/verification-metadata.xml') }}"
        )
        host_job = ci_jobs["android_host"]
        self.assertIn("id: gradle-deps-cache\n", host_job)
        self.assertEqual(2, host_job.count(f"key: {gradle_deps_key}\n"))
        self.assertIn("restore-keys: gradle-deps-v1-\n", host_job)
        self.assertIn(
            "if: github.event_name == 'push' && github.ref == 'refs/heads/main' && steps.gradle-deps-cache.outputs.cache-hit != 'true'",
            host_job,
        )
        self.assertLess(
            host_job.index("public_feedback.py run --lane android_host"),
            host_job.index("name: Save Gradle's dependencies"),
        )
        # policy uses a dedicated lightweight formatter-deps-v1 cache saved only on main.
        policy_job = ci_jobs["policy"]
        self.assertNotIn("actions/cache@", policy_job)
        self.assertNotIn("key: gradle-", policy_job)
        self.assertIn(
            "key: formatter-deps-v1-${{ hashFiles('gradle.lockfile', 'gradle/verification-metadata.xml') }}",
            policy_job,
        )
        self.assertIn("restore-keys: formatter-deps-v1-\n", policy_job)
        self.assertIn(
            "if: needs.select.outputs.policy_formatter == 'true' && steps.formatter-cache.outputs.cache-hit != 'true'",
            policy_job,
        )
        self.assertIn(
            "if: github.event_name == 'push' && github.ref == 'refs/heads/main' && needs.select.outputs.policy_formatter == 'true' && steps.formatter-cache.outputs.cache-hit != 'true'",
            policy_job,
        )
        self.assertLess(
            policy_job.index("public_feedback.py run --lane policy"),
            policy_job.index("actions/cache/save@"),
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
                True,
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
                True,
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
                "android_lint",
                ("crates/tntmux-core/src/client/actor.rs",),
                True,
                [
                    (
                        "android-lint",
                        [
                            "bash",
                            "scripts/android/run-lint.sh",
                            "--compile-only",
                        ],
                    )
                ],
                True,
                False,
            ),
            (
                "android_lint",
                ("crates/tntmux-core/src/client/actor.rs",),
                False,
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
                True,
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
                True,
                [
                    (
                        "android-apk",
                        [
                            "cargo",
                            "ndk",
                            "-t",
                            "arm64-v8a",
                            "build",
                            "-p",
                            "tntmux-ffi",
                            "--release",
                            "--locked",
                        ],
                    )
                ],
                False,
                False,
            ),
            (
                "android_apk",
                ("crates/tntmux-ffi/src/lib.rs",),
                True,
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
                False,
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
                True,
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
        for (
            lane,
            paths,
            pull_request,
            expected_calls,
            checks_lint,
            checks_assembly,
        ) in cases:
            with (
                self.subTest(lane=lane, paths=paths, pull_request=pull_request),
                tempfile.TemporaryDirectory() as scratch,
            ):
                run_dir = Path(scratch) / "run"
                run_dir.mkdir()
                (run_dir / "run.json").write_text("{}")
                executed = []

                def fake_run_phase(_directory, phase, command):
                    executed.append((phase, list(command)))
                    return 0

                plan = self.plan(*paths, pull_request=pull_request)
                env_updates = {}
                if lane == "android_apk":
                    env_updates["TNTMUX_CI_ANDROID_APK_MODE"] = (
                        public_feedback.apk_mode(plan)
                    )
                with (
                    patch.dict(os.environ, env_updates),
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
                    result = public_feedback.run_lane(plan, lane, None)
                self.assertEqual(0, result)
                self.assertEqual(expected_calls, executed)
                self.assertEqual(checks_lint, lint_check.called)
                self.assertEqual(checks_assembly, assembly_check.called)

    def test_run_lane_rejects_mismatched_android_apk_mode_env(self):
        plan = self.plan("crates/tntmux-core/src/client/actor.rs")
        for bad_mode in ("full", ""):
            with (
                self.subTest(bad_mode=bad_mode),
                patch.dict(
                    os.environ, {"TNTMUX_CI_ANDROID_APK_MODE": bad_mode}
                ),
                self.assertRaisesRegex(ValueError, "android_apk mode mismatch"),
            ):
                public_feedback.run_lane(plan, "android_apk", None)

    def test_rust_cross_check_command_parses_and_validates_properties(self):
        with tempfile.TemporaryDirectory() as scratch:
            root = Path(scratch)
            props = root / public_feedback.RUST_LIBRARY_PROPERTIES
            props.parent.mkdir(parents=True)
            props.write_text(
                "\n"
                "# Comment line\n"
                "  abis = arm64-v8a   x86_64  \n"
                "not-a-key-value-line\n"
                "build = build -p tntmux-ffi --release --locked \n",
                encoding="utf-8",
            )
            self.assertEqual(
                [
                    "cargo",
                    "ndk",
                    "-t",
                    "arm64-v8a",
                    "build",
                    "-p",
                    "tntmux-ffi",
                    "--release",
                    "--locked",
                ],
                public_feedback.rust_cross_check_command(root),
            )
            props.write_text(
                "abis=x86_64\nbuild=build -p tntmux-ffi --release --locked\n",
                encoding="utf-8",
            )
            with self.assertRaisesRegex(ValueError, "does not list arm64-v8a"):
                public_feedback.rust_cross_check_command(root)
            for content in (
                "abis=arm64-v8a\nbuild=   \n",
                "abis=arm64-v8a\n",
            ):
                with self.subTest(content=content):
                    props.write_text(content, encoding="utf-8")
                    with self.assertRaisesRegex(
                        ValueError, "has no build arguments"
                    ):
                        public_feedback.rust_cross_check_command(root)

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

    def test_workflow_cache_restore_keys_do_not_shadow_other_caches(self):
        workflows = feedback.ROOT / ".github/workflows"
        entries = []
        for path in sorted(
            p
            for p in workflows.iterdir()
            if p.is_file() and p.suffix in (".yml", ".yaml")
        ):
            entries.extend(_extract_cache_steps(path.name, path.read_text()))

        self.assertGreaterEqual(len(entries), 60)
        errors = _find_cache_shadowing_errors(
            entries,
            # Only sibling lane build-caches intentionally share a parent fallback prefix.
            shared_groups={"gradle-build-cache-v1-"},
        )
        self.assertEqual([], errors, "\n".join(errors))

    def test_cache_shadowing_helper_catches_tricky_yaml_and_collisions(self):
        quoted_and_reordered = """
jobs:
  a:
    steps:
      - name: Quoted and with before uses
        with: # inline comment on with
          restore-keys: | # block scalar comment
            gradle-
          path: '~/.cache/modules-2' # inline comment
          key: "gradle-deps-v1-${{ hashFiles('a') }}"
        uses: 'actions/cache/restore@deadbeef' # pinned
      - name: Run script with fake cache text
        run: |
          - uses: actions/cache@deadbeef
            with:
              key: ignored-
              path: /ignored
  b:
    steps:
      - uses: "actions/cache/save@deadbeef"
        with:
          path: |2 # explicit indent block
            ~/.cache/modules-2
          key: >- # folded key
            gradle-formatter-v1-${{ hashFiles('b') }}
"""
        parsed = _extract_cache_steps("synthetic.yml", quoted_and_reordered)
        self.assertEqual(2, len(parsed))
        errors = _find_cache_shadowing_errors(parsed, shared_groups=set())
        self.assertTrue(
            any("gradle-formatter-v1-" in err for err in errors), errors
        )

        # Dynamic restore-key (${{) and shorter dynamic target prefix both trigger collisions.
        dynamic_entries = [
            (
                "a.yml",
                "gradle-${{ runner.os }}-v1-${{ hashFiles('a') }}",
                ("~/.cache/modules-2",),
                ("gradle-${{ runner.os }}-",),
            ),
            (
                "b.yml",
                "gradle-${{ matrix.lane }}-${{ hashFiles('b') }}",
                ("~/.cache/modules-2",),
                (),
            ),
        ]
        dyn_errors = _find_cache_shadowing_errors(
            dynamic_entries, shared_groups=set()
        )
        self.assertTrue(any("shadows" in err for err in dyn_errors), dyn_errors)

        # Same static prefix with drifted key expressions shadows on fallback.
        drifted_entries = [
            (
                "a.yml",
                "gradle-deps-v1-${{ hashFiles('a.lock') }}",
                ("~/.cache/modules-2",),
                ("gradle-deps-v1-",),
            ),
            (
                "b.yml",
                "gradle-deps-v1-${{ hashFiles('b.lock') }}",
                ("~/.cache/modules-2",),
                (),
            ),
        ]
        drift_errors = _find_cache_shadowing_errors(
            drifted_entries, shared_groups=set()
        )
        self.assertTrue(
            any("shadows" in err for err in drift_errors), drift_errors
        )

        # Typo'd restore-key that fails to prefix its own key is caught.
        typo_entries = [
            (
                "a.yml",
                "gradle-deps-v1-${{ hashFiles('a.lock') }}",
                ("~/.cache/modules-2",),
                ("gradle-dep-v1-",),
            ),
        ]
        typo_errors = _find_cache_shadowing_errors(
            typo_entries, shared_groups=set()
        )
        self.assertTrue(
            any("does not prefix its own key" in err for err in typo_errors),
            typo_errors,
        )


_BLOCK_SCALAR_RE = re.compile(r"^[|>](?:[+-]?[1-9]?|[1-9]?[+-]?)$")
_CACHE_USES_RE = re.compile(r"^actions/cache(?:/(?:restore|save))?@")


def _strip_yaml_comment(value):
    in_single = False
    in_double = False
    i = 0
    while i < len(value):
        ch = value[i]
        if in_single:
            if ch == "'":
                if i + 1 < len(value) and value[i + 1] == "'":
                    i += 2
                    continue
                in_single = False
        elif in_double:
            if ch == "\\" and i + 1 < len(value):
                i += 2
                continue
            if ch == '"':
                in_double = False
        else:
            if ch == "'":
                in_single = True
            elif ch == '"':
                in_double = True
            elif ch == "#" and (i == 0 or value[i - 1].isspace()):
                return value[:i].rstrip()
        i += 1
    return value.rstrip()


def _unquote_yaml_scalar(raw_value):
    val = _strip_yaml_comment(raw_value).strip()
    if len(val) >= 2 and val[0] == "'" and val[-1] == "'":
        return val[1:-1].replace("''", "'")
    if len(val) >= 2 and val[0] == '"' and val[-1] == '"':
        return val[1:-1].replace('\\"', '"').replace("\\\\", "\\")
    return val


def _read_block_scalar(lines, start, parent_indent):
    block = []
    k = start
    while k < len(lines):
        line = lines[k]
        stripped = line.strip()
        if not stripped:
            k += 1
            continue
        indent = len(line) - len(line.lstrip(" "))
        if indent <= parent_indent:
            break
        block.append(stripped)
        k += 1
    return block, k


def _extract_cache_steps(workflow_name, text):
    lines = text.splitlines()
    entries = []
    i = 0
    while i < len(lines):
        line = lines[i]
        stripped = line.lstrip(" ")
        if not stripped or stripped.startswith("#"):
            i += 1
            continue
        indent = len(line) - len(stripped)
        if _strip_yaml_comment(stripped).strip() != "steps:":
            i += 1
            continue
        steps_indent = indent
        i += 1
        item_indent = None
        while i < len(lines):
            cur = lines[i]
            cur_s = cur.lstrip(" ")
            if not cur_s or cur_s.startswith("#"):
                i += 1
                continue
            cur_indent = len(cur) - len(cur_s)
            if cur_indent <= steps_indent and not (
                cur_indent == steps_indent
                and (cur_s == "-" or cur_s.startswith("- "))
            ):
                break
            if item_indent is None:
                if cur_s == "-" or cur_s.startswith("- "):
                    item_indent = cur_indent
                else:
                    i += 1
                    continue
            if cur_indent != item_indent or not (
                cur_s == "-" or cur_s.startswith("- ")
            ):
                i += 1
                continue

            uses = ""
            key = ""
            paths = []
            restore_keys = []
            step_lines = []
            if cur_s.startswith("- "):
                after_dash = cur_s[2:]
                lead = len(after_dash) - len(after_dash.lstrip(" "))
                step_lines.append(
                    (item_indent + 2 + lead, after_dash.lstrip(" "))
                )
            i += 1
            while i < len(lines):
                sl = lines[i]
                ss = sl.lstrip(" ")
                if not ss:
                    step_lines.append((item_indent + 2, ""))
                    i += 1
                    continue
                si = len(sl) - len(ss)
                if ss.startswith("#"):
                    i += 1
                    continue
                if si <= item_indent:
                    break
                step_lines.append((si, ss))
                i += 1

            step_key_indent = None
            j = 0
            while j < len(step_lines):
                si, ss = step_lines[j]
                if not ss:
                    j += 1
                    continue
                if step_key_indent is None:
                    step_key_indent = si
                if si != step_key_indent or ":" not in ss:
                    j += 1
                    continue
                field, _, raw_val = ss.partition(":")
                field = field.strip()
                val_nc = _strip_yaml_comment(raw_val).strip()
                if field == "uses":
                    uses = _unquote_yaml_scalar(raw_val)
                    j += 1
                elif field == "with" and not val_nc:
                    j += 1
                    with_key_indent = None
                    while j < len(step_lines):
                        wi, ws = step_lines[j]
                        if not ws:
                            j += 1
                            continue
                        if wi <= step_key_indent:
                            break
                        if with_key_indent is None:
                            with_key_indent = wi
                        if wi != with_key_indent or ":" not in ws:
                            j += 1
                            continue
                        wf_field, _, wf_raw = ws.partition(":")
                        wf_field = wf_field.strip()
                        wf_nc = _strip_yaml_comment(wf_raw).strip()
                        if _BLOCK_SCALAR_RE.fullmatch(wf_nc):
                            raw_block_lines = [
                                (" " * bi) + bs for bi, bs in step_lines
                            ]
                            block, j = _read_block_scalar(
                                raw_block_lines, j + 1, with_key_indent
                            )
                            if wf_field == "path":
                                paths.extend(block)
                            elif wf_field == "restore-keys":
                                restore_keys.extend(block)
                            elif wf_field == "key":
                                key = (
                                    " ".join(block)
                                    if wf_nc.startswith(">")
                                    else "\n".join(block)
                                )
                        else:
                            scalar = _unquote_yaml_scalar(wf_raw)
                            if wf_field == "path" and scalar:
                                paths.append(scalar)
                            elif wf_field == "restore-keys" and scalar:
                                restore_keys.append(scalar)
                            elif wf_field == "key":
                                key = scalar
                            j += 1
                elif _BLOCK_SCALAR_RE.fullmatch(val_nc):
                    raw_block_lines = [(" " * bi) + bs for bi, bs in step_lines]
                    _, j = _read_block_scalar(
                        raw_block_lines, j + 1, step_key_indent
                    )
                else:
                    j += 1

            if _CACHE_USES_RE.match(uses):
                entries.append(
                    (
                        workflow_name,
                        key,
                        tuple(sorted(paths)),
                        tuple(restore_keys),
                    )
                )
    return entries


def _prefixes_overlap(rk_prefix, key_b):
    prefix_b = key_b.split("${{", 1)[0]
    return prefix_b.startswith(rk_prefix) or (
        "${{" in key_b and rk_prefix.startswith(prefix_b)
    )


def _find_cache_shadowing_errors(entries, shared_groups):
    errors = []
    for wf_a, key_a, paths_a, restore_keys_a in entries:
        prefix_a = key_a.split("${{", 1)[0]
        if not prefix_a:
            errors.append(f"{wf_a}: cache key missing static prefix: {key_a}")
            continue
        if not paths_a:
            errors.append(f"{wf_a}: cache step missing path for {key_a}")
            continue
        for rk in restore_keys_a:
            rk_prefix = rk.split("${{", 1)[0]
            if not rk_prefix:
                errors.append(
                    f"{wf_a}: restore-key missing static prefix: {rk!r} for {key_a!r}"
                )
                continue
            if not _prefixes_overlap(rk_prefix, key_a):
                errors.append(
                    f"{wf_a}: restore-key {rk!r} does not prefix its own key {key_a!r}"
                )
            for wf_b, key_b, paths_b, _ in entries:
                if not _prefixes_overlap(rk_prefix, key_b):
                    continue
                if paths_a != paths_b:
                    errors.append(
                        f"{wf_a} restore-key {rk!r} (paths={paths_a}) shadows "
                        f"{wf_b} key {key_b!r} (paths={paths_b})"
                    )
                elif key_a != key_b and rk_prefix not in shared_groups:
                    errors.append(
                        f"{wf_a} restore-key {rk!r} for {key_a!r} shadows "
                        f"distinct cache key {key_b!r} in {wf_b}"
                    )
    return errors
