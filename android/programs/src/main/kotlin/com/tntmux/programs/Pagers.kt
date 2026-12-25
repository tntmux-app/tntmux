package com.tntmux.programs

import com.tntmux.terminal.api.ProgramInput
import com.tntmux.terminal.api.TerminalScreenView

/**
 * The pagers. Nothing is edited in a pager, so it takes plain keys, each a command, and a swipe
 * types no word. `man` shows its page through a pager, `less` by default.
 */
object Pagers : ProgramPlugin {
    override val requiresInputRecording = true
    override val id = "pager"
    override val label = "Pager"
    override val commands = setOf("less", "more", "man")

    override fun input(screen: TerminalScreenView) = ProgramInput.Keys
}

/**
 * tmux's own modes, such as copy mode, view mode, and choose-tree, which the pane's `pane_in_mode`
 * reports. tmux takes the keys in these modes, whatever runs in the pane, so a pane in one gets
 * this plugin alone ([Programs.detect]).
 */
object TmuxModes : ProgramPlugin {
    override val requiresInputRecording = false
    override val id = "tmux-mode"
    override val label = "tmux mode"
    override val commands = emptySet<String>()

    // Keys in tmux's modes are commands too.
    override fun input(screen: TerminalScreenView) = ProgramInput.Keys
}
