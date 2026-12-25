package com.tntmux.feature.desktop

import android.annotation.SuppressLint
import android.content.Context
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.InsetDrawable
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.view.AccessibilityDelegateCompat
import androidx.core.view.ViewCompat
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat
import com.tntmux.core.input.BindingAction
import com.tntmux.core.input.ExtraKey
import com.tntmux.core.input.ExtraKeyGroup
import com.tntmux.core.input.ExtraKeyItem
import com.tntmux.core.input.KEY_HOLD_MILLIS
import com.tntmux.core.input.KEY_REPEAT_MILLIS
import com.tntmux.core.input.LatchState
import com.tntmux.core.input.MacroKey
import com.tntmux.core.input.ModifierLatch
import com.tntmux.core.input.SavedMacro
import com.tntmux.core.input.TerminalModifier
import com.tntmux.core.input.rowsOf
import com.tntmux.core.ui.keyDescription
import com.tntmux.core.ui.keyLabel
import kotlin.math.roundToInt
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * The extra-keys row as Views: rows of keys above the soft keyboard, each 40 dp high, with equal
 * widths across the row or, when that would leave a key under 36 dp, 44 dp keys that scroll, and
 * beside them, when shown, the "…" key that opens the editor and, while the keyboard is hidden, the
 * "⌨" key that opens it. A tap fires on release (a scroll, a cancel, or a finger dragged off
 * cancels it); held, a repeating key fires and then repeats every 50 ms, a modifier locks, and
 * another key fires on release. Keys never take focus. Main thread.
 */
internal class ExtraKeysRowView(
    context: Context,
    private val palette: DesktopPalette = DesktopPalette.of(context),
) : LinearLayout(context) {
    private val density = resources.displayMetrics.density
    private val rowHeight = (KEY_ROW_DP * density).roundToInt()
    private val rows =
        LinearLayout(context).also {
            it.orientation = VERTICAL
            addView(it, LayoutParams(0, LayoutParams.MATCH_PARENT, 1f))
        }
    // The editor's key, 40 dp wide beside every row; it opens the editor on a click or a long
    // click.
    private val edit =
        TextView(context).also {
            it.setText(R.string.desktop_edit_keys_symbol)
            it.gravity = Gravity.CENTER
            it.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            it.setTextColor(palette.onSurface)
            it.isFocusable = false
            it.isSoundEffectsEnabled = false
            // While it isn't enabled, it opens nothing (TalkBack's actions included), as the other
            // keys press nothing.
            it.setOnClickListener { key -> if (key.isEnabled) onEdit() }
            it.setOnLongClickListener { key ->
                if (key.isEnabled) onEdit()
                true
            }
            addView(it, LayoutParams(rowHeight, LayoutParams.MATCH_PARENT))
        }
    // The keyboard's key, 40 dp wide after the editor's while the keyboard is hidden: it asks for
    // the keyboard, as
    // the desktop's "Show keyboard" action does.
    private val keyboard =
        TextView(context).also {
            it.gravity = Gravity.CENTER
            it.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            it.setTextColor(palette.onSurface)
            it.isFocusable = false
            it.isSoundEffectsEnabled = false
            it.setOnClickListener { key -> if (key.isEnabled) onKeyboard() }
            addView(it, LayoutParams(rowHeight, LayoutParams.MATCH_PARENT))
        }
    private var onEdit: () -> Unit = {}
    private var onKeyboard: () -> Unit = {}
    private var shown: Pair<List<ExtraKeyItem>, Int>? = null
    private val caps = ArrayList<KeyCap>()
    // Each key's hold; detaching cancels them.
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var onKey: (ExtraKey) -> Unit = {}
    private var onModifier: (TerminalModifier, Boolean) -> Unit = { _, _ -> }
    private var onAction: (BindingAction) -> Unit = {}
    private var onMacro: (SavedMacro) -> Unit = {}

    init {
        orientation = HORIZONTAL
        setBackgroundColor(palette.surfaceContainerHigh)
        updateLabels()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        updateLabels()
        shown = null
    }

    private fun updateLabels() {
        edit.contentDescription = context.getString(R.string.desktop_edit_extra_keys)
        keyboard.contentDescription = context.getString(R.string.desktop_show_keyboard)
        keyboard.text = resources.keyLabel(BindingAction.KEYBOARD)
        contentDescription = context.getString(R.string.desktop_extra_keys)
    }

    /**
     * Shows [keys] in [rows] with the modifiers' [latch], pressing them through [onKey],
     * [onModifier], [onAction] (a bound action's key) and [onMacro] (a macro's) while [enabled],
     * with [editKey] the "…" key opening the editor through [onEdit], and with [keyboardKey] the
     * "⌨" key asking for the keyboard through [onKeyboard].
     */
    fun show(
        keys: List<ExtraKeyItem>,
        rows: Int,
        latch: ModifierLatch,
        enabled: Boolean,
        onKey: (ExtraKey) -> Unit,
        onModifier: (TerminalModifier, Boolean) -> Unit,
        onAction: (BindingAction) -> Unit,
        onMacro: (SavedMacro) -> Unit,
        onEdit: () -> Unit,
        keyboardKey: Boolean,
        editKey: Boolean = true,
        onKeyboard: () -> Unit,
    ) {
        this.onKey = onKey
        this.onModifier = onModifier
        this.onAction = onAction
        this.onMacro = onMacro
        this.onEdit = onEdit
        this.onKeyboard = onKeyboard
        if (shown != keys to rows) {
            shown = keys to rows
            cancelKeys()
            this.rows.removeAllViews()
            caps.clear()
            for (line in keys.rowsOf(rows)) {
                this.rows.addView(
                    KeyRow(context, line.map { KeyCap(context, it).also(caps::add) }),
                    LayoutParams(LayoutParams.MATCH_PARENT, rowHeight),
                )
            }
        }
        for (cap in caps) cap.state(latch, enabled)
        for (side in listOf(edit, keyboard)) {
            side.isEnabled = enabled
            side.alpha = if (enabled) 1f else DISABLED_ALPHA_FRACTION
        }
        edit.visibility = if (editKey) VISIBLE else GONE
        keyboard.visibility = if (keyboardKey) VISIBLE else GONE
    }

    /**
     * [keys] in [rows] with nothing to press, "⌨" included: the focused tile has no terminal yet,
     * so no keyboard can show for it either.
     */
    fun showInert(keys: List<ExtraKeyItem>, rows: Int, editKey: Boolean) =
        show(
            keys,
            rows,
            ModifierLatch(),
            false,
            onKey,
            onModifier,
            onAction,
            onMacro,
            onEdit,
            true,
            editKey,
            onKeyboard,
        )

    /** The row's height in pixels for [keys] in [rows]. */
    fun heightFor(keys: List<ExtraKeyItem>, rows: Int): Int = keys.rowsOf(rows).size * rowHeight

    /** Ends every key's touch: a held key never repeats into another pane. */
    fun cancelKeys() {
        for (cap in caps) cap.cancel()
    }

    override fun onDetachedFromWindow() {
        cancelKeys()
        super.onDetachedFromWindow()
    }

    /** A row of keys, which scrolls only when the keys don't fit. */
    private inner class KeyRow(context: Context, keys: List<KeyCap>) :
        HorizontalScrollView(context) {
        private val strip = KeyStrip(context, keys)

        init {
            isHorizontalScrollBarEnabled = false
            // A scroll view makes itself focusable; keys and their rows never take focus.
            isFocusable = false
            addView(strip, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.MATCH_PARENT))
        }

        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            strip.measureAcross(MeasureSpec.getSize(widthMeasureSpec) - paddingLeft - paddingRight)
            super.onMeasure(widthMeasureSpec, heightMeasureSpec)
        }

        override fun onInterceptTouchEvent(ev: MotionEvent): Boolean =
            !strip.fits && super.onInterceptTouchEvent(ev)
    }

    /**
     * The keys: equal widths across the room its row gives ([measureAcross]) when each gets at
     * least 36 dp, else 44 dp each.
     */
    private inner class KeyStrip(context: Context, private val keys: List<KeyCap>) :
        ViewGroup(context) {
        private var available = 0
        val fits: Boolean
            get() = keys.size * KEY_MIN_DP * density <= available

        init {
            for (key in keys) addView(key)
        }

        /** Spreads the keys across [width] pixels at each later measure, when they fit. */
        fun measureAcross(width: Int) {
            available = width
        }

        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val width =
                if (fits) available else keys.size * (KEY_SCROLLING_DP * density).roundToInt()
            val height = MeasureSpec.getSize(heightMeasureSpec)
            keys.forEachIndexed { i, key ->
                key.measure(
                    MeasureSpec.makeMeasureSpec(
                        edge(i + 1, width) - edge(i, width),
                        MeasureSpec.EXACTLY,
                    ),
                    MeasureSpec.makeMeasureSpec(height, MeasureSpec.EXACTLY),
                )
            }
            setMeasuredDimension(width, height)
        }

        override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
            keys.forEachIndexed { i, key ->
                key.layout(
                    edge(i, measuredWidth),
                    0,
                    edge(i + 1, measuredWidth),
                    key.measuredHeight,
                )
            }
        }

        private fun edge(i: Int, width: Int) = i * width / keys.size
    }

    /**
     * A key: its label in Material's large label style on its latch's color. A tap presses it, a
     * hold repeats a repeating key or locks a modifier, and a finger dragged off cancels it.
     */
    @SuppressLint("ViewConstructor")
    private inner class KeyCap(context: Context, private val item: ExtraKeyItem) :
        TextView(context) {
        private val modifier = item as? TerminalModifier
        private val fill = GradientDrawable().apply { cornerRadius = 6 * density }
        private var latchState: LatchState? = null
        // What it shows: its latch (a modifier's) and whether it takes presses.
        private var shown: Pair<LatchState?, Boolean>? = null
        private var hold: Job? = null
        // Whether the touch in progress may still fire on release: a cancel, a drag off, a repeat,
        // or a lock ends that.
        private var armed = false

        init {
            text = resources.keyLabel(item)
            gravity = Gravity.CENTER
            maxLines = 1
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            letterSpacing = 0.1f / 14f
            typeface =
                if (item.group == ExtraKeyGroup.SYMBOLS) Typeface.MONOSPACE
                else Typeface.create("sans-serif-medium", Typeface.NORMAL)
            background = InsetDrawable(fill, (2 * density).roundToInt())
            contentDescription = resources.keyDescription(item)
            isFocusable = false
            isSoundEffectsEnabled = false
            // TalkBack's click, and a modifier's long click. Touches go through onTouchEvent.
            setOnClickListener { press() }
            if (modifier != null)
                setOnLongClickListener {
                    lock()
                    true
                }
            ViewCompat.setAccessibilityDelegate(
                this,
                object : AccessibilityDelegateCompat() {
                    override fun onInitializeAccessibilityNodeInfo(
                        host: View,
                        info: AccessibilityNodeInfoCompat,
                    ) {
                        super.onInitializeAccessibilityNodeInfo(host, info)
                        info.className = Button::class.java.name
                        // A modifier locks by long click, and only while it's enabled: a key that
                        // isn't enabled offers no actions.
                        val state = latchState
                        if (state != null && host.isEnabled) {
                            info.addAction(
                                AccessibilityNodeInfoCompat.AccessibilityActionCompat(
                                    AccessibilityNodeInfoCompat.ACTION_LONG_CLICK,
                                    if (state == LatchState.LOCKED)
                                        context.getString(R.string.desktop_unlock)
                                    else context.getString(R.string.desktop_lock),
                                ),
                            )
                        }
                    }
                },
            )
        }

        fun state(latch: ModifierLatch, enabled: Boolean) {
            val state = modifier?.let(latch::state)
            if (shown == state to enabled) return
            shown = state to enabled
            latchState = state
            val (color, content) =
                when (state) {
                    LatchState.NEXT_KEY ->
                        palette.secondaryContainer to palette.onSecondaryContainer
                    LatchState.LOCKED -> palette.primary to palette.onPrimary
                    else -> Color.TRANSPARENT to palette.onSurface
                }
            fill.setColor(color)
            setTextColor(if (enabled) content else (content and 0xFFFFFF) or DISABLED_ALPHA)
            // A modifier's state, which TalkBack announces when it changes.
            if (state != null) {
                isSelected = state != LatchState.OFF
                ViewCompat.setStateDescription(
                    this,
                    when (state) {
                        LatchState.OFF -> context.getString(R.string.desktop_off)
                        LatchState.NEXT_KEY -> context.getString(R.string.desktop_next_key)
                        LatchState.LOCKED -> context.getString(R.string.desktop_locked)
                    },
                )
            }
            if (!enabled) cancel()
            isEnabled = enabled
        }

        private fun press() {
            if (!isEnabled) return
            when (item) {
                is ExtraKey -> onKey(item)
                is TerminalModifier -> onModifier(item, false)
                is BindingAction -> onAction(item)
                is MacroKey -> onMacro(item.macro)
            }
        }

        private fun lock() {
            if (isEnabled) onModifier(modifier!!, true)
        }

        fun cancel() {
            hold?.cancel()
            hold = null
            armed = false
        }

        @SuppressLint("ClickableViewAccessibility")
        override fun onTouchEvent(event: MotionEvent): Boolean {
            if (!isEnabled) return false
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    cancel()
                    armed = true
                    hold = scope.launch { held() }
                }
                // A finger dragged off the key cancels it, as Compose's waitForUpOrCancellation
                // does.
                MotionEvent.ACTION_MOVE ->
                    if (event.x < 0 || event.y < 0 || event.x >= width || event.y >= height)
                        cancel()
                MotionEvent.ACTION_UP -> {
                    val fire = armed
                    cancel()
                    if (fire) performClick()
                }
                MotionEvent.ACTION_CANCEL -> cancel()
            }
            return true
        }

        /**
         * A key held past [KEY_HOLD_MILLIS]: a repeating key fires now and then repeats, a modifier
         * locks.
         */
        private suspend fun held() {
            delay(KEY_HOLD_MILLIS)
            if (item is ExtraKey && item.repeats) {
                armed = false
                while (true) {
                    press()
                    delay(KEY_REPEAT_MILLIS)
                }
            } else if (modifier != null) {
                armed = false
                lock()
            }
        }
    }

    private companion object {
        const val KEY_ROW_DP = 40
        const val KEY_MIN_DP = 36
        // A scrolling row's keys: the minimum and some room.
        const val KEY_SCROLLING_DP = KEY_MIN_DP + 8
        // Material's opacity for content that isn't enabled: 38%.
        const val DISABLED_ALPHA = 0x61 shl 24
        const val DISABLED_ALPHA_FRACTION = .38f
    }
}
