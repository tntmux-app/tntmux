#!/usr/bin/env python3
"""Read an energy capture and print PASS/FLAG per item of docs/energy.md, "What the app records".

Usage: energy_check.py CAPTURE_DIR

CAPTURE_DIR holds what scripts/energy-check.py saved: dump.json (the
WorkspaceService --json readout), batterystats-history.txt and, optionally,
batterystats.txt for the battery capacity. Writes CAPTURE_DIR/summary.json.
Standard library only.
"""

from __future__ import annotations

import datetime as dt
import json
import math
import re
import statistics
import sys
from pathlib import Path

LATENCY_EDGES_MS = [25, 50, 100, 200, 300, 500, 1_000, 2_000, 5_000, 10_000]
RESEED_EDGES_BYTES = [
    1 << 10,
    4 << 10,
    16 << 10,
    64 << 10,
    100 << 10,
    256 << 10,
    1 << 20,
    4 << 20,
]
# Command replies are the app's own requests; dormant output (which should never
# arrive) counts like any notification (docs/energy.md, "Notifications while dormant").
NOT_NOTIFICATIONS = {"reply"}
REMOTE_ENDS = {
    "remote-eof",
    "remote-disconnect",
    "read-error",
    "write-error",
    "probe-timeout-active",
    "probe-timeout-resume",
    "probe-error-active",
    "probe-error-resume",
}
PLATFORM_KILLS = {
    "low-memory",
    "signaled",
    "freezer",
    "excessive-resource-usage",
    "other",
}
RESTRICTED_BUCKET = 45
# The recorder's own worker saves the ledger inside each period; it is not a wakeup.
INSTRUMENTATION_THREADS = {"tntmux-energy"}
# Runtime threads the app neither starts nor controls (names as /proc truncates
# them): ART's debugger and heap-profiler threads and Perfetto's muxer, seen in the
# debuggable build (a profileable release build may run some of them too).
RUNTIME_THREADS = {"ADB-JDWP Connec", "perfetto_hprof", "TracingMuxer"}
SWITCHES_PER_HOUR = 60
# The samples bracket the app's own stop/start work, a GC and the like: allow that once.
EDGE_SWITCHES = 30
# Background floor, measured over a day and a night: every epoll
# thread wakes with each system suspend attempt (300-2,300 an hour), a few twice;
# each period's edges cost about 0.3-0.5 s of CPU and the rest 0.7-1.2 s/h.
EDGE_CPU_MS = 500
BACKGROUND_CPU_MS_PER_HOUR = 1_500
# The runtime threads wake once per system suspend attempt (1,300-1,600 an hour
# in that capture): their median measures the period's rate. A phone that is
# not trying to suspend (charging, screen on) wakes them ~20 times an hour, so
# the rate never counts below MIN_SUSPENDS_PER_HOUR.
MIN_SUSPENDS_PER_HOUR = 1_000
# A thread waking this many times the suspend rate is doing its own work (a 1 Hz
# timer adds 3,600 wakes an hour to the ~1,400 floor).
WAKE_FACTOR = 3
# Thread groups adding up to more than the process cannot be split: older
# builds counted a renamed thread's whole lifetime.
GROUP_SLACK_MS = 100
HOUR_MS = 3_600_000
# The busiest foreground thread groups the summary lists.
FOREGROUND_GROUPS = 8
MIN_WINDOW_MS = 60_000
DAY_MS = 24 * HOUR_MS


# --- dump -----------------------------------------------------------------


def parse_dump(text: str) -> dict:
    """The JSON document inside dumpsys output (dumpsys may print a header first)."""
    start = text.find("{")
    if start < 0:
        raise ValueError("no JSON readout in the dump")
    document, _ = json.JSONDecoder().raw_decode(text[start:])
    if "ledger" not in document:
        # A bare energy.json (run-as fallback) has no live section.
        document = {
            "schema": document.get("schema", 1),
            "live": {},
            "ledger": document,
        }
    return document


def quantile_edge(
    counts: list[int], edges: list[int], fraction: float
) -> int | None:
    """Upper bucket edge holding the quantile; math.inf past the last edge; None when empty."""
    total = sum(counts)
    if total == 0:
        return None
    target = max(1, math.ceil(total * fraction))
    seen = 0
    for index, count in enumerate(counts):
        seen += count
        if seen >= target:
            return edges[index] if index < len(edges) else math.inf
    return math.inf


def histogram(totals: dict, prefix: str, edges: list[int]) -> list[int]:
    return [
        totals.get(f"{prefix}/{index}", 0) for index in range(len(edges) + 1)
    ]


def hosts(totals: dict) -> list[str]:
    return sorted({key.split("/")[1] for key in totals if key.startswith("h/")})


def dormant_notifications(counters: dict, host: str | None = None) -> int:
    total = 0
    for key, value in counters.items():
        parts = key.split("/")
        if (
            len(parts) == 5
            and parts[0] == "h"
            and parts[2] == "kind"
            and parts[4] == "dormant_lines"
        ):
            if parts[3] not in NOT_NOTIFICATIONS and (
                host is None or parts[1] == host
            ):
                total += value
    return total


def sum_suffix(counters: dict, suffix: str) -> int:
    return sum(value for key, value in counters.items() if key.endswith(suffix))


# --- the ten items --------------------------------------------------------


def notifications_while_dormant(ledger: dict) -> tuple[bool, str]:
    """Median dormant notifications per hour per connection, by day, over 4."""
    by_day: dict[int, list[float]] = {}
    for period in ledger.get("periods", []):
        counters = period.get("counters", {})
        for host in hosts(counters):
            dormant_ms = counters.get(f"h/{host}/dormant_ms", 0)
            if dormant_ms < 10 * 60_000:
                continue
            rate = dormant_notifications(counters, host) * HOUR_MS / dormant_ms
            by_day.setdefault(period["startUnixMs"] // DAY_MS, []).append(rate)
    medians = {day: statistics.median(rates) for day, rates in by_day.items()}
    worst = max(medians.values(), default=None)
    totals = ledger.get("totals", {})
    overall = []
    for host in hosts(totals):
        dormant_ms = totals.get(f"h/{host}/dormant_ms", 0)
        if dormant_ms:
            overall.append(
                f"{host} {dormant_notifications(totals, host) * HOUR_MS / dormant_ms:.1f}/h"
            )
    detail = (
        f"worst daily median {worst:.1f}/h"
        if worst is not None
        else "no dormant period of 10+ min yet"
    )
    return (
        worst is not None and worst > 4
    ), f"{detail}; overall {', '.join(overall) or '-'}"


def return_latency(ledger: dict) -> tuple[bool, str]:
    """p90 over 300 ms on the revalidate path, or reconnects on more than 10% of returns."""
    totals = ledger.get("totals", {})
    prefixes = sorted(
        {
            key.rsplit("/", 1)[0]
            for key in totals
            if key.startswith("return_ms/revalidated/")
        }
    )
    flagged = False
    parts = []
    for prefix in prefixes:
        p90 = quantile_edge(
            histogram(totals, prefix, LATENCY_EDGES_MS), LATENCY_EDGES_MS, 0.9
        )
        flagged |= p90 is not None and p90 > 300
        parts.append(
            f"{prefix.removeprefix('return_ms/revalidated/')} p90 <{p90} ms"
        )
    returns = {
        path: sum(
            value
            for key, value in totals.items()
            if key.startswith("return/") and key.endswith(f"/{path}")
        )
        for path in ("revalidated", "reconnected")
    }
    answered = returns["revalidated"] + returns["reconnected"]
    share = returns["reconnected"] / answered if answered else 0.0
    flagged |= share > 0.10
    parts.append(
        f"reconnected {returns['reconnected']}/{answered} ({share:.0%})"
    )
    return flagged, "; ".join(parts)


def connection_ends(ledger: dict) -> tuple[bool, str]:
    """A recurring death at a similar idle age, or more than one dead-on-return per day."""
    ends = [
        end for end in ledger.get("ends", []) if end.get("cause") in REMOTE_ENDS
    ]
    on_return: dict[int, int] = {}
    for end in ends:
        resumed = end.get("resumedMs")
        if (
            resumed is not None
            and resumed <= 60_000
            and end.get("priorDormantMs", 0) >= 60_000
        ):
            day = end["unixMs"] // DAY_MS
            on_return[day] = on_return.get(day, 0) + 1
    ages = sorted(
        end.get("idleMs", 0) for end in ends if end.get("idleMs", 0) >= 60_000
    )
    clustered = 0
    for index, age in enumerate(ages):
        similar = [other for other in ages[index:] if other <= age * 1.1]
        clustered = max(clustered, len(similar))
    flagged = clustered >= 3 or any(count > 1 for count in on_return.values())
    return flagged, (
        f"{len(ends)} remote ends, {sum(on_return.values())} found dead on return, "
        f"largest similar-idle-age group {clustered}"
    )


def network(ledger: dict) -> tuple[bool, str]:
    """More than one reconnect attempt per connection per handover, or a reconnect while dormant."""
    handovers = ledger.get("handovers", [])
    worst = max(
        (
            host.get("attempts", 0)
            for handover in handovers
            for host in handover.get("hosts", {}).values()
        ),
        default=0,
    )
    dormant = ledger.get("totals", {}).get("recovery/attempts_background", 0)
    return worst > 1 or dormant > 0, (
        f"{len(handovers)} handovers, most attempts per host {worst}, "
        f"attempts while backgrounded {dormant}"
    )


def cpu(ledger: dict) -> tuple[bool, str]:
    """More than 1.5 s of CPU per background hour, or a thread waking far more than the suspend rate.

    A period's samples bracket the app's own stop/start work and the recorder's
    save, so its CPU gets a fixed allowance for the edges. Every sleeping epoll
    thread wakes with each system suspend attempt, so "woke" means an app thread
    group (not the recorder's own worker) switching more than WAKE_FACTOR times
    the suspend rate, beyond allowances for the edges and for wire reads, in a
    period of at least a quarter hour. The rate is the runtime threads' median;
    without them, the median of three or more app groups awake once a minute;
    never below MIN_SUSPENDS_PER_HOUR. Runtime threads count toward neither check.
    """
    flagged = False
    notes = []
    for period in ledger.get("periods", []):
        end = period.get("endUnixMs")
        cpu_ms = period.get("cpuMs")
        if end is None or cpu_ms is None:
            continue
        hours = max((end - period["startUnixMs"]) / HOUR_MS, 1e-9)
        groups = period.get("cpu") or {}
        group_ms = {
            group: cpu.get("utimeMs", 0) + cpu.get("stimeMs", 0)
            for group, cpu in groups.items()
        }
        split = sum(group_ms.values()) <= cpu_ms + GROUP_SLACK_MS
        runtime_ms = (
            sum(
                ms for group, ms in group_ms.items() if group in RUNTIME_THREADS
            )
            if split
            else 0
        )
        per_hour = max(cpu_ms - runtime_ms - EDGE_CPU_MS, 0) / hours
        busy = []
        if split and hours >= 0.25:
            counters = period.get("counters", {})
            reads = sum_suffix(counters, "/wire/reads_dormant") + sum_suffix(
                counters, "/wire/reads_active"
            )
            switches = {
                group: cpu.get("voluntary", 0) + cpu.get("involuntary", 0)
                for group, cpu in groups.items()
            }
            suspends = sorted(
                count
                for group, count in switches.items()
                if group in RUNTIME_THREADS
            )
            app = {
                group: count
                for group, count in switches.items()
                if group not in INSTRUMENTATION_THREADS | RUNTIME_THREADS
            }
            awake = sorted(
                count
                for count in app.values()
                if count >= SWITCHES_PER_HOUR * hours
            )
            # Lower medians: with two runtime threads, the quieter one stands.
            rate = (
                suspends[(len(suspends) - 1) // 2]
                if suspends
                else awake[(len(awake) - 1) // 2]
                if len(awake) >= 3
                else 0
            )
            bar = (
                EDGE_SWITCHES
                + WAKE_FACTOR * max(rate, MIN_SUSPENDS_PER_HOUR * hours)
                + 2 * reads
            )
            busy = sorted(group for group, count in app.items() if count > bar)
        if per_hour > BACKGROUND_CPU_MS_PER_HOUR or busy:
            flagged = True
            # A short period's rate overstates a few milliseconds: show them as they are.
            past = (
                f"{per_hour:.0f} ms/h"
                if hours >= 0.25
                else f"{max(cpu_ms - runtime_ms - EDGE_CPU_MS, 0)} ms in {hours * 60:.0f} min"
            )
            notes.append(
                f"{past} past the edges{', woke: ' + ','.join(busy) if busy else ''}"
            )
    return flagged, "; ".join(notes) or "no background period above the bound"


def reseeds(ledger: dict) -> tuple[bool, str]:
    """Median reseed over 100 KB per tile on cellular, or a resync of a still-visible tile."""
    totals = ledger.get("totals", {})
    flagged = False
    parts = []
    prefixes = sorted(
        {
            key.rsplit("/", 1)[0]
            for key in totals
            if key.startswith("reseed_size/")
        }
    )
    for prefix in prefixes:
        median = quantile_edge(
            histogram(totals, prefix, RESEED_EDGES_BYTES),
            RESEED_EDGES_BYTES,
            0.5,
        )
        if (
            "cellular" in prefix.split("/")[-1]
            and median is not None
            and median > 100 << 10
        ):
            flagged = True
        parts.append(
            f"{prefix.removeprefix('reseed_size/')} median <{median} B"
        )
    visible = totals.get("reseed/visible_resync", 0)
    return flagged or visible > 0, "; ".join(
        parts + [f"visible resyncs {visible}"]
    )


def output_by_visibility(ledger: dict) -> tuple[bool, str]:
    """More than 25% of foreground output bytes to tiles not on screen.

    A partly covered tile is on screen and renders what shows, so it counts as
    seen; its share is reported alongside. So does a slowed one (reduced: shown,
    nobody watching it).
    """
    totals = ledger.get("totals", {})
    classes = ["visible", "partial", "reduced", "neighbour", "grace", "paused"]
    total = sum(totals.get(f"output/{name}/bytes", 0) for name in classes)
    unseen = sum(
        totals.get(f"output/{name}/bytes", 0)
        for name in ("neighbour", "grace", "paused")
    )
    share = unseen / total if total else 0.0
    partial = totals.get("output/partial/bytes", 0) / total if total else 0.0
    return (
        share > 0.25,
        f"{share:.1%} of {total} B to tiles not on screen ({partial:.1%} partly covered)",
    )


def idle_rendering(ledger: dict) -> tuple[bool, str]:
    """Frames drawn with no damage while idle, or a raised refresh rate held while idle.

    The GL desktop draws no frame without damage, so an idle repaint ticker shows as
    other idle frames, reported beside the flag (a fling or a spinner makes a few).
    """
    totals = ledger.get("totals", {})
    no_damage = totals.get("frames/idle_no_damage", 0)
    raised = totals.get("display/raised_idle_ms", 0)
    return no_damage > 0 or raised > 0, (
        f"{no_damage} idle frames without damage, {raised / 1000:.0f}s idle above 60 Hz, "
        f"{totals.get('frames/idle_blink', 0)} blink frames, "
        f"{totals.get('frames/idle_other', 0)} other idle frames, "
        f"{totals.get('display/request_idle_ms', 0) / 1000:.0f}s idle with a 120 Hz request, "
        f"{totals.get('display/output_cap_ms', 0) / 1000:.0f}s with output capped"
    )


def keepalive_probes(ledger: dict) -> tuple[bool, str]:
    """Any probe while dormant, or more than 5% of resume probes failing."""
    totals = ledger.get("totals", {})
    dormant = sum_suffix(totals, "/probe/while_inactive")
    resume = sum_suffix(totals, "/probe/resume")
    failed = sum_suffix(totals, "/probe/resume_errors") + sum_suffix(
        totals, "/probe/resume_timeouts"
    )
    share = failed / resume if resume else 0.0
    return (
        dormant > 0 or share > 0.05,
        f"{dormant} probes while dormant, resume failures {failed}/{resume} ({share:.0%})",
    )


def platform(ledger: dict, live: dict) -> tuple[bool, str]:
    """The platform ending the app in the background with open tiles, or a restricted standby bucket."""
    deaths = [
        period
        for period in ledger.get("periods", [])
        if period.get("endedBy") == "death"
    ]
    exits = ledger.get("exits", [])

    def within(period: dict, exit_: dict) -> bool:
        return (
            period["startUnixMs"]
            <= exit_["unixMs"]
            <= (period.get("endUnixMs") or exit_["unixMs"])
        )

    kills = [
        exit_
        for exit_ in exits
        if exit_.get("reason") in PLATFORM_KILLS
        and any(within(period, exit_) for period in deaths)
    ]
    unexplained = [
        period
        for period in deaths
        if not any(within(period, exit_) for exit_ in exits)
    ]
    device = live.get("platform", {})
    buckets = [device.get("standbyBucket")] + [
        period.get("standbyBucket") for period in ledger.get("periods", [])
    ]
    restricted_flags = [device.get("backgroundRestricted")] + [
        period.get("backgroundRestricted")
        for period in ledger.get("periods", [])
    ]
    restricted = any(
        bucket is not None and bucket >= RESTRICTED_BUCKET for bucket in buckets
    ) or any(flag is True for flag in restricted_flags)
    worst = max(
        (bucket for bucket in buckets if bucket is not None), default=None
    )
    return bool(kills) or restricted, (
        f"{len(kills)} platform kills in background, {len(unexplained)} deaths "
        f"without an exit record, worst standby bucket {worst}, "
        f"background restricted {any(flag is True for flag in restricted_flags)}"
    )


# --- batterystats -----------------------------------------------------------

# Format 1 lines carry an offset from the last clock line: `+1h02m03s004ms (2) 095 ...`.
OFFSET = re.compile(r"^\s*(\+?[0-9hmsd]+|0)\s+\(\d+\)\s+(.*)$")
# Format 2 (Android 16) lines carry device-local wall time: `10-15 01:40:22.430 100 ...`.
STAMP = re.compile(
    r"^\s*(\d{2})-(\d{2}) (\d{2}):(\d{2}):(\d{2})\.(\d{3})\s+(.*)$"
)
# AOSP prints yyyy-MM-dd-HH-mm-ss; colons are accepted too.
TIME = re.compile(
    r"(?:RESET:)?TIME:\s*(\d{4})-(\d{2})-(\d{2})-(\d{2})[-:](\d{2})[-:](\d{2})"
)


def offset_ms(token: str) -> int:
    if token in ("0", "+0"):
        return 0
    total = 0
    for value, unit in re.findall(r"(\d+)(ms|d|h|m|s)", token):
        total += (
            int(value)
            * {"d": DAY_MS, "h": HOUR_MS, "m": 60_000, "s": 1_000, "ms": 1}[
                unit
            ]
        )
    return total


def battery_windows(
    history: str, utc_offset_minutes: int, end_ms: int | None = None
) -> list[dict]:
    """Unplugged screen-off windows from `dumpsys batterystats --history`.

    The printer omits flags that are off after a RESET or START, so every flag
    starts off there; plug state comes only from `plug=` (a charge limit can
    report status=not-charging while plugged in). A SHUTDOWN ends a window (the
    phone was off until START), and windows under a minute are boot noise.
    """
    base = None
    year = None
    month = 0
    state = {
        "screen": False,
        "plugged": True,
        "running": False,
        "radio": False,
        "down": False,
    }
    level = charge = None
    points = []
    for line in history.splitlines():
        offset = match = None
        stamped = STAMP.match(line)
        if stamped:
            rest = stamped.group(7)
        else:
            match = OFFSET.match(line)
            if not match:
                continue
            offset, rest = offset_ms(match.group(1)), match.group(2)
        clock = TIME.match(rest)
        if clock:
            parts = list(map(int, clock.groups()))
            year, month = parts[0], parts[1]
            local = dt.datetime(*parts, tzinfo=dt.timezone.utc)
            if offset is not None:
                base = (
                    int(local.timestamp() * 1000)
                    - utc_offset_minutes * 60_000
                    - offset
                )
        tokens = rest.split()
        # Command records (RESET, TIME, START, SHUTDOWN) lead their line with no level, so
        # only the first token counts: a quoted tag can contain the same words. The printer
        # forgets its state only at RESET and START; a plain TIME line (file rotation, clock
        # change) keeps every flag, and unchanged flags are not reprinted.
        command = tokens[0] if tokens else ""
        if rest.startswith("RESET:") or command == "START":
            state.update(screen=False, running=False, radio=False, down=False)
        if clock or command == "START":
            continue
        state["down"] = state["down"] or command == "SHUTDOWN"
        if tokens and re.fullmatch(r"\d{3}", tokens[0]):
            level = int(tokens[0])
        for token in tokens:
            if token.startswith("charge="):
                charge = int(token.split("=", 1)[1])
            elif token.startswith("plug="):
                state["plugged"] = token != "plug=none"
            elif token in ("+plugged", "-plugged"):
                state["plugged"] = token == "+plugged"
            elif token[:1] in "+-" and token[1:] in (
                "screen",
                "running",
                "mobile_radio",
            ):
                key = {
                    "screen": "screen",
                    "running": "running",
                    "mobile_radio": "radio",
                }[token[1:]]
                state[key] = token[0] == "+"
        if stamped and year is not None:
            line_month, day, hour, minute, second, millis = map(
                int, stamped.groups()[:6]
            )
            if line_month < month:
                year += 1  # the history crossed a new year
            month = line_month
            local = dt.datetime(
                year,
                line_month,
                day,
                hour,
                minute,
                second,
                millis * 1000,
                tzinfo=dt.timezone.utc,
            )
            points.append(
                (
                    int(local.timestamp() * 1000) - utc_offset_minutes * 60_000,
                    dict(state),
                    level,
                    charge,
                )
            )
        elif not stamped and base is not None:
            points.append((base + offset, dict(state), level, charge))
    extended = bool(points) and end_ms is not None and end_ms > points[-1][0]
    if extended:
        last = points[-1]
        points.append((end_ms, dict(last[1]), last[2], last[3]))
    windows = []
    current = None
    for index, (when, flags, level, charge) in enumerate(points):
        off = not flags["screen"] and not flags["plugged"] and not flags["down"]
        if current is not None and not off:
            current.update(
                end=when, measured=when, end_level=level, end_charge=charge
            )
            windows.append(current)
            current = None
        if off and current is None:
            current = {
                "start": when,
                "level": level,
                "charge": charge,
                "radio": 0,
                "running": 0,
            }
        # Drain is measured to the last recorded reading, not to an extended end.
        if current is not None and not (extended and index + 1 == len(points)):
            current["measured"] = when
        if current is not None and index + 1 < len(points):
            span = points[index + 1][0] - when
            current["radio"] += span if flags["radio"] else 0
            current["running"] += span if flags["running"] else 0
    if current is not None:
        when, _, level, charge = points[-1]
        current.update(end=when, end_level=level, end_charge=charge)
        windows.append(current)
    return [
        window
        for window in windows
        if window["end"] - window["start"] >= MIN_WINDOW_MS
    ]


def capacity_mah(batterystats: str) -> float | None:
    match = re.search(
        r"(?:Estimated battery capacity|Capacity):\s*([\d.]+)\s*mAh",
        batterystats,
    )
    return float(match.group(1)) if match else None


def describe_window(window: dict, capacity: float | None, ledger: dict) -> dict:
    hours = (window["end"] - window["start"]) / HOUR_MS
    measured = (
        window.get("measured", window["end"]) - window["start"]
    ) / HOUR_MS
    if (
        window.get("charge") is not None
        and window.get("end_charge") is not None
    ):
        drained = window["charge"] - window["end_charge"]
    elif (
        capacity
        and window.get("level") is not None
        and window.get("end_level") is not None
    ):
        drained = (window["level"] - window["end_level"]) * capacity / 100
    else:
        drained = None
    events = sum(
        1
        for ring in ("notifications", "ends", "network", "returns", "reseeds")
        for entry in ledger.get(ring, [])
        if window["start"] <= entry.get("unixMs", -1) <= window["end"]
    )
    return {
        "start": window["start"],
        "end": window["end"],
        "hours": round(hours, 3),
        "mA": round(drained / measured, 1)
        if drained is not None and measured > 0
        else None,
        "radioMinutes": round(window["radio"] / 60_000, 1),
        "runningMinutes": round(window["running"] / 60_000, 1),
        "appEvents": events,
    }


# --- main --------------------------------------------------------------------


def read(path: Path) -> str:
    return path.read_text(encoding="utf-8", errors="replace")


def utc_offset_minutes(text: str) -> int | None:
    """`date +%z` output such as `+0100` or `-0530`."""
    match = re.search(r"([+-])(\d{2})(\d{2})", text)
    if not match:
        return None
    minutes = int(match.group(2)) * 60 + int(match.group(3))
    return minutes if match.group(1) == "+" else -minutes


def foreground(ledger: dict, live: dict) -> dict:
    """What the foreground cost: CPU per minute, its busiest threads, and frame and snapshot rates.

    Everything is over the recorded foreground spans: a ledger from an older
    build carries frame totals from before its spans began.
    """
    spans = ledger.get("foreground", {})
    ms = spans.get("ms", 0)
    groups = sorted(
        (
            (group, cpu.get("utimeMs", 0) + cpu.get("stimeMs", 0))
            for group, cpu in spans.get("cpu", {}).items()
        ),
        key=lambda item: -item[1],
    )
    per_second = (
        (lambda key: round(spans.get(key, 0) * 1000 / ms, 1))
        if ms
        else (lambda key: None)
    )
    return {
        "minutes": round(ms / 60_000, 1),
        "cpuMsPerMinute": round(spans.get("cpuMs", 0) * 60_000 / ms)
        if ms
        else None,
        "threads": [
            {"group": group, "cpuMs": cpu_ms}
            for group, cpu_ms in groups[:FOREGROUND_GROUPS]
        ],
        "framesPerSecond": per_second("frames"),
        "snapshotsPerSecond": per_second("snapshots"),
        "displayRateHz": live.get("displayRateHz"),
    }


def analyze(capture: Path) -> dict:
    document = parse_dump(read(capture / "dump.json"))
    ledger, live = document["ledger"], document.get("live", {})
    offset = live.get("utcOffsetMinutes")
    zone = capture / "tz.txt"
    if offset is None and zone.exists():
        offset = utc_offset_minutes(read(zone))
    # In docs/energy.md's order, which numbers them.
    items = [
        notifications_while_dormant(ledger),
        return_latency(ledger),
        connection_ends(ledger),
        network(ledger),
        cpu(ledger),
        reseeds(ledger),
        output_by_visibility(ledger),
        idle_rendering(ledger),
        keepalive_probes(ledger),
        platform(ledger, live),
    ]
    history = capture / "batterystats-history.txt"
    battery = capture / "batterystats.txt"
    capacity = capacity_mah(read(battery)) if battery.exists() else None
    windows = (
        [
            describe_window(window, capacity, ledger)
            for window in battery_windows(
                read(history), offset or 0, live.get("nowUnixMs")
            )
        ]
        if history.exists()
        else []
    )
    return {
        "items": [
            {"item": index + 1, "flag": flag, "detail": detail}
            for index, (flag, detail) in enumerate(items)
        ],
        "foreground": foreground(ledger, live),
        "windows": windows,
    }


def render(summary: dict) -> str:
    lines = []
    for item in summary["items"]:
        lines.append(
            f"[{item['item']:>2}] {'FLAG' if item['flag'] else 'PASS'}  {item['detail']}"
        )
    spans = summary["foreground"]
    lines.append("")
    lines.append(
        f"Foreground: {spans['minutes']} min, {spans['cpuMsPerMinute'] if spans['cpuMsPerMinute'] is not None else '-'}"
        f" ms CPU/min, frames {spans['framesPerSecond'] if spans['framesPerSecond'] is not None else '-'}/s, "
        f"snapshots {spans['snapshotsPerSecond'] if spans['snapshotsPerSecond'] is not None else '-'}/s, "
        f"display now {spans['displayRateHz'] if spans['displayRateHz'] is not None else '-'} Hz"
    )
    if spans["threads"]:
        lines.append(
            "  "
            + ", ".join(
                f"{thread['group']} {thread['cpuMs']} ms"
                for thread in spans["threads"]
            )
        )
    lines.append("")
    lines.append("Unplugged screen-off windows:")
    for window in summary["windows"] or [{}]:
        if not window:
            lines.append("  none found")
            continue
        start = dt.datetime.fromtimestamp(
            window["start"] / 1000, dt.timezone.utc
        ).strftime("%Y-%m-%d %H:%M")
        lines.append(
            f"  {start}Z {window['hours']} h: {window['mA'] if window['mA'] is not None else '-'} mA, "
            f"radio {window['radioMinutes']} min, awake {window['runningMinutes']} min, "
            f"{window['appEvents']} app events"
        )
    return "\n".join(lines) + "\n"


def main(argv: list[str]) -> int:
    if len(argv) != 2:
        print(__doc__, file=sys.stderr)
        return 2
    capture = Path(argv[1])
    summary = analyze(capture)
    (capture / "summary.json").write_text(json.dumps(summary, indent=2) + "\n")
    sys.stdout.write(render(summary))
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv))
