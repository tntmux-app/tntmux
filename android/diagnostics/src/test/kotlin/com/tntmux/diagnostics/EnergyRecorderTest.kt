package com.tntmux.diagnostics

import com.tntmux.core.model.SavedHost
import com.tntmux.core.testing.FakeEnergyClock
import com.tntmux.core.testing.FakeEnergyPlatform
import com.tntmux.core.testing.cpuSample
import com.tntmux.core.testing.energyHost
import com.tntmux.core.testing.energySnapshot
import com.tntmux.core.testing.host
import com.tntmux.ffi.EnergyKindCounts
import com.tntmux.ffi.EnergySnapshot
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.nio.file.Files
import java.util.concurrent.Executor
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class EnergyRecorderTest {
    private val dir = Files.createTempDirectory("energy").toFile()
    private val file = File(dir, "diagnostics/energy.json")
    private val clock = FakeEnergyClock()
    private val platform = FakeEnergyPlatform()
    private var snapshot: EnergySnapshot? = energySnapshot(hosts = emptyList())
    private val salt = ByteArray(16) { it.toByte() }
    private val host = SavedHost("h1", "Mac", "mac.local", 22, "tim")
    private val hash = energyHash(salt, "host", canonicalHost("tim", "mac.local", 22))

    @After
    fun cleanUp() {
        dir.deleteRecursively()
    }

    private fun recorder(
        store: EnergyStore = EnergyStore(file),
        executor: Executor = Executor { it.run() },
    ) =
        EnergyRecorder(
            store,
            platform,
            { snapshot },
            executor,
            clock,
            random = ::random,
            dumpWaitMs = 50,
        )

    private var draws = 0

    /** The salt, then a fresh value per reset token. */
    private fun random(size: Int) =
        if (size == salt.size) salt.copyOf() else ByteArray(size) { (++draws).toByte() }

    private fun EnergyRecorder.dumpText(vararg args: String, foreground: Boolean = true): String =
        StringWriter().also { dump(PrintWriter(it), args.toList(), foreground) }.toString()

    private fun saved() = EnergyStore(file).load()!!

    private fun grown(lines: ULong, instance: ULong = 7u) =
        energySnapshot(
            instance = instance,
            hosts =
                listOf(
                    energyHost(
                        host = hash,
                        kinds =
                            listOf(
                                EnergyKindCounts("sessions-changed", lines, lines * 18u, 0u, 0u),
                            ),
                        dormantMs = lines * 60_000u,
                    ),
                ),
        )

    @Test
    fun backgroundPeriodsFoldCoreGrowthCpuAndPlatformStateOncePerTransition() {
        val energy = recorder()
        energy.foregrounded()
        energy.foregrounded()
        assertTrue("the first entry saves", saved().periods.isEmpty())
        assertEquals("0001020304050607", saved().salt.take(16))

        snapshot = grown(1u)
        clock.now += 1_000
        platform.cpu = cpuSample(1)
        energy.backgrounded(openTiles = true)
        energy.backgrounded(openTiles = true)
        var ledger = saved()
        val open = ledger.periods.single()
        assertNull(open.endUnixMs)
        assertEquals(clock.now, open.startUnixMs)
        assertEquals(listOf("unknown"), open.networks)
        assertEquals(10, open.standbyBucket)
        assertEquals(
            "foreground growth goes to the totals only",
            emptyMap<String, Long>(),
            open.counters,
        )
        assertEquals(1L, ledger.totals["h/$hash/kind/sessions-changed/dormant_lines"])

        snapshot = grown(3u)
        platform.cpu = cpuSample(4)
        clock.now += 3_600_000
        energy.foregrounded()
        ledger = saved()
        val closed = ledger.periods.single()
        assertEquals("return", closed.endedBy)
        assertEquals(clock.now, closed.endUnixMs)
        assertEquals(2L, closed.counters["h/$hash/kind/sessions-changed/dormant_lines"])
        assertEquals(120_000L, closed.counters["h/$hash/dormant_ms"])
        assertEquals("30 process ticks of 10 ms", 300L, closed.cpuMs)
        assertEquals(60L, closed.cpu!!["tntmux-core"]!!.utimeMs)
        assertEquals(3L, ledger.totals["h/$hash/kind/sessions-changed/dormant_lines"])
        assertEquals("the third save is counted after it is written", 2L, ledger.totals["save/ok"])
        assertTrue(ledger.totals["save/micros"]!! > 0)

        // A different pid (or no reading) leaves the period without CPU.
        energy.backgrounded(openTiles = true)
        platform.cpu = cpuSample(9, pid = 200)
        energy.foregrounded()
        assertNull(saved().periods.last().cpuMs)
        platform.cpu = null
        energy.backgrounded(openTiles = true)
        energy.foregrounded()
        assertNull(saved().periods.last().cpu)
    }

    @Test
    fun foregroundSpansFoldCpuPerThreadGroupOnLeavingAndAtEachReadout() {
        val energy = recorder()
        energy.frameDrawn(1, content = false)
        assertTrue(
            "no rate before a terminal reports one",
            energy.dumpText().contains("display now -"),
        )
        energy.foregrounded()
        clock.now += 60_000
        platform.cpu = cpuSample(2)
        energy.displayRate(120f)
        repeat(6) { energy.frameDrawn(1, content = false) }
        val text = energy.dumpText()
        assertTrue(text, text.contains("foreground 1 min: cpu 200 ms (200 ms/min), 0.1 frames/s"))
        assertTrue(text, text.contains("tntmux-core×1: 40 ms, 6+2 switches"))
        assertTrue(text, text.contains("display now 120 Hz"))
        assertTrue(energy.dumpText("--json").contains("\"displayRateHz\":120.0"))
        // The readout began the next span: leaving adds only what came after it.
        clock.now += 60_000
        platform.cpu =
            com.tntmux.diagnostics.CpuSample(
                100,
                50,
                listOf(com.tntmux.diagnostics.ThreadSample(100, "com.tntmux", 3, 3, 3, 0)),
            )
        energy.backgrounded(openTiles = false)
        var foreground = saved().foreground
        assertEquals(120_000L, foreground.ms)
        assertEquals(500L, foreground.cpuMs)
        assertEquals("frames count over the spans only", 6L, foreground.frames)
        assertEquals(30L, foreground.cpu["main"]!!.utimeMs)
        assertEquals(
            "a group missing from a span keeps its total",
            40L,
            foreground.cpu["tntmux-core"]!!.utimeMs,
        )
        assertTrue(energy.dumpText().contains("display now -"))
        // Another process's reading, or none, adds nothing.
        energy.foregrounded()
        platform.cpu = cpuSample(9, pid = 200)
        clock.now += 60_000
        energy.backgrounded(openTiles = false)
        platform.cpu = null
        energy.foregrounded()
        energy.backgrounded(openTiles = false)
        assertEquals(foreground, saved().foreground)
        // A reading that fails mid-span leaves the span open for the next one.
        platform.cpu = cpuSample(5)
        energy.foregrounded()
        clock.now += 60_000
        platform.cpu = null
        energy.dumpText()
        clock.now += 60_000
        platform.cpu = cpuSample(6)
        energy.backgrounded(openTiles = false)
        assertEquals(foreground.ms + 120_000, saved().foreground.ms)
        assertEquals(foreground.cpuMs + 100, saved().foreground.cpuMs)
        // A reset in the foreground starts the span over.
        platform.cpu = cpuSample(10)
        energy.foregrounded()
        clock.now += 60_000
        val token = Regex("reset token (\\w+)").find(energy.dumpText())!!.groupValues[1]
        assertTrue(energy.dumpText("--reset", token).contains("counters reset"))
        assertEquals(0L, saved().foreground.ms)
        clock.now += 60_000
        platform.cpu = cpuSample(11)
        energy.backgrounded(openTiles = false)
        foreground = saved().foreground
        assertEquals(60_000L, foreground.ms)
        assertEquals(100L, foreground.cpuMs)
    }

    @Test
    fun aNewProcessClosesTheOpenPeriodAsADeathAndFoldsItsCoreFromZero() {
        EnergyStore(file)
            .save(
                EnergyLedger(
                    salt = salt.joinToString("") { "%02x".format(it) },
                    sinceUnixMs = 1,
                    savedUnixMs = 500,
                    periods = listOf(BackgroundPeriod(startUnixMs = 400)),
                    exitWatermark = 100,
                    totals = mapOf("h/$hash/kind/sessions-changed/dormant_lines" to 5L),
                ),
            )
        platform.exits += ExitEntry(90, 1, "crash", 100, 1, 1)
        platform.exits += ExitEntry(450, 2, "low-memory", 125, 1, 1)
        snapshot = grown(2u, instance = 99u)
        val energy = recorder()
        assertEquals(listOf(100L), platform.exitQueries)
        energy.foregrounded()
        val ledger = saved()
        assertEquals("death", ledger.periods.single().endedBy)
        assertEquals(450L, ledger.periods.single().endUnixMs)
        assertEquals(listOf("low-memory"), ledger.exits.map { it.reason })
        assertEquals(450L, ledger.exitWatermark)
        assertEquals(7L, ledger.totals["h/$hash/kind/sessions-changed/dormant_lines"])

        // Without an exit record, the death is placed at the last save.
        EnergyStore(file)
            .save(
                ledger.copy(
                    periods = listOf(BackgroundPeriod(startUnixMs = 600)),
                    savedUnixMs = 700,
                ),
            )
        platform.exits.clear()
        clock.now = 800
        recorder().foregrounded()
        val again = saved()
        assertEquals(700L, again.periods.last().endUnixMs)
        assertEquals(450L, again.exitWatermark)
    }

    @Test
    fun serviceRestoresStartsAndExitOpenAndCloseBackgroundPeriods() {
        val energy = recorder()
        energy.serviceStart("sticky-restart")
        energy.backgroundRestore(restored = false)
        assertFalse("nothing restored: no period and no write", file.exists())
        energy.backgroundRestore(restored = true)
        energy.backgroundRestore(restored = true)
        var ledger = saved()
        assertTrue(ledger.periods.single().backgroundOnlyStart)
        assertEquals(1L, ledger.totals["start/sticky-restart"])
        assertFalse(ledger.starts.single().foreground)
        energy.exited()
        ledger = saved()
        assertEquals("exit", ledger.periods.single().endedBy)
        energy.foregrounded()
        energy.backgroundRestore(restored = true)
        assertTrue(
            "restores while visible open nothing",
            saved().periods.all { it.endUnixMs != null },
        )
        // Exit from the app: the Activity finishes, and its stop opens no period without tiles.
        energy.recoveryAttempt(host)
        energy.exited()
        energy.recoveryResult(host, null)
        energy.backgrounded(openTiles = false)
        energy.foregrounded()
        assertEquals(1, saved().periods.size)
        assertNull("Exit forgets pending attempts", saved().totals["recovery/reconnected"])

        // A readout never creates the core; once it exists, it is read with the salt.
        val salts = mutableListOf<ByteArray>()
        val created = lazy {
            object : com.tntmux.ffi.TntmuxCore(com.tntmux.ffi.NoHandle) {
                override fun energySnapshot(salt: ByteArray): EnergySnapshot =
                    energySnapshot().also { salts += salt }
            }
        }
        val read = com.tntmux.diagnostics.coreSnapshots(created)
        assertNull(read(byteArrayOf(1)))
        assertFalse(created.isInitialized())
        created.value
        assertEquals(7uL, read(byteArrayOf(2))!!.instance)
        assertEquals(listOf(2.toByte()), salts.single().toList())
    }

    @Test
    fun handoversTrackEveryLiveHostThroughRecovery() {
        fun sample(
            available: Boolean,
            transport: String,
            physical: String,
            primary: String,
            vpn: Boolean = true,
        ) = NetworkSample(available, transport, physical, primary, vpn)
        val energy = recorder()
        energy.foregrounded()
        // A first open is not a reconnect.
        energy.recoveryResult(host, null)
        energy.recoveryAttempt(host)
        // The registration replays Wi-Fi, then cellular beside it: a baseline, not a handover.
        energy.network(sample(true, "wifi", "wifi", "wifi:100"))
        energy.network(sample(true, "cellular", "cellular,wifi", "wifi:100"))
        energy.backgrounded(openTiles = true)
        snapshot =
            energySnapshot(
                hosts = listOf(energyHost(host = hash), energyHost(host = "dormant1", live = 0u)),
            )
        clock.now += 10_000
        energy.network(sample(false, "wifi", "cellular", "cellular:101"))
        energy.network(sample(false, "other", "cellular", "cellular:101"))
        clock.now += 1_000
        energy.recoveryAttempt(host)
        energy.recoveryAttempt(host)
        energy.recoveryResult(host, true)
        clock.now += 3_000
        energy.recoveryResult(host, null)
        energy.recoveryResult(host, null)
        energy.recoveryResult(SavedHost("h2", "Other", "other.local", 22, "tim"), false)
        energy.foregrounded()
        val ledger = saved()
        val handover = ledger.handovers.single()
        assertEquals("wifi" to "cellular", handover.from to handover.to)
        assertEquals(
            "reconnected once, timed from the handover",
            HandoverHost(live = true, attempts = 2, reconnectedMs = 4_000),
            handover.hosts.getValue(hash),
        )
        assertEquals(
            "the host that wasn't live failed",
            listOf(HandoverHost(failed = true)),
            (handover.hosts - hash).values.toList(),
        )
        assertEquals(
            "repeats are not changes",
            listOf("wifi+vpn", "cellular+vpn"),
            ledger.periods.single().networks,
        )
        assertEquals(2, ledger.periods.single().recoveryAttempts)
        assertEquals(2L, ledger.totals["recovery/attempts_background"])
        assertEquals(1L, ledger.totals["recovery/attempts_foreground"])
        assertEquals(1L, ledger.totals["recovery/retry"])
        assertEquals(
            "one host, many tiles: one reconnect",
            1L,
            ledger.totals["recovery/reconnected"],
        )
        assertEquals(1L, ledger.totals["recovery/attention"])
        assertEquals(1L, ledger.totals["network/handovers"])
        assertEquals(4, ledger.network.size)
        assertEquals("cellular+vpn", ledger.network.last().active)

        // Long after the handover, recovery is not attributed to it.
        clock.now += HANDOVER_WINDOW_MS + 1
        energy.recoveryAttempt(host)
        energy.recoveryResult(host, null)
        energy.backgrounded(openTiles = true)
        assertEquals(2, saved().handovers.single().hosts.getValue(hash).attempts)

        // A new registration's baseline replaces the old primary without a handover.
        energy.network(sample(true, "baseline", "cellular", "cellular:200").copy(baseline = true))
        energy.network(sample(true, "cellular", "cellular", "cellular:200"))
        energy.foregrounded()
        assertEquals(1, saved().handovers.size)
        energy.backgrounded(openTiles = true)
        // A VPN going down and coming back keeps the primary: it relabels, never a handover.
        energy.network(sample(false, "vpn", "cellular", "cellular:200", vpn = false))
        energy.network(sample(true, "vpn", "cellular", "cellular:200"))
        energy.foregrounded()
        assertEquals(1, saved().handovers.size)
        assertEquals(
            listOf("cellular", "cellular+vpn"),
            saved().network.takeLast(2).map { it.active },
        )
        energy.backgrounded(openTiles = true)
        // A Wi-Fi to Wi-Fi switch is a handover; a full handover ignores further hosts.
        energy.network(sample(true, "wifi", "cellular,wifi", "wifi:102", vpn = false))
        repeat(MAX_HANDOVER_HOSTS + 2) {
            energy.recoveryAttempt(SavedHost("x$it", "X", "x$it", 22, "tim"))
        }
        energy.network(sample(true, "wifi", "cellular,wifi", "wifi:103", vpn = false))
        energy.foregrounded()
        val switched = saved().handovers
        assertEquals(
            listOf("cellular" to "wifi", "wifi" to "wifi"),
            switched.drop(1).map { it.from to it.to },
        )
        assertEquals(MAX_HANDOVER_HOSTS, switched[1].hosts.size)
        assertEquals("none", sample(false, "wifi", "", "", vpn = false).label)
    }

    @Test
    fun dumpsReadOutJsonAndResetOnlyWithTheLatestToken() {
        snapshot = grown(2u)
        val energy = recorder()
        energy.backgrounded(openTiles = true)
        assertTrue(energy.dumpText("--reset", "nothing").contains("reset refused"))
        val text = energy.dumpText(foreground = false)
        assertTrue(text.contains("[1] Notifications while dormant"))
        assertTrue(text.contains("service not foreground"))
        val token = Regex("reset token (\\w+)").find(text)!!.groupValues[1]
        val json = energy.dumpText("--json")
        assertTrue(json.contains("\"resetToken\""))
        assertTrue(json.contains("\"liveConnections\":{\"$hash\":1}"))
        assertTrue(
            "a newer dump replaces the token",
            energy.dumpText("--reset", token).contains("refused"),
        )
        val latest =
            Regex("\"resetToken\":\"(\\w+)\"").find(energy.dumpText("--json"))!!.groupValues[1]
        assertTrue(energy.dumpText("--reset", latest).contains("counters reset"))
        val reset = saved()
        assertTrue(reset.totals.keys.none { it.startsWith("h/") })
        assertEquals("salt survives", "0001020304050607", reset.salt.take(16))
        assertNull(
            "still in the background: a fresh period starts",
            reset.periods.single().endUnixMs,
        )
        assertTrue(energy.dumpText("--reset", latest).contains("refused"))
        // Growth after the reset counts from there.
        snapshot = grown(5u)
        energy.foregrounded()
        assertEquals(3L, saved().totals["h/$hash/kind/sessions-changed/dormant_lines"])
    }

    @Test
    fun coreFailuresBusyRecorderAndFailedSavesNeverThrow() {
        val failing =
            recorder(
                store =
                    EnergyStore(File(File(dir, "blocker").apply { writeText("x") }, "energy.json")),
            )
        failing.foregrounded()
        assertTrue(failing.dumpText().contains("saves 0 ok, 1 failed"))

        val throwing =
            EnergyRecorder(
                EnergyStore(file),
                platform,
                { error("core gone") },
                { it.run() },
                clock,
                random = { ByteArray(it) },
                dumpWaitMs = 50,
            )
        throwing.backgrounded(true)
        throwing.foregrounded()
        snapshot = null
        val absent = recorder()
        absent.foregrounded()
        absent.network(NetworkSample(true, "wifi", "wifi", "wifi:1", false))
        absent.network(NetworkSample(false, "wifi", "cellular", "cellular:2", false))
        absent.backgrounded(true)
        assertEquals(
            "without a core no host is known live",
            emptyMap<String, Any>(),
            saved().handovers.single().hosts,
        )

        platform.state = platform.state.copy(sdk = 1)
        val broken =
            EnergyRecorder(
                EnergyStore(file),
                object : com.tntmux.diagnostics.EnergyPlatform by platform {
                    override fun state() = error("platform gone")
                },
                { snapshot },
                { it.run() },
                clock,
                dumpWaitMs = 50,
            )
        assertEquals("energy: readout failed\n", broken.dumpText())

        // A task that fails costs only its own record, and the readout says so.
        val failingCpu =
            EnergyRecorder(
                EnergyStore(file),
                object : com.tntmux.diagnostics.EnergyPlatform by platform {
                    override fun cpu() = error("proc gone")
                },
                { snapshot },
                { it.run() },
                clock,
                dumpWaitMs = 50,
            )
        clock.now += 1_000
        failingCpu.foregrounded()
        assertEquals(
            "the entry is saved before the foreground baseline",
            clock.now,
            saved().savedUnixMs,
        )
        failingCpu.backgrounded(openTiles = true)
        assertTrue(
            "the foreground baseline and the period's",
            failingCpu.dumpText().contains("2 recorder failures"),
        )

        val rejecting =
            EnergyRecorder(
                EnergyStore(file),
                platform,
                { snapshot },
                { throw java.util.concurrent.RejectedExecutionException("shut down") },
                clock,
                dumpWaitMs = 50,
            )
        rejecting.foregrounded()

        val queued = mutableListOf<Runnable>()
        val busy = recorder(executor = { queued += it })
        assertEquals("energy: busy, try again\n", busy.dumpText())
        queued.forEach { it.run() }
    }

    @Test
    fun tilesAndFramesFoldIntoOutputReturnReseedAndIdleTotals() {
        var composed = 1
        var built = 0L
        val energy =
            EnergyRecorder(
                EnergyStore(file),
                platform,
                { snapshot },
                { it.run() },
                clock,
                random = ::random,
                dumpWaitMs = 50,
                blinks = { 0 },
                boosted = { composed },
                snapshots = { built },
            )
        val tile = energy.tile("tile-1") as com.tntmux.diagnostics.TileRecorder
        val tileHash = energyHash(salt, "tile", "tile-1")
        energy.network(NetworkSample(true, "wifi", "wifi", "wifi:1", true))
        energy.foregrounded()
        tile.presentation(setOf(Any()), foreground = true)
        tile.output(100)
        energy.frameDrawn(1_000, content = true)
        energy.userActivity()
        // Backgrounded for a minute, then back: a revalidated return with its first frame.
        clock.elapsed += 1_000
        tile.presentation(setOf(Any()), foreground = false)
        tile.visibility(wanted = false, foreground = false)
        energy.backgrounded(openTiles = true)
        clock.elapsed += 60_000
        clock.now += 60_000
        energy.foregrounded()
        tile.presentation(setOf(Any()), foreground = true)
        tile.visibility(wanted = true, foreground = true)
        tile.reseed(com.tntmux.core.workspace.ReseedReason.VISIBILITY, 120_000)
        clock.elapsed += 250
        tile.live(suspended = false, reconnecting = null)
        // The frame 20 ms after Live shows the new screen.
        built = 7
        clock.elapsed += 20
        energy.frameDrawn(4, content = true)
        clock.elapsed += 16
        energy.frameDrawn(4, content = false)
        tile.reseed(com.tntmux.core.workspace.ReseedReason.RESYNC, 10)
        // Idle 5 s after the return: a frame that repainted nothing, then one that repainted
        // something.
        clock.elapsed += 5_000
        energy.frameDrawn(0, content = false)
        clock.elapsed += 16
        energy.frameDrawn(2, content = false)
        energy.displayRate(120f)
        // The battery saver's cap is banked while it is on.
        energy.outputCap(30f)
        clock.elapsed += 2_000
        energy.outputCap(null)
        // A boost edge reaches the frame recorder (its accounting is covered there).
        energy.frameRateBoost()
        energy.backgrounded(openTiles = true)
        val ledger = saved()
        val totals = ledger.totals
        assertEquals(100L, totals["output/visible/bytes"])
        assertTrue(totals["output/visible/ms"]!! >= 5_000)
        assertEquals(1L, totals["return/return/revalidated"])
        assertEquals(
            "250 ms is in the 200–300 bucket",
            1L,
            totals["return_ms/revalidated/wifi+vpn/4"],
        )
        assertEquals(120_000L, totals["return_bytes/revalidated"])
        assertEquals(1L, totals["first_frame_ms/0"])
        val back = ledger.returns.single()
        assertEquals(
            listOf("return", "revalidated", "wifi+vpn", tileHash),
            listOf(back.kind, back.path, back.network, back.tile),
        )
        assertEquals(20L, back.firstFrameMs)
        assertEquals(1L, totals["reseed/return/wifi+vpn/count"])
        assertEquals(1L, totals["reseed_size/return/wifi+vpn/5"])
        assertEquals(1L, totals["reseed/visible_resync"])
        assertEquals(listOf("return", "resync"), ledger.reseeds.map { it.reason })
        assertEquals(5L, totals["frames/drawn"])
        assertEquals(7L, totals["frames/snapshots"])
        assertEquals("pixels the frames repainted", 1_010L, totals["frames/repainted_px"])
        assertEquals(
            "one idle frame repainted what no blink explains",
            1L,
            totals["frames/idle_other"],
        )
        assertEquals("one delivery while visible", 1L, totals["output/visible/deltas"])
        assertEquals("one idle frame with no damage", 1L, totals["frames/idle_no_damage"])
        assertEquals(120L, totals["display/max_rate"])
        assertEquals("two seconds with the output cap on", 2_000L, totals["display/output_cap_ms"])
        assertEquals(
            "the return joins the period it ended",
            250L,
            ledger.periods.first().returnLatencyMs,
        )
        // A second fold adds nothing new, and an unknown first-frame id is ignored.
        energy.foregrounded()
        energy.backgrounded(openTiles = true)
        assertEquals(100L, saved().totals["output/visible/bytes"])
        // A closed tile is folded once more, then dropped; so are the oldest beyond the bound.
        tile.closed()
        repeat(com.tntmux.diagnostics.MAX_TILES + 1) { energy.tile(null) }
        energy.foregrounded()
        tile.output(5)
        energy.backgrounded(openTiles = true)
        assertEquals("a dropped tile stops folding", 100L, saved().totals["output/visible/bytes"])
        composed = 0
    }

    @Test
    fun firstFramesFindTheirOwnReturnAndAReadoutResetDropsTheRest() {
        val energy =
            EnergyRecorder(
                EnergyStore(file),
                platform,
                { snapshot },
                { it.run() },
                clock,
                random = ::random,
                dumpWaitMs = 50,
                blinks = { 0 },
                boosted = { 1 },
            )
        val first = energy.tile("one") as com.tntmux.diagnostics.TileRecorder
        val second = energy.tile("two") as com.tntmux.diagnostics.TileRecorder
        energy.foregrounded()
        fun cycle(vararg tiles: com.tntmux.diagnostics.TileRecorder) {
            tiles.forEach { it.presentation(setOf(Any()), foreground = true) }
            tiles.forEach { it.visibility(wanted = false, foreground = true) }
            clock.elapsed += 10_000
            tiles.forEach { it.visibility(wanted = true, foreground = true) }
            clock.elapsed += 40
            tiles.forEach { it.live(suspended = false, reconnecting = null) }
        }
        cycle(first, second)
        clock.elapsed += 14
        energy.frameDrawn(10, content = false)
        clock.elapsed += 16
        energy.frameDrawn(10, content = true)
        energy.backgrounded(openTiles = true)
        assertEquals(listOf(30L, 30L), saved().returns.map { it.firstFrameMs })
        // A reset between Live and the first frame forgets the return; the frame is ignored.
        energy.foregrounded()
        cycle(first)
        val token = Regex("reset token (\\w+)").find(energy.dumpText())!!.groupValues[1]
        assertTrue(energy.dumpText("--reset", token).contains("counters reset"))
        clock.elapsed += 14
        energy.frameDrawn(10, content = false)
        clock.elapsed += 16
        energy.frameDrawn(10, content = true)
        energy.backgrounded(openTiles = true)
        assertTrue(saved().returns.isEmpty())
        assertTrue(saved().totals.keys.none { it.startsWith("first_frame_ms/") })
    }

    @Test
    fun recorderPopulatesBreadcrumbsAndCompactRedactedDiagnosticSummary() {
        val ring = DiagnosticRing(capacity = 64, elapsedMs = { clock.elapsed }, salt = 0x55aa55aa)
        platform.exits +=
            ExitEntry(
                unixMs = clock.now + 1_000,
                pid = 42,
                reason = "low_memory",
                importance = 300,
                pssKb = 42_000,
                rssKb = 50_000,
            )
        val energy =
            EnergyRecorder(
                EnergyStore(file),
                platform,
                { snapshot },
                { it.run() },
                clock,
                random = ::random,
                dumpWaitMs = 50,
                blinks = { 0 },
                boosted = { 0 },
                breadcrumbs = ring,
            )
        energy.serviceStart("start")
        energy.foregrounded()
        energy.network(NetworkSample(true, "wifi", "wifi", "wifi:1", vpn = false, baseline = true))
        clock.elapsed += 100
        energy.network(NetworkSample(true, "cellular", "cellular", "cellular:2", vpn = true))
        val secretHost = SavedHost("secret-prod-host", "Prod", "secret.internal.example", 22, "ops")
        energy.recoveryAttempt(secretHost)
        energy.recoveryResult(secretHost, retryable = true)
        energy.recoveryAttempt(secretHost)
        energy.recoveryResult(secretHost, retryable = null)
        energy.recoveryResult(secretHost, retryable = false)
        val tile = energy.tile("secret-tile-id") as com.tntmux.diagnostics.TileRecorder
        tile.presentation(setOf(Any()), foreground = true)
        tile.visibility(wanted = false, foreground = true)
        clock.elapsed += 200
        tile.visibility(wanted = true, foreground = true)
        tile.reseed(com.tntmux.core.workspace.ReseedReason.RECONNECT, 4_096L)
        tile.live(suspended = false, reconnecting = Any())
        tile.disconnected(com.tntmux.ffi.CloseReason.TRANSPORT_LOST)
        tile.closed()
        energy.frameDrawn(200, content = true)
        energy.backgroundRestore(restored = false)
        energy.backgrounded(openTiles = false)
        energy.exited()

        val breadcrumbLines = ring.formatSnapshot().lines
        assertTrue(breadcrumbLines.any { it.contains("service.start cause=start") })
        assertTrue(breadcrumbLines.any { it.contains("workspace.foreground") })
        assertTrue(breadcrumbLines.any { it.contains("network.change available=1 handover=1") })
        assertTrue(breadcrumbLines.any { it.contains("recovery.attempt attempt=1 e=") })
        assertTrue(breadcrumbLines.any { it.contains("recovery.result outcome=retry e=") })
        assertTrue(breadcrumbLines.any { it.contains("recovery.result outcome=live e=") })
        assertTrue(breadcrumbLines.any { it.contains("recovery.result outcome=attention e=") })
        assertTrue(breadcrumbLines.any { it.contains("tile.open e=") })
        assertTrue(
            breadcrumbLines.any {
                it.contains("tile.reseed reason=reconnect bytes=4096..65535 e=")
            },
        )
        assertTrue(
            breadcrumbLines.any { it.contains("tile.disconnected reason=transport_lost e=") },
        )
        assertTrue(breadcrumbLines.any { it.contains("tile.close e=") })
        assertTrue(breadcrumbLines.any { it.contains("workspace.exit") })
        assertTrue(
            breadcrumbLines.none {
                "secret-prod-host" in it ||
                    "secret.internal.example" in it ||
                    "secret-tile-id" in it
            },
        )

        val summary = energy.diagnosticSummary(serviceForeground = true)
        assertTrue(summary.lines.any { it.startsWith("state: ") && it.contains("service=fg") })
        assertTrue(summary.lines.any { it.startsWith("exits(1):") })
        assertTrue(summary.lines.any { it.startsWith("handovers(1):") })
        assertTrue(summary.lines.any { it.startsWith("returns: ") })
        assertTrue(summary.lines.any { it.startsWith("reseeds: count=1 bytes=4096") })
        assertTrue(summary.lines.any { it.startsWith("render: frames=1") })
        assertTrue(
            summary.lines.none {
                "secret-prod-host" in it ||
                    "secret.internal.example" in it ||
                    "secret-tile-id" in it
            },
        )

        // Rejected and busy executors degrade gracefully without throwing.
        val rejected =
            EnergyRecorder(
                EnergyStore(file),
                platform,
                { null },
                { throw java.util.concurrent.RejectedExecutionException("shutdown") },
                clock,
            )
        assertEquals(
            listOf("telemetry: recorder unavailable"),
            rejected.diagnosticSummary(serviceForeground = false).lines,
        )
        val stuck =
            EnergyRecorder(
                EnergyStore(file),
                platform,
                { null },
                { /* never runs */ },
                clock,
            )
        assertEquals(
            listOf("telemetry: busy"),
            stuck.diagnosticSummary(serviceForeground = false, timeoutMs = 10L).lines,
        )
    }
}
