package com.tntmux.core.workspace

import com.tntmux.core.input.ExtraKey
import com.tntmux.core.input.ExtraKeyCatalog
import com.tntmux.core.input.ExtraKeyGroup
import com.tntmux.core.input.MAX_EXTRA_KEYS
import com.tntmux.core.input.MacroKey
import com.tntmux.core.input.SavedMacro
import com.tntmux.core.input.TerminalModifier
import com.tntmux.core.input.canAddMacro
import com.tntmux.core.input.macroLabelProblem
import com.tntmux.core.input.macroTextProblem
import com.tntmux.core.input.macros
import com.tntmux.core.input.moved
import com.tntmux.core.input.newMacroId
import com.tntmux.core.input.readableMacros
import com.tntmux.core.input.rowsOf
import com.tntmux.core.input.toggled
import com.tntmux.core.input.typedMacroText
import com.tntmux.core.input.validMacros
import com.tntmux.core.input.withMacro
import com.tntmux.core.model.PreferencesCodec
import com.tntmux.core.model.SavedPreferences
import com.tntmux.core.testing.CollectionFixture
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class WorkspaceExtraKeysTest {
    @Test
    fun rowSplitsEditorDraftsVisibilityAndSummaryFollowTheRowRules() {
        val keys = ExtraKeyCatalog.resolve(null, emptyList())
        assertEquals(listOf(keys.take(7), keys.drop(7)), keys.rowsOf(2))
        assertEquals(listOf(keys), keys.rowsOf(1))
        assertEquals(listOf(listOf(1, 2), listOf(3)), listOf(1, 2, 3).rowsOf(2))
        assertEquals(listOf(listOf(1)), listOf(1).rowsOf(2))
        assertEquals(listOf(emptyList<Int>()), emptyList<Int>().rowsOf(2))
        val draft = listOf(ExtraKey.ESCAPE, ExtraKey.TAB, TerminalModifier.CTRL)
        assertEquals(listOf(ExtraKey.ESCAPE, TerminalModifier.CTRL), draft.toggled(ExtraKey.TAB))
        assertEquals(draft + ExtraKey.F5, draft.toggled(ExtraKey.F5))
        assertEquals(
            listOf(ExtraKey.TAB, ExtraKey.ESCAPE, TerminalModifier.CTRL),
            draft.moved(1, -1),
        )
        assertEquals(
            listOf(ExtraKey.TAB, TerminalModifier.CTRL, ExtraKey.ESCAPE),
            draft.moved(0, 5),
        )
        assertEquals(draft, draft.moved(0, -1))
    }

    @Test
    fun macrosAreRowKeysThatTypeTheirSavedText() {
        // What a macro may be: a key's label and the text it types.
        assertEquals("A key needs a label.", macroLabelProblem(" "))
        assertEquals("At most 12 characters.", macroLabelProblem("x".repeat(13)))
        assertNull(macroLabelProblem("x".repeat(12)))
        assertEquals("No spaces at the ends, and no line breaks.", macroLabelProblem(" gs"))
        assertEquals("No spaces at the ends, and no line breaks.", macroLabelProblem("g\ts"))
        assertNull(macroLabelProblem("git st"))
        assertEquals("Enter the text the key types.", macroTextProblem(""))
        assertEquals("At most 1024 characters.", macroTextProblem("x".repeat(1025)))
        assertNull(macroTextProblem(" git status\n"))
        // Its key is among the row's, by its id; a macro the row lacks, or an id with no macro,
        // shows nothing.
        val gs = SavedMacro("macro_1", "gs", "git status\n")
        val saved =
            SavedPreferences(
                extraKeys = listOf("esc", "macro_1", "macro_9"),
                extraKeyRows = 1,
                extraKeyMacros = listOf(gs, gs.copy(id = "macro_2")),
            )
        assertEquals(listOf(ExtraKey.ESCAPE, MacroKey(gs)), saved.rowKeys())
        assertEquals(listOf(gs), saved.rowKeys().macros())
        assertEquals(
            listOf("gs", "macro_1"),
            MacroKey(gs).let { listOf(it.label, it.id) },
        )
        assertEquals(ExtraKeyGroup.MACROS, MacroKey(gs).group)
        // The editor's draft: a new macro goes last with the next id, an edit keeps its place, a
        // gone one changes nothing.
        assertEquals("macro_1", newMacroId(listOf(ExtraKey.ESCAPE)))
        val one = listOf(ExtraKey.ESCAPE).withMacro(null, "gs", "git status\n")
        assertEquals(listOf(ExtraKey.ESCAPE, MacroKey(gs)), one)
        val two = one.withMacro(null, "ll", "ls -l\n")
        assertEquals(MacroKey(SavedMacro("macro_2", "ll", "ls -l\n")), two.last())
        assertEquals(
            listOf(ExtraKey.ESCAPE, MacroKey(gs.copy(label = "st", text = "git st\n")), two.last()),
            two.withMacro("macro_1", "st", "git st\n"),
        )
        assertEquals(two, two.withMacro("macro_7", "x", "y"))
        assertEquals("macro_3", newMacroId(two))
        assertEquals("the highest, not the last", "macro_3", newMacroId(two.reversed()))
        assertTrue(two.canAddMacro())
        assertFalse(List(MAX_EXTRA_KEYS) { ExtraKey.ESCAPE }.canAddMacro())
        // Typed, a line break however written is Enter.
        assertEquals("a\rb\rc\r", typedMacroText("a\r\nb\nc\r"))
        // Writes are strict; reads skip another build's macros, and an id's first wins.
        assertEquals(saved, PreferencesCodec.decode(PreferencesCodec.encode(saved)))
        val encoded = PreferencesCodec.encode(SavedPreferences()).decodeToString()
        assertTrue(encoded.contains("\"extraKeyMacros\":[]"))
        assertEquals(
            SavedPreferences(),
            PreferencesCodec.decode(
                encoded.replace(",\"extraKeyMacros\":[]", "").encodeToByteArray(),
            ),
        )
        val many = List(MAX_EXTRA_KEYS + 1) { gs.copy(id = "macro_${it + 1}") }
        for (invalid in
            listOf(
                listOf(gs, gs.copy(label = "g2")),
                listOf(gs.copy(id = "m1")),
                listOf(gs.copy(id = "macro_0")),
                listOf(gs.copy(label = "")),
                listOf(gs.copy(text = "")),
                many,
            )) {
            assertFalse(validMacros(invalid))
            assertThrows(IllegalArgumentException::class.java) {
                PreferencesCodec.encode(SavedPreferences(extraKeyMacros = invalid))
            }
        }
        val newer =
            encoded.replace(
                "\"extraKeyMacros\":[]",
                "\"extraKeyMacros\":[" +
                    "{\"id\":\"macro_1\",\"label\":\"gs\",\"text\":\"git status\\n\"},{\"id\":\"macro_1\",\"label\":\"x\",\"text\":\"y\"}," +
                    "{\"id\":\"macro_2\",\"label\":\"\",\"text\":\"y\"},{\"id\":\"keys_3\",\"label\":\"z\",\"text\":\"y\"}]",
            )
        assertEquals(listOf(gs), PreferencesCodec.decode(newer.encodeToByteArray()).extraKeyMacros)
        assertEquals(many.take(MAX_EXTRA_KEYS), readableMacros(many))
    }

    @Test
    fun rowSettingIsOneAcknowledgedWriteVisibleOnFailureAndRefusedDuringExit() = runTest {
        val f = CollectionFixture(this)
        f.owner.foregroundEntry()
        runCurrent()
        val writes = f.preferences.writes
        val gs = SavedMacro("macro_1", "gs", "git status\n")
        val saved =
            f.owner.settings.update {
                it.copy(
                    extraKeys = listOf("esc", "f1", "macro_1"),
                    extraKeyRows = 1,
                    extraKeyMacros = listOf(gs),
                )
            }
        runCurrent()
        assertTrue(saved.await())
        assertEquals(listOf("esc", "f1", "macro_1"), f.preferences.saved.extraKeys)
        assertEquals(1, f.preferences.saved.extraKeyRows)
        assertEquals(listOf(gs), f.preferences.saved.extraKeyMacros)
        assertEquals(
            listOf(ExtraKey.ESCAPE, ExtraKey.F1, MacroKey(gs)),
            f.preferences.saved.rowKeys(),
        )
        assertEquals(f.preferences.saved, f.owner.settings.state.value.preferences)
        assertEquals(writes + 1, f.preferences.writes)
        f.preferences.writeFailure = IllegalStateException("disk full")
        val failed =
            f.owner.settings.update {
                it.copy(extraKeys = null, extraKeyRows = 2, extraKeyMacros = emptyList())
            }
        runCurrent()
        assertFalse(failed.await())
        assertEquals("disk full", f.owner.state.value.error)
        assertEquals(
            listOf("esc", "f1", "macro_1"),
            f.owner.settings.state.value.preferences.extraKeys,
        )
        f.preferences.writeFailure = null
        // An invalid row is a failed save, never a partial one.
        assertFalse(
            f.owner.settings
                .update {
                    it.copy(
                        extraKeys = listOf("esc"),
                        extraKeyRows = 3,
                        extraKeyMacros = emptyList(),
                    )
                }
                .also { runCurrent() }
                .await(),
        )
        assertFalse(
            f.owner.settings
                .update {
                    it.copy(
                        extraKeys = listOf("esc"),
                        extraKeyRows = 1,
                        extraKeyMacros = listOf(gs.copy(label = "")),
                    )
                }
                .also { runCurrent() }
                .await(),
        )
        assertEquals(1, f.preferences.saved.extraKeyRows)
        f.repo.writeGate = CompletableDeferred()
        f.repo.gateOnWrite = f.repo.writes + 1
        // A stalled Exit keeps admission closed, including for a setter queued behind its write.
        f.owner.exit()
        runCurrent()
        advanceTimeBy(6_000)
        runCurrent()
        assertTrue(f.owner.state.value.exiting)
        val refused =
            f.owner.settings.update {
                it.copy(extraKeys = null, extraKeyRows = 2, extraKeyMacros = emptyList())
            }
        runCurrent()
        f.repo.writeGate!!.complete(Unit)
        runCurrent()
        assertFalse(refused.await())
        assertEquals("Finish Exit before changing the workspace", f.owner.state.value.error)
        assertEquals(listOf("esc", "f1", "macro_1"), f.preferences.saved.extraKeys)
        f.finish()
    }
}
