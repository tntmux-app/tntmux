#!/usr/bin/env python3
"""Persistent local build state, independent of checkout cleanup.

Cargo/Gradle own invalidation. This module selects storage, not cache keys for
source outputs. Explicit developer overrides are preserved.
"""

import argparse
import hashlib
import json
import os
from pathlib import Path

from measure import write_json

ROOT = Path(__file__).resolve().parents[2]


def root_path():
    return Path(
        os.environ.get(
            "TNTMUX_BUILD_CACHE",
            str(
                Path(
                    os.environ.get(
                        "XDG_CACHE_HOME", str(Path.home() / ".cache")
                    )
                )
                / "tntmux/build-v1"
            ),
        )
    ).resolve()


def ci_gradle_user_home():
    # The runner's Gradle home: it runs one job at a time, so the daemons there are that job's.
    return root_path() / "ci" / "gradle"


def gradle_project_cache():
    # A stable cache per checkout survives Actions cleaning, without sharing
    # absolute-path task graphs/output locks between developer and runner trees.
    # The host lane and the lint run write the same outputs, so they share its execution history.
    checkout = hashlib.sha256(str(ROOT).encode()).hexdigest()[:16]
    return root_path() / "gradle-projects" / checkout


def configure(directory=None):
    root = root_path()
    actions = os.environ.get("GITHUB_ACTIONS") == "true"
    hosted = os.environ.get("RUNNER_ENVIRONMENT") == "github-hosted"
    mutable = root / "ci" if actions else root
    defaults = {"TNTMUX_JVM_CACHE": root / "downloads/jvm"}
    if actions:
        # Interactive Gradle --stop/cache maintenance must not touch CI JVMs
        # or output locks. The runner is single-job; reuse its private state.
        defaults["GRADLE_USER_HOME"] = ci_gradle_user_home()
        if not hosted:
            # A self-hosted runner reuses checkouts across jobs, and a lab
            # workflow checks out into a named child of the runner workspace.
            # Keep its Cargo artifacts separate from other source roots. Cargo
            # can otherwise reuse a newer artifact for an older file in another
            # checkout. Hosted runners start clean and keep Cargo in the
            # checkout's own target/ so Gradle caches Rust outputs.
            workspace = os.environ.get("GITHUB_WORKSPACE")
            cargo = "cargo"
            if workspace and ROOT.parent == Path(workspace).resolve():
                cargo = f"cargo-{ROOT.name}"
            defaults["CARGO_TARGET_DIR"] = mutable / cargo
    for key, value in defaults.items():
        os.environ.setdefault(key, str(value))
    receipt = {
        "schema_version": 1,
        "storage": {key: os.environ[key] for key in defaults},
        "gradle_user_home": os.environ.get(
            "GRADLE_USER_HOME", str(Path.home() / ".gradle")
        ),
        "gradle_project_cache": str(gradle_project_cache()),
        "isolation": {
            "context": "github-actions" if actions else "interactive",
            "mutable_default_root": str(mutable),
            "explicit_overrides_preserved": True,
            "shared_downloads": "pinned, integrity-verified tool distributions",
        },
        "invalidation": "Cargo fingerprints and Gradle task inputs, including test and lint inputs",
    }
    if directory:
        write_json(directory / "build-cache.json", receipt)
    return receipt


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--github-env", action="store_true")
    parser.add_argument(
        "--print-project-cache",
        action="store_true",
        help="print this checkout's Gradle project cache directory, which its CI builds share",
    )
    args = parser.parse_args()
    if args.print_project_cache:
        print(gradle_project_cache())
        return
    directory = os.environ.get("TNTMUX_CI_RUN_DIR")
    receipt = configure(Path(directory) if directory else None)
    if args.github_env:
        with open(os.environ["GITHUB_ENV"], "a") as stream:
            for key, value in receipt["storage"].items():
                stream.write(f"{key}={value}\n")
    print(json.dumps(receipt, indent=2))


if __name__ == "__main__":
    main()
