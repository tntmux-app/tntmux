#!/usr/bin/env python3
"""Adversarial regression for run-device-tests.sh's fixed emulator ownership."""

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


def fail(message):
    print(f"{PROG}: {message}", file=sys.stderr)
    raise SystemExit(1)


def main():
    ci_dir = ROOT / ".ci"
    ci_dir.mkdir(parents=True, exist_ok=True)
    work = Path(
        tempfile.mkdtemp(prefix="tntmux-emulator-lock-test.", dir=str(ci_dir))
    )
    lock = work / "emulator.lock"
    ready = work / "ready"
    release = work / "release"
    adb_sentinel = work / "adb-called"
    tmp_a = work / "tmp-a"
    tmp_b = work / "tmp-b"
    fake_android_home = work / "android-home"
    holder = None
    cleaned = False

    def cleanup():
        nonlocal holder, cleaned
        if cleaned:
            return
        cleaned = True
        try:
            release.touch()
        except OSError:
            pass
        if holder is not None:
            proc = holder
            holder = None
            try:
                proc.wait(timeout=5)
            except subprocess.TimeoutExpired:
                proc.kill()
                proc.wait()
        shutil.rmtree(work, ignore_errors=True)

    def handle_signal(signum, _frame):
        signal.signal(signal.SIGINT, signal.SIG_IGN)
        signal.signal(signal.SIGTERM, signal.SIG_IGN)
        cleanup()
        os._exit(128 + signum)

    signal.signal(signal.SIGINT, handle_signal)
    signal.signal(signal.SIGTERM, handle_signal)

    try:
        tmp_a.mkdir(parents=True)
        tmp_b.mkdir(parents=True)
        (fake_android_home / "platform-tools").mkdir(parents=True)

        helper_sh = ROOT / "scripts/android/emulator-lifecycle.sh"
        for tmp_dir in (tmp_a, tmp_b):
            lock_out = subprocess.check_output(
                [
                    "bash",
                    "-c",
                    'source "$1"; tntmux_android_emulator_lock_path emulator-5556',
                    "lock",
                    str(helper_sh),
                ],
                env=dict(os.environ, TMPDIR=str(tmp_dir)),
                text=True,
            ).strip()
            if lock_out != "/tmp/tntmux-android-emulator-5556.lock":
                fail(
                    f"unexpected emulator lock path under TMPDIR={tmp_dir}: {lock_out}"
                )

        fake_adb = fake_android_home / "platform-tools/adb"
        fake_adb.write_text(
            '#!/usr/bin/env bash\n: >"$TNTMUX_LOCK_TEST_ADB_SENTINEL"\n',
            encoding="utf-8",
        )
        fake_adb.chmod(0o755)

        holder_code = (
            "import fcntl, pathlib, sys, time\n"
            "fh = open(sys.argv[1], 'ab+')\n"
            "fcntl.flock(fh.fileno(), fcntl.LOCK_EX | fcntl.LOCK_NB)\n"
            "pathlib.Path(sys.argv[2]).touch()\n"
            "release = pathlib.Path(sys.argv[3])\n"
            "while not release.exists():\n"
            "    time.sleep(0.05)\n"
        )
        holder = subprocess.Popen(
            [
                sys.executable,
                "-c",
                holder_code,
                str(lock),
                str(ready),
                str(release),
            ],
            env=dict(os.environ, TMPDIR=str(tmp_a)),
        )

        for _ in range(100):
            if ready.exists() or holder.poll() is not None:
                break
            time.sleep(0.05)
        if not ready.exists():
            fail("first contender did not acquire the fixture lock")

        contender = subprocess.run(
            [str(RUNNER), "--startup-fixture", str(lock)],
            env=dict(
                os.environ,
                TMPDIR=str(tmp_b),
                ANDROID_HOME=str(fake_android_home),
                TNTMUX_LOCK_TEST_ADB_SENTINEL=str(adb_sentinel),
            ),
            stdout=subprocess.PIPE,
            stderr=subprocess.STDOUT,
            text=True,
            encoding="utf-8",
            errors="replace",
        )
        output = contender.stdout.strip()
        expected = (
            "run-device-tests.sh: emulator-5556 is owned by another Android "
            "test run; refusing to disturb it"
        )
        if contender.returncode != 1:
            fail(
                f"second contender exited {contender.returncode} instead of 1\n{output}"
            )
        if output != expected:
            fail(
                f"second contender did not fail at the ownership boundary\n{output}"
            )
        if adb_sentinel.exists():
            fail("losing contender invoked ADB cleanup")
        if holder.poll() is not None:
            fail("losing contender disturbed the lock holder")

        release.touch()
        holder.wait(timeout=5)
        holder = None
        print(
            f"{PROG}: distinct-TMPDIR ownership and no-ADB-cleanup checks passed"
        )
        return 0
    finally:
        cleanup()


if __name__ == "__main__":
    raise SystemExit(main())
