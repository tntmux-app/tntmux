package com.tntmux.core.testing

import com.tntmux.core.workspace.TmuxEdit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

class FakePaneSwaps {
    val requests = mutableListOf<Triple<ULong, ULong, ULong>>()
    val tokens = mutableListOf<String>()
    var gate: CompletableDeferred<Unit>? = null
    var failure: Exception? = null
    var unsupported = false
    var apply: (() -> Unit)? = null

    suspend fun swap(window: ULong, token: String, source: ULong, destination: ULong) {
        requests += Triple(window, source, destination)
        tokens += token
        gate?.let { withContext(NonCancellable) { it.await() } }
        failure?.let { throw it }
        apply?.invoke()
    }

    /** Splits and zooms (bound actions), gated, failed, and applied as swaps are. */
    val edits = mutableListOf<String>()

    suspend fun split(window: ULong, token: String, pane: ULong, beside: Boolean) {
        edits += "split $window/$pane/${if (beside) "beside" else "below"}"
        tokens += token
        gate?.let { withContext(NonCancellable) { it.await() } }
        failure?.let { throw it }
        apply?.invoke()
    }

    /** Renames and kills, as tmux's commands would read; failed as swaps are. */
    val tmuxEdits = mutableListOf<String>()
    var onTmuxEdit: (() -> Unit)? = null

    suspend fun tmux(edit: TmuxEdit) {
        tmuxEdits +=
            when (edit) {
                is TmuxEdit.RenameWindow -> "rename-window ${edit.windowId} ${edit.name}"
                is TmuxEdit.RenameSession -> "rename-session ${edit.name}"
                is TmuxEdit.KillWindow -> "kill-window ${edit.windowId}"
                is TmuxEdit.KillPane -> "kill-pane ${edit.paneId}"
                TmuxEdit.KillSession -> "kill-session"
            }
        gate?.let { withContext(NonCancellable) { it.await() } }
        failure?.let { throw it }
        onTmuxEdit?.invoke()
    }

    suspend fun zoom(window: ULong, token: String, pane: ULong) {
        edits += "zoom $window/$pane"
        tokens += token
        gate?.let { withContext(NonCancellable) { it.await() } }
        failure?.let { throw it }
        apply?.invoke()
    }
}
