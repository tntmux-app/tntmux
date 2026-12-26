#!/usr/bin/env python3
"""Rust line and region coverage of the workspace's production sources, with the pinned compiler.

Stable `-C instrument-coverage` and the pinned toolchain's llvm-tools (rust-toolchain.toml's component) measure
lines and regions, not branches: Rust branch coverage still needs a nightly compiler
(docs/coverage.md, "Rust coverage"). The coverage gate (coverage_gate.py) reads the report.

  rust_coverage.py measure --plain REPORT [--work DIR] [--harness REPORT [--jvm]]
      runs the workspace's tests instrumented, in their own target directory, and
      the ones that drive this machine's tmux (rust_targets.py's, ignored by a plain run): the plain report;
      --harness also runs the tests ignored for the Docker harness (TNTMUX_DOCKER_HARNESS=1: the transports and
      the FFI's walking tests; its image must be built, scripts/harness/build-image.sh), and writes a report of
      every test; --jvm also runs the JVM FFI harness (scripts/jvm/run-jvm-test.py, JAVA_HOME set) against the
      instrumented library, into that report. Each report holds each production source's line and region counts,
      which of its lines ran, and the steps' times.
"""

from __future__ import annotations

import argparse
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import sys
import time

from measure import write_json
import rust_targets

ROOT = Path(__file__).resolve().parents[2]
# Production crates only: every crate but the test crates coverage-exclusions.json lists, whose in-crate test modules
# and integration tests are test code too. The coverage gate reads the same list (`coverage_gate.RUST`).
EXCLUSIONS = json.loads(
    (ROOT / "scripts/ci/coverage-exclusions.json").read_text()
)
TEST_CRATES = set(EXCLUSIONS["rust_test_crates"])
CRATES = sorted(
    crate.name
    for crate in (ROOT / "crates").iterdir()
    if (crate / "Cargo.toml").is_file() and crate.name not in TEST_CRATES
)
TEST_MODULES = "|".join(EXCLUSIONS["rust_test_modules"])
MEASURED = re.compile(
    r"crates/("
    + "|".join(map(re.escape, CRATES))
    + r")/src/(?!.*(?:"
    + TEST_MODULES
    + r")).+\.rs"
)
# Dependencies' and the toolchain's sources, which would only swell the export.
FOREIGN_PATHS = "|".join(EXCLUSIONS["rust_foreign_paths"])
METRICS = ("lines", "regions")
MAX_TEST_THREADS = 4
DEBUGINFO_ENV_VARS = ("CARGO_PROFILE_DEV_DEBUG", "CARGO_PROFILE_TEST_DEBUG")
SHARED_LIBRARY_SUFFIXES = (".so", ".dylib", ".dll")


def pin() -> str:
    return re.search(
        r'^channel = "([^"]+)"',
        (ROOT / "rust-toolchain.toml").read_text(),
        re.M,
    ).group(1)


def tools() -> Path:
    version = subprocess.check_output(["rustc", "-vV"], text=True, cwd=ROOT)
    if re.search(r"^release: (.+)$", version, re.M).group(1) != pin():
        raise ValueError(
            "coverage must use the repository's exact compiler pin"
        )
    host = re.search(r"^host: (.+)$", version, re.M).group(1)
    sysroot = subprocess.check_output(
        ["rustc", "--print", "sysroot"], text=True, cwd=ROOT
    ).strip()
    folder = Path(sysroot) / "lib/rustlib" / host / "bin"
    if not (folder / "llvm-cov").is_file():
        raise ValueError(
            f"no llvm-cov in the pinned toolchain: rust-toolchain.toml's llvm-tools component installs it"
        )
    return folder


def test_threads() -> int:
    """Returns bounded test-thread parallelism within the inherited CPU budget."""
    configured = os.environ.get("TNTMUX_CI_WORKERS")
    if configured:
        budget = int(configured)
        if budget < 1:
            raise ValueError("TNTMUX_CI_WORKERS must be positive")
    elif hasattr(os, "sched_getaffinity"):
        budget = len(os.sched_getaffinity(0))
    else:
        budget = os.cpu_count() or 1
    return max(1, min(MAX_TEST_THREADS, budget))


def executables(cargo_messages: str) -> list[str]:
    """Returns built executables for coverage export, excluding `uniffi-bindgen`."""
    found = []
    for line in cargo_messages.splitlines():
        try:
            message = json.loads(line)
        except json.JSONDecodeError:
            continue
        if message.get("reason") != "compiler-artifact":
            continue
        # `uniffi-bindgen` is a host bindings generator enabled only for `--jvm`.
        if message.get("target", {}).get("name") == "uniffi-bindgen":
            continue
        if message.get("executable"):
            found.append(message["executable"])
    return sorted(set(found))


def integration_tests(
    cargo_messages: str,
) -> dict[tuple[str, str], tuple[str, Path]]:
    """Maps `(package, target)` to `(executable, manifest_dir)` from Cargo JSON."""
    found: dict[tuple[str, str], tuple[str, Path]] = {}
    for line in cargo_messages.splitlines():
        try:
            message = json.loads(line)
        except json.JSONDecodeError:
            continue
        if message.get("reason") != "compiler-artifact":
            continue
        target = message.get("target") or {}
        profile = message.get("profile") or {}
        executable = message.get("executable")
        manifest = message.get("manifest_path")
        if (
            not executable
            or not manifest
            or not profile.get("test")
            or "test" not in target.get("kind", ())
        ):
            continue
        manifest_dir = Path(manifest).parent
        key = (manifest_dir.name, target["name"])
        if key in found and found[key][0] != executable:
            raise ValueError(f"ambiguous test executable for {key[0]}/{key[1]}")
        found[key] = (executable, manifest_dir)
    return found


def bindings_artifacts(cargo_messages: str) -> tuple[str, str]:
    """Returns `(cdylib, uniffi-bindgen)` paths built by the unified Cargo command."""
    libraries = []
    bindgens = []
    for line in cargo_messages.splitlines():
        try:
            message = json.loads(line)
        except json.JSONDecodeError:
            continue
        if message.get("reason") != "compiler-artifact":
            continue
        profile = message.get("profile") or {}
        if profile.get("test"):
            continue
        target = message.get("target") or {}
        name = target.get("name")
        if name == "tntmux_ffi" and "cdylib" in target.get("crate_types", ()):
            libraries.extend(
                path
                for path in message.get("filenames", ())
                if Path(path).suffix in SHARED_LIBRARY_SUFFIXES
            )
        elif (
            name == "uniffi-bindgen"
            and "bin" in target.get("kind", ())
            and message.get("executable")
        ):
            bindgens.append(message["executable"])
    unique_libraries = sorted(set(libraries))
    unique_bindgens = sorted(set(bindgens))
    if len(unique_libraries) != 1:
        raise ValueError("missing or ambiguous tntmux_ffi cdylib artifact")
    if len(unique_bindgens) != 1:
        raise ValueError("missing or ambiguous uniffi-bindgen artifact")
    return unique_libraries[0], unique_bindgens[0]


def test_ranges(source: str) -> list[tuple[int, int]]:
    """The 1-based line ranges of a Rust source's `#[cfg(test)]` modules (`mod x { … }`), found by matching
    braces outside comments, strings, and character literals. Their code is test code, not production."""
    ranges, lines = [], source.splitlines()
    for number, line in enumerate(lines, 1):
        stripped = line.strip()
        # Fail closed on test-only forms this doesn't read, rather than counting their code as production.
        if re.search(r"\bcfg\s*\(.*\btest\b", stripped) and stripped not in (
            "#[cfg(test)]",
            "#[cfg(not(test))]",
        ):
            raise ValueError(
                f"line {number}: an unrecognised test cfg ({stripped}); teach rust_coverage.test_ranges"
            )
        if stripped != "#[cfg(test)]":
            continue
        # The item it marks: the next line that isn't blank, another attribute, or a comment.
        start = next(
            (
                n
                for n in range(number + 1, len(lines) + 1)
                if lines[n - 1].strip()
                and not lines[n - 1].strip().startswith(("#[", "//"))
            ),
            None,
        )
        # A test module in its own file is test code only when the file says so by its name.
        outside = start and re.match(
            r"\s*(pub(\([^)]*\))?\s+)?mod\s+(\w+)\s*;", lines[start - 1]
        )
        if outside and not outside.group(3).endswith("_tests"):
            raise ValueError(
                f"line {start}: a test module in its own file must be named *_tests "
                f"(rust_coverage.MEASURED leaves those out)"
            )
        if start is None or not re.match(
            r"\s*(pub(\([^)]*\))?\s+)?mod\s+\w+\s*\{", lines[start - 1]
        ):
            continue
        offset = sum(len(text) + 1 for text in lines[: start - 1]) + lines[
            start - 1
        ].index("{")
        end = matching_brace(source, offset)
        ranges.append((start, source.count("\n", 0, end) + 1))
    return ranges


def matching_brace(source: str, start: int) -> int:
    """The offset of the brace closing the one at [start], skipping Rust comments, strings, and chars."""
    depth, i = 0, start
    while i < len(source):
        c = source[i]
        if source.startswith("//", i):
            i = source.find("\n", i)
            i = len(source) if i < 0 else i
        elif source.startswith("/*", i):
            nested, i = 1, i + 2
            while i < len(source) and nested:
                nested += (
                    1
                    if source.startswith("/*", i)
                    else -1
                    if source.startswith("*/", i)
                    else 0
                )
                i += 2 if source.startswith(("/*", "*/"), i) else 1
            continue
        elif (
            c in "rb"
            and re.match(r"(br|r)#*\"", source[i : i + 10])
            and not (source[i - 1 : i].isalnum() or source[i - 1 : i] == "_")
        ):
            hashes = re.match(r"(br|r)(#*)\"", source[i:]).group(2)
            i = source.find('"' + hashes, source.index('"', i) + 1) + len(
                hashes
            )
        elif c == '"':
            i += 1
            while source[i] != '"':
                i += 2 if source[i] == "\\" else 1
        elif c == "'" and re.match(r"'(\\.[^']*|[^\\'])'", source[i : i + 12]):
            i = source.index("'", i + 2 if source[i + 1] != "\\" else i + 3)
        elif c == "{":
            depth += 1
        elif c == "}":
            depth -= 1
            if depth == 0:
                return i
        i += 1
    return len(source) - 1


def unmapped_ranges(source: str) -> list[tuple[int, int]]:
    """The 1-based line ranges of `#[async_trait]` items. rustc's coverage maps none of a method's top-level statements
    there (the macro rewrites each body into a boxed future under its own spans), only nested blocks and closures, so
    no test can cover those statements in a report. Another spelling of the attribute fails rather than go unseen."""
    ranges, lines = [], source.splitlines()
    for number, line in enumerate(lines, 1):
        if (
            re.search(r"#\[\s*(async_trait::)?async_trait\b", line)
            and line.strip() != "#[async_trait]"
        ):
            raise ValueError(
                f"line {number}: an async_trait form rust_coverage.unmapped_ranges doesn't read"
            )
        if line.strip() != "#[async_trait]":
            continue
        start = next(
            (
                n
                for n in range(number + 1, len(lines) + 1)
                if "{" in lines[n - 1]
            ),
            None,
        )
        if start is None:
            continue
        offset = sum(len(text) + 1 for text in lines[: start - 1]) + lines[
            start - 1
        ].index("{")
        ranges.append(
            (number, source.count("\n", 0, matching_brace(source, offset)) + 1)
        )
    return ranges


def inside(line: int, ranges: list[tuple[int, int]]) -> bool:
    return any(start <= line <= end for start, end in ranges)


def line_states(
    segments: list[list], skip: list[tuple[int, int]]
) -> dict[int, bool]:
    """Each instrumented line from a file's merged segments ([line, col, count, has_count, is_entry, is_gap]),
    and whether it ran: a line with counted regions starting on it takes their highest count; otherwise the
    segment governing it (one starting at its first column, else the one running into it) decides, when counted
    and not a gap. Covered when the count is positive. Lines in [skip] don't count."""
    states = {}
    running = None
    by_line: dict[int, list[list]] = {}
    for segment in segments:
        by_line.setdefault(segment[0], []).append(segment)
    for line in range(1, max(by_line, default=0) + 1):
        starts = by_line.get(line, [])
        entries = [s for s in starts if s[3] and s[4] and not s[5]]
        governing = starts[0] if starts and starts[0][1] == 1 else running
        if entries:
            mapped, count = True, max(s[2] for s in entries)
        else:
            mapped = governing is not None and governing[3] and not governing[5]
            count = governing[2] if mapped else 0
        if starts:
            running = starts[-1]
        if mapped and not inside(line, skip):
            states[line] = count > 0
    return states


def line_counts(segments: list[list], skip: list[tuple[int, int]]) -> list[int]:
    """Covered and instrumented lines (line_states)."""
    states = line_states(segments, skip)
    return [sum(states.values()), len(states)]


def files(export: dict, root: Path) -> dict:
    """Per-file covered/total lines and regions of the measured production sources, from a full `llvm-cov
    export`, with the lines that ran (`hit`) and didn't (`missed`): lines from each file's merged segments,
    regions from the functions' code regions (an instantiation's copy of a region is one region); code in
    `#[cfg(test)]` modules is left out of both."""
    data = export["data"][0]
    paths, skips = {}, {}
    for entry in data["files"]:
        try:
            path = (
                Path(entry["filename"]).resolve().relative_to(root).as_posix()
            )
        except ValueError:
            continue
        if MEASURED.fullmatch(path):
            paths[entry["filename"]] = path
            skips[path] = (
                test_ranges((root / path).read_text())
                if (root / path).exists()
                else []
            )
    regions: dict[str, dict[tuple, bool]] = {
        path: {} for path in paths.values()
    }
    for function in data["functions"]:
        for region in function["regions"]:
            (
                start_line,
                start_col,
                end_line,
                end_col,
                count,
                file_id,
                _,
                kind,
            ) = region[:8]
            path = paths.get(function["filenames"][file_id])
            if path is None or kind != 0 or inside(start_line, skips[path]):
                continue
            span = (start_line, start_col, end_line, end_col)
            regions[path][span] = regions[path].get(span, False) or count > 0
    measured = {}
    for entry in data["files"]:
        path = paths.get(entry["filename"])
        if path is None:
            continue
        spans = regions[path]
        states = line_states(entry["segments"], skips[path])
        measured[path] = {
            "lines": [sum(states.values()), len(states)],
            "regions": [sum(spans.values()), len(spans)],
            "hit": sorted(n for n, ran in states.items() if ran),
            "missed": sorted(n for n, ran in states.items() if not ran),
        }
    return {
        path: counts
        for path, counts in measured.items()
        if counts["lines"][1] or counts["regions"][1]
    }


def measure(
    plain: Path,
    work: Path,
    full: Path | None = None,
    jvm: bool = False,
    *,
    target: Path | None = None,
) -> list[dict]:
    """The plain tests' report at [plain]: the workspace's and the local tmux's. With [full], also every test's, the
    Docker harness's and (with [jvm]) the JVM FFI proof's, at [full]. One instrumented build; each kind writes its
    profiles to its own folder, so the plain report is the same whether or not the harness ran."""
    folder = tools()
    profiles = {kind: work / "profiles" / kind for kind in ("plain", "harness")}
    shutil.rmtree(work / "profiles", ignore_errors=True)
    for directory in profiles.values():
        directory.mkdir(parents=True)
    common = dict(
        os.environ,
        RUSTFLAGS="-C instrument-coverage",
        CARGO_TARGET_DIR=str(target if target is not None else work / "target"),
    )
    # `line-tables-only` preserves identical `llvm-cov` line and region maps
    # while cutting debuginfo volume during compilation and linking.
    for key in DEBUGINFO_ENV_VARS:
        if not common.get(key):
            common[key] = "line-tables-only"
    for key in (
        "TNTMUX_DOCKER_HARNESS",
        "TNTMUX_FFI_LIBRARY",
        "TNTMUX_UNIFFI_BINDGEN",
    ):
        common.pop(key, None)
    cargo_args = rust_targets.coverage_cargo_args(jvm=bool(full and jvm))
    workers = test_threads()
    timings = {}

    def step_env(kind, extra_env=None):
        env = dict(
            common,
            LLVM_PROFILE_FILE=str(profiles[kind] / "%p-%m.profraw"),
            **({"TNTMUX_DOCKER_HARNESS": "1"} if kind == "harness" else {}),
        )
        if extra_env:
            env.update(extra_env)
        return env

    def step(name, kind, command, *, extra_env=None, **kwargs):
        started = time.monotonic()
        try:
            return subprocess.run(
                command,
                cwd=ROOT,
                env=step_env(kind, extra_env),
                check=True,
                **kwargs,
            )
        finally:
            timings[name] = round(time.monotonic() - started, 1)
            print(f"rust coverage: {name}, {timings[name]} s", flush=True)

    # Build-time code (proc macros run by rustc under a build that resets the environment) writes default
    # profiles into the working directory: not this run's to measure, and not to leave behind, even when a run fails.
    stray = set(ROOT.glob("default_*.profraw"))
    try:
        built = step(
            "build",
            "plain",
            [
                "cargo",
                "test",
                *cargo_args,
                "--no-run",
                "--message-format=json",
            ],
            capture_output=True,
            text=True,
        )
        binaries = executables(built.stdout)
        if not binaries:
            raise ValueError("no test binaries were built")
        test_binaries = integration_tests(built.stdout)
        bindings = bindings_artifacts(built.stdout) if full and jvm else None
        objects = {"plain": binaries, "full": list(binaries)}

        def run_test_targets(name, kind, pairs, threads):
            selected = []
            for package, target_name in pairs:
                found = test_binaries.get((package, target_name))
                if found is None:
                    raise ValueError(
                        f"missing compiled test binary for {package}/{target_name}"
                    )
                selected.append(found)
            started = time.monotonic()
            try:
                for executable, manifest_dir in selected:
                    subprocess.run(
                        [
                            executable,
                            "--include-ignored",
                            f"--test-threads={threads}",
                        ],
                        cwd=manifest_dir,
                        env=step_env(
                            kind, {"CARGO_MANIFEST_DIR": str(manifest_dir)}
                        ),
                        check=True,
                    )
            finally:
                timings[name] = round(time.monotonic() - started, 1)
                print(f"rust coverage: {name}, {timings[name]} s", flush=True)

        # A plain run's tests need nothing outside the build, so they run in parallel; the ones that start tmux
        # servers are ignored there (rust_targets.py).
        step(
            "workspace tests",
            "plain",
            ["cargo", "test", *cargo_args],
        )
        # Execute the prebuilt local-tmux test binaries directly so Cargo keeps
        # one unified build and exact binary hashes match `objects["plain"]`.
        # Each test creates a private `TMUX_TMPDIR` and `-L` socket.
        run_test_targets(
            "local tmux tests",
            "plain",
            rust_targets.target_pairs(rust_targets.LOCAL_TMUX),
            workers,
        )
        if full:
            # Non-soak harness targets create isolated per-test Docker
            # containers on ephemeral ports; binaries still run sequentially so
            # `smoke`'s `sweep()` never overlaps another binary's containers.
            run_test_targets(
                "harness tests",
                "harness",
                rust_targets.harness_targets(isolated=False),
                workers,
            )
            # Soak tests sample process-global fd/RSS counts and run alone.
            run_test_targets(
                "harness soak tests",
                "harness",
                rust_targets.harness_targets(isolated=True),
                1,
            )
            if jvm:
                ffi_library, uniffi_bindgen = bindings
                # Reuse the unified instrumented cdylib and `uniffi-bindgen`
                # binary so the JVM proof skips a second Cargo compile.
                step(
                    "jvm proof",
                    "harness",
                    [str(ROOT / "scripts/jvm/run-jvm-test.py")],
                    extra_env={
                        "TNTMUX_FFI_LIBRARY": ffi_library,
                        "TNTMUX_UNIFFI_BINDGEN": uniffi_bindgen,
                    },
                )
                objects["full"].append(
                    json.loads(
                        (
                            ROOT / "target/uniffi-kotlin/.tntmux-library.json"
                        ).read_text()
                    )["library"]
                )
    finally:
        for leftover in set(ROOT.glob("default_*.profraw")) - stray:
            leftover.unlink()
    llvm = re.search(
        r"LLVM version (\S+)",
        subprocess.check_output(
            [str(folder / "llvm-cov"), "--version"], text=True
        ),
    ).group(1)
    reports = []
    for name, out, kinds in [
        ("plain", plain, ["plain"]),
        *([("full", full, ["plain", "harness"])] if full else []),
    ]:
        started = time.monotonic()
        merged = work / f"{name}.profdata"
        subprocess.run(
            [
                str(folder / "llvm-profdata"),
                "merge",
                "-sparse",
                *(
                    str(path)
                    for kind in kinds
                    for path in sorted(profiles[kind].glob("*.profraw"))
                ),
                "-o",
                str(merged),
            ],
            check=True,
        )
        arguments = [objects[name][0]] + [
            arg for binary in objects[name][1:] for arg in ("-object", binary)
        ]
        export = json.loads(
            subprocess.check_output(
                [
                    str(folder / "llvm-cov"),
                    "export",
                    "-instr-profile=" + str(merged),
                    "-ignore-filename-regex=" + FOREIGN_PATHS,
                    *arguments,
                ],
                text=True,
            )
        )
        measured = files(export, ROOT)
        timings[name + " report"] = round(time.monotonic() - started, 1)
        report = {
            "schema_version": 2,
            "compiler": pin(),
            "harness": name == "full",
            "jvm": name == "full" and jvm,
            "llvm": llvm,
            "scope": "lines and regions of the production crates' sources, without their test modules; not branches",
            "files": measured,
            "timings": dict(timings),
        }
        if name == "full":
            report["harness_image"] = os.environ.get("TNTMUX_HARNESS_IMAGE")
        write_json(out, report)
        reports.append(report)
    return reports


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    sub = parser.add_subparsers(dest="action", required=True)
    run = sub.add_parser("measure")
    run.add_argument("--plain", required=True, help="the plain tests' report")
    run.add_argument(
        "--work", type=Path, help="override profile and build storage"
    )
    run.add_argument(
        "--harness",
        metavar="REPORT",
        help="also run the tests gated on the Docker harness: every test's report",
    )
    run.add_argument(
        "--jvm",
        action="store_true",
        help="also run the JVM FFI harness against the instrumented library",
    )
    args = parser.parse_args()
    if args.jvm and not args.harness:
        sys.exit(
            "--jvm needs --harness: the JVM FFI harness runs against the Docker harness"
        )
    # CI keeps the instrumented build beside its regular Cargo target. Raw
    # profiles stay in the checkout, where each measurement recreates them.
    cargo_target = os.environ.get("CARGO_TARGET_DIR")
    target = None
    if (
        args.work is None
        and os.environ.get("GITHUB_ACTIONS") == "true"
        and cargo_target
    ):
        target = Path(f"{Path(cargo_target)}-coverage")
    for report in measure(
        Path(args.plain),
        args.work if args.work is not None else ROOT / ".ci" / "rust-coverage",
        args.harness and Path(args.harness),
        args.jvm,
        target=target,
    ):
        print(
            "every test's" if report["harness"] else "the plain tests'",
            "report:",
            ", ".join(
                f"{metric} {sum(f[metric][0] for f in report['files'].values())}/{sum(f[metric][1] for f in report['files'].values())}"
                for metric in METRICS
            ),
        )


if __name__ == "__main__":
    main()
