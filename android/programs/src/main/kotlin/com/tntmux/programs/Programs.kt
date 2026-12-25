package com.tntmux.programs

/**
 * The registry of program plugins, and the rules that choose a pane's plugin. To add a plugin, add
 * it to [all], as "Adding a plugin" in docs/writing-program-plugins.md describes.
 */
object Programs {
    /** Every plugin. The app's graph gives this list to each tile's controller. */
    val all: List<ProgramPlugin> =
        listOf(
            Bash,
            Zsh,
            Fish,
            Vim,
            Neovim,
            Emacs,
            Nano,
            Pagers,
            TmuxModes,
            ClaudeCode,
            Codex,
            OpenCode,
            GeminiCli,
            CopilotCli,
            Agy,
        )

    // Nix's wrapper for a program, `.name-wrapped`, cut anywhere after `-wr`, since macOS names a
    // process by the first
    // 15 bytes of its file's name.
    private val nixWrapper = Regex("""^\.(.+?)-wr(?:a(?:p(?:p(?:e(?:d)?)?)?)?)?$""")

    /**
     * Returns the program's name in a pane's [command], without what an install adds to it. macOS
     * names a process by its file, where Linux uses the name it was run as. So on macOS, a native
     * binary that npm installs as `name.exe` (Claude Code's and OpenCode's) and Nix's wrapper
     * `.name-wrapped` show their file names.
     */
    fun normalize(command: String): String {
        val name = command.removeSuffix(".exe")
        return nixWrapper.matchEntire(name)?.groupValues?.get(1) ?: name
    }

    /**
     * Returns [title] as its program set it, without the `[mosh] ` that mosh puts before a title it
     * passes on.
     */
    fun title(title: String) = title.removePrefix("[mosh] ")

    /**
     * Returns the plugin among [plugins] that [pane] has, from what tmux reports about the pane and
     * what its screens have shown ([evidence]). These rules apply in order:
     * - A pane in one of tmux's modes gets [TmuxModes]. A dead pane, or one whose command tmux
     *   couldn't report safely, gets none.
     * - A command that a plugin claims gets that plugin, unless the plugin is a shell's: the name
     *   is final.
     * - Any other command, such as `node`, a version number, or `ssh`, gets the plugin whose box
     *   the screen shows. Otherwise it gets the one plugin with a fresh title, or the plugin whose
     *   box a screen showed during this run while the title is still its program's. Otherwise it
     *   gets the plugin whose unframed box the screen shows.
     * - A shell's command gets the shell, unless another plugin's box is on the screen, or was
     *   during this run and the title is still that program's. A title alone never overrides a
     *   shell, since a script can run other programs under it.
     *
     * Where two plugins claim the command, or two plugins match the same signal, the pane gets
     * none: uncertain evidence means the generic behavior.
     */
    fun detect(
        pane: PaneFacts,
        evidence: PaneEvidence,
        plugins: List<ProgramPlugin>,
    ): ProgramPlugin? {
        if (pane.inMode) return TmuxModes.takeIf { it in plugins }
        val name =
            normalize(pane.command).ifEmpty {
                return null
            }
        val named = plugins.filter { it.claims(name) }
        if (named.size > 1) return null
        val owner = named.singleOrNull()
        if (owner != null && !owner.shell) return owner
        // A box shown during this run still counts while a dialog covers it, as long as the title
        // is its program's. Each AI coding program clears its title as it ends, or restores the
        // title from before it started (Copilot CLI).
        val held = evidence.seen?.takeIf { it.setsTitle(pane.title) }
        if (owner != null) return evidence.screen ?: held ?: owner
        // No two plugins match the same title, so a box that still counts and a fresh title never
        // disagree.
        val titled =
            if (!evidence.freshTitle) null else plugins.singleOrNull { it.setsTitle(pane.title) }
        return evidence.screen ?: held ?: titled ?: evidence.resembled
    }
}

/**
 * The evidence from a pane's history, beside what tmux reports now. [PanePrograms] keeps one for
 * each run of a command.
 * - [freshTitle]: the pane's title was reported after its command last changed, or nothing was seen
 *   of the pane before.
 * - [screen]: the plugin whose framed box, with the cursor in its text, the pane's last screen
 *   showed. After one screen without the box, which a redraw can cause, [missed] is set, and the
 *   next screen must show the box again.
 * - [seen]: the plugin whose framed box a screen showed during this run. It counts while the title
 *   is its program's.
 * - [resembled]: the plugin whose unframed box the last screen showed, where that screen showed no
 *   framed box.
 */
data class PaneEvidence(
    val freshTitle: Boolean = true,
    val screen: ProgramPlugin? = null,
    val missed: Boolean = false,
    val seen: ProgramPlugin? = null,
    val resembled: ProgramPlugin? = null,
)
