#!/usr/bin/env python3
"""Prune workspace artifacts from Cargo profile directories before caching.

Removes incremental compilation state and compiled artifacts for workspace
crates, binaries, and integration tests while preserving `build/` outputs
(such as `aws-lc-sys` static libraries) and all third-party crates in `deps/`
and `.fingerprint/`.
"""

import argparse
from dataclasses import dataclass
from pathlib import Path
import re
import shutil
import sys

try:
    import tomllib
except ModuleNotFoundError:  # Python < 3.11 (for example, macOS system Python).
    tomllib = None

ROOT = Path(__file__).resolve().parents[2]
FINGERPRINT_RE = re.compile(r"^(?P<package>.+)-(?P<hash>[0-9a-f]{16})$")
HASHED_DEP_RE = re.compile(
    r"^(?P<prefix>lib)?(?P<stem>.+)-(?P<hash>[0-9a-f]{16})(?P<ext>\..+)?$"
)
LIB_EXTS = (".rlib", ".rmeta", ".so", ".dylib", ".dll", ".a", ".lib")
TABLE_HEADER_RE = re.compile(r"^\s*(\[\[?)([^\]]+)(\]\]?)\s*(?:#.*)?$")
KEY_VALUE_RE = re.compile(r"^\s*([A-Za-z0-9_-]+)\s*=\s*(.*)$")


@dataclass(frozen=True)
class WorkspaceTargets:
    """Package, library, binary, and integration-test names owned by the workspace."""

    packages: frozenset
    libs: frozenset
    bins: frozenset
    tests: frozenset


@dataclass(frozen=True)
class PruneReport:
    """Summary of entries and bytes removed from one Cargo profile directory."""

    directory: Path
    existed: bool
    removed_entries: int
    removed_bytes: int


def _strip_toml_comment(line):
    in_quote = None
    escaped = False
    for index, char in enumerate(line):
        if escaped:
            escaped = False
            continue
        if in_quote == '"':
            if char == "\\":
                escaped = True
            elif char == '"':
                in_quote = None
        elif in_quote == "'":
            if char == "'":
                in_quote = None
        else:
            if char in ('"', "'"):
                in_quote = char
            elif char == "#":
                return line[:index]
    return line


def _parse_toml_string(raw):
    text = raw.strip()
    if len(text) >= 2 and text[0] == '"' and text[-1] == '"':
        return bytes(text[1:-1], "utf-8").decode("unicode_escape")
    if len(text) >= 2 and text[0] == "'" and text[-1] == "'":
        return text[1:-1]
    return None


def _parse_toml_fallback(text):
    """Parse the Cargo manifest fields this pruner reads without Python 3.11's tomllib."""
    data = {}
    current = data
    lines = text.splitlines()
    index = 0
    while index < len(lines):
        line = _strip_toml_comment(lines[index]).strip()
        index += 1
        if not line:
            continue
        header = TABLE_HEADER_RE.match(line)
        if header:
            is_array = header.group(1) == "[["
            path = [part.strip() for part in header.group(2).split(".")]
            target = data
            for part in path[:-1]:
                target = target.setdefault(part, {})
            leaf = path[-1]
            if is_array:
                entry = {}
                target.setdefault(leaf, []).append(entry)
                current = entry
            else:
                current = target.setdefault(leaf, {})
            continue
        kv = KEY_VALUE_RE.match(line)
        if not kv:
            continue
        key, raw_value = kv.group(1), kv.group(2).strip()
        if raw_value.startswith("["):
            collected = raw_value
            while "]" not in collected and index < len(lines):
                collected += " " + _strip_toml_comment(lines[index]).strip()
                index += 1
            inner = collected[1 : collected.rfind("]")]
            items = []
            for item in re.findall(r'"(?:\\.|[^"\\])*"|\'[^\']*\'', inner):
                parsed = _parse_toml_string(item)
                if parsed is not None:
                    items.append(parsed)
            current[key] = items
        else:
            parsed = _parse_toml_string(raw_value)
            if parsed is not None:
                current[key] = parsed
    return data


def _load_toml(path):
    text = path.read_text(encoding="utf-8")
    if tomllib is not None:
        return tomllib.loads(text)
    return _parse_toml_fallback(text)


def discover_workspace_targets(workspace_root=ROOT):
    """Read workspace member packages, libraries, binaries, and tests from Cargo manifests."""
    root = Path(workspace_root).resolve()
    root_manifest = _load_toml(root / "Cargo.toml")
    members = root_manifest.get("workspace", {}).get("members", [])
    if not members:
        raise ValueError(f"{root / 'Cargo.toml'} lists no workspace members")

    packages = set()
    libs = set()
    bins = set()
    tests = set()

    for member in members:
        member_dir = (root / member).resolve()
        if not member_dir.is_relative_to(root):
            raise ValueError(f"workspace member escapes root: {member}")
        manifest = _load_toml(member_dir / "Cargo.toml")
        package = manifest.get("package", {})
        package_name = package.get("name")
        if not package_name:
            raise ValueError(f"{member_dir / 'Cargo.toml'} has no package.name")
        packages.add(package_name)

        lib_table = manifest.get("lib")
        if isinstance(lib_table, dict) and lib_table.get("name"):
            libs.add(lib_table["name"].replace("-", "_"))
        elif (
            isinstance(lib_table, dict) or (member_dir / "src/lib.rs").is_file()
        ):
            libs.add(package_name.replace("-", "_"))

        for entry in manifest.get("bin", []):
            if isinstance(entry, dict) and entry.get("name"):
                bins.add(entry["name"])
        if (member_dir / "src/main.rs").is_file():
            bins.add(package_name)
        bin_dir = member_dir / "src/bin"
        if bin_dir.is_dir():
            for child in bin_dir.iterdir():
                if child.is_file() and child.suffix == ".rs":
                    bins.add(child.stem)
                elif child.is_dir() and (child / "main.rs").is_file():
                    bins.add(child.name)

        for entry in manifest.get("test", []):
            if isinstance(entry, dict) and entry.get("name"):
                tests.add(entry["name"])
        tests_dir = member_dir / "tests"
        if tests_dir.is_dir():
            for child in tests_dir.iterdir():
                if child.is_file() and child.suffix == ".rs":
                    tests.add(child.stem)
                elif child.is_dir() and (child / "main.rs").is_file():
                    tests.add(child.name)

    return WorkspaceTargets(
        packages=frozenset(packages),
        libs=frozenset(libs),
        bins=frozenset(bins),
        tests=frozenset(tests),
    )


def _entry_size(path):
    if path.is_symlink():
        return 0
    if path.is_file():
        return path.stat().st_size
    total = 0
    if path.is_dir():
        for child in path.rglob("*"):
            if not child.is_symlink() and child.is_file():
                total += child.stat().st_size
    return total


def _remove_inside(path, profile_root):
    """Remove a direct child inside profile_root without following symlinks outside it."""
    if not path.parent.resolve().is_relative_to(profile_root):
        raise ValueError(f"refusing to delete outside profile root: {path}")
    if path.is_symlink():
        path.unlink()
        return 0
    resolved = path.resolve()
    if resolved == profile_root or not resolved.is_relative_to(profile_root):
        raise ValueError(f"refusing to delete outside profile root: {path}")
    size = _entry_size(path)
    if path.is_dir():
        shutil.rmtree(path)
    elif path.exists():
        path.unlink()
    return size


def _matches_top_level(name, targets):
    if name.startswith("."):
        return False
    if name.endswith(".d"):
        return True
    bin_stems = {
        stem
        for name_ in targets.bins
        for stem in (name_, name_.replace("-", "_"))
    }
    test_stems = {
        stem
        for name_ in targets.tests
        for stem in (name_, name_.replace("-", "_"))
    }
    for lib in targets.libs:
        if name.startswith((f"lib{lib}.", f"{lib}.")):
            return True
    for stem in bin_stems | test_stems:
        if name == stem or name.startswith(f"{stem}."):
            return True
    return False


def _matches_unhashed_dep(name, targets):
    bin_stems = {
        stem
        for name_ in targets.bins
        for stem in (name_, name_.replace("-", "_"))
    }
    for lib in targets.libs:
        if name == lib or name.startswith((f"lib{lib}.", f"{lib}.")):
            return True
    for stem in bin_stems:
        if name == stem or name.startswith(f"{stem}."):
            return True
    return False


def _matches_orphan_hashed_dep(prefix, stem, ext, targets):
    if stem in targets.libs:
        return True
    # Only remove unowned binary or test artifacts, never third-party libraries
    # that share a stem with a workspace binary (for example, `uniffi_bindgen`).
    if prefix == "lib" or (
        ext is not None and any(ext.endswith(s) for s in LIB_EXTS)
    ):
        return False
    bin_stems = {
        s for name_ in targets.bins for s in (name_, name_.replace("-", "_"))
    }
    test_stems = {
        s for name_ in targets.tests for s in (name_, name_.replace("-", "_"))
    }
    return stem in bin_stems or stem in test_stems


def prune_profile_dir(profile_dir, targets):
    """Prune workspace build artifacts and incremental state inside one Cargo profile directory."""
    directory = Path(profile_dir)
    if directory.is_symlink():
        raise ValueError(
            f"refusing to prune symlink profile directory: {directory}"
        )
    if not directory.exists():
        return PruneReport(directory, False, 0, 0)
    if not directory.is_dir():
        raise ValueError(f"profile path is not a directory: {directory}")

    profile_root = directory.resolve()
    removed_entries = 0
    removed_bytes = 0

    incremental = directory / "incremental"
    if incremental.exists() or incremental.is_symlink():
        removed_bytes += _remove_inside(incremental, profile_root)
        removed_entries += 1

    workspace_hashes = set()
    third_party_hashes = set()
    fingerprint_dir = directory / ".fingerprint"
    if fingerprint_dir.is_dir() and not fingerprint_dir.is_symlink():
        for entry in sorted(fingerprint_dir.iterdir()):
            match = FINGERPRINT_RE.match(entry.name)
            if match:
                pkg, digest = match.group("package"), match.group("hash")
                if pkg in targets.packages:
                    workspace_hashes.add(digest)
                    removed_bytes += _remove_inside(entry, profile_root)
                    removed_entries += 1
                else:
                    third_party_hashes.add(digest)
            elif entry.name in targets.packages:
                removed_bytes += _remove_inside(entry, profile_root)
                removed_entries += 1

    deps_dir = directory / "deps"
    if deps_dir.is_dir() and not deps_dir.is_symlink():
        for entry in sorted(deps_dir.iterdir()):
            name = entry.name
            match = HASHED_DEP_RE.match(name)
            if match:
                digest = match.group("hash")
                if digest in workspace_hashes:
                    remove = True
                elif digest in third_party_hashes:
                    remove = False
                else:
                    remove = _matches_orphan_hashed_dep(
                        match.group("prefix"),
                        match.group("stem"),
                        match.group("ext"),
                        targets,
                    )
            else:
                remove = _matches_unhashed_dep(name, targets)
            if remove:
                removed_bytes += _remove_inside(entry, profile_root)
                removed_entries += 1

    preserved_dirs = {"build", "deps", ".fingerprint", "examples", "native"}
    for entry in sorted(directory.iterdir()):
        if entry.name in preserved_dirs:
            continue
        if _matches_top_level(entry.name, targets):
            removed_bytes += _remove_inside(entry, profile_root)
            removed_entries += 1

    return PruneReport(directory, True, removed_entries, removed_bytes)


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument(
        "--workspace",
        type=Path,
        default=ROOT,
        help="Cargo workspace root containing Cargo.toml (default: repo root)",
    )
    parser.add_argument(
        "profile_dirs",
        nargs="+",
        type=Path,
        help="Cargo profile directories to prune (for example, target/debug)",
    )
    args = parser.parse_args(argv)
    targets = discover_workspace_targets(args.workspace)
    for profile_dir in args.profile_dirs:
        report = prune_profile_dir(profile_dir, targets)
        if not report.existed:
            print(f"prune_cargo_cache: {profile_dir}: absent, skipped")
        else:
            mib = report.removed_bytes / (1024 * 1024)
            print(
                f"prune_cargo_cache: {profile_dir}: removed "
                f"{report.removed_entries} entries ({mib:.1f} MiB)"
            )
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
