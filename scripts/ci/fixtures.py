#!/usr/bin/env python3
"""Runs scripts/ci's fixture tests in parallel across worker processes.

With --changed (a PR's paths), four sets are left out unless the change touches
what they test, or the tests themselves: the energy bench's (a third of the
run), for scripts/energy*; the release signing script's (about 20 s of JVM
starts), for the release scripts, their pins, version.properties and
docs/releasing.md; the wrapper's, for its launchers, pins, and files; and the
libvterm and termlib patch-queue tests (a libvterm build and Git 2.44+
merge-file checks), for those tools, termlib's pin, and the inputs to its patch
queue. Every other module always runs, since several guard Kotlin and Rust
sources too. A push to main runs them all.
"""

import argparse
import concurrent.futures
import contextlib
import io
import os
from pathlib import Path
import sys
import tempfile
import time
import traceback
import unittest

HERE = Path(__file__).resolve().parent
DEFAULT_MAX_WORKERS = 4
ENERGY = {
    "test_bench.py",
    "test_bench_loads.py",
    "test_energy_check.py",
    "test_profile_app.py",
}
SIGNING = {"test_sign_release.py"}
WRAPPER = {"test_gradle_wrapper.py"}
LIBVTERM = {"test_libvterm_compare.py", "test_termlib_queue.py"}
# CI's own machinery, which only runs on Linux: /proc, sched_getaffinity and
# flock; and the linters, pinned for Linux x86-64 only. CI runs them.
LINUX = {
    "test_gradle_run.py",
    "test_host_isolation.py",
    "test_lint.py",
    "test_measure.py",
    "test_phase_pool.py",
}
# The modules that read TOML with tomllib (Python 3.11), or import one that
# does: macOS's own Python is 3.9.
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
# Schedule the slowest modules first so they don't leave a long single-worker
# tail. Reporting still follows deterministic alphabetical module order.
HEAVY = (
    "test_lint.py",
    "test_sign_release.py",
    "test_termlib_queue.py",
    "test_bench_loads.py",
    "test_libvterm_compare.py",
    "test_feedback.py",
    "test_measure.py",
    "test_gradle_wrapper.py",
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


def default_jobs():
    available = (
        len(os.sched_getaffinity(0))
        if hasattr(os, "sched_getaffinity")
        else (os.cpu_count() or 1)
    )
    return max(1, min(DEFAULT_MAX_WORKERS, available))


def positive_int(value):
    try:
        parsed = int(value)
    except ValueError as error:
        raise argparse.ArgumentTypeError("must be an integer") from error
    if parsed < 1:
        raise argparse.ArgumentTypeError("must be at least 1")
    return parsed


def execution_order(names):
    rank = {name: idx for idx, name in enumerate(HEAVY)}
    return sorted(names, key=lambda name: (rank.get(name, len(rank)), name))


def _run_module(name):
    here = str(HERE)
    if here not in sys.path:
        sys.path.insert(0, here)
    module_name = name[:-3] if name.endswith(".py") else name
    started = time.monotonic()
    py_output = io.StringIO()
    with tempfile.TemporaryFile(mode="w+b") as fd_capture:
        sys.stdout.flush()
        sys.stderr.flush()
        saved_out = os.dup(1)
        saved_err = os.dup(2)
        try:
            os.dup2(fd_capture.fileno(), 1)
            os.dup2(fd_capture.fileno(), 2)
            with contextlib.redirect_stdout(py_output):
                with contextlib.redirect_stderr(py_output):
                    suite = unittest.defaultTestLoader.loadTestsFromName(
                        module_name
                    )
                    result = unittest.TestResult()
                    result.startTestRun()
                    try:
                        suite.run(result)
                    finally:
                        result.stopTestRun()
            sys.stdout.flush()
            sys.stderr.flush()
        finally:
            os.dup2(saved_out, 1)
            os.dup2(saved_err, 2)
            os.close(saved_out)
            os.close(saved_err)
        fd_capture.seek(0)
        fd_text = fd_capture.read().decode("utf-8", errors="replace")
    captured = py_output.getvalue() + fd_text
    return {
        "name": name,
        "tests_run": result.testsRun,
        "ok": result.wasSuccessful(),
        "failures": [(str(test), tb) for test, tb in result.failures],
        "errors": [(str(test), tb) for test, tb in result.errors],
        "skipped": [(str(test), reason) for test, reason in result.skipped],
        "expected_failures": [
            (str(test), tb) for test, tb in result.expectedFailures
        ],
        "unexpected_successes": [
            str(test) for test in result.unexpectedSuccesses
        ],
        "captured": captured,
        "elapsed": time.monotonic() - started,
    }


def _worker_error(name, tb, message):
    return {
        "name": name,
        "tests_run": 0,
        "ok": False,
        "failures": [],
        "errors": [(name, tb)],
        "skipped": [],
        "expected_failures": [],
        "unexpected_successes": [],
        "captured": message,
        "elapsed": 0.0,
    }


def report(ordered, results_by_name, elapsed, stream):
    separator1 = "=" * 70
    separator2 = "-" * 70
    total_tests = 0
    total_failures = 0
    total_errors = 0
    total_skipped = 0
    total_expected_failures = 0
    total_unexpected_successes = 0
    all_ok = True

    for name in ordered:
        res = results_by_name[name]
        total_tests += res["tests_run"]
        total_failures += len(res["failures"])
        total_errors += len(res["errors"])
        total_skipped += len(res["skipped"])
        total_expected_failures += len(res["expected_failures"])
        total_unexpected_successes += len(res["unexpected_successes"])
        if not res["ok"]:
            all_ok = False
            for desc, tb in res["errors"]:
                stream.write(f"{separator1}\n")
                stream.write(f"ERROR: {desc}\n")
                stream.write(f"{separator2}\n")
                stream.write(tb)
                if not tb.endswith("\n"):
                    stream.write("\n")
            for desc, tb in res["failures"]:
                stream.write(f"{separator1}\n")
                stream.write(f"FAIL: {desc}\n")
                stream.write(f"{separator2}\n")
                stream.write(tb)
                if not tb.endswith("\n"):
                    stream.write("\n")
            for desc in res["unexpected_successes"]:
                stream.write(f"{separator1}\n")
                stream.write(f"UNEXPECTED SUCCESS: {desc}\n")
            captured = res["captured"].strip()
            if captured:
                stream.write(f"--- captured output ({name}) ---\n")
                stream.write(captured + "\n")

    stream.write(f"{separator2}\n")
    plural = "" if total_tests == 1 else "s"
    stream.write(f"Ran {total_tests} test{plural} in {elapsed:.3f}s\n\n")
    infos = []
    if not all_ok:
        stream.write("FAILED")
        if total_failures:
            infos.append(f"failures={total_failures}")
        if total_errors:
            infos.append(f"errors={total_errors}")
    else:
        stream.write("OK")
    if total_skipped:
        infos.append(f"skipped={total_skipped}")
    if total_expected_failures:
        infos.append(f"expected failures={total_expected_failures}")
    if total_unexpected_successes:
        infos.append(f"unexpected successes={total_unexpected_successes}")
    if infos:
        stream.write(f" ({', '.join(infos)})\n")
    else:
        stream.write("\n")
    stream.flush()
    return all_ok


def run_modules(names, jobs, stream=None):
    out = sys.stderr if stream is None else stream
    ordered = list(names)
    started = time.monotonic()
    results_by_name = {}
    if jobs == 1 or len(ordered) <= 1:
        for name in ordered:
            try:
                results_by_name[name] = _run_module(name)
            except KeyboardInterrupt:
                raise
            except BaseException as error:
                results_by_name[name] = _worker_error(
                    name, traceback.format_exc(), str(error)
                )
    else:
        workers = min(jobs, len(ordered))
        scheduled = execution_order(ordered)
        with concurrent.futures.ProcessPoolExecutor(
            max_workers=workers
        ) as pool:
            futures = {
                pool.submit(_run_module, name): name for name in scheduled
            }
            for future in concurrent.futures.as_completed(futures):
                name = futures[future]
                try:
                    results_by_name[name] = future.result()
                except KeyboardInterrupt:
                    raise
                except BaseException as error:
                    results_by_name[name] = _worker_error(
                        name, traceback.format_exc(), str(error)
                    )
    elapsed = time.monotonic() - started
    return report(ordered, results_by_name, elapsed, out)


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument(
        "--changed",
        nargs="*",
        help="the change's paths; omit to run every module",
    )
    parser.add_argument(
        "-j",
        "--jobs",
        type=positive_int,
        default=default_jobs(),
        help="parallel worker processes (default: min(4, available CPUs))",
    )
    args = parser.parse_args(argv)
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
    ok = run_modules(names, args.jobs)
    raise SystemExit(0 if ok else 1)


if __name__ == "__main__":
    main()
