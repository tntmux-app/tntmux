package com.tntmux.core.ui

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.addPathNodes
import androidx.compose.ui.unit.dp

/**
 * The drawer's icons: simple 24 dp line drawings made for this app, stroked 2 dp with round ends,
 * so the app needs no icon library. `Icon` tints them.
 */
object DrawerIcons {
    val Add = icon("Add", "M12 5V19", "M5 12H19")
    val Previous = icon("Previous", "M15 6L9 12L15 18")
    val Next = icon("Next", "M9 6L15 12L9 18")
    val Tile =
        icon(
            "Tile",
            "M5 5H19A2 2 0 0 1 21 7V17A2 2 0 0 1 19 19H5A2 2 0 0 1 3 17V7A2 2 0 0 1 5 5Z",
            "M3 9.5H21",
        )
    val Locate =
        icon(
            "Locate",
            "M18 12A6 6 0 1 1 6 12A6 6 0 1 1 18 12Z",
            "M12 2.5V5.5",
            "M12 18.5V21.5",
            "M2.5 12H5.5",
            "M18.5 12H21.5",
            "M13 12A1 1 0 1 1 11 12A1 1 0 1 1 13 12Z",
        )
    val Keyboard =
        icon(
            "Keyboard",
            "M5 6H19A2 2 0 0 1 21 8V16A2 2 0 0 1 19 18H5A2 2 0 0 1 3 16V8A2 2 0 0 1 5 6Z",
            "M7 10H7.01",
            "M10.33 10H10.34",
            "M13.67 10H13.68",
            "M17 10H17.01",
            "M8 14H16",
        )
    val ResizePanes =
        icon(
            "Resize panes",
            "M12 4V20",
            "M9 12H3.5",
            "M6 9L3 12L6 15",
            "M15 12H20.5",
            "M18 9L21 12L18 15",
        )
    val RearrangePanes =
        icon(
            "Rearrange panes",
            "M7.5 4L4 7.5L7.5 11",
            "M4 7.5H17",
            "M16.5 13L20 16.5L16.5 20",
            "M20 16.5H7",
        )
    val ClearFocus = icon("Clear focus", "M6 6L18 18", "M18 6L6 18")
    val Connections =
        icon(
            "Connections",
            "M5.5 4H18.5A1.5 1.5 0 0 1 20 5.5V8.5A1.5 1.5 0 0 1 18.5 10H5.5A1.5 1.5 0 0 1 4 8.5V5.5A1.5 1.5 0 0 1 5.5 4Z",
            "M5.5 14H18.5A1.5 1.5 0 0 1 20 15.5V18.5A1.5 1.5 0 0 1 18.5 20H5.5A1.5 1.5 0 0 1 4 18.5V15.5A1.5 1.5 0 0 1 5.5 14Z",
            "M8 7H8.01",
            "M8 17H8.01",
        )
    val Settings =
        icon(
            "Settings",
            "M4 7H7",
            "M11 7H20",
            "M11 7A2 2 0 1 1 7 7A2 2 0 1 1 11 7Z",
            "M4 17H13",
            "M17 17H20",
            "M17 17A2 2 0 1 1 13 17A2 2 0 1 1 17 17Z",
        )
    val Exit = icon("Exit", "M12 3.5V11.5", "M16.6 7.4A6.5 6.5 0 1 1 7.4 7.4")
    /** The reconnect sheet's one-tap choices: a circling arrow. */
    val Reconnect = icon("Reconnect", "M19.5 12A7.5 7.5 0 1 1 17.3 6.7", "M18 3V7H14")
    /** The sheet's Another host…: an arrow into another box. */
    val AnotherHost =
        icon(
            "Another host",
            "M3 12H13",
            "M10 9L13 12L10 15",
            "M16 5H19A2 2 0 0 1 21 7V17A2 2 0 0 1 19 19H16",
        )
    /** A secret field's Show: an open eye. */
    val Show =
        icon(
            "Show",
            "M2.5 12C5 7.5 8.3 5.5 12 5.5C15.7 5.5 19 7.5 21.5 12C19 16.5 15.7 18.5 12 18.5C8.3 18.5 5 16.5 2.5 12Z",
            "M15 12A3 3 0 1 1 9 12A3 3 0 1 1 15 12Z",
        )
    /** Its Hide: the eye struck through. */
    val Hide =
        icon(
            "Hide",
            "M2.5 12C5 7.5 8.3 5.5 12 5.5C15.7 5.5 19 7.5 21.5 12C19 16.5 15.7 18.5 12 18.5C8.3 18.5 5 16.5 2.5 12Z",
            "M15 12A3 3 0 1 1 9 12A3 3 0 1 1 15 12Z",
            "M4 4L20 20",
        )
    /** An overflow menu's vertical three dots. */
    val More = icon("More", "M12 6H12.01", "M12 12H12.01", "M12 18H12.01")
    /** An already-open window's checkmark. */
    val Check = icon("Check", "M5 13L9.5 17.5L19 7")

    private fun icon(name: String, vararg paths: String): ImageVector =
        ImageVector.Builder(name, 24.dp, 24.dp, 24f, 24f)
            .apply {
                for (path in paths) addPath(
                    addPathNodes(path),
                    stroke = SolidColor(Color.Black),
                    strokeLineWidth = 2f,
                    strokeLineCap = StrokeCap.Round,
                    strokeLineJoin = StrokeJoin.Round,
                )
            }
            .build()
}
