package com.tntmux.programs

import com.tntmux.terminal.api.TerminalScreenView
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update

/**
 * Tracks the programs in one tmux client's panes, and is the one place that chooses a pane's
 * plugin. It takes what tmux reports about each pane ([report]), what the screen of the pane taking
 * keys shows ([observe]), and the user's choice in the Program… dialog ([choose]), and returns the
 * plugin that results ([plugin]). It's safe to call from any thread. The tile's controller reports
 * to it.
 */
class PanePrograms(
    /** The plugins that a pane can have, which the Program… dialog lists. */
    val plugins: List<ProgramPlugin>,
    /**
     * Reads the Settings › Keyboard › Recognize programs switch. While it returns false, no pane
     * has a plugin.
     */
    private val enabled: () -> Boolean,
) {
    /**
     * Everything that [plugin] reads: what tmux last reported about each pane, each pane's choice,
     * and each pane's history ([PaneEvidence]). A change to it is a reason to redraw.
     */
    data class Panes(
        val facts: Map<ULong, PaneFacts> = emptyMap(),
        val choices: Map<ULong, ProgramChoice> = emptyMap(),
        val evidence: Map<ULong, PaneEvidence> = emptyMap(),
    )

    private val mutablePanes = MutableStateFlow(Panes())
    val panes: StateFlow<Panes> = mutablePanes

    // Each pane's last observed screen, kept outside [panes] so that a redraw that shows nothing
    // new changes nothing
    // there.
    private val screens = ConcurrentHashMap<ULong, TerminalScreenView>()

    /**
     * Records what tmux reports now about each pane whose program it has reported. A choice is
     * dropped once its pane is gone or runs a command other than the one the choice was made for,
     * so the next program there, or the same one run again, is recognized afresh. tmux reports a
     * pane's command before its title in each tick, so a title reported after the command changed
     * was set after that change.
     */
    fun report(facts: Map<ULong, PaneFacts>) = mutablePanes.update { panes ->
        screens.keys.retainAll(facts.keys)
        Panes(
            facts,
            panes.choices.filter { (pane, choice) -> facts[pane]?.command == choice.command },
            facts.mapValues { (pane, now) ->
                // tmux reported nothing about the pane before (a new pane, or the client
                // attaching), so its title
                // counts. Every pane that tmux has reported has evidence.
                val before = panes.facts[pane]
                if (before == null) PaneEvidence(screen = framed(now, screens[pane]))
                else next(before, now, panes.evidence.getValue(pane), screens[pane])
            },
        )
    }

    // Returns the evidence for [run] once tmux reports [now] for its pane, after it reported
    // [before].
    private fun next(
        before: PaneFacts,
        now: PaneFacts,
        run: PaneEvidence,
        screen: TerminalScreenView?,
    ): PaneEvidence {
        // A changed command starts a new run. Only the box on the pane's last screen carries over,
        // and the title is
        // fresh only if it changed in the same report: one report of both, as a seed gives, can't
        // say which came first.
        if (before.command != now.command)
            return PaneEvidence(before.title != now.title, framed(now, screen))
        return if (before.title == now.title) run else run.copy(freshTitle = true)
    }

    /**
     * Records [screen], the screen of [pane] while the pane takes keys, or null once it stops
     * taking keys. Where the pane's command isn't final, the plugin whose box the screen shows,
     * with the cursor in its text, is evidence for the pane's program. [screen] is kept and read
     * again when the pane's command changes, so it must not change afterward, as a snapshot
     * doesn't.
     */
    fun observe(pane: ULong, screen: TerminalScreenView?) {
        if (screen == null) screens.remove(pane) else screens[pane] = screen
        mutablePanes.update { panes ->
            val facts = panes.facts[pane] ?: return@update panes
            if (screen != null && !needsScreen(facts)) return@update panes
            val framed = framed(facts, screen)
            val unframed =
                if (framed == null && screen != null) plugins.singleOrNull { it.resembles(screen) }
                else null
            val run = panes.evidence.getValue(pane)
            val next =
                if (screen == null) run.copy(screen = null, missed = false, resembled = null)
                else
                    run.copy(
                        screen = framed ?: run.screen.takeIf { !run.missed },
                        missed = framed == null && run.screen != null && !run.missed,
                        seen = framed ?: run.seen,
                        resembled = unframed,
                    )
            if (next == run) panes else panes.copy(evidence = panes.evidence + (pane to next))
        }
    }

    /**
     * Returns whether [pane]'s screen can identify its program ([observe]): tmux has reported the
     * pane, and its command isn't final.
     */
    fun readsScreen(pane: ULong): Boolean = panes.value.facts[pane]?.let(::needsScreen) == true

    // Returns the one plugin whose framed box [screen] shows, where the pane's command in [facts]
    // isn't final.
    private fun framed(facts: PaneFacts, screen: TerminalScreenView?) =
        if (screen == null || !needsScreen(facts)) null
        else plugins.singleOrNull { it.recognises(screen) }

    // Returns whether a screen can identify the program in the pane that [facts] describes: the
    // pane isn't in a tmux
    // mode, and its command is neither empty nor claimed by a plugin other than a shell's.
    private fun needsScreen(facts: PaneFacts): Boolean {
        val name = Programs.normalize(facts.command)
        return !facts.inMode && name.isNotEmpty() && plugins.none { !it.shell && it.claims(name) }
    }

    /**
     * Sets [choice] for [pane], or Automatic for null. A choice for a command other than the one
     * [pane] runs is ignored.
     */
    fun choose(pane: ULong, choice: ProgramChoice?) = mutablePanes.update { panes ->
        when {
            choice == null -> panes.copy(choices = panes.choices - pane)
            panes.facts[pane]?.command == choice.command ->
                panes.copy(choices = panes.choices + (pane to choice))
            else -> panes
        }
    }

    /**
     * Returns [pane]'s plugin: none before tmux reports its program or while [enabled] returns
     * false; otherwise the pane's choice, unless the pane is in one of tmux's modes; otherwise the
     * plugin it's [detected] as.
     */
    fun plugin(pane: ULong): ProgramPlugin? {
        val panes = panes.value
        val facts = panes.facts[pane]?.takeIf { enabled() } ?: return null
        val choice =
            panes.choices[pane]?.takeUnless { facts.inMode } ?: return detected(panes, pane)
        return choice.plugin
    }

    /**
     * Returns the plugin that [Programs.detect] recognizes [pane] as, whatever the pane's choice.
     * The Program… dialog shows it beside Automatic.
     */
    fun detected(pane: ULong): ProgramPlugin? = detected(panes.value, pane)

    private fun detected(panes: Panes, pane: ULong) =
        panes.facts[pane]?.let { Programs.detect(it, panes.evidence.getValue(pane), plugins) }
}

/**
 * A choice in the Program… dialog for a pane while it runs [command]: [plugin], or null for Off.
 */
data class ProgramChoice(val command: String, val plugin: ProgramPlugin?)
