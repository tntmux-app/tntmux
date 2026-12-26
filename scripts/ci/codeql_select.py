#!/usr/bin/env python3
"""Select which CodeQL language jobs run for a change.

Reads Git diffs on pull requests and pushes to pick only the affected CodeQL
languages (`actions`, `c_cpp`, `python`, and `rust`). Fails closed by selecting
all four languages on scheduled runs, manual dispatches, missing or zero base
commits, and Git errors.
"""

import argparse
import os
from pathlib import Path
import subprocess
import sys

HERE = Path(__file__).resolve().parent
if str(HERE) not in sys.path:
    sys.path.insert(0, str(HERE))

import base_ref  # noqa: E402

LANGUAGES = ("actions", "c_cpp", "python", "rust")

ALL_LANGUAGES_PATHS = frozenset(
    (
        ".github/workflows/codeql.yml",
        "scripts/ci/codeql_select.py",
    )
)

ACTIONS_PREFIXES = (
    ".github/workflows/",
    ".github/actions/",
)
C_CPP_PREFIXES = (
    "android/termlib/native/",
    "android/termlib/host/",
    "android/termlib/patches/",
    "third_party/termlib/",
)
C_CPP_EXACT = frozenset(
    (
        "third_party/termlib",
        "android/termlib/CMakeLists.txt",
    )
)
C_CPP_EXTENSIONS = (".c", ".h", ".cc", ".cpp", ".hpp", ".cxx", ".hh")
PYTHON_EXTENSIONS = (".py",)
RUST_PREFIXES = (
    "crates/",
    "patches/",
    "third_party/crates/",
    ".cargo/",
)
RUST_EXACT = frozenset(
    (
        "Cargo.toml",
        "Cargo.lock",
        "rust-toolchain.toml",
    )
)
RUST_EXTENSIONS = (".rs",)


def all_languages():
    """Returns a selection mapping with every language turned on."""
    return dict.fromkeys(LANGUAGES, True)


def normalize_path(path):
    """Normalizes a repository-relative path to POSIX separators."""
    normalized = path.replace("\\", "/")
    while normalized.startswith("./"):
        normalized = normalized[2:]
    return normalized


def languages_for_path(path):
    """Returns the set of CodeQL languages affected by one path."""
    normalized = normalize_path(path)
    if normalized in ALL_LANGUAGES_PATHS:
        return set(LANGUAGES)
    matched = set()
    if normalized.startswith(ACTIONS_PREFIXES):
        matched.add("actions")
    if (
        normalized in C_CPP_EXACT
        or normalized.startswith(C_CPP_PREFIXES)
        or normalized.endswith(C_CPP_EXTENSIONS)
    ):
        matched.add("c_cpp")
    if normalized.endswith(PYTHON_EXTENSIONS):
        matched.add("python")
    if (
        normalized in RUST_EXACT
        or normalized.startswith(RUST_PREFIXES)
        or normalized.endswith(RUST_EXTENSIONS)
    ):
        matched.add("rust")
    return matched


def select_for_paths(paths):
    """Maps an iterable of paths to per-language boolean flags."""
    selected = dict.fromkeys(LANGUAGES, False)
    for path in paths:
        for language in languages_for_path(path):
            selected[language] = True
    return selected


def _git(root, *args):
    proc = subprocess.run(
        [*base_ref.GIT, *args],
        cwd=root,
        stdout=subprocess.PIPE,
        stderr=subprocess.PIPE,
        check=True,
    )
    return proc.stdout


def changed_paths(base, head="HEAD", pull_request=True, root=None):
    """Returns sorted changed paths between base and head in a Git checkout."""
    repo_root = base_ref.ROOT if root is None else Path(root)
    _git(repo_root, "cat-file", "-e", f"{base}^{{commit}}")
    _git(repo_root, "cat-file", "-e", f"{head}^{{commit}}")
    if pull_request:
        start = _git(repo_root, "merge-base", base, head).decode().strip()
        if not start:
            raise ValueError("git merge-base returned an empty commit")
    else:
        start = base
    raw = _git(
        repo_root,
        "diff",
        "--name-status",
        "-z",
        "--find-renames",
        start,
        head,
    ).decode("utf-8", errors="replace")
    if not raw:
        return []
    parts = raw.split("\0")
    paths = []
    while parts and parts[0]:
        status = parts.pop(0)
        count = 2 if status.startswith(("R", "C")) else 1
        if len(parts) < count or any(not p for p in parts[:count]):
            raise ValueError("incomplete changed-path record")
        paths.extend(parts[:count])
        del parts[:count]
    return sorted(set(paths))


def select(event, base, head="HEAD", force_all=False, root=None):
    """Selects CodeQL languages and returns `(selection, reason)`."""
    if force_all:
        return all_languages(), "all languages requested"
    event = (event or "").strip()
    if event not in ("push", "pull_request"):
        label = event or "<unset>"
        return all_languages(), f"event {label} scans all languages"
    base = (base or "").strip()
    if not base or base == base_ref.ZERO:
        return (
            all_languages(),
            "missing or zero base commit; scanning all languages",
        )
    head = (head or "").strip() or "HEAD"
    try:
        paths = changed_paths(
            base,
            head=head,
            pull_request=(event == "pull_request"),
            root=root,
        )
    except (OSError, ValueError, subprocess.CalledProcessError) as error:
        return (
            all_languages(),
            f"git diff failed ({error}); scanning all languages",
        )
    return select_for_paths(paths), f"{len(paths)} changed path(s) on {event}"


def write_github_output(selected, output_path):
    """Appends language selection flags to a GitHub Actions output file."""
    with Path(output_path).open("a", encoding="utf-8") as stream:
        for language in LANGUAGES:
            value = "true" if selected[language] else "false"
            stream.write(f"{language}={value}\n")


def format_summary(selected, reason):
    """Formats a single-line human-readable selection summary."""
    flags = " ".join(
        f"{language}={'true' if selected[language] else 'false'}"
        for language in LANGUAGES
    )
    return f"CodeQL selection ({reason}): {flags}"


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument(
        "--event",
        default=os.environ.get("CODEQL_EVENT_NAME")
        or os.environ.get("GITHUB_EVENT_NAME")
        or "",
        help="GitHub Actions event name",
    )
    parser.add_argument(
        "--base",
        default=os.environ.get("CODEQL_BASE_SHA")
        or os.environ.get("TNTMUX_CI_BASE")
        or "",
        help="base commit SHA for push or pull_request diffs",
    )
    parser.add_argument(
        "--head",
        default=os.environ.get("CODEQL_HEAD_SHA")
        or os.environ.get("GITHUB_SHA")
        or "HEAD",
        help="head commit SHA for push or pull_request diffs",
    )
    parser.add_argument(
        "--all",
        action="store_true",
        help="select every language without running git diff",
    )
    parser.add_argument(
        "--github-output",
        default=os.environ.get("GITHUB_OUTPUT") or "",
        help="path to write GitHub Actions step outputs",
    )
    parser.add_argument(
        "--root",
        type=Path,
        default=None,
        help="repository root for Git commands",
    )
    args = parser.parse_args(argv)
    selected, reason = select(
        event=args.event,
        base=args.base,
        head=args.head,
        force_all=args.all,
        root=args.root,
    )
    print(format_summary(selected, reason))
    if args.github_output:
        write_github_output(selected, args.github_output)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
