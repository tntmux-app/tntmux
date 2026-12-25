package com.tntmux.diagnostics

import java.time.Instant
import java.util.Locale
import kotlin.math.roundToInt
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject

/*
 * The `dumpsys` readout of [EnergyLedger]: one section per item of the
 * "What the app records" section of `docs/energy.md`. JSON carries everything for
 * `scripts/energy-check.py`; text is a short human summary.
 */

fun energyReportJson(ledger: EnergyLedger, live: LiveState, resetToken: String): String =
    buildJsonObject {
        put("schema", JsonPrimitive(LEDGER_SCHEMA))
        put("resetToken", JsonPrimitive(resetToken))
        put("live", energyJson.encodeToJsonElement(LiveState.serializer(), live))
        put(
            "ledger",
            energyJson.encodeToJsonElement(EnergyLedger.serializer(), ledger.copy(salt = "")),
        )
    }
        .toString() + "\n"

/** The busiest foreground thread groups the text readout lists. */
const val FOREGROUND_GROUPS = 12

fun energyReportText(ledger: EnergyLedger, live: LiveState, resetToken: String): String =
    buildString {
        fun time(unixMs: Long) = Instant.ofEpochMilli(unixMs).toString()
        fun line(text: String) = append(text).append('\n')
        val totals = ledger.totals
        fun sum(suffix: String) = totals.filterKeys { it.endsWith(suffix) }.values.sum()
        val hosts =
            totals.keys.filter { it.startsWith("h/") }.map { it.split('/')[1] }.distinct().sorted()

        line("TNTmux energy — docs/energy.md")
        line(
            "since ${time(ledger.sinceUnixMs)}, now ${time(live.nowUnixMs)} (UTC offset ${live.utcOffsetMinutes} min)",
        )
        line(
            "app ${if (live.foreground) "foreground" else "background"}, service " +
                "${if (live.serviceForeground) "foreground" else "not foreground"}, network ${live.network}" +
                if (live.recorderFailures > 0) ", ${live.recorderFailures} recorder failures"
                else "",
        )
        line("reset token $resetToken (dumpsys … --reset $resetToken)")

        line("")
        line("[1] Notifications while dormant")
        for (host in hosts) {
            val prefix = "h/$host/"
            val dormantMs = totals["${prefix}dormant_ms"] ?: 0
            val kinds =
                totals
                    .filterKeys { it.startsWith("${prefix}kind/") && it.endsWith("/dormant_lines") }
                    .mapKeys {
                        it.key.removePrefix("${prefix}kind/").removeSuffix("/dormant_lines")
                    }
                    .filterKeys { it != "reply" }
            val notifications = kinds.values.sum()
            val perHour =
                if (dormantMs > 0)
                    "%.1f".format(Locale.ROOT, notifications * 3_600_000.0 / dormantMs)
                else "-"
            line(
                "  $host: ${dormantMs / 60_000} dormant min, $notifications notifications ($perHour/h) " +
                    kinds.entries.joinToString(" ") { "${it.key}=${it.value}" },
            )
            val wire = { name: String -> totals["${prefix}wire/$name"] ?: 0 }
            line(
                "    dormant wire in ${wire("in_dormant")} B/${wire("reads_dormant")} reads, out ${wire("out_dormant")} B, " +
                    "payload ${wire("payload_in_dormant")} B; window adjusts ${wire("window_adjust_in")}/${wire("window_adjust_out")}, " +
                    "key exchanges ${wire("key_exchanges")} (${wire("compressed_key_exchanges")} compressed)",
            )
        }
        line("  by UTC hour: " + (0 until 24).joinToString(" ") { "${totals["hour/$it"] ?: 0}" })
        ledger.notifications.takeLast(5).forEach {
            line("  ${time(it.unixMs)} ${it.host} ${it.kind} ${it.lines} lines ${it.bytes} B")
        }

        fun histogram(prefix: String, buckets: Int) =
            (0..buckets).map { totals["$prefix/$it"] ?: 0 }
        fun edge(value: Long?) =
            when (value) {
                null -> "-"
                -1L -> "more"
                else -> "<$value"
            }

        line("")
        line("[2] Return and reveal latency")
        totals
            .filterKeys { it.startsWith("return/") }
            .forEach { (key, count) -> line("  ${key.removePrefix("return/")}: $count") }
        totals.keys
            .filter { it.startsWith("return_ms/") }
            .map { it.substringBeforeLast('/') }
            .distinct()
            .sorted()
            .forEach { prefix ->
                val counts = histogram(prefix, LATENCY_EDGES_MS.size)
                line(
                    "  ${prefix.removePrefix("return_ms/")}: p50 ${edge(quantileEdge(counts, LATENCY_EDGES_MS, 0.5))} ms, " +
                        "p90 ${edge(quantileEdge(counts, LATENCY_EDGES_MS, 0.9))} ms",
                )
            }
        val frames = histogram("first_frame_ms", LATENCY_EDGES_MS.size)
        line(
            "  first frame after Live: p50 ${edge(quantileEdge(frames, LATENCY_EDGES_MS, 0.5))} ms, " +
                "p90 ${edge(quantileEdge(frames, LATENCY_EDGES_MS, 0.9))} ms",
        )
        ledger.returns.takeLast(5).forEach {
            line(
                "  ${time(it.unixMs)} ${it.tile} ${it.kind} ${it.path} ${it.latencyMs} ms (+${it.firstFrameMs ?: "-"} ms frame) " +
                    "after ${it.pausedMs / 1000}s, ${it.refreshBytes} B on ${it.network}",
            )
        }

        line("")
        line("[3] Connection ends")
        ledger.ends
            .groupingBy { it.cause }
            .eachCount()
            .forEach { (cause, count) -> line("  $cause: $count") }
        ledger.ends.takeLast(5).forEach {
            line(
                "  ${time(it.unixMs)} ${it.host} ${it.cause} ${it.detail} lived ${it.livedMs / 1000}s " +
                    "idle ${it.idleMs / 1000}s${if (it.dormant) " dormant" else ""} on ${it.network}",
            )
        }

        line("")
        line("[4] Network")
        ledger.network.takeLast(5).forEach {
            line(
                "  ${time(it.unixMs)} ${if (it.available) "+" else "-"}${it.transport} → ${it.physical.ifEmpty { "none" }} (${it.active})",
            )
        }
        ledger.handovers.takeLast(5).forEach { handover ->
            line(
                "  handover ${time(handover.unixMs)} ${handover.from.ifEmpty { "none" }} → ${handover.to.ifEmpty { "none" }}: " +
                    handover.hosts.entries.joinToString { (host, outcome) ->
                        "$host ${outcome.attempts} attempts" +
                            (outcome.reconnectedMs?.let { " reconnected ${it}ms" } ?: "") +
                            (if (outcome.failed) " failed" else "")
                    },
            )
        }
        line(
            "  recovery attempts ${totals["recovery/attempts"] ?: 0} (background ${totals["recovery/attempts_background"] ?: 0}), " +
                "reconnected ${totals["recovery/reconnected"] ?: 0}",
        )

        line("")
        line("[5] CPU: background periods and the foreground")
        ledger.periods.forEach { period ->
            val end = period.endUnixMs
            val minutes = end?.let { (it - period.startUnixMs) / 60_000 }
            val reads =
                period.counters.filterKeys { it.endsWith("/wire/reads_dormant") }.values.sum()
            val notifications =
                period.counters
                    .filterKeys {
                        it.contains("/kind/") &&
                            it.endsWith("/dormant_lines") &&
                            !it.contains("/kind/reply/")
                    }
                    .values
                    .sum()
            line(
                "  ${time(period.startUnixMs)} ${minutes?.let { "$it min" } ?: "open"} ${period.endedBy ?: ""}" +
                    "${if (period.backgroundOnlyStart) " restored" else ""}: cpu ${period.cpuMs ?: "-"} ms, " +
                    "$reads dormant reads, $notifications notifications, ${period.recoveryAttempts} recovery attempts, " +
                    "networks ${period.networks.joinToString("→")}, bucket ${period.standbyBucket ?: "-"}, " +
                    "return ${period.returnLatencyMs?.let { "$it ms" } ?: "-"}",
            )
            period.cpu
                ?.filterValues { it.utimeMs + it.stimeMs + it.voluntary + it.involuntary > 0 }
                ?.forEach { (group, cpu) ->
                    line(
                        "    $group×${cpu.threads}: ${cpu.utimeMs + cpu.stimeMs} ms, ${cpu.voluntary}+${cpu.involuntary} switches",
                    )
                }
        }

        val foreground = ledger.foreground
        line(
            "  foreground ${foreground.ms / 60_000} min: cpu ${foreground.cpuMs} ms" +
                if (foreground.ms > 0) {
                    " (${foreground.cpuMs * 60_000 / foreground.ms} ms/min), " +
                        "%.1f frames/s, %.1f snapshots/s"
                            .format(
                                Locale.ROOT,
                                foreground.frames * 1_000.0 / foreground.ms,
                                foreground.snapshots * 1_000.0 / foreground.ms,
                            )
                } else "",
        )
        foreground.cpu.entries
            .sortedByDescending { it.value.utimeMs + it.value.stimeMs }
            .take(FOREGROUND_GROUPS)
            .forEach { (group, cpu) ->
                line(
                    "    $group×${cpu.threads}: ${cpu.utimeMs + cpu.stimeMs} ms, ${cpu.voluntary}+${cpu.involuntary} switches",
                )
            }

        line("")
        line("[6] Reseeds")
        totals
            .filterKeys { it.startsWith("reseed/") && it.endsWith("/count") }
            .forEach { (key, count) ->
                val prefix = key.removeSuffix("/count")
                val sizes =
                    histogram(
                        prefix.replaceFirst("reseed/", "reseed_size/"),
                        RESEED_EDGES_BYTES.size,
                    )
                line(
                    "  ${prefix.removePrefix("reseed/")}: $count, ${totals["$prefix/bytes"] ?: 0} B, " +
                        "median ${edge(quantileEdge(sizes, RESEED_EDGES_BYTES, 0.5))} B",
                )
            }
        line("  resyncs of a tile in view: ${totals["reseed/visible_resync"] ?: 0}")

        line("")
        line("[7] Foreground output by visibility")
        val classes =
            VisibilityClass.entries
                .filter { it != VisibilityClass.BACKGROUND }
                .map { it.name.lowercase() }
        val bytes = classes.associateWith { totals["output/$it/bytes"] ?: 0 }
        val shown = bytes.values.sum()
        classes.forEach { name ->
            line(
                "  $name: ${bytes.getValue(name)} B, ${(totals["output/$name/ms"] ?: 0) / 60_000} min",
            )
        }
        // Partly covered and slowed tiles are on screen: only the rest counts as unseen
        // (docs/energy.md, "Foreground
        // output by visibility").
        val unseen =
            shown -
                bytes.getValue("visible") -
                bytes.getValue("partial") -
                bytes.getValue("reduced")
        line(
            "  not on screen: ${if (shown > 0) "%.1f".format(unseen * 100.0 / shown) else "-"}% of $shown B",
        )

        line("")
        line("[8] Idle rendering")
        line(
            "  frames ${totals["frames/drawn"] ?: 0}, idle ${totals["frames/idle"] ?: 0} " +
                "(no damage ${totals["frames/idle_no_damage"] ?: 0}, cursor blink ${totals["frames/idle_blink"] ?: 0}, " +
                "other ${totals["frames/idle_other"] ?: 0})",
        )
        line(
            "  idle above 60 Hz ${(totals["display/raised_idle_ms"] ?: 0) / 1000}s, idle with a 120 Hz request " +
                "${(totals["display/request_idle_ms"] ?: 0) / 1000}s, max ${totals["display/max_rate"] ?: 0} Hz, " +
                "output capped ${(totals["display/output_cap_ms"] ?: 0) / 1000}s",
        )
        line(
            "  snapshots ${totals["frames/snapshots"] ?: 0}, display now ${live.displayRateHz?.let { "${it.roundToInt()} Hz" } ?: "-"}",
        )

        line("")
        line("[9] Keepalive probes")
        line(
            "  quiet ${sum("/probe/quiet")}, resume ${sum("/probe/resume")}, while dormant ${sum("/probe/while_inactive")}, " +
                "timeouts ${sum("/probe/quiet_timeouts")}/${sum("/probe/resume_timeouts")}, " +
                "errors ${sum("/probe/quiet_errors")}/${sum("/probe/resume_errors")}",
        )
        line(
            "  round trips <50/100/200/500/1000/5000ms/more: " +
                (0 until 7).joinToString("/") { sum("/rtt/$it").toString() },
        )

        line("")
        line("[10] Platform")
        val platform = live.platform
        line(
            "  sdk ${platform.sdk}, standby bucket ${platform.standbyBucket ?: "-"}, background restricted " +
                "${platform.backgroundRestricted ?: "-"}, battery optimization exempt ${platform.batteryOptimizationExempt ?: "-"}, " +
                "vpn ${platform.vpn ?: "-"}",
        )
        ledger.exits.takeLast(5).forEach {
            line(
                "  exit ${time(it.unixMs)} ${it.reason} importance ${it.importance} pss ${it.pssKb} KB",
            )
        }
        ledger.starts.takeLast(5).forEach {
            line(
                "  start ${time(it.unixMs)} ${it.cause}${if (it.foreground) " foreground" else ""}",
            )
        }
        line("  saves ${totals["save/ok"] ?: 0} ok, ${totals["save/failed"] ?: 0} failed")
    }

/**
 * Compact redacted snapshot of recent energy and connectivity telemetry for support bug reports.
 * All host and tile identifiers are already HMAC-salted inside [EnergyLedger].
 */
class DiagnosticEnergySummary(
    val lines: List<String>,
) {
    companion object {
        fun unavailable(reason: String): DiagnosticEnergySummary =
            DiagnosticEnergySummary(listOf("telemetry: $reason"))
    }
}

/**
 * Formats a compact PII-free summary of recent exits, ends, handovers, returns, reseeds, and
 * rendering.
 */
fun compactEnergySummary(ledger: EnergyLedger, live: LiveState): DiagnosticEnergySummary {
    fun time(unixMs: Long) = Instant.ofEpochMilli(unixMs).toString()
    val totals = ledger.totals
    fun histogram(prefix: String, buckets: Int) = (0..buckets).map { totals["$prefix/$it"] ?: 0 }
    fun edge(value: Long?) =
        when (value) {
            null -> "-"
            -1L -> "more"
            else -> "<$value"
        }
    val lines = buildList {
        val platform = live.platform
        add(
            "state: app=${if (live.foreground) "fg" else "bg"} " +
                "service=${if (live.serviceForeground) "fg" else "bg"} " +
                "net=${live.network} " +
                "display=${live.displayRateHz?.let { "${it.roundToInt()}Hz" } ?: "-"} " +
                "bucket=${platform.standbyBucket ?: "-"} " +
                "bg_restricted=${platform.backgroundRestricted ?: "-"} " +
                "exempt=${platform.batteryOptimizationExempt ?: "-"} " +
                "vpn=${platform.vpn ?: "-"}" +
                if (live.recorderFailures > 0) " failures=${live.recorderFailures}" else "",
        )
        if (ledger.exits.isNotEmpty()) {
            add(
                "exits(${ledger.exits.size}): " +
                    ledger.exits.takeLast(3).joinToString("; ") {
                        "${time(it.unixMs)} ${it.reason} imp=${it.importance} pss=${it.pssKb}KB"
                    },
            )
        }
        if (ledger.ends.isNotEmpty()) {
            val byCause =
                ledger.ends
                    .groupingBy { it.cause }
                    .eachCount()
                    .entries
                    .sortedBy { it.key }
                    .joinToString(" ") { "${it.key}=${it.value}" }
            add("ends(${ledger.ends.size}): $byCause")
            ledger.ends.takeLast(5).forEach {
                add(
                    "  end ${time(it.unixMs)} ${it.host} ${it.cause} ${it.detail} " +
                        "lived=${it.livedMs / 1000}s idle=${it.idleMs / 1000}s" +
                        "${if (it.dormant) " dormant" else ""} net=${it.network}",
                )
            }
        }
        if (ledger.handovers.isNotEmpty()) {
            add("handovers(${ledger.handovers.size}):")
            ledger.handovers.takeLast(5).forEach { handover ->
                val outcomes =
                    handover.hosts.entries.joinToString { (host, outcome) ->
                        "$host ${outcome.attempts}att" +
                            (outcome.reconnectedMs?.let { " ${it}ms" } ?: "") +
                            (if (outcome.failed) " failed" else "")
                    }
                add(
                    "  ${time(handover.unixMs)} ${handover.from.ifEmpty { "none" }}->${handover.to.ifEmpty { "none" }}: $outcomes",
                )
            }
        }
        val returnPrefixes =
            totals.keys
                .filter { it.startsWith("return_ms/") }
                .map { it.substringBeforeLast('/') }
                .distinct()
                .sorted()
        if (returnPrefixes.isNotEmpty()) {
            val quantiles =
                returnPrefixes.joinToString("; ") { prefix ->
                    val counts = histogram(prefix, LATENCY_EDGES_MS.size)
                    "${prefix.removePrefix("return_ms/")} " +
                        "p50=${edge(quantileEdge(counts, LATENCY_EDGES_MS, 0.5))}ms " +
                        "p90=${edge(quantileEdge(counts, LATENCY_EDGES_MS, 0.9))}ms"
                }
            val firstFrame = histogram("first_frame_ms", LATENCY_EDGES_MS.size)
            add(
                "returns: $quantiles; first_frame " +
                    "p50=${edge(quantileEdge(firstFrame, LATENCY_EDGES_MS, 0.5))}ms " +
                    "p90=${edge(quantileEdge(firstFrame, LATENCY_EDGES_MS, 0.9))}ms",
            )
        }
        val reseedCount =
            totals.filterKeys { it.startsWith("reseed/") && it.endsWith("/count") }.values.sum()
        val reseedBytes =
            totals.filterKeys { it.startsWith("reseed/") && it.endsWith("/bytes") }.values.sum()
        val visibleResyncs = totals["reseed/visible_resync"] ?: 0L
        if (reseedCount > 0 || visibleResyncs > 0) {
            add("reseeds: count=$reseedCount bytes=$reseedBytes visible_resync=$visibleResyncs")
        }
        val drawn = totals["frames/drawn"] ?: 0L
        val idle = totals["frames/idle"] ?: 0L
        if (drawn > 0 || idle > 0) {
            add(
                "render: frames=$drawn idle=$idle " +
                    "(no_damage=${totals["frames/idle_no_damage"] ?: 0} " +
                    "blink=${totals["frames/idle_blink"] ?: 0} " +
                    "other=${totals["frames/idle_other"] ?: 0}) " +
                    "raised_idle=${(totals["display/raised_idle_ms"] ?: 0) / 1000}s",
            )
        }
    }
    return DiagnosticEnergySummary(lines)
}
