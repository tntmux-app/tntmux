"""Unprivileged, inherited feedback CPU allocation (not a load correction)."""

from contextlib import contextmanager
import os

# At most six CPUs: the host lane's tests and its lint analysis run in one Gradle run, both CPU-bound, and
# six finish sooner than four. A smaller machine gets all it has.
CEILING = 6


@contextmanager
def scope(ceiling=CEILING):
    before = os.sched_getaffinity(0)
    selected = set(sorted(before)[:ceiling])
    if not selected:
        raise ValueError("feedback has no allowed CPUs")
    keys = ("TNTMUX_CI_WORKERS", "CARGO_BUILD_JOBS")
    previous = {key: os.environ.get(key) for key in keys}
    workers = len(selected)
    cargo = min(workers, int(previous["CARGO_BUILD_JOBS"] or workers))
    if cargo < 1:
        raise ValueError("CARGO_BUILD_JOBS must be positive")
    try:
        # Enter before measurement threads/children. No parent, service, existing
        # daemon, or machine-wide affinity is changed.
        os.sched_setaffinity(0, selected)
        if os.sched_getaffinity(0) != selected:
            raise ValueError("feedback CPU allocation was not applied")
        os.environ.update(
            TNTMUX_CI_WORKERS=str(workers), CARGO_BUILD_JOBS=str(cargo)
        )
        yield {
            "schema_version": 1,
            "allowed_before": sorted(before),
            "cpus": sorted(selected),
            "ceiling": ceiling,
            "workers": workers,
            "cargo_workers": cargo,
            "scope": "inherited by newly created threads and descendants; existing daemons excluded",
            "load_qualified": False,
        }
    finally:
        os.sched_setaffinity(0, before)
        for key, value in previous.items():
            if value is None:
                os.environ.pop(key, None)
            else:
                os.environ[key] = value
