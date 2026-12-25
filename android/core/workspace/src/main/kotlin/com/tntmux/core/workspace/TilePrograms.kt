package com.tntmux.core.workspace

import com.tntmux.programs.PaneFacts
import com.tntmux.programs.ProgramPlugin
import com.tntmux.terminal.api.TerminalScreenView
import com.tntmux.terminal.api.screens
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.transformLatest

/** This controller's pane taking keys, once it is live. */
fun TerminalController.keysPane(): ULong? = (state.value as? TerminalUiState.Live)?.paneId

/**
 * What tmux last reported about the pane taking keys, independent of the Recognize programs switch.
 */
fun TerminalController.keysPaneFacts(): PaneFacts? =
    keysPane()?.let(programs.panes.value.facts::get)

/**
 * The program plugin of this controller's pane taking keys (docs/program-plugins.md, "Detection,
 * overrides, and the title bar"), whose label its chip shows.
 */
fun TerminalController.keysProgram(): ProgramPlugin? = keysPane()?.let(programs::plugin)

/**
 * The least time between two screens of the pane taking keys that [watchKeysScreen] gives its
 * [PanePrograms].
 */
internal const val KEYS_SCREEN_MILLIS = 250L

/**
 * Gives this controller's [TerminalController.programs], in [scope], the screen of its pane taking
 * keys as termlib publishes it (docs/program-plugins.md, "Where it plugs in"). It gives one at most
 * every [KEYS_SCREEN_MILLIS] while the pane's name isn't final, and gives none once the name is
 * final or the keys leave the pane. The box a program draws there is evidence of which program
 * runs. A pane whose name is final costs nothing per screen. Runs until [scope] ends. Plain
 * collectors follow what decides the pane, not `combine`, whose collectors yield: on the main
 * thread's dispatcher a yield posts to the main Looper, and a controller's close joins every
 * collector, so a test that waits without running the Looper would never see one close.
 */
internal fun TerminalController.watchKeysScreen(scope: CoroutineScope) {
    val watch = KeysScreen(this, scope)
    for (decides in listOf(state, frame, programs.panes)) decides
        .onEach { watch.follow() }
        .launchIn(scope)
}

// The pane taking keys whose screens a controller's PanePrograms is given, and the job giving them.
private class KeysScreen(
    private val controller: TerminalController,
    private val scope: CoroutineScope,
) {
    private var keys: Pair<ULong, TerminalEngine>? = null
    private var screens: Job? = null

    // Starts on the pane taking keys now, and its terminal, where its name isn't final; stops on
    // the one before.
    @Synchronized
    fun follow() {
        val pane = controller.keysPane()?.takeIf(controller.programs::readsScreen)
        val next =
            controller.frame.value
                ?.panes
                ?.firstOrNull { it.snapshot.id == pane }
                ?.let { it.snapshot.id to it.engine }
        if (next == keys) return
        val left = keys
        screens?.cancel()
        keys = next
        screens = next?.let { (pane, engine) ->
            controller.keysScreens(pane, engine).launchIn(scope)
        }
        // Last, so a follow() its update brings about sees this one done.
        left?.let { controller.programs.observe(it.first, null) }
    }
}

// [pane]'s screens on [engine], each given to its PanePrograms, the latest at most every
// KEYS_SCREEN_MILLIS, and again once
// shown that long: a box missed mid-redraw is back by then, and one gone for good is missed twice.
@OptIn(ExperimentalCoroutinesApi::class)
private fun TerminalController.keysScreens(
    pane: ULong,
    engine: TerminalEngine,
): Flow<TerminalScreenView> =
    engine.emulator
        .filterNotNull()
        .flatMapLatest { it.screens() }
        .transformLatest {
            emit(it)
            delay(KEYS_SCREEN_MILLIS)
            emit(it)
        }
        .conflate()
        .onEach {
            programs.observe(pane, it)
            delay(KEYS_SCREEN_MILLIS)
        }
