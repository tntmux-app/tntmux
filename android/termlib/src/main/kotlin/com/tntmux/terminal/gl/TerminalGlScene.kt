package com.tntmux.terminal.gl

import java.util.BitSet
import kotlin.math.floor

/**
 * A terminal on the GL surface (docs/rendering.md, "The GL desktop"), in surface pixels: its grid's
 * top-left corner and [scale] (surface pixels per layout pixel), its [rowHeight] in layout pixels,
 * the rect it may draw in (its pane, already clipped by what contains it), the [layer] it sits in
 * and its default [background] color.
 */
data class TerminalGlPlacement(
    val originX: Float,
    val originY: Float,
    val scale: Float,
    val rowHeight: Float,
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int,
    val layer: Float,
    val background: Int,
) {
    val rect: IntArray
        get() = intArrayOf(left, top, right - left, bottom - top)
}

/**
 * A camera move in progress on a desktop (docs/rendering.md, "The GL desktop"): everything placed
 * draws [scale] times as large about the surface's corner and moved by ([x], [y]) surface pixels,
 * as a graphicsLayer transforms what is already drawn. Nothing is placed or rasterised again, so
 * glyphs keep their rasters, scaled, until the app places the settled camera.
 */
data class TerminalGlPreview(val scale: Float = 1f, val x: Float = 0f, val y: Float = 0f) {
    init {
        require(scale.isFinite() && scale > 0f && x.isFinite() && y.isFinite())
    }

    /**
     * Where a vertical edge [v] desktop pixels across lands, rounded as the shader rounds
     * ([TerminalGlSnap.edge]).
     */
    internal fun edgeX(v: Int): Int =
        if (this == NONE) v else TerminalGlSnap.edge(x, v.toFloat(), scale)

    /** Where a horizontal edge [v] desktop pixels down lands. */
    internal fun edgeY(v: Int): Int =
        if (this == NONE) v else TerminalGlSnap.edge(y, v.toFloat(), scale)

    /** Where (x, y, width, height) [r] lands. */
    internal fun rect(r: IntArray): IntArray {
        if (this == NONE) return r
        val left = edgeX(r[0])
        val top = edgeY(r[1])
        return intArrayOf(left, top, edgeX(r[0] + r[2]) - left, edgeY(r[1] + r[3]) - top)
    }

    /**
     * Where [p] lands: its corner scaled and moved by the move rounded once, as chrome's edges move
     * (so a pan moves text and its frame together), its rect as its edges land.
     */
    internal fun placement(p: TerminalGlPlacement): TerminalGlPlacement =
        if (this == NONE) p
        else
            p.copy(
                originX = p.originX * scale + floor(x + 0.5f),
                originY = p.originY * scale + floor(y + 0.5f),
                scale = p.scale * scale,
                left = edgeX(p.left),
                top = edgeY(p.top),
                right = edgeX(p.right),
                bottom = edgeY(p.bottom),
            )

    internal fun occluder(o: TerminalGlOccluder): TerminalGlOccluder =
        if (this == NONE) o
        else
            TerminalGlOccluder(
                edgeX(o.left),
                edgeY(o.top),
                edgeX(o.right),
                edgeY(o.bottom),
                o.layer,
            )

    companion object {
        /** No camera move: everything where it is placed. */
        val NONE = TerminalGlPreview()
    }
}

/**
 * An opaque chrome fill that hides the terminals of lower layers, such as a tile's surface over the
 * tiles below it, or the keyboard pull's sheet and a fullscreen tile's error line above every tile.
 * The renderer draws those terminals around it, and the chrome fills the hole. Its rect is (left,
 * top, right, bottom) in surface pixels.
 */
data class TerminalGlOccluder(
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int,
    val layer: Float,
) {
    val rect: IntArray
        get() = intArrayOf(left, top, right - left, bottom - top)
}

/** Rect lists as (x, y, width, height) arrays: the regions the GL surface draws in. */
object TerminalGlRegion {
    fun intersect(a: IntArray, b: IntArray): IntArray? {
        val left = maxOf(a[0], b[0])
        val top = maxOf(a[1], b[1])
        val right = minOf(a[0] + a[2], b[0] + b[2])
        val bottom = minOf(a[1] + a[3], b[1] + b[3])
        return if (right > left && bottom > top) intArrayOf(left, top, right - left, bottom - top)
        else null
    }

    /** [region] without [cut]: each rect it crosses splits into up to four. */
    fun subtract(region: List<IntArray>, cut: IntArray): List<IntArray> {
        val out = ArrayList<IntArray>(region.size + 3)
        for (r in region) {
            val inside = intersect(r, cut)
            if (inside == null) {
                out += r
                continue
            }
            val right = r[0] + r[2]
            val bottom = r[1] + r[3]
            val cutRight = inside[0] + inside[2]
            val cutBottom = inside[1] + inside[3]
            if (inside[1] > r[1]) out += intArrayOf(r[0], r[1], r[2], inside[1] - r[1])
            if (cutBottom < bottom) out += intArrayOf(r[0], cutBottom, r[2], bottom - cutBottom)
            if (inside[0] > r[0]) out += intArrayOf(r[0], inside[1], inside[0] - r[0], inside[3])
            if (cutRight < right)
                out += intArrayOf(cutRight, inside[1], right - cutRight, inside[3])
        }
        return out
    }

    /** What of [placement] shows: its rect without any occluder in a higher layer. */
    fun visible(
        placement: TerminalGlPlacement,
        occluders: List<TerminalGlOccluder>,
    ): List<IntArray> {
        var region = listOf(placement.rect).filter { it[2] > 0 && it[3] > 0 }
        for (o in occluders) if (o.layer > placement.layer && region.isNotEmpty())
            region = subtract(region, o.rect)
        return region
    }
}

/**
 * What a GL frame repaints, from what changed since the last one (docs/rendering.md, "Frame
 * scheduling"). A terminal that appeared, went, moved, or changed its rect, layer, or background
 * repaints its old and new rects; otherwise its changed rows repaint as bands, where they show.
 * Occluders that came, went, or moved repaint their old and new rects, so terminals show again
 * where one was and give way where one is.
 */
class TerminalGlScenePlanner {
    private var drawn = emptyMap<Long, TerminalGlPlacement>()
    private var drawnOccluders = emptyList<TerminalGlOccluder>()
    private var drawnPreview = TerminalGlPreview.NONE

    /** Forgets what was drawn: the next frame repaints everything (a new surface). */
    fun clear() {
        drawn = emptyMap()
        drawnOccluders = emptyList()
        drawnPreview = TerminalGlPreview.NONE
    }

    /**
     * Whether this frame's [preview] differs from the last frame's, and it becomes the last: then
     * everything moved, and the frame repaints the whole surface.
     */
    fun previewChanged(preview: TerminalGlPreview): Boolean {
        if (preview == drawnPreview) return false
        drawnPreview = preview
        return true
    }

    /**
     * This frame's damage, and it becomes what was drawn. [changedRows] gives a terminal's changed
     * rows, [rows] its row count and [pad] how far its ink reaches above or below a row, in its
     * layout pixels. Rects are merged ([TerminalGlDamage.merge]).
     */
    fun damage(
        slots: Map<Long, TerminalGlPlacement>,
        occluders: List<TerminalGlOccluder>,
        changedRows: (Long) -> BitSet?,
        rows: (Long) -> Int,
        pad: (Long) -> Float,
    ): List<IntArray> {
        val out = ArrayList<IntArray>()
        for ((id, before) in drawn) if (id !in slots) out += before.rect
        for ((id, now) in slots) {
            val before = drawn[id]
            if (before != now) {
                before?.let { out += it.rect }
                out += now.rect
                continue
            }
            val changed = changedRows(id) ?: continue
            if (changed.isEmpty) continue
            // Rows that change under something covering them (a panel, a higher tile) repaint
            // nothing.
            val visible = TerminalGlRegion.visible(now, occluders)
            if (visible.isEmpty()) continue
            val bands = ArrayList<IntArray>()
            TerminalGlDamage.rowRuns(
                changed,
                rows(id),
                now.rowHeight,
                pad(id),
                now.originY,
                now.scale,
                intArrayOf(now.left, now.top, now.right, now.bottom),
                bands,
            )
            for (band in bands) for (v in visible) TerminalGlRegion.intersect(band, v)?.let {
                out += it
            }
        }
        if (occluders != drawnOccluders) {
            val kept = occluders.toSet()
            val was = drawnOccluders.toSet()
            for (o in drawnOccluders) if (o !in kept) out += o.rect
            for (o in occluders) if (o !in was) out += o.rect
        }
        drawn = slots.toMap()
        drawnOccluders = occluders.toList()
        return TerminalGlDamage.merge(out)
    }
}

/**
 * A step of drawing a GL frame ([TerminalGlFramePlan]), each within its [rect] (x, y, width,
 * height).
 */
internal sealed interface TerminalGlDrawStep {
    val rect: IntArray

    /** Fills [rect] with [color] (ARGB). */
    class Clear(override val rect: IntArray, val color: Int) : TerminalGlDrawStep

    /** Draws chrome instances [start] until [end] ([TerminalGlChromeFrame]), cut to [rect]. */
    class Chrome(override val rect: IntArray, val start: Int, val end: Int) : TerminalGlDrawStep

    /** Draws terminal [slot] (its index among the frame's placements), cut to [rect]. */
    class Terminal(override val rect: IntArray, val slot: Int) : TerminalGlDrawStep
}

/**
 * How a GL frame draws its damage (docs/rendering.md, "Frame scheduling"): each damaged rect
 * cleared to the desktop's [background], then each layer in order, lowest first: its chrome under
 * its terminals, each terminal's visible part on its own background, then its chrome over them. A
 * rect starts at the topmost thing that covers it opaquely (a terminal's visible part, or a layer's
 * opaque chrome under its terminals), since nothing drawn before it would show, and chrome that
 * misses the rect isn't drawn: a changed row draws its terminal and what lies over it. Placements
 * and occluders come as drawn; the chrome is placed, and lands where [preview] puts it.
 */
internal object TerminalGlFramePlan {
    fun steps(
        region: List<IntArray>,
        background: Int,
        chrome: TerminalGlChromeFrame?,
        placements: List<TerminalGlPlacement>,
        occluders: List<TerminalGlOccluder>,
        preview: TerminalGlPreview = TerminalGlPreview.NONE,
    ): List<TerminalGlDrawStep> {
        val visible = placements.map { TerminalGlRegion.visible(it, occluders) }
        val covers = chrome?.underCovers?.map { layer -> layer.map(preview::rect) }
        val underBounds = chrome?.underBounds?.map { it?.let(preview::rect) }
        val overBounds = chrome?.overBounds?.map { it?.let(preview::rect) }
        val layers =
            (placements.map { it.layer } + chrome?.layers?.map { it.layer }.orEmpty())
                .distinct()
                .sorted()
        val chromeOf = layers.map { layer ->
            chrome?.layers?.indexOfFirst { it.layer.compareTo(layer) == 0 } ?: -1
        }
        val out = ArrayList<TerminalGlDrawStep>()
        for (r in region) {
            // The topmost cover: a terminal (from it on), or a layer's under chrome (from that
            // layer on).
            var startLayer = -1
            var startSlot = -1
            search@ for (li in layers.indices.reversed()) {
                for (index in placements.indices.reversed()) {
                    if (
                        placements[index].layer.compareTo(layers[li]) == 0 &&
                            visible[index].any { contains(it, r) }
                    ) {
                        startLayer = li
                        startSlot = index
                        break@search
                    }
                }
                val c = chromeOf[li]
                if (c >= 0 && covers!![c].any { contains(it, r) }) {
                    startLayer = li
                    break@search
                }
            }
            if (startLayer < 0) out += TerminalGlDrawStep.Clear(r, background)
            for (li in maxOf(startLayer, 0) until layers.size) {
                val layer = layers[li]
                val c = chromeOf[li]
                val fromSlot = if (li == startLayer) startSlot else -1
                if (fromSlot < 0 && c >= 0)
                    chromeStep(
                        out,
                        r,
                        chrome!!.underStart[c],
                        chrome.overStart[c],
                        underBounds!![c],
                    )
                for ((index, placement) in placements.withIndex()) {
                    if (placement.layer.compareTo(layer) != 0 || index < fromSlot) continue
                    for (v in visible[index]) {
                        val s = TerminalGlRegion.intersect(r, v) ?: continue
                        out += TerminalGlDrawStep.Clear(s, placement.background or OPAQUE)
                        out += TerminalGlDrawStep.Terminal(s, index)
                    }
                }
                if (c >= 0)
                    chromeStep(out, r, chrome!!.overStart[c], chrome.overEnd[c], overBounds!![c])
            }
        }
        return out
    }

    private fun chromeStep(
        out: MutableList<TerminalGlDrawStep>,
        r: IntArray,
        start: Int,
        end: Int,
        bounds: IntArray?,
    ) {
        if (end > start && bounds != null && TerminalGlRegion.intersect(r, bounds) != null)
            out += TerminalGlDrawStep.Chrome(r, start, end)
    }

    /** Whether (x, y, width, height) [outer] holds [inner] whole. */
    private fun contains(outer: IntArray, inner: IntArray) =
        outer[0] <= inner[0] &&
            outer[1] <= inner[1] &&
            outer[0] + outer[2] >= inner[0] + inner[2] &&
            outer[1] + outer[3] >= inner[1] + inner[3]

    // A terminal's background clears opaque, whatever its alpha.
    private const val OPAQUE = 0xFF shl 24
}
