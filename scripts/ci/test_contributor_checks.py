"""Check that Git routes the governed files and checks the commit it pushes."""

from pathlib import Path
import os
import re
import shutil
import subprocess
import sys
import tempfile
import unittest


ROOT = Path(__file__).resolve().parents[2]
MAINTAINERS = "@tntmux-app/maintainers"


def git(cwd, *args, check=True, env=None, stdin=None):
    return subprocess.run(
        [
            "git",
            "-c",
            "user.name=Contributor",
            "-c",
            "user.email=test@example.org",
            "-c",
            "commit.gpgSign=false",
            *args,
        ],
        cwd=cwd,
        env=env,
        capture_output=True,
        check=check,
        text=True,
        input=stdin,
        timeout=15,
    )


def maintainer_violations(codeowners, paths):
    with tempfile.TemporaryDirectory() as scratch:
        root = Path(scratch)
        git(root, "init", "-q", "--template=")
        owners_by_path = {}
        for line in codeowners.splitlines():
            fields = re.split(r"\s+#", line.lstrip(), maxsplit=1)[0].split()
            if not fields:
                continue
            pattern, *owners = fields
            if pattern.startswith(("#", "!", r"\#")) or re.search(
                r"\[.+\]", pattern
            ):
                continue
            # Match one rule at a time so a directory rule never hides a later file rule.
            (root / ".gitignore").write_text(pattern + "\n")
            matches = git(
                root,
                "-c",
                "core.ignoreCase=false",
                "-c",
                f"core.excludesFile={os.devnull}",
                "check-ignore",
                "-z",
                "--stdin",
                check=False,
                stdin="\0".join(paths) + "\0",
            )
            if matches.returncode != 1:
                matches.check_returncode()
            for path in matches.stdout.split("\0"):
                if path:
                    owners_by_path[path] = owners
        return [
            path
            for path in paths
            if MAINTAINERS not in owners_by_path.get(path, ())
        ]


class ContributorChecksTest(unittest.TestCase):
    def test_maintainers_own_the_supply_chain_checks(self):
        paths = [
            "scripts/check-repo-policy.py",
            "scripts/ci/check-workflows.sh",
            "scripts/ci/codeql_select.py",
            "scripts/ci/lint.py",
            ".vale.ini",
            ".vale/styles/TNTmux/Todo.yml",
            "sgconfig.yml",
            "lint/ast-grep/rules/kotlin-ignore.yml",
            "scripts/ci/ast_grep_report.py",
            "clippy.toml",
            "rustfmt.toml",
            "ruff.toml",
            "dprint.json",
            "scripts/ci/clippy_report.py",
            "lychee.toml",
            "scripts/ci/dependency_audit.py",
            "android/app/proguard-rules.pro",
            "android/app/r8-unused.pro",
            "android/app/r8-unused-baseline.txt",
            "scripts/android/run-r8-unused.sh",
            "scripts/ci/r8_unused.py",
            "android/build-logic/src/main/java/com/tntmux/buildlogic/ModuleLayersPlugin.java",
            "android/build-logic/src/main/java/com/tntmux/buildlogic/ModuleConventions.java",
            "android/build-logic/src/main/java/com/tntmux/buildlogic/RustLibraryPlugin.java",
            "android/build-logic/src/main/java/com/tntmux/buildlogic/BindingConsumersPlugin.java",
            "android/build-logic/src/main/java/com/tntmux/buildlogic/CoveragePlugin.java",
            "android/build-logic/build.gradle.kts",
            "android/build-logic/settings.gradle.kts",
            "android/build.gradle.kts",
            "android/gradle.properties",
            "android/settings.gradle.kts",
            "android/app/build.gradle.kts",
            "android/ffi/build.gradle.kts",
            "android/ffi/rust-library.properties",
            "android/termlib/build.gradle.kts",
            "android/termlib/native/CMakeLists.txt",
            "android/termlib/native/termlib-native.cmake",
            "android/termlib/host/CMakeLists.txt",
            "version.properties",
            "docs/releasing.md",
            "scripts/android/build-apk.py",
            "scripts/android/draft-release.py",
            "scripts/android/sign-release.py",
            "scripts/android/upload-sentry-symbols.py",
            "scripts/android/version.sh",
            "scripts/ci/third_party_notices.py",
            "scripts/ci/unsafe_policy.py",
            "scripts/ci/module_packages.py",
            "scripts/ci/package_cycles.py",
            "scripts/ci/package-cycle-allowance.json",
            "scripts/ci/terminal-package-cycle-allowance.json",
            "scripts/ci/binding_consumers.py",
            "scripts/ci/ui_strings.py",
            "scripts/ci/fixtures.py",
            "scripts/ci/kotlin_format.py",
            "scripts/ci/source_patches.py",
            "scripts/ci/patch_series.py",
            "scripts/ci/termlib_sources.py",
            "scripts/ci/termlib_queue.py",
            "scripts/ci/policy.py",
            "scripts/ci/coverage-exclusions.json",
            "scripts/ci/coverage-floors.json",
            "scripts/ci/android_sources.py",
            "scripts/ci/rust_coverage.py",
            "scripts/ci/coverage_gate.py",
            "scripts/toolchain/pins.py",
            "scripts/android/GradleWrapper.java",
            "android/gradlew",
            "android/gradlew.bat",
            "android/gradle/wrapper/gradle-wrapper.properties",
        ]
        for path in paths:
            with self.subTest(path=path):
                self.assertTrue((ROOT / path).is_file())
        self.assertEqual(
            [],
            maintainer_violations(
                (ROOT / ".github/CODEOWNERS").read_text(), paths
            ),
        )

    def test_maintainers_own_the_linters_configuration_files_that_dont_exist_yet(
        self,
    ):
        # Clippy, rustfmt, and Ruff read a directory's own configuration in place of the root's. lychee reads a .lycheeignore too.
        paths = [
            "crates/tntmux-core/clippy.toml",
            "crates/tntmux-core/.clippy.toml",
            ".clippy.toml",
            "crates/tntmux-core/rustfmt.toml",
            "crates/tntmux-core/.rustfmt.toml",
            ".rustfmt.toml",
            "scripts/ruff.toml",
            "scripts/.ruff.toml",
            ".ruff.toml",
            "docs/dprint.json",
            "docs/.dprint.json",
            ".dprint.json",
            "dprint.jsonc",
            ".dprint.jsonc",
            ".lycheeignore",
        ]
        self.assertEqual(
            [],
            maintainer_violations(
                (ROOT / ".github/CODEOWNERS").read_text(), paths
            ),
        )

    def test_later_file_rule_overrides_the_maintainers_directory_rule(self):
        pin = "android/gradle/wrapper/gradle-wrapper.properties"
        sibling = "android/gradle/wrapper/gradle-wrapper.jar"
        codeowners = f"/android/gradle/ {MAINTAINERS}\n/{pin} @other/team\n"
        self.assertEqual(
            [pin], maintainer_violations(codeowners, [pin, sibling])
        )

    def test_later_ownerless_rule_removes_maintainers(self):
        pin = "android/gradle/wrapper/gradle-wrapper.properties"
        codeowners = f"/android/gradle/ {MAINTAINERS}\n/{pin} # {MAINTAINERS} is no longer assigned\n"
        self.assertEqual([pin], maintainer_violations(codeowners, [pin]))

    def test_push_checks_the_supplied_commit_once_and_skips_deletions(self):
        with tempfile.TemporaryDirectory() as scratch:
            root = Path(scratch)
            work = root / "work"
            git(root, "init", "-q", "-b", "main", str(work))
            git(root, "init", "-q", "--bare", "remote")
            (work / ".githooks").mkdir()
            shutil.copy2(
                ROOT / ".githooks/pre-push", work / ".githooks/pre-push"
            )
            check = work / "scripts/dev/check.py"
            check.parent.mkdir(parents=True)
            check.write_text('#!/bin/sh\ngit rev-parse HEAD >> "$CHECKED"\n')
            check.chmod(0o755)
            git(work, "add", ".")
            git(work, "commit", "-qm", "main")
            git(work, "config", "core.hooksPath", ".githooks")
            git(work, "switch", "-qc", "topic")
            git(work, "commit", "--allow-empty", "-qm", "topic")
            topic = git(work, "rev-parse", "HEAD").stdout.strip()
            git(work, "switch", "-q", "main")
            remote = str(root / "remote")
            record = root / "checked"
            env = dict(os.environ, CHECKED=str(record))
            for refs in (["topic"], ["main", "topic"]):
                failure = git(work, "push", remote, *refs, env=env, check=False)
                self.assertNotEqual(0, failure.returncode)
                self.assertIn("topic", failure.stderr)
                self.assertFalse(record.exists())
                self.assertEqual("", git(work, "ls-remote", remote).stdout)
            git(work, "switch", "-q", "topic")
            git(
                work,
                "push",
                remote,
                "topic",
                "HEAD:refs/heads/another",
                env=env,
            )
            self.assertEqual([topic], record.read_text().splitlines())
            (work / "changes").touch()
            dirty = git(
                work,
                "push",
                remote,
                "HEAD:refs/heads/dirty",
                check=False,
                env=env,
            )
            self.assertNotEqual(0, dirty.returncode)
            self.assertIn("commit or stash", dirty.stderr)
            git(work, "push", remote, ":another", env=env)
            self.assertEqual([topic], record.read_text().splitlines())

    def test_runnable_dev_scripts_print_usage_on_help(self):
        scripts = [
            "scripts/dev/changed-coverage.py",
            "scripts/dev/check-binding-fixture.py",
            "scripts/dev/check-dependency-analysis-fixture.py",
            "scripts/dev/check.py",
            "scripts/dev/cleanup.py",
            "scripts/dev/coverage-map.sh",
            "scripts/dev/profile-report.py",
            "scripts/dev/test.py",
            "scripts/dev/worktree.sh",
        ]
        for script in scripts:
            for flag in ("-h", "--help"):
                with self.subTest(script=script, flag=flag):
                    path = ROOT / script
                    cmd = (
                        [sys.executable, str(path), flag]
                        if script.endswith(".py")
                        else ["bash", str(path), flag]
                    )
                    result = subprocess.run(
                        cmd,
                        cwd=ROOT,
                        capture_output=True,
                        text=True,
                        timeout=5,
                        check=False,
                    )
                    self.assertEqual(0, result.returncode, result.stderr)
                    self.assertTrue(
                        result.stdout.strip(),
                        f"{script} {flag} printed no usage",
                    )
