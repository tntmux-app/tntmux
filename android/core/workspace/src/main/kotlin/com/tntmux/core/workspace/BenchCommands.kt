package com.tntmux.core.workspace

import com.tntmux.core.model.CollectionCodec
import com.tntmux.core.model.DesktopViewport
import com.tntmux.core.model.MAX_SAVED_NAME
import com.tntmux.core.model.SavedCollection
import com.tntmux.core.model.SavedPreferences
import com.tntmux.core.model.SavedTile
import com.tntmux.core.model.TerminalGrid
import com.tntmux.core.model.TileRect
import com.tntmux.core.model.TileTextSize
import com.tntmux.core.model.raised
import java.util.Base64
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * `dumpsys activity service …WorkspaceService --bench …`: the benchmark suite's hooks
 * (docs/benchmarking.md, "The app's bench commands").
 * - Only the shell can reach them: `dump` needs `android.permission.DUMP`.
 * - They act only as a user could on screen and never create hosts or credentials.
 * - Replies hold tile and window ids and states, never names. Tiles are named by their tmux window
 *   id, which the suite reads from tmux.
 */
sealed interface BenchCommand {
    data object Tiles : BenchCommand

    data object Status : BenchCommand
}

/** A bench command that changes the workspace: queued, with its outcome in `--bench status`. */
sealed interface BenchAction : BenchCommand {
    data class Layout(val layout: BenchLayout) : BenchAction

    data class Window(val tileId: String, val windowId: ULong) : BenchAction

    data class Focus(val tileId: String?) : BenchAction

    data class Fullscreen(val tileId: String?) : BenchAction

    /**
     * The desktop holding exactly a tile for each window of [session] on the saved host shown as
     * [host].
     */
    data class Seed(val host: String, val session: String) : BenchAction
}

/** The desktop's camera, focus and each tile's bounds, grid and text size, by window id. */
data class BenchLayout(
    val viewport: DesktopViewport,
    val focus: ULong?,
    val fullscreen: Boolean,
    val tiles: Map<ULong, BenchTile>,
    /**
     * Settings' whole-pixel rows for the run, or null to leave them (the runner sets them whenever
     * a build has them).
     */
    val wholePixelRows: Boolean? = null,
) {
    init {
        require(!fullscreen || focus != null) { "Fullscreen needs a focused window" }
    }
}

data class BenchTile(val bounds: TileRect, val grid: TerminalGrid, val fontDp: Float)

@Serializable
private data class LayoutJson(
    val x: Float,
    val y: Float,
    val zoom: Float,
    val focus: Long? = null,
    val fullscreen: Boolean = false,
    val tiles: List<TileJson> = emptyList(),
    val wholePixelRows: Boolean? = null,
)

@Serializable
private data class TileJson(
    val window: Long,
    val x: Float,
    val y: Float,
    val width: Float,
    val height: Float,
    val cols: Int,
    val rows: Int,
    val fontDp: Float,
)

object BenchCommands {
    const val USAGE =
        "bench: tiles | status | layout BASE64_JSON | window TILE WINDOW | focus TILE|none | " +
            "fullscreen TILE|off | seed HOST SESSION\n"
    private val json = Json

    /** The command in [args], null when they are not a bench command; malformed ones throw. */
    fun parse(args: List<String>): BenchCommand? {
        if (args.firstOrNull() != "--bench") return null
        val rest = args.drop(1)
        fun arity(count: Int) = require(rest.size == count + 1) { "Wrong number of arguments" }
        return when (rest.firstOrNull()) {
            "tiles" -> BenchCommand.Tiles.also { arity(0) }
            "status" -> BenchCommand.Status.also { arity(0) }
            "layout" -> {
                arity(1)
                BenchAction.Layout(layout(rest[1]))
            }
            "window" -> {
                arity(2)
                BenchAction.Window(tile(rest[1]), window(rest[2]))
            }
            "focus" -> {
                arity(1)
                BenchAction.Focus(rest[1].takeUnless { it == "none" }?.let(::tile))
            }
            "fullscreen" -> {
                arity(1)
                BenchAction.Fullscreen(rest[1].takeUnless { it == "off" }?.let(::tile))
            }
            "seed" -> {
                arity(2)
                BenchAction.Seed(name(rest[1]), name(rest[2]))
            }
            else -> throw IllegalArgumentException("Unknown bench command")
        }
    }

    /** The reply to a malformed bench command. */
    fun usage(error: IllegalArgumentException) = "bench: ${error.message}\n$USAGE"

    /**
     * A layout from base64 JSON: {x, y, zoom, focus?, fullscreen?, wholePixelRows?, tiles:
     * [{window, x, y, width, height, cols, rows, fontDp}]}.
     */
    fun layout(encoded: String): BenchLayout {
        val text =
            try {
                Base64.getDecoder().decode(encoded).decodeToString(throwOnInvalidSequence = true)
            } catch (error: IllegalArgumentException) {
                throw IllegalArgumentException("Layout is not base64", error)
            } catch (error: java.nio.charset.CharacterCodingException) {
                throw IllegalArgumentException("Layout is not UTF-8", error)
            }
        val value =
            try {
                json.decodeFromString<LayoutJson>(text)
            } catch (error: kotlinx.serialization.SerializationException) {
                throw IllegalArgumentException("Layout is not valid JSON", error)
            }
        val tiles =
            value.tiles.associate { tile ->
                require(tile.fontDp > 0f) { "Invalid text size" }
                // The largest grid a tile sends (WindowSizing.requestGrid).
                require(tile.cols <= 512 && tile.rows <= 256) { "Grid too large" }
                window(tile.window) to
                    BenchTile(
                        TileRect(tile.x, tile.y, tile.width, tile.height),
                        TerminalGrid(tile.cols, tile.rows),
                        tile.fontDp,
                    )
            }
        require(tiles.size == value.tiles.size) { "Duplicate windows" }
        return BenchLayout(
            DesktopViewport(value.x, value.y, value.zoom),
            value.focus?.let(::window),
            value.fullscreen,
            tiles,
            value.wholePixelRows,
        )
    }

    /**
     * The `--bench status` reply: the latest action's outcome, the failed-action count, and whether
     * whole-pixel rows are on, which tells the runner this build takes them in a layout.
     */
    fun status(latest: String, failures: Int, saved: SavedPreferences?): String =
        "${latest}failures $failures\n" +
            saved?.let { "wholePixelRows ${if (it.wholePixelRows) "on" else "off"}\n" }.orEmpty()

    /** One line per tile on the desktop: id, window, state, and grid. No names. */
    fun tiles(collection: CollectionCoordinator): String {
        val saved = collection.state.value.saved ?: return "workspace not loaded\n"
        return saved.tiles
            .joinToString("") { tile ->
                val state = collection.controller(tile.id)?.state?.value?.benchName ?: "offline"
                val grid = tile.grid?.let { "${it.columns}x${it.rows}" } ?: "-"
                "${tile.id} window=${tile.windowId ?: "-"} state=$state grid=$grid\n"
            }
            .ifEmpty { "no tiles\n" }
    }

    private fun tile(value: String) = value.also {
        require(it.isNotBlank() && it.length <= 64) { "Invalid tile" }
    }

    private fun window(value: String) =
        value.removePrefix("@").toULongOrNull() ?: throw IllegalArgumentException("Invalid window")

    private fun window(value: Long) = value.also { require(it >= 0) { "Invalid window" } }.toULong()

    private fun name(value: String) = value.also {
        require(it.isNotBlank() && it.length <= MAX_SAVED_NAME) { "Invalid name" }
    }
}

/** Runs this action through the same coordinator commands the screen uses. */
suspend fun BenchAction.run(collection: CollectionCoordinator): Boolean {
    fun existing(tileId: String) = tileId.also { id ->
        val saved = collection.state.value.saved
        require(saved?.tiles?.any { it.id == id } == true) { "Unknown tile" }
    }
    return when (this) {
        is BenchAction.Layout -> collection.applyBenchLayout(layout).await()
        is BenchAction.Window -> collection.switchWindow(existing(tileId), windowId).await()
        is BenchAction.Focus ->
            (tileId?.let { collection.focus(existing(it)) } ?: collection.clearFocus()).await()
        is BenchAction.Fullscreen -> collection.fullscreen(tileId?.let(::existing)).await()
        is BenchAction.Seed -> collection.benchSeed(host, session)
    }
}

/**
 * The benchmark suite's seed ([BenchCommands]): the desktop holding a tile for each window of
 * [sessionName] on the saved host shown as [hostName]. Missing ones open, and then the desktop's
 * other tiles close. After a tmux server restart the old tiles are rebound, so sessions stay open
 * throughout, and with them the service these commands run in. The shell passes the names in; no
 * reply repeats them.
 */
internal suspend fun CollectionCoordinator.benchSeed(
    hostName: String,
    sessionName: String,
): Boolean {
    val target =
        hosts.snapshot().hosts.firstOrNull {
            it.displayName == hostName || it.address == hostName
        } ?: throw IllegalArgumentException("No saved host by that name")
    val session =
        sessions.listSessions(target).firstOrNull { it.name == sessionName }
            ?: throw IllegalArgumentException("No session by that name")
    val server = requireNotNull(session.identity) { "Refresh the session listing before opening" }
    // The tile that open would reuse for a window: the same saved host and tmux server.
    fun SavedTile.shows(window: ULong) =
        windowId == window &&
            hostId == target.id &&
            identity.serverPid == server.serverPid &&
            identity.serverStarted == server.serverStarted
    val gathered =
        session.windowList.all { window ->
            val tiles = state.value.saved?.tiles ?: return false
            val existing = tiles.firstOrNull { it.shows(window.id) }
            // A restarted server reuses session and window ids: the old tile holding them is the
            // window's saved owner, so open rebinds it rather than adding a second one.
            val stale = tiles.firstOrNull {
                Triple(it.hostId, it.sessionId, it.windowId) ==
                    Triple(target.id, session.id, window.id)
            }
            existing != null || open(target, session, window.id, stale?.id, window.name).await()
        }
    return gathered &&
        (state.value.saved?.tiles ?: return false)
            .filter { tile -> session.windowList.none { tile.shows(it.id) } }
            .all { closeTile(it.id).await() }
}

/** Bench layouts hide the key row and can select whole-pixel rendering. */
fun SavedPreferences.withBenchLayout(layout: BenchLayout): SavedPreferences =
    copy(keysWithoutKeyboard = false, wholePixelRows = layout.wholePixelRows ?: wholePixelRows)

/** `--bench status` after action [id]: `ok`, or `failed` with the refusal or error. */
suspend fun benchOutcome(id: Int, refusal: () -> String?, action: suspend () -> Boolean): String =
    try {
        if (action()) "ok $id\n" else "failed $id: ${refusal() ?: "refused"}\n"
    } catch (error: CancellationException) {
        // Only this coroutine's own cancellation propagates; a cancelled command is a failure.
        currentCoroutineContext().ensureActive()
        "failed $id: cancelled\n"
    } catch (error: Exception) {
        "failed $id: ${error.message ?: error::class.simpleName}\n"
    }

/**
 * [layout] applied to the desktop: its camera, the focus, fullscreen, and each named tile's bounds,
 * grid, and text size. A window without a tile on the desktop is refused.
 */
fun SavedCollection.withBenchLayout(layout: BenchLayout): SavedCollection {
    val byWindow = tiles.mapNotNull { tile -> tile.windowId?.let { it to tile } }.toMap()
    require(byWindow.keys.containsAll(layout.tiles.keys)) {
        "A layout window has no tile on the desktop"
    }
    val focused =
        layout.focus?.let {
            requireNotNull(byWindow[it]) { "The focused window has no tile on the desktop" }.id
        }
    val placed =
        copy(
            viewport = layout.viewport,
            tiles =
                tiles.map { tile ->
                    val bench = tile.windowId?.let(layout.tiles::get)
                    if (bench == null) tile
                    else
                        tile.copy(
                            bounds = bench.bounds,
                            grid = bench.grid,
                            textSize = TileTextSize(bench.fontDp, bench.grid),
                        )
                },
            focusedTileId = focused,
            fullscreenTileId = focused.takeIf { layout.fullscreen },
        )
    // Focus raises its tile, as focusing on screen does.
    return CollectionCodec.validate(focused?.let(placed::raised) ?: placed)
}

/**
 * The state's name in `--bench tiles`, which the bench reads. It's spelled out, since R8 strips the
 * class metadata that `simpleName` reads a nested class's name from.
 */
internal val TerminalUiState.benchName: String
    get() =
        when (this) {
            TerminalUiState.Attaching -> "Attaching"
            is TerminalUiState.TrustPrompt -> "TrustPrompt"
            is TerminalUiState.HardFail -> "HardFail"
            is TerminalUiState.Live -> "Live"
            is TerminalUiState.Reconnecting -> "Reconnecting"
            is TerminalUiState.Closed -> "Closed"
            is TerminalUiState.Failed -> "Failed"
        }
