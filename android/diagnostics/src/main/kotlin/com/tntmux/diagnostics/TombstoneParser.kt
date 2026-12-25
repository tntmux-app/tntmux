package com.tntmux.diagnostics

import java.io.BufferedInputStream
import java.io.InputStream
import java.util.Locale

/** Maximum total bytes streamed from an `ApplicationExitInfo` native tombstone. */
const val MAX_TOMBSTONE_BYTES = 4 * 1024 * 1024
private const val MAX_TOMBSTONE_FRAMES = 64
private const val MAX_TOMBSTONE_CAUSES = 8
private const val MAX_DEFERRED_THREADS = 64
private const val MAX_PROTO_STRING_BYTES = 2048

// Wire types from Protocol Buffers encoding.
private const val WIRE_VARINT = 0
private const val WIRE_64BIT = 1
private const val WIRE_LENGTH_DELIMITED = 2
private const val WIRE_32BIT = 5

private fun wireTag(fieldNumber: Int, wireType: Int): Int = (fieldNumber shl 3) or wireType

// AOSP system/core/debuggerd/proto/tombstone.proto wire tags.
private val TAG_TOMBSTONE_ARCH = wireTag(1, WIRE_VARINT)
private val TAG_TOMBSTONE_TID = wireTag(6, WIRE_VARINT)
private val TAG_TOMBSTONE_SIGNAL_INFO = wireTag(10, WIRE_LENGTH_DELIMITED)
private val TAG_TOMBSTONE_CAUSES = wireTag(15, WIRE_LENGTH_DELIMITED)
private val TAG_TOMBSTONE_THREADS = wireTag(16, WIRE_LENGTH_DELIMITED)

private val TAG_SIGNAL_NUMBER = wireTag(1, WIRE_VARINT)
private val TAG_SIGNAL_NAME = wireTag(2, WIRE_LENGTH_DELIMITED)
private val TAG_SIGNAL_CODE = wireTag(3, WIRE_VARINT)
private val TAG_SIGNAL_CODE_NAME = wireTag(4, WIRE_LENGTH_DELIMITED)

private val TAG_CAUSE_HUMAN_READABLE = wireTag(1, WIRE_LENGTH_DELIMITED)

private val TAG_MAP_ENTRY_KEY = wireTag(1, WIRE_VARINT)
private val TAG_MAP_ENTRY_VALUE = wireTag(2, WIRE_LENGTH_DELIMITED)

private val TAG_THREAD_NAME = wireTag(2, WIRE_LENGTH_DELIMITED)
private val TAG_THREAD_CURRENT_BACKTRACE = wireTag(4, WIRE_LENGTH_DELIMITED)

private val TAG_FRAME_REL_PC = wireTag(1, WIRE_VARINT)
private val TAG_FRAME_FUNCTION_NAME = wireTag(4, WIRE_LENGTH_DELIMITED)
private val TAG_FRAME_FUNCTION_OFFSET = wireTag(5, WIRE_VARINT)
private val TAG_FRAME_FILE_NAME = wireTag(6, WIRE_LENGTH_DELIMITED)
private val TAG_FRAME_BUILD_ID = wireTag(8, WIRE_LENGTH_DELIMITED)

private val PRIVATE_PATH_PREFIXES =
    listOf("/data/app/", "/data/user/", "/data/user_de/", "/data/data/", "/mnt/expand/")

/** One backtrace frame extracted from a native crash tombstone. */
class NativeBacktraceFrame(
    val relPc: Long,
    val fileName: String,
    val buildId: String,
    val functionName: String,
    val functionOffset: Long,
)

/**
 * Sanitized summary extracted from an Android API 31+ protobuf tombstone. Strictly discards
 * registers, raw stack memory dumps, open file descriptors, and log buffers.
 */
class ParsedTombstone(
    val abi: String,
    val signal: String,
    val causes: List<String>,
    val threadName: String,
    val frames: List<NativeBacktraceFrame>,
)

/**
 * Streams an AOSP `Tombstone` protobuf (capped at [maxBytes] total bytes read), extracting only
 * `arch`, `signal_info`, `causes`, and the crashing thread's `current_backtrace`. Large sensitive
 * sections (`registers`, `memory_dump`, `memory_mappings`, `log_buffers`, `open_fds`, and
 * non-crashing threads) are skipped directly on the stream without buffering them on the heap.
 * Returns null if the stream carries no recognizable crash summary.
 */
fun parseTombstone(input: InputStream, maxBytes: Int = MAX_TOMBSTONE_BYTES): ParsedTombstone? {
    if (maxBytes <= 0) return null
    val reader = ProtoStream(BufferedInputStream(input, 8 * 1024), maxBytes)

    var abi = ""
    var crashingTid = 0L
    var signal = ""
    val causes = mutableListOf<String>()
    var crashingThread: Pair<String, List<NativeBacktraceFrame>>? = null
    // Only used if a non-AOSP serializer emits `threads` before `tid`.
    var deferredThreads: HashMap<Long, Pair<String, List<NativeBacktraceFrame>>>? = null

    while (reader.hasMore()) {
        when (val tag = reader.readTag()) {
            0 -> break
            TAG_TOMBSTONE_ARCH -> abi = architectureName(reader.readVarint().toInt())
            TAG_TOMBSTONE_TID -> {
                crashingTid = reader.readVarint()
                if (crashingTid > 0L && crashingThread == null) {
                    crashingThread = deferredThreads?.remove(crashingTid)
                    deferredThreads = null
                }
            }
            TAG_TOMBSTONE_SIGNAL_INFO -> {
                val limit = reader.enterSubmessage()
                if (limit >= 0) {
                    signal = parseSignal(reader, limit)
                    reader.leaveSubmessage(limit)
                }
            }
            TAG_TOMBSTONE_CAUSES -> {
                val limit = reader.enterSubmessage()
                if (limit >= 0) {
                    if (causes.size < MAX_TOMBSTONE_CAUSES) {
                        parseCause(reader, limit)?.let(causes::add)
                    }
                    reader.leaveSubmessage(limit)
                }
            }
            TAG_TOMBSTONE_THREADS -> {
                val limit = reader.enterSubmessage()
                if (limit >= 0) {
                    if (crashingThread == null) {
                        val parsed = parseThreadMapEntry(reader, limit, crashingTid)
                        if (parsed != null) {
                            val (tid, threadInfo) = parsed
                            if (crashingTid > 0L) {
                                crashingThread = threadInfo
                            } else {
                                val map =
                                    deferredThreads
                                        ?: HashMap<Long, Pair<String, List<NativeBacktraceFrame>>>()
                                            .also { deferredThreads = it }
                                if (map.size < MAX_DEFERRED_THREADS) map[tid] = threadInfo
                            }
                        }
                    }
                    reader.leaveSubmessage(limit)
                }
            }
            else -> reader.skip(tag)
        }
    }

    // Never report an arbitrary non-crashing thread when `Tombstone.tid` is missing or <= 0.
    val matchedThread = if (crashingTid > 0L) crashingThread else null
    val threadName = matchedThread?.first.orEmpty()
    val frames = matchedThread?.second.orEmpty()

    if (signal.isEmpty() && causes.isEmpty() && frames.isEmpty()) return null
    return ParsedTombstone(
        abi = abi.ifEmpty { "unknown" },
        signal = signal,
        causes = causes,
        threadName = threadName,
        frames = frames,
    )
}

/** Formats [tombstone] in a compact form compatible with `ndk-stack` and `llvm-symbolizer`. */
fun formatTombstone(tombstone: ParsedTombstone): String = buildString {
    appendLine("ABI: ${tombstone.abi}")
    if (tombstone.signal.isNotEmpty()) appendLine("Signal: ${tombstone.signal}")
    tombstone.causes.forEach { appendLine("Cause: $it") }
    if (tombstone.threadName.isNotEmpty()) appendLine("Thread: ${tombstone.threadName}")
    if (tombstone.frames.isNotEmpty()) {
        appendLine("Backtrace:")
        tombstone.frames.forEachIndexed { index, frame ->
            append(String.format(Locale.ROOT, "  #%02d pc %016x", index, frame.relPc))
            if (frame.fileName.isNotEmpty()) append(' ').append(frame.fileName)
            if (frame.functionName.isNotEmpty()) {
                append(" (").append(frame.functionName)
                if (frame.functionOffset > 0L) append('+').append(frame.functionOffset)
                append(')')
            }
            if (frame.buildId.isNotEmpty()) append(" (BuildId: ").append(frame.buildId).append(')')
            appendLine()
        }
    }
}

private fun parseSignal(reader: ProtoStream, limit: Int): String {
    var number = 0
    var name = ""
    var code = 0
    var codeName = ""
    while (reader.hasMore(limit)) {
        when (val tag = reader.readTag(limit)) {
            0 -> break
            TAG_SIGNAL_NUMBER -> number = reader.readVarint(limit).toInt()
            TAG_SIGNAL_NAME -> name = sanitizeDiagnosticText(reader.readString(limit), 32)
            TAG_SIGNAL_CODE -> code = reader.readVarint(limit).toInt()
            TAG_SIGNAL_CODE_NAME -> codeName = sanitizeDiagnosticText(reader.readString(limit), 32)
            else -> reader.skip(tag, limit)
        }
    }
    if (name.isEmpty() && number == 0) return ""
    return buildString {
        if (name.isNotEmpty()) append(name) else append("SIG$number")
        if (number != 0) append(" (").append(number).append(')')
        if (codeName.isNotEmpty()) {
            append(' ').append(codeName)
            if (code != 0) append(" (").append(code).append(')')
        } else if (code != 0) {
            append(" code=").append(code)
        }
    }
}

private fun parseCause(reader: ProtoStream, limit: Int): String? {
    while (reader.hasMore(limit)) {
        val tag = reader.readTag(limit)
        if (tag == 0) break
        if (tag == TAG_CAUSE_HUMAN_READABLE) {
            val clean = sanitizeDiagnosticText(reader.readString(limit), 160)
            if (clean.isNotEmpty()) return clean
        } else {
            reader.skip(tag, limit)
        }
    }
    return null
}

private fun parseThreadMapEntry(
    reader: ProtoStream,
    limit: Int,
    crashingTid: Long,
): Pair<Long, Pair<String, List<NativeBacktraceFrame>>>? {
    var key = 0L
    var keySeen = false
    var threadInfo: Pair<String, List<NativeBacktraceFrame>>? = null
    while (reader.hasMore(limit)) {
        when (val tag = reader.readTag(limit)) {
            0 -> break
            TAG_MAP_ENTRY_KEY -> {
                key = reader.readVarint(limit)
                keySeen = true
                // AOSP emits map key before value: bail out immediately for non-crashing threads.
                if (crashingTid > 0L && key != crashingTid) return null
            }
            TAG_MAP_ENTRY_VALUE -> {
                val threadLimit = reader.enterSubmessage(limit)
                if (threadLimit >= 0) {
                    if (crashingTid <= 0L || !keySeen || key == crashingTid) {
                        threadInfo = parseThread(reader, threadLimit)
                    }
                    reader.leaveSubmessage(threadLimit)
                }
            }
            else -> reader.skip(tag, limit)
        }
    }
    val info = threadInfo ?: return null
    if (crashingTid > 0L && key != crashingTid) return null
    return key to info
}

private fun parseThread(
    reader: ProtoStream,
    limit: Int,
): Pair<String, List<NativeBacktraceFrame>> {
    var name = ""
    val frames = mutableListOf<NativeBacktraceFrame>()
    while (reader.hasMore(limit)) {
        when (val tag = reader.readTag(limit)) {
            0 -> break
            TAG_THREAD_NAME -> name = sanitizeDiagnosticText(reader.readString(limit), 40)
            TAG_THREAD_CURRENT_BACKTRACE -> {
                val frameLimit = reader.enterSubmessage(limit)
                if (frameLimit >= 0) {
                    if (frames.size < MAX_TOMBSTONE_FRAMES) {
                        frames.add(parseBacktraceFrame(reader, frameLimit))
                    }
                    reader.leaveSubmessage(frameLimit)
                }
            }
            else -> reader.skip(tag, limit)
        }
    }
    return name to frames
}

private fun parseBacktraceFrame(reader: ProtoStream, limit: Int): NativeBacktraceFrame {
    var relPc = 0L
    var fileName = ""
    var buildId = ""
    var functionName = ""
    var functionOffset = 0L
    while (reader.hasMore(limit)) {
        when (val tag = reader.readTag(limit)) {
            0 -> break
            TAG_FRAME_REL_PC -> relPc = reader.readVarint(limit)
            TAG_FRAME_FUNCTION_NAME ->
                functionName = sanitizeDiagnosticText(reader.readString(limit), 120)
            TAG_FRAME_FUNCTION_OFFSET -> functionOffset = reader.readVarint(limit)
            TAG_FRAME_FILE_NAME -> fileName = sanitizeLibraryPath(reader.readString(limit))
            TAG_FRAME_BUILD_ID -> buildId = sanitizeDiagnosticText(reader.readString(limit), 64)
            else -> reader.skip(tag, limit)
        }
    }
    return NativeBacktraceFrame(
        relPc = relPc,
        fileName = fileName,
        buildId = buildId,
        functionName = functionName,
        functionOffset = functionOffset,
    )
}

/**
 * Strips install-specific random hashes under private Android app paths before bounding length.
 * Preserves system library paths and shared library basenames for symbolication.
 */
internal fun sanitizeLibraryPath(raw: String): String {
    val normalized = sanitizeDiagnosticText(raw, MAX_PROTO_STRING_BYTES)
    if (normalized.isEmpty()) return ""
    val stripped =
        if (PRIVATE_PATH_PREFIXES.any { normalized.startsWith(it) }) {
            val libIndex = normalized.indexOf("/lib/")
            if (libIndex >= 0) {
                normalized.substring(libIndex + 1)
            } else {
                val slash = normalized.lastIndexOf('/')
                if (slash >= 0) normalized.substring(slash + 1) else normalized
            }
        } else {
            normalized
        }
    return sanitizeDiagnosticText(stripped, 160)
}

private fun architectureName(value: Int): String =
    when (value) {
        0 -> "arm32"
        1 -> "arm64"
        2 -> "x86"
        3 -> "x86_64"
        4 -> "riscv64"
        else -> "arch-$value"
    }

/**
 * Bounded streaming Protocol Buffers wire reader that skips large submessages directly on the
 * underlying [InputStream] without allocating them on the heap.
 */
private class ProtoStream(
    private val input: InputStream,
    private val maxBytes: Int,
) {
    private var pos = 0
    private var failed = false
    private var eof = false
    private val discardBuffer = ByteArray(4 * 1024)

    fun hasMore(limit: Int = maxBytes): Boolean = !failed && !eof && pos < limit

    fun readTag(limit: Int = maxBytes): Int {
        val raw = readVarint(limit, allowEofAtStart = true)
        if (failed || eof) return 0
        if (raw <= 0L || raw > 0xffff_ffffL || (raw ushr 3) == 0L) {
            failed = true
            return 0
        }
        return raw.toInt()
    }

    fun readVarint(limit: Int = maxBytes, allowEofAtStart: Boolean = false): Long {
        var result = 0L
        var shift = 0
        var started = false
        while (shift < 64 && pos < limit) {
            val next = input.read()
            if (next < 0) {
                if (!started && allowEofAtStart) eof = true else failed = true
                return 0L
            }
            started = true
            pos++
            result = result or ((next and 0x7f).toLong() shl shift)
            if (next and 0x80 == 0) return result
            shift += 7
        }
        failed = true
        return 0L
    }

    private fun readBoundedLength(limit: Int): Int {
        val length = readVarint(limit)
        if (failed || length < 0L || length > (limit - pos)) {
            failed = true
            return -1
        }
        return length.toInt()
    }

    fun enterSubmessage(parentLimit: Int = maxBytes): Int {
        val length = readBoundedLength(parentLimit)
        return if (length < 0) -1 else pos + length
    }

    fun leaveSubmessage(limit: Int) {
        if (!failed && pos < limit) skipExact(limit - pos)
    }

    fun readString(limit: Int): String {
        val total = readBoundedLength(limit)
        if (total < 0) return ""
        val keep = total.coerceAtMost(MAX_PROTO_STRING_BYTES)
        val bytes = ByteArray(keep)
        var offset = 0
        while (offset < keep) {
            val read = input.read(bytes, offset, keep - offset)
            if (read <= 0) {
                failed = true
                return ""
            }
            offset += read
            pos += read
        }
        if (total > keep) skipExact(total - keep)
        return String(bytes, Charsets.UTF_8)
    }

    fun skip(tag: Int, limit: Int = maxBytes) {
        when (tag and 0x7) {
            WIRE_VARINT -> readVarint(limit)
            WIRE_64BIT -> skipBounded(8, limit)
            WIRE_LENGTH_DELIMITED -> {
                val length = readBoundedLength(limit)
                if (length > 0) skipExact(length)
            }
            WIRE_32BIT -> skipBounded(4, limit)
            else -> failed = true
        }
    }

    private fun skipBounded(count: Int, limit: Int) {
        if (count > limit - pos) {
            failed = true
        } else {
            skipExact(count)
        }
    }

    private fun skipExact(count: Int) {
        var remaining = count
        while (remaining > 0) {
            val read = input.read(discardBuffer, 0, minOf(discardBuffer.size, remaining))
            if (read <= 0) {
                failed = true
                return
            }
            remaining -= read
            pos += read
        }
    }
}
