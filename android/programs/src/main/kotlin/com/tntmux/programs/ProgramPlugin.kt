package com.tntmux.programs

import com.tntmux.terminal.api.ProgramInput
import com.tntmux.terminal.api.ProgramReader
import com.tntmux.terminal.api.TerminalScreenView
import com.tntmux.terminal.api.TerminalSelectedRows

/**
 * What tmux reports about a pane, for the program plugins. [command] is the pane's foreground
 * command as the core reads it: at most 32 characters, and empty for a dead pane or a name with any
 * character outside `[A-Za-z0-9._+-]`. [title] is the pane's title, which a program sets with OSC 0
 * or 2 and tmux reports as `pane_title`. [inMode] is whether the pane is in one of tmux's own
 * modes, such as copy mode, where tmux takes the keys; [mode] names that mode (`pane_mode`, such as
 * `copy-mode` or `view-mode`) when reported and valid.
 */
data class PaneFacts(
    val command: String,
    val title: String,
    val inMode: Boolean,
    val mode: String? = null,
)

/**
 * A program that the app recognizes in a pane. A plugin supplies facts about its program, never
 * bytes to send. Each fact cites its source, and a recording of the real program backs it.
 * docs/program-plugins.md describes the design.
 *
 * Each part of the app has its own job:
 * - The plugin owns its program's facts, and only those: how the program is recognized, where its
 *   input is on the screen and how the rows join, how it draws a line that a copy must join, and
 *   how long it needs Enter kept apart.
 * - [PanePrograms] chooses which plugin a pane has, from the user's choice, the Settings switch,
 *   and the evidence. It chooses none where two plugins claim the pane.
 * - termlib owns the screen, which it lends a plugin to read, and the keyboard's editor, which it
 *   sets from that reading. For [ProgramInput.Keys] it uses the plain editor, and restarts the
 *   keyboard when that changes. It copies a selection where the plugin doesn't.
 * - The keyboard model checks the keyboard's words against the screen's echo, and restarts the
 *   keyboard where they don't appear.
 * - The core decides which bytes are sent and when, including the gap before Enter.
 */
interface ProgramPlugin : ProgramReader {
    /**
     * The plugin's stable, unique ID. It keys the plugin's row in the Program… dialog and names the
     * directory of its recordings. A recording names its plugin by this ID or by one of its
     * [commands].
     */
    val id: String

    /**
     * Whether the replay test (`ProgramReplayTest`) checks this plugin's recordings, and fails when
     * the plugin has none. Set it for a plugin that reads its program's input or returns
     * [ProgramInput.Keys] for a program that a recording can capture. Only tests read this field:
     * it changes no input, detection, or other runtime behavior.
     */
    val requiresInputRecording: Boolean

    /**
     * Whether the replay test requires each recording that expects an input to show this plugin's
     * own box on the screen. Set it for a plugin that reads an input box. Only tests read this
     * field: it changes no runtime behavior.
     */
    val inputInBox: Boolean
        get() = false

    /** The name that the tile's title bar chip and the Program… dialog show. */
    val label: String

    /**
     * The command names that this plugin claims, in the form [Programs.normalize] gives a pane's
     * `pane_current_command`.
     */
    val commands: Set<String>

    /**
     * Returns whether a pane whose normalized command is [name] runs this plugin's program: by
     * default, whether [name] is one of [commands]. A plugin overrides it to match names that an
     * install gives with a version or a build target. A name that a plugin claims decides the
     * pane's plugin, unless the plugin is a [shell].
     */
    fun claims(name: String): Boolean = name in commands

    /**
     * Whether this plugin's program is a shell. A script or pipeline that runs under a shell shows
     * the shell's name, so another program's box on the screen overrides a shell's name. A title
     * alone never does.
     */
    val shell: Boolean
        get() = false

    /**
     * Matches the titles that this plugin's program sets with OSC 0 or 2. Match a part of each
     * title that the program's releases keep, never the program's bare name, which a shell's title
     * shows as the command typed. A title counts only while it's fresh: set after the pane's
     * command last changed. A plugin that can return [ProgramInput.Keys] declares no titles and no
     * box.
     */
    val titles: Regex?
        get() = null

    /** Returns whether a pane's [title], as [Programs.title] gives it, matches [titles]. */
    fun setsTitle(title: String): Boolean = titles?.containsMatchIn(Programs.title(title)) == true

    /**
     * Returns whether [screen] shows this program's own framed box with the cursor in its text. The
     * box is evidence alongside the pane's command and title.
     */
    fun recognises(screen: TerminalScreenView): Boolean = false

    /**
     * Returns whether [screen] shows a box like this program's but without its frame. Such a box
     * counts only under a command that no plugin claims, and only where nothing else identifies the
     * program.
     */
    fun resembles(screen: TerminalScreenView): Boolean = false

    /**
     * How long, in milliseconds, this program needs between text and an Enter that follows it, or 0
     * for no gap. The core holds such a CR on the server for this long, where the network can't
     * close the gap.
     */
    val enterGapMillis: Int
        get() = 0

    /**
     * Reads the input on this program's [screen]. Returns [ProgramInput.Line] with the input before
     * the cursor, which the keyboard's editor holds and checks its words against;
     * [ProgramInput.Keys] where the program edits no text and each key is a command; or
     * [ProgramInput.Generic] where the plugin reads neither, so termlib's own reading runs.
     */
    override fun input(screen: TerminalScreenView): ProgramInput = ProgramInput.Generic

    /**
     * Returns the text that copying [selection] gives, without the marks the program draws and with
     * the rows of each line it draws on several rows joined, or null to use termlib's own copy.
     */
    fun copy(selection: TerminalSelectedRows): String? = null
}
