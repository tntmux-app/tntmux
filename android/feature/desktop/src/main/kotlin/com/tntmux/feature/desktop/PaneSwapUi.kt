package com.tntmux.feature.desktop

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.visible
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import com.tntmux.core.workspace.TerminalWindowFrame
import com.tntmux.core.workspace.paneLabels

@Composable
internal fun PaneSwapControls(
    frame: TerminalWindowFrame,
    source: ULong?,
    destination: ULong?,
    pending: Boolean,
    onSelect: (ULong?, ULong?) -> Unit,
    onSwap: (ULong, ULong) -> Unit,
    paneTitles: Map<ULong, String>,
) {
    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState())) {
        for (isSource in listOf(true, false)) {
            for (pane in frame.panes.filter { it.snapshot.visible }) {
                val id = pane.snapshot.id
                val role = if (isSource) "Source" else "Destination"
                val label =
                    stringResource(
                        if (isSource) R.string.desktop_source_pane
                        else R.string.desktop_destination_pane,
                        paneLabels(frame, stringResource(R.string.desktop_pane), paneTitles)
                            .getValue(id),
                    )
                TextButton(
                    onClick = { if (isSource) onSelect(id, null) else onSelect(source, id) },
                    enabled = !pending,
                    modifier =
                        Modifier.testTag("$role pane %$id").semantics {
                            contentDescription = label
                            selected = id == if (isSource) source else destination
                        },
                ) {
                    Text(label)
                }
            }
        }
        TextButton(
            onClick = { onSwap(source!!, destination!!) },
            enabled = !pending && source != null && destination != null && source != destination,
        ) {
            Text(stringResource(R.string.desktop_swap))
        }
    }
}
