"""The designated paste faults' compilation key, cache and edits (paste_faults.py)."""

from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch

import paste_faults


class PasteFaultTests(unittest.TestCase):
    def test_fault_compilation_key_tracks_all_real_support_inputs(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            paths = [
                root / path
                for path in (
                    paste_faults.SOURCE,
                    paste_faults.CONTRACT,
                    *paste_faults.SUPPORT_SOURCES,
                )
            ]
            stdlib = root / "stdlib.jar"
            paths.append(stdlib)
            for path in paths:
                path.parent.mkdir(parents=True, exist_ok=True)
                path.write_bytes(b"original input")
            with (
                patch.object(paste_faults, "ROOT", root),
                patch.object(
                    paste_faults.subprocess,
                    "check_output",
                    return_value="test JVM",
                ),
            ):
                key = paste_faults.compilation_key("kotlinc", stdlib, "java")
                for path in paths:
                    with self.subTest(input=path):
                        path.write_bytes(b"changed input")
                        self.assertNotEqual(
                            key,
                            paste_faults.compilation_key(
                                "kotlinc", stdlib, "java"
                            ),
                        )
                        path.write_bytes(b"original input")

    def test_fault_compilation_cache_is_content_validated_not_test_result_reuse(
        self,
    ):
        with tempfile.TemporaryDirectory() as temporary:
            cache = Path(temporary)
            calls = []

            def compile_jar(output):
                calls.append(output)
                output.write_bytes(b"compiled inputs")

            jar, state = paste_faults.cached_compile(
                cache, "first", compile_jar
            )
            self.assertEqual("built", state)
            self.assertEqual(
                "hit",
                paste_faults.cached_compile(cache, "first", compile_jar)[1],
            )
            self.assertEqual(1, len(calls))
            jar.write_bytes(b"interrupted or corrupt")
            self.assertEqual(
                "built",
                paste_faults.cached_compile(cache, "first", compile_jar)[1],
            )
            self.assertEqual(
                "built",
                paste_faults.cached_compile(cache, "changed", compile_jar)[1],
            )

            def failure(output):
                output.write_bytes(b"partial")
                raise RuntimeError("compile failed")

            with self.assertRaises(RuntimeError):
                paste_faults.cached_compile(cache, "failed", failure)
            self.assertFalse((cache / "failed.jar").exists())
            self.assertFalse((cache / "failed.json").exists())

    def test_designated_faults_are_nonempty_unique_single_edits(self):
        source = (paste_faults.ROOT / paste_faults.SOURCE).read_text()
        self.assertEqual(
            len(paste_faults.FAULTS), len({f[0] for f in paste_faults.FAULTS})
        )
        for _, old, new in paste_faults.FAULTS:
            self.assertNotEqual(source, paste_faults.mutate(source, old, new))
        for source in ("missing", "anchor anchor"):
            with self.assertRaisesRegex(ValueError, "exactly once"):
                paste_faults.mutate(source, "anchor", "changed")


if __name__ == "__main__":
    unittest.main()
