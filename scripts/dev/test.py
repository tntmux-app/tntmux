#!/usr/bin/env python3
"""Run focused Android host tests the way CI runs them, ready in seconds.

Usage:
  scripts/dev/test.py [--prepare | --profile] <Class|Class.method*>...

Gradle brings :ffi's Kotlin bindings and termlib's host library up to date, or
takes them from its build cache, and runs only the named tests under the
coverage variant, so scripts/dev/changed-coverage.py can read what they covered.
Prints each class's time and any failure. A run that hangs is stopped after
TNTMUX_TEST_TIMEOUT seconds (default 600). --prepare only readies the inputs
(worktree.sh new uses it). --profile records the test JVM with Java Flight
Recorder and prints where its CPU went (scripts/dev/profile-report.py).
"""

import os
from pathlib import Path
import re
import shutil
import signal
import subprocess
import sys
import tempfile
import threading
import xml.etree.ElementTree as ET

ROOT = Path(__file__).resolve().parents[2]


def env_with_java():
    """Returns a copy of os.environ with JAVA_HOME/bin prepended to PATH."""
    env = dict(os.environ)
    java_home = env.get("JAVA_HOME", "")
    if java_home:
        env["PATH"] = f"{java_home}/bin:{env.get('PATH', '')}"
    return env


def capture_jvm_stacks(stacks_dir, env):
    """Captures jstack output for test JVMs rooted under this checkout's `android/` directory."""
    try:
        jps = subprocess.run(
            ["jps", "-q"],
            env=env,
            stdout=subprocess.PIPE,
            stderr=subprocess.DEVNULL,
            text=True,
            timeout=10,
        )
    except (OSError, subprocess.SubprocessError):
        return
    needle = f"user.dir={ROOT}/android/"
    for pid in jps.stdout.split():
        try:
            props = subprocess.run(
                ["jcmd", pid, "VM.system_properties"],
                env=env,
                stdout=subprocess.PIPE,
                stderr=subprocess.DEVNULL,
                text=True,
                timeout=10,
            )
            if needle not in props.stdout:
                continue
            stack = subprocess.run(
                ["jstack", pid],
                env=env,
                stdout=subprocess.PIPE,
                stderr=subprocess.STDOUT,
                text=True,
                timeout=15,
            )
            (stacks_dir / f"{pid}.txt").write_text(
                stack.stdout, encoding="utf-8"
            )
        except (OSError, subprocess.SubprocessError):
            continue


def normalize_returncode(code):
    """Normalizes a negative signal exit code (-N) to shell convention (128+N)."""
    return 128 + (-code) if code < 0 else code


def terminate_group(proc, grace_seconds=10):
    """Terminates proc's process group with SIGTERM, then SIGKILL after grace."""
    for sig, pause in ((signal.SIGTERM, grace_seconds), (signal.SIGKILL, 0)):
        try:
            os.killpg(proc.pid, sig)
        except ProcessLookupError:
            break
        if pause:
            try:
                proc.wait(timeout=pause)
                break
            except subprocess.TimeoutExpired:
                pass
    try:
        proc.wait(timeout=5)
    except subprocess.TimeoutExpired:
        pass


def run_limited(limit_seconds, cmd, env, stacks_dir):
    """Runs cmd in a process group, dumping JVM stacks before stopping on timeout."""
    proc = subprocess.Popen(cmd, cwd=ROOT, env=env, start_new_session=True)
    stop_watchdog = threading.Event()
    previous_sigterm = signal.getsignal(signal.SIGTERM)

    def handle_sigterm(_signum, _frame):
        raise SystemExit(143)

    signal.signal(signal.SIGTERM, handle_sigterm)

    def watchdog():
        delay = limit_seconds - 10 if limit_seconds > 15 else limit_seconds
        if not stop_watchdog.wait(delay):
            capture_jvm_stacks(stacks_dir, env)

    thread = threading.Thread(target=watchdog, daemon=True)
    thread.start()
    try:
        return normalize_returncode(proc.wait(timeout=limit_seconds))
    except subprocess.TimeoutExpired:
        terminate_group(proc, grace_seconds=10)
        return 124
    except KeyboardInterrupt:
        terminate_group(proc, grace_seconds=5)
        return 130
    finally:
        stop_watchdog.set()
        if proc.poll() is None:
            terminate_group(proc, grace_seconds=5)
        signal.signal(signal.SIGTERM, previous_sigterm)
        thread.join(timeout=2)


def print_stuck_frames(stacks_dir):
    """Prints up to eight app frames from captured main/worker thread stacks."""
    header = re.compile(r'"SDK [0-9]* Main Thread|"Test worker"')
    frames = []
    for path in sorted(stacks_dir.glob("*.txt")):
        lines = path.read_text(encoding="utf-8", errors="replace").splitlines()
        remaining = 0
        for line in lines:
            if header.search(line):
                remaining = 41
            if remaining > 0:
                if "tntmux" in line:
                    frames.append(line)
                    if len(frames) >= 8:
                        break
                remaining -= 1
        if len(frames) >= 8:
            break
    for frame in frames:
        print(frame, file=sys.stderr)


def report_results(result_dirs, since):
    """Prints timings and failure summaries for JUnit XML files written after since."""
    xml_files = sorted(
        file
        for directory in result_dirs
        for file in Path(directory).glob("TEST-*.xml")
    )
    for path in xml_files:
        if path.stat().st_mtime < since:
            continue
        suite = ET.parse(path).getroot()
        failed = int(suite.get("failures", "0")) + int(suite.get("errors", "0"))
        elapsed = float(suite.get("time", "0"))
        tests = suite.get("tests", "0")
        name = (suite.get("name") or "").rsplit(".", 1)[-1]
        print(f"{elapsed:7.1f} s  {tests:>4} tests  {failed} failed  {name}")
        for case in suite.iter("testcase"):
            for problem in [*case.findall("failure"), *case.findall("error")]:
                message = problem.get("message") or ""
                first = message.splitlines()[0][:200] if message else ""
                print(f"    FAILED {case.get('name')}: {first}")


def main(argv=None):
    args = list(sys.argv[1:] if argv is None else argv)
    if any(arg in ("-h", "--help") for arg in args):
        print(__doc__.strip())
        return 0
    prepare_only = False
    profile_args = []
    fresh_args = []
    profile_out = None

    if args and args[0] == "--prepare":
        prepare_only = True
        args.pop(0)
    if args and args[0] == "--profile":
        build_dir = ROOT / "android/build"
        build_dir.mkdir(parents=True, exist_ok=True)
        profile_out = Path(
            tempfile.mkdtemp(prefix="test-profile.", dir=str(build_dir))
        )
        profile_args = [
            "--init-script",
            str(ROOT / "scripts/dev/profile.init.gradle"),
            f"-PtntmuxProfileOut={profile_out}",
        ]
        fresh_args = ["--fresh"]
        args.pop(0)

    if not prepare_only and not args:
        print(__doc__.strip(), file=sys.stderr)
        return 2

    os.chdir(ROOT)
    env = env_with_java()
    gradle = str(ROOT / "android/gradlew")

    if prepare_only:
        cmd = [
            gradle,
            "-p",
            "android",
            "-q",
            "--console=plain",
            "--configuration-cache",
            "-PtntmuxCoverage=true",
            ":ffi:rustBindingsDebug",
            ":termlib:hostJniLibrary",
        ]
        return normalize_returncode(
            subprocess.run(cmd, cwd=ROOT, env=env).returncode
        )

    filters = [f"*{test}" for test in args]
    selection_run = subprocess.run(
        [
            sys.executable,
            "scripts/ci/host_test_tasks.py",
            "--test-options",
            *fresh_args,
            "--",
            *filters,
        ],
        cwd=ROOT,
        stdout=subprocess.PIPE,
        text=True,
    )
    if selection_run.returncode != 0:
        return normalize_returncode(selection_run.returncode)
    selection = selection_run.stdout.splitlines()

    gradle_tests = []
    results = []
    probes = []
    for argument in selection:
        gradle_tests.append(argument)
        if argument.startswith(":"):
            project_part, task = argument.rsplit(":", 1)
            project = project_part[1:]
            build = f"android/{project.replace(':', '/')}/build"
            results.append(f"{build}/test-results/{task}")
            if task == "testCoverageUnitTest":
                probes.append(
                    f"{build}/outputs/unit_test_code_coverage/coverageUnitTest/{task}.exec"
                )
            elif task == "test":
                probes.append(f"{build}/jacoco/test.exec")

    (ROOT / "android/build").mkdir(parents=True, exist_ok=True)
    evidence = ROOT / "android/build/focused-host-tests"
    if evidence.exists():
        evidence.unlink()

    with tempfile.NamedTemporaryFile(delete=False) as marker_file:
        marker = Path(marker_file.name)
    stacks_dir = Path(tempfile.mkdtemp())
    limit = int(os.environ.get("TNTMUX_TEST_TIMEOUT") or "600")

    try:
        since = marker.stat().st_mtime
        cmd = [
            gradle,
            "-p",
            "android",
            "-q",
            "--console=plain",
            "--configuration-cache",
            *profile_args,
            "-PtntmuxCoverage=true",
            *gradle_tests,
        ]
        status = run_limited(limit, cmd, env, stacks_dir)

        if status == 124:
            print(
                f"test.py: stopped after {limit} s; a test is waiting on something that never happens.",
                file=sys.stderr,
            )
            if any(stacks_dir.iterdir()):
                print(
                    f"test.py: its threads' stacks are in {stacks_dir}; the app's frames on the main thread:",
                    file=sys.stderr,
                )
                print_stuck_frames(stacks_dir)
            else:
                print(
                    "test.py: the watchdog found no test JVM of this checkout to record.",
                    file=sys.stderr,
                )
        else:
            shutil.rmtree(stacks_dir, ignore_errors=True)

        report_results(results, since)

        if profile_out is not None:
            recordings = sorted(
                path
                for path in profile_out.glob("*.jfr")
                if path.stat().st_size > 0
            )
            if recordings:
                for recording in recordings:
                    subprocess.run(
                        [
                            sys.executable,
                            "scripts/dev/profile-report.py",
                            str(recording),
                        ],
                        cwd=ROOT,
                    )
            else:
                print(
                    "test.py: the test JVM wrote no recording (did it exit before starting?)",
                    file=sys.stderr,
                )

        if status == 0:
            evidence.write_text(
                "".join(f"{probe}\n" for probe in probes), encoding="utf-8"
            )
        return status
    finally:
        marker.unlink(missing_ok=True)
        try:
            stacks_dir.rmdir()
        except OSError:
            pass


if __name__ == "__main__":
    raise SystemExit(main())
