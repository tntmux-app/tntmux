package com.tntmux.feature.desktop

/** Opaque rectangles in back-to-front order; a one-pixel exposed strip still counts. */
internal fun exposedTileIndices(rectangles: List<PixelRect>, width: Int, height: Int): Set<Int> {
    val covers = mutableListOf<PixelRect>()
    val exposed = mutableSetOf<Int>()
    rectangles.indices.reversed().forEach { index ->
        val clipped = intersect(rectangles[index], PixelRect(0, 0, width, height)) ?: return@forEach
        var pieces = listOf(clipped)
        for (cover in covers) pieces = pieces.flatMap { subtract(it, cover) }
        if (pieces.isNotEmpty()) exposed += index
        covers += clipped
    }
    return exposed
}

/** Of the [exposed] tiles, those partly covered by the tiles above them or partly off-screen. */
internal fun partiallyExposedTileIndices(
    rectangles: List<PixelRect>,
    width: Int,
    height: Int,
    exposed: Set<Int>,
): Set<Int> {
    val viewport = PixelRect(0, 0, width, height)
    return exposed.filterTo(mutableSetOf()) { index ->
        val rect = rectangles[index]
        var pieces = listOfNotNull(intersect(rect, viewport))
        for (above in rectangles.drop(index + 1)) {
            intersect(above, viewport)?.let { cover ->
                pieces = pieces.flatMap { subtract(it, cover) }
            }
        }
        pieces.sumOf { it.width.toLong() * it.height } < rect.width.toLong() * rect.height
    }
}

internal fun intersect(a: PixelRect, b: PixelRect): PixelRect? {
    val left = maxOf(a.left, b.left)
    val top = maxOf(a.top, b.top)
    val right = minOf(a.left + a.width, b.left + b.width)
    val bottom = minOf(a.top + a.height, b.top + b.height)
    return if (right > left && bottom > top) PixelRect(left, top, right - left, bottom - top)
    else null
}

private fun subtract(rect: PixelRect, cover: PixelRect): List<PixelRect> {
    val overlap = intersect(rect, cover) ?: return listOf(rect)
    return buildList {
        if (overlap.top > rect.top)
            add(PixelRect(rect.left, rect.top, rect.width, overlap.top - rect.top))
        val bottom = overlap.top + overlap.height
        if (bottom < rect.top + rect.height)
            add(PixelRect(rect.left, bottom, rect.width, rect.top + rect.height - bottom))
        if (overlap.left > rect.left)
            add(PixelRect(rect.left, overlap.top, overlap.left - rect.left, overlap.height))
        val right = overlap.left + overlap.width
        if (right < rect.left + rect.width)
            add(PixelRect(right, overlap.top, rect.left + rect.width - right, overlap.height))
    }
}
