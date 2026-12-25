package com.tntmux.feature.desktop

import com.tntmux.core.model.SavedHost
import com.tntmux.core.model.SavedTile
import com.tntmux.core.model.SessionBarColor
import com.tntmux.core.model.barHex
import com.tntmux.core.ui.AWAY_TINT
import com.tntmux.core.ui.BAR_BLACK
import com.tntmux.core.ui.BAR_OPAQUE
import com.tntmux.core.ui.BAR_WHITE
import com.tntmux.core.ui.barArgb
import com.tntmux.core.ui.barText
import com.tntmux.core.ui.mixBarColors
import com.tntmux.core.workspace.colorOf
import kotlin.math.roundToInt

/**
 * Title bar colors: a tile, its tmux session or its connection can choose its title bar color, the
 * most specific winning. With none, a bar takes the theme's colors. A colored bar shows its color
 * in full while its tile is focused, and muted otherwise. Its text is black or white, whichever
 * reads better, and the chip behind the title is tinted away from that text. Every color then keeps
 * the title and its host at 4.5:1 or better, in both themes, so a custom color is drawn as typed.
 */
internal data class BarColors(val background: Int, val foreground: Int, val chip: Int)

/**
 * A tile's title bar color: its own, else its session's ([session], the name its title shows), else
 * its host's in [hosts], the live catalog (never the tile's stripped copy); null for the theme's,
 * also while the catalog is unknown.
 */
internal fun tileBarColor(
    tile: SavedTile,
    session: String,
    sessions: List<SessionBarColor>,
    hosts: Map<String, SavedHost>?,
): Int? =
    (tile.barColor ?: sessions.colorOf(tile.hostId, session) ?: hosts?.get(tile.hostId)?.barColor)
        ?.let(::barHex)
        ?.let(::barArgb)

/**
 * A bar's colors. With no [color], the theme's: the focused bar in
 * [DesktopPalette.primaryContainer], the others in [DesktopPalette.surfaceContainerHigh], the chip
 * tinted toward the text. With one, the focused bar takes it in full and the others [MUTED_SHARE]
 * of it over the theme's unfocused bar; the text is black or white, whichever reads better, and the
 * chip is tinted away from it: toward the text, it would cut a light bar's contrast below 4.5:1.
 */
internal fun barColors(color: Int?, focused: Boolean, palette: DesktopPalette): BarColors {
    if (color == null) {
        val foreground = if (focused) palette.onPrimaryContainer else palette.onSurfaceVariant
        return BarColors(
            if (focused) palette.primaryContainer else palette.surfaceContainerHigh,
            foreground,
            barWithAlpha(foreground, DesktopChromePainter.CHIP_ALPHA),
        )
    }
    val background =
        if (focused) BAR_OPAQUE or color
        else mixBarColors(color, palette.surfaceContainerHigh, MUTED_SHARE)
    val text = barText(background)
    return BarColors(
        background,
        text,
        barWithAlpha(if (text == BAR_BLACK) BAR_WHITE else BAR_BLACK, AWAY_TINT),
    )
}

private fun barWithAlpha(color: Int, alpha: Float): Int =
    ((alpha * 255).roundToInt() shl 24) or (color and 0xFFFFFF)

/** An unfocused colored bar keeps this share of its color, over the theme's unfocused bar. */
private const val MUTED_SHARE = .45f
