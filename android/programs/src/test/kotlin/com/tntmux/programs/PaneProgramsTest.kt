package com.tntmux.programs

import com.tntmux.core.testing.TextScreen
import com.tntmux.terminal.api.TerminalScreenView
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Tests a pane's plugin over time: what tmux reports about the pane, in tmux's order (the command
 * before the title in each tick), and the screens that the pane shows while it takes keys.
 */
class PaneProgramsTest {
    private val pane = 1uL

    private fun PanePrograms.reports(
        command: String,
        title: String,
        inMode: Boolean = false,
    ): ProgramPlugin? {
        report(mapOf(pane to PaneFacts(command, title, inMode)))
        return plugin(pane)
    }

    private fun PanePrograms.shows(screen: TerminalScreenView?): ProgramPlugin? {
        observe(pane, screen)
        return plugin(pane)
    }

    private val rule = "─".repeat(20)

    // Claude Code's box as it draws it: rules above and below its `❯` and no-break space, with the
    // cursor in its text.
    private val claude =
        TextScreen(listOf("● Done.", rule, "❯ hello", rule, "  ⏸ manual mode on"), 20, 2, 7)

    // Gemini CLI's box, between half blocks.
    private val gemini =
        TextScreen(listOf("▄".repeat(20), " > hello", "▀".repeat(20), " ~/work"), 20, 1, 8)

    // A shell's prompt, and a dialog over a program's box.
    private val prompt = TextScreen(listOf("output", "$ "), 20, 1, 2)
    private val dialog = TextScreen(listOf("Allow this edit?", "❯ 1. Yes", "  2. No"), 20, 1, 2)

    private val ready = "◇  Ready (work)".padEnd(80)

    // Codex's composer, with its header above it.
    private val codexHeader =
        TextScreen(listOf(">_ OpenAI Codex (v0.167.1)", "", "› hello", ""), 30, 2, 7)

    @Test
    fun aTitleLeftByAnEndedProgramDoesNotCountForTheNext() {
        val programs = PanePrograms(Programs.all) { true }
        // Nothing was seen of the pane before, so its title counts.
        assertSame(ClaudeCode, programs.reports("2.1.322", "✳ Claude Code"))
        // Claude Code is killed and leaves its title, and then a node program runs.
        assertSame(Zsh, programs.reports("zsh", "✳ Claude Code"))
        assertNull(programs.reports("node", "✳ Claude Code"))
        // tmux reports the pane again, as after dormancy, and the title keeps its age.
        assertNull(programs.reports("node", "✳ Claude Code"))
    }

    @Test
    fun aTitleReportedBeforeItsCommandChangedIsStale() {
        val programs = PanePrograms(Programs.all) { true }
        assertSame(Zsh, programs.reports("zsh", "host"))
        // tmux reports the command, then the title, in one tick.
        assertNull(programs.reports("node", "host"))
        assertSame(GeminiCli, programs.reports("node", ready))
        assertSame("re-reported, as on waking", GeminiCli, programs.reports("node", ready))
        // A title reported before the command changed belongs to the previous program, so it's
        // stale.
        programs.reports("zsh", "host")
        programs.reports("zsh", ready)
        assertNull(programs.reports("node", ready))
        // One report of both, as a seed gives, can't say which came first, so the title counts.
        programs.reports("zsh", "host")
        assertSame(GeminiCli, programs.reports("node", ready))
    }

    @Test
    fun aProgramRunAgainWithTheSameTitleWaitsForItsBox() {
        val programs = PanePrograms(Programs.all) { true }
        assertSame(GeminiCli, programs.reports("node", ready))
        // The program is killed, so its title stays. Run again, it sets the same title, which tmux
        // doesn't report
        // again.
        assertSame(Bash, programs.reports("bash", ready))
        assertNull(programs.reports("node", ready))
        assertSame(GeminiCli, programs.shows(gemini))
        // A box shown during this run holds while a dialog covers it.
        assertSame(GeminiCli, programs.shows(dialog))
        assertSame(GeminiCli, programs.shows(dialog))
        // Entering and leaving one of tmux's modes keeps the same run.
        assertSame(TmuxModes, programs.reports("node", ready, inMode = true))
        assertSame(GeminiCli, programs.reports("node", ready))
    }

    @Test
    fun aBoxShownThisRunHoldsWhileTheTitleBelongsToItsProgram() {
        val programs = PanePrograms(Programs.all) { true }
        assertNull(programs.reports("ssh", "host"))
        assertSame(ClaudeCode, programs.shows(claude))
        // One screen without the box, as in a redraw, keeps it. A second one takes it off the
        // screen, and with the
        // program's titles off, nothing holds it.
        assertSame(ClaudeCode, programs.shows(prompt))
        assertNull(programs.shows(prompt))
        // Its title, including its topic, holds it while a dialog covers its box.
        programs.reports("ssh", "✳ Claude Code")
        programs.shows(claude)
        programs.reports("ssh", "✳ Login button bug")
        programs.shows(dialog)
        assertSame(ClaudeCode, programs.shows(dialog))
        // Each AI coding program clears its title as it ends, or restores the title from before it
        // started (Copilot CLI), and a shell on the host can set its own. Then nothing holds the
        // box.
        assertNull(programs.reports("ssh", ""))
        programs.reports("ssh", "✳ Claude Code")
        assertNull(programs.reports("ssh", "user@host: ~"))
        // Another program's title means another program.
        programs.reports("ssh", "✳ Claude Code")
        assertSame(GeminiCli, programs.reports("ssh", ready))
        // Codex sets no title of its own, so its box counts only while it shows.
        programs.reports("ssh", "work")
        assertSame(Codex, programs.shows(codexHeader))
        programs.shows(prompt)
        assertNull(programs.shows(prompt))
        // A new command starts a new run, and a box shown before it doesn't count for it.
        programs.reports("ssh", "✳ Claude Code")
        assertSame(Zsh, programs.reports("zsh", "✳ Claude Code"))
        assertNull(programs.reports("ssh", "✳ Claude Code"))
        // A box on the screen overrides another program's title.
        programs.reports("ssh", ready)
        assertSame(ClaudeCode, programs.shows(claude))
    }

    @Test
    fun aShellGivesWayToABoxOnTheScreenButNotToATitleAlone() {
        val programs = PanePrograms(Programs.all) { true }
        assertSame(Bash, programs.reports("bash", "host"))
        // A wrapper script runs Claude Code without exec, so its title alone leaves the pane to the
        // shell.
        assertSame(Bash, programs.reports("bash", "✳ Claude Code"))
        assertSame(ClaudeCode, programs.shows(claude))
        // One screen without the box, as in a redraw, keeps it, and a dialog after that holds it
        // while its title stays.
        assertSame(ClaudeCode, programs.shows(dialog))
        assertSame(ClaudeCode, programs.shows(dialog))
        // Clearing its title as it ends gives the pane back to the shell.
        assertSame(Bash, programs.reports("bash", ""))
        // So does another title, such as the shell's own.
        programs.reports("bash", "✳ Claude Code")
        programs.shows(claude)
        programs.shows(prompt)
        programs.shows(prompt)
        assertSame(Bash, programs.reports("bash", "~/work"))
        // Its box overrides a shell's name. With the shell's own title, nothing keeps it once the
        // box goes.
        assertSame(ClaudeCode, programs.shows(claude))
        programs.shows(prompt)
        assertSame(Bash, programs.shows(prompt))
    }

    @Test
    fun aDeadPaneOrNoScreenSaysNothing() {
        val programs = PanePrograms(Programs.all) { true }
        assertNull(programs.reports("", "✳ Claude Code"))
        assertNull(programs.shows(claude))
        assertSame(TmuxModes, programs.reports("", "✳ Claude Code", inMode = true))
        // When the keys leave the pane, its screen's evidence goes. Without its title, nothing
        // holds its box.
        programs.shows(prompt)
        assertNull(programs.reports("node", "host"))
        assertSame(ClaudeCode, programs.shows(claude))
        assertNull(programs.shows(null))
        // A final name ignores the screen's evidence.
        programs.reports("codex", "host")
        assertSame(Codex, programs.shows(gemini))
        // A command with a final name doesn't keep the screen from before it either.
        programs.reports("vim", "host")
        assertNull(programs.panes.value.evidence.getValue(pane).screen)
        // Only a pane that tmux has reported, and whose name isn't final, has its screen read.
        assertFalse(PanePrograms(Programs.all) { true }.readsScreen(pane))
        assertFalse(programs.readsScreen(pane))
        programs.reports("node", "host")
        assertTrue(programs.readsScreen(pane))
        // A screen seen before its pane is reported counts once it is.
        val other = PanePrograms(Programs.all) { true }
        other.observe(pane, gemini)
        assertSame(GeminiCli, other.reports("node", "host"))
    }

    @Test
    fun evidenceForTwoPluginsDetectsNone() {
        fun plugin(name: String, title: String) =
            object : ProgramPlugin {
                override val requiresInputRecording = false
                override val id = name
                override val label = name
                override val commands = emptySet<String>()
                override val titles = Regex(title)

                override fun recognises(screen: TerminalScreenView) = true
            }
        val programs = PanePrograms(listOf(plugin("a", "^x"), plugin("b", "^x"))) { true }
        assertNull(programs.reports("node", "x"))
        assertNull(programs.shows(prompt))
    }

    @Test
    fun anUnframedBoxCountsOnlyWhereNoNameOrOtherEvidenceDoes() {
        val programs = PanePrograms(Programs.all) { true }
        // Codex's composer under npm's `node` has no frame, but no other program draws it. It
        // counts only while it
        // shows, since Codex sets no title of its own to hold it.
        val codex = TextScreen(listOf("› hello", "", ""), 20, 0, 7)
        assertNull(programs.reports("node", "work"))
        assertSame(Codex, programs.shows(codex))
        assertNull(programs.shows(dialog))
        // Under a shell, a prompt like it is the shell's.
        programs.reports("zsh", "work")
        assertSame(Zsh, programs.shows(codex))
        // With its header above it, it's Codex's own box.
        assertSame(Codex, programs.shows(codexHeader))
    }
}
