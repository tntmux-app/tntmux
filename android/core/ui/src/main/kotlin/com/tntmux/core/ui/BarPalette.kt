package com.tntmux.core.ui

import android.content.res.Resources
import com.tntmux.core.model.barHex
import kotlin.math.pow
import kotlin.math.roundToInt

/** A named color of the title bar palette, as `#RRGGBB`. */
data class BarSwatch(val name: Int, val hex: String)

/** The palette: the app icon's three bars first (docs/brand/README.md), then five more. */
val BAR_PALETTE =
    listOf(
        BarSwatch(R.string.color_blue, "#5D86CF"),
        BarSwatch(R.string.color_teal, "#1E9E8A"),
        BarSwatch(R.string.color_coral, "#EF5A3A"),
        BarSwatch(R.string.color_amber, "#E3A52B"),
        BarSwatch(R.string.color_green, "#5BA35B"),
        BarSwatch(R.string.color_purple, "#9A6FD0"),
        BarSwatch(R.string.color_pink, "#D9649A"),
        BarSwatch(R.string.color_slate, "#9A9EB5"),
    )

/** [hex], a color as [barHex] gives it, as an opaque ARGB color. */
fun barArgb(hex: String): Int = BAR_OPAQUE or hex.substring(1).toInt(16)

/**
 * How [color], as typed, reads: `None` when blank, `Not a color` when invalid, else its swatch's
 * name or its `#RRGGBB`.
 */
fun Resources.barColorName(color: String): String =
    if (color.isBlank()) getString(R.string.none)
    else
        barHex(color)?.let { hex ->
            BAR_PALETTE.firstOrNull { it.hex == hex }?.let { getString(it.name) } ?: hex
        } ?: getString(R.string.invalid_color)

/**
 * The text on a bar in [background]: black or white, whichever is more readable for the title and
 * its host.
 */
fun barText(background: Int): Int =
    if (
        barTextContrast(BAR_OPAQUE or background, BAR_BLACK) >=
            barTextContrast(BAR_OPAQUE or background, BAR_WHITE)
    )
        BAR_BLACK
    else BAR_WHITE

/**
 * The lesser contrast of a title in [text] and its host (at [BAR_HOST_ALPHA]) on a bar in
 * [background], over the chip tinted away from [text]: what decides a colored bar's text.
 */
private fun barTextContrast(background: Int, text: Int): Double {
    val chip = over(if (text == BAR_BLACK) BAR_WHITE else BAR_BLACK, AWAY_TINT, background)
    return minOf(contrast(text, chip), contrast(over(text, BAR_HOST_ALPHA, chip), chip))
}

/** WCAG's contrast ratio of two opaque colors. */
private fun contrast(a: Int, b: Int): Double {
    val la = luminance(a)
    val lb = luminance(b)
    return (maxOf(la, lb) + .05) / (minOf(la, lb) + .05)
}

/** WCAG's relative luminance of an opaque color. */
private fun luminance(color: Int): Double {
    fun channel(shift: Int): Double {
        val c = (color shr shift and 0xFF) / 255.0
        return if (c <= .03928) c / 12.92 else ((c + .055) / 1.055).pow(2.4)
    }
    return .2126 * channel(16) + .7152 * channel(8) + .0722 * channel(0)
}

/** [color] at [alpha] over the opaque [under], as the GL surface blends it. */
private fun over(color: Int, alpha: Float, under: Int): Int = mixBarColors(color, under, alpha)

/** [share] of [a] and the rest of [b], channel by channel: opaque. */
fun mixBarColors(a: Int, b: Int, share: Float): Int {
    fun channel(shift: Int) =
        ((a shr shift and 0xFF) * share + (b shr shift and 0xFF) * (1 - share)).roundToInt() shl
            shift
    return BAR_OPAQUE or channel(16) or channel(8) or channel(0)
}

/** A colored bar's chip: the opposite of its text, at this alpha. */
const val AWAY_TINT = .2f
const val BAR_OPAQUE = 0xFF000000.toInt()
const val BAR_BLACK = BAR_OPAQUE
const val BAR_WHITE = -1

/** Host-label opacity shared by rendering and swatch contrast calculations. */
const val BAR_HOST_ALPHA = .84f
