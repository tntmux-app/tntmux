package com.tntmux.terminal.gl

import android.graphics.Bitmap
import android.graphics.Canvas

/**
 * What a [TerminalGlDesktopView] draws besides its terminals (docs/rendering.md, "The GL desktop"):
 * [background] under everything, then each layer in order, lowest first. A layer's
 * [TerminalGlChromeLayer.under] items draw before its terminals and its
 * [TerminalGlChromeLayer.over] items after them. Everything is in the desktop's pixels, and an
 * opaque fill hides the terminals of every lower layer behind it.
 */
class TerminalGlChrome(val background: Int, val layers: List<TerminalGlChromeLayer>) {
    companion object {
        val EMPTY = TerminalGlChrome(0xFF000000.toInt(), emptyList())
    }
}

/**
 * A layer's chrome, drawn in list order: [under] its terminals (the terminals placed in [layer])
 * and [over] them.
 */
class TerminalGlChromeLayer(
    val layer: Float,
    val under: List<TerminalGlChromeItem>,
    val over: List<TerminalGlChromeItem> = emptyList(),
)

/** Something chrome draws, over (left, top, right, bottom) in the desktop's pixels. */
sealed interface TerminalGlChromeItem {
    val left: Int
    val top: Int
    val right: Int
    val bottom: Int
}

/** A rect of [color] (ARGB, not premultiplied). */
data class TerminalGlFill(
    override val left: Int,
    override val top: Int,
    override val right: Int,
    override val bottom: Int,
    val color: Int,
) : TerminalGlChromeItem

/** [image] with its top-left corner at ([left], [top]), pixel for pixel. */
data class TerminalGlPicture(
    override val left: Int,
    override val top: Int,
    val image: TerminalGlImage,
) : TerminalGlChromeItem {
    override val right: Int
        get() = left + image.width

    override val bottom: Int
        get() = top + image.height
}

/**
 * Pixels chrome draws in its own colors: text, icons. Images are told apart by [key] alone, so one
 * key must always mean the same pixels.
 */
class TerminalGlImage
internal constructor(val key: Any, val width: Int, val height: Int, internal val pixels: IntArray) {
    override fun equals(other: Any?): Boolean =
        other is TerminalGlImage &&
            other.key == key &&
            other.width == width &&
            other.height == height

    override fun hashCode(): Int = key.hashCode()

    companion object {
        /**
         * [width] by [height] pixels as [draw] paints them on a transparent canvas; null when
         * empty.
         */
        fun draw(key: Any, width: Int, height: Int, draw: (Canvas) -> Unit): TerminalGlImage? {
            if (width <= 0 || height <= 0) return null
            val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            try {
                draw(Canvas(bitmap))
                val pixels = IntArray(width * height)
                bitmap.getPixels(pixels, 0, width, 0, 0, width, height)
                // getPixels unpremultiplies; the GPU blends premultiplied color.
                for (i in pixels.indices) {
                    val p = pixels[i]
                    val alpha = p ushr 24
                    pixels[i] =
                        (alpha shl 24) or
                            (premultiply((p ushr 16) and 0xFF, alpha) shl 16) or
                            (premultiply((p ushr 8) and 0xFF, alpha) shl 8) or
                            premultiply(p and 0xFF, alpha)
                }
                return TerminalGlImage(key, width, height, pixels)
            } finally {
                bitmap.recycle()
            }
        }
    }
}

/**
 * Chrome's images packed in a texture [width] by [height], on shelves a texel apart, with an opaque
 * white texel at (0, 0) that fills sample. Images a frame no longer shows stay until the texture
 * fills; then it clears ([generation]) and holds only that frame's images, and an image that still
 * can't fit is left out. GL thread.
 */
internal class TerminalGlImageAtlas(private val width: Int, private val height: Int) {
    class Upload(val x: Int, val y: Int, val width: Int, val height: Int, val pixels: IntArray)

    var generation = 0
        private set

    val pending = ArrayList<Upload>()

    private val placed = HashMap<TerminalGlImage, IntArray>()
    private var shelfX = 0
    private var shelfY = 0
    private var shelfHeight = 0

    init {
        reset()
    }

    /**
     * Where each of [images] sits, (u, v), every one placed; an image with no room, even in a
     * cleared texture, is missing from the result.
     */
    fun place(images: Set<TerminalGlImage>): Map<TerminalGlImage, IntArray> {
        var out = tryPlace(images)
        // Room for this frame's images alone, when one that could fit doesn't.
        if (images.any { it !in out && fitsEmpty(it) }) {
            reset()
            out = tryPlace(images)
        }
        return out
    }

    private fun tryPlace(images: Set<TerminalGlImage>): Map<TerminalGlImage, IntArray> {
        val out = HashMap<TerminalGlImage, IntArray>()
        for (image in images) (placed[image] ?: add(image))?.let { out[image] = it }
        return out
    }

    /** Drops every image, as when the surface goes with its texture. */
    fun reset() {
        placed.clear()
        pending.clear()
        generation++
        shelfX = WHITE + GUTTER
        shelfY = 0
        shelfHeight = WHITE + GUTTER
        pending += Upload(0, 0, WHITE, WHITE, IntArray(WHITE * WHITE) { -1 })
    }

    private fun add(image: TerminalGlImage): IntArray? {
        if (!fits(image)) return null
        if (shelfX + image.width + GUTTER > width) {
            shelfX = 0
            shelfY += shelfHeight
            shelfHeight = 0
        }
        val at = intArrayOf(shelfX, shelfY)
        pending += Upload(shelfX, shelfY, image.width, image.height, image.pixels)
        placed[image] = at
        shelfX += image.width + GUTTER
        shelfHeight = maxOf(shelfHeight, image.height + GUTTER)
        return at
    }

    /** Whether [image] fits a cleared texture: beside the white texel, or below it. */
    private fun fitsEmpty(image: TerminalGlImage): Boolean =
        (image.width + GUTTER <= width - (WHITE + GUTTER) && image.height + GUTTER <= height) ||
            (image.width + GUTTER <= width && image.height + GUTTER <= height - (WHITE + GUTTER))

    private fun fits(image: TerminalGlImage): Boolean {
        if (image.width + GUTTER > width) return false
        val y = if (shelfX + image.width + GUTTER > width) shelfY + shelfHeight else shelfY
        return y + image.height + GUTTER <= height
    }

    companion object {
        /** The opaque white texels fills sample. */
        const val WHITE = 1
        private const val GUTTER = 1
    }
}

/**
 * A frame's chrome for the GPU (GL thread): each layer's items as instances
 * ([TerminalGlTile.FLOATS] floats each, as the shader reads them, row 0 of a terminal at the
 * desktop's corner), the layer's under items first, and the opaque fills as occluders of lower
 * layers' terminals.
 */
internal class TerminalGlChromeFrame(chrome: TerminalGlChrome, atlas: TerminalGlImageAtlas) {
    /** The chrome's layers in order, those sharing a layer drawn as one, in list order. */
    val layers: List<TerminalGlChromeLayer> =
        chrome.layers
            .groupBy { it.layer }
            .toSortedMap()
            .map { (layer, same) ->
                same.singleOrNull()
                    ?: TerminalGlChromeLayer(
                        layer,
                        same.flatMap { it.under },
                        same.flatMap { it.over },
                    )
            }
    val instances: FloatArray
    /**
     * Where each layer's under items start among [instances], and where its over items start and
     * end.
     */
    val underStart = IntArray(layers.size)
    val overStart = IntArray(layers.size)
    val overEnd = IntArray(layers.size)
    /** Each layer's under and over items' bounds (x, y, width, height), null with none. */
    val underBounds = arrayOfNulls<IntArray>(layers.size)
    val overBounds = arrayOfNulls<IntArray>(layers.size)
    /** Each layer's opaque under fills (x, y, width, height): what its under items cover whole. */
    val underCovers: List<List<IntArray>>
    val occluders: List<TerminalGlOccluder>

    init {
        val images = LinkedHashSet<TerminalGlImage>()
        for (layer in layers) for (item in layer.under + layer.over) if (item is TerminalGlPicture)
            images += item.image
        val at = atlas.place(images)
        val out = ArrayList<FloatArray>()
        val occluding = ArrayList<TerminalGlOccluder>()
        val covers = ArrayList<List<IntArray>>()
        var count = 0
        for ((index, layer) in layers.withIndex()) {
            underStart[index] = count
            for (item in layer.under) if (instance(item, at)?.let(out::add) != null) count++
            overStart[index] = count
            for (item in layer.over) if (instance(item, at)?.let(out::add) != null) count++
            overEnd[index] = count
            underBounds[index] = bounds(out.subList(underStart[index], overStart[index]))
            overBounds[index] = bounds(out.subList(overStart[index], overEnd[index]))
            for (item in layer.under + layer.over) {
                if (item.opaque())
                    occluding +=
                        TerminalGlOccluder(
                            item.left,
                            item.top,
                            item.right,
                            item.bottom,
                            layer.layer,
                        )
            }
            covers +=
                layer.under
                    .filter { it.opaque() }
                    .map { intArrayOf(it.left, it.top, it.right - it.left, it.bottom - it.top) }
        }
        underCovers = covers
        instances = FloatArray(count * TerminalGlTile.FLOATS)
        for ((i, instance) in out.withIndex()) instance.copyInto(
            instances,
            i * TerminalGlTile.FLOATS,
        )
        // One inside another at least as high hides nothing more, but would cut the terminals under
        // it into more rects.
        val distinct = occluding.distinct()
        occluders = distinct.filter { o ->
            distinct.none { p ->
                p != o &&
                    p.layer >= o.layer &&
                    p.left <= o.left &&
                    p.top <= o.top &&
                    p.right >= o.right &&
                    p.bottom >= o.bottom
            }
        }
    }

    private fun TerminalGlChromeItem.opaque() =
        this is TerminalGlFill && color ushr 24 == 0xFF && right > left && bottom > top

    private fun bounds(instances: List<FloatArray>): IntArray? {
        if (instances.isEmpty()) return null
        val left = instances.minOf { it[0] }.toInt()
        val top = instances.minOf { it[1] }.toInt()
        return intArrayOf(
            left,
            top,
            instances.maxOf { it[0] + it[2] }.toInt() - left,
            instances.maxOf { it[1] + it[3] }.toInt() - top,
        )
    }

    private fun instance(
        item: TerminalGlChromeItem,
        at: Map<TerminalGlImage, IntArray>,
    ): FloatArray? {
        val width = item.right - item.left
        val height = item.bottom - item.top
        if (width <= 0 || height <= 0 || (item is TerminalGlFill && item.color ushr 24 == 0))
            return null
        val out = FloatArray(TerminalGlTile.FLOATS)
        out[0] = item.left.toFloat()
        out[1] = item.top.toFloat()
        out[2] = width.toFloat()
        out[3] = height.toFloat()
        when (item) {
            is TerminalGlFill -> {
                // The white texel, tinted.
                out[6] = TerminalGlImageAtlas.WHITE.toFloat()
                out[7] = TerminalGlImageAtlas.WHITE.toFloat()
                val alpha = (item.color ushr 24) / 255f
                out[8] = ((item.color ushr 16) and 0xFF) / 255f * alpha
                out[9] = ((item.color ushr 8) and 0xFF) / 255f * alpha
                out[10] = (item.color and 0xFF) / 255f * alpha
                out[11] = alpha
            }
            is TerminalGlPicture -> {
                val (u, v) = at[item.image] ?: return null
                out[4] = u.toFloat()
                out[5] = v.toFloat()
                out[6] = (u + item.image.width).toFloat()
                out[7] = (v + item.image.height).toFloat()
                // Its own colors.
                out[11] = -1f
            }
        }
        return out
    }

    companion object {
        /**
         * What changed between [before] and [after] chrome: the rects of items that came, went or
         * moved; null when everything did (no chrome before, or a new background).
         */
        fun damage(before: TerminalGlChrome?, after: TerminalGlChrome): List<IntArray>? {
            if (before == null || before.background != after.background) return null
            val was = items(before)
            val now = items(after)
            val out = ArrayList<IntArray>()
            for (layer in was.keys + now.keys) {
                val a = was[layer].orEmpty()
                val b = now[layer].orEmpty()
                if (a == b) continue
                val aSet = a.toSet()
                val bSet = b.toSet()
                // Items that change order (or move between under and over) draw over others
                // differently.
                val reordered = a.filter { it in bSet } != b.filter { it in aSet }
                for (item in a) if (item is TerminalGlChromeItem && (reordered || item !in bSet))
                    out += rect(item)
                for (item in b) if (item is TerminalGlChromeItem && (reordered || item !in aSet))
                    out += rect(item)
            }
            return out
        }

        // Each layer's items in drawing order: under, a marker, then over.
        private fun items(chrome: TerminalGlChrome): Map<Float, List<Any>> =
            chrome.layers
                .groupBy { it.layer }
                .mapValues { (_, same) ->
                    same.flatMap { it.under } + OVER + same.flatMap { it.over }
                }

        private fun rect(item: TerminalGlChromeItem) =
            intArrayOf(item.left, item.top, item.right - item.left, item.bottom - item.top)

        private val OVER = Any()
    }
}

private fun premultiply(channel: Int, alpha: Int): Int = (channel * alpha + 127) / 255
