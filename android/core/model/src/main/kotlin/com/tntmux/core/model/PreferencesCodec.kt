package com.tntmux.core.model

import com.tntmux.core.input.ExtraKeyCatalog
import com.tntmux.core.input.MAX_EXTRA_KEYS
import com.tntmux.core.input.readableKeyBindings
import com.tntmux.core.input.readableMacros
import com.tntmux.core.input.validKeyBindings
import com.tntmux.core.input.validMacros
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.decodeFromJsonElement

object PreferencesCodec {
    fun validate(value: SavedPreferences): SavedPreferences {
        require(value.schema == PREFERENCES_SCHEMA) {
            "Unsupported preferences schema ${value.schema}"
        }
        require(value.extraKeyRows in 1..2) { "Invalid extra-key rows" }
        require(
            value.extraKeys.orEmpty().let { ids ->
                ids.size <= MAX_EXTRA_KEYS &&
                    ids.distinct().size == ids.size &&
                    ids.all(ExtraKeyCatalog::isValidId)
            },
        ) {
            "Invalid extra keys"
        }
        require(validKeyBindings(value.keyBindings)) { "Invalid keyboard shortcuts" }
        require(validMacros(value.extraKeyMacros)) { "Invalid macros" }
        return value
    }

    fun encode(value: SavedPreferences): ByteArray =
        workspaceJson.encodeToString(validate(value)).encodeToByteArray()

    fun decode(bytes: ByteArray): SavedPreferences = decode(parseWorkspaceDocument(bytes))

    internal fun decode(document: JsonObject): SavedPreferences {
        val value = workspaceJson.decodeFromJsonElement<SavedPreferences>(document)
        // Unknown keys, macros, or frame-rate ranges don't prevent reading the other settings.
        return validate(
            value.copy(
                extraKeyRows = value.extraKeyRows.coerceIn(1, 2),
                extraKeys =
                    value.extraKeys
                        ?.filter(ExtraKeyCatalog::isValidId)
                        ?.distinct()
                        ?.take(MAX_EXTRA_KEYS),
                tileFrameRates = value.tileFrameRates.coerced(),
                windowSizing = value.windowSizing.coerced(),
                keyBindings = readableKeyBindings(value.keyBindings),
                extraKeyMacros = readableMacros(value.extraKeyMacros),
            ),
        )
    }
}
