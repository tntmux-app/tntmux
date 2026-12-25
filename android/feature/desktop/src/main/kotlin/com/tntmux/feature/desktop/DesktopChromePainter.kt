package com.tntmux.feature.desktop

import android.content.Context
import android.content.res.Resources
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.text.Layout
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.StaticLayout
import android.text.TextPaint
import android.text.TextUtils
import android.text.style.ForegroundColorSpan
import android.util.TypedValue
import androidx.compose.material3.ColorScheme
import androidx.compose.ui.graphics.toArgb
import com.tntmux.core.ui.APP_DARK_COLORS
import com.tntmux.core.ui.APP_LIGHT_COLORS
import com.tntmux.core.ui.isNight
import com.tntmux.core.ui.signInMessage
import com.tntmux.terminal.gl.TerminalGlChromeItem
import com.tntmux.terminal.gl.TerminalGlFill
import com.tntmux.terminal.gl.TerminalGlImage
import com.tntmux.terminal.gl.TerminalGlPicture
import kotlin.math.ceil
import kotlin.math.roundToInt

/**
 * The desktop's colors that don't follow the theme: the desktop's background, the terminals' black,
 * and the marks drawn over the terminals.
 */
internal object DesktopColors {
    const val BACKGROUND = 0xFF191919.toInt()
    const val GRAY = 0xFF888888.toInt()
    const val LIGHT_GRAY = 0xFFCCCCCC.toInt()
    const val WHITE = -1
    const val BLACK = 0xFF000000.toInt()
    /** Frame-rate class outlines: green for a tile at the full rate, and amber for a slowed one. */
    const val RATE_FULL = 0xFF4CAF50.toInt()
    const val RATE_REDUCED = 0xFFFFB300.toInt()
    /**
     * Pane edit colors. An available divider is cyan, or yellow while it's selected. A picked
     * source pane's outline is cyan, and a picked destination pane's outline is yellow.
     */
    const val CYAN = 0xFF00FFFF.toInt()
    const val YELLOW = 0xFFFFFF00.toInt()
    /** The reconnect overlay's scrim: black at 72%. */
    const val SCRIM = 0xB8000000.toInt()

    /** The outline of each pane's grid: green at 60%. */
    const val PANE_OUTLINE = 0x994CAF50.toInt()
}

/**
 * The colors of the desktop's chrome: its tiles, title bars, bodies, notices, and extra-keys row.
 * They come from the Material 3 light or dark scheme that [AppTheme] gives the menus, so the chrome
 * is dark while the system is. The palette reads the scheme directly, outside composition. A theme
 * change recreates the activity, so a view reads its palette once.
 */
internal class DesktopPalette private constructor(scheme: ColorScheme) {
    val surface = scheme.surface.toArgb()
    val onSurface = scheme.onSurface.toArgb()
    val onSurfaceVariant = scheme.onSurfaceVariant.toArgb()
    val surfaceContainerHigh = scheme.surfaceContainerHigh.toArgb()
    val primary = scheme.primary.toArgb()
    /**
     * The highlight over a selection's cells, between its handles: the primary color at 50%
     * opacity.
     */
    val selection = (primary and 0xFFFFFF) or (0x80 shl 24)
    val onPrimary = scheme.onPrimary.toArgb()
    val primaryContainer = scheme.primaryContainer.toArgb()
    val onPrimaryContainer = scheme.onPrimaryContainer.toArgb()
    val secondaryContainer = scheme.secondaryContainer.toArgb()
    val onSecondaryContainer = scheme.onSecondaryContainer.toArgb()
    val inverseSurface = scheme.inverseSurface.toArgb()
    val inverseOnSurface = scheme.inverseOnSurface.toArgb()
    val error = scheme.error.toArgb()
    val errorContainer = scheme.errorContainer.toArgb()
    val onErrorContainer = scheme.onErrorContainer.toArgb()

    companion object {
        val LIGHT = DesktopPalette(APP_LIGHT_COLORS)
        val DARK = DesktopPalette(APP_DARK_COLORS)

        /**
         * Returns the palette for [context]'s theme: dark in the system's night mode, as [AppTheme]
         * decides.
         */
        fun of(context: Context): DesktopPalette =
            if (context.resources.configuration.isNight()) DARK else LIGHT
    }
}

/**
 * What a frame's chrome drew in one tile, and where it takes taps:
 * - the title [chip], where a tap opens the tile's menu;
 * - the enabled [controls]: its body's buttons, its notices' buttons, and the Live buttons of its
 *   history labels;
 * - the [covers]: overlay scrims, notices, the window switch's error, and the history labels over
 *   its terminal, where a touch doesn't reach the terminal;
 * - the [texts] and buttons that its body, notices, and history labels show, for their
 *   accessibility nodes;
 * - the text and place of its grip [notice] and its frame-rate label ([rate]).
 */
internal class TileChrome(
    val chip: PixelRect?,
    val controls: List<Pair<PixelRect, TileControl>>,
    val covers: List<PixelRect>,
    val texts: List<DesktopChromeText>,
    val notice: Pair<String, PixelRect>?,
    val rate: Pair<String, PixelRect>?,
)

/**
 * What a frame's chrome drew: each tile's [TileChrome], by tile ID, and the text and place of the
 * empty page's hint or the workspace's status ([message]) and of the fullscreen workspace [error].
 */
internal class PaintedChrome(
    val tiles: Map<String, TileChrome> = emptyMap(),
    val message: Pair<String, PixelRect>? = null,
    val error: Pair<String, PixelRect>? = null,
)

/**
 * Draws the desktop's chrome as GL items (docs/rendering.md, "The GL desktop"). The chrome includes
 * each tile's surface, title bar, terminal area, grid outlines, grip, and border. It also includes
 * the marks, notices, buttons, and messages drawn over the tiles, the empty desktop's hint, and the
 * workspace's status message. The painter draws each picture with a [Canvas], cuts it to the area
 * drawn, and keeps its image while a frame still shows it. The area drawn is the desktop, or a
 * larger area while a gesture moves the camera. Each frame returns what it drew, and where it takes
 * taps ([PaintedChrome]). Use it on the main thread.
 */
internal class DesktopChromePainter(context: Context) {
    var strings = DesktopStrings(context.resources)
        private set

    fun configurationChanged(resources: Resources) {
        strings = DesktopStrings(resources)
    }

    /** The chrome's colors for the current theme. */
    val palette = DesktopPalette.of(context)
    private val metrics = context.resources.displayMetrics
    private val density = metrics.density
    private val images = HashMap<Any, TerminalGlImage>()
    private var shown = HashSet<Any>()
    private val text = TextPaint(Paint.ANTI_ALIAS_FLAG)
    private val strokes = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val fills = Paint(Paint.ANTI_ALIAS_FLAG)

    /** What this frame has drawn in each tile so far, by tile ID ([TileChrome]). */
    private var tilesDrawn = HashMap<String, Drawn>()
    private var messageMark: Pair<String, PixelRect>? = null
    private var errorMark: Pair<String, PixelRect>? = null

    private class Drawn {
        var chip: PixelRect? = null
        val controls = ArrayList<Pair<PixelRect, TileControl>>()
        val covers = ArrayList<PixelRect>()
        val texts = ArrayList<DesktopChromeText>()
        var notice: Pair<String, PixelRect>? = null
        var rate: Pair<String, PixelRect>? = null
    }

    private fun drawn(tileId: String) = tilesDrawn.getOrPut(tileId, ::Drawn)

    /** Starts a frame's chrome, which [endFrame] ends. */
    fun beginFrame() {
        shown = HashSet()
        tilesDrawn.clear()
        messageMark = null
        errorMark = null
    }

    /**
     * Ends a frame's chrome: drops the images of pictures that the frame didn't draw again, and
     * returns what it drew. Nothing drawn later reaches the returned value.
     */
    fun endFrame(): PaintedChrome {
        images.keys.retainAll(shown)
        val tiles = tilesDrawn
        tilesDrawn = HashMap()
        return PaintedChrome(
            tiles.mapValues { (_, d) ->
                TileChrome(d.chip, d.controls, d.covers, d.texts, d.notice, d.rate)
            },
            messageMark,
            errorMark,
        )
    }

    /**
     * Returns a tile's chrome under its terminals: its surface, its title bar, and the black
     * terminal area while [terminalArea] is true. The title bar takes [color], the tile's chosen
     * title bar color, or the theme's colors when [color] is null ([barColors]). Its chip names
     * [program], the recognized program, before the title.
     */
    fun under(
        tile: DesktopTileLayout,
        title: String,
        host: String,
        spin: Int?,
        fullscreen: Boolean,
        terminalArea: Boolean,
        desktop: PixelRect,
        color: Int? = null,
        program: String = "",
    ): List<TerminalGlChromeItem> {
        val r = tile.rect
        val out = ArrayList<TerminalGlChromeItem>()
        out += TerminalGlFill(r.left, r.top, r.left + r.width, r.top + r.height, palette.surface)
        val barBottom = r.top + minOf(tile.bar, r.height)
        val bar = barColors(color, tile.focused, palette)
        val background = bar.background
        val foreground = bar.foreground
        out += TerminalGlFill(r.left, r.top, r.left + r.width, barBottom, background)
        // The title bar is laid out in dp, then scaled with the tile.
        val s = density * tile.chromeScale
        val button = (48 * s).roundToInt()
        chip(
                tile.tile.id,
                r.left + (2 * s).roundToInt(),
                r.top + (2 * s).roundToInt(),
                r.width - button - (2 * s).roundToInt(),
                tile.bar - (4 * s).roundToInt(),
                s,
                title,
                host,
                foreground,
                bar.chip,
                spin,
                desktop,
                program,
            )
            ?.let(out::add)
        val icon = (18 * s).roundToInt()
        picture(
                listOf("fullscreen", fullscreen, foreground, background, icon, s),
                r.left + r.width - button + (button - icon) / 2,
                r.top + (tile.bar - icon) / 2,
                icon,
                icon,
                desktop,
            ) { canvas ->
                fullscreenIcon(canvas, fullscreen, foreground, background, s)
            }
            ?.let(out::add)
        if (terminalArea && tile.content.height > 0) {
            val c = tile.content
            out +=
                TerminalGlFill(
                    c.left,
                    c.top,
                    c.left + c.width,
                    c.top + c.height,
                    DesktopColors.BLACK,
                )
        }
        return out
    }

    /**
     * Returns a tile's chrome over its terminals: the outline of each pane's grid ([grids], each as
     * left, top, right, and bottom), the focused tile's grip and grip [notice] outside fullscreen,
     * a resize's [sizeLabel], and the border. The border is in the primary color on the focused
     * tile, and gray on others.
     */
    fun over(
        tile: DesktopTileLayout,
        grids: List<IntArray>,
        fullscreen: Boolean,
        desktop: PixelRect,
        sizeLabel: String? = null,
        notice: String? = null,
    ): List<TerminalGlChromeItem> {
        val r = tile.rect
        val out = ArrayList<TerminalGlChromeItem>()
        val outline = (2 * density).roundToInt().coerceAtLeast(1)
        // A grid larger than its tile is cut at the edges of its terminal area. A panned grid is
        // also cut at the area's
        // top and left edges.
        for (g in grids) out +=
            frame(g[0], g[1], g[2], g[3], outline, DesktopColors.PANE_OUTLINE).mapNotNull {
                it.within(tile.content)
            }
        if (!fullscreen && tile.focused) {
            // The grip is 18 dp, 3 dp in from the corner, and keeps that size at any zoom.
            val size = (18 * density).roundToInt()
            val inset = (3 * density).roundToInt()
            picture(
                    listOf("grip", size),
                    r.left + r.width - inset - size,
                    r.top + r.height - inset - size,
                    size,
                    size,
                    desktop,
                ) { canvas ->
                    grip(canvas, size.toFloat())
                }
                ?.let(out::add)
        }
        // The grip notice and a resize's live size draw after the grip, and the border draws over
        // them all, as it lies
        // over the tile's content.
        if (notice != null && !fullscreen && tile.focused) out += gripNotice(tile, notice, desktop)
        if (sizeLabel != null) out += sizeLabel(tile, sizeLabel, desktop)
        out +=
            frame(
                r.left,
                r.top,
                r.left + r.width,
                r.top + r.height,
                density.roundToInt().coerceAtLeast(1),
                if (tile.focused) palette.primary else DesktopColors.GRAY,
            )
        return out
    }

    /**
     * Returns a pane divider, cut to [clip]: a 3 dp line in [color] from ([x], [y]), [length]
     * pixels down when [vertical] or across otherwise, with a gray knob of 6 dp radius at its
     * middle.
     */
    fun divider(
        x: Float,
        y: Float,
        length: Float,
        vertical: Boolean,
        color: Int,
        clip: PixelRect,
    ): List<TerminalGlChromeItem> {
        val half = 1.5f * density
        val line =
            if (vertical) cut(x - half, y, x + half, y + length, color, clip)
            else cut(x, y - half, x + length, y + half, color, clip)
        val radius = (6 * density).roundToInt()
        val middle =
            if (vertical) x.roundToInt() to (y + length / 2).roundToInt()
            else (x + length / 2).roundToInt() to y.roundToInt()
        val knob =
            picture(
                listOf("knob", radius),
                middle.first - radius,
                middle.second - radius,
                2 * radius,
                2 * radius,
                clip,
            ) { canvas ->
                fills.color = DesktopColors.GRAY
                canvas.drawCircle(radius.toFloat(), radius.toFloat(), radius.toFloat(), fills)
            }
        return listOfNotNull(line, knob)
    }

    /**
     * Returns a picked pane's 3 dp outline in [color], centered on the pane's edges and cut to
     * [clip].
     */
    fun outline(
        left: Float,
        top: Float,
        right: Float,
        bottom: Float,
        color: Int,
        clip: PixelRect,
    ): List<TerminalGlChromeItem> {
        val half = 1.5f * density
        return listOf(
            cut(left - half, top - half, right + half, top + half, color, clip),
            cut(left - half, bottom - half, right + half, bottom + half, color, clip),
            cut(left - half, top + half, left + half, bottom - half, color, clip),
            cut(right - half, top + half, right + half, bottom - half, color, clip),
        )
    }

    /**
     * Returns a chevron pointing out of [area] at the middle of each clipped edge in [edges]. Each
     * chevron is white on a black outline with round caps, 12 dp across and 4 dp thick, or smaller
     * in a small area (docs/behavior/tiles-and-layout.md, "Clipping feedback").
     */
    fun clipMarks(area: PixelRect, edges: List<ClipEdge>): List<TerminalGlChromeItem> {
        val (w, h) = area.width.toFloat() to area.height.toFloat()
        val stroke = minOf(4 * density, w / 4, h / 4)
        val side = minOf(12 * density, w - stroke, h - stroke)
        val inset = stroke / 2
        return edges.mapNotNull { edge ->
            val (x, y) =
                when (edge) {
                    ClipEdge.LEFT -> inset to (h - side) / 2
                    ClipEdge.RIGHT -> w - inset - side to (h - side) / 2
                    ClipEdge.TOP -> (w - side) / 2 to inset
                    ClipEdge.BOTTOM -> (w - side) / 2 to h - inset - side
                }
            val size = ceil(side + stroke).toInt()
            picture(
                listOf("clip", edge, side, stroke),
                area.left + (x - inset).roundToInt(),
                area.top + (y - inset).roundToInt(),
                size,
                size,
                area,
            ) { canvas ->
                val m = edge.mark()
                fun at(u: Float) = inset + u * side
                for ((color, width) in
                    listOf(DesktopColors.BLACK to stroke, DesktopColors.WHITE to stroke / 2)) {
                    strokes.color = color
                    strokes.strokeWidth = width
                    strokes.strokeCap = Paint.Cap.ROUND
                    canvas.drawLine(at(m.wingAX), at(m.wingAY), at(m.tipX), at(m.tipY), strokes)
                    canvas.drawLine(at(m.tipX), at(m.tipY), at(m.wingBX), at(m.wingBY), strokes)
                }
            }
        }
    }

    /**
     * Returns a tile's frame-rate class mark, cut to [desktop]. The Show frame-rate classes switch
     * in Settings › Developer turns the marks on. The mark is a 2 dp outline inside the tile, green
     * at the full rate (a null [fps]) and amber when slowed. Its label sits at the tile's top
     * right, under its title bar: `full` or `<N> fps`, in Material's small label style in black.
     */
    fun rateMark(
        tile: DesktopTileLayout,
        fps: Int?,
        desktop: PixelRect,
    ): List<TerminalGlChromeItem> {
        val r = tile.rect
        val color = if (fps == null) DesktopColors.RATE_FULL else DesktopColors.RATE_REDUCED
        val line = 2 * density
        val (l, t, right, b) =
            listOf(
                r.left.toFloat(),
                r.top.toFloat(),
                (r.left + r.width).toFloat(),
                (r.top + r.height).toFloat(),
            )
        val clip = r.cut(desktop) ?: return emptyList()
        val out =
            arrayListOf<TerminalGlChromeItem>(
                cut(l, t, right, t + line, color, clip),
                cut(l, b - line, right, b, color, clip),
                cut(l, t + line, l + line, b - line, color, clip),
                cut(right - line, t + line, right, b - line, color, clip),
            )
        // Material's small label style: 11 sp, medium weight, on 16 sp lines.
        style(11f, MEDIUM, 0.5f / 11f)
        text.color = DesktopColors.BLACK
        val label = strings.frameRate(fps)
        val pad = (4 * density).roundToInt()
        val width = ceil(text.measureText(label)).toInt() + 2 * pad
        val height =
            TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 16f, metrics).roundToInt()
        drawn(tile.tile.id).rate =
            label to
                PixelRect(
                    r.left + r.width - width,
                    r.top + minOf(tile.bar, r.height),
                    width,
                    height,
                )
        picture(
                listOf("rate", label, color, width, height),
                r.left + r.width - width,
                r.top + minOf(tile.bar, r.height),
                width,
                height,
                clip,
            ) { canvas ->
                canvas.drawColor(color)
                canvas.drawText(
                    label,
                    pad.toFloat(),
                    (height - text.descent() - text.ascent()) / 2,
                    text,
                )
            }
            ?.let(out::add)
        return out
    }

    /**
     * Returns a fill of [color] over ([l], [t], [r], [b]) in whole pixels, cut to [clip]. A fill
     * wholly outside [clip] is empty, and draws nothing.
     */
    private fun cut(l: Float, t: Float, r: Float, b: Float, color: Int, clip: PixelRect) =
        TerminalGlFill(
            maxOf(l.roundToInt(), clip.left),
            maxOf(t.roundToInt(), clip.top),
            minOf(r.roundToInt(), clip.left + clip.width),
            minOf(b.roundToInt(), clip.top + clip.height),
            color,
        )

    /**
     * Returns a selection handle filling [at], cut to [clip]: a round knob in the primary color,
     * with a stem that reaches toward the text. The stem runs to the knob's bottom when
     * [pointsDown] (for a handle placed above its line) and to its top otherwise.
     */
    fun handle(at: PixelRect, clip: PixelRect, pointsDown: Boolean): TerminalGlPicture? =
        picture(
            listOf("handle", at.width, pointsDown),
            at.left,
            at.top,
            at.width,
            at.height,
            clip,
        ) { canvas ->
            fills.color = palette.primary
            val r = at.width / 2f
            canvas.drawCircle(r, r, r, fills)
            canvas.drawRect(
                r - r / 3,
                if (pointsDown) r else 0f,
                r + r / 3,
                if (pointsDown) 2 * r else r,
                fills,
            )
        }

    /**
     * Returns line mode's selection handle at [at], cut to [clip]: a pill in the primary color
     * across its row's middle, like termlib's line handle.
     */
    fun lineHandle(at: PixelRect, clip: PixelRect): TerminalGlPicture? =
        picture(
            listOf("line handle", at.width, at.height),
            at.left,
            at.top,
            at.width,
            at.height,
            clip,
        ) { canvas ->
            fills.color = palette.primary
            canvas.drawRoundRect(
                RectF(0f, 0f, at.width.toFloat(), at.height.toFloat()),
                at.height / 2f,
                at.height / 2f,
                fills,
            )
        }

    /**
     * Returns the workspace's alerts across the desktop's bottom, above every tile: its [error] on
     * the error container color, and the notifications [banner] above it. Each alert takes at most
     * two lines.
     */
    fun alerts(desktop: PixelRect, error: String?, banner: String?): List<TerminalGlChromeItem> {
        val out = ArrayList<TerminalGlChromeItem>()
        val pad = (8 * density).roundToInt()
        val width = minOf(desktop.width - 2 * pad, MAX_PICTURE_WIDTH)
        var bottom = desktop.height
        for ((line, background, foreground) in
            listOfNotNull(
                error?.let { Triple(it, palette.errorContainer, palette.onErrorContainer) },
                banner?.let { Triple(it, palette.surface, palette.onSurface) },
            )) {
            style(16f, Typeface.DEFAULT, 0.5f / 16f)
            text.color = foreground
            val layout =
                StaticLayout.Builder.obtain(line, 0, line.length, TextPaint(text), maxOf(1, width))
                    .setMaxLines(2)
                    .setEllipsize(TextUtils.TruncateAt.END)
                    .setIncludePad(false)
                    .build()
            val top = bottom - layout.height - 2 * pad
            if (line == error) errorMark = line to PixelRect(0, top, desktop.width, bottom - top)
            out += TerminalGlFill(0, top, desktop.width, bottom, background)
            picture(
                    listOf("alert", line, foreground, width),
                    pad,
                    top + pad,
                    maxOf(1, width),
                    layout.height,
                    desktop,
                ) { canvas ->
                    layout.draw(canvas)
                }
                ?.let(out::add)
            bottom = top
        }
        return out
    }

    /**
     * Returns a tile body's message, centered in the tile's content and cut to it. A body shows a
     * terminal's messages and host key pages, the reconnect overlay, or the offline message. Its
     * parts sit 24 dp in from the sides and 10 dp apart: the title, the lines, a retry's status, a
     * sign-in prompt with its own Sign in button, and then the buttons. The buttons share a row, or
     * stack one under another in a [TileBody.stacked] body or when the row is too wide. The
     * reconnect overlay draws in white on a dark scrim over the stale frame.
     */
    fun body(
        tile: DesktopTileLayout,
        body: TileBody,
        desktop: PixelRect,
    ): List<TerminalGlChromeItem> {
        val c = tile.content
        val area = c.cut(desktop) ?: return emptyList()
        val out = ArrayList<TerminalGlChromeItem>()
        if (body.overlay) {
            drawn(tile.tile.id).covers += area
            out +=
                TerminalGlFill(
                    c.left,
                    c.top,
                    c.left + c.width,
                    c.top + c.height,
                    DesktopColors.SCRIM,
                )
        }
        val pad = (4 * density).roundToInt()
        val buttonHeight = (40 * density).roundToInt()
        val hide =
            if (body.overlay) body.buttons.firstOrNull { it.action == TileAction.HIDE_OVERLAY }
            else null
        val bodyButtons =
            if (hide != null) body.buttons.filterNot { it.action == TileAction.HIDE_OVERLAY }
            else body.buttons
        fun drawHide() {
            hide ?: return
            val hideWidth = minOf(buttonWidth(hide), c.width)
            button(
                    tile.tile.id,
                    TileControl(hide.action),
                    hide,
                    (c.left + c.width - hideWidth - pad).coerceAtLeast(c.left),
                    c.top + pad,
                    hideWidth,
                    area,
                    onScrim = true,
                )
                ?.let(out::add)
        }
        val bodyTop = if (hide != null) c.top + buttonHeight + pad else c.top
        val bodyArea =
            PixelRect(c.left, bodyTop, c.width, (c.top + c.height - bodyTop).coerceAtLeast(0))
                .cut(area)
        val width = minOf(c.width - (48 * density).roundToInt(), MAX_PICTURE_WIDTH)
        if (bodyArea == null || width <= 0) {
            drawHide()
            return out
        }
        val foreground = if (body.overlay) DesktopColors.WHITE else palette.onSurface
        // Each part is a block of text or a row of buttons.
        val parts = ArrayList<Pair<StaticLayout?, List<TileButton>>>()
        body.title?.let { title ->
            // A page's title is Material's small headline (24 sp), and a message's title is its
            // large title (22 sp).
            style(if (body.headline) 24f else 22f, Typeface.DEFAULT, 0f)
            parts +=
                centred(title, width, if (body.alert) palette.error else foreground) to emptyList()
        }
        // The lines use Material's body style: 16 sp.
        style(16f, Typeface.DEFAULT, 0.5f / 16f)
        for (line in body.lines) parts += centred(line, width, foreground) to emptyList()
        // An automatic retry's status reads aloud under one name, so TalkBack keeps its place as
        // the countdown changes.
        val status =
            body.status?.let { line ->
                parts += centred(line, width, foreground) to emptyList()
                parts.size - 1
            }
        body.signIn?.let { url ->
            style(16f, Typeface.DEFAULT, 0.5f / 16f)
            parts += centred(strings.resources.signInMessage(url), width, foreground) to emptyList()
            parts += null to listOf(TileButton(TileAction.SIGN_IN, strings.signIn, primary = true))
        }
        if (bodyButtons.isNotEmpty()) {
            if (body.stacked || bodyButtons.sumOf(::buttonWidth) > width)
                bodyButtons.forEach { parts += null to listOf(it) }
            else parts += null to bodyButtons
        }
        val gap = (10 * density).roundToInt()
        val heights = parts.map { (text, _) -> text?.height ?: buttonHeight }
        val left = c.left + (c.width - width) / 2
        val bodyHeight = (c.top + c.height - bodyTop).coerceAtLeast(0)
        var y = bodyTop + (bodyHeight - (heights.sum() + gap * (parts.size - 1))) / 2
        parts.forEachIndexed { i, (text, row) ->
            if (text != null) {
                read(
                    tile.tile.id,
                    PixelRect(left, y, width, text.height),
                    bodyArea,
                    text.text.toString(),
                    if (i == status) RETRY_TEXT else "body",
                )
                picture(
                        listOf(
                            "body",
                            text.text.toString(),
                            text.paint.textSize,
                            text.paint.color,
                            width,
                        ),
                        left,
                        y,
                        width,
                        text.height,
                        bodyArea,
                    ) { canvas ->
                        text.draw(canvas)
                    }
                    ?.let(out::add)
            } else {
                val widths = row.map(::buttonWidth)
                var x = left + (width - widths.sum()) / 2
                row.forEachIndexed { j, button ->
                    button(
                            tile.tile.id,
                            TileControl(button.action),
                            button,
                            x,
                            y,
                            widths[j],
                            bodyArea,
                            body.overlay,
                        )
                        ?.let(out::add)
                    x += widths[j]
                }
            }
            y += heights[i] + gap
        }
        drawHide()
        return out
    }

    /**
     * Returns a live tile's notices, in a column at its content's top left on the surface color,
     * cut to the content. Each notice is a line of text, a filled button, a line with a text button
     * after it, or a full-width high-contrast banner (`TileNotice.banner`) in secondaryContainer
     * with a primary hairline and inline or stacked action button. The window switch's error sits
     * at the content's top center, on the error container color. Notices and the error cover the
     * terminal under them ([TileChrome.covers]) and occlude earlier controls such as a pane's
     * history Live button.
     */
    fun notices(
        tile: DesktopTileLayout,
        notices: List<TileNotice>,
        switchError: String?,
        desktop: PixelRect,
    ): List<TerminalGlChromeItem> {
        val c = tile.content
        val area = c.cut(desktop) ?: return emptyList()
        val out = ArrayList<TerminalGlChromeItem>()
        val pad = (8 * density).roundToInt()
        val buttonHeight = (40 * density).roundToInt()
        var top = c.top
        for (notice in notices) {
            if (top >= area.top + area.height) break
            val button = notice.button
            val buttonWidth = button?.let(::buttonWidth) ?: 0
            style(16f, Typeface.DEFAULT, 0.5f / 16f)
            if (notice.banner && notice.text != null && button != null) {
                val stacked =
                    c.width - 3 * pad - buttonWidth <
                        (BANNER_INLINE_MIN_TEXT_DP * density).roundToInt()
                val textRoom =
                    maxOf(
                        1,
                        minOf(
                            c.width - 2 * pad - if (stacked) 0 else buttonWidth + pad,
                            MAX_PICTURE_WIDTH,
                        ),
                    )
                val line =
                    centred(
                        notice.text,
                        textRoom,
                        palette.onSecondaryContainer,
                        Layout.Alignment.ALIGN_NORMAL,
                    )
                val textWidth =
                    (0 until line.lineCount).maxOf { ceil(line.getLineWidth(it)).toInt() }
                val hairline = density.roundToInt().coerceAtLeast(1)
                val height =
                    if (stacked) pad + line.height + pad + buttonHeight + pad + hairline
                    else maxOf(line.height, buttonHeight) + 2 * pad + hairline
                val width = c.width
                TerminalGlFill(
                        c.left,
                        top,
                        c.left + width,
                        top + height - hairline,
                        palette.secondaryContainer,
                    )
                    .within(area)
                    ?.let(out::add)
                TerminalGlFill(
                        c.left,
                        top + height - hairline,
                        c.left + width,
                        top + height,
                        palette.primary,
                    )
                    .within(area)
                    ?.let(out::add)
                PixelRect(c.left, top, width, height).cut(area)?.let { cover ->
                    val recorded = drawn(tile.tile.id)
                    recorded.controls.removeAll { (rect, _) -> rect.cut(cover) != null }
                    recorded.covers += cover
                }
                val textTop =
                    if (stacked) top + pad else top + (height - hairline - line.height) / 2
                read(
                    tile.tile.id,
                    PixelRect(c.left + pad, textTop, textWidth, line.height),
                    area,
                    notice.text,
                    "notice",
                )
                picture(
                        listOf("notice", notice.text, palette.onSecondaryContainer, line.width),
                        c.left + pad,
                        textTop,
                        line.width,
                        line.height,
                        area,
                    ) { canvas ->
                        line.draw(canvas)
                    }
                    ?.let(out::add)
                val x = if (stacked) c.left + pad else c.left + width - pad - buttonWidth
                val y =
                    if (stacked) top + pad + line.height + pad
                    else top + (height - hairline - buttonHeight) / 2
                button(
                        tile.tile.id,
                        TileControl(button.action),
                        button,
                        x,
                        y,
                        buttonWidth,
                        area,
                        false,
                    )
                    ?.let(out::add)
                top += height
                continue
            }
            // A line leaves room for the button after it, and its text takes the rest of the width.
            val line =
                notice.text?.let {
                    centred(
                        it,
                        maxOf(
                            1,
                            minOf(
                                c.width - 2 * pad - if (button != null) buttonWidth + pad else 0,
                                MAX_PICTURE_WIDTH,
                            ),
                        ),
                        palette.onSurface,
                        Layout.Alignment.ALIGN_NORMAL,
                    )
                }
            val textWidth =
                line?.let { l -> (0 until l.lineCount).maxOf { ceil(l.getLineWidth(it)).toInt() } }
                    ?: 0
            // A button alone sits 8 dp in and 4 dp down. Beside a line, a button follows the text,
            // centered on the row.
            val buttonRoom =
                when {
                    button == null -> 0
                    line == null -> buttonHeight + pad
                    else -> buttonHeight
                }
            val height = maxOf(line?.height ?: 0, buttonRoom)
            val width =
                if (line == null) buttonWidth + 2 * pad
                else minOf(c.width, textWidth + 2 * pad + buttonWidth)
            TerminalGlFill(c.left, top, c.left + width, top + height, palette.surface)
                .within(area)
                ?.let(out::add)
            PixelRect(c.left, top, width, height).cut(area)?.let { cover ->
                val recorded = drawn(tile.tile.id)
                recorded.controls.removeAll { (rect, _) -> rect.cut(cover) != null }
                recorded.covers += cover
            }
            line?.let { l ->
                read(
                    tile.tile.id,
                    PixelRect(c.left + pad, top + (height - l.height) / 2, textWidth, l.height),
                    area,
                    notice.text,
                    if (notice.retryStatus) RETRY_TEXT else "notice",
                )
                picture(
                        listOf("notice", notice.text, l.width),
                        c.left + pad,
                        top + (height - l.height) / 2,
                        l.width,
                        l.height,
                        area,
                    ) { canvas ->
                        l.draw(canvas)
                    }
                    ?.let(out::add)
            }
            if (button != null) {
                val x = if (line == null) c.left + pad else c.left + pad + textWidth + pad
                val y = if (line == null) top + pad / 2 else top + (height - buttonHeight) / 2
                button(
                        tile.tile.id,
                        TileControl(button.action),
                        button,
                        x,
                        y,
                        buttonWidth,
                        area,
                        false,
                    )
                    ?.let(out::add)
            }
            top += height
        }
        switchError?.let { error ->
            style(16f, Typeface.DEFAULT, 0.5f / 16f)
            val layout =
                centred(
                    error,
                    maxOf(1, minOf(c.width - 2 * pad, MAX_PICTURE_WIDTH)),
                    palette.onErrorContainer,
                )
            val width =
                minOf(
                    c.width,
                    (0 until layout.lineCount).maxOf { ceil(layout.getLineWidth(it)).toInt() } +
                        2 * pad,
                )
            val left = c.left + (c.width - width) / 2
            val height = layout.height + 2 * pad
            out += TerminalGlFill(left, c.top, left + width, c.top + height, palette.errorContainer)
            drawn(tile.tile.id).covers += PixelRect(left, c.top, width, height)
            read(tile.tile.id, PixelRect(left, c.top, width, height), area, error, SWITCH_TEXT)
            picture(
                    listOf("switch", error, layout.width),
                    c.left + pad,
                    c.top + pad,
                    layout.width,
                    layout.height,
                    area,
                ) { canvas ->
                    layout.draw(canvas)
                }
                ?.let(out::add)
        }
        return out
    }

    /**
     * Returns the label of a pane that is back in its history: "History · N lines back" in
     * Material's small label style, shortened to fit, and then a `Live` text button (or `Bottom`
     * when [live] is false on a disconnected stale frame). The label sits on the surface color at
     * the top-right corner of the part of the pane that shows ([rect], cut to its tile's content),
     * and never extends past the pane's left edge. Nothing draws when a pan hides the pane.
     */
    fun history(
        tile: DesktopTileLayout,
        pane: ULong,
        rect: PixelRect,
        lines: Int,
        enabled: Boolean,
        desktop: PixelRect,
        live: Boolean = true,
    ): List<TerminalGlChromeItem> {
        val shown = rect.cut(tile.content) ?: return emptyList()
        val area = tile.content.cut(desktop) ?: return emptyList()
        val paneLeft = shown.left
        val right = shown.left + shown.width
        val top = shown.top
        val jump =
            TileButton(
                TileAction.LIVE,
                if (live) strings.live else strings.bottom,
                enabled = enabled,
            )
        val liveWidth = buttonWidth(jump)
        val history = strings.history(lines)
        // Material's small label style: 11 sp, medium weight.
        style(11f, MEDIUM, 0.5f / 11f)
        text.color = palette.onSurface
        val label =
            TextUtils.ellipsize(
                    history,
                    text,
                    maxOf(0, right - paneLeft - liveWidth).toFloat(),
                    TextUtils.TruncateAt.END,
                )
                .toString()
        val textWidth = ceil(text.measureText(label)).toInt()
        val height = (40 * density).roundToInt()
        val left = maxOf(right - textWidth - liveWidth, paneLeft)
        val out = ArrayList<TerminalGlChromeItem>()
        out += TerminalGlFill(left, top, right, top + height, palette.surface)
        drawn(tile.tile.id).covers += PixelRect(left, top, right - left, height)
        val baseline = (height - text.fontMetrics.descent - text.fontMetrics.ascent) / 2f
        // Accessibility reads the whole label, even when the drawn label is shortened.
        read(
            tile.tile.id,
            PixelRect(left, top, maxOf(1, textWidth), height),
            area,
            history,
            "history:$pane",
            pane,
        )
        picture(listOf("history", label), left, top, maxOf(1, textWidth), height, area) { canvas ->
                canvas.drawText(label, 0f, baseline, text)
            }
            ?.let(out::add)
        button(
                tile.tile.id,
                TileControl(TileAction.LIVE, pane),
                jump,
                right - liveWidth,
                top,
                liveWidth,
                area,
                false,
            )
            ?.let(out::add)
        return out
    }

    /**
     * Lays out [text] within [width] in [color] and the current style, centered unless [alignment]
     * says otherwise.
     */
    private fun centred(
        text: String,
        width: Int,
        color: Int,
        alignment: Layout.Alignment = Layout.Alignment.ALIGN_CENTER,
    ): StaticLayout {
        this.text.color = color
        return StaticLayout.Builder.obtain(text, 0, text.length, TextPaint(this.text), width)
            .setAlignment(alignment)
            .setIncludePad(false)
            .build()
    }

    /**
     * Returns [button]'s width: its label in Material's large label style, with 24 dp on each side,
     * or 12 dp for a text button.
     */
    private fun buttonWidth(button: TileButton): Int {
        style(14f, MEDIUM, 0.1f / 14f)
        return ceil(text.measureText(button.label)).toInt() +
            ((if (button.primary) 48 else 24) * density).roundToInt()
    }

    /**
     * Returns [button] at ([left], [top]), [width] wide and 40 dp high, cut to [area]. A primary
     * button is filled in the primary color, like Material's Button. Otherwise only its label
     * draws, like a TextButton's: in the primary color, or in white on the reconnect overlay's
     * scrim when [onScrim]. A button that can't act is dimmed. Records the button's place under
     * [tileId] for taps and accessibility.
     */
    private fun button(
        tileId: String,
        control: TileControl,
        button: TileButton,
        left: Int,
        top: Int,
        width: Int,
        area: PixelRect,
        onScrim: Boolean,
    ): TerminalGlPicture? {
        val height = (40 * density).roundToInt()
        // Only the part that shows takes taps, and only while the button is enabled.
        val shows = PixelRect(left, top, width, height).cut(area) ?: return null
        val recorded = drawn(tileId)
        if (button.enabled) recorded.controls += shows to control
        recorded.texts += DesktopChromeText(shows, button.label, control, button.enabled)
        val labelColor =
            when {
                !button.enabled -> withAlpha(palette.onSurface, .38f)
                button.primary -> palette.onPrimary
                onScrim -> DesktopColors.WHITE
                else -> palette.primary
            }
        return picture(listOf("button", button, width, onScrim), left, top, width, height, area) {
            canvas ->
            if (button.primary) {
                fills.color =
                    if (button.enabled) palette.primary else withAlpha(palette.onSurface, .12f)
                canvas.drawRoundRect(
                    RectF(0f, 0f, width.toFloat(), height.toFloat()),
                    height / 2f,
                    height / 2f,
                    fills,
                )
            }
            style(14f, MEDIUM, 0.1f / 14f)
            text.color = labelColor
            val baseline = (height - text.fontMetrics.descent - text.fontMetrics.ascent) / 2f
            canvas.drawText(
                button.label,
                (width - text.measureText(button.label)) / 2f,
                baseline,
                text,
            )
        }
    }

    /**
     * Returns a resize's live size: [label] in white on black at the tile's bottom-left corner, cut
     * to the tile. The label is 16 sp at any zoom.
     */
    private fun sizeLabel(
        tile: DesktopTileLayout,
        label: String,
        desktop: PixelRect,
    ): List<TerminalGlChromeItem> {
        // Material's body style: 16 sp on 24 sp lines.
        style(16f, Typeface.DEFAULT, 0.5f / 16f)
        text.color = DesktopColors.WHITE
        val r = tile.rect
        val width = minOf(ceil(text.measureText(label)).toInt(), r.width)
        val height =
            minOf(
                TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 24f, metrics).roundToInt(),
                r.height,
            )
        if (width <= 0 || height <= 0) return emptyList()
        val top = r.top + r.height - height
        val back = TerminalGlFill(r.left, top, r.left + width, top + height, DesktopColors.BLACK)
        val baseline = (height - text.fontMetrics.descent - text.fontMetrics.ascent) / 2f
        return listOfNotNull(
            back,
            picture(listOf("size", label, width, height), r.left, top, width, height, desktop) {
                canvas ->
                canvas.drawText(label, 0f, baseline, text)
            },
        )
    }

    /**
     * Returns the grip notice, which reports a grip's latest result, in Material's small label
     * style and the inverse colors. The notice sits just left of the grip and above the tile's
     * bottom edge. Its text wraps onto lines that grow upward, and the tile's top edge cuts them
     * off.
     */
    private fun gripNotice(
        tile: DesktopTileLayout,
        notice: String,
        desktop: PixelRect,
    ): List<TerminalGlChromeItem> {
        // Material's small label style: 11 sp, medium weight, on 16 sp lines.
        style(11f, MEDIUM, 0.5f / 11f)
        text.color = palette.inverseOnSurface
        val r = tile.rect
        val padH = (6 * density).roundToInt()
        val padV = (2 * density).roundToInt()
        val right = r.left + r.width - (GRIP_TOUCH_DP * density).roundToInt()
        val bottom = r.top + r.height - (4 * density).roundToInt()
        val room = right - r.left - 2 * padH
        if (room <= 0 || bottom <= r.top) return emptyList()
        val lines =
            StaticLayout.Builder.obtain(notice, 0, notice.length, TextPaint(text), room)
                .setIncludePad(false)
                .build()
        val line = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 16f, metrics).roundToInt()
        val width =
            (0 until lines.lineCount).maxOf { ceil(lines.getLineWidth(it)).toInt() } + 2 * padH
        val fullHeight = lines.lineCount * line + 2 * padV
        // A notice taller than the room is cut at the tile's top, so its last lines show.
        val height = minOf(fullHeight, bottom - r.top)
        val baseline = (line - text.fontMetrics.descent - text.fontMetrics.ascent) / 2f
        drawn(tile.tile.id).notice =
            notice to PixelRect(right - width, bottom - height, width, height)
        return listOfNotNull(
            picture(
                listOf("notice", notice, width, height),
                right - width,
                bottom - height,
                width,
                height,
                desktop,
            ) { canvas ->
                fills.color = palette.inverseSurface
                canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), fills)
                canvas.translate(0f, (height - fullHeight).toFloat())
                for (i in 0 until lines.lineCount) {
                    canvas.drawText(
                        notice,
                        lines.getLineStart(i),
                        lines.getLineEnd(i),
                        padH.toFloat(),
                        padV + i * line + baseline,
                        text,
                    )
                }
            },
        )
    }

    /**
     * Returns the peek of a claimed pull from the bottom edge: a sheet [reveal] pixels high across
     * the desktop's bottom. Once the pull is [ready], the sheet prompts you to release it to show
     * the keyboard.
     */
    fun keyboardPull(desktop: PixelRect, reveal: Int, ready: Boolean): List<TerminalGlChromeItem> {
        val height = reveal.coerceIn(0, desktop.height)
        if (height <= 0) return emptyList()
        val top = desktop.height - height
        val sheet =
            TerminalGlFill(0, top, desktop.width, desktop.height, palette.secondaryContainer)
        // Material's body style: 16 sp on 24 sp lines, 8 dp below the sheet's top, centered across
        // it.
        style(16f, Typeface.DEFAULT, 0.5f / 16f)
        text.color = palette.onSecondaryContainer
        val label = if (ready) strings.releaseToShowKeyboard else strings.pullUpForKeyboard
        val pad = (8 * density).roundToInt()
        val width = minOf(ceil(text.measureText(label)).toInt(), desktop.width - 2 * pad)
        val line = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 24f, metrics).roundToInt()
        if (width <= 0) return listOf(sheet)
        val baseline = (line - text.fontMetrics.descent - text.fontMetrics.ascent) / 2f
        return listOfNotNull(
            sheet,
            picture(
                listOf("pull", label, width, line),
                (desktop.width - width) / 2,
                top + pad,
                width,
                line,
                PixelRect(0, top, desktop.width, height),
            ) { canvas ->
                canvas.drawText(label, 0f, baseline, text)
            },
        )
    }

    /** Returns the empty desktop's hint, centered. */
    fun hint(desktop: PixelRect): List<TerminalGlChromeItem> =
        message(
            desktop,
            listOf(
                strings.emptyDesktopOpenDrawer to DesktopColors.WHITE,
                strings.emptyDesktopAddTile to DesktopColors.LIGHT_GRAY,
            ),
            DesktopColors.BACKGROUND,
        )

    /** Returns the loading or unavailable workspace's message, centered on the surface color. */
    fun status(desktop: PixelRect, message: String): List<TerminalGlChromeItem> =
        listOf(TerminalGlFill(0, 0, desktop.width, desktop.height, palette.surface)) +
            message(desktop, listOf(message to palette.onSurface), palette.surface)

    private fun message(
        desktop: PixelRect,
        lines: List<Pair<String, Int>>,
        background: Int,
    ): List<TerminalGlChromeItem> {
        val width = minOf(desktop.width - (64 * density).roundToInt(), MAX_PICTURE_WIDTH)
        if (width <= 0) return emptyList()
        // Material's body style: 16 sp.
        style(16f, Typeface.DEFAULT, 0.5f / 16f)
        val layouts = lines.map { (line, color) ->
            text.color = color
            StaticLayout.Builder.obtain(line, 0, line.length, TextPaint(text), width)
                .setAlignment(Layout.Alignment.ALIGN_CENTER)
                .setIncludePad(false)
                .build()
        }
        val height = layouts.sumOf { it.height }
        val top = (desktop.height - height) / 2
        val left = (desktop.width - width) / 2
        messageMark = lines.joinToString(". ") { it.first } to PixelRect(left, top, width, height)
        return listOfNotNull(
            picture(
                listOf("message", lines, width, background),
                left,
                top,
                width,
                height,
                desktop,
            ) { canvas ->
                for (layout in layouts) {
                    layout.draw(canvas)
                    canvas.translate(0f, layout.height.toFloat())
                }
            },
        )
    }

    /**
     * Returns a tile's title chip: a rounded rectangle in [tint], at most [maxWidth] wide. The chip
     * shows the recognized [program] and a dimmer dot, if there is a program, then the title and
     * the dimmer host, ellipsized, and then a chevron, or a spinner while [spin] is set. The
     * program comes first so that ellipsizing keeps it. Records the chip's place
     * ([TileChrome.chip]).
     */
    private fun chip(
        id: String,
        left: Int,
        top: Int,
        maxWidth: Int,
        height: Int,
        s: Float,
        title: String,
        host: String,
        foreground: Int,
        tint: Int,
        spin: Int?,
        desktop: PixelRect,
        program: String,
    ): TerminalGlPicture? {
        if (maxWidth <= 0 || height <= 0) return null
        // Material's large label style: 14 sp, medium weight.
        style(14f * s / density, MEDIUM, 0.1f / 14f)
        text.color = foreground
        val label = SpannableStringBuilder(program)
        if (program.isNotEmpty()) {
            val start = label.length
            label.append(" · ")
            label.setSpan(
                ForegroundColorSpan(withAlpha(foreground, HOST_ALPHA)),
                start,
                label.length,
                Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
            )
        }
        label.append(title)
        if (host.isNotEmpty()) {
            val start = label.length
            label.append("  ").append(host)
            label.setSpan(
                ForegroundColorSpan(withAlpha(foreground, HOST_ALPHA)),
                start,
                label.length,
                Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
            )
        }
        val textRoom = (maxWidth - 30 * s).roundToInt().coerceAtLeast(0)
        val shown = TextUtils.ellipsize(label, text, textRoom.toFloat(), TextUtils.TruncateAt.END)
        val textWidth = ceil(text.measureText(shown, 0, shown.length)).toInt()
        val width =
            maxOf((48 * s).roundToInt(), (30 * s).roundToInt() + textWidth).coerceAtMost(maxWidth)
        drawn(id).chip = PixelRect(left, top, width, height)
        val key = listOf("chip", shown.toString(), host, foreground, tint, spin, width, height, s)
        return picture(key, left, top, width, height, desktop) { canvas ->
            fills.color = tint
            canvas.drawRoundRect(
                RectF(0f, 0f, width.toFloat(), height.toFloat()),
                6 * s,
                6 * s,
                fills,
            )
            val layout =
                StaticLayout.Builder.obtain(
                        shown,
                        0,
                        shown.length,
                        TextPaint(text),
                        maxOf(textWidth, 1),
                    )
                    .setIncludePad(false)
                    .setMaxLines(1)
                    .build()
            canvas.save()
            canvas.translate(8 * s, (height - layout.height) / 2f)
            layout.draw(canvas)
            canvas.restore()
            strokes.color = foreground
            strokes.strokeWidth = 1.5f * s
            val x = 8 * s + textWidth
            if (spin != null) {
                // While the window switches, the chip draws a spinner: a three-quarter ring turned
                // [spin] of
                // SPINNER_STEPS steps.
                strokes.strokeCap = Paint.Cap.BUTT
                val size = 14 * s
                val y = (height - size) / 2f
                val inset = strokes.strokeWidth / 2
                canvas.drawArc(
                    RectF(x + 4 * s + inset, y + inset, x + 4 * s + size - inset, y + size - inset),
                    -90f + spin * 360f / SPINNER_STEPS,
                    270f,
                    false,
                    strokes,
                )
            } else {
                strokes.strokeCap = Paint.Cap.BUTT
                val x0 = x + 2 * s
                val y0 = (height - 16 * s) / 2f
                canvas.drawLine(x0 + 4 * s, y0 + 6 * s, x0 + 8 * s, y0 + 10 * s, strokes)
                canvas.drawLine(x0 + 8 * s, y0 + 10 * s, x0 + 12 * s, y0 + 6 * s, strokes)
            }
        }
    }

    private fun fullscreenIcon(
        canvas: Canvas,
        fullscreen: Boolean,
        foreground: Int,
        background: Int,
        s: Float,
    ) {
        strokes.color = foreground
        strokes.strokeWidth = 1.5f * s
        strokes.strokeCap = Paint.Cap.BUTT
        if (fullscreen) {
            canvas.drawRect(6 * s, 3 * s, 15 * s, 12 * s, strokes)
            fills.color = background
            canvas.drawRect(3 * s, 6 * s, 12 * s, 15 * s, fills)
            canvas.drawRect(3 * s, 6 * s, 12 * s, 15 * s, strokes)
        } else {
            canvas.drawRect(3 * s, 3 * s, 15 * s, 15 * s, strokes)
        }
    }

    /** Draws the grip: three short diagonal strokes in the corner, like a window's resize grip. */
    private fun grip(canvas: Canvas, size: Float) {
        strokes.color = DesktopColors.GRAY
        strokes.strokeWidth = 1.5f * density
        strokes.strokeCap = Paint.Cap.BUTT
        for (step in 1..3) {
            val inset = size * step / 4
            canvas.drawLine(size, inset, inset, size, strokes)
        }
    }

    /** Returns a border [width] pixels wide just inside ([left], [top], [right], [bottom]). */
    private fun frame(
        left: Int,
        top: Int,
        right: Int,
        bottom: Int,
        width: Int,
        color: Int,
    ): List<TerminalGlFill> =
        listOf(
            TerminalGlFill(left, top, right, minOf(top + width, bottom), color),
            TerminalGlFill(left, maxOf(bottom - width, top), right, bottom, color),
            TerminalGlFill(left, top + width, minOf(left + width, right), bottom - width, color),
            TerminalGlFill(maxOf(right - width, left), top + width, right, bottom - width, color),
        )

    private fun TerminalGlFill.within(r: PixelRect): TerminalGlFill? {
        val cut =
            copy(
                left = maxOf(left, r.left),
                top = maxOf(top, r.top),
                right = minOf(right, r.left + r.width),
                bottom = minOf(bottom, r.top + r.height),
            )
        return cut.takeIf { it.right > it.left && it.bottom > it.top }
    }

    /**
     * Returns an image [width] by [height] that [draw] draws at ([left], [top]), cut to [desktop].
     * Here [desktop] is the area drawn, which a gesture widens past the desktop's own pixels. The
     * image is cached by [key] and its cut.
     */
    private fun picture(
        key: Any,
        left: Int,
        top: Int,
        width: Int,
        height: Int,
        desktop: PixelRect,
        draw: (Canvas) -> Unit,
    ): TerminalGlPicture? {
        // The picture is cut to the area, and to what the chrome texture holds: 2048 by 1024, with
        // its white texel
        // (TerminalGlImageAtlas). A picture larger than that keeps the part from the desktop's
        // top-left corner on.
        val l = maxOf(left, desktop.left, minOf(0, left + width - MAX_PICTURE_WIDTH))
        val t = maxOf(top, desktop.top, minOf(0, top + height - MAX_PICTURE_HEIGHT))
        val r = minOf(left + width, desktop.left + desktop.width, l + MAX_PICTURE_WIDTH)
        val b = minOf(top + height, desktop.top + desktop.height, t + MAX_PICTURE_HEIGHT)
        if (r <= l || b <= t) return null
        val cut = listOf(key, l - left, t - top, r - l, b - t)
        shown.add(cut)
        // The image is never null, because the cut has area.
        val image =
            images.getOrPut(cut) {
                TerminalGlImage.draw(cut, r - l, b - t) { canvas ->
                    canvas.translate(-(l - left).toFloat(), -(t - top).toFloat())
                    draw(canvas)
                }!!
            }
        return TerminalGlPicture(l, t, image)
    }

    private fun style(sp: Float, typeface: Typeface, letterSpacing: Float) {
        text.reset()
        text.flags = Paint.ANTI_ALIAS_FLAG
        text.typeface = typeface
        text.textSize = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, sp, metrics)
        text.letterSpacing = letterSpacing
    }

    private fun withAlpha(color: Int, alpha: Float): Int =
        ((alpha * 255).roundToInt() shl 24) or (color and 0xFFFFFF)

    /**
     * Records [text], drawn at [at] in [tileId]'s tile, for accessibility where it shows within
     * [area]. [source] names what drew it, and with the text it names the text's node from frame to
     * frame. A history label also names its [pane].
     */
    private fun read(
        tileId: String,
        at: PixelRect,
        area: PixelRect,
        text: String,
        source: String,
        pane: ULong? = null,
    ) {
        at.cut(area)?.let {
            drawn(tileId).texts += DesktopChromeText(it, text, pane = pane, source = source)
        }
    }

    companion object {
        /** The number of steps in one turn of a switching window's spinner. */
        const val SPINNER_STEPS = 24
        /**
         * The alpha of a title's host, which draws after the title in the title's color. It's the
         * least alpha that keeps the host at 4.5:1 contrast on every theme bar in both themes
         * (DesktopPaletteTest). The unfocused light bar sets that floor: at 0.83, its host falls
         * below 4.5:1. At this alpha, the focused dark bar has the smallest margin, at 4.552:1. On
         * a theme bar, the chip behind the title and host is the title's color at [CHIP_ALPHA]. A
         * colored bar keeps 4.5:1 with its own text and chip ([barColors] and BarColorsTest).
         */
        const val HOST_ALPHA = com.tntmux.core.ui.BAR_HOST_ALPHA
        const val CHIP_ALPHA = .1f
        private val MEDIUM: Typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        private const val MAX_PICTURE_WIDTH = 2047
        private const val MAX_PICTURE_HEIGHT = 1021
        private const val BANNER_INLINE_MIN_TEXT_DP = 160
    }
}
