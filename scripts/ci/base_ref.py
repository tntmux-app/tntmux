#!/usr/bin/env python3
"""The base a CI run compares against, including in a fresh history, whose first commit has no parent.

A first push to a branch has an all-zero `before` (ci.yml's base on a push), which names no commit. `resolve`
reads it only for HEAD, when HEAD really has no parent: in a complete history, not a shallow clone (whose oldest
commit only looks parentless) or one with replace refs. There is then no earlier commit to compare with: every
path and every line counts as changed (the diff starts from the empty tree), and the base is HEAD itself.
Anything else that doesn't name a commit fails where it's used, including an all-zero base on a
commit that has a parent: a history that lost its base must never pass as a fresh one.
"""

from collections import namedtuple
from pathlib import Path
import subprocess

ROOT = Path(__file__).resolve().parents[2]
ZERO = "0" * 40
# `git hash-object -t tree /dev/null`: what a first commit's changes are diffed from.
EMPTY_TREE = "4b825dc642cb6eb9a060e54bf8d69288fbee4904"

# diff_start: where the change is diffed from; commit: the base commit; fresh: whether HEAD is a root with nothing
# before it.
Base = namedtuple("Base", "diff_start commit fresh")


# Replace refs and grafts must not hide a parent.
GIT = ["git", "--no-replace-objects"]


def _commit(ref, root):
    """The commit [ref] names, or None."""
    found = subprocess.run(
        [*GIT, "rev-parse", "--verify", "--quiet", ref + "^{commit}"],
        cwd=root,
        capture_output=True,
        text=True,
    )
    return found.stdout.strip() if found.returncode == 0 else None


def _root_head(root):
    """HEAD's commit if it has no parent in a complete history, or None."""
    head = _commit("HEAD", root)
    shallow = subprocess.check_output(
        [*GIT, "rev-parse", "--is-shallow-repository"], cwd=root, text=True
    )
    if head is None or shallow.strip() != "false":
        return None
    parents = subprocess.check_output(
        [*GIT, "rev-list", "--parents", "-n", "1", head], cwd=root, text=True
    )
    return head if len(parents.split()) == 1 else None


def resolve(raw, root=None):
    root = ROOT if root is None else root
    if raw == ZERO:
        head = _root_head(root)
        if head is None:
            raise ValueError(
                "an all-zero base names no commit, and HEAD has a parent or a shallow history: "
                "its base is unknown"
            )
        return Base(EMPTY_TREE, head, True)
    # Everything else is checked where it's used, as before: a ref that names no commit fails there.
    return Base(raw, raw, False)
