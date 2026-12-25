#!/usr/bin/env python3
"""Refresh generated artifacts on a Renovate update branch."""

import argparse
from datetime import datetime, timedelta, timezone
from pathlib import Path
import subprocess
import sys

import dependency_audit as audit
import third_party_notices as notices


ROOT = Path(__file__).resolve().parents[2]
FIXTURES = "android/build-logic/src/test/fixtures"


def gradle(project, *args):
    subprocess.run(
        [
            str(ROOT / "android/gradlew"),
            "-p",
            project,
            "--no-parallel",
            "--max-workers=1",
            "--console=plain",
            "--write-locks",
            "--write-verification-metadata",
            "sha256",
            *args,
        ],
        cwd=ROOT,
        check=True,
        timeout=300,
    )


def refresh_gradle():
    gradle(".", ":help")
    for fixture in (
        "binding-consumers",
        "dependency-analysis",
        "jvm-robolectric",
    ):
        gradle(f"{FIXTURES}/{fixture}", ":help")
    # Gradle refreshes the included build-logic locks through its consumers.
    gradle("android", ":app:resolveHostTestDependencies")
    # The coverage pass keeps the app's coverageRuntimeClasspath agent locked.
    gradle(
        "android", "-PtntmuxCoverage=true", ":app:resolveHostTestDependencies"
    )


def recent_audit_rows(previous, updated, now):
    """List newly selected versions that are still cooling off."""
    cutoff = now - timedelta(days=3)
    old_keys = {audit.key(row) for row in previous}
    return [
        f"{audit.describe(audit.key(row))} published {row['published_utc']}"
        for row in updated
        if audit.key(row) not in old_keys
        and datetime.fromisoformat(row["published_utc"]) > cutoff
    ]


def restore_file(path, original):
    if original is None:
        path.unlink(missing_ok=True)
    else:
        path.write_bytes(original)


def refresh_audit_and_notices(root=ROOT, now=None):
    if audit.check(root):
        audit_path = root / audit.AUDIT
        original = audit_path.read_bytes() if audit_path.is_file() else None
        _, previous = audit.read(root)
        audit.generate(root)
        _, updated = audit.read(root)
        # Cargo 1.99 can select young transitives even when Renovate holds young
        # direct updates. The audit fetches the dates and verifies the checksums.
        recent = recent_audit_rows(
            previous, updated, now or datetime.now(timezone.utc)
        )
        if recent:
            restore_file(audit_path, original)
            raise SystemExit(
                "Dependency versions still cooling off:\n" + "\n".join(recent)
            )
        problems = audit.check(root)
        if problems:
            restore_file(audit_path, original)
            raise SystemExit("\n".join(problems))
    if notices.check(root):
        notices.generate(root)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("ecosystem", choices=("cargo", "actions", "gradle"))
    args = parser.parse_args()
    if args.ecosystem == "actions":
        writer = ROOT / "scripts/ci/test_export_copies.py"
        if writer.is_file():
            subprocess.run(
                [sys.executable, str(writer), "--write-workflow-hashes"],
                cwd=ROOT,
                check=True,
                timeout=30,
            )
    else:
        if args.ecosystem == "gradle":
            refresh_gradle()
        refresh_audit_and_notices()


if __name__ == "__main__":
    main()
