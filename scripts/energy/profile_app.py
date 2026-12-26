#!/usr/bin/env python3
"""Measure TNTmux's foreground CPU on an attached phone for one scripted load.

Usage: profile_app.py [-s SERIAL] [-o DIR] [--package PKG] [--seconds N] [--perf] [--symbols DIR] LABEL

Reads the app's per-thread CPU (/proc/<pid>/task/*/stat) and frame counts
(dumpsys gfxinfo) before and after a window of N seconds (default 30, at least 1), samples
SurfaceFlinger's render rate and the app's frame-rate vote during it, and
prints CPU per thread, CPU per frame and frame-time percentiles. It also reads
GPU time per frame from gfxinfo's GPU histogram (the Adreno's busy counters need
root), the CPU of SurfaceFlinger and the display composer, the battery and
thermal-HAL temperatures, and the app's own frame and output counters from the
energy readout. DIR/result.json holds all of it for scripts/energy/bench.py. Without --perf
it also counts each thread's CPU cycles with `simpleperf stat` (counting, not
sampling: no measurable load). Cycles measure work whatever the clock, while light
loads run at low clocks where a CPU second costs a fraction of one at full speed.
Counting needs a debuggable or profileable build; otherwise the report has no
cycles. The counts go to a file in /data/local/tmp that is deleted after the window.

--perf also records `simpleperf record --app` for the window (call graphs,
1 kHz). That needs a debuggable or profileable build (the optimized build,
scripts/android/build-apk.py --release, is profileable), and it adds load
while it runs (the report says so). The recording is
written to /data/local/tmp, pulled into DIR and deleted from the phone; a run
cut short can leave one there, which the next --perf run removes. simpleperf unwinds each sample on
the phone and keeps only the call chain, so the file holds thread names,
library paths and symbols, not stack memory or terminal content. Reports are
symbolized on the phone, which names Kotlin and system code; with --symbols
DIR (the unstripped libraries, e.g.
android/app/build/intermediates/merged_native_libs/minified/mergeMinifiedNativeLibs/out/lib/arm64-v8a)
the reports are made on this machine with the NDK's simpleperf, which also
names Rust functions when the library carries a build ID (.cargo/config.toml).
--package defaults to com.tntmux; pass --package com.tntmux.dev for local
development builds.

DIR defaults to ${XDG_STATE_HOME:-~/.local/state}/tntmux/profile/<UTC time>-LABEL.
adb comes from $ADB, $ANDROID_HOME/platform-tools or PATH; ANDROID_ADB_SERVER_PORT
is honored by adb itself. Standard library only.
"""

from __future__ import annotations

import argparse
import collections
import datetime as dt
import json
import os
import re
import shutil
import subprocess
import sys
import time
from pathlib import Path

PKG = "com.tntmux"
PACKAGE_NAME = re.compile(r"[A-Za-z][A-Za-z0-9_]*(?:\.[A-Za-z][A-Za-z0-9_]*)+")
# One name per run, so an interrupted recording that lands late is never read
# as a later run's; each run first removes any left behind.
DEVICE_PERF_GLOB = "/data/local/tmp/tntmux-profile-*.data"
# Cycle counts, read and deleted after each run (only a killed run leaves one).
DEVICE_STAT_GLOB = "/data/local/tmp/tntmux-stat-*.txt"
CLOCK_TICKS = 100  # USER_HZ on Android kernels.
RESULT_VERSION = 1


def service_component(pkg: str = PKG) -> str:
    """The workspace service component for [pkg] (explicit class when suffixed)."""
    return (
        f"{pkg}/.WorkspaceService"
        if pkg == PKG
        else f"{pkg}/com.tntmux.WorkspaceService"
    )


READOUT = service_component(PKG)
# The readout totals a run compares; host-keyed totals are never copied.
READOUT_PREFIXES = ("frames/", "display/", "output/")
PERCENTILES = (50, 90, 99)
SURFACE_SAMPLES = 3


# --- parsing (pure) -------------------------------------------------------


def parse_threads(text: str) -> dict[tuple[str, str], tuple[str, int]]:
    """{(tid, start time): (name, utime+stime ticks)} from concatenated stat lines.

    The start time keeps a reused tid from being read as the same thread.
    """
    threads = {}
    for line in text.splitlines():
        match = re.match(r"\s*(\d+) \((.*)\) (.*)", line)
        if not match:
            continue
        fields = match.group(3).split()
        if len(fields) < 20:
            continue
        threads[(match.group(1), fields[19])] = (
            match.group(2),
            int(fields[11]) + int(fields[12]),
        )
    return threads


def thread_group(name: str) -> str:
    """Pool and binder threads share a group: 'binder:123_B' -> 'binder', 'Thread-7' -> 'Thread'."""
    if name.startswith("binder:"):
        return "binder"
    return re.sub(r"[-:#]?\d+$", "", name)


def process_ticks(stat: str) -> int:
    """utime+stime of a process stat line: all its threads, including ones that have exited."""
    fields = stat.rsplit(")", 1)[1].split()
    return int(fields[11]) + int(fields[12])


def cpu_by_group(
    before: dict, after: dict, process_delta: int | None = None
) -> collections.Counter:
    """Ticks per thread group over the window; threads born inside it count from zero.

    With the process's own delta, CPU of threads that exited during the window
    (idle pool workers time out) is reported as `(exited threads)`.
    """
    groups = collections.Counter()
    for key, (name, ticks) in after.items():
        groups[thread_group(name)] += ticks - before.get(key, (name, 0))[1]
    if process_delta is not None and process_delta > sum(groups.values()):
        groups["(exited threads)"] = process_delta - sum(groups.values())
    return groups


def parse_gfxinfo(text: str) -> dict:
    """Totals and the frame-time histogram of `dumpsys gfxinfo <pkg>`, cumulative since `since`
    (the stats' start, in ns; None if not shown). The stats can restart within a window."""
    total = re.search(r"Total frames rendered: (\d+)", text)
    if not total:
        raise ValueError("no frame statistics in gfxinfo")
    janky = re.search(r"Janky frames: (\d+)", text)

    def buckets(name: str) -> dict:
        line = re.search(rf"^\s*{name}:(.*)$", text, re.MULTILINE)
        return (
            {
                int(ms): int(count)
                for ms, count in re.findall(r"(\d+)ms=(\d+)", line.group(1))
            }
            if line
            else {}
        )

    since = re.search(r"Stats since: (\d+)ns", text)
    return {
        "frames": int(total.group(1)),
        "janky": int(janky.group(1)) if janky else 0,
        "histogram": buckets("HISTOGRAM"),
        "gpu_histogram": buckets("GPU HISTOGRAM"),
        "since": int(since.group(1)) if since else None,
    }


def stats_reset(before: dict, after: dict) -> bool:
    """Whether gfxinfo's stats restarted between two readings, making the window's frame and GPU
    deltas wrong (seen on a Pixel 5 while typing)."""
    return (
        before["since"] != after["since"] or after["frames"] < before["frames"]
    )


GPU_OVERFLOW_MS = 25
SYSTEM_MARK = "--tntmux-system--"


def gpu_time(before: dict, after: dict) -> tuple[float, int, int]:
    """(GPU ms, frames, slow frames) in the window from the GPU histogram. A frame counts at
    its 1 ms bucket's midpoint; the last bucket (labeled `4950ms`) holds every frame of 25 ms
    or more, which count at 25 ms and are reported apart, so one stall can't swamp a window."""
    previous = before.get("gpu_histogram", {})
    delta = {
        ms: count - previous.get(ms, 0)
        for ms, count in after.get("gpu_histogram", {}).items()
    }
    slow = sum(count for ms, count in delta.items() if ms > GPU_OVERFLOW_MS)
    total = sum(
        (ms - 0.5) * count
        for ms, count in delta.items()
        if ms <= GPU_OVERFLOW_MS
    )
    return float(total + slow * GPU_OVERFLOW_MS), sum(delta.values()), slow


def parse_battery_temperature(text: str) -> float | None:
    """`dumpsys battery`'s temperature, reported in tenths of a degree, in °C."""
    found = re.search(r"^\s*temperature: (-?\d+)", text, re.MULTILINE)
    return int(found.group(1)) / 10 if found else None


def parse_thermal(text: str) -> dict:
    """`dumpsys thermalservice`: the throttling status and the hottest current CPU (type 0) and
    skin (type 3) temperatures from the HAL. Unwired sensors read about -274 °C and are skipped."""
    status = re.search(r"Thermal Status: (\d+)", text)
    cpu, skin = [], []
    section = text.split("Current temperatures from HAL:", 1)
    for line in section[1].splitlines()[1:] if len(section) > 1 else []:
        found = re.search(
            r"Temperature\{mValue=(-?[\d.]+), mType=(-?\d+)", line
        )
        if not found:
            break
        value, kind = float(found.group(1)), int(found.group(2))
        if value > -100:
            (cpu if kind == 0 else skin if kind == 3 else []).append(value)
    return {
        "status": int(status.group(1)) if status else None,
        "cpu_max_c": max(cpu) if cpu else None,
        "skin_c": max(skin) if skin else None,
    }


def readout_totals(text: str) -> dict | None:
    """The energy readout's totals a run compares, from `dumpsys … --json`; None if unreadable
    (the app busy or not running)."""
    try:
        # dumpsys prints a `SERVICE …` header before the document.
        totals = json.loads(text[text.find("{") :])["ledger"]["totals"]
    except (ValueError, KeyError, TypeError):
        return None
    return {
        key: value
        for key, value in totals.items()
        if key.startswith(READOUT_PREFIXES)
    }


def counter_delta(before: dict | None, after: dict | None) -> dict | None:
    """The counters' change over the window; None unless both readings were read."""
    if before is None or after is None:
        return None
    return {
        key: value - before.get(key, 0)
        for key, value in after.items()
        if value != before.get(key, 0)
    }


def frame_percentiles(before: dict, after: dict) -> dict[int, int]:
    """Frame-time percentiles (ms, histogram bucket) of the frames drawn in the window."""
    delta = {
        ms: count - before["histogram"].get(ms, 0)
        for ms, count in after["histogram"].items()
    }
    frames = sum(delta.values())
    result, seen = {}, 0
    for ms in sorted(delta):
        seen += delta[ms]
        for p in PERCENTILES:
            if p not in result and frames and seen * 100 >= frames * p:
                result[p] = ms
    return result


def parse_surface(text: str, uid: str, pkg: str = PKG) -> dict:
    """SurfaceFlinger's render rate, the app's frame-rate override and its window's vote."""
    render = re.search(r"renderRate=([\d.]+) Hz", text)
    vsync = re.search(r"activeMode=\{[^}]*vsyncRate=([\d.]+) Hz", text)
    # Android 14 prints a FrameRateMode on one line instead: render rate, then the mode's vsync.
    mode = re.search(r"activeMode=([\d.]+) Hz \(([\d.]+) Hz\)", text)
    override = re.search(
        r"\(uid, frameRate\)=\{" + re.escape(uid) + r", ([\d.]+) Hz\}", text
    )
    vote = None
    for line in text.splitlines():
        if f"{pkg}/" in line and "requestedFrameRate" in line:
            found = re.search(r"requestedFrameRate: \{([^}]*)\}", line)
            vote = found.group(1) if found else None
            break
    return {
        "render_hz": float(render.group(1))
        if render
        else float(mode.group(1))
        if mode
        else None,
        "vsync_hz": float(vsync.group(1))
        if vsync
        else float(mode.group(2))
        if mode
        else None,
        "override_hz": float(override.group(1)) if override else None,
        "vote": vote,
    }


def parse_stat(text: str) -> dict:
    """From `simpleperf stat --per-thread` output: {event: count per thread group} for cpu-cycles,
    instructions and task-clock (ms), and `seconds`, the window simpleperf counted; {} if none.

    simpleperf names the threads it found at its start: a thread created later counts
    under its creator's row.
    """
    stat: dict = {}
    for line in text.splitlines():
        found = re.match(
            r"\s*(.+?)\s+\d+\s+\d+\s+([\d,.]+)(?:\(ms\))?\s+(cpu-cycles|instructions|task-clock)\b",
            line,
        )
        if found:
            counts = stat.setdefault(found.group(3), collections.Counter())
            counts[thread_group(found.group(1))] += float(
                found.group(2).replace(",", "")
            )
        elif total := re.match(r"\s*Total test time: ([\d.]+) seconds", line):
            stat["seconds"] = float(total.group(1))
    return stat if "cpu-cycles" in stat else {}


def report(
    label: str,
    seconds: float,
    groups: collections.Counter,
    frames: int,
    janky: int,
    percentiles: dict[int, int],
    surfaces: list[dict],
    limit: int = 12,
    perf: bool = False,
    stat: dict | None = None,
    gpu: tuple[float, int, int] = (0.0, 0, 0),
    system: dict | None = None,
    stats_reset: bool = False,
) -> str:
    total = sum(groups.values())
    stat = stat or {}
    cycles = stat.get("cpu-cycles", collections.Counter())
    # simpleperf counts a little less than this window (it starts after the first
    # reading): per-frame figures use the frames of its own window.
    counted = min(stat.get("seconds") or seconds, seconds)
    counted_frames = frames * counted / seconds if seconds > 0 else 0
    # A recording adds sampling work to the app's own threads.
    note = " (while simpleperf recorded)" if perf else ""
    lines = [
        f"{label}{note}: {seconds:.1f} s, app CPU {total / CLOCK_TICKS:.2f} s = "
        f"{100 * total / CLOCK_TICKS / seconds:.1f}% of a core, {frames} frames "
        f"({frames / seconds:.1f}/s, {janky} janky)"
    ]
    if stats_reset:
        lines.append(
            "gfxinfo's stats restarted in the window: its frame and GPU figures are wrong"
        )
    if frames:
        lines.append(
            f"CPU per frame {1000 * total / CLOCK_TICKS / frames:.1f} ms; frame time p50/p90/p99 "
            + "/".join(str(percentiles.get(p, "-")) for p in PERCENTILES)
            + " ms"
        )
    if cycles:
        # Cycles count work whatever the clock: light loads run slow cores at low clocks,
        # where a CPU second costs a fraction of one at full speed.
        spent = sum(cycles.values())
        busy = (
            sum(stat.get("task-clock", collections.Counter()).values()) / 1000
        )
        instructions = sum(
            stat.get("instructions", collections.Counter()).values()
        )
        lines.append(
            f"cycles {spent / 1e9:.2f} G in {counted:.1f} s"
            + (
                f" = {spent / counted_frames / 1e6:.1f} M/frame"
                if counted_frames >= 1
                else ""
            )
            + (f", mean clock {spent / busy / 1e6:.0f} MHz" if busy > 0 else "")
            + (
                f", {instructions / spent:.2f} instructions/cycle"
                if instructions and spent
                else ""
            )
        )
    for name, ticks in groups.most_common(limit):
        if ticks <= 0:
            continue
        per_frame = (
            f"  {1000 * ticks / CLOCK_TICKS / frames:5.1f} ms/frame"
            if frames
            else ""
        )
        # Threads that exited in the window have no cycles row of their own.
        if counted_frames >= 1 and name in cycles:
            per_frame += (
                f"  {cycles[name] / counted_frames / 1e6:5.1f} M cycles/frame"
            )
        lines.append(
            f"  {ticks / CLOCK_TICKS:7.2f} s  {100 * ticks / max(total, 1):5.1f}%{per_frame}  {name}"
        )
    seen = []
    for surface in surfaces:
        summary = (
            f"render {surface['render_hz']} Hz (vsync {surface['vsync_hz']} Hz), "
            f"app override {surface['override_hz']} Hz, vote {surface['vote']}"
        )
        if summary not in seen:
            seen.append(summary)
    lines.extend("display: " + summary for summary in seen)
    gpu_ms, gpu_frames, gpu_slow = gpu
    if gpu_frames:
        lines.append(
            f"GPU about {gpu_ms / gpu_frames:.1f} ms/frame ({gpu_ms / seconds:.0f} ms/s, bucket midpoints)"
            + (f"; {gpu_slow} frames at 25 ms or more" if gpu_slow else "")
        )
    if system:
        lines.append(
            "system CPU: "
            + ", ".join(
                f"{name} {ticks / CLOCK_TICKS:.2f} s"
                for name, ticks in sorted(system.items())
            )
        )
    return "\n".join(lines)


# --- device ---------------------------------------------------------------


class Device:
    def __init__(self, serial: str | None):
        adb = os.environ.get("ADB") or (
            str(Path(os.environ["ANDROID_HOME"]) / "platform-tools" / "adb")
            if os.environ.get("ANDROID_HOME")
            else ""
        )
        if not os.access(adb, os.X_OK):
            adb = shutil.which("adb") or sys.exit(
                "profile_app: adb not found (set ADB or ANDROID_HOME)"
            )
        self.base = [adb] + (["-s", serial] if serial else [])
        # The NDK's binary_cache_builder.py runs `adb` itself.
        self.env = dict(
            os.environ,
            PATH=str(Path(adb).parent)
            + os.pathsep
            + os.environ.get("PATH", ""),
        )
        if serial:
            self.env["ANDROID_SERIAL"] = serial

    def shell(
        self, command: str, check: bool = True, timeout: float = 120
    ) -> str:
        # A hung device call fails instead of stalling an unattended run.
        return subprocess.run(
            self.base + ["shell", command],
            capture_output=True,
            text=True,
            check=check,
            stdin=subprocess.DEVNULL,
            timeout=timeout,
        ).stdout

    def popen_shell(self, command: str, log: Path) -> subprocess.Popen:
        return subprocess.Popen(
            self.base + ["shell", command],
            stdout=log.open("w"),
            stderr=subprocess.STDOUT,
        )

    def pull(self, remote: str, local: Path) -> None:
        done = subprocess.run(
            self.base + ["pull", remote, str(local)],
            capture_output=True,
            text=True,
        )
        if done.returncode != 0:
            sys.exit(
                f"profile_app: adb pull {remote} failed: {(done.stderr or done.stdout).strip()}"
            )


def ndk_simpleperf() -> tuple[Path, Path] | None:
    """(host simpleperf binary, scripts directory) from $ANDROID_NDK_HOME, else the newest NDK in $ANDROID_HOME."""
    if os.environ.get("ANDROID_NDK_HOME"):
        ndks = [Path(os.environ["ANDROID_NDK_HOME"]) / "simpleperf"]
    elif os.environ.get("ANDROID_HOME"):
        ndks = sorted(
            (Path(os.environ["ANDROID_HOME"]) / "ndk").glob("*/simpleperf")
        )
    else:
        ndks = []
    if not ndks:
        return None
    tool = (
        ndks[-1]
        / "bin"
        / ("darwin" if sys.platform == "darwin" else "linux")
        / "x86_64"
        / "simpleperf"
    )
    return (tool, ndks[-1]) if tool.exists() else None


def perf_reports(
    device: Device,
    out: Path,
    remote: str,
    symbols: Path | None,
    pkg: str = PKG,
) -> None:
    """Thread/library split and each busy thread's top functions, which are saved and printed in brief."""
    queries = {"by-thread-library": "--sort comm,dso --percent-limit 0.5"}
    for thread in ("RenderThread", pkg, "tntmux-core", "terminal-state"):
        queries["self-" + thread] = (
            f"--comms {thread} --sort symbol --percent-limit 0.8"
        )
        queries["inclusive-" + thread] = (
            f"--comms {thread} --children --sort symbol --percent-limit 2"
        )
    host = ndk_simpleperf() if symbols else None
    if symbols and host:
        tool, scripts = host
        built = subprocess.run(
            [
                sys.executable,
                str(scripts / "binary_cache_builder.py"),
                "-i",
                str(out / "perf.data"),
                "-lib",
                str(symbols),
            ],
            cwd=out,
            env=device.env,
            capture_output=True,
            text=True,
        )
        if built.returncode != 0:
            print(
                "profile_app: binary_cache_builder.py failed; reports are symbolized on the phone\n"
                + built.stderr[-2000:],
                file=sys.stderr,
            )
            host = None
    elif symbols:
        print(
            "profile_app: no NDK simpleperf found; reports are symbolized on the phone",
            file=sys.stderr,
        )
    for name, query in queries.items():
        if host:
            done = subprocess.run(
                [
                    str(host[0]),
                    "report",
                    "-i",
                    str(out / "perf.data"),
                    "--symfs",
                    str(out / "binary_cache"),
                    *query.split(),
                ],
                capture_output=True,
                text=True,
            )
            text = (
                done.stdout
                if done.returncode == 0
                else f"simpleperf report failed:\n{done.stderr}"
            )
        else:
            text = device.shell(
                f"simpleperf report -i {remote} {query} 2>&1", check=False
            )
        (out / f"perf-{name}.txt").write_text(text)
    brief = (out / "perf-by-thread-library.txt").read_text().splitlines()
    print(
        "\n".join(
            [line for line in brief if re.match(r"\s*\d+\.\d+%", line)][:15]
        )
    )


def system_pids(device: Device) -> dict[str, list[str]]:
    """SurfaceFlinger's and the display composer's pids, whose CPU a frame also costs."""
    listed = device.shell("ps -A -o PID,NAME", check=False)
    pids: dict[str, list[str]] = {"surfaceflinger": [], "composer": []}
    for line in listed.splitlines()[1:]:
        parts = line.split()
        if len(parts) == 2 and parts[0].isdigit():
            if parts[1] == "surfaceflinger":
                pids["surfaceflinger"].append(parts[0])
            elif "composer" in parts[1]:
                pids["composer"].append(parts[0])
    return pids


def parse_system(text: str, pids: dict[str, list[str]]) -> dict[str, int]:
    """Each group's CPU ticks from its processes' /proc stat lines (a gone process counts 0)."""
    group = {pid: name for name, ids in pids.items() for pid in ids}
    ticks = {name: 0 for name in pids}
    for line in text.splitlines():
        pid = line.split(" ", 1)[0]
        if pid in group and ")" in line:
            ticks[group[pid]] += process_ticks(line)
    return ticks


def device_state(device: Device, pkg: str = PKG) -> dict:
    """Temperatures and the app's readout counters, read outside the measured window."""
    return {
        "battery_c": parse_battery_temperature(
            device.shell("dumpsys battery", check=False)
        ),
        "thermal": parse_thermal(
            device.shell("dumpsys thermalservice", check=False)
        ),
        "readout": readout_totals(
            device.shell(
                f"dumpsys activity service {service_component(pkg)} --json",
                check=False,
            )
        ),
    }


def measure(args: argparse.Namespace) -> int:
    pkg = args.package
    device = Device(args.serial)
    stamp = dt.datetime.now(dt.timezone.utc).strftime("%Y%m%dT%H%M%SZ")
    out = Path(
        args.out
        or Path(
            os.environ.get("XDG_STATE_HOME", Path.home() / ".local" / "state")
        )
        / "tntmux"
        / "profile"
        / f"{stamp}-{args.label}"
    ).resolve()
    out.mkdir(parents=True, exist_ok=True)
    pid = device.shell(f"pidof {pkg}", check=False).strip()
    if not pid.isdigit():
        sys.exit(
            f"profile_app: {pkg} is not running (or runs more than one process)"
        )
    uid = re.search(
        r"appId=(\d+)", device.shell(f"dumpsys package {pkg}")
    ).group(1)

    pids = system_pids(device)
    others = " ".join(f"/proc/{p}/stat" for ids in pids.values() for p in ids)

    def snapshot(tag: str):
        # One read, so the process total, its threads and the system processes describe the same moment.
        app, _, system = device.shell(
            f"cat /proc/{pid}/stat; for f in /proc/{pid}/task/*/stat; do cat $f; echo; done; "
            f"echo {SYSTEM_MARK}; cat {others} 2>/dev/null"
        ).partition(SYSTEM_MARK + "\n")
        process, _, threads = app.partition("\n")
        gfx = device.shell(f"dumpsys gfxinfo {pkg}")
        uptime = float(device.shell("cat /proc/uptime").split()[0])
        (out / f"threads-{tag}.txt").write_text(threads)
        (out / f"gfxinfo-{tag}.txt").write_text(gfx)
        return (
            parse_threads(threads),
            process_ticks(process),
            parse_gfxinfo(gfx),
            uptime,
            parse_system(system, pids),
        )

    state0 = device_state(device, pkg)
    threads0, process0, gfx0, up0, system0 = snapshot("before")
    recorder = None
    remote = (DEVICE_PERF_GLOB if args.perf else DEVICE_STAT_GLOB).replace(
        "*", stamp
    )
    log = out / "simpleperf.log"
    if args.perf:
        device.shell(f"rm -f {DEVICE_PERF_GLOB}")
        recorder = device.popen_shell(
            f"simpleperf record --app {pkg} --call-graph dwarf -f 1000 "
            f"--duration {args.seconds:g} -o {remote}",
            log,
        )
    else:
        # Counting, not sampling: cycles per thread cost the app nothing measurable.
        recorder = device.popen_shell(
            f"simpleperf stat --app {pkg} -e cpu-cycles,instructions,task-clock --per-thread "
            f"--duration {args.seconds:g} -o {remote}",
            log,
        )
    if args.ready_file:
        # The window is open: a caller can start its interaction now.
        Path(args.ready_file).touch()
    try:
        surfaces = []
        end = time.monotonic() + args.seconds
        for index in range(SURFACE_SAMPLES):
            time.sleep(
                max(
                    0.0,
                    min(
                        args.seconds / (SURFACE_SAMPLES + 1),
                        end - time.monotonic(),
                    ),
                )
            )
            text = device.shell("dumpsys SurfaceFlinger")
            (out / f"surfaceflinger-{index}.txt").write_text(text)
            surfaces.append(parse_surface(text, uid, pkg))
        time.sleep(max(0.0, end - time.monotonic()))
        if recorder:
            try:
                failed = recorder.wait(timeout=args.seconds + 60) != 0
            except subprocess.TimeoutExpired:
                failed = True
            if failed and args.perf:
                sys.exit(
                    f"profile_app: simpleperf failed ({log}):\n"
                    + log.read_text()[-2000:]
                )
        threads1, process1, gfx1, up1, system1 = snapshot("after")
        state1 = device_state(device, pkg)

        stat = None
        if not args.perf:
            counted = (
                device.shell(f"cat {remote}", check=False) if not failed else ""
            )
            (out / "simpleperf-stat.txt").write_text(counted)
            stat = parse_stat(counted)
            if not stat:
                # A debuggable or profileable build is needed (`scripts/android/build-apk.py --release`).
                print(
                    f"profile_app: no cycle counts (see {log})", file=sys.stderr
                )
        groups = cpu_by_group(threads0, threads1, process1 - process0)
        gpu = gpu_time(gfx0, gfx1)
        system = {name: system1[name] - system0[name] for name in system0}
        frames = gfx1["frames"] - gfx0["frames"]
        percentiles = frame_percentiles(gfx0, gfx1)
        text = report(
            args.label,
            up1 - up0,
            groups,
            frames,
            gfx1["janky"] - gfx0["janky"],
            percentiles,
            surfaces,
            perf=args.perf,
            stat=stat,
            gpu=gpu,
            system=system,
            stats_reset=stats_reset(gfx0, gfx1),
        )
        (out / "report.txt").write_text(text + "\n")
        result = {
            "version": RESULT_VERSION,
            "label": args.label,
            "seconds": up1 - up0,
            "perf": args.perf,
            "frames": frames,
            "janky": gfx1["janky"] - gfx0["janky"],
            "percentiles": percentiles,
            "stats_reset": stats_reset(gfx0, gfx1),
            "app_ticks": sum(groups.values()),
            "groups": dict(groups),
            "cycles": dict((stat or {}).get("cpu-cycles", {})),
            "instructions": sum((stat or {}).get("instructions", {}).values()),
            "task_clock_ms": sum((stat or {}).get("task-clock", {}).values()),
            "stat_seconds": (stat or {}).get("seconds"),
            "gpu_ms": gpu[0],
            "gpu_frames": gpu[1],
            "gpu_slow_frames": gpu[2],
            "system_ticks": system,
            "battery_c": [state0["battery_c"], state1["battery_c"]],
            "thermal": [state0["thermal"], state1["thermal"]],
            "readout": counter_delta(state0["readout"], state1["readout"]),
            "display": surfaces,
        }
        (out / "result.json").write_text(
            json.dumps(result, indent=1, sort_keys=True) + "\n"
        )
        print(text)
        if args.perf:
            device.pull(remote, out / "perf.data")
            perf_reports(
                device,
                out,
                remote,
                Path(args.symbols).resolve() if args.symbols else None,
                pkg,
            )
    finally:
        if recorder:
            if recorder.poll() is None:
                recorder.terminate()
            # An interrupted recording can still land after this; the next run removes it.
            device.shell(f"rm -f {remote}", check=False)
    print(f"saved in {out}", file=sys.stderr)
    return 0


def main(argv: list[str]) -> int:
    parser = argparse.ArgumentParser(
        prog="profile_app.py", description=__doc__.splitlines()[0]
    )
    parser.add_argument(
        "label", help="name of the load, used in the output directory"
    )
    parser.add_argument("-s", dest="serial", help="adb device serial")
    parser.add_argument("-o", dest="out", help="output directory")
    parser.add_argument(
        "--package",
        default=PKG,
        help="Android package ID (default com.tntmux; use com.tntmux.dev for dev builds)",
    )
    parser.add_argument("--seconds", type=float, default=30.0)
    parser.add_argument(
        "--perf", action="store_true", help="also record simpleperf (adds load)"
    )
    parser.add_argument(
        "--symbols",
        help="directory of unstripped native libraries for host symbolization",
    )
    parser.add_argument(
        "--ready-file", help="touched once the measured window opens"
    )
    args = parser.parse_args(argv)
    if not re.fullmatch(r"[\w.-]+", args.label):
        parser.error("LABEL may use letters, digits, '.', '_' and '-'")
    if not PACKAGE_NAME.fullmatch(args.package):
        parser.error(f"invalid --package value: {args.package}")
    if args.seconds < 1:
        parser.error("--seconds must be at least 1")
    if args.symbols and not Path(args.symbols).is_dir():
        parser.error(f"--symbols {args.symbols} is not a directory")
    return measure(args)


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
