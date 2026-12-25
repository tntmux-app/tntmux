#!/usr/bin/env python3
"""termlib's patches as a queue of commits, so an upgrade is a rebase with three-way merges, not hand-applied diffs.

    termlib-queue.py import DIR                  scratch clone of the pinned termlib at DIR, one commit per patch
    termlib-queue.py rebase DIR SHA [--measure] rebase those commits onto SHA, a full commit id
    termlib-queue.py export DIR [--pin]         rewrite android/termlib/patches/ from DIR's commits; --pin also moves
                                                the submodule to DIR's base

Import creates a local patch-queue branch with one commit per mail in android/termlib/patches/series.
Edit commits there with Git, then export the new series. The apply command is an alias for import.

`rebase` stops at a conflict for you to resolve in DIR (then `git -C DIR rebase --continue`, and `export`). With
`--measure` it resolves each conflicting region to upstream's side instead, keeping the patches' clean hunks, and prints
each patch's conflicting regions: a comparison of patch sets over the same upstream change, not a usable result. Measure
in a DIR of its own; `export` refuses a measured one.

`apply` starts from the commit the superproject records for the submodule, not what is checked out there.

The target is a full 40-character commit ID, never a tag or branch (docs/practices/dependencies.md), and must already be in the submodule's
object store (fetch it there first). Nothing is pushed anywhere, and the scratch clone is a local one.
"""

from __future__ import annotations

import argparse
import os
import re
import subprocess
import sys
import tempfile
from pathlib import Path

import patch_series
import termlib_sources

ROOT = Path(__file__).resolve().parents[2]
SUBMODULE = ROOT / "third_party/termlib"
PATCHES = ROOT / "android/termlib/patches"

QUEUE_BRANCH = "patch-queue/termlib"
SHA = re.compile(r"[0-9a-f]{40}")
IDENTITY = [
    "-c",
    f"user.name={patch_series.AUTHOR_NAME}",
    "-c",
    f"user.email={patch_series.AUTHOR_EMAIL}",
    "-c",
    "commit.gpgsign=false",
]
# No editor ever opens (a user's GIT_EDITOR would otherwise hang a captured `rebase --continue`).
ENV = {**os.environ, "GIT_EDITOR": "true"}


def git(
    repo: Path, *args: str, check: bool = True
) -> subprocess.CompletedProcess:
    return subprocess.run(
        ["git", "-C", str(repo), *IDENTITY, *args],
        check=check,
        text=True,
        capture_output=True,
        env=ENV,
        timeout=60,
    )


def pinned(submodule: Path) -> str:
    """The commit the superproject records for the submodule (its gitlink), not whatever is checked out there."""
    if submodule == SUBMODULE:
        entry = subprocess.run(
            [
                "git",
                "-C",
                str(ROOT),
                "ls-files",
                "-s",
                "--",
                "third_party/termlib",
            ],
            check=True,
            text=True,
            capture_output=True,
        ).stdout.split()
        if entry and entry[0] == "160000":
            return entry[1]
    return git(submodule, "rev-parse", "HEAD").stdout.strip()


def apply(
    scratch: Path, submodule: Path = SUBMODULE, patches: Path = PATCHES
) -> None:
    pin = pinned(submodule)
    if scratch.exists():
        raise SystemExit(f"{scratch} exists; pass a new directory")
    subprocess.run(
        [
            "git",
            "clone",
            "-q",
            "--no-checkout",
            "--shared",
            str(submodule),
            str(scratch),
        ],
        check=True,
        timeout=60,
    )
    # The importer and exporter use upstream bytes on every platform.
    git(scratch, "config", "core.autocrlf", "false")
    git(scratch, "checkout", "-q", "-b", QUEUE_BRANCH, pin)
    # Manual edits and conflict resolutions use the same identity as the exported mail.
    for role in ("user", "author", "committer"):
        git(scratch, "config", f"{role}.name", patch_series.AUTHOR_NAME)
        git(scratch, "config", f"{role}.email", patch_series.AUTHOR_EMAIL)
    git(scratch, "config", "commit.gpgsign", "false")
    git(scratch, "tag", "queue-base", pin)
    patch_series.apply(scratch, patches)
    print(f"{scratch}: imported the termlib series on {pin[:12]}")


def rebasing(scratch: Path) -> bool:
    gitdir = Path(
        git(scratch, "rev-parse", "--absolute-git-dir").stdout.strip()
    )
    return (gitdir / "rebase-merge").exists() or (
        gitdir / "rebase-apply"
    ).exists()


def require_queue_branch(scratch: Path) -> None:
    if git(scratch, "branch", "--show-current").stdout.strip() != QUEUE_BRANCH:
        raise SystemExit(
            f"switch to {QUEUE_BRANCH} in {scratch} before rebasing or exporting"
        )


def resolve_to_upstream(scratch: Path) -> dict[str, int]:
    """Each conflicted file resolved region by region to upstream's side, keeping the patch's clean hunks; with how
    many regions conflicted. A file one side deleted counts as one."""
    counts: dict[str, int] = {}
    for name in filter(
        None,
        git(
            scratch, "diff", "--name-only", "-z", "--diff-filter=U"
        ).stdout.split("\0"),
    ):
        stages = {}
        for entry in git(
            scratch, "ls-files", "-u", "--", name
        ).stdout.splitlines():
            _, sha, stage = entry.split("\t")[0].split()
            stages[int(stage)] = sha
        if 2 not in stages:
            git(scratch, "rm", "-q", "--", name)
            counts[name] = 1
            continue
        if 1 not in stages or 3 not in stages:
            (scratch / name).write_bytes(
                subprocess.run(
                    ["git", "-C", str(scratch), "cat-file", "blob", stages[2]],
                    check=True,
                    capture_output=True,
                ).stdout
            )
            counts[name] = 1
        else:
            with tempfile.TemporaryDirectory() as work:
                files = []
                for stage in (
                    2,
                    1,
                    3,
                ):  # upstream (`ours` while rebasing), the base, the patch
                    path = Path(work, str(stage))
                    path.write_bytes(
                        subprocess.run(
                            [
                                "git",
                                "-C",
                                str(scratch),
                                "cat-file",
                                "blob",
                                stages[stage],
                            ],
                            check=True,
                            capture_output=True,
                        ).stdout
                    )
                    files.append(str(path))
                # merge-file's exit status is its number of conflicts (an error is over 127). The rebase's own merge
                # diffs with histogram, so the regions are the ones its markers showed.
                merge = [
                    "git",
                    "merge-file",
                    "-p",
                    "--diff-algorithm=histogram",
                ]
                conflicts = subprocess.run(
                    [*merge, *files], capture_output=True
                )
                merged = subprocess.run(
                    [*merge, "--ours", *files], capture_output=True
                )
                if conflicts.returncode > 127 or merged.returncode:
                    raise SystemExit(
                        f"git merge-file couldn't merge {name}:\n{conflicts.stderr.decode(errors='replace')}"
                    )
                counts[name] = conflicts.returncode
                (scratch / name).write_bytes(merged.stdout)
        git(scratch, "add", "--", name)
    return counts


def rebase(
    scratch: Path, target: str, measure: bool, submodule: Path = SUBMODULE
) -> dict[str, int]:
    if not SHA.fullmatch(target):
        raise SystemExit(
            "the target must be a full 40-character commit id (docs/practices/dependencies.md: no tags or branches)"
        )
    if (
        git(submodule, "cat-file", "-t", target, check=False).stdout.strip()
        != "commit"
    ):
        raise SystemExit(
            f"{target} isn't a commit in {submodule}: fetch it there first (a tag object's id won't do)"
        )
    if rebasing(scratch):
        raise SystemExit(f"a rebase is already under way in {scratch}")
    require_queue_branch(scratch)
    if git(
        scratch, "status", "--porcelain", "--untracked-files=no"
    ).stdout.strip():
        raise SystemExit(f"{scratch} has uncommitted changes")
    git(scratch, "fetch", "-q", str(submodule), target)
    if measure:
        # Its result drops patches' changes, so export refuses it.
        git(scratch, "config", "queue.measured", "true")
    counts: dict[str, int] = {}
    # The patches' base moves now, so `export` finds it after a rebase finished by hand.
    old = git(scratch, "rev-parse", "queue-base").stdout.strip()
    git(scratch, "tag", "-f", "queue-base", target)
    started = git(
        scratch, "rebase", "-q", "--merge", "--onto", target, old, check=False
    )
    while started.returncode:
        if (
            not rebasing(scratch)
            or not git(
                scratch, "diff", "--name-only", "--diff-filter=U"
            ).stdout.strip()
        ):
            raise SystemExit(
                f"rebase stopped without a conflict:\n{started.stdout}{started.stderr}"
            )
        name = current(scratch)
        if not measure:
            raise SystemExit(
                f"conflict in {name}: resolve it in {scratch}, then "
                f"`git -C {scratch} rebase --continue` and `export`\n{started.stdout}{started.stderr}"
            )
        counts[name] = sum(resolve_to_upstream(scratch).values())
        started = git(scratch, "rebase", "--continue", check=False)
    for name, count in counts.items():
        print(f"{name}: {count} conflicting region{'s' if count != 1 else ''}")
    print(
        f"rebased onto {target[:12]}"
        + (
            "; conflicts resolved to upstream's side (--measure)"
            if measure
            else ""
        )
    )
    return counts


def current(scratch: Path) -> str:
    """The patch the rebase stopped at."""
    for ref in (
        git(
            scratch, "rev-parse", "--git-path", "rebase-merge/stopped-sha"
        ).stdout.strip(),
        "REBASE_HEAD",
    ):
        path = Path(ref) if Path(ref).is_absolute() else scratch / ref
        sha = (
            path.read_text().strip()
            if ref != "REBASE_HEAD" and path.exists()
            else ref
        )
        subject = git(scratch, "log", "-1", "--format=%s", sha, check=False)
        if subject.returncode == 0 and subject.stdout.strip():
            return subject.stdout.strip()
    return "an unknown patch"


def export(
    scratch: Path,
    pin: bool,
    submodule: Path = SUBMODULE,
    patches: Path = PATCHES,
    *,
    check=False,
) -> None:
    if rebasing(scratch):
        raise SystemExit(
            f"a rebase is still under way in {scratch}: finish it first"
        )
    require_queue_branch(scratch)
    if (
        git(
            scratch, "config", "--get", "queue.measured", check=False
        ).stdout.strip()
        == "true"
    ):
        raise SystemExit(
            f"{scratch} was rebased with --measure, which drops patches' changes: export a clone rebased "
            "without it"
        )
    base = git(scratch, "rev-parse", "queue-base").stdout.strip()
    if git(
        scratch, "merge-base", "--is-ancestor", base, "HEAD", check=False
    ).returncode:
        raise SystemExit(f"HEAD isn't on {base[:12]}: was the rebase aborted?")
    changed = patch_series.git(
        scratch,
        "log",
        "--format=",
        "--name-only",
        "-z",
        "--no-renames",
        f"{base}..HEAD",
    )
    paths = filter(None, changed.split("\0"))
    termlib_sources.allowed(
        paths,
        termlib_sources.exclusions((patches / "kotlin-excludes").read_text()),
    )
    previous = {path.name for path in patch_series.read(patches)}
    patch_series.export(scratch, base, patches, check=check)
    subjects = {
        path.name.partition("-")[2] for path in patch_series.read(patches)
    }
    for name in sorted(previous):
        if name.partition("-")[2] not in subjects:
            print(f"dropped {name}")
    print(
        f"{'verified' if check else 'exported'} termlib series from {base[:12]}"
    )
    if pin:
        git(submodule, "fetch", "-q", str(scratch), base)
        git(submodule, "checkout", "-q", "--detach", base)
        print(
            f"third_party/termlib now at {base[:12]}: stage it with `git add third_party/termlib`"
        )


def main(argv: list[str] | None = None) -> None:
    parser = argparse.ArgumentParser(
        description=__doc__,
        formatter_class=argparse.RawDescriptionHelpFormatter,
    )
    commands = parser.add_subparsers(dest="command", required=True)
    commands.add_parser("import", aliases=["apply"]).add_argument(
        "dir", type=Path
    )
    rebasing = commands.add_parser("rebase")
    rebasing.add_argument("dir", type=Path)
    rebasing.add_argument("sha")
    rebasing.add_argument("--measure", action="store_true")
    exporting = commands.add_parser("export")
    exporting.add_argument("dir", type=Path)
    exporting.add_argument("--pin", action="store_true")
    args = parser.parse_args(argv)
    if args.command in ("import", "apply"):
        apply(args.dir)
    elif args.command == "rebase":
        rebase(args.dir, args.sha, args.measure)
    else:
        export(args.dir, args.pin)


if __name__ == "__main__":
    try:
        main(sys.argv[1:])
    except (ValueError, OSError) as error:
        raise SystemExit(str(error))
