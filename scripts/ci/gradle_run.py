#!/usr/bin/env python3
"""Run Gradle and record task outcomes without keeping command arguments."""

import argparse
from collections import Counter
import json
import os
from pathlib import Path
import re
import subprocess
import uuid

from measure import write_json
from policy import COVERAGE_CONVENTIONS, JVM_CONVENTION, module_conventions

AGGREGATES = {
    ":testHostDebug",
    ":coverageHost",
    ":lintHost",
    ":checkAllBindingConsumers",
}
COMPILE_ONLY_CHECKS = {
    ":verifyCompileOnlyDependencies",
    ":verifyTestFixturesCompileOnlyDependencies",
}


def task_outcome(line, dry_run=False):
    if dry_run and (task := re.fullmatch(r"(:[\w:.-]+) SKIPPED\s*", line)):
        return task[1], "PLANNED"
    match = re.fullmatch(
        r"> Task (:[\w:.-]+)(?: (UP-TO-DATE|FROM-CACHE|NO-SOURCE|SKIPPED|FAILED))?\s*",
        line,
    )
    return (match[1], match[2] or "EXECUTED") if match else None


def configuration_outcome(line):
    return {
        "Configuration cache entry reused.": "reused",
        "Configuration cache entry stored.": "stored",
    }.get(line.strip())


def expected_aggregate_tasks(root, requested):
    """Return the producers each selected aggregate must visit."""
    expected = set(requested)
    if not expected:
        return expected
    if ":checkAllBindingConsumers" in requested:
        expected.add(":build-logic:test")
    if ":lintHost" in requested:
        expected.update(
            {
                ":buildHealth",
                ":verifyDependencyAnalysisScope",
                *COMPILE_ONLY_CHECKS,
            }
        )
    for module, plugins in module_conventions(root).items():
        if ":checkAllBindingConsumers" in requested and module != ":ffi":
            expected.add(module + ":checkBindingConsumers")
        if ":lintHost" in requested and module == ":core:testing":
            expected.update(
                {
                    ":core:testing:computeActualUsageAnalysis",
                    ":core:testing:computeActualUsageAnalysisTestFixtures",
                }
            )
        if not COVERAGE_CONVENTIONS.intersection(plugins):
            continue
        jvm = JVM_CONVENTION in plugins
        sources = root / "android" / module.strip(":").replace(":", "/") / "src"
        has_tests = any((sources / "test/kotlin").rglob("*.kt"))
        if ":testHostDebug" in requested:
            expected.add(module + ":checkHostDebug")
            if has_tests:
                expected.add(
                    module + (":test" if jvm else ":testDebugUnitTest")
                )
        if ":coverageHost" in requested:
            expected.add(module + ":collectHostCoverageClasses")
            if has_tests:
                expected.add(
                    module + (":test" if jvm else ":testCoverageUnitTest")
                )
        if ":lintHost" in requested:
            expected.add(
                module
                + (
                    ":computeActualUsageMain"
                    if jvm
                    else ":computeActualUsageCoverage"
                )
            )
            if has_tests:
                expected.add(
                    module
                    + (
                        ":computeActualUsageTest"
                        if jvm
                        else ":computeActualUsageCoverageTest"
                    )
                )
            if not jvm:
                expected.add(module + ":lintCoverage")
                for source_set, suffix in (
                    ("androidTest", "AndroidTest"),
                    ("testFixtures", "TestFixtures"),
                ):
                    if any((sources / source_set / "kotlin").rglob("*.kt")):
                        expected.add(
                            module + ":computeActualUsageCoverage" + suffix
                        )
    return expected


def run(command, root=Path(__file__).resolve().parents[2]):
    tasks = {}
    cache_state = None
    dry_run = "--dry-run" in command or "-m" in command
    # The phase supervisor owns the process group and forwards cancellation.
    with subprocess.Popen(
        command, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True
    ) as process:
        for line in process.stdout:
            print(line, end="", flush=True)
            if outcome := task_outcome(line, dry_run):
                tasks[outcome[0]] = outcome[1]
            cache_state = configuration_outcome(line) or cache_state
        code = process.wait()
    code = 128 - code if code < 0 else code
    if code == 0:
        try:
            expected = expected_aggregate_tasks(
                root, AGGREGATES.intersection(command)
            )
            missing = expected - tasks.keys()
            if missing:
                raise ValueError(
                    "missing Gradle aggregate tasks: "
                    + ", ".join(sorted(missing))
                )
            skipped_usage = sorted(
                task
                for task in expected
                if (
                    ":computeActualUsage" in task or task in COMPILE_ONLY_CHECKS
                )
                and tasks[task] in {"SKIPPED", "NO-SOURCE"}
            )
            if skipped_usage:
                raise ValueError(
                    "Gradle usage analysis did not run: "
                    + ", ".join(skipped_usage)
                )
        except (OSError, ValueError) as error:
            print("Gradle receipt: " + str(error), flush=True)
            code = 1

    outcomes = dict(sorted(Counter(tasks.values()).items()))
    receipt = {
        "schema_version": 1,
        "complete": code == 0,
        "exit_code": code,
        "tasks": tasks,
        "outcomes": outcomes,
    }
    if cache_state:
        receipt["configuration_cache"] = {"state": cache_state}
    if directory := os.environ.get("TNTMUX_CI_RUN_DIR"):
        write_json(
            Path(directory) / ("gradle-" + uuid.uuid4().hex + ".json"), receipt
        )
    print("Gradle outcomes: " + json.dumps(outcomes), flush=True)
    if cache_state:
        print("Gradle configuration cache: " + cache_state, flush=True)
    return code


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("command", nargs=argparse.REMAINDER)
    args = parser.parse_args()
    command = args.command[1:] if args.command[:1] == ["--"] else args.command
    if not command:
        parser.error("missing Gradle command")
    raise SystemExit(run(command))
