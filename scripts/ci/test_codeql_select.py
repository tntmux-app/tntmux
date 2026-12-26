"""Tests for `scripts/ci/codeql_select.py` and `.github/workflows/codeql.yml`."""

import ast
import contextlib
import io
import os
from pathlib import Path
import re
import subprocess
import tempfile
import unittest
from unittest.mock import patch

import base_ref
import codeql_select
from test_base_ref import Repo

ROOT = Path(__file__).resolve().parents[2]
WORKFLOW_PATH = ROOT / ".github/workflows/codeql.yml"
SCRIPT_PATH = Path(__file__).resolve().with_name("codeql_select.py")

ALL_TRUE = {
    "actions": True,
    "c_cpp": True,
    "python": True,
    "rust": True,
}
ALL_FALSE = {
    "actions": False,
    "c_cpp": False,
    "python": False,
    "rust": False,
}


def only(*languages):
    selected = dict(ALL_FALSE)
    for language in languages:
        selected[language] = True
    return selected


def parse_trigger_paths(workflow_text):
    """Extracts `on.push.paths` and `on.pull_request.paths` from YAML text."""
    lines = workflow_text.splitlines()
    result = {}
    in_on = False
    event = None
    in_paths = False
    for raw in lines:
        stripped = raw.strip()
        if not stripped or stripped.startswith("#"):
            continue
        indent = len(raw) - len(raw.lstrip(" "))
        if indent == 0:
            in_on = stripped == "on:"
            event = None
            in_paths = False
            continue
        if not in_on:
            continue
        if indent == 2 and stripped.endswith(":"):
            event = stripped[:-1]
            in_paths = False
            continue
        if indent == 4 and stripped == "paths:":
            if event is not None:
                result[event] = []
                in_paths = True
            continue
        if indent == 4:
            in_paths = False
            continue
        if in_paths and indent == 6 and stripped.startswith("- "):
            value = stripped[2:].strip()
            if (
                len(value) >= 2
                and value[0] == value[-1]
                and value[0] in ("'", '"')
            ):
                value = value[1:-1]
            result[event].append(value)
    return result


def workflow_jobs(text):
    """Maps each workflow job id under `jobs:` to its raw YAML block."""
    parts = re.split(
        r"^  ([\w-]+):\n", text.split("\njobs:\n", 1)[1], flags=re.M
    )
    return dict(zip(parts[1::2], parts[2::2]))


def glob_to_regex(pattern):
    """Converts a GitHub Actions `paths:` glob into a compiled regular expression."""
    out = ["^"]
    index = 0
    length = len(pattern)
    while index < length:
        if pattern.startswith("/**/", index):
            out.append("/(?:.+/)?")
            index += 4
        elif pattern.startswith("**/", index):
            out.append("(?:.+/)?")
            index += 3
        elif pattern.startswith("/**", index):
            out.append("/.+")
            index += 3
        elif pattern.startswith("**", index):
            out.append(".*")
            index += 2
        elif pattern[index] == "*":
            out.append("[^/]*")
            index += 1
        elif pattern[index] == "?":
            out.append("[^/]")
            index += 1
        else:
            out.append(re.escape(pattern[index]))
            index += 1
    out.append("$")
    return re.compile("".join(out))


def matches_any_glob(path, globs):
    return any(glob_to_regex(glob).match(path) for glob in globs)


class CodeqlSelectClassificationTests(unittest.TestCase):
    def test_docs_and_kotlin_only_select_no_languages(self):
        non_matching = (
            "README.md",
            "docs/ci.md",
            "docs/user-guide.md",
            "android/build.gradle.kts",
            "android/app/src/main/kotlin/com/tntmux/AppNavigation.kt",
            "android/termlib/src/main/kotlin/com/tntmux/terminal/api/TerminalScreenView.kt",
            "third_party/termlib.metadata.json",
            ".github/CODEOWNERS",
            ".github/renovate.json",
            "scripts/ci/check-workflows.sh",
        )
        for path in non_matching:
            with self.subTest(path=path):
                self.assertEqual(
                    ALL_FALSE, codeql_select.select_for_paths([path])
                )

    def test_single_language_mappings(self):
        cases = (
            ("actions", ".github/workflows/ci.yml"),
            ("actions", ".github/actions/helper/action.yml"),
            ("c_cpp", "android/termlib/native/gl_damage.c"),
            ("c_cpp", "android/termlib/native/CMakeLists.txt"),
            ("c_cpp", "android/termlib/native/termlib-native.cmake"),
            ("c_cpp", "android/termlib/host/CMakeLists.txt"),
            ("c_cpp", "android/termlib/patches/0001-retarget.patch"),
            ("c_cpp", "android/termlib/CMakeLists.txt"),
            ("c_cpp", "third_party/termlib"),
            ("c_cpp", "third_party/termlib/src/vterm.c"),
            ("c_cpp", "scripts/android/libvterm-compare.c"),
            ("c_cpp", "root.c"),
            ("c_cpp", "nested/header.h"),
            ("c_cpp", "nested/source.cc"),
            ("c_cpp", "nested/source.cpp"),
            ("c_cpp", "nested/header.hpp"),
            ("c_cpp", "nested/source.cxx"),
            ("c_cpp", "nested/header.hh"),
            ("python", "scripts/ci/lint.py"),
            ("python", "scripts/energy/loads/gen.py"),
            ("python", "tool.py"),
            ("rust", "crates/tntmux-core/src/lib.rs"),
            ("rust", "crates/tntmux-core/Cargo.toml"),
            ("rust", "patches/manifest.json"),
            ("rust", "third_party/crates/askama_derive-0.16.1/src/lib.rs"),
            ("rust", "Cargo.toml"),
            ("rust", "Cargo.lock"),
            ("rust", ".cargo/config.toml"),
            ("rust", "rust-toolchain.toml"),
            ("rust", "standalone.rs"),
            ("rust", "scripts/example.rs"),
        )
        for language, path in cases:
            with self.subTest(language=language, path=path):
                self.assertEqual(
                    only(language), codeql_select.select_for_paths([path])
                )

    def test_codeql_workflow_and_selector_changes_select_all_languages(self):
        for path in (
            ".github/workflows/codeql.yml",
            "scripts/ci/codeql_select.py",
            "./.github/workflows/codeql.yml",
            "./scripts/ci/codeql_select.py",
        ):
            with self.subTest(path=path):
                self.assertEqual(
                    ALL_TRUE, codeql_select.select_for_paths([path])
                )

    def test_multi_language_changes_and_overlapping_paths(self):
        self.assertEqual(
            only("actions", "python"),
            codeql_select.select_for_paths(
                [".github/workflows/ci.yml", "scripts/ci/lint.py"]
            ),
        )
        self.assertEqual(
            only("c_cpp", "rust"),
            codeql_select.select_for_paths(
                ["third_party/termlib", "Cargo.lock"]
            ),
        )
        self.assertEqual(
            only("c_cpp", "rust"),
            codeql_select.select_for_paths(["crates/tntmux-core/src/helper.c"]),
        )
        self.assertEqual(
            only("c_cpp", "python"),
            codeql_select.select_for_paths(["android/termlib/native/gen.py"]),
        )
        self.assertEqual(
            only("actions", "python"),
            codeql_select.select_for_paths([".github/actions/check/run.py"]),
        )

    def test_path_normalization_preserves_dot_directories(self):
        self.assertEqual(
            only("actions"),
            codeql_select.select_for_paths(["./.github/workflows/ci.yml"]),
        )
        self.assertEqual(
            only("rust"),
            codeql_select.select_for_paths(["./.cargo/config.toml"]),
        )


class CodeqlSelectGitTests(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        repo_dir = Path(temp.name) / "repo"
        repo_dir.mkdir()
        self.repo = Repo(repo_dir)

    def test_push_and_pull_request_diffs_select_only_affected_languages(self):
        base = self.repo.commit("README.md", "scripts/ci/old.py")
        py_commit = self.repo.commit("scripts/ci/new.py")
        selected, reason = codeql_select.select(
            "push", base, py_commit, root=self.repo.root
        )
        self.assertEqual(only("python"), selected)
        self.assertIn("1 changed path(s) on push", reason)

        docs_commit = self.repo.commit("docs/ci.md")
        selected, _ = codeql_select.select(
            "push", py_commit, docs_commit, root=self.repo.root
        )
        self.assertEqual(ALL_FALSE, selected)

        # Pull request diff uses merge-base, ignoring unrelated base branch commits.
        self.repo.git("checkout", "-qb", "feature", base)
        pr_head = self.repo.commit("Cargo.toml")
        self.repo.git("checkout", "-qb", "main_branch", base)
        main_tip = self.repo.commit(".github/workflows/ci.yml")
        selected, _ = codeql_select.select(
            "pull_request", main_tip, pr_head, root=self.repo.root
        )
        self.assertEqual(only("rust"), selected)

    def test_rename_and_delete_include_old_and_new_paths(self):
        base = self.repo.commit("scripts/ci/helper.py", "docs/note.txt")
        self.repo.git("mv", "scripts/ci/helper.py", "docs/helper.txt")
        self.repo.git("commit", "-qm", "rename away from python")
        renamed_away = self.repo.git("rev-parse", "HEAD")
        selected, _ = codeql_select.select(
            "push", base, renamed_away, root=self.repo.root
        )
        self.assertEqual(only("python"), selected)

        self.repo.git("mv", "docs/note.txt", "scripts/ci/note.py")
        self.repo.git("commit", "-qm", "rename into python")
        renamed_into = self.repo.git("rev-parse", "HEAD")
        selected, _ = codeql_select.select(
            "push", renamed_away, renamed_into, root=self.repo.root
        )
        self.assertEqual(only("python"), selected)

        self.repo.git("rm", "-q", "scripts/ci/note.py")
        self.repo.git("commit", "-qm", "delete python")
        deleted = self.repo.git("rev-parse", "HEAD")
        selected, _ = codeql_select.select(
            "push", renamed_into, deleted, root=self.repo.root
        )
        self.assertEqual(only("python"), selected)

    def test_schedule_dispatch_and_all_fail_closed(self):
        base = self.repo.commit("README.md")
        head = self.repo.commit("docs/ci.md")
        for event in (
            "schedule",
            "workflow_dispatch",
            "",
            "repository_dispatch",
        ):
            with self.subTest(event=event):
                selected, _ = codeql_select.select(
                    event, base, head, root=self.repo.root
                )
                self.assertEqual(ALL_TRUE, selected)
        selected, _ = codeql_select.select(
            "pull_request", base, head, force_all=True, root=self.repo.root
        )
        self.assertEqual(ALL_TRUE, selected)

    def test_missing_zero_or_broken_base_fails_closed(self):
        root_commit = self.repo.commit("README.md")
        # Initial push with zero base fails closed even on a root commit.
        selected, _ = codeql_select.select(
            "push", base_ref.ZERO, root_commit, root=self.repo.root
        )
        self.assertEqual(ALL_TRUE, selected)

        head = self.repo.commit("docs/ci.md")
        for bad_base in ("", base_ref.ZERO, "f" * 40):
            with self.subTest(base=bad_base):
                selected, _ = codeql_select.select(
                    "push", bad_base, head, root=self.repo.root
                )
                self.assertEqual(ALL_TRUE, selected)

        # Non-Git directory fails closed without crashing.
        with tempfile.TemporaryDirectory() as not_a_repo:
            selected, reason = codeql_select.select(
                "push", root_commit, head, root=Path(not_a_repo)
            )
            self.assertEqual(ALL_TRUE, selected)
            self.assertIn("git diff failed", reason)

    def test_truncated_rename_record_fails_closed(self):
        def fake_git(_root, *args):
            if args and args[0] == "diff":
                return b"R100\x00scripts/ci/old.py\x00"
            return b""

        with patch.object(codeql_select, "_git", side_effect=fake_git):
            selected, reason = codeql_select.select(
                "push", "a" * 40, "b" * 40, root=self.repo.root
            )
        self.assertEqual(ALL_TRUE, selected)
        self.assertIn("incomplete changed-path record", reason)

    def test_shallow_clone_missing_merge_base_fails_closed(self):
        base = self.repo.commit("README.md")
        self.repo.commit("docs/ci.md")
        head = self.repo.commit("docs/more.md")
        with tempfile.TemporaryDirectory() as temp:
            clone = Path(temp) / "shallow"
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
            selected, reason = codeql_select.select(
                "pull_request", base, head, root=clone
            )
            self.assertEqual(ALL_TRUE, selected)
            self.assertIn("git diff failed", reason)

    def test_cli_writes_github_output_and_summary(self):
        base = self.repo.commit("README.md")
        head = self.repo.commit("android/termlib/native/gl_damage.c")
        with tempfile.TemporaryDirectory() as temp:
            output_file = Path(temp) / "github_output"
            env = {
                "CODEQL_EVENT_NAME": "pull_request",
                "CODEQL_BASE_SHA": base,
                "CODEQL_HEAD_SHA": head,
                "GITHUB_OUTPUT": str(output_file),
            }
            stdout = io.StringIO()
            with patch.dict(os.environ, env, clear=False):
                with contextlib.redirect_stdout(stdout):
                    rc = codeql_select.main(["--root", str(self.repo.root)])
            self.assertEqual(0, rc)
            self.assertEqual(
                "actions=false\nc_cpp=true\npython=false\nrust=false\n",
                output_file.read_text(encoding="utf-8"),
            )
            self.assertIn("c_cpp=true", stdout.getvalue())
            self.assertIn("rust=false", stdout.getvalue())

            # Fail-closed command-line invocation exits 0 so all analyze jobs run.
            output_file.unlink()
            stdout = io.StringIO()
            fail_closed_env = {
                "CODEQL_EVENT_NAME": "schedule",
                "CODEQL_BASE_SHA": "",
                "CODEQL_HEAD_SHA": head,
                "GITHUB_OUTPUT": str(output_file),
            }
            with patch.dict(os.environ, fail_closed_env, clear=False):
                with contextlib.redirect_stdout(stdout):
                    rc = codeql_select.main(["--root", str(self.repo.root)])
            self.assertEqual(0, rc)
            self.assertEqual(
                "actions=true\nc_cpp=true\npython=true\nrust=true\n",
                output_file.read_text(encoding="utf-8"),
            )


class CodeqlWorkflowConsistencyTests(unittest.TestCase):
    def test_glob_matcher_semantics(self):
        self.assertTrue(matches_any_glob("foo.c", ["**/*.c"]))
        self.assertTrue(matches_any_glob("a/b/foo.c", ["**/*.c"]))
        self.assertFalse(matches_any_glob("foo.cpp", ["**/*.c"]))
        self.assertTrue(matches_any_glob("a/b", ["a/**/b"]))
        self.assertTrue(matches_any_glob("a/x/y/b", ["a/**/b"]))
        self.assertFalse(matches_any_glob("ab", ["a/**/b"]))
        self.assertFalse(
            matches_any_glob("third_party/termlib", ["third_party/termlib/**"])
        )
        self.assertTrue(
            matches_any_glob("third_party/termlib", ["third_party/termlib"])
        )
        self.assertFalse(
            matches_any_glob(
                "third_party/termlib.metadata.json", ["third_party/termlib"]
            )
        )

    def test_workflow_push_and_pull_request_paths_match_selector(self):
        text = WORKFLOW_PATH.read_text(encoding="utf-8")
        triggers = parse_trigger_paths(text)
        self.assertIn("push", triggers)
        self.assertIn("pull_request", triggers)
        self.assertTrue(triggers["push"])
        self.assertEqual(triggers["push"], triggers["pull_request"])
        globs = triggers["push"]

        representative = (
            ".github/workflows/ci.yml",
            ".github/workflows/codeql.yml",
            ".github/actions/helper/action.yml",
            "android/termlib/native/gl_damage.c",
            "android/termlib/native/CMakeLists.txt",
            "android/termlib/native/termlib-native.cmake",
            "android/termlib/host/CMakeLists.txt",
            "android/termlib/patches/0001-fix.patch",
            "android/termlib/CMakeLists.txt",
            "third_party/termlib",
            "third_party/termlib/src/vterm.c",
            "scripts/android/libvterm-compare.c",
            "root.c",
            "a/b/file.h",
            "a/b/file.cc",
            "a/b/file.cpp",
            "a/b/file.hpp",
            "a/b/file.cxx",
            "a/b/file.hh",
            "tool.py",
            "scripts/ci/codeql_select.py",
            "crates/tntmux-core/src/lib.rs",
            "crates/tntmux-core/Cargo.toml",
            "patches/manifest.json",
            "third_party/crates/askama_derive-0.16.1/src/lib.rs",
            "Cargo.toml",
            "Cargo.lock",
            ".cargo/config.toml",
            "rust-toolchain.toml",
            "root.rs",
            "scripts/example.rs",
        )
        for path in representative:
            with self.subTest(path=path):
                selected = codeql_select.select_for_paths([path])
                self.assertTrue(
                    any(selected.values()),
                    f"{path} was not classified as any CodeQL language",
                )
                self.assertTrue(
                    matches_any_glob(path, globs),
                    f"{path} is classified by codeql_select.py but missed by codeql.yml paths",
                )

        # Every glob in codeql.yml matches at least one representative path.
        for glob in globs:
            with self.subTest(glob=glob):
                matcher = glob_to_regex(glob)
                self.assertTrue(
                    any(matcher.match(path) for path in representative),
                    f"codeql.yml glob {glob!r} matches no representative path",
                )

        # Tracked files selected by codeql_select.py match codeql.yml paths exactly.
        tracked = subprocess.check_output(
            ["git", "ls-files"], cwd=ROOT, text=True
        ).splitlines()
        selected_tracked = [
            path
            for path in tracked
            if any(codeql_select.select_for_paths([path]).values())
        ]
        workflow_tracked = [
            path for path in tracked if matches_any_glob(path, globs)
        ]
        self.assertEqual(selected_tracked, workflow_tracked)

        # Docs and Kotlin files skip the workflow entirely.
        for skipped in (
            "README.md",
            "docs/ci.md",
            "android/app/src/main/kotlin/com/tntmux/AppNavigation.kt",
            "android/termlib/src/main/kotlin/com/tntmux/terminal/api/TerminalScreenView.kt",
        ):
            with self.subTest(skipped=skipped):
                self.assertFalse(matches_any_glob(skipped, globs))

    def test_workflow_jobs_wire_all_selector_outputs(self):
        text = WORKFLOW_PATH.read_text(encoding="utf-8")
        self.assertIn(
            "group: codeql-${{ github.event_name == 'pull_request' && github.ref || github.run_id }}",
            text,
        )
        jobs = workflow_jobs(text)
        self.assertIn("select", jobs)
        self.assertNotIn("security-events:", jobs["select"])
        self.assertNotIn("actions: read", jobs["select"])
        for language in codeql_select.LANGUAGES:
            with self.subTest(language=language):
                self.assertIn(
                    f"{language}: ${{{{ steps.select.outputs.{language} }}}}",
                    jobs["select"],
                )
                job_id = f"analyze_{language}"
                self.assertIn(job_id, jobs)
                self.assertIn(
                    f"if: needs.select.outputs.{language} == 'true'",
                    jobs[job_id],
                )
                self.assertIn("actions: read", jobs[job_id])
                self.assertIn("contents: read", jobs[job_id])
                self.assertIn("security-events: write", jobs[job_id])
        self.assertIn("CODEQL_EVENT_NAME:", jobs["select"])
        self.assertIn("CODEQL_BASE_SHA:", jobs["select"])
        self.assertIn("CODEQL_HEAD_SHA:", jobs["select"])
        self.assertIn(
            "run: python3 scripts/ci/codeql_select.py", jobs["select"]
        )

    def test_selector_parses_for_macos_python_3_9(self):
        for path in (SCRIPT_PATH, Path(__file__).resolve()):
            with self.subTest(path=path.name):
                ast.parse(
                    path.read_text(encoding="utf-8"),
                    filename=str(path),
                    feature_version=(3, 9),
                )


if __name__ == "__main__":
    unittest.main()
