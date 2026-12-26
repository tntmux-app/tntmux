package com.tntmux.core.model

import java.nio.charset.CharacterCodingException
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

private const val MIGRATED_PAGE_GAP = 64f

@Serializable
private data class V2Page(
    val id: String,
    val name: String,
    val viewport: DesktopViewport? = null,
)

internal val workspaceJson = Json {
    encodeDefaults = true
    explicitNulls = false
    ignoreUnknownKeys = true
}

internal fun parseWorkspaceDocument(bytes: ByteArray): JsonObject {
    val text =
        try {
            bytes.decodeToString(throwOnInvalidSequence = true)
        } catch (error: CharacterCodingException) {
            throw IllegalArgumentException("Workspace data is not UTF-8", error)
        }
    return workspaceJson.parseToJsonElement(text).jsonObject
}

/**
 * The layout and any preferences that must reach their own store before the layout is committed.
 */
data class CollectionDocument(
    val layout: SavedCollection,
    val preferencesToMigrate: SavedPreferences? = null,
) {
    companion object {
        fun decode(bytes: ByteArray): CollectionDocument = decode(parseWorkspaceDocument(bytes))

        internal fun decode(root: JsonObject): CollectionDocument {
            var document = root
            // The first format also allowed the schema field to be absent.
            var version =
                document["schema"]?.let { element ->
                    val primitive = element.jsonPrimitive
                    require(!primitive.isString) { "schema must be an integer" }
                    primitive.int
                } ?: 1
            var preferences: SavedPreferences? = null
            while (version != COLLECTION_SCHEMA) {
                document =
                    when (version) {
                        1 -> {
                            preferences =
                                PreferencesCodec.decode(
                                    JsonObject(document + ("schema" to JsonPrimitive(1))),
                                )
                            migrateV1ToV2(document)
                        }
                        2 -> migrateV2ToV3(document)
                        else ->
                            throw IllegalArgumentException("Unsupported collection schema $version")
                    }
                version = document.getValue("schema").jsonPrimitive.int
            }
            return CollectionDocument(CollectionCodec.decode(document), preferences)
        }

        private fun migrateV1ToV2(document: JsonObject): JsonObject {
            val tiles =
                document["tiles"]?.jsonArray.orEmpty().map { element ->
                    val tile = element.jsonObject
                    val host =
                        workspaceJson.decodeFromJsonElement<SavedHost>(requireNotNull(tile["host"]))
                    JsonObject(
                        tile - "host" +
                            mapOf(
                                "hostId" to JsonPrimitive(host.id),
                                "hostFingerprint" to JsonPrimitive(host.connectionFingerprint()),
                            ),
                    )
                }
            return JsonObject(
                document +
                    mapOf(
                        "schema" to JsonPrimitive(2),
                        "tiles" to JsonArray(tiles),
                    ),
            )
        }

        private fun JsonObject.stringOrNull(key: String): String? {
            val element = this[key] ?: return null
            if (element is JsonNull) return null
            val primitive = element.jsonPrimitive
            require(primitive.isString) { "$key must be a string" }
            return primitive.content
        }

        /**
         * Collapses v2's pages onto v3's single desktop: the selected page keeps its coordinates
         * and camera, and each remaining non-empty page moves right as a group past the previous
         * tiles without overlapping.
         */
        private fun migrateV2ToV3(document: JsonObject): JsonObject {
            val pages =
                document["pages"]?.let { element ->
                    element.jsonArray.map { workspaceJson.decodeFromJsonElement<V2Page>(it) }
                } ?: listOf(V2Page("main", "Main"))
            require(pages.isNotEmpty()) { "Keep at least one page" }
            require(pages.map { it.id }.distinct().size == pages.size) { "Duplicate page IDs" }
            require(pages.all { it.id.isNotBlank() && it.name.isNotBlank() }) { "Invalid page" }
            val selectedPageId =
                if ("pageId" in document) document.stringOrNull("pageId") else "main"
            val selectedPage =
                pages.firstOrNull { it.id == selectedPageId }
                    ?: throw IllegalArgumentException("Selected page is missing")
            val pageIds = pages.mapTo(HashSet()) { it.id }

            val rawTiles =
                document["tiles"]?.let { it.jsonArray.map { tile -> tile.jsonObject } }.orEmpty()
            val pageIndices = HashMap<String, Int>()
            val tilesByPage = HashMap<String, MutableList<Pair<Int, TileRect>>>()
            val explicitBounds = BooleanArray(rawTiles.size)
            rawTiles.forEachIndexed { tileIndex, tile ->
                val tilePageId =
                    tile.stringOrNull("pageId") ?: throw IllegalArgumentException("Invalid tile")
                require(tilePageId in pageIds) { "Invalid tile" }
                val perPageIndex = pageIndices.getOrDefault(tilePageId, 0)
                pageIndices[tilePageId] = perPageIndex + 1
                val boundsElement = tile["bounds"]
                val rect =
                    if (boundsElement != null && boundsElement !is JsonNull) {
                        explicitBounds[tileIndex] = true
                        workspaceJson.decodeFromJsonElement<TileRect>(boundsElement)
                    } else {
                        TileRect(perPageIndex * 32f, perPageIndex * 32f)
                    }
                tilesByPage.getOrPut(tilePageId) { ArrayList() }.add(tileIndex to rect)
            }

            val focusedTileId = document.stringOrNull("focusedTileId")
            if (focusedTileId != null) {
                require(
                    rawTiles.any {
                        it.stringOrNull("id") == focusedTileId &&
                            it.stringOrNull("pageId") == selectedPage.id
                    },
                ) {
                    "Focused tile is missing from selected page"
                }
            }

            val nonEmptyPages = pages.filter { tilesByPage[it.id].orEmpty().isNotEmpty() }
            val multiplePagesWithTiles = nonEmptyPages.size > 1
            val finalBounds = HashMap<Int, TileRect>()
            var runningMaxRight: Float? = null
            for (page in listOf(selectedPage) + pages.filter { it.id != selectedPage.id }) {
                val pageTiles = tilesByPage[page.id].orEmpty()
                if (pageTiles.isEmpty()) continue
                val shiftX =
                    runningMaxRight?.let { maxRight ->
                        val minX =
                            pageTiles.fold(Float.POSITIVE_INFINITY) { acc, (_, rect) ->
                                minOf(acc, rect.x)
                            }
                        (maxRight + MIGRATED_PAGE_GAP) - minX
                    } ?: 0f
                var maxRight = runningMaxRight ?: Float.NEGATIVE_INFINITY
                for ((index, rect) in pageTiles) {
                    val placed =
                        if (shiftX == 0f) rect
                        else rect.copy(x = (rect.x + shiftX).coerceIn(-1_000_000f, 1_000_000f))
                    finalBounds[index] = placed
                    maxRight = maxOf(maxRight, placed.right)
                }
                runningMaxRight = maxRight
            }

            val migratedTiles = rawTiles.mapIndexed { index, tile ->
                val stripped = tile - "pageId"
                val writeBounds = multiplePagesWithTiles || explicitBounds[index]
                if (writeBounds) {
                    JsonObject(
                        stripped +
                            ("bounds" to
                                workspaceJson.encodeToJsonElement(finalBounds.getValue(index))),
                    )
                } else {
                    JsonObject(stripped)
                }
            }

            val selectedTiles = tilesByPage[selectedPage.id].orEmpty()
            val viewport =
                if (selectedTiles.isNotEmpty() || rawTiles.isEmpty()) selectedPage.viewport
                else null
            val migrated =
                LinkedHashMap(document - "pages" - "pageId").apply {
                    put("schema", JsonPrimitive(3))
                    put("tiles", JsonArray(migratedTiles))
                    if (viewport != null) {
                        put("viewport", workspaceJson.encodeToJsonElement(viewport))
                    } else {
                        remove("viewport")
                    }
                }
            return JsonObject(migrated)
        }
    }
}
