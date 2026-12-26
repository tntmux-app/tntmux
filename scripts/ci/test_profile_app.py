"""Tests for scripts/energy/profile_app.py (the foreground CPU profiler)."""

import importlib.util
import json
import io
import sys
import unittest
from contextlib import redirect_stderr
from pathlib import Path

# A tool, not CI code: load it by path rather than as a local module.
_SPEC = importlib.util.spec_from_file_location(
    "profile_app",
    Path(__file__).resolve().parents[1] / "energy" / "profile_app.py",
)
profile = importlib.util.module_from_spec(_SPEC)
sys.modules["profile_app"] = profile
_SPEC.loader.exec_module(profile)


def stat(tid, name, utime, stime, start):
    """One /proc/<pid>/task/<tid>/stat line (fields after the name, 1-based from state)."""
    after = [
        "S",
        "1317",
        "1317",
        "0",
        "0",
        "-1",
        "4194368",
        "911",
        "0",
        "18",
        "0",
        str(utime),
        str(stime),
        "0",
        "0",
        "20",
        "0",
        "51",
        "0",
        str(start),
        "18493251584",
        "73235",
    ]
    return f"{tid} ({name}) " + " ".join(after)


GFX_BEFORE = """** Graphics info for pid 28213 [com.tntmux] **
Stats since: 84821815179796ns
Total frames rendered: 1000
Janky frames: 100 (10.00%)
HISTOGRAM: 5ms=100 10ms=500 20ms=300 40ms=100
GPU HISTOGRAM: 1ms=900 2ms=100
"""
GFX_AFTER = """** Graphics info for pid 28213 [com.tntmux] **
Stats since: 84821815179796ns
Total frames rendered: 1100
Janky frames: 130 (11.82%)
HISTOGRAM: 5ms=100 10ms=550 20ms=340 40ms=110
GPU HISTOGRAM: 1ms=990 2ms=110
"""
SURFACE = """        (uid, frameRate)={10273, 60.00 Hz}
        (uid, frameRate)={10517, 30.00 Hz}
    renderRate=60.00 Hz
    activeMode={id=0, hwcId=4, resolution=1280x2856, vsyncRate=120.00 Hz, dpi=492.61x493.48, vrrConfig={a=1}}
 │  ├─ VRI-com.tntmux/com.tntmux.MainActivity#7904 requestedFrameRate: {120.00 Hz FrameRateCompatibility::ExactOrMultiple FrameRateCategory::High} pid=28213 uid=10517
"""


class Threads(unittest.TestCase):
    def test_parses_names_with_spaces_and_parentheses_and_sums_user_and_system_ticks(
        self,
    ):
        text = "\n".join(
            [
                stat(10, "RenderThread", 400, 36, 900),
                "",
                stat(11, "binder:28213_B", 2, 1, 950),
                stat(12, "Jit thread (pool)", 5, 0, 901),
                "garbage",
            ]
        )
        threads = profile.parse_threads(text)
        self.assertEqual(threads[("10", "900")], ("RenderThread", 436))
        self.assertEqual(threads[("12", "901")], ("Jit thread (pool)", 5))
        self.assertEqual(len(threads), 3)

    def test_groups_pool_threads_and_counts_a_reused_tid_from_zero(self):
        before = profile.parse_threads(
            "\n".join(
                [
                    stat(10, "RenderThread", 100, 0, 900),
                    stat(20, "DefaultDispatcher-worker-1", 10, 0, 901),
                    stat(30, "Thread-7", 50, 0, 902),
                ]
            )
        )
        after = profile.parse_threads(
            "\n".join(
                [
                    stat(10, "RenderThread", 150, 10, 900),
                    stat(20, "DefaultDispatcher-worker-1", 12, 0, 901),
                    stat(21, "DefaultDispatcher-worker-2", 3, 0, 990),
                    # tid 30 died and was reused by a new thread: its ticks start at zero.
                    stat(30, "Thread-9", 4, 0, 995),
                ]
            )
        )
        groups = profile.cpu_by_group(before, after)
        self.assertEqual(groups["RenderThread"], 60)
        self.assertEqual(groups["DefaultDispatcher-worker"], 5)
        self.assertEqual(groups["Thread"], 4)
        self.assertNotIn("(exited threads)", groups)
        self.assertEqual(profile.thread_group("binder:28213_B"), "binder")
        self.assertEqual(profile.thread_group("binder:28213_4"), "binder")

    def test_reports_cpu_of_threads_that_exited_from_the_process_total(self):
        before = profile.parse_threads(
            stat(10, "main", 100, 0, 900)
            + "\n"
            + stat(20, "worker-1", 30, 0, 901)
        )
        after = profile.parse_threads(stat(10, "main", 140, 0, 900))
        # The process total kept worker-1's 30 ticks plus 12 more before it exited.
        process = (
            profile.process_ticks(stat(10, "com.tntmux (x)", 170, 12, 1)) - 130
        )
        groups = profile.cpu_by_group(before, after, process)
        self.assertEqual(groups["main"], 40)
        self.assertEqual(groups["(exited threads)"], 12)


class Frames(unittest.TestCase):
    def test_reads_totals_and_only_the_cpu_histogram(self):
        gfx = profile.parse_gfxinfo(GFX_BEFORE)
        self.assertEqual((gfx["frames"], gfx["janky"]), (1000, 100))
        self.assertEqual(gfx["histogram"], {5: 100, 10: 500, 20: 300, 40: 100})
        self.assertEqual(gfx["since"], 84821815179796)
        self.assertIsNone(
            profile.parse_gfxinfo("Total frames rendered: 3\n")["since"]
        )
        with self.assertRaises(ValueError):
            profile.parse_gfxinfo("No process found for: com.tntmux")

    def test_a_restart_of_the_stats_within_the_window_is_detected(self):
        before, after = (
            profile.parse_gfxinfo(GFX_BEFORE),
            profile.parse_gfxinfo(GFX_AFTER),
        )
        self.assertFalse(profile.stats_reset(before, after))
        self.assertTrue(
            profile.stats_reset(before, {**after, "since": 90842671574333})
        )
        self.assertTrue(profile.stats_reset(before, {**after, "since": None}))
        self.assertTrue(profile.stats_reset(before, {**after, "frames": 444}))

    def test_percentiles_cover_only_the_window(self):
        # Window frames: `10ms=50`, `20ms=40`, and `40ms=10`.
        percentiles = profile.frame_percentiles(
            profile.parse_gfxinfo(GFX_BEFORE), profile.parse_gfxinfo(GFX_AFTER)
        )
        self.assertEqual(percentiles, {50: 10, 90: 20, 99: 40})


class Gpu(unittest.TestCase):
    def test_gpu_time_counts_window_frames_at_bucket_midpoints_and_stalls_apart(
        self,
    ):
        before, after = (
            profile.parse_gfxinfo(GFX_BEFORE),
            profile.parse_gfxinfo(GFX_AFTER),
        )
        self.assertEqual(before["gpu_histogram"], {1: 900, 2: 100})
        # Window: 90 frames in the 1 ms bucket and 10 in the 2 ms one.
        self.assertEqual(profile.gpu_time(before, after), (60.0, 100, 0))
        self.assertEqual(
            profile.gpu_time({}, {"gpu_histogram": {}}), (0.0, 0, 0)
        )
        # The last bucket (`4950ms`) holds every frame of 25 ms or more: 25 ms each, counted apart.
        self.assertEqual(
            profile.gpu_time({}, {"gpu_histogram": {3: 4, 25: 0, 4950: 2}}),
            (60.0, 6, 2),
        )


# A Pixel 5's thermal dump (Android 14): cached values first, an unwired sensor at -274 °C.
THERMAL = """Thermal Status: 1
Cached temperatures:
\tTemperature{mValue=99.0, mType=0, mName=cpu-0-0-usr, mStatus=0}
HAL Ready: true
Current temperatures from HAL:
\tTemperature{mValue=34.100002, mType=-1, mName=sdm-therm, mStatus=0}
\tTemperature{mValue=-274.0, mType=4, mName=usbc-virt-monitor, mStatus=0}
\tTemperature{mValue=33.300003, mType=1, mName=gpuss-0-usr, mStatus=0}
\tTemperature{mValue=34.9, mType=0, mName=cpu-1-3-usr, mStatus=0}
\tTemperature{mValue=34.6, mType=0, mName=cpu-1-2-usr, mStatus=0}
\tTemperature{mValue=30.531002, mType=3, mName=skin-therm-monitor, mStatus=0}
Current cooling devices from HAL:
\tCoolingDevice{mValue=7, mType=2, mName=cpu}
"""


class Device(unittest.TestCase):
    def test_reads_the_status_and_current_cpu_and_skin_temperatures(self):
        self.assertEqual(
            profile.parse_thermal(THERMAL),
            {"status": 1, "cpu_max_c": 34.9, "skin_c": 30.531002},
        )
        self.assertEqual(
            profile.parse_thermal("nothing"),
            {"status": None, "cpu_max_c": None, "skin_c": None},
        )

    def test_reads_the_battery_temperature_in_tenths(self):
        self.assertEqual(
            profile.parse_battery_temperature(
                "  level: 100\n  temperature: 295\n"
            ),
            29.5,
        )
        self.assertIsNone(profile.parse_battery_temperature("no battery"))

    def test_keeps_only_frame_display_and_output_totals_and_their_changes(self):
        readout = json.dumps(
            {
                "ledger": {
                    "totals": {
                        "frames/rows": 10,
                        "output/visible/deltas": 3,
                        "display/max_rate": 90,
                        "h/abc123/connect": 1,
                        "return/return/revalidated": 2,
                    }
                }
            }
        )
        totals = profile.readout_totals(readout)
        self.assertEqual(
            totals,
            {
                "frames/rows": 10,
                "output/visible/deltas": 3,
                "display/max_rate": 90,
            },
        )
        dumped = (
            "SERVICE com.tntmux/.WorkspaceService 385877f pid=1 user=0\n  Client:\n    "
            + readout
        )
        self.assertEqual(profile.readout_totals(dumped), totals)
        self.assertIsNone(profile.readout_totals("energy: busy, try again"))
        self.assertIsNone(profile.readout_totals('{"ledger": {}}'))
        self.assertIsNone(
            profile.counter_delta(None, totals),
            "a missing reading gives no change, not totals",
        )
        self.assertIsNone(profile.counter_delta(totals, None))
        self.assertEqual(
            profile.counter_delta(
                {"frames/rows": 4, "display/max_rate": 90},
                {
                    "frames/rows": 10,
                    "display/max_rate": 90,
                    "output/visible/deltas": 3,
                },
            ),
            {"frames/rows": 6, "output/visible/deltas": 3},
        )


class System(unittest.TestCase):
    def test_sums_each_groups_processes_and_counts_a_gone_one_as_zero(self):
        pids = {"surfaceflinger": ["657"], "composer": ["700", "701"]}
        text = (
            "657 (surfaceflinger) S 1 657 0 0 -1 0 0 0 0 0 30 12 0 0\n"
            "700 (vendor.qti.hardware.display.composer-service) S 1 0 0 0 -1 0 0 0 0 0 5 5 0 0\n"
            "999 (other) S 1 0 0 0 -1 0 0 0 0 0 100 100 0 0\n"
        )
        self.assertEqual(
            profile.parse_system(text, pids),
            {"surfaceflinger": 42, "composer": 10},
        )
        self.assertEqual(
            profile.parse_system("", pids), {"surfaceflinger": 0, "composer": 0}
        )


class Surface(unittest.TestCase):
    def test_reads_render_and_vsync_rates_the_apps_override_and_its_vote(self):
        surface = profile.parse_surface(SURFACE, "10517")
        self.assertEqual(surface["render_hz"], 60.0)
        self.assertEqual(surface["vsync_hz"], 120.0)
        self.assertEqual(surface["override_hz"], 30.0)
        self.assertIn("FrameRateCategory::High", surface["vote"])
        self.assertIsNone(
            profile.parse_surface(SURFACE, "99999")["override_hz"]
        )
        # Android 14 (Pixel 5): one FrameRateMode line, render rate then vsync, no per-app overrides.
        legacy = profile.parse_surface(
            "FrameRateOverrides=none\n    activeMode=30.00 Hz (90.00 Hz)\n",
            "10517",
        )
        self.assertEqual(
            (legacy["render_hz"], legacy["vsync_hz"]), (30.0, 90.0)
        )
        self.assertIsNone(legacy["override_hz"])
        empty = profile.parse_surface("", "10517")
        self.assertIsNone(empty["render_hz"])
        self.assertIsNone(empty["vsync_hz"])
        # Android 16's own fields win where both appear.
        both = profile.parse_surface(
            SURFACE + "    activeMode=30.00 Hz (90.00 Hz)\n", "10517"
        )
        self.assertEqual((both["render_hz"], both["vsync_hz"]), (60.0, 120.0))

    def test_surface_vote_distinguishes_production_and_dev_packages(self):
        dev_only = (
            " │  ├─ VRI-com.tntmux.dev/com.tntmux.MainActivity#7905 "
            "requestedFrameRate: {60.00 Hz FrameRateCompatibility::Default} "
            "pid=28214 uid=10518\n"
        )
        # com.tntmux must not substring-match com.tntmux.dev.
        self.assertIsNone(
            profile.parse_surface(dev_only, "10517", "com.tntmux")["vote"]
        )
        self.assertIn(
            "60.00 Hz",
            profile.parse_surface(dev_only, "10518", "com.tntmux.dev")["vote"],
        )
        both = dev_only + SURFACE
        self.assertIn(
            "120.00 Hz",
            profile.parse_surface(both, "10517", "com.tntmux")["vote"],
        )
        self.assertIn(
            "60.00 Hz",
            profile.parse_surface(both, "10518", "com.tntmux.dev")["vote"],
        )


STAT = """Performance counter statistics:

# thread_name      pid   tid             count  event_name     # count / runtime
  com.tntmux       6162  6162      783,605,326  cpu-cycles     # 0.632839 GHz
  RenderThread     6162  6181      725,379,276  cpu-cycles     # 0.792655 GHz
  JNA Cleaner      6162  6185          259,975  cpu-cycles     # 0.632638 GHz
  binder:6162_3    6162  6211       44,498,384  cpu-cycles     # 0.522041 GHz
  binder:6162_4    6162  6658       21,564,402  cpu-cycles     # 0.545177 GHz
  RenderThread     6162  6181      621,428,326  instructions   # 679.063 M/sec
  com.tntmux       6162  6162  1231.670688(ms)  task-clock     # 0.123028 cpus used
  RenderThread     6162  6181   912.718441(ms)  task-clock     # 0.091168 cpus used

Total test time: 9.500000 seconds.
"""


class Cycles(unittest.TestCase):
    def test_sums_each_events_counts_per_thread_group_and_skips_other_lines(
        self,
    ):
        stat = profile.parse_stat(STAT)
        self.assertEqual(stat["cpu-cycles"]["com.tntmux"], 783605326)
        self.assertEqual(stat["cpu-cycles"]["JNA Cleaner"], 259975)
        self.assertEqual(stat["cpu-cycles"]["binder"], 44498384 + 21564402)
        self.assertEqual(stat["instructions"], {"RenderThread": 621428326})
        self.assertAlmostEqual(stat["task-clock"]["com.tntmux"], 1231.670688)
        self.assertEqual(stat["seconds"], 9.5)
        self.assertEqual(
            profile.parse_stat(
                "simpleperf E cmd_stat.cpp] app is not profileable"
            ),
            {},
        )
        self.assertEqual(
            profile.parse_stat("Total test time: 1.0 seconds."), {}
        )

    def test_reports_cycles_per_frame_of_the_counted_window_the_mean_clock_and_each_threads_share(
        self,
    ):
        groups = profile.collections.Counter(
            {"RenderThread": 300, "com.tntmux": 200, "(exited threads)": 50}
        )
        stat = {
            "cpu-cycles": profile.collections.Counter(
                {"RenderThread": 1.5e9, "com.tntmux": 1e9}
            ),
            "instructions": profile.collections.Counter({"RenderThread": 2e9}),
            "task-clock": profile.collections.Counter(
                {"RenderThread": 3000.0, "com.tntmux": 2000.0}
            ),
            "seconds": 8.0,
        }
        # 100 frames in 10 s: simpleperf's 8 s saw about 80 of them.
        text = profile.report("L1", 10.0, groups, 100, 0, {}, [], stat=stat)
        self.assertIn(
            "\ncycles 2.50 G in 8.0 s = 31.2 M/frame, mean clock 500 MHz, 0.80 instructions/cycle\n",
            text,
        )
        self.assertIn("30.0 ms/frame   18.8 M cycles/frame  RenderThread", text)
        self.assertRegex(text, r"ms/frame  \(exited threads\)")
        idle = profile.report("L5", 10.0, groups, 0, 0, {}, [], stat=stat)
        self.assertNotIn("restarted", idle)
        self.assertIn(
            "gfxinfo's stats restarted in the window",
            profile.report(
                "L5", 10.0, groups, -9, 0, {}, [], stat=stat, stats_reset=True
            ),
        )
        self.assertIn("cycles 2.50 G in 8.0 s, mean clock 500 MHz", idle)
        self.assertNotIn("cycles/frame", idle)
        # Without task-clock or any cycles, no clock and no division by zero.
        bare = {
            "cpu-cycles": profile.collections.Counter({"RenderThread": 0.0}),
            "instructions": profile.collections.Counter({"RenderThread": 5.0}),
        }
        self.assertIn(
            "cycles 0.00 G in 10.0 s = 0.0 M/frame\n",
            profile.report("L1", 10.0, groups, 100, 0, {}, [], stat=bare),
        )
        self.assertNotIn(
            "cycles",
            profile.report("L1", 10.0, groups, 100, 0, {}, [], stat={}),
        )


class Report(unittest.TestCase):
    def test_reports_core_share_cpu_per_frame_and_distinct_display_states(self):
        groups = profile.collections.Counter(
            {"RenderThread": 300, "com.tntmux": 200, "gone": 0}
        )
        display = {
            "render_hz": 60.0,
            "vsync_hz": 120.0,
            "override_hz": 60.0,
            "vote": None,
        }
        text = profile.report(
            "L1",
            10.0,
            groups,
            100,
            7,
            {50: 14, 90: 21, 99: 32},
            [display, display],
        )
        self.assertIn(
            "app CPU 5.00 s = 50.0% of a core, 100 frames (10.0/s, 7 janky)",
            text,
        )
        self.assertIn(
            "CPU per frame 50.0 ms; frame time p50/p90/p99 14/21/32 ms", text
        )
        self.assertIn("30.0 ms/frame  RenderThread", text)
        self.assertNotIn("gone", text)
        self.assertEqual(text.count("display: "), 1)
        idle = profile.report(
            "L5",
            10.0,
            profile.collections.Counter({"RenderThread": 1}),
            0,
            0,
            {},
            [],
        )
        self.assertNotIn("per frame", idle)
        self.assertNotIn("simpleperf", idle)
        recorded = profile.report("L2", 10.0, groups, 100, 0, {}, [], perf=True)
        self.assertTrue(recorded.startswith("L2 (while simpleperf recorded): "))


class Arguments(unittest.TestCase):
    def test_service_component_uses_explicit_class_for_suffixed_packages(self):
        self.assertEqual(
            profile.service_component("com.tntmux"),
            "com.tntmux/.WorkspaceService",
        )
        self.assertEqual(
            profile.service_component("com.tntmux.dev"),
            "com.tntmux.dev/com.tntmux.WorkspaceService",
        )

    def test_device_state_queries_the_selected_package_component(self):
        commands = []

        class FakeDevice:
            def shell(self, command, check=True, timeout=120):
                commands.append(command)
                return ""

        profile.device_state(FakeDevice(), "com.tntmux.dev")
        self.assertIn(
            "dumpsys activity service com.tntmux.dev/com.tntmux.WorkspaceService --json",
            commands,
        )

    def test_rejects_labels_that_are_not_plain_names_and_bad_options(self):
        for argv in (
            ["../x"],
            ["L1", "--seconds", "0.5"],
            ["L1", "--symbols", "/nonexistent/libs"],
            ["L1", "--package", "com.tntmux/bad"],
        ):
            errors = io.StringIO()
            with redirect_stderr(errors), self.assertRaises(SystemExit):
                profile.main(argv)
            self.assertIn("profile_app.py: error", errors.getvalue())

    def test_accepts_package_option_and_passes_it_to_measure(self):
        seen = []
        original = profile.measure
        try:
            profile.measure = lambda args: seen.append(args.package) or 0
            self.assertEqual(
                profile.main(["L1", "--package", "com.tntmux.dev"]), 0
            )
            self.assertEqual(seen, ["com.tntmux.dev"])
        finally:
            profile.measure = original


if __name__ == "__main__":
    unittest.main()
