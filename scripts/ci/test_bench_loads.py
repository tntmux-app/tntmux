"""Tests for scripts/energy/loads/gen.py (the benchmark suite's workloads)."""

import fcntl
import hashlib
import importlib.util
import itertools
import os
import pty
import re
import struct
import subprocess
import sys
import termios
import unicodedata
import unittest
from pathlib import Path

# A tool, not CI code: load it by path rather than as a local module.
_PATH = Path(__file__).resolve().parents[1] / "energy" / "loads" / "gen.py"
_SPEC = importlib.util.spec_from_file_location("bench_gen", _PATH)
gen = importlib.util.module_from_spec(_SPEC)
sys.modules["bench_gen"] = gen
_SPEC.loader.exec_module(gen)

# Ten seconds of each kind at seed 1 and 80x24. A change to a workload must update
# its hash deliberately, since measurements are only comparable on identical bytes.
GOLDEN = {
    "btop": "785ac725d6156a2637ac5ea1468aa01732fe7390bea88eeac1370614826aa70c",
    "flood": "27f195f58abafb378c49ad77f650ab0c9b7367490100c3074a3459a6797f1aea",
    "idle": "93e6dee25b9f78a30f794c66b3ef040f229eda63d3b86224e4f63f607d3022d5",
    "ink": "6059e6c0ea67488abc8c8b319b951c3f31902d0c012f02cfdfe5264bf88c9960",
    "pager": "ee4890d2c1f25dd128f5b14a938712dedd46dcf92e451d16c8aa277725ec8b03",
    "prompt": "6f11f7c53c9df7c3671084c8a96cebf44ab88cc0037bc87d8cac7c7f278456ec",
    "ratatui": "3d4cdb4dbdb2110e3b683f1c915c71b57c5865d1bdb325b309cd243404eaf8b5",
    "scroll": "dda0d086a79dd5b7890136f1e5c97804972612b106c9a06ff4aaf00e229b09ef",
    "top": "f99d1a7359b46b979df30d0736c2058e62fa5d748e3739ceab0a86a736a4d4c8",
    "vim": "bbe96fefb4e0a2dcc2b9d8d4dfa47d6c2e2ee3876e05db22043174a59c831213",
}
SECONDS = 10
SIZES = ((40, 10), (60, 20), (80, 24), (120, 40))
CSI_RE = re.compile(r"\x1b\[[0-9;?]*[A-Za-z]")
REGION_RE = re.compile(r"\x1b\[(\d+);(\d+)r")
POSITION_RE = re.compile(r"\x1b\[(\d+);(\d+)H")


def chunks(kind, seed=1, cols=80, rows=24, seconds=SECONDS, **options):
    return [
        c.decode()
        for c in itertools.islice(
            gen.frames(kind, seed, cols, rows, **options),
            seconds * gen.TICKS_PER_SECOND,
        )
    ]


def width(text):
    """Visible columns of text without escape sequences (wide characters count 2)."""
    plain = CSI_RE.sub("", text)
    return sum(
        2 if unicodedata.east_asian_width(ch) in "WF" else 1 for ch in plain
    )


class Workloads(unittest.TestCase):
    def test_golden_bytes_are_stable_and_deterministic(self):
        self.assertEqual(set(GOLDEN), set(gen.KINDS))
        for kind, digest in GOLDEN.items():
            with self.subTest(kind=kind):
                data = "".join(chunks(kind)).encode()
                self.assertEqual(hashlib.sha256(data).hexdigest(), digest)

    def test_the_prng_is_fixed_across_python_versions(self):
        rng = gen.Rng("x")
        self.assertEqual(
            [rng.next() for _ in range(3)],
            [13523732715314835281, 29322785902246969, 6333452894657331947],
        )
        self.assertTrue(all(0 <= gen.Rng(n).random() < 1 for n in range(100)))
        self.assertEqual(
            {gen.Rng(n).randint(3, 5) for n in range(200)}, {3, 4, 5}
        )

    def test_seed_and_size_change_the_bytes(self):
        for kind in ("scroll", "ink", "ratatui", "top"):
            with self.subTest(kind=kind):
                self.assertNotEqual(chunks(kind, seed=1), chunks(kind, seed=2))
                self.assertNotEqual(
                    chunks(kind, cols=80), chunks(kind, cols=100)
                )

    def test_every_run_starts_by_resetting_the_pane(self):
        for kind in gen.KINDS:
            with self.subTest(kind=kind):
                self.assertTrue(
                    chunks(kind, seconds=1)[0].startswith(gen.START)
                )

    def test_scroll_writes_exactly_its_line_rate(self):
        for lps in (2, 20, 200):
            with self.subTest(lps=lps):
                lines = "".join(chunks("scroll", lps=lps)).count("\r\n")
                self.assertEqual(lines, lps * SECONDS)

    def test_scroll_wraps_about_one_line_in_eight(self):
        lines = "".join(chunks("scroll", lps=200))[len(gen.START) :].split(
            "\r\n"
        )[:-1]
        wrapped = sum(1 for line in lines if width(line) > 80)
        self.assertTrue(
            0.08 < wrapped / len(lines) < 0.17, wrapped / len(lines)
        )

    def test_flood_holds_its_byte_rate(self):
        size = len("".join(chunks("flood", bps=600_000)).encode())
        self.assertGreaterEqual(size, 600_000 * SECONDS)
        self.assertLess(size, 600_000 * SECONDS * 1.01)

    def test_ink_redraws_its_whole_block_ten_times_a_second(self):
        out = chunks("ink")
        redraws = sum(1 for c in out if "? for shortcuts" in c)
        messages = sum(1 for c in out if "⏺" in c)
        # Every fifth tick, plus a redraw after a message pushed between them.
        self.assertGreaterEqual(redraws, 10 * SECONDS)
        self.assertLessEqual(redraws, 10 * SECONDS + messages)
        self.assertTrue(messages, "messages are pushed above the block")
        self.assertIn(gen.HIDE_CURSOR, out[0])

    def test_ink_erases_exactly_the_rows_it_drew_at_every_width(self):
        for cols, rows in SIZES:
            with self.subTest(cols=cols):
                for chunk in chunks("ink", cols=cols, rows=rows):
                    # Six block rows plus the line after them: six moves up, or none.
                    self.assertIn(chunk.count("\x1b[1A"), (0, 6))
                    for line in CSI_RE.sub("", chunk).split("\r\n"):
                        self.assertLess(width(line), cols, (cols, line))

    def test_ratatui_shimmers_and_inserts_history_through_a_reset_region(self):
        out = chunks("ratatui")
        self.assertGreaterEqual(
            sum(1 for c in out if "Working" in CSI_RE.sub("", c)), 25 * SECONDS
        )
        self.assertTrue(
            any(REGION_RE.search(c) for c in out),
            "history goes through a scroll region",
        )

    def test_scroll_regions_are_reset_within_the_tick_that_sets_them(self):
        for kind in gen.KINDS:
            for cols, rows in SIZES:
                with self.subTest(kind=kind, cols=cols):
                    for chunk in chunks(kind, cols=cols, rows=rows):
                        for match in REGION_RE.finditer(chunk):
                            top, bottom = (
                                int(match.group(1)),
                                int(match.group(2)),
                            )
                            self.assertTrue(1 <= top < bottom <= rows)
                            self.assertIn("\x1b[r", chunk[match.end() :])

    def test_full_screen_kinds_use_the_alternate_screen(self):
        for kind in ("top", "btop", "pager", "vim"):
            with self.subTest(kind=kind):
                self.assertIn("\x1b[?1049h", chunks(kind)[0])
        for kind in ("scroll", "flood", "ink", "ratatui", "idle", "prompt"):
            with self.subTest(kind=kind):
                self.assertNotIn("\x1b[?1049h", "".join(chunks(kind)))

    def test_positioned_writes_fit_the_screen_at_every_size(self):
        for kind in ("ratatui", "top", "btop", "pager", "vim"):
            for cols, rows in SIZES:
                with self.subTest(kind=kind, cols=cols, rows=rows):
                    for chunk in chunks(kind, cols=cols, rows=rows):
                        pieces = POSITION_RE.split(chunk)
                        for row, col, text in zip(
                            pieces[1::3], pieces[2::3], pieces[3::3]
                        ):
                            self.assertLessEqual(int(row), rows)
                            line = text.split("\r")[0].split("\n")[0]
                            self.assertLessEqual(
                                int(col) - 1 + width(line),
                                cols,
                                (kind, row, line),
                            )

    def test_box_borders_span_the_screen(self):
        first = chunks("btop", cols=60, rows=20)[0]
        tops = [line for line in POSITION_RE.split(first) if "╭" in line]
        bottoms = [line for line in POSITION_RE.split(first) if "╰" in line]
        self.assertTrue(tops and bottoms)
        self.assertEqual({width(line) for line in tops + bottoms}, {60})

    def test_quiet_kinds_stay_quiet(self):
        self.assertEqual(sum(1 for c in chunks("idle") if c), 1)
        self.assertLessEqual(
            sum(1 for c in chunks("prompt") if c),
            1 + SECONDS * gen.TICKS_PER_SECOND // 150,
        )


class Tmux(unittest.TestCase):
    def test_ensure_creates_the_session_with_five_kept_slots(self):
        commands = gen.tmux_ensure(None)
        self.assertEqual(
            commands[0],
            [
                "tmux",
                "new-session",
                "-d",
                "-s",
                "perf",
                "-n",
                "w0",
                "-x",
                "80",
                "-y",
                "24",
            ],
        )
        self.assertEqual(
            [c[-1] for c in commands if c[1] == "new-window"],
            ["w1", "w2", "w3", "w4"],
        )
        self.assertEqual([c for c in commands if c[1] == "rename-window"], [])
        self.assertEqual(
            [c[4] for c in commands if c[1] == "set-option"],
            [f"=perf:w{s}" for s in range(5)],
        )
        self.assertTrue(
            all(
                c[-2:] == ["remain-on-exit", "on"]
                for c in commands
                if c[1] == "set-option"
            )
        )

    def test_a_second_phone_gets_its_own_session(self):
        commands = gen.tmux_ensure(None, "perf2")
        self.assertEqual(commands[0][4], "perf2")
        self.assertTrue(
            all("=perf2:" in c[4] for c in commands if c[1] == "set-option")
        )
        self.assertEqual(
            gen.tmux_run(1, "ink", [], "/x/gen.py", "perf2")[4],
            "=perf2:w1.{top-left}",
        )
        args = gen.parser().parse_args(
            ["session", "--session", "perf2", "run", "1", "scroll", "--lps=200"]
        )
        self.assertEqual(
            (args.session, args.slot, args.kind, args.extra),
            ("perf2", 1, "scroll", ["--lps=200"]),
        )
        self.assertEqual(
            gen.parser().parse_args(["session", "ensure"]).session, "perf"
        )
        # A --session after the action would be taken as extras and ignored: refused instead.
        with self.assertRaisesRegex(SystemExit, "takes no arguments"):
            gen.session(
                gen.parser().parse_args(
                    ["session", "ensure", "--session", "perf2"]
                )
            )

    def test_ensure_adopts_windows_whatever_the_base_index(self):
        commands = gen.tmux_ensure([(3, "c"), (1, "a"), (2, "b")])
        self.assertEqual(
            [(c[3], c[4]) for c in commands if c[1] == "rename-window"],
            [("=perf:1", "w0"), ("=perf:2", "w1"), ("=perf:3", "w2")],
        )
        self.assertEqual(
            [c[-1] for c in commands if c[1] == "new-window"], ["w3", "w4"]
        )
        many = gen.tmux_ensure([(i, f"x{i}") for i in range(7)])
        self.assertEqual(
            [c[3] for c in many if c[1] == "rename-window"],
            [f"=perf:{i}" for i in range(5)],
        )
        self.assertFalse([c for c in many if c[1] == "new-window"])

    def test_ensure_again_never_moves_a_slot(self):
        first = gen.tmux_ensure([(0, "w0"), (3, "other")])
        self.assertEqual(
            [(c[3], c[4]) for c in first if c[1] == "rename-window"],
            [("=perf:3", "w1")],
        )
        self.assertEqual(
            [c[-1] for c in first if c[1] == "new-window"], ["w2", "w3", "w4"]
        )
        # tmux put the new windows at the lowest free indices: 1, 2, and 4.
        again = gen.tmux_ensure(
            [(0, "w0"), (1, "w2"), (2, "w3"), (3, "w1"), (4, "w4")]
        )
        self.assertFalse(
            [c for c in again if c[1] in ("rename-window", "new-window")]
        )

    def test_run_respawns_the_named_slot_keeping_its_ids(self):
        command = gen.tmux_run(
            3, "scroll", ["--lps", "200"], "/home/u/tntmux-perf/gen.py"
        )
        self.assertEqual(
            command[:5],
            ["tmux", "respawn-pane", "-k", "-t", "=perf:w3.{top-left}"],
        )
        self.assertEqual(
            command[5],
            "python3 /home/u/tntmux-perf/gen.py run scroll --lps 200",
        )
        quoted = gen.tmux_run(0, "ink", ["--seed", "a b"], "/tmp/x y/gen.py")[5]
        self.assertEqual(
            quoted, "python3 '/tmp/x y/gen.py' run ink --seed 'a b'"
        )

    def test_run_refuses_bad_slots_kinds_and_options(self):
        with self.assertRaises(ValueError):
            gen.tmux_run(5, "ink", [], "gen.py")
        with self.assertRaises(ValueError):
            gen.tmux_run(0, "nope", [], "gen.py")
        with self.assertRaises(ValueError):
            gen.tmux_run(0, "scroll", ["--lsp", "200"], "gen.py")

    def test_drain_stops_live_workload_escalates_and_drains_control_clients(
        self,
    ):
        signals = []
        sleeps = []
        now = [0.0]

        def fake_sleep(seconds):
            sleeps.append(seconds)
            now[0] += seconds

        # Stubborn workload: stays alive past term_wait, dies after SIGKILL, and a control client is attached.
        replies = iter(
            [
                subprocess.CompletedProcess([], 0, stdout="4321 0\n"),
                subprocess.CompletedProcess([], 0, stdout="0\n"),
                subprocess.CompletedProcess([], 0, stdout="0\n"),
                subprocess.CompletedProcess([], 0, stdout="1\n"),
                subprocess.CompletedProcess([], 0, stdout="0\n1\n"),
                subprocess.CompletedProcess([], 0, stdout="1\n"),
            ]
        )
        commands = []

        def fake_run(cmd, **_kwargs):
            commands.append(cmd)
            return next(replies)

        gen.drain_slot_before_respawn(
            2,
            session="perf",
            run=fake_run,
            killpg=lambda pid, sig: signals.append(("killpg", pid, sig)),
            kill=lambda pid, sig: signals.append(("kill", pid, sig)),
            monotonic=lambda: now[0],
            sleep=fake_sleep,
            term_wait=0.05,
            dead_wait=1.0,
            control_drain=0.2,
        )
        self.assertEqual(
            signals,
            [
                ("killpg", 4321, gen.signal.SIGTERM),
                ("killpg", 4321, gen.signal.SIGHUP),
                ("killpg", 4321, gen.signal.SIGKILL),
            ],
        )
        self.assertIn(0.2, sleeps)
        self.assertEqual(commands[0][-1], "#{pane_pid} #{pane_dead}")
        self.assertEqual(commands[-1][-1], "#{pane_dead}")

    def test_drain_skips_signaling_dead_pane_and_falls_back_on_killpg_errors(
        self,
    ):
        signals = []
        replies = iter(
            [
                subprocess.CompletedProcess([], 0, stdout="999 1\n"),
                subprocess.CompletedProcess([], 0, stdout="0\n"),
            ]
        )
        gen.drain_slot_before_respawn(
            0,
            run=lambda *_args, **_kwargs: next(replies),
            killpg=lambda pid, sig: signals.append(("killpg", pid, sig)),
            sleep=lambda _s: self.fail(
                "no sleep when pane is dead and no control client"
            ),
        )
        self.assertEqual(signals, [])

        # Both ESRCH (non-group-leader) and EPERM on `os.killpg` fall back to `os.kill`,
        # and EPERM/ESRCH from `os.kill` is ignored rather than aborting.
        for err in (
            ProcessLookupError("not group leader"),
            PermissionError("denied"),
        ):
            signals.clear()

            def fail_pg(_pid, _sig, exc=err):
                raise exc

            replies2 = iter(
                [
                    subprocess.CompletedProcess([], 0, stdout="777 0\n"),
                    subprocess.CompletedProcess([], 0, stdout="1\n"),
                    subprocess.CompletedProcess([], 0, stdout=""),
                ]
            )
            gen.drain_slot_before_respawn(
                1,
                run=lambda *_args, **_kwargs: next(replies2),
                killpg=fail_pg,
                kill=lambda pid, sig: signals.append(("kill", pid, sig)),
            )
            self.assertEqual(
                signals,
                [
                    ("kill", 777, gen.signal.SIGTERM),
                    ("kill", 777, gen.signal.SIGHUP),
                ],
            )

        # Self pid is never signaled.
        signals.clear()
        replies3 = iter(
            [
                subprocess.CompletedProcess([], 0, stdout=f"{os.getpid()} 0\n"),
                subprocess.CompletedProcess([], 0, stdout=""),
            ]
        )
        gen.drain_slot_before_respawn(
            2,
            run=lambda *_args, **_kwargs: next(replies3),
            killpg=lambda pid, sig: signals.append(("killpg", pid, sig)),
            kill=lambda pid, sig: signals.append(("kill", pid, sig)),
        )
        self.assertEqual(signals, [])


class Command(unittest.TestCase):
    def test_a_pipe_gets_the_same_bytes_as_frames(self):
        done = subprocess.run(
            [
                sys.executable,
                str(_PATH),
                "run",
                "scroll",
                "--lps",
                "200",
                "--seconds",
                "0.2",
            ],
            capture_output=True,
            check=True,
        )
        expected = b"".join(
            itertools.islice(gen.frames("scroll", "1", 80, 24, lps=200), 10)
        )
        self.assertEqual(done.stdout, expected)

    def test_a_tty_gets_exactly_the_same_bytes_with_output_processing_off(self):
        master, slave = pty.openpty()
        fcntl.ioctl(
            slave, termios.TIOCSWINSZ, struct.pack("HHHH", 24, 80, 0, 0)
        )
        child = subprocess.Popen(
            [sys.executable, str(_PATH), "run", "vim", "--seconds", "0.5"],
            stdin=slave,
            stdout=slave,
            stderr=subprocess.PIPE,
        )
        os.close(slave)
        received = b""
        while True:
            try:
                data = os.read(master, 65536)
            except OSError:
                break
            if not data:
                break
            received += data
        self.assertEqual(child.wait(), 0)
        expected = b"".join(
            itertools.islice(gen.frames("vim", "1", 80, 24), 25)
        )
        self.assertEqual(received, expected)
        # The terminal's settings are put back when the run ends.
        self.assertTrue(termios.tcgetattr(master)[1] & termios.OPOST)
        os.close(master)

    def test_a_reader_going_away_stops_it_quietly(self):
        child = subprocess.Popen(
            [sys.executable, str(_PATH), "run", "flood", "--seconds", "5"],
            stdout=subprocess.PIPE,
            stderr=subprocess.PIPE,
        )
        child.stdout.read(4096)
        child.stdout.close()
        self.assertEqual(child.wait(timeout=10), 0)
        with child.stderr:
            self.assertEqual(child.stderr.read(), b"")

    def test_kinds_lists_every_workload(self):
        done = subprocess.run(
            [sys.executable, str(_PATH), "kinds"],
            capture_output=True,
            check=True,
            text=True,
        )
        self.assertEqual(done.stdout.split(), sorted(gen.KINDS))


if __name__ == "__main__":
    unittest.main()
