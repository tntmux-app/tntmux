"""A fresh, exported history's base (base_ref.py): a first push's all-zero `before`, read only when the commit
really has no parent; everything else fails where it's used, as before."""

import contextlib
import io
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest
from unittest.mock import patch

sys.path.insert(0, str(Path(__file__).resolve().parent))
import base_ref  # noqa: E402
import feedback  # noqa: E402


class Repo:
    def __init__(self, root):
        self.root = root
        self.git("init", "-q")

    def git(self, *args):
        return (
            subprocess.check_output(
                [
                    "git",
                    "-C",
                    str(self.root),
                    "-c",
                    "user.name=t",
                    "-c",
                    "user.email=t@t",
                    *args,
                ],
                stderr=subprocess.DEVNULL,
            )
            .decode()
            .strip()
        )

    def commit(self, *paths):
        for path in paths:
            (self.root / path).parent.mkdir(parents=True, exist_ok=True)
            (self.root / path).write_text(path + "\n")
        self.git("add", "-A")
        self.git("commit", "-qm", "fixture")
        return self.git("rev-parse", "HEAD")


FILES = (
    "README.md",
    "crates/tntmux-core/src/lib.rs",
    "android/app/build.gradle.kts",
    "scripts/ci/feedback.py",
)


class BaseRefTests(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.repo = Repo(Path(temp.name))

    def test_a_first_push_of_a_root_commit_counts_every_path_and_line(self):
        root = self.repo.commit(*FILES)
        base = base_ref.resolve(base_ref.ZERO, self.repo.root)
        self.assertEqual(base_ref.Base(base_ref.EMPTY_TREE, root, True), base)
        with patch.object(feedback, "ROOT", self.repo.root):
            paths = feedback.changed_paths(base.diff_start, pull_request=False)
        self.assertEqual(sorted(FILES), paths)
        # Every path is new, so the push runs the full selection: the Rust phases, the harness, and the whole host lane.
        with patch.object(feedback, "ROOT", self.repo.root):
            start = feedback.diff_start(base.diff_start, pull_request=False)
        plan = feedback.plan_for(paths, base.commit, False, start)
        self.assertTrue(
            {
                "logic-default",
                "rust-harness",
                "deny",
                "host-coverage",
                "coverage",
            }
            <= set(plan["selected"])
        )
        self.assertTrue(set(feedback.CHEAP) <= set(plan["selected"]))
        # The coverage gate's diff starts from the empty tree too: every line is new.
        self.assertEqual(
            (root, base_ref.EMPTY_TREE), (plan["base"], plan["diff_start"])
        )

    def test_a_history_with_a_parent_reads_every_base_as_before(self):
        first = self.repo.commit("README.md")
        second = self.repo.commit("crates/tntmux-core/src/lib.rs")
        # Zeros on a commit with a parent: its base was lost, which never passes for a fresh history.
        with self.assertRaisesRegex(ValueError, "HEAD has a parent"):
            base_ref.resolve(base_ref.ZERO, self.repo.root)
        for raw in ("HEAD^", first + "^", second, "f" * 40, "missing-history^"):
            with self.subTest(raw=raw):
                self.assertEqual(
                    base_ref.Base(raw, raw, False),
                    base_ref.resolve(raw, self.repo.root),
                )
        with patch.object(feedback, "ROOT", self.repo.root):
            self.assertEqual(
                ["crates/tntmux-core/src/lib.rs"],
                feedback.changed_paths("HEAD^"),
            )
            # An unknown base still fails where it's used.
            with self.assertRaises(subprocess.CalledProcessError):
                feedback.changed_paths(
                    base_ref.resolve("f" * 40, self.repo.root).diff_start
                )

    def test_a_shallow_clones_oldest_commit_is_not_a_root(self):
        self.repo.commit("README.md")
        self.repo.commit("crates/tntmux-core/src/lib.rs")
        with tempfile.TemporaryDirectory() as temp:
            clone = Path(temp) / "clone"
            subprocess.run(
                [
                    "git",
                    "clone",
                    "-q",
                    "--depth",
                    "1",
                    self.repo.root.as_uri(),
                    str(clone),
                ],
                check=True,
                capture_output=True,
            )
            # Its one commit looks parentless, but its history was cut, not started there.
            with self.assertRaisesRegex(ValueError, "shallow"):
                base_ref.resolve(base_ref.ZERO, clone)
            self.assertEqual(
                base_ref.Base("HEAD^", "HEAD^", False),
                base_ref.resolve("HEAD^", clone),
            )

    def test_feedback_resolves_the_base_once_and_hands_the_phases_the_commit_and_the_diffs_start(
        self,
    ):
        fresh = base_ref.Base(base_ref.EMPTY_TREE, "a" * 40, True)
        # A pull request's event too: a fresh base has no merge base to diff from.
        with (
            patch.object(
                feedback.base_ref, "resolve", return_value=fresh
            ) as resolve,
            patch.object(
                feedback, "changed_paths", return_value=["README.md"]
            ) as changed,
            patch.object(
                feedback, "plan_for", return_value={"plan": 1}
            ) as plan,
            patch.dict("os.environ", {"GITHUB_EVENT_NAME": "pull_request"}),
            patch("sys.argv", ["feedback.py", "plan", "--base", base_ref.ZERO]),
            contextlib.redirect_stdout(io.StringIO()) as out,
        ):
            self.assertEqual(0, feedback.main())
        resolve.assert_called_once_with(base_ref.ZERO)
        changed.assert_called_once_with(base_ref.EMPTY_TREE, False)
        plan.assert_called_once_with(
            ["README.md"], "a" * 40, False, base_ref.EMPTY_TREE
        )
        self.assertIn("Fresh history", out.getvalue())


if __name__ == "__main__":
    unittest.main()
