package com.tntmux.core.testing

import com.tntmux.core.workspace.TerminalEngine
import com.tntmux.ffi.PaneSnapshot
import kotlinx.coroutines.runBlocking

/** Installs [pane] as the engine's baseline, as the controller installs a snapshot. */
fun TerminalEngine.install(pane: PaneSnapshot) {
    val baseline = runBlocking { prepare(pane) }
    check(publish(baseline)) { "The engine is closed." }
}

/**
 * Writes [bytes] as the controller writes a pane's output: in the generation its owner activated
 * last, which [TerminalEngine.mouseScrollState] carries.
 */
suspend fun TerminalEngine.writeOutput(bytes: ByteArray) =
    writeIfGeneration(mouseScrollState.generation, bytes)
