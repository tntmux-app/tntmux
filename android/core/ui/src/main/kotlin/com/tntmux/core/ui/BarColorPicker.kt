package com.tntmux.core.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.tntmux.core.model.barHex

/**
 * A title bar color's choice: `None`, then the palette's swatches, then `Custom…`, whose field
 * takes any `#RRGGBB`. [value] is the color as typed, blank for none; [onValue] gets the next one.
 * [error], a custom color's problem, shows under its field. [title] heads it.
 */
@Composable
fun BarColorPicker(
    value: String,
    onValue: (String) -> Unit,
    error: String?,
    title: String = stringResource(R.string.title_bar_color),
) {
    val chosen = barHex(value)
    val swatch = BAR_PALETTE.firstOrNull { it.hex == chosen }
    var customOpen by rememberSaveable { mutableStateOf(false) }
    // A color no swatch has, or one being typed, is the custom one's.
    val custom = customOpen || (value.isNotBlank() && swatch == null)
    Column(Modifier.fillMaxWidth()) {
        Text(title, style = MaterialTheme.typography.titleSmall)
        FlowRow(Modifier.selectableGroup(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            Swatch(
                stringResource(R.string.none),
                null,
                !custom && value.isBlank(),
                emptyColor = true,
            ) {
                customOpen = false
                onValue("")
            }
            for (each in BAR_PALETTE) Swatch(
                stringResource(each.name),
                each.hex,
                !custom && swatch == each,
            ) {
                customOpen = false
                onValue(each.hex)
            }
            Swatch(stringResource(R.string.custom), chosen.takeIf { custom }, custom) {
                customOpen = true
            }
        }
        if (custom) {
            // Typing keeps it open, though the text is cleared or names a swatch's color on the
            // way.
            OutlinedTextField(
                value,
                {
                    customOpen = true
                    onValue(it)
                },
                Modifier.fillMaxWidth(),
                label = { Text(stringResource(R.string.color_as_rrggbb)) },
                singleLine = true,
                isError = error != null,
                supportingText = error?.let { { Text(it) } },
                keyboardOptions =
                    KeyboardOptions(
                        KeyboardCapitalization.Characters,
                        autoCorrectEnabled = false,
                        keyboardType = KeyboardType.Ascii,
                    ),
            )
        }
    }
}

/**
 * A swatch named [name], in [hex] (outlined when null), with a check while [selected]: 48 dp to
 * touch.
 */
@Composable
private fun Swatch(
    name: String,
    hex: String?,
    selected: Boolean,
    emptyColor: Boolean = false,
    onClick: () -> Unit,
) {
    val outline = MaterialTheme.colorScheme.outline
    Box(
        Modifier.size(48.dp)
            .selectable(selected, role = Role.RadioButton, onClick = onClick)
            .described(stringResource(R.string.title_bar_swatch, name)),
        contentAlignment = Alignment.Center,
    ) {
        val argb = hex?.let(::barArgb)
        val fill = argb?.let(::Color) ?: Color.Transparent
        Box(
            Modifier.size(32.dp)
                .background(fill, CircleShape)
                .border(if (selected) 3.dp else 1.dp, outline, CircleShape),
            contentAlignment = Alignment.Center,
        ) {
            val mark =
                when {
                    selected -> "✓"
                    emptyColor -> "–"
                    hex == null -> "#"
                    else -> ""
                }
            // The mark shows; its swatch's label and selected state say it.
            Text(
                mark,
                Modifier.clearAndSetSemantics {},
                color = argb?.let { Color(barText(it)) } ?: MaterialTheme.colorScheme.onSurface,
            )
        }
    }
}
