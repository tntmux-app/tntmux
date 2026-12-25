#!/usr/bin/env python3
"""Require each dependency-analysis canary to detect its unused declaration."""

import argparse
from pathlib import Path
import re
import subprocess


ROOT = Path(__file__).resolve().parents[2]
FIXTURE = ROOT / "android/build-logic/src/test/fixtures/dependency-analysis"
UNUSED = {
    ":verifyCompileOnlyDependencies": {
        "Unused compileOnly dependency org.jetbrains.kotlinx:kotlinx-coroutines-test in :",
        "Unused coverageCompileOnly dependency org.jetbrains.kotlinx:kotlinx-coroutines-test in :",
        "Unused compileOnlyApi dependency androidx.annotation:annotation in :jvm",
    },
    ":verifyTestFixturesCompileOnlyDependencies": {
        "Unused testFixturesCompileOnly dependency junit:junit in :",
    },
}


def main(argv=None):
    argparse.ArgumentParser(description=__doc__).parse_args(argv)
    command = [
        str(ROOT / "android/gradlew"),
        "-p",
        str(FIXTURE),
        "--console=plain",
        "--no-daemon",
        "--max-workers=1",
        "-Pkotlin.compiler.execution.strategy=in-process",
        "--continue",
        ":verifyUnusedDependency",
        *UNUSED,
    ]
    result = subprocess.run(
        command,
        cwd=ROOT,
        text=True,
        stdout=subprocess.PIPE,
        stderr=subprocess.STDOUT,
        timeout=540,
        check=False,
    )
    print(result.stdout, end="", flush=True)
    tasks = dict(
        re.findall(r"^> Task (:\S+)(?: ([A-Z-]+))?$", result.stdout, re.M)
    )
    failed = {task for task, outcome in tasks.items() if outcome == "FAILED"}
    diagnostics = re.findall(
        r"^Execution failed for task '(:[^']+)'[^\n]*\n> (.+?)(?=\n\n\* Try:)",
        result.stdout,
        re.M | re.S,
    )
    unused = {
        task: {line.strip() for line in message.splitlines()}
        for task, message in diagnostics
    }
    if (
        result.returncode != 1
        or failed != UNUSED.keys()
        or tasks.get(":verifyUnusedDependency") != ""
        or unused != UNUSED
    ):
        raise SystemExit(
            "Expected all unused compile-only declarations and no failures in the used controls"
        )
    print(
        "The unused implementation canary and both compile-only canaries passed"
    )


if __name__ == "__main__":
    main()
