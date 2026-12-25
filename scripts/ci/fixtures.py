#!/usr/bin/env python3
"""Runs scripts/ci's fixture tests. With --changed (a PR's paths), four sets are left out unless the
change touches what they test, or the tests themselves: the energy bench's (a third of the run),
for scripts/energy*; the release signing script's (about 20 s of JVM starts), for the release
scripts, their pins, version.properties and docs/releasing.md; the wrapper's, for its launchers, pins, and files;
and the libvterm and termlib patch-queue tests (a libvterm build and Git 2.44+
merge-file checks), for those tools, termlib's pin, and the inputs to its patch queue.
Every other module always runs, since several guard Kotlin and Rust
sources too. A push to main runs them all."""

import argparse
from pathlib import Path
import sys
import unittest

HERE = Path(__file__).resolve().parent
ENERGY = {
    "test_bench.py",
    "test_bench_loads.py",
    "test_energy_check.py",
    "test_profile_app.py",
}
SIGNING = {"test_sign_release.py"}
WRAPPER = {"test_gradle_wrapper.py"}
LIBVTERM = {"test_libvterm_compare.py", "test_termlib_queue.py"}
# CI's own machinery, which only runs on Linux: /proc, sched_getaffinity and flock; and the linters, pinned for Linux
# x86-64 only. CI runs them.
LINUX = {
    "test_gradle_run.py",
    "test_host_isolation.py",
    "test_lint.py",
    "test_measure.py",
    "test_phase_pool.py",
}
# The modules that read TOML with tomllib (Python 3.11), or import one that does: macOS's own Python is 3.9.
TOMLLIB = {
    "test_dependency_audit.py",
    "test_dependency_update.py",
    "test_export_copies.py",
    "test_rust_targets.py",
    "test_third_party_notices.py",
}
SIGNING_PATHS = {
    "scripts/android/sign-release.py",
    "scripts/android/draft-release.py",
    "scripts/android/version.sh",
    "scripts/android/build-apk.py",
    "version.properties",
    "scripts/toolchain/pins.py",
    "android/gradle/libs.versions.toml",
    "docs/releasing.md",
}
WRAPPER_PATHS = {
    "android/gradlew",
    "android/gradlew.bat",
    "scripts/android/GradleWrapper.java",
    "scripts/android/pins.sh",
    "scripts/toolchain/pins.py",
}
LIBVTERM_PATHS = (
    "scripts/android/libvterm-compare.",
    "scripts/android/termlib-queue.py",
    "scripts/android/gboard-trace.py",
    "third_party/termlib",
    "android/termlib/patches/",
    "scripts/ci/termlib_sources.py",
    "scripts/ci/termlib_queue.py",
    "scripts/ci/patch_series.py",
)


def modules(changed=None):
    names = sorted(p.name for p in HERE.glob("test_*.py"))
    if changed is None:
        return names
    left_out = set()
    if not any(
        p.startswith("scripts/energy") or Path(p).name in ENERGY
        for p in changed
    ):
        left_out |= ENERGY
    if not any(p in SIGNING_PATHS or Path(p).name in SIGNING for p in changed):
        left_out |= SIGNING
    if not any(
        p in WRAPPER_PATHS
        or p.startswith("android/gradle/wrapper/")
        or Path(p).name in WRAPPER
        for p in changed
    ):
        left_out |= WRAPPER
    if not any(
        p.startswith(LIBVTERM_PATHS) or Path(p).name in LIBVTERM
        for p in changed
    ):
        left_out |= LIBVTERM
    return [name for name in names if name not in left_out]


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument(
        "--changed",
        nargs="*",
        help="the change's paths; omit to run every module",
    )
    args = parser.parse_args()
    sys.path.insert(0, str(HERE))
    names = modules(args.changed)
    if sys.version_info < (3, 11):
        print(
            "fixtures: skipped, as they need Python 3.11's tomllib (CI runs them): "
            + ", ".join(sorted(TOMLLIB))
        )
        names = [name for name in names if name not in TOMLLIB]
    if not sys.platform.startswith("linux"):
        print(
            "fixtures: skipped, as they test Linux-only CI machinery (CI runs them): "
            + ", ".join(sorted(LINUX))
        )
        names = [name for name in names if name not in LINUX]
    suite = unittest.defaultTestLoader.loadTestsFromNames(
        name[:-3] for name in names
    )
    result = unittest.TextTestRunner(verbosity=1).run(suite)
    raise SystemExit(0 if result.wasSuccessful() else 1)


if __name__ == "__main__":
    main()
