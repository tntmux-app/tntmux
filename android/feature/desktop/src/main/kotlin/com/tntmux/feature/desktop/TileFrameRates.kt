package com.tntmux.feature.desktop

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.tntmux.core.model.SavedFrameRates
import com.tntmux.core.model.SavedPreferences
import com.tntmux.core.workspace.TerminalController
import com.tntmux.core.workspace.run

internal fun SavedFrameRates.policy() =
    coerced().run {
        TileFrameRates(enabled, leftSlopColumns, minVisibleAreaPercent / 100f, reducedFps)
    }

/**
 * Output frame rates by what is watched (docs/rendering.md, "Frame rates by what is watched"). A
 * focused tile draws its output at the full rate, and so does a watched one: a tile whose left edge
 * is in view or at most [leftSlopColumns] columns off it, with at least [minVisibleArea] of its
 * area showing. Other visible tiles publish output at [reducedFps], on the beat they share with
 * other slowed terminals. Hidden tiles draw nothing anyway. The class is pure, with no UI
 * dependencies.
 */
internal data class TileFrameRates(
    private val enabled: Boolean = true,
    private val leftSlopColumns: Int = 3,
    private val minVisibleArea: Float = 0.2f,
    val reducedFps: Int = 10,
) {
    init {
        require(leftSlopColumns >= 0 && minVisibleArea in 0f..1f && reducedFps > 0) {
            "Invalid tile frame rates"
        }
    }

    /** [rect]'s class on a [width]×[height] desktop whose columns are [cellWidth] pixels wide. */
    fun classify(
        rect: PixelRect,
        cellWidth: Float,
        width: Int,
        height: Int,
        focused: Boolean,
    ): TileRateClass {
        val shownWidth = minOf(rect.left + rect.width, width) - maxOf(rect.left, 0)
        val shownHeight = minOf(rect.top + rect.height, height) - maxOf(rect.top, 0)
        if (shownWidth <= 0 || shownHeight <= 0) return TileRateClass.HIDDEN
        if (!enabled || focused) return TileRateClass.FULL
        val leftInView = rect.left >= -leftSlopColumns * cellWidth
        val shown =
            shownWidth.toLong() * shownHeight >= minVisibleArea * rect.width.toLong() * rect.height
        return if (leftInView && shown) TileRateClass.FULL else TileRateClass.REDUCED
    }
}

internal enum class TileRateClass {
    FULL,
    REDUCED,
    HIDDEN,
}

/**
 * The saved policy's runtime switch: `dumpsys activity service …WorkspaceService --tile-rates
 * on|off` turns it off for A/B runs within one build, whatever Settings say; on by default. The
 * app's graph holds one, which its desktop and its service share. Main thread only.
 */
class TileRates {
    /** Whether the switch allows the saved rule to apply. */
    internal var enabled by mutableStateOf(true)
        private set

    /** [saved] as it applies now. */
    internal fun policy(saved: SavedFrameRates): TileFrameRates =
        saved.policy().let { if (enabled) it else it.copy(enabled = false) }

    /**
     * The reply to a tile-rates dump command, or null when [args] are not one: the rule as it now
     * applies, with the [saved] workspace's Settings (null before it loads).
     */
    fun command(args: List<String>, saved: () -> SavedPreferences?): String? {
        if (args.firstOrNull() != "--tile-rates") return null
        when (args.getOrNull(1)) {
            "on" -> enabled = true
            "off" -> enabled = false
            else -> return "tile rates: pass on or off\n"
        }
        if (!enabled) return "tile rates off\n"
        val rates =
            saved()?.run { tileFrameRates.coerced() }
                ?: return "tile rates on, Settings not loaded\n"
        if (!rates.enabled) return "tile rates off in Settings\n"
        return "tile rates on: left edge ${rates.leftSlopColumns} columns, ${rates.minVisibleAreaPercent}% shown, " +
            "${rates.reducedFps} fps\n"
    }
}

/** A tile to class: its controller, on-screen rect, column width, and focus. */
internal class RatedTile(
    val controller: TerminalController?,
    val rect: PixelRect,
    val cellWidth: Float,
    val focused: Boolean,
)

/**
 * Applies [TileFrameRates] to the desktop's tiles: after composition, and at most every
 * [THROTTLE_MS] while a gesture moves the camera, comparing event times rather than scheduling
 * anything. A tile's rate is written only when its class changes (the controller ignores an
 * unchanged one), and a hidden tile keeps its rate until shown.
 */
internal class FrameRateClassifier {
    private var classifiedAt = Long.MIN_VALUE

    fun apply(tiles: List<RatedTile>, width: Int, height: Int, policy: TileFrameRates) {
        for (tile in tiles) {
            when (policy.classify(tile.rect, tile.cellWidth, width, height, tile.focused)) {
                TileRateClass.FULL -> tile.controller?.setOutputRate(null)
                TileRateClass.REDUCED -> tile.controller?.setOutputRate(policy.reducedFps)
                TileRateClass.HIDDEN -> Unit
            }
        }
    }

    /**
     * [apply] unless a gesture classed the tiles less than [THROTTLE_MS] before [nowMs]; false when
     * skipped, so the caller can class them once the camera rests.
     */
    fun throttled(
        nowMs: Long,
        tiles: () -> List<RatedTile>,
        width: Int,
        height: Int,
        policy: TileFrameRates,
    ): Boolean {
        if (classifiedAt != Long.MIN_VALUE && nowMs - classifiedAt < THROTTLE_MS) return false
        classifiedAt = nowMs
        apply(tiles(), width, height, policy)
        return true
    }

    companion object {
        const val THROTTLE_MS = 200L
    }
}
