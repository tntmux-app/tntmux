package com.tntmux.diagnostics

import com.tntmux.core.testing.connectionEnd
import com.tntmux.core.testing.energyHost
import com.tntmux.core.testing.energySnapshot
import com.tntmux.core.testing.notification
import com.tntmux.ffi.EnergyFailureCount
import com.tntmux.ffi.EnergyKindCounts
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class EnergyLedgerTest {
    @Test
    fun hashMatchesTheCoreVectorAndHexRoundTrips() {
        // crates/tntmux-core/src/energy.rs asserts the same digest.
        assertEquals(
            "bd1e61e7",
            energyHash("0123456789abcdef".toByteArray(), "host", "tim@mac.local:22"),
        )
        assertEquals("tim@mac.local:22", canonicalHost("tim", "mac.local", 22))
        assertEquals("@mac.local:2222", canonicalHost(null, "mac.local", 2222))
        assertNotEquals(
            energyHash(byteArrayOf(1), "host", "x"),
            energyHash(byteArrayOf(2), "host", "x"),
        )
        assertEquals(8, energyHash(ByteArray(0), "tile", "t1").length)
        val salt = byteArrayOf(0, 15, -1, 16)
        assertEquals("000fff10", salt.toHex())
        assertTrue(salt.contentEquals("000fff10".hexBytes()))
        assertEquals(0, "zz".hexBytes().size)
    }

    @Test
    fun snapshotCountersAreFlatNonZeroKeysAndDeltasSurviveRestarts() {
        val snapshot =
            energySnapshot(
                hosts =
                    listOf(
                        energyHost(
                            dormantMs = 60_000u,
                            kinds = listOf(EnergyKindCounts("sessions-changed", 2u, 36u, 0u, 0u)),
                            wireInDormant = 100u,
                            readsDormant = 2u,
                            quietProbes = 3u,
                            rtt = listOf(1uL, 0uL, 0uL, 0uL, 0uL, 0uL, 2uL),
                            failures = listOf(EnergyFailureCount("refused", 4u)),
                        ),
                    ),
                hours = List(24) { if (it == 5) 2uL else 0uL },
            )
        val counters = snapshot.counters()
        assertEquals(2L, counters["h/a1b2c3d4/kind/sessions-changed/dormant_lines"])
        assertEquals(36L, counters["h/a1b2c3d4/kind/sessions-changed/dormant_bytes"])
        assertNull(
            "zero counters are omitted",
            counters["h/a1b2c3d4/kind/sessions-changed/active_lines"],
        )
        assertEquals(60_000L, counters["h/a1b2c3d4/dormant_ms"])
        assertEquals(100L, counters["h/a1b2c3d4/wire/in_dormant"])
        assertEquals(10L, counters["h/a1b2c3d4/wire/in_active"])
        assertEquals(1L, counters["h/a1b2c3d4/wire/key_exchanges"])
        assertEquals(1L, counters["h/a1b2c3d4/wire/compressed_key_exchanges"])
        assertEquals(3L, counters["h/a1b2c3d4/probe/quiet"])
        assertEquals(2L, counters["h/a1b2c3d4/rtt/6"])
        assertEquals(4L, counters["h/a1b2c3d4/connect_failed/refused"])
        assertEquals(2L, counters["hour/5"])
        assertEquals(1L, counters["h/a1b2c3d4/opened"])

        assertEquals(
            mapOf("a" to 3L, "c" to 4L),
            counterDelta(mapOf("a" to 5L, "b" to 2L, "c" to 4L), mapOf("a" to 2L, "b" to 2L)),
        )
        assertEquals(
            "a dip within one process adds nothing",
            emptyMap<String, Long>(),
            counterDelta(mapOf("a" to 1L), mapOf("a" to 9L)),
        )
        assertEquals(
            mapOf("a" to 9L, "b" to 2L),
            com.tntmux.diagnostics.counterHigh(mapOf("a" to 9L), mapOf("a" to 1L, "b" to 2L)),
        )
        assertEquals(mapOf("a" to 3L, "b" to 1L), mapOf("a" to 1L) + mapOf("a" to 2L, "b" to 1L))
        assertEquals(listOf(3, 4), listOf(1, 2, 3, 4).bounded(2))
        val small = listOf(1)
        assertSame(small, small.bounded(2))
    }

    @Test
    fun ringEntriesFoldOncePerSequenceWithTheirNetwork() {
        val snapshot =
            energySnapshot(
                notifications = listOf(notification(1u), notification(3u, kind = "window-renamed")),
                ends =
                    listOf(
                        connectionEnd(2u, unixMs = 50u),
                        connectionEnd(4u, unixMs = 150u, cause = "read-error"),
                    ),
            )
        assertEquals(4L, snapshot.lastSeq())
        assertEquals(0L, energySnapshot().lastSeq())
        assertEquals(listOf("window-renamed"), snapshot.newNotifications(2).map { it.kind })
        val ledger =
            EnergyLedger(
                network =
                    listOf(
                        NetworkEntry(100, true, "wifi", "wifi", "vpn+wifi"),
                        NetworkEntry(200, true, "cellular", "cellular,wifi", "cellular+vpn"),
                    ),
            )
        val ends = snapshot.newEnds(0) { ledger.networkAt(it, "unknown") }
        assertEquals(
            "an end before the first network record is unknown",
            listOf("unknown", "vpn+wifi"),
            ends.map { it.network },
        )
        assertEquals("read-error", ends[1].cause)
        assertEquals(60_000L, ends[0].livedMs)
        assertEquals("cellular+vpn", ledger.networkAt(250, "unknown"))
        assertEquals("unknown", EnergyLedger().networkAt(250, "unknown"))
    }

    @Test
    fun periodsOpenFoldCloseAndStayBounded() {
        val notifications = listOf(NotificationEntry(1, "h", "sessions-changed", 1, 18))
        val ends = listOf(EndEntry(1, "h", 1, 1, true, cause = "remote-eof"))
        val closedOnly = EnergyLedger().foldCore(mapOf("x" to 2L), notifications, ends)
        assertEquals(mapOf("x" to 2L), closedOnly.totals)
        assertTrue(closedOnly.periods.isEmpty())
        assertSame(closedOnly, closedOnly.updateOpenPeriod { error("no open period") })
        assertSame(closedOnly, closedOnly.closePeriod(5, "return"))

        var ledger =
            closedOnly
                .withOpenPeriod(BackgroundPeriod(startUnixMs = 100))
                .foldCore(mapOf("x" to 3L), notifications, emptyList())
        assertEquals(mapOf("x" to 3L), ledger.openPeriod()!!.counters)
        assertEquals(mapOf("x" to 5L), ledger.totals)
        assertEquals(2, ledger.notifications.size)
        ledger = ledger.closePeriod(50, "return")
        assertNull(ledger.openPeriod())
        assertEquals("an end before the start is clamped", 100L, ledger.periods.last().endUnixMs)
        assertEquals("return", ledger.periods.last().endedBy)

        repeat(MAX_PERIODS + 3) {
            ledger =
                ledger
                    .withOpenPeriod(BackgroundPeriod(startUnixMs = 200L + it))
                    .closePeriod(300L + it, "return")
        }
        // A new open period replaces a stale one rather than adding two.
        ledger =
            ledger
                .withOpenPeriod(BackgroundPeriod(startUnixMs = 1))
                .withOpenPeriod(BackgroundPeriod(startUnixMs = 2))
        assertEquals(MAX_PERIODS, ledger.periods.size)
        assertEquals(2L, ledger.openPeriod()!!.startUnixMs)
        assertEquals(1, ledger.periods.count { it.endUnixMs == null })
        ledger = ledger.count("save/ok").count("save/micros", 40)
        assertEquals(1L, ledger.totals["save/ok"])
        assertEquals(40L, ledger.totals["save/micros"])
    }

    @Test
    fun resetKeepsOnlyTheSaltAndExitWatermarkAndDecodeEnforcesBounds() {
        val full =
            EnergyLedger(
                salt = "00ff",
                sinceUnixMs = 1,
                savedUnixMs = 9,
                totals = mapOf("x" to 1L),
                periods =
                    List(MAX_PERIODS + 5) {
                        BackgroundPeriod(
                            startUnixMs = it.toLong(),
                            endUnixMs = it + 1L,
                            networks = List(MAX_PERIOD_NETWORKS + 3) { n -> "n$n" },
                        )
                    },
                notifications =
                    List(MAX_NOTIFICATIONS + 1) { NotificationEntry(it.toLong(), "h", "k", 1, 1) },
                ends = List(MAX_ENDS + 1) { EndEntry(it.toLong(), "h", 1, 1, false, cause = "c") },
                handovers =
                    listOf(
                        Handover(
                            1,
                            "wifi",
                            "cellular",
                            (0..MAX_HANDOVER_HOSTS + 2).associate { "h$it" to HandoverHost() },
                        ),
                    ),
                starts = listOf(StartEntry(1, "start", true)),
                exitWatermark = 77,
                foreground =
                    com.tntmux.diagnostics.ForegroundCpu(
                        cpu =
                            (0 until MAX_FOREGROUND_GROUPS + 6).associate {
                                "g$it" to
                                    com.tntmux.diagnostics.CpuGroup(
                                        1,
                                        it.toLong(),
                                        0,
                                        it.toLong(),
                                        0,
                                    )
                            },
                    ),
            )
        val reset = full.reset(500)
        assertEquals(
            EnergyLedger(salt = "00ff", sinceUnixMs = 500, savedUnixMs = 9, exitWatermark = 77),
            reset,
        )

        val sane = full.sanitized()!!
        assertEquals(MAX_PERIODS, sane.periods.size)
        assertEquals(MAX_PERIOD_NETWORKS, sane.periods.first().networks.size)
        assertEquals(MAX_NOTIFICATIONS, sane.notifications.size)
        assertEquals(MAX_ENDS, sane.ends.size)
        assertEquals(MAX_HANDOVER_HOSTS, sane.handovers.single().hosts.size)
        val groups = sane.foreground.cpu
        assertEquals(MAX_FOREGROUND_GROUPS, groups.size)
        assertEquals("the busiest stay", 69L, groups.getValue("g69").utimeMs)
        assertEquals(
            "the quietest seven add up as other",
            (0L..6L).sum(),
            groups.getValue("other").utimeMs,
        )
        assertEquals(1, groups.getValue("other").threads)
        // Spans keep merging into the existing other, and a group seen once keeps its total.
        val more =
            sane.foreground.plus(
                com.tntmux.diagnostics.ForegroundCpu(
                    ms = 5,
                    cpu =
                        mapOf(
                            "late" to com.tntmux.diagnostics.CpuGroup(2, 0, 0, 0, 0),
                        ),
                ),
            )
        assertEquals(MAX_FOREGROUND_GROUPS, more.cpu.size)
        assertEquals(5L, more.ms)
        assertEquals(69L, more.cpu.getValue("g69").utimeMs)
        assertEquals((0L..6L).sum(), more.cpu.getValue("other").utimeMs)
        assertEquals("thread counts are a high-water mark", 2, more.cpu.getValue("other").threads)
        assertNull("another schema starts over", full.copy(schema = 2).sanitized())
        assertNull("a missing salt starts over", full.copy(salt = "").sanitized())
    }

    @Test
    fun histogramsBucketValuesAndReadQuantilesAndReturnsJoinTheirPeriod() {
        val edges = listOf(10L, 100L)
        assertEquals(0, com.tntmux.diagnostics.bucketOf(9, edges))
        assertEquals(1, com.tntmux.diagnostics.bucketOf(10, edges))
        assertEquals(2, com.tntmux.diagnostics.bucketOf(1_000, edges))
        assertNull(com.tntmux.diagnostics.quantileEdge(listOf(0, 0, 0), edges, 0.5))
        assertEquals(10L, com.tntmux.diagnostics.quantileEdge(listOf(5, 4, 1), edges, 0.5))
        assertEquals(100L, com.tntmux.diagnostics.quantileEdge(listOf(5, 4, 1), edges, 0.9))
        assertEquals(-1L, com.tntmux.diagnostics.quantileEdge(listOf(5, 4, 1), edges, 1.0))
        assertEquals(10L, com.tntmux.diagnostics.quantileEdge(listOf(5, 4, 1), edges, 0.0))

        val ended =
            EnergyLedger(
                periods =
                    listOf(
                        BackgroundPeriod(startUnixMs = 0, endUnixMs = 1_000, endedBy = "return"),
                    ),
            )
        val joined = ended.returnedAfterPeriod(2_000, 300).returnedAfterPeriod(3_000, 120)
        assertEquals(300L, joined.periods.single().returnLatencyMs)
        assertSame(
            "too late",
            ended,
            ended.returnedAfterPeriod(1_000 + com.tntmux.diagnostics.RETURN_WINDOW_MS + 1, 5),
        )
        val exited =
            EnergyLedger(
                periods =
                    listOf(BackgroundPeriod(startUnixMs = 0, endUnixMs = 1_000, endedBy = "exit")),
            )
        assertSame(exited, exited.returnedAfterPeriod(2_000, 5))
        val open = EnergyLedger(periods = listOf(BackgroundPeriod(startUnixMs = 0)))
        assertSame(open, open.returnedAfterPeriod(2_000, 5))
        val none = EnergyLedger()
        assertSame(none, none.returnedAfterPeriod(2_000, 5))
        val bounded =
            EnergyLedger(
                    salt = "00",
                    returns =
                        List(com.tntmux.diagnostics.MAX_RETURNS + 1) {
                            com.tntmux.diagnostics.ReturnEntry(
                                it.toLong(),
                                0,
                                "return",
                                "revalidated",
                                1,
                                1,
                                1,
                            )
                        },
                    reseeds =
                        List(com.tntmux.diagnostics.MAX_RESEEDS + 1) {
                            com.tntmux.diagnostics.ReseedEntry(0, "resync", 1, "visible")
                        },
                )
                .sanitized()!!
        assertEquals(com.tntmux.diagnostics.MAX_RETURNS, bounded.returns.size)
        assertEquals(com.tntmux.diagnostics.MAX_RESEEDS, bounded.reseeds.size)
    }
}
