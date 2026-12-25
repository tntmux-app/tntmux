package com.tntmux.core.workspace

import com.tntmux.core.model.DesktopViewport
import com.tntmux.core.model.SavedPreferences
import com.tntmux.core.model.TerminalGrid
import com.tntmux.core.model.TileRect
import com.tntmux.core.model.TileTextSize
import com.tntmux.core.model.withTileBounds
import com.tntmux.core.testing.firstContact
import com.tntmux.core.testing.twoTileCollection
import com.tntmux.ffi.CloseReason
import java.util.Base64
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.job
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class BenchCommandsTest {
    private fun encode(json: String) = Base64.getEncoder().encodeToString(json.toByteArray())

    private val tileJson =
        """{"window":3,"x":10,"y":20,"width":400,"height":300,"cols":60,"rows":20,"fontDp":11.5}"""
    private val layoutJson =
        """{"x":1,"y":2,"zoom":1.5,"focus":3,"fullscreen":true,"tiles":[$tileJson]}"""

    private fun refused(vararg args: String): String =
        assertThrows(IllegalArgumentException::class.java) {
                BenchCommands.parse(listOf("--bench", *args))
            }
            .message!!

    @Test
    fun onlyBenchCommandsParse() {
        assertNull(BenchCommands.parse(emptyList()))
        assertNull(BenchCommands.parse(listOf("--json")))
        assertEquals(BenchCommand.Tiles, BenchCommands.parse(listOf("--bench", "tiles")))
        assertEquals(BenchCommand.Status, BenchCommands.parse(listOf("--bench", "status")))
        assertEquals(
            BenchAction.Window("t1", 3u),
            BenchCommands.parse(listOf("--bench", "window", "t1", "@3")),
        )
        assertEquals(
            BenchAction.Window("t1", 4u),
            BenchCommands.parse(listOf("--bench", "window", "t1", "4")),
        )
        assertEquals(BenchAction.Focus("t1"), BenchCommands.parse(listOf("--bench", "focus", "t1")))
        assertEquals(
            BenchAction.Focus(null),
            BenchCommands.parse(listOf("--bench", "focus", "none")),
        )
        assertEquals(
            BenchAction.Fullscreen("t1"),
            BenchCommands.parse(listOf("--bench", "fullscreen", "t1")),
        )
        assertEquals(
            BenchAction.Fullscreen(null),
            BenchCommands.parse(listOf("--bench", "fullscreen", "off")),
        )
        assertEquals(
            BenchAction.Seed("host", "perf"),
            BenchCommands.parse(listOf("--bench", "seed", "host", "perf")),
        )
        val layout =
            BenchCommands.parse(listOf("--bench", "layout", encode(layoutJson)))
                as BenchAction.Layout
        assertEquals(DesktopViewport(1f, 2f, 1.5f), layout.layout.viewport)
    }

    @Test
    fun statusReportsWholePixelRowsOnceTheWorkspaceIsLoaded() {
        assertEquals(
            "ok 3\nfailures 1\nwholePixelRows off\n",
            BenchCommands.status("ok 3\n", 1, SavedPreferences()),
        )
        assertEquals(
            "running 4\nfailures 0\nwholePixelRows on\n",
            BenchCommands.status(
                "running 4\n",
                0,
                SavedPreferences(wholePixelRows = true),
            ),
        )
        assertEquals("none\nfailures 0\n", BenchCommands.status("none\n", 0, null))
    }

    @Test
    fun eachTileStateHasItsClassNameInTheTilesReply() {
        val live = TerminalUiState.Live("bench", 1uL, paused = false)
        val states =
            listOf(
                TerminalUiState.Attaching,
                TerminalUiState.TrustPrompt(firstContact()),
                TerminalUiState.HardFail(
                    "host",
                    22u,
                    "ssh-ed25519",
                    listOf("SHA256:a"),
                    "SHA256:b",
                ),
                live,
                TerminalUiState.Reconnecting(live, staleSinceEpochMillis = 0L, inFlight = false),
                TerminalUiState.Closed(CloseReason.REMOTE_EXIT),
                TerminalUiState.Failed("lost"),
            )
        // The JVM still reads each class's name here, which a release build's R8 output can't.
        for (state in states) assertEquals(state::class.simpleName, state.benchName)
    }

    @Test
    fun malformedCommandsAreRefusedWithAReason() {
        assertEquals("Unknown bench command", refused())
        assertEquals("Unknown bench command", refused("bogus"))
        assertEquals("Wrong number of arguments", refused("tiles", "extra"))
        assertEquals("Wrong number of arguments", refused("status", "extra"))
        assertEquals("Wrong number of arguments", refused("window", "t1"))
        assertEquals("Wrong number of arguments", refused("layout"))
        assertEquals("Wrong number of arguments", refused("focus"))
        assertEquals("Wrong number of arguments", refused("fullscreen"))
        assertEquals("Wrong number of arguments", refused("seed", "host"))
        assertEquals("Unknown bench command", refused("clear"))
        assertEquals("Invalid window", refused("window", "t1", "@x"))
        assertEquals("Invalid tile", refused("focus", " "))
        assertEquals("Invalid tile", refused("fullscreen", "x".repeat(65)))
        assertEquals("Invalid name", refused("seed", " ", "perf"))
        assertEquals("Invalid name", refused("seed", "host", "x".repeat(161)))
        val usage = BenchCommands.usage(IllegalArgumentException("Invalid tile"))
        assertTrue(usage.startsWith("bench: Invalid tile\nbench: tiles | status"))
    }

    @Test
    fun layoutsDecodeIntoValidatedGeometry() {
        val layout = BenchCommands.layout(encode(layoutJson))
        assertEquals(3uL, layout.focus)
        assertTrue(layout.fullscreen)
        assertEquals(
            BenchTile(TileRect(10f, 20f, 400f, 300f), TerminalGrid(60, 20), 11.5f),
            layout.tiles[3uL],
        )
        val plain = BenchCommands.layout(encode("""{"x":0,"y":0,"zoom":1}"""))
        assertNull(plain.focus)
        assertFalse(plain.fullscreen)
        assertTrue(plain.tiles.isEmpty())
        assertNull("no whole-pixel rows in the layout: Settings' stays", plain.wholePixelRows)
        assertEquals(
            true,
            BenchCommands.layout(encode("""{"x":0,"y":0,"zoom":1,"wholePixelRows":true}"""))
                .wholePixelRows,
        )
        assertEquals(
            false,
            BenchCommands.layout(encode("""{"x":0,"y":0,"zoom":1,"wholePixelRows":false}"""))
                .wholePixelRows,
        )
        fun bad(json: String) =
            assertThrows(IllegalArgumentException::class.java) {
                    BenchCommands.layout(encode(json))
                }
                .message
        assertEquals(
            "Layout is not base64",
            assertThrows(IllegalArgumentException::class.java) { BenchCommands.layout("%%%") }
                .message,
        )
        assertEquals(
            "Layout is not UTF-8",
            assertThrows(IllegalArgumentException::class.java) {
                    BenchCommands.layout(
                        Base64.getEncoder()
                            .encodeToString(byteArrayOf(0xff.toByte(), 0xfe.toByte())),
                    )
                }
                .message,
        )
        assertEquals("Layout is not valid JSON", bad("""{"x":0"""))
        assertEquals("Layout is not valid JSON", bad("""{"x":0,"y":0,"zoom":1,"extra":1}"""))
        assertEquals(
            "Duplicate windows",
            bad("""{"x":0,"y":0,"zoom":1,"tiles":[$tileJson,$tileJson]}"""),
        )
        assertEquals(
            "Invalid text size",
            bad("""{"x":0,"y":0,"zoom":1,"tiles":[${tileJson.replace("11.5", "0")}]}"""),
        )
        assertEquals(
            "Grid too large",
            bad(
                """{"x":0,"y":0,"zoom":1,"tiles":[${tileJson.replace("\"cols\":60", "\"cols\":600")}]}""",
            ),
        )
        assertEquals(
            "Grid too large",
            bad(
                """{"x":0,"y":0,"zoom":1,"tiles":[${tileJson.replace("\"rows\":20", "\"rows\":300")}]}""",
            ),
        )
        assertEquals(
            "Invalid window",
            bad(
                """{"x":0,"y":0,"zoom":1,"tiles":[${tileJson.replace("\"window\":3", "\"window\":-1")}]}""",
            ),
        )
        assertEquals(
            "Fullscreen needs a focused window",
            bad("""{"x":0,"y":0,"zoom":1,"fullscreen":true}"""),
        )
        // The geometry types validate themselves: a tile too small, a zoom out of range.
        assertThrows(IllegalArgumentException::class.java) {
            BenchCommands.layout(encode(layoutJson.replace("\"width\":400", "\"width\":10")))
        }
        assertThrows(IllegalArgumentException::class.java) {
            BenchCommands.layout(encode(layoutJson.replace("\"zoom\":1.5", "\"zoom\":50")))
        }
    }

    @Test
    fun aLayoutSetsTheDesktopAndRefusesUnknownWindows() {
        val saved = twoTileCollection()
        val layout = BenchCommands.layout(encode(layoutJson))
        val placed = saved.withBenchLayout(layout)
        val tile = placed.tiles.single { it.id == "b" }
        assertEquals(TileRect(10f, 20f, 400f, 300f), tile.bounds)
        assertEquals(TerminalGrid(60, 20), tile.grid)
        assertEquals(TileTextSize(11.5f, TerminalGrid(60, 20)), tile.textSize)
        assertEquals("b", placed.focusedTileId)
        assertEquals("b", placed.fullscreenTileId)
        assertEquals("focus raises its tile", "b", placed.tiles.last().id)
        assertEquals(DesktopViewport(1f, 2f, 1.5f), placed.viewport)
        // The keys' row is off for every run, whatever Settings says.
        assertFalse(
            SavedPreferences()
                .withBenchLayout(BenchLayout(DesktopViewport(), null, false, emptyMap()))
                .keysWithoutKeyboard,
        )
        // Raising places tiles without bounds, as focusing on screen does; nothing else changes.
        assertEquals(
            saved.withTileBounds().tiles.single { it.id == "a" },
            placed.tiles.single { it.id == "a" },
        )
        val unfocused =
            saved.withBenchLayout(BenchLayout(DesktopViewport(), null, false, emptyMap()))
        assertNull(unfocused.focusedTileId)
        assertNull(unfocused.fullscreenTileId)
        // A layout may set whole-pixel rows for its run; without it the saved setting stays.
        assertFalse(
            SavedPreferences()
                .withBenchLayout(BenchLayout(DesktopViewport(), null, false, emptyMap()))
                .wholePixelRows,
        )
        val whole =
            SavedPreferences()
                .withBenchLayout(
                    BenchLayout(DesktopViewport(), null, false, emptyMap(), wholePixelRows = true),
                )
        assertTrue(whole.wholePixelRows)
        assertTrue(
            whole
                .withBenchLayout(BenchLayout(DesktopViewport(), null, false, emptyMap()))
                .wholePixelRows,
        )
        assertFalse(
            whole
                .withBenchLayout(
                    BenchLayout(DesktopViewport(), null, false, emptyMap(), wholePixelRows = false),
                )
                .wholePixelRows,
        )
        assertEquals(
            "A layout window has no tile on the desktop",
            assertThrows(IllegalArgumentException::class.java) {
                    saved.withBenchLayout(
                        BenchLayout(
                            DesktopViewport(),
                            null,
                            false,
                            mapOf(9uL to layout.tiles.values.single()),
                        ),
                    )
                }
                .message,
        )
        assertEquals(
            "The focused window has no tile on the desktop",
            assertThrows(IllegalArgumentException::class.java) {
                    saved.withBenchLayout(BenchLayout(DesktopViewport(), 9u, false, emptyMap()))
                }
                .message,
        )
        val windowless =
            saved.copy(
                tiles =
                    saved.tiles.map {
                        if (it.id == "b") it.copy(windowId = null, paneId = null) else it
                    },
            )
        assertEquals(
            windowless.tiles,
            windowless
                .withBenchLayout(BenchLayout(DesktopViewport(), null, false, emptyMap()))
                .tiles,
        )
    }

    @Test
    fun outcomesReportSuccessRefusalErrorsAndCancelledCommandsButLetOwnCancellationThrough() =
        runTest {
            assertEquals("ok 1\n", benchOutcome(1, { "unused" }) { true })
            assertEquals("failed 2: Tile closed\n", benchOutcome(2, { "Tile closed" }) { false })
            assertEquals("failed 3: refused\n", benchOutcome(3, { null }) { false })
            assertEquals(
                "failed 4: No session by that name\n",
                benchOutcome(4, { null }) {
                    throw IllegalArgumentException("No session by that name")
                },
            )
            assertEquals(
                "a message-less error is named",
                "failed 5: IllegalStateException\n",
                benchOutcome(5, { null }) { throw IllegalStateException() },
            )
            assertEquals(
                "a cancelled command is a failure",
                "failed 6: cancelled\n",
                benchOutcome(6, { null }) { throw CancellationException("command cancelled") },
            )
            var reported: String? = null
            val outcome = async {
                reported =
                    benchOutcome(7, { null }) {
                        currentCoroutineContext().job.cancel()
                        throw CancellationException("stopped")
                    }
            }
            outcome.join()
            assertTrue("its own cancellation propagates", outcome.isCancelled)
            assertNull(reported)
        }
}
