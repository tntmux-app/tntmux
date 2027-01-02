#!/usr/bin/env python3
"""Unit tests for scripts/macos/upload-sentry-symbols.py."""

import importlib.util
from pathlib import Path
import stat
import tempfile
import unittest
import zipfile

SCRIPT = Path(__file__).resolve().with_name("upload-sentry-symbols.py")
SPEC = importlib.util.spec_from_file_location(
    "macos_upload_sentry_symbols", SCRIPT
)
MOD = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(MOD)


class UploadMacosSentrySymbolsTests(unittest.TestCase):
    def test_resolve_slug_defaults_and_overrides(self):
        self.assertEqual(
            MOD.resolve_slug(None, "SENTRY_ORG", "--org", "tntmux", env={}),
            "tntmux",
        )
        self.assertEqual(
            MOD.resolve_slug(
                None,
                "SENTRY_PROJECT",
                "--project",
                "tntmux",
                env={"SENTRY_PROJECT": "custom-proj"},
            ),
            "custom-proj",
        )
        self.assertEqual(
            MOD.resolve_slug(
                "flag-org",
                "SENTRY_ORG",
                "--org",
                "tntmux",
                env={"SENTRY_ORG": "env-org"},
            ),
            "flag-org",
        )

    def test_validate_dsym_directory_accepts_macho_and_rejects_bad_magic_and_symlinks(
        self,
    ):
        with tempfile.TemporaryDirectory() as tmp:
            dsym = Path(tmp) / "TNTmux.app.dSYM"
            dwarf = dsym / "Contents" / "Resources" / "DWARF"
            dwarf.mkdir(parents=True)
            binary = dwarf / "TNTmux"
            binary.write_bytes(b"\xcf\xfa\xed\xfe" + b"\x00" * 32)
            self.assertEqual(MOD.validate_dsym_directory(dsym), ("TNTmux",))

            # Reject symlinks inside DWARF/.
            link = dwarf / "link"
            link.symlink_to(binary)
            with self.assertRaises(SystemExit):
                MOD.validate_dsym_directory(dsym)
            link.unlink()

            # Reject non-Mach-O files.
            binary.write_bytes(b"NOTMACHO")
            with self.assertRaises(SystemExit):
                MOD.validate_dsym_directory(dsym)

    def test_validate_dsym_zip_valid_appledouble_ignored_and_unsafe_cases(self):
        with tempfile.TemporaryDirectory() as tmp:
            good_zip = Path(tmp) / "good-dsym.zip"
            with zipfile.ZipFile(good_zip, "w") as zf:
                zf.writestr(
                    "TNTmux.app.dSYM/Contents/Info.plist",
                    b"<plist/>",
                )
                zf.writestr(
                    "TNTmux.app.dSYM/Contents/Resources/DWARF/TNTmux",
                    b"\xcf\xfa\xed\xfe" + b"\x00" * 64,
                )
                # AppleDouble metadata entry (as emitted by Finder/ditto) must be ignored.
                zf.writestr(
                    "__MACOSX/TNTmux.app.dSYM/Contents/Resources/DWARF/._TNTmux",
                    b"\x00\x05\x16\x07" + b"\x00" * 32,
                )
            validated = MOD.validate_dsym_zip(good_zip)
            self.assertEqual(
                validated, ("TNTmux.app.dSYM/Contents/Resources/DWARF/TNTmux",)
            )

            # Reject path traversal.
            traversal_zip = Path(tmp) / "traversal.zip"
            with zipfile.ZipFile(traversal_zip, "w") as zf:
                zf.writestr(
                    "../TNTmux.app.dSYM/Contents/Resources/DWARF/TNTmux",
                    b"\xcf\xfa\xed\xfe" + b"\x00" * 16,
                )
            with self.assertRaises(SystemExit):
                MOD.validate_dsym_zip(traversal_zip)

            # Reject symlink entries.
            symlink_zip = Path(tmp) / "symlink.zip"
            with zipfile.ZipFile(symlink_zip, "w") as zf:
                info = zipfile.ZipInfo(
                    "TNTmux.app.dSYM/Contents/Resources/DWARF/TNTmux"
                )
                info.external_attr = (stat.S_IFLNK | 0o777) << 16
                zf.writestr(info, "/etc/passwd")
            with self.assertRaises(SystemExit):
                MOD.validate_dsym_zip(symlink_zip)

            # Reject non-Mach-O DWARF payload.
            bad_magic_zip = Path(tmp) / "bad-magic.zip"
            with zipfile.ZipFile(bad_magic_zip, "w") as zf:
                zf.writestr(
                    "TNTmux.app.dSYM/Contents/Resources/DWARF/TNTmux",
                    b"\x7fELF" + b"\x00" * 16,
                )
            with self.assertRaises(SystemExit):
                MOD.validate_dsym_zip(bad_magic_zip)


if __name__ == "__main__":
    unittest.main()
