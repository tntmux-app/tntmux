#!/usr/bin/env python3
"""Changed app lines that the last focused test run (scripts/dev/test.py) left uncovered.

CI's coverage gate (scripts/ci/coverage_gate.py) fails a change whose changed lines are less
covered than scripts/ci/coverage-floors.json's `patch`, counting as Codecov does: a line with
branches only when every branch ran. This reads the focused run's JaCoCo data and lists the lines
changed since the merge base with origin/main (committed or not) that it didn't count, then the
same percentage. Other tests may still cover them: run the tests for the change, then read this.
Exit status 1 when the percentage is under the gate's.

The JaCoCo and ASM jars come from Gradle's cache and are checked against the SHA-256 that
android/gradle/verification-metadata.xml pins for them before use.
"""

import argparse
import json
import os
import shutil
from pathlib import Path
import subprocess
import sys

from jacoco_jars import ROOT, classpath

APP_EXEC = (
    ROOT
    / "android/app/build/outputs/unit_test_code_coverage/coverageUnitTest/testCoverageUnitTest.exec"
)
FOCUSED = ROOT / "android/build/focused-host-tests"
FLOORS = ROOT / "scripts/ci/coverage-floors.json"


def changed_lines(base):
    start = subprocess.check_output(
        ["git", "merge-base", base, "HEAD"], cwd=ROOT, text=True
    ).strip()
    return json.loads(
        subprocess.check_output(
            [
                sys.executable,
                "scripts/ci/coverage_gate.py",
                "kotlin-changes",
                "--since",
                start,
            ],
            cwd=ROOT,
            text=True,
        )
    )


def module(path):
    return ROOT / path.split("/src/main/kotlin/", 1)[0]


def classes_for(project):
    build = project / "build"
    candidates = [
        build
        / "intermediates/built_in_kotlinc/coverage/compileCoverageKotlin/classes",
        build / "classes/kotlin/main",
    ]
    for path in candidates:
        if path.is_dir():
            return path
    raise SystemExit(
        f"changed-coverage: no compiled coverage classes for {project.relative_to(ROOT)}"
    )


def main():
    parser = argparse.ArgumentParser(
        description=__doc__,
        formatter_class=argparse.RawDescriptionHelpFormatter,
    )
    parser.add_argument("--base", default="origin/main")
    parser.add_argument("--exec", type=Path, action="append")
    parser.add_argument("--classes", type=Path, action="append")
    args = parser.parse_args()
    changed = changed_lines(args.base)
    if not changed:
        print("changed-coverage: no app source lines changed")
        return 0
    execution = args.exec or (
        [ROOT / path for path in FOCUSED.read_text().splitlines()]
        if FOCUSED.is_file()
        else [APP_EXEC]
    )
    if not execution or not all(
        path.is_file() and path.stat().st_size for path in execution
    ):
        raise SystemExit(
            "changed-coverage: no focused coverage run yet (scripts/dev/test.py <tests>)"
        )
    latest = max(path.stat().st_mtime for path in execution)
    stale = [p for p in changed if (ROOT / p).stat().st_mtime > latest]
    if stale:
        print(
            "changed-coverage: changed since the last run, so rerun its tests: "
            + ", ".join(stale),
            file=sys.stderr,
        )
    classes = args.classes or [
        classes_for(project)
        for project in sorted({module(path) for path in changed})
    ]
    # JAVA_HOME's java, or the one on PATH.
    java = (
        Path(os.environ["JAVA_HOME"]) / "bin/java"
        if os.environ.get("JAVA_HOME")
        else shutil.which("java")
    )
    if not java:
        raise SystemExit(
            "changed-coverage: needs a JDK: set JAVA_HOME, or put java on PATH"
        )
    report = subprocess.check_output(
        [
            str(java),
            "-cp",
            classpath(),
            str(Path(__file__).with_name("LineCoverage.java")),
            *map(str, execution),
            "--",
            *map(str, classes),
        ],
        text=True,
    )
    status = {}
    for row in report.splitlines():
        source, line, state, missed, total = row.split("\t")
        status[(source, int(line))] = (state, int(missed), int(total))
    listed = coded = 0
    for path in sorted(changed):
        relative = path.split("/src/main/kotlin/", 1)[1]
        text = (ROOT / path).read_text().splitlines()
        for line in sorted(changed[path]):
            state = status.get((relative, line))
            if state is None:
                continue
            coded += 1
            name, missed, total = state
            # The gate's count: a line that ran, with no branch missed.
            if name != "NOT_COVERED" and not missed:
                continue
            listed += 1
            what = (
                "not covered"
                if name == "NOT_COVERED"
                else f"{missed} of {total} branches missed"
            )
            print(f"{path}:{line}: {what}: {text[line - 1].strip()[:100]}")
    needed = json.loads(FLOORS.read_text())["patch"]
    covered = coded - listed
    print(
        f"changed-coverage: {covered} of {coded} changed lines with code covered by the last focused run"
        + (
            f", {100 * covered / coded:.1f}% (CI's gate: {needed}%)"
            if coded
            else ""
        )
    )
    return 1 if coded and covered * 100 < needed * coded else 0


if __name__ == "__main__":
    sys.exit(main())
