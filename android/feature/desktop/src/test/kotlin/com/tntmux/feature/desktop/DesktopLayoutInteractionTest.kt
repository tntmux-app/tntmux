package com.tntmux.feature.desktop

import android.content.Context
import android.content.res.Configuration
import android.os.Looper
import android.view.View
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.key
import androidx.compose.ui.test.bottom
import androidx.compose.ui.test.filter
import androidx.compose.ui.test.height
import androidx.compose.ui.test.left
import androidx.compose.ui.test.right
import androidx.compose.ui.test.scale
import androidx.compose.ui.test.top
import androidx.compose.ui.test.width
import com.tntmux.core.model.DesktopViewport
import com.tntmux.core.model.HostCatalog
import com.tntmux.core.model.TerminalGrid
import com.tntmux.core.model.TileRect
import com.tntmux.core.model.TileTextSize
import com.tntmux.core.model.key
import com.tntmux.core.testing.DesktopComposeHostTest
import com.tntmux.core.testing.host
import com.tntmux.core.workspace.TerminalUiState
import com.tntmux.core.workspace.fontDp
import com.tntmux.core.workspace.grid
import com.tntmux.terminal.gl.TerminalGlChromeLayer
import com.tntmux.terminal.gl.TerminalGlFill
import com.tntmux.terminal.gl.TerminalGlPicture
import com.tntmux.terminal.gl.TerminalGlPreview
import com.tntmux.terminal.termlib.chromeForTesting
import com.tntmux.terminal.termlib.placementsForTesting
import com.tntmux.terminal.termlib.previewForTesting
import java.time.Duration
import java.time.ZoneOffset
import java.util.Locale
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowChoreographer

/** Real Compose semantics/actions on one pinned, offline local Android runtime. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37], qualifiers = "w411dp-h891dp")
@GraphicsMode(GraphicsMode.Mode.LEGACY)
@LooperMode(LooperMode.Mode.PAUSED)
class DesktopLayoutInteractionTest : DesktopComposeHostTest() {
    private val strings by lazy { DesktopStrings(RuntimeEnvironment.getApplication().resources) }
    // The clock a stale frame's time reads.
    private val staleClock = { StaleClock(1_000, ZoneOffset.UTC, Locale.US) }

    @Test
    fun chromeFormatsTheHistoryCountInTheCurrentLocale() {
        val context = activity.get()
        val chrome = DesktopChromePainter(context)
        assertEquals("History · 1 line back", chrome.strings.history(1))
        assertEquals("History · 2 lines back", chrome.strings.history(2))
        assertEquals("10 fps", chrome.strings.frameRate(10))

        val config =
            Configuration(context.resources.configuration).apply {
                setLocale(Locale.forLanguageTag("en-u-nu-arab"))
            }
        chrome.configurationChanged(context.createConfigurationContext(config).resources)
        assertEquals("١٠ fps", chrome.strings.frameRate(10))
    }

    @Test
    fun emptyInitialViewportDoesNotReplaceTheFirstRealCameraFit() {
        val saved = desktopCollection().copy(viewport = null)
        val f = SavedWorkspaceFixture(saved, native = true)
        var desktop: DesktopView? = null
        fun frame() = compose.runOnUiThread {
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(40))
        }
        try {
            compose.runOnUiThread {
                desktop = testDesktopView(activity.get(), f.owner)
                activity
                    .get()
                    .setContentView(
                        android.widget.FrameLayout(activity.get()).apply {
                            addView(desktop, android.widget.FrameLayout.LayoutParams(0, 0))
                        },
                    )
                desktop!!.shown = true
                f.owner.foregroundEntry(deliberate = false)
            }
            frame()
            frame()
            assertNull(f.owner.state.value.saved!!.viewport)
            compose.runOnUiThread {
                desktop!!.layoutParams = android.widget.FrameLayout.LayoutParams(200, 302)
                val root = activity.get().window.decorView
                root.measure(
                    View.MeasureSpec.makeMeasureSpec(root.width, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(root.height, View.MeasureSpec.EXACTLY),
                )
                root.layout(root.left, root.top, root.right, root.bottom)
            }
            compose.waitUntil(3_000) {
                frame()
                f.owner.state.value.saved!!.viewport != null
            }
            assertNotEquals(DesktopViewport(), f.owner.state.value.saved!!.viewport)
        } finally {
            compose.runOnUiThread {
                desktop?.release()
                activity.get().setContent {}
                f.close()
            }
        }
    }

    @Test
    fun anExitingDesktopSavesNoCameraForADesktopWithoutOneAndFitsItOnceTheExitIsOver() {
        // `emptyInitialViewportDoesNotReplaceTheFirstRealCameraFit`'s desktop, laid out at a real
        // size, but while an Exit is under way (held at its write). Exit saves nothing new to the
        // collection, so the desktop keeps no camera, and its one fit isn't spent then: once the
        // Exit is over, the desktop saves the camera that fits its tiles.
        val saved = desktopCollection().copy(viewport = null)
        val f = SavedWorkspaceFixture(saved, native = true)
        var desktop: DesktopView? = null
        fun frame() = compose.runOnUiThread {
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(40))
        }
        try {
            compose.runOnUiThread {
                desktop = testDesktopView(activity.get(), f.owner)
                activity
                    .get()
                    .setContentView(
                        android.widget.FrameLayout(activity.get()).apply {
                            addView(desktop, android.widget.FrameLayout.LayoutParams(200, 302))
                        },
                    )
                f.owner.foregroundEntry(deliberate = false)
            }
            compose.runOnIdle {
                f.repo.gateOnWrite = f.repo.writes + 1
                f.repo.writeGate = CompletableDeferred()
                f.owner.exit()
            }
            compose.waitUntil(2_000) { f.owner.state.value.exiting }
            compose.runOnUiThread {
                desktop!!.shown = true
                val root = activity.get().window.decorView
                root.measure(
                    View.MeasureSpec.makeMeasureSpec(root.width, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(root.height, View.MeasureSpec.EXACTLY),
                )
                root.layout(root.left, root.top, root.right, root.bottom)
            }
            frame()
            frame()
            compose.runOnUiThread { assertEquals(200 to 302, desktop!!.width to desktop!!.height) }
            assertTrue(f.owner.state.value.exiting)
            assertNull(f.owner.state.value.saved!!.viewport)
            compose.runOnIdle { f.repo.writeGate!!.complete(Unit) }
            compose.waitUntil(3_000) {
                frame()
                !f.owner.state.value.exiting
            }
            compose.waitUntil(3_000) {
                frame()
                f.owner.state.value.saved!!.viewport != null
            }
            assertNotEquals(DesktopViewport(), f.owner.state.value.saved!!.viewport)
        } finally {
            compose.runOnUiThread {
                f.repo.writeGate?.complete(Unit)
                desktop?.release()
                activity.get().setContent {}
                f.close()
            }
        }
    }

    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Test
    fun theDesktopsChromeKeepsToItsTileAndTheDesktop() {
        val chrome = DesktopChromePainter(activity.get())
        val desktop = PixelRect(0, 0, 400, 300)
        val saved = desktopCollection().tiles.first()
        fun tile(rect: PixelRect) =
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
        fun pictures(items: List<com.tntmux.terminal.gl.TerminalGlChromeItem>) =
            items.filterIsInstance<TerminalGlPicture>()
        chrome.beginFrame()
        val plain =
            chrome.under(
                tile(PixelRect(10, 10, 200, 150)),
                "title",
                "host",
                spin = null,
                fullscreen = false,
                terminalArea = true,
                desktop = desktop,
            )
        assertEquals("the chip and the icon", 2, pictures(plain).size)
        assertEquals(
            "drawn once while shown",
            pictures(plain).map { it.image },
            pictures(
                    chrome.under(
                        tile(PixelRect(10, 10, 200, 150)),
                        "title",
                        "host",
                        spin = null,
                        fullscreen = false,
                        terminalArea = true,
                        desktop = desktop,
                    ),
                )
                .map { it.image },
        )
        val switching =
            chrome.under(
                tile(PixelRect(10, 10, 200, 150)),
                "title",
                "host",
                spin = 0,
                fullscreen = false,
                terminalArea = true,
                desktop = desktop,
            )
        assertNotEquals(
            "a switching chip shows its spinner",
            pictures(plain).first().image,
            pictures(switching).first().image,
        )
        assertNotEquals(
            "which turns",
            pictures(switching).first().image,
            pictures(
                    chrome.under(
                        tile(PixelRect(10, 10, 200, 150)),
                        "title",
                        "host",
                        spin = 6,
                        fullscreen = false,
                        terminalArea = true,
                        desktop = desktop,
                    ),
                )
                .first()
                .image,
        )
        // Clipping chevrons sit centred on their edges, inside the area; an empty area has none.
        val marks = pictures(chrome.clipMarks(desktop, listOf(ClipEdge.LEFT, ClipEdge.BOTTOM)))
        assertEquals(2, marks.size)
        assertTrue(marks[0].left == 0 && marks[0].top + marks[0].bottom in 290..310)
        assertTrue(marks[1].bottom == 300 && marks[1].left + marks[1].right in 390..410)
        assertTrue(chrome.clipMarks(PixelRect(0, 0, 0, 0), listOf(ClipEdge.LEFT)).isEmpty())
        // A frame-rate mark: a 2 dp outline in the tile, green at the full rate and amber slowed,
        // and its label at the top
        // right under the title bar; nothing off the desktop.
        val full = chrome.rateMark(tile(PixelRect(10, 10, 200, 150)), null, desktop)
        assertEquals(
            4,
            full.filterIsInstance<TerminalGlFill>().count { it.color == DesktopColors.RATE_FULL },
        )
        pictures(full).single().let { assertTrue(it.right == 210 && it.top == 42) }
        assertEquals(
            4,
            chrome
                .rateMark(tile(PixelRect(10, 10, 200, 150)), 10, desktop)
                .filterIsInstance<TerminalGlFill>()
                .count { it.color == DesktopColors.RATE_REDUCED },
        )
        assertTrue(
            chrome.rateMark(tile(PixelRect(-1000, -1000, 200, 150)), null, desktop).isEmpty(),
        )
        val narrow =
            chrome.under(
                tile(PixelRect(10, 10, 40, 32)),
                "title",
                "host",
                spin = null,
                fullscreen = false,
                terminalArea = true,
                desktop = desktop,
            )
        assertEquals(
            "too narrow for a chip, too short for a terminal: only the icon",
            1,
            pictures(narrow).size,
        )
        assertTrue(narrow.none { it is TerminalGlFill && it.color == DesktopColors.BLACK })
        val away = tile(PixelRect(-1000, -1000, 200, 150))
        assertEquals(
            "nothing pictured off the desktop",
            emptyList<TerminalGlPicture>(),
            pictures(
                chrome.under(
                    away,
                    "title",
                    "host",
                    spin = null,
                    fullscreen = false,
                    terminalArea = true,
                    desktop = desktop,
                ) + chrome.over(away, emptyList(), false, desktop),
            ),
        )
        val over =
            chrome.over(
                tile(PixelRect(10, 10, 200, 150)),
                listOf(intArrayOf(10, 42, 300, 300), intArrayOf(500, 500, 600, 600)),
                fullscreen = false,
                desktop = desktop,
            )
        val outlines =
            over.filterIsInstance<TerminalGlFill>().filter {
                it.color == DesktopColors.PANE_OUTLINE
            }
        assertEquals(
            "a grid's outline cut at its tile's edge (its top and left); one outside it, none",
            2,
            outlines.size,
        )
        assertTrue(outlines.all { it.right <= 210 && it.bottom <= 160 })
        assertEquals(
            "no hint on a desktop too narrow for it",
            emptyList<com.tntmux.terminal.gl.TerminalGlChromeItem>(),
            chrome.hint(PixelRect(0, 0, 50, 300)),
        )
        // A grip's notice keeps left of the grip: none on a tile with no room for it, nor in
        // fullscreen.
        fun notices(items: List<com.tntmux.terminal.gl.TerminalGlChromeItem>) =
            pictures(items).count {
                ((it.image.key as List<*>).first() as List<*>).first() == "notice"
            }
        val one =
            pictures(
                    chrome.over(
                        tile(PixelRect(10, 10, 200, 150)),
                        emptyList(),
                        false,
                        desktop,
                        notice = "Matched",
                    ),
                )
                .single { ((it.image.key as List<*>).first() as List<*>).first() == "notice" }
        assertEquals("left of the 48 dp grip", 210 - 48, one.right)
        assertEquals("4 dp above the tile's bottom", 160 - 4, one.bottom)
        assertEquals("a 16 sp line in 2 dp", 20, one.bottom - one.top)
        val wrapped =
            pictures(
                    chrome.over(
                        tile(PixelRect(10, 10, 140, 150)),
                        emptyList(),
                        false,
                        desktop,
                        notice = "Matched /dev/pts/1 (1/2) · 100×30",
                    ),
                )
                .single { ((it.image.key as List<*>).first() as List<*>).first() == "notice" }
        assertTrue(
            "a long one wraps upward",
            wrapped.bottom - wrapped.top >= 36 && wrapped.bottom == 156,
        )
        assertEquals(
            0,
            notices(
                chrome.over(
                    tile(PixelRect(10, 10, 50, 150)),
                    emptyList(),
                    false,
                    desktop,
                    notice = "Matched",
                ),
            ),
        )
        assertEquals(
            0,
            notices(
                chrome.over(
                    tile(PixelRect(10, 10, 200, 150)),
                    emptyList(),
                    true,
                    desktop,
                    notice = "Matched",
                ),
            ),
        )
        chrome.endFrame()
    }

    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Test
    fun aConnectionsTitleBarColorFillsItsFocusedBarInFullItsOthersMutedAndRepaintsLive() {
        // Two tiles on one connection, a focused.
        val f = SavedWorkspaceFixture(desktopCollection(), native = true)
        fun frame() = compose.runOnUiThread {
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(40))
        }
        var view: DesktopView? = null
        fun bars() = compose.runOnUiThread {
            view!!.glView.chromeForTesting().layers.associate { layer ->
                val surface = layer.under.first() as TerminalGlFill
                (if (surface.left == 0) "a" else "b") to (layer.under[1] as TerminalGlFill).color
            }
        }
        try {
            compose.runOnUiThread {
                view = testDesktopView(activity.get(), f.owner)
                val host = android.widget.FrameLayout(activity.get())
                host.addView(view, android.widget.FrameLayout.LayoutParams(400, 302))
                activity.get().setContentView(host)
                view!!.shown = true
                f.owner.foregroundEntry(deliberate = false)
            }
            frame()
            val light = DesktopPalette.LIGHT
            assertEquals(
                "no color: the theme's bars",
                mapOf("a" to light.primaryContainer, "b" to light.surfaceContainerHigh),
                bars(),
            )
            val coral = 0xFFEF5A3A.toInt()
            f.catalog.value = HostCatalog(hosts = listOf(host().copy(barColor = "#EF5A3A"), beta))
            frame()
            assertEquals(
                "the focused bar in full, the other muted",
                mapOf("a" to coral, "b" to barColors(coral, false, light).background),
                bars(),
            )
            assertNotEquals(coral, bars().getValue("b"))
            f.catalog.value = HostCatalog(hosts = listOf(host(), beta))
            frame()
            assertEquals(
                "cleared: the theme's again",
                mapOf("a" to light.primaryContainer, "b" to light.surfaceContainerHigh),
                bars(),
            )
        } finally {
            compose.runOnIdle {
                view?.release()
                activity.get().setContent {}
                f.close()
            }
        }
    }

    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Test
    fun theDesktopsChromeFollowsTheSystemsDarkTheme() {
        // Tile chrome, bars and the extra-keys row included, is dark while the system is, in the
        // menus' own scheme.
        // (A theme change recreates the activity, so each view reads it once.)
        val saved = desktopCollection().tiles.first()
        val desktop = PixelRect(0, 0, 400, 300)
        fun tile(focused: Boolean) =
            DesktopTileLayout(
                saved,
                0,
                PixelRect(10, 10, 200, 150),
                32,
                1f,
                focused = focused,
                exposed = true,
                partial = false,
            )
        fun look(context: Context): List<Int> {
            val chrome = DesktopChromePainter(context)
            chrome.beginFrame()
            fun fills(focused: Boolean) =
                chrome
                    .under(
                        tile(focused),
                        "title",
                        "host",
                        spin = null,
                        fullscreen = false,
                        terminalArea = true,
                        desktop = desktop,
                    )
                    .filterIsInstance<TerminalGlFill>()
            val border =
                chrome
                    .over(tile(true), emptyList(), fullscreen = false, desktop = desktop)
                    .filterIsInstance<TerminalGlFill>()
                    .last()
            val keys =
                (ExtraKeysRowView(context).background as android.graphics.drawable.ColorDrawable)
                    .color
            return listOf(
                fills(true)[0].color,
                fills(true)[1].color,
                fills(false)[1].color,
                fills(true).last().color,
                border.color,
                keys,
            )
        }
        fun expected(palette: DesktopPalette) =
            listOf(
                palette.surface,
                palette.primaryContainer,
                palette.surfaceContainerHigh,
                DesktopColors.BLACK,
                palette.primary,
                palette.surfaceContainerHigh,
            )
        val app = RuntimeEnvironment.getApplication()
        assertSame(DesktopPalette.LIGHT, DesktopPalette.of(app))
        assertEquals(
            "surface, bars, the terminal's black, the focus border, the extra keys",
            expected(DesktopPalette.LIGHT),
            look(app),
        )
        try {
            RuntimeEnvironment.setQualifiers("+night")
            assertSame(DesktopPalette.DARK, DesktopPalette.of(app))
            assertEquals(expected(DesktopPalette.DARK), look(app))
        } finally {
            RuntimeEnvironment.setQualifiers("+notnight")
        }
    }

    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Test
    fun theDesktopHintsOnAnEmptyPage() {
        val f =
            SavedWorkspaceFixture(
                desktopCollection().copy(tiles = emptyList(), focusedTileId = null),
            )
        var view: DesktopView? = null
        try {
            onMain {
                f.owner.foregroundEntry(deliberate = false)
                view = testDesktopView(activity.get(), f.owner)
                activity
                    .get()
                    .setContentView(
                        android.widget.FrameLayout(activity.get()).apply {
                            addView(view, android.widget.FrameLayout.LayoutParams(400, 302))
                        },
                    )
                view!!.shown = true
            }
            compose.runOnIdle { shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(40)) }
            compose.runOnIdle {
                val layer = view!!.glView.chromeForTesting().layers.single()
                assertEquals("below every tile", -1f, layer.layer)
                assertTrue(
                    "the hint, centred",
                    (layer.under.single() as TerminalGlPicture).let { it.left > 0 && it.top > 0 },
                )
            }
        } finally {
            compose.runOnIdle {
                view?.release()
                activity.get().setContent {}
                f.close()
            }
        }
    }

    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Test
    fun theDesktopPansZoomsFocusesAndGoesFullscreenByTouch() {
        // The desktop's touch gestures. Tile a (focused) spans 0..180 and tile b 220..400, both 240
        // high, at zoom 1.
        val f = SavedWorkspaceFixture(desktopCollection(), native = true)
        var view: DesktopView? = null
        fun frame() = compose.runOnUiThread {
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(40))
        }
        fun touch(action: Int, vararg fingers: Triple<Int, Float, Float>, index: Int = 0) =
            touchView(view!!, action, *fingers, index = index)
        fun one(x: Float, y: Float) = Triple(0, x, y)
        fun saved() = f.repo.saved
        fun camera() = saved().viewport
        fun preview() = view!!.glView.previewForTesting()
        fun placed() = view!!.glView.placementsForTesting()
        // The tiles' own layers (chevrons and alerts lie between and above them).
        fun layers() =
            view!!.glView.chromeForTesting().layers.filter {
                it.layer >= 0f && it.layer % 1f == 0f && it.layer < 2f
            }
        fun aim(viewport: DesktopViewport) {
            runBlocking { assertTrue(f.owner.setViewport(viewport).await()) }
            frame()
        }
        try {
            compose.runOnUiThread {
                view = testDesktopView(activity.get(), f.owner)
                activity
                    .get()
                    .setContentView(
                        android.widget.FrameLayout(activity.get()).apply {
                            addView(view, android.widget.FrameLayout.LayoutParams(400, 302))
                        },
                    )
                view!!.shown = true
                f.owner.foregroundEntry(deliberate = false)
                f.owner.resume()
            }
            compose.waitUntil(3_000) {
                shadowOf(Looper.getMainLooper()).idle()
                listOf("a", "b").all {
                    f.owner.controller(it)?.state?.value is TerminalUiState.Live
                }
            }
            frame()
            // A tap on b focuses it, without input; a tap on the desktop clears focus.
            tap(view!!, 300f, 100f)
            compose.waitUntil(3_000) { saved().focusedTileId == "b" }
            assertTrue(f.raw.connections.all { it.inputs.isEmpty() })
            tap(view!!, 200f, 280f)
            compose.waitUntil(3_000) { saved().focusedTileId == null }
            // a's title button goes fullscreen (and focuses it); then the bar spans the desktop,
            // its button restores.
            tap(view!!, 170f, 10f)
            compose.waitUntil(3_000) { saved().fullscreenTileId == "a" }
            assertEquals("a", saved().focusedTileId)
            frame()
            tap(view!!, 390f, 10f)
            compose.waitUntil(3_000) { saved().fullscreenTileId == null }
            frame()
            // One finger pans from the event that crosses the slop (Robolectric's is 16 px), as
            // Compose's pan
            // measures it: the 10 px within it don't move the camera. The layout stays put under a
            // preview,
            // then settles at once.
            val before = compose.runOnUiThread { placed() }
            touch(android.view.MotionEvent.ACTION_DOWN, one(200f, 290f))
            touch(android.view.MotionEvent.ACTION_MOVE, one(190f, 290f))
            compose.runOnUiThread {
                assertEquals("within the slop", TerminalGlPreview.NONE, preview())
            }
            touch(android.view.MotionEvent.ACTION_MOVE, one(180f, 290f))
            touch(android.view.MotionEvent.ACTION_MOVE, one(150f, 290f))
            // A finger at rest: the moved camera's tiles are classed once more after 200 ms, still
            // under the preview.
            idle(250)
            compose.runOnUiThread {
                assertEquals(TerminalGlPreview(1f, -40f, 0f), preview())
                assertEquals(before, placed())
                assertEquals(
                    "both watched at full rate",
                    listOf(null, null),
                    listOf("a", "b").map { f.owner.controller(it)!!.outputRate.value },
                )
            }
            touch(android.view.MotionEvent.ACTION_UP, one(150f, 290f))
            compose.runOnUiThread {
                assertEquals(TerminalGlPreview.NONE, preview())
                assertEquals(
                    before.map { listOf(it[0], it[1] - 40f, it[2], it[3] - 40f, it[4]) },
                    placed(),
                )
            }
            compose.waitUntil(3_000) { camera() == DesktopViewport(40f, 0f, 1f) }
            frame()
            // Two fingers pinch about their centroid; lifting one keeps the capture, the last
            // commits it.
            touch(android.view.MotionEvent.ACTION_DOWN, Triple(0, 100f, 290f))
            touch(
                android.view.MotionEvent.ACTION_POINTER_DOWN,
                Triple(0, 100f, 290f),
                Triple(1, 300f, 290f),
                index = 1,
            )
            touch(android.view.MotionEvent.ACTION_MOVE, Triple(0, 50f, 290f), Triple(1, 350f, 290f))
            compose.runOnUiThread { assertEquals(1.5f, preview().scale, 1e-4f) }
            touch(
                android.view.MotionEvent.ACTION_POINTER_UP,
                Triple(0, 50f, 290f),
                Triple(1, 350f, 290f),
                index = 0,
            )
            touch(android.view.MotionEvent.ACTION_UP, Triple(1, 350f, 290f))
            compose.waitUntil(3_000) { camera()?.zoom == 1.5f }
            assertEquals(106.667f, camera()!!.x, 1e-3f)
            // Three fingers capture even over the focused terminal; a cancel leaves the camera.
            aim(DesktopViewport())
            touch(android.view.MotionEvent.ACTION_DOWN, Triple(0, 40f, 100f))
            touch(
                android.view.MotionEvent.ACTION_POINTER_DOWN,
                Triple(0, 40f, 100f),
                Triple(1, 50f, 110f),
                index = 1,
            )
            touch(
                android.view.MotionEvent.ACTION_POINTER_DOWN,
                Triple(0, 40f, 100f),
                Triple(1, 50f, 110f),
                Triple(2, 60f, 120f),
                index = 2,
            )
            touch(
                android.view.MotionEvent.ACTION_MOVE,
                Triple(0, 70f, 100f),
                Triple(1, 80f, 110f),
                Triple(2, 90f, 120f),
            )
            compose.runOnUiThread { assertEquals(TerminalGlPreview(1f, 30f, 0f), preview()) }
            touch(
                android.view.MotionEvent.ACTION_CANCEL,
                Triple(0, 70f, 100f),
                Triple(1, 80f, 110f),
                Triple(2, 90f, 120f),
            )
            frame()
            compose.runOnUiThread { assertEquals(TerminalGlPreview.NONE, preview()) }
            assertEquals(DesktopViewport(), camera())
            assertEquals("a", saved().focusedTileId)
            // In fullscreen, three fingers show the desktop while they move, and their release
            // leaves fullscreen.
            tap(view!!, 170f, 10f)
            compose.waitUntil(3_000) { saved().fullscreenTileId == "a" }
            frame()
            compose.runOnUiThread { assertEquals(1, layers().size) }
            touch(android.view.MotionEvent.ACTION_DOWN, Triple(0, 40f, 100f))
            touch(
                android.view.MotionEvent.ACTION_POINTER_DOWN,
                Triple(0, 40f, 100f),
                Triple(1, 50f, 110f),
                index = 1,
            )
            touch(
                android.view.MotionEvent.ACTION_POINTER_DOWN,
                Triple(0, 40f, 100f),
                Triple(1, 50f, 110f),
                Triple(2, 60f, 120f),
                index = 2,
            )
            touch(
                android.view.MotionEvent.ACTION_MOVE,
                Triple(0, 70f, 100f),
                Triple(1, 80f, 110f),
                Triple(2, 90f, 120f),
            )
            compose.runOnUiThread { assertEquals("both tiles under the preview", 2, layers().size) }
            touch(
                android.view.MotionEvent.ACTION_POINTER_UP,
                Triple(0, 70f, 100f),
                Triple(1, 80f, 110f),
                Triple(2, 90f, 120f),
                index = 2,
            )
            touch(
                android.view.MotionEvent.ACTION_POINTER_UP,
                Triple(0, 70f, 100f),
                Triple(1, 80f, 110f),
                index = 1,
            )
            touch(android.view.MotionEvent.ACTION_UP, Triple(0, 70f, 100f))
            compose.waitUntil(3_000) {
                saved().fullscreenTileId == null && camera() == DesktopViewport(-30f, 0f, 1f)
            }
            // Both tiles off the desktop: nothing drawn but the focused tile's chevrons
            // (off-screen, at the left), until a
            // pan brings b into view.
            aim(DesktopViewport(400f, 0f, 1f))
            compose.runOnUiThread {
                assertEquals(emptyList<TerminalGlChromeLayer>(), layers())
                assertEquals(
                    listOf(1.5f),
                    view!!.glView.chromeForTesting().layers.map { it.layer },
                )
            }
            touch(android.view.MotionEvent.ACTION_DOWN, one(200f, 290f))
            touch(android.view.MotionEvent.ACTION_MOVE, one(300f, 290f))
            compose.runOnUiThread {
                // b's surface where it lies under the settled camera, and a's, within the half
                // desktop the layout reaches further.
                assertEquals(
                    listOf(-400, -180),
                    layers().map { (it.under.first() as TerminalGlFill).left }.sorted(),
                )
                assertTrue("and its terminal", placed().any { it[1] >= -180f && it[3] <= 0f })
                assertEquals(TerminalGlPreview(1f, 100f, 0f), preview())
            }
            touch(android.view.MotionEvent.ACTION_UP, one(300f, 290f))
            compose.waitUntil(3_000) { camera() == DesktopViewport(300f, 0f, 1f) }
            // A touch in the bars' insets isn't the desktop's; within them, the desktop's pixels
            // start below the inset.
            compose.runOnUiThread {
                view!!.setPadding(0, 40, 0, 0)
                shadowOf(Looper.getMainLooper()).idle()
            }
            frame()
            tap(view!!, 200f, 20f)
            frame()
            assertEquals("a", saved().focusedTileId)
            // b now lies at -80..100 across; its content 140 px below the inset.
            tap(view!!, 50f, 40f + 140f)
            compose.waitUntil(3_000) { saved().focusedTileId == "b" }
            // Hidden under a route, it takes no touches: a tap on the empty desktop clears nothing.
            compose.runOnUiThread { view!!.shown = false }
            frame()
            tap(view!!, 300f, 100f)
            frame()
            assertEquals("b", saved().focusedTileId)
        } finally {
            compose.runOnIdle {
                view?.release()
                activity.get().setContent {}
                f.close()
            }
        }
    }

    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Test
    fun theDesktopMovesTilesByTheirTitleAndResizesThemByTheirGrip() {
        // A focused tile's title moves it, snapping to edges; its grip, which only the focused tile
        // has, resizes it in
        // whole cells with a live size label; one save on release. Tiles a (focused) at 0..180 and
        // b at 220..400, 240
        // high, zoom 1.
        val f = SavedWorkspaceFixture(desktopCollection(), native = true)
        var view: DesktopView? = null
        fun frame() = compose.runOnUiThread {
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(40))
        }
        fun touch(action: Int, vararg fingers: Triple<Int, Float, Float>, index: Int = 0) =
            touchView(view!!, action, *fingers, index = index)
        fun one(x: Float, y: Float) = Triple(0, x, y)
        fun tile(id: String) = f.repo.saved.tiles.first { it.id == id }
        fun aim(viewport: DesktopViewport) {
            runBlocking { assertTrue(f.owner.setViewport(viewport).await()) }
            frame()
        }
        fun surface(left: Int) = compose.runOnUiThread {
            view!!.glView.chromeForTesting().layers.firstOrNull {
                (it.under.first() as TerminalGlFill).left == left
            }
        }
        // A size label's text: the painter's key (`("size", text, ...)`) inside the picture's cut.
        fun TerminalGlPicture.sizeLabel(): String? =
            ((image.key as List<*>).first() as? List<*>)?.takeIf { it.first() == "size" }?.get(1)
                as String?
        fun gripDrawn(left: Int) = compose.runOnUiThread {
            surface(left)!!.over.filterIsInstance<TerminalGlPicture>().any {
                ((it.image.key as List<*>).first() as? List<*>)?.first() == "grip"
            }
        }
        try {
            compose.runOnUiThread {
                view = testDesktopView(activity.get(), f.owner)
                activity
                    .get()
                    .setContentView(
                        android.widget.FrameLayout(activity.get()).apply {
                            addView(view, android.widget.FrameLayout.LayoutParams(400, 302))
                        },
                    )
                view!!.shown = true
                f.owner.foregroundEntry(deliberate = false)
            }
            frame()
            // Before the tiles connect, only Scale content can resize a tile, since a resize in
            // cells measures the
            // tile's terminal. So the test turns Scale content on.
            runBlocking {
                assertTrue(f.owner.settings.update { it.copy(scaleTilesOnResize = true) }.await())
            }
            frame()
            assertTrue(gripDrawn(0))
            assertFalse("unfocused b shows no grip", gripDrawn(220))
            // Where b's grip would be, a drag pans the desktop and b keeps its size; a tap there
            // only focuses b.
            touch(android.view.MotionEvent.ACTION_DOWN, one(390f, 230f))
            touch(android.view.MotionEvent.ACTION_MOVE, one(370f, 210f))
            touch(android.view.MotionEvent.ACTION_UP, one(370f, 210f))
            compose.waitUntil(3_000) {
                frame()
                f.repo.saved.viewport != DesktopViewport()
            }
            assertEquals(TileRect(220f, 0f, 180f, 240f), tile("b").bounds)
            aim(DesktopViewport())
            tap(view!!, 390f, 230f)
            compose.waitUntil(3_000) {
                frame()
                f.repo.saved.focusedTileId == "b"
            }
            assertEquals(TileRect(220f, 0f, 180f, 240f), tile("b").bounds)
            assertTrue(gripDrawn(220))
            assertFalse(gripDrawn(0))
            touch(android.view.MotionEvent.ACTION_DOWN, one(390f, 230f))
            touch(android.view.MotionEvent.ACTION_MOVE, one(370f, 210f))
            touch(android.view.MotionEvent.ACTION_UP, one(370f, 210f))
            compose.waitUntil(3_000) {
                frame()
                tile("b").bounds != TileRect(220f, 0f, 180f, 240f)
            }
            assertTrue(tile("b").bounds!!.width < 180f)
            runBlocking {
                assertTrue(f.owner.settings.update { it.copy(scaleTilesOnResize = false) }.await())
                assertTrue(f.owner.setBounds("b", TileRect(220f, 0f, 180f, 240f), null).await())
                assertTrue(f.owner.focus("a").await())
            }
            compose.runOnUiThread { f.owner.resume() }
            compose.waitUntil(3_000) {
                shadowOf(Looper.getMainLooper()).idle()
                listOf("a", "b").all {
                    f.owner.controller(it)?.state?.value is TerminalUiState.Live
                }
            }
            frame()
            // a's title: from past the (16 px) slop, then each move; sticky snap holds through
            // 20 px, then past 28 px releases the left edge and immediately snaps to b's left
            // (since 40 - 30 = 10 <= 12 dp capture).
            touch(android.view.MotionEvent.ACTION_DOWN, one(60f, 10f))
            touch(android.view.MotionEvent.ACTION_MOVE, one(80f, 10f))
            frame()
            assertNotNull("4 px past the slop, held at the desktop's edge", surface(0))
            touch(android.view.MotionEvent.ACTION_MOVE, one(96f, 10f))
            frame()
            assertNotNull("20 px: still held by the 28 dp release threshold", surface(0))
            touch(android.view.MotionEvent.ACTION_MOVE, one(106f, 10f))
            frame()
            assertNotNull("30 px: releases 0 and snaps to b's left at 40", surface(40))
            assertEquals("nothing saved meanwhile", TileRect(0f, 0f, 180f, 240f), tile("a").bounds)
            touch(android.view.MotionEvent.ACTION_UP, one(106f, 10f))
            compose.waitUntil(3_000) { tile("a").bounds == TileRect(40f, 0f, 180f, 240f) }
            frame()
            assertNotNull(surface(40))
            // A second finger takes a move away: it goes back.
            touch(android.view.MotionEvent.ACTION_DOWN, one(100f, 10f))
            touch(android.view.MotionEvent.ACTION_MOVE, one(130f, 10f))
            frame()
            assertNotNull(surface(54))
            touch(
                android.view.MotionEvent.ACTION_POINTER_DOWN,
                Triple(0, 130f, 10f),
                Triple(1, 300f, 100f),
                index = 1,
            )
            frame()
            assertNotNull(surface(40))
            touch(
                android.view.MotionEvent.ACTION_POINTER_UP,
                Triple(0, 130f, 10f),
                Triple(1, 300f, 100f),
                index = 1,
            )
            touch(android.view.MotionEvent.ACTION_UP, one(130f, 10f))
            // Turning snapping off lets a title-bar move place freely near tile and screen edges.
            runBlocking {
                assertTrue(f.owner.settings.update { it.copy(snapTilesOnMove = false) }.await())
                assertTrue(f.owner.setBounds("a", TileRect(0f, 0f, 180f, 240f), null).await())
            }
            frame()
            touch(android.view.MotionEvent.ACTION_DOWN, one(60f, 10f))
            touch(android.view.MotionEvent.ACTION_MOVE, one(80f, 10f))
            frame()
            assertNotNull("4 px past slop moves freely when snapping is off", surface(4))
            touch(android.view.MotionEvent.ACTION_MOVE, one(112f, 10f))
            frame()
            assertNotNull("36 px does not snap to b's left when snapping is off", surface(36))
            touch(android.view.MotionEvent.ACTION_UP, one(112f, 10f))
            compose.waitUntil(3_000) { tile("a").bounds == TileRect(36f, 0f, 180f, 240f) }
            runBlocking {
                assertTrue(f.owner.settings.update { it.copy(snapTilesOnMove = true) }.await())
                assertTrue(f.owner.setBounds("a", TileRect(40f, 0f, 180f, 240f), null).await())
            }
            frame()
            assertEquals(TileRect(40f, 0f, 180f, 240f), tile("a").bounds)
            // Hidden mid-drag (a route over the desktop), the drag goes too: shown again, a is
            // where it was saved.
            touch(android.view.MotionEvent.ACTION_DOWN, one(100f, 10f))
            touch(android.view.MotionEvent.ACTION_MOVE, one(130f, 10f))
            frame()
            assertNotNull(surface(54))
            compose.runOnUiThread { view!!.shown = false }
            frame()
            compose.runOnUiThread { view!!.shown = true }
            frame()
            assertNotNull(surface(40))
            touch(android.view.MotionEvent.ACTION_UP, one(130f, 10f))
            frame()
            assertEquals(TileRect(40f, 0f, 180f, 240f), tile("a").bounds)
            // A second finger cancels a resize: its label and preview go. (b's grip, once b is
            // focused.)
            tap(view!!, 300f, 150f)
            compose.waitUntil(3_000) {
                frame()
                f.repo.saved.focusedTileId == "b"
            }
            touch(android.view.MotionEvent.ACTION_DOWN, one(390f, 230f))
            touch(android.view.MotionEvent.ACTION_MOVE, one(340f, 180f))
            frame()
            compose.runOnUiThread {
                assertTrue(
                    surface(220)!!.over.filterIsInstance<TerminalGlPicture>().any {
                        it.sizeLabel() != null
                    },
                )
            }
            touch(
                android.view.MotionEvent.ACTION_POINTER_DOWN,
                Triple(0, 340f, 180f),
                Triple(1, 100f, 100f),
                index = 1,
            )
            frame()
            compose.runOnUiThread {
                val b = surface(220)!!
                assertTrue(
                    b.over.filterIsInstance<TerminalGlPicture>().none { it.sizeLabel() != null },
                )
                assertEquals(400, (b.under.first() as TerminalGlFill).right)
            }
            touch(
                android.view.MotionEvent.ACTION_POINTER_UP,
                Triple(0, 340f, 180f),
                Triple(1, 100f, 100f),
                index = 1,
            )
            touch(android.view.MotionEvent.ACTION_UP, one(340f, 180f))
            frame()
            assertEquals(TileRect(220f, 0f, 180f, 240f), tile("b").bounds)
            // b's grip resizes it in whole cells at its text size, with its grid shown as it goes.
            val grid = tile("b").grid!!
            touch(android.view.MotionEvent.ACTION_DOWN, one(390f, 230f))
            touch(android.view.MotionEvent.ACTION_MOVE, one(340f, 180f))
            frame()
            val label = compose.runOnUiThread {
                val b = surface(220)!!
                val size =
                    b.over.filterIsInstance<TerminalGlPicture>().single { it.sizeLabel() != null }
                val back =
                    b.over.filterIsInstance<TerminalGlFill>().single {
                        it.color == DesktopColors.BLACK
                    }
                assertEquals("its label at the bottom-left, on black", 220, back.left)
                assertEquals(back.left, size.left)
                assertTrue(
                    "narrower and shorter",
                    (b.under.first() as TerminalGlFill).let {
                        it.right - it.left < 180 && it.bottom < 240
                    },
                )
                size.sizeLabel()!!
            }
            // Narrower: fewer columns; its rows fill the height it keeps, letterboxing gone.
            val (columns, rows) = label.split("×").map(String::toInt)
            assertTrue("fewer columns than ${grid.columns}", columns < grid.columns)
            touch(android.view.MotionEvent.ACTION_UP, one(340f, 180f))
            compose.waitUntil(3_000) { tile("b").grid == TerminalGrid(columns, rows) }
            val resized = tile("b")
            assertEquals("b", f.repo.saved.focusedTileId)
            assertTrue(resized.bounds!!.width < 180f && resized.bounds!!.height < 240f)
            assertEquals(
                "at the same text size",
                TileTextSize(resized.fontDp()!!, TerminalGrid(columns, rows)),
                resized.textSize,
            )
            frame()
            compose.runOnUiThread {
                assertTrue(
                    "the label goes once saved",
                    surface(220)!!.over.filterIsInstance<TerminalGlPicture>().none {
                        it.sizeLabel() != null
                    },
                )
            }
            // Scale content: a's grip, once a is focused, resizes it freely: its grid is kept and
            // its text refitted, with no size label.
            runBlocking {
                assertTrue(f.owner.settings.update { it.copy(scaleTilesOnResize = true) }.await())
            }
            tap(view!!, 210f, 230f)
            compose.waitUntil(3_000) {
                frame()
                f.repo.saved.focusedTileId == "a"
            }
            assertEquals("the tap only focused a", 180f, tile("a").bounds!!.width)
            val aGrid = tile("a").grid
            touch(android.view.MotionEvent.ACTION_DOWN, one(210f, 230f))
            touch(android.view.MotionEvent.ACTION_MOVE, one(180f, 200f))
            frame()
            compose.runOnUiThread {
                val a = surface(40)!!
                assertTrue(
                    "narrower",
                    (a.under.first() as TerminalGlFill).let { it.right - it.left < 180 },
                )
                assertTrue(
                    a.over.filterIsInstance<TerminalGlPicture>().none { it.sizeLabel() != null },
                )
            }
            touch(android.view.MotionEvent.ACTION_UP, one(180f, 200f))
            compose.waitUntil(3_000) { tile("a").bounds!!.width < 180f }
            assertEquals(aGrid, tile("a").grid)
            assertNull("its text refits", tile("a").textSize)
            assertEquals("a", f.repo.saved.focusedTileId)
            // At zoom 2 a pixel is half a dp: 20 px past the slop moves a 10 dp.
            runBlocking {
                assertTrue(f.owner.settings.update { it.copy(scaleTilesOnResize = false) }.await())
            }
            aim(DesktopViewport(0f, 0f, 2f))
            val a0 = tile("a").bounds!!
            touch(android.view.MotionEvent.ACTION_DOWN, one(100f, 10f))
            touch(android.view.MotionEvent.ACTION_MOVE, one(136f, 10f))
            touch(android.view.MotionEvent.ACTION_UP, one(136f, 10f))
            compose.waitUntil(3_000) { tile("a").bounds != a0 }
            assertEquals(a0.copy(x = a0.x + 10f), tile("a").bounds)
            // At zoom 1.25, its grip keeps whole cells of the zoomed text: the width is the
            // columns' pixels at that size.
            aim(DesktopViewport(100f, 0f, 1.25f))
            val moved = tile("a").bounds!!
            val gripX = (moved.right - 100f) * 1.25f - 10f
            val gripY = moved.bottom * 1.25f - 10f
            touch(android.view.MotionEvent.ACTION_DOWN, one(gripX, gripY))
            touch(android.view.MotionEvent.ACTION_MOVE, one(gripX - 30f, gripY - 30f))
            touch(android.view.MotionEvent.ACTION_UP, one(gripX - 30f, gripY - 30f))
            compose.waitUntil(3_000) { tile("a").textSize != null }
            val zoomed = tile("a")
            val cellWidth =
                com.tntmux.terminal.gl
                    .TerminalFontGeometry(android.graphics.Typeface.MONOSPACE)
                    .cellWidth(zoomed.fontDp()!! * 1.25f)
            assertEquals(
                kotlin.math.ceil(zoomed.grid!!.columns * cellWidth),
                zoomed.bounds!!.width * 1.25f,
                0.01f,
            )
            assertNotEquals("a grid in its own cells", aGrid, zoomed.grid)
            aim(DesktopViewport())
            // A fullscreen tile's title doesn't move it.
            val a = tile("a").bounds!!
            tap(view!!, a.x + a.width - 10f, 10f)
            compose.waitUntil(3_000) { f.repo.saved.fullscreenTileId == "a" }
            frame()
            touch(android.view.MotionEvent.ACTION_DOWN, one(100f, 10f))
            touch(android.view.MotionEvent.ACTION_MOVE, one(160f, 10f))
            touch(android.view.MotionEvent.ACTION_UP, one(160f, 10f))
            frame()
            assertEquals(a, tile("a").bounds)
            assertEquals("a", f.repo.saved.fullscreenTileId)
        } finally {
            compose.runOnIdle {
                view?.release()
                activity.get().setContent {}
                f.close()
            }
        }
    }

    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Test
    fun theDesktopsGripDoubleTapCyclesOtherTmuxClientSizes() {
        // A double-tapped grip matches the next other tmux client's size, with a notice.
        val f = SavedWorkspaceFixture(desktopCollection(), native = true)
        val laptop = com.tntmux.core.connections.TmuxClientSize("/dev/pts/1", 100, 30)
        val desk = com.tntmux.core.connections.TmuxClientSize("/dev/pts/2", 90, 28)
        val gate = CompletableDeferred<Unit>().apply { complete(Unit) }
        var held = gate
        var lookups = 0
        var clients: suspend () -> List<com.tntmux.core.connections.TmuxClientSize> = {
            listOf(laptop, desk)
        }
        f.clientSizes =
            com.tntmux.core.connections.TmuxClientService { _, _ ->
                lookups++
                held.await()
                clients()
            }
        var view: DesktopView? = null
        fun frame() = compose.runOnUiThread {
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(40))
        }
        fun doubleTap(x: Float, y: Float) {
            tap(view!!, x, y)
            idle(100)
            tap(view!!, x, y)
        }
        // The grip's notice: the painter's key (`("notice", text, ...)`) inside its picture's cut.
        fun notice(): String? = compose.runOnUiThread {
            view!!
                .glView
                .chromeForTesting()
                .layers
                .flatMap { it.over }
                .filterIsInstance<TerminalGlPicture>()
                .firstNotNullOfOrNull {
                    ((it.image.key as List<*>).first() as? List<*>)
                        ?.takeIf { key -> key.first() == "notice" }
                        ?.get(1) as String?
                }
        }
        fun grid() = f.repo.saved.tiles.first { it.id == "a" }.grid
        // a's grip, at its saved bottom-right corner (zoom 1, the camera at the origin).
        fun gripX() = f.repo.saved.tiles.first { it.id == "a" }.bounds!!.right - 10f
        fun gripY() = f.repo.saved.tiles.first { it.id == "a" }.bounds!!.bottom - 10f
        try {
            compose.runOnUiThread {
                view = testDesktopView(activity.get(), f.owner)
                activity
                    .get()
                    .setContentView(
                        android.widget.FrameLayout(activity.get()).apply {
                            addView(view, android.widget.FrameLayout.LayoutParams(400, 302))
                        },
                    )
                view!!.shown = true
                f.owner.foregroundEntry(deliberate = false)
            }
            frame()
            // Before it connects, a tile has nothing to match.
            doubleTap(gripX(), gripY())
            compose.waitUntil(3_000) {
                frame()
                notice() == "Connect this tile first"
            }
            assertEquals(0, lookups)
            compose.runOnUiThread {
                shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(5))
                f.owner.resume()
            }
            compose.waitUntil(3_000) {
                shadowOf(Looper.getMainLooper()).idle()
                listOf("a", "b").all {
                    f.owner.controller(it)?.state?.value is TerminalUiState.Live
                }
            }
            frame()
            // Unfocused, b has no grip: a tap where it would be only focuses b, so another there
            // soon after is its
            // grip's first tap, not a double tap.
            tap(view!!, 390f, 230f)
            compose.waitUntil(3_000) {
                frame()
                f.repo.saved.focusedTileId == "b"
            }
            tap(view!!, 390f, 230f)
            frame()
            assertEquals(0, lookups)
            // Likewise a's corner then only focuses a again, ending b's tap.
            tap(view!!, gripX(), gripY())
            compose.waitUntil(3_000) {
                frame()
                f.repo.saved.focusedTileId == "a"
            }
            assertEquals(0, lookups)
            idle(500)
            // a's grip, at its bottom-right: whole cells at its text size, cycling through the
            // clients.
            for ((client, place) in listOf(laptop to "1/2", desk to "2/2")) {
                doubleTap(gripX(), gripY())
                compose.waitUntil(3_000) {
                    frame()
                    notice() == "Matched ${client.name} ($place) · ${client.columns}×${client.rows}"
                }
                compose.waitUntil(3_000) { grid() == TerminalGrid(client.columns, client.rows) }
                assertNotNull(
                    "at its text size",
                    f.repo.saved.tiles.first { it.id == "a" }.fontDp(),
                )
                settleGrid(f.owner.controller("a")!!) { it.frame.value!!.grid == grid() }
            }
            // It shows with the grip, on the focused tile alone.
            runBlocking { assertTrue(f.owner.focus("b").await()) }
            frame()
            assertNull(notice())
            runBlocking { assertTrue(f.owner.focus("a").await()) }
            frame()
            assertNotNull(notice())
            // The notice goes after a few seconds.
            idle(5_000)
            frame()
            assertNull(notice())
            // One lookup at a time: a second double tap while it is out only waits for it.
            held = CompletableDeferred()
            lookups = 0
            doubleTap(gripX(), gripY())
            frame()
            assertEquals("Finding other tmux clients…", notice())
            idle(500)
            doubleTap(gripX(), gripY())
            frame()
            assertEquals(1, lookups)
            held.complete(Unit)
            compose.waitUntil(3_000) {
                frame()
                notice() == "Matched /dev/pts/1 (1/2) · 100×30"
            }
            // Two taps too far apart are two taps, not a match.
            idle(5_000)
            lookups = 0
            tap(view!!, gripX(), gripY())
            idle(800)
            tap(view!!, gripX(), gripY())
            frame()
            assertEquals(0, lookups)
            assertNull(notice())
            // A lookup that fails says why; no other clients says so.
            clients = {
                throw com.tntmux.core.connections.SessionListFailure(
                    com.tntmux.core.connections.SessionFailureKind.PROTOCOL,
                    "Sessions unavailable",
                )
            }
            doubleTap(gripX(), gripY())
            compose.waitUntil(3_000) {
                frame()
                notice() == "Sessions unavailable"
            }
            idle(5_000)
            // A tile shown fullscreen during the lookup keeps its temporary fit.
            idle(5_000)
            clients = { listOf(laptop, desk) }
            held = CompletableDeferred()
            val before = grid()
            doubleTap(gripX(), gripY())
            frame()
            val a = f.repo.saved.tiles.first { it.id == "a" }.bounds!!
            tap(view!!, a.right - 10f, 10f)
            compose.waitUntil(3_000) { f.repo.saved.fullscreenTileId == "a" }
            held.complete(Unit)
            frame()
            tap(view!!, 390f, 10f)
            compose.waitUntil(3_000) {
                frame()
                f.repo.saved.fullscreenTileId == null &&
                    notice() == "Not matched: the tile went fullscreen"
            }
            assertEquals(before, grid())
            idle(5_000)
            clients = { emptyList() }
            doubleTap(gripX(), gripY())
            compose.waitUntil(3_000) {
                frame()
                notice()?.startsWith("No other tmux clients on ") == true
            }
            // A match that can't be saved says so, and leaves the cycle where it was.
            idle(5_000)
            clients = { listOf(laptop, desk) }
            compose.runOnUiThread { f.repo.writeFailure = java.io.IOException("disk full") }
            doubleTap(gripX(), gripY())
            compose.waitUntil(3_000) {
                frame()
                notice() == "Could not match /dev/pts/1"
            }
            compose.runOnUiThread { f.repo.writeFailure = null }
            settleGrid(f.owner.controller("a")!!) { true }
            idle(5_000)
            doubleTap(gripX(), gripY())
            compose.waitUntil(3_000) {
                frame()
                notice() == "Matched /dev/pts/1 (1/2) · 100×30"
            }
            settleGrid(f.owner.controller("a")!!) { it.frame.value!!.grid == grid() }
            // A manual resize starts the cycle over: the next match is the first client again, not
            // the second.
            idle(5_000)
            val (x, y) = gripX() to gripY()
            touchView(view!!, android.view.MotionEvent.ACTION_DOWN, Triple(0, x, y))
            touchView(view!!, android.view.MotionEvent.ACTION_MOVE, Triple(0, x - 40f, y - 30f))
            touchView(view!!, android.view.MotionEvent.ACTION_UP, Triple(0, x - 40f, y - 30f))
            compose.waitUntil(3_000) {
                frame()
                grid() != TerminalGrid(100, 30)
            }
            settleGrid(f.owner.controller("a")!!) { it.frame.value!!.grid == grid() }
            idle(5_000)
            doubleTap(gripX(), gripY())
            compose.waitUntil(3_000) {
                frame()
                notice() == "Matched /dev/pts/1 (1/2) · 100×30"
            }
            settleGrid(f.owner.controller("a")!!) { it.frame.value!!.grid == grid() }
            // Scale content keeps the bounds and refits the text to the client's grid.
            clients = { listOf(desk) }
            runBlocking {
                assertTrue(f.owner.settings.update { it.copy(scaleTilesOnResize = true) }.await())
            }
            settleGrid(f.owner.controller("a")!!) { true }
            val bounds = f.repo.saved.tiles.first { it.id == "a" }.bounds
            idle(5_000)
            doubleTap(gripX(), gripY())
            compose.waitUntil(3_000) {
                frame()
                notice() == "Matched /dev/pts/2 (1/1) · 90×28"
            }
            settleGrid(f.owner.controller("a")!!) { it.frame.value!!.grid == TerminalGrid(90, 28) }
            assertEquals(TerminalGrid(90, 28), grid())
            assertEquals(bounds, f.repo.saved.tiles.first { it.id == "a" }.bounds)
            assertNull(f.repo.saved.tiles.first { it.id == "a" }.textSize)
            // A tile closed during the lookup: its result goes nowhere, and nothing fails.
            idle(5_000)
            held = CompletableDeferred()
            doubleTap(gripX(), gripY())
            frame()
            runBlocking { f.owner.closeTile("a").await() }
            held.complete(Unit)
            frame()
            assertEquals(listOf("b"), f.repo.saved.tiles.map { it.id })
            assertNull(notice())
        } finally {
            compose.runOnIdle {
                view?.release()
                activity.get().setContent {}
                f.close()
            }
        }
    }

    @Test
    fun tileDragAutoPansViewportAtScreenEdgesAndCommitsAtomically() {
        val previousPaused = ShadowChoreographer.isPaused()
        val previousFrameDelay = ShadowChoreographer.getFrameDelay()
        ShadowChoreographer.setPaused(true)
        ShadowChoreographer.setFrameDelay(Duration.ofMillis(16))
        val f = SavedWorkspaceFixture(desktopCollection(), native = true)
        var view: DesktopView? = null
        fun tick(ms: Long = 16L) = compose.runOnUiThread {
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ms))
        }
        fun touch(action: Int, vararg fingers: Triple<Int, Float, Float>, index: Int = 0) =
            touchView(view!!, action, *fingers, index = index)
        fun one(x: Float, y: Float) = Triple(0, x, y)
        fun tile(id: String) = f.repo.saved.tiles.first { it.id == id }
        try {
            compose.runOnUiThread {
                view = testDesktopView(activity.get(), f.owner)
                activity
                    .get()
                    .setContentView(
                        android.widget.FrameLayout(activity.get()).apply {
                            addView(view, android.widget.FrameLayout.LayoutParams(400, 302))
                        },
                    )
                view!!.shown = true
                f.owner.foregroundEntry(deliberate = false)
            }
            tick(40)
            // Start on focused tile a's top-aligned title bar (y = 10 < 48 dp top band): top starts
            // disarmed so horizontal dragging does not pan upward.
            touch(android.view.MotionEvent.ACTION_DOWN, one(90f, 10f))
            touch(android.view.MotionEvent.ACTION_MOVE, one(120f, 10f))
            repeat(3) { tick(16) }
            assertNull(view!!.holder.dragCamera)
            assertEquals(DesktopViewport(), view!!.scene.value.layout!!.camera)
            val writesBeforeAutoPan = f.repo.writes

            // Drag into the right edge band (x = 390 > 400 - 48) and middle height (y = 100).
            touch(android.view.MotionEvent.ACTION_MOVE, one(390f, 100f))
            // A second move while already in the edge band keeps the existing Choreographer frame.
            touch(android.view.MotionEvent.ACTION_MOVE, one(392f, 100f))
            val boundsAtBandEntry = compose.runOnUiThread { view!!.holder.bounds("a")!! }
            repeat(5) { tick(16) }
            val pannedCamera = compose.runOnUiThread { view!!.holder.dragCamera!! }
            val pannedBounds = compose.runOnUiThread { view!!.holder.bounds("a")!! }
            val layoutCamera = compose.runOnUiThread { view!!.scene.value.layout!!.camera }
            assertTrue(
                "auto-pan moves camera right at a bounded pace (got ${pannedCamera.x})",
                pannedCamera.x in 1f..500f,
            )
            assertEquals(0f, pannedCamera.y, 0f)
            assertEquals("synchronous same-vsync layout flush", pannedCamera, layoutCamera)
            assertEquals(
                "tile and camera shift in lockstep",
                pannedCamera.x,
                pannedBounds.x - boundsAtBandEntry.x,
                1e-2f,
            )
            assertEquals("zero disk writes during auto-pan", writesBeforeAutoPan, f.repo.writes)

            // Pulling back inside the viewport removes the pending Choreographer callback at once.
            touch(android.view.MotionEvent.ACTION_MOVE, one(200f, 100f))
            val stoppedCamera = compose.runOnUiThread { view!!.holder.dragCamera!! }
            repeat(5) { tick(16) }
            assertEquals(stoppedCamera, compose.runOnUiThread { view!!.holder.dragCamera })

            // Dropping commits both tile bounds and viewport in one atomic DataStore write.
            val expectedBounds = compose.runOnUiThread { view!!.holder.bounds("a")!! }
            touch(android.view.MotionEvent.ACTION_UP, one(200f, 100f))
            compose.waitUntil(3_000) {
                tick(16)
                f.repo.saved.viewport == stoppedCamera && tile("a").bounds == expectedBounds
            }
            assertEquals("single atomic write on drop", writesBeforeAutoPan + 1, f.repo.writes)
            assertNull(view!!.holder.dragCamera)
            assertNull(view!!.holder.committed)

            // Second-finger cancel mid-auto-pan rolls back both tile and camera with zero saves.
            runBlocking {
                assertTrue(
                    f.owner.setBounds("a", TileRect(0f, 0f, 180f, 240f), DesktopViewport()).await(),
                )
            }
            tick(40)
            touch(android.view.MotionEvent.ACTION_DOWN, one(90f, 10f))
            touch(android.view.MotionEvent.ACTION_MOVE, one(120f, 10f))
            tick(16)
            val writesBeforeCancel = f.repo.writes
            touch(android.view.MotionEvent.ACTION_MOVE, one(390f, 100f))
            repeat(4) { tick(16) }
            assertTrue(compose.runOnUiThread { (view!!.holder.dragCamera?.x ?: 0f) in 1f..500f })
            touch(
                android.view.MotionEvent.ACTION_POINTER_DOWN,
                Triple(0, 390f, 100f),
                Triple(1, 200f, 150f),
                index = 1,
            )
            repeat(4) { tick(16) }
            assertNull(view!!.holder.dragCamera)
            assertNull(view!!.holder.bounds("a"))
            assertEquals(DesktopViewport(), view!!.scene.value.layout!!.camera)
            assertEquals(TileRect(0f, 0f, 180f, 240f), tile("a").bounds)
            assertEquals(DesktopViewport(), f.repo.saved.viewport)
            assertEquals(writesBeforeCancel, f.repo.writes)
            touch(
                android.view.MotionEvent.ACTION_POINTER_UP,
                Triple(0, 390f, 100f),
                Triple(1, 200f, 150f),
                index = 1,
            )
            touch(android.view.MotionEvent.ACTION_UP, one(390f, 100f))

            // Sequential 2-finger -> 3-finger capture mid-auto-pan without an intervening frame
            // tick restores the pre-drag camera immediately, so lifting all 3 fingers saves the
            // pre-drag camera rather than the cancelled auto-pan shift.
            touch(android.view.MotionEvent.ACTION_DOWN, one(90f, 10f))
            touch(android.view.MotionEvent.ACTION_MOVE, one(120f, 10f))
            touch(android.view.MotionEvent.ACTION_MOVE, one(390f, 100f))
            repeat(4) { tick(16) }
            assertTrue(compose.runOnUiThread { (view!!.holder.dragCamera?.x ?: 0f) > 0f })
            touch(
                android.view.MotionEvent.ACTION_POINTER_DOWN,
                Triple(0, 390f, 100f),
                Triple(1, 200f, 150f),
                index = 1,
            )
            touch(
                android.view.MotionEvent.ACTION_POINTER_DOWN,
                Triple(0, 390f, 100f),
                Triple(1, 200f, 150f),
                Triple(2, 100f, 150f),
                index = 2,
            )
            touch(
                android.view.MotionEvent.ACTION_POINTER_UP,
                Triple(0, 390f, 100f),
                Triple(1, 200f, 150f),
                Triple(2, 100f, 150f),
                index = 2,
            )
            touch(
                android.view.MotionEvent.ACTION_POINTER_UP,
                Triple(0, 390f, 100f),
                Triple(1, 200f, 150f),
                index = 1,
            )
            touch(android.view.MotionEvent.ACTION_UP, one(390f, 100f))
            tick(32)
            assertNull(view!!.holder.dragCamera)
            assertEquals(DesktopViewport(), view!!.scene.value.layout!!.camera)
            assertEquals(DesktopViewport(), f.repo.saved.viewport)

            // Simultaneous 3-finger capture mid-auto-pan with keyboardCamera active preserves the
            // pre-drag keyboard camera rather than keeping the cancelled auto-pan shift.
            val kbCamera = DesktopViewport(0f, -40f, 1f)
            compose.runOnUiThread {
                view!!.holder.ime(true)
                view!!.holder.setKeyboardCamera(DesktopViewport(), kbCamera)
                view!!.notificationsGranted = true
            }
            tick(32)
            touch(android.view.MotionEvent.ACTION_DOWN, one(90f, 50f))
            touch(android.view.MotionEvent.ACTION_MOVE, one(120f, 50f))
            touch(android.view.MotionEvent.ACTION_MOVE, one(390f, 100f))
            repeat(4) { tick(16) }
            assertTrue(compose.runOnUiThread { (view!!.holder.dragCamera?.x ?: 0f) > 0f })
            assertEquals(-40f, compose.runOnUiThread { view!!.holder.dragCamera!!.y }, 0f)
            touch(
                android.view.MotionEvent.ACTION_POINTER_DOWN,
                Triple(0, 390f, 100f),
                Triple(1, 200f, 150f),
                Triple(2, 100f, 150f),
                index = 2,
            )
            touch(android.view.MotionEvent.ACTION_CANCEL, one(390f, 100f))
            compose.runOnUiThread {
                view!!.holder.ime(false)
                view!!.holder.clearKeyboardCamera()
                view!!.notificationsGranted = true
            }
            tick(32)
            assertNull(view!!.holder.dragCamera)
            assertEquals(DesktopViewport(), view!!.scene.value.layout!!.camera)

            // Failed atomic save on drop rolls back both tile bounds and committed camera.
            compose.runOnUiThread { f.repo.writeFailure = java.io.IOException("disk full") }
            touch(android.view.MotionEvent.ACTION_DOWN, one(90f, 10f))
            touch(android.view.MotionEvent.ACTION_MOVE, one(120f, 10f))
            touch(android.view.MotionEvent.ACTION_MOVE, one(390f, 100f))
            repeat(4) { tick(16) }
            assertTrue(compose.runOnUiThread { (view!!.holder.dragCamera?.x ?: 0f) > 0f })
            touch(android.view.MotionEvent.ACTION_UP, one(390f, 100f))
            compose.waitUntil(3_000) {
                tick(16)
                view!!.holder.committed == null && view!!.holder.previewed.isEmpty()
            }
            compose.runOnUiThread { f.repo.writeFailure = null }
            assertNull(view!!.holder.dragCamera)
            assertEquals(DesktopViewport(), view!!.scene.value.layout!!.camera)
            assertEquals(TileRect(0f, 0f, 180f, 240f), tile("a").bounds)

            // Hiding the desktop (shown = false) stops active auto-pan immediately.
            touch(android.view.MotionEvent.ACTION_DOWN, one(90f, 10f))
            touch(android.view.MotionEvent.ACTION_MOVE, one(120f, 10f))
            touch(android.view.MotionEvent.ACTION_MOVE, one(390f, 100f))
            repeat(3) { tick(16) }
            assertTrue(compose.runOnUiThread { (view!!.holder.dragCamera?.x ?: 0f) > 0f })
            compose.runOnUiThread { view!!.shown = false }
            repeat(3) { tick(16) }
            assertNull(view!!.holder.dragCamera)
            compose.runOnUiThread { view!!.shown = true }
            tick(32)
            assertEquals(DesktopViewport(), view!!.scene.value.layout!!.camera)
            touch(android.view.MotionEvent.ACTION_CANCEL, one(390f, 100f))

            // Opening a popup over the desktop stops active auto-pan cleanly and prevents repost.
            touch(android.view.MotionEvent.ACTION_DOWN, one(90f, 10f))
            touch(android.view.MotionEvent.ACTION_MOVE, one(120f, 10f))
            touch(android.view.MotionEvent.ACTION_MOVE, one(390f, 100f))
            repeat(3) { tick(16) }
            val cameraBeforePopup = compose.runOnUiThread { view!!.holder.dragCamera!! }
            compose.runOnUiThread { view!!.popups.drawer.open = true }
            touch(android.view.MotionEvent.ACTION_MOVE, one(392f, 100f))
            repeat(4) { tick(16) }
            assertEquals(cameraBeforePopup, compose.runOnUiThread { view!!.holder.dragCamera })
            touch(android.view.MotionEvent.ACTION_CANCEL, one(392f, 100f))
            compose.runOnUiThread { view!!.popups.drawer.open = false }
            tick(32)

            // Auto-pan starting from an active keyboardCamera shifts from it and suppresses it on
            // drop.
            compose.runOnUiThread {
                view!!.holder.ime(true)
                view!!.holder.setKeyboardCamera(DesktopViewport(), kbCamera)
                view!!.notificationsGranted = true
            }
            tick(32)
            touch(android.view.MotionEvent.ACTION_DOWN, one(90f, 50f))
            touch(android.view.MotionEvent.ACTION_MOVE, one(120f, 50f))
            touch(android.view.MotionEvent.ACTION_MOVE, one(390f, 100f))
            repeat(4) { tick(16) }
            val kbPanned = compose.runOnUiThread { view!!.holder.dragCamera!! }
            assertEquals(-40f, kbPanned.y, 0f)
            assertTrue(kbPanned.x > 0f)
            touch(android.view.MotionEvent.ACTION_UP, one(390f, 100f))
            compose.waitUntil(3_000) {
                tick(16)
                f.repo.saved.viewport == kbPanned
            }
            assertNull(view!!.holder.keyboardCamera)
            assertTrue(view!!.holder.keyboardCameraSuppressed)
            compose.runOnUiThread {
                view!!.holder.ime(false)
                view!!.holder.clearKeyboardCamera()
            }
            runBlocking {
                assertTrue(
                    f.owner.setBounds("a", TileRect(0f, 0f, 180f, 240f), DesktopViewport()).await(),
                )
            }
            tick(40)

            // Live tile frame-rate classification throttles to 200 ms during auto-pan and settles
            // immediately when auto-pan stops.
            runBlocking {
                assertTrue(
                    f.owner
                        .setBounds("a", TileRect(220f, 0f, 180f, 240f), DesktopViewport())
                        .await(),
                )
                assertTrue(f.owner.setBounds("b", TileRect(20f, 0f, 180f, 240f), null).await())
                assertTrue(f.owner.focus("a").await())
            }
            tick(40)
            compose.runOnUiThread { f.owner.resume() }
            compose.waitUntil(3_000) {
                tick(16)
                listOf("a", "b").all {
                    f.owner.controller(it)?.state?.value is TerminalUiState.Live
                }
            }
            val bController = f.owner.controller("b")!!
            assertNull("b starts fully watched", bController.outputRate.value)
            touch(android.view.MotionEvent.ACTION_DOWN, one(300f, 10f))
            touch(android.view.MotionEvent.ACTION_MOVE, one(330f, 10f))
            touch(android.view.MotionEvent.ACTION_MOVE, one(400f, 100f))
            // Frame 0 seeds clock, frame 1 (16 ms) pans camera ~7.7 dp (b still > 0 -> FULL,
            // recording classifiedAt), frames 2..7 (~112 ms < 200 ms) pan b past -6.75 dp left
            // edge while 200 ms throttle holds b at FULL.
            repeat(7) { tick(16) }
            assertNull("throttled below 200 ms", bController.outputRate.value)
            // Advancing past 200 ms lets throttled classification slow b to 10 fps.
            repeat(10) { tick(16) }
            assertEquals(10, bController.outputRate.value)
            // Cancelling stops auto-pan and immediately restores b's resting rate.
            touch(android.view.MotionEvent.ACTION_CANCEL, one(400f, 100f))
            tick(32)
            assertNull(
                "resting rate restores immediately after cancel",
                bController.outputRate.value,
            )
            runBlocking {
                assertTrue(
                    f.owner.setBounds("a", TileRect(0f, 0f, 180f, 240f), DesktopViewport()).await(),
                )
                assertTrue(f.owner.setBounds("b", TileRect(220f, 0f, 180f, 240f), null).await())
            }
            tick(40)

            // Pushing a top-aligned tile straight up (>= 4 dp closer) arms top edge; ACTION_CANCEL
            // stops auto-pan and rolls back.
            touch(android.view.MotionEvent.ACTION_DOWN, one(90f, 12f))
            touch(android.view.MotionEvent.ACTION_MOVE, one(90f, -10f))
            repeat(4) { tick(16) }
            val writesBeforeActionCancel = f.repo.writes
            assertTrue(compose.runOnUiThread { (view!!.holder.dragCamera?.y ?: 0f) < 0f })
            touch(android.view.MotionEvent.ACTION_CANCEL, one(90f, -10f))
            repeat(3) { tick(16) }
            assertNull(view!!.holder.dragCamera)
            assertEquals(DesktopViewport(), view!!.scene.value.layout!!.camera)
            assertEquals(DesktopViewport(), f.repo.saved.viewport)
            assertEquals(writesBeforeActionCancel, f.repo.writes)

            // Pushing against the +1,000,000 world limit clamps cleanly and stops ticking.
            runBlocking {
                assertTrue(
                    f.owner
                        .setBounds(
                            "a",
                            TileRect(999_720f, 0f, 180f, 240f),
                            DesktopViewport(999_650f, 0f, 1f),
                        )
                        .await(),
                )
            }
            tick(40)
            touch(android.view.MotionEvent.ACTION_DOWN, one(120f, 10f))
            touch(android.view.MotionEvent.ACTION_MOVE, one(395f, 100f))
            repeat(8) { tick(16) }
            val pinnedCamera = compose.runOnUiThread { view!!.holder.dragCamera!! }
            val pinnedBounds = compose.runOnUiThread { view!!.holder.bounds("a")!! }
            assertEquals(1_000_000f, pinnedBounds.x, 0f)
            assertTrue(pinnedCamera.x > 999_650f)
            repeat(4) { tick(16) }
            assertEquals(pinnedCamera, compose.runOnUiThread { view!!.holder.dragCamera })
            touch(android.view.MotionEvent.ACTION_CANCEL, one(395f, 100f))

            // Grip resize drags near the viewport edge never activate auto-pan.
            runBlocking {
                assertTrue(f.owner.settings.update { it.copy(scaleTilesOnResize = true) }.await())
                assertTrue(
                    f.owner.setBounds("a", TileRect(0f, 0f, 180f, 240f), DesktopViewport()).await(),
                )
                assertTrue(f.owner.focus("b").await())
            }
            tick(40)
            touch(android.view.MotionEvent.ACTION_DOWN, one(390f, 230f))
            touch(android.view.MotionEvent.ACTION_MOVE, one(398f, 230f))
            repeat(4) { tick(16) }
            assertNull(view!!.holder.dragCamera)
            assertEquals(DesktopViewport(), view!!.scene.value.layout!!.camera)
            touch(android.view.MotionEvent.ACTION_CANCEL, one(398f, 230f))

            // Closing the dragged tile remotely mid-auto-pan cancels the drag and rolls back
            // camera.
            runBlocking { assertTrue(f.owner.focus("a").await()) }
            tick(32)
            touch(android.view.MotionEvent.ACTION_DOWN, one(90f, 10f))
            touch(android.view.MotionEvent.ACTION_MOVE, one(120f, 10f))
            touch(android.view.MotionEvent.ACTION_MOVE, one(390f, 100f))
            repeat(4) { tick(16) }
            assertTrue(compose.runOnUiThread { (view!!.holder.dragCamera?.x ?: 0f) > 0f })
            runBlocking { assertTrue(f.owner.closeTile("a").await()) }
            repeat(3) { tick(16) }
            assertNull(view!!.holder.dragCamera)
            assertEquals(DesktopViewport(), view!!.scene.value.layout!!.camera)
            touch(android.view.MotionEvent.ACTION_CANCEL, one(390f, 100f))
        } finally {
            compose.runOnUiThread {
                view?.release()
                activity.get().setContent {}
                f.close()
            }
            ShadowChoreographer.setPaused(previousPaused)
            ShadowChoreographer.setFrameDelay(previousFrameDelay)
        }
    }

    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Test
    fun oneFingerTapAndDragZoomsDesktopAndCoexistsWithFocusPanSelectionAndFullscreen() {
        // Tiles a (focused) at 0..180 and b at 220..400, 240 high, on a 400 by 302 desktop
        // (density 1, slop 16 px, viewport center (200, 151)).
        fun animations(scale: Float) {
            android.animation.ValueAnimator::class
                .java
                .getDeclaredMethod("setDurationScale", Float::class.javaPrimitiveType)
                .invoke(null, scale)
        }
        val f = SavedWorkspaceFixture(desktopCollection(), native = true)
        var view: DesktopView? = null
        fun frame() = compose.runOnUiThread {
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(16))
        }
        fun touch(
            action: Int,
            vararg fingers: Triple<Int, Float, Float>,
            index: Int = 0,
            tool: Int = android.view.MotionEvent.TOOL_TYPE_FINGER,
        ) = touchView(view!!, action, *fingers, index = index, tool = tool)
        fun one(x: Float, y: Float) = Triple(0, x, y)
        fun saved() = f.repo.saved
        fun camera() = saved().viewport
        fun preview() = view!!.glView.previewForTesting()
        fun aim(viewport: DesktopViewport) {
            runBlocking { assertTrue(f.owner.setViewport(viewport).await()) }
            frame()
        }
        try {
            // Keep DesktopMenuTargetView's infinite shimmer ValueAnimator from advancing
            // Robolectric's virtual clock past doubleTapTimeout during idle(100).
            animations(0f)
            compose.runOnUiThread {
                view = testDesktopView(activity.get(), f.owner)
                activity
                    .get()
                    .setContentView(
                        android.widget.FrameLayout(activity.get()).apply {
                            addView(view, android.widget.FrameLayout.LayoutParams(400, 302))
                        },
                    )
                view!!.shown = true
                f.owner.foregroundEntry(deliberate = false)
                f.owner.resume()
            }
            val desktop = view!!
            compose.waitUntil(3_000) {
                shadowOf(Looper.getMainLooper()).idle()
                listOf("a", "b").all {
                    f.owner.controller(it)?.state?.value is TerminalUiState.Live
                }
            }
            frame()
            val slop = android.view.ViewConfiguration.get(activity.get()).scaledTouchSlop.toFloat()

            // 1. Empty desktop (tile focused): tap 1 clears focus, tap 2 drags down to zoom IN
            // around viewport center (200, 151), then commits once on release.
            tap(desktop, 200f, 100f)
            idle(100)
            assertNull(saved().focusedTileId)
            val writesBefore = f.repo.writes
            touch(android.view.MotionEvent.ACTION_DOWN, one(200f, 100f))
            touch(android.view.MotionEvent.ACTION_MOVE, one(200f, 100f + slop + 150f))
            compose.runOnUiThread { assertEquals(2f, preview().scale, 1e-3f) }
            touch(android.view.MotionEvent.ACTION_UP, one(200f, 100f + slop + 150f))
            compose.waitUntil(3_000) { camera() != DesktopViewport() }
            assertEquals("single commit on lift", writesBefore + 1, f.repo.writes)
            assertEquals(2f, camera()!!.zoom, 1e-3f)
            assertEquals("viewport center stays stationary", 100f, camera()!!.x, 1e-2f)
            assertEquals(75.5f, camera()!!.y, 1e-2f)

            // 2. Dragging UP zooms OUT and extends reach when revealing off-screen tiles.
            tap(desktop, 200f, 200f)
            idle(100)
            touch(android.view.MotionEvent.ACTION_DOWN, one(200f, 200f))
            touch(android.view.MotionEvent.ACTION_MOVE, one(200f, 200f - slop - 150f))
            compose.runOnUiThread {
                assertEquals(0.5f, preview().scale, 1e-3f)
                val area = desktop.scene.value.layout!!.area
                assertTrue("reach expanded beyond desktop width", area.width > 400)
                assertTrue("reach expanded beyond desktop height", area.height > 302)
            }
            touch(android.view.MotionEvent.ACTION_UP, one(200f, 200f - slop - 150f))
            compose.waitUntil(3_000) { kotlin.math.abs((camera()?.zoom ?: 0f) - 1f) < 1e-2f }
            assertEquals(0f, camera()!!.x, 1e-2f)
            assertEquals(0f, camera()!!.y, 1e-2f)

            // 3. ACTION_CANCEL mid-zoom restores saved camera with zero writes.
            aim(DesktopViewport())
            tap(desktop, 200f, 100f)
            idle(100)
            val writesBeforeCancel = f.repo.writes
            touch(android.view.MotionEvent.ACTION_DOWN, one(200f, 100f))
            touch(android.view.MotionEvent.ACTION_MOVE, one(200f, 100f + slop + 100f))
            compose.runOnUiThread { assertTrue(preview().scale > 1f) }
            touch(android.view.MotionEvent.ACTION_CANCEL, one(200f, 100f + slop + 100f))
            frame()
            compose.runOnUiThread { assertEquals(TerminalGlPreview.NONE, preview()) }
            assertEquals(DesktopViewport(), camera())
            assertEquals(writesBeforeCancel, f.repo.writes)

            // 4. Waiting past doubleTapTimeout or dragging horizontally still pans (zoom stays 1).
            val doubleTapTimeout = android.view.ViewConfiguration.getDoubleTapTimeout().toLong()
            tap(desktop, 200f, 100f)
            idle(doubleTapTimeout + 50L)
            touch(android.view.MotionEvent.ACTION_DOWN, one(200f, 100f))
            touch(android.view.MotionEvent.ACTION_MOVE, one(200f, 100f + slop + 40f))
            touch(android.view.MotionEvent.ACTION_UP, one(200f, 100f + slop + 40f))
            compose.waitUntil(3_000) { camera() != DesktopViewport() }
            assertEquals("expired tap pans instead of zooming", 1f, camera()!!.zoom, 1e-4f)
            assertTrue(camera()!!.y < 0f)
            aim(DesktopViewport())

            tap(desktop, 200f, 100f)
            idle(100)
            touch(android.view.MotionEvent.ACTION_DOWN, one(200f, 100f))
            touch(android.view.MotionEvent.ACTION_MOVE, one(200f + slop + 40f, 100f))
            touch(android.view.MotionEvent.ACTION_UP, one(200f + slop + 40f, 100f))
            compose.waitUntil(3_000) { camera() != DesktopViewport() }
            assertEquals("horizontal drag pans instead of zooming", 1f, camera()!!.zoom, 1e-4f)
            assertTrue(camera()!!.x < 0f)
            aim(DesktopViewport())

            // 5. Mouse double-tap-and-drag (and mouse Tap 2 after a finger Tap 1) never zooms.
            tap(desktop, 200f, 100f)
            idle(100)
            touch(
                android.view.MotionEvent.ACTION_DOWN,
                one(200f, 100f),
                tool = android.view.MotionEvent.TOOL_TYPE_MOUSE,
            )
            touch(
                android.view.MotionEvent.ACTION_MOVE,
                one(200f, 100f + slop + 40f),
                tool = android.view.MotionEvent.TOOL_TYPE_MOUSE,
            )
            touch(
                android.view.MotionEvent.ACTION_UP,
                one(200f, 100f + slop + 40f),
                tool = android.view.MotionEvent.TOOL_TYPE_MOUSE,
            )
            compose.waitUntil(3_000) { camera() != DesktopViewport() }
            assertEquals("mouse Tap 2 does not one-finger zoom", 1f, camera()!!.zoom, 1e-4f)
            aim(DesktopViewport())

            tap(desktop, 200f, 100f, tool = android.view.MotionEvent.TOOL_TYPE_MOUSE)
            idle(100)
            touch(
                android.view.MotionEvent.ACTION_DOWN,
                one(200f, 100f),
                tool = android.view.MotionEvent.TOOL_TYPE_MOUSE,
            )
            touch(
                android.view.MotionEvent.ACTION_MOVE,
                one(200f, 100f + slop + 40f),
                tool = android.view.MotionEvent.TOOL_TYPE_MOUSE,
            )
            touch(
                android.view.MotionEvent.ACTION_UP,
                one(200f, 100f + slop + 40f),
                tool = android.view.MotionEvent.TOOL_TYPE_MOUSE,
            )
            compose.waitUntil(3_000) { camera() != DesktopViewport() }
            assertEquals("mouse does not one-finger zoom", 1f, camera()!!.zoom, 1e-4f)
            aim(DesktopViewport())

            // 6. With NO tile focused, tap-and-drag over a tile zooms (works even when tiles fill
            // the screen). Holding Tap 2 still until long-press selection starts disarms zoom.
            assertNull(saved().focusedTileId)
            tap(desktop, 90f, 100f)
            compose.waitUntil(3_000) { saved().focusedTileId == "a" }
            idle(100)
            touch(android.view.MotionEvent.ACTION_DOWN, one(90f, 100f))
            touch(android.view.MotionEvent.ACTION_MOVE, one(90f, 100f + slop + 75f))
            touch(android.view.MotionEvent.ACTION_UP, one(90f, 100f + slop + 75f))
            compose.waitUntil(3_000) { camera()!!.zoom > 1.2f }
            aim(DesktopViewport())

            // Long-press on Tap 2 over a newly focused tile starts selection and disarms zoom.
            runBlocking { assertTrue(f.owner.clearFocus().await()) }
            frame()
            val emulator = compose.runOnUiThread {
                f.owner.controller("a")!!.frame.value!!.panes.single().engine.emulator.value!!
            }
            compose.runOnUiThread {
                emulator.writeInput("\u001b[2J\u001b[3;10Hhello world".encodeToByteArray())
            }
            frame()
            tap(desktop, 90f, 100f)
            compose.waitUntil(3_000) { saved().focusedTileId == "a" }
            idle(100)
            val longPress = android.view.ViewConfiguration.getLongPressTimeout().toLong()
            touch(android.view.MotionEvent.ACTION_DOWN, one(90f, 100f))
            idle(longPress + 50L)
            touch(android.view.MotionEvent.ACTION_MOVE, one(90f, 100f + slop + 60f))
            compose.runOnUiThread { assertEquals(TerminalGlPreview.NONE, preview()) }
            touch(android.view.MotionEvent.ACTION_UP, one(90f, 100f + slop + 60f))
            frame()
            assertEquals("selection kept touch out of desktop zoom", 1f, camera()!!.zoom, 1e-4f)
            assertNotNull(
                "long press actually started selection",
                compose.runOnUiThread { desktop.popups.selection },
            )
            // Clear selection by tapping focused tile a away from its handles and toolbar.
            compose.waitForIdle()
            tap(desktop, 20f, 50f)
            frame()
            assertNull(compose.runOnUiThread { desktop.popups.selection })
            idle(doubleTapTimeout + 50L)

            // With no tile focused, tapping near tile a's right edge focuses a, but a follow-up
            // vertical drag on adjacent unfocused tile b within 48 dp pans instead of zooming.
            runBlocking { assertTrue(f.owner.clearFocus().await()) }
            frame()
            tap(desktop, 178f, 100f)
            compose.waitUntil(3_000) { saved().focusedTileId == "a" }
            idle(100)
            touch(android.view.MotionEvent.ACTION_DOWN, one(222f, 100f))
            touch(android.view.MotionEvent.ACTION_MOVE, one(222f, 100f + slop + 60f))
            touch(android.view.MotionEvent.ACTION_UP, one(222f, 100f + slop + 60f))
            compose.waitUntil(3_000) { camera() != DesktopViewport() }
            assertEquals(
                "adjacent unfocused tile pans instead of zooming",
                1f,
                camera()!!.zoom,
                1e-4f,
            )
            assertTrue(camera()!!.y < 0f)
            aim(DesktopViewport())

            // 7. While tile a IS focused, tapping unfocused tile b to focus and immediately
            // dragging vertically scrolls b instead of accidentally zooming the desktop.
            assertEquals("a", saved().focusedTileId)
            tap(desktop, 300f, 100f)
            compose.waitUntil(3_000) { saved().focusedTileId == "b" }
            idle(100)
            touch(android.view.MotionEvent.ACTION_DOWN, one(300f, 100f))
            touch(android.view.MotionEvent.ACTION_MOVE, one(300f, 100f + slop + 80f))
            compose.runOnUiThread { assertEquals(TerminalGlPreview.NONE, preview()) }
            touch(android.view.MotionEvent.ACTION_UP, one(300f, 100f + slop + 80f))
            frame()
            assertEquals(1f, camera()!!.zoom, 1e-4f)

            // 8. Blank area of a title bar supports tap-and-drag zoom without moving the tile;
            // focused terminal content double-tap still selects instead of zooming.
            val bBefore = saved().tiles.first { it.id == "b" }.bounds!!
            tap(desktop, 130f, 12f)
            compose.waitUntil(3_000) { saved().focusedTileId == "a" }
            idle(100)
            val aBefore = saved().tiles.first { it.id == "a" }.bounds!!
            touch(android.view.MotionEvent.ACTION_DOWN, one(130f, 12f))
            touch(android.view.MotionEvent.ACTION_MOVE, one(130f, 12f + slop + 75f))
            touch(android.view.MotionEvent.ACTION_UP, one(130f, 12f + slop + 75f))
            compose.waitUntil(3_000) { camera()!!.zoom > 1.2f }
            assertEquals(
                "title bar did not move tile a",
                aBefore,
                saved().tiles.first { it.id == "a" }.bounds,
            )
            assertEquals(bBefore, saved().tiles.first { it.id == "b" }.bounds)
            aim(DesktopViewport())

            // Blank title bar tap followed by a horizontal drag still moves focused tile a.
            tap(desktop, 130f, 12f)
            idle(100)
            touch(android.view.MotionEvent.ACTION_DOWN, one(130f, 12f))
            touch(android.view.MotionEvent.ACTION_MOVE, one(130f + slop + 40f, 12f))
            touch(android.view.MotionEvent.ACTION_UP, one(130f + slop + 40f, 12f))
            compose.waitUntil(3_000) { saved().tiles.first { it.id == "a" }.bounds != aBefore }
            assertEquals("horizontal drag on title bar did not zoom", 1f, camera()!!.zoom, 1e-4f)
            runBlocking { assertTrue(f.owner.setBounds("a", aBefore, null).await()) }
            frame()

            // Blank title bar tap followed by a vertical drag inside focused terminal content
            // within 48 dp does not hijack the terminal into desktop zoom.
            tap(desktop, 130f, 20f)
            idle(100)
            touch(android.view.MotionEvent.ACTION_DOWN, one(130f, 55f))
            touch(android.view.MotionEvent.ACTION_MOVE, one(130f, 55f + slop + 60f))
            compose.runOnUiThread { assertEquals(TerminalGlPreview.NONE, preview()) }
            touch(android.view.MotionEvent.ACTION_UP, one(130f, 55f + slop + 60f))
            frame()
            assertEquals(1f, camera()!!.zoom, 1e-4f)

            // Focused terminal content double-tap-and-drag selects a word, never zooms.
            val pane = compose.runOnUiThread { desktop.terminalPanes().single() }
            val wordX = pane.left + 11.5f * pane.cellWidth
            val wordY = pane.top + 2.5f * pane.cellHeight
            tap(desktop, wordX, wordY)
            idle(100)
            touch(android.view.MotionEvent.ACTION_DOWN, one(wordX, wordY))
            touch(android.view.MotionEvent.ACTION_MOVE, one(wordX, wordY + slop + 80f))
            compose.runOnUiThread { assertEquals(TerminalGlPreview.NONE, preview()) }
            touch(android.view.MotionEvent.ACTION_UP, one(wordX, wordY + slop + 80f))
            frame()
            assertEquals(1f, camera()!!.zoom, 1e-4f)
            assertNotNull(
                "focused terminal double-tap still selected text",
                compose.runOnUiThread { desktop.popups.selection },
            )
            compose.waitForIdle()
            tap(desktop, 20f, 100f)
            frame()
            assertNull(compose.runOnUiThread { desktop.popups.selection })
            idle(doubleTapTimeout + 50L)

            // A slow tap held past longPressTimeout on a blank title bar does not arm zoom.
            touch(android.view.MotionEvent.ACTION_DOWN, one(130f, 12f))
            idle(longPress + 50L)
            touch(android.view.MotionEvent.ACTION_UP, one(130f, 12f))
            idle(100)
            touch(android.view.MotionEvent.ACTION_DOWN, one(130f, 12f))
            touch(android.view.MotionEvent.ACTION_MOVE, one(130f, 12f + slop + 40f))
            compose.runOnUiThread { assertEquals(TerminalGlPreview.NONE, preview()) }
            touch(android.view.MotionEvent.ACTION_CANCEL, one(130f, 12f + slop + 40f))
            frame()
            assertEquals(1f, camera()!!.zoom, 1e-4f)

            // Opening a popup over the desktop clears any pending zoom tap, and a left-edge peek
            // disarms an armed one-finger zoom before it latches.
            tap(desktop, 200f, 100f)
            compose.waitUntil(3_000) { saved().focusedTileId == null }
            compose.runOnUiThread { desktop.popups.drawer.open = true }
            frame()
            compose.runOnUiThread { desktop.popups.drawer.open = false }
            frame()
            idle(80)
            touch(android.view.MotionEvent.ACTION_DOWN, one(200f, 100f))
            touch(android.view.MotionEvent.ACTION_MOVE, one(200f, 100f + slop + 40f))
            touch(android.view.MotionEvent.ACTION_UP, one(200f, 100f + slop + 40f))
            compose.waitUntil(3_000) { camera() != DesktopViewport() }
            assertEquals("popup cleared pending zoom tap", 1f, camera()!!.zoom, 1e-4f)
            aim(DesktopViewport())

            tap(desktop, 10f, 260f)
            idle(100)
            touch(android.view.MotionEvent.ACTION_DOWN, one(10f, 260f))
            idle(DRAWER_PEEK_MILLIS + 50L)
            assertTrue(compose.runOnUiThread { desktop.popups.drawer.claimed })
            touch(android.view.MotionEvent.ACTION_MOVE, one(10f, 260f + slop + 60f))
            compose.runOnUiThread { assertEquals(TerminalGlPreview.NONE, preview()) }
            touch(android.view.MotionEvent.ACTION_UP, one(10f, 260f + slop + 60f))
            frame()
            assertEquals(1f, camera()!!.zoom, 1e-4f)

            // Tap 2 dragging vertically from a title button within double-tap slop does not zoom,
            // and tapping it still toggles fullscreen.
            runBlocking { assertTrue(f.owner.focus("a").await()) }
            frame()
            tap(desktop, 130f, 12f)
            idle(100)
            touch(android.view.MotionEvent.ACTION_DOWN, one(170f, 12f))
            touch(android.view.MotionEvent.ACTION_MOVE, one(170f, 12f + slop + 40f))
            compose.runOnUiThread { assertEquals(TerminalGlPreview.NONE, preview()) }
            touch(android.view.MotionEvent.ACTION_CANCEL, one(170f, 12f + slop + 40f))
            frame()
            assertEquals(1f, camera()!!.zoom, 1e-4f)

            tap(desktop, 130f, 12f)
            idle(100)
            touch(android.view.MotionEvent.ACTION_DOWN, one(170f, 12f))
            touch(android.view.MotionEvent.ACTION_UP, one(170f, 12f))
            compose.waitUntil(3_000) { saved().fullscreenTileId == "a" }
            frame()

            // 9. Fullscreen ignores one-finger desktop camera zoom.
            tap(desktop, 130f, 12f)
            idle(100)
            touch(android.view.MotionEvent.ACTION_DOWN, one(130f, 12f))
            touch(android.view.MotionEvent.ACTION_MOVE, one(130f, 12f + slop + 80f))
            compose.runOnUiThread { assertEquals(TerminalGlPreview.NONE, preview()) }
            touch(android.view.MotionEvent.ACTION_UP, one(130f, 12f + slop + 80f))
            frame()
            assertEquals("a", saved().fullscreenTileId)
            assertEquals(1f, camera()!!.zoom, 1e-4f)
        } finally {
            animations(1f)
            compose.runOnIdle {
                view?.release()
                activity.get().setContent {}
                f.close()
            }
        }
    }
}
