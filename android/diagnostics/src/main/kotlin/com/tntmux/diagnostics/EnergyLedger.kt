package com.tntmux.diagnostics

import com.tntmux.ffi.EnergySnapshot
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable

/*
 * The persisted energy record (docs/energy.md, "The readout"). Everything is
 * bounded, and hosts, tiles and sessions appear only as salted hashes.
 * Counters are a flat map of `/`-separated keys so totals, per-period deltas
 * and the analysis script share one shape.
 */

const val LEDGER_SCHEMA = 1
const val MAX_PERIODS = 20
const val MAX_NOTIFICATIONS = 500
const val MAX_ENDS = 100
const val MAX_NETWORK = 100
const val MAX_HANDOVERS = 50
const val MAX_EXITS = 20
const val MAX_STARTS = 50
const val MAX_PERIOD_NETWORKS = 10
const val MAX_HANDOVER_HOSTS = 8
const val MAX_RETURNS = 200
const val MAX_RESEEDS = 200
/** Foreground thread groups kept; the quietest beyond it merge into `other`. */
const val MAX_FOREGROUND_GROUPS = 64

/** Return/reveal latency buckets; the last is unbounded. 300 ms is an edge for the p90 flag. */
val LATENCY_EDGES_MS = listOf(25L, 50, 100, 200, 300, 500, 1_000, 2_000, 5_000, 10_000)
/** Reseed size buckets; the last is unbounded. 100 KiB is an edge for the median flag. */
val RESEED_EDGES_BYTES =
    listOf(
        1L shl 10,
        4L shl 10,
        16L shl 10,
        64L shl 10,
        100L shl 10,
        256L shl 10,
        1L shl 20,
        4L shl 20,
    )

@OptIn(ExperimentalSerializationApi::class)
@Serializable
data class EnergyLedger(
    @EncodeDefault val schema: Int = LEDGER_SCHEMA,
    /** Hex installation salt; never leaves the device except inside hashes. */
    val salt: String = "",
    val sinceUnixMs: Long = 0,
    val savedUnixMs: Long = 0,
    val totals: Map<String, Long> = emptyMap(),
    /** Oldest first; the last one may still be open. */
    val periods: List<BackgroundPeriod> = emptyList(),
    val notifications: List<NotificationEntry> = emptyList(),
    val ends: List<EndEntry> = emptyList(),
    val network: List<NetworkEntry> = emptyList(),
    val handovers: List<Handover> = emptyList(),
    val exits: List<ExitEntry> = emptyList(),
    val starts: List<StartEntry> = emptyList(),
    val returns: List<ReturnEntry> = emptyList(),
    val reseeds: List<ReseedEntry> = emptyList(),
    /** Newest process exit already recorded. */
    val exitWatermark: Long = 0,
    /** CPU while the app was in the foreground, over all its spans. */
    val foreground: ForegroundCpu = ForegroundCpu(),
)

/** What the foreground spans cost; frames and snapshots count over the same spans as the time. */
@Serializable
data class ForegroundCpu(
    val ms: Long = 0,
    val cpuMs: Long = 0,
    val cpu: Map<String, CpuGroup> = emptyMap(),
    val frames: Long = 0,
    val snapshots: Long = 0,
) {
    fun plus(span: ForegroundCpu) =
        ForegroundCpu(
                ms + span.ms,
                cpuMs + span.cpuMs,
                (cpu.keys + span.cpu.keys).associateWith { group ->
                    cpu[group].orEmpty() + span.cpu[group].orEmpty()
                },
                frames + span.frames,
                snapshots + span.snapshots,
            )
            .bounded()

    /** At most [MAX_FOREGROUND_GROUPS]: the quietest groups beyond it add up under `other`. */
    fun bounded(): ForegroundCpu {
        if (cpu.size <= MAX_FOREGROUND_GROUPS) return copy(cpu = cpu.toSortedMap())
        val busiest =
            cpu.entries
                .filter { it.key != OTHER_GROUP }
                .sortedByDescending { it.value.utimeMs + it.value.stimeMs }
        val kept = busiest.take(MAX_FOREGROUND_GROUPS - 1).associate { it.key to it.value }
        val rest =
            busiest.drop(MAX_FOREGROUND_GROUPS - 1).fold(cpu[OTHER_GROUP].orEmpty()) { sum, entry ->
                sum + entry.value
            }
        return copy(cpu = (kept + (OTHER_GROUP to rest)).toSortedMap())
    }
}

private const val OTHER_GROUP = "other"

private fun CpuGroup?.orEmpty() = this ?: CpuGroup()

/** Two readings of one group: thread counts are a high-water mark, the rest add up. */
private operator fun CpuGroup.plus(other: CpuGroup) =
    CpuGroup(
        maxOf(threads, other.threads),
        utimeMs + other.utimeMs,
        stimeMs + other.stimeMs,
        voluntary + other.voluntary,
        involuntary + other.involuntary,
    )

@Serializable
data class BackgroundPeriod(
    val startUnixMs: Long,
    val endUnixMs: Long? = null,
    /** `return`, `exit`, `death` or `reset`; null while open. */
    val endedBy: String? = null,
    val backgroundOnlyStart: Boolean = false,
    /** The network at the start, then each change. */
    val networks: List<String> = emptyList(),
    val counters: Map<String, Long> = emptyMap(),
    val cpuMs: Long? = null,
    val cpu: Map<String, CpuGroup>? = null,
    val recoveryAttempts: Int = 0,
    val standbyBucket: Int? = null,
    private val backgroundRestricted: Boolean? = null,
    /** The slowest tile return right after this period ended. */
    val returnLatencyMs: Long? = null,
)

@Serializable
data class CpuGroup(
    val threads: Int = 0,
    val utimeMs: Long = 0,
    val stimeMs: Long = 0,
    val voluntary: Long = 0,
    val involuntary: Long = 0,
)

@Serializable
data class NotificationEntry(
    val unixMs: Long,
    val host: String,
    val kind: String,
    val lines: Long,
    val bytes: Long,
)

@Serializable
data class EndEntry(
    val unixMs: Long,
    val host: String,
    val livedMs: Long,
    val idleMs: Long,
    val dormant: Boolean,
    /** Ended this long after leaving dormancy; short means found dead on return. */
    private val resumedMs: Long? = null,
    private val priorDormantMs: Long = 0,
    val cause: String,
    val detail: String = "",
    /** The network in effect when it ended. */
    val network: String = "",
)

@Serializable
data class NetworkEntry(
    val unixMs: Long,
    val available: Boolean,
    val transport: String,
    /** Physical networks up after this event, such as `cellular,wifi`. */
    val physical: String,
    /** The network carrying traffic: the preferred physical transport, plus `+vpn` under a VPN. */
    val active: String,
)

@Serializable
data class Handover(
    val unixMs: Long,
    val from: String,
    val to: String,
    val hosts: Map<String, HandoverHost> = emptyMap(),
)

@Serializable
data class HandoverHost(
    /** It had a live connection when the network changed. */
    private val live: Boolean = false,
    val attempts: Int = 0,
    val reconnectedMs: Long? = null,
    val failed: Boolean = false,
)

@Serializable
data class ExitEntry(
    val unixMs: Long,
    private val pid: Int,
    val reason: String,
    val importance: Int,
    val pssKb: Long,
    private val rssKb: Long,
)

@Serializable data class StartEntry(val unixMs: Long, val cause: String, val foreground: Boolean)

/** One tile coming back after a pause (docs/energy.md, "Return and reveal latency"). */
@Serializable
data class ReturnEntry(
    val id: Long,
    val unixMs: Long,
    /** `return` (app came back) or `reveal` (tile came back into view). */
    val kind: String,
    /** `local` (within the grace), `revalidated` or `reconnected`. */
    val path: String,
    val latencyMs: Long,
    val pausedMs: Long,
    val refreshBytes: Long,
    val firstFrameMs: Long? = null,
    val network: String = "",
    val tile: String = "",
)

/** One fresh screen installed in a tile (docs/energy.md, "Reseeds"). */
@Serializable
data class ReseedEntry(
    private val unixMs: Long,
    val reason: String,
    val bytes: Long,
    private val visibility: String,
    /** A resync of a tile in view: should never happen. */
    val visibleResync: Boolean = false,
    private val network: String = "",
    private val tile: String = "",
)

/**
 * The bucket index of [value] for [edges]: the first edge it is below, else the overflow bucket.
 */
fun bucketOf(value: Long, edges: List<Long>): Int =
    edges.indexOfFirst { value < it }.let { if (it < 0) edges.size else it }

/**
 * The bucket upper edge holding the [fraction] quantile of [counts]; null when empty, -1 past the
 * last edge.
 */
fun quantileEdge(counts: List<Long>, edges: List<Long>, fraction: Double): Long? {
    val total = counts.sum()
    if (total == 0L) return null
    val target = kotlin.math.ceil(total * fraction).toLong().coerceAtLeast(1)
    var seen = 0L
    val index = counts.indexOfFirst { count ->
        seen += count
        seen >= target
    }
    return edges.getOrElse(index) { -1 }
}

/** The first 8 hex digits of HMAC-SHA-1(salt, `kind:value`); the core uses the same. */
fun energyHash(salt: ByteArray, kind: String, value: String): String {
    val mac = Mac.getInstance("HmacSHA1")
    mac.init(SecretKeySpec(if (salt.isEmpty()) ByteArray(1) else salt, "HmacSHA1"))
    return mac.doFinal("$kind:$value".toByteArray()).take(4).joinToString("") { "%02x".format(it) }
}

/** `user@address:port`, as the core keys a host. */
fun canonicalHost(user: String?, address: String, port: Int): String =
    "${user.orEmpty()}@$address:$port"

fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it) }

fun String.hexBytes(): ByteArray =
    chunked(2).mapNotNull { it.toIntOrNull(16)?.toByte() }.toByteArray()

/** The core's cumulative counters as flat keys; zero counters are omitted. */
fun EnergySnapshot.counters(): Map<String, Long> = buildMap {
    fun put(key: String, value: ULong) {
        if (value != 0uL) put(key, value.toLong())
    }
    for (host in hosts) {
        val h = "h/${host.host}"
        put("$h/opened", host.connectionsOpened)
        put("$h/dormant_ms", host.dormantMs)
        for (kind in host.kinds) {
            put("$h/kind/${kind.kind}/dormant_lines", kind.dormantLines)
            put("$h/kind/${kind.kind}/dormant_bytes", kind.dormantBytes)
            put("$h/kind/${kind.kind}/active_lines", kind.activeLines)
            put("$h/kind/${kind.kind}/active_bytes", kind.activeBytes)
        }
        put("$h/wire/in_active", host.wireInActive)
        put("$h/wire/in_dormant", host.wireInDormant)
        put("$h/wire/out_active", host.wireOutActive)
        put("$h/wire/out_dormant", host.wireOutDormant)
        put("$h/wire/reads_active", host.readsActive)
        put("$h/wire/reads_dormant", host.readsDormant)
        put("$h/wire/payload_in_active", host.payloadInActive)
        put("$h/wire/payload_in_dormant", host.payloadInDormant)
        put("$h/wire/window_adjust_in", host.windowAdjustIn)
        put("$h/wire/window_adjust_out", host.windowAdjustOut)
        put("$h/wire/key_exchanges", host.keyExchanges)
        put("$h/wire/compressed_key_exchanges", host.compressedKeyExchanges)
        put("$h/probe/quiet", host.quietProbes)
        put("$h/probe/resume", host.resumeProbes)
        put("$h/probe/while_inactive", host.probesWhileInactive)
        put("$h/probe/quiet_errors", host.quietProbeErrors)
        put("$h/probe/resume_errors", host.resumeProbeErrors)
        put("$h/probe/quiet_timeouts", host.quietProbeTimeouts)
        put("$h/probe/resume_timeouts", host.resumeProbeTimeouts)
        host.probeRttBuckets.forEachIndexed { index, count -> put("$h/rtt/$index", count) }
        for (failure in host.connectFailures) put(
            "$h/connect_failed/${failure.kind}",
            failure.count,
        )
    }
    dormantHours.forEachIndexed { hour, count -> put("hour/$hour", count) }
}

/**
 * Growth past the highest value already folded. Within one process a counter never restarts, so a
 * dip (a racing snapshot, a wall-clock step) adds nothing.
 */
fun counterDelta(current: Map<String, Long>, folded: Map<String, Long>): Map<String, Long> =
    current
        .mapNotNull { (key, value) ->
            val grown = value - (folded[key] ?: 0)
            if (grown > 0) key to grown else null
        }
        .toMap()

/** The highest value folded so far for every key. */
fun counterHigh(folded: Map<String, Long>, current: Map<String, Long>): Map<String, Long> =
    (folded.keys + current.keys).associateWith { maxOf(folded[it] ?: 0, current[it] ?: 0) }

operator fun Map<String, Long>.plus(delta: Map<String, Long>): Map<String, Long> =
    toMutableMap().also { sum ->
        delta.forEach { (key, value) -> sum[key] = (sum[key] ?: 0) + value }
    }

fun <T> List<T>.bounded(limit: Int): List<T> = if (size > limit) takeLast(limit) else this

/** Core ring entries newer than [afterSeq], as ledger entries. */
fun EnergySnapshot.newNotifications(afterSeq: Long): List<NotificationEntry> =
    notifications
        .filter { it.seq.toLong() > afterSeq }
        .map {
            NotificationEntry(
                it.unixMs.toLong(),
                it.host,
                it.kind,
                it.lines.toLong(),
                it.bytes.toLong(),
            )
        }

fun EnergySnapshot.newEnds(afterSeq: Long, networkAt: (Long) -> String): List<EndEntry> =
    ends
        .filter { it.seq.toLong() > afterSeq }
        .map {
            EndEntry(
                it.unixMs.toLong(),
                it.host,
                it.livedMs.toLong(),
                it.idleMs.toLong(),
                it.dormant,
                it.resumedMs?.toLong(),
                it.priorDormantMs.toLong(),
                it.cause,
                it.detail,
                networkAt(it.unixMs.toLong()),
            )
        }

fun EnergySnapshot.lastSeq(): Long =
    maxOf(
        notifications.maxOfOrNull { it.seq.toLong() } ?: 0,
        ends.maxOfOrNull { it.seq.toLong() } ?: 0,
    )

/** The network summary in effect at [unixMs], from the ledger's log. */
fun EnergyLedger.networkAt(unixMs: Long, current: String): String =
    network.lastOrNull { it.unixMs <= unixMs }?.active
        ?: if (network.isEmpty()) current else "unknown"

/** Fold core growth into the totals and, while one is open, the current period. */
fun EnergyLedger.foldCore(
    delta: Map<String, Long>,
    notifications: List<NotificationEntry>,
    ends: List<EndEntry>,
): EnergyLedger {
    val open = periods.lastOrNull()?.takeIf { it.endUnixMs == null }
    return copy(
        totals = totals + delta,
        periods =
            if (open == null) periods
            else periods.dropLast(1) + open.copy(counters = open.counters + delta),
        notifications = (this.notifications + notifications).bounded(MAX_NOTIFICATIONS),
        ends = (this.ends + ends).bounded(MAX_ENDS),
    )
}

fun EnergyLedger.openPeriod(): BackgroundPeriod? =
    periods.lastOrNull()?.takeIf { it.endUnixMs == null }

fun EnergyLedger.withOpenPeriod(period: BackgroundPeriod): EnergyLedger =
    copy(periods = (periods.filter { it.endUnixMs != null } + period).bounded(MAX_PERIODS))

fun EnergyLedger.updateOpenPeriod(change: (BackgroundPeriod) -> BackgroundPeriod): EnergyLedger {
    val open = openPeriod() ?: return this
    return copy(periods = periods.dropLast(1) + change(open))
}

fun EnergyLedger.closePeriod(endUnixMs: Long, endedBy: String): EnergyLedger = updateOpenPeriod {
    it.copy(endUnixMs = maxOf(endUnixMs, it.startUnixMs), endedBy = endedBy)
}

/** Tiles finish returning shortly after the period that hid them closed. */
fun EnergyLedger.returnedAfterPeriod(nowUnixMs: Long, latencyMs: Long): EnergyLedger {
    val last = periods.lastOrNull() ?: return this
    val end = last.endUnixMs ?: return this
    if (last.endedBy != "return" || nowUnixMs - end > RETURN_WINDOW_MS) return this
    return copy(
        periods =
            periods.dropLast(1) +
                last.copy(returnLatencyMs = maxOf(last.returnLatencyMs ?: 0, latencyMs)),
    )
}

const val RETURN_WINDOW_MS = 60_000L

fun EnergyLedger.count(key: String, by: Long = 1): EnergyLedger =
    copy(totals = totals + mapOf(key to by))

/** A cleared record that keeps the installation salt and the exit watermark. */
fun EnergyLedger.reset(nowUnixMs: Long): EnergyLedger =
    EnergyLedger(
        salt = salt,
        sinceUnixMs = nowUnixMs,
        savedUnixMs = savedUnixMs,
        exitWatermark = exitWatermark,
    )

/** Enforce every bound on a decoded record; unknown schemas start over. */
fun EnergyLedger.sanitized(): EnergyLedger? =
    if (schema != LEDGER_SCHEMA || salt.isEmpty()) null
    else
        copy(
            periods =
                periods.bounded(MAX_PERIODS).map {
                    it.copy(networks = it.networks.bounded(MAX_PERIOD_NETWORKS))
                },
            notifications = notifications.bounded(MAX_NOTIFICATIONS),
            ends = ends.bounded(MAX_ENDS),
            network = network.bounded(MAX_NETWORK),
            handovers =
                handovers.bounded(MAX_HANDOVERS).map {
                    it.copy(
                        hosts =
                            it.hosts.entries.take(MAX_HANDOVER_HOSTS).associate { (key, value) ->
                                key to value
                            },
                    )
                },
            exits = exits.bounded(MAX_EXITS),
            starts = starts.bounded(MAX_STARTS),
            returns = returns.bounded(MAX_RETURNS),
            reseeds = reseeds.bounded(MAX_RESEEDS),
            foreground = foreground.bounded(),
        )
