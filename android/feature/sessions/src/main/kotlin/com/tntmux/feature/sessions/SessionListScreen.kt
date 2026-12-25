package com.tntmux.feature.sessions

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.tntmux.core.connections.HostKeyFailureState
import com.tntmux.core.connections.SessionSummary
import com.tntmux.core.connections.TrustPromptState
import com.tntmux.core.connections.WindowSummary
import com.tntmux.core.connections.targetNameProblem
import com.tntmux.core.model.SavedHost
import com.tntmux.core.ui.DrawerIcons
import com.tntmux.core.ui.HostTrustUi
import com.tntmux.core.ui.R as UiR
import com.tntmux.core.ui.RouteScaffold
import com.tntmux.core.ui.attachedText
import com.tntmux.core.ui.described
import com.tntmux.core.ui.localized
import com.tntmux.core.ui.windowsText

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SessionListScreen(
    host: SavedHost,
    state: SessionListUiState,
    onBack: () -> Unit,
    onRefresh: () -> Unit,
    onRetry: () -> Unit,
    onDismissRefreshError: () -> Unit,
    onDone: (() -> Unit)? = null,
    onOpenSession: ((SessionSummary) -> Unit)? = null,
    onOpenWindow: ((SessionSummary, WindowSummary) -> Unit)? = null,
    onCreateSession: ((String) -> Unit)? = null,
    onCreateWindow: ((SessionSummary, String) -> Unit)? = null,
    windowsForSession: (SessionSummary) -> List<WindowSummary> = { it.windowList },
    openWindowIds: (SessionSummary) -> Set<ULong> = { emptySet() },
    actionPending: Boolean = false,
    actionError: String? = null,
    onDismissActionError: () -> Unit = {},
    onAcceptHostKey: () -> Unit = {},
    onCancelHostKey: () -> Unit = {},
    onHostSettings: () -> Unit = {},
    onEditHost: (() -> Unit)? = null,
    onChooseAnotherHost: (() -> Unit)? = null,
    /** A Tailscale check-mode link while this host's login is held. */
    signIn: String? = null,
    trustUi: HostTrustUi,
) {
    val visibleState = state.visibleFor(host)
    var menu by remember { mutableStateOf(false) }
    val user = host.user?.takeIf { it.isNotBlank() }
    val endpoint =
        if (user != null)
            stringResource(R.string.sessions_host_endpoint, user, host.address, host.port)
        else stringResource(R.string.sessions_host_endpoint_no_user, host.address, host.port)
    RouteScaffold(
        title = host.displayName,
        subtitle = endpoint,
        onBack = onBack,
        backContentDescription = stringResource(UiR.string.back_to_hosts),
        onDone = onDone,
        actions = {
            TextButton(
                onClick = onRefresh,
                contentPadding = PaddingValues(horizontal = 8.dp),
                enabled =
                    !actionPending &&
                        visibleState !is SessionListUiState.Loading &&
                        (visibleState !is SessionListUiState.Content || !visibleState.refreshing),
            ) {
                Text(stringResource(UiR.string.refresh))
            }
            if (onEditHost != null || onChooseAnotherHost != null) {
                Box {
                    IconButton(
                        onClick = { menu = true },
                        modifier =
                            Modifier.described(stringResource(R.string.sessions_more_options)),
                    ) {
                        Icon(DrawerIcons.More, contentDescription = null)
                    }
                    DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                        if (onEditHost != null) {
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.sessions_edit_host)) },
                                onClick = {
                                    menu = false
                                    onEditHost()
                                },
                            )
                        }
                        DropdownMenuItem(
                            text = { Text(stringResource(UiR.string.host_keys)) },
                            onClick = {
                                menu = false
                                onHostSettings()
                            },
                        )
                        if (onChooseAnotherHost != null) {
                            HorizontalDivider()
                            DropdownMenuItem(
                                text = {
                                    Text(stringResource(R.string.sessions_choose_another_host))
                                },
                                onClick = {
                                    menu = false
                                    onChooseAnotherHost()
                                },
                            )
                        }
                    }
                }
            }
        },
    ) {
        Column(modifier = Modifier.fillMaxSize()) {
            if (actionPending) {
                LinearProgressIndicator(
                    modifier =
                        Modifier.fillMaxWidth()
                            .described(stringResource(R.string.sessions_opening_tile)),
                )
            }

            actionError?.let { error ->
                Card(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            error,
                            color = MaterialTheme.colorScheme.error,
                            modifier = Modifier.weight(1f),
                        )
                        TextButton(onClick = onDismissActionError) {
                            Text(stringResource(UiR.string.dismiss))
                        }
                    }
                }
            }

            when (visibleState) {
                SessionListUiState.Loading ->
                    Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        Column(
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(16.dp),
                        ) {
                            CircularProgressIndicator(
                                modifier =
                                    Modifier.described(stringResource(UiR.string.loading_sessions)),
                            )
                            if (signIn != null)
                                trustUi.signIn(signIn, Modifier.padding(horizontal = 24.dp))
                        }
                    }
                is SessionListUiState.Failed ->
                    SessionErrorState(
                        message = visibleState.message.localized(),
                        onRetry = onRetry,
                        onEditHost = onEditHost,
                    )
                is SessionListUiState.Content ->
                    Column(Modifier.fillMaxSize()) {
                        // A refresh or create that has to reconnect can be held the same way; kept
                        // outside the list so a long list's scroll position never hides it.
                        if ((visibleState.refreshing || actionPending) && signIn != null) {
                            trustUi.signIn(
                                signIn,
                                Modifier.fillMaxWidth()
                                    .padding(horizontal = 24.dp, vertical = 12.dp),
                            )
                        }
                        PullToRefreshBox(
                            isRefreshing = visibleState.refreshing,
                            onRefresh = { if (!actionPending) onRefresh() },
                            modifier = Modifier.fillMaxWidth().weight(1f),
                        ) {
                            LazyColumn(
                                modifier =
                                    Modifier.fillMaxSize()
                                        .described(stringResource(R.string.sessions_session_list)),
                                contentPadding = PaddingValues(12.dp),
                                verticalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                if (visibleState.refreshError != null) {
                                    item(key = "refresh-error") {
                                        Card(modifier = Modifier.fillMaxWidth()) {
                                            Row(
                                                modifier = Modifier.fillMaxWidth().padding(12.dp),
                                                verticalAlignment = Alignment.CenterVertically,
                                            ) {
                                                Text(
                                                    visibleState.refreshError,
                                                    color = MaterialTheme.colorScheme.error,
                                                    modifier = Modifier.weight(1f),
                                                )
                                                TextButton(onClick = onDismissRefreshError) {
                                                    Text(stringResource(UiR.string.dismiss))
                                                }
                                            }
                                        }
                                    }
                                }

                                if (visibleState.sessions.isEmpty()) {
                                    item(key = "empty") {
                                        Card(modifier = Modifier.fillMaxWidth()) {
                                            Column(
                                                modifier = Modifier.padding(18.dp),
                                                verticalArrangement = Arrangement.spacedBy(8.dp),
                                            ) {
                                                Text(
                                                    stringResource(
                                                        R.string.sessions_no_tmux_sessions,
                                                    ),
                                                    style = MaterialTheme.typography.titleMedium,
                                                )
                                                Text(
                                                    stringResource(
                                                        if (onCreateSession != null)
                                                            R.string.sessions_empty_create_hint
                                                        else R.string.sessions_create_session_hint,
                                                    ),
                                                    color =
                                                        MaterialTheme.colorScheme.onSurfaceVariant,
                                                )
                                                if (onCreateSession != null) {
                                                    TargetNameForm(
                                                        openLabel =
                                                            stringResource(
                                                                R.string
                                                                    .sessions_new_session_action,
                                                            ),
                                                        fieldLabel =
                                                            stringResource(
                                                                R.string.sessions_session_name,
                                                            ),
                                                        confirmLabel =
                                                            stringResource(
                                                                R.string.sessions_create_session,
                                                            ),
                                                        enabled = !actionPending,
                                                        problem = { name ->
                                                            targetNameProblem(
                                                                name,
                                                                session = true,
                                                                existing = emptyList(),
                                                            )
                                                        },
                                                        onCreate = onCreateSession,
                                                        prominent = true,
                                                    )
                                                }
                                            }
                                        }
                                    }
                                } else {
                                    if (onCreateSession != null) {
                                        item(key = "new-session") {
                                            val existingNames =
                                                remember(visibleState.sessions) {
                                                    visibleState.sessions.map { it.displayName }
                                                }
                                            TargetNameForm(
                                                openLabel =
                                                    stringResource(
                                                        R.string.sessions_new_session_action,
                                                    ),
                                                fieldLabel =
                                                    stringResource(R.string.sessions_session_name),
                                                confirmLabel =
                                                    stringResource(
                                                        R.string.sessions_create_session,
                                                    ),
                                                enabled = !actionPending,
                                                problem = { name ->
                                                    targetNameProblem(
                                                        name,
                                                        session = true,
                                                        existing = existingNames,
                                                    )
                                                },
                                                onCreate = onCreateSession,
                                                prominent = true,
                                            )
                                        }
                                    }
                                    items(visibleState.sessions, key = { "session:${it.id}" }) {
                                        session ->
                                        SessionCard(
                                            session = session,
                                            windows =
                                                if (onOpenWindow != null) windowsForSession(session)
                                                else emptyList(),
                                            openIds = openWindowIds(session),
                                            enabled = !actionPending,
                                            onOpenSession = onOpenSession,
                                            onOpenWindow = onOpenWindow,
                                            onCreateWindow = onCreateWindow,
                                        )
                                    }
                                }
                            }
                        }
                    }
                is SessionListUiState.TrustPrompt -> {
                    Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        Text(stringResource(R.string.sessions_verify_host))
                    }
                    trustUi.firstContact(
                        state = TrustPromptState(visibleState.contact),
                        onAccept = onAcceptHostKey,
                        onCancel = onCancelHostKey,
                    )
                }
                is SessionListUiState.TrustHardFail ->
                    trustUi.hardFailure(
                        state =
                            HostKeyFailureState(
                                host = visibleState.failure.host,
                                port = visibleState.failure.port,
                                algorithm = visibleState.failure.algorithm,
                                expected = visibleState.failure.expected,
                                presented = visibleState.failure.presented,
                                revoked = visibleState.failure.revoked,
                            ),
                        onBack = onBack,
                        onHostSettings = onHostSettings,
                    )
            }
        }
    }
}

private fun SessionListUiState.visibleFor(host: SavedHost): SessionListUiState =
    when (this) {
        SessionListUiState.Loading -> this
        is SessionListUiState.Content -> if (this.host == host) this else SessionListUiState.Loading
        is SessionListUiState.Failed -> if (this.host == host) this else SessionListUiState.Loading
        is SessionListUiState.TrustPrompt ->
            if (this.host == host) this else SessionListUiState.Loading
        is SessionListUiState.TrustHardFail ->
            if (this.host == host) this else SessionListUiState.Loading
    }

@Composable
private fun SessionErrorState(
    message: String,
    onRetry: () -> Unit,
    onEditHost: (() -> Unit)?,
) {
    Column(
        modifier = Modifier.fillMaxSize().padding(24.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(
            stringResource(R.string.sessions_load_failed),
            style = MaterialTheme.typography.titleLarge,
        )
        Text(message, modifier = Modifier.padding(vertical = 12.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = onRetry) { Text(stringResource(UiR.string.retry)) }
            if (onEditHost != null) {
                TextButton(onClick = onEditHost) {
                    Text(stringResource(R.string.sessions_edit_host))
                }
            }
        }
    }
}

@Composable
private fun SessionCard(
    session: SessionSummary,
    windows: List<WindowSummary>,
    openIds: Set<ULong>,
    enabled: Boolean,
    onOpenSession: ((SessionSummary) -> Unit)?,
    onOpenWindow: ((SessionSummary, WindowSummary) -> Unit)?,
    onCreateWindow: ((SessionSummary, String) -> Unit)?,
) {
    val windowsText = LocalResources.current.windowsText(session.windows)
    val attached = LocalResources.current.attachedText(session.attached)
    val created =
        session.createdAt?.let { stringResource(R.string.sessions_created_at, it) }
            ?: stringResource(R.string.sessions_created_unknown)
    val headerDescription =
        stringResource(
            R.string.sessions_session_description,
            session.displayName,
            windowsText,
            attached,
            created,
        )
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.fillMaxWidth()) {
            val headerModifier =
                Modifier.fillMaxWidth()
                    .let {
                        if (onOpenSession != null)
                            it.clickable(enabled = enabled) { onOpenSession(session) }
                        else it
                    }
                    .described(headerDescription)
                    .padding(16.dp)
            Column(modifier = headerModifier) {
                Text(session.displayName, style = MaterialTheme.typography.titleMedium)
                Text(stringResource(R.string.sessions_session_details, windowsText, attached))
                Text(
                    created,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (windows.isNotEmpty() || onCreateWindow != null) {
                HorizontalDivider(modifier = Modifier.padding(horizontal = 12.dp))
                Column(
                    modifier =
                        Modifier.fillMaxWidth()
                            .padding(start = 12.dp, end = 12.dp, top = 4.dp, bottom = 8.dp),
                ) {
                    windows.forEach { window ->
                        key(window.id) {
                            val isOpen = window.id in openIds
                            Row(
                                modifier =
                                    Modifier.fillMaxWidth()
                                        .heightIn(min = 48.dp)
                                        .clickable(enabled = enabled && onOpenWindow != null) {
                                            onOpenWindow?.invoke(session, window)
                                        }
                                        .testTag("Pick window ${window.id}")
                                        .padding(horizontal = 4.dp, vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Icon(
                                    if (isOpen) DrawerIcons.Check else DrawerIcons.Add,
                                    contentDescription = null,
                                    modifier = Modifier.size(18.dp),
                                    tint = MaterialTheme.colorScheme.primary,
                                )
                                Spacer(Modifier.width(12.dp))
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        window.displayName,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    val detail =
                                        when {
                                            isOpen -> stringResource(R.string.sessions_window_open)
                                            window.active ->
                                                stringResource(R.string.sessions_current_window)
                                            else -> null
                                        }
                                    detail?.let {
                                        Text(
                                            it,
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }
                                }
                            }
                        }
                    }
                    if (onCreateWindow != null) {
                        TargetNameForm(
                            openLabel = stringResource(UiR.string.new_window),
                            fieldLabel = stringResource(R.string.sessions_window_name_optional),
                            confirmLabel = stringResource(R.string.sessions_create_window),
                            enabled = enabled,
                            problem = { name ->
                                targetNameProblem(name, session = false, existing = emptyList())
                            },
                            onCreate = { name -> onCreateWindow(session, name) },
                            prominent = false,
                        )
                    }
                }
            }
        }
    }
}

/** An inline name field revealed by a button; [problem] mirrors the core's checks. */
@Composable
private fun TargetNameForm(
    openLabel: String,
    fieldLabel: String,
    confirmLabel: String,
    enabled: Boolean,
    problem: (String) -> String?,
    onCreate: (String) -> Unit,
    prominent: Boolean,
) {
    var naming by rememberSaveable { mutableStateOf(false) }
    var name by rememberSaveable { mutableStateOf("") }
    if (!naming) {
        if (prominent) {
            FilledTonalButton(
                onClick = { naming = true },
                enabled = enabled,
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
            ) {
                Text(openLabel)
            }
        } else {
            TextButton(onClick = { naming = true }, enabled = enabled) { Text(openLabel) }
        }
        return
    }
    // Explain a problem only once something is typed; an empty optional name is valid.
    val issue = problem(name)?.takeIf { name.isNotEmpty() }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedTextField(
            value = name,
            onValueChange = { name = it },
            label = { Text(fieldLabel) },
            singleLine = true,
            isError = issue != null,
            supportingText = issue?.let { { Text(it) } },
            modifier = Modifier.fillMaxWidth(),
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            TextButton(
                onClick = {
                    naming = false
                    name = ""
                },
            ) {
                Text(stringResource(UiR.string.cancel))
            }
            Button(
                onClick = { onCreate(name) },
                enabled = enabled && problem(name) == null,
            ) {
                Text(confirmLabel)
            }
        }
    }
}
