package com.tntmux.core.ui

import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource

/** A screen's message, resolved in the current locale each time the screen displays it. */
sealed interface UiMessage {
    data class Resource(val id: Int, val argument: String? = null) : UiMessage

    data class Literal(val value: String) : UiMessage
}

@Composable
fun UiMessage.localized(): String =
    when (this) {
        is UiMessage.Resource ->
            if (argument == null) stringResource(id) else stringResource(id, argument)
        is UiMessage.Literal -> value
    }
