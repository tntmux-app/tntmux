#!/usr/bin/env python3
"""Keep the Gradle binding consumer allowance from growing."""

import os
from pathlib import Path
import re
import subprocess
import sys

import base_ref
import module_packages
from package_cycles import code

ROOT = Path(__file__).resolve().parents[2]
ALLOWANCE = "android/gradle/ffi-consumers.txt"
CONSUMER = re.compile(r"(main|test) ((?::[a-z][a-z0-9-]*)+)")
DEPENDENCY = re.compile(
    r"(?<![\w.])(api|implementation|compileOnly|runtimeOnly|"
    r"[a-z]\w*(?:Api|Implementation|CompileOnly|RuntimeOnly))\s*\("
)
BOOTSTRAP_TEST_DEPENDENCY = re.compile(
    r"(?:test(?:Debug|Release|Coverage|Fixtures)?|androidTest(?:Debug|Release|Coverage)?)"
    r"(?:Api|Implementation|CompileOnly|RuntimeOnly)"
)


def entries(text):
    """Read the sorted list shared with the Gradle classpath check."""
    lines = text.splitlines()
    if lines != sorted(set(lines)):
        raise ValueError(f"{ALLOWANCE} must have sorted, unique entries")
    if any(not CONSUMER.fullmatch(line) for line in lines):
        raise ValueError(
            f"{ALLOWANCE} entries must have a scope and Gradle project path"
        )
    return set(lines)


def git(root, *args):
    return subprocess.check_output(
        ["git", "--no-replace-objects", *args],
        cwd=root,
        text=True,
        encoding="utf-8",
    )


def declared_scopes(source):
    """Bound bootstrap permissions by the base's direct binding declarations."""
    scopes = set()
    for match in DEPENDENCY.finditer(code(source)):
        if re.match(r'\s*project\(\s*":ffi"\s*\)', source[match.end() :]):
            name = match[1]
            if BOOTSTRAP_TEST_DEPENDENCY.fullmatch(name):
                scopes.add("test")
            elif re.fullmatch(
                r"(?:api|implementation|compileOnly|runtimeOnly|"
                r"(?:debug|release|coverage)(?:Api|Implementation|CompileOnly|RuntimeOnly))",
                name,
            ):
                scopes.add("main")
            else:
                raise ValueError(
                    f"cannot bootstrap binding permission for configuration {name!r}"
                )
    return scopes


def permits(allowance, entry):
    """Main access includes test access, so main-to-test is a narrowing."""
    scope, module = entry.split()
    return entry in allowance or (
        scope == "test" and f"main {module}" in allowance
    )


def check(root, base):
    """Compare the current allowance with the one in the verified base commit."""
    base = base_ref.resolve(base, root).commit
    base = git(root, "rev-parse", "--verify", base + "^{commit}").strip()
    current = entries((root / ALLOWANCE).read_text(encoding="utf-8"))
    if git(root, "ls-tree", base, "--", ALLOWANCE):
        previous = entries(git(root, "show", f"{base}:{ALLOWANCE}"))
    else:
        # Bound both scopes of the first allowance by declarations in the base.
        builds = git(
            root, "ls-tree", "-r", "--name-only", base, "--", "android"
        )
        previous = {
            scope
            + " :"
            + str(Path(path).parent.relative_to("android")).replace("/", ":")
            for path in builds.splitlines()
            if path.endswith("/build.gradle.kts")
            and path != "android/build.gradle.kts"
            for scope in declared_scopes(git(root, "show", f"{base}:{path}"))
        }
    added = {entry for entry in current if not permits(previous, entry)}
    if added:
        raise ValueError(
            f"{ALLOWANCE} may only shrink. New entries: {', '.join(sorted(added))}"
        )
    included = (
        set(module_packages.modules(root))
        if (root / "android/settings.gradle.kts").is_file()
        else None
    )
    stale = {
        entry
        for entry in current
        if (included is not None and entry.split()[1] not in included)
        or not (
            root
            / "android"
            / entry.split()[1].strip(":").replace(":", "/")
            / "build.gradle.kts"
        ).is_file()
    }
    if stale:
        raise ValueError(
            f"{ALLOWANCE} has stale entries for missing modules: {', '.join(sorted(stale))}"
        )


def main():
    """Check the allowance without invoking Gradle."""
    base = (
        os.environ.get("TNTMUX_PACKAGE_BASE_REF")
        or os.environ.get("TNTMUX_CI_BASE")
        or "origin/main"
    )
    try:
        check(ROOT, base)
    except (OSError, ValueError, subprocess.CalledProcessError) as error:
        print(f"binding_consumers: {error}", file=sys.stderr)
        return 1
    print("binding_consumers: OK")
    return 0


if __name__ == "__main__":
    sys.exit(main())
