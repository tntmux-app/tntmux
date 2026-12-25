package com.tntmux.core.workspace

import com.tntmux.core.input.BracketedPasteModeTracker
import com.tntmux.core.input.ExtraKey
import com.tntmux.core.input.ModifierLatch
import com.tntmux.core.input.MouseScrollState
import com.tntmux.core.input.TerminalModifier
import com.tntmux.core.input.TmuxPassthrough
import com.tntmux.ffi.CursorState
import com.tntmux.ffi.CursorStyle
import com.tntmux.ffi.PaneSnapshot
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import org.connectbot.terminal.ModifierManager
import org.connectbot.terminal.TerminalEmulator

interface TerminalEngine {
    val emulator: StateFlow<TerminalEmulator?>
    /** Live OSC 52 copies from the program; replayed output never re-emits one. */
    val remoteCopies: SharedFlow<String>
    val modifierManager: ModifierManager?
    /** Ctrl/Alt/Shift latches shared with the IME and hardware keyboard handler. */
    val modifierLatch: StateFlow<ModifierLatch>
    val useBracketedPaste: Boolean
    val mouseScrollState: MouseScrollState

    fun dispatchMouseInput(
        resource: TerminalEmulator,
        state: MouseScrollState,
        bytes: ByteArray,
        send: (ByteArray) -> Boolean,
    ): Boolean

    /** Build a complete baseline without publishing it to the renderer. */
    suspend fun prepare(pane: PaneSnapshot): TerminalBaseline

    /** Publish an owned prepared baseline. Returns false after engine closure. */
    fun publish(baseline: TerminalBaseline): Boolean

    /** Release an unconsumed prepared baseline; harmless if publication consumed it. */
    fun discard(baseline: TerminalBaseline)

    /** Explicitly retire the baseline on reset/failure, not presenter disposal. */
    fun clear()

    /**
     * Tells the engine that the desktop shows this emulator and sends it input. Host tests that
     * drive a [TerminalEngine] outside the desktop view must call this explicitly.
     */
    fun onEmulatorPresented(emulator: TerminalEmulator)

    /** Tells the engine that the desktop no longer shows this emulator or sends it input. */
    fun onEmulatorDismissed(emulator: TerminalEmulator)

    /** Release every current or retired native emulator. */
    fun close()

    /** Advance the only generation permitted to mutate the current emulator. */
    fun activateWriteGeneration(generation: Long)

    /**
     * Caps this engine's output at [fps] (a slowed tile, TileFrameRates), or lifts the cap. Main
     * thread.
     */
    fun setOutputLimit(fps: Int?)

    /** Commit only if [generation] is still active at the engine resource lock. */
    suspend fun writeIfGeneration(
        generation: Long,
        bytes: ByteArray,
    )

    fun toggleModifier(modifier: TerminalModifier, lock: Boolean)

    fun clearModifiers()

    fun dispatch(key: ExtraKey)
}

interface TerminalBaseline

/**
 * Engines for a tile's panes. A pane's grid is its tmux window's, so a view's size never reaches
 * tmux.
 */
fun interface TerminalEngineFactory {
    fun create(onKeyboardInput: (ByteArray) -> Unit): TerminalEngine
}

/** Same production replay algorithm, with only resource operations supplied. */
fun <T : Any> prepareTerminalBaseline(
    pane: PaneSnapshot,
    create: (rows: Int, columns: Int) -> T,
    write: (T, ByteArray) -> Unit,
    close: (T) -> Unit,
): TerminalOwnedBaseline<T> {
    // A snapshot is an atomic baseline, not a continuation: CSI 2J alone does not reset the
    // parser's modes, the terminal modes a program set, the alternate screen, the cursor, or the
    // scrollback.
    val replacement =
        create(pane.height.toInt().coerceAtLeast(1), pane.width.toInt().coerceAtLeast(1))
    val pasteMode =
        BracketedPasteModeTracker(
            pane.mouseMode.toTerminalMouseMode(),
            pane.bracketedPaste ?: true,
        )
    val passthrough = TmuxPassthrough()
    try {
        pane.seedRows.forEachIndexed { index, row ->
            write(replacement, row)
            pasteMode.accept(row)
            if (index != pane.seedRows.lastIndex) {
                val lineBreak = byteArrayOf('\r'.code.toByte(), '\n'.code.toByte())
                write(replacement, lineBreak)
                pasteMode.accept(lineBreak)
            }
        }
        // A capture has no cursor; later deltas continue from tmux's real one.
        pane.cursor?.let { write(replacement, cursorRestore(it, pane.width.toInt())) }
        if (pane.deltas.isNotEmpty()) {
            val deltas = passthrough.filter(pane.deltas)
            write(replacement, deltas)
            pasteMode.accept(deltas)
        }
        return TerminalOwnedBaseline(replacement, pasteMode, passthrough)
    } catch (error: Throwable) {
        close(replacement)
        throw error
    }
}

/**
 * Position, DECTCEM, DECSCUSR, and keypad modes a capture cannot carry, replayed before deltas.
 * tmux reports a pending wrap as x == width; it is restored at the last column, without the pending
 * wrap.
 */
internal fun cursorRestore(cursor: CursorState, width: Int): ByteArray = buildString {
    append("\u001b[${cursor.y.toInt() + 1};${minOf(cursor.x.toInt(), width - 1) + 1}H")
    if (!cursor.visible) append("\u001b[?25l")
    if (cursor.applicationCursor) append("\u001b[?1h")
    if (cursor.applicationKeypad) append("\u001b=")
    cursor.style?.let { style ->
        val decscusr =
            when (style) {
                CursorStyle.BLINKING_BLOCK -> 1
                CursorStyle.STEADY_BLOCK -> 2
                CursorStyle.BLINKING_UNDERLINE -> 3
                CursorStyle.STEADY_UNDERLINE -> 4
                CursorStyle.BLINKING_BAR -> 5
                CursorStyle.STEADY_BAR -> 6
            }
        append("\u001b[$decscusr q")
    }
}
    .encodeToByteArray()

/** Portable ownership logic; the native emulator remains the production resource. */
class TerminalOwnedBaseline<T : Any>(
    val resource: T,
    val pasteModeTracker: BracketedPasteModeTracker = BracketedPasteModeTracker(),
    // Where its deltas left tmux's passthrough, for the output after them.
    val passthrough: TmuxPassthrough = TmuxPassthrough(),
) : TerminalBaseline {
    val consumed = java.util.concurrent.atomic.AtomicBoolean(false)
}

class TerminalResourceOwner<T : Any>(private val closeResource: (T) -> Unit) {
    private val lock = Any()
    private val mutableResource = MutableStateFlow<T?>(null)
    val resource: StateFlow<T?> = mutableResource
    private val retired = mutableSetOf<T>()
    private var presented: T? = null
    private var closed = false
    private var activeWriteGeneration = Long.MIN_VALUE
    private var pasteModeTracker = BracketedPasteModeTracker()
    private var passthrough = TmuxPassthrough()

    val useBracketedPaste: Boolean
        get() = synchronized(lock) { pasteModeTracker.useBracketedPaste }

    val mouseScrollState: MouseScrollState
        get() =
            synchronized(lock) {
                MouseScrollState(
                    pasteModeTracker.mouseMode,
                    pasteModeTracker.mouseRevision,
                    activeWriteGeneration,
                )
            }

    fun dispatchMouse(
        resource: T,
        state: MouseScrollState,
        bytes: ByteArray,
        send: (ByteArray) -> Unit,
    ): Boolean =
        synchronized(lock) {
            if (
                closed ||
                    mutableResource.value !== resource ||
                    mouseScrollState != state ||
                    bytes.isEmpty()
            )
                false
            else {
                send(bytes)
                true
            }
        }

    fun publish(baseline: TerminalOwnedBaseline<T>): Boolean {
        check(baseline.consumed.compareAndSet(false, true)) {
            "terminal baseline was already consumed"
        }
        var toClose: T? = null
        val published =
            synchronized(lock) {
                if (closed) {
                    false
                } else {
                    val previous = mutableResource.value
                    if (previous != null) {
                        if (presented === previous) retired.add(previous) else toClose = previous
                    }
                    mutableResource.value = baseline.resource
                    pasteModeTracker = baseline.pasteModeTracker
                    passthrough = baseline.passthrough
                    true
                }
            }
        if (!published) closeResource(baseline.resource)
        toClose?.let(closeResource)
        return published
    }

    fun discard(baseline: TerminalOwnedBaseline<T>) {
        if (baseline.consumed.compareAndSet(false, true)) closeResource(baseline.resource)
    }

    fun clear() {
        var toClose: T? = null
        synchronized(lock) {
            val current = mutableResource.value
            mutableResource.value = null
            pasteModeTracker = BracketedPasteModeTracker()
            passthrough = TmuxPassthrough()
            if (current != null) {
                if (presented === current) retired.add(current) else toClose = current
            }
        }
        toClose?.let(closeResource)
    }

    fun presented(resource: T) {
        val toClose =
            synchronized(lock) {
                if (closed) return
                presented = resource
                retired.filter { it !== resource }.also(retired::removeAll)
            }
        toClose.forEach(closeResource)
    }

    fun dismissed(resource: T) {
        val shouldClose =
            synchronized(lock) {
                if (presented === resource) presented = null
                retired.remove(resource)
            }
        if (shouldClose) closeResource(resource)
    }

    fun close() {
        val toClose =
            synchronized(lock) {
                if (closed) return
                closed = true
                val adopted = presented
                buildSet {
                    mutableResource.value?.takeIf { it !== adopted }?.let(::add)
                    addAll(retired.filter { it !== adopted })
                }
                    .also {
                        retired.clear()
                        adopted?.let(retired::add)
                        mutableResource.value = null
                        pasteModeTracker = BracketedPasteModeTracker()
                        passthrough = TmuxPassthrough()
                    }
            }
        toClose.forEach(closeResource)
    }

    fun activateWriteGeneration(generation: Long) {
        synchronized(lock) { activeWriteGeneration = generation }
    }

    fun write(bytes: ByteArray, generation: Long, writer: (T, ByteArray) -> Unit) {
        if (bytes.isEmpty()) return
        synchronized(lock) {
            if (generation != activeWriteGeneration) return
            mutableResource.value?.let { current ->
                // What tmux's passthrough leaves for the pane: nothing, while a write is all
                // envelope.
                val shown = passthrough.filter(bytes)
                if (shown.isEmpty()) return
                writer(current, shown)
                pasteModeTracker.accept(shown)
            }
        }
    }

    fun withCurrent(action: (T) -> Unit) {
        synchronized(lock) { mutableResource.value?.let(action) }
    }
}

/** Extra-row latches; termlib applies them to the next IME or hardware key too. */
class LatchingModifierManager : ModifierManager {
    private val mutableLatch = MutableStateFlow(ModifierLatch())
    val latch: StateFlow<ModifierLatch> = mutableLatch

    fun toggle(modifier: TerminalModifier, lock: Boolean) =
        publish(latch.value.toggled(modifier, lock))

    fun clear() = publish(ModifierLatch())

    override fun isCtrlActive(): Boolean = latch.value.active(TerminalModifier.CTRL)

    override fun isAltActive(): Boolean = latch.value.active(TerminalModifier.ALT)

    override fun isShiftActive(): Boolean = latch.value.active(TerminalModifier.SHIFT)

    override fun clearTransients() = publish(latch.value.withoutOneShot())

    private fun publish(next: ModifierLatch) {
        mutableLatch.value = next
    }
}
