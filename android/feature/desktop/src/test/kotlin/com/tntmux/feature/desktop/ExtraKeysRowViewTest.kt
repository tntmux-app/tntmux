package com.tntmux.feature.desktop

import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import com.tntmux.core.input.ExtraKey
import com.tntmux.core.input.ExtraKeyCatalog
import com.tntmux.core.input.KEY_HOLD_MILLIS
import com.tntmux.core.input.KEY_REPEAT_MILLIS
import com.tntmux.core.input.ModifierLatch
import com.tntmux.core.input.TerminalModifier
import com.tntmux.core.testing.WorkspaceComposeHostTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.LooperMode

/**
 * The extra-keys row's keys under fingers, on a row 400 px wide that shows the default keys
 * ([show]), and shows them again after each press as the desktop does. A tap fires on release, a
 * drag off a key or a cancel ends it, a held key repeats or locks, and a row too narrow for its
 * keys scrolls. [DesktopExtraKeysRowTest] shows the row on the desktop, where its keys reach the
 * focused pane.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37], qualifiers = "w411dp-h891dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@LooperMode(LooperMode.Mode.PAUSED)
class ExtraKeysRowViewTest : WorkspaceComposeHostTest() {
    private lateinit var row: ExtraKeysRowView

    // What the keys pressed, in order: a key, or a modifier with whether it locks.
    private val pressed = mutableListOf<Any>()

    // The modifiers' latch, as the focused pane would keep it.
    private var latch = ModifierLatch()

    @Test
    fun twoKeysHeldAtOnceEachFireOnTheirOwnRelease() {
        // Esc leads the first row, and Tab the second.
        show()
        val second = px(40) + 10f
        touchView(row, MotionEvent.ACTION_DOWN, Triple(0, 10f, 10f))
        touchView(
            row,
            MotionEvent.ACTION_POINTER_DOWN,
            Triple(0, 10f, 10f),
            Triple(1, 10f, second),
            index = 1,
        )
        touchView(
            row,
            MotionEvent.ACTION_POINTER_UP,
            Triple(0, 10f, 10f),
            Triple(1, 10f, second),
            index = 1,
        )
        idle(16)
        assertEquals(listOf<Any>(ExtraKey.TAB), pressed)
        touchView(row, MotionEvent.ACTION_UP, Triple(0, 10f, 10f))
        assertEquals(listOf<Any>(ExtraKey.TAB, ExtraKey.ESCAPE), pressed)
    }

    @Test
    fun aKeyDraggedOffAnySideOrCancelledPressesNothing() {
        show()
        val (width, height) =
            onMain { key("Terminal key Tab").let { it.width.toFloat() to it.height.toFloat() } }
        for ((x, y) in listOf(-1f to 5f, 5f to -1f, width to 5f, 5f to height)) {
            touchKey("Terminal key Tab", MotionEvent.ACTION_DOWN)
            touchKey("Terminal key Tab", MotionEvent.ACTION_MOVE, 6f, 6f)
            touchKey("Terminal key Tab", MotionEvent.ACTION_MOVE, x, y)
            touchKey("Terminal key Tab", MotionEvent.ACTION_MOVE, 5f, 5f)
            touchKey("Terminal key Tab", MotionEvent.ACTION_UP)
        }
        touchKey("Terminal key Tab", MotionEvent.ACTION_DOWN)
        touchKey("Terminal key Tab", MotionEvent.ACTION_CANCEL)
        idle(KEY_HOLD_MILLIS + 100)
        assertEquals(emptyList<Any>(), pressed)
    }

    @Test
    fun aHeldRepeatingKeyFiresThenEvery50MillisecondsUntilReleased() {
        show()
        touchKey("Terminal key Up", MotionEvent.ACTION_DOWN)
        idle(KEY_HOLD_MILLIS + 3 * KEY_REPEAT_MILLIS + 10)
        touchKey("Terminal key Up", MotionEvent.ACTION_UP)
        idle(KEY_HOLD_MILLIS)
        assertEquals(List(4) { ExtraKey.UP }, pressed)
    }

    @Test
    fun aHeldKeyThatDoesntRepeatFiresOnReleaseUnlessDraggedAwayFirst() {
        show()
        val height = onMain { key("Terminal key Tab").height.toFloat() }
        touchKey("Terminal key Tab", MotionEvent.ACTION_DOWN)
        idle(KEY_HOLD_MILLIS + 100)
        assertEquals(emptyList<Any>(), pressed)
        touchKey("Terminal key Tab", MotionEvent.ACTION_UP)
        assertEquals(listOf<Any>(ExtraKey.TAB), pressed)
        touchKey("Terminal key Tab", MotionEvent.ACTION_DOWN)
        idle(KEY_HOLD_MILLIS + 100)
        touchKey("Terminal key Tab", MotionEvent.ACTION_MOVE, 5f, -2 * height)
        touchKey("Terminal key Tab", MotionEvent.ACTION_UP, 5f, -2 * height)
        idle(KEY_HOLD_MILLIS)
        assertEquals(listOf<Any>(ExtraKey.TAB), pressed)
    }

    @Test
    fun aHeldModifierLocksAndItsReleaseLeavesItLockedUntilATap() {
        show()
        touchKey("Control modifier", MotionEvent.ACTION_DOWN)
        idle(KEY_HOLD_MILLIS + 100)
        touchKey("Control modifier", MotionEvent.ACTION_UP)
        assertEquals(listOf<Any>(TerminalModifier.CTRL to true), pressed)
        assertEquals(
            "Locked",
            onMain { key("Control modifier").createAccessibilityNodeInfo() }.stateDescription,
        )
        touchKey("Control modifier", MotionEvent.ACTION_DOWN)
        touchKey("Control modifier", MotionEvent.ACTION_UP)
        assertEquals(
            listOf<Any>(TerminalModifier.CTRL to true, TerminalModifier.CTRL to false),
            pressed,
        )
        assertEquals(ModifierLatch(), latch)
    }

    @Test
    fun oneRowOfKeysTooManyForTheirWidthTakes44DpKeysThatScrollAndAScrollTakesAKeysTouch() {
        // Fourteen keys can't each have 36 dp of 400 px.
        show(rows = 1)
        onMain {
            assertEquals(px(40), row.height)
            assertEquals(px(44), key("Terminal key Esc").width)
        }
        touchView(row, MotionEvent.ACTION_DOWN, Triple(0, 30f, 10f))
        touchView(row, MotionEvent.ACTION_UP, Triple(0, 30f, 10f))
        assertEquals(listOf<Any>(ExtraKey.ESCAPE), pressed)
        touchView(row, MotionEvent.ACTION_DOWN, Triple(0, 90f, 10f))
        touchView(row, MotionEvent.ACTION_MOVE, Triple(0, 60f, 10f))
        touchView(row, MotionEvent.ACTION_MOVE, Triple(0, 20f, 10f))
        touchView(row, MotionEvent.ACTION_UP, Triple(0, 20f, 10f))
        idle(16)
        assertEquals(listOf<Any>(ExtraKey.ESCAPE), pressed)
        assertTrue(
            onMain {
                ((row.getChildAt(0) as ViewGroup).getChildAt(0) as HorizontalScrollView).scrollX
            } > 0,
        )
    }

    @Test
    fun hidingTheEditKeyRemovesItAndGivesItsWidthToTheRow() {
        show(rows = 2, editKey = false)
        onMain {
            assertEquals(View.GONE, key("Edit extra keys").visibility)
            assertEquals(400 / 7, key("Terminal key Esc").width)
        }
        onMain { row.showInert(ExtraKeyCatalog.resolve(null, emptyList()), 2, editKey = false) }
        idle(16)
        onMain {
            assertEquals(View.GONE, key("Edit extra keys").visibility)
            assertEquals(View.VISIBLE, key("Show keyboard").visibility)
        }
    }

    /** Shows the default keys in [rows] rows on a row 400 px wide, laid out. */
    private fun show(rows: Int = 2, editKey: Boolean = true) {
        onMain {
            row = ExtraKeysRowView(activity.get())
            activity
                .get()
                .setContentView(
                    FrameLayout(activity.get()).apply {
                        addView(
                            row,
                            FrameLayout.LayoutParams(400, ViewGroup.LayoutParams.WRAP_CONTENT),
                        )
                    },
                )
            present(rows, editKey)
        }
        idle(16)
    }

    /**
     * Shows the keys with [latch], pressed and latched as the desktop's focused pane would be.
     * After each press it shows them again, on the main looper's next turn, as the desktop does
     * once the press lays it out.
     */
    private fun present(rows: Int, editKey: Boolean = true) {
        row.show(
            ExtraKeyCatalog.resolve(null, emptyList()),
            rows,
            latch,
            true,
            {
                pressed += it
                row.post { present(rows, editKey) }
            },
            { modifier, lock ->
                pressed += modifier to lock
                latch = latch.toggled(modifier, lock)
                row.post { present(rows, editKey) }
            },
            {},
            {},
            {},
            false,
            editKey,
            {},
        )
    }

    private fun px(dps: Int) = Math.round(dps * activity.get().resources.displayMetrics.density)

    private fun find(v: View, description: String): View? =
        if (v.contentDescription == description) v
        else
            (v as? ViewGroup)?.let { g ->
                (0 until g.childCount).firstNotNullOfOrNull { find(g.getChildAt(it), description) }
            }

    private fun key(description: String): View = find(row, description)!!

    private fun touchKey(description: String, action: Int, x: Float = 5f, y: Float = 5f) =
        touchView(onMain { key(description) }, action, Triple(0, x, y))
}
