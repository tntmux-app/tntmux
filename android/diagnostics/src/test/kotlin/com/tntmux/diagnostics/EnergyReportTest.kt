package com.tntmux.diagnostics

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class EnergyReportTest {
    private val hour = 3_600_000L

    private fun ledger() =
        EnergyLedger(
            salt = "5ec7e7",
            sinceUnixMs = 0,
            totals =
                mapOf(
                    "h/a1b2c3d4/dormant_ms" to 2 * hour,
                    "h/a1b2c3d4/kind/sessions-changed/dormant_lines" to 6L,
                    "h/a1b2c3d4/kind/reply/dormant_lines" to 40L,
                    "h/a1b2c3d4/wire/in_dormant" to 900L,
                    "h/a1b2c3d4/wire/reads_dormant" to 7L,
                    "h/a1b2c3d4/probe/resume" to 4L,
                    "h/a1b2c3d4/rtt/2" to 3L,
                    "h/a1b2c3d4/wire/key_exchanges" to 2L,
                    "h/a1b2c3d4/wire/compressed_key_exchanges" to 1L,
                    "h/e5f6a7b8/opened" to 1L,
                    "hour/3" to 6L,
                    "recovery/attempts" to 2L,
                    "save/ok" to 3L,
                ),
            periods =
                listOf(
                    BackgroundPeriod(
                        startUnixMs = 0,
                        endUnixMs = hour,
                        endedBy = "return",
                        networks = listOf("vpn+wifi", "cellular+vpn"),
                        counters =
                            mapOf(
                                "h/a1b2c3d4/wire/reads_dormant" to 3L,
                                "h/a1b2c3d4/kind/sessions-changed/dormant_lines" to 2L,
                                "h/a1b2c3d4/kind/reply/dormant_lines" to 9L,
                            ),
                        cpuMs = 120,
                        cpu =
                            mapOf(
                                "tntmux-core" to CpuGroup(2, 30, 10, 4, 1),
                                "idle" to CpuGroup(1),
                            ),
                        recoveryAttempts = 1,
                        standbyBucket = 10,
                    ),
                    BackgroundPeriod(startUnixMs = 2 * hour, backgroundOnlyStart = true),
                ),
            notifications = listOf(NotificationEntry(5, "a1b2c3d4", "sessions-changed", 1, 18)),
            ends =
                listOf(
                    EndEntry(
                        10,
                        "a1b2c3d4",
                        60_000,
                        5_000,
                        true,
                        cause = "remote-eof",
                        network = "vpn+wifi",
                    ),
                    EndEntry(
                        20,
                        "a1b2c3d4",
                        1_000,
                        0,
                        false,
                        cause = "read-error",
                        detail = "ConnectionReset",
                    ),
                ),
            network =
                listOf(
                    NetworkEntry(30, true, "wifi", "wifi", "vpn+wifi"),
                    NetworkEntry(40, false, "wifi", "", "none"),
                ),
            handovers =
                listOf(
                    Handover(
                        40,
                        "wifi",
                        "",
                        mapOf(
                            "a1b2c3d4" to
                                HandoverHost(live = true, attempts = 2, reconnectedMs = 4_000),
                            "e5f6a7b8" to HandoverHost(attempts = 1, failed = true),
                        ),
                    ),
                ),
            exits = listOf(ExitEntry(50, 1234, "low-memory", 125, 50_000, 90_000)),
            starts = listOf(StartEntry(60, "sticky-restart", false), StartEntry(70, "start", true)),
        )

    private fun live(foreground: Boolean, platform: PlatformState, displayRateHz: Float? = null) =
        LiveState(
            nowUnixMs = 3 * hour,
            utcOffsetMinutes = 60,
            foreground = foreground,
            network = "vpn+wifi",
            primary = "wifi:100",
            serviceForeground = !foreground,
            liveConnections = mapOf("a1b2c3d4" to 1),
            dormantConnections = mapOf("a1b2c3d4" to 1),
            platform = platform,
            displayRateHz = displayRateHz,
        )

    @Test
    fun textHasOneSectionPerItemWithRatesAndOutcomes() {
        val text =
            energyReportText(
                ledger(),
                live(
                    foreground = false,
                    PlatformState(37, 10, false, true, true),
                ),
                "feedbeef",
            )
        for (expected in
            listOf(
                "UTC offset 60 min",
                "app background, service foreground, network vpn+wifi",
                "--reset feedbeef",
                "[1] Notifications while dormant",
                "a1b2c3d4: 120 dormant min, 6 notifications (3.0/h) sessions-changed=6",
                "e5f6a7b8: 0 dormant min, 0 notifications (-/h)",
                "dormant wire in 900 B/7 reads",
                "key exchanges 2 (1 compressed)",
                "by UTC hour: 0 0 0 6 0",
                "sessions-changed 1 lines 18 B",
                "[3] Connection ends",
                "remote-eof: 1",
                "read-error: 1",
                "remote-eof  lived 60s idle 5s dormant on vpn+wifi",
                "read-error ConnectionReset lived 1s idle 0s on ",
                "[4] Network",
                "+wifi → wifi (vpn+wifi)",
                "-wifi → none (none)",
                "handover 1970-01-01T00:00:00.040Z wifi → none: a1b2c3d4 2 attempts reconnected 4000ms, e5f6a7b8 1 attempts failed",
                "recovery attempts 2 (background 0)",
                "[5] CPU: background periods and the foreground",
                "60 min return: cpu 120 ms, 3 dormant reads, 2 notifications, 1 recovery attempts, networks vpn+wifi→cellular+vpn, bucket 10",
                "tntmux-core×2: 40 ms, 4+1 switches",
                "open  restored: cpu - ms, 0 dormant reads, 0 notifications, 0 recovery attempts, networks , bucket -",
                "[9] Keepalive probes",
                "quiet 0, resume 4",
                "0/0/3/0/0/0/0",
                "[10] Platform",
                "sdk 37, standby bucket 10, background restricted false, battery optimization exempt true, vpn true",
                "exit 1970-01-01T00:00:00.050Z low-memory importance 125 pss 50000 KB",
                "start 1970-01-01T00:00:00.060Z sticky-restart\n",
                "start 1970-01-01T00:00:00.070Z start foreground",
                "saves 3 ok, 0 failed",
            )) {
            assertTrue("missing '$expected' in:\n$text", text.contains(expected))
        }
        assertFalse("idle thread groups are omitted", text.contains("idle×"))

        val bare =
            energyReportText(
                EnergyLedger(salt = "00"),
                live(foreground = true, PlatformState(26)),
                "t",
            )
        assertTrue(bare.contains("app foreground, service not foreground"))
        assertTrue(
            bare.contains(
                "sdk 26, standby bucket -, background restricted -, battery optimization exempt -, vpn -",
            ),
        )
    }

    @Test
    fun jsonCarriesTheLedgerAndLiveStateButNeverTheSalt() {
        val json =
            energyReportJson(ledger(), live(foreground = false, PlatformState(37)), "feedbeef")
        assertFalse(json.contains("5ec7e7"))
        val root = Json.parseToJsonElement(json).jsonObject
        assertEquals(1, root["schema"]!!.jsonPrimitive.int)
        assertEquals("feedbeef", root["resetToken"]!!.jsonPrimitive.content)
        assertEquals(60, root["live"]!!.jsonObject["utcOffsetMinutes"]!!.jsonPrimitive.int)
        val totals = root["ledger"]!!.jsonObject["totals"]!!.jsonObject
        assertEquals(6L, totals["hour/3"]!!.jsonPrimitive.long)
        assertTrue(json.endsWith("\n"))
    }

    @Test
    fun appSectionsReportLatencyQuantilesReseedsVisibilityAndIdleRendering() {
        val ledger =
            EnergyLedger(
                salt = "00",
                totals =
                    mapOf(
                        "return/return/revalidated" to 10L,
                        "return/reveal/local" to 3L,
                        "return_ms/revalidated/vpn+wifi/2" to 8L,
                        "return_ms/revalidated/vpn+wifi/5" to 2L,
                        "return_ms/reconnected/cellular+vpn/10" to 1L,
                        "first_frame_ms/0" to 9L,
                        "reseed/return/cellular+vpn/count" to 4L,
                        "reseed/return/cellular+vpn/bytes" to 400_000L,
                        "reseed_size/return/cellular+vpn/5" to 4L,
                        "reseed/visible_resync" to 1L,
                        "output/visible/bytes" to 750L,
                        "output/partial/bytes" to 150L,
                        "output/neighbour/bytes" to 100L,
                        "output/reduced/bytes" to 200L,
                        "output/visible/ms" to 120_000L,
                        "output/background/bytes" to 9_999L,
                        "frames/drawn" to 500L,
                        "frames/idle" to 40L,
                        "frames/idle_no_damage" to 2L,
                        "frames/idle_blink" to 30L,
                        "frames/idle_other" to 8L,
                        "display/raised_idle_ms" to 61_000L,
                        "display/request_idle_ms" to 90_000L,
                        "display/max_rate" to 120L,
                        "display/output_cap_ms" to 45_000L,
                        "frames/snapshots" to 240L,
                    ),
                foreground =
                    com.tntmux.diagnostics.ForegroundCpu(
                        120_000,
                        3_000,
                        mapOf(
                            "RenderThread" to com.tntmux.diagnostics.CpuGroup(1, 900, 300, 50, 5),
                            "main" to com.tntmux.diagnostics.CpuGroup(1, 1_000, 400, 60, 6),
                        ),
                        frames = 1_800,
                        snapshots = 1_500,
                    ),
                returns =
                    listOf(
                        com.tntmux.diagnostics.ReturnEntry(
                            1,
                            5,
                            "return",
                            "revalidated",
                            180,
                            3_600_000,
                            4_096,
                            firstFrameMs = 16,
                            network = "vpn+wifi",
                            tile = "c0ffee00",
                        ),
                        com.tntmux.diagnostics.ReturnEntry(2, 6, "reveal", "local", 0, 1_000, 0),
                    ),
            )
        val text =
            energyReportText(
                ledger,
                live(foreground = true, PlatformState(37), displayRateHz = 119.88f),
                "t",
            )
        for (expected in
            listOf(
                "foreground 2 min: cpu 3000 ms (1500 ms/min), 15.0 frames/s, 12.5 snapshots/s\n" +
                    "    main×1: 1400 ms, 60+6 switches\n    RenderThread×1: 1200 ms",
                "snapshots 240, display now 120 Hz",
                "[2] Return and reveal latency",
                "return/revalidated: 10",
                "reveal/local: 3",
                "revalidated/vpn+wifi: p50 <100 ms, p90 <500 ms",
                "reconnected/cellular+vpn: p50 more ms, p90 more ms",
                "first frame after Live: p50 <25 ms, p90 <25 ms",
                "c0ffee00 return revalidated 180 ms (+16 ms frame) after 3600s, 4096 B on vpn+wifi",
                "reveal local 0 ms (+- ms frame)",
                "[6] Reseeds",
                "return/cellular+vpn: 4, 400000 B, median <262144 B",
                "resyncs of a tile in view: 1",
                "[7] Foreground output by visibility",
                "visible: 750 B, 2 min",
                "grace: 0 B, 0 min",
                "reduced: 200 B, 0 min",
                "not on screen: 8.3% of 1200 B",
                "[8] Idle rendering",
                "frames 500, idle 40 (no damage 2, cursor blink 30, other 8)",
                "idle above 60 Hz 61s, idle with a 120 Hz request 90s, max 120 Hz, output capped 45s",
            )) {
            assertTrue("missing '$expected' in:\n$text", text.contains(expected))
        }
        val empty =
            energyReportText(
                EnergyLedger(salt = "00"),
                live(foreground = true, PlatformState(37)),
                "t",
            )
        assertTrue(empty.contains("first frame after Live: p50 - ms, p90 - ms"))
        assertTrue(empty.contains("not on screen: -% of 0 B"))
        assertTrue(empty.contains("foreground 0 min: cpu 0 ms\n"))
        assertTrue(empty.contains("snapshots 0, display now -"))
    }

    @Test
    fun compactEnergySummaryFormatsRedactedTelemetrySections() {
        val summary =
            compactEnergySummary(
                ledger(),
                live(
                    foreground = false,
                    PlatformState(
                        sdk = 37,
                        standbyBucket = 10,
                        backgroundRestricted = false,
                        batteryOptimizationExempt = true,
                        vpn = true,
                    ),
                    displayRateHz = 120f,
                ),
            )
        val joined = summary.lines.joinToString("\n")
        assertFalse(joined.contains("5ec7e7"))
        assertTrue(joined.contains("state: app=bg service=fg"))
        assertTrue(joined.contains("exits(1): "))
        assertTrue(joined.contains("ends(2): read-error=1 remote-eof=1"))
        assertTrue(joined.contains("a1b2c3d4 remote-eof"))
        assertTrue(joined.contains("handovers(1):"))
        assertTrue(joined.contains("wifi->none: a1b2c3d4 2att 4000ms, e5f6a7b8 1att failed"))
    }
}
