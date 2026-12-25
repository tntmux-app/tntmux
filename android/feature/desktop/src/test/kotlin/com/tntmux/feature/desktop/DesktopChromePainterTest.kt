package com.tntmux.feature.desktop

import com.tntmux.core.model.SavedTile
import com.tntmux.core.model.SessionTargetIdentity
import com.tntmux.core.model.TerminalGrid
import com.tntmux.core.model.TileRect
import com.tntmux.core.model.connectionFingerprint
import com.tntmux.core.testing.host
import com.tntmux.core.workspace.GridUpdateState
import com.tntmux.core.workspace.TerminalUiState
import com.tntmux.terminal.gl.TerminalGlChromeItem
import com.tntmux.terminal.gl.TerminalGlFill
import java.time.ZoneOffset
import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** What the desktop's chrome draws in a frame, and where that frame takes taps. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37], qualifiers = "w411dp-h891dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class DesktopChromePainterTest {
    private val chrome by lazy { DesktopChromePainter(RuntimeEnvironment.getApplication()) }
    private val strings by lazy { DesktopStrings(RuntimeEnvironment.getApplication().resources) }
    // The clock a stale frame's time reads.
    private val staleClock = { StaleClock(1_000, ZoneOffset.UTC, Locale.US) }
    private val desktop = PixelRect(0, 0, 400, 300)
    private val saved =
        SavedTile(
            "a",
            host().id,
            host().connectionFingerprint(),
            42u,
            SessionTargetIdentity(1u, 2u, 3u),
            windowId = 1u,
            grid = TerminalGrid(80, 24),
            bounds = TileRect(0f, 0f, 400f, 300f),
        )

    private fun tile(rect: PixelRect) =
        DesktopTileLayout(
            saved,
            0,
            rect,
            32,
            1f,
            focused = true,
            exposed = true,
            partial = false,
        )

    /** Draws one frame with [draw], and returns what it drew. */
    private fun frame(draw: () -> Unit): PaintedChrome {
        chrome.beginFrame()
        draw()
        return chrome.endFrame()
    }

    private fun inside(r: PixelRect, outer: PixelRect) =
        r.left >= outer.left &&
            r.top >= outer.top &&
            r.left + r.width <= outer.left + outer.width &&
            r.top + r.height <= outer.top + outer.height

    @Test
    fun aFrameReturnsWhereItDrewEachTilesMarksAndTexts() {
        // A tile's chip, grip notice, frame-rate label, and body; the empty page's hint, and the
        // fullscreen workspace error.
        val wide = tile(PixelRect(0, 0, 400, 300))
        val body =
            strings.tileBody(
                true,
                TerminalUiState.Failed("Host unreachable"),
                true,
                null,
                null,
                true,
                clock = staleClock,
            )!!
        val painted = frame {
            chrome.under(wide, "shell", "host", null, false, true, desktop)
            chrome.over(wide, emptyList(), false, desktop, notice = "Saved")
            chrome.rateMark(wide, 10, desktop)
            chrome.body(wide, body, desktop)
            chrome.hint(desktop)
            chrome.alerts(desktop, "The workspace could not be saved.", null)
        }
        val drawn = painted.tiles.getValue(saved.id)
        assertTrue("in the title bar", inside(drawn.chip!!, PixelRect(0, 0, 400, 32)))
        assertEquals("Saved", drawn.notice!!.first)
        assertTrue("above the bottom edge", inside(drawn.notice!!.second, wide.rect))
        assertEquals("10 fps", drawn.rate!!.first)
        assertEquals(32, drawn.rate!!.second.top)
        assertEquals(400, drawn.rate!!.second.left + drawn.rate!!.second.width)
        // The body's title, line, and buttons read aloud, and its buttons take taps.
        val texts = drawn.texts.map { it.text }
        assertTrue(texts.containsAll(listOf(body.title!!) + body.lines))
        assertEquals(
            body.buttons.map { it.label },
            drawn.texts.filter { it.control != null }.map { it.text },
        )
        assertEquals(body.buttons.map { it.action }, drawn.controls.map { it.second.action })
        assertEquals(
            "${strings.emptyDesktopOpenDrawer}. ${strings.emptyDesktopAddTile}",
            painted.message!!.first,
        )
        assertEquals("The workspace could not be saved.", painted.error!!.first)
        assertEquals(300, painted.error!!.second.top + painted.error!!.second.height)
        // What's drawn after the frame ends doesn't change it, and the next frame keeps none of it.
        chrome.rateMark(wide, null, desktop)
        assertEquals("10 fps", painted.tiles.getValue(saved.id).rate!!.first)
        val next = frame {}
        assertEquals(emptyMap<String, TileChrome>(), next.tiles)
        assertNull(next.message)
        assertNull(next.error)
        // A tile off the desktop draws its rate's label nowhere.
        assertNull(
            frame { chrome.rateMark(tile(PixelRect(500, 0, 200, 200)), null, desktop) }
                .tiles[saved.id]
                ?.rate,
        )
    }

    @Test
    fun theDesktopsTileBodiesNoticesAndHistoryKeepTheirButtonsWhereTheyShow() {
        // A tile body's, notices' and history notice's buttons, as drawn on the GL surface: each
        // recorded where it shows (in its content and on the desktop) while enabled; a notice
        // covers the terminal under it.
        fun TileChrome?.controls() = this?.controls.orEmpty()
        val wide = tile(PixelRect(0, 0, 400, 300))
        // The offline body's buttons stack, one under the other.
        val (resume, choose) =
            frame {
                    chrome.body(
                        wide,
                        strings.tileBody(
                            false,
                            null,
                            true,
                            null,
                            null,
                            editable = true,
                            clock = staleClock,
                        )!!,
                        desktop,
                    )
                }
                .tiles[saved.id]
                .controls()
                .map { it.first }
        assertTrue("stacked", choose.top > resume.top + resume.height)
        // A failed terminal's Retry and Choose session in a row; its Sign in on its own row, above
        // them, all inside.
        val shown =
            frame {
                    chrome.body(
                        wide,
                        strings.tileBody(
                            true,
                            TerminalUiState.Failed("Host unreachable"),
                            true,
                            null,
                            "https://login.example",
                            true,
                            clock = staleClock,
                        )!!,
                        desktop,
                    )
                }
                .tiles[saved.id]
                .controls()
        assertEquals(
            listOf(TileAction.SIGN_IN, TileAction.RETRY, TileAction.CHOOSE_SESSION),
            shown.map { it.second.action },
        )
        assertEquals(shown[1].first.top, shown[2].first.top)
        assertTrue(shown[0].first.top < shown[1].first.top)
        assertTrue(shown.all { inside(it.first, wide.content) })
        // A row too wide for a narrow tile stacks; a body taller than its tile keeps only the
        // buttons that show.
        val narrow = tile(PixelRect(0, 0, 200, 300))
        val (retry, again) =
            frame {
                    chrome.body(
                        narrow,
                        strings.tileBody(
                            true,
                            TerminalUiState.Closed(com.tntmux.ffi.CloseReason.DETACHED),
                            true,
                            null,
                            null,
                            true,
                            clock = staleClock,
                        )!!,
                        desktop,
                    )
                }
                .tiles[saved.id]
                .controls()
                .map { it.first }
        assertTrue(again.top > retry.top)
        val short = tile(PixelRect(0, 0, 200, 140))
        val cut =
            frame {
                    chrome.body(
                        short,
                        strings.tileBody(
                            true,
                            TerminalUiState.Failed("Host unreachable"),
                            true,
                            null,
                            "https://login.example",
                            true,
                            clock = staleClock,
                        )!!,
                        desktop,
                    )
                }
                .tiles[saved.id]
                .controls()
        assertTrue(cut.all { inside(it.first, short.content) })
        assertTrue("cut away, gone", cut.size < 3)
        // Off the desktop: nothing.
        val off = frame {
            assertEquals(
                emptyList<Any>(),
                chrome.body(
                    tile(PixelRect(500, 0, 200, 200)),
                    strings.tileBody(false, null, true, null, null, true, clock = staleClock)!!,
                    desktop,
                ),
            )
        }
        assertEquals(emptyList<Any>(), off.tiles[saved.id].controls())
        // Buttons that can't act show but take no taps; a notice covers the terminal.
        val disabled = frame {
            chrome.notices(
                wide,
                strings.tileNotices(
                    true,
                    true,
                    false,
                    GridUpdateState(error = "tmux refused the grid of this window"),
                    null,
                    null,
                ),
                null,
                desktop,
            )
        }
            .tiles
            .getValue(saved.id)
        assertEquals(emptyList<Any>(), disabled.controls)
        assertEquals(3, disabled.covers.size)
        // An enabled Retry sizing stays inside a narrow tile however long its line.
        val thin = tile(PixelRect(0, 0, 180, 300))
        val sizing =
            frame {
                    chrome.notices(
                        thin,
                        strings.tileNotices(
                            false,
                            false,
                            true,
                            GridUpdateState(
                                error = "tmux refused the grid of this window, which is long",
                            ),
                            null,
                            null,
                        ),
                        null,
                        desktop,
                    )
                }
                .tiles[saved.id]
                .controls()
        assertTrue(inside(sizing.single().first, thin.content))
        // A history notice keeps to its pane's corner and the content, its label shortened to fit
        // beside Live.
        val history = frame {
            chrome.history(thin, 7u, PixelRect(60, 32, 200, 100), 12345, true, desktop)
        }
            .tiles
            .getValue(saved.id)
        val live = history.controls.single()
        assertEquals(TileControl(TileAction.LIVE, 7u), live.second)
        assertEquals(180, live.first.left + live.first.width)
        assertTrue(history.covers.single().left >= 60)
        // A tmux-mode banner spans the full width in secondaryContainer with a primary hairline and
        // Exit tmux mode control; it lays out inline on a wide tile and stacked on a narrow tile.
        val bannerNotices =
            strings.tileNotices(
                false,
                false,
                true,
                null,
                null,
                null,
                inTmuxMode = true,
                tmuxMode = "copy-mode",
            )
        var wideItems: List<TerminalGlChromeItem> = emptyList()
        val wideBanner = frame {
            wideItems = chrome.notices(wide, bannerNotices, null, desktop)
        }
            .tiles
            .getValue(saved.id)
        val wideExit = wideBanner.controls.single()
        assertEquals(TileControl(TileAction.EXIT_TMUX_MODE), wideExit.second)
        assertTrue(inside(wideExit.first, wide.content))
        assertEquals(wide.content.width, wideBanner.covers.single().width)
        assertTrue(
            wideItems.any {
                it is TerminalGlFill && it.color == DesktopPalette.LIGHT.secondaryContainer
            },
        )
        assertTrue(
            wideItems.any { it is TerminalGlFill && it.color == DesktopPalette.LIGHT.primary },
        )
        assertTrue(
            wideBanner.texts.any { it.text.startsWith("tmux copy mode is active.") },
        )
        val narrowBanner = frame {
            chrome.notices(thin, bannerNotices, null, desktop)
        }
            .tiles
            .getValue(saved.id)
        val narrowExit = narrowBanner.controls.single()
        assertEquals(TileControl(TileAction.EXIT_TMUX_MODE), narrowExit.second)
        assertTrue(inside(narrowExit.first, thin.content))
        assertTrue(
            "narrow tile stacks Exit tmux mode below the text",
            narrowExit.first.top > narrowBanner.texts.first().bounds.top,
        )
        // A tiny tile clips both the banner and any following notices to its content.
        val tiny = tile(PixelRect(0, 0, 180, 60))
        val stackedNotices =
            strings.tileNotices(
                false,
                paused = true,
                interactive = true,
                sizing = GridUpdateState(pending = true),
                null,
                null,
                inTmuxMode = true,
                tmuxMode = "copy-mode",
            )
        var tinyItems: List<TerminalGlChromeItem> = emptyList()
        val tinyBanner = frame {
            tinyItems = chrome.notices(tiny, stackedNotices, null, desktop)
        }
            .tiles
            .getValue(saved.id)
        assertTrue(
            tinyItems.filterIsInstance<TerminalGlFill>().all {
                it.bottom <= tiny.content.top + tiny.content.height
            },
        )
        assertTrue(tinyBanner.covers.all { inside(it, tiny.content) })
        // A stacked full-width banner occludes an earlier history Live button underneath it.
        val occluded = frame {
            chrome.history(thin, 7u, PixelRect(0, 32, 180, 268), 42, true, desktop)
            chrome.notices(thin, bannerNotices, null, desktop)
        }
            .tiles
            .getValue(saved.id)
        assertEquals(
            listOf(TileControl(TileAction.EXIT_TMUX_MODE)),
            occluded.controls.map { it.second },
        )
        // A pane a pan moved out of its tile's content has none.
        val panned = frame {
            assertTrue(
                chrome.history(thin, 7u, PixelRect(-200, 32, 150, 100), 1, true, desktop).isEmpty(),
            )
        }
        assertEquals(emptyList<Any>(), panned.tiles[saved.id].controls())
        // The fullscreen error over the desktop's bottom.
        val alert = chrome.alerts(desktop, "The workspace could not be saved.", null)
        assertTrue(
            alert.filterIsInstance<TerminalGlFill>().single().let {
                it.bottom == 300 && it.color == DesktopPalette.LIGHT.errorContainer
            },
        )
        // A banner alone, on the surface; with the error, above it.
        assertEquals(
            listOf(DesktopPalette.LIGHT.surface),
            chrome
                .alerts(desktop, null, "Notifications are off.")
                .filterIsInstance<TerminalGlFill>()
                .map { it.color },
        )
        val both =
            chrome
                .alerts(desktop, "The workspace could not be saved.", "Notifications are off.")
                .filterIsInstance<TerminalGlFill>()
        assertEquals(
            listOf(DesktopPalette.LIGHT.errorContainer, DesktopPalette.LIGHT.surface),
            both.map { it.color },
        )
        assertTrue("the banner above the error", both[1].bottom <= both[0].top)
    }

    @Test
    fun overlayBodyCoversContentAndStaleHistoryUsesBottomLabel() {
        val wide = tile(PixelRect(0, 0, 360, 300))
        val desktop = PixelRect(0, 0, 400, 300)
        val live = TerminalUiState.Live("work", 7u, false)
        val overlayBody =
            strings.tileBody(
                true,
                TerminalUiState.Reconnecting(live, 1_000L, inFlight = true),
                true,
                null,
                null,
                true,
                clock = { StaleClock(2_000L, java.time.ZoneId.of("UTC"), java.util.Locale.US) },
            )!!
        val paintedOverlay = frame {
            chrome.body(wide, overlayBody, desktop)
        }
            .tiles
            .getValue(saved.id)
        assertTrue(
            "An active overlay scrim must cover the tile's content area",
            paintedOverlay.covers.contains(wide.content),
        )
        assertTrue(
            "Overlay buttons remain clickable on top of the scrim",
            paintedOverlay.controls.any { it.second.action == TileAction.HIDE_OVERLAY },
        )
        // Even on a small tile with a long error message, Hide stays pinned at top-right and
        // reachable instead of being clipped off the bottom of the centered stack.
        val compact = tile(PixelRect(0, 0, 180, 240))
        val longOverlay =
            strings.tileBody(
                true,
                TerminalUiState.Reconnecting(
                    live,
                    1_000L,
                    inFlight = false,
                    errorMessage =
                        "The host connection was lost. Tailscale must be on and signed in on this phone.",
                    retry = com.tntmux.core.workspace.AutoRetry(),
                ),
                true,
                null,
                null,
                true,
                clock = { StaleClock(2_000L, java.time.ZoneId.of("UTC"), java.util.Locale.US) },
            )!!
        val compactPainted = frame {
            chrome.body(compact, longOverlay, desktop)
        }
            .tiles
            .getValue(saved.id)
        val hideControl =
            compactPainted.controls.first { it.second.action == TileAction.HIDE_OVERLAY }.first
        assertTrue(inside(hideControl, compact.content))
        assertTrue(
            "Hide sits near the top of the overlay so long errors never push it off-screen",
            hideControl.top < compact.content.top + 20,
        )
        // Even on a tile too narrow for centered body text, Hide still paints.
        val tinyOverlay = tile(PixelRect(0, 0, 44, 80))
        val tinyPainted = frame {
            chrome.body(tinyOverlay, longOverlay, desktop)
        }
            .tiles
            .getValue(saved.id)
        assertTrue(tinyPainted.controls.any { it.second.action == TileAction.HIDE_OVERLAY })

        val staleHistory = frame {
            chrome.history(wide, 7u, PixelRect(0, 32, 360, 268), 15, true, desktop, live = false)
        }
            .tiles
            .getValue(saved.id)
        assertEquals(TileControl(TileAction.LIVE, 7u), staleHistory.controls.single().second)
        assertTrue(
            "Disconnected scrollback button uses Bottom label",
            staleHistory.texts.any { it.control?.action == TileAction.LIVE && it.text == "Bottom" },
        )
    }
}
