#!/usr/bin/env python3
"""Local CI accounting. No command arguments, arbitrary environment or output saved."""

import argparse
import datetime as dt
import json
import math
import os
from pathlib import Path
import platform
import re
import resource
import shutil
import signal
import statistics
import subprocess
import sys
import threading
import time
import uuid

VERSION = 1
IDENTIFIER = re.compile(r"[a-zA-Z0-9_.-]+\Z")


def utc():
    return dt.datetime.now(dt.timezone.utc).isoformat()


def write_json(path, value):
    path = Path(path)
    temporary = path.with_name(path.name + "." + uuid.uuid4().hex + ".tmp")
    with temporary.open("x") as stream:
        os.chmod(temporary, 0o600)
        json.dump(value, stream, indent=2, sort_keys=True)
        stream.write("\n")
    temporary.replace(path)


def git(*args):
    return subprocess.check_output(["git", *args], text=True).strip()


def state_root():
    return (
        Path(
            os.environ.get("XDG_STATE_HOME", str(Path.home() / ".local/state"))
        )
        / "tntmux/ci-metrics"
    )


def prune(root, now=None, cap=1024**3):
    """Only delete run directories this script marked, and only those that have UUID names and aren't symlinks."""
    now = time.time() if now is None else now
    runs = []
    for directory in root.iterdir():
        if (
            directory.is_symlink()
            or not directory.is_dir()
            or not re.fullmatch(r"run-[0-9a-f]{32}", directory.name)
        ):
            continue
        marker = directory / "run.json"
        if not marker.is_file() or marker.is_symlink():
            continue
        age = now - marker.stat().st_mtime
        # A concurrent run can still be writing. Never evict it for the cap.
        if not (directory / "summary.json").exists() and age < 90 * 86400:
            continue
        if age > 90 * 86400:
            shutil.rmtree(directory)
            continue
        if age > 30 * 86400:
            for name in ("phases", "coverage", "gradle-profile"):
                detail = directory / name
                if detail.is_dir() and not detail.is_symlink():
                    shutil.rmtree(detail)
        size = sum(
            p.stat().st_size
            for p in directory.rglob("*")
            if p.is_file() and not p.is_symlink()
        )
        runs.append((marker.stat().st_mtime, size, directory))
    total = sum(size for _, size, _ in runs)
    for _, size, directory in sorted(runs):
        if total <= cap:
            break
        print(
            "CI metrics: storage cap pruned an old owned run", file=sys.stderr
        )
        shutil.rmtree(directory)
        total -= size


def load_inventory(inventory, job=None):
    """The phases a run must execute: an inventory's whole list, or one job's share of it. A workflow split
    into jobs (acceptance.yml) measures each job as a run of its own, so the jobs must split the
    phases exactly: a phase in no job, or in two, would never be required, or always be missing."""
    expected = (
        json.loads(Path(inventory).read_text()) if inventory else {"phases": []}
    )
    jobs = expected.get("jobs")
    if jobs is not None:
        listed = [phase for phases in jobs.values() for phase in phases]
        if sorted(listed) != sorted(expected["phases"]) or len(
            set(listed)
        ) != len(listed):
            raise ValueError(
                "the inventory's jobs must split its phases exactly, each phase in one job"
            )
    if job is None:
        return expected
    if not jobs or job not in jobs:
        raise ValueError("the inventory has no job " + repr(job))
    return {
        "schema_version": expected.get("schema_version"),
        "job": job,
        "phases": jobs[job],
    }


def initialize(inventory, job=None):
    expected = load_inventory(inventory, job)
    root = state_root()
    root.mkdir(parents=True, exist_ok=True, mode=0o700)
    prune(root)
    directory = root / ("run-" + uuid.uuid4().hex)
    directory.mkdir(mode=0o700)
    (directory / "phases").mkdir(mode=0o700)
    write_json(
        directory / "run.json",
        {
            "schema_version": VERSION,
            "started_utc": utc(),
            "started_monotonic_ns": time.monotonic_ns(),
            "source_commit": git("rev-parse", "HEAD"),
            "source_tree": git("rev-parse", "HEAD^{tree}"),
            "dirty": bool(git("status", "--porcelain")),
            "inventory": expected,
            "queue_seconds": None,
            "admission_seconds": None,
            "limits": {
                key: os.environ.get(key)
                for key in ("CARGO_BUILD_JOBS", "TNTMUX_CI_WORKERS")
            },
            "machine": machine_context(),
        },
    )
    return directory


def machine_context():
    result = {
        "architecture": platform.machine(),
        "kernel": platform.release(),
        "logical_cpus": os.cpu_count(),
        "cgroup_limits": {},
        "clock_ticks_per_second": os.sysconf("SC_CLK_TCK"),
        "page_bytes": os.sysconf("SC_PAGE_SIZE"),
    }
    try:
        relative = next(
            line[3:]
            for line in Path("/proc/self/cgroup").read_text().splitlines()
            if line.startswith("0::")
        )
        directory = Path("/sys/fs/cgroup") / relative.lstrip("/")
        for name in (
            "cpu.max",
            "cpuset.cpus.effective",
            "memory.max",
            "memory.high",
        ):
            result["cgroup_limits"][name] = (
                (directory / name).read_text().strip()
            )
    except (OSError, StopIteration):
        result["cgroup_limits_unavailable"] = True
    return result


def host_sample():
    result = {
        "monotonic_ns": time.monotonic_ns(),
        "scope": "host-not-owned-processes",
    }
    try:
        cpu = Path("/proc/stat").read_text().splitlines()[0].split()[1:]
        result["cpu_ticks"] = [int(x) for x in cpu[:8]]
        vm = dict(
            line.split()
            for line in Path("/proc/vmstat").read_text().splitlines()
        )
        result["swap_pages"] = {
            name: int(vm[name]) for name in ("pswpin", "pswpout")
        }
        memory = dict(
            line.split(":", 1)
            for line in Path("/proc/meminfo").read_text().splitlines()
        )
        result["memory_kib"] = {
            name: int(memory[name].split()[0])
            for name in ("MemTotal", "MemAvailable", "SwapTotal", "SwapFree")
        }
        result["pressure"] = {
            name: Path("/proc/pressure", name).read_text().strip()
            for name in ("cpu", "memory", "io")
        }
        result["unavailable"] = None
    except (OSError, ValueError, KeyError):
        result["unavailable"] = "host counters unavailable"
    return result


def missing_environment(requires):
    return [
        key
        for key in requires
        if not os.environ.get(key)
        or (key == "TNTMUX_DOCKER_HARNESS" and os.environ[key] != "1")
    ]


def run_phase(
    directory, phase_id, command, requires=(), kind="work", cache="unknown"
):
    if not IDENTIFIER.fullmatch(phase_id) or not command:
        raise ValueError("phase requires a safe stable ID and a command")
    directory = Path(directory)
    invocation = uuid.uuid4().hex
    path = directory / "phases" / (invocation + ".json")
    started = time.monotonic_ns()
    record = {
        "schema_version": VERSION,
        "id": phase_id,
        "invocation": invocation,
        "parent": os.environ.get("TNTMUX_CI_PARENT"),
        "kind": kind,
        "started_utc": utc(),
        "started_monotonic_ns": started,
        "status": "running",
        "duration_seconds": None,
        "exit_code": None,
        "cache": {
            "state": cache,
            "reason": "not measured"
            if cache == "unknown"
            else "caller evidence",
        },
        "test_counts": None,
        "test_counts_reason": "no case-level collector for this command",
        "retry_count": 0,
        "retry_scope": "wrapper only; subprocess retries unknown",
        "affinity_cpus": (
            sorted(os.sched_getaffinity(0))
            if hasattr(os, "sched_getaffinity")
            else list(
                range(
                    min(
                        os.cpu_count() or 1,
                        max(
                            1,
                            int(
                                os.environ.get("TNTMUX_CI_WORKERS")
                                or (os.cpu_count() or 1)
                            ),
                        ),
                    )
                )
            )
        ),
        "required_environment": list(requires),
        "host_samples": [],
        "resources": None,
    }
    write_json(path, record)
    missing = missing_environment(requires)
    if missing:
        record.update(
            status="precondition_failed",
            exit_code=125,
            duration_seconds=0,
            error="missing required environment: " + ", ".join(missing),
        )
        write_json(path, record)
        print(record["error"], file=sys.stderr)
        return 125
    samples = [host_sample()]
    stop = threading.Event()

    def sample():
        while not stop.wait(1):
            samples.append(host_sample())

    sampler = threading.Thread(target=sample, daemon=True)
    sampler.start()
    before = resource.getrusage(resource.RUSAGE_CHILDREN)
    child = None
    received = []
    pending = []
    handlers = {}
    shared_group = (
        record["parent"] is None
        and os.environ.get("TNTMUX_CI_PHASE_GROUP") == "1"
        and os.getpgrp() == os.getpid()
    )

    def deliver(signum):
        try:
            if record["parent"] is None:
                os.killpg(os.getpgrp() if shared_group else child.pid, signum)
            else:
                child.send_signal(signum)
        except ProcessLookupError:
            pass

    def forward(signum, _frame):
        # Each signal once: a cancelled CI step gets SIGINT, then SIGTERM if
        # the phase is still running; the first one sets the exit code.
        if signum in received:
            return
        received.append(signum)
        if child is None:
            pending.append(signum)
        else:
            deliver(signum)

    for sig in (signal.SIGINT, signal.SIGTERM, signal.SIGHUP):
        handlers[sig] = signal.signal(sig, forward)
    env = dict(
        os.environ,
        TNTMUX_CI_RUN_DIR=str(directory),
        TNTMUX_CI_PARENT=invocation,
    )
    env.pop("TNTMUX_CI_PHASE_GROUP", None)
    try:
        # One owned group per top-level phase. Nested commands stay in that
        # group so cancellation cannot strand a nested sleep/build in a new
        # session. Only the top-level wrapper signals the whole group.
        child = subprocess.Popen(
            command,
            env=env,
            start_new_session=record["parent"] is None and not shared_group,
        )
        for signum in pending:
            deliver(signum)
        code = child.wait()
        code = 128 - code if code < 0 else code
        if received:
            code = 128 + received[0]
        record["status"] = (
            "interrupted" if received else ("passed" if code == 0 else "failed")
        )
    except OSError:
        code = 125
        record.update(
            status="launch_failed", error="command could not be launched"
        )
    finally:
        stop.set()
        sampler.join()
        for sig, handler in handlers.items():
            signal.signal(sig, handler)
    after = resource.getrusage(resource.RUSAGE_CHILDREN)
    samples.append(host_sample())
    record.update(
        exit_code=code,
        duration_seconds=(time.monotonic_ns() - started) / 1e9,
        completed_utc=utc(),
        host_samples=samples,
        resources={
            "user_seconds": after.ru_utime - before.ru_utime,
            "system_seconds": after.ru_stime - before.ru_stime,
            "max_child_rss_kib": after.ru_maxrss,
            "minor_faults": after.ru_minflt - before.ru_minflt,
            "major_faults": after.ru_majflt - before.ru_majflt,
            "voluntary_switches": after.ru_nvcsw - before.ru_nvcsw,
            "involuntary_switches": after.ru_nivcsw - before.ru_nivcsw,
            "scope": "waited children; RSS is maximum child, not simultaneous tree sum",
            "gaps": [
                "persistent daemons",
                "Docker daemon/container ownership",
                "IO bytes",
            ],
        },
    )
    write_json(path, record)
    return code


def summarize(directory):
    directory = Path(directory)
    run = json.loads((directory / "run.json").read_text())
    phases = [
        json.loads(path.read_text())
        for path in (directory / "phases").glob("*.json")
    ]
    errors = []
    if not phases:
        errors.append("no executed phases")
    for phase in phases:
        if (
            phase.get("schema_version") != VERSION
            or phase.get("status") != "passed"
        ):
            errors.append(
                "incomplete/failed phase: " + phase.get("id", "unknown")
            )
        duration = phase.get("duration_seconds")
        if (
            type(duration) not in (int, float)
            or not math.isfinite(duration)
            or duration < 0
        ):
            errors.append("missing/invalid duration: " + phase["id"])
        if phase.get("parent") and not any(
            p["invocation"] == phase["parent"] for p in phases
        ):
            errors.append("missing parent: " + phase["id"])
    top = [phase for phase in phases if phase["parent"] is None]
    for expected in run["inventory"]["phases"]:
        if sum(p["id"] == expected for p in top) != 1:
            errors.append("missing/duplicate required phase: " + expected)

    def duration(phase):
        value = phase.get("duration_seconds")
        return (
            value
            if type(value) in (float, int)
            and math.isfinite(value)
            and value >= 0
            else 0
        )

    total = sum(duration(p) for p in top)
    intervals = sorted(
        (
            p["started_monotonic_ns"] / 1e9,
            p["started_monotonic_ns"] / 1e9 + duration(p),
        )
        for p in top
    )
    active = 0
    end = 0
    for start, finish in intervals:
        active += max(0, finish - max(start, end))
        end = max(end, finish)
    span = (time.monotonic_ns() - run["started_monotonic_ns"]) / 1e9
    receipts = {
        kind: [
            json.loads(p.read_text()) for p in directory.glob(kind + "-*.json")
        ]
        for kind in ("cargo", "gradle")
    }
    for kind, entries in receipts.items():
        if any(not entry.get("complete") for entry in entries):
            errors.append("incomplete build receipt: " + kind)
    reuse = {
        "cargo_artifact_messages": {
            "fresh": sum(r["fresh_artifacts"] for r in receipts["cargo"]),
            "rebuilt": sum(r["rebuilt_artifacts"] for r in receipts["cargo"]),
        },
        "gradle_tasks": {},
    }
    for receipt in receipts["gradle"]:
        for outcome, count in receipt["outcomes"].items():
            reuse["gradle_tasks"][outcome] = (
                reuse["gradle_tasks"].get(outcome, 0) + count
            )
    summary = {
        "schema_version": VERSION,
        "source_commit": run["source_commit"],
        "complete": not errors,
        "errors": errors,
        "phase_count": len(phases),
        "top_level_seconds": total,
        "observed_span_seconds": span,
        "active_top_level_seconds": active,
        "top_level_overlap_seconds": max(0, total - active),
        "unattributed_gap_seconds": max(0, span - active),
        "queue_seconds": run["queue_seconds"],
        "admission_seconds": run["admission_seconds"],
        "build_reuse": reuse,
        "allocation": run.get("allocation"),
        "host_allocation": run.get("host_allocation"),
        "gradle_configuration_cache": [
            receipt.get("configuration_cache", {}).get("state", "unknown")
            for receipt in receipts["gradle"]
        ],
    }
    write_json(directory / "summary.json", summary)
    lines = [
        "## CI measurements",
        "",
        f"Complete: {not errors}; phases: {len(phases)}.",
        "",
        "Top-level command sum: %.3fs; interval union: %.3fs; overlap: %.3fs; uninstrumented gaps: %.3fs."
        % (total, active, max(0, total - active), max(0, span - active)),
        "Nested phases are included in their parents, not added to totals.",
        "",
        "| Phase | Seconds | Result |",
        "| --- | ---: | --- |",
    ]
    for phase in sorted(top, key=duration, reverse=True):
        lines.append(
            "| %s | %.3f | %s |"
            % (phase["id"], duration(phase), phase["status"])
        )
    if any(receipts.values()):
        lines.extend(
            [
                "",
                "Build reuse: " + json.dumps(reuse),
                "Cargo counts are artifact messages across builds, not unique crates. "
                "Gradle outcomes count tasks rather than cacheable bytes or avoided CPU.",
            ]
        )
    if run.get("allocation"):
        lines.extend(
            ["", "Inherited CPU allocation: " + json.dumps(run["allocation"])]
        )
    if run.get("host_allocation"):
        lines.extend(
            [
                "",
                "Host-substep allocation only (not the full enclosing acceptance run): "
                + json.dumps(run["host_allocation"]),
            ]
        )
    if summary["gradle_configuration_cache"]:
        lines.extend(
            [
                "",
                "Gradle configuration cache by invocation: "
                + ", ".join(summary["gradle_configuration_cache"]),
            ]
        )
    lines.extend(
        [
            "",
            "Case counts and cache state are unknown unless explicitly collected.",
            "Host pressure is not process attribution. Timing is report-only; no load correction or timing gate.",
        ]
    )
    # The coverage gate's summary (scripts/ci/coverage_gate.py): the patch, the totals, and the critical modules.
    gate = directory / "coverage/gate.md"
    if gate.is_file():
        lines.extend(["", gate.read_text().rstrip()])
    faults = directory / "paste-faults.json"
    if faults.is_file():
        receipt = json.loads(faults.read_text())
        lines.extend(
            [
                "",
                "Designated paste faults: "
                + str(len(receipt["killed"]))
                + "/"
                + str(len(receipt["designated"]))
                + "; healthy control: "
                + str(receipt["original_passed"])
                + "; execution fresh: "
                + str(receipt["execution_fresh"])
                + "; compiled inputs: "
                + receipt["compiled_inputs_cache"]
                + ". Not a general mutation score.",
            ]
        )
    lines.extend("- " + error for error in errors)
    rendered = "\n".join(lines) + "\n"
    (directory / "summary.md").write_text(rendered)
    print(rendered)
    if os.environ.get("GITHUB_STEP_SUMMARY"):
        with open(os.environ["GITHUB_STEP_SUMMARY"], "a") as stream:
            stream.write(rendered)
    return int(bool(errors))


def benchmark(directory, iterations=50_000_000, pairs=3):
    """Bounded, single-core synthetic overhead sample; never a timing gate."""
    rows = []
    workload = [
        sys.executable,
        "-c",
        f"assert sum(i*i for i in range({iterations})) > 0",
    ]
    for pair in range(pairs):
        row = {}
        for wrapped in (False, True) if pair % 2 == 0 else (True, False):
            command = (
                (
                    [
                        sys.executable,
                        __file__,
                        "run",
                        "overhead-" + str(pair),
                        "--",
                    ]
                    + workload
                )
                if wrapped
                else workload
            )
            usage = resource.getrusage(resource.RUSAGE_CHILDREN)
            start = time.monotonic_ns()
            subprocess.run(
                command,
                env=dict(os.environ, TNTMUX_CI_RUN_DIR=str(directory)),
                check=True,
            )
            after = resource.getrusage(resource.RUSAGE_CHILDREN)
            row["wrapped" if wrapped else "bare"] = {
                "wall_seconds": (time.monotonic_ns() - start) / 1e9,
                "cpu_seconds": after.ru_utime
                + after.ru_stime
                - usage.ru_utime
                - usage.ru_stime,
            }
        rows.append(row)
    cpu = statistics.median(
        r["wrapped"]["cpu_seconds"] - r["bare"]["cpu_seconds"] for r in rows
    )
    bare = statistics.median(r["bare"]["cpu_seconds"] for r in rows)
    result = {
        "schema_version": VERSION,
        "pairs": rows,
        "iterations": iterations,
        "median_added_cpu_seconds": cpu,
        "median_cpu_overhead_percent": 100 * cpu / bare,
        "qualification": "synthetic report only; not a production overhead or performance pass",
    }
    write_json(Path(directory) / "overhead.json", result)
    print(json.dumps(result, indent=2))


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    sub = parser.add_subparsers(dest="action", required=True)
    init = sub.add_parser("init")
    init.add_argument("--inventory")
    init.add_argument(
        "--job",
        help="measure only this job's phases (the inventory's \"jobs\")",
    )
    run = sub.add_parser("run")
    run.add_argument("id")
    run.add_argument("--require-env", action="append", default=[])
    run.add_argument(
        "--kind",
        choices=("work", "test", "required-hold", "setup", "teardown"),
        default="work",
    )
    run.add_argument("command", nargs=argparse.REMAINDER)
    summary = sub.add_parser("summarize")
    summary.add_argument(
        "directory", nargs="?", default=os.environ.get("TNTMUX_CI_RUN_DIR")
    )
    overhead = sub.add_parser("benchmark")
    overhead.add_argument("directory")
    overhead.add_argument("--iterations", type=int, default=50_000_000)
    overhead.add_argument("--pairs", type=int, default=3)
    args = parser.parse_args()
    if args.action == "init":
        if args.job and not args.inventory:
            parser.error("--job needs --inventory")
        directory = initialize(args.inventory, args.job)
        print(directory)
        if os.environ.get("GITHUB_ENV"):
            with open(os.environ["GITHUB_ENV"], "a") as stream:
                stream.write("TNTMUX_CI_RUN_DIR=" + str(directory) + "\n")
        return 0
    if args.action == "summarize":
        return summarize(args.directory)
    if args.action == "benchmark":
        benchmark(args.directory, args.iterations, args.pairs)
        return 0
    command = args.command[1:] if args.command[:1] == ["--"] else args.command
    directory = os.environ.get("TNTMUX_CI_RUN_DIR")
    if not directory:
        missing = missing_environment(args.require_env)
        if missing:
            print(
                "missing required environment: " + ", ".join(missing),
                file=sys.stderr,
            )
            return 125
        if not command or not IDENTIFIER.fullmatch(args.id):
            raise ValueError("phase requires a safe stable ID and a command")
        os.execvp(command[0], command)
    return run_phase(directory, args.id, command, args.require_env, args.kind)


if __name__ == "__main__":
    try:
        sys.exit(main())
    except (ValueError, OSError, KeyError) as error:
        print(
            "CI measurement infrastructure error: " + str(error),
            file=sys.stderr,
        )
        sys.exit(125)
