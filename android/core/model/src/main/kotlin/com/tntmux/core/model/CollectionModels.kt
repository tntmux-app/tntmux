package com.tntmux.core.model

import com.tntmux.core.model.text.isDisplaySafe
import kotlinx.serialization.Serializable

/** No credentials, terminal contents or native handles belong in this record. */
@Serializable
data class SavedTile(
    val id: String,
    val hostId: String,
    val hostFingerprint: String,
    val sessionId: ULong,
    val identity: SessionTargetIdentity,
    val windowId: ULong? = null,
    val paneId: ULong? = null,
    val grid: TerminalGrid? = null,
    val bounds: TileRect? = null,
    val textSize: TileTextSize? = null,
    /** Last explicitly chosen names: offline labels only, never routing keys. */
    val sessionName: String? = null,
    val windowName: String? = null,
    /** The user's own prefix for this tile's title, so they remember what it is for. */
    val label: String? = null,
    /** The tile's own title bar color, "#RRGGBB": over its session's and connection's. */
    val barColor: String? = null,
) {
    init {
        require(textSize == null || grid != null)
    }
}

const val MAX_SAVED_NAME = 160
const val MAX_TILE_LABEL = 40

/** A saved label is trimmed, non-empty, short and display-safe. */
internal fun validTileLabel(label: String) =
    label.isNotEmpty() &&
        label.trim() == label &&
        label.length <= MAX_TILE_LABEL &&
        label.isDisplaySafe()

/**
 * A name worth remembering for offline labels; anything a save would reject is forgotten instead.
 */
fun rememberedName(name: String?): String? =
    name?.trim()?.takeIf { it.isNotEmpty() && it.length <= MAX_SAVED_NAME && it.isDisplaySafe() }

/**
 * A tmux session's title bar color, by its connection's id and its [rememberedName], so it outlasts
 * a reboot: over its connection's color, under a tile's own. Every field has a default, so an entry
 * missing one is dropped as invalid, never fatal.
 */
@Serializable
data class SessionBarColor(
    val hostId: String = "",
    val session: String = "",
    val color: String = "",
) {
    internal fun valid() =
        hostId.isNotBlank() && rememberedName(session) == session && validBarColor(color)
}

const val MAX_SESSION_COLORS = 256

/** Writes are strict: each entry valid, one per session, no more than [MAX_SESSION_COLORS]. */
internal fun validSessionColors(colors: List<SessionBarColor>): Boolean =
    colors.size <= MAX_SESSION_COLORS &&
        colors.distinctBy { it.hostId to it.session }.size == colors.size &&
        colors.all { it.valid() }

/**
 * Another build's entries, or a hand edit's: colors normalized, the invalid skipped and a session's
 * first kept, never fatal.
 */
internal fun readableSessionColors(colors: List<SessionBarColor>): List<SessionBarColor> =
    colors
        .map { it.copy(color = barHex(it.color) ?: it.color) }
        .filter { it.valid() }
        .distinctBy { it.hostId to it.session }
        .take(MAX_SESSION_COLORS)

const val COLLECTION_SCHEMA = 3

@Serializable
data class SavedCollection(
    val schema: Int = COLLECTION_SCHEMA,
    val tiles: List<SavedTile> = emptyList(),
    val viewport: DesktopViewport? = null,
    val focusedTileId: String? = null,
    val autoResume: Boolean = true,
    val fullscreenTileId: String? = null,
    /** Title bar colors by tmux session. */
    val sessionColors: List<SessionBarColor> = emptyList(),
)
