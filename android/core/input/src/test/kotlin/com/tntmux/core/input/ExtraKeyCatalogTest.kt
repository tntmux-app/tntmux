package com.tntmux.core.input

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ExtraKeyCatalogTest {
    @Test
    fun requestedInputRetentionRejectsEveryBlockingCondition() {
        for (requested in listOf(false, true)) for (focused in listOf(false, true)) for (exiting in
            listOf(false, true)) for (covered in listOf(false, true)) {
            val admitted = retainRequestedInput(requested, focused, exiting, covered)
            if (admitted)
                assertEquals(
                    listOf(true, true, false, false),
                    listOf(requested, focused, exiting, covered),
                )
            else assertTrue(!requested || !focused || exiting || covered)
        }
    }

    @Test
    fun optionalKeysYieldToTwoTerminalRowsAtEveryBoundary() {
        fun rows(
            h: Int,
            w: Int = 400,
            cell: Float = 20.25f,
            configured: Int = 2,
            side: Int = 40,
            keys: Boolean = true,
        ) = extraKeysRows(h, w, 32, cell, 40, configured, side, keys, 36)
        assertEquals(0, rows(112))
        assertEquals(1, rows(113))
        assertEquals(1, rows(152))
        assertEquals(2, rows(153))
        assertEquals(1, rows(1000, configured = 1))
        assertEquals(0, rows(1000, w = 75))
        assertEquals(2, rows(1000, w = 76))
        assertEquals(2, rows(1000, w = 40, keys = false))
        assertEquals(0, rows(1000, w = 39, keys = false))
        assertEquals(0, rows(1000, side = 0, keys = false))
        assertEquals(2, rows(1000, w = 36, side = 0, keys = true))
        assertEquals(0, rows(1000, w = 35, side = 0, keys = true))
        assertEquals(0, rows(1000, side = 400))
        assertEquals(0, rows(-100))
        assertEquals(0, extraKeysRows(100, 100, 32, 20f, 0, 2, 40, true, 36))
        assertEquals(0, rows(1000, configured = 0))
        for (title in listOf(0, 32, 88, 320)) for (cell in listOf(.5f, 16.5f, 33f, 512f)) {
            var previous = 0
            for (height in 0..2000) {
                val count = extraKeysRows(height, 400, title, cell, 110, 2, 40, true, 36)
                assertTrue(count >= previous)
                if (count > 0)
                    assertTrue(height - count * 110 >= title + kotlin.math.ceil(2 * cell).toInt())
                if (count < 2)
                    assertTrue(
                        height - (count + 1) * 110 < title + kotlin.math.ceil(2 * cell).toInt(),
                    )
                previous = count
            }
        }
    }

    @Test
    fun persistedIdsAreStableValidAndResolutionSkipsUnknownOrDuplicateIds() {
        // Ids are persisted: this list may only grow.
        assertEquals(
            listOf(
                "ctrl",
                "alt",
                "shift",
                "esc",
                "tab",
                "enter",
                "bksp",
                "ins",
                "del",
                "up",
                "down",
                "left",
                "right",
                "home",
                "end",
                "pgup",
                "pgdn",
            ) +
                (1..12).map { "f$it" } +
                listOf(
                    "minus",
                    "slash",
                    "pipe",
                    "backslash",
                    "tilde",
                    "backtick",
                    "underscore",
                    "colon",
                    "semicolon",
                    "quote",
                    "dquote",
                    "lt",
                    "gt",
                    "lbrace",
                    "rbrace",
                    "lbracket",
                    "rbracket",
                    "lparen",
                    "rparen",
                    "equals",
                    "plus",
                    "asterisk",
                    "ampersand",
                    "caret",
                    "percent",
                    "dollar",
                    "hash",
                    "at",
                    "bang",
                    "question",
                    "comma",
                    "period",
                ) +
                listOf(
                    "next_window",
                    "prev_window",
                    "split_beside",
                    "split_below",
                    "zoom_pane",
                    "new_window",
                    "next_tile",
                    "prev_tile",
                    "fullscreen",
                    "keyboard",
                    "palette",
                    "paste",
                    "clear_focus",
                ),
            ExtraKeyCatalog.all.map { it.id },
        )
        assertTrue(ExtraKeyCatalog.all.all { ExtraKeyCatalog.isValidId(it.id) })
        assertEquals(ExtraKeyCatalog.all.size, ExtraKeyCatalog.all.map { it.label }.toSet().size)
        assertEquals(
            "macros are the row's own",
            ExtraKeyGroup.entries.toSet() - ExtraKeyGroup.MACROS,
            ExtraKeyCatalog.all.map { it.group }.toSet(),
        )
        assertEquals(ExtraKeyGroup.MODIFIERS, TerminalModifier.SHIFT.group)
        assertEquals(
            listOf(
                "Esc",
                "/",
                "-",
                "Home",
                "↑",
                "End",
                "PgUp",
                "Tab",
                "Ctrl",
                "Alt",
                "←",
                "↓",
                "→",
                "PgDn",
            ),
            ExtraKeyCatalog.resolve(null, emptyList()).map { it.label },
        )
        assertEquals(
            listOf(ExtraKey.F1, TerminalModifier.ALT),
            ExtraKeyCatalog.resolve(listOf("f1", "future_key", "alt", "f1"), emptyList()),
        )
        assertTrue(ExtraKeyCatalog.resolve(emptyList(), emptyList()).isEmpty())
        // The defaults are stored as null so a later build can improve them.
        assertNull(ExtraKeyCatalog.idsFor(ExtraKeyCatalog.resolve(null, emptyList())))
        assertEquals(emptyList<String>(), ExtraKeyCatalog.idsFor(emptyList()))
        assertEquals(
            listOf("esc", "ctrl"),
            ExtraKeyCatalog.idsFor(listOf(ExtraKey.ESCAPE, TerminalModifier.CTRL)),
        )
        for (invalid in listOf("", "Esc", "1up", "a-b", "x".repeat(25), "é")) assertFalse(
            invalid,
            ExtraKeyCatalog.isValidId(invalid),
        )
        assertTrue(ExtraKeyCatalog.isValidId("x".repeat(24)))
    }

    @Test
    fun modifierLatchTapArmsOneKeyLongPressLocksAndKeysSpendOnlyOneShots() {
        val off = ModifierLatch()
        val ctrl = TerminalModifier.CTRL
        assertEquals(0, off.mask)
        assertEquals(LatchState.OFF, off.state(ctrl))
        assertFalse(off.active(ctrl))
        val armed = off.toggled(ctrl, lock = false)
        assertEquals(LatchState.NEXT_KEY, armed.state(ctrl))
        assertEquals(4, armed.mask)
        assertTrue(armed.active(ctrl))
        assertEquals(off, armed.toggled(ctrl, lock = false))
        val locked = armed.toggled(ctrl, lock = true)
        assertEquals(LatchState.LOCKED, locked.state(ctrl))
        assertEquals(4, locked.mask)
        assertEquals(locked, off.toggled(ctrl, lock = true))
        // Either gesture on a locked modifier unlocks it.
        assertEquals(off, locked.toggled(ctrl, lock = false))
        assertEquals(off, locked.toggled(ctrl, lock = true))
        val mixed =
            locked
                .toggled(TerminalModifier.ALT, lock = false)
                .toggled(TerminalModifier.SHIFT, lock = false)
        assertEquals(7, mixed.mask)
        assertEquals(LatchState.LOCKED, mixed.state(ctrl))
        assertEquals(LatchState.NEXT_KEY, mixed.state(TerminalModifier.ALT))
        val spent = mixed.withoutOneShot()
        assertEquals(locked, spent)
        assertEquals(4, spent.mask)
        assertFalse(spent.active(TerminalModifier.SHIFT))
    }
}
