package com.tntmux.feature.desktop

import android.content.res.Resources
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.tntmux.core.ui.AppDialog
import com.tntmux.core.ui.R as UiR
import com.tntmux.core.ui.dismissUnlessPending
import com.tntmux.core.workspace.TmuxManage
import com.tntmux.core.workspace.TmuxManageKind
import com.tntmux.core.workspace.WorkspaceCommands
import com.tntmux.core.workspace.manage
import com.tntmux.core.workspace.tmuxNameProblem
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/**
 * A tile menu's edit that renames or ends its tmux window, focused pane, or session
 * (`docs/behavior/storage-and-hosts.md#renames-and-kills`): a rename takes a name tmux keeps as
 * given; Kill pane…, Kill window…, and Kill session… ask first, then close the tiles that showed
 * what they ended ([sessionTiles] of them for a session). Its parameters are stable, so the
 * desktop's recompositions pass it by.
 */
@Composable
internal fun TmuxManageDialog(
    owner: WorkspaceCommands,
    manage: TmuxManage,
    sessionTiles: Int,
    onDismiss: () -> Unit,
) {
    val draft = remember { mutableStateOf(manage.target) }
    val pending = remember { mutableStateOf(false) }
    val failure = remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    val close = dismissUnlessPending(pending, onDismiss)
    val rename =
        manage.kind == TmuxManageKind.RENAME_WINDOW || manage.kind == TmuxManageKind.RENAME_SESSION
    val problem =
        if (rename) tmuxNameProblem(draft.value, manage.kind == TmuxManageKind.RENAME_SESSION)
        else null
    val (title, text) =
        if (rename)
            (if (manage.kind == TmuxManageKind.RENAME_SESSION)
                stringResource(R.string.desktop_rename_session)
            else stringResource(R.string.desktop_rename_window)) to
                stringResource(R.string.desktop_tmux_keeps_the_name_as_given)
        else LocalResources.current.tmuxKillWording(manage, sessionTiles)
    AppDialog(
        onDismissRequest = close,
        title = { Text(title) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(text)
                // (A lambda Compose remembers: a new one each recomposition would restart the
                // field's own updates.)
                if (rename)
                    OutlinedTextField(
                        draft.value,
                        {
                            draft.value = it
                            failure.value = null
                        },
                        Modifier.fillMaxWidth().testTag("tmux name"),
                        label = { Text(stringResource(R.string.desktop_name)) },
                        singleLine = true,
                        isError = problem != null,
                        supportingText = { Text(problem.orEmpty()) },
                    )
                failure.value?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            }
        },
        confirmButton = {
            TextButton(
                onClick = act(owner, manage, draft.value, scope, pending, failure, onDismiss),
                // (Even unchanged: a rename turns tmux's automatic renaming off.)
                enabled = problem == null && !pending.value,
                colors =
                    if (rename) ButtonDefaults.textButtonColors()
                    else
                        ButtonDefaults.textButtonColors(
                            contentColor = MaterialTheme.colorScheme.error,
                        ),
            ) {
                Text(
                    if (pending.value) stringResource(R.string.desktop_working)
                    else if (rename) stringResource(R.string.desktop_rename)
                    else stringResource(R.string.desktop_kill),
                )
            }
        },
        dismissButton = {
            TextButton(onClick = close, enabled = !pending.value) {
                Text(stringResource(UiR.string.cancel))
            }
        },
    )
}

/**
 * Sends the edit and waits: the edit, and the closing of the tiles that showed what it ended, run
 * on the workspace's scope (runTmux), so this dialog leaving loses neither.
 */
private fun act(
    owner: WorkspaceCommands,
    manage: TmuxManage,
    name: String,
    scope: CoroutineScope,
    pending: MutableState<Boolean>,
    failure: MutableState<String?>,
    onDismiss: () -> Unit,
): () -> Unit = {
    pending.value = true
    failure.value = null
    scope.launch {
        val problem =
            try {
                owner.runTmux(manage, name).await()
            } finally {
                pending.value = false
            }
        if (problem == null) onDismiss() else failure.value = problem
    }
}

internal val TmuxManageKind.labelId: Int
    get() =
        when (this) {
            TmuxManageKind.RENAME_WINDOW -> R.string.desktop_rename_window_menu
            TmuxManageKind.RENAME_SESSION -> R.string.desktop_rename_session_menu
            TmuxManageKind.KILL_PANE -> R.string.desktop_kill_pane_menu
            TmuxManageKind.KILL_WINDOW -> R.string.desktop_kill_window_menu
            TmuxManageKind.KILL_SESSION -> R.string.desktop_kill_session_menu
        }

internal fun Resources.tmuxKillWording(manage: TmuxManage, tiles: Int): Pair<String, String> =
    when (manage.kind) {
        TmuxManageKind.KILL_PANE ->
            getString(R.string.desktop_kill_this_pane) to
                getString(R.string.desktop_kill_pane_warning)
        TmuxManageKind.KILL_SESSION ->
            (if (manage.target.isEmpty()) getString(R.string.desktop_kill_this_session)
            else getString(R.string.desktop_kill_named_session, manage.target)) to
                getQuantityString(R.plurals.desktop_kill_session_warning, tiles, tiles)
        else ->
            (if (manage.target.isEmpty()) getString(R.string.desktop_kill_this_window)
            else getString(R.string.desktop_kill_named_window, manage.target)) to
                getString(R.string.desktop_kill_window_warning)
    }
