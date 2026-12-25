#!/usr/bin/env python3
"""Shared ownership and readiness helpers for the fixed-port Android emulator runner."""

import os
from pathlib import Path
import re
import select
import subprocess
import sys
import time


def emulator_lock_path(serial, override=""):
    """Returns the host-wide lock path for serial, or override when supplied."""
    if override:
        return override
    return f"/tmp/tntmux-android-{serial}.lock"


def same_file(path_a, path_b):
    """Returns whether path_a and path_b refer to the same inode."""
    try:
        return os.path.samefile(path_a, path_b)
    except OSError:
        return False


def proc_ppid(pid):
    """Reads PPid from /proc/<pid>/status, or returns None if unavailable."""
    try:
        text = Path(f"/proc/{pid}/status").read_text(
            encoding="utf-8", errors="replace"
        )
    except OSError:
        return None
    for line in text.splitlines():
        parts = line.split()
        if len(parts) >= 2 and parts[0] == "PPid:":
            return parts[1]
    return None


def holds_write_flock(owner_pid):
    """Returns whether owner_pid's fd 9 holds an advisory write flock."""
    try:
        text = Path(f"/proc/{owner_pid}/fdinfo/9").read_text(
            encoding="utf-8", errors="replace"
        )
    except OSError:
        return False
    for line in text.splitlines():
        parts = line.split()
        if (
            len(parts) >= 5
            and parts[0] == "lock:"
            and parts[2] == "FLOCK"
            and parts[3] == "ADVISORY"
            and parts[4] == "WRITE"
        ):
            return True
    return False


def exe_matches(emulator_pid, expected_executable):
    """Checks /proc/<emulator_pid>/exe against expected_executable, falling back to sg kvm."""
    exe_path = f"/proc/{emulator_pid}/exe"
    if same_file(exe_path, expected_executable):
        return True
    quoted_exe = expected_executable.replace("'", "'\\''")
    try:
        probe = subprocess.run(
            ["sg", "kvm", "-c", f"test '{exe_path}' -ef '{quoted_exe}'"],
            stdout=subprocess.DEVNULL,
            stderr=subprocess.DEVNULL,
            close_fds=True,
        )
        return probe.returncode == 0
    except OSError:
        return False


def assert_fixture_parent(
    emulator_pid, owner_pid, lock_path, expected_executable, expected_avd
):
    """Verifies owner_pid holds lock_path on fd 9 and owns emulator_pid for expected_avd."""
    if not (emulator_pid.isdigit() and owner_pid.isdigit()):
        return False
    owned_avds = {
        f"tntmux-device-api36-{owner_pid}",
        f"tntmux-device-api37-{owner_pid}",
    }
    if (
        proc_ppid(emulator_pid) != owner_pid
        or not same_file(f"/proc/{owner_pid}/fd/9", lock_path)
        or not holds_write_flock(owner_pid)
        or not exe_matches(emulator_pid, expected_executable)
        or expected_avd not in owned_avds
    ):
        print(
            "emulator helper: caller does not own this emulator fixture",
            file=sys.stderr,
        )
        return False
    try:
        raw = Path(f"/proc/{emulator_pid}/cmdline").read_bytes()
    except OSError:
        return False
    parts = raw[:-1].split(b"\0") if raw.endswith(b"\0") else raw.split(b"\0")
    arguments = (
        [arg.decode("utf-8", errors="replace") for arg in parts] if raw else []
    )
    avd_count = 0
    port_count = 0
    for index, arg in enumerate(arguments):
        nxt = arguments[index + 1] if index + 1 < len(arguments) else ""
        if arg == "-avd":
            if nxt != expected_avd:
                return False
            avd_count += 1
        elif arg == "-port":
            if nxt != "5556":
                return False
            port_count += 1
    return avd_count == 1 and port_count == 1


def dump_ui(adb, serial):
    """Removes any prior dump, runs UIAutomator, and returns the fresh XML or None."""
    rm_res = subprocess.run(
        [adb, "-s", serial, "shell", "rm", "-f", "/sdcard/tntmux-window.xml"],
        stdout=subprocess.DEVNULL,
        stderr=subprocess.DEVNULL,
    )
    if rm_res.returncode != 0:
        return None
    dump_res = subprocess.run(
        [
            adb,
            "-s",
            serial,
            "shell",
            "uiautomator",
            "dump",
            "/sdcard/tntmux-window.xml",
        ],
        stdout=subprocess.DEVNULL,
        stderr=subprocess.DEVNULL,
    )
    if dump_res.returncode != 0:
        return None
    cat_res = subprocess.run(
        [adb, "-s", serial, "exec-out", "cat", "/sdcard/tntmux-window.xml"],
        stdout=subprocess.PIPE,
        stderr=subprocess.DEVNULL,
        text=True,
        encoding="utf-8",
        errors="replace",
    )
    if cat_res.returncode != 0:
        return None
    return cat_res.stdout


def resumed_activity(adb, serial, attempts=20):
    """Polls dumpsys activity activities until a resumed Activity line is observed."""
    pattern = re.compile(r"(topResumedActivity|mResumedActivity)[=:]")
    for attempt in range(1, attempts + 1):
        res = subprocess.run(
            [adb, "-s", serial, "shell", "dumpsys", "activity", "activities"],
            stdout=subprocess.PIPE,
            stderr=subprocess.DEVNULL,
            text=True,
            encoding="utf-8",
            errors="replace",
        )
        if res.returncode == 0:
            for line in res.stdout.splitlines():
                if pattern.search(line):
                    return line
        if attempt < attempts:
            time.sleep(0.1)
    print("could not observe the resumed Android Activity", file=sys.stderr)
    return None


def pid_alive(pid):
    try:
        os.kill(pid, 0)
        return True
    except OSError:
        return False


def print_log_tail(log_path, lines=80):
    try:
        content = Path(log_path).read_text(encoding="utf-8", errors="replace")
    except OSError:
        return
    tail = content.splitlines()[-lines:]
    if tail:
        print("\n".join(tail), file=sys.stderr)


def wait_for_owned_emulator(
    adb, serial, emulator_pid, expected_avd, emulator_log, attempts=90
):
    """Waits for boot completion while checking child liveness and AVD identity."""
    pid = int(emulator_pid)
    for _ in range(attempts):
        if not pid_alive(pid):
            print("emulator exited during boot", file=sys.stderr)
            print_log_tail(emulator_log)
            return False
        boot = subprocess.run(
            [adb, "-s", serial, "shell", "getprop", "sys.boot_completed"],
            stdout=subprocess.PIPE,
            stderr=subprocess.DEVNULL,
            text=True,
            encoding="utf-8",
            errors="replace",
        )
        if boot.stdout.replace("\r", "").strip() == "1":
            if not pid_alive(pid):
                print(
                    "emulator exited while reporting boot completion",
                    file=sys.stderr,
                )
                print_log_tail(emulator_log)
                return False
            avd_res = subprocess.run(
                [adb, "-s", serial, "emu", "avd", "name"],
                stdout=subprocess.PIPE,
                stderr=subprocess.DEVNULL,
                text=True,
                encoding="utf-8",
                errors="replace",
            )
            avd_lines = avd_res.stdout.replace("\r", "").splitlines()
            observed_avd = avd_lines[0] if avd_lines else ""
            if not pid_alive(pid):
                print(
                    "emulator exited while verifying AVD identity",
                    file=sys.stderr,
                )
                print_log_tail(emulator_log)
                return False
            if observed_avd != expected_avd:
                shown = observed_avd or "<unknown>"
                print(
                    f"fixed serial {serial} belongs to unexpected AVD: {shown}",
                    file=sys.stderr,
                )
                return False
            return True
        time.sleep(2)
    print(
        f"emulator did not boot within {attempts * 2} seconds", file=sys.stderr
    )
    print_log_tail(emulator_log)
    return False


def read_ssh_banner(adb, serial, host, port, timeout_seconds=15.0):
    """Reads up to 8 non-CR bytes from guest nc and stops once collected or timed out."""
    proc = subprocess.Popen(
        [adb, "-s", serial, "shell", f"nc -w 3 {host} {port} </dev/null"],
        stdin=subprocess.DEVNULL,
        stdout=subprocess.PIPE,
        stderr=subprocess.DEVNULL,
    )
    buf = bytearray()
    end = time.monotonic() + timeout_seconds
    try:
        assert proc.stdout is not None
        fd = proc.stdout.fileno()
        while len(buf) < 8:
            remaining = end - time.monotonic()
            if remaining <= 0:
                break
            ready, _, _ = select.select([fd], [], [], remaining)
            if not ready:
                break
            chunk = os.read(fd, 8 - len(buf))
            if not chunk:
                break
            for byte in chunk:
                if byte != 13:
                    buf.append(byte)
                    if len(buf) >= 8:
                        break
    finally:
        if proc.poll() is None:
            proc.kill()
        try:
            proc.wait(timeout=5)
        except subprocess.TimeoutExpired:
            pass
    return buf.decode("utf-8", errors="replace")


def wait_for_guest_ready(adb, serial, host, port, limit, seconds, interval=5.0):
    """Waits until the guest reaches host:port over SSH and its 1-min load drops under limit."""
    start = time.monotonic()
    deadline = start + float(seconds)
    reached = False
    polls = 0
    limit_val = float(limit)
    load_re = re.compile(r"\A[0-9.]+\Z")

    while True:
        if not reached:
            banner = read_ssh_banner(adb, serial, host, port, 15.0)
            if banner.startswith(("SSH-2.0", "SSH-1.99")):
                reached = True

        load = ""
        try:
            load_res = subprocess.run(
                [adb, "-s", serial, "shell", "cat", "/proc/loadavg"],
                stdin=subprocess.DEVNULL,
                stdout=subprocess.PIPE,
                stderr=subprocess.DEVNULL,
                text=True,
                encoding="utf-8",
                errors="replace",
                timeout=10,
            )
            cleaned = load_res.stdout.replace("\r", "").strip()
            load = cleaned.split(" ", 1)[0] if cleaned else ""
        except subprocess.TimeoutExpired:
            pass

        polls += 1
        shown_load = load or "unknown"
        if polls == 1:
            if reached:
                print(
                    f"guest at first: load {shown_load}, reaches {host}:{port}",
                    file=sys.stderr,
                )
            else:
                print(
                    f"guest at first: load {shown_load}, does not reach {host}:{port} yet",
                    file=sys.stderr,
                )

        if reached and load_re.match(load):
            try:
                if float(load) < limit_val:
                    elapsed = int(time.monotonic() - start)
                    print(
                        f"guest ready after {elapsed} s: it reaches {host}:{port}, load {load}",
                        file=sys.stderr,
                    )
                    return True
            except ValueError:
                pass

        if time.monotonic() >= deadline:
            if reached:
                print(
                    f"guest load still {shown_load} (limit {limit}) after {seconds} s; going on",
                    file=sys.stderr,
                )
                return True
            print(
                f"guest does not reach {host}:{port} after {seconds} s (load {shown_load})",
                file=sys.stderr,
            )
            return False

        if float(interval) > 0:
            time.sleep(float(interval))


def main(argv=None):
    args = list(sys.argv[1:] if argv is None else argv)
    if not args:
        print("usage: emulator_lifecycle.py <subcommand> ...", file=sys.stderr)
        return 2
    subcmd = args[0]
    rest = args[1:]
    if subcmd == "assert-fixture-parent" and len(rest) == 5:
        return 0 if assert_fixture_parent(*rest) else 1
    if subcmd == "dump-ui" and len(rest) == 2:
        xml = dump_ui(*rest)
        if xml is None:
            return 1
        sys.stdout.write(xml)
        return 0
    if subcmd == "resumed-activity" and len(rest) in (2, 3):
        attempts = int(rest[2]) if len(rest) == 3 else 20
        line = resumed_activity(rest[0], rest[1], attempts=attempts)
        if line is None:
            return 1
        print(line)
        return 0
    if subcmd == "wait-for-owned-emulator" and len(rest) in (5, 6):
        attempts = int(rest[5]) if len(rest) == 6 else 90
        ok = wait_for_owned_emulator(
            rest[0], rest[1], rest[2], rest[3], rest[4], attempts=attempts
        )
        return 0 if ok else 1
    if subcmd == "wait-for-guest-ready" and len(rest) in (6, 7):
        interval = float(rest[6]) if len(rest) == 7 else 5.0
        ok = wait_for_guest_ready(
            rest[0],
            rest[1],
            rest[2],
            rest[3],
            rest[4],
            rest[5],
            interval=interval,
        )
        return 0 if ok else 1
    print(
        f"emulator_lifecycle.py: invalid arguments for {subcmd}",
        file=sys.stderr,
    )
    return 2


if __name__ == "__main__":
    raise SystemExit(main())
