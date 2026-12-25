package com.tntmux.feature.sessions

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextReplacement
import com.tntmux.core.connections.HostKeyFailureState
import com.tntmux.core.connections.SessionFailureKind
import com.tntmux.core.connections.SessionSummary
import com.tntmux.core.connections.SessionTrustHardFail
import com.tntmux.core.connections.TrustPromptState
import com.tntmux.core.connections.WindowList
import com.tntmux.core.connections.WindowSummary
import com.tntmux.core.testing.ComposeHostTest
import com.tntmux.core.ui.HostTrustUi
import com.tntmux.core.ui.UiMessage
import com.tntmux.ffi.HostKeyFirstContact
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.LooperMode

/** Real Compose semantics/actions on one pinned, offline local Android runtime. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37], qualifiers = "w411dp-h891dp")
@GraphicsMode(GraphicsMode.Mode.LEGACY)
@LooperMode(LooperMode.Mode.PAUSED)
class SessionListScreenTest : ComposeHostTest() {
    @Test
    fun sessionsRenderRefreshAndRetryWithoutExposingAnotherHostsStaleState() {
        val work = SessionSummary(7uL, "work", 1u, 0u, "2026-10-11")
        val calls = mutableListOf<String>()
        val opened = mutableListOf<SessionSummary>()
        val onOpen = mutableStateOf<(SessionSummary) -> Unit>({ opened += it })
        val state = sessions(SessionListUiState.Loading, calls, opened, onOpen)
        compose.onNodeWithContentDescription("Loading sessions").assertIsDisplayed()
        compose.onNodeWithText("Refresh").assertIsNotEnabled()
        compose.runOnIdle {
            state.value =
                SessionListUiState.Failed(
                    alpha,
                    SessionFailureKind.CONNECTION,
                    UiMessage.Literal("Connection failed"),
                )
        }
        compose.onNodeWithText("Connection failed").assertIsDisplayed()
        compose.onNodeWithText("Retry").performClick()
        compose.runOnIdle { state.value = SessionListUiState.Content(alpha, emptyList()) }
        compose.onNodeWithText("No tmux sessions").assertIsDisplayed()
        compose.onNodeWithText("Refresh").performClick()
        val content =
            SessionListUiState.Content(alpha, listOf(work), refreshError = "Refresh failed")
        compose.runOnIdle { state.value = content }
        compose.onNodeWithText("work").assertIsDisplayed()
        compose.onNodeWithText("1 window • Detached").assertIsDisplayed()
        compose.onNodeWithText("Created 2026-10-11").assertIsDisplayed()
        compose
            .onNodeWithContentDescription("Session work, 1 window, Detached, Created 2026-10-11")
            .performClick()
        // A replaced route callback receives the next tap; the card never keeps a stale one.
        val reopened = mutableListOf<SessionSummary>()
        compose.runOnIdle { onOpen.value = { reopened += it } }
        compose
            .onNodeWithContentDescription("Session work, 1 window, Detached, Created 2026-10-11")
            .performClick()
        compose.runOnIdle {
            assertEquals(listOf(work), reopened)
            onOpen.value = { opened += it }
        }
        compose.onNodeWithText("Dismiss").performClick()
        compose.runOnIdle {
            assertEquals(listOf(work), opened)
            assertEquals(listOf("retry", "refresh", "dismiss"), calls)
            state.value = content.copy(refreshing = true, refreshError = null)
        }
        compose.onNodeWithText("Refresh").assertIsNotEnabled()
        compose.onNodeWithText("Refresh failed").assertDoesNotExist()
        compose.onNodeWithText("work").assertIsDisplayed()
        // Other tmux clients must be represented accurately, including TalkBack
        // descriptions, rather than leaving a previously detached row stale.
        for ((attached, label) in listOf(1u to "1 client attached", 2u to "2 clients attached")) {
            compose.runOnIdle {
                state.value =
                    content.copy(
                        sessions = listOf(work.copy(attached = attached)),
                        refreshError = null,
                    )
            }
            compose.onNodeWithText("1 window • $label").assertIsDisplayed()
            compose
                .onNodeWithContentDescription("Session work, 1 window, $label, Created 2026-10-11")
                .assertIsDisplayed()
            compose
                .onNodeWithContentDescription(
                    "Session work, 1 window, Detached, Created 2026-10-11",
                )
                .assertDoesNotExist()
        }
        compose.runOnIdle {
            state.value = content.copy(sessions = listOf(work.copy(createdAt = null)))
        }
        compose.onNodeWithText("Created time unavailable").assertIsDisplayed()
        // Every foreign-host state must be hidden, not just successful results.
        val contact =
            HostKeyFirstContact(
                "beta.tail",
                2222u,
                "ssh-ed25519",
                "SHA256:other",
                "ssh-ed25519 AAAA",
                emptyList(),
            )
        val foreign =
            listOf(
                content.copy(host = beta),
                SessionListUiState.Failed(
                    beta,
                    SessionFailureKind.AUTHENTICATION,
                    UiMessage.Literal("Other host failure"),
                ),
                SessionListUiState.TrustPrompt(beta, contact),
                SessionListUiState.TrustHardFail(
                    beta,
                    SessionTrustHardFail(
                        "beta.tail",
                        2222u,
                        "ssh-ed25519",
                        emptyList(),
                        "SHA256:other",
                        false,
                    ),
                ),
            )
        for (other in foreign) {
            compose.runOnIdle { state.value = other }
            compose.onNodeWithContentDescription("Loading sessions").assertIsDisplayed()
            compose.onNodeWithText("work").assertDoesNotExist()
            compose.onNodeWithText("Other host failure").assertDoesNotExist()
            compose.onNodeWithText("Pin & connect").assertDoesNotExist()
            compose.onNodeWithText("Host key mismatch").assertDoesNotExist()
        }
        compose.onNodeWithContentDescription("Back to hosts").performClick()
        compose.runOnIdle {
            assertEquals("back", calls.last())
            assertEquals(listOf(work), opened)
        }
    }

    @Test
    fun emptyAndPopulatedSessionsSupportCreatingSessionsWindowsAndHeaderMenu() {
        val noUserHost = alpha.copy(user = null)
        val editor = WindowSummary(10uL, 0u, "editor", active = true, name = "editor")
        val logs = WindowSummary(11uL, 1u, "logs", active = false, name = "logs")
        val work =
            SessionSummary(
                7uL,
                "work",
                2u,
                1u,
                "2026-10-11",
                windowList = WindowList(listOf(editor, logs)),
            )
        val state =
            mutableStateOf<SessionListUiState>(SessionListUiState.Content(noUserHost, emptyList()))
        val actionPending = mutableStateOf(false)
        val actionError = mutableStateOf<String?>(null)
        val signIn = mutableStateOf<String?>(null)
        val openWindowIds = mutableStateOf(setOf(10uL))
        val events = mutableListOf<String>()

        content {
            MaterialTheme {
                SessionListScreen(
                    host = noUserHost,
                    state = state.value,
                    onBack = { events += "back" },
                    onRefresh = { events += "refresh" },
                    onRetry = { events += "retry" },
                    onDismissRefreshError = { events += "dismiss-refresh" },
                    onOpenSession = { events += "open-session:${it.id}" },
                    onOpenWindow = { session, window ->
                        events += "open-window:${session.id}:${window.id}"
                    },
                    onCreateSession = { name -> events += "create-session:$name" },
                    onCreateWindow = { session, name ->
                        events += "create-window:${session.id}:$name"
                    },
                    openWindowIds = { openWindowIds.value },
                    actionPending = actionPending.value,
                    actionError = actionError.value,
                    onDismissActionError = {
                        events += "dismiss-action"
                        actionError.value = null
                    },
                    onHostSettings = { events += "host-keys" },
                    onEditHost = { events += "edit-host" },
                    onChooseAnotherHost = { events += "choose-another-host" },
                    signIn = signIn.value,
                    trustUi = signInOnlyTrustUi,
                )
            }
        }

        // Endpoint without a username omits the empty "null@" prefix.
        compose.onNodeWithText("alpha.tail:22").assertIsDisplayed()
        // Empty host state offers creating the first tmux session inline.
        compose.onNodeWithText("No tmux sessions").assertIsDisplayed()
        compose.onNodeWithText("+ New session…").performClick()
        compose.onNodeWithText("Create session").assertIsNotEnabled()
        compose.onNodeWithText("Session name").performTextReplacement("bad:name")
        compose.onNodeWithText("Session names cannot contain : or .").assertIsDisplayed()
        compose.onNodeWithText("Create session").assertIsNotEnabled()
        compose.onNodeWithText("Cancel").performClick()
        compose.onNodeWithText("Session name").assertDoesNotExist()
        compose.onNodeWithText("+ New session…").performClick()
        compose.onNodeWithText("Session name").performTextReplacement("dev")
        compose.onNodeWithText("Create session").assertIsEnabled().performClick()
        compose.runOnIdle { assertEquals(listOf("create-session:dev"), events) }

        // Populated host shows + New session… at the top, inline windows with Open/Current badges,
        // and + New window inside each session card.
        compose.runOnIdle { state.value = SessionListUiState.Content(noUserHost, listOf(work)) }
        compose.onNodeWithText("editor").assertIsDisplayed()
        compose.onNodeWithText("Open").assertIsDisplayed()
        compose.onNodeWithText("logs").assertIsDisplayed()
        compose.onNodeWithTag("Pick window 10").performClick()
        compose.onNodeWithTag("Pick window 11").performClick()
        compose.onNodeWithText("+ New window").performClick()
        compose.onNodeWithText("Window name (optional)").performTextReplacement("tests")
        compose.onNodeWithText("Create window").performClick()
        compose.runOnIdle {
            assertEquals(
                listOf("open-window:7:10", "open-window:7:11", "create-window:7:tests"),
                events.takeLast(3),
            )
            // When window 10 is no longer open, its active badge shows Current window.
            openWindowIds.value = emptySet()
        }
        compose.onNodeWithText("Current window").assertIsDisplayed()

        // Action pending disables Refresh and shows progress plus any Tailscale sign-in prompt.
        compose.runOnIdle {
            actionPending.value = true
            signIn.value = "https://login.tailscale.example/check"
        }
        compose.onNodeWithContentDescription("Opening tile").assertIsDisplayed()
        compose.onNodeWithText("Refresh").assertIsNotEnabled()
        compose.onNodeWithText("Sign in: https://login.tailscale.example/check").assertIsDisplayed()
        compose.runOnIdle {
            actionPending.value = false
            signIn.value = null
            actionError.value = "Target already open"
        }
        compose.onNodeWithText("Target already open").assertIsDisplayed()
        compose.onNodeWithText("Dismiss").performClick()
        compose.onNodeWithText("Target already open").assertDoesNotExist()

        // Header overflow exposes Edit host, Host keys, and Choose another host.
        compose.onNodeWithContentDescription("More options").performClick()
        compose.onNodeWithText("Edit host").performClick()
        compose.onNodeWithContentDescription("More options").performClick()
        compose.onNodeWithText("Host keys").performClick()
        compose.onNodeWithContentDescription("More options").performClick()
        compose.onNodeWithText("Choose another host").performClick()

        // Failure state also offers Edit host inline so misconfigured credentials are 1 tap away.
        compose.runOnIdle {
            state.value =
                SessionListUiState.Failed(
                    noUserHost,
                    SessionFailureKind.AUTHENTICATION,
                    UiMessage.Literal("Auth failed"),
                )
        }
        compose.onNodeWithText("Edit host").performClick()
        compose.runOnIdle {
            assertEquals(
                listOf(
                    "dismiss-action",
                    "edit-host",
                    "host-keys",
                    "choose-another-host",
                    "edit-host",
                ),
                events.takeLast(5),
            )
        }
    }

    private fun sessions(
        initial: SessionListUiState,
        calls: MutableList<String>,
        opened: MutableList<SessionSummary>,
        onOpen: MutableState<(SessionSummary) -> Unit> = mutableStateOf({ opened += it }),
    ): MutableState<SessionListUiState> {
        val state = mutableStateOf(initial)
        content {
            MaterialTheme {
                SessionListScreen(
                    host = alpha,
                    state = state.value,
                    onBack = { calls += "back" },
                    onRefresh = { calls += "refresh" },
                    onRetry = { calls += "retry" },
                    onDismissRefreshError = { calls += "dismiss" },
                    onOpenSession = onOpen.value,
                    onAcceptHostKey = { calls += "accept" },
                    onCancelHostKey = { calls += "cancel" },
                    onHostSettings = { calls += "settings" },
                    trustUi = unusedTrustUi,
                )
            }
        }
        return state
    }
}

private val unusedTrustUi =
    object : HostTrustUi {
        @androidx.compose.runtime.Composable
        override fun firstContact(
            state: TrustPromptState,
            onAccept: () -> Unit,
            onCancel: () -> Unit,
        ) = error("Unexpected trust prompt")

        @androidx.compose.runtime.Composable
        override fun hardFailure(
            state: HostKeyFailureState,
            onBack: () -> Unit,
            onHostSettings: () -> Unit,
        ) = error("Unexpected host key failure")

        @androidx.compose.runtime.Composable
        override fun signIn(url: String, modifier: Modifier): Unit =
            error("Unexpected sign-in prompt")
    }

private val signInOnlyTrustUi =
    object : HostTrustUi {
        @androidx.compose.runtime.Composable
        override fun firstContact(
            state: TrustPromptState,
            onAccept: () -> Unit,
            onCancel: () -> Unit,
        ) = error("Unexpected trust prompt")

        @androidx.compose.runtime.Composable
        override fun hardFailure(
            state: HostKeyFailureState,
            onBack: () -> Unit,
            onHostSettings: () -> Unit,
        ) = error("Unexpected host key failure")

        @androidx.compose.runtime.Composable
        override fun signIn(url: String, modifier: Modifier) {
            Text("Sign in: $url", modifier = modifier)
        }
    }
