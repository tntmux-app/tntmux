"""Unit tests for `scripts/ci/prune_cargo_cache.py`."""

import ast
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest

import prune_cargo_cache

SCRIPT_PATH = Path(prune_cargo_cache.__file__).resolve()


class PruneCargoCacheTests(unittest.TestCase):
    def test_discovers_real_workspace_targets(self):
        targets = prune_cargo_cache.discover_workspace_targets(
            prune_cargo_cache.ROOT
        )
        self.assertEqual(
            frozenset(
                {
                    "tntmux-core",
                    "tntmux-ffi",
                    "tntmux-harness",
                    "tntmux-testkit",
                    "tntmux-vt",
                }
            ),
            targets.packages,
        )
        self.assertEqual(
            frozenset(
                {
                    "tntmux_core",
                    "tntmux_ffi",
                    "tntmux_harness",
                    "tntmux_testkit",
                    "tntmux_vt",
                }
            ),
            targets.libs,
        )
        self.assertIn("uniffi-bindgen", targets.bins)
        self.assertIn("transport_russh", targets.tests)
        self.assertIn("ffi_walking", targets.tests)
        self.assertIn("smoke", targets.tests)

    def test_fallback_toml_parser_matches_real_workspace_discovery(self):
        saved = prune_cargo_cache.tomllib
        try:
            prune_cargo_cache.tomllib = None
            targets = prune_cargo_cache.discover_workspace_targets(
                prune_cargo_cache.ROOT
            )
        finally:
            prune_cargo_cache.tomllib = saved
        self.assertEqual(
            prune_cargo_cache.discover_workspace_targets(
                prune_cargo_cache.ROOT
            ),
            targets,
        )

    def test_prunes_workspace_artifacts_and_preserves_third_party_and_build(
        self,
    ):
        targets = prune_cargo_cache.discover_workspace_targets(
            prune_cargo_cache.ROOT
        )
        with tempfile.TemporaryDirectory() as tmp:
            profile = Path(tmp) / "target/debug"
            # Incremental state (must be removed).
            inc = profile / "incremental/tntmux_core-1234"
            inc.mkdir(parents=True)
            (inc / "dep-graph.bin").write_bytes(b"inc" * 100)

            # build/ directory including aws-lc-sys static archive (must be preserved).
            aws_out = profile / "build/aws-lc-sys-1111222233334444/out"
            aws_out.mkdir(parents=True)
            aws_lib = aws_out / "libaws_lc_sys.a"
            aws_lib.write_bytes(b"archive")
            aws_header = aws_out / "include/openssl/ssl.h"
            aws_header.parent.mkdir(parents=True)
            aws_header.write_text("// header\n")

            # Lock dotfiles (must be preserved).
            cargo_lock = profile / ".cargo-lock"
            cargo_lock.write_text("")

            # .fingerprint entries: workspace vs third-party (including colliding uniffi_bindgen crate).
            fp = profile / ".fingerprint"
            ws_core_hash = "aaaa1111bbbb2222"
            ws_ffi_bin_hash = "cccc3333dddd4444"
            ws_test_hash = "eeee5555ffff6666"
            ws_smoke_hash = "7777888899990000"
            tp_tokio_hash = "1111222233334444"
            tp_uniffi_bindgen_hash = "5555666677778888"

            for dirname in (
                f"tntmux-core-{ws_core_hash}",
                f"tntmux-ffi-{ws_ffi_bin_hash}",
                f"tntmux-core-{ws_test_hash}",
                f"tntmux-harness-{ws_smoke_hash}",
                f"tokio-{tp_tokio_hash}",
                f"uniffi_bindgen-{tp_uniffi_bindgen_hash}",
            ):
                d = fp / dirname
                d.mkdir(parents=True)
                (d / "invoked.timestamp").write_text("ts")

            # deps/ entries.
            deps = profile / "deps"
            deps.mkdir(parents=True)
            removed_deps = [
                deps / f"libtntmux_core-{ws_core_hash}.rlib",
                deps / f"libtntmux_core-{ws_core_hash}.rmeta",
                deps / f"tntmux_core-{ws_core_hash}.d",
                deps / f"uniffi_bindgen-{ws_ffi_bin_hash}",
                deps / f"uniffi_bindgen-{ws_ffi_bin_hash}.d",
                deps / f"transport_russh-{ws_test_hash}",
                deps / f"transport_russh-{ws_test_hash}.d",
                deps / f"smoke-{ws_smoke_hash}",
                deps / f"smoke-{ws_smoke_hash}.d",
                # Unhashed workspace cdylib outputs in deps/.
                deps / "libtntmux_ffi.so",
                deps / "libtntmux_ffi.rlib",
                deps / "tntmux_ffi.d",
                # Orphan workspace test binary without a .fingerprint entry.
                deps / "ffi_walking-deadbeefcafebabe",
                deps / "ffi_walking-deadbeefcafebabe.d",
            ]
            kept_deps = [
                deps / f"libtokio-{tp_tokio_hash}.rlib",
                deps / f"libtokio-{tp_tokio_hash}.rmeta",
                deps / f"tokio-{tp_tokio_hash}.d",
                # Third-party crate whose stem collides with workspace bin `uniffi-bindgen`.
                deps / f"libuniffi_bindgen-{tp_uniffi_bindgen_hash}.rlib",
                deps / f"libuniffi_bindgen-{tp_uniffi_bindgen_hash}.rmeta",
                deps / f"uniffi_bindgen-{tp_uniffi_bindgen_hash}.d",
                # Orphan third-party library sharing stem with workspace bin.
                deps / "libuniffi_bindgen-0011223344556677.rlib",
            ]
            for path in removed_deps + kept_deps:
                path.write_bytes(b"artifact")

            # Top-level workspace outputs vs preserved files.
            removed_top = [
                profile / "libtntmux_core.rlib",
                profile / "libtntmux_core.d",
                profile / "libtntmux_ffi.so",
                profile / "libtntmux_ffi.rlib",
                profile / "libtntmux_ffi.d",
                profile / "uniffi-bindgen",
                profile / "uniffi-bindgen.d",
            ]
            for path in removed_top:
                path.write_bytes(b"top")

            report = prune_cargo_cache.prune_profile_dir(profile, targets)
            self.assertTrue(report.existed)
            self.assertGreater(report.removed_entries, 0)
            self.assertGreater(report.removed_bytes, 0)

            self.assertFalse((profile / "incremental").exists())
            self.assertTrue(aws_lib.is_file())
            self.assertTrue(aws_header.is_file())
            self.assertTrue(cargo_lock.is_file())

            for removed in removed_deps + removed_top:
                self.assertFalse(removed.exists(), f"should remove {removed}")
            for kept in kept_deps:
                self.assertTrue(kept.is_file(), f"should keep {kept}")

            self.assertFalse((fp / f"tntmux-core-{ws_core_hash}").exists())
            self.assertFalse((fp / f"tntmux-ffi-{ws_ffi_bin_hash}").exists())
            self.assertFalse((fp / f"tntmux-core-{ws_test_hash}").exists())
            self.assertFalse((fp / f"tntmux-harness-{ws_smoke_hash}").exists())
            self.assertTrue((fp / f"tokio-{tp_tokio_hash}").is_dir())
            self.assertTrue(
                (fp / f"uniffi_bindgen-{tp_uniffi_bindgen_hash}").is_dir()
            )

    def test_skips_nonexistent_profile_dir_gracefully(self):
        with tempfile.TemporaryDirectory() as tmp:
            missing = Path(tmp) / "does-not-exist"
            result = subprocess.run(
                [sys.executable, str(SCRIPT_PATH), str(missing)],
                capture_output=True,
                text=True,
                check=False,
                timeout=15,
            )
            self.assertEqual(0, result.returncode, result.stderr)
            self.assertIn("absent, skipped", result.stdout)

    def test_refuses_symlink_profile_dir_and_never_deletes_symlink_targets(
        self,
    ):
        targets = prune_cargo_cache.discover_workspace_targets(
            prune_cargo_cache.ROOT
        )
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            outside = root / "outside"
            outside.mkdir()
            sentinel = outside / "keep.txt"
            sentinel.write_text("precious")

            symlink_profile = root / "link-profile"
            symlink_profile.symlink_to(outside)
            with self.assertRaisesRegex(ValueError, "symlink profile"):
                prune_cargo_cache.prune_profile_dir(symlink_profile, targets)
            self.assertTrue(sentinel.is_file())

            profile = root / "real-profile"
            profile.mkdir()
            # Symlink named `incremental` pointing outside must only unlink the symlink.
            (profile / "incremental").symlink_to(outside)
            prune_cargo_cache.prune_profile_dir(profile, targets)
            self.assertFalse((profile / "incremental").is_symlink())
            self.assertTrue(sentinel.is_file())

    def test_script_parses_for_macos_python_3_9(self):
        ast.parse(
            SCRIPT_PATH.read_text(encoding="utf-8"),
            filename=str(SCRIPT_PATH),
            feature_version=(3, 9),
        )


if __name__ == "__main__":
    unittest.main()
