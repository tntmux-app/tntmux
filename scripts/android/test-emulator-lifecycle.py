#!/usr/bin/env python3
"""Adversarial identity and signal tests for the Android emulator runner."""

import fcntl
import os
from pathlib import Path
import shutil
import signal
import subprocess
import sys
import tempfile
import time

PROG = Path(sys.argv[0]).name
ROOT = Path(__file__).resolve().parents[2]
RUNNER = ROOT / "scripts/android/run-device-tests.sh"
HELPER_SH = ROOT / "scripts/android/emulator-lifecycle.sh"

sys.path.insert(0, str(ROOT / "scripts/android"))
import emulator_lifecycle  # noqa: E402


def fail(message):
    print(f"{PROG}: {message}", file=sys.stderr)
    raise SystemExit(1)


def read_catalog_version(key):
    out = subprocess.check_output(
        [
            "bash",
            "-c",
            'set -euo pipefail; source "$1"; tntmux_catalog_version "$2"',
            "catalog",
            str(ROOT / "scripts/toolchain/catalog.sh"),
            key,
        ],
        text=True,
    )
    return out.strip()


def write_script(path, content):
    path.write_text(content, encoding="utf-8")
    path.chmod(0o755)


class CleanupState:
    def __init__(self, work_dir):
        self.work_dir = work_dir
        self.runner_proc = None
        self.runner_group = False
        self.runner_release = None
        self.owned_proc = None
        self.done = False

    def cleanup(self):
        if self.done:
            return
        self.done = True
        if self.runner_proc is not None:
            proc = self.runner_proc
            self.runner_proc = None
            if self.runner_group:
                try:
                    os.killpg(proc.pid, signal.SIGTERM)
                except OSError:
                    pass
            try:
                proc.terminate()
            except OSError:
                pass
            if self.runner_release is not None:
                try:
                    self.runner_release.touch()
                except OSError:
                    pass
            try:
                proc.wait(timeout=5)
            except subprocess.TimeoutExpired:
                if self.runner_group:
                    try:
                        os.killpg(proc.pid, signal.SIGKILL)
                    except OSError:
                        pass
                try:
                    proc.kill()
                    proc.wait(timeout=5)
                except OSError:
                    pass
        if self.owned_proc is not None:
            proc = self.owned_proc
            self.owned_proc = None
            try:
                proc.terminate()
                proc.wait(timeout=5)
            except (OSError, subprocess.TimeoutExpired):
                pass
        shutil.rmtree(self.work_dir, ignore_errors=True)


def run_tests(work, state):
    lock = work / "emulator.lock"

    # 1. A long-lived child must not retain the parent's ownership descriptor.
    isolation_script = (
        "set -euo pipefail\n"
        'source "$1"\n'
        'exec 9>"$2"\n'
        "flock -n 9\n"
        "tntmux_android_without_emulator_lock bash -c '[ ! -e /proc/$$/fd/9 ]'\n"
        '[ -e "/proc/$BASHPID/fd/9" ]\n'
    )
    res = subprocess.run(
        [
            "bash",
            "-c",
            isolation_script,
            "bash",
            str(HELPER_SH),
            str(work / "child-lock"),
        ],
        capture_output=True,
        text=True,
    )
    if res.returncode != 0:
        fail(f"descriptor isolation failed: {res.stderr}")

    # 2. Fresh UI dump checks.
    fake_dump_adb = work / "fake-dump-adb"
    dump_state = work / "dump-available"
    write_script(
        fake_dump_adb,
        """#!/usr/bin/env bash
case "$*" in
    *"shell rm -f"*) rm -f "$TNTMUX_DUMP_STATE" ;;
    *uiautomator*)
        [ "$TNTMUX_DUMP_WRITES" = 0 ] || : >"$TNTMUX_DUMP_STATE"
        exit "$TNTMUX_DUMP_STATUS"
        ;;
    *exec-out*)
        [ -e "$TNTMUX_DUMP_STATE" ] || exit 1
        printf '<current-ui/>\\n'
        ;;
    *) exit 1 ;;
esac
""",
    )
    os.environ["TNTMUX_DUMP_STATE"] = str(dump_state)
    dump_state.touch()
    os.environ["TNTMUX_DUMP_WRITES"] = "0"
    os.environ["TNTMUX_DUMP_STATUS"] = "1"
    if emulator_lifecycle.dump_ui(str(fake_dump_adb), "emulator-5556"):
        fail("failed UIAutomator dump returned stale coordinates")
    os.environ["TNTMUX_DUMP_STATUS"] = "0"
    if emulator_lifecycle.dump_ui(str(fake_dump_adb), "emulator-5556"):
        fail(
            "zero-exit UIAutomator without a new dump returned stale coordinates"
        )
    os.environ["TNTMUX_DUMP_WRITES"] = "1"
    if (
        emulator_lifecycle.dump_ui(str(fake_dump_adb), "emulator-5556")
        != "<current-ui/>\n"
    ):
        fail("successful UIAutomator dump did not return current XML")

    # 3. Resumed Activity polling checks.
    fake_act_adb = work / "fake-activity-adb"
    write_script(
        fake_act_adb,
        """#!/usr/bin/env bash
printf '%s\\n' "$TNTMUX_ACT_DUMP"
exit "$TNTMUX_ACT_STATUS"
""",
    )
    os.environ["TNTMUX_ACT_STATUS"] = "0"
    for expected in (
        "topResumedActivity=ActivityRecord{ com.tntmux/.MainActivity }",
        "mResumedActivity: ActivityRecord{ com.android.launcher/.Home }",
    ):
        os.environ["TNTMUX_ACT_DUMP"] = expected
        if (
            emulator_lifecycle.resumed_activity(
                str(fake_act_adb), "emulator-5556"
            )
            != expected
        ):
            fail(f"did not parse resumed Activity line: {expected}")

    os.environ["TNTMUX_ACT_DUMP"] = "unrecognized Activity dump"
    if (
        emulator_lifecycle.resumed_activity(
            str(fake_act_adb), "emulator-5556", attempts=1
        )
        is not None
    ):
        fail("missing resumed-Activity field was accepted as backgrounded")

    os.environ["TNTMUX_ACT_DUMP"] = (
        "topResumedActivity=ActivityRecord{ com.tntmux/.MainActivity }"
    )
    os.environ["TNTMUX_ACT_STATUS"] = "1"
    if (
        emulator_lifecycle.resumed_activity(
            str(fake_act_adb), "emulator-5556", attempts=1
        )
        is not None
    ):
        fail("failed Activity dump was accepted as backgrounded")

    samples_file = work / "activity-samples"
    samples_file.write_text("0\n", encoding="utf-8")
    gap_act_adb = work / "gap-activity-adb"
    write_script(
        gap_act_adb,
        """#!/usr/bin/env bash
samples=$(($(cat "$TNTMUX_ACT_SAMPLES") + 1))
echo "$samples" >"$TNTMUX_ACT_SAMPLES"
if [ "$samples" -le 2 ]; then
    echo 'mFocusedApp=null'
else
    echo 'topResumedActivity=ActivityRecord{ com.android.launcher/.Home }'
fi
""",
    )
    os.environ["TNTMUX_ACT_SAMPLES"] = str(samples_file)
    got = emulator_lifecycle.resumed_activity(str(gap_act_adb), "emulator-5556")
    if got != "topResumedActivity=ActivityRecord{ com.android.launcher/.Home }":
        fail("a dump between two Activities ended the observation")
    if samples_file.read_text(encoding="utf-8").strip() != "3":
        fail("expected exactly 3 Activity samples across the gap")

    # 4. Dead child and foreign AVD rejection without `adb emu kill`.
    fake_adb = work / "adb"
    adb_log = work / "adb.log"
    adb_kill_sentinel = work / "adb-kill"
    emulator_log = work / "emulator.log"
    emulator_log.touch()
    write_script(
        fake_adb,
        """#!/usr/bin/env bash
printf '%s\\n' "$*" >>"$TNTMUX_LIFECYCLE_ADB_LOG"
case "$*" in
    *"shell getprop sys.boot_completed"*) printf '1\\n' ;;
    *"emu avd name"*) printf 'foreign-avd\\nOK\\n' ;;
    *"emu kill"*) : >"$TNTMUX_LIFECYCLE_ADB_KILL_SENTINEL" ;;
esac
""",
    )
    os.environ["TNTMUX_LIFECYCLE_ADB_LOG"] = str(adb_log)
    os.environ["TNTMUX_LIFECYCLE_ADB_KILL_SENTINEL"] = str(adb_kill_sentinel)

    dead = subprocess.Popen(["false"])
    dead.wait()
    if emulator_lifecycle.wait_for_owned_emulator(
        str(fake_adb),
        "emulator-5556",
        str(dead.pid),
        "expected-avd",
        str(emulator_log),
        attempts=1,
    ):
        fail("dead emulator child was accepted")
    if adb_log.exists():
        fail("dead emulator child allowed a foreign ADB probe")

    owned = subprocess.Popen(["sleep", "30"])
    state.owned_proc = owned
    ok = emulator_lifecycle.wait_for_owned_emulator(
        str(fake_adb),
        "emulator-5556",
        str(owned.pid),
        "expected-avd",
        str(emulator_log),
        attempts=1,
    )
    owned.terminate()
    owned.wait()
    state.owned_proc = None
    if ok:
        fail("foreign AVD identity was accepted")
    if adb_kill_sentinel.exists():
        fail("identity rejection invoked adb emu kill")

    # 5. Exact-once signal cleanup (shell TERM and process-group TERM).
    cmake = read_catalog_version("android-cmake")
    ndk = read_catalog_version("android-ndk")
    for mode in ("shell", "group"):
        case_dir = work / f"signal-{mode}"
        fake_home = case_dir / "android-home"
        fake_bin = case_dir / "bin"
        grep_log = case_dir / "grep.log"
        rm_log = case_dir / "rm.log"
        ready = case_dir / "ready"
        release = case_dir / "release"
        runner_out = case_dir / "runner.out"

        for subdir in (
            fake_bin,
            fake_home / "system-images/android-36/google_apis/x86_64",
            fake_home / "cmake" / cmake,
            fake_home / "ndk" / ndk,
        ):
            subdir.mkdir(parents=True, exist_ok=True)
        (
            fake_home
            / "system-images/android-36/google_apis/x86_64/package.xml"
        ).touch()
        shutil.copy2(
            ROOT / "scripts/toolchain/sdk/cmake.xml",
            fake_home / "cmake" / cmake / "package.xml",
        )
        shutil.copy2(
            ROOT / "scripts/toolchain/sdk/ndk.xml",
            fake_home / "ndk" / ndk / "package.xml",
        )
        write_script(
            fake_bin / "grep",
            """#!/usr/bin/env bash
printf '%s\\n' "$*" >>"$TNTMUX_SIGNAL_GREP_LOG"
printf '%s\\n' "$BASHPID" >"$TNTMUX_SIGNAL_READY"
while [ ! -e "$TNTMUX_SIGNAL_RELEASE" ]; do
    kill -0 "$PPID" >/dev/null 2>&1 || exit 143
    sleep 0.05 9>&-
done
exit 0
""",
        )
        write_script(
            fake_bin / "rm",
            """#!/usr/bin/env bash
printf '%s\\n' "$*" >>"$TNTMUX_SIGNAL_RM_LOG"
exec /usr/bin/rm "$@"
""",
        )

        env = dict(
            os.environ,
            PATH=f"{fake_bin}:{os.environ.get('PATH', '')}",
            ANDROID_HOME=str(fake_home),
            TNTMUX_SIGNAL_GREP_LOG=str(grep_log),
            TNTMUX_SIGNAL_RM_LOG=str(rm_log),
            TNTMUX_SIGNAL_READY=str(ready),
            TNTMUX_SIGNAL_RELEASE=str(release),
        )
        with open(runner_out, "wb") as out_fh:
            proc = subprocess.Popen(
                [str(RUNNER), "--startup-fixture", str(lock)],
                env=env,
                stdout=out_fh,
                stderr=subprocess.STDOUT,
                start_new_session=(mode == "group"),
            )
        state.runner_proc = proc
        state.runner_release = release
        state.runner_group = mode == "group"

        for _ in range(100):
            if ready.exists() or proc.poll() is not None:
                break
            time.sleep(0.05)
        if not ready.exists():
            fail(f"{mode} signal runner did not reach the trapped boundary")

        # Test-only cancellation gate used by test_host_isolation.py.
        test_mode = os.environ.get("TNTMUX_LIFECYCLE_TEST_MODE", "")
        test_ready = os.environ.get("TNTMUX_LIFECYCLE_TEST_READY", "")
        if test_mode == mode and test_ready:
            grep_pid = ready.read_text(encoding="utf-8").strip()
            Path(test_ready).write_text(
                f"{proc.pid}\n{grep_pid}\n", encoding="utf-8"
            )
            while True:
                time.sleep(0.05)

        if mode == "group":
            os.killpg(proc.pid, signal.SIGTERM)
        else:
            proc.terminate()
            release.touch()

        rc = proc.wait(timeout=15)
        status = 128 + (-rc) if rc < 0 else rc
        state.runner_proc = None
        state.runner_release = None
        if status != 143:
            print(
                runner_out.read_text(encoding="utf-8", errors="replace"),
                file=sys.stderr,
            )
            fail(f"{mode} TERM exited {status} instead of 143")
        if len(grep_log.read_text(encoding="utf-8").splitlines()) != 1:
            fail(f"{mode} TERM continued into a post-signal probe")
        rm_lines = rm_log.read_text(encoding="utf-8").splitlines()
        if len(rm_lines) != 2:
            print("\n".join(rm_lines), file=sys.stderr)
            fail(f"{mode} TERM did not run cleanup exactly once")
        with open(lock, "ab+") as lock_fh:
            try:
                fcntl.flock(lock_fh.fileno(), fcntl.LOCK_EX | fcntl.LOCK_NB)
                fcntl.flock(lock_fh.fileno(), fcntl.LOCK_UN)
            except BlockingIOError:
                fail(f"{mode} TERM did not release the emulator lock")

    # 6. Guest readiness checks.
    ready_adb = work / "ready-adb"
    write_script(
        ready_adb,
        """#!/usr/bin/env bash
printf '%s\\n' "$*" >>"$TNTMUX_READY_LOG"
[ "$1 $2" = "-s emulator-5556" ] || exit 1
case "$*" in
    *"shell nc -w 3 10.0.2.2 2222 </dev/null"*)
        banner=$(sed -n 1p "$TNTMUX_READY_BANNERS"); sed -i 1d "$TNTMUX_READY_BANNERS"
        [ "$banner" = none ] || printf '%s\\r\\n' "$banner" ;;
    *"shell cat /proc/loadavg"*)
        load=$(sed -n 1p "$TNTMUX_READY_LOADS"); [ "$(wc -l <"$TNTMUX_READY_LOADS")" -le 1 ] || sed -i 1d "$TNTMUX_READY_LOADS"
        printf '%s 3.00 2.00 1/900 4242\\r\\n' "$load" ;;
    *) exit 1 ;;
esac
""",
    )
    ready_log = work / "ready.log"
    ready_banners = work / "ready-banners"
    ready_loads = work / "ready-loads"
    os.environ["TNTMUX_READY_LOG"] = str(ready_log)
    os.environ["TNTMUX_READY_BANNERS"] = str(ready_banners)
    os.environ["TNTMUX_READY_LOADS"] = str(ready_loads)

    def run_ready_case(expected_rc, seconds, banners, loads):
        ready_banners.write_text("\n".join(banners) + "\n", encoding="utf-8")
        ready_loads.write_text("\n".join(loads) + "\n", encoding="utf-8")
        ready_log.write_text("", encoding="utf-8")
        proc = subprocess.run(
            [
                "bash",
                "-c",
                'source "$1"; shift; tntmux_android_wait_for_guest_ready "$@"',
                "guest",
                str(HELPER_SH),
                str(ready_adb),
                "emulator-5556",
                "10.0.2.2",
                "2222",
                "4",
                str(seconds),
                "0",
            ],
            capture_output=True,
            text=True,
            encoding="utf-8",
            errors="replace",
        )
        out = proc.stdout + proc.stderr
        if proc.returncode != expected_rc:
            fail(
                f"guest readiness returned {proc.returncode}, not {expected_rc}, "
                f"for banners {banners} loads {loads}:\n{out}"
            )
        return out

    out = run_ready_case(
        0,
        5,
        ["none", "none", "SSH-2.0-OpenSSH_9.9", "unused"],
        ["9.5", "7.2", "6.0", "3.99"],
    )
    for snippet in (
        "guest at first: load 9.5, does not reach 10.0.2.2:2222 yet",
        "it reaches 10.0.2.2:2222, load 3.99",
    ):
        if snippet not in out:
            fail(f'guest readiness did not say "{snippet}"; it said:\n{out}')
    if out.count("guest at first") != 1:
        fail("guest readiness logged its first poll more than once")
    log_text = ready_log.read_text(encoding="utf-8")
    if log_text.count("shell nc") != 3 or log_text.count("loadavg") != 4:
        fail(f"guest readiness polled the wrong number of times:\n{log_text}")

    out = run_ready_case(1, 0, ["none"], ["1.0"])
    if "does not reach 10.0.2.2:2222 after 0 s (load 1.0)" not in out:
        fail(f"unexpected unreachable guest output:\n{out}")

    out = run_ready_case(0, 0, ["SSH-2.0-OpenSSH_9.9"], ["4.00"])
    for snippet in (
        "guest at first: load 4.00, reaches 10.0.2.2:2222",
        "load still 4.00 (limit 4) after 0 s; going on",
    ):
        if snippet not in out:
            fail(f'guest readiness did not say "{snippet}"; it said:\n{out}')

    out = run_ready_case(0, 0, ["SSH-2.0-OpenSSH_9.9"], ["error:"])
    if "load still error: (limit 4)" not in out:
        fail(f"unexpected non-numeric load output:\n{out}")

    print(
        f"{PROG}: descriptor isolation, fresh UI dumps, foreign-device admission, "
        "exact-once signal cleanup and guest readiness checks passed"
    )


def main():
    ci_dir = ROOT / ".ci"
    ci_dir.mkdir(parents=True, exist_ok=True)
    work = Path(
        tempfile.mkdtemp(
            prefix="tntmux-emulator-lifecycle-test.", dir=str(ci_dir)
        )
    )
    state = CleanupState(work)

    def handle_signal(signum, _frame):
        signal.signal(signal.SIGINT, signal.SIG_IGN)
        signal.signal(signal.SIGTERM, signal.SIG_IGN)
        state.cleanup()
        os._exit(128 + signum)

    signal.signal(signal.SIGINT, handle_signal)
    signal.signal(signal.SIGTERM, handle_signal)
    try:
        run_tests(work, state)
        return 0
    finally:
        state.cleanup()


if __name__ == "__main__":
    raise SystemExit(main())
