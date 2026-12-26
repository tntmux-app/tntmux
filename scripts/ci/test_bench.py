"""Tests for scripts/energy/bench.py (the benchmark suite's runner)."""

import base64
import contextlib
import importlib.util
import io
import json
import math
import os
import signal
import sys
import tempfile
import unittest
from pathlib import Path
from unittest import mock

# A tool, not CI code: load it by path rather than as a local module.
_SPEC = importlib.util.spec_from_file_location(
    "bench", Path(__file__).resolve().parents[1] / "energy" / "bench.py"
)
bench = importlib.util.module_from_spec(_SPEC)
sys.modules["bench"] = bench
_SPEC.loader.exec_module(bench)

WINDOWS = {f"w{slot}": 10 + slot for slot in range(5)} | {"x0": 30}
SLOT_WINDOWS = {slot: 10 + slot for slot in range(5)}


def result(cycles=2e9, frames=400, seconds=40.0, gpu=800.0, readout=None):
    return {
        "version": 1,
        "seconds": seconds,
        "frames": frames,
        "janky": 3,
        "percentiles": {"50": 9, "90": 14, "99": 20},
        "app_ticks": 1200,
        "groups": {},
        "cycles": {"RenderThread": cycles / 2, "main": cycles / 2},
        "stat_seconds": seconds,
        "gpu_ms": gpu,
        "gpu_frames": frames,
        "system_ticks": {"surfaceflinger": 200, "composer": 40},
        "readout": readout
        if readout is not None
        else {"frames/repainted_px": 800, "output/visible/deltas": 120},
    }


class Suite(unittest.TestCase):
    def test_the_shipped_suite_is_valid_and_full_covers_every_plain_scenario(
        self,
    ):
        suite = bench.load_suite()
        # Apart from the whole-pixel twins, which builds from before the setting can't run.
        self.assertEqual(
            set(suite["subsets"]["full"]),
            {name for name in suite["scenarios"] if not name.endswith("_f")},
        )
        self.assertEqual(
            set(suite["subsets"]["whole_pixel_rows"]),
            {name for name in suite["scenarios"] if name.endswith("_f")},
        )
        for name in (
            "smoke",
            "everyday",
            "tui_programs",
            "output_rates",
            "tiled_views",
        ):
            self.assertTrue(
                set(suite["subsets"][name]) <= set(suite["scenarios"]), name
            )

    def test_validation_refuses_malformed_suites(self):
        good = bench.load_suite()

        def broken(change):
            suite = json.loads(json.dumps(good))
            change(suite)
            with self.assertRaises(ValueError):
                bench.validate_suite(suite)

        broken(lambda s: s.update(version=2))
        broken(lambda s: s["layouts"]["single"]["tiles"].pop())
        broken(lambda s: s["mixes"]["ink"]["slots"].pop())
        broken(lambda s: s["mixes"]["ink"].update(layout="nope"))
        broken(lambda s: s["scenarios"]["ink_alone"].update(mix="nope"))
        broken(
            lambda s: s["scenarios"]["pan"]["interaction"].update(
                kind="teleport"
            )
        )
        broken(lambda s: s["subsets"]["smoke"].append("nope"))

    def test_layouts_name_tiles_by_their_slots_windows(self):
        layout = bench.load_suite()["layouts"]["overview"]
        document = bench.layout_json(layout, SLOT_WINDOWS)
        self.assertEqual(
            [tile["window"] for tile in document["tiles"]], [10, 11, 12, 13, 14]
        )
        self.assertEqual(
            document["tiles"][0],
            {
                "window": 10,
                "x": 0,
                "y": 0,
                "width": 400,
                "height": 300,
                "cols": 80,
                "rows": 24,
                "fontDp": 8,
            },
        )
        self.assertIsNone(document["focus"])
        self.assertFalse(document["fullscreen"])
        focused = bench.layout_json(
            layout, SLOT_WINDOWS, focus_slot=2, fullscreen=True
        )
        self.assertEqual((focused["focus"], focused["fullscreen"]), (12, True))
        encoded = bench.encoded_layouts(bench.load_suite(), WINDOWS)
        self.assertEqual(
            json.loads(base64.b64decode(encoded["overview"])), document
        )

    def test_builds_with_whole_pixel_rows_get_them_in_every_layout_and_older_builds_never(
        self,
    ):
        suite = bench.load_suite()
        # Builds from before the setting refuse the field.
        self.assertNotIn(
            "wholePixelRows",
            bench.layout_json(suite["layouts"]["single_f"], SLOT_WINDOWS),
        )
        # A build with it gets it in every layout, off unless the layout turns it on, so none inherits it.
        self.assertIs(
            bench.layout_json(
                suite["layouts"]["single"], SLOT_WINDOWS, whole_pixel=True
            )["wholePixelRows"],
            False,
        )
        self.assertIs(
            bench.layout_json(
                suite["layouts"]["single_f"], SLOT_WINDOWS, whole_pixel=True
            )["wholePixelRows"],
            True,
        )
        encoded = bench.encoded_layouts(suite, WINDOWS, whole_pixel=True)
        self.assertIs(
            json.loads(base64.b64decode(encoded["overview"]))["wholePixelRows"],
            False,
        )
        self.assertEqual(
            suite["subsets"]["whole_pixel_rows"],
            [
                "ink_alone_f",
                "codex_alone_f",
                "scroll_20_f",
                "build_f",
                "flood_f",
            ],
        )
        # `full` compares with builds from before the setting, which can't run them.
        self.assertFalse(
            [name for name in suite["subsets"]["full"] if name.endswith("_f")]
        )
        for name in suite["subsets"]["whole_pixel_rows"]:
            plain = suite["mixes"][
                suite["scenarios"][name.removesuffix("_f")]["mix"]
            ]
            whole = suite["mixes"][suite["scenarios"][name]["mix"]]
            self.assertEqual(
                (whole["layout"], whole["slots"]),
                ("single_f", plain["slots"]),
                name,
            )
        self.assertIs(
            bench.parse_whole_pixel("ok 1\nfailures 0\nwholePixelRows on\n"),
            True,
        )
        self.assertIs(
            bench.parse_whole_pixel("ok 1\nfailures 0\nwholePixelRows off\n"),
            False,
        )
        self.assertIsNone(bench.parse_whole_pixel("ok 1\nfailures 0\n"))

        class Phone:
            def __init__(self, *statuses):
                self.statuses = list(statuses)

            def bench(self, *args):
                assert args == ("status",)
                return self.statuses.pop(0)

        older = "ok 1\nfailures 0\n"
        with mock.patch.object(bench.time, "sleep"):
            # An empty reply (dumpsys timed out) is asked again, and so is one cut short before the setting.
            self.assertTrue(
                bench.has_whole_pixel(
                    Phone("", "ok 1\nfailures 0\nwholePixelRows off\n")
                )
            )
            self.assertIs(
                bench.whole_pixel_state(
                    Phone(older, "ok 1\nfailures 0\nwholePixelRows on\n")
                ),
                True,
            )
            self.assertFalse(bench.has_whole_pixel(Phone(older, older, older)))
            self.assertIsNone(bench.whole_pixel_state(Phone("", older, "")))
            with self.assertRaisesRegex(RuntimeError, "not answered"):
                bench.has_whole_pixel(Phone("", "", ""))

        def layout_sent(name, status):
            host = mock.Mock()
            host.windows.return_value = WINDOWS
            sent = []
            args = mock.Mock(
                app_host="test-host", live_timeout=1, cool=32, cool_timeout=1
            )
            with (
                mock.patch.object(
                    bench,
                    "slot_tiles",
                    return_value={s: f"t{s}" for s in range(5)},
                ),
                mock.patch.object(
                    bench,
                    "bench_action",
                    side_effect=lambda adb, *a: sent.append(a) or "ok 2",
                ),
                mock.patch.object(bench, "cool", return_value=(True, 30.0)),
                mock.patch.object(bench.time, "sleep"),
            ):
                setup = bench.set_scenario(
                    Phone(status, status, status), host, suite, name, args
                )
            self.assertEqual(sent[0][0], "layout")
            return setup.whole_pixel, json.loads(
                base64.b64decode(sent[0][1])
            ).get("wholePixelRows")

        current = "ok 1\nfailures 0\nwholePixelRows on\n"
        self.assertEqual(layout_sent("scroll_20", current), (True, False))
        self.assertEqual(layout_sent("scroll_20_f", current), (True, True))
        self.assertEqual(
            layout_sent("scroll_20", "ok 1\nfailures 0\n"), (False, None)
        )
        with self.assertRaisesRegex(
            RuntimeError, "scroll_20_f needs whole-pixel rows"
        ):
            layout_sent("scroll_20_f", "ok 1\nfailures 0\n")

    def test_builds_alternate_across_rounds(self):
        self.assertEqual(
            bench.order(["A", "B"], 4),
            [
                (0, "A"),
                (0, "B"),
                (1, "B"),
                (1, "A"),
                (2, "A"),
                (2, "B"),
                (3, "B"),
                (3, "A"),
            ],
        )
        self.assertEqual(bench.order(["A"], 2), [(0, "A"), (1, "A")])

    def test_placeholders_name_tiles_windows_and_layouts(self):
        tiles = {0: "tile-a", 1: "tile-b"}
        self.assertEqual(bench.substitute("{tile:1}", tiles, WINDOWS), "tile-b")
        self.assertEqual(
            bench.substitute("=perf:{window:x0}", tiles, WINDOWS), "=perf:30"
        )
        self.assertEqual(
            bench.substitute("{layout:a}", tiles, WINDOWS, {"a": "QQ=="}),
            "QQ==",
        )
        with self.assertRaises(KeyError):
            bench.substitute("{tile:4}", tiles, WINDOWS)


class Gestures(unittest.TestCase):
    def events(self, script):
        for command in script:
            if command["command"] == "inject":
                events = command["events"]
                yield [events[i : i + 3] for i in range(0, len(events), 3)]

    def test_the_device_registers_numeric_multitouch_axes_the_size_of_the_display(
        self,
    ):
        device = bench.uinput_register(1080, 2340)
        self.assertEqual(device["command"], "register")
        axes = {
            entry["code"]: entry["info"]["maximum"]
            for entry in device["abs_info"]
        }
        self.assertEqual(axes[bench.ABS_MT_POSITION_X], 1079)
        self.assertEqual(axes[bench.ABS_MT_POSITION_Y], 2339)
        self.assertIn({"type": 110, "data": [1]}, device["configuration"])
        self.assertTrue(
            all(
                isinstance(v, int)
                for entry in device["configuration"]
                for v in entry["data"]
            )
        )

    def test_every_finger_that_goes_down_comes_up_within_the_screen(self):
        suite = bench.load_suite()
        for name in ("pinch", "history_scroll", "fullscreen_swipe"):
            with self.subTest(name=name):
                action = suite["scenarios"][name]["interaction"]
                script = bench.touch_script(action, 1080, 2340, 12)
                self.assertEqual(script[0]["command"], "register")
                downs = ups = 0
                for frame in self.events(script):
                    for kind, code, value in frame:
                        if code == bench.ABS_MT_TRACKING_ID:
                            downs += value >= 0
                            ups += value == -1
                        if code == bench.ABS_MT_POSITION_X:
                            self.assertTrue(0 <= value <= 1079)
                        if code == bench.ABS_MT_POSITION_Y:
                            self.assertTrue(0 <= value <= 2339)
                    self.assertEqual(frame[-1], [bench.EV_SYN, 0, 0])
                self.assertEqual(downs, ups)
                self.assertEqual(downs, 2 * int(12 // action["every"]))

    def test_interaction_points_stay_above_the_alerts_strip(self):
        # The desktop's alerts strip lies over the screen's bottom fifth, and a swipe on its notifications
        # banner opens the system's notification prompt or settings over the app.
        for name, scenario in bench.load_suite()["scenarios"].items():
            action = scenario.get("interaction") or {}
            for key in ("from", "to", "center"):
                if key in action:
                    with self.subTest(scenario=name, point=key):
                        self.assertLessEqual(action[key][1], 0.8)

    def test_pinches_alternate_spreading_and_squeezing(self):
        action = {
            "kind": "pinch",
            "center": [0.5, 0.5],
            "span": [0.2, 0.6],
            "ms": 200,
            "every": 1.0,
        }
        script = bench.touch_script(action, 1000, 2000, 2)
        firsts = [
            frame
            for frame in self.events(script)
            if any(
                c == bench.ABS_MT_TRACKING_ID and v >= 0 for _, c, v in frame
            )
        ]
        spans = []
        for frame in firsts:
            xs = [v for _, c, v in frame if c == bench.ABS_MT_POSITION_X]
            spans.append(xs[1] - xs[0])
        self.assertEqual(len(spans), 2)
        self.assertLess(
            spans[0],
            spans[1],
            "the first pinch starts narrow and spreads; the second starts wide",
        )


class Statistics(unittest.TestCase):
    def test_metrics_are_rates_and_per_frame_costs(self):
        m = bench.metrics(result())
        self.assertAlmostEqual(m["cycles_per_s"], 5e7)
        self.assertAlmostEqual(m["cycles_per_frame"], 5e6)
        self.assertAlmostEqual(m["frames_per_s"], 10)
        self.assertAlmostEqual(m["gpu_ms_per_s"], 20)
        self.assertAlmostEqual(m["system_cpu_per_s"], 0.06)
        self.assertAlmostEqual(m["app_cpu_per_s"], 0.3)
        self.assertEqual(m["p90_ms"], 14)
        self.assertAlmostEqual(m["repainted_px_per_s"], 20)
        self.assertAlmostEqual(m["deltas_per_s"], 3)
        quiet = bench.metrics(result(cycles=0, frames=0))
        self.assertNotIn("cycles_per_s", quiet)
        self.assertNotIn("cycles_per_frame", quiet)
        unread = result()
        unread["readout"] = None
        self.assertNotIn(
            "repainted_px_per_s",
            bench.metrics(unread),
            "an unreadable readout gives no counts, not zeros",
        )

    def test_paired_ratios_carry_a_student_t_interval(self):
        self.assertIsNone(bench.paired_ratio([]))
        single = bench.paired_ratio([(100, 90)])
        self.assertAlmostEqual(single["ratio"], 0.9)
        self.assertIsNone(single["low"])
        self.assertFalse(single["significant"])
        steady = bench.paired_ratio(
            [(100, 90), (100, 91), (100, 89), (100, 90)]
        )
        self.assertAlmostEqual(steady["ratio"], 0.9, places=2)
        self.assertTrue(steady["significant"])
        self.assertLess(steady["high"], 1)
        noisy = bench.paired_ratio([(100, 80), (100, 120)])
        self.assertFalse(noisy["significant"])
        logs = [math.log(0.8), math.log(1.2)]
        sd = math.sqrt(sum((x - sum(logs) / 2) ** 2 for x in logs))
        self.assertAlmostEqual(
            noisy["high"],
            math.exp(sum(logs) / 2 + 12.706 * sd / math.sqrt(2)),
            places=6,
        )
        # A metric that drops to zero in some rounds is reported, not lost; both zero is no change.
        dropped = bench.paired_ratio([(5, 0), (4, 0), (0, 0), (10, 10)])
        self.assertEqual((dropped["zeros"], dropped["rounds"]), (2, 2))
        self.assertAlmostEqual(dropped["ratio"], 1.0)
        self.assertEqual(bench.paired_ratio([(5, 0)])["zeros"], 1)
        self.assertIsNone(bench.paired_ratio([(5, 0)])["ratio"])
        self.assertAlmostEqual(bench.t95(1), 12.706)
        self.assertAlmostEqual(bench.t95(60), 2.0, places=2)

    def test_compare_pairs_the_two_builds_by_round_and_counts_only_valid_measurements(
        self,
    ):
        good = {"cooled": True, "live_after": True, "interaction_failures": 0}
        rows = []
        for round_ in range(3):
            rows.append(
                {
                    "round": round_,
                    "build": "main",
                    "scenario": "s",
                    **good,
                    "metrics": {"cycles_per_s": 100.0, "p90_ms": 9},
                }
            )
            rows.append(
                {
                    "round": round_,
                    "build": "pr",
                    "scenario": "s",
                    **good,
                    "metrics": {"cycles_per_s": 80.0 + round_, "p90_ms": 9},
                }
            )
        table = bench.compare(rows, bench.PRIMARY)
        self.assertEqual(len(table), 1, "only the primary metrics")
        self.assertEqual(
            (table[0]["base"], table[0]["test"], table[0]["rounds"]),
            ("main", "pr", 3),
        )
        self.assertTrue(table[0]["significant"])
        self.assertEqual(len(bench.compare(rows)), 2)
        text = bench.format_table(table)
        self.assertIn("| s | cycles_per_s | 0.810 |", text)
        self.assertIn("**changed**", text)
        # A flagged measurement drops its round; a later valid one of the same round counts instead.
        flagged = rows + [
            {
                "round": 3,
                "build": "main",
                "scenario": "s",
                **good,
                "metrics": {"cycles_per_s": 100.0},
            },
            {
                "round": 3,
                "build": "pr",
                "scenario": "s",
                **good,
                "interaction_failures": 2,
                "metrics": {"cycles_per_s": 10.0},
            },
            {
                "round": 2,
                "build": "pr",
                "scenario": "s",
                "error": "Bench tiles not ready",
            },
            # gfxinfo's stats restarted mid-window (seen on a Pixel 5 while typing).
            {
                "round": 4,
                "build": "main",
                "scenario": "s",
                **good,
                "metrics": {"cycles_per_s": 100.0},
            },
            {
                "round": 4,
                "build": "pr",
                "scenario": "s",
                **good,
                "stats_reset": True,
                "metrics": {"cycles_per_s": 90.0, "frames_per_s": -831.0},
            },
        ]
        table = bench.compare(flagged, bench.PRIMARY)
        self.assertEqual((table[0]["rounds"], table[0]["excluded"]), (2, 3))
        self.assertIn("2, 3 excluded", bench.format_table(table))
        retried = flagged + [
            {
                "round": 2,
                "build": "pr",
                "scenario": "s",
                **good,
                "metrics": {"cycles_per_s": 82.0},
            }
        ]
        self.assertEqual(bench.compare(retried, bench.PRIMARY)[0]["rounds"], 3)
        # A row measured before stats_reset existed: its negative frames say the same.
        legacy = {
            "round": 0,
            "build": "pr",
            "scenario": "s",
            **good,
            "metrics": {"cycles_per_s": 90.0, "frames_per_s": -831.0},
        }
        self.assertFalse(bench.valid(legacy))
        self.assertEqual(
            bench.flagged([legacy]), ["- s pr round 0: gfxinfo stats reset"]
        )
        notes = bench.flagged(flagged)
        self.assertEqual(
            notes,
            [
                "- s pr round 3: 2 failed steps",
                "- s pr round 2: Bench tiles not ready",
                "- s pr round 4: gfxinfo stats reset",
            ],
        )
        with self.assertRaises(ValueError):
            bench.compare([r for r in rows if r["build"] == "main"])

    def test_a_change_counts_only_beyond_the_a_a_runs_noise(self):
        aa = [
            {
                "scenario": "s",
                "metric": "cycles_per_s",
                "ratio": 1.0,
                "low": 0.98,
                "high": 1.01,
                "significant": False,
            },
            {
                "scenario": "loud",
                "metric": "cycles_per_s",
                "ratio": 1.0,
                "low": 0.95,
                "high": 1.06,
                "significant": False,
            },
        ]
        floor = bench.noise_floor(aa)
        self.assertAlmostEqual(
            floor[("s", "cycles_per_s")], abs(math.log(0.98))
        )
        table = [
            {
                "scenario": "s",
                "metric": "cycles_per_s",
                "ratio": 0.97,
                "low": 0.96,
                "high": 0.98,
                "rounds": 4,
                "significant": True,
            },
            {
                "scenario": "s",
                "metric": "cycles_per_s",
                "ratio": 0.99,
                "low": 0.985,
                "high": 0.995,
                "rounds": 4,
                "significant": True,
            },
            {
                "scenario": "loud",
                "metric": "cycles_per_s",
                "ratio": 0.9,
                "low": 0.85,
                "high": 0.95,
                "rounds": 4,
                "significant": True,
            },
            {
                "scenario": "new",
                "metric": "cycles_per_s",
                "ratio": 0.9,
                "low": 0.85,
                "high": 0.95,
                "rounds": 4,
                "significant": True,
            },
        ]
        judged = bench.apply_noise(table, floor)
        self.assertEqual(
            [row["significant"] for row in judged],
            [True, False, True, False],
            "1% is within s's 2% A/A noise; a scenario without an A/A reading can't be decided",
        )
        self.assertEqual(
            [row["noisy"] for row in judged], [False, False, True, True]
        )
        text = bench.format_table(judged)
        self.assertIn("| ±2.0% | **changed** |", text)
        self.assertIn(
            "| loud | cycles_per_s | 0.900 | 0.850–0.950 | 4 | ±6.0% | **changed** noisy |",
            text,
        )

    def test_every_build_turn_starts_fresh_and_compiled_then_seeds_the_bench_desktop(
        self,
    ):
        class Phone:
            def __init__(self, outcome, silent=0, compiled="Success"):
                (
                    self.outcome,
                    self.silent,
                    self.compiled,
                    self.calls,
                    self.requests,
                ) = outcome, silent, compiled, [], 0
                self.status = "none\nfailures 0\n"
                self.commands = []

            def installed_sha(self):
                return "digest"

            def run(self, *args, **kwargs):
                self.calls.append(("run",) + args)
                return ""

            def shell(self, command, check=False, timeout=None):
                self.calls.append(
                    ("shell", command.split()[0], command.split()[1])
                )
                self.commands.append(command)
                return (
                    self.compiled
                    if command.startswith("cmd package compile")
                    else ""
                )

            def bench(self, *args):
                self.calls.append(args)
                if self.silent:
                    self.silent -= 1
                    return ""  # the service has not started yet
                if args[0] == "status":
                    return self.status
                self.requests += 1
                refused = "" if self.outcome == "ok" else ": refused"
                self.status = f"{self.outcome} {self.requests}{refused}\nfailures {int(bool(refused))}\n"
                return f"queued {self.requests}\n"

            def bench_raw(self, *args):
                return self.bench(*args)

        host = mock.Mock(session="perf")
        phone = Phone("ok", silent=2)
        with mock.patch.object(bench.time, "sleep"):
            bench.prepare_build(
                phone, host, Path("app.apk"), "digest", "test-host"
            )
        self.assertEqual(
            [c for c in phone.calls if c[0] != "status"],
            [
                ("shell", "am", "force-stop"),
                ("shell", "cmd", "package"),
                ("shell", "am", "start"),
                ("seed", "test-host", "perf"),
            ],
            "an installed build is still restarted and compiled",
        )
        self.assertIn(
            f"am start -W --activity-clear-task -n {bench.ACTIVITY}",
            phone.commands,
            "a screen another app left in the app's task never comes back over it",
        )
        host.prune.assert_called_once()
        # A second phone seeds its own session.
        other = Phone("ok")
        with mock.patch.object(bench.time, "sleep"):
            bench.prepare_build(
                other,
                mock.Mock(session="perf2"),
                Path("app.apk"),
                "digest",
                "test-host",
            )
        self.assertIn(("seed", "test-host", "perf2"), other.calls)
        with (
            mock.patch.object(bench.time, "sleep"),
            self.assertRaisesRegex(
                RuntimeError,
                "seeding the bench desktop failed: failed 1: refused$",
            ),
        ):
            bench.prepare_build(
                Phone("failed"), host, Path("app.apk"), "digest", "test-host"
            )
        with self.assertRaisesRegex(RuntimeError, "compiling the build failed"):
            bench.prepare_build(
                Phone("ok", compiled="Failure"),
                host,
                Path("app.apk"),
                "digest",
                "test-host",
            )
        with self.assertRaisesRegex(RuntimeError, "did not answer"):
            bench.prepare_build(
                Phone("ok", silent=99),
                host,
                Path("app.apk"),
                "digest",
                "test-host",
                timeout=0,
            )
        self.assertEqual(bench.parse_failures("ok 3\nfailures 2\n"), 2)
        self.assertIsNone(bench.parse_failures(""))

    def test_prepare_build_verifies_the_installed_apk_matches_the_target_package(
        self,
    ):
        class InstallingPhone:
            def __init__(self, shas, pkg=bench.PKG):
                self.shas = list(shas)
                self.pkg = pkg
                self.commands = []

            def installed_sha(self):
                return self.shas.pop(0) if len(self.shas) > 1 else self.shas[0]

            def run(self, *args, **kwargs):
                self.commands.append(("run", *args))
                return ""

            def shell(self, command, check=False, timeout=None):
                self.commands.append(("shell", command))
                return (
                    "Success"
                    if command.startswith("cmd package compile")
                    else ""
                )

            def bench(self, *args):
                return (
                    "ok 1\nfailures 0\n"
                    if args[0] == "status"
                    else "queued 1\n"
                )

            def bench_raw(self, *args):
                return self.bench(*args)

        host = mock.Mock(session="perf")
        matched = InstallingPhone(["old", "new-sha"])
        with mock.patch.object(bench.time, "sleep"):
            bench.prepare_build(
                matched, host, Path("app.apk"), "new-sha", "test-host"
            )
        self.assertIn(("run", "install", "-r", "app.apk"), matched.commands)
        self.assertIn(
            (
                "shell",
                "am start -W --activity-clear-task -n com.tntmux.dev/com.tntmux.MainActivity",
            ),
            matched.commands,
        )
        # Installing a com.tntmux APK when targeting com.tntmux.dev leaves com.tntmux.dev unchanged.
        mismatched = InstallingPhone(["old", "old"])
        with self.assertRaisesRegex(
            RuntimeError, r"installed APK does not match com\.tntmux\.dev"
        ):
            bench.prepare_build(
                mismatched, host, Path("release.apk"), "new-sha", "test-host"
            )
        # Targeting com.tntmux explicitly uses its shorthand activity component.
        prod = InstallingPhone(["prod-sha"], pkg="com.tntmux")
        with mock.patch.object(bench.time, "sleep"):
            bench.prepare_build(
                prod, host, Path("release.apk"), "prod-sha", "test-host"
            )
        self.assertIn(
            (
                "shell",
                "am start -W --activity-clear-task -n com.tntmux/.MainActivity",
            ),
            prod.commands,
        )

    def test_measure_forwards_the_target_package_to_profile_app(self):
        captured = {}

        class FakeProc:
            returncode = 0

            def poll(self):
                return 0

            def communicate(self, timeout=None):
                return "", ""

        def fake_popen(cmd, **kwargs):
            captured["cmd"] = cmd
            ready = Path(cmd[cmd.index("--ready-file") + 1])
            ready.touch()
            out = Path(cmd[cmd.index("-o") + 1])
            (out / "result.json").write_text(json.dumps(result()))
            return FakeProc()

        adb = mock.Mock(serial="SER", pkg="com.tntmux.dev")
        with (
            tempfile.TemporaryDirectory() as tmp,
            mock.patch.object(
                bench.subprocess, "Popen", side_effect=fake_popen
            ),
        ):
            bench.measure(adb, "lbl", Path(tmp) / "out", 5, lambda: None)
        self.assertIn("--package", captured["cmd"])
        self.assertEqual(
            captured["cmd"][captured["cmd"].index("--package") + 1],
            "com.tntmux.dev",
        )

    def test_components_and_package_flag_defaults_and_overrides(self):
        self.assertEqual(
            bench.service_component("com.tntmux"),
            "com.tntmux/.WorkspaceService",
        )
        self.assertEqual(
            bench.service_component("com.tntmux.dev"),
            "com.tntmux.dev/com.tntmux.WorkspaceService",
        )
        self.assertEqual(
            bench.activity_component("com.tntmux"),
            "com.tntmux/.MainActivity",
        )
        self.assertEqual(
            bench.activity_component("com.tntmux.dev"),
            "com.tntmux.dev/com.tntmux.MainActivity",
        )
        for argv in (
            [
                "run",
                "--build",
                "A=a",
                "--suite",
                "smoke",
                "--host",
                "h",
                "--app-host",
                "h",
            ],
            ["doctor", "--host", "h"],
            ["proofs", "--host", "h", "--app-host", "h"],
            ["soak", "--host", "h", "--app-host", "h"],
        ):
            self.assertEqual(
                bench.parser().parse_args(argv).package, "com.tntmux.dev"
            )
            self.assertEqual(
                bench.parser()
                .parse_args([*argv, "--package", "com.tntmux"])
                .package,
                "com.tntmux",
            )

    def test_the_desktop_must_hold_exactly_the_slot_tiles_and_is_seeded_again_otherwise(
        self,
    ):
        class Phone:
            def __init__(self, listings):
                self.listings, self.calls, self.seeded, self.layouts = (
                    listings,
                    [],
                    [],
                    [],
                )

            def bench(self, *args):
                self.calls.append(args[0])
                if args[0] == "seed":
                    self.seeded.append(args[1:])
                if args[0] == "layout":
                    self.layouts.append(json.loads(base64.b64decode(args[1])))
                if args[0] == "tiles":
                    return (
                        self.listings[0]
                        if len(self.listings) == 1
                        else self.listings.pop(0)
                    )
                if args[0] in ("seed", "layout"):
                    return "queued 1\n"
                return "ok 1\nfailures 0\n"

            def bench_raw(self, *args):
                return self.bench(*args)

        live = "".join(
            f"t{slot} window={10 + slot} state=Live grid=80x24\n"
            for slot in range(5)
        )
        with mock.patch.object(bench.time, "sleep"):
            self.assertEqual(
                bench.slot_tiles(Phone([live]), SLOT_WINDOWS, "h", 5, "perf"),
                {s: f"t{s}" for s in range(5)},
            )
            extra = Phone([live + "t9 window=30 state=Live grid=80x24\n", live])
            self.assertEqual(
                bench.slot_tiles(extra, SLOT_WINDOWS, "h", 5, "perf2")[0], "t0"
            )
            self.assertIn(
                "seed",
                extra.calls,
                "a sixth tile (a left-over window) is seeded away",
            )
            self.assertEqual(
                extra.seeded, [("h", "perf2")], "with the phone's own session"
            )
            attaching = live.replace(
                "t4 window=14 state=Live", "t4 window=14 state=Attaching"
            )
            with self.assertRaisesRegex(RuntimeError, "Bench tiles not ready"):
                bench.slot_tiles(
                    Phone([attaching]), SLOT_WINDOWS, "h", 0, "perf"
                )
            # A tile connects only once shown: one the last turn's layout left off
            # screen is shown with the others, and only when asked, never over a scenario's layout.
            offscreen = Phone([attaching, attaching, live])
            self.assertEqual(
                bench.slot_tiles(
                    offscreen, SLOT_WINDOWS, "h", 5, "perf", show=True
                )[4],
                "t4",
            )
            self.assertEqual(
                offscreen.seeded, [], "the five tiles are there: no seed"
            )
            self.assertEqual(len(offscreen.layouts), 1)
            shown = offscreen.layouts[0]
            self.assertEqual(
                sorted(tile["window"] for tile in shown["tiles"]),
                sorted(SLOT_WINDOWS.values()),
            )
            self.assertTrue(
                all(
                    tile["x"] + tile["width"] <= 1000
                    and tile["y"] + tile["height"] <= 1000
                    for tile in shown["tiles"]
                ),
                shown,
            )
            kept = Phone([attaching, live])
            bench.slot_tiles(kept, SLOT_WINDOWS, "h", 5, "perf")
            self.assertEqual(
                kept.layouts, [], "without show, the scenario's layout stays"
            )
            refused = Phone([attaching])
            refused.bench = lambda *args, _bench=refused.bench: (
                "failed 1: A layout window has no tile on the desktop\n"
                if args[0] == "status" and refused.layouts
                else _bench(*args)
            )
            with self.assertRaisesRegex(
                RuntimeError, "showing the Bench tiles failed"
            ):
                bench.slot_tiles(
                    refused, SLOT_WINDOWS, "h", 5, "perf", show=True
                )

    def test_interactions_count_failed_steps_and_keep_going(self):
        host = mock.Mock()
        host.call.side_effect = [mock.Mock(returncode=1)] + [
            mock.Mock(returncode=0)
        ] * 50
        action = {
            "kind": "tmux",
            "every": 0.01,
            "commands": [["tmux", "split-window"]],
        }
        interaction = bench.Interaction(
            action, mock.Mock(), host, lambda part: part, 1
        )
        interaction.start()
        bench.wait_for(lambda: host.call.call_count >= 3, 5, step=0.01)
        interaction.stop()
        self.assertEqual(interaction.failures, 1)
        self.assertGreaterEqual(
            host.call.call_count, 3, "steps after a failure still run"
        )
        idle = bench.Interaction(None, mock.Mock(), host, lambda part: part, 1)
        idle.stop()  # never started: nothing to join
        self.assertEqual(idle.failures, 0)

    def test_errors_are_recorded_without_tool_text_that_can_name_the_host(self):
        self.assertEqual(
            bench.describe(RuntimeError("Bench tiles not ready")),
            "Bench tiles not ready",
        )
        failed = bench.subprocess.CalledProcessError(
            255, ["ssh", "secret-host.example", "tmux"]
        )
        self.assertEqual(bench.describe(failed), "CalledProcessError")
        self.assertEqual(
            bench.describe(
                bench.subprocess.TimeoutExpired(
                    ["ssh", "secret-host.example"], 60
                )
            ),
            "TimeoutExpired",
        )

    def test_tiles_and_temperatures_parse(self):
        tiles = bench.parse_tiles(
            "t-1 window=10 state=Live grid=80x24\nt-2 window=11 state=Attaching grid=-\nno tiles\n"
        )
        self.assertEqual(tiles, {10: ("t-1", "Live"), 11: ("t-2", "Attaching")})
        dumped = "SERVICE com.tntmux/.WorkspaceService 385877f pid=1 user=0\n  Client:\n    queued 3\n"
        self.assertEqual(bench.bench_reply(dumped), "queued 3\n")
        self.assertEqual(
            bench.bench_reply("t-1 window=10 state=Live grid=80x24\n"),
            "t-1 window=10 state=Live grid=80x24\n",
        )
        self.assertEqual(
            bench.parse_battery("  level: 100\n  temperature: 295\n"), 29.5
        )
        self.assertIsNone(bench.parse_battery("nothing"))


class Failures(unittest.TestCase):
    """What a failed call records: the adb command and its tool, or that a host command failed, never arguments."""

    def test_adb_calls_name_their_command_when_they_time_out_or_fail(self):
        adb = bench.Adb.__new__(bench.Adb)
        adb.base = ["adb", "-s", "serial"]
        with mock.patch.object(
            bench.subprocess,
            "run",
            side_effect=bench.subprocess.TimeoutExpired(["adb"], 120),
        ):
            with self.assertRaises(RuntimeError) as raised:
                adb.shell(
                    "dumpsys activity service x --bench seed secret-host.example perf"
                )
        self.assertEqual(
            str(raised.exception), "adb shell dumpsys timed out after 120 s"
        )
        with mock.patch.object(
            bench.subprocess,
            "run",
            side_effect=bench.subprocess.CalledProcessError(1, ["adb"]),
        ):
            with self.assertRaises(RuntimeError) as raised:
                adb.run("install", "-r", "/secret/path.apk")
        self.assertEqual(str(raised.exception), "adb install failed (1)")
        host = bench.Host("secret-host.example")
        with mock.patch.object(
            bench.subprocess,
            "run",
            side_effect=bench.subprocess.TimeoutExpired(["ssh"], 60),
        ):
            with self.assertRaises(RuntimeError) as raised:
                host.run("tmux -V")
        self.assertNotIn("secret-host", str(raised.exception))
        self.assertEqual(
            bench.describe(raised.exception),
            "a test host command timed out after 60 s",
        )

    def test_each_phone_has_its_own_tmux_session_on_the_host(self):
        host = bench.Host("secret-host.example", session="perf2")
        sent = []
        with mock.patch.object(
            host,
            "run",
            side_effect=lambda command, check=True, timeout=60: (
                sent.append(command) or "w0 @7\nw9 @8\n"
            ),
        ):
            self.assertEqual(host.windows(), {"w0": 7, "w9": 8})
            host.workloads([(0, "ink", {}), (1, "scroll", {"lps": 20})])
            host.prune()
            host.extra_window("extra")
        self.assertEqual(
            sent[0],
            "tmux list-windows -t =perf2 -F '#{window_name} #{window_id}'",
        )
        self.assertEqual(
            sent[1],
            "python3 tntmux-perf2/gen.py session --session perf2 run 0 ink && "
            "python3 tntmux-perf2/gen.py session --session perf2 run 1 scroll --lps=20",
        )
        self.assertIn("tmux kill-window -t =perf2:w9", sent)
        self.assertTrue(
            sent[-1].startswith("tmux new-window -d -t =perf2: -n extra ")
        )
        self.assertEqual(
            (bench.Host("h").session, bench.Host("h").directory),
            ("perf", "tntmux-perf"),
        )
        # Each phone's generator in its own directory, copied then renamed into place.
        self.assertEqual(host.directory, "tntmux-perf2")
        sent.clear()
        with (
            mock.patch.object(
                host,
                "run",
                side_effect=lambda command, check=True, timeout=60: (
                    sent.append(command) or ""
                ),
            ),
            mock.patch.object(bench.subprocess, "run") as copied,
        ):
            host.prepare()
        self.assertTrue(
            copied.call_args.args[0][-1].endswith(":tntmux-perf2/gen.py.new")
        )
        self.assertEqual(
            sent,
            [
                "mkdir -p tntmux-perf2",
                "mv -f tntmux-perf2/gen.py.new tntmux-perf2/gen.py",
                "python3 tntmux-perf2/gen.py session --session perf2 ensure",
            ],
        )
        args = bench.parser().parse_args(
            [
                "run",
                "--build",
                "A=a",
                "--suite",
                "smoke",
                "--host",
                "h",
                "--app-host",
                "h",
                "--session",
                "perf2",
            ]
        )
        self.assertEqual((args.session, args.host_dir), ("perf2", None))
        for bad in ("a.b", "-x", "", "a b"):
            with self.assertRaises(ValueError):
                bench.Host("h", session=bad)
            with (
                mock.patch.object(
                    sys, "stderr", new=__import__("io").StringIO()
                ),
                self.assertRaises(SystemExit),
            ):
                bench.parser().parse_args(
                    [
                        "run",
                        "--build",
                        "A=a",
                        "--suite",
                        "smoke",
                        "--host",
                        "h",
                        "--app-host",
                        "h",
                        "--session",
                        bad,
                    ]
                )
        # The suite names no session itself: its tmux steps take the phone's.
        self.assertNotIn("=perf", json.dumps(bench.load_suite()))
        self.assertEqual(
            bench.substitute(
                "={session}:w2.{top-left}", {}, {}, session="perf2"
            ),
            "=perf2:w2.{top-left}",
        )
        self.assertEqual(bench.substitute("={session}:w2", {}, {}), "=perf:w2")

    def test_an_action_not_queued_is_waited_for_if_status_shows_it_else_sent_once_more(
        self,
    ):
        class FakeAdb:
            """Raw dumpsys replies to the action, and `--bench status` replies in order."""

            def __init__(self, replies, statuses):
                self.replies, self.statuses = list(replies), list(statuses)
                self.sent = 0

            def bench_raw(self, *args):
                self.sent += 1
                return self.replies.pop(0)

            def bench(self, *args):
                assert args == ("status",)
                return (
                    self.statuses.pop(0)
                    if self.statuses
                    else "ok 4\nfailures 0\n"
                )

        header = "SERVICE com.tntmux/.WorkspaceService 1 pid=123\n  Client:\n"
        with mock.patch.object(bench.time, "sleep"):
            # Empty, nothing queued since: sent again.
            adb = FakeAdb(
                ["", header + "  queued 4\n"],
                ["ok 3\nfailures 0\n", "ok 3\nfailures 0\n"],
            )
            self.assertEqual(
                bench.bench_action(adb, "seed", "secret-host.example", "perf"),
                "ok 4\nfailures 0",
            )
            self.assertEqual(adb.sent, 2)
            # The dump timed out but the app queued it: waited for, never sent twice.
            adb = FakeAdb(
                [
                    "Failure while dumping the service: java.io.IOException: Timeout\n"
                ],
                ["ok 3\nfailures 0\n", "running 4\nfailures 0\n"],
            )
            self.assertEqual(
                bench.bench_action(adb, "layout", "e30="), "ok 4\nfailures 0"
            )
            self.assertEqual(adb.sent, 1)
            for raw, kind in (
                ("", "no output"),
                ("SERVICE com.tntmux/.x 1 pid=(not running)\n", "not running"),
                (
                    "Failure while dumping the service: java.io.IOException: Timeout\n",
                    "dump timeout",
                ),
                ("No services match: com.tntmux/.x\n", "no service"),
                (header, "empty"),
                (header + "  bench: Unknown bench command\n  usage\n", "usage"),
                (
                    header + "  a\n  secret-host.example\n  c\n",
                    "unexpected, 3 lines",
                ),
            ):
                with self.assertRaises(RuntimeError) as raised:
                    bench.bench_action(
                        FakeAdb([raw, raw], ["ok 3\n"] * 2),
                        "seed",
                        "secret-host.example",
                        "perf",
                    )
                self.assertEqual(
                    str(raised.exception), f"bench seed not accepted ({kind})"
                )

    def test_a_timed_out_call_while_stopping_counts_as_a_failed_step(self):
        class Touch:
            def poll(self):
                return 0

            def wait(self, timeout=None):
                return 0

        class FailingAdb:
            def shell(self, command, check=False, timeout=None):
                raise RuntimeError("adb shell pkill timed out after 30 s")

        interaction = bench.Interaction(
            None, FailingAdb(), None, lambda part: part, 1.0
        )
        interaction.touch = Touch()
        interaction.stop()
        self.assertEqual(interaction.failures, 1)


class Run(unittest.TestCase):
    """The run loop with the phone and host faked: order, resume, and no host name in any output."""

    def test_a_run_puts_whole_pixel_rows_back_as_it_found_them(self):
        class FakeAdb:
            whole = "on"
            answers = True
            started = 0

            def __init__(self, serial, pkg=bench.PKG):
                self.serial = serial
                self.pkg = pkg

            def model(self):
                return "Pixel 5"

            def bench(self, *args):
                assert args == ("status",)
                if not FakeAdb.answers:
                    return ""
                return "ok 1\nfailures 0\n" + (
                    f"wholePixelRows {FakeAdb.whole}\n" if FakeAdb.whole else ""
                )

            def shell(self, command, check=False):
                assert command.startswith("am start")
                FakeAdb.started += 1
                FakeAdb.answers = True
                return ""

        def scenario(adb, host, suite, name, round_, build, digest, out, args):
            if FakeAdb.whole:
                FakeAdb.whole = "on" if name.endswith("_f") else "off"
            if name == "flood_f" and interrupt == "ctrl-c":
                FakeAdb.answers = False  # as if the app stopped too
                raise KeyboardInterrupt
            if name == "flood_f" and interrupt == "term":
                hup_during.append(signal.getsignal(signal.SIGHUP))
                os.kill(os.getpid(), signal.SIGTERM)
            return {
                "round": round_,
                "build": build,
                "apk": digest,
                "scenario": name,
                "error": "faked",
            }

        interrupt = None
        hup_during = []

        def run(found, name, *scenarios, resume=None):
            FakeAdb.whole = found
            sent = []
            with (
                mock.patch.object(bench, "Adb", FakeAdb),
                mock.patch.object(bench, "Host"),
                mock.patch.object(bench, "prepare_build"),
                mock.patch.object(bench, "run_scenario", scenario),
                mock.patch.object(
                    bench,
                    "bench_action",
                    side_effect=lambda adb, *a: sent.append(a) or "ok 9",
                ),
                mock.patch.object(bench.time, "sleep"),
                mock.patch.object(
                    sys, "stdout", new=__import__("io").StringIO()
                ),
                mock.patch.object(
                    sys, "stderr", new=__import__("io").StringIO()
                ),
            ):
                args = bench.parser().parse_args(
                    [
                        "run",
                        "--build",
                        f"A={apk}",
                        "--suite",
                        "smoke",
                        "--host",
                        "h",
                        "--app-host",
                        "h",
                        "--rounds",
                        "1",
                        "--name",
                        name,
                        *[
                            part
                            for name in scenarios
                            for part in ("--scenario", name)
                        ],
                        *(["--resume", str(resume)] if resume else []),
                    ]
                )
                try:
                    self.assertEqual(bench.command_run(args), 0)
                finally:
                    self.calls = [
                        (command, json.loads(base64.b64decode(encoded)))
                        for command, encoded in sent
                    ]
            return self.calls

        put_back = {
            "x": 0,
            "y": 0,
            "zoom": 1,
            "tiles": [],
            "wholePixelRows": False,
        }
        with (
            tempfile.TemporaryDirectory() as state,
            mock.patch.dict(os.environ, {"XDG_STATE_HOME": state}),
        ):
            apk = Path(state) / "app.apk"
            apk.write_bytes(b"apk")
            runs = Path(state) / "tntmux" / "bench"

            def folder(name):
                return next(runs.glob(f"*-{name}"))

            # The last scenario left the setting on; the run puts back what it found, moving no tile,
            # and keeps what it found with the run.
            self.assertEqual(
                run("off", "off", "scroll_20", "scroll_20_f"),
                [("layout", put_back)],
            )
            self.assertEqual(
                (folder("off") / "whole-pixel-rows").read_text(), "off\n"
            )
            self.assertEqual(
                run("on", "on", "scroll_20", "scroll_20_f"),
                [("layout", {**put_back, "wholePixelRows": True})],
            )
            # A build without the setting is left alone.
            self.assertEqual(run(None, "older", "scroll_20", "scroll_20_f"), [])
            # Stopped with the setting on and the app gone, it starts the app and still puts the setting back.
            interrupt = "ctrl-c"
            with self.assertRaises(KeyboardInterrupt):
                run("off", "cut", "scroll_20", "flood_f")
            self.assertEqual(
                (FakeAdb.started, self.calls), (1, [("layout", put_back)])
            )
            # A resumed run puts back what the run first found, kept with it, not what it finds now
            # (the setting left on by a run whose restore never ran).
            interrupt = None
            self.assertEqual(
                run("on", "cut", "scroll_20", "flood_f", resume=folder("cut")),
                [("layout", put_back)],
            )
            # SIGTERM (a timeout) exits through the restore and leaves the handlers as they were;
            # an ignored SIGHUP (nohup) stays ignored during the run.
            interrupt = "term"
            before = signal.getsignal(signal.SIGTERM)
            previous_hup = signal.signal(signal.SIGHUP, signal.SIG_IGN)
            try:
                with self.assertRaises(SystemExit) as stopped:
                    run("off", "term", "scroll_20", "flood_f")
                self.assertEqual(
                    (stopped.exception.code, self.calls),
                    (128 + signal.SIGTERM, [("layout", put_back)]),
                )
                self.assertEqual(hup_during, [signal.SIG_IGN])
                self.assertEqual(
                    (
                        signal.getsignal(signal.SIGTERM),
                        signal.getsignal(signal.SIGHUP),
                    ),
                    (before, signal.SIG_IGN),
                )
            finally:
                signal.signal(signal.SIGHUP, previous_hup)

    def test_a_run_alternates_builds_resumes_and_never_writes_the_host(self):
        host_name = "secret-host.example"
        measured = []

        class FakeAdb:
            def __init__(self, serial, pkg=bench.PKG):
                self.serial = serial
                self.pkg = pkg

            def model(self):
                return "Pixel 5"

            def bench(self, *args):
                if args[0] == "tiles":
                    return "".join(
                        f"t{slot} window={10 + slot} state=Live grid=80x24\n"
                        for slot in range(5)
                    )
                return "ok 1\nfailures 0\n"

            def shell(self, command, check=False):
                if command != "dumpsys activity activities":
                    return ""
                # The window just measured closed with the app in front, or under another app's screen.
                resumed = (
                    "com.android.settings/.Settings$AppNotificationSettingsActivity"
                    if measured[-1] in covered
                    else bench.activity_component(self.pkg)
                )
                return f"    topResumedActivity=ActivityRecord{{1eab871 u0 {resumed} t736}}\n"

            def size(self):
                return 1080, 2340

            def run(self, *args, **kwargs):
                return ""

        class FakeHost:
            sessions = []

            def __init__(self, target, directory, session):
                self.target = target
                FakeHost.sessions.append(session)

            def prepare(self):
                pass

            def run(self, command, check=True):
                return ""

        reset = set()
        covered = set()

        def fake_measure(adb, label, out, seconds, on_open):
            measured.append(label)
            out.mkdir(
                parents=True, exist_ok=True
            )  # as measure() does: a resume measures into the same folder
            measurement = {**result(), "stats_reset": label in reset}
            (out / "result.json").write_text(json.dumps(measurement))
            return measurement

        with tempfile.TemporaryDirectory() as state:
            apk = Path(state) / "app.apk"
            apk.write_bytes(b"apk")
            patches = [
                mock.patch.object(bench, "Adb", FakeAdb),
                mock.patch.object(bench, "Host", FakeHost),
                mock.patch.object(bench, "measure", fake_measure),
                mock.patch.object(bench, "prepare_build"),
                mock.patch.object(
                    bench,
                    "set_scenario",
                    return_value=bench.Setup(
                        {s: f"t{s}" for s in range(5)}, WINDOWS, True, 30.0
                    ),
                ),
                mock.patch.object(bench.time, "sleep"),
                mock.patch.dict(os.environ, {"XDG_STATE_HOME": state}),
            ]
            patches += [
                mock.patch.object(
                    sys, "stdout", new=__import__("io").StringIO()
                ),
                mock.patch.object(
                    sys, "stderr", new=__import__("io").StringIO()
                ),
            ]
            for patch in patches:
                patch.start()
            try:
                args = bench.parser().parse_args(
                    [
                        "run",
                        "--build",
                        f"A={apk}",
                        "--build",
                        f"B={apk}",
                        "--suite",
                        "smoke",
                        "--host",
                        host_name,
                        "--app-host",
                        host_name,
                        "--rounds",
                        "2",
                        "--name",
                        "aa",
                        "--session",
                        "perf2",
                    ]
                )
                self.assertEqual(bench.command_run(args), 0)
                self.assertEqual(
                    FakeHost.sessions,
                    ["perf2"],
                    "the run's host gets the phone's session",
                )
                run = next((Path(state) / "tntmux" / "bench").iterdir())
                rows = [
                    json.loads(line)
                    for line in (run / "measurements.jsonl")
                    .read_text()
                    .splitlines()
                ]
                self.assertEqual(
                    [(r["round"], r["build"], r["scenario"]) for r in rows],
                    [
                        (0, "A", "ink_alone"),
                        (0, "A", "agents_overview"),
                        (0, "B", "ink_alone"),
                        (0, "B", "agents_overview"),
                        (1, "B", "ink_alone"),
                        (1, "B", "agents_overview"),
                        (1, "A", "ink_alone"),
                        (1, "A", "agents_overview"),
                    ],
                )
                # Resuming measures nothing already measured.
                measured.clear()
                args = bench.parser().parse_args(
                    [
                        "run",
                        "--build",
                        f"A={apk}",
                        "--build",
                        f"B={apk}",
                        "--suite",
                        "smoke",
                        "--host",
                        host_name,
                        "--app-host",
                        host_name,
                        "--rounds",
                        "2",
                        "--resume",
                        str(run),
                    ]
                )
                self.assertEqual(bench.command_run(args), 0)
                self.assertEqual(measured, [])
                self.assertTrue(all(bench.valid(row) for row in rows))
                # A resume measures a round again for both builds when either one doesn't count.
                log = run / "measurements.jsonl"
                self.assertEqual(len(bench.done_keys(log, ["A", "B"])), 8)
                with log.open("a") as handle:
                    handle.write(
                        json.dumps({**rows[0], "cooled": False}) + "\n"
                    )
                self.assertNotIn(
                    (0, "B", "ink_alone"), bench.done_keys(log, ["A", "B"])
                )
                self.assertEqual(len(bench.done_keys(log, ["A", "B"])), 6)
                log.write_text("".join(json.dumps(row) + "\n" for row in rows))
                self.assertEqual(
                    bench.command_compare(
                        bench.parser().parse_args(["compare", str(run)])
                    ),
                    0,
                )
                # A cut-off last line is skipped; resuming with other builds or rounds is refused.
                with (run / "measurements.jsonl").open("a") as handle:
                    handle.write('{"round": 1, "bui')
                self.assertEqual(
                    len(bench.read_rows(run / "measurements.jsonl")), 8
                )
                with self.assertRaises(SystemExit):
                    bench.command_run(
                        bench.parser().parse_args(
                            [
                                "run",
                                "--build",
                                f"A={apk}",
                                "--suite",
                                "smoke",
                                "--host",
                                host_name,
                                "--app-host",
                                host_name,
                                "--rounds",
                                "2",
                                "--resume",
                                str(run),
                            ]
                        )
                    )
                # --scenario picks scenarios out of the suite; a window whose gfxinfo stats
                # restarted is kept but doesn't count.
                measured.clear()
                reset.add("pinch-A-r0")
                args = bench.parser().parse_args(
                    [
                        "run",
                        "--build",
                        f"A={apk}",
                        "--suite",
                        "full",
                        "--host",
                        host_name,
                        "--app-host",
                        host_name,
                        "--rounds",
                        "1",
                        "--name",
                        "one",
                        "--scenario",
                        "pinch",
                    ]
                )
                self.assertEqual(bench.command_run(args), 0)
                self.assertEqual(measured, ["pinch-A-r0"])
                one = next(
                    path
                    for path in (Path(state) / "tntmux" / "bench").iterdir()
                    if path.name.endswith("-one")
                )
                pinch = bench.read_rows(one / "measurements.jsonl")[-1]
                self.assertTrue(pinch["stats_reset"])
                self.assertFalse(bench.valid(pinch))
                # A window that closed under another app's screen measured the app hidden: it doesn't count,
                # says why, and a resume measures it again.
                measured.clear()
                covered.add("pan-A-r0")
                args = bench.parser().parse_args(
                    [
                        "run",
                        "--build",
                        f"A={apk}",
                        "--suite",
                        "full",
                        "--host",
                        host_name,
                        "--app-host",
                        host_name,
                        "--rounds",
                        "1",
                        "--name",
                        "covered",
                        "--scenario",
                        "pan",
                    ]
                )
                self.assertEqual(bench.command_run(args), 0)
                hidden = next(
                    path
                    for path in (Path(state) / "tntmux" / "bench").iterdir()
                    if path.name.endswith("-covered")
                )
                pan = bench.read_rows(hidden / "measurements.jsonl")[-1]
                self.assertIs(pan["app_in_front"], False)
                self.assertFalse(bench.valid(pan))
                self.assertEqual(
                    bench.flagged([pan]),
                    ["- pan A round 0: app not in front after"],
                )
                covered.clear()
                resume = bench.parser().parse_args(
                    [
                        "run",
                        "--build",
                        f"A={apk}",
                        "--suite",
                        "full",
                        "--host",
                        host_name,
                        "--app-host",
                        host_name,
                        "--rounds",
                        "1",
                        "--scenario",
                        "pan",
                        "--resume",
                        str(hidden),
                    ]
                )
                self.assertEqual(bench.command_run(resume), 0)
                self.assertEqual(measured, ["pan-A-r0", "pan-A-r0"])
                self.assertTrue(
                    bench.valid(
                        bench.read_rows(hidden / "measurements.jsonl")[-1]
                    )
                )
                self.assertTrue(bench.valid({**pan, "app_in_front": True}))
                legacy = {
                    key: value
                    for key, value in pan.items()
                    if key != "app_in_front"
                }
                self.assertTrue(
                    bench.valid(legacy), "a row from before the check counts"
                )
                args.scenario = ["bogus"]
                with self.assertRaises(SystemExit):
                    bench.command_run(args)
                for path in run.rglob("*"):
                    if path.is_file():
                        self.assertNotIn(host_name, path.read_text(), path)
            finally:
                for patch in patches:
                    patch.stop()


class Proofs(unittest.TestCase):
    """The phone proofs: their readings and verdicts."""

    def test_the_apps_clients_are_its_control_mode_clients_of_the_session(self):
        listed = (
            "101 1 proof\n102 0 proof\n103 1 perf\nbogus line\n104 1 proof\n"
        )
        self.assertEqual({101, 104}, bench.parse_clients(listed, "proof"))
        self.assertEqual(set(), bench.parse_clients("", "proof"))

    def test_the_energy_readout_gives_totals_and_returns(self):
        doc = bench.energy_doc(
            "SERVICE x\n  Client:\n"
            + json.dumps(
                {
                    "ledger": {
                        "totals": {"recovery/attempts": 3},
                        "returns": [
                            {"unixMs": 5, "kind": "return", "path": "local"},
                            {"unixMs": 9, "kind": "reveal", "path": "x"},
                            {
                                "unixMs": 12,
                                "kind": "return",
                                "path": "revalidated",
                            },
                        ],
                    }
                }
            )
        )
        self.assertEqual(3, bench.total(doc, "recovery/attempts"))
        self.assertEqual(0, bench.total(doc, "recovery/attempts_background"))
        self.assertEqual(
            ["revalidated"], [r["path"] for r in bench.returns_since(doc, 6)]
        )
        with self.assertRaises(RuntimeError):
            bench.energy_doc("Can't find service")

    def test_a_hold_fails_on_a_new_process_a_background_service_new_clients_the_screen_or_no_samples(
        self,
    ):
        good = [("7", True, {101}, False)] * 3
        self.assertEqual([], bench.hold_verdict("7", good, {101}))
        self.assertEqual(
            ["the app process changed"], bench.hold_verdict("6", good, {101})
        )
        self.assertEqual(
            ["the workspace service left the foreground"],
            bench.hold_verdict("7", good + [("7", False, {101}, False)], {101}),
        )
        self.assertEqual(
            ["the app's tmux clients changed"],
            bench.hold_verdict("7", good + [("7", True, {102}, False)], {101}),
        )
        self.assertEqual(
            ["the screen stayed on during the hold"],
            bench.hold_verdict("7", good + [("7", True, {101}, True)], {101}),
        )
        self.assertEqual(
            [
                "no app tmux client before the hold",
                "no samples: the hold was too short",
            ],
            bench.hold_verdict("7", [], set()),
        )

    def test_a_return_fails_unless_it_revalidates_on_the_same_clients_within_the_bar(
        self,
    ):
        self.assertEqual(
            [],
            bench.return_verdict(
                ["local", "revalidated"], 0, {101}, {101}, 0.3, 2.0
            ),
        )
        self.assertEqual(
            ["no return recorded"],
            bench.return_verdict([], 0, {101}, {101}, 0.3, 2.0),
        )
        self.assertEqual(
            [
                "returned by reconnected",
                "1 recovery attempts over the hold and return",
                "the app's tmux clients changed by the return",
            ],
            bench.return_verdict(["reconnected"], 1, {102}, {101}, 0.3, 2.0),
        )
        self.assertEqual(
            ["tiles not Live after the return"],
            bench.return_verdict(["local"], 0, {101}, {101}, None, 2.0),
        )
        self.assertEqual(
            ["Live 2.50 s after the return, over 2 s"],
            bench.return_verdict(["local"], 0, {101}, {101}, 2.5, 2.0),
        )

    def fakes(self, *, idle=True, reconnect_on_return=False, latency=90):
        """A fake phone and host over one fake clock: the hold proof's world."""
        test = self

        class Clock:
            now = 0.0

        clock = Clock()

        class FakeHost:
            session = "proof"

            def __init__(self):
                self.client, self.killed, self.next = 100, [], 200

            def run(self, command, check=True, timeout=60):
                if command.startswith("kill -9 "):
                    self.killed.append(int(command.split()[2]))
                    self.client = None
                    phone.dropped_at = clock.now
                    return ""
                # The app reconnects 1.2 s after a drop, on a new client.
                if (
                    self.client is None
                    and phone.dropped_at is not None
                    and clock.now - phone.dropped_at >= 1.2
                ):
                    self.client, self.next = self.next, self.next + 100
                return f"{self.client} 1 proof\n" if self.client else ""

        class FakePhone:
            def __init__(self):
                (
                    self.hidden,
                    self.airborne,
                    self.attempts,
                    self.returns,
                    self.dropped_at,
                ) = False, False, 0, [], None
                self.steps = []

            def pid(self):
                return "7"

            def clock_ms(self):
                return 1_000_000

            def service_foreground(self):
                return True

            def screen_on(self):
                return not self.hidden

            def energy(self):
                return {
                    "ledger": {
                        "totals": {"recovery/attempts": self.attempts},
                        "returns": self.returns,
                    }
                }

            def online(self):
                return not self.airborne

            def airplane(self, on):
                self.airborne = on
                self.steps.append(f"airplane {on}")

            def all_live(self, windows):
                if (
                    self.dropped_at is not None
                    and clock.now - self.dropped_at < 1.2
                ):
                    return False
                return not self.hidden

            def hide(self):
                self.hidden = True
                self.steps.append("hide")
                if idle is None:
                    raise RuntimeError("adb shell timed out")
                return idle

            def unhide(self):
                self.hidden = False
                self.steps.append("unhide")

            def open_app(self):
                if reconnect_on_return:
                    self.attempts += 1
                    host.client = 300
                self.returns.append(
                    {
                        "unixMs": 1_000_500,
                        "kind": "return",
                        "path": "reconnected"
                        if reconnect_on_return
                        else "revalidated",
                        "latencyMs": latency,
                    }
                )

        phone, host = FakePhone(), FakeHost()

        def sleep(seconds):
            clock.now += seconds

        patches = (
            mock.patch.object(bench.time, "sleep", sleep),
            mock.patch.object(bench.time, "monotonic", lambda: clock.now),
        )
        for patch in patches:
            patch.start()
            test.addCleanup(patch.stop)
        return phone, host

    def test_a_hold_samples_while_hidden_then_proves_the_return_and_always_unhides(
        self,
    ):
        phone, host = self.fakes()
        held = bench.prove_hold(phone, host, {10}, 90, 30)
        self.assertEqual([], held["problems"])
        self.assertEqual(
            (3, True, ["revalidated"], 90),
            (
                held["samples"],
                held["deep_idle"],
                held["return_paths"],
                held["return_latency_ms"],
            ),
        )
        self.assertEqual(["hide", "unhide"], phone.steps)
        # No deep idle, or a return that reconnected, fails; the phone is unhidden either way.
        phone, host = self.fakes(idle=False, reconnect_on_return=True)
        held = bench.prove_hold(phone, host, {10}, 30, 30)
        self.assertEqual(
            [
                "returned by reconnected",
                "1 recovery attempts over the hold and return",
                "the app's tmux clients changed by the return",
                "the phone did not go into deep idle",
            ],
            held["problems"],
        )
        self.assertEqual(["hide", "unhide"], phone.steps)
        # A slow return by the ledger fails the bar, though tiles reported Live at once.
        phone, host = self.fakes(latency=2500)
        self.assertEqual(
            ["Live 2.50 s after the return, over 2 s"],
            bench.prove_hold(phone, host, {10}, 30, 30)["problems"],
        )
        # A hold that fails partway still unhides the phone.
        phone, host = self.fakes(idle=None)
        with self.assertRaises(RuntimeError):
            bench.prove_hold(phone, host, {10}, 30, 30)
        self.assertEqual(["hide", "unhide"], phone.steps)

    def test_airplane_mode_while_healthy_changes_nothing_and_always_lands(self):
        phone, host = self.fakes()
        self.assertEqual(
            [], bench.prove_radio(phone, host, {10}, 20, 30)["problems"]
        )
        self.assertEqual(["airplane True", "airplane False"], phone.steps)
        # A phone that never goes offline fails, and airplane mode still ends.
        phone, host = self.fakes()
        phone.online = lambda: True
        self.assertEqual(
            ["the phone's default network did not go and come back"],
            bench.prove_radio(phone, host, {10}, 20, 30)["problems"],
        )
        self.assertEqual(["airplane True", "airplane False"], phone.steps)

    def test_recovery_needs_new_clients_and_meets_the_bar(self):
        phone, host = self.fakes()
        outcome = bench.prove_recovery(phone, host, {10}, 2, 30)
        self.assertEqual([], outcome["problems"])
        self.assertEqual([100, 200], host.killed)
        # The second drop waits out the app's relapse window after the first recovery.
        self.assertGreater(phone.dropped_at, bench.RELAPSE_WINDOW_S + 1)
        self.assertTrue(
            all(1.2 <= s <= 1.4 for s in outcome["recovery_s"]),
            outcome["recovery_s"],
        )
        self.assertEqual(
            bench.median(outcome["recovery_s"]), outcome["median_s"]
        )
        # Tiles that look Live while the old client lingers don't count.
        phone, host = self.fakes()
        host.run = lambda command, check=True, timeout=60: (
            "" if command.startswith("kill") else "100 1 proof\n"
        )
        self.assertEqual(
            ["cycle 1: tiles not Live on new clients"],
            bench.prove_recovery(phone, host, {10}, 1, 5)["problems"],
        )
        # Slower than the bar fails.
        phone, host = self.fakes()
        live = phone.all_live
        phone.all_live = lambda windows: (
            live(windows) and bench.time.monotonic() - phone.dropped_at >= 2.6
        )
        self.assertEqual(
            ["median recovery 2.60 s, over 2 s"],
            bench.prove_recovery(phone, host, {10}, 1, 30)["problems"],
        )
        # No client to begin with: nothing is killed.
        phone, host = self.fakes()
        host.client = None
        phone.dropped_at = None
        self.assertEqual(
            ["cycle 1: no app tmux client"],
            bench.prove_recovery(phone, host, {10}, 1, 5)["problems"],
        )

    def test_churn_kills_each_new_client_then_needs_every_tile_live_with_none_waiting(
        self,
    ):
        class Clock:
            now = 0.0

        clock = Clock()

        class FakeHost:
            session = "proof"

            def __init__(
                self, killed="100\n200\n", after="300 1 proof\n101 1 other\n"
            ):
                self.clients, self.killed, self.after, self.commands = (
                    "100 1 proof\n",
                    killed,
                    after,
                    [],
                )

            def run(self, command, check=True, timeout=60):
                self.commands.append(command)
                if "kill -9" in command:
                    clock.now += 10
                    self.clients = self.after
                    return self.killed
                return self.clients

        class FakePhone:
            def __init__(self, attention=0, live=True):
                self.docs = [
                    {"ledger": {"totals": {"recovery/attempts": 1}}},
                    {
                        "ledger": {
                            "totals": {
                                "recovery/attempts": 6,
                                "recovery/retry": 5,
                                "recovery/attention": attention,
                            }
                        }
                    },
                ]
                self.live = live

            def energy(self):
                return self.docs.pop(0)

            def all_live(self, windows):
                return self.live

        for patch in (
            mock.patch.object(
                bench.time,
                "sleep",
                lambda seconds: setattr(clock, "now", clock.now + seconds),
            ),
            mock.patch.object(bench.time, "monotonic", lambda: clock.now),
        ):
            patch.start()
            self.addCleanup(patch.stop)
        host = FakeHost()
        outcome = bench.prove_churn(FakePhone(), host, {10}, 10, 30)
        self.assertEqual([], outcome["problems"])
        self.assertEqual(
            (2, 5, 5, 0.0),
            (
                outcome["killed"],
                outcome["attempts"],
                outcome["retries"],
                outcome["live_after_s"],
            ),
        )
        self.assertEqual(bench.churn_command("proof", 10), host.commands[1])
        # A failure left for the user, tiles never Live, a client that survived the churn, or a churn that only
        # killed the first clients each fail.
        self.assertEqual(
            ["1 failures waited for the user", "tiles not Live on new clients"],
            bench.prove_churn(
                FakePhone(attention=1, live=False), FakeHost(), {10}, 10, 5
            )["problems"],
        )
        self.assertEqual(
            ["tiles not Live on new clients"],
            bench.prove_churn(
                FakePhone(), FakeHost(after="200 1 proof\n"), {10}, 10, 5
            )["problems"],
        )
        self.assertEqual(
            ["no reconnect was killed"],
            bench.prove_churn(
                FakePhone(), FakeHost(killed="100\n"), {10}, 10, 5
            )["problems"],
        )

    def test_the_median_of_an_odd_or_even_count(self):
        self.assertEqual(2, bench.median([3, 1, 2]))
        self.assertEqual(2.5, bench.median([4, 1, 2, 3]))
        self.assertIsNone(bench.median([]))

    def test_proofs_default_to_their_own_session_a_ten_minute_hold_and_three_cycles(
        self,
    ):
        args = bench.parser().parse_args(
            ["proofs", "--host", "h", "--app-host", "a"]
        )
        self.assertEqual(
            ("proof", 600, 3, 10),
            (args.session, args.hold, args.cycles, args.churn),
        )


class Soak(unittest.TestCase):
    """The soak's hour of mixed use: its readings and verdict."""

    def test_memory_crashes_and_anrs_are_read_for_the_app_alone(self):
        self.assertEqual(
            181234,
            bench.pss_kb(
                "App Summary\n ...\n           TOTAL PSS:   181234     TOTAL RSS:   250000\n"
            ),
        )
        self.assertEqual(
            99000,
            bench.pss_kb(
                "  Native Heap  1 2\n        TOTAL    99000    50000\n"
            ),
        )
        self.assertIsNone(bench.pss_kb("No process found"))
        crash = (
            "FATAL EXCEPTION: main\nProcess: com.tntmux.dev, PID: 7\n"
            "FATAL EXCEPTION: main\nProcess: com.tntmux, PID: 8\n"
            "FATAL EXCEPTION: main\nProcess: com.other.app, PID: 9\n"
        )
        anrs = (
            "ANR in com.tntmux.dev (com.tntmux.dev/com.tntmux.MainActivity)\n"
            "ANR in com.tntmux (com.tntmux/.MainActivity)\n"
            "ANR in com.other.app\n"
        )
        self.assertEqual(2, bench.crash_reports(crash, anrs))
        self.assertEqual(2, bench.crash_reports(crash, anrs, pkg="com.tntmux"))
        self.assertEqual(0, bench.crash_reports("", ""))
        # The process-wide bench-failure count, read before and after a step: a cut-short read knows nothing.
        self.assertEqual(2, bench.new_failures(3, 5))
        self.assertEqual(
            [0, 0, 0],
            [
                bench.new_failures(5, 3),
                bench.new_failures(None, 5),
                bench.new_failures(3, None),
            ],
        )
        self.assertEqual(
            0,
            bench.crash_reports(
                "",
                "ANR in com.tntmuxer\nANR in com.tntmux.other\nANR in com.tntmux.dev\n",
                pkg="com.tntmux",
            ),
        )

    def test_meminfo_gives_the_total_and_the_java_native_and_graphics_parts(
        self,
    ):
        meminfo = (
            "App Summary\n                       Pss(KB)                        Rss(KB)\n"
            "           Java Heap:    35996                          70112\n"
            "         Native Heap:    44484                          46692\n"
            "            Graphics:      556                            556\n"
            "           TOTAL PSS:   122860            TOTAL RSS:   247484\n"
        )
        self.assertEqual(
            {
                "pss_kb": 122860,
                "java_kb": 35996,
                "native_kb": 44484,
                "graphics_kb": 556,
            },
            bench.memory_parts(meminfo),
        )
        self.assertEqual(
            {
                "pss_kb": None,
                "java_kb": None,
                "native_kb": None,
                "graphics_kb": None,
            },
            bench.memory_parts("No process found"),
        )

    def test_a_soak_fails_on_a_new_process_dead_or_hidden_tiles_failed_steps_crashes_or_growing_kept_memory(
        self,
    ):
        def step(name, pid="7", live=True, pss=100_000, **extra):
            return {
                "scenario": name,
                "pid": pid,
                "live": live,
                "foreground": True,
                "pss_kb": pss,
                **extra,
            }

        good = [step(f"s{i}") for i in range(6)]
        steady = [
            {"pss_kb": 120_000, "foreground": True},
            {"pss_kb": 140_000, "foreground": True},
            {"pss_kb": 144_000, "foreground": True},
        ]
        self.assertEqual([], bench.soak_verdict(good, steady, "7", 0))
        self.assertEqual(
            ["no steps ran"], bench.soak_verdict([], steady, "7", 0)
        )
        self.assertEqual(
            ["the app process changed"],
            bench.soak_verdict(good + [step("s6", pid="8")], steady, "7", 0),
        )
        self.assertEqual(
            ["tiles not Live after pan"],
            bench.soak_verdict(
                good + [step("pan", live=False)], steady, "7", 0
            ),
        )
        # Hidden tiles report Live: the app must be in front too.
        self.assertEqual(
            ["the app wasn't in the foreground after return"],
            bench.soak_verdict(
                good + [step("return", foreground=False)], steady, "7", 0
            ),
        )
        for failed in (
            {"error": "timeout"},
            {"teardown_error": "tmux"},
            {"interaction_failures": 1},
        ):
            self.assertEqual(
                ["steps failed: typing"],
                bench.soak_verdict(
                    good + [step("typing", **failed)], steady, "7", 0
                ),
            )
        self.assertEqual(
            ["1 crash or ANR reports"], bench.soak_verdict(good, steady, "7", 1)
        )
        self.assertEqual(
            ["a memory checkpoint failed or left the app hidden"],
            bench.soak_verdict(
                good,
                steady[:2] + [{"pss_kb": 120_000, "foreground": False}],
                "7",
                0,
            ),
        )
        self.assertIn(
            "a memory checkpoint failed or left the app hidden",
            bench.soak_verdict(
                good,
                steady[:2] + [{"error": "adb timed out", "foreground": True}],
                "7",
                0,
            ),
        )
        # The first and last checkpoints are compared; foreground PSS, however high, isn't.
        growing = [
            {"pss_kb": 120_000, "foreground": True},
            {"pss_kb": 130_000, "foreground": True},
            {"pss_kb": 145_000, "foreground": True},
        ]
        self.assertEqual(
            ["memory kept while hidden grew from 120000 to 145000 kB PSS"],
            bench.soak_verdict(good, growing, "7", 0),
        )
        self.assertEqual(
            [],
            bench.soak_verdict(
                [step(f"s{i}", pss=100_000 * i) for i in range(1, 9)],
                steady,
                "7",
                0,
            ),
        )
        # A soak too short for two checkpoints, or whose readings failed, can't vouch for memory.
        short = "memory not judged: under two checkpoints (run at least two full cycles)"
        self.assertEqual([short], bench.soak_verdict(good, steady[:1], "7", 0))
        self.assertIn(
            short,
            bench.soak_verdict(
                good, [{"error": "x", "foreground": True}, steady[0]], "7", 0
            ),
        )

    def test_a_checkpoint_reads_memory_with_the_app_hidden_then_returns_to_it(
        self,
    ):
        calls = []
        front = "  ResumedActivity: ActivityRecord{159db1f u0 com.tntmux.dev/com.tntmux.MainActivity t377}\n"
        launcher = "  ResumedActivity: ActivityRecord{a06ceff u0 com.google.android.apps.nexuslauncher/.NexusLauncherActivity t7}\n"

        class FakeAdb:
            def __init__(self, activities, meminfo_error=None, pkg=bench.PKG):
                self.activities, self.meminfo_error, self.pkg = (
                    activities,
                    meminfo_error,
                    pkg,
                )

            def shell(self, command, timeout=None):
                calls.append(command)
                if "meminfo" in command:
                    if self.meminfo_error:
                        raise RuntimeError(self.meminfo_error)
                    return "           TOTAL PSS:   122860            TOTAL RSS:   247484\n"
                return self.activities if "activities" in command else ""

        class FakePhone:
            def open_app(self):
                calls.append("open")

        with mock.patch.object(bench.time, "sleep") as sleep:
            parts = bench.soak_checkpoint(FakeAdb(front), FakePhone(), 20)
        self.assertEqual((122860, True), (parts["pss_kb"], parts["foreground"]))
        self.assertEqual(20, sleep.call_args_list[0].args[0])
        self.assertEqual(
            [
                "input keyevent HOME",
                f"dumpsys meminfo {bench.PKG}",
                "open",
                "dumpsys activity activities",
            ],
            calls,
        )
        # A read that fails is recorded, and the app still comes back; one left behind Home is noted.
        with (
            mock.patch.object(bench.time, "sleep"),
            mock.patch.object(
                bench, "wait_for", lambda check, *_, **__: check()
            ),
        ):
            failed = bench.soak_checkpoint(
                FakeAdb(front, meminfo_error="adb timed out"), FakePhone(), 20
            )
            hidden = bench.soak_checkpoint(FakeAdb(launcher), FakePhone(), 20)
        self.assertEqual({"error": "adb timed out", "foreground": True}, failed)
        self.assertFalse(hidden["foreground"])
        self.assertTrue(
            bench.app_in_front(
                FakeAdb(
                    "    topResumedActivity=ActivityRecord{1 u0 com.tntmux.dev/com.tntmux.MainActivity t3}\n"
                )
            )
        )
        self.assertFalse(
            bench.app_in_front(
                FakeAdb(
                    "    topResumedActivity=ActivityRecord{1 u0 com.tntmux/.MainActivity t3}\n"
                )
            ),
            "production package does not count as dev in front",
        )
        self.assertTrue(
            bench.app_in_front(
                FakeAdb(
                    "    topResumedActivity=ActivityRecord{1 u0 com.tntmux/.MainActivity t3}\n",
                    pkg="com.tntmux",
                )
            )
        )
        self.assertFalse(
            bench.app_in_front(
                FakeAdb(
                    "    mLastPausedActivity: ActivityRecord{1 u0 com.tntmux.dev/com.tntmux.MainActivity t3}\n"
                )
            )
        )
        # A screen the app opened in its own task, as `dumpsys activity activities` shows it on a Pixel 5.
        self.assertFalse(
            bench.app_in_front(
                FakeAdb(
                    "    topResumedActivity=ActivityRecord{1eab871 u0 com.android.settings/.Settings$AppNotificationSettingsActivity t736}\n"
                    "    mLastPausedActivity: ActivityRecord{1a05389 u0 com.tntmux.dev/com.tntmux.MainActivity t736}\n"
                )
            )
        )

    def test_returns_give_each_paths_median_and_p95_to_live_and_on_screen(self):
        returns = [
            {"path": "local", "latencyMs": ms} for ms in (10, 12, 14, 16, 80)
        ] + [
            {"path": "revalidated", "latencyMs": 300, "firstFrameMs": 20},
            {"path": "revalidated", "latencyMs": 500, "firstFrameMs": None},
        ]
        self.assertEqual(
            {
                "local": {
                    "count": 5,
                    "p50_ms": 14,
                    "p95_ms": 80,
                    "framed": 0,
                    "shown_p50_ms": 14,
                    "shown_p95_ms": 80,
                },
                "revalidated": {
                    "count": 2,
                    "p50_ms": 400,
                    "p95_ms": 500,
                    "framed": 1,
                    "shown_p50_ms": 410,
                    "shown_p95_ms": 500,
                },
            },
            bench.return_latencies(returns),
        )
        self.assertEqual(19, bench.percentile(list(range(1, 21)), 0.95))
        self.assertIsNone(bench.percentile([], 0.95))

    def test_a_soak_runs_whole_cycles_checkpoints_each_keeps_every_return_and_names_no_host(
        self,
    ):
        suite = {"subsets": {"pair": ["a", "b"]}}
        clock = iter(range(0, 10_000, 100))
        ledgers = iter([[1, 2], [2, 3], [3, 4], [4, 5]])
        restored = []

        class FakeAdb:
            def __init__(self, serial, pkg=bench.PKG):
                self.pkg = pkg

            def bench(self, *args):
                return "failures 0"

            def run(self, *args, check=True):
                return ""

            def shell(self, command, timeout=None):
                return "7" if command.startswith("pidof") else ""

            def model(self):
                return "Pixel 5"

            def installed_sha(self):
                return "abc"

        class FakePhone:
            def __init__(self, adb):
                pass

            def clock_ms(self):
                return 5_000

            def energy(self):
                ids = next(ledgers)
                return {
                    "ledger": {
                        "returns": [
                            {
                                "id": i,
                                "unixMs": 9_000,
                                "kind": "reveal",
                                "path": "local",
                                "latencyMs": 0,
                            }
                            for i in ids
                        ]
                    }
                }

        class FakeHost:
            def __init__(self, *args):
                pass

            def prepare(self):
                pass

        def step(adb, host, suite, name, seconds, args):
            return {
                "scenario": name,
                "pid": "7",
                "live": True,
                "foreground": True,
                "pss_kb": 150_000,
            }

        args = bench.parser().parse_args(
            [
                "soak",
                "--host",
                "secret-host.example",
                "--app-host",
                "a",
                "--minutes",
                "2.5",
                "--subset",
                "pair",
            ]
        )
        with (
            tempfile.TemporaryDirectory() as root,
            mock.patch.object(bench, "Adb", FakeAdb),
            mock.patch.object(bench, "Phone", FakePhone),
            mock.patch.object(bench, "Host", FakeHost),
            mock.patch.object(bench, "load_suite", lambda: suite),
            mock.patch.object(bench, "results_root", lambda: Path(root)),
            mock.patch.object(bench, "whole_pixel_state", lambda adb: True),
            mock.patch.object(
                bench,
                "restore_whole_pixel",
                lambda adb, value: restored.append(value),
            ),
            mock.patch.object(bench, "soak_step", step),
            mock.patch.object(
                bench,
                "soak_checkpoint",
                lambda adb, phone, settle: {
                    "pss_kb": 120_000,
                    "foreground": True,
                },
            ),
            mock.patch.object(bench.time, "monotonic", lambda: next(clock)),
            contextlib.redirect_stdout(io.StringIO()) as out,
            contextlib.redirect_stderr(io.StringIO()) as err,
        ):
            self.assertEqual(0, bench.command_soak(args))
            folder = next(Path(root).iterdir())
            result = json.loads((folder / "result.json").read_text())
            logged = (folder / "steps.jsonl").read_text()
        # The clock is read at cycle ends, 100 s a read: 150 s are up during the second cycle, which finishes.
        self.assertEqual(
            ["a", "b", "a", "b"], [step["scenario"] for step in result["steps"]]
        )
        self.assertEqual(
            [2, 4],
            [checkpoint["after_steps"] for checkpoint in result["checkpoints"]],
        )
        self.assertEqual([], result["problems"])
        # Each checkpoint read the ledger ([1, 2], then [2, 3]) and the end once more ([3, 4]): each return once.
        self.assertEqual(4, result["returns"]["local"]["count"])
        self.assertEqual([True], restored)
        self.assertEqual(6, len(logged.splitlines()))
        for text in (
            json.dumps(result),
            logged,
            out.getvalue(),
            err.getvalue(),
        ):
            self.assertNotIn("secret-host", text)

    def test_a_soak_defaults_to_an_hour_of_the_full_subset_in_ninety_second_steps(
        self,
    ):
        args = bench.parser().parse_args(
            ["soak", "--host", "h", "--app-host", "a"]
        )
        self.assertEqual(
            (60, 90, "full", "perf", 20),
            (args.minutes, args.step, args.subset, args.session, args.settle),
        )


if __name__ == "__main__":
    unittest.main()
