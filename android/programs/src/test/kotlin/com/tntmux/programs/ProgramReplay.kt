package com.tntmux.programs

import android.os.Looper
import com.tntmux.core.input.TmuxPassthrough
import com.tntmux.terminal.api.ProgramInput
import com.tntmux.terminal.api.TerminalScreenView
import com.tntmux.terminal.termlib.batchForTesting
import com.tntmux.terminal.termlib.screenViewForTesting
import com.tntmux.terminal.termlib.selectedRowsForTesting
import java.io.File
import java.util.Base64
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.connectbot.terminal.TerminalEmulatorFactory
import org.junit.Assert.assertTrue
import org.robolectric.Shadows.shadowOf

/*
 * Checks the program plugins against recordings of their real programs. Each recording of a program whose plugin
 * requires one ([ProgramPlugin.requiresInputRecording]) is written into termlib's libvterm through [TmuxPassthrough],
 * as the app writes a pane's output. The plugin must then read the input as typed, a copy of the rows that the text
 * fills must give that text, and a program's own copy of an answer must reach the clipboard whole.
 *
 * Each recording is raw program output, so only [TmuxPassthrough] filters it here. In the app, the core's passthrough
 * filter (crates/tntmux-core/src/control/passthrough.rs) runs on live output first, and the two filters differ.
 *
 * The recordings are the bundled ones (`programs/<plugin>/`), or those in the directory that
 * the host-test launcher supplies, whose `results.json` lists the programs recorded. ProgramReplayTest runs the
 * check, in the Robolectric sandbox that has termlib's host library.
 */
internal object ProgramReplay {
    // The plugins that require input recordings.
    private val reading = Programs.all.filter { it.requiresInputRecording }

    // A directory of recordings to check instead of the bundled ones.
    private val night = System.getProperty("tntmux.programRecordings")?.let(::File)

    internal fun missingInputRecordingFailures(
        plugins: List<ProgramPlugin>,
        represented: Set<String>,
    ): List<String> =
        plugins
            .filter { it.requiresInputRecording && it.id !in represented }
            .map { plugin ->
                val program =
                    plugin.id.takeIf { it in plugin.commands }
                        ?: plugin.commands.firstOrNull()
                        ?: plugin.id
                "$program-missing.json: missing input recording (${plugin.id})"
            }

    internal fun inputRecordingPlugins(directory: File?): List<ProgramPlugin> {
        val requested =
            directory?.resolve("results.json")?.let { results ->
                Json.parseToJsonElement(results.readText())
                    .jsonObject
                    .getValue("programs")
                    .jsonArray
                    .map { it.jsonPrimitive.content }
                    .toSet()
            }
        return reading.filter { plugin ->
            requested == null || plugin.id in requested || plugin.commands.any { it in requested }
        }
    }

    private val programVersion = Regex("""[0-9][A-Za-z0-9.()+_-]*""")

    internal fun validateHeader(recording: JsonObject) {
        val schema = recording.getValue("schemaVersion")
        require(schema == JsonPrimitive(1)) { "Unsupported schemaVersion $schema (expected 1)" }
        val program = recording.getValue("programVersion").jsonPrimitive
        require(program.isString && programVersion.matches(program.content)) {
            "programVersion must identify the captured release, got $program"
        }
        val tmux = recording.getValue("tmuxVersion").jsonPrimitive
        require(
            tmux.isString &&
                tmux.content.isNotEmpty() &&
                tmux.content.none(Char::isWhitespace) &&
                tmux.content.lowercase() !in setOf("unknown", "missing"),
        ) {
            "tmuxVersion must identify the captured release, got $tmux"
        }
    }

    private fun recordings(): List<File> {
        val roots =
            night?.let(::listOf)
                ?: reading.mapNotNull {
                    javaClass.classLoader!!.getResource("programs/${it.id}")?.let { resource ->
                        File(resource.toURI())
                    }
                }
        val files = roots.flatMap { it.listFiles()!!.toList() }
        return files
            .filter { it.name.endsWith(".json") && it.name != "results.json" }
            .sortedBy { it.name }
    }

    /**
     * Checks every recording. Each failure, including a recording that can't be read or replayed,
     * is one line that starts with the file's name, so a caller can map it to its program. With the
     * bundled recordings, every plugin that requires an input recording must have one. With a
     * recording directory, only the programs that its `results.json` lists must have one, and a
     * listed program whose recordings are missing or unusable fails.
     */
    fun checkEachRecording() {
        val plugins = inputRecordingPlugins(night)
        val failures = mutableListOf<String>()
        val checked =
            recordings().filter { file ->
                try {
                    check(file, failures, plugins)
                } catch (error: Exception) {
                    // One line, as every failure is.
                    failures +=
                        "${file.name}: unreadable: ${error.toString().lineSequence().first()}"
                    false
                }
            }
        val represented =
            checked
                .map { file ->
                    val program =
                        Json.parseToJsonElement(file.readText())
                            .jsonObject
                            .getValue("program")
                            .jsonPrimitive
                            .content
                    plugins.first { it.id == program || program in it.commands }.id
                }
                .toSet()
        failures += missingInputRecordingFailures(plugins, represented)
        assertTrue(failures.joinToString("\n"), failures.isEmpty())
    }

    // Returns whether [file] is a recording of a plugin in [plugins], and adds each difference it
    // finds to [failures].
    private fun check(
        file: File,
        failures: MutableList<String>,
        plugins: List<ProgramPlugin>,
    ): Boolean {
        val recording = Json.parseToJsonElement(file.readText()).jsonObject
        fun string(key: String) = recording.getValue(key).jsonPrimitive.content
        val plugin =
            plugins.firstOrNull { it.id == string("program") || string("program") in it.commands }
                ?: return false
        validateHeader(recording)
        // What the recording expects: the input that the plugin must read before the cursor, or
        // only its end ([tail],
        // for a program that shows only the end); that nothing is being edited (a null input,
        // [keys]); the text that
        // copying the rows of the text must give; or the text that the program's own copy must put
        // on the clipboard.
        val expect = recording.getValue("expect").jsonObject
        val input = expect["input"]?.jsonPrimitive?.contentOrNull
        val keys = "input" in expect && input == null
        val tail = expect["tail"]?.jsonPrimitive?.contentOrNull == "true"
        val copy = expect["copy"]?.jsonPrimitive?.contentOrNull
        val clipboard = expect["clipboard"]?.jsonPrimitive?.contentOrNull
        if (input == null && !keys && copy == null && clipboard == null) return false
        fun check(what: String, expected: Any?, actual: Any?) {
            // Each failure is one line, so a copy's line breaks are escaped.
            fun shown(value: Any?) = "$value".replace("\\", "\\\\").replace("\n", "\\n")
            if (expected != actual)
                failures +=
                    "${file.name}: $what: expected ${shown(expected)}, read ${shown(actual)}"
        }
        val command = string("command")
        val title = string("title")
        val rows = recording.getValue("height").jsonPrimitive.int
        val columns = recording.getValue("width").jsonPrimitive.int
        val copies = mutableListOf<String>()
        val terminal =
            TerminalEmulatorFactory.create(
                initialRows = rows,
                initialCols = columns,
                onClipboardCopy = { copies += it },
            )
        try {
            terminal.batchForTesting {
                writeInput(TmuxPassthrough().filter(Base64.getDecoder().decode(string("output"))))
            }
            // termlib hands copies to the main looper.
            shadowOf(Looper.getMainLooper()).idle()
            val screen = terminal.screenViewForTesting()
            // libvterm must show what tmux showed. tmux's capture ends with a line break, and keeps
            // a tab that a
            // program moved the cursor with, which libvterm shows as the cells that the tab passed.
            check(
                "the screen",
                recording.getValue("screen").jsonArray.take(rows).map {
                    expandTabs(it.jsonPrimitive.content).trimEnd()
                },
                (0 until rows).map { screen.text(it).trimEnd() },
            )
            check(
                "the cursor",
                recording.getValue("cursor").jsonArray.map { it.jsonPrimitive.int },
                listOf(screen.cursorColumn, screen.cursorRow),
            )
            recognises(
                plugin,
                command,
                title,
                screen,
                boxed = input != null && plugin.inputInBox,
                ::check,
            )
            val read = plugin.input(screen)
            if (keys) check("the input", ProgramInput.Keys, read)
            if (input != null && !tail) check("the input", ProgramInput.Line(input), read)
            // Part of the input's end, including at least its whole last word, and nothing else.
            if (input != null && tail) {
                val end = (read as? ProgramInput.Line)?.beforeCursor
                check(
                    "the input's end",
                    end?.takeIf { input.endsWith(it) && it.endsWith(input.substringAfterLast(' ')) }
                        ?: "an end of $input",
                    end,
                )
            }
            // Copy the rows from the one where the expected text starts, one more row each time.
            // One of these copies
            // must give the text.
            if (copy != null) {
                val first = (0 until rows).firstOrNull { screen.text(it).startsWith(copy.take(16)) }
                val copies =
                    if (first == null) emptyList()
                    else
                        (first until rows).map {
                            plugin.copy(terminal.selectedRowsForTesting(first..it))
                        }
                check("the copy", copy, copies.firstOrNull { it == copy } ?: copies.firstOrNull())
            }
            if (clipboard != null) check("the clipboard", listOf(clipboard), copies)
        } finally {
            terminal.close()
        }
        return true
    }

    /**
     * Checks that [plugin], whose program the recording is of, recognizes its pane. [PanePrograms]
     * must choose it from the recorded [command], [title], and [screen] together. Each signal that
     * the plugin declares must identify it alone: the command, the title, and, for a [boxed] input,
     * the program's box. No other plugin's title or box may match. Under a command that names no
     * program (npm's `node`, a version number on macOS, or `ssh`), a title left from before must
     * not identify it, but its box or a fresh title must. Under a shell, only its framed box may.
     */
    private fun recognises(
        plugin: ProgramPlugin,
        command: String,
        title: String,
        screen: TerminalScreenView,
        boxed: Boolean,
        check: (String, Any?, Any?) -> Unit,
    ) {
        fun resolve(command: String, stale: Boolean = false): String? {
            val programs = PanePrograms(Programs.all) { true }
            if (stale) programs.report(mapOf(1uL to PaneFacts("zsh", title, false)))
            programs.report(mapOf(1uL to PaneFacts(command, title, false)))
            programs.observe(1u, screen)
            return programs.plugin(1u)?.id
        }
        check("the plugin", plugin.id, resolve(command))
        // npm runs some programs under `node`, which names no program. Every other recorded command
        // is the program's
        // own name.
        if (command != "node")
            check(
                "the plugin by its name",
                plugin.id,
                Programs.detect(PaneFacts(command, "host", false), PaneEvidence(), Programs.all)
                    ?.id,
            )
        val ownTitle = plugin.setsTitle(title)
        if (plugin.titles != null) check("its title", true, ownTitle)
        if (boxed)
            check(
                "its box",
                true,
                plugin.recognises(screen) || plugin === Codex && plugin.resembles(screen),
            )
        for (other in Programs.all - plugin) {
            check("${other.id}'s title", false, other.setsTitle(title))
            check("${other.id}'s box", false, other.recognises(screen) || other.resembles(screen))
        }
        val shown = plugin.recognises(screen) || plugin.resembles(screen)
        for (host in listOf("node", "2.1.322", "ssh")) for (stale in listOf(false, true)) {
            val expected = if (shown || !stale && ownTitle) plugin.id else null
            check(
                "the plugin under $host${if (stale) ", its title left" else ""}",
                expected,
                resolve(host, stale),
            )
        }
        check(
            "the plugin under bash",
            if (plugin.recognises(screen)) plugin.id else "bash",
            resolve("bash"),
        )
    }

    // Returns [row] with each tab expanded to spaces up to the next tab stop, every 8 cells.
    private fun expandTabs(row: String) = buildString {
        for (char in row) if (char == '\t') do append(' ') while (length % 8 != 0) else append(char)
    }
}
