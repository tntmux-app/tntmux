#!/usr/bin/env python3
"""The Rust test targets whose tests a plain `cargo test` leaves out, by what they need.

A test that needs the Docker harness, or this machine's own tmux, is `#[ignore]`d with a reason that starts
`harness:` or `local tmux:`, so a contributor's `cargo test` reports it as not run rather than passing it.
CI runs them by naming these targets with `--include-ignored`, so each target holds tests of one kind:
including its ignored tests never pulls in one that needs something else, such as a live host's (`live:`).
test_rust_targets.py checks these lists against the sources and the nightly's steps.
"""

from pathlib import Path
import posixpath
import re

ROOT = Path(__file__).resolve().parents[2]
# tntmux-ffi enables transport-russh across the workspace. Opt the host tests into desktop-tools
# and tntmux-ffi's desktop feature too so macOS FFI code compiles and counts toward coverage.
COVERAGE_CARGO_ARGS = (
    "--locked",
    "--workspace",
    "--features",
    "tntmux-core/desktop-tools,tntmux-ffi/desktop",
)
# The JVM FFI proof enables `tntmux-ffi/bindgen` in the same workspace build so
# it reuses the instrumented library and `uniffi-bindgen` without recompiling.
COVERAGE_JVM_CARGO_ARGS = (
    "--locked",
    "--workspace",
    "--features",
    "tntmux-core/desktop-tools,tntmux-ffi/desktop,tntmux-ffi/bindgen",
)
# Package → its targets.
HARNESS = {
    "tntmux-harness": ["smoke"],
    "tntmux-core": [
        "harness_openssh",
        "transport_russh",
        "transport_russh_soak",
    ],
    "tntmux-ffi": ["ffi_walking"],
}
# Harness targets that sample process-global fd/RSS counts and must run alone
# with `--test-threads=1`.
HARNESS_ISOLATED = {"tntmux-core": ["transport_russh_soak"]}
LOCAL_TMUX = {"tntmux-core": ["local_tmux"]}
KINDS = {"harness": HARNESS, "local tmux": LOCAL_TMUX}
# The kinds a test's ignore reason may start with; "live" tests need TNTMUX_TEST_HOST, and no CI step includes them.
KNOWN = {*KINDS, "live"}
# An ignore attribute, bare or with a reason, and one a cfg_attr applies (which no kind may use).
IGNORE = re.compile(
    r'^\s*#\[\s*ignore\b(?:\s*=\s*("[^"]*"|r#*"))?|^\s*#\[\s*cfg_attr\b[^\]]*\bignore\b',
    re.M,
)
RUST_LITERAL = (
    r'r(?P<delimiter>\#*)"(?s:.*?)"(?P=delimiter)|"(?:[^"\\]|\\.)*"'
    r"|'(?:[^'\\\r\n]|\\.)'"
)
COMMENTS_AND_LITERALS = re.compile(
    r"(?P<line>//[^\n]*)|(?P<block>/\*)|" + RUST_LITERAL
)
BLOCK_COMMENT_MARKER = re.compile(r"/\*|\*/")
LOOKUP_PATTERN = r"#\s*\[\s*(?:path|cfg_attr)\b|\binclude\s*!"
MODULE_ITEM = re.compile(
    r'(?P<attributes>(?:#\s*\[(?:[^"\]]|"(?:[^"\\]|\\.)*")*\]\s*)*)'
    r"\b(?:pub(?:\([^)]*\))?\s+)?mod\s+(?:r#)?(?P<module>\w+)\s*;"
    rf"|(?P<alternate>{LOOKUP_PATTERN})|{RUST_LITERAL}|(?P<brace>[{{}}])"
)
ALTERNATE_LOOKUP = re.compile(LOOKUP_PATTERN)
MODULE_PATH = re.compile(
    r'#\s*\[\s*path\s*=\s*(?:"([^"\\\r\n]+)"|r(?P<hashes>\#*)"([^"\r\n]+)"(?P=hashes))\s*\]'
)


def kinds(text):
    """The kinds of a source's ignored tests; None for an ignore whose kind isn't known."""
    found = set()
    for match in IGNORE.finditer(text):
        reason = match.group(1)
        kind = (
            reason[1:].split(":", 1)[0]
            if reason and reason.startswith('"') and ":" in reason
            else None
        )
        found.add(kind if kind in KNOWN else None)
    return found


def target_source(root, package, name):
    """Returns the repo-relative source path for a package's integration test target."""
    tests = Path("crates", package, "tests")
    file_target = tests / f"{name}.rs"
    if (root / file_target).is_file():
        return file_target
    return tests / name / "main.rs"


def scan(root=ROOT):
    """Returns the ignore kinds of every Rust source with any.

    Maps `(package, target or None)` to `{"harness", "live", ...}`. A target is
    a top-level file under a package's `tests/` or any file under a
    `tests/<name>/` directory that has a `main.rs`; any other file maps to
    `(package, None)`.
    """
    found = {}
    for path in sorted(root.glob("crates/*/**/*.rs")):
        relative = path.relative_to(root / "crates")
        target = None
        if relative.parts[1:2] == ("tests",):
            if len(relative.parts) == 3:
                target = path.stem
            elif (
                len(relative.parts) >= 4
                and (
                    root
                    / "crates"
                    / relative.parts[0]
                    / "tests"
                    / relative.parts[2]
                    / "main.rs"
                ).is_file()
            ):
                target = relative.parts[2]
        found_here = kinds(path.read_text())
        if found_here:
            found.setdefault((relative.parts[0], target), set()).update(
                found_here
            )
    return found


def coverage_cargo_args(jvm=False):
    """Returns Cargo flags for the instrumented workspace build."""
    return COVERAGE_JVM_CARGO_ARGS if jvm else COVERAGE_CARGO_ARGS


def target_pairs(selected):
    """Returns `(package, target)` pairs in declaration order."""
    return [
        (package, name) for package, names in selected.items() for name in names
    ]


def harness_targets(*, isolated=False):
    """Returns harness `(package, target)` pairs split by isolation requirement."""
    isolated_set = set(target_pairs(HARNESS_ISOLATED))
    return [
        pair
        for pair in target_pairs(HARNESS)
        if (pair in isolated_set) == isolated
    ]


def targets(kind):
    """The --test arguments for one kind's targets, across every package."""
    return [
        arg
        for names in KINDS[kind].values()
        for name in names
        for arg in ("--test", name)
    ]


def without_comments(text):
    """Strip Rust comments while preserving strings and token boundaries."""
    result = []
    offset = 0
    while match := COMMENTS_AND_LITERALS.search(text, offset):
        result.append(text[offset : match.start()])
        offset = match.end()
        if match["block"]:
            depth = 1
            for marker in BLOCK_COMMENT_MARKER.finditer(text, offset):
                depth += 1 if marker[0] == "/*" else -1
                if not depth:
                    offset = marker.end()
                    break
            else:
                offset = len(text)
        result.append(" " if match["line"] or match["block"] else match[0])
    return "".join(result) + text[offset:]


def harness_test_modules(root):
    """Yields harness support files and directories, or None when lookup is ambiguous."""
    support_files = set()
    support_dirs = set()
    path_modules = set()
    target_sources = set()
    for package, names in HARNESS.items():
        for name in names:
            source_rel = target_source(root, package, name)
            source = root / source_rel
            if not source.is_file():
                continue
            target_sources.add(source_rel)
            base_dir = source_rel.parent
            if source_rel.name == "main.rs":
                support_dirs.add(base_dir)
            depth = 0
            for item in MODULE_ITEM.finditer(
                without_comments(source.read_text())
            ):
                if item["alternate"]:
                    yield None
                    return
                if item["brace"]:
                    depth += 1 if item[0] == "{" else -1
                if not (module := item["module"]):
                    continue
                if depth:
                    yield None
                    return
                attributes = item["attributes"]
                if explicit := MODULE_PATH.search(attributes):
                    if ALTERNATE_LOOKUP.search(
                        MODULE_PATH.sub("", attributes, count=1)
                    ):
                        yield None
                        return
                    path = Path(
                        posixpath.normpath(
                            (base_dir / (explicit[1] or explicit[3])).as_posix()
                        )
                    )
                    if (
                        path.is_absolute()
                        or path.parts[:1] == ("..",)
                        or path == Path(".")
                        or (path.name == "mod.rs" and path.parent == Path("."))
                    ):
                        yield None
                        return
                    support_files.add(path)
                    if path.name == "mod.rs":
                        support_dirs.add(path.parent)
                    else:
                        path_modules.add(path)
                elif ALTERNATE_LOOKUP.search(attributes):
                    yield None
                    return
                else:
                    support_files.add(base_dir / (module + ".rs"))
                    support_dirs.add(base_dir / module)

    # Visit conventional descendants too. Alternate paths inside a helper or
    # inline module can depend on Rust's module context, so route conservatively.
    # A path-overridden file resolves children relative to its parent directory.
    yield from (path.as_posix() for path in support_files)
    yield from (path.as_posix() + "/" for path in support_dirs)
    helpers = {root / path for path in support_files if (root / path).is_file()}
    for directory in support_dirs:
        helpers.update(
            path for path in (root / directory).rglob("*.rs") if path.is_file()
        )
    helpers -= {root / path for path in target_sources}
    resolved_root = root.resolve()
    for source in helpers:
        if not source.resolve().is_relative_to(resolved_root):
            yield None
            return
        path_override = source.relative_to(root) in path_modules
        for item in MODULE_ITEM.finditer(without_comments(source.read_text())):
            if (
                item["alternate"]
                or ALTERNATE_LOOKUP.search(item["attributes"] or "")
                or (path_override and item["module"])
            ):
                yield None
                return
