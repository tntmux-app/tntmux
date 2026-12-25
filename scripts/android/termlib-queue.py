#!/usr/bin/env python3
"""Run the termlib import, rebase and export commands with the shared patch tools."""

import os
from pathlib import Path
import sys

if __name__ == "__main__":
    tool = Path(__file__).resolve().parents[1] / "ci/termlib_queue.py"
    os.execv(sys.executable, [sys.executable, str(tool), *sys.argv[1:]])
