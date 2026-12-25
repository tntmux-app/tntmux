package com.tntmux.core.model

import com.tntmux.core.model.text.isDisplaySafe
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.decodeFromJsonElement

object CollectionCodec {
    private val fingerprint = Regex("[0-9a-f]{64}")

    fun validate(value: SavedCollection): SavedCollection {
        require(value.schema == COLLECTION_SCHEMA) {
            "Unsupported collection schema ${value.schema}"
        }
        require(value.tiles.map { it.id }.distinct().size == value.tiles.size) {
            "Duplicate tile IDs"
        }
        require(
            value.tiles.all { tile ->
                tile.id.isNotBlank() &&
                    tile.hostId.isNotBlank() &&
                    fingerprint.matches(tile.hostFingerprint) &&
                    (tile.paneId == null || tile.windowId != null)
            },
        ) {
            "Invalid tile"
        }
        require(
            value.tiles.all { tile ->
                listOfNotNull(tile.sessionName, tile.windowName).all {
                    it.length <= MAX_SAVED_NAME && it.isDisplaySafe()
                } && (tile.label == null || validTileLabel(tile.label))
            },
        ) {
            "Invalid tile name"
        }
        require(value.tiles.all { tile -> tile.barColor == null || validBarColor(tile.barColor) }) {
            "Invalid tile color"
        }
        // One tile per window of one tmux server: a restarted server reuses ids from 0, so a tile
        // still bound to the old
        // server's numbers is no duplicate of one bound to the new server's.
        require(
            value.tiles
                .map {
                    listOf(
                        it.hostId,
                        it.identity.serverPid,
                        it.identity.serverStarted,
                        it.sessionId,
                        it.windowId,
                    )
                }
                .distinct()
                .size == value.tiles.size,
        ) {
            "Duplicate window owners"
        }
        require(
            value.focusedTileId == null || value.tiles.any { it.id == value.focusedTileId },
        ) {
            "Focused tile is missing"
        }
        require(value.fullscreenTileId == null || value.fullscreenTileId == value.focusedTileId) {
            "Fullscreen tile must be focused"
        }
        require(validSessionColors(value.sessionColors)) { "Invalid session colors" }
        return value
    }

    fun encode(value: SavedCollection): ByteArray =
        workspaceJson.encodeToString(validate(value)).encodeToByteArray()

    internal fun decode(document: JsonObject): SavedCollection {
        val value = workspaceJson.decodeFromJsonElement<SavedCollection>(document)
        // A label or color from another build can be dropped without losing the tile.
        return validate(
            value.copy(
                tiles =
                    value.tiles.map { tile ->
                        tile.copy(
                            label = tile.label?.takeIf(::validTileLabel),
                            barColor = tile.barColor?.let(::barHex),
                        )
                    },
                sessionColors = readableSessionColors(value.sessionColors),
            ),
        )
    }
}
