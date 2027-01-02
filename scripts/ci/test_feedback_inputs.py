"""PR feedback selection across Git revisions."""

import contextlib
import io
import json
from pathlib import Path
import sys
import tempfile
import unittest
from unittest.mock import patch

import coverage_gate
import feedback
import public_feedback
import rust_feedback
import test_coverage_gate as reports
from test_base_ref import Repo

CATALOG = "android/gradle/libs.versions.toml"
CATALOG_TEXT = (
    '[versions]\nkotlin = "2.4.20"\njna = "5.19.1"\nother = "1.0.0"\n'
)
RAW_PANE = "android/ffi/src/main/kotlin/com/tntmux/ffi/RawPaneOutput.kt"
DEVICE_TEST = "android/app/src/androidTest/kotlin/RotationTest.kt"


class FeedbackInputTests(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        (Path(temp.name) / "repo").mkdir()
        self.repo = Repo(Path(temp.name) / "repo")
        self.state = Path(temp.name) / "state"
        self.write(CATALOG, CATALOG_TEXT)
        inventory = "scripts/ci/phases.json"
        self.write(inventory, (feedback.ROOT / inventory).read_text())
        self.base = self.repo.commit()
        root = patch.object(feedback, "ROOT", self.repo.root)
        root.start()
        self.addCleanup(root.stop)
        for target, attr, value in (
            (feedback.measure, "state_root", self.state),
            (feedback, "attempt_conclusion", "success"),
            (rust_feedback, "current_image", "image-a"),
            (
                rust_feedback,
                "tool_versions",
                {"rustc": "1.99.0", "tmux": "3.6"},
            ),
        ):
            stub = patch.object(target, attr, return_value=value)
            stub.start()
            self.addCleanup(stub.stop)

    def write(self, path, text):
        target = self.repo.root / path
        target.parent.mkdir(parents=True, exist_ok=True)
        target.write_text(text)

    def plan(self):
        return feedback.plan_for(feedback.changed_paths(self.base), self.base)

    @unittest.skipUnless(
        sys.version_info >= (3, 11),
        "semantic catalog reads use Python's tomllib",
    )
    def test_an_unrelated_catalog_edit_keeps_android_checks_and_skips_both_jvm_proofs(
        self,
    ):
        self.write(CATALOG, CATALOG_TEXT.replace("1.0.0", "1.2.3"))
        self.repo.commit()
        phases = self.plan()["selected"]
        self.assertTrue(
            {
                "host-coverage",
                "coverage",
                "kotlin-format",
                "policy",
                "binding-fixtures",
            }
            <= set(phases)
        )
        self.assertFalse(
            {"paste-contract-faults", "rust-harness", "rust-coverage"}
            & set(phases)
        )
        exported = public_feedback.prepare(self.base, True)
        lanes = public_feedback.lanes_for(exported)
        self.assertFalse(lanes["rust"])
        self.assertTrue(
            all(
                lanes[name]
                for name in (
                    "policy",
                    "android_host",
                    "android_lint",
                    "android_apk",
                    "binding_fixtures",
                )
            )
        )

    def test_changing_either_jvm_pin_or_losing_the_catalog_selects_both_proofs(
        self,
    ):
        for pin in ("2.4.20", "5.19.1", "whole catalog"):
            with self.subTest(pin=pin):
                if pin == "whole catalog":
                    (self.repo.root / CATALOG).unlink()
                else:
                    self.write(CATALOG, CATALOG_TEXT.replace(pin, "1.2.3"))
                self.repo.commit()
                self.assertTrue(
                    {"paste-contract-faults", "rust-harness"}
                    <= set(self.plan()["selected"])
                )

    def test_an_unrelated_catalog_edit_cannot_hide_a_rust_change(self):
        self.write(CATALOG, CATALOG_TEXT.replace("1.0.0", "1.2.3"))
        self.repo.commit("crates/tntmux-core/src/transport/russh/handshake.rs")
        self.assertTrue(
            {"rust-harness", "host-coverage", "coverage", "deny"}
            <= set(self.plan()["selected"])
        )

    def pr(self, run_id, ref="refs/pull/1/merge"):
        event = {
            "name": "pull_request",
            "ref": ref,
            "run_id": run_id,
            "attempt": "1",
        }
        plan = feedback.pr_plan(
            feedback.changed_paths(self.base),
            self.base,
            self.base,
            event,
            self.state,
        )
        return dict(plan, event=event)

    def finish(self, plan):
        """Write a completed job's local records with the production receipt and report handling."""
        directory = self.state / ("run-" + plan["event"]["run_id"])
        (directory / "coverage").mkdir(parents=True)
        feedback.restore_reports(plan, directory)
        for phase in feedback.to_run(plan):
            for name in feedback.REPORTS.get(phase, ()):
                content = (
                    json.dumps({"harness_image": "image-a"})
                    if name == "rust.json"
                    else phase
                )
                (directory / "coverage" / name).write_text(content)
            if phase in rust_feedback.REPORTS:
                rust_feedback.record(
                    self.repo.root,
                    directory,
                    phase,
                    feedback.plan_commands(plan, feedback.RUN)[phase],
                    plan,
                )
        feedback.measure.write_json(directory / "selection.json", plan)
        feedback.measure.write_json(
            directory / "run.json",
            {
                "started_utc": plan["event"]["run_id"],
                "source_commit": plan["source_commit"],
                "source_tree": plan["source_tree"],
            },
        )
        feedback.measure.write_json(
            directory / "summary.json", {"complete": True, "errors": []}
        )
        return directory

    @unittest.skipUnless(
        sys.version_info >= (3, 11),
        "harness receipts include the parsed JVM pins",
    )
    def test_instrumentation_followups_reuse_only_rust_and_keep_the_actual_producer(
        self,
    ):
        first = self.repo.commit(
            "crates/tntmux-core/src/transport/russh/handshake.rs",
            "android/app/build.gradle.kts",
        )
        initial = self.pr("1")
        self.assertIn("rust-harness", feedback.to_run(initial))
        self.finish(initial)
        for run_id in ("2", "3"):
            with self.subTest(run_id=run_id):
                self.write(DEVICE_TEST, "revision " + run_id)
                self.repo.commit()
                plan = self.pr(run_id)
                self.assertEqual(["rust-harness"], plan["reused"]["phases"])
                proof = plan["reused"]["rust"]
                self.assertEqual(
                    ("run-1", first, "1", "1"),
                    (
                        proof["run"],
                        proof["commit"],
                        proof["run_id"],
                        proof["attempt"],
                    ),
                )
                self.assertTrue(
                    {"host-coverage", "deny", "coverage", "feedback-budget"}
                    <= set(feedback.to_run(plan))
                )
                self.assertIn(
                    self.base,
                    feedback.plan_commands(plan, self.state)["coverage"],
                )
                dest = self.state / "restored"
                dest.mkdir(exist_ok=True)
                feedback.restore_reports(plan, dest)
                self.assertEqual(
                    {"rust-plain.json", "rust.json"},
                    {p.name for p in (dest / "coverage").iterdir()},
                )
                self.finish(plan)

    def test_pr_base_advance_selects_new_rust_work_and_keeps_the_current_patch_base(
        self,
    ):
        self.repo.git("checkout", "-qb", "topic")
        self.repo.commit(DEVICE_TEST)
        self.finish(self.pr("1"))
        self.repo.git("checkout", "-qb", "base", self.base)
        self.base = self.repo.commit("crates/tntmux-core/src/client/actor.rs")
        self.repo.git("merge", "--no-ff", "-qm", "new merge tree", "topic")
        plan = self.pr("2")
        self.assertEqual([DEVICE_TEST], feedback.changed_paths(self.base))
        self.assertIn("rust-coverage", feedback.to_run(plan))
        self.assertEqual(self.base, plan["diff_start"])

    def test_plain_rust_cannot_supply_the_harness_and_renaming_a_crate_source_reruns_coverage(
        self,
    ):
        before = "crates/tntmux-core/src/client/actor.rs"
        self.repo.commit(before)
        self.finish(self.pr("1"))
        self.repo.git("mv", before, "crates/tntmux-core/src/policy.rs")
        self.repo.commit()
        plan = self.pr("2")
        self.assertIn(before, plan["changed_paths"])
        self.assertIn("rust-coverage", feedback.to_run(plan))
        self.repo.commit(RAW_PANE)
        self.assertIn("rust-harness", feedback.to_run(self.pr("3")))

    @unittest.skipUnless(
        sys.version_info >= (3, 11),
        "harness receipts include the parsed JVM pins",
    )
    def test_a_base_jvm_upgrade_invalidates_a_harness_receipt_even_on_a_catalog_neutral_pr(
        self,
    ):
        self.repo.git("checkout", "-qb", "topic")
        self.repo.commit("crates/tntmux-core/src/transport/russh/handshake.rs")
        self.finish(self.pr("1"))
        self.repo.git("checkout", "-qb", "base", self.base)
        self.write(CATALOG, CATALOG_TEXT.replace("5.19.1", "6.0.0"))
        self.base = self.repo.commit()
        self.repo.git("merge", "--no-ff", "-qm", "new merge tree", "topic")
        plan = self.pr("2")
        self.assertTrue(
            {"paste-contract-faults", "rust-harness", "host-coverage"}
            <= set(feedback.to_run(plan))
        )

    def test_an_unmapped_followup_runs_all_bounded_feedback(self):
        self.repo.commit("crates/tntmux-core/src/transport/russh/handshake.rs")
        self.finish(self.pr("1"))
        self.repo.commit("new/build-input")
        phases = set(feedback.to_run(self.pr("2")))
        self.assertTrue(
            {
                "deny",
                "host-coverage",
                "android-lint",
                "rust-harness",
                "binding-fixtures",
                "workflow-security",
                "paste-contract-faults",
                "coverage",
            }
            <= phases
        )

    def test_changed_tool_command_and_legacy_evidence_each_require_fresh_rust(
        self,
    ):
        self.repo.commit("crates/tntmux-core/src/client/actor.rs")
        directory = self.finish(self.pr("1"))
        self.repo.commit(DEVICE_TEST)
        self.assertNotIn("rust-coverage", feedback.to_run(self.pr("2")))
        with patch.object(
            rust_feedback, "tool_versions", return_value={"tmux": "3.7"}
        ):
            self.assertIn("rust-coverage", feedback.to_run(self.pr("2")))
        receipt = directory / "rust-proof.json"
        proof = json.loads(receipt.read_text())
        proof["inputs"]["command"].append("--different-mode")
        feedback.measure.write_json(receipt, proof)
        self.assertIn("rust-coverage", feedback.to_run(self.pr("2")))
        receipt.unlink()
        self.assertIn("rust-coverage", feedback.to_run(self.pr("2")))

    @unittest.skipUnless(
        sys.version_info >= (3, 11),
        "harness receipts include the parsed JVM pins",
    )
    def test_rebuilding_the_harness_tag_during_a_run_keeps_the_image_the_tests_used(
        self,
    ):
        self.repo.commit(RAW_PANE)
        with patch.object(
            rust_feedback, "current_image", return_value="image-b"
        ):
            directory = self.finish(self.pr("1"))
            proof = json.loads((directory / "rust-proof.json").read_text())
            self.assertEqual("image-a", proof["inputs"]["harness_image"])
            self.repo.commit(DEVICE_TEST)
            self.assertIn("rust-harness", feedback.to_run(self.pr("2")))
        self.assertNotIn("rust-harness", feedback.to_run(self.pr("2")))
        (directory / "coverage/rust-plain.json").unlink()
        self.assertIn("rust-harness", feedback.to_run(self.pr("2")))

    def test_missing_reports_rerun_their_producer_before_or_after_selection(
        self,
    ):
        self.repo.commit("crates/tntmux-core/src/client/actor.rs")
        directory = self.finish(self.pr("1"))
        self.repo.commit(DEVICE_TEST)
        plan = self.pr("2")
        self.assertEqual(["rust-coverage"], plan["reused"]["phases"])
        (directory / "coverage/rust-plain.json").unlink()
        self.assertIn("rust-coverage", feedback.to_run(self.pr("2")))
        dest = self.state / "next"
        dest.mkdir()
        feedback.restore_reports(plan, dest)
        self.assertTrue(
            {"rust-coverage", "coverage"} <= set(feedback.to_run(plan))
        )
        self.assertFalse((dest / "rust-proof.json").exists())

    def test_another_pr_a_cancelled_job_and_a_missing_merge_tree_each_fall_back(
        self,
    ):
        self.repo.commit("crates/tntmux-core/src/client/actor.rs")
        directory = self.finish(self.pr("1"))
        self.repo.commit(DEVICE_TEST)
        self.assertNotIn("reused", self.pr("2", ref="refs/pull/2/merge"))
        with patch.object(
            feedback, "attempt_conclusion", return_value="cancelled"
        ):
            self.assertNotIn("reused", self.pr("2"))
        plan_path = directory / "selection.json"
        original = json.loads(plan_path.read_text())
        feedback.measure.write_json(
            plan_path, dict(original, source_tree="f" * 40)
        )
        self.assertNotIn("reused", self.pr("2"))
        feedback.measure.write_json(plan_path, original)
        (directory / "summary.json").unlink()
        self.assertNotIn("reused", self.pr("2"))

    def test_a_followup_uses_the_last_success_when_actions_cancelled_a_more_recent_attempt(
        self,
    ):
        self.repo.commit("crates/tntmux-core/src/client/actor.rs")
        self.finish(self.pr("1"))
        self.repo.commit(DEVICE_TEST)
        self.finish(self.pr("2"))
        self.repo.commit("README.md")
        with patch.object(
            feedback, "attempt_conclusion", side_effect=["cancelled", "success"]
        ):
            plan = self.pr("3")
        self.assertEqual("run-1", plan["reused"]["run"])
        self.assertNotIn("rust-coverage", feedback.to_run(plan))

    def test_an_earlier_uncovered_line_still_fails_the_followups_patch_gate(
        self,
    ):
        keys = "crates/tntmux-core/src/keys.rs"
        self.write(keys, "fn first() {}\n")
        self.write(reports.FFI, "fn ffi() {}\n")
        self.write(reports.VT, "fn vt() {}\n")
        app = f"{reports.HOSTS}/Pins.kt"
        package = reports.PACKAGE.replace("/", ".")
        self.write(app, f"package {package}\nfun old() = 1\n")
        self.write(
            coverage_gate.FLOORS,
            json.dumps(
                dict(reports.floors(critical={}), rust=reports.rust_floors())
            ),
        )
        self.base = self.repo.commit()
        self.write(keys, "fn first() {}\nfn second() {}\n")
        self.write(app, f"package {package}\nfun old() = 1\nfun added() = 2\n")
        self.repo.commit()
        first = self.finish(self.pr("1"))
        # The first Rust run covered the new Rust line. The current host report misses the earlier Kotlin addition.
        (first / "coverage/rust-plain.json").write_text(
            json.dumps(reports.rust_report({keys: ([1, 2], [], (2, 2))}))
        )
        self.repo.commit(DEVICE_TEST)
        plan = self.pr("2")
        dest = self.state / "next"
        dest.mkdir()
        feedback.restore_reports(plan, dest)
        xml = dest / "coverage/kotlin.xml"
        xml.write_text(
            reports.jacoco(
                {
                    (reports.PACKAGE, "Pins.kt"): (
                        [reports.line(2, 1, cb=1), reports.line(3, 0, mi=1)],
                        (1, 1),
                        (1, 0),
                    )
                }
            )
        )
        command = feedback.plan_commands(plan, dest)["coverage"]
        with (
            patch.object(coverage_gate, "ROOT", self.repo.root),
            patch.object(sys, "argv", command[1:]),
            contextlib.redirect_stdout(io.StringIO()) as out,
        ):
            self.assertEqual(1, coverage_gate.main())
        self.assertIn("1 of 2 changed executable lines covered", out.getvalue())
        self.assertIn(app + ":3", out.getvalue())

    def test_pr_scope_across_git_revisions_and_push_fallback(self):
        cases = (
            (
                "crates/tntmux-core/tests/harness_openssh/ops_harness.rs",
                False,
                False,
                "none",
                False,
            ),
            (
                "crates/tntmux-core/src/client/actor.rs",
                True,
                True,
                "cross-check",
                True,
            ),
            (
                "crates/tntmux-ffi/src/lib.rs",
                True,
                True,
                "full",
                True,
            ),
            (
                "android/core/model/src/test/kotlin/com/tntmux/core/model/HostTest.kt",
                True,
                False,
                "none",
                False,
            ),
        )
        for path, pr_lint, pr_apk, pr_mode, pr_compile_only in cases:
            with self.subTest(path=path):
                self.repo.git("checkout", "-qf", self.base)
                self.repo.commit(path)
                pr_plan = public_feedback.prepare(self.base, True)
                pr_out = public_feedback.plan_outputs(pr_plan)
                self.assertEqual(pr_lint, pr_out["android_lint"])
                self.assertEqual(pr_apk, pr_out["android_apk"])
                self.assertEqual(pr_mode, pr_out["android_apk_mode"])
                self.assertEqual(
                    pr_compile_only, pr_plan["android_lint_compile_only"]
                )
                push_plan = public_feedback.prepare(self.base, False)
                push_out = public_feedback.plan_outputs(push_plan)
                self.assertTrue(push_out["android_lint"])
                self.assertFalse(push_plan["android_lint_compile_only"])
                self.assertTrue(push_out["android_apk"])
                self.assertEqual("full", push_out["android_apk_mode"])
