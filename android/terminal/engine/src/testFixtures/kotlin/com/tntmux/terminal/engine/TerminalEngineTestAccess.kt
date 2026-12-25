package com.tntmux.terminal.engine

import com.tntmux.core.workspace.TerminalEngine
import com.tntmux.terminal.termlib.visibleTextForTesting

/** The current emulator's visible rows: their text, one a line, or "" before it has one. */
fun TerminalEngine.visibleTextForTesting(): String =
    emulator.value?.visibleTextForTesting().orEmpty()
