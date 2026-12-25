package com.tntmux.feature.desktop

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import com.tntmux.core.workspace.TerminalWindowFrame

@Composable
internal fun DividerControls(
    frame: TerminalWindowFrame,
    selected: UInt?,
    pending: Boolean,
    onSelect: (UInt) -> Unit,
    onResize: (UInt, Int) -> Unit,
) {
    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState())) {
        frame.dividers.forEach { d ->
            val number = d.id.toLong() + 1
            val description = stringResource(R.string.desktop_select_divider, number)
            val label =
                stringResource(
                    if (d.vertical) {
                        if (d.available) R.string.desktop_vertical_divider
                        else R.string.desktop_vertical_divider_unavailable
                    } else {
                        if (d.available) R.string.desktop_horizontal_divider
                        else R.string.desktop_horizontal_divider_unavailable
                    },
                    number,
                )
            TextButton(
                onClick = { onSelect(d.id) },
                enabled = d.available && !pending,
                modifier = Modifier.semantics { contentDescription = description },
            ) {
                Text(
                    if (selected == d.id) stringResource(R.string.desktop_selected_divider, label)
                    else label,
                )
            }
        }
        frame.dividers
            .firstOrNull { it.id == selected && it.available }
            ?.let { d ->
                val directions =
                    if (d.vertical)
                        listOf(
                            R.string.desktop_left to R.string.desktop_left_one_cell,
                            R.string.desktop_right to R.string.desktop_right_one_cell,
                        )
                    else
                        listOf(
                            R.string.desktop_up to R.string.desktop_up_one_cell,
                            R.string.desktop_down to R.string.desktop_down_one_cell,
                        )
                directions.forEachIndexed { index, (labelId, descriptionId) ->
                    val cells = if (index == 0) -1 else 1
                    val description = stringResource(descriptionId)
                    TextButton(
                        onClick = { onResize(d.id, cells) },
                        enabled = !pending,
                        modifier = Modifier.semantics { contentDescription = description },
                    ) {
                        Text(stringResource(labelId))
                    }
                }
            }
    }
}
