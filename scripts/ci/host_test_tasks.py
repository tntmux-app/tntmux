#!/usr/bin/env python3
"""Print one Gradle task or option per line for the selected host test classes."""

import argparse
from collections import defaultdict
from fnmatch import fnmatchcase
import os
from pathlib import Path
import re
import secrets

from module_packages import modules, plugin_ids


def test_projects(root, debug=False):
    """Find main-build test tasks from the Kotlin source inputs their conventions use."""
    for path in modules(root):
        project = root / "android" / path[1:].replace(":", "/")
        sources = sorted(
            file
            for file in (project / "src/test/kotlin").rglob("*.kt")
            if file.is_file()
        )
        if not sources:
            continue
        build = (project / "build.gradle.kts").read_text()
        plugins = plugin_ids(build)
        if plugins.intersection(
            {
                "tntmux.android-application",
                "tntmux.android-library",
                "tntmux.feature",
                "com.android.application",
                "com.android.library",
            }
        ):
            task = path + (
                ":testDebugUnitTest" if debug else ":testCoverageUnitTest"
            )
        elif plugins.intersection(
            {"tntmux.jvm-library", "org.jetbrains.kotlin.jvm"}
        ):
            task = path + ":test"
        else:
            raise ValueError("unknown host test module convention: " + path)
        yield task, sources


def test_classes(root, debug=False):
    for task, sources in test_projects(root, debug=debug):
        for file in sources:
            source = file.read_text(encoding="utf-8")
            package = re.search(r"^package\s+([\w.]+)", source, re.M)
            if package:
                for name in re.findall(
                    r"^(?:(?:internal|public|open|abstract|sealed|data) +)*class +(\w+)",
                    source,
                    re.M,
                ):
                    yield task, package[1] + "." + name


def tasks_for(classes, filters, fresh=False):
    selected = defaultdict(list)
    if not filters:
        for task, _ in classes:
            selected.setdefault(task, [])
    for pattern in filters:
        # A period can join either a package or a method name. Only use this
        # prefix match to select the project; Gradle decides which tests run.
        prefixes = [
            pattern,
            *(pattern[:i] for i, char in enumerate(pattern) if char == "."),
        ]
        simple_name = pattern[:1].isupper()
        owners = {
            task
            for task, name in classes
            if any(
                fnmatchcase(
                    name.rsplit(".", 1)[-1] if simple_name else name, prefix
                )
                for prefix in prefixes
            )
        }
        if not owners:
            raise ValueError("no host test class matches " + pattern)
        for task in owners:
            selected[task].extend(("--tests", pattern))
    rerun = ["--rerun"] if fresh else []
    return [
        argument
        for task in sorted(selected)
        for argument in [task, *rerun, *selected[task]]
    ]


def gradle_test_options(env):
    """Pass selected inputs to the test tasks as Gradle properties."""
    seed = env.get("TNTMUX_KEYBOARD_SEEDS")
    if seed == "fresh":
        seed = str(secrets.randbits(48))
    recordings = env.get("TNTMUX_PROGRAM_RECORDINGS")
    properties = {
        "tntmuxKeyboardSeed": seed,
        "tntmuxKeyboardSeedCount": env.get("TNTMUX_KEYBOARD_SEED_COUNT"),
        "tntmuxProgramRecordings": str(Path(recordings).resolve())
        if recordings
        else None,
    }
    if any(
        value and ("\n" in value or "\r" in value)
        for value in properties.values()
    ):
        raise ValueError("host test inputs must be on one line")
    return [
        f"-P{key}={value}"
        for key, value in properties.items()
        if value is not None
    ]


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument(
        "--test-options",
        action="store_true",
        help="include explicit test properties",
    )
    parser.add_argument(
        "--coverage-options",
        action="store_true",
        help="print properties and any explicit test reruns for :coverageHost",
    )
    parser.add_argument(
        "--fresh",
        action="store_true",
        help="rerun only the selected test tasks",
    )
    parser.add_argument(
        "--debug",
        action="store_true",
        help="select debug test tasks without JaCoCo instrumentation",
    )
    parser.add_argument("filters", nargs="*")
    args = parser.parse_args()
    if args.debug and args.coverage_options:
        parser.error("--debug cannot be combined with --coverage-options")
    try:
        with_options = args.test_options or args.coverage_options
        options = gradle_test_options(os.environ) if with_options else []
        fresh = args.fresh or (
            with_options and os.environ.get("TNTMUX_FRESH_HOST_TESTS") == "1"
        )
        if fresh or not args.coverage_options:
            root = Path(__file__).resolve().parents[2]
            if args.filters:
                options.extend(
                    tasks_for(
                        list(test_classes(root, debug=args.debug)),
                        args.filters,
                        fresh=fresh,
                    )
                )
            else:
                for task, _ in test_projects(root, debug=args.debug):
                    options.append(task)
                    if fresh:
                        options.append("--rerun")
        for argument in options:
            print(argument)
    except (ValueError, OSError) as error:
        parser.error(str(error))


if __name__ == "__main__":
    main()
