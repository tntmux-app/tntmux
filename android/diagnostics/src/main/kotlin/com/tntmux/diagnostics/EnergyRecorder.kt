package com.tntmux.diagnostics

import com.tntmux.core.model.SavedHost
import com.tntmux.core.workspace.TileEnergy
import com.tntmux.core.workspace.WorkspaceEnergy
import com.tntmux.ffi.EnergySnapshot
import com.tntmux.ffi.TntmuxCore
import com.tntmux.terminal.termlib.TerminalFrameRateBoost
import com.tntmux.terminal.termlib.TerminalRenderTotals
import java.io.PrintWriter
import java.security.SecureRandom
import java.util.TimeZone
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import java.util.function.IntSupplier
import java.util.function.LongSupplier
import kotlinx.serialization.Serializable

/** Tiles tracked at once; beyond it the oldest drop out after a fold. */
const val MAX_TILES = 64

/** Frame counters folded as totals, in [FrameRecorder] order. */
val FRAME_KEYS =
    listOf(
        "frames/drawn",
        "frames/idle",
        "frames/idle_no_damage",
        "frames/idle_blink",
        "display/raised_idle_ms",
        "display/request_idle_ms",
        "display/output_cap_ms",
        "frames/snapshots",
        "frames/repainted_px",
        "frames/idle_other",
    )

/** The core's counters once something has created it; never creates the core for a readout. */
fun coreSnapshots(core: Lazy<TntmuxCore>): (ByteArray) -> EnergySnapshot? = { salt ->
    if (core.isInitialized()) core.value.energySnapshot(salt) else null
}

interface EnergyClock {
    fun unixMs(): Long

    fun nanos(): Long

    /** Monotonic time that keeps counting while the device is suspended. */
    fun elapsedMs(): Long

    fun utcOffsetMinutes(unixMs: Long): Int

    object System : EnergyClock {
        override fun unixMs() = java.lang.System.currentTimeMillis()

        override fun elapsedMs() = android.os.SystemClock.elapsedRealtime()

        override fun nanos() = java.lang.System.nanoTime()

        override fun utcOffsetMinutes(unixMs: Long) =
            TimeZone.getDefault().getOffset(unixMs) / 60_000
    }
}

@Serializable
data class PlatformState(
    val sdk: Int,
    val standbyBucket: Int? = null,
    val backgroundRestricted: Boolean? = null,
    val batteryOptimizationExempt: Boolean? = null,
    val vpn: Boolean? = null,
)

/** What only Android can read; called on the recorder's thread. */
interface EnergyPlatform {
    val tickMs: Long

    fun state(): PlatformState

    fun cpu(): CpuSample?

    /** Process exits newer than [watermark], oldest first. */
    fun exitsAfter(watermark: Long): List<ExitEntry>
}

/**
 * A physical (non-VPN) network came up or went away. [primary] names the one that carries traffic
 * (`wifi:123`, empty when none); a change of primary is a handover. [vpn] says whether the default
 * network is a VPN.
 */
data class NetworkSample(
    val available: Boolean,
    val transport: String,
    val physical: String,
    val primary: String,
    private val vpn: Boolean,
    /** The networks already up when observing began: a fresh baseline, never a handover. */
    val baseline: Boolean = false,
) {
    /** `wifi`, `cellular+vpn`, `none`. */
    val label: String
        get() = primary.substringBefore(':').ifEmpty { "none" } + if (vpn) "+vpn" else ""
}

/** Attempts and results more than this long after a handover are not attributed to it. */
const val HANDOVER_WINDOW_MS = 300_000L

@Serializable
data class LiveState(
    val nowUnixMs: Long,
    val utcOffsetMinutes: Int,
    val foreground: Boolean,
    val network: String,
    /** The physical network carrying traffic, such as `wifi:123`. */
    private val primary: String,
    val serviceForeground: Boolean,
    /** Recorder tasks that failed (never expected). */
    val recorderFailures: Int = 0,
    private val liveConnections: Map<String, Int>,
    private val dormantConnections: Map<String, Int>,
    val platform: PlatformState,
    /** The refresh rate terminals last observed, while the app is in the foreground. */
    val displayRateHz: Float? = null,
)

/**
 * Always-on energy recorder. All state lives on [executor], one task at a time, so callers never
 * block on disk, `/proc`, or the core. Nothing here schedules work: tasks exist only because a
 * lifecycle, network, recovery, or dump event happened.
 */
class EnergyRecorder(
    private val store: EnergyStore,
    private val platform: EnergyPlatform,
    private val core: (ByteArray) -> EnergySnapshot?,
    private val executor: Executor,
    private val clock: EnergyClock = EnergyClock.System,
    private val random: (Int) -> ByteArray = { size ->
        ByteArray(size).also { SecureRandom().nextBytes(it) }
    },
    private val dumpWaitMs: Long = 3_000,
    blinks: LongSupplier = LongSupplier { TerminalRenderTotals.cursorBlinks() },
    boosted: IntSupplier = IntSupplier { TerminalFrameRateBoost.boostedTerminals },
    snapshots: LongSupplier = LongSupplier { TerminalRenderTotals.snapshotsBuilt() },
    private val breadcrumbs: DiagnosticRing? = null,
) : WorkspaceEnergy {
    private val tiles = CopyOnWriteArrayList<TileRecorder>()
    // The tiles as of their last change, for frames on the render thread to read without
    // allocating.
    @Volatile private var tileList = emptyList<TileRecorder>()
    /** Frames, idle time and display rate while the app is open. */
    val frames = FrameRecorder(clock, blinks, boosted, snapshots) { tileList }
    private val foldedTiles = HashMap<TileRecorder, LongArray>()
    private var foldedFrames = LongArray(FRAME_KEYS.size)
    /** Seeded from the clock, so ids never repeat an earlier process's persisted returns. */
    private val returnIds = AtomicLong(clock.unixMs())
    private val sink =
        object : TileSink {
            override fun elapsedMs() = clock.elapsedMs()

            override fun nextId() = returnIds.incrementAndGet()

            override fun activity() = frames.activity()

            override fun returned(tile: String, event: ReturnEntry) = later { now ->
                recordReturn(now, tile, event)
            }

            override fun firstFrame(id: Long, ms: Long) = later { _ -> recordFirstFrame(id, ms) }

            override fun reseeded(tile: String, event: ReseedEntry) = later { now ->
                recordReseed(now, tile, event)
            }
        }
    private var ledger = EnergyLedger()
    private var foreground = false
    private var coreInstance = 0L
    private var coreCounters = emptyMap<String, Long>()
    private var coreSeq = 0L
    private var cpuBaseline: CpuSample? = null
    /** CPU, frames and snapshots when the current foreground span began (no CPU: none open). */
    private var foregroundBaseline: CpuSample? = null
    private var foregroundSince = 0L
    private var foregroundFrames = 0L
    private var foregroundSnapshots = 0L
    private var network = "unknown"
    private var primary: String? = null
    private val pendingAttempts = HashMap<String, Int>()
    private var resetToken: String? = null
    @Volatile private var failures = 0

    init {
        later(::start)
    }

    private fun start(now: Long) {
        // A new record ignores process exits from before it existed.
        ledger =
            store.load()
                ?: EnergyLedger(salt = random(16).toHex(), sinceUnixMs = now, exitWatermark = now)
        val exits = platform.exitsAfter(ledger.exitWatermark)
        // A period still open means the process died while in the background.
        ledger.openPeriod()?.let { open ->
            val death =
                exits.firstOrNull { it.unixMs >= open.startUnixMs }?.unixMs ?: ledger.savedUnixMs
            ledger = ledger.closePeriod(death, "death")
        }
        ledger =
            ledger.copy(
                exits = (ledger.exits + exits).bounded(MAX_EXITS),
                exitWatermark =
                    exits.maxOfOrNull { it.unixMs }?.coerceAtLeast(ledger.exitWatermark)
                        ?: ledger.exitWatermark,
            )
    }

    private fun later(task: (Long) -> Unit) {
        val now = clock.unixMs()
        try {
            executor.execute { run(now, task) }
        } catch (rejected: RejectedExecutionException) {
            failures++
        }
    }

    /** An unexpected failure costs that one record, never the app. */
    private fun run(now: Long, task: (Long) -> Unit) {
        try {
            task(now)
        } catch (error: Exception) {
            failures++
        }
    }

    override fun tile(tileId: String?): TileEnergy {
        breadcrumbs?.record(BreadcrumbCode.TILE_OPEN, entityId = tileId)
        return TileRecorder(tileId ?: "-", sink, breadcrumbs, breadcrumbEntityId = tileId).also {
            tile ->
            synchronized(tiles) {
                tiles += tile
                tileList = tiles.toList()
            }
        }
    }

    /** The desktop drew a frame (TerminalRenderTotals.frameListener: its render thread). */
    fun frameDrawn(pixels: Long, content: Boolean) = frames.onDraw(pixels, content)

    override fun userActivity() = frames.activity()

    override fun windowFocus(focused: Boolean) = frames.focus(focused)

    /** The desktop saw this display refresh rate (main thread). */
    fun displayRate(rate: Float) = frames.displayRate(rate)

    fun frameRateBoost() = frames.boostChanged()

    /** The battery saver's output frame cap (null: off); main thread. */
    fun outputCap(cap: Float?) = frames.outputCap(cap != null)

    override fun foregrounded() {
        breadcrumbs?.record(BreadcrumbCode.WORKSPACE_FOREGROUND)
        frames.foreground(true)
        enterForeground()
    }

    private fun enterForeground() = later { now ->
        if (foreground) return@later
        foreground = true
        fold()
        closePeriod(now, "return")
        save(now)
        // Last: an unreadable /proc costs only the foreground split.
        startForegroundSpan(now, platform.cpu())
    }

    private fun startForegroundSpan(now: Long, cpu: CpuSample?) {
        foregroundBaseline = cpu
        foregroundSince = now
        foregroundFrames = frames.frames.get()
        foregroundSnapshots = frames.snapshotsBuilt.get()
    }

    override fun backgrounded(openTiles: Boolean) {
        breadcrumbs?.record(
            BreadcrumbCode.WORKSPACE_BACKGROUND,
            arg0 = if (openTiles) 1 else 0,
        )
        frames.foreground(false)
        enterBackground(openTiles)
    }

    private fun enterBackground(openTiles: Boolean) = later { now ->
        if (!foreground) return@later
        foreground = false
        fold()
        foldForeground(now)
        if (openTiles) openPeriod(now, backgroundOnly = false)
        save(now)
    }

    /**
     * Adds the foreground span since its baseline to the ledger; while still in the foreground (a
     * readout), the next span starts here.
     */
    private fun foldForeground(now: Long) {
        val before = foregroundBaseline ?: return
        // Cleared first: a reading that throws must not leave a baseline in the background.
        foregroundBaseline = null
        val after = platform.cpu()
        if (after == null || before.pid != after.pid) {
            // Unreadable this time: the next good reading in this span covers all of it.
            if (foreground) foregroundBaseline = before
            return
        }
        ledger =
            ledger.copy(
                foreground =
                    ledger.foreground.plus(
                        ForegroundCpu(
                            ms = (now - foregroundSince).coerceAtLeast(0),
                            cpuMs =
                                (after.processTicks - before.processTicks).coerceAtLeast(0) *
                                    platform.tickMs,
                            cpu = cpuDelta(before, after, platform.tickMs),
                            frames = frames.frames.get() - foregroundFrames,
                            snapshots = frames.snapshotsBuilt.get() - foregroundSnapshots,
                        ),
                    ),
            )
        if (foreground) startForegroundSpan(now, after)
    }

    /** A service restart with no UI finished restoring: a period begins if any tiles came back. */
    fun backgroundRestore(restored: Boolean) {
        breadcrumbs?.record(
            BreadcrumbCode.SERVICE_RESTORE_END,
            arg0 = if (restored) 1 else 0,
        )
        later { now ->
            if (!restored || foreground || ledger.openPeriod() != null) return@later
            fold()
            openPeriod(now, backgroundOnly = true)
            save(now)
        }
    }

    /** Exit completed: the period (if any) ends here. */
    override fun exited() {
        breadcrumbs?.record(BreadcrumbCode.WORKSPACE_EXIT)
        later { now ->
            pendingAttempts.clear()
            fold()
            closePeriod(now, "exit")
            save(now)
        }
    }

    fun serviceStart(cause: String) {
        breadcrumbs?.record(
            BreadcrumbCode.SERVICE_START,
            arg0 = serviceStartCauseCode(cause),
        )
        later { now ->
            ledger =
                ledger
                    .copy(
                        starts =
                            (ledger.starts + StartEntry(now, cause, foreground)).bounded(
                                MAX_STARTS,
                            ),
                    )
                    .count("start/$cause")
        }
    }

    /** Called on the platform's network thread. */
    fun network(sample: NetworkSample) = later { now ->
        network = sample.label
        val entry = NetworkEntry(now, sample.available, sample.transport, sample.physical, network)
        ledger =
            ledger.copy(network = (ledger.network + entry).bounded(MAX_NETWORK)).updateOpenPeriod {
                if (it.networks.lastOrNull() == network) it
                else it.copy(networks = (it.networks + network).bounded(MAX_PERIOD_NETWORKS))
            }
        // A registration replays networks that are already up: the first sample sets the baseline,
        // and a second network coming up beside the primary is not a handover.
        val before = primary.takeUnless { sample.baseline }
        primary = sample.primary
        val handover = before != null && before != sample.primary
        breadcrumbs?.record(
            BreadcrumbCode.NETWORK_CHANGE,
            arg0 = if (sample.available) 1 else 0,
            arg1 = if (handover) 1 else 0,
        )
        if (!handover) return@later
        val live = runCatching {
            core(salt())
        }
            .getOrNull()
            ?.hosts
            .orEmpty()
            .filter { it.liveConnections > 0u }
            .take(MAX_HANDOVER_HOSTS)
            .associate { it.host to HandoverHost(live = true) }
        val from = before.substringBefore(':')
        val to = sample.primary.substringBefore(':')
        ledger =
            ledger
                .copy(
                    handovers =
                        (ledger.handovers + Handover(now, from, to, live)).bounded(MAX_HANDOVERS),
                )
                .count("network/handovers")
    }

    override fun recoveryAttempt(host: SavedHost) = later { now ->
        val hash = hostHash(host)
        val attempt = (pendingAttempts[hash] ?: 0) + 1
        pendingAttempts[hash] = attempt
        breadcrumbs?.record(
            BreadcrumbCode.RECOVERY_ATTEMPT,
            arg0 = attempt,
            entityId = hash,
        )
        ledger =
            ledger
                .count("recovery/attempts")
                .count(
                    if (foreground) "recovery/attempts_foreground"
                    else "recovery/attempts_background",
                )
                .updateOpenPeriod { it.copy(recoveryAttempts = it.recoveryAttempts + 1) }
        updateHandover(now, hash, create = true) { it.copy(attempts = it.attempts + 1) }
    }

    /** Results are per tile; only the first one after a host's attempts counts. */
    override fun recoveryResult(host: SavedHost, retryable: Boolean?) = later { now ->
        val hash = hostHash(host)
        breadcrumbs?.record(
            BreadcrumbCode.RECOVERY_RESULT,
            arg0 =
                when (retryable) {
                    null -> RECOVERY_OUTCOME_LIVE
                    true -> RECOVERY_OUTCOME_RETRY
                    false -> RECOVERY_OUTCOME_ATTENTION
                },
            entityId = hash,
        )
        when (retryable) {
            true -> ledger = ledger.count("recovery/retry")
            null ->
                if (pendingAttempts.remove(hash) != null) {
                    ledger = ledger.count("recovery/reconnected")
                    updateHandover(now, hash, create = false) { outcome ->
                        outcome.copy(
                            reconnectedMs =
                                outcome.reconnectedMs ?: (now - ledger.handovers.last().unixMs),
                        )
                    }
                }
            false -> {
                pendingAttempts.remove(hash)
                ledger = ledger.count("recovery/attention")
                updateHandover(now, hash, create = true) { it.copy(failed = true) }
            }
        }
    }

    /**
     * `dumpsys` readout: text by default, `--json` for the script, `--reset TOKEN` with the token
     * printed by the latest dump. Runs on the caller's (main) thread and waits briefly for the
     * recorder.
     */
    fun dump(writer: PrintWriter, args: List<String>, serviceForeground: Boolean) {
        val now = clock.unixMs()
        frames.settle()
        val result = AtomicReference<String>()
        val done = CountDownLatch(1)
        executor.execute {
            result.set(
                runCatching { render(now, args, serviceForeground) }
                    .getOrElse { "energy: readout failed\n" },
            )
            done.countDown()
        }
        writer.print(
            if (done.await(dumpWaitMs, TimeUnit.MILLISECONDS)) result.get()
            else "energy: busy, try again\n",
        )
        writer.flush()
    }

    /**
     * Compact redacted summary of recent exits, disconnects, handovers, return latency, reseeds,
     * and idle rendering for support bug reports. Runs on the recorder's executor with a bounded
     * wait and never reads `/proc` or writes to disk.
     */
    fun diagnosticSummary(
        serviceForeground: Boolean,
        timeoutMs: Long = 1_500L,
    ): DiagnosticEnergySummary {
        val now = clock.unixMs()
        frames.settleIdle()
        val result = AtomicReference<DiagnosticEnergySummary>()
        val done = CountDownLatch(1)
        try {
            executor.execute {
                result.set(
                    runCatching {
                        fold()
                        val live =
                            LiveState(
                                nowUnixMs = now,
                                utcOffsetMinutes = clock.utcOffsetMinutes(now),
                                foreground = foreground,
                                network = network,
                                primary = primary.orEmpty(),
                                serviceForeground = serviceForeground,
                                recorderFailures = failures,
                                liveConnections = emptyMap(),
                                dormantConnections = emptyMap(),
                                platform = platform.state(),
                                displayRateHz = frames.displayRateNow?.takeIf { foreground },
                            )
                        compactEnergySummary(ledger, live)
                    }
                        .getOrElse { DiagnosticEnergySummary.unavailable("readout failed") },
                )
                done.countDown()
            }
        } catch (_: RejectedExecutionException) {
            return DiagnosticEnergySummary.unavailable("recorder unavailable")
        }
        return if (done.await(timeoutMs, TimeUnit.MILLISECONDS)) result.get()
        else DiagnosticEnergySummary.unavailable("busy")
    }

    private fun render(now: Long, args: List<String>, serviceForeground: Boolean): String {
        if (args.firstOrNull() == "--reset") {
            val token = resetToken
            if (token == null || args.getOrNull(1) != token) {
                return "energy: reset refused; pass the reset token printed by the latest dump\n"
            }
            fold()
            foldForeground(now)
            ledger = ledger.reset(now)
            if (!foreground) openPeriod(now, backgroundOnly = false)
            resetToken = null
            save(now)
            return "energy: counters reset\n"
        }
        fold()
        foldForeground(now)
        val token = random(4).toHex()
        resetToken = token
        val hosts = runCatching { core(salt()) }.getOrNull()?.hosts.orEmpty()
        val live =
            LiveState(
                nowUnixMs = now,
                utcOffsetMinutes = clock.utcOffsetMinutes(now),
                foreground = foreground,
                network = network,
                primary = primary.orEmpty(),
                serviceForeground = serviceForeground,
                recorderFailures = failures,
                liveConnections = hosts.associate { it.host to it.liveConnections.toInt() },
                dormantConnections = hosts.associate { it.host to it.dormantConnections.toInt() },
                platform = platform.state(),
                displayRateHz = frames.displayRateNow?.takeIf { foreground },
            )
        return if ("--json" in args) energyReportJson(ledger, live, token)
        else energyReportText(ledger, live, token)
    }

    private fun salt() = ledger.salt.hexBytes()

    private fun hostHash(host: SavedHost) =
        energyHash(salt(), "host", canonicalHost(host.user, host.address, host.port))

    private fun updateHandover(
        now: Long,
        hash: String,
        create: Boolean,
        change: (HandoverHost) -> HandoverHost,
    ) {
        val handover =
            ledger.handovers.lastOrNull()?.takeIf { now - it.unixMs <= HANDOVER_WINDOW_MS }
                ?: return
        val current =
            handover.hosts[hash]
                ?: if (create && handover.hosts.size < MAX_HANDOVER_HOSTS) HandoverHost()
                else return
        val updated = handover.copy(hosts = handover.hosts + (hash to change(current)))
        ledger = ledger.copy(handovers = ledger.handovers.dropLast(1) + updated)
    }

    private fun openPeriod(now: Long, backgroundOnly: Boolean) {
        cpuBaseline = platform.cpu()
        val state = platform.state()
        ledger =
            ledger.withOpenPeriod(
                BackgroundPeriod(
                    startUnixMs = now,
                    backgroundOnlyStart = backgroundOnly,
                    networks = listOf(network),
                    standbyBucket = state.standbyBucket,
                    backgroundRestricted = state.backgroundRestricted,
                ),
            )
    }

    private fun closePeriod(now: Long, endedBy: String) {
        if (ledger.openPeriod() == null) return
        val before = cpuBaseline
        val after = before?.let { platform.cpu() }
        cpuBaseline = null
        ledger =
            ledger
                .updateOpenPeriod { period ->
                    if (before == null || after == null || before.pid != after.pid) period
                    else
                        period.copy(
                            cpuMs =
                                (after.processTicks - before.processTicks).coerceAtLeast(0) *
                                    platform.tickMs,
                            cpu = cpuDelta(before, after, platform.tickMs),
                        )
                }
                .closePeriod(now, endedBy)
    }

    /** Fold everything recorded since the last fold into the ledger. */
    private fun fold() {
        foldCore()
        foldLive()
    }

    /** Output per visibility class per tile, and frame counters, since the last fold. */
    private fun foldLive() {
        val now = clock.elapsedMs()
        val delta = HashMap<String, Long>()
        fun add(key: String, value: Long) {
            if (value > 0) delta[key] = (delta[key] ?: 0) + value
        }
        for (tile in tiles) {
            val classes = VisibilityClass.entries
            val last = foldedTiles.getOrPut(tile) { LongArray(classes.size * 3) }
            val millis = tile.millisNow(now)
            for (visibility in classes) {
                val index = visibility.ordinal
                val name = visibility.name.lowercase()
                val bytes = tile.bytes.get(index)
                add("output/$name/bytes", bytes - last[index])
                add("output/$name/ms", millis[index] - last[classes.size + index])
                val deltas = tile.deltas.get(index)
                add("output/$name/deltas", deltas - last[2 * classes.size + index])
                last[2 * classes.size + index] = deltas
                last[index] = bytes
                last[classes.size + index] = maxOf(millis[index], last[classes.size + index])
            }
        }
        // Closed tiles have had their final fold; beyond the bound, the oldest go too.
        synchronized(tiles) {
            tiles.removeAll { it.isClosed }
            while (tiles.size > MAX_TILES) tiles.removeAt(0)
            tileList = tiles.toList()
        }
        foldedTiles.keys.retainAll(tiles.toSet())
        val counters =
            longArrayOf(
                frames.frames.get(),
                frames.idleFrames.get(),
                frames.idleNoDamage.get(),
                frames.idleBlinks.get(),
                frames.raisedIdleMs.get(),
                frames.requestIdleMs.get(),
                frames.outputCapMs.get(),
                frames.snapshotsBuilt.get(),
                frames.repaintedPixels.get(),
                frames.idleOther.get(),
            )
        counters.forEachIndexed { index, value ->
            add(FRAME_KEYS[index], value - foldedFrames[index])
        }
        foldedFrames = counters
        ledger = ledger.foldCore(delta, emptyList(), emptyList())
        val rate = frames.maxRate.toLong()
        if (rate > (ledger.totals["display/max_rate"] ?: 0))
            ledger = ledger.copy(totals = ledger.totals + ("display/max_rate" to rate))
    }

    private fun recordReturn(now: Long, tile: String, event: ReturnEntry) {
        val entry =
            event.copy(unixMs = now, network = network, tile = energyHash(salt(), "tile", tile))
        ledger =
            ledger
                .copy(returns = (ledger.returns + entry).bounded(MAX_RETURNS))
                .count("return/${entry.kind}/${entry.path}")
                .count(
                    "return_ms/${entry.path}/$network/${bucketOf(entry.latencyMs, LATENCY_EDGES_MS)}",
                )
                .count("return_bytes/${entry.path}", entry.refreshBytes)
                .let {
                    if (entry.kind == "return") it.returnedAfterPeriod(now, entry.latencyMs) else it
                }
    }

    private fun recordFirstFrame(id: Long, ms: Long) {
        val index = ledger.returns.indexOfLast { it.id == id }
        if (index < 0) return
        ledger =
            ledger
                .copy(
                    returns =
                        ledger.returns.toMutableList().also {
                            it[index] = it[index].copy(firstFrameMs = ms)
                        },
                )
                .count("first_frame_ms/${bucketOf(ms, LATENCY_EDGES_MS)}")
    }

    private fun recordReseed(now: Long, tile: String, event: ReseedEntry) {
        val entry =
            event.copy(unixMs = now, network = network, tile = energyHash(salt(), "tile", tile))
        val prefix = "reseed/${entry.reason}/$network"
        ledger =
            ledger
                .copy(reseeds = (ledger.reseeds + entry).bounded(MAX_RESEEDS))
                .count("$prefix/count")
                .count("$prefix/bytes", entry.bytes)
                .count(
                    "reseed_size/${entry.reason}/$network/${bucketOf(entry.bytes, RESEED_EDGES_BYTES)}",
                )
                .let { if (entry.visibleResync) it.count("reseed/visible_resync") else it }
    }

    /** Fold the core's growth since the last fold; a new process starts from zero. */
    private fun foldCore() {
        val snapshot = runCatching { core(salt()) }.getOrNull() ?: return
        val instance = snapshot.instance.toLong()
        if (instance != coreInstance) {
            coreInstance = instance
            coreCounters = emptyMap()
            coreSeq = 0
        }
        val counters = snapshot.counters()
        val current = network
        ledger =
            ledger.foldCore(
                counterDelta(counters, coreCounters),
                snapshot.newNotifications(coreSeq),
                snapshot.newEnds(coreSeq) { ledger.networkAt(it, current) },
            )
        coreCounters = counterHigh(coreCounters, counters)
        coreSeq = maxOf(coreSeq, snapshot.lastSeq())
    }

    private fun save(now: Long) {
        val started = clock.nanos()
        ledger = ledger.copy(savedUnixMs = now)
        val saved = store.save(ledger)
        ledger =
            ledger
                .count(if (saved) "save/ok" else "save/failed")
                .count("save/micros", ((clock.nanos() - started) / 1_000).coerceAtLeast(0))
    }
}
