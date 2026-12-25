package com.tntmux.core.model

import com.tntmux.core.input.MAX_EXTRA_KEYS
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class SavedExtraKeysTest {
    @Test
    fun savedRowRoundTripsOmitsDefaultsAndRejectsMalformedIdsOrRows() {
        val saved =
            SavedPreferences(extraKeys = listOf("f1", "ctrl", "future_key"), extraKeyRows = 1)
        assertEquals(saved, PreferencesCodec.decode(PreferencesCodec.encode(saved)))
        val defaults = PreferencesCodec.encode(SavedPreferences()).decodeToString()
        assertFalse("legacy builds never see a null row", defaults.contains("extraKeys\""))
        val legacy = defaults.replace(",\"extraKeyRows\":2", "")
        assertNotEquals(defaults, legacy)
        assertEquals(SavedPreferences(), PreferencesCodec.decode(legacy.encodeToByteArray()))
        // A newer build's row never makes the workspace unreadable here; writes stay strict.
        val newer =
            defaults.replace(
                "\"extraKeyRows\":2",
                "\"extraKeyRows\":3,\"extraKeys\":[\"esc\",\"Macro-1\",\"esc\",\"f1\"]",
            )
        assertNotEquals(defaults, newer)
        val read = PreferencesCodec.decode(newer.encodeToByteArray())
        assertEquals(listOf("esc", "f1"), read.extraKeys)
        assertEquals(2, read.extraKeyRows)
        assertEquals(
            1,
            PreferencesCodec.decode(
                    defaults
                        .replace("\"extraKeyRows\":2", "\"extraKeyRows\":0")
                        .encodeToByteArray(),
                )
                .extraKeyRows,
        )
        assertEquals(
            MAX_EXTRA_KEYS,
            PreferencesCodec.decode(
                    defaults
                        .replace(
                            "\"extraKeyRows\":2",
                            "\"extraKeyRows\":2,\"extraKeys\":[" +
                                (0..MAX_EXTRA_KEYS).joinToString(",") { "\"k$it\"" } +
                                "]",
                        )
                        .encodeToByteArray(),
                )
                .extraKeys!!
                .size,
        )
        assertEquals(
            emptyList<String>(),
            PreferencesCodec.decode(
                    PreferencesCodec.encode(SavedPreferences(extraKeys = emptyList())),
                )
                .extraKeys,
        )
        assertEquals(
            MAX_EXTRA_KEYS,
            PreferencesCodec.validate(
                    SavedPreferences(extraKeys = (1..MAX_EXTRA_KEYS).map { "k$it" }),
                )
                .extraKeys!!
                .size,
        )
        for (invalid in
            listOf(
                SavedPreferences(extraKeyRows = 0),
                SavedPreferences(extraKeyRows = 3),
                SavedPreferences(extraKeys = listOf("esc", "esc")),
                SavedPreferences(extraKeys = listOf("Esc")),
                SavedPreferences(extraKeys = (0..MAX_EXTRA_KEYS).map { "k$it" }),
            )) assertThrows(invalid.toString(), IllegalArgumentException::class.java) {
            PreferencesCodec.encode(invalid)
        }
    }
}
