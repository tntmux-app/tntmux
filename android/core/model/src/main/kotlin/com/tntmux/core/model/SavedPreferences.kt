package com.tntmux.core.model

import com.tntmux.core.input.DEFAULT_EXTRA_KEY_ROWS
import com.tntmux.core.input.SavedKeyBinding
import com.tntmux.core.input.SavedMacro
import kotlinx.serialization.Serializable

/** The battery saver's frame rate for terminal output. */
const val OUTPUT_CAP_FPS = 30f

/**
 * Saved output-rate settings, as Settings › Developer tunes them. Reads and writes coerce them into
 * Settings' ranges.
 */
@Serializable
data class SavedFrameRates(
    val enabled: Boolean = true,
    val leftSlopColumns: Int = 3,
    val minVisibleAreaPercent: Int = 20,
    val reducedFps: Int = 10,
) {
    fun coerced() =
        copy(
            leftSlopColumns = leftSlopColumns.coerceIn(0, MAX_SLOP_COLUMNS),
            minVisibleAreaPercent = minVisibleAreaPercent.coerceIn(0, 100),
            reducedFps = reducedFps.coerceIn(1, MAX_REDUCED_FPS),
        )
}

const val MAX_SLOP_COLUMNS = 20
const val MAX_REDUCED_FPS = 30

/**
 * How TNTmux claims tmux's `window-size` for desktop tiles while the app is in the foreground (all
 * modes release window sizing when the app moves to the background).
 */
@Serializable
enum class WindowSizingMode {
    /** Every desktop tile stays pinned to its TNTmux grid while the app is foregrounded. */
    ALWAYS_PINNED,

    /**
     * Pin a tile when focused, fullscreen, explicitly resized, or covering at least
     * [SavedWindowSizing.minViewportAreaPercent]% of the screen; hold the pin while on-screen;
     * release after [SavedWindowSizing.offscreenReleaseSeconds] seconds off-screen.
     */
    ADAPTIVE,

    /** Never resize a window until its tile is focused, fullscreen, or explicitly resized. */
    FOCUS_ONLY,
}

/** Saved multi-client window-sizing settings, as Settings › Tiles tunes them. */
@Serializable
data class SavedWindowSizing(
    val mode: WindowSizingMode = WindowSizingMode.ADAPTIVE,
    val minViewportAreaPercent: Int = DEFAULT_MIN_VIEWPORT_AREA_PERCENT,
    val offscreenReleaseSeconds: Int = DEFAULT_OFFSCREEN_RELEASE_SECONDS,
) {
    fun coerced() =
        copy(
            minViewportAreaPercent =
                minViewportAreaPercent.coerceIn(MIN_VIEWPORT_AREA_PERCENT, 100),
            offscreenReleaseSeconds =
                offscreenReleaseSeconds.coerceIn(0, MAX_OFFSCREEN_RELEASE_SECONDS),
        )
}

const val MIN_VIEWPORT_AREA_PERCENT = 10
const val DEFAULT_MIN_VIEWPORT_AREA_PERCENT = 50
const val DEFAULT_OFFSCREEN_RELEASE_SECONDS = 120
const val MAX_OFFSCREEN_RELEASE_SECONDS = 600

const val PREFERENCES_SCHEMA = 1

/** App-wide input, rendering, and accessibility settings. */
@Serializable
data class SavedPreferences(
    val schema: Int = PREFERENCES_SCHEMA,
    val scaleTilesOnResize: Boolean = false,
    /** Battery saver: terminal output draws at most [OUTPUT_CAP_FPS] while nobody interacts. */
    val limitOutputFrameRate: Boolean = false,
    /**
     * Terminal line text for every accessibility service, not only screen readers (DesktopView
     * decides it).
     */
    val terminalTextForAllAccessibility: Boolean = false,
    /**
     * Ordered extra-key ids; null is the defaults. Ids unknown to this build are skipped and
     * dropped by the next save.
     */
    val extraKeys: List<String>? = null,
    val extraKeyRows: Int = DEFAULT_EXTRA_KEY_ROWS,
    /**
     * The extra-keys row, with a key that opens the keyboard, also while the focused tile's soft
     * keyboard is hidden (on by default: the bottom edge's pull conflicts with Gemini's gesture).
     */
    val keysWithoutKeyboard: Boolean = true,
    val tileFrameRates: SavedFrameRates = SavedFrameRates(),
    /** Developer: mark each shown tile with its frame-rate class, to judge the rule by eye. */
    val showFrameRateClasses: Boolean = false,
    /**
     * Text sizes snap at rest so rows are whole pixels tall (docs/rendering.md, "Row heights";
     * opt-in). Every row then has the same height.
     */
    val wholePixelRows: Boolean = false,
    /** Hardware-keyboard shortcuts for bound actions; none by default. */
    val keyBindings: List<SavedKeyBinding> = emptyList(),
    /**
     * The soft keyboard's swipe typing, autocorrect and suggestions in terminals: the IME composes
     * as in a text field, its text reaching the terminal as it changes. Off by default, a password
     * field's.
     */
    val keyboardSuggestions: Boolean = false,
    /**
     * Program plugins (docs/program-plugins.md, "Detection, overrides, and the title bar"): each
     * pane's program is recognized, and named in its title bar.
     */
    val recognizePrograms: Boolean = true,
    /**
     * The extra-key row's macros, each a key that types its text; only those in [extraKeys] are
     * kept.
     */
    val extraKeyMacros: List<SavedMacro> = emptyList(),
    /**
     * Moving a tile by its title bar snaps softly to nearby tile and viewport edges
     * (docs/behavior/tiles-and-layout.md).
     */
    val snapTilesOnMove: Boolean = true,
    /** Multi-client tmux window-sizing policy for desktop tiles. */
    val windowSizing: SavedWindowSizing = SavedWindowSizing(),
    /**
     * Shows the "…" button on the extra-keys row that opens the extra-keys editor (on by default).
     * When off, edit extra keys from Settings › Keyboard › Extra keys.
     */
    val showExtraKeysEditButton: Boolean = true,
    /**
     * Automatically sends sanitized Tier 1 crash reports to Sentry on the next launch (off by
     * default; requires a build-time Sentry DSN).
     */
    val autoSendCrashReports: Boolean = false,
)
