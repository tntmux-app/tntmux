"""Tests for scripts/energy/energy_check.py (the energy readout analyzer)."""

import importlib.util
import io
import json
import math
import sys
import tempfile
import unittest
from contextlib import redirect_stderr, redirect_stdout
from pathlib import Path

# The analyzer is a tool, not CI code: load it by path rather than as a local module.
_SPEC = importlib.util.spec_from_file_location(
    "energy_check",
    Path(__file__).resolve().parents[1] / "energy" / "energy_check.py",
)
check = importlib.util.module_from_spec(_SPEC)
sys.modules["energy_check"] = check
_SPEC.loader.exec_module(check)

HOUR = check.HOUR_MS
DAY0 = 1_800_000_000_000 // check.DAY_MS * check.DAY_MS


def ledger(**fields):
    base = {
        "salt": "",
        "totals": {},
        "periods": [],
        "ends": [],
        "handovers": [],
        "exits": [],
        "notifications": [],
        "network": [],
        "returns": [],
        "reseeds": [],
    }
    base.update(fields)
    return base


class DumpParsing(unittest.TestCase):
    def test_reads_the_json_after_a_dumpsys_header_or_a_bare_saved_ledger(self):
        document = {
            "schema": 1,
            "resetToken": "ab",
            "live": {"utcOffsetMinutes": 60},
            "ledger": ledger(),
        }
        text = (
            "SERVICE com.tntmux/.WorkspaceService 1 pid=2\n  "
            + json.dumps(document)
            + "\n"
        )
        self.assertEqual(check.parse_dump(text)["resetToken"], "ab")
        bare = check.parse_dump(
            json.dumps({"schema": 1, "salt": "00", "totals": {"x": 1}})
        )
        self.assertEqual(bare["live"], {})
        self.assertEqual(bare["ledger"]["totals"], {"x": 1})
        with self.assertRaises(ValueError):
            check.parse_dump("Can't find service")

    def test_quantiles_read_bucket_edges(self):
        edges = [10, 100]
        self.assertIsNone(check.quantile_edge([0, 0, 0], edges, 0.5))
        self.assertEqual(check.quantile_edge([5, 4, 1], edges, 0.5), 10)
        self.assertEqual(check.quantile_edge([5, 4, 1], edges, 0.9), 100)
        self.assertEqual(check.quantile_edge([0, 0, 3], edges, 0.5), math.inf)


class Items(unittest.TestCase):
    def period(self, start, hours, counters=None, **extra):
        return {
            "startUnixMs": start,
            "endUnixMs": start + int(hours * HOUR),
            "endedBy": "return",
            "counters": counters or {},
            **extra,
        }

    def test_dormant_notifications_flag_a_daily_median_over_four_an_hour(self):
        quiet = {
            "h/a/dormant_ms": 2 * HOUR,
            "h/a/kind/sessions-changed/dormant_lines": 4,
            "h/a/kind/reply/dormant_lines": 400,
        }
        busy = {
            "h/a/dormant_ms": HOUR,
            "h/a/kind/client-session-changed/dormant_lines": 9,
        }
        short = {
            "h/a/dormant_ms": 60_000,
            "h/a/kind/sessions-changed/dormant_lines": 99,
        }
        flag, detail = check.notifications_while_dormant(
            ledger(
                periods=[
                    self.period(DAY0, 2, quiet),
                    self.period(DAY0 + HOUR, 1, short),
                ],
                totals=quiet,
            )
        )
        self.assertFalse(flag, detail)
        self.assertIn("worst daily median 2.0/h", detail)
        self.assertIn("a 2.0/h", detail)
        flag, _ = check.notifications_while_dormant(
            ledger(
                periods=[
                    self.period(DAY0, 2, quiet),
                    self.period(DAY0 + 3 * HOUR, 1, busy),
                    self.period(DAY0 + 5 * HOUR, 1, busy),
                ]
            )
        )
        self.assertTrue(flag)
        leaking = {"h/a/dormant_ms": HOUR, "h/a/kind/output/dormant_lines": 30}
        self.assertTrue(
            check.notifications_while_dormant(
                ledger(periods=[self.period(DAY0, 1, leaking)])
            )[0],
            "dormant output counts",
        )
        self.assertIn(
            "no dormant period", check.notifications_while_dormant(ledger())[1]
        )

    def test_return_latency_flags_slow_revalidation_or_frequent_reconnects(
        self,
    ):
        fast = {
            "return_ms/revalidated/wifi/2": 9,
            "return_ms/revalidated/wifi/4": 1,
            "return/return/revalidated": 10,
            "return/return/reconnected": 1,
        }
        self.assertFalse(check.return_latency(ledger(totals=fast))[0])
        slow = dict(fast, **{"return_ms/revalidated/wifi/5": 5})
        self.assertTrue(check.return_latency(ledger(totals=slow))[0])
        reconnecting = dict(fast, **{"return/return/reconnected": 3})
        flag, detail = check.return_latency(ledger(totals=reconnecting))
        self.assertTrue(flag)
        self.assertIn("reconnected 3/13", detail)
        self.assertIn("reconnected 0/0", check.return_latency(ledger())[1])

    def test_connection_ends_flag_deaths_on_return_and_recurring_idle_ages(
        self,
    ):
        def end(day, idle, cause="read-error", resumed=None, prior=0):
            return {
                "unixMs": DAY0 + day * check.DAY_MS,
                "idleMs": idle,
                "cause": cause,
                "resumedMs": resumed,
                "priorDormantMs": prior,
            }

        calm = [
            end(0, 30 * 60_000),
            end(1, 4 * HOUR),
            end(1, 10_000, "local-close"),
        ]
        self.assertFalse(check.connection_ends(ledger(ends=calm))[0])
        nat = [end(0, 30 * 60_000), end(1, 31 * 60_000), end(2, 32 * 60_000)]
        flag, detail = check.connection_ends(ledger(ends=nat))
        self.assertTrue(flag)
        self.assertIn("group 3", detail)
        returns = [
            end(0, 5_000, resumed=2_000, prior=HOUR),
            end(0, 5_000, resumed=900, prior=HOUR),
        ]
        self.assertTrue(check.connection_ends(ledger(ends=returns))[0])

    def test_network_flags_repeated_attempts_or_background_reconnects(self):
        one = [{"hosts": {"a": {"attempts": 1}, "b": {"attempts": 0}}}]
        self.assertFalse(check.network(ledger(handovers=one))[0])
        self.assertTrue(
            check.network(
                ledger(handovers=[{"hosts": {"a": {"attempts": 2}}}])
            )[0]
        )
        self.assertTrue(
            check.network(ledger(totals={"recovery/attempts_background": 1}))[0]
        )

    def test_cpu_flags_background_cpu_past_the_edges_in_periods_of_any_length(
        self,
    ):
        idle = self.period(
            DAY0,
            2,
            {"h/a/wire/reads_dormant": 3},
            cpuMs=1_000,
            cpu={"main": {"voluntary": 2, "involuntary": 0}},
        )
        self.assertFalse(
            check.cpu(ledger(periods=[idle, {"startUnixMs": 0}]))[0]
        )
        hot = self.period(DAY0, 1, {}, cpuMs=5_000)
        self.assertTrue(check.cpu(ledger(periods=[hot]))[0])
        # 1.5 s/h after each period's 0.5 s of edges, short periods included.
        for hours, bound, note in (
            (1, 2_000, "1501 ms/h"),
            (0.25, 875, "1504 ms/h"),
            (0.05, 575, "76 ms in 3 min"),
        ):
            period = self.period(DAY0, hours, {}, cpuMs=bound)
            self.assertFalse(check.cpu(ledger(periods=[period]))[0], hours)
            period["cpuMs"] = bound + 1
            flag, detail = check.cpu(ledger(periods=[period]))
            self.assertTrue(flag, hours)
            self.assertIn(f"{note} past the edges", detail)

    def test_cpu_leaves_out_runtime_threads_and_unsplittable_samples(self):
        runtime = {
            "ADB-JDWP Connec": {
                "utimeMs": 10,
                "stimeMs": 290,
                "voluntary": 1_400,
            },
            "perfetto_hprof": {"stimeMs": 100, "voluntary": 1_400},
            "TracingMuxer": {"utimeMs": 100, "voluntary": 1_400},
        }
        night = self.period(DAY0, 1, {}, cpuMs=2_500, cpu=runtime)
        self.assertFalse(check.cpu(ledger(periods=[night]))[0])
        # Groups adding up past the process total (older builds counted a renamed
        # thread's whole lifetime) cannot be split: nothing is subtracted, no thread judged.
        night["cpu"]["Thread"] = {"utimeMs": 4_000, "voluntary": 50_000}
        flag, detail = check.cpu(ledger(periods=[night]))
        self.assertTrue(flag)
        self.assertNotIn("woke", detail)

    def test_cpu_flags_a_thread_waking_far_more_than_the_suspend_rate(self):
        # Every epoll sleeper wakes with each suspend attempt; one renders twice as often.
        app = {
            group: {"voluntary": 1_400}
            for group in ("main", "tntmux-core", "RenderThread", "binder")
        }
        app["vk_sparse_queue"] = {"voluntary": 2_900}
        app["ConnectivityThr"] = {"voluntary": 1_380}
        suspends = {
            "ADB-JDWP Connec": {"voluntary": 1_420},
            "perfetto_hprof": {"voluntary": 1_380},
            "TracingMuxer": {"voluntary": 1_400},
        }
        night = self.period(
            DAY0,
            1,
            {"h/a/wire/reads_dormant": 4},
            cpuMs=1_000,
            cpu={**app, **suspends},
        )
        self.assertFalse(check.cpu(ledger(periods=[night]))[0])
        # A 1 Hz timer: 30 for the edges, 3 x the runtime threads' median and 2 per read.
        night["cpu"]["tntmux-core"]["voluntary"] = 4_238
        self.assertFalse(check.cpu(ledger(periods=[night]))[0])
        night["cpu"]["tntmux-core"]["voluntary"] = 4_239
        flag, detail = check.cpu(ledger(periods=[night]))
        self.assertTrue(flag)
        self.assertIn("woke: tntmux-core", detail)
        # One busy runtime thread (an attached debugger, a trace) does not raise the bar,
        # even when only two of them run.
        night["cpu"]["ADB-JDWP Connec"]["voluntary"] = 50_000
        self.assertIn(
            "woke: tntmux-core", check.cpu(ledger(periods=[night]))[1]
        )
        two = {
            group: cpu
            for group, cpu in night["cpu"].items()
            if group != "perfetto_hprof"
        }
        self.assertIn(
            "woke: tntmux-core",
            check.cpu(ledger(periods=[{**night, "cpu": two}]))[1],
        )
        night["cpu"]["tntmux-core"]["voluntary"] = 4_237
        self.assertFalse(check.cpu(ledger(periods=[night]))[0])
        night["counters"] = {"h/a/wire/reads_dormant": 3}
        self.assertTrue(check.cpu(ledger(periods=[night]))[0], "two per read")
        # The app's own network callbacks run on ConnectivityThread: it is judged too.
        night["counters"] = {}
        night["cpu"]["tntmux-core"]["voluntary"] = 1_400
        night["cpu"]["ConnectivityThr"]["voluntary"] = 5_000
        self.assertIn(
            "woke: ConnectivityThr", check.cpu(ledger(periods=[night]))[1]
        )
        # A timer waking every app thread cannot raise its own bar.
        for cpu in app.values():
            cpu["voluntary"] = 1_400 + 3_600
        flag, detail = check.cpu(
            ledger(
                periods=[
                    self.period(
                        DAY0, 1, {}, cpuMs=1_000, cpu={**app, **suspends}
                    )
                ]
            )
        )
        self.assertIn(
            "woke: ConnectivityThr,RenderThread,binder,main,tntmux-core,vk_sparse_queue",
            detail,
        )
        # A phone not trying to suspend wakes the runtime threads rarely: the floor stands in.
        idle = {group: {"voluntary": 22} for group in suspends}
        awake = self.period(
            DAY0,
            1,
            {},
            cpuMs=1_000,
            cpu={
                "binder": {"voluntary": 1_561},
                "main": {"voluntary": 3_030},
                **idle,
            },
        )
        self.assertFalse(check.cpu(ledger(periods=[awake]))[0])
        awake["cpu"]["main"]["voluntary"] = 3_031
        self.assertIn("woke: main", check.cpu(ledger(periods=[awake]))[1])
        # Exactly a quarter hour is judged; anything shorter is all edges.
        short = self.period(
            DAY0,
            0.25,
            {},
            cpuMs=10,
            cpu={"main": {"voluntary": 5_000}, **suspends},
        )
        self.assertTrue(check.cpu(ledger(periods=[short]))[0])
        short["endUnixMs"] -= 1
        self.assertFalse(check.cpu(ledger(periods=[short]))[0])

    def test_cpu_without_runtime_threads_uses_the_median_of_three_or_more_awake_groups(
        self,
    ):
        # Six quiet groups would pull the median down to the floor if they counted.
        quiet = {f"quiet{index}": {"voluntary": 3} for index in range(6)}
        app = {
            group: {"voluntary": 2_000}
            for group in ("main", "tntmux-core", "RenderThread", "binder")
        }
        app["vk_sparse_queue"] = {"voluntary": 2_900}
        night = self.period(DAY0, 1, {}, cpuMs=1_000, cpu={**app, **quiet})
        night["cpu"]["tntmux-core"]["voluntary"] = 6_030
        self.assertFalse(check.cpu(ledger(periods=[night]))[0])
        night["cpu"]["tntmux-core"]["voluntary"] = 6_031
        self.assertIn(
            "woke: tntmux-core", check.cpu(ledger(periods=[night]))[1]
        )
        # Two awake groups show no floor of their own: the 1,000 an hour stands in; a third sets one.
        two = self.period(
            DAY0,
            1,
            {},
            cpuMs=10,
            cpu={
                "main": {"voluntary": 2_000},
                "tntmux-core": {"voluntary": 3_031},
            },
        )
        self.assertIn("woke: tntmux-core", check.cpu(ledger(periods=[two]))[1])
        two["cpu"]["binder"] = {"voluntary": 2_000}
        self.assertFalse(check.cpu(ledger(periods=[two]))[0])
        two["cpu"].pop("binder")
        two["cpu"]["tntmux-core"]["voluntary"] = 3_030
        self.assertFalse(check.cpu(ledger(periods=[two]))[0])

    def test_reseeds_flag_large_cellular_reseeds_or_visible_resyncs(self):
        small = {
            "reseed_size/return/cellular+vpn/3": 4,
            "reseed_size/return/wifi/6": 9,
        }
        self.assertFalse(check.reseeds(ledger(totals=small))[0])
        self.assertTrue(
            check.reseeds(
                ledger(totals={"reseed_size/return/cellular+vpn/5": 4})
            )[0]
        )
        self.assertTrue(
            check.reseeds(ledger(totals={"reseed/visible_resync": 1}))[0]
        )

    def test_visibility_idle_rendering_and_probes_flag_hidden_output_idle_work_and_dormant_or_failed_probes(
        self,
    ):
        self.assertFalse(
            check.output_by_visibility(
                ledger(
                    totals={
                        "output/visible/bytes": 800,
                        "output/partial/bytes": 200,
                    }
                )
            )[0]
        )
        # Partly covered tiles are on screen, however much of the output they take.
        partly = check.output_by_visibility(
            ledger(
                totals={"output/visible/bytes": 10, "output/partial/bytes": 990}
            )
        )
        self.assertFalse(partly[0])
        self.assertIn("(99.0% partly covered)", partly[1])
        self.assertTrue(
            check.output_by_visibility(
                ledger(
                    totals={
                        "output/visible/bytes": 700,
                        "output/neighbour/bytes": 300,
                    }
                )
            )[0]
        )
        self.assertTrue(
            check.output_by_visibility(
                ledger(
                    totals={
                        "output/partial/bytes": 600,
                        "output/grace/bytes": 400,
                    }
                )
            )[0]
        )
        # A slowed tile is on screen: its output counts, as seen.
        slowed = check.output_by_visibility(
            ledger(
                totals={
                    "output/visible/bytes": 100,
                    "output/reduced/bytes": 900,
                    "output/grace/bytes": 50,
                }
            )
        )
        self.assertFalse(slowed[0])
        self.assertIn("4.8% of 1050 B", slowed[1])
        self.assertIn("0 B", check.output_by_visibility(ledger())[1])
        self.assertFalse(
            check.idle_rendering(ledger(totals={"frames/idle_blink": 9}))[0]
        )
        repaints = check.idle_rendering(ledger(totals={"frames/idle_other": 4}))
        self.assertFalse(
            repaints[0], "other idle repaints are reported, not flagged"
        )
        self.assertIn("4 other idle frames", repaints[1])
        self.assertTrue(
            check.idle_rendering(ledger(totals={"frames/idle_no_damage": 1}))[0]
        )
        self.assertTrue(
            check.idle_rendering(ledger(totals={"display/raised_idle_ms": 1}))[
                0
            ]
        )
        capped = check.idle_rendering(
            ledger(totals={"display/output_cap_ms": 90_000})
        )
        self.assertFalse(
            capped[0],
            "time with the battery saver's cap is reported, not flagged",
        )
        self.assertIn("90s with output capped", capped[1])
        ok = {"h/a/probe/resume": 40, "h/a/probe/resume_timeouts": 2}
        self.assertFalse(check.keepalive_probes(ledger(totals=ok))[0])
        self.assertTrue(
            check.keepalive_probes(
                ledger(totals=dict(ok, **{"h/a/probe/resume_errors": 1}))
            )[0]
        )
        self.assertTrue(
            check.keepalive_probes(
                ledger(totals={"h/a/probe/while_inactive": 1})
            )[0]
        )

    def test_platform_flags_background_kills_and_restricted_buckets(self):
        death = {"startUnixMs": 100, "endUnixMs": 500, "endedBy": "death"}
        kill = {"unixMs": 400, "reason": "low-memory"}
        update = {"unixMs": 450, "reason": "package-updated"}
        flag, detail = check.platform(
            ledger(periods=[death], exits=[update]),
            {"platform": {"standbyBucket": 40}},
        )
        self.assertFalse(flag, "rare is not restricted")
        self.assertIn("0 deaths without an exit record", detail)
        self.assertTrue(
            check.platform(ledger(periods=[death], exits=[kill]), {})[0]
        )
        self.assertIn(
            "1 deaths without", check.platform(ledger(periods=[death]), {})[1]
        )
        self.assertTrue(
            check.platform(ledger(), {"platform": {"standbyBucket": 45}})[0]
        )
        self.assertTrue(
            check.platform(
                ledger(), {"platform": {"backgroundRestricted": True}}
            )[0]
        )
        # A saved ledger has no live state, but its periods recorded the bucket.
        self.assertTrue(
            check.platform(
                ledger(periods=[{"startUnixMs": 0, "standbyBucket": 45}]), {}
            )[0]
        )
        self.assertTrue(
            check.platform(
                ledger(
                    periods=[{"startUnixMs": 0, "backgroundRestricted": True}]
                ),
                {},
            )[0]
        )


HISTORY = """Battery History (1% used, 3.6KB used of 256KB, 40 strings using 2.4KB):
                    0 (15) RESET:TIME: 2027-01-15-09-00-00
                    0 (2) 100 c0900020 status=charging plug=ac charge=4500 +running +screen
        +10m00s000ms (2) 100 status=discharging plug=none charge=4500
        +20m00s000ms (2) 100 -screen +mobile_radio
      +1h20m00s000ms (2) 096 charge=4350 -mobile_radio -running
      +2h20m00s000ms (2) 095 charge=4300 +screen
      +2h30m00s000ms (2) 095 -screen
      +3h30m00s000ms (2) 094 status=not-charging plug=usb
unparsed line
"""


class Battery(unittest.TestCase):
    def test_windows_measure_drain_radio_and_awake_time_in_utc(self):
        windows = check.battery_windows(HISTORY, utc_offset_minutes=60)
        self.assertEqual(len(windows), 2)
        first = windows[0]
        # 09:20 local at UTC+1 is 08:20 UTC.
        start = check.dt.datetime(
            2027, 1, 15, 8, 20, tzinfo=check.dt.timezone.utc
        )
        self.assertEqual(first["start"], int(start.timestamp() * 1000))
        self.assertEqual(first["end"] - first["start"], 2 * HOUR)
        led = ledger(
            notifications=[{"unixMs": first["start"] + 1}], ends=[{"unixMs": 0}]
        )
        described = check.describe_window(first, None, led)
        self.assertEqual(described["mA"], 100.0)
        self.assertEqual(described["radioMinutes"], 60.0)
        self.assertEqual(described["runningMinutes"], 60.0)
        self.assertEqual(described["appEvents"], 1)
        second = dict(windows[1], charge=None, end_charge=None)
        self.assertEqual(check.describe_window(second, 5000.0, led)["mA"], 50.0)
        self.assertIsNone(check.describe_window(second, None, led)["mA"])
        self.assertEqual(
            check.capacity_mah("  Estimated battery capacity: 4614 mAh\n"),
            4614.0,
        )
        self.assertIsNone(check.capacity_mah("nothing"))
        self.assertEqual(check.battery_windows("no history here", 0), [])
        self.assertEqual(
            check.offset_ms("+1d2h3m4s5ms"),
            check.DAY_MS + 2 * HOUR + 3 * 60_000 + 4_005,
        )

    def test_flags_start_off_plug_alone_decides_and_open_windows_run_to_the_end(
        self,
    ):
        history = """
                    0 (15) RESET:TIME: 2027-01-15-22-00-00
                    0 (2) 080 status=discharging plug=none charge=3000 +running
         +1h00m00s000ms (2) 079 "sync 200 items" charge=2950 -running
         +2h00m00s000ms (2) 078 status=not-charging plug=ac charge=2900
         +3h00m00s000ms (2) 078 plug=none
         +3h30m00s000ms (1) START
         +4h00m00s000ms (2) 077 charge=2800
"""
        windows = check.battery_windows(history, 0, end_ms=None)
        # Screen off from the start (never printed), plugged at 2 h: a charge limit is still plugged in.
        self.assertEqual(
            [(w["end"] - w["start"]) // HOUR for w in windows], [2, 1]
        )
        self.assertEqual(windows[0]["running"], HOUR)
        self.assertEqual(windows[0]["level"], 80)
        self.assertEqual(windows[0]["end_level"], 78)
        extended = check.battery_windows(
            history, 0, end_ms=windows[1]["end"] + HOUR
        )
        self.assertEqual(extended[1]["end"] - extended[1]["start"], 2 * HOUR)
        # Drain runs to the last reading, not to the extended end.
        self.assertEqual(
            check.describe_window(extended[1], None, ledger())["mA"], 100.0
        )
        self.assertEqual(
            check.describe_window(extended[1], None, ledger())["hours"], 2.0
        )
        self.assertEqual(check.utc_offset_minutes("-0530\n"), -330)

    def test_a_plain_time_line_keeps_flags_and_shutdown_or_boot_noise_ends_windows(
        self,
    ):
        history = """
                    0 (15) RESET:TIME: 2027-01-15-22-00-00
                    0 (2) 080 status=discharging plug=none charge=3000 +running +screen
         +1h00m00s000ms (2) TIME: 2027-01-15-23-00-00
         +1h30m00s000ms (2) 079 charge=2950 -running
         +1h45m00s000ms (2) 079 +wake_lock=u0a99:"sync START now" -wake_lock
         +2h00m00s000ms (2) 079 -screen
         +3h00m00s000ms (2) 078 charge=2900
         +3h30m00s000ms (2) SHUTDOWN
         +3h40m00s000ms (1) START
         +3h40m00s000ms (2) 078 charge=2900 +running +screen
         +3h40m30s000ms (2) 078 -screen
         +3h40m40s000ms (2) 078 +screen
"""
        windows = check.battery_windows(history, 0)
        start = (
            check.dt.datetime(
                2027, 1, 15, 22, tzinfo=check.dt.timezone.utc
            ).timestamp()
            * 1000
        )
        # The screen stayed on across the TIME line and the quoted START; the window opens at -screen.
        self.assertEqual(
            [
                ((w["start"] - start) / HOUR, (w["end"] - start) / HOUR)
                for w in windows
            ],
            [(2, 3.5)],
        )
        self.assertEqual(windows[0]["running"], 0)
        self.assertEqual(
            check.describe_window(windows[0], None, ledger())["mA"], 33.3
        )

    def test_android_16_history_carries_wall_clock_stamps(self):
        history = """Battery History [Format: 2] (1% used, 46KB used of 4096KB, 100 strings using 6384):
  12-31 23:00:00.000 RESET:TIME: 2026-12-31-23-00-00
  12-31 23:00:00.000 100 status=charging plug=ac charge=4000 +running +screen +plugged
  12-31 23:30:00.000 100 status=discharging plug=none charge=4000 -plugged
  12-31 23:45:00.500 100 -screen +mobile_radio
  01-01 00:45:00.500 098 charge=3900 -mobile_radio -running +wake_lock=-1:"screen"
  01-01 01:45:00.500 097 charge=3850 +screen
"""
        windows = check.battery_windows(history, 60)
        self.assertEqual(len(windows), 1)
        start = check.dt.datetime(
            2026, 12, 31, 22, 45, 0, 500_000, tzinfo=check.dt.timezone.utc
        )
        self.assertEqual(windows[0]["start"], int(start.timestamp() * 1000))
        self.assertEqual(windows[0]["end"] - windows[0]["start"], 2 * HOUR)
        self.assertEqual(
            check.describe_window(windows[0], None, ledger())["mA"], 75.0
        )
        self.assertEqual(windows[0]["radio"], HOUR)
        self.assertEqual(
            check.battery_windows("  10-15 01:40:22.430 100 -screen\n", 0),
            [],
            "no year yet",
        )
        self.assertEqual(check.utc_offset_minutes("+0100"), 60)
        self.assertIsNone(check.utc_offset_minutes("unknown"))


class Main(unittest.TestCase):
    def test_foreground_summary_reports_cpu_per_minute_its_threads_and_frame_rates(
        self,
    ):
        # Totals from before an upgrade began recording spans never skew the rates.
        spans = check.foreground(
            ledger(
                foreground={
                    "ms": 120_000,
                    "cpuMs": 30_000,
                    "frames": 1_800,
                    "snapshots": 1_500,
                    "cpu": {
                        f"group{index}": {"utimeMs": index * 100, "stimeMs": 1}
                        for index in range(10)
                    },
                },
                totals={"frames/drawn": 1_000_000, "frames/snapshots": 900_000},
            ),
            {"displayRateHz": 120.0},
        )
        self.assertEqual(
            (spans["minutes"], spans["cpuMsPerMinute"]), (2.0, 15_000)
        )
        self.assertEqual(
            (
                spans["framesPerSecond"],
                spans["snapshotsPerSecond"],
                spans["displayRateHz"],
            ),
            (15.0, 12.5, 120.0),
        )
        self.assertEqual(
            [thread["group"] for thread in spans["threads"]],
            [f"group{index}" for index in range(9, 1, -1)],
            "the eight busiest, busiest first",
        )
        text = check.render({"items": [], "foreground": spans, "windows": []})
        self.assertIn(
            "Foreground: 2.0 min, 15000 ms CPU/min, frames 15.0/s, snapshots 12.5/s, display now 120.0 Hz",
            text,
        )
        self.assertIn("  group9 901 ms, group8 801 ms", text)

    def test_writes_a_summary_and_prints_every_item(self):
        with tempfile.TemporaryDirectory() as directory:
            capture = Path(directory)
            document = {
                "schema": 1,
                "live": {"utcOffsetMinutes": 60},
                "ledger": ledger(totals={"frames/idle_no_damage": 2}),
            }
            (capture / "dump.json").write_text(json.dumps(document))
            (capture / "batterystats-history.txt").write_text(HISTORY)
            (capture / "batterystats.txt").write_text(
                "Estimated battery capacity: 5000 mAh\n"
            )
            out = io.StringIO()
            with redirect_stdout(out):
                self.assertEqual(
                    check.main(["energy_check.py", str(capture)]), 0
                )
            text = out.getvalue()
            self.assertIn("[ 8] FLAG", text)
            self.assertIn("[ 1] PASS", text)
            self.assertIn("2027-01-15 08:20Z 2.0 h: 100.0 mA", text)
            summary = json.loads((capture / "summary.json").read_text())
            self.assertEqual(len(summary["items"]), 10)
            self.assertIn(
                "Foreground: 0.0 min, - ms CPU/min, frames -/s, snapshots -/s, display now - Hz",
                text,
            )
            (capture / "batterystats-history.txt").unlink()
            with redirect_stdout(io.StringIO()) as quiet:
                check.main(["energy_check.py", str(capture)])
            self.assertIn("none found", quiet.getvalue())
        with (
            redirect_stdout(io.StringIO()),
            redirect_stderr(io.StringIO()) as usage,
        ):
            self.assertEqual(check.main(["energy_check.py"]), 2)
        self.assertIn("Usage:", usage.getvalue())


FAKE_ADB = r"""#!/usr/bin/env bash
# A shell fake: a Python one costs an interpreter start per adb call.
if [ "$1" = -s ] && [ "$2" = phone ]; then shift 2; fi
printf '%s\n' "$*" >> "$FAKE_ADB_LOG"
document='{"schema": 1, "resetToken": "tok", "live": {"utcOffsetMinutes": 60, "nowUnixMs": 0},'
document+=' "ledger": {"salt": "", "totals": {"frames/idle_no_damage": 1}}}'
case "$*" in
    get-state) echo device ;;
    "shell dumpsys activity service "*--json*)
        case $FAKE_ADB_MODE in
            busy) echo "energy: busy, try again" ;;
            live) echo "SERVICE com.tntmux/.WorkspaceService 1 pid=2"; echo "    $document" ;;
            *) echo "No services match" ;;
        esac ;;
    "shell dumpsys activity service "*--reset*)
        if [ "${!#}" = "${FAKE_ADB_TOKEN:-tok}" ]; then echo "energy: counters reset"; else echo "energy: reset refused"; fi ;;
    "shell run-as com.tntmux "*|"shell run-as com.tntmux.dev "*)
        [ "$FAKE_ADB_MODE" = saved ] || exit 1
        echo '{"schema": 1, "salt": "5ec7e7", "totals": {}}' ;;
    "shell date"*) echo +0100 ;;
    *) echo ;;
esac
"""


class Script(unittest.TestCase):
    """scripts/energy-check.py against a fake adb."""

    def run_script(self, mode, *args, token="tok"):
        directory = tempfile.mkdtemp()
        self.addCleanup(__import__("shutil").rmtree, directory, True)
        adb = Path(directory) / "adb"
        adb.write_text(FAKE_ADB)
        adb.chmod(0o755)
        log = Path(directory) / "log"
        capture = Path(directory) / "capture"
        script = Path(__file__).resolve().parents[1] / "energy-check.py"
        env = dict(
            __import__("os").environ,
            ADB=str(adb),
            FAKE_ADB_LOG=str(log),
            FAKE_ADB_MODE=mode,
            FAKE_ADB_TOKEN=token,
            ENERGY_CHECK_RETRY_SECONDS="0",
        )
        result = __import__("subprocess").run(
            [
                __import__("sys").executable,
                str(script),
                "-s",
                "phone",
                "-o",
                str(capture),
                *args,
            ],
            env=env,
            capture_output=True,
            text=True,
            timeout=60,
        )
        return result, capture, log.read_text() if log.exists() else ""

    def test_a_live_readout_is_saved_analyzed_and_reset_with_its_own_token(
        self,
    ):
        result, capture, log = self.run_script("live", "--reset")
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertIn("[ 8] FLAG", result.stdout)
        self.assertTrue((capture / "summary.json").exists())
        self.assertEqual((capture / "tz.txt").read_text().strip(), "+0100")
        self.assertIn(
            "dumpsys activity service com.tntmux/.WorkspaceService --reset tok",
            log,
        )
        # The reset follows the readout directly, before the slower captures.
        self.assertLess(
            log.index("--reset"), log.index("batterystats --history")
        )
        refused, _, _ = self.run_script("live", "--reset", token="other")
        self.assertNotEqual(refused.returncode, 0)
        self.assertIn("--reset refused", refused.stderr)

    def test_the_saved_ledger_is_read_without_its_salt_and_busy_or_missing_readouts_fail(
        self,
    ):
        result, capture, _ = self.run_script("saved", "--reset")
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertIn("read the saved ledger", result.stderr)
        self.assertIn("nothing was reset", result.stderr)
        self.assertNotIn("5ec7e7", (capture / "dump.json").read_text())
        self.assertFalse((capture / "energy.raw").exists())
        missing, _, _ = self.run_script("none")
        self.assertNotEqual(missing.returncode, 0)
        self.assertIn("not debuggable", missing.stderr)
        began = __import__("time").monotonic()
        busy, _, log = self.run_script("busy")
        busy_seconds = __import__("time").monotonic() - began
        self.assertNotEqual(busy.returncode, 0)
        self.assertIn("stayed busy", busy.stderr)
        self.assertEqual(log.count("--json"), 3)
        self.assertLess(busy_seconds, 1, "the test sets no retry delay")

    def test_package_option_uses_explicit_component_and_dev_package(self):
        result, capture, log = self.run_script(
            "live", "--package", "com.tntmux.dev", "--reset"
        )
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertTrue((capture / "summary.json").exists())
        self.assertIn(
            "dumpsys activity service com.tntmux.dev/com.tntmux.WorkspaceService --json",
            log,
        )
        self.assertIn(
            "dumpsys activity service com.tntmux.dev/com.tntmux.WorkspaceService --reset tok",
            log,
        )
        self.assertIn("dumpsys batterystats com.tntmux.dev", log)

        saved, _, saved_log = self.run_script(
            "saved", "--package", "com.tntmux.dev"
        )
        self.assertEqual(saved.returncode, 0, saved.stderr)
        self.assertIn(
            "shell run-as com.tntmux.dev cat files/diagnostics/energy.json",
            saved_log,
        )

        bad, _, _ = self.run_script("live", "--package", "com.tntmux/bad")
        self.assertNotEqual(bad.returncode, 0)
        self.assertIn("invalid --package value", bad.stderr)


if __name__ == "__main__":
    unittest.main()
