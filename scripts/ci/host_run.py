"""Enter PR CI's CPU allocation (allocation.py) for standalone host coverage."""

import argparse
import json
import os
from pathlib import Path
import allocation
import build_cache
import measure


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("command", nargs=argparse.REMAINDER)
    args = parser.parse_args()
    command = args.command[1:] if args.command[:1] == ["--"] else args.command
    if not command:
        parser.error("command required")
    with allocation.scope() as allocated:
        existing = os.environ.get("TNTMUX_CI_RUN_DIR")
        directory = Path(existing) if existing else measure.initialize(None)
        build_cache.configure(directory)
        os.environ["TNTMUX_CI_RUN_DIR"] = str(directory)
        run = json.loads((directory / "run.json").read_text())
        run["host_allocation" if existing else "allocation"] = allocated
        measure.write_json(directory / "run.json", run)
        code = measure.run_phase(directory, "host-coverage", command)
        if not existing:
            code = max(code, measure.summarize(directory))
        raise SystemExit(code)
