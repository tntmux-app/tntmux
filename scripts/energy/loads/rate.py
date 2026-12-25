#!/usr/bin/env python3
"""Numbered lines at a fixed byte rate, for floods the link can carry.

Usage: rate.py BYTES_PER_SECOND [SECONDS]

It writes at least one line per 20 ms tick, and catches up after a stall.
"""

import sys
import time


def main() -> None:
    if len(sys.argv) not in (2, 3):
        sys.exit(__doc__)
    rate = int(sys.argv[1])
    seconds = float(sys.argv[2]) if len(sys.argv) > 2 else float("inf")
    tick = 0.02
    per_tick = max(1, int(rate * tick))
    number = 0
    ticks = 0
    start = time.monotonic()
    while time.monotonic() - start < seconds:
        chunk = []
        size = 0
        while size < per_tick:
            number += 1
            line = f"{number}\n"
            chunk.append(line)
            size += len(line)
        sys.stdout.write("".join(chunk))
        sys.stdout.flush()
        ticks += 1
        time.sleep(max(0.0, start + ticks * tick - time.monotonic()))


if __name__ == "__main__":
    main()
