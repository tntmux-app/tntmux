#!/usr/bin/env python3
"""The coverage gate (docs/coverage.md, "The gate").

`check` reads a run's coverage reports and fails when:
- the change's own executable lines are less covered than `patch` in scripts/ci/coverage-floors.json. A line with
  branches counts only when every branch was taken; a line without branches counts when it ran (Codecov's count);
- the total, or a critical module, falls under its floor there.

The app's report is the JaCoCo XML of its host tests (`:coverageHost`, scripts/android/run-coverage.sh). Only
the tree's own source files count: JaCoCo also lists, under our packages, the library sources Kotlin inlines into
our classes. So that every file is found, each one's `package` must match its directory.
The optional Kotlin `critical_sources` map selects the source files each critical floor covers.

The crates' reports are rust_coverage.py's (scripts/ci/run-rust-coverage.sh): lines and regions of the production
crates, without their test code. The plain tests' report, which needs no Docker, meets the `rust` floors; the report of
every test, the Docker harness's and the JVM FFI proof's included, meets `rust_harness`'s. When both are given, the
patch counts every test's. Stable Rust measures no branches, so a changed Rust line counts when it ran.

`report` writes the same summary without the patch, and never fails (the nightly's). `propose` prints the
floors 1 point under a measurement (one decimal, rounded down, at most 99), for setting or raising them by hand;
lowering one takes a maintainer's approval.
"""

import argparse
import json
import os
from pathlib import Path, PurePosixPath
import re
import subprocess
import sys
import xml.etree.ElementTree as ET

import android_sources
import rust_coverage

ROOT = Path(__file__).resolve().parents[2]
FLOORS = "scripts/ci/coverage-floors.json"
KOTLIN = android_sources.APP_KOTLIN
RUST = [f"crates/{crate}/src" for crate in rust_coverage.CRATES]
# Test support crates are outside the production coverage scope (coverage-exclusions.json).
RUST_TEST_CRATES = rust_coverage.TEST_CRATES
# Each language's source roots and files, its counters (the first is lines) and their names in the summary.
LANGUAGES = {
    "kotlin": {
        "files": "*.kt",
        "metrics": {"line": "Lines", "branch": "Branches"},
        "name": "App",
    },
    "rust": {
        "roots": RUST,
        "files": "*.rs",
        "metrics": {"line": "Lines", "region": "Regions"},
        "name": "Crates",
    },
}
# Each set of floors: the language its report measures, and its name in the summary.
FLOOR_SETS = {
    "kotlin": ("kotlin", "App"),
    "rust": ("rust", "Crates"),
    "rust_harness": ("rust", "Crates, with the harness"),
}
LISTED = 30


class Report:
    """One language's measurement: each source file's executable lines (number: counts for the patch) and counters."""

    def __init__(self, language, lines, counters, strays=(), floors=None):
        self.language, self.lines, self.counters, self.strays = (
            language,
            lines,
            counters,
            sorted(strays),
        )
        # Which floors it meets (FLOOR_SETS): its language's, or the harness's for every Rust test.
        self.floors = floors or language


def kotlin_hit(covered_instructions, missed_branches):
    """Codecov's count: a line with branches only when every branch ran (none missed); one without, when it ran."""
    return covered_instructions > 0 and missed_branches == 0


def kotlin(path, root=None):
    """The app's JaCoCo XML report, as a Report of the tree's own source files."""
    root = root or ROOT
    source_index = {}
    roots = android_sources.source_roots(root)
    for directory in roots:
        for file in (root / directory).rglob("*.kt"):
            key = file.relative_to(root / directory).as_posix()
            name = file.relative_to(root).as_posix()
            if key in source_index:
                raise ValueError(
                    f"ambiguous JaCoCo source {key}: {source_index[key]}, {name}"
                )
            source_index[key] = name
    lines, counters, strays = {}, {}, []
    for package in ET.parse(path).getroot().iter("package"):
        for source in package.iter("sourcefile"):
            # A source in the root package has the empty package name.
            key = "/".join(
                part
                for part in (package.get("name"), source.get("name"))
                if part
            )
            name = source_index.get(key)
            if name is None:
                strays.append(f"{KOTLIN}/{key}")
                continue
            if name in lines:
                raise ValueError(f"{path}: duplicate JaCoCo source {name}")
            lines[name] = {
                int(line.get("nr")): kotlin_hit(
                    int(line.get("ci")), int(line.get("mb"))
                )
                for line in source.iter("line")
            }
            found = {
                counter.get("type"): counter
                for counter in source.iter("counter")
            }
            counters[name] = {
                kind: [
                    int(found[key].get("covered")),
                    int(found[key].get("covered"))
                    + int(found[key].get("missed")),
                ]
                if key in found
                else [0, 0]
                for kind, key in (("line", "LINE"), ("branch", "BRANCH"))
            }
    unmeasured = [
        directory
        for directory in roots
        if any(
            name.startswith(directory + "/") for name in source_index.values()
        )
        and not any(name.startswith(directory + "/") for name in lines)
    ]
    if not lines or unmeasured:
        raise ValueError(
            f"{path}: the report has none of {', '.join(unmeasured) or 'the app'}'s source files"
        )
    return Report("kotlin", lines, counters, strays)


def rust(path, root=None):
    """A crates' report (rust_coverage.py measure), as a Report of the tree's source files: the plain tests', or
    every test's, the Docker harness's and the JVM FFI proof's included."""
    root = root or ROOT
    report = json.loads(Path(path).read_text())
    if report.get("schema_version") != 2:
        raise ValueError(
            f"{path}: not a rust_coverage.py report this gate reads (schema 2)"
        )
    if bool(report.get("harness")) != bool(report.get("jvm")):
        raise ValueError(
            f"{path}: measured with the Docker harness but not the JVM tests, or the reverse: neither "
            "floor set holds it (scripts/ci/run-rust-coverage.sh)"
        )
    lines, counters, strays = {}, {}, []
    for name, measured in report["files"].items():
        if not (root / name).is_file():
            strays.append(name)
            continue
        lines[name] = {
            **{number: True for number in measured["hit"]},
            **{number: False for number in measured["missed"]},
        }
        counters[name] = {
            "line": measured["lines"],
            "region": measured["regions"],
        }
    unmeasured = [
        source
        for source in RUST
        if not any(name.startswith(source + "/") for name in lines)
    ]
    if unmeasured:
        raise ValueError(
            f"{path}: the report has none of {', '.join(unmeasured)}'s source files"
        )
    return Report(
        "rust",
        lines,
        counters,
        strays,
        "rust_harness" if report["harness"] else "rust",
    )


def test_source(path):
    """A Rust source of test code alone: a test module coverage-exclusions.json names, which `rust_coverage.MEASURED`
    leaves out."""
    return (
        re.search(rust_coverage.TEST_MODULES, path.partition("/src/")[2])
        is not None
    )


def source_roots(language, root):
    return android_sources.source_roots(root) if language == "kotlin" else RUST


def absent_sources(report, root=None):
    """The language's source files the report doesn't list: those without code, or a measurement that missed them."""
    root = root or ROOT
    settings = LANGUAGES[report.language]
    files = {
        str(p.relative_to(root))
        for source in source_roots(report.language, root)
        for p in (root / source).rglob(settings["files"])
    }
    return sorted(
        path for path in files - report.lines.keys() if not test_source(path)
    )


def unread_sources(root=None):
    """Production sources outside the roots the gate reads: the app's other source sets, or a crate's that
    rust_coverage.py doesn't measure. The build would ship them, but no diff would count them."""
    root = root or ROOT
    found = [
        root / path
        for path in android_sources.source_paths(root)
        if android_sources.unsupported_production_source(path)
    ]
    found += [
        path
        for crate in sorted((root / "crates").glob("*/"))
        if crate.name not in RUST_TEST_CRATES
        for path in (crate / "src").rglob("*.rs")
    ]
    read = [root / source for source in RUST]
    return sorted(
        str(path.relative_to(root))
        for path in found
        if not any(path.is_relative_to(source) for source in read)
    )


def misplaced_packages(root=None):
    """App source files whose `package` isn't their directory, so the report would list them under another path, or
    is outside `com.tntmux`, the package JaCoCo instruments for Robolectric (RobolectricPlugin.java)."""
    root = root or ROOT
    wrong = []
    for directory in android_sources.source_roots(root):
        for path in sorted((root / directory).rglob("*.kt")):
            declared = re.search(
                r"^package\s+([\w.]+)", path.read_text(), re.MULTILINE
            )
            expected = ".".join(path.parent.relative_to(root / directory).parts)
            package = declared.group(1) if declared else ""
            if package != expected or not (
                package == "com.tntmux" or package.startswith("com.tntmux.")
            ):
                wrong.append(str(path.relative_to(root)))
    return wrong


def changed_lines(start, roots, worktree=False, root=None, *, diff_roots=None):
    """The lines a change adds or alters under roots, by file: from `git diff -U0` between start and HEAD (or the
    working tree, with untracked files whole). A renamed file's unchanged lines and a deleted file's aren't changes.
    The diff's form is fixed whatever the user's git settings, and a file header it can't read fails."""
    root = root or ROOT
    # Every file as text, hunks never merged, and no environment that widens them or diffs another way.
    env = {
        key: value
        for key, value in os.environ.items()
        if key not in ("GIT_DIFF_OPTS", "GIT_EXTERNAL_DIFF")
    }
    diff = subprocess.check_output(
        [
            "git",
            "-c",
            "core.quotePath=false",
            "diff",
            "-U0",
            "--inter-hunk-context=0",
            "--text",
            "--no-color",
            "--no-ext-diff",
            "--no-textconv",
            "--src-prefix=a/",
            "--dst-prefix=b/",
            "--find-renames",
            start,
            *([] if worktree else ["HEAD"]),
            "--",
            *(diff_roots or roots),
        ],
        cwd=root,
        env=env,
        text=True,
    )
    lines, path, header = {}, None, False
    for text in diff.split("\n"):
        if text.startswith("diff --git "):
            path, header = None, True
        elif header and text.startswith(("Binary files ", "GIT binary patch")):
            raise ValueError("a binary diff hides its lines: " + text)
        elif header and text.startswith("+++ "):
            if text != "+++ /dev/null" and not text.startswith("+++ b/"):
                raise ValueError("unreadable diff header: " + text)
            # Git ends a name holding a space with a tab; a name holding a tab is quoted, so fails above.
            path = (
                text[6:].removesuffix("\t")
                if text.startswith("+++ b/")
                else None
            )
        elif text.startswith("@@"):
            header = False
            if path and any(
                path.startswith(directory + "/") for directory in roots
            ):
                first, count = re.match(
                    r"@@ -\S+ \+(\d+)(?:,(\d+))? @@", text
                ).groups()
                first, count = int(first), 1 if count is None else int(count)
                if count:
                    lines.setdefault(path, set()).update(
                        range(first, first + count)
                    )
    if worktree:
        untracked = subprocess.check_output(
            [
                "git",
                "ls-files",
                "-z",
                "--others",
                "--exclude-standard",
                "--",
                *roots,
            ],
            cwd=root,
            text=True,
        ).split("\0")
        for path in filter(None, untracked):
            lines[path] = set(
                range(1, len((root / path).read_text().splitlines()) + 1)
            )
    # Each changed file is one the report can name: a path read wrongly would pass as unmeasured.
    unread = sorted(path for path in lines if not (root / path).is_file())
    if unread:
        raise ValueError(
            "changed paths that aren't files in the tree: " + ", ".join(unread)
        )
    return lines


def kotlin_changes(start, worktree=False):
    roots = source_roots("kotlin", ROOT)
    old_paths = subprocess.check_output(
        ["git", "ls-tree", "-r", "-z", "--name-only", start, "--", "android"],
        cwd=ROOT,
        text=True,
    )
    # Rename tracking needs the old production root, even when all its files
    # moved. Keep test and independently measured roots outside the diff.
    previous = {
        android_sources.covered_root(path)
        for path in old_paths.split("\0")
        if path.endswith(".kt")
    }
    return (
        changed_lines(
            start,
            roots,
            worktree=worktree,
            diff_roots=sorted(set(roots) | (previous - {None})),
        )
        if roots
        else {}
    )


def patch_reports(reports):
    """The reports a change's lines are counted against: every test's crates report rather than the plain one."""
    harness = any(report.floors == "rust_harness" for report in reports)
    return [
        report
        for report in reports
        if not (harness and report.floors == "rust")
    ]


def patch(changed, reports):
    """(executable changed lines, the uncovered ones as (path, line)), over every report."""
    counted, uncovered = 0, []
    for report in reports:
        for path in sorted(changed):
            measured = report.lines.get(path, {})
            for number in sorted(changed[path] & measured.keys()):
                counted += 1
                if not measured[number]:
                    uncovered.append((path, number))
    return counted, uncovered


def statement(line):
    """Whether a Rust line could be a statement: not blank, a comment, an attribute, braces alone, or a declaration."""
    text = line.strip()
    return (
        bool(text.strip("{}();,"))
        and not text.startswith(("//", "#["))
        and not (
            re.match(r"(pub(\([^)]*\))?\s+)?(async\s+)?fn\b", text)
            and text.endswith(";")
        )
    )


def unmapped(changed, reports, root=None):
    """The changed Rust lines of code that the report can't have: inside `#[async_trait]` items, which rustc's
    coverage doesn't map (rust_coverage.unmapped_ranges). Listed for review, not counted in the patch."""
    root = root or ROOT
    found = {}
    for report in reports:
        if report.language != "rust":
            continue
        for path in sorted(changed):
            if (
                not any(path.startswith(source + "/") for source in RUST)
                or not (root / path).is_file()
            ):
                continue
            source = (root / path).read_text()
            ranges, tests, lines = (
                rust_coverage.unmapped_ranges(source),
                rust_coverage.test_ranges(source),
                source.splitlines(),
            )
            code = [
                number
                for number in sorted(changed[path])
                if number not in report.lines.get(path, {})
                and rust_coverage.inside(number, ranges)
                and not rust_coverage.inside(number, tests)
                and number <= len(lines)
                and statement(lines[number - 1])
            ]
            if code:
                found[path] = code
    return found


def meets(counter, floor):
    """covered/total at or above floor percent, exactly; nothing measured meets any floor."""
    covered, total = counter
    return not total or covered * 1000 >= round(floor * 10) * total


def under(path, prefix):
    return path == prefix or path.startswith(prefix + "/")


def critical_files(report, key, sources, absent):
    files = set()
    for source in sources:
        measured = {path for path in report.counters if under(path, source)}
        if not measured:
            raise ValueError(
                f"critical module {key}: {source} matches no measured {report.language} source"
            )
        missing = [path for path in absent if under(path, source)]
        if missing:
            raise ValueError(
                f"critical module {key}: sources missing from the {report.language} report: "
                + ", ".join(missing)
            )
        files.update(measured)
    return files


def in_critical_group(path, label, language, selectors=None):
    if selectors is not None:
        return any(under(path, selector) for selector in selectors)
    # Keep legacy Kotlin critical floors attached to their package across project moves.
    if language == "kotlin" and label.startswith(KOTLIN + "/"):
        directory = android_sources.covered_root(path)
        if directory:
            path = KOTLIN + path[len(directory) :]
    return under(path, label)


def total(report, prefix=None, *, sources=None, absent=()):
    """Sum the report, a legacy critical prefix, or an explicit critical source union."""
    files = (
        critical_files(report, prefix, sources, absent)
        if sources is not None
        else [
            path
            for path in report.counters
            if prefix is None
            or in_critical_group(path, prefix, report.language)
        ]
    )
    if not files:
        raise ValueError(
            f"critical module {prefix} matches no measured {report.language} source: point "
            f"{FLOORS} at where it moved"
        )
    metrics = LANGUAGES[report.language]["metrics"]
    return {
        metric: [
            sum(report.counters[path][metric][i] for path in files)
            for i in (0, 1)
        ]
        for metric in metrics
    }


def check_critical_sources(critical, sources):
    shape = ValueError(
        f"{FLOORS}: kotlin critical_sources must name every critical key with a nonempty source list"
    )
    if not isinstance(sources, dict) or set(sources) != set(critical):
        raise shape
    for key, selectors in sources.items():
        if not isinstance(selectors, list) or not selectors:
            raise shape
        for selector in selectors:
            if (
                not isinstance(selector, str)
                or PurePosixPath(selector).as_posix() != selector
                or ".." in PurePosixPath(selector).parts
                or not android_sources.covered_root(selector)
            ):
                raise ValueError(
                    f"{FLOORS}: {key} has an invalid Kotlin production source selector: {selector!r}"
                )
        if len(set(selectors)) != len(selectors):
            raise ValueError(
                f"{FLOORS}: {key} has a duplicate Kotlin source selector"
            )


def load_floors(path=None):
    floors = json.loads((path or ROOT / FLOORS).read_text())
    if floors.get("schema_version") != 2 or set(floors) - {
        "schema_version",
        "patch",
        *FLOOR_SETS,
    }:
        raise ValueError(f"{FLOORS}: unknown schema or key")
    if not 0 < floors.get("patch", 0) <= 100:
        raise ValueError(f"{FLOORS}: patch must be a percentage")
    for key in set(floors) & set(FLOOR_SETS):
        metrics = set(LANGUAGES[FLOOR_SETS[key][0]]["metrics"])
        shape = ValueError(
            f"{FLOORS}: {key} needs a total and critical modules, each with {sorted(metrics)}"
        )
        section = floors[key]
        required = {"total", "critical"}
        allowed = required | (
            {"critical_sources"} if key == "kotlin" else set()
        )
        if (
            not isinstance(section, dict)
            or not required <= set(section) <= allowed
            or not isinstance(section["critical"], dict)
        ):
            raise shape
        if "critical_sources" in section:
            check_critical_sources(
                section["critical"], section["critical_sources"]
            )
        entries = [section["total"], *section["critical"].values()]
        if any(set(entry) != metrics for entry in entries):
            raise shape
        if any(
            not 0 <= value <= 99 or round(value * 10) != value * 10
            for e in entries
            for value in e.values()
        ):
            raise ValueError(
                f"{FLOORS}: a floor is a percentage from 0 to 99, to one decimal"
            )
    return floors


def module(path):
    """A critical module's name in the summary: its path under its language's source root."""
    for directory in [KOTLIN, *RUST]:
        if path.startswith(directory + "/"):
            return path[len(directory) + 1 :]
    return path


def percent(counter, decimals=2):
    """covered/total as a percentage rounded down, so a value under a floor never prints as the floor."""
    covered, total = counter
    if not total:
        return "none"
    scaled = covered * 100 * 10**decimals // total
    return f"{scaled // 10**decimals}.{scaled % 10**decimals:0{decimals}d}%"


def summarize(reports, floors, changed=None):
    """(Markdown, the failures): the patch (when changed is given) and each language's total and critical modules."""
    failures, text = [], ["## Coverage", ""]
    if changed is not None:
        counted_lines, uncovered = patch(changed, patch_reports(reports))
        needed = floors["patch"]
        if counted_lines:
            covered = counted_lines - len(uncovered)
            text.append(
                f"**Patch:** {covered} of {counted_lines} changed executable lines covered, "
                f"{percent((covered, counted_lines), 1)} (at least {needed}%)."
            )
            if covered * 100 < needed * counted_lines:
                failures.append(
                    f"patch coverage {percent((covered, counted_lines), 1)} is under {needed}%"
                )
        else:
            text.append("**Patch:** no changed executable lines.")
        hidden = unmapped(changed, patch_reports(reports))
        if hidden:
            text += [
                "",
                "**Changed, but no coverage report can see them** (`#[async_trait]` bodies, which rustc's "
                "coverage doesn't map; not counted, so review their tests): "
                + ", ".join(
                    f"`{path}`: {', '.join(map(str, numbers))}"
                    for path, numbers in hidden.items()
                )
                + ".",
            ]
        if uncovered:
            text += [
                "",
                "Changed lines not covered (a Kotlin line with branches counts only when every branch ran; "
                "a Rust line when it ran):",
            ]
            for path, number in uncovered[:LISTED]:
                source = (
                    (ROOT / path)
                    .read_text()
                    .splitlines()[number - 1]
                    .strip()[:100]
                )
                text.append(f"- `{path}:{number}`: `{source}`")
            if len(uncovered) > LISTED:
                text.append(f"- and {len(uncovered) - LISTED} more")
        text.append("")
    for report in reports:
        language = LANGUAGES[report.language]
        metrics, name = language["metrics"], FLOOR_SETS[report.floors][1]
        entries = floors[report.floors]
        sources = entries.get("critical_sources", {})
        absent = absent_sources(report)
        text += [
            "| "
            + name
            + " | "
            + " | ".join(f"{name} | Floor" for name in metrics.values())
            + " |",
            "|---" * (1 + 2 * len(metrics)) + "|",
        ]
        for label, prefix, floor in [
            ("Total", None, entries["total"]),
            *(
                (f"`{module(key)}`", key, value)
                for key, value in sorted(entries["critical"].items())
            ),
        ]:
            measured = total(
                report, prefix, sources=sources.get(prefix), absent=absent
            )
            cells = []
            for metric in metrics:
                (covered, counted), shown = (
                    measured[metric],
                    percent(measured[metric]),
                )
                shown += f" ({covered}/{counted})" if counted else ""
                cells += [
                    shown,
                    f"{floor[metric]}%" if metric in floor else "–",
                ]
                if metric in floor and not meets(
                    measured[metric], floor[metric]
                ):
                    failures.append(
                        f"{name} {label.strip('`')} {metrics[metric].lower()} {shown} is "
                        f"under its floor, {floor[metric]}%"
                    )
            text.append(f"| {label} | " + " | ".join(cells) + " |")
        if report.strays:
            text += [
                "",
                f"Not counted: {len(report.strays)} sources the report lists outside the measured sources"
                + (
                    ": library code Kotlin inlined into our classes, and the modules coverage-exclusions.json "
                    "leaves out."
                    if report.language == "kotlin"
                    else "."
                ),
            ]
        touched = [path for path in absent if path in (changed or {})]
        if touched:
            text += [
                "",
                "**Changed, but not in the report** (no code, or not measured): "
                + ", ".join(f"`{p}`" for p in touched)
                + ".",
            ]
        if len(absent) > len(touched):
            text += [
                "",
                "Not in the report (no code, or not measured): "
                + ", ".join(f"`{p}`" for p in absent if p not in touched)
                + ".",
            ]
        text.append("")
    text += [f"- **FAILED:** {failure}" for failure in failures]
    return "\n".join(text).rstrip() + "\n", failures


def surviving_kotlin_sources(since, root):
    """Pair covered base sources with their current paths after Git renames."""
    base = subprocess.check_output(
        ["git", "ls-tree", "-rz", "--name-only", since, "--", "android"],
        cwd=root,
        text=True,
    )
    changes = subprocess.check_output(
        [
            "git",
            "diff",
            "--find-renames",
            "--diff-filter=R",
            "--name-status",
            "-z",
            since,
            "--",
        ],
        cwd=root,
        text=True,
    ).split("\0")
    # Each rename record contains its status, old path, and new path.
    renames = dict(zip(changes[1::3], changes[2::3]))
    head = set(android_sources.source_paths(root))
    for path in base.split("\0"):
        if path.endswith(".kt") and android_sources.covered_root(path):
            current = renames.get(path, path)
            if current in head or (
                path in renames and (root / current).is_file()
            ):
                yield path, current


def lowered(floors, since, root=None):
    """The floors (and patch) this change lowers against its base's, each of which needs a maintainer's approval."""
    root = root or ROOT
    found = subprocess.run(
        ["git", "show", f"{since}:{FLOORS}"],
        cwd=root,
        capture_output=True,
        text=True,
    )
    if found.returncode:
        return []
    before = json.loads(found.stdout)
    if before.get("schema_version") == 1 and "rust" in before:
        # Schema 1's crates floors were every test's, the harness's included: schema 2's rust_harness.
        before["rust_harness"] = before.pop("rust")
    changes = (
        [f"patch {before['patch']}% to {floors['patch']}%"]
        if floors["patch"] < before.get("patch", 0)
        else []
    )
    kotlin_sources = None
    for language in sorted(set(floors) & set(before) & set(FLOOR_SETS)):
        old, new = before[language], floors[language]
        critical = dict(new["critical"])
        new_sources = new.get("critical_sources", {})
        for label in old["critical"]:
            old_selectors = old.get("critical_sources", {}).get(label)
            current_label = label
            if label not in critical:
                # A Rust module moves from name.rs to name/mod.rs and its children.
                if language in ("rust", "rust_harness") and label.endswith(
                    ".rs"
                ):
                    directory = label.removesuffix(".rs")
                    if (
                        directory in critical
                        and (root / directory / "mod.rs").is_file()
                        and not (root / label).exists()
                    ):
                        critical[label] = critical[directory]
                        continue
                # A label can change when its explicit selectors and floors carry over.
                if old_selectors is None:
                    continue
                replacements = [
                    new_label
                    for new_label, selectors in new_sources.items()
                    if new_label not in old["critical"]
                    and set(selectors) == set(old_selectors)
                ]
                if len(replacements) != 1:
                    continue
                current_label = replacements[0]
                critical[label] = critical[current_label]
            if language == "kotlin":
                if kotlin_sources is None:
                    kotlin_sources = list(surviving_kotlin_sources(since, root))
                new_selectors = new_sources.get(current_label)
                removed = sorted(
                    current
                    for base, current in kotlin_sources
                    if in_critical_group(base, label, language, old_selectors)
                    and not (
                        current.endswith(".kt")
                        and android_sources.covered_root(current)
                        and in_critical_group(
                            current, current_label, language, new_selectors
                        )
                    )
                )
                if removed:
                    changes.append(
                        f"{language} {module(label)} critical sources removed: "
                        + ", ".join(removed)
                    )
        for label, previous, current in [
            ("total", old["total"], new["total"]),
            *(
                (module(key), value, critical.get(key, {}))
                for key, value in old["critical"].items()
            ),
        ]:
            for metric, value in previous.items():
                if metric not in current:
                    changes.append(f"{language} {label} {metric} floor removed")
                elif current[metric] < value:
                    changes.append(
                        f"{language} {label} {metric} {value}% to {current[metric]}%"
                    )
    return changes


def reports_from(args):
    reports = [
        *([kotlin(args.kotlin)] if args.kotlin else []),
        *(rust(path) for path in getattr(args, "rust", None) or []),
    ]
    kinds = [report.floors for report in reports]
    if len(set(kinds)) != len(kinds):
        raise ValueError(
            "two reports for the same floors: "
            + ", ".join(sorted(k for k in set(kinds) if kinds.count(k) > 1))
        )
    return reports


def check(args):
    # A summary left by `report` mustn't stand in for this one if the check fails before writing its own.
    for name in ("gate.md", "gate.json"):
        if args.out and (args.out / name).exists():
            (args.out / name).unlink()
    floors = load_floors()
    reports = reports_from(args)
    missing = [
        report.floors for report in reports if report.floors not in floors
    ]
    if missing:
        raise ValueError(f"{FLOORS} has no floors for " + ", ".join(missing))
    unread = unread_sources()
    if unread:
        raise ValueError(
            "production sources nothing measures (the app's src/main/kotlin, rust_coverage.CRATES): "
            + ", ".join(unread)
        )
    misplaced = misplaced_packages()
    if misplaced:
        raise ValueError(
            "a source file's package must match its directory, under com/tntmux: "
            + ", ".join(misplaced)
        )
    changed = {}
    for language in LANGUAGES:
        roots = source_roots(language, ROOT)
        if not roots:
            continue
        # A local run measures the working tree, so its edits are part of the change; CI's tree is clean.
        dirty = subprocess.check_output(
            [
                "git",
                "status",
                "--porcelain",
                "--untracked-files=normal",
                "--",
                *roots,
            ],
            cwd=ROOT,
            text=True,
        )
        if language == "kotlin":
            found = kotlin_changes(args.since, worktree=bool(dirty.strip()))
        else:
            found = changed_lines(
                args.since, roots, worktree=bool(dirty.strip())
            )
        if found and language not in {report.language for report in reports}:
            raise ValueError(
                f"the change has {language} source lines but no {language} report"
            )
        changed.update(found)
    text, failures = summarize(reports, floors, changed)
    changes = lowered(floors, args.since)
    if changes:
        # Reported, not failed: a maintainer may lower one, and reviews this line.
        text += (
            "\n**Floors lowered (each needs a maintainer's approval):** "
            + "; ".join(changes)
            + ".\n"
        )
    write(args.out, text, failures)
    return 1 if failures else 0


def write(out, text, failures):
    print(text, end="")
    if out:
        out.mkdir(parents=True, exist_ok=True)
        (out / "gate.md").write_text(text)
        (out / "gate.json").write_text(
            json.dumps({"failures": failures}, indent=2) + "\n"
        )


def propose(args):
    """The current floors file with each floor 1 point under this measurement."""
    floors = load_floors()
    for report in reports_from(args):
        entries = floors.setdefault(
            report.floors, {"total": {}, "critical": {}}
        )
        sources = entries.get("critical_sources", {})
        absent = absent_sources(report) if sources else ()
        for prefix, floor in [
            (None, entries["total"]),
            *entries["critical"].items(),
        ]:
            for metric, (covered, measured) in total(
                report, prefix, sources=sources.get(prefix), absent=absent
            ).items():
                floor[metric] = (
                    max(0, min(covered * 1000 // measured - 10, 990)) / 10
                    if measured
                    else 0
                )
    print(json.dumps(floors, indent=2))
    return 0


def main():
    parser = argparse.ArgumentParser(
        description=__doc__,
        formatter_class=argparse.RawDescriptionHelpFormatter,
    )
    parser.add_argument(
        "action", choices=("check", "report", "propose", "kotlin-changes")
    )
    parser.add_argument(
        "--kotlin", type=Path, help="the app's JaCoCo XML report"
    )
    parser.add_argument(
        "--rust",
        type=Path,
        action="append",
        help="a crates' report (rust_coverage.py measure): the plain tests', every test's, or both",
    )
    parser.add_argument(
        "--since", help="check: the commit the change's lines are diffed from"
    )
    parser.add_argument(
        "--out", type=Path, help="where gate.md and gate.json go"
    )
    args = parser.parse_args()
    if args.action == "kotlin-changes":
        if not args.since:
            parser.error("kotlin-changes needs --since")
        print(
            json.dumps(
                {
                    path: sorted(lines)
                    for path, lines in kotlin_changes(
                        args.since, worktree=True
                    ).items()
                }
            )
        )
        return 0
    if not args.kotlin and not args.rust:
        parser.error("no report")
    if args.action == "check":
        if not args.since:
            parser.error("check needs --since")
        return check(args)
    if args.action == "report":
        # Reported, not enforced: the pull request and the push already gated this commit.
        write(args.out, *summarize(reports_from(args), load_floors()))
        return 0
    return propose(args)


if __name__ == "__main__":
    try:
        sys.exit(main())
    except (
        ValueError,
        OSError,
        KeyError,
        ET.ParseError,
        subprocess.CalledProcessError,
    ) as error:
        print("coverage gate: " + str(error), file=sys.stderr)
        sys.exit(1)
