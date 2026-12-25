package com.tntmux.diagnostics

import com.tntmux.core.workspace.PasteRequestResult
import com.tntmux.core.workspace.ReseedReason
import com.tntmux.ffi.CloseReason
import com.tntmux.terminal.termlib.SOFT_KEYBOARD_HIDE
import com.tntmux.terminal.termlib.SOFT_KEYBOARD_SHOW
import com.tntmux.terminal.termlib.SOFT_KEYBOARD_TEARDOWN
import com.tntmux.terminal.termlib.TerminalBreadcrumb
import java.security.SecureRandom
import java.util.Locale
import java.util.function.LongSupplier

/** Fixed-size breadcrumb capacity (~12 KiB of primitive arrays). */
const val DIAGNOSTIC_RING_CAPACITY = 512

/** Fixed, PII-free state-transition breadcrumb codes recorded by [DiagnosticRing]. */
enum class BreadcrumbCode(val label: String) {
    ACTIVITY_START("activity.start"),
    ACTIVITY_STOP("activity.stop"),
    DESKTOP_SHOWN("desktop.shown"),
    SERVICE_START("service.start"),
    SERVICE_RESTORE_START("service.restore_start"),
    SERVICE_RESTORE_END("service.restore_end"),
    SERVICE_STOP_IDLE("service.stop_idle"),
    WORKSPACE_FOREGROUND("workspace.foreground"),
    WORKSPACE_BACKGROUND("workspace.background"),
    WORKSPACE_EXIT("workspace.exit"),
    NETWORK_CHANGE("network.change"),
    RECOVERY_ATTEMPT("recovery.attempt"),
    RECOVERY_RESULT("recovery.result"),
    TILE_OPEN("tile.open"),
    TILE_CLOSE("tile.close"),
    TILE_VISIBILITY("tile.visibility"),
    TILE_PRESENTATION("tile.presentation"),
    TILE_LIVE("tile.live"),
    TILE_RESEED("tile.reseed"),
    TILE_DISCONNECTED("tile.disconnected"),
    IME_VISIBLE("ime.visible"),
    IME_SUGGESTIONS("ime.suggestions"),
    IME_END_COMPOSITION("ime.end_composition"),
    IME_EDITOR_MODE("ime.editor_mode"),
    IME_SOFT_KEYBOARD("ime.soft_keyboard"),
    WINDOW_FOCUS("window.focus"),
    SURFACE_CREATED("gl.surface_created"),
    SURFACE_DESTROYED("gl.surface_destroyed"),
    PRESENTATION_SUSPENDED("gl.presentation_suspended"),
    PRESENTATION_RESUMED("gl.presentation_resumed"),
    SELECTION_START("selection.start"),
    SELECTION_CLEAR("selection.clear"),
    SELECTION_COPY("selection.copy"),
    SELECTION_PASTE("selection.paste"),
    SELECTION_SHARE("selection.share"),
}

/** Atomic snapshot of formatted breadcrumb lines and total entries overwritten since start. */
class BreadcrumbSnapshot(
    val lines: List<String>,
    val dropped: Long,
)

private fun formatBreadcrumb(
    elapsedMs: Long,
    code: BreadcrumbCode,
    arg0: Int,
    arg1: Int,
    entityHash: Int,
): String = buildString {
    val seconds = elapsedMs / 1_000L
    val millis = (elapsedMs % 1_000L).coerceAtLeast(0L)
    append('+')
    append(seconds)
    append('.')
    if (millis < 100L) append('0')
    if (millis < 10L) append('0')
    append(millis)
    append("s ")
    append(code.label)
    when (code) {
        BreadcrumbCode.ACTIVITY_STOP -> append(" config=").append(arg0)
        BreadcrumbCode.DESKTOP_SHOWN -> append(" shown=").append(arg0)
        BreadcrumbCode.SERVICE_START -> append(" cause=").append(serviceStartCauseName(arg0))
        BreadcrumbCode.SERVICE_RESTORE_END -> append(" restored=").append(arg0)
        BreadcrumbCode.WORKSPACE_BACKGROUND -> append(" open_tiles=").append(arg0)
        BreadcrumbCode.NETWORK_CHANGE ->
            append(" available=").append(arg0).append(" handover=").append(arg1)
        BreadcrumbCode.RECOVERY_ATTEMPT -> append(" attempt=").append(arg0)
        BreadcrumbCode.RECOVERY_RESULT ->
            append(" outcome=")
                .append(
                    when (arg0) {
                        RECOVERY_OUTCOME_LIVE -> "live"
                        RECOVERY_OUTCOME_RETRY -> "retry"
                        RECOVERY_OUTCOME_ATTENTION -> "attention"
                        else -> arg0.toString()
                    },
                )
        BreadcrumbCode.TILE_VISIBILITY ->
            append(" wanted=").append(arg0).append(" fg=").append(arg1)
        BreadcrumbCode.TILE_PRESENTATION ->
            append(" presenters=").append(arg0).append(" fg=").append(arg1)
        BreadcrumbCode.TILE_LIVE ->
            append(" suspended=").append(arg0).append(" reconnecting=").append(arg1)
        BreadcrumbCode.TILE_RESEED ->
            append(" reason=")
                .append(ReseedReason.entries.getOrNull(arg0)?.name?.lowercase() ?: arg0)
                .append(" bytes=")
                .append(lengthBucketLabel(arg1))
        BreadcrumbCode.TILE_DISCONNECTED ->
            append(" reason=")
                .append(CloseReason.entries.getOrNull(arg0)?.name?.lowercase() ?: arg0)
        BreadcrumbCode.IME_VISIBLE ->
            append(" visible=").append(arg0).append(" height=").append(arg1)
        BreadcrumbCode.IME_SUGGESTIONS -> append(" enabled=").append(arg0)
        BreadcrumbCode.IME_END_COMPOSITION -> append(" restart=").append(arg0)
        BreadcrumbCode.IME_EDITOR_MODE -> append(" full=").append(arg0)
        BreadcrumbCode.IME_SOFT_KEYBOARD ->
            append(" action=")
                .append(
                    when (arg0) {
                        SOFT_KEYBOARD_SHOW -> "show"
                        SOFT_KEYBOARD_HIDE -> "hide"
                        SOFT_KEYBOARD_TEARDOWN -> "teardown"
                        else -> arg0.toString()
                    },
                )
                .append(" dismissing=")
                .append(arg1)
        BreadcrumbCode.WINDOW_FOCUS ->
            append(" focused=").append(arg0).append(" pending_restart=").append(arg1)
        BreadcrumbCode.SURFACE_CREATED,
        BreadcrumbCode.SURFACE_DESTROYED -> append(" gen=").append(arg0)
        BreadcrumbCode.SELECTION_START -> append(" word=").append(arg0)
        BreadcrumbCode.SELECTION_COPY,
        BreadcrumbCode.SELECTION_SHARE -> append(" len=").append(lengthBucketLabel(arg0))
        BreadcrumbCode.SELECTION_PASTE ->
            append(" result=")
                .append(PasteRequestResult.entries.getOrNull(arg0)?.name?.lowercase() ?: arg0)
        BreadcrumbCode.ACTIVITY_START,
        BreadcrumbCode.SERVICE_RESTORE_START,
        BreadcrumbCode.SERVICE_STOP_IDLE,
        BreadcrumbCode.WORKSPACE_FOREGROUND,
        BreadcrumbCode.WORKSPACE_EXIT,
        BreadcrumbCode.TILE_OPEN,
        BreadcrumbCode.TILE_CLOSE,
        BreadcrumbCode.PRESENTATION_SUSPENDED,
        BreadcrumbCode.PRESENTATION_RESUMED,
        BreadcrumbCode.SELECTION_CLEAR -> Unit
    }
    if (entityHash != 0) {
        append(" e=")
        append(String.format(Locale.ROOT, "%08x", entityHash))
    }
}

/** Fixed outcome codes for [BreadcrumbCode.RECOVERY_RESULT]. */
const val RECOVERY_OUTCOME_LIVE = 0
const val RECOVERY_OUTCOME_RETRY = 1
const val RECOVERY_OUTCOME_ATTENTION = 2

/** Fixed service start cause ordinals matching `WorkspaceService.serviceStartCause`. */
private val SERVICE_START_CAUSES =
    listOf("start", "exit-action", "sticky-restart", "stale-start", "other")

internal fun serviceStartCauseCode(cause: String): Int =
    SERVICE_START_CAUSES.indexOf(cause).let { if (it >= 0) it else SERVICE_START_CAUSES.lastIndex }

private fun serviceStartCauseName(code: Int): String =
    SERVICE_START_CAUSES.getOrElse(code) { "other" }

/** Maps a non-negative byte or character length to a coarse bucket index (0..7). */
fun lengthBucket(length: Long): Int =
    when {
        length <= 0L -> 0
        length <= 15L -> 1
        length <= 63L -> 2
        length <= 255L -> 3
        length <= 1_023L -> 4
        length <= 4_095L -> 5
        length <= 65_535L -> 6
        else -> 7
    }

private fun lengthBucketLabel(bucket: Int): String =
    when (bucket) {
        0 -> "0"
        1 -> "1..15"
        2 -> "16..63"
        3 -> "64..255"
        4 -> "256..1023"
        5 -> "1024..4095"
        6 -> "4096..65535"
        else -> "65536+"
    }

internal fun TerminalBreadcrumb.toBreadcrumbCode(): BreadcrumbCode =
    when (this) {
        TerminalBreadcrumb.IME_VISIBLE -> BreadcrumbCode.IME_VISIBLE
        TerminalBreadcrumb.IME_SUGGESTIONS -> BreadcrumbCode.IME_SUGGESTIONS
        TerminalBreadcrumb.IME_END_COMPOSITION -> BreadcrumbCode.IME_END_COMPOSITION
        TerminalBreadcrumb.IME_EDITOR_MODE -> BreadcrumbCode.IME_EDITOR_MODE
        TerminalBreadcrumb.IME_SOFT_KEYBOARD -> BreadcrumbCode.IME_SOFT_KEYBOARD
        TerminalBreadcrumb.WINDOW_FOCUS -> BreadcrumbCode.WINDOW_FOCUS
        TerminalBreadcrumb.SURFACE_CREATED -> BreadcrumbCode.SURFACE_CREATED
        TerminalBreadcrumb.SURFACE_DESTROYED -> BreadcrumbCode.SURFACE_DESTROYED
        TerminalBreadcrumb.PRESENTATION_SUSPENDED -> BreadcrumbCode.PRESENTATION_SUSPENDED
        TerminalBreadcrumb.PRESENTATION_RESUMED -> BreadcrumbCode.PRESENTATION_RESUMED
        TerminalBreadcrumb.SELECTION_START -> BreadcrumbCode.SELECTION_START
        TerminalBreadcrumb.SELECTION_CLEAR -> BreadcrumbCode.SELECTION_CLEAR
        TerminalBreadcrumb.SELECTION_COPY -> BreadcrumbCode.SELECTION_COPY
        TerminalBreadcrumb.SELECTION_PASTE -> BreadcrumbCode.SELECTION_PASTE
        TerminalBreadcrumb.SELECTION_SHARE -> BreadcrumbCode.SELECTION_SHARE
    }

/**
 * Fixed-size, zero-allocation ring buffer of state-transition breadcrumbs backed by parallel
 * primitive arrays. Entity IDs are mixed with a per-process random salt into a 32-bit non-zero hash
 * so raw host or tile identifiers are never stored. String formatting runs lazily only when
 * exporting a report or crash snapshot.
 */
class DiagnosticRing(
    private val capacity: Int = DIAGNOSTIC_RING_CAPACITY,
    private val elapsedMs: LongSupplier,
    private val salt: Int = randomSalt(),
) {
    init {
        require(capacity > 0) { "capacity must be positive" }
    }

    private val timestamps = LongArray(capacity)
    private val codes = IntArray(capacity)
    private val arg0s = IntArray(capacity)
    private val arg1s = IntArray(capacity)
    private val entities = IntArray(capacity)
    private var head = 0
    private var count = 0
    private var dropped = 0L
    @Volatile private var lastRecordedCode = -1

    /** Returns the ordinal of the most recently recorded breadcrumb, or `-1` if none. */
    fun lastCode(): Int = lastRecordedCode

    /** Records one state-transition breadcrumb with zero per-call object allocation. */
    fun record(
        code: BreadcrumbCode,
        arg0: Int = 0,
        arg1: Int = 0,
        entityId: String? = null,
    ) {
        val hash = if (entityId == null) 0 else saltedHash(entityId, salt)
        recordHashed(code, arg0, arg1, hash)
    }

    @Synchronized
    private fun recordHashed(
        code: BreadcrumbCode,
        arg0: Int,
        arg1: Int,
        entityHash: Int,
    ) {
        val now = elapsedMs.asLong.coerceAtLeast(0L)
        val slot = head
        timestamps[slot] = now
        codes[slot] = code.ordinal
        arg0s[slot] = arg0
        arg1s[slot] = arg1
        entities[slot] = entityHash
        lastRecordedCode = code.ordinal
        head = (slot + 1) % capacity
        if (count < capacity) {
            count++
        } else {
            dropped++
        }
    }

    /**
     * Atomically captures up to [limit] most recent formatted breadcrumbs in chronological order
     * together with the count of entries overwritten since start.
     */
    @Synchronized
    fun formatSnapshot(limit: Int = capacity): BreadcrumbSnapshot {
        val take = count.coerceAtMost(limit.coerceAtLeast(0))
        if (take == 0) return BreadcrumbSnapshot(emptyList(), dropped)
        val lines = ArrayList<String>(take)
        val start = (head - take + capacity) % capacity
        for (i in 0 until take) {
            val slot = (start + i) % capacity
            lines.add(
                formatBreadcrumb(
                    elapsedMs = timestamps[slot],
                    code = BreadcrumbCode.entries[codes[slot]],
                    arg0 = arg0s[slot],
                    arg1 = arg1s[slot],
                    entityHash = entities[slot],
                ),
            )
        }
        return BreadcrumbSnapshot(lines, dropped)
    }

    companion object {
        private const val FNV_OFFSET = -0x7ee3623b // 0x811c9dc5
        private const val FNV_PRIME = 0x01000193

        private fun randomSalt(): Int {
            val bytes = ByteArray(4)
            SecureRandom().nextBytes(bytes)
            return ((bytes[0].toInt() and 0xff) shl 24) or
                ((bytes[1].toInt() and 0xff) shl 16) or
                ((bytes[2].toInt() and 0xff) shl 8) or
                (bytes[3].toInt() and 0xff)
        }

        /** Computes a non-zero 32-bit salted FNV-1a hash of [value] without allocating. */
        private fun saltedHash(value: String, salt: Int): Int {
            var h = FNV_OFFSET xor salt
            for (i in value.indices) {
                h = h xor value[i].code
                h *= FNV_PRIME
            }
            return if (h == 0) 1 else h
        }
    }
}
