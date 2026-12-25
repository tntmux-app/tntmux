"""`scripts/android/libvterm-compare.py`: its run loop against stand-in harnesses, its comparison, and one real build of
the pinned termlib's libvterm when a compiler and the submodule are there."""

import importlib.util
import io
import os
from pathlib import Path
import shlex
import shutil
import stat
import subprocess
import sys
import tempfile
import textwrap
import unittest

import termlib_sources

ROOT = Path(__file__).resolve().parents[2]
SPEC = importlib.util.spec_from_file_location(
    "libvterm_compare", ROOT / "scripts/android/libvterm-compare.py"
)
compare = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(compare)


def line(seed, screen="a", pushes=(0, "p"), text=(0, "t"), events="e"):
    return f"seed {seed} screen {screen} pushes {pushes[0]} {pushes[1]} text {text[0]} {text[1]} events {events}"


class LibvtermCompareTest(unittest.TestCase):
    def setUp(self):
        self.tmp = Path(tempfile.mkdtemp())
        self.addCleanup(shutil.rmtree, self.tmp)

    def harness(self, body):
        """A stand-in harness: a Python script answering `seeds FIRST COUNT`, `cases` and `case NAME`."""
        path = self.tmp / f"harness{len(list(self.tmp.iterdir()))}"
        path.write_text(
            f"#!{sys.executable}\nimport sys, time, os\nargs = sys.argv[1:]\n"
            + textwrap.dedent(body)
        )
        path.chmod(path.stat().st_mode | stat.S_IXUSR)
        return path

    def test_a_seed_that_crashes_or_hangs_is_reported_and_the_run_carries_on(
        self,
    ):
        binary = self.harness("""
            first, count = int(args[1]), int(args[2])
            for seed in range(first, first + count):
                if seed == 3:
                    sys.stderr.write("noise\\n==1==ERROR: AddressSanitizer: SEGV\\n"); sys.stdout.flush(); os._exit(1)
                if seed == 5:
                    time.sleep(30)
                print(f"seed {seed} screen a pushes 0 p text 0 t events e", flush=True)
            """)
        results, failures = compare.run_seeds(binary, 0, 8, timeout=1)
        self.assertEqual([0, 1, 2, 4, 6, 7], sorted(results))
        self.assertEqual(
            {3: "exit 1: ==1==ERROR: AddressSanitizer: SEGV", 5: "hung"},
            failures,
        )

    def test_a_failure_after_the_last_seed_is_at_exit(self):
        binary = self.harness("""
            print("seed 0 screen a pushes 0 p text 0 t events e", flush=True)
            sys.stderr.write("==1==ERROR: LeakSanitizer: detected memory leaks\\n"); sys.exit(23)
            """)
        results, failures = compare.run_seeds(binary, 0, 1, timeout=5)
        self.assertEqual([0], sorted(results))
        self.assertEqual(
            {
                compare.AT_EXIT: "exit 23: ==1==ERROR: LeakSanitizer: detected memory leaks"
            },
            failures,
        )
        out = io.StringIO()
        compare.report_seeds(
            "sanitized", (results, {}), (results, failures), out
        )
        self.assertIn("  NEW at exit: exit 23", out.getvalue())

    def test_seeds_differ_by_screen_scrollback_or_order(self):
        old = {
            0: line(0),
            1: line(1),
            2: line(2),
            3: line(3),
            4: line(4),
            5: line(5),
        }
        new = {
            0: line(0),
            1: line(1, screen="b"),
            2: line(2, pushes=(2, "q"), text=(1, "u")),
            3: line(3, pushes=(1, "q")),
            4: line(4, events="f"),
            6: line(6),
        }
        self.assertEqual(
            {
                "identical": [0],
                "screen or cursor": [1],
                "scrollback: more, lines with text": [2],
                "scrollback: more, blank lines only": [3],
                "scrollback pushed in another order among the moves": [4],
            },
            compare.compare_seeds(old, new),
        )
        self.assertEqual(
            "scrollback: fewer, lines with text",
            compare.difference(
                line(0, pushes=(2, "q"), text=(1, "u")), line(0)
            ),
        )

    def test_cases_print_only_where_they_differ(self):
        old = self.harness("""
            if args == ["cases"]: print("same"); print("moved")
            elif args == ["case", "same"]: print("cursor 0,0")
            elif args == ["case", "moved"]: time.sleep(30)
            """)
        new = self.harness("""
            if args == ["cases"]: print("same"); print("moved")
            elif args == ["case", "same"]: print("cursor 0,0")
            elif args == ["case", "moved"]: print('push "a"'); print("cursor 1,0")
            """)
        out = io.StringIO()
        self.assertFalse(compare.report_cases(old, new, timeout=1, out=out))
        self.assertEqual(
            'case same: the same\ncase moved:\n  OLD: hung\n  NEW: push "a" | cursor 1,0\n',
            out.getvalue(),
        )
        self.assertTrue(
            compare.report_cases(new, old, timeout=1, out=io.StringIO())
        )

    def test_a_tree_without_libvterm_fails_to_build(self):
        with self.assertRaisesRegex(
            compare.BuildError, "has no lib/src/main/cpp/libvterm/src"
        ):
            compare.build(self.tmp, self.tmp / "out", compare.OPTIMIZED)

    @unittest.skipUnless(
        shutil.which(shlex.split(os.environ.get("CC") or "cc")[0])
        and (
            ROOT / "third_party/termlib" / compare.LIBVTERM / "src/screen.c"
        ).is_file(),
        "needs a C compiler and the termlib submodule",
    )
    def test_the_pinned_libvterm_compared_with_itself_matches(self):
        cpp = self.tmp / "tree" / termlib_sources.NATIVE
        termlib_sources.prepare(
            "native",
            ROOT / "third_party/termlib" / termlib_sources.NATIVE,
            ROOT / "android/termlib/patches",
            cpp,
        )
        out = io.StringIO()
        tree = str(self.tmp / "tree")
        self.assertEqual(
            0,
            compare.main(
                [tree, tree, "--seeds", "30", "--sanitized", "0"], out=out
            ),
            out.getvalue(),
        )
        self.assertIn(
            "optimized: 30 seeds compared\n  identical: 30\n", out.getvalue()
        )
        self.assertIn("case ri-then-lf: the same", out.getvalue())
        self.assertIn("case dch-full-width: the same", out.getvalue())


if __name__ == "__main__":
    unittest.main()
