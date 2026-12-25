#!/usr/bin/env python3
"""Compares two termlibs' libvterm, each with its native patches applied, at an upgrade: what seeded streams of
writes and resizes leave on the screen and in scrollback, and what a few named cases' callbacks see.

    libvterm-compare.py OLD NEW [--seeds N] [--sanitized N] [--timeout SECONDS]

OLD and NEW are trees holding termlib's lib/src/main/cpp, such as two of termlib-queue.py's scratch clones: one from
`import`, the other from `import` then `rebase` (docs/termlib.md, "Upgrading termlib"). Each is compiled with
scripts/android/libvterm-compare.c twice: optimized for --seeds seeds (default 10000), and with AddressSanitizer and
UndefinedBehaviorSanitizer for the first --sanitized of them (default 1000). A seed or case that crashes, or prints
nothing for --timeout seconds (default 10), is reported, and the run carries on after it.

Per seed it reports whether the final screen and cursor match, and the lines pushed to scrollback (all, and those
with text). Where the same lines are pushed, it also compares their order among the moves; where they differ, the
named cases show the order. Each case prints its callbacks. The differences are for a person to judge against
upstream's changes. The exit status is 1 when either tree fails to build, or NEW crashes or hangs; a failure after
the last seed (a sanitizer's leak report at exit) is reported as at exit. CC picks the compiler (default cc).
Nothing is run from inside OLD or NEW: their sources are only compiled, into a temporary directory."""

from __future__ import annotations

import argparse
import collections
import os
from pathlib import Path
import selectors
import shlex
import subprocess
import sys
import tempfile

HARNESS = Path(__file__).resolve().with_suffix(".c")
LIBVTERM = "lib/src/main/cpp/libvterm"
OPTIMIZED = ["-O2"]
SANITIZED = [
    "-O1",
    "-g",
    "-fsanitize=address,undefined",
    "-fno-sanitize-recover=undefined",
    "-fno-omit-frame-pointer",
]
EXAMPLES = 5


class BuildError(Exception):
    pass


def build(tree: Path, out: Path, flags: list[str]) -> Path:
    """The harness compiled against TREE's libvterm, at OUT."""
    sources = sorted((tree / LIBVTERM / "src").glob("*.c"))
    if not sources:
        raise BuildError(f"{tree} has no {LIBVTERM}/src/*.c")
    compiler = shlex.split(os.environ.get("CC") or "cc")
    command = [
        *compiler,
        "-std=gnu11",
        "-w",
        *flags,
        "-I",
        str(tree / LIBVTERM / "include"),
        "-I",
        str(tree / LIBVTERM / "src"),
        *map(str, sources),
        str(HARNESS),
        "-o",
        str(out),
    ]
    built = subprocess.run(command, capture_output=True, text=True)
    if built.returncode:
        raise BuildError(
            f"{shlex.join(command[:1])} failed for {tree}:\n{built.stderr[-4000:]}"
        )
    return out


def lines_of(argv: list[str], timeout: float) -> tuple[list[str], str | None]:
    """The lines ARGV prints, and how it ended: `None` when it exits 0, `"hung"` when it prints nothing for TIMEOUT
    seconds, or its exit and the first line its sanitizer or libvterm printed."""
    with tempfile.TemporaryFile() as errors:
        process = subprocess.Popen(argv, stdout=subprocess.PIPE, stderr=errors)
        lines: list[str] = []
        pending = b""
        with selectors.DefaultSelector() as selector:
            selector.register(process.stdout, selectors.EVENT_READ)
            while True:
                if not selector.select(timeout):
                    process.kill()
                    process.wait()
                    process.stdout.close()
                    return lines, "hung"
                chunk = os.read(process.stdout.fileno(), 65536)
                if not chunk:
                    break
                *complete, pending = (pending + chunk).split(b"\n")
                lines.extend(line.decode(errors="replace") for line in complete)
        process.stdout.close()
        code = process.wait()
        if code == 0:
            return lines, None
        errors.seek(0)
        said = [
            line.strip()
            for line in errors.read().decode(errors="replace").splitlines()
            if line.strip()
        ]
        first = next(
            (
                line
                for line in said
                if "ERROR" in line or "runtime error" in line
            ),
            said[0] if said else "",
        )
        return lines, f"exit {code}" + (f": {first}" if first else "")


AT_EXIT = -1


def run_seeds(
    binary: Path, first: int, count: int, timeout: float
) -> tuple[dict[int, str], dict[int, str]]:
    """{seed: its line} and {seed: how it failed}, carrying on past each seed that crashes or hangs. A failure once
    every seed has printed is AT_EXIT's."""
    results: dict[int, str] = {}
    failures: dict[int, str] = {}
    start, end = first, first + count
    while start < end:
        lines, ended = lines_of(
            [str(binary), "seeds", str(start), str(end - start)], timeout
        )
        for line in lines:
            fields = line.split()
            if len(fields) >= 2 and fields[0] == "seed":
                results[int(fields[1])] = line
                start = int(fields[1]) + 1
        if ended is None:
            break
        failures[start if start < end else AT_EXIT] = ended
        start += 1
    return results, failures


def fields(line: str) -> dict[str, str]:
    """A seed line's values: screen, pushes (count hash), text (count hash), events."""
    words = line.split()
    return {
        "screen": words[3],
        "pushes": words[5],
        "pushes_hash": words[6],
        "text": words[8],
        "text_hash": words[9],
        "events": words[11],
    }


def difference(old: str, new: str) -> str | None:
    """How a seed's two lines differ, or None."""
    if old == new:
        return None
    a, b = fields(old), fields(new)
    kinds = []
    if a["screen"] != b["screen"]:
        kinds.append("screen or cursor")
    if (a["pushes"], a["pushes_hash"]) != (b["pushes"], b["pushes_hash"]):
        count = (
            "more"
            if int(b["pushes"]) > int(a["pushes"])
            else "fewer"
            if int(b["pushes"]) < int(a["pushes"])
            else "as many"
        )
        lines = (
            "lines with text"
            if (a["text"], a["text_hash"]) != (b["text"], b["text_hash"])
            else "blank lines only"
        )
        kinds.append(f"scrollback: {count}, {lines}")
    elif a["events"] != b["events"]:
        kinds.append("scrollback pushed in another order among the moves")
    return "; ".join(kinds) or "other"


def compare_seeds(
    old: dict[int, str], new: dict[int, str]
) -> dict[str, list[int]]:
    kinds: dict[str, list[int]] = collections.defaultdict(list)
    for seed in sorted(old.keys() & new.keys()):
        kinds[difference(old[seed], new[seed]) or "identical"].append(seed)
    return dict(kinds)


def report_seeds(
    label: str, old: tuple[dict, dict], new: tuple[dict, dict], out
) -> None:
    kinds = compare_seeds(old[0], new[0])
    print(f"{label}: {sum(map(len, kinds.values()))} seeds compared", file=out)
    for kind, seeds in sorted(
        kinds.items(), key=lambda item: (item[0] != "identical", -len(item[1]))
    ):
        examples = (
            ""
            if kind == "identical"
            else " (e.g. seeds " + ", ".join(map(str, seeds[:EXAMPLES])) + ")"
        )
        print(f"  {kind}: {len(seeds)}{examples}", file=out)
    for side, (_, failures) in (("OLD", old), ("NEW", new)):
        for seed, how in sorted(failures.items())[:EXAMPLES]:
            print(
                f"  {side} {'at exit' if seed == AT_EXIT else f'seed {seed}'}: {how}",
                file=out,
            )
        if len(failures) > EXAMPLES:
            print(
                f"  {side}: {len(failures) - EXAMPLES} more failing seeds",
                file=out,
            )


def report_cases(old: Path, new: Path, timeout: float, out) -> bool:
    """Prints each case's callbacks where they differ; whether NEW crashed or hung in any."""
    names, _ = lines_of([str(new), "cases"], timeout)
    failed = False
    for name in names:
        old_lines, old_end = lines_of([str(old), "case", name], timeout)
        new_lines, new_end = lines_of([str(new), "case", name], timeout)
        failed |= new_end is not None
        if (old_lines, old_end) == (new_lines, new_end):
            print(f"case {name}: the same", file=out)
            continue
        print(f"case {name}:", file=out)
        for side, lines, end in (
            ("OLD", old_lines, old_end),
            ("NEW", new_lines, new_end),
        ):
            print(
                f"  {side}: " + " | ".join(lines + ([end] if end else [])),
                file=out,
            )
    return failed


def main(argv: list[str] | None = None, out=sys.stdout) -> int:
    parser = argparse.ArgumentParser(
        description=__doc__,
        formatter_class=argparse.RawDescriptionHelpFormatter,
    )
    parser.add_argument("old", type=Path)
    parser.add_argument("new", type=Path)
    parser.add_argument("--seeds", type=int, default=10000)
    parser.add_argument("--sanitized", type=int, default=1000)
    parser.add_argument("--timeout", type=float, default=10.0)
    args = parser.parse_args(argv)
    with tempfile.TemporaryDirectory() as work:
        builds: dict[tuple[str, Path], Path] = {}

        def binary(name: str, tree: Path, flags: list[str]) -> Path:
            key = (name, tree.resolve())
            if key not in builds:
                builds[key] = build(
                    tree, Path(work) / f"{name}-{len(builds)}", flags
                )
            return builds[key]

        try:
            old, new = (
                binary("optimized", args.old, OPTIMIZED),
                binary("optimized", args.new, OPTIMIZED),
            )
        except BuildError as error:
            print(error, file=out)
            return 1
        failed = report_cases(old, new, args.timeout, out)
        old_runs = run_seeds(old, 0, args.seeds, args.timeout)
        new_runs = run_seeds(new, 0, args.seeds, args.timeout)
        report_seeds("optimized", old_runs, new_runs, out)
        failed |= bool(new_runs[1])
        if args.sanitized:
            try:
                old, new = (
                    binary("sanitized", args.old, SANITIZED),
                    binary("sanitized", args.new, SANITIZED),
                )
            except BuildError as error:
                print(error, file=out)
                return 1
            new_runs = run_seeds(new, 0, args.sanitized, args.timeout)
            report_seeds(
                "sanitized",
                run_seeds(old, 0, args.sanitized, args.timeout),
                new_runs,
                out,
            )
            failed |= bool(new_runs[1])
    return 1 if failed else 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
