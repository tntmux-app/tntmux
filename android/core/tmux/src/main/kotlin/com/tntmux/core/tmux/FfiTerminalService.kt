package com.tntmux.core.tmux

import com.tntmux.core.connections.toCoreHostConfig
import com.tntmux.core.model.SavedHost
import com.tntmux.core.workspace.HostCheckFailed
import com.tntmux.core.workspace.PaneCommand
import com.tntmux.core.workspace.SignInHost
import com.tntmux.core.workspace.TerminalConnection
import com.tntmux.core.workspace.TerminalListener
import com.tntmux.core.workspace.TerminalService
import com.tntmux.core.workspace.TmuxEdit
import com.tntmux.core.workspace.grid
import com.tntmux.ffi.CloseReason
import com.tntmux.ffi.EventListener
import com.tntmux.ffi.HostKeyFirstContact
import com.tntmux.ffi.HostPin
import com.tntmux.ffi.PaneMetadata
import com.tntmux.ffi.PaneOutputLeases
import com.tntmux.ffi.RawPaneOutput
import com.tntmux.ffi.SessionHandle
import com.tntmux.ffi.SessionIdentity
import com.tntmux.ffi.SessionSnapshot
import com.tntmux.ffi.StructureEvent
import com.tntmux.ffi.TntmuxCore
import com.tntmux.ffi.WindowGrid
import java.time.Clock
import java.time.LocalDate
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withContext

class FfiTerminalService(
    private val core: TntmuxCore,
    override val signIns: StateFlow<Map<SignInHost, String>>,
    private val dispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val socketName: String = "",
    private val clock: Clock = Clock.systemUTC(),
    private val outputLeases: PaneOutputLeases = RawPaneOutput,
) : TerminalService {
    override suspend fun checkHost(host: SavedHost) {
        withContext(dispatcher + NonCancellable) {
            val result = core.exec(host.toCoreHostConfig(), listOf("true"))
            if (result.exitCode != 0) throw HostCheckFailed(result.exitCode)
        }
    }

    override suspend fun openChecked(
        host: SavedHost,
        sessionId: ULong,
        expected: SessionIdentity?,
        listener: TerminalListener,
    ): TerminalConnection {
        return withContext(dispatcher + NonCancellable) {
            val adapter = SessionEvents(listener, outputLeases)
            // Bound before the session opens, so all of its pane output takes one path.
            adapter.lease = outputLeases.bind(core, adapter)
            try {
                FfiTerminalConnection(
                    core.openSession(
                        host = host.toCoreHostConfig(),
                        session = "\$$sessionId",
                        socketName = socketName,
                        expected = expected,
                        listener = adapter,
                        outputLease = adapter.lease,
                    ),
                    dispatcher,
                    release = { outputLeases.release(adapter.lease) },
                )
            } catch (error: Throwable) {
                outputLeases.release(adapter.lease)
                throw error
            }
        }
    }

    override suspend fun suspendConnections() {
        withContext(dispatcher + NonCancellable) { core.`suspend`() }
    }

    override suspend fun acceptHostKey(contact: HostKeyFirstContact): Boolean =
        withContext(dispatcher) {
            core.acceptHostKey(contact, LocalDate.now(clock).toString())
        }

    override suspend fun listHostPins(host: SavedHost): List<HostPin> =
        withContext(dispatcher) {
            core.listHostPins(host.address, host.port.toUShort())
        }

    override suspend fun removeHostPin(pin: HostPin) {
        withContext(dispatcher) { core.removeHostPin(pin) }
    }
}

/**
 * One session's events from the core, raw pane output included. Its lease ends with the session, or
 * at detach: a shutdown that aborts the session never reports its close.
 */
private class SessionEvents(
    private val listener: TerminalListener,
    private val leases: PaneOutputLeases,
) : EventListener {
    @Volatile var lease: ULong = 0u

    override fun onPaneDelta(
        paneId: ULong,
        sequence: ULong,
        bytes: ByteArray,
        previousSequence: ULong,
    ) = listener.onPaneDelta(paneId, sequence, bytes, previousSequence)

    override fun onStructure(sequence: ULong, event: StructureEvent, previousSequence: ULong) =
        listener.onStructure(sequence, event, previousSequence)

    override fun onPaneMetadata(sequence: ULong, metadata: PaneMetadata, previousSequence: ULong) {
        when (metadata) {
            is PaneMetadata.Title ->
                listener.onPaneTitle(sequence, metadata.paneId, metadata.title, previousSequence)
            is PaneMetadata.Command ->
                listener.onPaneCommand(
                    sequence,
                    metadata.paneId,
                    PaneCommand(
                        metadata.command.command,
                        metadata.command.inMode,
                        metadata.command.mode,
                    ),
                    previousSequence,
                )
        }
    }

    override fun onResyncRequired(latestSequence: ULong) = listener.onResyncRequired(latestSequence)

    override fun onClosed(reason: CloseReason) {
        leases.release(lease)
        listener.onClosed(reason)
    }
}

private class FfiTerminalConnection(
    private val handle: SessionHandle,
    private val dispatcher: CoroutineDispatcher,
    private val release: () -> Unit,
) : TerminalConnection {
    private val detached = AtomicBoolean(false)

    override suspend fun claimWindow(windowId: ULong) =
        withContext(dispatcher) { handle.claimWindow(windowId) }

    override suspend fun sizeWindow(
        windowId: ULong,
        grid: WindowGrid?,
        acquire: Boolean,
    ): WindowGrid = withContext(dispatcher) { handle.sizeWindow(windowId, grid, acquire) }

    override suspend fun resizeDivider(
        windowId: ULong,
        layoutToken: String,
        dividerId: UInt,
        cells: Int,
    ) = withContext(dispatcher) { handle.resizeDivider(windowId, layoutToken, dividerId, cells) }

    override suspend fun swapPanes(
        windowId: ULong,
        layoutToken: String,
        sourcePaneId: ULong,
        destinationPaneId: ULong,
    ) =
        withContext(dispatcher) {
            handle.swapPanes(windowId, layoutToken, sourcePaneId, destinationPaneId)
        }

    override suspend fun splitPane(
        windowId: ULong,
        layoutToken: String,
        paneId: ULong,
        beside: Boolean,
    ) = withContext(dispatcher) { handle.splitPane(windowId, layoutToken, paneId, beside) }

    override suspend fun zoomPane(windowId: ULong, layoutToken: String, paneId: ULong) =
        withContext(dispatcher) { handle.zoomPane(windowId, layoutToken, paneId) }

    override suspend fun edit(edit: TmuxEdit) =
        withContext(dispatcher) {
            when (edit) {
                is TmuxEdit.RenameWindow -> handle.renameWindow(edit.windowId, edit.name)
                is TmuxEdit.RenameSession -> handle.renameSession(edit.name)
                is TmuxEdit.KillWindow -> handle.killWindow(edit.windowId)
                is TmuxEdit.KillPane -> handle.killPane(edit.paneId)
                TmuxEdit.KillSession -> handle.killSession()
            }
        }

    override suspend fun snapshot(): SessionSnapshot = withContext(dispatcher) { handle.snapshot() }

    override suspend fun refreshPausedPane(paneId: ULong): SessionSnapshot =
        withContext(dispatcher) { handle.refreshPausedPane(paneId) }

    override suspend fun setOutputWindow(windowId: ULong?): SessionSnapshot =
        withContext(dispatcher + NonCancellable) { handle.setOutputWindow(windowId) }

    override suspend fun sendBytes(
        paneId: ULong,
        bytes: ByteArray,
        enterGapMillis: UInt,
    ) {
        withContext(dispatcher) { handle.sendBytes(paneId, bytes, enterGapMillis) }
    }

    override suspend fun sendPaste(
        paneId: ULong,
        bytes: ByteArray,
        bracketed: Boolean,
    ) {
        withContext(dispatcher) { handle.sendPaste(paneId, bytes, bracketed) }
    }

    override suspend fun enableFlowControl(pauseAfterSeconds: UInt) {
        withContext(dispatcher) { handle.enableFlowControl(pauseAfterSeconds) }
    }

    override suspend fun skipOutput() {
        withContext(dispatcher) { handle.skipOutput() }
    }

    override suspend fun continuePane(paneId: ULong) {
        withContext(dispatcher) { handle.continuePane(paneId) }
    }

    override suspend fun exitPaneMode(paneId: ULong) {
        withContext(dispatcher) { handle.exitPaneMode(paneId) }
    }

    override fun detach() {
        if (!detached.compareAndSet(false, true)) return
        try {
            handle.detach()
        } finally {
            handle.destroy()
            release()
        }
    }
}
