package com.tntmux.programs

import com.tntmux.core.testing.TextScreen
import java.io.File
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Tests which plugin a pane gets: from each recording's command and title, from the commands and
 * titles of each program's other installs and hosts, and from the pane's choice.
 */
class ProgramsContractTest {
    @Test
    fun replayChecksTheSchemaAndBothCaptureVersions() {
        val header =
            Json.parseToJsonElement(
                    """{"schemaVersion":1,"programVersion":"0.12.6-dev+100.gabc","tmuxVersion":"3.2a"}""",
                )
                .jsonObject
        ProgramReplay.validateHeader(header)
        for (unsupported in listOf(JsonPrimitive(2), JsonPrimitive("1"))) {
            val error =
                assertThrows(IllegalArgumentException::class.java) {
                    ProgramReplay.validateHeader(
                        JsonObject(header + ("schemaVersion" to unsupported)),
                    )
                }
            assertTrue(error.message.orEmpty().contains("schemaVersion"))
        }
        for (key in listOf("programVersion", "tmuxVersion")) {
            for (invalid in listOf("unknown", "missing", "less 590", "")) {
                val error =
                    assertThrows(IllegalArgumentException::class.java) {
                        ProgramReplay.validateHeader(
                            JsonObject(header + (key to JsonPrimitive(invalid))),
                        )
                    }
                assertTrue(error.message.orEmpty().contains(key))
            }
        }
        val missing =
            assertThrows(NoSuchElementException::class.java) {
                ProgramReplay.validateHeader(JsonObject(header - "programVersion"))
            }
        assertTrue(missing.message.orEmpty().contains("programVersion"))
    }

    private fun pane(command: String, title: String = "d507cb14f546", inMode: Boolean = false) =
        PaneFacts(command, title, inMode)

    // The plugin among [plugins], the registry's unless a test gives its own, that [pane] has.
    private fun detect(
        pane: PaneFacts,
        evidence: PaneEvidence = PaneEvidence(),
        plugins: List<ProgramPlugin> = Programs.all,
    ) = Programs.detect(pane, evidence, plugins)

    // Each recording's plugin (the ID that its directory is named for), pane command, and title. A
    // title that is the
    // host's name is tmux's default.
    private val recorded: Set<Triple<String, String, String>> by lazy {
        val root = File(javaClass.classLoader!!.getResource("programs")!!.toURI())
        root
            .listFiles()!!
            .flatMap { it.listFiles()!!.filter { file -> file.name.endsWith(".json") } }
            .map { file ->
                val recording = Json.parseToJsonElement(file.readText()).jsonObject
                fun string(key: String) = recording.getValue(key).jsonPrimitive.content
                Triple(file.parentFile.name, string("command"), string("title"))
            }
            .toSet()
    }

    // The commands and titles that tmux reports for each program in setups that the recordings
    // don't cover, each taken
    // from the program's source.
    private val derived =
        listOf(
            // macOS names a process by its file, cut to 15 bytes (XNU's `p_comm`, seen on macOS 27
            // with tmux 3.7b). Claude
            // Code's installer runs a file named for its version, npm installs native binaries as
            // `.exe` files, Nix's
            // wrappers are `.name-wrapped`, Homebrew's emacs is `emacs-<version>`, emacs-plus's is
            // `Emacs`, and Homebrew's
            // older Codex cask is `codex-<target>`.
            pane("2.1.322", "✳ Claude Code") to ClaudeCode,
            pane("claude.exe") to ClaudeCode,
            pane("opencode.exe") to OpenCode,
            pane(".opencode-wrapp") to OpenCode,
            pane(".nvim-wrapped") to Neovim,
            pane("emacs-31.1") to Emacs,
            pane("Emacs") to Emacs,
            pane("codex-aarch64-a") to Codex,
            // The programs' own names in other installs: Gemini CLI's and Copilot CLI's native
            // builds, the second name of
            // `@opencode/cli`, emacs's client and Debian's terminal build, Vim's other names, and
            // the pagers.
            pane("gemini") to GeminiCli,
            pane("copilot") to CopilotCli,
            pane("agy.exe") to Agy,
            pane(".agy-wrapped") to Agy,
            pane("opencode2") to OpenCode,
            pane("emacsclient") to Emacs,
            pane("emacs-nox") to Emacs,
            pane("vi") to Vim,
            pane("view") to Vim,
            pane("vimdiff") to Vim,
            pane("man") to Pagers,
            pane("more") to Pagers,
            pane("bash") to Bash,
            pane("zsh") to Zsh,
            pane("fish", "~/work") to Fish,
            // A name is final, whatever the title says.
            pane("claude", "◇  Ready (work)") to ClaudeCode,
            // Each program's titles under a command that no plugin claims (npm's `node`, npx's
            // `npm`, `ssh`,
            // `mosh-client`): Gemini CLI's statuses, each padded to 80 columns, and its title
            // before 0.25; Copilot CLI's
            // title after the session's title and what it's doing; Claude Code's topics, and its
            // glyph while it works
            // outside tmux; a title with mosh's prefix; and OpenCode's titles.
            pane("node", "◇  Ready (work)".padEnd(80)) to GeminiCli,
            pane("node", "⏲  Working… (work)".padEnd(80)) to GeminiCli,
            pane("node", "✋  Action Required (work)".padEnd(80)) to GeminiCli,
            pane("node", "✦  Reading the build files".padEnd(80)) to GeminiCli,
            pane("node", "Gemini CLI (work)".padEnd(80)) to GeminiCli,
            pane("node", "Gemini - work") to GeminiCli,
            pane("node", "GitHub Copilot") to CopilotCli,
            pane("node", "Fix the build - GitHub Copilot") to CopilotCli,
            pane("node", "my session - Fix the build - GitHub Copilot") to CopilotCli,
            pane("npm", "✳ Login button bug") to ClaudeCode,
            pane("ssh", "◐ Claude Code") to ClaudeCode,
            pane("mosh-client", "[mosh] ✳ Claude Code") to ClaudeCode,
            pane("node", "OpenCode") to OpenCode,
            pane("node", "OC | Refactor the parser") to OpenCode,
        )

    @Test
    fun theContractTablesCoverTheWholeRegistry() {
        assertEquals(
            "plugin ids must be unique",
            Programs.all.size,
            Programs.all.map { it.id }.toSet().size,
        )
        val covered =
            recorded.map { it.first }.toSet() + derived.map { it.second.id } + TmuxModes.id
        assertEquals(Programs.all.map { it.id }.toSet(), covered)
    }

    @Test
    fun replayRequiresEveryDeclaredInputRecording() {
        val required =
            object : ProgramPlugin {
                override val id = "new-input-plugin"
                override val label = "New input plugin"
                override val commands = setOf("new-input")
                override val requiresInputRecording = true
            }
        val exempt =
            object : ProgramPlugin {
                override val id = "synthetic-mode"
                override val label = "Synthetic mode"
                override val commands = emptySet<String>()
                override val requiresInputRecording = false
            }
        assertEquals(
            listOf("new-input-missing.json: missing input recording (new-input-plugin)"),
            ProgramReplay.missingInputRecordingFailures(listOf(required, exempt), emptySet()),
        )
        assertEquals(
            listOf(
                "vim-missing.json: missing input recording (vim)",
                "less-missing.json: missing input recording (pager)",
            ),
            ProgramReplay.missingInputRecordingFailures(listOf(Vim, Pagers), emptySet()),
        )
        assertEquals(
            emptyList<String>(),
            ProgramReplay.missingInputRecordingFailures(
                listOf(required, exempt),
                setOf(required.id),
            ),
        )
    }

    @Test
    fun replayOfARecordingDirectoryChecksOnlyTheProgramsItLists() {
        val directory = java.nio.file.Files.createTempDirectory("program-replay-subset").toFile()
        try {
            val results = File(directory, "results.json")
            results.writeText("""{"programs":["codex"],"results":{}}""")
            val selected = ProgramReplay.inputRecordingPlugins(directory)
            assertEquals(listOf(Codex), selected)
            assertEquals(
                emptyList<String>(),
                ProgramReplay.missingInputRecordingFailures(selected, setOf(Codex.id)),
            )
            assertEquals(
                listOf("codex-missing.json: missing input recording (codex)"),
                ProgramReplay.missingInputRecordingFailures(selected, emptySet()),
            )
            results.writeText("""{"programs":["less","bash"],"results":{}}""")
            assertEquals(listOf(Pagers), ProgramReplay.inputRecordingPlugins(directory))
            assertEquals(
                Programs.all.filter { it.requiresInputRecording },
                ProgramReplay.inputRecordingPlugins(null),
            )
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun eachRecordedProgramIsRecognizedByItsOwnPlugin() {
        assertTrue(recorded.isNotEmpty())
        for ((program, command, title) in recorded) assertEquals(
            "$command, $title",
            program,
            detect(pane(command, title))?.id,
        )
    }

    @Test
    fun eachProgramIsRecognizedUnderItsOtherInstallsAndHosts() {
        for ((facts, plugin) in derived) assertSame(
            facts.toString(),
            plugin,
            detect(facts),
        )
    }

    @Test
    fun aPaneInATmuxModeGetsTmuxModesWhateverRunsInIt() {
        for (command in listOf("codex", "bash", "node", "")) {
            assertSame(TmuxModes, detect(pane(command, "GitHub Copilot", inMode = true)))
        }
        assertNull(
            "without its plugin",
            detect(pane("bash", inMode = true), plugins = listOf(Bash)),
        )
    }

    @Test
    fun onlyCertainEvidenceDetectsAPlugin() {
        // macOS's `nano` is UW pico, a different editor. A dead pane, or one whose name tmux
        // couldn't report safely,
        // has no command, so not even a fresh title counts.
        for (command in listOf("pico", "python3")) assertNull(
            command,
            detect(pane(command)),
        )
        assertNull(detect(pane("", "✳ Claude Code")))
        // `node` alone doesn't identify the program it runs, and neither do lookalike titles: a
        // glyph without Gemini
        // CLI's two spaces, a glyph alone, Copilot's name before the end of a title, and a shell's
        // title showing a
        // typed command.
        for (title in
            listOf(
                "build",
                "◇ notes",
                "✳ ",
                "GitHub Copilot docs",
                "claude",
                "opencode",
                "gemini",
                "codex ~/work",
                "agy",
            )) {
            assertNull(title, detect(pane("node", title)))
        }
        // A title alone never overrides a shell, since a script can run other programs under the
        // shell's name, and a
        // stale title doesn't count.
        assertSame(Bash, detect(pane("bash", "✳ Claude Code")))
        assertNull(detect(pane("node", "✳ Claude Code"), PaneEvidence(freshTitle = false)))
        // A box seen during this run holds while the title is its program's, even when that title
        // is stale. An unframed box counts only where nothing else identifies the program.
        val ready = pane("node", "◇  Ready (work)".padEnd(80))
        assertSame(
            GeminiCli,
            detect(ready, PaneEvidence(freshTitle = false, seen = GeminiCli)),
        )
        assertNull(detect(ready, PaneEvidence(freshTitle = false, seen = ClaudeCode)))
        assertSame(GeminiCli, detect(ready, PaneEvidence(resembled = Codex)))
        assertSame(Codex, detect(pane("node", "work"), PaneEvidence(resembled = Codex)))
        val alsoBash =
            object : ProgramPlugin {
                override val requiresInputRecording = false
                override val id = "other-bash"
                override val label = "Other"
                override val commands = setOf("bash")
            }
        assertNull(detect(pane("bash"), plugins = listOf(Bash, alsoBash)))
        assertSame(Bash, detect(pane("bash"), plugins = listOf(Bash, Zsh)))
    }

    @Test
    fun aChoiceHoldsWhileItsCommandRunsAndTheSettingTurnsPluginsOff() {
        var on = true
        val programs = PanePrograms(Programs.all) { on }
        // No plugin before tmux reports the pane's program, and then the detected one.
        assertNull(programs.plugin(1u))
        programs.report(mapOf(1uL to pane("codex"), 2uL to pane("less")))
        assertSame(Codex, programs.plugin(1u))
        // Choose Off, then a plugin, for the command that the pane runs. A choice made for another
        // command is ignored.
        programs.choose(1u, ProgramChoice("codex", null))
        assertNull(programs.plugin(1u))
        assertSame("Automatic still says what it is", Codex, programs.detected(1u))
        programs.choose(2u, ProgramChoice("bash", Vim))
        assertSame(Pagers, programs.plugin(2u))
        // tmux takes the keys in its modes, whatever was chosen, Off included.
        programs.report(mapOf(1uL to pane("codex", inMode = true), 2uL to pane("less")))
        assertSame(TmuxModes, programs.plugin(1u))
        programs.choose(1u, ProgramChoice("codex", Vim))
        programs.choose(2u, ProgramChoice("less", null))
        assertSame(TmuxModes, programs.plugin(1u))
        assertNull(programs.plugin(2u))
        // The choice holds once the keys are the program's again.
        programs.report(mapOf(1uL to pane("codex"), 2uL to pane("less")))
        assertSame(Vim, programs.plugin(1u))
        // The setting turns all plugins off.
        on = false
        assertNull(programs.plugin(1u))
        assertNull(programs.plugin(2u))
        on = true
        assertSame(Vim, programs.plugin(1u))
        // Another command, or the pane's removal, drops the choice for good: the same program run
        // again is recognized
        // afresh.
        programs.report(mapOf(1uL to pane("bash")))
        programs.report(mapOf(1uL to pane("codex")))
        assertSame(Codex, programs.plugin(1u))
        programs.report(mapOf(1uL to pane("codex"), 2uL to pane("less")))
        assertSame(Pagers, programs.plugin(2u))
        // Automatic clears a choice.
        programs.choose(1u, ProgramChoice("codex", Vim))
        programs.choose(1u, null)
        assertSame(Codex, programs.plugin(1u))
        assertEquals(mapOf(1uL to pane("codex"), 2uL to pane("less")), programs.panes.value.facts)
        assertEquals(emptyMap<ULong, ProgramChoice>(), programs.panes.value.choices)
        assertNull(programs.detected(3u))
    }

    @Test
    fun pluginsHaveDistinctIdsLabelsNamesAndTitles() {
        assertEquals(Programs.all.size, Programs.all.map { it.id }.toSet().size)
        assertEquals(Programs.all.size, Programs.all.map { it.label }.toSet().size)
        // No two plugins claim the same name, which would leave the pane's plugin to their order.
        // tmux's modes claim no
        // name.
        val names =
            Programs.all.flatMap { it.commands } +
                derived.map { Programs.normalize(it.first.command) } +
                recorded.map { Programs.normalize(it.second) }
        for (name in names) assertTrue(name, Programs.all.count { it.claims(name) } <= 1)
        assertEquals(emptySet<String>(), TmuxModes.commands)
        // No two plugins match the same title.
        for (title in derived.map { Programs.title(it.first.title) } + recorded.map { it.third }) {
            assertTrue(title, Programs.all.count { it.setsTitle(title) } <= 1)
        }
        // A plugin that can return plain keys declares no title or box as evidence, since a wrong
        // match would take a
        // program's text as keys. Only its name or tmux's mode gives it a pane.
        val rule = "─".repeat(20)
        val boxes =
            listOf(
                TextScreen(listOf(rule, "❯\u00a0hello", rule), 20, 1, 7),
                TextScreen(listOf("▄".repeat(20), " > hello", "▀".repeat(20)), 20, 1, 8),
                TextScreen(listOf("╻" + "▄".repeat(19), "┃ hello", "╹" + "▀".repeat(19)), 20, 1, 7),
                TextScreen(listOf("› hello", ""), 20, 0, 7),
                TextScreen(listOf(rule, "> hello", rule), 20, 1, 7),
                TextScreen(listOf("~", "~", "-- INSERT --"), 20, 0, 0),
            )
        for (plugin in listOf(Pagers, TmuxModes, Neovim)) {
            assertNull(plugin.id, plugin.titles)
            for (screen in boxes) assertFalse(
                plugin.id,
                plugin.recognises(screen) || plugin.resembles(screen),
            )
        }
        // The Program… dialog's own rows are Automatic and Off.
        assertTrue(Programs.all.none { it.id == "auto" || it.id == "off" })
        // Codex, Gemini CLI, and Copilot CLI are the plugins that need a gap before Enter.
        assertEquals(
            mapOf(Codex to 200, GeminiCli to 50, CopilotCli to 50),
            Programs.all.filter { it.enterGapMillis != 0 }.associateWith { it.enterGapMillis },
        )
    }

    @Test
    fun normalizeAndTitleRemoveWhatInstallsAndHostsAdd() {
        assertEquals("claude", Programs.normalize("claude.exe"))
        assertEquals("nvim", Programs.normalize(".nvim-wrapped"))
        // macOS cuts a process's name to 15 bytes.
        assertEquals("opencode", Programs.normalize(".opencode-wrapp"))
        assertEquals("copilot", Programs.normalize(".copilot-wrappe"))
        for (name in listOf("2.1.322", "node", ".hidden", "exe", "a.exe.tar")) assertEquals(
            name,
            Programs.normalize(name),
        )
        assertEquals("✳ Claude Code", Programs.title("[mosh] ✳ Claude Code"))
    }
}
