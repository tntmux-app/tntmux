#!/usr/bin/env python3
"""Where a profiled host test run (scripts/dev/test.py --profile) spent its time.

Reads the run's Java Flight Recorder recording and prints:
- each 2 s wait for a compose root, by test line: `compose.runOnIdle`, `waitForIdle` and the
  finders wait that long for one before content is set or over a View screen, where there is
  none (ComposeHostTest.onMain runs on the UI thread without waiting for a root);
- the CPU samples by thread, the methods most often on the stack (inclusive, from the app,
  Compose, Robolectric, termlib and kotlinx) and those most often running (self). A share is of
  all the run's samples, about one per 10-20 ms of a running thread.
"""

import argparse
import collections
import os
import shutil
from pathlib import Path
import re
import subprocess

INTERESTING = (
    "com.tntmux.",
    "androidx.compose.",
    "org.robolectric.",
    "org.connectbot.",
    "kotlinx.coroutines.",
    "android.view.",
    "android.graphics.",
)


def samples(recording, java):
    """(thread, [frames, innermost first]) for each execution sample."""
    command = [
        str(java / "bin/jfr"),
        "print",
        "--events",
        "jdk.ExecutionSample",
        "--stack-depth",
        "96",
        str(recording),
    ]
    with subprocess.Popen(
        command, stdout=subprocess.PIPE, text=True
    ) as process:
        thread, frames, inside = None, [], False
        for line in process.stdout:
            text = line.strip()
            if text.startswith("sampledThread = "):
                thread = re.sub(
                    r" \(javaThreadId = \d+\)$",
                    "",
                    text[len("sampledThread = ") :],
                ).strip('"')
            elif text == "stackTrace = [":
                frames, inside = [], True
            elif inside and text == "]":
                inside = False
                yield thread, frames
            elif inside and text and text != "...":
                frames.append(text.split("(", 1)[0])
    if process.returncode:
        raise SystemExit(f"profile-report: jfr exited {process.returncode}")


def compose_root_waits(recording, java):
    """{(test class, test, line): seconds} of the main thread's waits for a compose root."""
    command = [
        str(java / "bin/jfr"),
        "print",
        "--events",
        "jdk.ThreadPark",
        "--stack-depth",
        "96",
        str(recording),
    ]
    waits = collections.Counter()
    text = subprocess.run(
        command, capture_output=True, text=True, check=True
    ).stdout
    for event in re.split(r"^jdk\.ThreadPark \{$", text, flags=re.M)[1:]:
        if "waitForComposeRoots" not in event:
            continue
        duration = re.search(r"duration = ([\d.]+) (ms|s)", event)
        caller = re.search(
            r"com\.tntmux\.(\w+)\.(\w+)\([^)]*\) line: (\d+)", event
        )
        seconds = (
            float(duration.group(1))
            / (1000 if duration.group(2) == "ms" else 1)
            if duration
            else 0.0
        )
        waits[caller.groups() if caller else ("?", "?", "?")] += seconds
    return waits


def main():
    parser = argparse.ArgumentParser(
        description=__doc__,
        formatter_class=argparse.RawDescriptionHelpFormatter,
    )
    parser.add_argument(
        "recording",
        type=Path,
        nargs="?",
        default=Path("android/app/build/test-profile.jfr"),
    )
    parser.add_argument("--top", type=int, default=30)
    args = parser.parse_args()
    # JAVA_HOME's JDK, or the one java on PATH belongs to.
    on_path = shutil.which("java")
    java = Path(
        os.environ.get("JAVA_HOME")
        or (Path(on_path).resolve().parents[1] if on_path else ".")
    )
    if not (java / "bin/jfr").is_file():
        raise SystemExit(
            f"profile-report: no jfr in {java}/bin (set JAVA_HOME to a JDK)"
        )
    if not args.recording.is_file():
        raise SystemExit(f"profile-report: no recording at {args.recording}")
    threads, inclusive, own = (
        collections.Counter(),
        collections.Counter(),
        collections.Counter(),
    )
    total = 0
    for thread, frames in samples(args.recording, java):
        total += 1
        threads[thread] += 1
        if frames:
            own[frames[0]] += 1
        for frame in set(frames):
            if frame.startswith(INTERESTING):
                inclusive[frame] += 1
    if not total:
        raise SystemExit("profile-report: no samples in " + str(args.recording))
    waits = compose_root_waits(args.recording, java)
    if waits:
        print(
            f"waits for a compose root: {sum(waits.values()):.1f} s (use onMain there, not runOnIdle)"
        )
        for (cls, test, line), seconds in waits.most_common():
            print(f"{seconds:5.1f} s  {cls}.kt:{line}  {test}")
        print()
    print(f"{total} samples")
    print("\nby thread")
    for thread, count in threads.most_common(8):
        print(f"{100 * count / total:5.1f}%  {thread}")
    print("\non the stack (inclusive)")
    for frame, count in inclusive.most_common(args.top):
        print(f"{100 * count / total:5.1f}%  {frame}")
    print("\nrunning (self)")
    for frame, count in own.most_common(args.top // 2):
        print(f"{100 * count / total:5.1f}%  {frame}")


if __name__ == "__main__":
    main()
