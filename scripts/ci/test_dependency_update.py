"""Checks for the updater's release-age rule."""

from datetime import datetime, timezone
from pathlib import Path
import tempfile
import unittest
from unittest import mock

import dependency_update
from dependency_update import recent_audit_rows


class DependencyUpdateTest(unittest.TestCase):
    def test_new_versions_have_cooled_off_for_at_least_three_days(self):
        previous = [
            {
                "ecosystem": "cargo",
                "package": "young",
                "version": "1.0",
                "published_utc": "2026-11-22T12:00:00Z",
            },
        ]
        updated = [
            *previous,
            {
                "ecosystem": "cargo",
                "package": "young",
                "version": "1.1",
                "published_utc": "2026-11-21T12:00:01Z",
            },
            {
                "ecosystem": "cargo",
                "package": "aged",
                "version": "1.0",
                "published_utc": "2026-11-21T12:00:00Z",
            },
        ]
        now = datetime(2026, 11, 24, 12, tzinfo=timezone.utc)
        self.assertEqual(
            ["cargo young 1.1 published 2026-11-21T12:00:01Z"],
            recent_audit_rows(previous, updated, now),
        )

    def test_cooling_off_rejection_restores_the_previous_audit_file(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            audit_path = root / dependency_update.audit.AUDIT
            audit_path.parent.mkdir(parents=True)
            original = (
                "ecosystem,package,version,published_utc\n"
                "cargo,young,1.0,2026-11-20T12:00:00Z\n"
            )
            audit_path.write_text(original, encoding="utf-8")

            previous_rows = [
                {
                    "ecosystem": "cargo",
                    "package": "young",
                    "version": "1.0",
                    "published_utc": "2026-11-20T12:00:00Z",
                }
            ]
            updated_rows = [
                {
                    "ecosystem": "cargo",
                    "package": "young",
                    "version": "1.1",
                    "published_utc": "2026-11-23T12:00:00Z",
                }
            ]

            def fake_generate(target_root):
                (target_root / dependency_update.audit.AUDIT).write_text(
                    "ecosystem,package,version,published_utc\n"
                    "cargo,young,1.1,2026-11-23T12:00:00Z\n",
                    encoding="utf-8",
                )

            now = datetime(2026, 11, 24, 12, tzinfo=timezone.utc)
            with (
                mock.patch.object(
                    dependency_update.audit,
                    "check",
                    return_value=["audit out of date"],
                ),
                mock.patch.object(
                    dependency_update.audit,
                    "read",
                    side_effect=[([], previous_rows), ([], updated_rows)],
                ),
                mock.patch.object(
                    dependency_update.audit,
                    "generate",
                    side_effect=fake_generate,
                ),
                mock.patch.object(
                    dependency_update.notices, "generate"
                ) as notices_generate,
            ):
                with self.assertRaisesRegex(
                    SystemExit, "Dependency versions still cooling off:"
                ):
                    dependency_update.refresh_audit_and_notices(
                        root=root, now=now
                    )
                notices_generate.assert_not_called()

            self.assertEqual(original, audit_path.read_text(encoding="utf-8"))
