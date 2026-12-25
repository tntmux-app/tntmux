"""Prepare termlib's generated sources for Gradle, native builds, and source checks."""

import argparse
import filecmp
from pathlib import Path
import re
import shutil
import stat
import tempfile

import patch_series

KOTLIN = "lib/src/main/java"
NATIVE = "lib/src/main/cpp"
ROOTS = {"kotlin": KOTLIN, "native": NATIVE}


def exclusions(text):
    paths = text.splitlines()
    for name in paths:
        if not re.fullmatch(r"(?:[\w-]+/)*[\w-]+\.kt", name):
            raise ValueError(
                f"kotlin-excludes: use an exact relative Kotlin filename: {name}"
            )
    return set(paths)


def allowed(paths, excluded):
    for path in paths:
        if (
            not path.startswith((KOTLIN + "/", NATIVE + "/"))
            or path.removeprefix(KOTLIN + "/") in excluded
        ):
            raise ValueError(
                f"{path}: termlib patches may change only sources included in its build"
            )


def prepare(kind, upstream, patches, output):
    """Apply the series to a scratch copy. Publish only changed files after every patch succeeds."""
    root = ROOTS[kind]
    with tempfile.TemporaryDirectory() as temporary:
        repo = Path(temporary)
        source = repo / root
        shutil.copytree(upstream, source)
        excluded = (
            exclusions((patches / "kotlin-excludes").read_text())
            if kind == "kotlin"
            else set()
        )
        for name in excluded:
            (source / name).unlink(missing_ok=True)
        patch_series.git(repo, "init", "-q")
        patch_series.git(repo, "add", "--force", "--all")
        patch_series.git(
            repo, "commit", "--allow-empty", "-qm", "Upstream sources"
        )
        patch_series.apply(repo, patches, subtree=root)
        # Never publish a patch that creates an excluded source.
        if any((source / name).exists() for name in excluded):
            raise ValueError("the series patches an excluded Kotlin source")
        publish(source, output)


def publish(source, output):
    output.mkdir(parents=True, exist_ok=True)
    # Remove obsolete paths first: an upstream refresh can replace a directory with a file or vice versa.
    for path in sorted(output.rglob("*"), reverse=True):
        counterpart = source / path.relative_to(output)
        if path.is_file() and not counterpart.is_file():
            path.unlink()
        elif path.is_dir() and not counterpart.is_dir():
            path.rmdir()
    for path in source.rglob("*"):
        if path.is_file():
            target = output / path.relative_to(source)
            target.parent.mkdir(parents=True, exist_ok=True)
            if not target.exists() or not filecmp.cmp(
                path, target, shallow=False
            ):
                # Write anew even when restoring an older upstream file: ninja compares timestamps.
                shutil.copy(path, target)
            elif stat.S_IMODE(target.stat().st_mode) != stat.S_IMODE(
                path.stat().st_mode
            ):
                shutil.copymode(path, target)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("kind", choices=ROOTS)
    parser.add_argument(
        "upstream",
        type=Path,
        help="the upstream Kotlin or native source directory",
    )
    parser.add_argument(
        "patches", type=Path, help="directory containing the termlib series"
    )
    parser.add_argument("output", type=Path, help="generated source directory")
    args = parser.parse_args()
    try:
        prepare(args.kind, args.upstream, args.patches, args.output)
    except (ValueError, OSError) as error:
        raise SystemExit(str(error))
