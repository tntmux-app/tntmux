package com.tntmux.terminal.engine

import android.os.Handler
import android.os.Looper
import com.tntmux.core.input.ExtraKey
import com.tntmux.core.input.ModifierLatch
import com.tntmux.core.input.MouseScrollState
import com.tntmux.core.input.TerminalModifier
import com.tntmux.core.workspace.LatchingModifierManager
import com.tntmux.core.workspace.TerminalBaseline
import com.tntmux.core.workspace.TerminalEngine
import com.tntmux.core.workspace.TerminalEngineFactory
import com.tntmux.core.workspace.TerminalOwnedBaseline
import com.tntmux.core.workspace.TerminalResourceOwner
import com.tntmux.core.workspace.prepareTerminalBaseline
import com.tntmux.ffi.PaneSnapshot
import com.tntmux.terminal.termlib.setOutputLimit
import com.tntmux.terminal.termlib.setPresentationActive
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import org.connectbot.terminal.ModifierManager
import org.connectbot.terminal.TerminalEmulator
import org.connectbot.terminal.TerminalEmulatorFactory

/** Remote (OSC 52) copies beyond this many characters are dropped: they would not fit a clip. */
const val REMOTE_COPY_CHARS = 256 * 1024

/** JNI/platform boundary; portable ownership and replay remain directly tested. */
object TermlibTerminalEngineFactory : TerminalEngineFactory {
    override fun create(onKeyboardInput: (ByteArray) -> Unit): TerminalEngine =
        TermlibTerminalEngine(onKeyboardInput)
}

private class TermlibTerminalEngine(
    private val onKeyboardInput: (ByteArray) -> Unit,
) : TerminalEngine {
    private val modifiers = LatchingModifierManager()
    override val modifierManager: ModifierManager = modifiers
    override val modifierLatch: StateFlow<ModifierLatch> = modifiers.latch
    private val owner = TerminalResourceOwner<TerminalEmulator>(TerminalEmulator::close)
    override val emulator: StateFlow<TerminalEmulator?> = owner.resource
    override val useBracketedPaste: Boolean
        get() = owner.useBracketedPaste

    override val mouseScrollState: MouseScrollState
        get() = owner.mouseScrollState

    override fun dispatchMouseInput(
        resource: TerminalEmulator,
        state: MouseScrollState,
        bytes: ByteArray,
        send: (ByteArray) -> Boolean,
    ): Boolean {
        var accepted = false
        owner.dispatchMouse(resource, state, bytes) { accepted = send(it) }
        return accepted
    }

    private val copies =
        MutableSharedFlow<String>(
            extraBufferCapacity = 1,
            onBufferOverflow = BufferOverflow.DROP_OLDEST,
        )
    override val remoteCopies: SharedFlow<String> = copies

    private fun newEmulator(rows: Int, columns: Int, replaying: AtomicBoolean): TerminalEmulator =
        TerminalEmulatorFactory.create(
                looper = Looper.getMainLooper(),
                initialRows = rows,
                initialCols = columns,
                onKeyboardInput = { onKeyboardInput(it.copyOf()) },
                onClipboardCopy = { text ->
                    if (!replaying.get() && text.length <= REMOTE_COPY_CHARS) copies.tryEmit(text)
                },
                // tmux is the pane's terminal and has answered its queries: the emulator's replies
                // would reach the program
                // after tmux's, as typed input.
                answerQueries = false,
            )
            .apply { setPresentationActive(false) }

    override suspend fun prepare(pane: PaneSnapshot): TerminalBaseline = buildBaseline(pane)

    private fun buildBaseline(pane: PaneSnapshot): TerminalOwnedBaseline<TerminalEmulator> {
        // A replayed copy is old output: never let it overwrite the clipboard again.
        val replaying = AtomicBoolean(true)
        val baseline =
            prepareTerminalBaseline(
                pane,
                { rows, columns -> newEmulator(rows, columns, replaying) },
                { emulator, bytes -> emulator.writeInput(bytes) },
                TerminalEmulator::close,
            )
        // termlib posts copies to the main looper in order, so this runs after the replay's.
        Handler(Looper.getMainLooper()).post { replaying.set(false) }
        return baseline
    }

    @Suppress("UNCHECKED_CAST")
    override fun publish(baseline: TerminalBaseline): Boolean =
        owner.publish(baseline as TerminalOwnedBaseline<TerminalEmulator>)

    @Suppress("UNCHECKED_CAST")
    override fun discard(baseline: TerminalBaseline) =
        owner.discard(baseline as TerminalOwnedBaseline<TerminalEmulator>)

    override fun clear() = owner.clear()

    private var outputLimit: Int? = null

    override fun setOutputLimit(fps: Int?) {
        outputLimit = fps
        emulator.value?.setOutputLimit(fps)
    }

    override fun onEmulatorPresented(emulator: TerminalEmulator) {
        owner.presented(emulator)
        emulator.setPresentationActive(true)
        // A replaced emulator keeps the tile's rate.
        emulator.setOutputLimit(outputLimit)
    }

    override fun onEmulatorDismissed(emulator: TerminalEmulator) {
        emulator.setPresentationActive(false)
        owner.dismissed(emulator)
    }

    override fun close() = owner.close()

    override fun activateWriteGeneration(generation: Long) =
        owner.activateWriteGeneration(generation)

    override suspend fun writeIfGeneration(generation: Long, bytes: ByteArray) =
        owner.write(bytes, generation) { emulator, input -> emulator.writeInput(input) }

    override fun toggleModifier(modifier: TerminalModifier, lock: Boolean) =
        modifiers.toggle(modifier, lock)

    override fun clearModifiers() = modifiers.clear()

    override fun dispatch(key: ExtraKey) =
        dispatchTerminalExtraKey(
            key,
            modifiers,
            { mask, code -> owner.withCurrent { it.dispatchKey(mask, code) } },
            { mask, code -> owner.withCurrent { it.dispatchCharacter(mask, code) } },
        )
}
