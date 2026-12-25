package com.tntmux.core.testing

import com.tntmux.core.model.SavedHost
import com.tntmux.core.workspace.TerminalController
import com.tntmux.core.workspace.TerminalService
import com.tntmux.core.workspace.TileEnergy
import com.tntmux.core.workspace.TileOwner
import com.tntmux.core.workspace.TileTarget
import com.tntmux.programs.Programs
import com.tntmux.terminal.engine.TermlibTerminalEngineFactory
import kotlinx.coroutines.CoroutineScope

fun termlibController(
    host: SavedHost,
    id: ULong,
    target: TileTarget,
    owner: TileOwner,
    energy: TileEnergy,
    service: TerminalService,
    scope: CoroutineScope,
): TerminalController =
    TerminalController(
        host,
        id,
        target,
        owner,
        energy,
        service,
        TermlibTerminalEngineFactory,
        Programs.all,
        scope,
    )
