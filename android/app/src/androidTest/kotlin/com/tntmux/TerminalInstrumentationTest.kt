package com.tntmux

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.pm.ActivityInfo
import android.graphics.Bitmap
import android.graphics.Rect
import android.graphics.Typeface
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.system.Os
import android.view.KeyCharacterMap
import android.view.KeyEvent
import android.view.PixelCopy
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.widget.FrameLayout
import androidx.compose.runtime.getValue
import androidx.compose.ui.test.ComposeTimeoutException
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.printToString
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.LargeTest
import androidx.test.platform.app.InstrumentationRegistry
import com.tntmux.core.connections.toCoreHostConfig
import com.tntmux.core.input.LatchState
import com.tntmux.core.input.TerminalModifier
import com.tntmux.core.model.AuthFlavor
import com.tntmux.core.model.SavedHost
import com.tntmux.core.model.TerminalGrid
import com.tntmux.core.workspace.PasteRequestResult
import com.tntmux.core.workspace.SignInHost
import com.tntmux.core.workspace.TerminalConnection
import com.tntmux.core.workspace.TerminalEngine
import com.tntmux.core.workspace.TerminalListener
import com.tntmux.core.workspace.TerminalService
import com.tntmux.core.workspace.TerminalUiState
import com.tntmux.core.workspace.fullscreenPresentationSet
import com.tntmux.ffi.HostKeyFirstContact
import com.tntmux.ffi.HostPin
import com.tntmux.ffi.PaneSnapshot
import com.tntmux.ffi.SessionIdentity
import com.tntmux.ffi.SessionSnapshot
import com.tntmux.ffi.WindowSnapshot
import com.tntmux.programs.Programs
import com.tntmux.terminal.engine.TermlibTerminalEngineFactory
import com.tntmux.terminal.engine.visibleTextForTesting
import com.tntmux.terminal.gl.TerminalFontGeometry
import com.tntmux.terminal.gl.TerminalGlChrome
import com.tntmux.terminal.gl.TerminalGlChromeLayer
import com.tntmux.terminal.gl.TerminalGlDesktopTerminal
import com.tntmux.terminal.gl.TerminalGlDesktopView
import com.tntmux.terminal.gl.TerminalGlFill
import com.tntmux.terminal.gl.TerminalGlPicture
import com.tntmux.terminal.gl.TerminalGlPreview
import com.tntmux.terminal.termlib.TerminalGlDesktopTerminalForTesting
import com.tntmux.terminal.termlib.TerminalGlImageForTesting
import com.tntmux.terminal.termlib.cellsForTesting
import com.tntmux.terminal.termlib.cursorForTesting
import com.tntmux.terminal.termlib.isClosedForTesting
import com.tntmux.terminal.termlib.rereadScreenForTesting
import com.tntmux.terminal.termlib.setTerminalKeyLookupForTesting
import com.tntmux.terminal.termlib.surfaceViewForTesting
import com.tntmux.terminal.termlib.terminalGlDesktopImageForTesting
import com.tntmux.terminal.termlib.terminalGlImageForTesting
import com.tntmux.terminal.termlib.visibleTextForTesting
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.connectbot.terminal.TerminalEmulatorFactory
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

private const val SHELL_SESSION = "tntmux-shell"
private const val SEED_MARKER = "SEED-MARKER"
private const val ECHO_MARKER = "tntmux-ok"
private const val CTRL_RECOVERED = "CTRL-RECOVERED"
private const val CTRL_PROMPT = "CTRL-READY>"
private const val POST_CTRL_PROMPT = "POST-CTRL>"
private const val FLOOD_PROMPT = "FLOOD-READY>"
private const val FLOOD_RECOVERED = "FLOOD-RECOVERED"
private const val POST_FLOOD_PROMPT = "POST-FLOOD>"
private const val IME_HIDDEN_OBSERVATION_MILLIS = 1_000L

@RunWith(AndroidJUnit4::class)
@LargeTest
class TerminalInstrumentationTest {
    @get:Rule val composeRule = createAndroidComposeRule<MainActivity>()

    private val instrumentation
        get() = InstrumentationRegistry.getInstrumentation()

    @Test
    fun testStaticFixtureParsesThroughNativeTermlib() {
        // The device ABI's native libvterm parses text and color into the snapshot that the GL
        // desktop draws.
        // testGlDesktopSurfaceDrawsWhatItsSoftwareReplayDraws checks how the desktop draws a
        // snapshot.
        val emulator = TerminalEmulatorFactory.create(initialRows = 4, initialCols = 40)
        try {
            composeRule.runOnUiThread {
                emulator.writeInput("\u001b[32mSTATIC-ANSI\u001b[0m".encodeToByteArray())
            }
            composeRule.waitUntil(5_000) {
                composeRule.runOnUiThread { emulator.rereadScreenForTesting() }
                emulator.visibleTextForTesting().contains("STATIC-ANSI")
            }
            // Each cell is "text width foreground background flags"; a blank cell's text is a
            // space, so read from the end.
            val foregrounds = emulator.cellsForTesting(0).map { it.split(' ').takeLast(3).first() }
            val green = foregrounds[0].toLong(16).toInt()
            assertTrue(
                "SGR 32's green: ${foregrounds[0]}",
                (green shr 8 and 0xFF) > (green shr 16 and 0xFF) &&
                    (green shr 8 and 0xFF) > (green and 0xFF),
            )
            assertNotEquals("then the default color", foregrounds[0], foregrounds[20])
        } finally {
            emulator.close()
        }
    }

    /**
     * The GL desktop's pixel lane: its surface on the emulator's real GLES stack draws what the
     * software replay of the same frame draws ([terminalGlDesktopImageForTesting]): chrome in two
     * layers, a picture, translucent chrome over a terminal and the terminal's text, within a level
     * per channel of blending; and the same frame under a camera move in progress, redrawn whole.
     */
    @Test
    fun testGlDesktopSurfaceDrawsWhatItsSoftwareReplayDraws() {
        val activity = composeRule.activity
        val width = 400
        val height = 300
        val red = 0xFFFF0000.toInt()
        val title = terminalGlImageForTesting("title", 40, 8, IntArray(40 * 8) { red })
        val chrome =
            TerminalGlChrome(
                0xFF191919.toInt(),
                listOf(
                    TerminalGlChromeLayer(
                        0f,
                        listOf(
                            TerminalGlFill(10, 10, 230, 160, 0xFF2B2B2B.toInt()),
                            TerminalGlPicture(12, 12, title),
                        ),
                        over = listOf(TerminalGlFill(40, 40, 120, 110, 0x80FFFFFF.toInt())),
                    ),
                    TerminalGlChromeLayer(
                        1f,
                        listOf(TerminalGlFill(160, 120, 390, 290, 0xFF3C3C3C.toInt())),
                    ),
                ),
            )
        val rows = listOf("Hello, GL desktop", "0123456789 abcdef", "~!@#\$%^&*() []{}")
        val emulator = TerminalEmulatorFactory.create(initialRows = 3, initialCols = 17)
        lateinit var desktop: TerminalGlDesktopView
        lateinit var terminal: TerminalGlDesktopTerminal
        try {
            composeRule.runOnUiThread {
                desktop = TerminalGlDesktopView(activity)
                activity.setContentView(
                    FrameLayout(activity).apply {
                        addView(desktop, FrameLayout.LayoutParams(width, height))
                    },
                )
            }
            // As DesktopView does: the scene in one update once the view is laid out. A desktop
            // presents
            // nothing until an update while it is attached and sized (it keeps its last frame
            // across
            // teardown), so a scene set before layout would never reach the surface.
            composeRule.waitUntil(5_000) {
                composeRule.runOnUiThread<Boolean> {
                    desktop.isAttachedToWindow && desktop.width == width && desktop.height == height
                }
            }
            composeRule.runOnUiThread {
                desktop.update {
                    desktop.setChrome(chrome)
                    terminal =
                        desktop.terminal(emulator, 16f).apply {
                            size(3, 17)
                            place(20f, 30f, 20, 30, 220, 150, 0f)
                        }
                }
                // The replay's colors (libvterm's own default foreground is 240 gray), and no
                // cursor: the replay draws none.
                assertEquals(0, emulator.setDefaultColors(0xFFFFFFFF.toInt(), 0xFF000000.toInt()))
                emulator.writeInput(("\u001b[?25l" + rows.joinToString("\r\n")).encodeToByteArray())
            }
            composeRule.waitUntil(5_000) { emulator.visibleTextForTesting().contains("[]{}") }
            fun terminals(cursor: Pair<Int, Int>? = null, deadKey: Int = 0) =
                listOf(
                    TerminalGlDesktopTerminalForTesting(
                        rows,
                        20,
                        30,
                        intArrayOf(20, 30, 220, 150),
                        0f,
                        cellWidth = terminal.cellWidth,
                        cellHeight = TerminalFontGeometry(Typeface.MONOSPACE).cellHeight(16f),
                        fontPixels = 16f,
                        baseline = TerminalFontGeometry(Typeface.MONOSPACE).baseline(16f),
                        cursor = cursor,
                        deadKey = deadKey,
                    ),
                )
            val terminals = terminals()
            // Copies of the surface until one is the replay's frame: the text and everything else,
            // exactly.
            val drawn = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            fun assertShows(label: String, expected: TerminalGlImageForTesting) {
                var diagnosis: String? = null
                val shown =
                    pollUntil(10_000, 200) {
                        val copied = CompletableDeferred<Int>()
                        composeRule.runOnUiThread {
                            PixelCopy.request(
                                desktop.surfaceViewForTesting()!!,
                                drawn,
                                { copied.complete(it) },
                                Handler(Looper.getMainLooper()),
                            )
                        }
                        val result = runBlocking { withTimeout(5_000) { copied.await() } }
                        diagnosis =
                            if (result == PixelCopy.SUCCESS)
                                pixelsOff(drawn, expected, width, height)
                            else "no copy ($result)"
                        diagnosis == null
                    }
                assertTrue("the GL surface draws $label within 10 s: $diagnosis", shown)
            }
            assertShows(
                "its replay's frame",
                terminalGlDesktopImageForTesting(width, height, chrome, terminals),
            )
            // A camera move in progress: everything moved and scaled from the rasters it has, the
            // whole surface redrawn.
            val preview = TerminalGlPreview(1.5f, -30f, 12f)
            composeRule.runOnUiThread { desktop.setPreview(preview) }
            assertShows(
                "the frame previewed",
                terminalGlDesktopImageForTesting(width, height, chrome, terminals, preview),
            )
            // And back where it is placed.
            composeRule.runOnUiThread { desktop.setPreview(TerminalGlPreview.NONE) }
            assertShows(
                "the frame again",
                terminalGlDesktopImageForTesting(width, height, chrome, terminals),
            )
            // A steady block cursor over a pending dead key (E is a dead acute in this stand-in
            // layout): the
            // accent's glyph from the atlas in its cell's color, then the cursor inverting the
            // cell.
            val layout: (Int, Int) -> Int? = { keyCode, _ ->
                if (keyCode == KeyEvent.KEYCODE_E) 0xB4 or KeyCharacterMap.COMBINING_ACCENT
                else null
            }
            composeRule.runOnUiThread {
                emulator.writeInput("\u001b[2 q\u001b[3;13H\u001b[?25h".encodeToByteArray())
                terminal.keyboard(true)
            }
            composeRule.waitUntil(5_000) { emulator.cursorForTesting() == 2 to 12 }
            assertShows(
                "the cursor",
                terminalGlDesktopImageForTesting(
                    width,
                    height,
                    chrome,
                    terminals(cursor = 2 to 12),
                ),
            )
            // A key through the desktop's own editor.
            fun press(code: Int) = composeRule.runOnUiThread {
                fun editor(view: View): View? =
                    if (view.onCheckIsTextEditor()) view
                    else
                        (view as? ViewGroup)?.let { g ->
                            (0 until g.childCount).firstNotNullOfOrNull { editor(g.getChildAt(it)) }
                        }
                val keys = editor(desktop)!!
                keys.setTerminalKeyLookupForTesting(layout)
                keys.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, code))
                keys.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, code))
            }
            press(KeyEvent.KEYCODE_E)
            assertShows(
                "a pending dead key under the cursor",
                terminalGlDesktopImageForTesting(
                    width,
                    height,
                    chrome,
                    terminals(cursor = 2 to 12, deadKey = 0xB4),
                ),
            )
            // The next key composes with it (nothing echoes here): the cursor alone again.
            press(KeyEvent.KEYCODE_A)
            assertShows(
                "the cursor once the accent composed",
                terminalGlDesktopImageForTesting(
                    width,
                    height,
                    chrome,
                    terminals(cursor = 2 to 12),
                ),
            )
            // Pending again under a cursor the program hides: neither shows.
            press(KeyEvent.KEYCODE_E)
            assertShows(
                "the accent again",
                terminalGlDesktopImageForTesting(
                    width,
                    height,
                    chrome,
                    terminals(cursor = 2 to 12, deadKey = 0xB4),
                ),
            )
            composeRule.runOnUiThread { emulator.writeInput("\u001b[?25l".encodeToByteArray()) }
            assertShows(
                "no cursor and no accent",
                terminalGlDesktopImageForTesting(width, height, chrome, terminals),
            )
        } finally {
            composeRule.runOnUiThread { desktop.release() }
            emulator.close()
        }
    }

    /**
     * Where [drawn] differs from [expected] by more than a level of blending in any channel; null
     * where it doesn't.
     */
    private fun pixelsOff(
        drawn: Bitmap,
        expected: TerminalGlImageForTesting,
        width: Int,
        height: Int,
    ): String? {
        var off = 0
        var worst = 0
        val samples = ArrayList<String>()
        var box = intArrayOf(width, height, -1, -1)
        for (y in 0 until height) for (x in 0 until width) {
            val a = drawn.getPixel(x, y)
            val b = expected.at(x, y)
            val d =
                maxOf(
                    abs((a ushr 16 and 0xFF) - (b ushr 16 and 0xFF)),
                    abs((a ushr 8 and 0xFF) - (b ushr 8 and 0xFF)),
                    abs((a and 0xFF) - (b and 0xFF)),
                )
            worst = maxOf(worst, d)
            if (d > 1) {
                off++
                box =
                    intArrayOf(
                        minOf(box[0], x),
                        minOf(box[1], y),
                        maxOf(box[2], x),
                        maxOf(box[3], y),
                    )
                if (samples.size < 12)
                    samples += "($x,$y) ${Integer.toHexString(a)} vs ${Integer.toHexString(b)}"
            }
        }
        return if (off == 0) null
        else "$off pixels off, worst $worst, within ${box.toList()}: ${samples.joinToString("; ")}"
    }

    @Test
    fun testTermlibPasteModePolicyFollowsPublishedBaselineAndGeneration() {
        val engine = TermlibTerminalEngineFactory.create(onKeyboardInput = {})
        // As the controller installs a snapshot: prepared, then published.
        fun install(pane: PaneSnapshot) = composeRule.runOnUiThread {
            assertTrue(engine.publish(runBlocking { engine.prepare(pane) }))
        }
        install(
            terminalPane(
                seed = listOf("PASTE-MODE"),
                deltas = "\u001b[?2004l".encodeToByteArray(),
            ),
        )
        assertFalse(engine.useBracketedPaste)

        install(terminalPane(seed = listOf("PASTE-FRESH")))
        assertTrue(
            "unknown fresh baseline must use safe bracketed policy",
            engine.useBracketedPaste,
        )
        engine.activateWriteGeneration(9)
        runBlocking {
            engine.writeIfGeneration(9, "\u001b[?2004".encodeToByteArray())
            engine.writeIfGeneration(8, "l".encodeToByteArray())
        }
        assertTrue("stale generation completed a split mode sequence", engine.useBracketedPaste)
        runBlocking { engine.writeIfGeneration(9, "l".encodeToByteArray()) }
        assertFalse(engine.useBracketedPaste)
        runBlocking { engine.writeIfGeneration(9, "\u001b[?2004h".encodeToByteArray()) }
        assertTrue(engine.useBracketedPaste)
        runBlocking { engine.writeIfGeneration(9, "\u001b[?2147485652l".encodeToByteArray()) }
        assertFalse("31-bit libvterm mode alias did not reset", engine.useBracketedPaste)
        runBlocking { engine.writeIfGeneration(9, "\u001b[?2147485652h".encodeToByteArray()) }
        assertTrue("31-bit libvterm mode alias did not set", engine.useBracketedPaste)
        engine.close()
    }

    @Test
    fun testImeTransactionBoundPreventsJniFanoutBehindBlockedSend() {
        val service = BlockingInputTerminalService()
        lateinit var controller: com.tntmux.core.workspace.TerminalController
        lateinit var desktop: com.tntmux.terminal.gl.TerminalGlDesktopView
        composeRule.runOnUiThread {
            val scope =
                CoroutineScope(
                    kotlinx.coroutines.SupervisorJob() +
                        kotlinx.coroutines.Dispatchers.Main.immediate,
                )
            // This test is the controller's tile owner, as the workspace is: it runs the attempt
            // that the controller asks for, and saves nothing.
            val owner =
                object : com.tntmux.core.workspace.TileOwner {
                    override suspend fun commitBinding(
                        binding: com.tntmux.core.workspace.TerminalBinding,
                    ) = Unit

                    override suspend fun commitGrid(grid: com.tntmux.core.model.TerminalGrid) = Unit

                    override fun recognizesPrograms() = true

                    override fun requestRecovery() {
                        scope.launch { controller.recoverAttempt() }
                    }

                    override fun recoveryEnded(retryable: Boolean?) = Unit

                    override fun outputDemandChanged() = Unit
                }
            controller =
                com.tntmux.core.workspace.TerminalController(
                    imeFixtureHost(),
                    42u,
                    com.tntmux.core.workspace.TileTarget(IME_FIXTURE_IDENTITY, null, null, null),
                    owner,
                    noTileEnergy,
                    service,
                    engineFactory = TermlibTerminalEngineFactory,
                    plugins = Programs.all,
                    suppliedScope = scope,
                )
            controller.start()
            desktop = com.tntmux.terminal.gl.TerminalGlDesktopView(composeRule.activity)
            composeRule.activity.setContentView(desktop)
        }
        composeRule.waitUntil(5_000) { controller.state.value is TerminalUiState.Live }
        // A terminal that takes keys on the GL desktop view gives the IME its editor, as the
        // focused pane's does.
        composeRule.runOnUiThread {
            val emulator = checkNotNull(controller.engine.emulator.value)
            controller.engine.onEmulatorPresented(emulator)
            desktop.terminal(emulator, 32f).apply {
                size(24, 80)
                place(0f, 0f, 0, 0, 800, 600, 0f)
                keyboard(true, controller.engine.modifierManager)
            }
        }

        lateinit var imeView: View
        lateinit var inputConnection: InputConnection
        composeRule.runOnUiThread {
            imeView = checkNotNull(findTerminalImeView(composeRule.activity.window.decorView))
            inputConnection = checkNotNull(imeView.onCreateInputConnection(EditorInfo()))
            assertTrue(inputConnection.commitText("a", 1))
        }
        composeRule.waitUntil(5_000) { service.sendStarted.isCompleted }
        val retainedBefore = controller.retainedInputBytesForTesting
        assertTrue(retainedBefore > 0)

        val maximum = "x".repeat(4 * 1024)
        composeRule.runOnUiThread {
            assertTrue(inputConnection.commitText(maximum, 1))
        }
        composeRule.waitUntil(10_000) {
            controller.retainedInputBytesForTesting == retainedBefore + maximum.length
        }
        assertTrue(controller.state.value is TerminalUiState.Live)

        val repeated = "y".repeat(512)
        val rawMultiple = "r".repeat(512)
        val retainedAfterMaximum = controller.retainedInputBytesForTesting
        composeRule.runOnUiThread {
            assertTrue(inputConnection.commitText(repeated, 1))
            assertTrue(
                imeView.dispatchKeyEvent(
                    KeyEvent(
                        SystemClock.uptimeMillis(),
                        rawMultiple,
                        KeyCharacterMap.VIRTUAL_KEYBOARD,
                        0,
                    ),
                ),
            )
        }
        composeRule.waitUntil(10_000) {
            controller.retainedInputBytesForTesting ==
                retainedAfterMaximum + repeated.length + rawMultiple.length
        }
        assertTrue(controller.state.value is TerminalUiState.Live)

        val retainedBeforeRejected = controller.retainedInputBytesForTesting
        val heartbeat = AtomicBoolean(false)
        val startedAt = SystemClock.elapsedRealtime()
        composeRule.runOnUiThread {
            val oversized = "z".repeat(4 * 1024 + 1)
            val oversizedUtf8 = "€".repeat(1366)
            assertFalse(inputConnection.commitText(oversized, 1))
            assertFalse(inputConnection.setComposingText(oversized, 1))
            assertFalse(inputConnection.commitText(oversizedUtf8, 1))
            assertFalse(inputConnection.setComposingText(oversizedUtf8, 1))
            assertTrue(
                imeView.dispatchKeyEvent(
                    KeyEvent(
                        SystemClock.uptimeMillis(),
                        oversized,
                        KeyCharacterMap.VIRTUAL_KEYBOARD,
                        0,
                    ),
                ),
            )
            Handler(Looper.getMainLooper()).post { heartbeat.set(true) }
        }
        composeRule.waitUntil(1_000) { heartbeat.get() }
        assertTrue(
            "oversized IME input stalled the UI",
            SystemClock.elapsedRealtime() - startedAt < 1_000,
        )
        assertEquals(retainedBeforeRejected, controller.retainedInputBytesForTesting)
        assertTrue(service.inputs.isEmpty())
        assertTrue(controller.state.value is TerminalUiState.Live)

        service.sendGate.complete(Unit)
        val expected = "a$maximum$repeated$rawMultiple".encodeToByteArray()
        composeRule.waitUntil(10_000) { service.inputs.sumOf(ByteArray::size) == expected.size }
        assertArrayEquals(
            expected,
            service.inputs.fold(byteArrayOf()) { all, bytes -> all + bytes },
        )
        composeRule.runOnUiThread {
            desktop.release()
            controller.close()
        }
    }

    @Test
    fun testLiveAttachInputRotationAndFlowControl() {
        val host = seedHost()
        val sessionId = sessionId()
        openLiveTerminal(host)
        val viewModel = retainedController(host, sessionId)
        waitForTerminalText(viewModel.engine::visibleTextForTesting, SEED_MARKER)

        // The latched Control first, then rotate with the keyboard open. The command reaches the
        // shell through the editor's input
        // connection, as the keyboard's would. Build the post-SIGINT prompt from two adjacent shell
        // strings so
        // the exact marker cannot be observed merely because the terminal echoed this command line.
        // Seeing
        // CTRL_PROMPT below proves the shell has completed signal handling and the tty driver's
        // input flush.
        waitForTerminalInputFocus()
        sendTerminalImeCommand("PS1='CTRL-''READY>'; sleep 600")
        composeRule.waitUntil(10_000) { serverText(host, "#{pane_current_command}") == "sleep" }
        // The extra-keys row (shown with the soft keyboard) latches Control for the next key. (Its
        // latched look is checked by DesktopExtraKeysRowTest; a hardware key can hide the keyboard
        // and its row.)
        composeRule.pressExtraKey("Control modifier")
        composeRule.waitUntil(5_000) {
            viewModel.engine.modifierLatch.value.state(TerminalModifier.CTRL) == LatchState.NEXT_KEY
        }
        waitForTerminalInputFocus()
        instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_C)
        // Spent on that key (read from the engine: a hardware key may hide the soft keyboard and
        // its row).
        composeRule.waitUntil(5_000) {
            viewModel.engine.modifierLatch.value.state(TerminalModifier.CTRL) == LatchState.OFF
        }
        // Do not race the shell's SIGINT recovery with the next command. On a
        // busy emulator the key reaches the PTY promptly, but the shell may
        // not have reclaimed the foreground process group by the time the
        // instrumentation call returns. Proving that `sleep` has exited also
        // makes this a direct assertion that the latched Ctrl+C took effect.
        composeRule.waitUntil(10_000) {
            serverText(host, "#{pane_current_command}") != "sleep"
        }
        waitForTerminalLine(viewModel.engine::visibleTextForTesting, CTRL_PROMPT)
        // The Control-row interaction may transfer Android input focus even
        // though the terminal continues rendering. Reacquire it only after
        // the post-SIGINT prompt proves that the shell owns the tty again.
        waitForTerminalInputFocus()
        sendTerminalImeCommand("PS1='POST-''CTRL>'; echo $CTRL_RECOVERED")
        composeRule.waitUntil(10_000) { serverCapture(host).contains(CTRL_RECOVERED) }
        // The output line can legitimately scroll off a small viewport. Its new
        // prompt persists as the current-grid delta proof.
        waitForTerminalLine(viewModel.engine::visibleTextForTesting, POST_CTRL_PROMPT)

        // Hardware keys, then a rotation that keeps the grid, the client, and the controller.
        val widthBefore = serverNumber(host, "#{window_width}")
        val attachedBefore = serverNumber(host, "#{session_attached}")
        val attachAttemptsBefore = viewModel.attachAttemptCount
        waitForTerminalInputFocus()
        instrumentation.sendStringSync("echo $ECHO_MARKER")
        instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_ENTER)
        waitForTerminalLine(viewModel.engine::visibleTextForTesting, ECHO_MARKER)

        // Hardware input can dismiss the keyboard asynchronously. Start a fresh keyboard request
        // before rotating so the drawer can verify that request after returning from Add tile.
        composeRule.hideSoftKeyboard()
        composeRule.showSoftKeyboard()
        composeRule.activity.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
        composeRule.waitUntil(10_000) {
            composeRule.activity.resources.configuration.orientation ==
                android.content.res.Configuration.ORIENTATION_LANDSCAPE
        }
        val widthAfter = serverNumber(host, "#{window_width}")
        val attachedAfter = serverNumber(host, "#{session_attached}")
        val retainedViewModel = retainedController(host, sessionId)
        assertEquals("rotation resized the fixed tmux grid", widthBefore, widthAfter)
        assertEquals("rotation detached/reattached the client", attachedBefore, attachedAfter)
        assertSame(
            "rotation replaced the retained terminal ViewModel",
            viewModel,
            retainedViewModel,
        )
        assertEquals(
            "rotation started another attach attempt",
            attachAttemptsBefore,
            retainedViewModel.attachAttemptCount,
        )
        waitForTerminalLine(retainedViewModel.engine::visibleTextForTesting, ECHO_MARKER)

        // As for the post-SIGINT prompt, assemble a fresh prompt from non-matching shell fragments.
        // The prompt proves both that the finite pipeline released the
        // foreground tty and that its terminal deltas reached the current grid.
        sendTerminalImeCommand("PS1='FLOOD-''READY>'; yes FLOOD | head -n 2000")
        waitForTerminalLine(
            viewModel.engine::visibleTextForTesting,
            FLOOD_PROMPT,
            timeoutMillis = 30_000,
        )
        sendTerminalImeCommand("PS1='POST-''FLOOD>'; echo $FLOOD_RECOVERED")
        composeRule.waitUntil(10_000) { serverCapture(host).contains(FLOOD_RECOVERED) }
        waitForTerminalLine(
            viewModel.engine::visibleTextForTesting,
            POST_FLOOD_PROMPT,
            timeoutMillis = 30_000,
        )

        // See docs/behavior/connection-and-service.md#workspace-coordinator.
        // Back from a route over the desktop (the drawer's Add tile / Connections) keeps the
        // terminal.
        val dismissedByBack = checkNotNull(viewModel.engine.emulator.value)
        val attachedBeforeBack = serverNumber(host, "#{session_attached}")
        composeRule.openWorkspaceMenu()
        // Scrolled to: in landscape, with the keyboard up, the drawer can show less than its top.
        composeRule
            .onNode(androidx.compose.ui.test.hasContentDescription("Add tile"))
            .performScrollTo()
            .performClick()
        composeRule.waitUntil(5_000) {
            composeRule.onAllNodes(hasText("Add host")).fetchSemanticsNodes().isNotEmpty()
        }
        assertFalse(composeRule.desktopShown())
        composeRule.runOnUiThread { composeRule.activity.onBackPressedDispatcher.onBackPressed() }
        composeRule.waitUntil(5_000) { composeRule.desktopShown() }
        composeRule.waitUntil(5_000) {
            composeRule
                .onAllNodes(androidx.compose.ui.test.hasContentDescription("Workspace menu"))
                .fetchSemanticsNodes()
                .isNotEmpty()
        }
        assertFalse(dismissedByBack.isClosedForTesting)
        assertSame(viewModel, retainedController(host, sessionId))
        assertEquals(attachAttemptsBefore, viewModel.attachAttemptCount)
        assertEquals(attachedBeforeBack, serverNumber(host, "#{session_attached}"))
        // Back from Add tile reopens the workspace drawer directly. The keyboard asked for before
        // the rotation is still asked for: the drawer's Hide keyboard ends that, so the palette's
        // keyboard below is the only one.
        composeRule
            .onNode(hasText("Hide keyboard") and androidx.compose.ui.test.hasClickAction())
            .performScrollTo()
            .performClick()
        composeRule.waitUntil(5_000) {
            composeRule
                .onAllNodes(androidx.compose.ui.test.hasContentDescription("Workspace menu"))
                .fetchSemanticsNodes()
                .isEmpty()
        }
        composeRule.waitUntil(5_000) { !composeRule.imeVisible() }
        // The tile menu's Commands… opens the palette with the live tile's commands in it. In
        // landscape the tile's
        // title lies off the desktop, so first the drawer's Locate brings the whole tile into view,
        // as a user would;
        // then its title chip's "Tile menu" opens the menu, as TalkBack would.
        val commandsTile =
            checkNotNull(
                instrumentation.targetContext.appGraph.collection.state.value.saved?.focusedTileId,
            )
        composeRule.openWorkspaceMenu()
        composeRule
            .onNode(
                androidx.compose.ui.test.hasContentDescription("Locate focused window") and
                    androidx.compose.ui.test.hasClickAction(),
            )
            .performScrollTo()
            .performClick()
        composeRule.openFocusedTileMenu()
        composeRule.waitUntil(5_000) {
            composeRule
                .onAllNodes(hasTestTag("Commands $commandsTile"))
                .fetchSemanticsNodes()
                .isNotEmpty()
        }
        composeRule.onNode(hasTestTag("Commands $commandsTile")).assertIsEnabled().performClick()
        composeRule.waitUntil(5_000) {
            composeRule.onAllNodes(hasTestTag("Command search")).fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNode(hasTestTag("Command search")).performTextInput("kill\u00a0win")
        composeRule.waitUntil(5_000) {
            composeRule.onAllNodes(hasTestTag("Command Kill window…")).fetchSemanticsNodes().size ==
                1 &&
                composeRule
                    .onAllNodes(hasTestTag("Command Kill session…"))
                    .fetchSemanticsNodes()
                    .isEmpty()
        }
        composeRule.onNodeWithText("Close").performClick()
        composeRule.waitUntil(5_000) {
            composeRule.onAllNodes(hasTestTag("Command search")).fetchSemanticsNodes().isEmpty()
        }
        // Its search's keyboard goes with it, and stays gone: the window hands a real one to the
        // terminal's editor as it takes
        // the focus back, and the desktop hides one nobody asked for. Android 15 and later hand it
        // over asynchronously, after
        // the keyboard first went, and may drop the desktop's hide meanwhile: it may show for a
        // moment, but it
        // must stay hidden for a full second within five seconds.
        var hiddenSince: Long? = null
        val stayedHidden =
            pollUntil(5_000, 50) {
                val now = SystemClock.uptimeMillis()
                if (composeRule.imeVisible()) hiddenSince = null
                else if (hiddenSince == null) hiddenSince = now
                val since = hiddenSince
                since != null && now - since >= IME_HIDDEN_OBSERVATION_MILLIS
            }
        assertTrue("the desktop kept a keyboard nobody asked for", stayedHidden)
        // The drawer's own Exit, scrolled into view: in landscape the drawer scrolls.
        composeRule.openWorkspaceMenu()
        composeRule
            .onNode(hasText("Exit") and androidx.compose.ui.test.hasClickAction())
            .performScrollTo()
            .performClick()
        val workspace = instrumentation.targetContext.appGraph.workspace
        try {
            composeRule.waitUntil(15_000) { dismissedByBack.isClosedForTesting }
        } catch (timeout: ComposeTimeoutException) {
            throw AssertionError(
                "Exit left the terminal open: workspace ${workspace.state.value}",
                timeout,
            )
        }
    }

    @Test
    fun testClipboardLargePasteAndVimUseProductionCore() {
        val host = seedHost()
        val sessionId = sessionId()
        openLiveTerminal(host)
        val viewModel = retainedController(host, sessionId)
        composeRule.waitUntil(10_000) {
            viewModel.state.value is TerminalUiState.Live && viewModel.engine.emulator.value != null
        }

        waitForTerminalInputFocus()
        instrumentation.sendStringSync(
            "printf '\\033[?2004l'; stty -icanon -echo; " +
                "printf '\\033[2J\\033[HPASTE-CAT-READY\\n'; " +
                "dd iflag=fullblock bs=131072 count=1 2>/dev/null | cat > /tmp/tntmux-paste-large; " +
                "stty sane; printf 'PASTE-CAT-DONE\\n'",
        )
        instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_ENTER)
        composeRule.waitUntil(10_000) {
            serverText(host, "#{pane_current_command}") in setOf("cat", "dd") &&
                !viewModel.engine.useBracketedPaste &&
                viewModel.engine.visibleTextForTesting().contains("PASTE-CAT-READY")
        }

        val largeText = "雪🙂abc".repeat(13_107) + "XY"
        val largeBytes = largeText.encodeToByteArray()
        assertEquals(128 * 1024, largeBytes.size)
        setClipboardText(largeText)
        pasteFromSelectionMenu(viewModel.engine)
        val expectedLargeFile = "${largeBytes.size} ${sha256Hex(largeBytes)}"
        // Prove the explicit termlib clipboard action has reached the real PTY.
        // Non-canonical/no-echo mode is deliberate:
        // canonical terminal input caps a single line and would invalidate a
        // 128 KiB literal-paste proof before the bytes reach cat.
        // The completion marker is causally after dd's exact-length read, cat's
        // file close, and tty restoration. Observe it through the already-live
        // terminal stream instead of opening and hashing through a competing
        // SSH exec channel in a hot polling loop.
        try {
            waitForTerminalText(
                viewModel.engine::visibleTextForTesting,
                "PASTE-CAT-DONE",
                timeoutMillis = 60_000,
            )
        } catch (error: AssertionError) {
            val paneCommand = runCatching {
                serverText(host, "#{pane_current_command}")
            }
                .getOrElse { "<unavailable: ${it.message}>" }
            val remoteFile = runCatching {
                remoteFileSizeAndSha256(host, "/tmp/tntmux-paste-large")
            }
                .getOrElse { "<unavailable: ${it.message}>" }
            throw AssertionError(
                "128 KiB paste did not complete; " +
                    "ui=${viewModel.state.value}, " +
                    "bracketed=${viewModel.engine.useBracketedPaste}, " +
                    "paneCommand=$paneCommand, remoteFile=$remoteFile, " +
                    "expectedFile=$expectedLargeFile",
                error,
            )
        }
        assertFalse(
            "receiver still owns the pane after its completion marker",
            serverText(host, "#{pane_current_command}") in setOf("cat", "dd"),
        )
        assertEquals(
            expectedLargeFile,
            remoteFileSizeAndSha256(host, "/tmp/tntmux-paste-large"),
        )

        assertEquals(
            PasteRequestResult.QUEUED,
            viewModel.paste("vim.tiny -Nu NONE -n /tmp/tntmux-paste-vim\n"),
        )
        composeRule.waitUntil(10_000) { serverText(host, "#{pane_current_command}") == "vim.tiny" }
        composeRule.waitUntil(10_000) { viewModel.engine.useBracketedPaste }
        waitForTerminalInputFocus()
        instrumentation.sendStringSync("i")
        waitForTerminalText(viewModel.engine::visibleTextForTesting, "-- INSERT --")
        waitForTerminalQuiescence(viewModel.engine::visibleTextForTesting)
        val vimText = "PASTE-VIM-雪🙂\nsecond-line\twith-tab"
        setClipboardText(vimText)
        pasteFromSelectionMenu(viewModel.engine)
        // Esc from the extra-keys row, which shows with the soft keyboard.
        composeRule.pressExtraKey("Terminal key Esc")
        waitForTerminalInputFocus()
        val vimEmulator = viewModel.engine.emulator.value
        instrumentation.sendStringSync(":wq")
        instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_ENTER)
        composeRule.waitUntil(30_000) {
            serverText(host, "#{pane_current_command}") != "vim.tiny"
        }
        // Vim persists its conventional final line terminator; the pasted
        // editor content itself deliberately has no trailing newline.
        val vimBytes = "$vimText\n".encodeToByteArray()
        assertEquals(
            "${vimBytes.size} ${sha256Hex(vimBytes)}",
            remoteFileSizeAndSha256(host, "/tmp/tntmux-paste-vim"),
        )
        // The `pane_current_command` probe sees vim gone over its own exec channel, which can beat
        // vim's last output, its `?2004l`, on the control stream: wait for that output. A fresh
        // baseline since `:wq` would read as bracketed for good, as no capture before tmux 3.8
        // carries the mode.
        try {
            composeRule.waitUntil(10_000) { !viewModel.engine.useBracketedPaste }
        } catch (timeout: ComposeTimeoutException) {
            throw AssertionError(
                "shell mode did not restore after vim; a fresh baseline since :wq: " +
                    "${viewModel.engine.emulator.value !== vimEmulator}, ui=${viewModel.state.value}",
                timeout,
            )
        }

        assertEquals(
            PasteRequestResult.QUEUED,
            viewModel.paste("echo CLIPBOARD-RECOVERED\n"),
        )
        waitForTerminalText(viewModel.engine::visibleTextForTesting, "CLIPBOARD-RECOVERED")
    }

    @Test
    fun testAutomaticRecoveryRetainsTargetInBackgroundAndExitStopsIt() {
        instrumentation.uiAutomation.grantRuntimePermission(
            instrumentation.targetContext.packageName,
            android.Manifest.permission.POST_NOTIFICATIONS,
        )
        val host = seedHost()
        openLiveTerminal(host)
        val controller = retainedController(host, sessionId())
        val services = instrumentation.targetContext.appGraph
        waitForTerminalText(controller.engine::visibleTextForTesting, SEED_MARKER)
        val identity =
            serverText(host, "#{pid}|#{start_time}|#{session_created}|#{session_id}|#{window_id}")
        val before = "RECOVERY-BEFORE"
        // This fixture runs plain sh, not a readline editor that consumes
        // bracketed-paste envelopes. Exercise actual typed IME input instead;
        // the formatted output cannot be satisfied by the input's own echo.
        sendTerminalImeCommand("printf 'RECOVERY-%s\\n' BEFORE")
        waitForTerminalText(controller.engine::visibleTextForTesting, before)
        val attempts = controller.attachAttemptCount
        composeRule.activityRule.scenario.moveToState(androidx.lifecycle.Lifecycle.State.CREATED)
        val ready = instrumentation.targetContext.filesDir.resolve("recovery-drop-ready")
        val complete = instrumentation.targetContext.filesDir.resolve("recovery-drop-complete")
        ready.writeText("ready")
        try {
            // See docs/behavior/connection-and-service.md#automatic-reconnect.
            // Automatic retries wait while every interested tile is dormant, then expedite on
            // reveal:
            // the drop in the background is seen, and nothing reconnects until the app returns.
            // (Polled on the clock: with the Activity stopped, Compose's waitUntil overran its
            // timeout by 45 s.)
            val seen =
                pollUntil(15_000, 50) {
                    complete.exists() && controller.state.value is TerminalUiState.Reconnecting
                }
            assertTrue(
                "the drop went unseen: dropped=${complete.exists()} state=${controller.state.value}",
                seen,
            )
            // ast-grep-ignore: kotlin-test-sleep -- proves no retry in 3 s of the device's clock
            SystemClock.sleep(3_000)
            assertEquals(
                "a dormant tile reconnected in the background",
                attempts,
                controller.attachAttemptCount,
            )
            composeRule.activityRule.scenario.moveToState(
                androidx.lifecycle.Lifecycle.State.RESUMED,
            )
            val revealedAt = SystemClock.elapsedRealtime()
            try {
                composeRule.waitUntil(15_000) {
                    controller.attachAttemptCount > attempts &&
                        controller.state.value is TerminalUiState.Live
                }
            } catch (timeout: ComposeTimeoutException) {
                throw AssertionError(
                    "no recovery on return: attempts=${controller.attachAttemptCount - attempts} " +
                        "state=${controller.state.value}",
                    timeout,
                )
            }
            val revealToLive = SystemClock.elapsedRealtime() - revealedAt
            assertEquals(attempts + 1, controller.attachAttemptCount)
            assertEquals(
                identity,
                serverText(
                    host,
                    "#{pid}|#{start_time}|#{session_created}|#{session_id}|#{window_id}",
                ),
            )
            waitForTerminalText(controller.engine::visibleTextForTesting, before)
            val attachToLive = checkNotNull(controller.lastResumeDurationMillis)
            android.util.Log.i(
                "RecoveryProof",
                "dormant_attempts=0 reveal_to_live_ms=$revealToLive connection_to_live_ms=$attachToLive attempts=${controller.attachAttemptCount - attempts}",
            )
            assertTrue(
                "controlled warm recovery exceeded 2s: $attachToLive ms",
                attachToLive < 2_000,
            )
            sendTerminalImeCommand("printf 'RECOVERY-%s\\n' RESUMED")
            waitForTerminalText(controller.engine::visibleTextForTesting, "RECOVERY-RESUMED")
            val notifications =
                instrumentation.targetContext.getSystemService(
                    android.app.NotificationManager::class.java,
                )
            val status =
                notifications.activeNotifications.single {
                    it.id == com.tntmux.WorkspaceService.NOTIFICATION_ID
                }
            status.notification.actions.single().actionIntent.send()
            composeRule.waitUntil(7_000) {
                services.workspace.state.value.phase ==
                    com.tntmux.core.workspace.WorkspacePhase.IDLE
            }
            assertTrue(services.workspace.state.value.sessions.isEmpty())
            // The service takes its notification down as it stops, just after the workspace goes
            // idle.
            composeRule.waitUntil(5_000) {
                notifications.activeNotifications.none { it.id == status.id }
            }
            assertEquals(PasteRequestResult.NOT_LIVE, controller.paste("no input after Exit"))
        } finally {
            ready.delete()
            complete.delete()
        }
    }

    /**
     * Reconnect churn: the harness kills every SSH connection as it appears for 8 s, so attempts
     * die in the handshake or the seed, failures the tile retries by itself. A shown tile backs
     * off, counts down, and is Live again untouched.
     */
    @Test
    fun testChurnedConnectionsRecoverByThemselvesWithACountdown() {
        val host = seedHost()
        openLiveTerminal(host)
        val controller = retainedController(host, sessionId())
        waitForTerminalText(controller.engine::visibleTextForTesting, SEED_MARKER)
        val identity =
            serverText(host, "#{pid}|#{start_time}|#{session_created}|#{session_id}|#{window_id}")
        val attempts = controller.attachAttemptCount
        val countedDown = java.util.concurrent.atomic.AtomicBoolean()
        val watcher =
            CoroutineScope(Dispatchers.Default).launch {
                controller.state.collect { state ->
                    val retry =
                        (state as? TerminalUiState.Failed)?.retry
                            ?: (state as? TerminalUiState.Reconnecting)?.retry
                    if (retry?.nextAttemptAtMillis != null) countedDown.set(true)
                }
            }
        val ready = instrumentation.targetContext.filesDir.resolve("recovery-churn-ready")
        val complete = instrumentation.targetContext.filesDir.resolve("recovery-churn-complete")
        ready.writeText("ready")
        try {
            try {
                composeRule.waitUntil(60_000) {
                    complete.exists() && controller.state.value is TerminalUiState.Live
                }
            } catch (timeout: ComposeTimeoutException) {
                throw AssertionError(
                    "not Live after the churn: churned=${complete.exists()} " +
                        "attempts=${controller.attachAttemptCount - attempts} state=${controller.state.value}",
                    timeout,
                )
            }
            assertEquals(
                identity,
                serverText(
                    host,
                    "#{pid}|#{start_time}|#{session_created}|#{session_id}|#{window_id}",
                ),
            )
            android.util.Log.i(
                "RecoveryProof",
                "churn_attempts=${controller.attachAttemptCount - attempts}",
            )
            assertTrue(
                "the churn never failed an attempt",
                controller.attachAttemptCount - attempts >= 2,
            )
            assertTrue("no countdown was published", countedDown.get())
            sendTerminalImeCommand("printf 'RECOVERY-%s\\n' CHURNED")
            waitForTerminalText(controller.engine::visibleTextForTesting, "RECOVERY-CHURNED")
        } finally {
            watcher.cancel()
            ready.delete()
            complete.delete()
        }
    }

    @Test
    fun testCursorFollowLineReturnKeepsTileAtLeftEdge() {
        val host = seedHost()
        openLiveTerminal(host)
        val services = instrumentation.targetContext.appGraph
        val controller = retainedController(host, sessionId())
        composeRule.waitUntil(10_000) { controller.frame.value != null }
        val saved = services.collection.state.value.saved!!
        val tile = saved.tiles.single()
        runBlocking {
            assertTrue(
                services.collection
                    .setBounds(
                        tile.id,
                        com.tntmux.core.model.TileRect(0f, 0f, 640f, 480f),
                        null,
                    )
                    .await(),
            )
        }
        runBlocking {
            assertTrue(
                services.collection
                    .setViewport(com.tntmux.core.model.DesktopViewport(150f, 0f, 1f))
                    .await(),
            )
        }
        val grid = controller.frame.value!!.grid
        val engine = controller.frame.value!!.panes.single().engine
        // As the controller writes the pane's output: in the generation it activated last.
        fun output(text: String) = runBlocking {
            engine.writeIfGeneration(engine.mouseScrollState.generation, text.encodeToByteArray())
        }
        fun camera() = services.collection.state.value.saved!!.viewport!!
        fun typed() = composeRule.runOnUiThread {
            fun find(view: View): TerminalGlDesktopView? {
                if (view is TerminalGlDesktopView) return view
                if (view is ViewGroup)
                    for (index in 0 until view.childCount) find(view.getChildAt(index))?.let {
                        return it
                    }
                return null
            }
            checkNotNull(find(composeRule.activity.window.decorView)).onTyped()
        }
        fun left(label: String) {
            try {
                composeRule.waitUntil(5_000) {
                    kotlin.math.abs(camera().x) <
                        1f / composeRule.activity.resources.displayMetrics.density
                }
            } catch (error: ComposeTimeoutException) {
                throw AssertionError(
                    "$label camera=${camera()} cursor=${engine.emulator.value!!.cursorForTesting()} grid=$grid text=${engine.visibleTextForTesting()}",
                    error,
                )
            }
        }
        output("\u001b[${grid.rows};${grid.columns - 1}H")
        composeRule.waitForIdle()
        waitForTerminalInputFocus()
        typed()
        output("\r\n")
        val pixel = 1f / composeRule.activity.resources.displayMetrics.density
        left("reveal left")
        val desktop = composeRule.waitForDesktopNode { node ->
            node.takeIf {
                composeRule.liveSessionTile(it, services.collection, host, sessionId()) != null
            }
        }
        val bounds =
            checkNotNull(
                    composeRule.liveSessionTile(desktop, services.collection, host, sessionId()),
                )
                .screenBounds
        assertTrue(
            "tile aligns with the desktop's left edge: $bounds",
            abs(bounds.left - desktop.screenBounds.left) <= 1,
        )
        assertEquals(1f, camera().zoom, 0f)
        typed()
        output("\u001b[${grid.rows};${grid.columns * 3 / 4}H")
        composeRule.waitUntil(5_000) { camera().x > pixel }
        assertEquals(1f, camera().zoom, 0f)
        // A long word crossing a real soft wrap reveals its new-row fragment, not just the cursor.
        typed()
        output("\u001b[?7h\u001b[${grid.rows - 1};${grid.columns - 3}Hextraordinary")
        composeRule.waitUntil(5_000) {
            engine.emulator.value!!.cursorForTesting()?.let {
                it.first == grid.rows - 1 && it.second < grid.columns / 2
            } == true
        }
        left("reveal left")
        // Backspacing into a word must reveal its start even when its last letters already show.
        runBlocking {
            services.collection
                .setViewport(com.tntmux.core.model.DesktopViewport(100f, 0f, 1f))
                .await()
        }
        typed()
        output("\u001b[${grid.rows};1Hextraordinary\b \b")
        left("reveal left")
        // Mixed Hebrew/Latin text follows rendered word bounds rather than logical left/right
        // guesses.
        runBlocking {
            services.collection
                .setViewport(com.tntmux.core.model.DesktopViewport(100f, 0f, 1f))
                .await()
        }
        typed()
        output("\u001b[${grid.rows};1Hשלום world\u001b[${grid.rows};3H")
        left("mixed bidi word")
        assertEquals(1f, camera().zoom, 0f)
    }

    @Test
    fun testIndependentWindowSizingPreservesViewportResourcesAndSiblingLease() {
        instrumentation.uiAutomation.grantRuntimePermission(
            instrumentation.targetContext.packageName,
            android.Manifest.permission.POST_NOTIFICATIONS,
        )
        val host = seedHost()
        val services = instrumentation.targetContext.appGraph
        fun tmux(vararg args: String): String {
            val result = runBlocking {
                withContext(Dispatchers.IO) {
                    services.core.exec(host.toCoreHostConfig(), listOf("tmux") + args)
                }
            }
            assertEquals(result.stderr.decodeToString(), 0, result.exitCode)
            return result.stdout.decodeToString().trim()
        }
        val main = tmux("display-message", "-p", "-t", "\$${sessionId()}", "#{window_id}")
        val leftId =
            tmux("display-message", "-p", "-t", main, "#{pane_id}").removePrefix("%").toULong()
        val right =
            tmux(
                    "split-window",
                    "-d",
                    "-h",
                    "-P",
                    "-F",
                    "#{pane_id}",
                    "-t",
                    main,
                    "printf 'SIZING-RIGHT\\n'; exec sh",
                )
                .removePrefix("%")
                .toULong()
        val sibling =
            tmux(
                    "new-window",
                    "-d",
                    "-P",
                    "-F",
                    "#{window_id}",
                    "-t",
                    "\$${sessionId()}",
                    "-n",
                    "sizing-sibling",
                    "printf 'SIZING-SIBLING\\n'; exec sh",
                )
                .removePrefix("@")
                .toULong()
        val paneLabels = mapOf(leftId to "Sizing left pane", right to "Sizing right pane")
        for ((pane, label) in paneLabels) {
            tmux("select-pane", "-t", "%$pane", "-T", label)
        }
        tmux("resize-window", "-t", main, "-x", "160", "-y", "50")
        tmux("resize-window", "-t", "@$sibling", "-x", "100", "-y", "30")
        try {
            openLiveTerminal(host)
            val controller = retainedController(host, sessionId())
            composeRule.waitUntil(10_000) { controller.frame.value?.panes?.size == 2 }
            val original = controller.frame.value!!
            assertEquals(com.tntmux.core.model.TerminalGrid(160, 50), original.grid)
            val source = services.collection.state.value.saved!!.tiles.single().id
            // See docs/behavior/tiles-and-layout.md#fullscreen-fit.
            // The desktop shows the saved grid, which tmux follows. Fullscreen shows a temporary
            // fit, the keyboard
            // included. That leaves the saved grid intact for Restore. A new grid means new native
            // emulators.
            fun TerminalGrid.text() = "${columns}x$rows"
            fun remote() =
                tmux("display-message", "-p", "-t", main, "#{window_width}x#{window_height}")
            fun savedGrid() =
                services.collection.state.value.saved!!.tiles.first { it.id == source }.grid
            var desktopGrid = savedGrid()
            var shownGrid = original.grid
            val idle = com.tntmux.core.workspace.GridUpdateState()
            // Whether fullscreen presents [id], which the desktop then fits.
            fun presented(id: String) =
                id in services.collection.state.value.saved!!.fullscreenPresentationSet()
            fun keepsDesktopGrid() {
                assertFalse("no fullscreen fit", presented(source))
                assertEquals(shownGrid, controller.frame.value!!.grid)
                assertEquals(shownGrid.text(), remote())
                assertEquals(desktopGrid, savedGrid())
            }
            // Fullscreen's fit, which isn't the desktop's grid: shown and followed by tmux (and
            // differing from [other], when given), the saved grid kept.
            fun followsFit(other: TerminalGrid? = null): TerminalGrid {
                var fit = shownGrid
                composeRule.waitUntil(10_000) {
                    fit = controller.frame.value!!.grid
                    presented(source) &&
                        fit != shownGrid &&
                        fit != other &&
                        controller.gridUpdate.value == idle &&
                        remote() == fit.text()
                }
                assertEquals(desktopGrid, savedGrid())
                return fit
            }
            // Out of fullscreen: no fit, and the desktop's grid shown and followed again.
            fun restored() {
                composeRule.waitUntil(10_000) {
                    !presented(source) &&
                        controller.gridUpdate.value == idle &&
                        controller.frame.value!!.grid == shownGrid &&
                        remote() == shownGrid.text()
                }
                keepsDesktopGrid()
            }
            composeRule.runOnUiThread { services.collection.addWindow(source, sibling) }
            composeRule.waitUntil(10_000) {
                val tile =
                    services.collection.state.value.saved!!.tiles.firstOrNull {
                        it.windowId == sibling
                    }
                tile != null &&
                    services.collection.controller(tile.id)?.state?.value is TerminalUiState.Live
            }
            val siblingController =
                services.collection.state.value.saved!!
                    .tiles
                    .first { it.windowId == sibling }
                    .let { services.collection.controller(it.id)!! }
            val siblingTile =
                services.collection.state.value.saved!!.tiles.first { it.windowId == sibling }.id
            fun sibling() =
                tmux("display-message", "-p", "-t", "@$sibling", "#{window_width}x#{window_height}")
            // See docs/behavior/tiles-and-layout.md#fullscreen-fit.
            // The sibling tile is fullscreen's swipe neighbour, pre-sized to a temporary fit of its
            // own, in place of its 100x30.
            fun siblingPreSized(): TerminalGrid {
                var fit = siblingController.frame.value!!.grid
                composeRule.waitUntil(10_000) {
                    fit = siblingController.frame.value!!.grid
                    presented(siblingTile) &&
                        fit.text() != "100x30" &&
                        siblingController.gridUpdate.value == idle &&
                        sibling() == fit.text()
                }
                return fit
            }
            composeRule.runOnUiThread { services.collection.focus(source) }
            composeRule.waitUntil(5_000) {
                services.collection.state.value.saved!!.focusedTileId == source
            }
            val rectangle = com.tntmux.core.model.TileRect(-120f, 40f, 680f, 460f)
            val camera = com.tntmux.core.model.DesktopViewport(-200f, 10f, .45f)
            val setup = mutableListOf<kotlinx.coroutines.Deferred<Boolean>>()
            composeRule.runOnUiThread {
                setup += services.collection.setBounds(source, rectangle, null)
                setup += services.collection.setViewport(camera)
            }
            // Disk-backed setup is not an interaction benchmark. Await actual committed
            // acknowledgements off the UI thread; a failed command must never be accepted.
            runBlocking {
                kotlinx.coroutines.withTimeout(30_000) {
                    setup.forEach {
                        assertTrue(services.collection.state.value.toString(), it.await())
                    }
                }
            }
            assertEquals(
                rectangle,
                services.collection.state.value.saved!!.tiles.first { it.id == source }.bounds,
            )
            assertEquals(camera, services.collection.state.value.saved!!.viewport)
            val arrangement =
                services.collection.state.value.saved!!.tiles.map { it.id to it.bounds }
            fun keepsArrangement() {
                assertEquals(camera, services.collection.state.value.saved!!.viewport)
                assertEquals(
                    arrangement,
                    services.collection.state.value.saved!!.tiles.map { it.id to it.bounds },
                )
            }
            composeRule.waitForIdle()
            keepsDesktopGrid()
            val native = controller.frame.value!!.panes.map { it.engine.emulator.value!! }
            val attempts = controller.attachAttemptCount
            val attached = serverNumber(host, "#{session_attached}")
            // On the desktop, rotation keeps the grid, the native engines, and the client.
            composeRule.activity.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
            composeRule.waitUntil(10_000) {
                composeRule.activity.resources.configuration.orientation ==
                    android.content.res.Configuration.ORIENTATION_LANDSCAPE
            }
            composeRule.waitForIdle()
            keepsDesktopGrid()
            assertEquals(native, controller.frame.value!!.panes.map { it.engine.emulator.value })
            assertEquals(attempts, controller.attachAttemptCount)
            assertEquals(attached, serverNumber(host, "#{session_attached}"))
            fun imeVisible(): Boolean = composeRule.imeVisible()
            fun AccessibilityNodeInfo.terminal(): AccessibilityNodeInfo? =
                children().firstOrNull { it.description == "Live terminal" }
            fun AccessibilityNodeInfo.pane(pane: ULong): AccessibilityNodeInfo? =
                terminal()?.children()?.firstOrNull { it.description == paneLabels.getValue(pane) }
            fun paneNode(pane: ULong) = composeRule.waitForDesktopNode {
                it.focusedTile()?.pane(pane)
            }
            fun AccessibilityNodeInfo?.shownBounds(): Rect? =
                this?.screenBounds?.takeUnless(Rect::isEmpty)
            fun shownPane(pane: ULong) = focusedDesktopTile()?.pane(pane).shownBounds()
            data class CellSpan(val desktopBounds: Rect, val pixels: Int, val columns: Int) {
                val cellWidth
                    get() = pixels.toDouble() / columns
            }
            fun layoutNow(): String {
                val nodes =
                    focusedDesktopTile()
                        ?.subtree()
                        ?.take(16)
                        ?.map {
                            it.description to it.screenBounds
                        }
                        ?.toList()
                return "ime=${imeVisible()} presented=${presented(source)} " +
                    "frame=${controller.frame.value?.grid} saved=${savedGrid()} nodes=$nodes"
            }
            fun readCellSpan(
                desktop: AccessibilityNodeInfo,
                visibleBounds: (Rect) -> Boolean,
            ): CellSpan? {
                val frame = controller.frame.value ?: return null
                val tile =
                    composeRule.liveSessionTile(desktop, services.collection, host, sessionId())
                        ?: return null
                val bounds = desktop.screenBounds.takeIf(visibleBounds) ?: return null
                val terminal =
                    tile.terminal()?.takeIf(AccessibilityNodeInfo::refresh) ?: return null
                val panes = terminal.children().toList()
                fun paneBounds(id: ULong): Rect? =
                    panes
                        .firstOrNull { it.description == paneLabels.getValue(id) }
                        ?.takeIf(AccessibilityNodeInfo::refresh)
                        .shownBounds()
                val left = paneBounds(leftId) ?: return null
                val rightBounds = paneBounds(right) ?: return null
                if (
                    !desktop.refresh() ||
                        desktop.screenBounds != bounds ||
                        controller.frame.value !== frame
                )
                    return null
                val leftPane = frame.panes.firstOrNull { it.snapshot.id == leftId } ?: return null
                val rightPane = frame.panes.firstOrNull { it.snapshot.id == right } ?: return null
                check(leftPane.snapshot.x.toInt() == 0)
                val columns = rightPane.snapshot.x.toInt()
                val pixels = rightBounds.left - left.left
                return CellSpan(bounds, pixels, columns).takeIf { columns > 0 && pixels > 0 }
            }
            fun cellSpan(message: String, visibleBounds: (Rect) -> Boolean): CellSpan {
                var previous: CellSpan? = null
                try {
                    composeRule.waitUntil(10_000) {
                        val current =
                            desktopAccessibilityRoot()?.let { readCellSpan(it, visibleBounds) }
                        val stable = current != null && current == previous
                        previous = current
                        stable
                    }
                } catch (timeout: ComposeTimeoutException) {
                    throw AssertionError("$message. ${layoutNow()}", timeout)
                }
                return checkNotNull(previous)
            }
            fun assertSameTextSize(
                message: String,
                expected: CellSpan,
                visibleBounds: (Rect) -> Boolean,
            ) {
                val actual = cellSpan(message, visibleBounds)
                // The left pane starts at column zero. The other origin is rounded to a screen
                // pixel.
                val rounding = 0.5 / expected.columns + 0.5 / actual.columns + 0.000001
                assertEquals(message, expected.cellWidth, actual.cellWidth, rounding)
            }
            // An independent tap, not double-tap word selection.
            fun tapPane(pane: ULong) {
                // ast-grep-ignore: kotlin-test-sleep -- the double-tap timeout runs on device time
                SystemClock.sleep(android.view.ViewConfiguration.getDoubleTapTimeout().toLong() + 1)
                touchDesktopNode(paneNode(pane))
            }
            // Two fingers spreading from the centers of different panes: a pinch, the desktop's
            // zoom.
            fun pinchAcrossPanes(leftPane: ULong) {
                val start0 =
                    paneNode(leftPane).screenBounds.let {
                        android.graphics.PointF(it.exactCenterX(), it.exactCenterY())
                    }
                val start1 =
                    paneNode(right).screenBounds.let {
                        android.graphics.PointF(it.exactCenterX(), it.exactCenterY())
                    }
                assertTrue("Split panes must provide distinct pinch starts", start0.x < start1.x)
                // Small panes can put the centers only ~80 px apart. A proportional 20 px spread is
                // then below
                // Android's touch slop.
                val touchSlop =
                    android.view.ViewConfiguration.get(composeRule.activity).scaledTouchSlop
                val spread = maxOf((start1.x - start0.x) * .25f, touchSlop * 2f)
                gestureOnScreen(
                    listOf(
                        start0 to android.graphics.PointF(start0.x - spread, start0.y),
                        start1 to android.graphics.PointF(start1.x + spread, start1.y),
                    ),
                )
            }
            touchDesktopNode(paneNode(right))
            composeRule.waitUntil(5_000) { controller.binding.value?.paneId == right }
            composeRule.waitForIdle()
            waitForTerminalInputFocus()
            // Hardware keys reach the focused pane alone. (No soft keyboard yet: on a phone in
            // landscape it leaves the
            // desktop's terminal no room; the landscape check below covers it.)
            instrumentation.sendStringSync("printf 'SIZING-%s-RIGHT\\n' EXECUTED")
            instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_ENTER)
            composeRule.waitUntil(10_000) {
                controller.frame.value!!
                    .panes
                    .first { it.snapshot.id == right }
                    .engine
                    .visibleTextForTesting()
                    .contains("SIZING-EXECUTED-RIGHT")
            }
            assertFalse(
                controller.frame.value!!
                    .panes
                    .first { it.snapshot.id != right }
                    .engine
                    .visibleTextForTesting()
                    .contains("SIZING-EXECUTED-RIGHT"),
            )
            // Tapping the already-focused pane must not replace any live owners.
            tapPane(right)
            composeRule.waitForIdle()
            val frameAfterTap = controller.frame.value!!
            val canonicalLeft = frameAfterTap.panes.first { it.snapshot.id == leftId }.snapshot.x
            val canonicalRight = frameAfterTap.panes.first { it.snapshot.id == right }.snapshot.x
            assertTrue("Canonical split must survive the tap", canonicalLeft < canonicalRight)
            assertEquals(native, frameAfterTap.panes.map { it.engine.emulator.value })
            assertEquals(attempts, controller.attachAttemptCount)
            keepsDesktopGrid()
            keepsArrangement()
            // Real output creates local history in the unfocused pane.
            // Scrolling/Live must not acquire focus, resize/reseed or reopen SSH.
            tmux(
                "send-keys",
                "-t",
                "%$leftId",
                "-l",
                "i=1; while [ \$i -le 90 ]; do printf 'LOCAL-%s-%03d\\n' HISTORY \$i; i=\$((i+1)); done; printf 'LOCAL-%s\\n' HISTORY-END",
            )
            tmux("send-keys", "-t", "%$leftId", "Enter")
            composeRule.waitUntil(10_000) {
                controller.frame.value!!
                    .panes
                    .first { it.snapshot.id == leftId }
                    .engine
                    .visibleTextForTesting()
                    .contains("LOCAL-HISTORY-END")
            }
            // Two fingers dragging down inside the unfocused left pane.
            val leftBounds = paneNode(leftId).screenBounds
            fun at(x: Float, y: Float) =
                android.graphics.PointF(
                    leftBounds.left + leftBounds.width() * x,
                    leftBounds.top + leftBounds.height() * y,
                )
            gestureOnScreen(
                listOf(at(.25f, .25f) to at(.25f, .8f), at(.75f, .25f) to at(.75f, .8f)),
            )
            fun AccessibilityNodeInfo.liveButton(): AccessibilityNodeInfo? =
                pane(leftId)?.children()?.firstOrNull {
                    it.description == "Live ${paneLabels.getValue(leftId)}"
                }
            val livePane = composeRule.waitForDesktopNode { it.focusedTile()?.liveButton() }
            assertFalse(paneNode(leftId).isSelected)
            assertTrue(paneNode(right).isSelected)
            assertEquals(right, controller.binding.value!!.paneId)
            assertEquals(native, controller.frame.value!!.panes.map { it.engine.emulator.value })
            assertEquals(attempts, controller.attachAttemptCount)
            assertEquals(attached, serverNumber(host, "#{session_attached}"))
            keepsDesktopGrid()
            actOnDesktopNode(livePane)
            composeRule.waitUntil(5_000) {
                focusedDesktopTile()?.let { it.pane(leftId) != null && it.liveButton() == null } ==
                    true
            }
            assertEquals(right, controller.binding.value!!.paneId)
            // A cross-pane pinch zooms the desktop: the camera moves, and the grid stays.
            fun camera() = services.collection.state.value.saved!!.viewport!!
            val unzoomed = camera()
            pinchAcrossPanes(leftId)
            composeRule.waitUntil(10_000) { camera().zoom > unzoomed.zoom }
            keepsDesktopGrid()
            composeRule.runOnUiThread { services.collection.setViewport(unzoomed) }
            composeRule.waitUntil(5_000) { camera() == unzoomed }
            // See docs/behavior/tiles-and-layout.md#pane-layout-and-window-sizing.
            // Bigger text saves the window's grid and tmux follows. The tile keeps its bounds and
            // the sibling its grid.
            composeRule.stepTileText(source, bigger = true)
            composeRule.waitUntil(10_000) {
                val grid = controller.frame.value!!.grid
                grid.columns < original.grid.columns &&
                    controller.gridUpdate.value == idle &&
                    savedGrid() == grid &&
                    remote() == grid.text()
            }
            shownGrid = controller.frame.value!!.grid
            desktopGrid = savedGrid()
            keepsDesktopGrid()
            keepsArrangement()
            assertEquals(attempts, controller.attachAttemptCount)
            assertEquals("100x30", sibling())
            // Fullscreen: its fit, and the swipe neighbour's own.
            composeRule.runOnUiThread { services.collection.fullscreen(source) }
            composeRule.waitUntil(5_000) {
                services.collection.state.value.saved!!.fullscreenTileId == source
            }
            val landscapeFit = followsFit()
            android.util.Log.i("SizingProof", "fullscreen ${layoutNow()}")
            assertNotEquals("fullscreen kept the desktop's grid", shownGrid, landscapeFit)
            val siblingFit = siblingPreSized()
            assertNotEquals("fullscreen didn't pre-size its neighbour", "100x30", siblingFit.text())
            val fitNative = controller.frame.value!!.panes.map { it.engine.emulator.value!! }
            // Recreation restores fullscreen separately from the desktop: the same fit, controller,
            // engines, and client.
            composeRule.activityRule.scenario.recreate()
            composeRule.waitForIdle()
            assertSame(controller, retainedController(host, sessionId()))
            assertEquals(attempts, controller.attachAttemptCount)
            assertEquals(source, services.collection.state.value.saved!!.fullscreenTileId)
            assertEquals(
                arrangement,
                services.collection.state.value.saved!!.tiles.map { it.id to it.bounds },
            )
            assertEquals(landscapeFit, followsFit())
            assertEquals(fitNative, controller.frame.value!!.panes.map { it.engine.emulator.value })
            assertEquals(siblingFit, siblingPreSized())
            // Restore: the exact saved grid again, and the neighbour's fit released.
            composeRule.runOnUiThread { services.collection.fullscreen(null) }
            composeRule.waitUntil(5_000) {
                services.collection.state.value.saved!!.fullscreenTileId == null
            }
            restored()
            keepsArrangement()
            composeRule.waitUntil(10_000) {
                !presented(siblingTile) && sibling() == "100x30"
            }
            // Fullscreen keyboard refits also work in landscape; optional keys yield to the
            // terminal.
            composeRule.runOnUiThread { services.collection.fullscreen(source) }
            composeRule.waitUntil(5_000) {
                services.collection.state.value.saved!!.fullscreenTileId == source
            }
            val preRotationFit = followsFit()
            val landscapeWidth = composeRule.desktopSurfaceSize().first
            composeRule.activity.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
            composeRule.waitUntil(10_000) {
                composeRule.activity.resources.configuration.orientation ==
                    android.content.res.Configuration.ORIENTATION_PORTRAIT
            }
            val portraitFit = followsFit(other = preRotationFit)
            composeRule.waitForIdle()
            val portraitCells =
                cellSpan("fullscreen in portrait") { it.width() < landscapeWidth && !imeVisible() }
            fun keyboardBounds(bounds: Rect): Boolean =
                imeVisible() &&
                    bounds.width() == portraitCells.desktopBounds.width() &&
                    bounds.height() < portraitCells.desktopBounds.height()
            tapPane(right)
            composeRule.showSoftKeyboard()
            assertSameTextSize(
                "keyboard opening keeps fullscreen text size",
                portraitCells,
                ::keyboardBounds,
            )
            val fitted = followsFit(other = portraitFit)
            assertSameTextSize(
                "keyboard fit keeps fullscreen text size",
                portraitCells,
                ::keyboardBounds,
            )
            assertTrue("the keyboard's fit kept every row", fitted.rows < portraitFit.rows)
            val siblingWithIme = siblingPreSized()
            // Actual keyboard dismissal/reopening changes the fit, never the surface.
            val portraitSurface = composeRule.desktopSurfaceSize()
            android.util.Log.i("SizingProof", "keyboard fit: fullscreen keyboard back dismiss")
            instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
            composeRule.waitUntil(5_000) {
                !imeVisible() &&
                    desktopAccessibilityRoot()?.actionList?.any {
                        it.label?.toString() == "Show keyboard"
                    } == true
            }
            assertEquals(portraitFit, followsFit(other = fitted))
            assertSameTextSize("keyboard hiding keeps fullscreen text size", portraitCells) {
                !imeVisible() && it == portraitCells.desktopBounds
            }
            assertEquals(portraitSurface, composeRule.desktopSurfaceSize())
            android.util.Log.i("SizingProof", "keyboard fit: fullscreen keyboard show")
            composeRule.showSoftKeyboard()
            assertEquals(fitted, followsFit(other = portraitFit))
            assertEquals(portraitSurface, composeRule.desktopSurfaceSize())
            // A pinch in fullscreen scales only the temporary fit: fewer, larger cells, which tmux
            // follows, never saved.
            // The neighbour keeps its fit.
            pinchAcrossPanes(leftId)
            composeRule.waitUntil(10_000) {
                controller.frame.value!!.grid.columns < fitted.columns
            }
            val pinched = followsFit(other = fitted)
            assertTrue(pinched.columns < fitted.columns)
            assertEquals(attempts, controller.attachAttemptCount)
            // The pinch sends the neighbour nothing: no fit is on its way, and its fit stays.
            assertEquals(idle, siblingController.gridUpdate.value)
            assertEquals(siblingWithIme, siblingController.frame.value!!.grid)
            assertEquals(siblingWithIme.text(), sibling())
            assertEquals(
                "manual",
                tmux("show-window-options", "-v", "-t", "@$sibling", "window-size"),
            )
            // Rotation refits the fullscreen grid with the IME still open and preserves the pinched
            // font.
            val pinchedCells = cellSpan("fullscreen after pinch", ::keyboardBounds)
            assertTrue(
                "a pinch grows the visible cells",
                pinchedCells.cellWidth > portraitCells.cellWidth,
            )
            composeRule.activity.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
            composeRule.waitUntil(10_000) {
                composeRule.activity.resources.configuration.orientation ==
                    android.content.res.Configuration.ORIENTATION_LANDSCAPE
            }
            followsFit(other = pinched)
            assertSameTextSize("rotation keeps the pinched fullscreen text size", pinchedCells) {
                imeVisible() && it.width() > pinchedCells.desktopBounds.width()
            }
            // Return for the existing portrait surface/keyboard proof below.
            composeRule.activity.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
            composeRule.waitUntil(10_000) {
                composeRule.activity.resources.configuration.orientation ==
                    android.content.res.Configuration.ORIENTATION_PORTRAIT
            }
            followsFit()
            // Back on the desktop and in landscape: with the keyboard up, the focused tile's
            // terminal and both panes
            // still show, and the grid stays. This guards against the grid's former collapse there.
            composeRule.runOnUiThread { services.collection.fullscreen(null) }
            composeRule.waitUntil(5_000) {
                services.collection.state.value.saved!!.fullscreenTileId == null
            }
            restored()
            composeRule.waitUntil(10_000) {
                !presented(siblingTile) && sibling() == "100x30"
            }
            android.util.Log.i("SizingProof", "keyboard fit: desktop keyboard hide")
            composeRule.hideSoftKeyboard()
            assertEquals(portraitSurface, composeRule.desktopSurfaceSize())
            keepsDesktopGrid()
            android.util.Log.i("SizingProof", "keyboard fit: desktop keyboard show")
            composeRule.showSoftKeyboard()
            composeRule.waitUntil(5_000) { shownPane(right) != null }
            assertEquals(portraitSurface, composeRule.desktopSurfaceSize())
            keepsDesktopGrid()
            android.util.Log.i(
                "SizingProof",
                "keyboard fit: desktop keyboard hide before landscape",
            )
            composeRule.hideSoftKeyboard()
            composeRule.activity.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
            composeRule.waitUntil(10_000) {
                composeRule.activity.resources.configuration.orientation ==
                    android.content.res.Configuration.ORIENTATION_LANDSCAPE
            }
            composeRule.waitForIdle()
            keepsDesktopGrid()
            // On the desktop the keyboard keeps the grid, and so the native engines.
            val desktopNative = controller.frame.value!!.panes.map { it.engine.emulator.value!! }
            val landscapeIme = runCatching {
                composeRule.showSoftKeyboard()
                composeRule.waitUntil(5_000) {
                    val tile = focusedDesktopTile()
                    val terminal = tile?.terminal().shownBounds()
                    val left = tile?.pane(leftId).shownBounds()
                    val rightPane = tile?.pane(right).shownBounds()
                    imeVisible() &&
                        terminal != null &&
                        left != null &&
                        rightPane != null &&
                        left.centerX() < rightPane.centerX()
                }
                android.util.Log.i("SizingProof", "landscape_ime ${layoutNow()}")
            }
                .exceptionOrNull()
                ?.let { failure ->
                    AssertionError("Landscape keyboard: ${layoutNow()}", failure).also {
                        android.util.Log.e("SizingProof", "landscape keyboard failed", it)
                    }
                }
            keepsDesktopGrid()
            keepsArrangement()
            assertEquals(
                desktopNative,
                controller.frame.value!!.panes.map { it.engine.emulator.value },
            )
            assertEquals(attempts, controller.attachAttemptCount)
            composeRule.runOnUiThread { services.collection.closeTile(source) }
            composeRule.waitUntil(10_000) { controller.state.value is TerminalUiState.Closed }
            composeRule.waitUntil(10_000) {
                tmux("show-window-options", "-v", "-t", main, "window-size") == "latest"
            }
            assertEquals("100x30", sibling())
            assertEquals(
                "manual",
                tmux("show-window-options", "-v", "-t", "@$sibling", "window-size"),
            )
            composeRule.runOnUiThread { services.collection.exit() }
            composeRule.waitUntil(10_000) {
                services.workspace.state.value.phase ==
                    com.tntmux.core.workspace.WorkspacePhase.IDLE
            }
            // Exit's suspension boundary may still cancel an exec begun just after idle (the core
            // reopens for the next).
            composeRule.waitUntil(10_000) {
                runCatching { tmux("show-window-options", "-v", "-t", "@$sibling", "window-size") }
                    .getOrNull() == "latest"
            }
            // The hidden tiles' releases may show "latest" before Exit's detach closes the
            // connection: wait for that too.
            composeRule.waitUntil(10_000) {
                runCatching { serverNumber(host, "#{session_attached}") }.getOrNull() == 0
            }
            android.util.Log.i(
                "SizingProof",
                "initial=160x50 text_step=${shownGrid.text()} fit=${landscapeFit.text()} " +
                    "portrait_fit=${portraitFit.text()} ime_fit=${fitted.text()} fit_pinch=${pinched.text()} sibling=100x30, fit ${siblingFit.text()}; " +
                    "rotation and taps retained ${native.size} native engines, recreation the fit's, attachAttempts=$attempts; " +
                    "landscape IME ${if (landscapeIme == null) "usable" else "failed"}; camera/layout/fullscreen restored; " +
                    "unfocused-pane history/Live preserved focus/grid/owners; Close/Exit released pins",
            )
            landscapeIme?.let { throw it }
        } finally {
            composeRule.runOnUiThread { services.collection.exit() }
        }
    }

    @Test
    fun testBackgroundRetainsLiveFrameAndExitLeavesTmuxAlive() {
        var scenarioIntent: android.content.Intent? = null
        try {
            instrumentation.uiAutomation.grantRuntimePermission(
                instrumentation.targetContext.packageName,
                android.Manifest.permission.POST_NOTIFICATIONS,
            )
            val host = seedHost()
            val sessionId = sessionId()
            openLiveTerminal(host)
            val viewModel = retainedController(host, sessionId)
            waitForTerminalText(viewModel.engine::visibleTextForTesting, SEED_MARKER)
            val services = instrumentation.targetContext.appGraph
            assertNotNull(viewModel.engine.emulator.value)
            val attempts = viewModel.attachAttemptCount
            val attached = serverNumber(host, "#{session_attached}")
            repeat(3) {
                composeRule.activityRule.scenario.moveToState(
                    androidx.lifecycle.Lifecycle.State.CREATED,
                )
                assertTrue(viewModel.state.value is TerminalUiState.Live)
                // Viewport changes preserve both the grid and the SSH lease.
                assertNotNull(viewModel.engine.emulator.value)
                assertEquals(attempts, viewModel.attachAttemptCount)
                assertEquals(attached, serverNumber(host, "#{session_attached}"))
                composeRule.activityRule.scenario.moveToState(
                    androidx.lifecycle.Lifecycle.State.RESUMED,
                )
            }
            android.util.Log.i("WorkspaceProof", "background cycles retained attachment")
            composeRule.activityRule.scenario.recreate()
            composeRule.waitForIdle()
            assertSame(viewModel, retainedController(host, sessionId))
            assertNotNull(viewModel.engine.emulator.value)
            assertEquals(attempts, viewModel.attachAttemptCount)
            assertEquals(attached, serverNumber(host, "#{session_attached}"))
            waitForTerminalText(viewModel.engine::visibleTextForTesting, SEED_MARKER)
            android.util.Log.i("WorkspaceProof", "recreation retained controller and seed")
            // (The desktop is the collection's one route: there is no terminal route to leave.)
            assertEquals(attached, serverNumber(host, "#{session_attached}"))
            val notifications =
                instrumentation.targetContext.getSystemService(
                    android.app.NotificationManager::class.java,
                )
            val status =
                notifications.activeNotifications.single {
                    it.id == com.tntmux.WorkspaceService.NOTIFICATION_ID
                }
            composeRule.activityRule.scenario.onActivity {
                scenarioIntent = android.content.Intent(it.intent)
            }
            status.notification.contentIntent.send()
            composeRule.waitForDesktopNode(5_000) { it }
            composeRule.openWorkspaceMenu()
            composeRule
                .onAllNodes(
                    androidx.compose.ui.test.hasContentDescription(
                        "More actions for",
                        substring = true,
                    ),
                )
                .onFirst()
                .performScrollTo()
                .performClick()
            composeRule.onNodeWithText("Fullscreen").performClick()
            // Fullscreen on its tile: the saved state, and the desktop's Restore button for it.
            val tile = checkNotNull(services.collection.state.value.saved?.tiles?.singleOrNull()).id
            composeRule.waitUntil(5_000) {
                services.collection.state.value.saved?.fullscreenTileId == tile
            }
            composeRule.waitForDesktopNode(5_000) { desktop ->
                desktop.focusedTile()?.subtree()?.firstOrNull {
                    it.description?.startsWith("Restore ") == true
                }
            }
            assertEquals(attempts, viewModel.attachAttemptCount)
            waitForTerminalText(viewModel.engine::visibleTextForTesting, SEED_MARKER)
            composeRule.activityRule.scenario.onActivity {
                assertEquals(com.tntmux.WorkspaceService.ACTION_OPEN, it.intent.action)
            }
            android.util.Log.i("WorkspaceProof", "notification Open retained attachment and seed")
            // A completed Exit finishes the Activity. ActivityScenario filters callbacks by the
            // original launch Intent,
            // and production onNewIntent stored OPEN: restore the harness identity first, so
            // teardown sees DESTROYED.
            scenarioIntent?.let { original ->
                composeRule.activityRule.scenario.onActivity { it.intent = original }
            }
            scenarioIntent = null
            status.notification.actions.single().actionIntent.send()
            composeRule.waitUntil(7_000) {
                services.workspace.state.value.phase ==
                    com.tntmux.core.workspace.WorkspacePhase.IDLE
            }
            assertTrue(services.workspace.state.value.sessions.isEmpty())
            // Exit's suspension boundaries may still cancel an exec that begins right after idle,
            // and the core reopens
            // for the next one. After Exit's own drain, the finishing Activity's onStop backgrounds
            // the idle workspace,
            // and its disconnectAll suspends the core again (WorkspaceCoordinator.uiBackgrounded:
            // idle browsing
            // releases the pool by design). On the emulator, that suspension can come between these
            // two queries, so
            // each query retries until one completes. A dead session never answers SHELL_SESSION.
            composeRule.waitUntil(
                conditionDescription = "no client attached after Exit",
                timeoutMillis = 10_000,
            ) {
                runCatching { serverNumber(host, "#{session_attached}") }.getOrNull() == 0
            }
            composeRule.waitUntil(
                conditionDescription = "the tmux session survived Exit",
                timeoutMillis = 10_000,
            ) {
                runCatching { serverText(host, "#{session_name}") }.getOrNull() == SHELL_SESSION
            }
            composeRule.waitUntil(5_000) {
                notifications.activeNotifications.none { it.id == status.id }
            }
            assertEquals(PasteRequestResult.NOT_LIVE, viewModel.paste("no input after Exit"))
            android.util.Log.i("WorkspaceProof", "Exit disposed local ownership and tmux survived")
        } catch (failure: Throwable) {
            // Rule teardown can otherwise mask the original lifecycle failure.
            android.util.Log.e("WorkspaceProof", "workspace proof failed", failure)
            throw failure
        } finally {
            // A failure before Exit: restore the harness identity, as the step before Exit does, so
            // teardown can observe DESTROYED.
            scenarioIntent?.let { original ->
                runCatching {
                    composeRule.activityRule.scenario.onActivity { it.intent = original }
                }
            }
        }
    }

    /**
     * Explicit live-host checklist case. The local runner invokes this separately against a live
     * host; unlike this class's other cases, it is intentionally not part of the hermetic Docker
     * suite.
     */
    @Test
    fun testLiveHostVimHtopAndKeyboardChecklist() {
        val host = seedHost()
        val sessionId = sessionId()
        openLiveTerminal(host)
        val viewModel = retainedController(host, sessionId)
        waitForTerminalText(viewModel.engine::visibleTextForTesting, SEED_MARKER)

        waitForTerminalInputFocus()
        instrumentation.sendStringSync("vim -Nu NONE -n /tmp/tntmux-checklist-vim")
        instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_ENTER)
        composeRule.waitUntil(10_000) { serverText(host, "#{pane_current_command}") == "vim" }
        instrumentation.sendStringSync("iVIM-SAVED")
        // Esc from the extra-keys row, which shows with the soft keyboard.
        composeRule.pressExtraKey("Terminal key Esc")
        waitForTerminalInputFocus()
        instrumentation.sendStringSync(":wq")
        instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_ENTER)
        composeRule.waitUntil(10_000) { serverText(host, "#{pane_current_command}") != "vim" }
        instrumentation.sendStringSync("printf VIM-CONTENT=; cat /tmp/tntmux-checklist-vim")
        instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_ENTER)
        waitForTerminalText(viewModel.engine::visibleTextForTesting, "VIM-CONTENT=VIM-SAVED")

        waitForTerminalInputFocus()
        instrumentation.sendStringSync("TERM=xterm-256color htop -d 5")
        instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_ENTER)
        composeRule.waitUntil(10_000) { serverText(host, "#{pane_current_command}") == "htop" }
        waitForTerminalText(viewModel.engine::visibleTextForTesting, "Tasks")
        instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_Q)
        composeRule.waitUntil(10_000) { serverText(host, "#{pane_current_command}") != "htop" }
        instrumentation.sendStringSync("echo HTOP-RECOVERED")
        instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_ENTER)
        waitForTerminalText(viewModel.engine::visibleTextForTesting, "HTOP-RECOVERED")
    }

    @Test
    fun testFirstContactCancelWritesNothingThenAcceptPinsExactlyOnce() {
        val host = seedHost()
        val pins = hostPins()
        val before = if (pins.exists()) pins.readBytes() else byteArrayOf()
        openSessions(host)
        waitForUiText("First connection")
        composeRule.onNodeWithText("First connection").assertIsDisplayed()
        composeRule.onNodeWithText("Host: ${host.address}").assertIsDisplayed()
        composeRule.onNodeWithText("Port: ${host.port}").assertIsDisplayed()
        composeRule.onNodeWithText("Key type: ssh-ed25519").assertIsDisplayed()
        composeRule.onNodeWithText("Fingerprint: ${expectedFingerprint()}").assertIsDisplayed()
        composeRule.onNodeWithText("Cancel").performClick()
        assertArrayEquals(
            "Cancel changed host_pins",
            before,
            if (pins.exists()) pins.readBytes() else byteArrayOf(),
        )

        composeRule.onNodeWithText("Retry").performClick()
        waitForUiText("First connection")
        composeRule.onNodeWithText("First connection").assertIsDisplayed()
        composeRule.onNodeWithText("Pin & connect").performClick()
        composeRule.waitUntil(10_000) {
            composeRule.onAllNodes(hasText(SHELL_SESSION)).fetchSemanticsNodes().isNotEmpty()
        }
        val lines = pins.readLines().filter(String::isNotBlank)
        assertEquals("accept did not create exactly one pin", 1, lines.size)
        assertTrue(
            "pin omitted ISO date",
            Regex(".* \\d{4}-\\d{2}-\\d{2}$").matches(lines.single()),
        )
        assertEquals("host_pins permissions", 0x180, Os.stat(pins.absolutePath).st_mode and 0x1ff)
    }

    @Test
    fun testTrustedPinSurvivesFreshProcessWithoutPrompt() {
        val host = seedHost()
        openSessions(host)
        composeRule.waitUntil(10_000) {
            composeRule.onAllNodes(hasText(SHELL_SESSION)).fetchSemanticsNodes().isNotEmpty()
        }
        assertTrue(
            composeRule.onAllNodes(hasText("First connection")).fetchSemanticsNodes().isEmpty(),
        )
        assertEquals(1, hostPins().readLines().count(String::isNotBlank))
    }

    @Test
    fun testAlgorithmDowngradeWarningCancelPreservesOtherAlgorithmPin() {
        val host = seedHost()
        val before = hostPins().readBytes()
        openSessions(host)
        waitForUiText("Host key type warning")
        composeRule.onNodeWithText("Host key type warning").assertIsDisplayed()
        composeRule
            .onNodeWithText("already pinned with ssh-rsa", substring = true)
            .assertIsDisplayed()
        composeRule.onNodeWithText("Cancel").performClick()
        assertArrayEquals("warning cancel changed store", before, hostPins().readBytes())
    }

    @Test
    fun testAlgorithmDowngradeAcceptAppendsWithoutReplacement() {
        val host = seedHost()
        val pins = hostPins()
        val before = pins.readLines().filter(String::isNotBlank)
        assertEquals("fixture must contain one existing algorithm", 1, before.size)
        openSessions(host)
        waitForUiText("Host key type warning")
        composeRule.onNodeWithText("Pin & connect").performClick()
        composeRule.waitUntil(10_000) {
            composeRule.onAllNodes(hasText(SHELL_SESSION)).fetchSemanticsNodes().isNotEmpty()
        }
        val after = pins.readLines().filter(String::isNotBlank)
        assertEquals("accept did not append exactly one algorithm", 2, after.size)
        assertTrue("existing algorithm pin was replaced", after.contains(before.single()))
        assertTrue(after.any { it.contains(" ssh-ed25519 ") })
    }

    @Test
    fun testRevokedKeyCannotReachTrustPromptOrConnect() {
        val host = seedHost()
        val before = hostPins().readBytes()
        openSessions(host)
        waitForUiText("Revoked host key")
        composeRule.onNodeWithText("Revoked host key").assertIsDisplayed()
        assertTrue(composeRule.onAllNodes(hasText("Pin & connect")).fetchSemanticsNodes().isEmpty())
        assertTrue(composeRule.onAllNodes(hasText(SHELL_SESSION)).fetchSemanticsNodes().isEmpty())
        assertArrayEquals("revoked verdict changed host_pins", before, hostPins().readBytes())
    }

    @Test
    fun testMismatchHasNoConnectAndResetRequiresExactConfirmation() {
        val host = seedHost()
        val before = hostPins().readBytes()
        openSessions(host)
        composeRule.waitUntil(10_000) {
            composeRule.onAllNodes(hasText("Host key mismatch")).fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithText("Host key mismatch").assertIsDisplayed()
        assertTrue(composeRule.onAllNodes(hasText("Pin & connect")).fetchSemanticsNodes().isEmpty())
        assertTrue(composeRule.onAllNodes(hasText("Remove pin")).fetchSemanticsNodes().isEmpty())
        assertArrayEquals("mismatch changed store", before, hostPins().readBytes())

        composeRule.onNodeWithText("Host key settings").performClick()
        composeRule.onNodeWithText("Remove pin…").performClick()
        composeRule.onNodeWithText("Cancel").performClick()
        assertArrayEquals("reset cancel changed store", before, hostPins().readBytes())
        composeRule.onNodeWithText("Remove pin…").performClick()
        composeRule.onNodeWithText("Remove pin").performClick()
        composeRule.waitUntil(5_000) { hostPins().readBytes().isEmpty() }
        composeRule.onNodeWithText("Back").performClick()
        composeRule.onNodeWithContentDescription("Back to hosts").performClick()
        composeRule.assertHostEditorStaysClosed()
        composeRule
            .onNodeWithContentDescription("Open sessions for ${host.displayName}")
            .performClick()
        waitForUiText("First connection")
        composeRule.onNodeWithText("First connection").assertIsDisplayed()
    }

    private fun retainedController(
        host: SavedHost,
        sessionId: ULong,
    ): com.tntmux.core.workspace.TerminalController {
        var result: com.tntmux.core.workspace.TerminalController? = null
        composeRule.runOnUiThread {
            val collection = instrumentation.targetContext.appGraph.collection
            val saved = collection.state.value.saved
            val matches =
                saved?.tiles.orEmpty().filter { it.hostId == host.id && it.sessionId == sessionId }
            val tile =
                matches.firstOrNull { it.id == saved?.focusedTileId } ?: matches.singleOrNull()
            // Terminals open only as workspace tiles.
            result =
                if (tile != null) checkNotNull(collection.controller(tile.id))
                else
                    error(
                        if (matches.isEmpty()) "No tile shows this session"
                        else "Choose the focused tile explicitly; multiple windows match",
                    )
        }
        return checkNotNull(result)
    }

    /**
     * Opens the test's session as the focused tile, Live on the desktop (the shared opener,
     * DesktopTestAccess.kt).
     */
    private fun openLiveTerminal(host: SavedHost) {
        composeRule.openSessionTile(host, sessionId())
    }

    /**
     * The Sessions screen for [host], which the trust cases need itself: the desktop's drawer
     * reaches Connections.
     */
    private fun openSessions(host: SavedHost) {
        val services = instrumentation.targetContext.appGraph
        runBlocking { withContext(Dispatchers.IO) { services.hostRepository.upsert(host) } }
        composeRule.waitUntil(5_000) {
            composeRule.desktopShown() ||
                composeRule.onAllNodes(hasText(host.displayName)).fetchSemanticsNodes().isNotEmpty()
        }
        if (composeRule.onAllNodes(hasText(host.displayName)).fetchSemanticsNodes().isEmpty()) {
            composeRule.openWorkspaceMenu()
            composeRule
                .onNode(hasText("Connections") and androidx.compose.ui.test.hasClickAction())
                .performScrollTo()
                .performClick()
        }
        composeRule.waitUntil(5_000) {
            composeRule.onAllNodes(hasText(host.displayName)).fetchSemanticsNodes().isNotEmpty()
        }
        composeRule
            .onNodeWithContentDescription("Open sessions for ${host.displayName}")
            .performClick()
    }

    private fun seedHost(): SavedHost {
        val identity = argumentOrNull("harnessIdentity")
        return SavedHost(
            id = "terminal-harness",
            displayName = argumentOrNull("harnessName") ?: "Terminal harness",
            address = argumentOrNull("harnessAddress") ?: "10.0.2.2",
            port = argument("harnessPort").toInt(),
            user = argumentOrNull("harnessUser") ?: "tntmux",
            authFlavor = if (identity == null) AuthFlavor.TAILSCALE_SSH else AuthFlavor.SSH_KEY,
            keyId = identity?.let(::importHarnessKey),
        )
    }

    private fun sessionId(): ULong = argument("sessionId").removePrefix("$").toULong()

    private fun terminalPane(
        seed: List<String>,
        deltas: ByteArray = byteArrayOf(),
    ): PaneSnapshot =
        PaneSnapshot(
            id = 7u,
            x = 0u,
            y = 0u,
            width = 40u,
            height = 4u,
            paused = false,
            seedRows = seed.map(String::encodeToByteArray),
            deltas = deltas,
        )

    private fun imeFixtureHost(): SavedHost =
        SavedHost(
            id = "ime-bound",
            displayName = "IME bound",
            address = "unused",
            port = 22,
            user = "unused",
            authFlavor = AuthFlavor.TAILSCALE_SSH,
        )

    private fun expectedFingerprint(): String = argument("hostFingerprint")

    private fun argument(name: String): String =
        requireNotNull(InstrumentationRegistry.getArguments().getString(name)) { "$name missing" }

    private fun argumentOrNull(name: String): String? =
        InstrumentationRegistry.getArguments().getString(name)?.takeIf(String::isNotEmpty)

    private fun findTerminalImeView(root: View): View? {
        if (root.javaClass.name == "org.connectbot.terminal.ImeInputView") return root
        if (root !is ViewGroup) return null
        for (index in 0 until root.childCount) {
            findTerminalImeView(root.getChildAt(index))?.let {
                return it
            }
        }
        return null
    }

    private fun waitForTerminalInputFocus() {
        composeRule.waitUntil(5_000) {
            var focused = false
            composeRule.runOnUiThread {
                focused =
                    findTerminalImeView(composeRule.activity.window.decorView)?.hasFocus() == true
            }
            focused
        }
    }

    private fun sendTerminalImeCommand(command: String) {
        require(command.isNotEmpty() && command.none { it == '\n' || it == '\r' }) {
            "sendTerminalImeCommand expects one line without line breaks: $command"
        }
        // The editor exists while a terminal takes keys: after a rotation, once the new desktop
        // gives it one.
        waitForTerminalInputFocus()
        composeRule.runOnUiThread {
            val imeView = checkNotNull(findTerminalImeView(composeRule.activity.window.decorView))
            val inputConnection = checkNotNull(imeView.onCreateInputConnection(EditorInfo()))
            // Commit the command and Enter separately, as a real keyboard does. One `commitText`
            // with both text and `'\n'` routes through bracketed paste when bracketed paste is
            // active, which plain `sh` rejects. A bare `'\n'` maps to `VTermKey.ENTER`.
            assertTrue(inputConnection.commitText(command, 1))
            assertTrue(inputConnection.commitText("\n", 1))
        }
    }

    private fun hostPins(): File = instrumentation.targetContext.filesDir.resolve("host_pins")

    private fun waitForTerminalText(
        text: () -> String,
        expected: String,
        timeoutMillis: Long = 10_000,
    ) =
        waitForTerminal(
            text = text,
            failureLabel = "terminal did not contain $expected",
            timeoutMillis = timeoutMillis,
        ) { visible ->
            visible.contains(expected)
        }

    /**
     * Waits until a full visible row equals [expectedLine], so a substring inside a command echo or
     * `not found` error cannot match a shell prompt or command output.
     */
    private fun waitForTerminalLine(
        text: () -> String,
        expectedLine: String,
        timeoutMillis: Long = 10_000,
    ) =
        waitForTerminal(
            text = text,
            failureLabel = "terminal did not show line $expectedLine",
            timeoutMillis = timeoutMillis,
        ) { visible ->
            visible.lineSequence().any { it.trimEnd('\u0000', ' ') == expectedLine }
        }

    private fun waitForTerminal(
        text: () -> String,
        failureLabel: String,
        timeoutMillis: Long,
        matches: (String) -> Boolean,
    ) {
        // A terminal is a moving viewport. The expected text may be proven
        // present and then scroll out between two consecutive reads under a
        // flood or prompt redraw. `waitUntil` is the assertion; do not add a
        // racy second read after it succeeds.
        var lastVisible = ""
        try {
            composeRule.waitUntil(timeoutMillis) {
                lastVisible = text()
                matches(lastVisible)
            }
        } catch (error: ComposeTimeoutException) {
            throw AssertionError(
                "$failureLabel; visible:\n${lastVisible.takeLast(2000)}",
                error,
            )
        }
    }

    private fun waitForUiText(expected: String) {
        composeRule.waitUntil(10_000) {
            composeRule.onAllNodes(hasText(expected)).fetchSemanticsNodes().isNotEmpty()
        }
    }

    private fun setClipboardText(text: String) {
        waitForClipboardWindowFocus()
        composeRule.runOnUiThread {
            val clipboard =
                instrumentation.targetContext.getSystemService(Context.CLIPBOARD_SERVICE)
                    as ClipboardManager
            clipboard.setPrimaryClip(ClipData.newPlainText("Test paste", text))
        }
    }

    private fun pasteFromSelectionMenu(engine: TerminalEngine) {
        waitForClipboardWindowFocus()
        // Clipboard/IME changes may resize the live PTY and publish a fresh
        // baseline. A press on the retired emulator is correctly cancelled;
        // exercise selection only after the displayed generation has settled.
        waitForTerminalQuiescence(
            text = engine::visibleTextForTesting,
            generation = { engine.emulator.value },
        )
        // A long press on the focused tile's terminal (a finger, injected where the desktop shows
        // it) selects.
        touchDesktopNode(
            composeRule.waitForDesktopNode { desktop ->
                desktop.focusedTile()?.children()?.firstOrNull { it.description == "Live terminal" }
            },
            long = true,
        )
        try {
            composeRule.waitUntil(5_000) {
                runCatching { composeRule.onNodeWithText("Paste").assertIsDisplayed() }.isSuccess
            }
        } catch (failure: ComposeTimeoutException) {
            throw AssertionError(
                "Paste action missing after terminal long-press:\n" +
                    composeRule.onRoot(useUnmergedTree = true).printToString(),
                failure,
            )
        }
        composeRule.onNodeWithText("Paste").assertIsDisplayed().performClick()
    }

    private fun waitForClipboardWindowFocus() {
        // Android 10+ denies clipboard reads while the app's window lacks focus. A cold emulator
        // can still be settling
        // the Activity and IME even after the desktop shows the terminal's accessibility node.
        composeRule.waitUntil(5_000) { composeRule.activity.hasWindowFocus() }
    }

    private fun waitForTerminalQuiescence(
        text: () -> String,
        stableMillis: Long = 500,
        generation: () -> Any? = { null },
    ) {
        var last = text() to generation()
        var stableSince = SystemClock.elapsedRealtime()
        composeRule.waitUntil(10_000) {
            val current = text() to generation()
            if (current != last) {
                last = current
                stableSince = SystemClock.elapsedRealtime()
            }
            SystemClock.elapsedRealtime() - stableSince >= stableMillis
        }
    }

    private fun remoteFileSizeAndSha256(
        host: SavedHost,
        path: String,
    ): String {
        require(Regex("/tmp/[a-z0-9-]+").matches(path))
        val output = runBlocking {
            withContext(Dispatchers.IO) {
                instrumentation.targetContext.appGraph.core.exec(
                    host.toCoreHostConfig(),
                    listOf("sh", "-c", "wc -c < $path; sha256sum $path"),
                )
            }
        }
        assertEquals("remote checksum command failed", 0, output.exitCode)
        val lines =
            output.stdout.decodeToString().lineSequence().filter(String::isNotBlank).toList()
        assertEquals("remote checksum output", 2, lines.size)
        return "${lines[0].trim()} ${lines[1].substringBefore(' ')}"
    }

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") {
            (it.toInt() and 0xff).toString(16).padStart(2, '0')
        }

    private fun serverNumber(
        host: SavedHost,
        format: String,
    ): Int {
        val output = runBlocking {
            withContext(Dispatchers.IO) {
                instrumentation.targetContext.appGraph.core.exec(
                    host.toCoreHostConfig(),
                    listOf("tmux", "display-message", "-p", "-t", "\$${sessionId()}", format),
                )
            }
        }
        assertEquals("tmux display-message failed", 0, output.exitCode)
        return output.stdout.decodeToString().trim().toInt()
    }

    private fun serverText(
        host: SavedHost,
        format: String,
    ): String {
        val output = runBlocking {
            withContext(Dispatchers.IO) {
                instrumentation.targetContext.appGraph.core.exec(
                    host.toCoreHostConfig(),
                    listOf("tmux", "display-message", "-p", "-t", "\$${sessionId()}", format),
                )
            }
        }
        assertEquals("tmux display-message failed", 0, output.exitCode)
        return output.stdout.decodeToString().trim()
    }

    private fun serverCapture(host: SavedHost): String {
        val output = runBlocking {
            withContext(Dispatchers.IO) {
                instrumentation.targetContext.appGraph.core.exec(
                    host.toCoreHostConfig(),
                    listOf("tmux", "capture-pane", "-p", "-t", "\$${sessionId()}"),
                )
            }
        }
        assertEquals("tmux capture-pane failed", 0, output.exitCode)
        return output.stdout.decodeToString()
    }
}

private val IME_FIXTURE_IDENTITY = SessionIdentity(1u, 2u, 3u)

private class BlockingInputTerminalService : TerminalService {
    override val signIns = MutableStateFlow(emptyMap<SignInHost, String>())
    val sendGate = CompletableDeferred<Unit>()
    val sendStarted = CompletableDeferred<Unit>()
    val inputs = CopyOnWriteArrayList<ByteArray>()

    private val connection =
        object : TerminalConnection {
            override suspend fun setOutputWindow(windowId: ULong?) = snapshot()

            override suspend fun refreshPausedPane(paneId: ULong) = snapshot()

            override suspend fun claimWindow(windowId: ULong) = Unit

            override suspend fun sizeWindow(
                windowId: ULong,
                grid: com.tntmux.ffi.WindowGrid?,
                acquire: Boolean,
            ) = checkNotNull(grid)

            override suspend fun snapshot(): SessionSnapshot =
                SessionSnapshot(
                    watermark = 5u,
                    sessionId = 42u,
                    sessionName = "ime-fixture",
                    identity = IME_FIXTURE_IDENTITY,
                    windows =
                        listOf(
                            WindowSnapshot(
                                id = 1u,
                                name = "fixture",
                                active = true,
                                panes =
                                    listOf(
                                        PaneSnapshot(
                                            id = 7u,
                                            x = 0u,
                                            y = 0u,
                                            width = 40u,
                                            height = 4u,
                                            paused = false,
                                            seedRows = listOf("IME-BOUND".encodeToByteArray()),
                                            deltas = byteArrayOf(),
                                        ),
                                    ),
                            ),
                        ),
                )

            override suspend fun sendBytes(
                paneId: ULong,
                bytes: ByteArray,
                enterGapMillis: UInt,
            ) {
                sendStarted.complete(Unit)
                sendGate.await()
                inputs += bytes.copyOf()
            }

            override suspend fun sendPaste(
                paneId: ULong,
                bytes: ByteArray,
                bracketed: Boolean,
            ) {
                sendStarted.complete(Unit)
                sendGate.await()
                inputs += bytes.copyOf()
            }

            override suspend fun enableFlowControl(pauseAfterSeconds: UInt) = Unit

            override suspend fun continuePane(paneId: ULong) = Unit

            override suspend fun exitPaneMode(paneId: ULong) = Unit

            override fun detach() = Unit
        }

    override suspend fun openChecked(
        host: SavedHost,
        sessionId: ULong,
        expected: SessionIdentity?,
        listener: TerminalListener,
    ): TerminalConnection = connection

    override suspend fun suspendConnections() = Unit

    override suspend fun acceptHostKey(contact: HostKeyFirstContact): Boolean = false

    override suspend fun listHostPins(host: SavedHost): List<HostPin> = emptyList()

    override suspend fun removeHostPin(pin: HostPin) = Unit
}

/** Counts nothing: these tests read no tile's energy. */
private val noTileEnergy =
    object : com.tntmux.core.workspace.TileEnergy {
        override fun closed() = Unit

        override fun output(bytes: Int) = Unit

        override fun input() = Unit

        override fun visibility(wanted: Boolean, foreground: Boolean) = Unit

        override fun presentation(presenters: Set<Any>, foreground: Boolean) = Unit

        override fun partiallyExposed(partial: Boolean) = Unit

        override fun reduced(reduced: Boolean) = Unit

        override fun reseed(reason: com.tntmux.core.workspace.ReseedReason, bytes: Long) = Unit

        override fun live(suspended: Boolean, reconnecting: Any?) = Unit
    }
