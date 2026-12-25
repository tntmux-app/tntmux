package com.tntmux.diagnostics

import android.annotation.SuppressLint
import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import android.os.Build
import java.io.File
import java.io.InputStream
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.time.Instant
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

/** Maximum number of local crash reports retained on disk. */
const val MAX_CRASH_FILES = 5

/** Maximum combined byte budget for all crash files retained on disk. */
const val MAX_CRASH_STORE_BYTES = 512 * 1024

/** Maximum bytes written for any single crash report file. */
const val MAX_SINGLE_CRASH_BYTES = 96 * 1024

/** Maximum UTF-8 bytes allowed by `ActivityManager.setProcessStateSummary`. */
const val MAX_PROCESS_STATE_SUMMARY_BYTES = 128

private const val CRASH_BREADCRUMB_TAIL = 64
private const val MAX_STACK_FRAMES = 64
private const val MAX_CAUSE_DEPTH = 4
private const val MAX_TEXT_TRACE_BYTES = 48 * 1024
private const val JVM_EXIT_DEDUP_WINDOW_MS = 60_000L
private const val ACKED_FILE = "acked.txt"
private const val SENT_FILE = "sent.txt"
private const val EXIT_WATERMARK_FILE = "exit-watermark.txt"
private val CRASH_FILE_PATTERN = Regex("""^(\d{13})-([a-z]+)-(\d+)\.txt$""")

/** Lightweight summary of one stored local crash report. */
class CrashSummary(
    val id: String,
    val timestampMs: Long,
    val kind: String,
    val title: String,
)

/** One crash or ANR record extracted from Android's `ApplicationExitInfo`. */
class CrashExitRecord(
    val timestampMs: Long,
    val pid: Int,
    val kind: String,
    val status: Int,
    val importance: Int,
    val description: String?,
    val processStateSummary: String?,
    val trace: String?,
)

/**
 * Bounded on-device crash store kept under `context.noBackupFilesDir/crashes/` (excluded from
 * Android Auto Backup and device transfer by the OS). Retains at most [MAX_CRASH_FILES] files and
 * [MAX_CRASH_STORE_BYTES] bytes total, evicting the oldest reports first.
 */
class CrashStore(
    private val dir: File,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    /**
     * Synchronously writes a bounded JVM uncaught-exception crash report. Designed to run inside an
     * uncaught-exception handler with minimal allocation and never throw.
     */
    @Synchronized
    fun recordJvmCrash(
        threadName: String,
        throwable: Throwable,
        versionName: String,
        versionCode: Long,
        sdkInt: Int,
        abis: List<String>,
        breadcrumbs: BreadcrumbSnapshot,
        pid: Int,
    ): String? = runCatching {
        val now = clock().coerceAtLeast(0L)
        val id = crashFileName(now, "jvm", pid)
        val summary = throwable.javaClass.simpleName.ifEmpty { throwable.javaClass.name }
        val text = buildString {
            appendLine("TNTmux crash report")
            appendLine("Kind: jvm")
            appendLine("Summary: ${sanitizeDiagnosticText(summary, 80)}")
            appendLine("Timestamp: ${Instant.ofEpochMilli(now)}")
            appendLine("Version: ${sanitizeDiagnosticText(versionName, 40)} (code $versionCode)")
            appendLine("Android: API $sdkInt")
            if (abis.isNotEmpty()) appendLine("ABIs: ${abis.joinToString(", ")}")
            appendLine("Thread: ${sanitizeDiagnosticText(threadName, 40)}")
            appendLine("Exception:")
            appendThrowable(throwable)
            if (breadcrumbs.lines.isNotEmpty()) {
                appendLine(
                    if (breadcrumbs.dropped > 0)
                        "Breadcrumbs (${breadcrumbs.lines.size}, dropped ${breadcrumbs.dropped})"
                    else "Breadcrumbs (${breadcrumbs.lines.size})",
                )
                breadcrumbs.lines.forEach { appendLine(it) }
            }
        }
        writeCrashFile(id, truncateUtf8(text, MAX_SINGLE_CRASH_BYTES))
        id
    }
        .getOrNull()

    /**
     * Persists a historical `ApplicationExitInfo` crash or ANR. Skips entries that match an
     * already-recorded JVM crash for the same PID within [JVM_EXIT_DEDUP_WINDOW_MS].
     */
    @Synchronized
    fun recordExitCrash(
        exit: CrashExitRecord,
        versionName: String,
        versionCode: Long,
        sdkInt: Int,
        abis: List<String>,
    ): Boolean {
        val timestamp = exit.timestampMs.coerceAtLeast(0L)
        val id = crashFileName(timestamp, exit.kind, exit.pid)
        if (!CRASH_FILE_PATTERN.matches(id)) return false
        if (File(dir, id).exists()) return false
        if (exit.kind == "crash" && hasMatchingJvmCrash(exit.pid, timestamp)) return false

        val summary = exitCrashSummary(exit)
        val text = buildString {
            appendLine("TNTmux crash report")
            appendLine("Kind: ${sanitizeDiagnosticText(exit.kind, 24)}")
            appendLine("Summary: ${sanitizeDiagnosticText(summary, 80)}")
            appendLine("Timestamp: ${Instant.ofEpochMilli(timestamp)}")
            appendLine(
                "Captured-by: ${sanitizeDiagnosticText(versionName, 40)} (code $versionCode)",
            )
            appendLine("Android: API $sdkInt")
            if (abis.isNotEmpty()) appendLine("ABIs: ${abis.joinToString(", ")}")
            appendLine("Exit: status=${exit.status} importance=${exit.importance}")
            appendLabeledLine("Description", exit.description, 200)
            appendLabeledLine(
                "Process state",
                exit.processStateSummary,
                MAX_PROCESS_STATE_SUMMARY_BYTES,
            )
            val trace = exit.trace?.trimEnd()
            if (!trace.isNullOrBlank()) {
                appendLine("Trace:")
                appendLine(trace)
            }
        }
        return runCatching {
                writeCrashFile(id, truncateUtf8(text, MAX_SINGLE_CRASH_BYTES))
                true
            }
            .getOrDefault(false)
    }

    /** Returns stored crash summaries, newest first. */
    @Synchronized
    fun listSummaries(): List<CrashSummary> =
        crashFiles().sortedByDescending { it.file.name }.map(::toCrashSummary)

    /**
     * Returns the newest crash report at or after [minTimestampMs] that has not yet been
     * acknowledged, or null.
     */
    @Synchronized
    fun latestUnacknowledged(minTimestampMs: Long = 0L): CrashSummary? {
        val acked = readMarker(ACKED_FILE).takeIf { CRASH_FILE_PATTERN.matches(it) }.orEmpty()
        val latest = crashFiles().maxByOrNull { it.file.name } ?: return null
        if (latest.timestampMs < minTimestampMs) return null
        if (acked.isNotEmpty() && latest.file.name <= acked) return null
        return toCrashSummary(latest)
    }

    /** Marks [id] (and any older crash reports) as acknowledged. */
    @Synchronized
    fun acknowledge(id: String) {
        if (!CRASH_FILE_PATTERN.matches(id)) return
        val current = readMarker(ACKED_FILE).takeIf { CRASH_FILE_PATTERN.matches(it) }.orEmpty()
        if (current.isNotEmpty() && id <= current) return
        writeAtomically(File(dir, ACKED_FILE), id)
    }

    /** Returns the set of existing crash report IDs already uploaded externally. */
    @Synchronized
    fun sentIds(): Set<String> {
        val existing = crashFiles().mapTo(HashSet()) { it.file.name }
        val raw = readMarker(SENT_FILE)
        if (raw.isEmpty()) return emptySet()
        return raw.lineSequence().map(String::trim).filter { it in existing }.toSet()
    }

    /** Marks [id] as uploaded externally, pruning evicted crash IDs. */
    @Synchronized
    fun markSent(id: String) {
        if (!CRASH_FILE_PATTERN.matches(id)) return
        if (!File(dir, id).isFile) return
        val updated = (sentIds() + id).sorted()
        writeAtomically(File(dir, SENT_FILE), updated.joinToString("\n"))
    }

    /** Returns stored crash reports at or after [minTimestampMs] not yet sent, newest first. */
    @Synchronized
    fun unsentAfter(minTimestampMs: Long): List<CrashSummary> {
        val sent = sentIds()
        return crashFiles()
            .filter { it.timestampMs >= minTimestampMs && it.file.name !in sent }
            .sortedByDescending { it.file.name }
            .map(::toCrashSummary)
    }

    /** Reads the stored crash report text for [id], or null if invalid or evicted. */
    @Synchronized
    fun readReport(id: String): String? {
        if (!CRASH_FILE_PATTERN.matches(id)) return null
        val file = File(dir, id)
        if (!file.isFile) return null
        return runCatching { file.readText(Charsets.UTF_8) }.getOrNull()
    }

    /** Reads the highest `ApplicationExitInfo` timestamp already scanned by this store. */
    @Synchronized
    fun readExitWatermark(): Long = readMarker(EXIT_WATERMARK_FILE).toLongOrNull() ?: 0L

    /** Advances the stored `ApplicationExitInfo` scan watermark. */
    @Synchronized
    fun writeExitWatermark(timestampMs: Long) {
        val current = readExitWatermark()
        if (timestampMs <= current) return
        writeAtomically(File(dir, EXIT_WATERMARK_FILE), timestampMs.toString())
    }

    private fun hasMatchingJvmCrash(pid: Int, timestampMs: Long): Boolean =
        crashFiles().any { entry ->
            entry.kind == "jvm" &&
                entry.pid == pid &&
                kotlin.math.abs(timestampMs - entry.timestampMs) <= JVM_EXIT_DEDUP_WINDOW_MS
        }

    private fun writeCrashFile(id: String, content: String) {
        writeAtomically(File(dir, id), content)
        evictOldestIfNeeded()
    }

    private fun evictOldestIfNeeded() {
        pruneOrphanedTempFiles()
        val files = crashFiles().map { it.file }.sortedBy { it.name }.toMutableList()
        var totalBytes = files.sumOf { it.length() }
        while (files.size > MAX_CRASH_FILES || totalBytes > MAX_CRASH_STORE_BYTES) {
            val oldest = files.removeAt(0)
            totalBytes -= oldest.length()
            oldest.delete()
        }
    }

    /** Removes leftover `*.tmp` files from an interrupted atomic write. */
    @Synchronized
    fun pruneOrphanedTempFiles() {
        dir.listFiles()?.forEach { file ->
            if (file.isFile && file.name.endsWith(".tmp")) file.delete()
        }
    }

    private fun crashFiles(): List<CrashFile> =
        dir.listFiles()?.mapNotNull(::parseCrashFile).orEmpty()

    private fun parseCrashFile(file: File): CrashFile? {
        if (!file.isFile) return null
        val match = CRASH_FILE_PATTERN.matchEntire(file.name) ?: return null
        val timestampMs = match.groupValues[1].toLongOrNull() ?: return null
        val pid = match.groupValues[3].toIntOrNull() ?: return null
        return CrashFile(file, timestampMs, match.groupValues[2], pid)
    }

    private fun toCrashSummary(entry: CrashFile): CrashSummary {
        val title = readSummaryLine(entry.file).ifEmpty { defaultCrashTitle(entry.kind) }
        return CrashSummary(
            id = entry.file.name,
            timestampMs = entry.timestampMs,
            kind = entry.kind,
            title = title,
        )
    }

    private class CrashFile(
        val file: File,
        val timestampMs: Long,
        val kind: String,
        val pid: Int,
    )

    private fun readSummaryLine(file: File): String = runCatching {
        file.bufferedReader(Charsets.UTF_8).useLines { lines ->
            val line = lines.take(8).firstOrNull { it.startsWith("Summary: ") } ?: ""
            line.removePrefix("Summary: ").trim()
        }
    }
        .getOrDefault("")

    private fun readMarker(name: String): String {
        val file = File(dir, name)
        if (!file.isFile) return ""
        return runCatching { file.readText(Charsets.UTF_8).trim() }.getOrDefault("")
    }

    private fun writeAtomically(target: File, content: String) {
        if (!dir.exists()) dir.mkdirs()
        val temp = File(dir, "${target.name}.tmp")
        try {
            temp.writeText(content, Charsets.UTF_8)
            try {
                Files.move(
                    temp.toPath(),
                    target.toPath(),
                    StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING,
                )
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(temp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
        } catch (error: Throwable) {
            temp.delete()
            throw error
        }
    }

    private fun StringBuilder.appendThrowable(root: Throwable) {
        var current: Throwable? = root
        var depth = 0
        val seen = HashSet<Throwable>()
        while (current != null && depth < MAX_CAUSE_DEPTH && seen.add(current)) {
            if (depth > 0) append("Caused by: ")
            append(current.javaClass.name)
            val message = current.message?.let { sanitizeDiagnosticText(it, 160) }
            if (!message.isNullOrEmpty()) append(": ").append(message)
            appendLine()
            val frames = current.stackTrace
            val count = frames.size.coerceAtMost(MAX_STACK_FRAMES)
            for (i in 0 until count) {
                append("  at ").append(frames[i]).appendLine()
            }
            if (frames.size > count) {
                appendLine("  ... ${frames.size - count} more")
            }
            current = current.cause
            depth++
        }
    }
}

private fun crashFileName(timestampMs: Long, kind: String, pid: Int): String =
    String.format(Locale.ROOT, "%013d-%s-%d.txt", timestampMs, kind, pid.coerceAtLeast(0))

private fun defaultCrashTitle(kind: String): String =
    when (kind) {
        "native" -> "Native crash"
        "anr" -> "App not responding"
        else -> "Unexpected crash"
    }

private fun StringBuilder.appendLabeledLine(label: String, raw: String?, maxChars: Int) {
    if (raw == null) return
    val clean = sanitizeDiagnosticText(raw, maxChars)
    if (clean.isEmpty()) return
    append(label).append(": ").appendLine(clean)
}

private fun exitCrashSummary(exit: CrashExitRecord): String {
    if (exit.kind == "native") {
        val signalLine =
            exit.trace
                ?.lineSequence()
                ?.firstOrNull { it.startsWith("Signal: ") }
                ?.removePrefix("Signal: ")
                ?.trim()
                .orEmpty()
        if (signalLine.isNotEmpty()) return signalLine
    }
    if (exit.kind == "anr") return "App not responding"
    val desc = sanitizeDiagnosticText(exit.description.orEmpty(), 80)
    return desc.ifEmpty { defaultCrashTitle(exit.kind) }
}

private const val TRUNCATED_SUFFIX = "\n[truncated]\n"

internal fun truncateUtf8(text: String, maxBytes: Int): String {
    if (maxBytes <= 0) return ""
    if (text.length * 3L <= maxBytes) return text
    val bytes = text.toByteArray(Charsets.UTF_8)
    if (bytes.size <= maxBytes) return text
    val suffixBytes = TRUNCATED_SUFFIX.length
    val bodyBudget = if (maxBytes > suffixBytes) maxBytes - suffixBytes else maxBytes
    var end = bodyBudget
    // Walk back past UTF-8 continuation bytes so truncation never splits a multi-byte code point.
    while (end > 0 && (bytes[end].toInt() and 0xC0) == 0x80) end--
    val prefix = String(bytes, 0, end, Charsets.UTF_8)
    return if (maxBytes > suffixBytes) prefix + TRUNCATED_SUFFIX else prefix
}

/**
 * Formats a compact, PII-free state summary (at most [MAX_PROCESS_STATE_SUMMARY_BYTES] UTF-8 bytes)
 * stored via `ActivityManager.setProcessStateSummary` on API 30+.
 */
fun formatProcessStateSummary(
    versionCode: Long,
    foreground: Boolean,
    phase: String,
    tileCount: Int,
    lastBreadcrumbCode: Int,
): ByteArray {
    val cleanPhase = sanitizeDiagnosticText(phase, 24).ifEmpty { "unknown" }
    val summary =
        "v=$versionCode fg=${if (foreground) 1 else 0} p=$cleanPhase " +
            "t=${tileCount.coerceAtLeast(0)} b=$lastBreadcrumbCode"
    val bytes = summary.toByteArray(Charsets.UTF_8)
    return if (bytes.size <= MAX_PROCESS_STATE_SUMMARY_BYTES) bytes
    else bytes.copyOf(MAX_PROCESS_STATE_SUMMARY_BYTES)
}

/** Updates Android's process state summary on API 30+ (no-op on older API levels). */
@SuppressLint("NewApi")
fun updateProcessStateSummary(
    context: Context,
    summary: ByteArray,
    sdkInt: Int = Build.VERSION.SDK_INT,
) {
    if (sdkInt < 30) return
    val bounded =
        if (summary.size <= MAX_PROCESS_STATE_SUMMARY_BYTES) summary
        else summary.copyOf(MAX_PROCESS_STATE_SUMMARY_BYTES)
    runCatching {
        context.getSystemService(ActivityManager::class.java)?.setProcessStateSummary(bounded)
    }
}

private val uncaughtHandlerInstalled = AtomicBoolean(false)

/**
 * Installs a once-initialized, re-entrancy-guarded chaining `Thread.UncaughtExceptionHandler` that
 * writes a bounded crash file and immediately chains to the previous handler.
 */
fun installUncaughtExceptionHandler(
    context: Context,
    store: CrashStore,
    ring: DiagnosticRing,
    pid: Int = android.os.Process.myPid(),
) {
    if (!uncaughtHandlerInstalled.compareAndSet(false, true)) return
    val (versionName, versionCode) = readPackageVersion(context)
    val sdkInt = Build.VERSION.SDK_INT
    val abis = supportedDiagnosticAbis()
    val previous = Thread.getDefaultUncaughtExceptionHandler()
    Thread.setDefaultUncaughtExceptionHandler(
        chainingUncaughtHandler(
            previous = previous,
            store = store,
            ring = ring,
            versionName = versionName,
            versionCode = versionCode,
            sdkInt = sdkInt,
            abis = abis,
            pid = pid,
        ),
    )
}

internal fun chainingUncaughtHandler(
    previous: Thread.UncaughtExceptionHandler?,
    store: CrashStore,
    ring: DiagnosticRing,
    versionName: String,
    versionCode: Long,
    sdkInt: Int,
    abis: List<String>,
    pid: Int,
): Thread.UncaughtExceptionHandler {
    val inHandler = ThreadLocal.withInitial { false }
    return Thread.UncaughtExceptionHandler { thread, throwable ->
        if (inHandler.get() == true) return@UncaughtExceptionHandler
        inHandler.set(true)
        try {
            try {
                store.recordJvmCrash(
                    threadName = thread.name,
                    throwable = throwable,
                    versionName = versionName,
                    versionCode = versionCode,
                    sdkInt = sdkInt,
                    abis = abis,
                    breadcrumbs = ring.formatSnapshot(CRASH_BREADCRUMB_TAIL),
                    pid = pid,
                )
            } catch (_: Throwable) {
                // Never interfere with the default handler or mask the original crash.
            }
            previous?.uncaughtException(thread, throwable)
        } finally {
            inHandler.set(false)
        }
    }
}

/**
 * Scans historical `ApplicationExitInfo` entries newer than [store]'s watermark on API 30+ and
 * persists sanitized `REASON_CRASH`, `REASON_CRASH_NATIVE` (via [parseTombstone] on API 31+), and
 * `REASON_ANR` records at or after [lastUpdateTimeMs] into [store]. Pre-upgrade exits still advance
 * the scan watermark so they are never rescanned. Must run off the main thread.
 */
@SuppressLint("NewApi")
fun captureHistoricalCrashes(
    context: Context,
    store: CrashStore,
    sdkInt: Int = Build.VERSION.SDK_INT,
    lastUpdateTimeMs: Long = readPackageLastUpdateTime(context),
): Boolean {
    if (sdkInt < 30) return false
    val watermark = store.readExitWatermark()
    val exits = runCatching {
        context
            .getSystemService(ActivityManager::class.java)
            ?.getHistoricalProcessExitReasons(context.packageName, 0, MAX_EXITS)
    }
        .getOrNull()
        .orEmpty()
    val newer = exits.filter { it.timestamp > watermark }.sortedBy { it.timestamp }
    if (newer.isEmpty()) return false

    val (versionName, versionCode) = readPackageVersion(context)
    val abis = supportedDiagnosticAbis()
    var capturedAny = false
    var maxTimestamp = watermark
    for (exit in newer) {
        if (exit.timestamp > maxTimestamp) maxTimestamp = exit.timestamp
        if (exit.timestamp < lastUpdateTimeMs) continue
        val kind =
            when (exit.reason) {
                ApplicationExitInfo.REASON_CRASH -> "crash"
                ApplicationExitInfo.REASON_CRASH_NATIVE -> "native"
                ApplicationExitInfo.REASON_ANR -> "anr"
                else -> continue
            }
        val stateSummary =
            exit.processStateSummary?.let { bytes ->
                sanitizeDiagnosticText(
                    String(bytes, Charsets.UTF_8),
                    MAX_PROCESS_STATE_SUMMARY_BYTES,
                )
            }
        val trace = runCatching {
            when {
                exit.reason == ApplicationExitInfo.REASON_CRASH_NATIVE && sdkInt >= 31 ->
                    exit.traceInputStream?.use { stream ->
                        parseTombstone(stream)?.let(::formatTombstone)
                    }
                exit.reason == ApplicationExitInfo.REASON_ANR ||
                    exit.reason == ApplicationExitInfo.REASON_CRASH ->
                    exit.traceInputStream?.use { readSanitizedTextTrace(it) }
                else -> null
            }
        }
            .getOrNull()
        val record =
            CrashExitRecord(
                timestampMs = exit.timestamp,
                pid = exit.pid,
                kind = kind,
                status = exit.status,
                importance = exit.importance,
                description = exit.description,
                processStateSummary = stateSummary,
                trace = trace,
            )
        if (store.recordExitCrash(record, versionName, versionCode, sdkInt, abis)) {
            capturedAny = true
        }
    }
    store.writeExitWatermark(maxTimestamp)
    return capturedAny
}

internal fun readSanitizedTextTrace(
    input: InputStream,
    maxBytes: Int = MAX_TEXT_TRACE_BYTES,
): String? {
    if (maxBytes <= 0) return null
    val buffer = ByteArray(4 * 1024)
    val out = java.io.ByteArrayOutputStream(minOf(maxBytes, 8 * 1024))
    var remaining = maxBytes
    var truncated = false
    while (remaining > 0) {
        val read = input.read(buffer, 0, minOf(buffer.size, remaining))
        if (read <= 0) break
        out.write(buffer, 0, read)
        remaining -= read
    }
    if (remaining == 0 && input.read() != -1) truncated = true
    if (out.size() == 0) return null
    val raw = String(out.toByteArray(), Charsets.UTF_8)
    val sanitized =
        raw.lineSequence()
            .map { line -> sanitizeDiagnosticText(line, 200) }
            .joinToString("\n")
            .trim()
    if (sanitized.isEmpty()) return null
    return if (truncated) "$sanitized\n[truncated]" else sanitized
}
