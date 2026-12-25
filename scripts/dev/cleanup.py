#!/usr/bin/env python3
"""Reclaim what deleted worktrees and crashed test runs leave behind.

Usage:
  scripts/dev/cleanup.py [--dry-run]

Cleans:
  - Gradle JVMs (daemons, test executors, workers) whose working directory was
    deleted: TERM, then KILL.
  - /tmp/robolectric-nativeruntime* directories older than ten minutes that no
    process has open.
  - Path-keyed termlib host builds holding a CMakeCache.txt whose checkout is
    gone and that no process has open, plus interrupted build directories.
  - Per-checkout Gradle project caches whose checkout is gone, untouched for a
    week.
  - Stored tntmux-ffi builds unused for three days and interrupted stores.
  - Idle Gradle and Kotlin daemons (no CPU over 5 s, no child), never CI's.
"""

import glob
import hashlib
import os
from pathlib import Path
import re
import shutil
import signal
import subprocess
import sys
import time

SCRIPT_DIR = Path(__file__).resolve().parent


def is_owned_by_me(path):
    """Returns whether path exists and is owned by the current effective UID."""
    try:
        return path.stat().st_uid == os.geteuid()
    except OSError:
        return False


def main_checkout():
    """Returns the primary git worktree path for this repository."""
    out = subprocess.check_output(
        ["git", "-C", str(SCRIPT_DIR), "worktree", "list", "--porcelain"],
        text=True,
    )
    for line in out.splitlines():
        if line.startswith("worktree "):
            return Path(line[len("worktree ") :])
    raise RuntimeError("cleanup.py: could not locate main worktree")


def act_rm(path, dry):
    """Removes a file or directory tree unless dry-run is set."""
    if dry:
        print(f"would: rm -rf {path}")
        return
    if path.is_dir() and not path.is_symlink():
        shutil.rmtree(path, ignore_errors=True)
    else:
        path.unlink(missing_ok=True)


def act_kill(pids, sig, dry):
    """Sends sig to each pid unless dry-run is set."""
    if dry:
        flag = "-9 " if sig == signal.SIGKILL else ""
        print(f"would: kill {flag}{' '.join(str(p) for p in pids)}")
        return
    for pid in pids:
        try:
            os.kill(pid, sig)
        except OSError:
            pass


def read_cpu_ticks(pid):
    """Returns utime + stime ticks from /proc/<pid>/stat, or None if unreadable."""
    try:
        stat = Path(f"/proc/{pid}/stat").read_text(
            encoding="utf-8", errors="replace"
        )
    except OSError:
        return None
    rparen = stat.rfind(")")
    if rparen < 0:
        return None
    fields = stat[rparen + 2 :].split()
    if len(fields) < 13:
        return None
    # Field index 11 is utime (field 14), and 12 is stime (field 15).
    return int(fields[11]) + int(fields[12])


def has_child_processes(pid):
    """Returns whether any process in /proc has ppid equal to pid."""
    for entry in Path("/proc").iterdir():
        if not entry.name.isdigit():
            continue
        try:
            stat = (entry / "stat").read_text(
                encoding="utf-8", errors="replace"
            )
        except OSError:
            continue
        rparen = stat.rfind(")")
        if rparen < 0:
            continue
        fields = stat[rparen + 2 :].split()
        if len(fields) >= 2 and int(fields[1]) == pid:
            return True
    return False


def collect_in_use_paths():
    """Returns paths matching robolectric-nativeruntime or termlib-host in use."""
    pattern = re.compile(
        r"(/tmp/robolectric-nativeruntime|termlib-host/)[^ \n]*"
    )
    found = set()
    proc_root = Path("/proc")
    if not proc_root.is_dir():
        return found
    for entry in proc_root.iterdir():
        if not entry.name.isdigit():
            continue
        try:
            for fd in (entry / "fd").iterdir():
                try:
                    target = os.readlink(fd)
                except OSError:
                    continue
                for match in pattern.finditer(target):
                    found.add(match.group(0))
        except OSError:
            pass
        try:
            maps = (entry / "maps").read_text(
                encoding="utf-8", errors="replace"
            )
            for match in pattern.finditer(maps):
                found.add(match.group(0))
        except OSError:
            pass
        try:
            cwd = os.readlink(entry / "cwd") + "/"
            for match in pattern.finditer(cwd):
                found.add(match.group(0))
        except OSError:
            pass
    return found


def path_is_used(needle, in_use):
    """Returns whether needle is a substring of any path in in_use."""
    return any(needle in entry for entry in in_use)


def live_checkout_keys(main):
    """Returns the 16-hex SHA-256 keys of every live worktree and CI clone."""
    out = subprocess.check_output(
        ["git", "-C", str(main), "worktree", "list", "--porcelain"], text=True
    )
    paths = [
        line[len("worktree ") :]
        for line in out.splitlines()
        if line.startswith("worktree ")
    ]
    for pattern in (
        str(main / ".ci/runner/*/_work/*/*"),
        str(main / ".ci/host-isolation-worktree"),
    ):
        for match in glob.glob(pattern):
            if os.path.isdir(match):
                paths.append(match)
    paths.extend(
        str(marker.parent)
        for marker in main.glob(".ci/runner/*/_work/*/*/*/.git")
    )
    return {
        hashlib.sha256(path.strip().encode("utf-8")).hexdigest()[:16]
        for path in paths
    }


def older_than(path, seconds, now):
    """Returns whether path's mtime is more than seconds before now."""
    try:
        return (now - path.stat().st_mtime) > seconds
    except OSError:
        return False


def main(argv=None):
    args = sys.argv[1:] if argv is None else argv
    dry = False
    if args == ["--dry-run"]:
        dry = True
    elif args in (["-h"], ["--help"]):
        print(__doc__.strip())
        return 0
    elif args:
        print(__doc__.strip(), file=sys.stderr)
        return 2

    cache = Path(
        os.environ.get("TNTMUX_BUILD_CACHE")
        or (
            Path(
                os.environ.get("XDG_CACHE_HOME") or str(Path.home() / ".cache")
            )
            / "tntmux/build-v1"
        )
    )
    main_dir = main_checkout()
    uid = os.geteuid()

    # 1. Orphaned Gradle JVMs whose working directory was deleted.
    orphans = []
    proc_root = Path("/proc")
    if proc_root.is_dir():
        for entry in proc_root.iterdir():
            if not entry.name.isdigit() or not is_owned_by_me(entry):
                continue
            try:
                cwd = os.readlink(entry / "cwd")
            except OSError:
                continue
            if not cwd.endswith(" (deleted)"):
                continue
            try:
                cmdline = (entry / "cmdline").read_bytes().replace(b"\0", b" ")
                command = cmdline.decode("utf-8", errors="replace")
            except OSError:
                continue
            if any(
                tag in command
                for tag in (
                    "GradleDaemon",
                    "Gradle Test Executor",
                    "GradleWorkerMain",
                )
            ):
                pid = int(entry.name)
                print(f"orphaned Gradle JVM {pid}: {command[:80]}")
                orphans.append(pid)

    if orphans:
        act_kill(orphans, signal.SIGTERM, dry)
        if not dry:
            time.sleep(5)
        act_kill(orphans, signal.SIGKILL, dry)

    # 2. Idle Gradle and Kotlin daemons (never CI's).
    idle_candidates = []
    if proc_root.is_dir():
        daemon_re = re.compile(r"GradleDaemon|KotlinCompileDaemon")
        ci_prefix = f"{main_dir}/.ci/"
        for entry in proc_root.iterdir():
            if not entry.name.isdigit():
                continue
            try:
                if entry.stat().st_uid != uid:
                    continue
                cmdline = (
                    (entry / "cmdline")
                    .read_bytes()
                    .replace(b"\0", b" ")
                    .decode("utf-8", errors="replace")
                )
            except OSError:
                continue
            match = daemon_re.search(cmdline)
            if not match:
                continue
            try:
                cwd = os.readlink(entry / "cwd")
            except OSError:
                continue
            if cwd.startswith(ci_prefix) or "/ci/gradle/" in cwd:
                continue
            pid = int(entry.name)
            if has_child_processes(pid):
                continue
            before = read_cpu_ticks(pid)
            if before is not None:
                idle_candidates.append((pid, before, match.group(0)))

    if idle_candidates:
        time.sleep(5)
        for pid, before, kind in idle_candidates:
            after = read_cpu_ticks(pid)
            if after is None or (after - before) >= 5:
                continue
            if has_child_processes(pid):
                continue
            print(f"idle daemon {pid}: {kind}")
            act_kill([pid], signal.SIGTERM, dry)

    # 3. Unused /tmp/robolectric-nativeruntime* directories older than 10 min.
    in_use = collect_in_use_paths()
    now = time.time()
    for match in sorted(glob.glob("/tmp/robolectric-nativeruntime*")):
        runtime = Path(match)
        if not runtime.is_dir() or not is_owned_by_me(runtime):
            continue
        if not older_than(runtime, 10 * 60, now):
            continue
        if path_is_used(str(runtime), in_use):
            continue
        print(f"unused {runtime}")
        act_rm(runtime, dry)

    # 4. Path-keyed termlib builds and interrupted termlib builds.
    live = live_checkout_keys(main_dir)
    termlib_dir = cache / "termlib-host"
    if termlib_dir.is_dir():
        for build in sorted(termlib_dir.iterdir()):
            if not build.is_dir():
                continue
            if build.name.startswith(".build-"):
                if older_than(build, 60 * 60, now):
                    print(f"interrupted termlib build {build}")
                    act_rm(build, dry)
                continue
            if build.name.startswith("."):
                continue
            if not (build / "CMakeCache.txt").is_file():
                continue
            if build.name in live:
                continue
            if path_is_used(f"termlib-host/{build.name}/", in_use):
                continue
            print(f"path-keyed termlib build {build}")
            act_rm(build, dry)

    # 5. Stored tntmux-ffi builds and interrupted stores.
    ffi_dir = cache / "ffi-bindings"
    if ffi_dir.is_dir():
        for entry in sorted(ffi_dir.iterdir()):
            if not entry.is_dir():
                continue
            if entry.name.startswith(".store-"):
                if older_than(entry, 60 * 60, now):
                    print(f"interrupted tntmux-ffi store {entry}")
                    act_rm(entry, dry)
                continue
            if entry.name.startswith("."):
                continue
            complete = entry / "complete"
            if complete.is_file():
                # find -mtime +2 matches files older than 3 * 24 hours.
                if not older_than(complete, 3 * 24 * 60 * 60, now):
                    continue
                print(f"stored tntmux-ffi build unused for three days {entry}")
            else:
                if not older_than(entry, 60 * 60, now):
                    continue
                print(f"incomplete stored tntmux-ffi build {entry}")
            if dry:
                print(f"would: rm -f {complete}")
            else:
                complete.unlink(missing_ok=True)
            act_rm(entry, dry)

    # 6. Per-checkout Gradle project caches of removed checkouts (> 7 days).
    projects_dir = cache / "gradle-projects"
    if projects_dir.is_dir():
        for project in sorted(projects_dir.iterdir()):
            if (
                not project.is_dir()
                or project.name.startswith(".")
                or project.name in live
            ):
                continue
            if not older_than(project, 8 * 24 * 60 * 60, now):
                continue
            print(f"Gradle project cache of a removed checkout {project}")
            act_rm(project, dry)

    for target in (Path("/tmp"), cache):
        if target.is_dir():
            df = subprocess.check_output(
                ["df", "-h", str(target)], text=True
            ).splitlines()
            for line in df[1:]:
                print(line)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
