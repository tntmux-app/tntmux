#!/usr/bin/env python3
"""Pre-push gate: what PR CI would reject, in about a minute.

Usage:
  scripts/dev/check.py [base]        (base defaults to origin/main)

Runs:
  1. scripts/check-repo-policy.py
  2. scripts/ci's fixtures, selected for the change as CI selects them
  3. Kotlin, Python, shell, and Markdown formatting when those sources or formatter inputs change
  4. shellcheck on changed shell scripts (skipped if not installed)
  5. zizmor when workflows change (skipped off Linux x86-64)
  6. Vale when prose changes (scripts/ci/lint.py prose)
  7. ast-grep when code changes (scripts/ci/lint.py code)
  8. rustfmt (cargo fmt --all --check) and clippy (scripts/ci/lint.py clippy)
  9. lychee over every Markdown link (scripts/ci/lint.py links)
 10. commit message checks (scripts/ci/lint.py descriptions)
 11. scripts/dev/changed-coverage.py when app sources change

Prints "check.py: OK" only when every step passes; a failed step prints its
output tail. Compatible with Python 3.9+ (macOS system Python).
"""

import fnmatch
import os
from pathlib import Path
import platform
import shutil
import subprocess
import sys

ROOT = Path(__file__).resolve().parents[2]
LINUX_X86_64 = platform.system() == "Linux" and platform.machine() == "x86_64"

KOTLIN_FORMAT_PATTERNS = (
    "*.kt",
    "*.kts",
    ".editorconfig",
    "gradle.properties",
    "*gradle.lockfile",
    "gradle/verification-metadata.xml",
    "android/gradle/libs.versions.toml",
    "android/gradlew",
    "android/gradlew.bat",
    "android/gradle/wrapper/*",
    "scripts/android/GradleWrapper.java",
    "scripts/ci/kotlin_format.py",
    "scripts/ci/package_cycles.py",
    "scripts/ci/policy.py",
)

PYTHON_FORMAT_PATTERNS = (
    "*.py",
    "ruff.toml",
    ".ruff.toml",
    "*/ruff.toml",
    "*/.ruff.toml",
    "scripts/ci/lint.py",
    "scripts/toolchain/pins.py",
)

SHELL_FORMAT_PATTERNS = (
    "*.sh",
    ".githooks/*",
    "scripts/ci/lint.py",
    "scripts/toolchain/pins.py",
)

MARKDOWN_FORMAT_PATTERNS = (
    "*.md",
    "dprint.json",
    ".dprint.json",
    "dprint.jsonc",
    ".dprint.jsonc",
    "*/dprint.json",
    "*/.dprint.json",
    "*/dprint.jsonc",
    "*/.dprint.jsonc",
    "scripts/ci/lint.py",
    "scripts/toolchain/pins.py",
)

WORKFLOW_SECURITY_PATTERNS = (
    ".github/workflows/*",
    "*/.github/workflows/*",
    "scripts/ci/check-workflows.sh",
    "scripts/toolchain/pins.py",
)

PROSE_PATTERNS = (
    "*.md",
    "*.c",
    "*.java",
    "*.kt",
    "*.kts",
    "*.py",
    "*.rs",
    ".vale.ini",
    ".vale/*",
    "scripts/ci/lint.py",
    "scripts/toolchain/pins.py",
)

CODE_PATTERNS = (
    "*.kt",
    "*.kts",
    "*.rs",
    "*.py",
    "*.sh",
    "*.yml",
    "*.yaml",
    ".githooks/*",
    "sgconfig.yml",
    "lint/ast-grep/*",
    "scripts/ci/lint.py",
    "scripts/ci/ast_grep_report.py",
    "scripts/toolchain/pins.py",
)

RUSTFMT_PATTERNS = (
    "*.rs",
    "rustfmt.toml",
    ".rustfmt.toml",
    "*/rustfmt.toml",
    "*/.rustfmt.toml",
    "Cargo.toml",
    "*/Cargo.toml",
    "rust-toolchain.toml",
)

CLIPPY_PATTERNS = (
    "*.rs",
    "Cargo.toml",
    "*/Cargo.toml",
    "Cargo.lock",
    "rust-toolchain.toml",
    ".cargo/*",
    "patches/*",
    "third_party/crates/*",
    "clippy.toml",
    "scripts/ci/clippy_report.py",
    "scripts/ci/lint.py",
)

COVERAGE_EXCLUDE_PREFIXES = (
    "android/ffi/src/",
    "android/core/testing/src/",
    "android/termlib/src/",
    "android/build-logic/src/",
)


def matches_any(paths, patterns):
    """Returns whether any path matches any shell-style glob pattern."""
    return any(
        fnmatch.fnmatch(path, pattern) for path in paths for pattern in patterns
    )


def changed_paths(base):
    """Returns tracked changes since merge-base with base plus untracked files."""
    merge_base = subprocess.check_output(
        ["git", "merge-base", base, "HEAD"], cwd=ROOT, text=True
    ).strip()
    diff = subprocess.check_output(
        [
            "git",
            "-c",
            "core.quotePath=false",
            "diff",
            "--name-only",
            merge_base,
        ],
        cwd=ROOT,
        text=True,
    ).splitlines()
    untracked = subprocess.check_output(
        [
            "git",
            "-c",
            "core.quotePath=false",
            "ls-files",
            "--others",
            "--exclude-standard",
        ],
        cwd=ROOT,
        text=True,
    ).splitlines()
    return sorted(set(diff) | set(untracked))


def print_tail(text, lines=40):
    """Prints the last N lines of combined command output."""
    tail = text.splitlines()[-lines:]
    if tail:
        print("\n".join(tail))


def run_step(name, cmd, failed, env=None):
    """Runs one gate step, appending its name to failed on nonzero exit."""
    result = subprocess.run(
        cmd,
        cwd=ROOT,
        env=env,
        stdout=subprocess.PIPE,
        stderr=subprocess.STDOUT,
        text=True,
        encoding="utf-8",
        errors="replace",
    )
    if result.returncode != 0:
        failed.append(name)
        print(f"== {name} failed")
        print_tail(result.stdout)
        return False
    return True


def run_lint(check_name, base, failed):
    """Runs scripts/ci/lint.py; exit code 3 reports a skipped check."""
    result = subprocess.run(
        ["scripts/ci/lint.py", check_name, base],
        cwd=ROOT,
        stdout=subprocess.PIPE,
        stderr=subprocess.STDOUT,
        text=True,
        encoding="utf-8",
        errors="replace",
    )
    if result.returncode == 0:
        return
    if result.returncode == 3:
        lines = result.stdout.splitlines()
        reason = lines[-1] if lines else "missing tool"
        print(f"== {check_name} skipped: {reason}")
        return
    failed.append(check_name)
    print(f"== {check_name} failed")
    print_tail(result.stdout)


def app_kotlin_source(path):
    """Returns whether path is an app main Kotlin file covered by changed-coverage."""
    if path.startswith(COVERAGE_EXCLUDE_PREFIXES):
        return False
    if not (path.startswith("android/") and path.endswith(".kt")):
        return False
    return "/src/main/kotlin/" in path


def main(argv=None):
    args = sys.argv[1:] if argv is None else argv
    if args and args[0] in ("-h", "--help"):
        print(__doc__.strip())
        return 0
    if len(args) > 1:
        print(__doc__.strip(), file=sys.stderr)
        return 2
    base = args[0] if args else "origin/main"
    os.chdir(ROOT)
    changed = changed_paths(base)
    failed = []

    policy_env = dict(os.environ, TNTMUX_PACKAGE_BASE_REF=base)
    if not run_step(
        "policy", ["scripts/check-repo-policy.py"], failed, env=policy_env
    ):
        return 1

    run_step(
        "fixtures",
        [sys.executable, "scripts/ci/fixtures.py", "--changed", *changed],
        failed,
    )

    if matches_any(changed, KOTLIN_FORMAT_PATTERNS):
        run_step(
            "kotlin-format",
            [sys.executable, "scripts/ci/kotlin_format.py"],
            failed,
        )

    if matches_any(changed, PYTHON_FORMAT_PATTERNS):
        run_lint("python-format", base, failed)

    if matches_any(changed, SHELL_FORMAT_PATTERNS):
        run_lint("shell-format", base, failed)

    if matches_any(changed, MARKDOWN_FORMAT_PATTERNS):
        run_lint("markdown-format", base, failed)

    shells = [
        path
        for path in changed
        if path.endswith(".sh") and (ROOT / path).is_file()
    ]
    if shells:
        if shutil.which("shellcheck"):
            run_step("shellcheck", ["shellcheck", "-x", *shells], failed)
        else:
            print("== shellcheck skipped: not installed (CI runs it)")

    if matches_any(changed, WORKFLOW_SECURITY_PATTERNS):
        if LINUX_X86_64:
            run_step(
                "workflow-security", ["scripts/ci/check-workflows.sh"], failed
            )
        else:
            print(
                "== workflow-security skipped: zizmor is pinned for Linux x86-64 only (CI runs it)"
            )

    if matches_any(changed, PROSE_PATTERNS):
        run_lint("prose", base, failed)

    if matches_any(changed, CODE_PATTERNS):
        run_lint("code", base, failed)

    if matches_any(changed, RUSTFMT_PATTERNS):
        run_step("rustfmt", ["cargo", "fmt", "--all", "--check"], failed)

    if matches_any(changed, CLIPPY_PATTERNS):
        run_lint("clippy", base, failed)

    run_lint("links", base, failed)
    run_lint("descriptions", base, failed)

    if any(app_kotlin_source(path) for path in changed):
        run_step(
            "changed-coverage",
            [
                sys.executable,
                "scripts/dev/changed-coverage.py",
                "--base",
                base,
            ],
            failed,
        )

    if not failed:
        print("check.py: OK")
        return 0
    print(f"check.py: FAILED: {' '.join(failed)}")
    return 1


if __name__ == "__main__":
    raise SystemExit(main())
