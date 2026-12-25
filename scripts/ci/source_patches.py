"""Reproduce committed Cargo source snapshots from pinned archives and Git patches.

check                     verify the committed snapshots without downloading anything
verify                    reconstruct every snapshot from its pinned archive and patches
source NAME DIRECTORY     unpack the pinned upstream into a Git repository, without its patches
snapshot NAME DIRECTORY   reconstruct one snapshot in a new directory
hash DIRECTORY            print a source tree's result_sha256 (files and executable bits, excluding .git)

Python 3.9+, Git and curl; no downloaded tools. See docs/dependency-patches.md for upstream refreshes.
"""

import argparse
import hashlib
import json
import os
from pathlib import Path, PurePosixPath
import re
import shutil
import subprocess
import tarfile
import tempfile
from urllib.parse import urlsplit

import patch_series
from patch_series import PatchError, git

ROOT = Path(__file__).resolve().parents[2]
MANIFEST = "patches/manifest.json"
SNAPSHOTS = "third_party/crates"


def sha256(data):
    return hashlib.sha256(data).hexdigest()


def records(root=ROOT, *, upstream_only=None):
    path = root / MANIFEST
    if not path.exists():
        return {}
    entries = json.loads(path.read_text())
    if not isinstance(entries, dict):
        raise PatchError(f"{MANIFEST}: expected a package map")
    fields = {
        "package",
        "version",
        "url",
        "sha256",
        "strip_prefix",
        "series",
        "result_sha256",
    }
    for name, entry in entries.items():
        required = (
            fields - {"series", "result_sha256"}
            if name == upstream_only
            else fields
        )
        if (
            not re.fullmatch(r"[A-Za-z0-9][A-Za-z0-9_.-]*", name)
            or not isinstance(entry, dict)
            or not required <= entry.keys() <= fields
        ):
            raise PatchError(
                f"{MANIFEST}: invalid package or fields for {name}"
            )
        if any(not isinstance(entry[field], str) for field in entry.keys()):
            raise PatchError(f"{name}: source pins must be strings")
        if not re.fullmatch(r"[A-Za-z0-9][A-Za-z0-9_.-]*", entry["package"]):
            raise PatchError(f"{name}: invalid package name")
        if not re.fullmatch(r"[A-Za-z0-9][A-Za-z0-9_.+-]*", entry["version"]):
            raise PatchError(f"{name}: invalid version")
        if (
            urlsplit(entry["url"]).scheme != "https"
            or not urlsplit(entry["url"]).netloc
        ):
            raise PatchError(f"{name}: source URL must use HTTPS")
        for field in entry.keys() & {"sha256", "result_sha256"}:
            if not re.fullmatch(r"[0-9a-f]{64}", entry[field]):
                raise PatchError(f"{name}: {field} must pin a SHA-256")
        prefix = PurePosixPath(entry["strip_prefix"])
        if prefix.is_absolute() or ".." in prefix.parts or "\\" in str(prefix):
            raise PatchError(f"{name}: unsafe archive prefix")
        if "series" in entry:
            if entry["series"] != f"{name}/series":
                raise PatchError(f"{name}: expected series at {name}/series")
            for path in patch_series.read(series_dir(root, entry)):
                patch_series.validate(
                    path.name, path.read_text(encoding="utf-8")
                )
    return entries


def series_dir(root, entry):
    return (root / "patches" / entry["series"]).parent


def inputs(root=ROOT):
    entries = records(root)
    return {
        "manifest": sha256((root / MANIFEST).read_bytes())
        if (root / MANIFEST).exists()
        else None,
        "patches": {
            path.relative_to(root / "patches").as_posix(): sha256(
                path.read_bytes()
            )
            for entry in entries.values()
            for path in [
                root / "patches" / entry["series"],
                *patch_series.read(series_dir(root, entry)),
            ]
        },
    }


def output(root, name, entry):
    return root / SNAPSHOTS / f"{name}-{entry['version']}"


def tree_hash(directory):
    files = {}
    for path in sorted(directory.rglob("*")):
        relative = path.relative_to(directory)
        if relative.parts[0] == ".git":
            continue
        if path.is_symlink():
            raise PatchError(f"source tree contains a symlink: {relative}")
        if path.is_file():
            files[relative.as_posix()] = {
                "sha256": sha256(path.read_bytes()),
                "executable": bool(path.stat().st_mode & 0o111),
            }
    return sha256(json.dumps(files, sort_keys=True).encode())


def archive(entry, cache):
    cache.mkdir(parents=True, exist_ok=True)
    path = cache / entry["sha256"]
    if not path.exists():
        with tempfile.TemporaryDirectory(dir=cache) as scratch:
            downloaded = Path(scratch) / "archive"
            # No --location: redirects are not followed. A redirect body also cannot match the pinned hash.
            result = subprocess.run(
                [
                    "curl",
                    "--fail",
                    "--silent",
                    "--show-error",
                    "--proto",
                    "=https",
                    "--max-time",
                    "120",
                    "--write-out",
                    "%{http_code}",
                    "--output",
                    str(downloaded),
                    entry["url"],
                ],
                capture_output=True,
                text=True,
                timeout=130,
            )
            if result.returncode or result.stdout != "200":
                raise PatchError(
                    f"source download failed (HTTP {result.stdout}): {result.stderr.strip()}"
                )
            if sha256(downloaded.read_bytes()) != entry["sha256"]:
                raise PatchError(
                    "downloaded source archive does not match its SHA-256"
                )
            os.replace(downloaded, path)
    if sha256(path.read_bytes()) != entry["sha256"]:
        raise PatchError(
            f"cached source archive does not match its SHA-256: {path}"
        )
    return path


def unpack(path, entry, destination):
    prefix = PurePosixPath(entry["strip_prefix"])
    seen = set()
    with tarfile.open(path) as source:
        for member in source:
            name = PurePosixPath(member.name)
            if (
                name.is_absolute()
                or ".." in name.parts
                or "\\" in member.name
                or not name.is_relative_to(prefix)
            ):
                raise PatchError(f"unsafe archive path: {member.name}")
            relative = name.relative_to(prefix)
            if not relative.parts:
                continue
            if any(part.lower() == ".git" for part in relative.parts) or not (
                member.isdir() or member.isfile()
            ):
                raise PatchError(f"unsupported archive member: {member.name}")
            target = destination.joinpath(*relative.parts)
            if member.isdir():
                target.mkdir(parents=True, exist_ok=True)
            else:
                if relative in seen:
                    raise PatchError(f"duplicate archive member: {member.name}")
                seen.add(relative)
                target.parent.mkdir(parents=True, exist_ok=True)
                target.write_bytes(source.extractfile(member).read())
                target.chmod(0o755 if member.mode & 0o111 else 0o644)
    if not seen:
        raise PatchError("source archive contains no files")
    git(destination, "init", "--quiet")
    git(destination, "symbolic-ref", "HEAD", "refs/heads/patched")
    git(destination, "add", "--force", "--all")
    git(destination, "commit", "--quiet", "-m", "upstream source")
    git(destination, "tag", "upstream")


def cache_directory():
    return (
        Path(os.environ.get("XDG_CACHE_HOME", str(Path.home() / ".cache")))
        / "tntmux/source-archives"
    )


def apply_patches(root, entry, destination, cache):
    unpack(archive(entry, cache), entry, destination)
    patch_series.apply(destination, series_dir(root, entry))


def check(root=ROOT):
    """Check the bytes and executable bits of the sources Cargo reads."""
    root = root.resolve()
    entries = records(root)
    expected = {output(root, name, entry) for name, entry in entries.items()}
    directory = root / SNAPSHOTS
    if directory.exists():
        unexpected = sorted(set(directory.iterdir()) - expected)
        if unexpected:
            raise PatchError(
                f"missing {MANIFEST} entry for {unexpected[0].relative_to(root)}"
            )
    for name, entry in entries.items():
        destination = output(root, name, entry)
        if (
            not destination.is_dir()
            or destination.resolve() != destination
            or tree_hash(destination) != entry["result_sha256"]
        ):
            raise PatchError(
                f"{name}: committed snapshot differs from result_sha256: {destination}"
            )


def verify(root=ROOT, cache=None):
    """Prove that each committed snapshot is exactly the pinned upstream plus its diffs."""
    check(root)
    for name, entry in records(root).items():
        with tempfile.TemporaryDirectory() as scratch:
            directory = Path(scratch).resolve()
            apply_patches(root, entry, directory, cache or cache_directory())
            if tree_hash(directory) != entry["result_sha256"]:
                raise PatchError(
                    f"{name}: patched upstream differs from result_sha256"
                )
            patch_series.export(
                directory, "upstream", series_dir(root, entry), check=True
            )


def snapshot(root, entry, destination, cache):
    """Write a reconstructed tree into a new directory so a patch refresh can review it."""
    if destination.exists() or destination.is_symlink():
        raise PatchError(f"snapshot directory already exists: {destination}")
    with tempfile.TemporaryDirectory(dir=destination.parent) as scratch:
        directory = Path(scratch).resolve()
        apply_patches(root, entry, directory, cache)
        if tree_hash(directory) != entry["result_sha256"]:
            raise PatchError("patched upstream differs from result_sha256")
        shutil.rmtree(directory / ".git")
        directory.rename(destination)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    sub = parser.add_subparsers(dest="command", required=True)
    sub.add_parser("check")
    sub.add_parser("verify")
    for command in ("source", "snapshot"):
        build = sub.add_parser(command)
        build.add_argument("name")
        build.add_argument("directory", type=Path)
    digest = sub.add_parser("hash")
    digest.add_argument("directory", type=Path)
    args = parser.parse_args()
    if args.command == "hash":
        print(tree_hash(args.directory))
        return
    if not (ROOT / MANIFEST).is_file():
        raise PatchError(f"{MANIFEST} is missing")
    if args.command == "check":
        check()
    elif args.command == "verify":
        verify()
    else:
        entries = records(
            upstream_only=args.name if args.command == "source" else None
        )
        if args.name not in entries:
            raise PatchError(f"unknown source patch: {args.name}")
        entry = entries[args.name]
        if args.directory.resolve().is_relative_to(
            (ROOT / SNAPSHOTS).resolve()
        ):
            raise PatchError(
                "reconstruct sources outside the committed snapshot directory"
            )
        if args.command == "source":
            if args.directory.exists() or args.directory.is_symlink():
                raise PatchError(
                    f"source directory already exists: {args.directory}"
                )
            with tempfile.TemporaryDirectory(
                dir=args.directory.parent
            ) as scratch:
                checkout = Path(scratch) / "upstream"
                checkout.mkdir()
                unpack(archive(entry, cache_directory()), entry, checkout)
                checkout.rename(args.directory)
        else:
            snapshot(ROOT, entry, args.directory, cache_directory())


if __name__ == "__main__":
    try:
        main()
    except (
        PatchError,
        OSError,
        json.JSONDecodeError,
        subprocess.SubprocessError,
        tarfile.TarError,
    ) as error:
        raise SystemExit(str(error))
