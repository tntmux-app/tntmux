#!/usr/bin/env python3
"""The benchmark suite's runner: synthetic, repeatable workloads on an attached phone.

See docs/benchmarking.md, "The benchmark suite".

Usage:
  bench.py doctor --host TARGET [-s SERIAL] [--package PKG] [--session NAME]
  bench.py run --build NAME=APK [--build NAME=APK] --suite NAME --host TARGET --app-host NAME
               [--rounds N] [-s SERIAL] [--package PKG] [--name RUN] [--resume RUN_DIR]
               [--scenario NAME …] [--session NAME] [--host-dir DIR]
  bench.py compare RUN_DIR [--all] [--noise A_A_RUN_DIR]
  bench.py scenarios [--suite NAME]
  bench.py proofs --host TARGET --app-host NAME [-s SERIAL] [--package PKG] [--session NAME]
                  [--hold SECONDS] [--cycles N]
  bench.py soak --host TARGET --app-host NAME [-s SERIAL] [--package PKG] [--session NAME]
                [--minutes N] [--step SECONDS] [--subset NAME]

`proofs` runs the targeted lifecycle proofs on the phone (docs/device-and-phone-tests.md,
"Phone proofs"): a background hold with the screen off and the phone forced idle, airplane mode
while connections are healthy, and a dropped connection's recovery.

`soak` is an hour of mixed use: it cycles a subset's scenarios (their layouts, workloads
and interactions) for --minutes, and after each checks the app's process, its tiles Live,
its memory (PSS) and the crash and ANR logs.

`run` measures every scenario of a suite (scripts/energy/bench/suite.json) for each
build. The app needs the test host saved; --app-host is its name or address as saved,
which the app matches but never echoes. Each build starts by seeding the app's
desktop to hold exactly the phone's tmux session's tiles (`--bench seed`; `perf`
unless --session names another, one per phone); the phone
must already have a tile of the test host open, since the hooks answer only while
the app's workspace service runs. The builds alternate across rounds (AB, BA, AB,
…), so drift over time cancels in the comparison. For each scenario it:
1. installs and fully compiles the build, if not already installed;
2. starts tmux workloads (loads/gen.py) in that session's five slots on TARGET,
   an ssh destination;
3. lays out the tiles through the app's `dumpsys … --bench` commands;
4. waits for the phone to cool and for the tiles to be Live, then warms up;
5. measures with profile_app.py while the scenario's interaction runs: swipes
   through `input`, multi-finger gestures through the platform `uinput` tool,
   bench commands, tmux commands on TARGET, typing, or a return from the background.

`compare` pairs the builds' measurements per round and reports each metric's ratio
with a 95% confidence interval. A difference counts only when the interval
excludes no change. Running the same APK as both builds (an A/A run) shows the
noise.

Results go to ${XDG_STATE_HOME:-~/.local/state}/tntmux/bench/<UTC time>-<name>/. They
hold build names, APK hashes, the device model and metrics; TARGET, host names and
terminal content are never written. Standard library only; adb as for profile_app.py.
"""

from __future__ import annotations

import argparse
import base64
import datetime as dt
import hashlib
import json
import math
import os
import re
import shlex
import shutil
import signal
import subprocess
import sys
import threading
import time
from pathlib import Path
from typing import NamedTuple

PROD_PKG = "com.tntmux"
PKG = "com.tntmux.dev"
PACKAGE_NAME = re.compile(r"[A-Za-z][A-Za-z0-9_]*(?:\.[A-Za-z][A-Za-z0-9_]*)+")


def service_component(pkg: str = PKG) -> str:
    """The workspace service component for [pkg] (explicit class when suffixed)."""
    return (
        f"{pkg}/.WorkspaceService"
        if pkg == PROD_PKG
        else f"{pkg}/com.tntmux.WorkspaceService"
    )


def activity_component(pkg: str = PKG) -> str:
    """The launcher activity component for [pkg] (explicit class when suffixed)."""
    return (
        f"{pkg}/.MainActivity"
        if pkg == PROD_PKG
        else f"{pkg}/com.tntmux.MainActivity"
    )


SERVICE = service_component(PKG)
ACTIVITY = activity_component(PKG)
# The test host's tmux session a phone uses unless given its own (--session), and the names allowed.
SESSION = "perf"
SESSION_NAME = re.compile(r"[A-Za-z0-9_][A-Za-z0-9_-]*")
HERE = Path(__file__).resolve().parent
PROFILE = HERE / "profile_app.py"
GEN = HERE / "loads" / "gen.py"
SUITE = HERE / "bench" / "suite.json"
SLOTS = 5
CLOCK_TICKS = 100
# Two-sided 95% Student-t quantiles for 1..30 degrees of freedom.
T95 = (
    12.706,
    4.303,
    3.182,
    2.776,
    2.571,
    2.447,
    2.365,
    2.306,
    2.262,
    2.228,
    2.201,
    2.179,
    2.160,
    2.145,
    2.131,
    2.120,
    2.110,
    2.101,
    2.093,
    2.086,
    2.080,
    2.074,
    2.069,
    2.064,
    2.060,
    2.056,
    2.052,
    2.048,
    2.045,
    2.042,
)
UINPUT_DEVICE = "/data/local/tmp/tntmux-bench-touch.json"
# The platform tool runs as app_process with this class, and registers this device name.
UINPUT_CLASS = "com.android.commands.uinput.Uinput"
TOUCH_NAME = "tntmux-bench-touch"
EV_SYN, EV_KEY, EV_ABS = 0, 1, 3
BTN_TOUCH, BTN_TOOL_FINGER = 330, 325
(
    ABS_MT_SLOT,
    ABS_MT_TOUCH_MAJOR,
    ABS_MT_POSITION_X,
    ABS_MT_POSITION_Y,
    ABS_MT_TRACKING_ID,
    ABS_MT_PRESSURE,
) = 47, 48, 53, 54, 57, 58
GESTURE_HZ = 60


# --- suite (pure) ---------------------------------------------------------


def load_suite(path: Path = SUITE) -> dict:
    suite = json.loads(path.read_text())
    validate_suite(suite)
    return suite


def validate_suite(suite: dict) -> None:
    """Every scenario names a known mix, layout and interaction kind; every subset known scenarios."""
    if suite.get("version") != 1:
        raise ValueError("unknown suite version")
    kinds = {"swipe", "pinch", "drag2", "bench", "tmux", "text", "return"}
    for name, layout in suite["layouts"].items():
        if len(layout["tiles"]) != SLOTS:
            raise ValueError(f"layout {name} must place {SLOTS} tiles")
    for name, mix in suite["mixes"].items():
        if len(mix["slots"]) != SLOTS or mix["layout"] not in suite["layouts"]:
            raise ValueError(
                f"mix {name} needs {SLOTS} slots and a known layout"
            )
    for name, scenario in suite["scenarios"].items():
        if scenario["mix"] not in suite["mixes"]:
            raise ValueError(f"scenario {name} names an unknown mix")
        action = scenario.get("interaction")
        if action and action["kind"] not in kinds:
            raise ValueError(f"scenario {name} has an unknown interaction")
    for name, members in suite["subsets"].items():
        unknown = [
            member for member in members if member not in suite["scenarios"]
        ]
        if unknown:
            raise ValueError(
                f"subset {name} names unknown scenarios: {unknown}"
            )


def layout_json(
    layout: dict,
    windows: dict[int, int],
    focus_slot: int | None = None,
    fullscreen: bool = False,
    whole_pixel: bool = False,
) -> dict:
    """The `--bench layout` document: tiles named by their slot's tmux window id. With [whole_pixel]
    (a build that has the setting), it sets whole-pixel rows, off unless the layout turns them on, so
    no layout inherits another's; builds from before the setting refuse the field."""
    focus = layout.get("focus") if focus_slot is None else focus_slot
    document = {
        "x": layout["x"],
        "y": layout["y"],
        "zoom": layout["zoom"],
        "focus": windows[focus] if focus is not None else None,
        "fullscreen": bool(fullscreen or layout.get("fullscreen", False)),
        "tiles": [
            {
                "window": windows[slot],
                "x": x,
                "y": y,
                "width": w,
                "height": h,
                "cols": cols,
                "rows": rows,
                "fontDp": font,
            }
            for slot, (x, y, w, h, cols, rows, font) in enumerate(
                layout["tiles"]
            )
        ],
    }
    if whole_pixel:
        document["wholePixelRows"] = bool(layout.get("wholePixelRows", False))
    return document


def order(builds: list[str], rounds: int) -> list[tuple[int, str]]:
    """(round, build) in measuring order: builds alternate (AB, BA, …) so drift cancels."""
    return [
        (r, build)
        for r in range(rounds)
        for build in (builds if r % 2 == 0 else builds[::-1])
    ]


def substitute(
    argument: str,
    tiles: dict[int, str],
    windows: dict[str, int],
    layouts: dict[str, str] | None = None,
    session: str = SESSION,
) -> str:
    """{tile:N} is slot N's tile id; {window:NAME} the tmux window id of NAME (a slot w0..w4 or an
    extra window); {layout:NAME} a suite layout as `--bench layout` takes it; {session} the
    phone's tmux session."""
    argument = argument.replace("{session}", session)
    argument = re.sub(
        r"\{tile:(\d+)\}", lambda m: tiles[int(m.group(1))], argument
    )
    argument = re.sub(
        r"\{layout:([\w-]+)\}", lambda m: (layouts or {})[m.group(1)], argument
    )
    return re.sub(
        r"\{window:([\w-]+)\}", lambda m: str(windows[m.group(1)]), argument
    )


def encoded_layouts(
    suite: dict, windows: dict[str, int], whole_pixel: bool = False
) -> dict[str, str]:
    """Every suite layout encoded for `--bench layout`, with the slots' window ids."""
    slots = {slot: windows[f"w{slot}"] for slot in range(SLOTS)}
    return {
        name: base64.b64encode(
            json.dumps(
                layout_json(layout, slots, whole_pixel=whole_pixel)
            ).encode()
        ).decode()
        for name, layout in suite["layouts"].items()
    }


# --- gestures (pure) --------------------------------------------------------


def uinput_register(width: int, height: int) -> dict:
    """A virtual direct-touch multi-touch screen the size of the display (numeric codes:
    Android 14's uinput tool accepts no names)."""
    axes = [
        (ABS_MT_SLOT, 0, 9),
        (ABS_MT_TOUCH_MAJOR, 0, 255),
        (ABS_MT_POSITION_X, 0, width - 1),
        (ABS_MT_POSITION_Y, 0, height - 1),
        (ABS_MT_TRACKING_ID, 0, 65535),
        (ABS_MT_PRESSURE, 0, 63),
    ]
    return {
        "id": 1,
        "command": "register",
        "name": TOUCH_NAME,
        "vid": 0x18D1,
        "pid": 0xBE7C,
        "bus": "usb",
        "configuration": [
            {"type": 100, "data": [EV_SYN, EV_KEY, EV_ABS]},
            {"type": 101, "data": [BTN_TOUCH, BTN_TOOL_FINGER]},
            {"type": 103, "data": [axis for axis, _, _ in axes]},
            {"type": 110, "data": [1]},
        ],  # INPUT_PROP_DIRECT
        "abs_info": [
            {
                "code": axis,
                "info": {
                    "value": 0,
                    "minimum": low,
                    "maximum": high,
                    "fuzz": 0,
                    "flat": 0,
                    "resolution": 0,
                },
            }
            for axis, low, high in axes
        ],
    }


def gesture(
    paths: list[tuple[tuple[int, int], tuple[int, int]]], ms: int, first_id: int
) -> list[dict]:
    """uinput commands moving each finger from its start to its end over `ms`, then lifting all."""
    steps = max(2, ms * GESTURE_HZ // 1000)
    commands = []
    for step in range(steps + 1):
        t = step / steps
        events = []
        for finger, ((x0, y0), (x1, y1)) in enumerate(paths):
            x, y = round(x0 + (x1 - x0) * t), round(y0 + (y1 - y0) * t)
            events += [EV_ABS, ABS_MT_SLOT, finger]
            if step == 0:
                events += [
                    EV_ABS,
                    ABS_MT_TRACKING_ID,
                    first_id + finger,
                    EV_ABS,
                    ABS_MT_PRESSURE,
                    30,
                    EV_ABS,
                    ABS_MT_TOUCH_MAJOR,
                    6,
                ]
            events += [
                EV_ABS,
                ABS_MT_POSITION_X,
                x,
                EV_ABS,
                ABS_MT_POSITION_Y,
                y,
            ]
        if step == 0:
            events += [EV_KEY, BTN_TOUCH, 1, EV_KEY, BTN_TOOL_FINGER, 1]
        commands.append(
            {"id": 1, "command": "inject", "events": events + [EV_SYN, 0, 0]}
        )
        commands.append(
            {"id": 1, "command": "delay", "duration": 1000 // GESTURE_HZ}
        )
    lift = []
    for finger in range(len(paths)):
        lift += [EV_ABS, ABS_MT_SLOT, finger, EV_ABS, ABS_MT_TRACKING_ID, -1]
    commands.append(
        {
            "id": 1,
            "command": "inject",
            "events": lift
            + [EV_KEY, BTN_TOUCH, 0, EV_KEY, BTN_TOOL_FINGER, 0, EV_SYN, 0, 0],
        }
    )
    return commands


def touch_script(
    action: dict, width: int, height: int, seconds: float
) -> list[dict]:
    """A uinput script repeating a pinch or a two-finger drag every `every` seconds for `seconds`,
    alternating direction so the camera or history doesn't drift away."""

    def px(point):
        return round(point[0] * (width - 1)), round(point[1] * (height - 1))

    script = [
        uinput_register(width, height),
        {"id": 1, "command": "delay", "duration": 800},
    ]
    ms = action.get("ms", 400)
    pause = max(
        0, round(action.get("every", 1.5) * 1000) - ms - 1000 // GESTURE_HZ
    )
    count = max(1, int(seconds // action.get("every", 1.5)))
    for index in range(count):
        forward = index % 2 == 0
        if action["kind"] == "pinch":
            cx, cy = action["center"]
            near, far = action["span"]
            start, end = (near, far) if forward else (far, near)
            paths = [
                (px((cx - start / 2, cy)), px((cx - end / 2, cy))),
                (px((cx + start / 2, cy)), px((cx + end / 2, cy))),
            ]
        else:
            (fx, fy), (tx, ty) = (
                (action["from"], action["to"])
                if forward
                else (action["to"], action["from"])
            )
            gap = action.get("gap", 0.12)
            paths = [
                (px((fx - gap / 2, fy)), px((tx - gap / 2, ty))),
                (px((fx + gap / 2, fy)), px((tx + gap / 2, ty))),
            ]
        script += gesture(paths, ms, first_id=100 + 2 * index)
        script.append({"id": 1, "command": "delay", "duration": pause})
    return script


# --- statistics (pure) ------------------------------------------------------

# The metrics a step's decision reads; `compare --all` shows the rest too.
PRIMARY = (
    "cycles_per_s",
    "app_cpu_per_s",
    "system_cpu_per_s",
    "gpu_ms_per_s",
    "frames_per_s",
)


def metrics(result: dict) -> dict:
    """Comparable metrics from a profile_app result: rates per second, and per frame where
    meaningful. The readout's counts are left out when it couldn't be read."""
    seconds = result["seconds"] or 1.0
    cycles = sum(result.get("cycles", {}).values())
    counted = min(result.get("stat_seconds") or seconds, seconds)
    frames = result["frames"]
    out = {
        "frames_per_s": frames / seconds,
        "app_cpu_per_s": result["app_ticks"] / CLOCK_TICKS / seconds,
        "system_cpu_per_s": sum(result.get("system_ticks", {}).values())
        / CLOCK_TICKS
        / seconds,
        "gpu_ms_per_s": result.get("gpu_ms", 0.0) / seconds,
        "p90_ms": float(
            result.get("percentiles", {}).get(
                "90", result.get("percentiles", {}).get(90, 0)
            )
            or 0
        ),
    }
    readout = result.get("readout")
    if readout is not None:
        out["repainted_px_per_s"] = (
            readout.get("frames/repainted_px", 0) / seconds
        )
        out["deltas_per_s"] = (
            sum(v for k, v in readout.items() if k.endswith("/deltas"))
            / seconds
        )
    if cycles:
        out["cycles_per_s"] = cycles / counted
        if frames:
            out["cycles_per_frame"] = cycles / (frames * counted / seconds)
    return out


def t95(df: int) -> float:
    """The two-sided 95% Student-t quantile; past the table, a close approximation."""
    return T95[df - 1] if df <= len(T95) else 1.96 + 2.5 / df


def paired_ratio(pairs: list[tuple[float, float]]) -> dict | None:
    """Geometric-mean ratio B/A over rounds with a 95% Student-t interval on the log ratios.
    A round where both are zero is no change; one where only one is zero has no ratio and is
    counted in `zeros`, so a metric that drops to zero is reported rather than lost."""
    zeros = sum(1 for a, b in pairs if (a > 0) != (b > 0))
    logs = [
        math.log(b / a) if a > 0 else 0.0
        for a, b in pairs
        if (a > 0) == (b > 0)
    ]
    if not logs:
        return (
            {
                "ratio": None,
                "low": None,
                "high": None,
                "rounds": 0,
                "zeros": zeros,
                "significant": False,
            }
            if zeros
            else None
        )
    mean = sum(logs) / len(logs)
    if len(logs) < 2:
        return {
            "ratio": math.exp(mean),
            "low": None,
            "high": None,
            "rounds": len(logs),
            "zeros": zeros,
            "significant": False,
        }
    sd = math.sqrt(sum((x - mean) ** 2 for x in logs) / (len(logs) - 1))
    half = t95(len(logs) - 1) * sd / math.sqrt(len(logs))
    return {
        "ratio": math.exp(mean),
        "low": math.exp(mean - half),
        "high": math.exp(mean + half),
        "rounds": len(logs),
        "zeros": zeros,
        "significant": mean - half > 0 or mean + half < 0,
    }


def valid(row: dict) -> bool:
    """A measurement that counts: measured, cooled first, no failed interaction step, gfxinfo's
    stats intact through the window (in rows from before stats_reset, frames not negative), the
    app still in front after the window (rows from before app_in_front count), and the five tiles
    still Live at the end."""
    return (
        "metrics" in row
        and row.get("cooled", False)
        and not row.get("interaction_failures")
        and not row.get("stats_reset")
        and row["metrics"].get("frames_per_s", 0.0) >= 0
        and row.get("app_in_front", True)
        and row.get("live_after", False)
    )


def compare(
    rows: list[dict], names: tuple[str, ...] | None = None
) -> list[dict]:
    """Per scenario and metric ([names], or all), the second build against the first, paired by
    round. A round counts only when both builds' latest measurements are valid; the others are
    counted in `excluded`."""
    builds = []
    for row in rows:
        if row["build"] not in builds:
            builds.append(row["build"])
    if len(builds) != 2:
        raise ValueError("compare needs exactly two builds")
    a, b = builds
    latest = {}
    for row in rows:
        latest[(row["scenario"], row["round"], row["build"])] = row
    table = []
    for scenario in sorted({row["scenario"] for row in rows}):
        by_round: dict[int, dict] = {}
        excluded = 0
        for round_ in sorted(
            {row["round"] for row in rows if row["scenario"] == scenario}
        ):
            pair = [latest.get((scenario, round_, build)) for build in (a, b)]
            if all(row is not None and valid(row) for row in pair):
                by_round[round_] = {
                    a: pair[0]["metrics"],
                    b: pair[1]["metrics"],
                }
            else:
                excluded += 1
        found = sorted(
            {
                name
                for pair in by_round.values()
                for m in pair.values()
                for name in m
            }
        )
        for name in (n for n in found if names is None or n in names):
            pairs = [
                (pair[a][name], pair[b][name])
                for pair in by_round.values()
                if name in pair[a] and name in pair[b]
            ]
            stats = paired_ratio(pairs)
            if stats:
                table.append(
                    {
                        "scenario": scenario,
                        "metric": name,
                        "base": a,
                        "test": b,
                        "excluded": excluded,
                        **stats,
                    }
                )
    return table


# A scenario whose A/A interval reaches past this (3%) is too noisy to decide on.
NOISY = math.log(1.03)


def noise_floor(table: list[dict]) -> dict[tuple[str, str], float]:
    """From an A/A run's comparison: how far each scenario and metric's interval reaches from
    no change, as a log ratio. A change counts only beyond it."""
    return {
        (row["scenario"], row["metric"]): max(
            abs(math.log(row["low"])), abs(math.log(row["high"]))
        )
        for row in table
        if row["low"] is not None
    }


def apply_noise(
    table: list[dict], floor: dict[tuple[str, str], float]
) -> list[dict]:
    """[table] with each row's A/A noise: a change must also exceed it; a scenario without an A/A
    reading can't be decided."""
    out = []
    for row in table:
        noise = floor.get((row["scenario"], row["metric"]))
        beyond = (
            noise is not None
            and row["ratio"] is not None
            and abs(math.log(row["ratio"])) > noise
        )
        out.append(
            {
                **row,
                "noise": noise,
                "significant": row["significant"] and beyond,
                "noisy": noise is None or noise > NOISY,
            }
        )
    return out


def format_table(table: list[dict]) -> str:
    noise = any("noise" in row for row in table)
    lines = [
        "| scenario | metric | ratio | 95% CI | rounds |"
        + (" A/A noise |" if noise else "")
        + " |",
        "|---|---|---|---|---|" + ("---|" if noise else "") + "---|",
    ]
    for row in table:
        ratio = f"{row['ratio']:.3f}" if row["ratio"] is not None else "-"
        ci = (
            f"{row['low']:.3f}–{row['high']:.3f}"
            if row["low"] is not None
            else "-"
        )
        rounds = str(row["rounds"]) + "".join(
            f", {row[key]} {key}"
            for key in ("zeros", "excluded")
            if row.get(key)
        )
        flag = (
            "**changed**"
            if row["significant"]
            else ("**zero**" if row.get("zeros") else "")
        )
        if row.get("noisy"):
            flag = (flag + " noisy").strip()
        floor = (
            ""
            if not noise
            else (
                f" ±{(math.exp(row['noise']) - 1) * 100:.1f}% |"
                if row.get("noise") is not None
                else " - |"
            )
        )
        lines.append(
            f"| {row['scenario']} | {row['metric']} | {ratio} | {ci} | {rounds} |{floor} {flag} |"
        )
    return "\n".join(lines)


def flagged(rows: list[dict]) -> list[str]:
    """Each measurement that doesn't count, and why, for the comparison's notes."""
    notes = []
    for row in rows:
        if valid(row):
            continue
        why = row.get("error") or ", ".join(
            reason
            for reason, bad in (
                ("not cooled", not row.get("cooled", False)),
                (
                    f"{row.get('interaction_failures')} failed steps",
                    bool(row.get("interaction_failures")),
                ),
                (
                    "gfxinfo stats reset",
                    bool(row.get("stats_reset"))
                    or row.get("metrics", {}).get("frames_per_s", 0.0) < 0,
                ),
                ("app not in front after", not row.get("app_in_front", True)),
                ("tiles not Live after", not row.get("live_after", False)),
            )
            if bad
        )
        notes.append(
            f"- {row['scenario']} {row['build']} round {row['round']}: {why}"
        )
    return notes


# --- device and host --------------------------------------------------------

CALL_TIMEOUT = 120
SSH_OPTIONS = [
    "-o",
    "BatchMode=yes",
    "-o",
    "ConnectTimeout=10",
    "-o",
    "ServerAliveInterval=15",
    "-o",
    "ServerAliveCountMax=3",
]
SLOT_NAMES = tuple(f"w{slot}" for slot in range(SLOTS))
# For a layout's grids to reach tmux before the workloads start.
SETTLE_S = 2


class Adb:
    def __init__(self, serial: str | None, pkg: str = PKG):
        adb = os.environ.get("ADB") or (
            str(Path(os.environ["ANDROID_HOME"]) / "platform-tools" / "adb")
            if os.environ.get("ANDROID_HOME")
            else ""
        )
        if not os.access(adb, os.X_OK):
            adb = shutil.which("adb") or sys.exit(
                "bench: adb not found (set ADB or ANDROID_HOME)"
            )
        self.serial = serial
        self.pkg = pkg
        self.service = service_component(pkg)
        self.activity = activity_component(pkg)
        self.base = [adb] + (["-s", serial] if serial else [])

    def run(
        self, *args: str, check: bool = True, timeout: float = CALL_TIMEOUT
    ) -> str:
        # Every call has a timeout and no terminal input, so a long unattended run can't hang or stop.
        # A failure names the adb command and the tool it ran, never its arguments.
        call = " ".join(
            ["adb", args[0]]
            + (
                [args[1].split()[0]]
                if args[0] == "shell" and args[1:] and args[1].split()
                else []
            )
        )
        try:
            return subprocess.run(
                self.base + list(args),
                capture_output=True,
                text=True,
                check=check,
                stdin=subprocess.DEVNULL,
                timeout=timeout,
            ).stdout
        except subprocess.TimeoutExpired:
            raise RuntimeError(
                f"{call} timed out after {timeout:.0f} s"
            ) from None
        except subprocess.CalledProcessError as error:
            raise RuntimeError(f"{call} failed ({error.returncode})") from None

    def shell(
        self, command: str, check: bool = False, timeout: float = CALL_TIMEOUT
    ) -> str:
        return self.run("shell", command, check=check, timeout=timeout)

    def bench(self, *args: str) -> str:
        return bench_reply(self.bench_raw(*args))

    def bench_raw(self, *args: str) -> str:
        """dumpsys's whole reply, header lines included."""
        return self.shell(
            f"dumpsys activity service {self.service} --bench "
            + " ".join(shlex.quote(a) for a in args)
        )

    def size(self) -> tuple[int, int]:
        """The display size input uses: an override size when set, else the physical one."""
        found = re.findall(r"(\d+)x(\d+)", self.shell("wm size"))
        return (int(found[-1][0]), int(found[-1][1])) if found else (1080, 2340)

    def model(self) -> str:
        return self.shell("getprop ro.product.model").strip()

    def installed_sha(self) -> str | None:
        path = (
            self.shell(f"pm path {self.pkg}").strip().removeprefix("package:")
        )
        return self.shell(f"sha256sum {path}").split()[0] if path else None


class Host:
    """The tmux test host, reached by ssh. Its name is only ever passed to ssh and scp, and no
    error message here repeats it."""

    def __init__(
        self, target: str, directory: str | None = None, session: str = SESSION
    ):
        if not SESSION_NAME.fullmatch(session):
            raise ValueError(
                "a session name is letters, digits, _ and -, not starting with -"
            )
        self.target = target
        # One tmux session and one copy of the generator per phone, so two phones measuring at
        # once never respawn each other's panes or run each other's generator.
        self.session = session
        self.directory = directory or (
            "tntmux-perf" if session == SESSION else f"tntmux-{session}"
        )

    def call(
        self, command: str, timeout: float = 60
    ) -> subprocess.CompletedProcess:
        try:
            return subprocess.run(
                ["ssh", *SSH_OPTIONS, self.target, command],
                capture_output=True,
                text=True,
                stdin=subprocess.DEVNULL,
                timeout=timeout,
            )
        except subprocess.TimeoutExpired:
            raise RuntimeError(
                f"a test host command timed out after {timeout:.0f} s"
            ) from None

    def run(self, command: str, check: bool = True, timeout: float = 60) -> str:
        done = self.call(command, timeout)
        if check and done.returncode != 0:
            raise RuntimeError(
                f"a test host command failed ({done.returncode})"
            )
        return done.stdout

    def prepare(self) -> None:
        self.run(f"mkdir -p {shlex.quote(self.directory)}")
        # Copied then renamed, so a workload starting meanwhile never reads half a generator.
        subprocess.run(
            [
                "scp",
                "-q",
                *SSH_OPTIONS,
                str(GEN),
                f"{self.target}:{self.directory}/gen.py.new",
            ],
            check=True,
            capture_output=True,
            stdin=subprocess.DEVNULL,
            timeout=60,
        )
        self.run(
            f"mv -f {shlex.quote(self.directory)}/gen.py.new {shlex.quote(self.directory)}/gen.py"
        )
        self.run(
            f"python3 {shlex.quote(self.directory)}/gen.py session --session {shlex.quote(self.session)} ensure"
        )

    def workloads(self, slots: list[tuple[int, str, dict]]) -> None:
        """Replaces the slots' workloads, in one ssh call."""
        commands = [
            " ".join(
                shlex.quote(part)
                for part in [
                    "python3",
                    f"{self.directory}/gen.py",
                    "session",
                    "--session",
                    self.session,
                    "run",
                    str(slot),
                    kind,
                    *(
                        f"--{key}={value}"
                        for key, value in sorted(options.items())
                    ),
                ]
            )
            for slot, kind, options in slots
        ]
        self.run(" && ".join(commands))

    def windows(self) -> dict[str, int]:
        listed = self.run(
            f"tmux list-windows -t ={shlex.quote(self.session)} -F '#{{window_name}} #{{window_id}}'"
        )
        return {
            name: int(ident.lstrip("@"))
            for name, ident in (
                line.split() for line in listed.splitlines() if line.strip()
            )
        }

    def prune(self, keep: tuple[str, ...] = ()) -> None:
        """Kills the session's windows other than the slots and [keep]: a window an interrupted
        run left behind would get a tile at the next seed."""
        for name in self.windows():
            if name not in SLOT_NAMES and name not in keep:
                self.run(
                    f"tmux kill-window -t ={shlex.quote(self.session)}:{shlex.quote(name)}",
                    check=False,
                )

    def extra_window(self, name: str) -> None:
        """An untiled window (for window switching), until the next prune."""
        if name not in self.windows():
            self.run(
                f"tmux new-window -d -t ={shlex.quote(self.session)}: -n {shlex.quote(name)} "
                f"'python3 {self.directory}/gen.py run prompt'"
            )


def bench_reply(text: str) -> str:
    """A bench reply without dumpsys's `SERVICE …` and `Client:` header lines and indent."""
    lines = text.splitlines()
    if lines and lines[0].startswith("SERVICE "):
        lines = lines[1:]
    if lines and lines[0].strip() == "Client:":
        lines = lines[1:]
    return "".join(line.strip() + "\n" for line in lines)


def parse_whole_pixel(status: str) -> bool | None:
    """Whether whole-pixel rows are on, from `--bench status`; None from a build without the setting."""
    found = re.search(r"^wholePixelRows (on|off)$", status, re.MULTILINE)
    return found.group(1) == "on" if found else None


def whole_pixel_state(adb: Adb, attempts: int = 3) -> bool | None:
    """Whole-pixel rows as `--bench status` reports them: on, off, or None from a build without
    the setting. dumpsys can time out or cut a reply short, so a reply without the setting is
    asked again before the build counts as one from before it."""
    answered = False
    for attempt in range(attempts):
        status = adb.bench("status")
        state = parse_whole_pixel(status)
        if state is not None:
            return state
        answered = answered or parse_failures(status) is not None
        if attempt + 1 < attempts:
            time.sleep(1)
    if answered:
        return None
    raise RuntimeError("bench status not answered")


def has_whole_pixel(adb: Adb, attempts: int = 3) -> bool:
    """Whether the build has whole-pixel rows, so every layout sets them."""
    return whole_pixel_state(adb, attempts) is not None


def restore_whole_pixel(adb: Adb, value: bool, timeout: float = 90) -> None:
    """Puts Settings' whole-pixel rows back as the run found them, so nothing after it (a profile,
    a check by hand, the phone's everyday use) inherits the last `_f` scenario's. The app is started
    if a build's turn left it stopped. The layout names no tile, so it moves none; it resets the
    desktop's camera and focus."""
    try:
        if parse_failures(adb.bench("status")) is None:
            adb.shell(
                f"am start -W -n {activity_component(getattr(adb, 'pkg', PKG))}"
            )
            wait_for(
                lambda: parse_failures(adb.bench("status")) is not None, timeout
            )
        if not has_whole_pixel(adb):
            print(
                "bench: the installed build has no whole-pixel rows to put back",
                file=sys.stderr,
            )
            return
        layout = {
            "x": 0,
            "y": 0,
            "zoom": 1,
            "tiles": [],
            "wholePixelRows": value,
        }
        status = bench_action(
            adb,
            "layout",
            base64.b64encode(json.dumps(layout).encode()).decode(),
        )
        if not status.startswith("ok"):
            print(
                f"bench: whole-pixel rows not put back: {status.splitlines()[0] if status else 'no reply'}",
                file=sys.stderr,
            )
    except Exception as error:  # noqa: BLE001 - the run's measurements stand
        print(
            f"bench: whole-pixel rows not put back ({describe(error)})",
            file=sys.stderr,
        )


def parse_failures(status: str) -> int | None:
    """The failed-action count from `--bench status`."""
    found = re.search(r"^failures (\d+)$", status, re.MULTILINE)
    return int(found.group(1)) if found else None


def app_in_front(adb: Adb) -> bool:
    """Whether the app's activity is the resumed one."""
    pkg = getattr(adb, "pkg", PKG)
    return bool(
        re.search(
            rf"^\s*(?:topResumedActivity=|ResumedActivity: )ActivityRecord\{{\S+ \S+ {re.escape(pkg)}/",
            adb.shell("dumpsys activity activities"),
            re.M,
        )
    )


def parse_tiles(text: str) -> dict[int, tuple[str, str]]:
    """{window id: (tile id, state)} from `--bench tiles`."""
    tiles = {}
    for line in text.splitlines():
        found = re.match(r"(\S+) window=(\d+) state=(\S+)", line)
        if found:
            tiles[int(found.group(2))] = (found.group(1), found.group(3))
    return tiles


def wait_for(check, timeout: float, step: float = 1.0) -> bool:
    end = time.monotonic() + timeout
    while time.monotonic() < end:
        if check():
            return True
        time.sleep(step)
    return check()


def parse_battery(text: str) -> float | None:
    found = re.search(r"^\s*temperature: (-?\d+)", text, re.MULTILINE)
    return int(found.group(1)) / 10 if found else None


def cool(
    adb: Adb, target_c: float, timeout: float
) -> tuple[bool, float | None]:
    """Waits until the battery is at most target_c and thermal status is 0; (cooled, temperature)."""
    reading = {}

    def ready():
        reading["c"] = parse_battery(adb.shell("dumpsys battery"))
        status = re.search(
            r"Thermal Status: (\d+)", adb.shell("dumpsys thermalservice")
        )
        return (
            reading["c"] is not None
            and reading["c"] <= target_c
            and (status is None or status.group(1) == "0")
        )

    cooled = wait_for(ready, timeout, step=10)
    return cooled, reading.get("c")


def describe(error: BaseException) -> str:
    """An error as the results record it: the runner's own messages, which never name the host,
    or only the kind of a tool failure, whose text can."""
    if type(error) is RuntimeError:
        return str(error)
    return type(error).__name__


class Interaction(threading.Thread):
    """A scenario's interaction, repeating until stopped. A failed step is counted and the next
    one still runs."""

    def __init__(
        self, action: dict | None, adb: Adb, host: Host, resolve, seconds: float
    ):
        super().__init__(daemon=True)
        self.action, self.adb, self.host, self.resolve = (
            action,
            adb,
            host,
            resolve,
        )
        self.seconds = seconds
        self.stopping = threading.Event()
        self.failures = 0
        self.touch: subprocess.Popen | None = None
        self.size: tuple[int, int] | None = None

    def prepare(self) -> None:
        """Work that needn't fall in the measured window: the display size, and a gesture
        script pushed to the phone."""
        kind = (self.action or {}).get("kind")
        if kind in ("swipe", "pinch", "drag2"):
            self.size = self.adb.size()
        if kind in ("pinch", "drag2"):
            # Longer than the window: stop() ends it, and an early end is a failure.
            script = touch_script(self.action, *self.size, self.seconds + 10)
            local = (
                Path(os.environ.get("TMPDIR", "/tmp"))
                / f"tntmux-bench-{os.getpid()}.json"
            )
            local.write_text(
                "\n".join(json.dumps(command) for command in script) + "\n"
            )
            try:
                self.adb.run("push", str(local), UINPUT_DEVICE)
            finally:
                local.unlink()

    def stop(self) -> None:
        self.stopping.set()
        if self.ident is not None:
            self.join(timeout=30)
        if self.touch is not None:
            if self.touch.poll() is None:
                self.touch.terminate()
            try:
                self.touch.wait(timeout=10)
                # The tool can outlive its adb client, and its gestures would then move the next
                # scenario's camera: stop it on the phone and wait for its device to go.
                # A bracket keeps the pattern from matching the shell that runs it.
                self.adb.shell(
                    f"pkill -f '[{UINPUT_CLASS[0]}]{UINPUT_CLASS[1:]}'",
                    timeout=30,
                )
                if not wait_for(
                    lambda: (
                        TOUCH_NAME
                        not in self.adb.shell("dumpsys input", timeout=30)
                    ),
                    15,
                    step=0.5,
                ):
                    self.failures += 1
            except (subprocess.SubprocessError, OSError, RuntimeError):
                self.failures += 1

    def run(self) -> None:
        try:
            self.interact()
        except Exception:  # noqa: BLE001 - recorded with the measurement
            self.failures += 1

    def interact(self) -> None:
        action = self.action
        if not action:
            return
        kind = action["kind"]
        if kind in ("pinch", "drag2"):
            self.touch = subprocess.Popen(
                self.adb.base + ["shell", f"uinput {UINPUT_DEVICE}"],
                stdin=subprocess.DEVNULL,
                stdout=subprocess.DEVNULL,
                stderr=subprocess.DEVNULL,
            )
            self.stopping.wait(self.seconds + 10)
            if self.touch.poll() is not None:
                self.failures += 1
            return
        if kind == "return":
            self.stopping.wait(action.get("after", 5))
            self.adb.run("shell", "input keyevent HOME")
            self.stopping.wait(action.get("background_s", 90))
            self.adb.run(
                "shell",
                f"am start -W -n {activity_component(getattr(self.adb, 'pkg', PKG))}",
            )
            return
        size = self.size
        index = 0
        while not self.stopping.is_set():
            started = time.monotonic()
            try:
                self.step(kind, action, index, size)
            except Exception:  # noqa: BLE001 - counted; the next step still runs
                self.failures += 1
            index += 1
            self.stopping.wait(
                max(
                    0.0, action.get("every", 1.0) - (time.monotonic() - started)
                )
            )

    def step(
        self, kind: str, action: dict, index: int, size: tuple[int, int] | None
    ) -> None:
        if kind == "swipe":
            width, height = size
            (fx, fy), (tx, ty) = (
                (action["from"], action["to"])
                if index % 2 == 0
                else (action["to"], action["from"])
            )
            self.adb.run(
                "shell",
                f"input swipe {round(fx * width)} {round(fy * height)} {round(tx * width)} "
                f"{round(ty * height)} {action.get('ms', 400)}",
            )
        elif kind == "bench":
            command = action["commands"][index % len(action["commands"])]
            if not self.adb.bench(
                *(self.resolve(part) for part in command)
            ).startswith("queued"):
                raise RuntimeError("bench action refused")
        elif kind == "tmux":
            command = action["commands"][index % len(action["commands"])]
            if (
                self.host.call(
                    " ".join(
                        shlex.quote(self.resolve(part)) for part in command
                    )
                ).returncode
                != 0
            ):
                raise RuntimeError("tmux step failed")
        elif kind == "text":
            self.adb.run("shell", f"input text {shlex.quote(action['text'])}")


# --- commands ---------------------------------------------------------------


def results_root() -> Path:
    return (
        Path(os.environ.get("XDG_STATE_HOME", Path.home() / ".local" / "state"))
        / "tntmux"
        / "bench"
    )


def sha256(path: Path) -> str:
    return hashlib.sha256(path.read_bytes()).hexdigest()


def prepare_build(
    adb: Adb,
    host: Host,
    apk: Path,
    digest: str,
    app_host: str,
    timeout: float = 90,
) -> None:
    """The same start for every build's turn: installed if needed, compiled fully, started
    fresh in a cleared task, then seeded so the desktop holds exactly the perf session's five tiles."""
    pkg = getattr(adb, "pkg", PKG)
    activity = activity_component(pkg)
    if adb.installed_sha() != digest:
        adb.run("install", "-r", str(apk), timeout=300)
        if adb.installed_sha() != digest:
            raise RuntimeError(
                f"installed APK does not match {pkg} (check --package)"
            )
    adb.shell(f"am force-stop {pkg}")
    if "Success" not in adb.shell(
        f"cmd package compile -m speed -f {pkg}", timeout=600
    ):
        raise RuntimeError("compiling the build failed")
    # A stop leaves any other app's screen that the app opened in its task, such as the
    # notification settings, and a plain start brings that screen back instead of the app.
    adb.shell(f"am start -W --activity-clear-task -n {activity}")
    # The service starts once the restored tiles' sessions open.
    if not wait_for(
        lambda: parse_failures(adb.bench("status")) is not None, timeout
    ):
        raise RuntimeError(
            "the app's bench commands did not answer (is a test host tile open?)"
        )
    host.prune()
    status = bench_action(adb, "seed", app_host, host.session)
    if not status.startswith("ok"):
        raise RuntimeError(
            f"seeding the bench desktop failed: {status.splitlines()[0]}"
        )


def reply_kind(raw: str) -> str:
    """What an unexpected dumpsys reply to a bench command was, from dumpsys's own fixed text,
    without repeating the reply (it can name the host)."""
    if not raw.strip():
        return "no output"
    if "Failure while dumping" in raw:
        return "dump timeout"
    if "No services match" in raw or "Can't find service" in raw:
        return "no service"
    reply = bench_reply(raw)
    if not reply.strip():
        return "not running" if "(not running)" in raw else "empty"
    if reply.startswith("bench:"):
        return "usage"
    return f"unexpected, {len(reply.splitlines())} lines"


def latest_action(status: str) -> int:
    """The id of the latest action `--bench status` reports, or 0."""
    found = re.match(r"(?:running|ok|failed) (\d+)", status)
    return int(found.group(1)) if found else 0


def bench_action(adb: Adb, *args: str, timeout: float = 120) -> str:
    """Queues a bench action and waits for its outcome: `ok N` or `failed N: …`.

    A reply other than `queued N` (dumpsys can time out or come back empty after the app
    queued the action) is checked against `--bench status`: an action queued since is waited
    for, else the action is sent once more. Callers pass idempotent actions only."""
    before = latest_action(adb.bench("status"))
    raw = adb.bench_raw(*args)
    queued = re.match(r"queued (\d+)", bench_reply(raw))
    id_ = queued.group(1) if queued else None
    if id_ is None:
        time.sleep(2)
        latest = latest_action(adb.bench("status"))
        if latest > before:
            id_ = str(latest)
        else:
            raw = adb.bench_raw(*args)
            queued = re.match(r"queued (\d+)", bench_reply(raw))
            id_ = queued.group(1) if queued else None
    if id_ is None:
        raise RuntimeError(f"bench {args[0]} not accepted ({reply_kind(raw)})")
    outcome = {}

    def finished():
        outcome["status"] = adb.bench("status").strip()
        return re.match(rf"(ok|failed) {id_}\b", outcome["status"]) is not None

    if not wait_for(finished, timeout):
        raise RuntimeError(f"bench {args[0]} did not finish")
    return outcome["status"]


# All five slot tiles on screen, as the suite's overview layout places them.
SHOW_ALL = {
    "x": -10,
    "y": -10,
    "zoom": 0.45,
    "tiles": [
        [0, 0, 400, 300, 80, 24, 8],
        [420, 0, 400, 300, 80, 24, 8],
        [0, 320, 400, 300, 80, 24, 8],
        [420, 320, 400, 300, 80, 24, 8],
        [0, 640, 820, 300, 160, 24, 8],
    ],
}


def slot_tiles(
    adb: Adb,
    slot_windows: dict[int, int],
    app_host: str,
    timeout: float,
    session: str,
    show: bool = False,
) -> dict[int, str]:
    """Slot → tile id once the desktop holds exactly the five slot windows, all Live. A desktop
    holding others is seeded again first. With [show], tiles not yet Live are first shown: a tile
    connects only once it's on screen, and a turn's cold open restores the last
    turn's layout, where `single` or `dashboards` leaves some off screen."""
    wanted = set(slot_windows.values())
    seen: dict[int, tuple[str, str]] = {}

    def ready():
        seen.clear()
        seen.update(parse_tiles(adb.bench("tiles")))
        return set(seen) == wanted and all(
            state == "Live" for _, state in seen.values()
        )

    if not ready() and set(seen) != wanted:
        bench_action(adb, "seed", app_host, session)
    if show and not ready() and set(seen) == wanted:
        status = bench_action(
            adb,
            "layout",
            base64.b64encode(
                json.dumps(layout_json(SHOW_ALL, slot_windows)).encode()
            ).decode(),
        )
        if not status.startswith("ok"):
            raise RuntimeError(
                f"showing the Bench tiles failed: {status.splitlines()[0]}"
            )
    if not wait_for(ready, timeout):
        raise RuntimeError(
            f"Bench tiles not ready: {' '.join(adb.bench('tiles').split())}"
        )
    return {slot: seen[window][0] for slot, window in slot_windows.items()}


class Setup(NamedTuple):
    tiles: dict[int, str]
    windows: dict[str, int]
    cooled: bool
    start_c: float | None
    whole_pixel: bool = (
        False  # the build has whole-pixel rows, so every layout sets them
    )


def set_scenario(
    adb: Adb, host: Host, suite: dict, name: str, args: argparse.Namespace
) -> Setup:
    """Sets a scenario up alike for every build: quiet slots and the layout, then cooling (so its
    length doesn't depend on the build's cost under load), then the workloads and extra windows."""
    scenario = suite["scenarios"][name]
    mix = suite["mixes"][scenario["mix"]]
    host.prune()
    host.workloads([(slot, "idle", {}) for slot in range(SLOTS)])
    windows = host.windows()
    slot_windows = {slot: windows[f"w{slot}"] for slot in range(SLOTS)}
    slot_tiles(
        adb,
        slot_windows,
        args.app_host,
        args.live_timeout,
        host.session,
        show=True,
    )
    whole_pixel = has_whole_pixel(adb)
    if (
        suite["layouts"][mix["layout"]].get("wholePixelRows")
        and not whole_pixel
    ):
        raise RuntimeError(
            f"{name} needs whole-pixel rows, which this build doesn't have"
        )
    layout = layout_json(
        suite["layouts"][mix["layout"]],
        slot_windows,
        scenario.get("focus"),
        scenario.get("fullscreen", False),
        whole_pixel,
    )
    status = bench_action(
        adb, "layout", base64.b64encode(json.dumps(layout).encode()).decode()
    )
    if not status.startswith("ok"):
        raise RuntimeError(
            f"layout refused for {name}: {status.splitlines()[0]}"
        )
    time.sleep(SETTLE_S)
    cooled, temperature = cool(adb, args.cool, args.cool_timeout)
    for extra in scenario.get("extra_windows", []):
        host.extra_window(extra)
    host.workloads(
        [
            (slot, kind, options[0] if options else {})
            for slot, (kind, *options) in enumerate(mix["slots"])
        ]
    )
    tiles = slot_tiles(
        adb, slot_windows, args.app_host, args.live_timeout, host.session
    )
    return Setup(tiles, host.windows(), cooled, temperature, whole_pixel)


def measure(adb: Adb, label: str, out: Path, seconds: float, on_open) -> dict:
    """profile_app over one window; [on_open] runs as the window opens, so an interaction covers it."""
    out.mkdir(parents=True, exist_ok=True)
    opened = out / "window-open"
    opened.unlink(missing_ok=True)
    proc = subprocess.Popen(
        [
            sys.executable,
            str(PROFILE),
            *(["-s", adb.serial] if adb.serial else []),
            "--package",
            getattr(adb, "pkg", PKG),
            "-o",
            str(out),
            "--seconds",
            f"{seconds:g}",
            "--ready-file",
            str(opened),
            label,
        ],
        stdin=subprocess.DEVNULL,
        stdout=subprocess.PIPE,
        stderr=subprocess.PIPE,
        text=True,
    )
    try:
        if not wait_for(
            lambda: opened.exists() or proc.poll() is not None, 120, step=0.05
        ):
            raise RuntimeError(
                f"profile_app did not open its window for {label}"
            )
        if opened.exists():
            on_open()
        _, stderr = proc.communicate(timeout=seconds + 300)
    except BaseException:
        proc.kill()
        proc.wait()
        raise
    if proc.returncode != 0:
        raise RuntimeError(
            f"profile_app failed for {label}: {stderr.strip()[-500:]}"
        )
    return json.loads((out / "result.json").read_text())


def read_rows(path: Path) -> list[dict]:
    """The run's measurement rows; an unreadable line (a write cut off) is skipped with a warning."""
    rows = []
    if not path.exists():
        return rows
    for number, line in enumerate(path.read_text().splitlines(), 1):
        try:
            rows.append(json.loads(line))
        except ValueError:
            print(
                f"bench: skipping unreadable line {number} of {path.name}",
                file=sys.stderr,
            )
    return rows


def done_keys(path: Path, builds: list[str]) -> set[tuple[int, str, str]]:
    """(round, build, scenario) already validly measured. A round of a scenario that some build
    lacks or failed is measured again for every build on resume, so its pair stays close in
    time; the comparison takes each round's latest."""
    latest = {
        (row["round"], row["build"], row["scenario"]): row
        for row in read_rows(path)
    }
    done = {key for key, row in latest.items() if valid(row)}
    return {
        (round_, build, scenario)
        for round_, build, scenario in done
        if all((round_, other, scenario) in done for other in builds)
    }


def record(log: Path, row: dict) -> None:
    with log.open("a") as handle:
        handle.write(json.dumps(row) + "\n")


def run_scenario(
    adb: Adb,
    host: Host,
    suite: dict,
    scenario: str,
    round_: int,
    build: str,
    digest: str,
    out: Path,
    args: argparse.Namespace,
) -> dict:
    """One measurement as a row: its setup, metrics and validity, or the error that stopped it."""
    spec = suite["scenarios"][scenario]
    seconds = spec.get("seconds", args.seconds)
    label = f"{scenario}-{build}-r{round_}"
    row: dict = {
        "round": round_,
        "build": build,
        "apk": digest,
        "scenario": scenario,
    }
    setup = None
    try:
        setup = set_scenario(adb, host, suite, scenario, args)
        row.update(cooled=setup.cooled, start_c=setup.start_c)
        time.sleep(args.warmup)
        layouts = encoded_layouts(suite, setup.windows, setup.whole_pixel)
        failed_before = parse_failures(adb.bench("status")) or 0
        interaction = Interaction(
            spec.get("interaction"),
            adb,
            host,
            lambda part: substitute(
                part, setup.tiles, setup.windows, layouts, host.session
            ),
            seconds,
        )
        interaction.prepare()
        try:
            result = measure(
                adb, label, out / "profiles" / label, seconds, interaction.start
            )
            # Another app's screen over the app once the window closes means it measured the app hidden.
            in_front = app_in_front(adb)
        finally:
            interaction.stop()
        # Bench actions the interaction queued but nobody waited for (teardown's come after).
        failed = (parse_failures(adb.bench("status")) or 0) - failed_before
        row.update(
            interaction_failures=interaction.failures + failed,
            gpu_slow_frames=result.get("gpu_slow_frames", 0),
            stats_reset=result.get("stats_reset", False),
            app_in_front=in_front,
            metrics=metrics(result),
        )
    except Exception as error:  # noqa: BLE001 - one failed scenario doesn't end the run
        row["error"] = describe(error)
    finally:
        # Put back what the interaction changed: switched windows, and split or zoomed panes.
        if setup is not None:
            try:
                for command in spec.get("teardown_bench", []):
                    bench_action(
                        adb,
                        *(
                            substitute(
                                part,
                                setup.tiles,
                                setup.windows,
                                session=host.session,
                            )
                            for part in command
                        ),
                    )
                for command in spec.get("teardown_tmux", []):
                    host.run(
                        " ".join(
                            shlex.quote(
                                substitute(
                                    part,
                                    setup.tiles,
                                    setup.windows,
                                    session=host.session,
                                )
                            )
                            for part in command
                        ),
                        check=False,
                    )
            except Exception as error:  # noqa: BLE001 - the next setup prunes and seeds again
                row["teardown_error"] = describe(error)
    if "metrics" in row:
        # After teardown, so a window switch shows its slot's window again.
        try:
            after = parse_tiles(adb.bench("tiles"))
            row["live_after"] = set(after) == {
                setup.windows[name] for name in SLOT_NAMES
            } and all(state == "Live" for _, state in after.values())
        except Exception as error:  # noqa: BLE001 - the row is kept, flagged
            row.update(live_after=False, live_error=describe(error))
    return row


def command_run(args: argparse.Namespace) -> int:
    suite = load_suite()
    names = suite["subsets"].get(args.suite) or sys.exit(
        f"bench: unknown suite {args.suite}"
    )
    if args.scenario:
        unknown = [
            name for name in args.scenario if name not in suite["scenarios"]
        ]
        if unknown:
            sys.exit(f"bench: unknown scenarios {unknown}")
        names = args.scenario
    builds = {}
    for spec in args.build:
        name, _, path = spec.partition("=")
        if not name or not Path(path).is_file():
            sys.exit(f"bench: --build NAME=APK, got {spec}")
        builds[name] = (Path(path), sha256(Path(path)))
    if len(builds) not in (1, 2):
        sys.exit("bench: one or two builds")
    if len(builds) == 2 and args.rounds % 2:
        print(
            "bench: an odd number of rounds leaves the build order unbalanced",
            file=sys.stderr,
        )
    adb, host = (
        Adb(args.serial, args.package),
        Host(args.host, args.host_dir, args.session),
    )
    meta = {
        "version": 1,
        "suite": args.suite,
        "scenarios": names,
        "rounds": args.rounds,
        "builds": {name: digest for name, (_, digest) in builds.items()},
    }
    if args.resume:
        out = Path(args.resume)
        saved = json.loads((out / "run.json").read_text())
        if any(saved.get(key) != value for key, value in meta.items()):
            sys.exit(
                "bench: --resume needs the run's own builds, suite, scenarios and rounds"
            )
    else:
        stamp = dt.datetime.now(dt.timezone.utc).strftime("%Y%m%dT%H%M%SZ")
        base = f"{stamp}-{args.name or args.suite}"
        # Another phone's run may have started in the same second under the same name.
        for attempt in range(1, 10):
            out = results_root() / (
                base if attempt == 1 else f"{base}-{attempt}"
            )
            try:
                out.mkdir(parents=True, exist_ok=False)
                break
            except FileExistsError:
                continue
        else:
            sys.exit("bench: no free result folder name")
        meta.update(
            device=adb.model(),
            warmup_s=args.warmup,
            seconds=args.seconds,
            cool_c=args.cool,
        )
        (out / "run.json").write_text(json.dumps(meta, indent=1) + "\n")
    log = out / "measurements.jsonl"
    done = done_keys(log, list(builds))
    host.prepare()
    # Whole-pixel rows as the device had them before the run's first layout, kept with the run so
    # a resumed run puts back the same; read before any build's turn when the installed app answers.
    found_file = out / "whole-pixel-rows"
    found = (
        {"on": True, "off": False}.get(found_file.read_text().strip())
        if found_file.is_file()
        else None
    )

    def note_found() -> None:
        nonlocal found
        if found is not None:
            return
        try:
            found = whole_pixel_state(adb)
        except RuntimeError:
            return  # asked again at the next build's turn
        if found is not None:
            found_file.write_text("on\n" if found else "off\n")

    handlers = {}
    try:
        # A run stopped by a signal (a timeout, a closed ssh session) still puts the setting back;
        # one that ignores a signal (nohup) keeps ignoring it.
        for number in (signal.SIGTERM, signal.SIGHUP):
            if signal.getsignal(number) is not signal.SIG_IGN:
                handlers[number] = signal.signal(
                    number, lambda received, _frame: sys.exit(128 + received)
                )
        note_found()
        for round_, build in order(list(builds), args.rounds):
            apk, digest = builds[build]
            pending = [
                scenario
                for scenario in names
                if (round_, build, scenario) not in done
            ]
            if not pending:
                continue
            try:
                prepare_build(adb, host, apk, digest, args.app_host)
            except Exception as error:  # noqa: BLE001 - recorded; the next build's turn still runs
                for scenario in pending:
                    record(
                        log,
                        {
                            "round": round_,
                            "build": build,
                            "apk": digest,
                            "scenario": scenario,
                            "error": describe(error),
                        },
                    )
                print(f"{build} r{round_}: {describe(error)}", flush=True)
                continue
            note_found()
            for scenario in pending:
                row = run_scenario(
                    adb, host, suite, scenario, round_, build, digest, out, args
                )
                record(log, row)
                label = f"{scenario}-{build}-r{round_}"
                if "metrics" in row:
                    print(
                        f"{label}: "
                        + ", ".join(
                            f"{k} {v:.3g}"
                            for k, v in sorted(row["metrics"].items())
                        )
                        + ("" if valid(row) else " (flagged)"),
                        flush=True,
                    )
                else:
                    print(f"{label}: {row['error']}", flush=True)
    finally:
        if found is not None:
            restore_whole_pixel(adb, found)
        for number, handler in handlers.items():
            signal.signal(number, handler)
    print(f"saved in {out}", file=sys.stderr)
    return 0


def command_compare(args: argparse.Namespace) -> int:
    rows = read_rows(Path(args.run) / "measurements.jsonl")
    table = compare(rows, None if args.all else PRIMARY)
    if args.noise:
        table = apply_noise(
            table,
            noise_floor(
                compare(read_rows(Path(args.noise) / "measurements.jsonl"))
            ),
        )
    notes = flagged(rows)
    text = format_table(table) + (
        "\n\nNot counted:\n" + "\n".join(notes) if notes else ""
    )
    (Path(args.run) / "compare.md").write_text(text + "\n")
    print(text)
    return 0


# --- proofs ------------------------------------------------------------------


def parse_clients(text: str, session: str) -> set[int]:
    """The control-mode tmux clients' pids attached to [session], from `tmux list-clients -F
    '#{client_pid} #{client_control_mode} #{session_name}'`: the app's connections."""
    found = set()
    for line in text.splitlines():
        parts = line.split()
        if (
            len(parts) == 3
            and parts[0].isdigit()
            and parts[1] == "1"
            and parts[2] == session
        ):
            found.add(int(parts[0]))
    return found


def energy_doc(raw: str) -> dict:
    """The energy readout's `--json` document from a dumpsys reply."""
    start = raw.find("{")
    if start < 0:
        raise RuntimeError("the energy readout did not answer")
    return json.loads(raw[start:])


def total(doc: dict, key: str) -> int:
    return int(doc["ledger"]["totals"].get(key, 0))


def returns_since(doc: dict, unix_ms: int, kind: str = "return") -> list[dict]:
    """The ledger's returns of [kind] at or after [unix_ms]."""
    return [
        r
        for r in doc["ledger"]["returns"]
        if r["unixMs"] >= unix_ms and r["kind"] == kind
    ]


def hold_verdict(
    pid: str, samples: list[tuple[str, bool, set[int], bool]], clients: set[int]
) -> list[str]:
    """Why the hidden part of a hold failed, or nothing: samples were taken, and through them one app
    process ([pid]), its service in the foreground, the same tmux clients, and the screen off."""
    problems = []
    if not clients:
        problems.append("no app tmux client before the hold")
    if not samples:
        problems.append("no samples: the hold was too short")
    if any(seen_pid != pid for seen_pid, _, _, _ in samples):
        problems.append("the app process changed")
    if not all(foreground for _, foreground, _, _ in samples):
        problems.append("the workspace service left the foreground")
    if any(seen != clients for _, _, seen, _ in samples):
        problems.append("the app's tmux clients changed")
    if any(screen for _, _, _, screen in samples):
        problems.append("the screen stayed on during the hold")
    return problems


def return_verdict(
    paths: list[str],
    attempts: int,
    clients_after: set[int],
    clients: set[int],
    live_s: float | None,
    bar_s: float,
) -> list[str]:
    """Why a return from the hold failed, or nothing: tiles came back without reconnecting (a `local` or
    `revalidated` return, no recovery attempt over the hold and return, the same tmux clients), Live
    within the warm-recovery bar."""
    problems = []
    if not paths:
        problems.append("no return recorded")
    if set(paths) - {"local", "revalidated"}:
        problems.append(
            f"returned by {', '.join(sorted(set(paths) - {'local', 'revalidated'}))}"
        )
    if attempts:
        problems.append(
            f"{attempts} recovery attempts over the hold and return"
        )
    if clients_after != clients:
        problems.append("the app's tmux clients changed by the return")
    if live_s is None:
        problems.append("tiles not Live after the return")
    elif live_s > bar_s:
        problems.append(
            f"Live {live_s:.2f} s after the return, over {bar_s:g} s"
        )
    return problems


def median(values: list[float]) -> float | None:
    ordered = sorted(values)
    if not ordered:
        return None
    middle = len(ordered) // 2
    return (
        ordered[middle]
        if len(ordered) % 2
        else (ordered[middle - 1] + ordered[middle]) / 2
    )


# The warm-recovery bar (docs/device-and-phone-tests.md, "Phone proofs"): a return, or a dropped connection's
# recovery, is Live within it.
WARM_BAR_S = 2.0


class Phone:
    """The phone's side of the proofs: everything they do to it, and read from it."""

    def __init__(self, adb: Adb):
        self.adb = adb
        self.pkg = getattr(adb, "pkg", PKG)
        self.service = service_component(self.pkg)
        self.activity = activity_component(self.pkg)

    def pid(self) -> str:
        return self.adb.shell(f"pidof {self.pkg}").strip()

    def clock_ms(self) -> int:
        """The phone's own clock, which its energy ledger stamps."""
        return int(self.adb.shell("date +%s").strip()) * 1000

    def service_foreground(self) -> bool:
        return "isForeground=true" in self.adb.shell(
            f"dumpsys activity services {self.pkg}"
        )

    def screen_on(self) -> bool:
        return "mWakefulness=Awake" in self.adb.shell("dumpsys power")

    def energy(self) -> dict:
        return energy_doc(
            self.adb.shell(f"dumpsys activity service {self.service} --json")
        )

    def online(self) -> bool:
        found = re.search(
            r"Active default network: (\S+)",
            self.adb.shell("dumpsys connectivity", timeout=30),
        )
        return bool(found) and found.group(1) != "none"

    def airplane(self, on: bool) -> None:
        self.adb.shell(
            f"cmd connectivity airplane-mode {'enable' if on else 'disable'}"
        )

    def all_live(self, windows: set[int]) -> bool:
        tiles = parse_tiles(self.adb.bench("tiles"))
        return set(tiles) == windows and all(
            state == "Live" for _, state in tiles.values()
        )

    def hide(self) -> bool:
        """Home, unplugged (first: unplugging turns the screen on), screen off and forced into deep idle;
        whether deep idle took. [unhide] undoes every step, whatever got done."""
        self.stay_awake = self.adb.shell(
            "settings get global stay_on_while_plugged_in"
        ).strip()
        self.adb.shell("settings put global stay_on_while_plugged_in 0")
        self.adb.shell("input keyevent HOME")
        self.adb.shell("dumpsys battery unplug")
        time.sleep(1)
        self.adb.shell("input keyevent SLEEP")
        # Its failures say `Unable to go deep idle; …`.
        return "Now forced in to deep idle" in self.adb.shell(
            "dumpsys deviceidle force-idle"
        )

    def unhide(self) -> None:
        stay_awake = getattr(self, "stay_awake", "")
        # A setting that couldn't be read is left as the hold left it rather than guessed.
        restore = (
            [f"settings put global stay_on_while_plugged_in {stay_awake}"]
            if stay_awake.isdigit()
            else []
        )
        for command in [
            "dumpsys deviceidle unforce",
            "dumpsys battery reset",
            *restore,
            "input keyevent WAKEUP",
            "wm dismiss-keyguard",
        ]:
            try:
                self.adb.shell(command)
            except RuntimeError:
                pass

    def open_app(self) -> None:
        self.adb.shell(f"am start -W -n {self.activity}")


def host_clients(host: Host) -> set[int]:
    return parse_clients(
        host.run(
            "tmux list-clients -F '#{client_pid} #{client_control_mode} #{session_name}'"
        ),
        host.session,
    )


def prove_hold(
    phone: Phone,
    host: Host,
    windows: set[int],
    seconds: float,
    live_timeout: float,
) -> dict:
    """The background hold: home, unplugged, screen off and forced idle for [seconds]. The app keeps its
    process, foreground service and tmux clients; back, its tiles return without reconnecting, Live
    within the warm-recovery bar."""
    before, clients, pid, started = (
        phone.energy(),
        host_clients(host),
        phone.pid(),
        phone.clock_ms() - 1000,
    )
    samples, idle = [], False
    try:
        idle = phone.hide()
        end = time.monotonic() + seconds
        while time.monotonic() < end:
            time.sleep(min(30.0, max(0.0, end - time.monotonic())))
            samples.append(
                (
                    phone.pid(),
                    phone.service_foreground(),
                    host_clients(host),
                    phone.screen_on(),
                )
            )
    finally:
        phone.unhide()
    back = time.monotonic()
    phone.open_app()
    live_s = (
        round(time.monotonic() - back, 2)
        if wait_for(lambda: phone.all_live(windows), live_timeout, step=0.1)
        else None
    )
    # A return is recorded once its tile is Live again; give the ledger a moment for every tile's.
    returned: list[dict] = []

    def recorded():
        returned[:] = returns_since(phone.energy(), started)
        return len(returned) >= len(windows)

    wait_for(recorded, 10, step=0.5)
    after = phone.energy()
    attempts = total(after, "recovery/attempts") - total(
        before, "recovery/attempts"
    )
    paths = sorted({r["path"] for r in returned})
    # A hidden tile still reports Live, so the ledger's own return latency is the bar's measure too.
    latency_s = max((r["latencyMs"] for r in returned), default=0) / 1000
    problems = hold_verdict(pid, samples, clients) + return_verdict(
        paths,
        attempts,
        host_clients(host),
        clients,
        None if live_s is None else max(live_s, latency_s),
        WARM_BAR_S,
    )
    if not idle:
        problems.append("the phone did not go into deep idle")
    return {
        "seconds": seconds,
        "samples": len(samples),
        "deep_idle": idle,
        "recovery_attempts": attempts,
        "return_paths": paths,
        "return_latency_ms": max(
            (r["latencyMs"] for r in returned), default=None
        ),
        "live_after_return_s": live_s,
        "problems": problems,
    }


def prove_radio(
    phone: Phone,
    host: Host,
    windows: set[int],
    seconds: float,
    live_timeout: float,
) -> dict:
    """Airplane mode while connections are healthy (the test host is reached over adb, which the
    radio never cuts): afterwards the same tmux clients serve Live tiles, and nothing reconnected."""
    before, clients = phone.energy(), host_clients(host)
    offline = online = False
    try:
        phone.airplane(True)
        offline = wait_for(lambda: not phone.online(), 30, step=0.5)
        time.sleep(seconds)
    finally:
        phone.airplane(False)
    online = wait_for(phone.online, 90, step=0.5)
    live = wait_for(lambda: phone.all_live(windows), live_timeout, step=0.5)
    attempts = total(phone.energy(), "recovery/attempts") - total(
        before, "recovery/attempts"
    )
    problems = []
    if not offline or not online:
        problems.append("the phone's default network did not go and come back")
    if host_clients(host) != clients:
        problems.append("the app's tmux clients changed")
    if attempts:
        problems.append(f"{attempts} recovery attempts")
    if not live:
        problems.append("tiles not Live afterwards")
    return {"seconds": seconds, "attempts": attempts, "problems": problems}


# See docs/behavior/session-identity-and-retry.md#retry-worker.
# A tile lost again within this long of the Live that ended its recovery keeps backing off.
RELAPSE_WINDOW_S = 10


def prove_recovery(
    phone: Phone,
    host: Host,
    windows: set[int],
    cycles: int,
    live_timeout: float,
) -> dict:
    """A dropped connection and its recovery: the app's tmux clients are killed (-9: the stream ends
    without tmux's %exit, as a dropped connection's does, where a SIGTERM'd client exits cleanly and the
    app rightly takes it as a deliberate detach), and every tile is Live again on new clients. Counted
    from the `kill` command's return (one ssh round trip after the drop) to the last tile Live; each poll is an
    ssh call and a dumpsys, so it resolves to a few hundred ms. The median must be within the
    warm-recovery bar. The radio can't cut the phone's test host
    (it is reached over adb), so network loss itself is the emulator's proof."""
    seconds, problems = [], []
    for cycle in range(cycles):
        clients = host_clients(host)
        if not clients:
            problems.append(f"cycle {cycle + 1}: no app tmux client")
            continue
        for pid in clients:
            host.run(f"kill -9 {pid}", check=False)
        dropped = time.monotonic()

        def recovered():
            fresh = host_clients(host)
            return (
                bool(fresh) and not fresh & clients and phone.all_live(windows)
            )

        if not wait_for(recovered, live_timeout, step=0.1):
            problems.append(f"cycle {cycle + 1}: tiles not Live on new clients")
            continue
        seconds.append(round(time.monotonic() - dropped, 2))
        # Past the app's relapse window, so each drop is a fresh loss rather than a relapse that backs off.
        time.sleep(RELAPSE_WINDOW_S + 1)
    middle = median(seconds)
    if middle is not None and middle > WARM_BAR_S:
        problems.append(
            f"median recovery {middle:.2f} s, over {WARM_BAR_S:g} s"
        )
    return {
        "cycles": cycles,
        "recovery_s": seconds,
        "median_s": middle,
        "problems": problems,
    }


def churn_command(session: str, seconds: float) -> str:
    """One host command that, for [seconds], kills (-9) each of the app's tmux clients on [session] as it appears,
    printing their pids."""
    return (
        f"end=$(( $(date +%s) + {math.ceil(seconds)} )); while [ $(date +%s) -lt $end ]; do "
        "tmux list-clients -F '#{client_pid} #{client_control_mode} #{session_name}' 2>/dev/null | "
        f'while read -r pid mode name; do [ "$mode" = 1 ] && [ "$name" = {shlex.quote(session)} ] && '
        'kill -9 "$pid" 2>/dev/null && echo "$pid"; done; sleep 0.1; done'
    )


def prove_churn(
    phone: Phone,
    host: Host,
    windows: set[int],
    seconds: float,
    live_timeout: float,
) -> dict:
    """Reconnect churn: for [seconds] each of the app's tmux clients is killed as it appears, so its reconnects die
    while attaching or seeding, failures that once waited for Retry. Every tile must then be Live again on a new
    client by itself, with nothing left waiting for the user (`recovery/attention`)."""
    before, clients = phone.energy(), host_clients(host)
    killed = {
        int(pid)
        for pid in host.run(
            churn_command(host.session, seconds),
            check=False,
            timeout=seconds + 60,
        ).split()
        if pid.isdigit()
    }
    stopped = time.monotonic()

    def recovered():
        fresh = host_clients(host)
        return bool(fresh) and not fresh & killed and phone.all_live(windows)

    live_s = (
        round(time.monotonic() - stopped, 2)
        if wait_for(recovered, live_timeout, step=0.5)
        else None
    )
    after = phone.energy()
    attempts, retries, attention = (
        total(after, key) - total(before, key)
        for key in ("recovery/attempts", "recovery/retry", "recovery/attention")
    )
    problems = []
    if not clients:
        problems.append("no app tmux client")
    if not killed - clients:
        problems.append("no reconnect was killed")
    if attention:
        problems.append(f"{attention} failures waited for the user")
    if live_s is None:
        problems.append("tiles not Live on new clients")
    return {
        "seconds": seconds,
        "killed": len(killed),
        "attempts": attempts,
        "retries": retries,
        "live_after_s": live_s,
        "problems": problems,
    }


def command_proofs(args: argparse.Namespace) -> int:
    adb = Adb(args.serial, args.package)
    phone = Phone(adb)
    host = Host(args.host, args.host_dir, args.session)
    host.prepare()
    host.prune()
    host.workloads([(slot, "idle", {}) for slot in range(SLOTS)])
    names = host.windows()
    slot_windows = {slot: names[f"w{slot}"] for slot in range(SLOTS)}
    if parse_failures(adb.bench("status")) is None:
        raise RuntimeError(
            "the app's bench commands did not answer (is a test host tile open?)"
        )
    slot_tiles(
        adb,
        slot_windows,
        args.app_host,
        args.live_timeout,
        host.session,
        show=True,
    )
    windows = set(slot_windows.values())
    result = {
        "model": adb.model(),
        "apk_sha256": adb.installed_sha(),
        "utc": dt.datetime.now(dt.timezone.utc).isoformat(),
        "hold": prove_hold(phone, host, windows, args.hold, args.live_timeout),
        "radio": prove_radio(phone, host, windows, 20, args.live_timeout),
        "recovery": prove_recovery(
            phone, host, windows, args.cycles, args.live_timeout
        ),
        "churn": prove_churn(
            phone, host, windows, args.churn, args.live_timeout
        ),
    }
    folder = results_root() / (
        dt.datetime.now(dt.timezone.utc).strftime("%Y%m%dT%H%M%SZ") + "-proofs"
    )
    folder.mkdir(parents=True, exist_ok=True)
    (folder / "result.json").write_text(json.dumps(result, indent=2) + "\n")
    print(json.dumps(result, indent=2))
    failed = [
        f"{name}: {problem}"
        for name in ("hold", "radio", "recovery", "churn")
        for problem in result[name]["problems"]
    ]
    for line in failed:
        print("FAILED " + line, file=sys.stderr)
    print(f"results: {folder}", file=sys.stderr)
    return 1 if failed else 0


# --- soak --------------------------------------------------------------------


def pss_kb(meminfo: str) -> int | None:
    """The app's total PSS in kB from `dumpsys meminfo <package>`."""
    found = re.search(r"TOTAL PSS:\s+(\d+)", meminfo) or re.search(
        r"^\s*TOTAL\s+(\d+)", meminfo, re.M
    )
    return int(found.group(1)) if found else None


def memory_parts(meminfo: str) -> dict:
    """The app's total PSS and its Java, native and graphics parts in kB from `dumpsys meminfo <package>`'s
    App Summary."""
    parts = {"pss_kb": pss_kb(meminfo)}
    for key, label in (
        ("java_kb", "Java Heap"),
        ("native_kb", "Native Heap"),
        ("graphics_kb", "Graphics"),
    ):
        found = re.search(rf"^\s*{label}:\s+(\d+)", meminfo, re.M)
        parts[key] = int(found.group(1)) if found else None
    return parts


def crash_reports(crash_log: str, system_log: str, pkg: str = PKG) -> int:
    """Crash and ANR reports of the app in `logcat -d -b crash` and `-b system`."""
    # Each crash names its process on a "Process: <package>, PID: …" line.
    return sum(
        1 for line in crash_log.splitlines() if f"Process: {pkg}," in line
    ) + sum(
        1
        for line in system_log.splitlines()
        if re.search(rf"ANR in {re.escape(pkg)}\b(?![.\w])", line)
    )


def percentile(values: list[float], fraction: float) -> float | None:
    """The nearest-rank percentile of [values]."""
    ordered = sorted(values)
    return (
        ordered[max(0, math.ceil(fraction * len(ordered)) - 1)]
        if ordered
        else None
    )


def return_latencies(returns: list[dict]) -> dict:
    """The ledger's returns by path: count, median and p95 in ms to Live, and on screen: each return to its first
    drawn frame where the app timed one ([framed] of them), else to Live. `local` returns (back within the grace,
    no refresh) are the milestone's warm switches; `revalidated` ones its fresh-screen refreshes."""
    paths: dict[str, list[dict]] = {}
    for entry in returns:
        paths.setdefault(entry["path"], []).append(entry)
    result = {}
    for path, entries in sorted(paths.items()):
        live = [entry["latencyMs"] for entry in entries]
        shown = [
            entry["latencyMs"] + (entry.get("firstFrameMs") or 0)
            for entry in entries
        ]
        result[path] = {
            "count": len(entries),
            "p50_ms": median(live),
            "p95_ms": percentile(live, 0.95),
            "framed": sum(
                entry.get("firstFrameMs") is not None for entry in entries
            ),
            "shown_p50_ms": median(shown),
            "shown_p95_ms": percentile(shown, 0.95),
        }
    return result


def soak_verdict(
    steps: list[dict], checkpoints: list[dict], pid: str, crashes: int
) -> list[str]:
    """Why mixed use failed, or nothing: steps ran, all in one app process in the foreground, every one left its
    tiles Live with no failed interaction, no crash or ANR, and the memory the app keeps while hidden steady: the
    last checkpoint's PSS within 20% of the first's. Foreground PSS isn't compared: it is mostly the renderer's GPU caches, which follow
    the scenario (zoom, layer sizes) and are released when the app is hidden."""
    problems = []
    if not steps:
        problems.append("no steps ran")
    if any(step["pid"] != pid for step in steps):
        problems.append("the app process changed")
    dead = sorted({step["scenario"] for step in steps if not step.get("live")})
    if dead:
        problems.append(f"tiles not Live after {', '.join(dead)}")
    hidden = sorted(
        {step["scenario"] for step in steps if not step.get("foreground")}
    )
    if hidden:
        problems.append(
            f"the app wasn't in the foreground after {', '.join(hidden)}"
        )
    errors = sorted(
        {
            step["scenario"]
            for step in steps
            if step.get("error")
            or step.get("teardown_error")
            or step.get("interaction_failures")
        }
    )
    if errors:
        problems.append(f"steps failed: {', '.join(errors)}")
    if any(
        not checkpoint.get("foreground") or checkpoint.get("error")
        for checkpoint in checkpoints
    ):
        problems.append("a memory checkpoint failed or left the app hidden")
    if crashes:
        problems.append(f"{crashes} crash or ANR reports")
    kept = [
        checkpoint["pss_kb"]
        for checkpoint in checkpoints
        if checkpoint.get("pss_kb")
    ]
    if len(kept) < 2:
        problems.append(
            "memory not judged: under two checkpoints (run at least two full cycles)"
        )
    elif kept[-1] > kept[0] * 1.2:
        problems.append(
            f"memory kept while hidden grew from {kept[0]} to {kept[-1]} kB PSS"
        )
    return problems


def soak_checkpoint(adb: Adb, phone: Phone, settle: float) -> dict:
    """The memory the app keeps: home for [settle] seconds, which releases its GPU caches (Graphics falls
    under 1 MB on a Pixel 5), then its memory, then back to the app; a failed read is recorded, not raised."""
    pkg = getattr(adb, "pkg", PKG)
    try:
        adb.shell("input keyevent HOME")
        time.sleep(settle)
        parts = memory_parts(adb.shell(f"dumpsys meminfo {pkg}", timeout=60))
    except (RuntimeError, subprocess.SubprocessError, OSError) as error:
        parts = {"error": describe(error)}
    try:
        phone.open_app()
        parts["foreground"] = wait_for(lambda: app_in_front(adb), 30, step=0.5)
    except (RuntimeError, subprocess.SubprocessError, OSError) as error:
        parts.setdefault("error", describe(error))
        parts["foreground"] = False
    return parts


def new_failures(before: int | None, after: int | None) -> int:
    """Bench actions that failed between two reads of the app's process-wide count; none known when either
    read came back cut short."""
    return (
        max(0, after - before)
        if before is not None and after is not None
        else 0
    )


def soak_step(
    adb: Adb,
    host: Host,
    suite: dict,
    name: str,
    seconds: float,
    args: argparse.Namespace,
) -> dict:
    """One scenario: its setup, then its interaction for [seconds], then its teardown and the checks."""
    spec = suite["scenarios"][name]
    step: dict = {"scenario": name}
    setup = None
    try:
        setup = set_scenario(adb, host, suite, name, args)
        layouts = encoded_layouts(suite, setup.windows, setup.whole_pixel)
        failed_before = parse_failures(adb.bench("status"))
        interaction = Interaction(
            spec.get("interaction"),
            adb,
            host,
            lambda part: substitute(
                part, setup.tiles, setup.windows, layouts, host.session
            ),
            seconds,
        )
        interaction.prepare()
        interaction.start()
        try:
            time.sleep(seconds)
        finally:
            interaction.stop()
        # Bench actions the interaction queued but nobody waited for count too, as in run, when both of the
        # process-wide count's reads answered.
        step["interaction_failures"] = interaction.failures + new_failures(
            failed_before, parse_failures(adb.bench("status"))
        )
    except Exception as error:  # noqa: BLE001 - one failed step doesn't end the soak
        step["error"] = describe(error)
    finally:
        if setup is not None:
            try:
                for command in spec.get("teardown_bench", []):
                    bench_action(
                        adb,
                        *(
                            substitute(
                                part,
                                setup.tiles,
                                setup.windows,
                                session=host.session,
                            )
                            for part in command
                        ),
                    )
                for command in spec.get("teardown_tmux", []):
                    host.run(
                        " ".join(
                            shlex.quote(
                                substitute(
                                    part,
                                    setup.tiles,
                                    setup.windows,
                                    session=host.session,
                                )
                            )
                            for part in command
                        ),
                        check=False,
                    )
            except Exception as error:  # noqa: BLE001 - the next step prunes and seeds again
                step["teardown_error"] = describe(error)
    windows = (
        {setup.windows[slot] for slot in SLOT_NAMES}
        if setup is not None
        else set()
    )

    def live():
        tiles = parse_tiles(adb.bench("tiles"))
        return (
            bool(windows)
            and set(tiles) == windows
            and all(state == "Live" for _, state in tiles.values())
        )

    # Hidden tiles report Live too, so the app must be in front; a failed read is recorded, not raised.
    pkg = getattr(adb, "pkg", PKG)
    try:
        step["live"] = wait_for(live, args.live_timeout, step=0.5)
        step["foreground"] = app_in_front(adb)
        step["pid"] = adb.shell(f"pidof {pkg}").strip()
        step["pss_kb"] = pss_kb(adb.shell(f"dumpsys meminfo {pkg}", timeout=60))
    except (RuntimeError, subprocess.SubprocessError, OSError) as error:
        step.setdefault("error", describe(error))
        step.setdefault("live", False)
        step.setdefault("pid", "")
    return step


def command_soak(args: argparse.Namespace) -> int:
    adb = Adb(args.serial, args.package)
    host = Host(args.host, args.host_dir, args.session)
    suite = load_suite()
    names = suite["subsets"][args.subset]
    # No cooling between steps: a soak runs warm.
    args.cool, args.cool_timeout = 99.0, 0.0
    host.prepare()
    if parse_failures(adb.bench("status")) is None:
        raise RuntimeError(
            "the app's bench commands did not answer (is a test host tile open?)"
        )
    whole_pixel = whole_pixel_state(adb)
    adb.run("logcat", "-b", "crash", "-b", "system", "-c")
    phone = Phone(adb)
    pid, since = adb.shell(f"pidof {adb.pkg}").strip(), phone.clock_ms() - 1000
    folder = results_root() / (
        dt.datetime.now(dt.timezone.utc).strftime("%Y%m%dT%H%M%SZ") + "-soak"
    )
    folder.mkdir(parents=True, exist_ok=True)
    log = folder / "steps.jsonl"
    started = time.monotonic()
    steps, checkpoints = [], []
    # The ledger keeps only its newest returns: read it at every checkpoint and keep each return once.
    returns: dict[int, dict] = {}

    def read_returns() -> None:
        try:
            doc = phone.energy()
        except (
            RuntimeError,
            subprocess.SubprocessError,
            OSError,
            ValueError,
            KeyError,
        ):
            return
        try:
            for kind in ("return", "reveal"):
                for entry in returns_since(doc, since, kind):
                    returns[entry["id"]] = entry
        except KeyError:
            return

    def note(entry: dict) -> None:
        record(log, entry)
        print(json.dumps(entry), file=sys.stderr)

    try:
        # Whole cycles only, each ending in a checkpoint, so every checkpoint follows the same step.
        while (
            not steps
            or len(steps) % len(names)
            or time.monotonic() - started < args.minutes * 60
        ):
            steps.append(
                soak_step(
                    adb,
                    host,
                    suite,
                    names[len(steps) % len(names)],
                    args.step,
                    args,
                )
            )
            note(steps[-1])
            if len(steps) % len(names) == 0:
                checkpoints.append(
                    {
                        "after_steps": len(steps),
                        **soak_checkpoint(adb, phone, args.settle),
                    }
                )
                note({"checkpoint": checkpoints[-1]})
                read_returns()
    finally:
        if whole_pixel is not None:
            restore_whole_pixel(adb, whole_pixel)

    def read(get, fallback):
        try:
            return get()
        except (RuntimeError, subprocess.SubprocessError, OSError):
            return fallback

    logs = read(
        lambda: (
            adb.run("logcat", "-d", "-b", "crash"),
            adb.run("logcat", "-d", "-b", "system"),
        ),
        None,
    )
    crashes = crash_reports(*logs, pkg=adb.pkg) if logs is not None else 0
    problems = soak_verdict(steps, checkpoints, pid, crashes)
    if logs is None:
        problems.append("logcat couldn't be read for crashes and ANRs")
    read_returns()
    latencies = return_latencies(
        sorted(returns.values(), key=lambda entry: entry["id"])
    )
    # A warm switch is judged on screen: to its first drawn frame where the app timed one, else to Live.
    switch = latencies.get("local", {}).get("shown_p95_ms")
    if switch is not None and switch > 50:
        problems.append(
            f"warm-switch (local return) p95 {switch} ms, over 50 ms"
        )
    pss = [step["pss_kb"] for step in steps if step.get("pss_kb")]
    result = {
        "model": read(adb.model, None),
        "apk_sha256": read(adb.installed_sha, None),
        "utc": dt.datetime.now(dt.timezone.utc).isoformat(),
        "minutes": round((time.monotonic() - started) / 60, 1),
        "steps": steps,
        "checkpoints": checkpoints,
        "crashes": crashes,
        "pss_kb": {
            "first": pss[0] if pss else None,
            "last": pss[-1] if pss else None,
            "max": max(pss, default=None),
        },
        "returns": latencies,
        "problems": problems,
    }
    (folder / "result.json").write_text(json.dumps(result, indent=2) + "\n")
    print(
        json.dumps(
            {key: value for key, value in result.items() if key != "steps"},
            indent=2,
        )
    )
    for problem in problems:
        print("FAILED " + problem, file=sys.stderr)
    print(f"results: {folder}", file=sys.stderr)
    return 1 if problems else 0


def command_doctor(args: argparse.Namespace) -> int:
    adb, host = (
        Adb(args.serial, args.package),
        Host(args.host, args.host_dir, args.session),
    )
    checks = [
        ("adb device", lambda: "device" in adb.run("get-state", check=False)),
        (
            "app running",
            lambda: adb.shell(f"pidof {adb.pkg}").strip().isdigit(),
        ),
        (
            "bench commands",
            lambda: parse_failures(adb.bench("status")) is not None,
        ),
        ("uinput tool", lambda: "uinput" in adb.shell("ls /system/bin/uinput")),
        (
            "battery temperature",
            lambda: parse_battery(adb.shell("dumpsys battery")) is not None,
        ),
        ("test host tmux", lambda: "tmux" in host.run("tmux -V", check=False)),
    ]
    failed = 0
    for name, check in checks:
        try:
            ok = check()
        except (subprocess.SubprocessError, OSError, RuntimeError):
            ok = False
        failed += not ok
        print(f"{'ok  ' if ok else 'FAIL'} {name}")
    try:
        if (
            host.call(
                f"tmux has-session -t ={shlex.quote(host.session)}"
            ).returncode
            != 0
        ):
            print(
                f"note session {host.session} doesn't exist yet; run creates it"
            )
    except (subprocess.SubprocessError, OSError, RuntimeError):
        pass
    return 1 if failed else 0


def command_scenarios(args: argparse.Namespace) -> int:
    suite = load_suite()
    names = (
        suite["subsets"][args.suite] if args.suite else list(suite["scenarios"])
    )
    for name in names:
        scenario = suite["scenarios"][name]
        action = (scenario.get("interaction") or {}).get("kind", "-")
        print(f"{name:24s} mix={scenario['mix']:18s} interaction={action}")
    return 0


def session_name(text: str) -> str:
    """An argparse type: tmux names sessions with dots changed, and gen.py reads a leading - as a flag."""
    if not SESSION_NAME.fullmatch(text):
        raise argparse.ArgumentTypeError(
            "letters, digits, _ and -, not starting with -"
        )
    return text


def package_name(text: str) -> str:
    """An argparse type for an Android package ID."""
    if not PACKAGE_NAME.fullmatch(text):
        raise argparse.ArgumentTypeError("invalid Android package ID")
    return text


def parser() -> argparse.ArgumentParser:
    top = argparse.ArgumentParser(
        prog="bench.py", description=__doc__.splitlines()[0]
    )
    commands = top.add_subparsers(dest="command", required=True)
    run = commands.add_parser("run")
    run.add_argument(
        "--build",
        action="append",
        required=True,
        help="NAME=APK, once or twice",
    )
    run.add_argument("--suite", required=True)
    run.add_argument(
        "--scenario",
        action="append",
        help="measure only these scenarios (repeatable)",
    )
    run.add_argument(
        "--host", required=True, help="ssh destination of the tmux test host"
    )
    run.add_argument(
        "--host-dir",
        help="the generator's directory on the host (default tntmux-perf, or tntmux-SESSION)",
    )
    run.add_argument(
        "--session",
        default=SESSION,
        type=session_name,
        help="the host's tmux session for this phone (one per phone)",
    )
    run.add_argument(
        "--app-host",
        required=True,
        help="the test host's name or address as saved in the app",
    )
    run.add_argument("--rounds", type=int, default=4)
    run.add_argument("-s", dest="serial")
    run.add_argument(
        "--package",
        default=PKG,
        type=package_name,
        help="Android package ID (default com.tntmux.dev; use com.tntmux for release builds)",
    )
    run.add_argument("--name")
    run.add_argument("--resume")
    run.add_argument("--seconds", type=float, default=40)
    run.add_argument("--warmup", type=float, default=20)
    run.add_argument(
        "--cool",
        type=float,
        default=32.0,
        help="battery °C to wait for before each measurement",
    )
    run.add_argument("--cool-timeout", type=float, default=600)
    run.add_argument("--live-timeout", type=float, default=90)
    compare_ = commands.add_parser("compare")
    compare_.add_argument("run")
    compare_.add_argument(
        "--all",
        action="store_true",
        help="every metric, not only the primary ones",
    )
    compare_.add_argument(
        "--noise",
        help="an A/A run of the same scenarios: changes must exceed its intervals",
    )
    doctor = commands.add_parser("doctor")
    doctor.add_argument("--host", required=True)
    doctor.add_argument("--host-dir")
    doctor.add_argument("--session", default=SESSION, type=session_name)
    doctor.add_argument("-s", dest="serial")
    doctor.add_argument(
        "--package",
        default=PKG,
        type=package_name,
        help="Android package ID (default com.tntmux.dev; use com.tntmux for release builds)",
    )
    scenarios = commands.add_parser("scenarios")
    scenarios.add_argument("--suite")
    proofs = commands.add_parser("proofs")
    proofs.add_argument(
        "--host", required=True, help="ssh destination of the tmux test host"
    )
    proofs.add_argument("--host-dir")
    proofs.add_argument(
        "--session",
        default="proof",
        type=session_name,
        help="the host's tmux session for the proofs (its own, not a bench session)",
    )
    proofs.add_argument(
        "--app-host",
        required=True,
        help="the test host's name or address as saved in the app",
    )
    proofs.add_argument("-s", dest="serial")
    proofs.add_argument(
        "--package",
        default=PKG,
        type=package_name,
        help="Android package ID (default com.tntmux.dev; use com.tntmux for release builds)",
    )
    proofs.add_argument(
        "--hold", type=float, default=600, help="seconds in the background"
    )
    proofs.add_argument(
        "--cycles", type=int, default=3, help="loss-and-recovery cycles"
    )
    proofs.add_argument(
        "--churn",
        type=float,
        default=10,
        help="seconds every new tmux client is killed",
    )
    proofs.add_argument("--live-timeout", type=float, default=90)
    soak = commands.add_parser("soak")
    soak.add_argument(
        "--host", required=True, help="ssh destination of the tmux test host"
    )
    soak.add_argument("--host-dir")
    soak.add_argument(
        "--session",
        default=SESSION,
        type=session_name,
        help="the host's tmux session for this phone",
    )
    soak.add_argument(
        "--app-host",
        required=True,
        help="the test host's name or address as saved in the app",
    )
    soak.add_argument("-s", dest="serial")
    soak.add_argument(
        "--package",
        default=PKG,
        type=package_name,
        help="Android package ID (default com.tntmux.dev; use com.tntmux for release builds)",
    )
    soak.add_argument(
        "--minutes",
        type=float,
        default=60,
        help="the least it runs; it finishes the cycle under way",
    )
    soak.add_argument(
        "--step",
        type=float,
        default=90,
        help="seconds of each scenario's interaction",
    )
    soak.add_argument(
        "--subset", default="full", help="the suite's subset to cycle"
    )
    soak.add_argument("--live-timeout", type=float, default=90)
    soak.add_argument(
        "--settle",
        type=float,
        default=20,
        help="seconds hidden before each memory checkpoint",
    )
    return top


def main(argv: list[str]) -> int:
    args = parser().parse_args(argv)
    return {
        "run": command_run,
        "compare": command_compare,
        "doctor": command_doctor,
        "scenarios": command_scenarios,
        "proofs": command_proofs,
        "soak": command_soak,
    }[args.command](args)


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
