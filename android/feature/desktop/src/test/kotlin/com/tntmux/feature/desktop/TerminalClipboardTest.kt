package com.tntmux.feature.desktop

import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Looper
import android.view.inputmethod.EditorInfo
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.key
import com.tntmux.core.input.ExtraKey
import com.tntmux.core.input.TerminalModifier
import com.tntmux.core.model.key
import com.tntmux.core.testing.DesktopComposeHostTest
import com.tntmux.core.workspace.PasteRequestResult
import com.tntmux.core.workspace.TerminalUiState
import com.tntmux.terminal.termlib.setTerminalKeyLookupForTesting
import java.time.Duration
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowToast

/** Real Compose semantics/actions on one pinned, offline local Android runtime. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37], qualifiers = "w411dp-h891dp")
@GraphicsMode(GraphicsMode.Mode.LEGACY)
@LooperMode(LooperMode.Mode.PAUSED)
class TerminalClipboardTest : DesktopComposeHostTest() {
    @Test
    fun clipboardBoundaryPreservesLiteralTextSensitiveCopyAndBestEffortFailures() {
        var clip: ClipData? = null
        val clipboard = TerminalClipboard(activity.get().resources, { clip }, { clip = it })
        assertNull(clipboard.literalText())
        for (text in listOf("", "  exact\n雪🙂\u001b[200~  ")) {
            clip =
                ClipData.newPlainText("first", text).apply {
                    addItem(ClipData.Item("not the first item"))
                }
            assertEquals(text, clipboard.literalText())
        }
        clip = ClipData.newRawUri("uri", Uri.parse("content://must-not-be-read/item"))
        assertNull("URI clips must not be coerced or dereferenced", clipboard.literalText())
        clip = ClipData.newIntent("intent", Intent("must-not-be-coerced"))
        assertNull(clipboard.literalText())
        clip = ClipData.newHtmlText("html", "literal text", "<b>not literal</b>")
        assertEquals("literal text", clipboard.literalText())
        for (sdk in listOf(32, 33, 37)) {
            val boundary = TerminalClipboard(activity.get().resources, { clip }, { clip = it }, sdk)
            boundary.copySelection(" exact selection\n雪🙂 ")
            val copied = clip!!
            assertEquals("Terminal selection", copied.description.label.toString())
            assertTrue(copied.description.hasMimeType(ClipDescription.MIMETYPE_TEXT_PLAIN))
            assertEquals(" exact selection\n雪🙂 ", copied.getItemAt(0).text.toString())
            assertEquals(
                sdk >= 33,
                copied.description.extras?.getBoolean(ClipDescription.EXTRA_IS_SENSITIVE) == true,
            )
        }
        val failed =
            TerminalClipboard(
                activity.get().resources,
                { throw IllegalStateException("read failed") },
                { throw IllegalStateException("write failed") },
            )
        assertNull(failed.literalText())
        failed.copySelection("explicit best effort")
        val manager = activity.get().getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val actual = TerminalClipboard(activity.get().resources, manager)
        actual.copySelection("actual host platform clipboard")
        assertEquals("actual host platform clipboard", actual.literalText())
        for ((result, expected) in
            listOf(
                PasteRequestResult.QUEUED to null,
                PasteRequestResult.NO_TEXT to "Clipboard has no plain text.",
                PasteRequestResult.TOO_LARGE to "Clipboard text exceeds the 1 MiB paste limit.",
                PasteRequestResult.BUSY to "Terminal input is busy. Try Paste again.",
                PasteRequestResult.NOT_LIVE to "Terminal is not live.",
            )) {
            ShadowToast.reset()
            showPasteResult(activity.get(), result)
            assertEquals(expected, ShadowToast.getTextOfLatestToast())
        }
    }

    @Test
    fun ctrlWithALetterSymbolOrDigitSendsTermuxsControlByte() {
        // See docs/behavior/extra-keys-and-commands.md#extra-keys-and-macros.
        // Ctrl with a letter (i, j and m too), space, 2–8 or [ \ ] ^ _ / sends Termux's C0 byte
        // rather than libvterm's CSI u, from a hardware key, the extra keys' latched Ctrl or the
        // IME. Alt still prefixes
        // Esc, Shift has no say, and other characters keep libvterm's encoding (which already sent
        // C0 for some).
        val f = SavedWorkspaceFixture(desktopCollection(), native = true)
        var view: DesktopView? = null
        fun frame() = compose.runOnUiThread {
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(40))
        }
        val connection = { f.raw.connections.first { it.snapshots.first().sessionId == 42uL } }
        fun sent(keys: () -> Unit): String {
            val before = compose.runOnUiThread { connection().inputs.size }
            compose.runOnUiThread(keys)
            compose.waitUntil(2_000) {
                frame()
                compose.runOnUiThread { connection().inputs.size > before }
            }
            frame()
            return compose.runOnUiThread {
                connection()
                    .inputs
                    .drop(before)
                    .flatMap { it.second.toList() }
                    .toByteArray()
                    .decodeToString()
            }
        }
        fun key(code: Int, meta: Int) = sent {
            val editor = textEditor()!!
            editor.dispatchKeyEvent(
                android.view.KeyEvent(0, 0, android.view.KeyEvent.ACTION_DOWN, code, 0, meta),
            )
            editor.dispatchKeyEvent(
                android.view.KeyEvent(0, 0, android.view.KeyEvent.ACTION_UP, code, 0, meta),
            )
        }
        val ctrl = android.view.KeyEvent.META_CTRL_ON or android.view.KeyEvent.META_CTRL_LEFT_ON
        val alt = android.view.KeyEvent.META_ALT_ON or android.view.KeyEvent.META_ALT_LEFT_ON
        val shift = android.view.KeyEvent.META_SHIFT_ON or android.view.KeyEvent.META_SHIFT_LEFT_ON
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
            // A layout's characters for the keys (E types é).
            compose.runOnUiThread {
                textEditor()!!.setTerminalKeyLookupForTesting { keyCode, metaState ->
                    val shifted = metaState and android.view.KeyEvent.META_SHIFT_ON != 0
                    when (keyCode) {
                        android.view.KeyEvent.KEYCODE_LEFT_BRACKET -> '['.code
                        android.view.KeyEvent.KEYCODE_SLASH -> '/'.code
                        android.view.KeyEvent.KEYCODE_SPACE -> ' '.code
                        android.view.KeyEvent.KEYCODE_6 -> if (shifted) '^'.code else '6'.code
                        android.view.KeyEvent.KEYCODE_2 -> '2'.code
                        android.view.KeyEvent.KEYCODE_8 -> '8'.code
                        android.view.KeyEvent.KEYCODE_I -> if (shifted) 'I'.code else 'i'.code
                        android.view.KeyEvent.KEYCODE_C -> 'c'.code
                        android.view.KeyEvent.KEYCODE_E -> 0xE9
                        else -> null
                    }
                }
            }
            assertEquals("\u001b", key(android.view.KeyEvent.KEYCODE_LEFT_BRACKET, ctrl))
            assertEquals("\t", key(android.view.KeyEvent.KEYCODE_I, ctrl))
            assertEquals("\t", key(android.view.KeyEvent.KEYCODE_I, ctrl or shift))
            assertEquals("\u0003", key(android.view.KeyEvent.KEYCODE_C, ctrl))
            assertEquals("\u0000", key(android.view.KeyEvent.KEYCODE_SPACE, ctrl))
            assertEquals("\u0000", key(android.view.KeyEvent.KEYCODE_2, ctrl))
            assertEquals("\u001e", key(android.view.KeyEvent.KEYCODE_6, ctrl or shift))
            assertEquals("\u007f", key(android.view.KeyEvent.KEYCODE_8, ctrl))
            assertEquals("\u001f", key(android.view.KeyEvent.KEYCODE_SLASH, ctrl))
            assertEquals(
                "\u001b\u001b",
                key(android.view.KeyEvent.KEYCODE_LEFT_BRACKET, ctrl or alt),
            )
            assertEquals("\u001b[233;5u", key(android.view.KeyEvent.KEYCODE_E, ctrl))
            assertEquals("[", key(android.view.KeyEvent.KEYCODE_LEFT_BRACKET, 0))
            // The extra keys' Ctrl, latched for the next key: its / (libvterm sent CSI 47;5u).
            val a = f.owner.controller("a")!!
            assertEquals(
                "\u001f",
                sent {
                    a.toggleModifier(TerminalModifier.CTRL, lock = false)
                    a.pressExtraKey(ExtraKey.SLASH)
                },
            )
            assertEquals("/", sent { a.pressExtraKey(ExtraKey.SLASH) })
            // And the IME's character after it (libvterm sent CSI 105;5u for i).
            assertEquals(
                "\t",
                sent {
                    a.toggleModifier(TerminalModifier.CTRL, lock = false)
                    assertTrue(
                        textEditor()!!.onCreateInputConnection(EditorInfo())!!.commitText("i", 1),
                    )
                },
            )
        } finally {
            compose.runOnIdle {
                view?.release()
                activity.get().setContent {}
                f.close()
            }
        }
    }
}
