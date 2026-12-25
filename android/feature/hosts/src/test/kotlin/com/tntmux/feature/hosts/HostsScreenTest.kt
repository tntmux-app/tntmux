package com.tntmux.feature.hosts

import android.content.ClipboardManager
import android.content.Context
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.autofill.ContentType
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.text.AnnotatedString
import com.tntmux.core.discovery.DeviceSuggestion
import com.tntmux.core.keyvault.DeviceKeyInfo
import com.tntmux.core.keyvault.KeyStorage
import com.tntmux.core.model.AuthFlavor
import com.tntmux.core.model.HostDraft
import com.tntmux.core.model.HostField
import com.tntmux.core.model.SavedHost
import com.tntmux.core.testing.ComposeHostTest
import com.tntmux.core.ui.R as UiR
import com.tntmux.core.ui.UiMessage
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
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
class HostsScreenTest : ComposeHostTest() {
    @Test
    fun hostLoadingFailureAndRetryPreserveTheReportedError() {
        val state = mutableStateOf<HostsUiState>(HostsUiState.Loading)
        var retries = 0
        content {
            MaterialTheme {
                HostsScreen(
                    state = state.value,
                    onRetry = { retries++ },
                    onSubmitHost = { error("Unexpected save") },
                    onToggleFavorite = { error("Unexpected favorite") },
                    onDeleteHost = { error("Unexpected delete") },
                    onDiscover = { error("Unexpected discovery") },
                    onSaveToken = { error("Unexpected token save") },
                    onClearToken = { error("Unexpected token removal") },
                    onDismissNotice = { error("Unexpected notice dismissal") },
                    keyPicker = unusedKeyPicker,
                )
            }
        }
        compose.onNodeWithContentDescription("Loading hosts").assertIsDisplayed()
        compose.onNodeWithText("Retry").assertDoesNotExist()
        compose.runOnIdle {
            state.value = HostsUiState.Failed(UiMessage.Literal("Disk read failed"))
        }
        compose.onNodeWithContentDescription("Loading hosts").assertDoesNotExist()
        compose.onNodeWithText("Disk read failed").assertIsDisplayed()
        compose.onNodeWithText("Retry").performClick()
        compose.runOnIdle { assertEquals(1, retries) }
        // Retry belongs to the owner; the screen must not silently hide failure.
        compose.onNodeWithText("Disk read failed").assertIsDisplayed()
    }

    @Test
    fun readyHostActionsKeepTheirExactHostAndDiscoveryState() {
        val events = mutableListOf<Pair<String, SavedHost>>()
        var discovers = 0
        var dismissals = 0
        val ready =
            HostsUiState.Ready(
                listOf(alpha),
                emptyList(),
                false,
                notice = UiMessage.Resource(R.string.hosts_added),
            )
        val state =
            hosts(
                ready,
                onOpen = { events += "sessions" to it },
                onSettings = { events += "keys" to it },
                onFavorite = { events += "favorite" to it },
                onDiscover = { discovers++ },
                onDismiss = { dismissals++ },
                openTileCounts = mapOf(alpha.id to 2),
            )
        compose.onNodeWithText("Connections").assertIsDisplayed()
        compose.onNodeWithText("tim@alpha.tail:22").assertIsDisplayed()
        compose.onNodeWithText("Tailscale SSH").assertIsDisplayed()
        compose.onNodeWithText("2 open").assertIsDisplayed()
        compose
            .onNodeWithContentDescription("Open sessions for Alpha")
            .assert(
                SemanticsMatcher.expectValue(
                    SemanticsProperties.StateDescription,
                    "2 open, tim@alpha.tail:22, Tailscale SSH",
                ),
            )
            .performClick()
        compose.onNodeWithContentDescription("More options for Alpha").performClick()
        compose.onNodeWithText("Host keys").performClick()
        compose.onNodeWithContentDescription("More options for Alpha").performClick()
        compose.onNodeWithText("Favorite").performClick()
        compose.onNodeWithText("Discover").performClick()
        compose.onNodeWithText("Dismiss").performClick()
        compose.runOnIdle {
            assertEquals(listOf("sessions" to alpha, "keys" to alpha, "favorite" to alpha), events)
            assertEquals(1, discovers)
            assertEquals(1, dismissals)
            state.value =
                ready.copy(hosts = listOf(beta), discovery = DiscoveryUi.Loading, notice = null)
        }
        compose.onNodeWithContentDescription("Open sessions for Alpha").assertDoesNotExist()
        compose.onNodeWithText("other@beta.tail:2222").assertIsDisplayed()
        compose.onNodeWithText("2 open").assertDoesNotExist()
        compose.onNodeWithContentDescription("More options for Beta").performClick()
        compose.onNodeWithText("Unfavorite").performClick()
        compose.onNodeWithContentDescription("Open sessions for Beta").performClick()
        compose.onNodeWithText("Discover").assertIsNotEnabled()
        compose.onNodeWithContentDescription("Discovering tailnet devices").assertIsDisplayed()
        compose.onNodeWithText("Dismiss").assertDoesNotExist()
        compose.runOnIdle {
            assertEquals(listOf("favorite" to beta, "sessions" to beta), events.takeLast(2))
            state.value =
                ready.copy(
                    discovery = DiscoveryUi.Failed(UiMessage.Literal("Tailnet request failed")),
                    notice = null,
                )
        }
        compose.onNodeWithText("Tailnet request failed").assertIsDisplayed()
        compose.onNodeWithText("Discover").assertIsEnabled()
        compose.onNodeWithText("Settings").assertDoesNotExist()
        // A rejected token offers replacing it, in its dialog.
        compose.runOnIdle {
            state.value =
                ready.copy(
                    discovery =
                        DiscoveryUi.Failed(
                            UiMessage.Literal("Token rejected"),
                            replaceToken = true,
                        ),
                    notice = null,
                )
        }
        compose.onNodeWithText("Settings").performClick()
        compose.onNodeWithText("Tailscale API token").assertIsDisplayed()
    }

    @Test
    fun hostEditorWiresExactDraftValidationFailureAndSingleFlightSave() {
        val drafts = mutableListOf<HostDraft>()
        val saved = CompletableDeferred<SaveResult>()
        var outcome: suspend (HostDraft) -> SaveResult = {
            SaveResult.Failed(
                UiMessage.Literal("Duplicate address"),
                mapOf(HostField.ADDRESS to "Already saved"),
            )
        }
        hosts(
            HostsUiState.Ready(emptyList(), emptyList(), false),
            onSave = {
                drafts += it
                outcome(it)
            },
        )
        compose.onNodeWithText("No hosts yet").assertIsDisplayed()
        compose.onNodeWithText("Add host").performClick()
        compose.onNodeWithText("Save").performClick()
        compose.onNodeWithText("SSH user is required on Android").assertExists()
        compose.runOnIdle { assertTrue(drafts.isEmpty()) }
        compose.onNodeWithText("Name").performTextReplacement("Work")
        compose.onNodeWithText("Host or MagicDNS name").performTextReplacement("work.tail")
        compose.onNodeWithText("SSH port").performTextReplacement("2222")
        compose.onNodeWithText("SSH user").performTextReplacement("alice")
        compose.onNodeWithText("Favorite").performScrollTo().performClick()
        compose.onNodeWithText("Save").performClick()
        compose.onNodeWithText("Duplicate address").assertIsDisplayed()
        compose.onNodeWithText("Already saved").assertExists()
        compose.runOnIdle {
            assertEquals(
                listOf(
                    HostDraft(
                        displayName = "Work",
                        address = "work.tail",
                        port = "2222",
                        user = "alice",
                        favorite = true,
                    ),
                ),
                drafts,
            )
            outcome = { saved.await() }
        }
        compose.onNodeWithText("Save").performClick()
        compose.onNodeWithText("Saving…").assertIsNotEnabled()
        compose.onNodeWithText("Cancel").assertIsNotEnabled()
        compose.runOnIdle {
            assertEquals(2, drafts.size)
            saved.complete(SaveResult.Saved)
        }
        compose.onNodeWithText("Host or MagicDNS name").assertDoesNotExist()
    }

    @Test
    fun theHostEditorsTitleBarColorTakesASwatchOrACustomHexAndRefusesAnInvalidOne() {
        val drafts = mutableListOf<HostDraft>()
        hosts(
            HostsUiState.Ready(emptyList(), emptyList(), false),
            onSave = {
                drafts += it
                SaveResult.Saved
            },
        )
        compose.onNodeWithText("Add host").performClick()
        compose.onNodeWithText("Name").performTextReplacement("Work")
        compose.onNodeWithText("Host or MagicDNS name").performTextReplacement("work.tail")
        compose.onNodeWithText("SSH user").performTextReplacement("alice")
        // None at first; a swatch replaces it, and None clears it again.
        compose
            .onNodeWithContentDescription("Title bar color None")
            .performScrollTo()
            .assertIsSelected()
        compose
            .onNodeWithContentDescription("Title bar color Teal")
            .performScrollTo()
            .performClick()
            .assertIsSelected()
        compose.onNodeWithContentDescription("Title bar color None").assertIsNotSelected()
        compose
            .onNodeWithContentDescription("Title bar color None")
            .performClick()
            .assertIsSelected()
        // Custom… opens a field for any #RRGGBB; one that isn't a color says so and isn't saved.
        compose.onNodeWithText("Color, as #RRGGBB").assertDoesNotExist()
        compose
            .onNodeWithContentDescription("Title bar color Custom")
            .performScrollTo()
            .performClick()
            .assertIsSelected()
        compose.onNodeWithText("Color, as #RRGGBB").performScrollTo().performTextReplacement("zz")
        compose.onNodeWithText("Save").performClick()
        compose.onNodeWithText("Use a color like #5D86CF").assertExists()
        compose.runOnIdle { assertTrue(drafts.isEmpty()) }
        compose.onNodeWithText("Color, as #RRGGBB").performTextReplacement("12ab9f")
        compose.onNodeWithContentDescription("Title bar color Custom").assertIsSelected()
        compose.onNodeWithText("Save").performClick()
        compose.runOnIdle {
            assertEquals(
                listOf(
                    HostDraft(
                        displayName = "Work",
                        address = "work.tail",
                        user = "alice",
                        barColor = "12ab9f",
                    ),
                ),
                drafts,
            )
        }
    }

    @Test
    fun editingAHostWithACustomTitleBarColorOpensItsFieldAndASwatchReplacesIt() {
        val drafts = mutableListOf<HostDraft>()
        hosts(
            HostsUiState.Ready(listOf(alpha.copy(barColor = "#12AB9F")), emptyList(), false),
            onSave = {
                drafts += it
                SaveResult.Saved
            },
        )
        compose.onNodeWithContentDescription("More options for Alpha").performClick()
        compose.onNodeWithText("Edit").performClick()
        compose
            .onNodeWithContentDescription("Title bar color Custom")
            .performScrollTo()
            .assertIsSelected()
        compose.onNodeWithText("Color, as #RRGGBB").assertTextContains("#12AB9F")
        // Typing keeps the field: cleared, then a swatch's color, it stays the custom one.
        compose.onNodeWithText("Color, as #RRGGBB").performTextReplacement("")
        compose.onNodeWithText("Color, as #RRGGBB").performTextReplacement("#1E9E8A")
        compose.onNodeWithContentDescription("Title bar color Custom").assertIsSelected()
        compose.onNodeWithContentDescription("Title bar color Teal").assertIsNotSelected()
        compose
            .onNodeWithContentDescription("Title bar color Coral")
            .performScrollTo()
            .performClick()
            .assertIsSelected()
        compose.onNodeWithText("Color, as #RRGGBB").assertDoesNotExist()
        compose.onNodeWithText("Save").performClick()
        compose.runOnIdle { assertEquals(listOf("#EF5A3A"), drafts.map { it.barColor }) }
    }

    @Test
    fun hostEditorRequiresDeleteConfirmationAndKeepsFailuresAndExactHost() {
        val removed = mutableListOf<SavedHost>()
        val state =
            hosts(
                HostsUiState.Ready(listOf(alpha), emptyList(), false),
                onDelete = {
                    removed += it
                    if (removed.size == 1) SaveResult.Failed(UiMessage.Literal("Remove failed"))
                    else SaveResult.Saved
                },
            )
        compose.onNodeWithContentDescription("More options for Alpha").performClick()
        compose.onNodeWithText("Edit").performClick()
        compose.onNodeWithText("Name").assertTextContains("Alpha")
        compose.onNodeWithText("Delete").performClick()
        compose.onNodeWithText("Keep host").performClick()
        compose.runOnIdle { assertTrue(removed.isEmpty()) }
        compose.onNodeWithText("Delete").performClick()
        compose.onNodeWithText("Delete host").performClick()
        compose.onNodeWithText("Remove failed").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Delete host?").assertDoesNotExist()
        compose.onNodeWithText("Delete").performClick()
        compose.onNodeWithText("Delete host").performClick()
        compose.onNodeWithText("Edit host").assertDoesNotExist()
        compose.runOnIdle { assertEquals(listOf(alpha, alpha), removed) }
        compose.onNodeWithContentDescription("More options for Alpha").performClick()
        compose.onNodeWithText("Edit").performClick()
        compose.runOnIdle { state.value = HostsUiState.Ready(emptyList(), emptyList(), false) }
        compose.onNodeWithText("Delete").performClick()
        compose.onNodeWithText("Delete host").performClick()
        compose.onNodeWithText("Host no longer exists").performScrollTo().assertIsDisplayed()
        compose.runOnIdle { assertEquals(2, removed.size) }
    }

    @Test
    fun hostDialogsHoldTheirControlsAndBackWhileASaveOrDeleteIsPending() {
        // A pending save or delete holds every control of the host editor, its delete
        // confirmation, and the token dialog, Back included. The list shows a host without a
        // user, an SSH-key host, and a suggestion without an OS.
        val saving = CompletableDeferred<SaveResult>()
        val deleting = CompletableDeferred<SaveResult>()
        val tokenSaving = CompletableDeferred<SaveResult>()
        val keyed =
            SavedHost(
                "keyed-id",
                "Keyed",
                "keyed.tail",
                authFlavor = AuthFlavor.SSH_KEY,
                keyId = "key-a",
            )
        val locked = alpha.copy(authFlavor = AuthFlavor.PASSWORD, passwordSaved = true)
        val suggestion = DeviceSuggestion("device-mac", "Mac", "mac.tail", "", emptyList())
        hosts(
            HostsUiState.Ready(listOf(keyed, locked), listOf(suggestion), true),
            onSave = { saving.await() },
            onDelete = { deleting.await() },
            onSaveToken = { tokenSaving.await() },
        )
        // Back (or a tap outside): the topmost dialog's own dismissal request decides.
        fun back() {
            compose.runOnIdle { dialogHost!!.requestDismiss() }
            compose.waitForIdle()
        }
        compose.onNodeWithText("keyed.tail:22").assertIsDisplayed()
        compose.onNodeWithText("SSH key").assertIsDisplayed()
        compose.onNodeWithContentDescription("Suggested host Mac at mac.tail").assertIsDisplayed()
        compose.onNodeWithText("mac.tail").assertIsDisplayed()
        // A saved password's hint goes once a new one is typed.
        compose.onNodeWithContentDescription("More options for Alpha").performClick()
        compose.onNodeWithText("Edit").performClick()
        compose
            .onNodeWithText("Leave blank to keep the saved password")
            .performScrollTo()
            .assertIsDisplayed()
        compose.onNodeWithText("SSH password").performTextReplacement("new-secret")
        compose.onNodeWithText("Leave blank to keep the saved password").assertDoesNotExist()
        // A pending save holds every control, and Back.
        compose.onNodeWithText("Save").performClick()
        compose.onNodeWithText("Saving…").assertIsNotEnabled()
        compose.onNodeWithText("Delete").assertIsNotEnabled()
        compose.onNodeWithText("Copy key-install command").performScrollTo().assertIsNotEnabled()
        back()
        compose.onNodeWithText("Edit host").assertExists()
        compose.runOnIdle { saving.complete(SaveResult.Failed(UiMessage.Literal("Save failed"))) }
        compose.onNodeWithText("Save failed").performScrollTo().assertIsDisplayed()
        // So does a pending delete, in its confirmation.
        compose.onNodeWithText("Delete").performClick()
        compose.onNodeWithText("Delete host").performClick()
        compose.onNodeWithText("Deleting…").assertIsNotEnabled()
        compose.onNodeWithText("Keep host").assertIsNotEnabled()
        back()
        compose.onNodeWithText("Delete host?").assertExists()
        compose.runOnIdle {
            deleting.complete(SaveResult.Failed(UiMessage.Literal("Delete failed")))
        }
        compose.onNodeWithText("Delete failed").performScrollTo().assertIsDisplayed()
        // Otherwise Back closes the confirmation, then the editor.
        compose.onNodeWithText("Delete").performClick()
        back()
        compose.onNodeWithText("Delete host?").assertDoesNotExist()
        compose.onNodeWithText("Edit host").assertExists()
        back()
        compose.onNodeWithText("Edit host").assertDoesNotExist()
        // With a token configured, a pending token save holds Clear and Back.
        compose.onNodeWithText("API token ✓").performClick()
        compose.onNode(hasSetTextAction()).performTextReplacement("next-token")
        compose.onNodeWithText("Save").performClick()
        compose.onNodeWithText("Clear").assertIsNotEnabled()
        back()
        compose.onNodeWithText("Tailscale API token").assertExists()
        compose.runOnIdle { tokenSaving.complete(SaveResult.Saved) }
        compose.onNodeWithText("Tailscale API token").assertDoesNotExist()
    }

    @Test
    fun tokenDialogPreservesErrorsAndDisablesConcurrentSaveAndClear() {
        val tokens = mutableListOf<String>()
        val completion = CompletableDeferred<SaveResult>()
        var clears = 0
        val state =
            hosts(
                HostsUiState.Ready(
                    emptyList(),
                    emptyList(),
                    false,
                    discovery = DiscoveryUi.MissingToken,
                ),
                onSaveToken = {
                    tokens += it
                    if (tokens.size == 1) SaveResult.Failed(UiMessage.Literal("Token failed"))
                    else completion.await()
                },
                onClearToken = {
                    clears++
                    if (clears == 1) SaveResult.Failed(UiMessage.Literal("Clear failed"))
                    else SaveResult.Saved
                },
            )
        compose.onNodeWithText("Settings").performClick()
        compose.onNodeWithText("Clear").assertDoesNotExist()
        compose.onNodeWithText("Save").assertIsNotEnabled()
        compose.onNode(hasSetTextAction()).performTextReplacement("  exact-token  ")
        compose.onNodeWithText("Save").performClick()
        compose.onNodeWithText("Token failed").assertIsDisplayed()
        compose.onNodeWithText("Save").performClick()
        compose.onNodeWithText("Saving…").assertIsNotEnabled()
        compose.onNodeWithText("Cancel").assertIsNotEnabled()
        compose.runOnIdle {
            assertEquals(listOf("  exact-token  ", "  exact-token  "), tokens)
            completion.complete(SaveResult.Saved)
        }
        compose.onNodeWithText("Tailscale API token").assertDoesNotExist()
        compose.runOnIdle { state.value = HostsUiState.Ready(emptyList(), emptyList(), true) }
        compose.onNodeWithText("API token ✓").performClick()
        compose
            .onNodeWithText("A token is configured. Its value is never displayed.")
            .assertIsDisplayed()
        compose.onNodeWithText("Replacement token").assertExists()
        compose.onNodeWithText("Clear").performClick()
        compose.onNodeWithText("Clear failed").assertIsDisplayed()
        compose.onNodeWithText("Clear").performClick()
        compose.onNodeWithText("Tailscale API token").assertDoesNotExist()
        compose.runOnIdle { assertEquals(2, clears) }
    }

    @Test
    fun tailnetSuggestionAndAuthenticationEditorPreserveSelectedFields() {
        val submitted = mutableListOf<HostDraft>()
        val notices = mutableListOf<UiMessage>()
        var command: String? = null
        val suggestion =
            DeviceSuggestion("device-build", "Build box", "build.tail", "Linux", emptyList())
        val state =
            hosts(
                HostsUiState.Ready(emptyList(), listOf(suggestion), false),
                onSave = {
                    submitted += it
                    SaveResult.Saved
                },
                onDeviceKey = { command },
                onNotice = { notices += it },
            )
        compose.onNodeWithText("Tailnet suggestions").assertIsDisplayed()
        compose.onNodeWithText("Linux").assertIsDisplayed()
        compose.onNodeWithText("Add").performClick()
        compose.onNodeWithText("Name").assertTextContains("Build box")
        compose.onNodeWithText("Host or MagicDNS name").assertTextContains("build.tail")
        compose.onNodeWithText("SSH user").performTextReplacement("tim")
        compose.onNodeWithText("Password (device key tried first)").performScrollTo().performClick()
        compose.onNodeWithText("SSH password").performScrollTo().assertExists()
        compose.onNodeWithText("Leave blank to keep the saved password").assertDoesNotExist()
        compose.onNodeWithText("Tailscale SSH (none)").performScrollTo().performClick()
        compose.onNodeWithText("SSH password").assertDoesNotExist()
        compose.onNodeWithText("Save").performClick()
        compose.runOnIdle {
            val draft = submitted.single()
            assertEquals(AuthFlavor.TAILSCALE_SSH, draft.authFlavor)
            assertEquals("tim", draft.user)
            assertEquals("build.tail", draft.address)
            assertEquals("Build box", draft.displayName)
        }
        compose.runOnIdle {
            state.value =
                HostsUiState.Ready(
                    listOf(alpha.copy(authFlavor = AuthFlavor.PASSWORD, passwordSaved = true)),
                    emptyList(),
                    false,
                )
        }
        compose.onNodeWithText("Password (device key tried first)").assertIsDisplayed()
        compose.onNodeWithContentDescription("More options for Alpha").performClick()
        compose.onNodeWithText("Edit").performClick()
        compose.onNodeWithText("Leave blank to keep the saved password").assertExists()
        compose.onNodeWithText("Copy key-install command").performScrollTo().performClick()
        compose.runOnIdle {
            assertEquals(listOf(UiMessage.Resource(UiR.string.device_key_unavailable)), notices)
            command = "ssh-key-install-exact"
        }
        compose.onNodeWithText("Copy key-install command").performClick()
        compose.runOnIdle {
            val clipboard =
                activity.get().getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            assertEquals(
                "ssh-key-install-exact",
                clipboard.primaryClip!!.getItemAt(0).text.toString(),
            )
            assertEquals(
                UiMessage.Resource(UiR.string.key_install_copied),
                notices.last(),
            )
        }
        // Once the device key exists, the editor says which it is and where it's kept.
        compose.onNodeWithText("SHA256:exact", substring = true).assertDoesNotExist()
        compose.runOnIdle {
            state.value =
                HostsUiState.Ready(
                    listOf(alpha.copy(authFlavor = AuthFlavor.PASSWORD, passwordSaved = true)),
                    emptyList(),
                    false,
                    deviceKey = DeviceKeyInfo("SHA256:exact", KeyStorage.KEYSTORE),
                )
        }
        compose
            .onNodeWithText("Device key SHA256:exact\nKept in this phone's secure hardware.")
            .performScrollTo()
            .assertIsDisplayed()
        compose.runOnIdle {
            state.value =
                (state.value as HostsUiState.Ready).copy(
                    deviceKey = DeviceKeyInfo("SHA256:exact", KeyStorage.ENCRYPTED),
                )
        }
        compose
            .onNodeWithText(
                "Device key SHA256:exact\nThis phone's secure hardware can't hold this key type, " +
                    "so it's encrypted with a hardware key instead.",
            )
            .performScrollTo()
            .assertIsDisplayed()
        // The password is masked, on screen and to accessibility services (their text is the masked
        // one), until its eye shows it. It stays a password field either way (its `ContentType`
        // comes from the password keyboard), so the keyboard never learns it.
        val password = compose.onNode(hasSetTextAction() and hasText("SSH password"))
        password.performScrollTo().performTextReplacement("hunter2")
        fun shows(text: String) =
            SemanticsMatcher.expectValue(SemanticsProperties.ContentType, ContentType.Password) and
                SemanticsMatcher.expectValue(
                    SemanticsProperties.EditableText,
                    AnnotatedString(text),
                )
        password.assert(
            shows("\u2022".repeat(7)) and
                SemanticsMatcher.keyIsDefined(SemanticsProperties.Password),
        )
        compose.onNodeWithContentDescription("Show password").performClick()
        password.assert(shows("hunter2"))
        compose.onNodeWithContentDescription("Hide password").performClick()
        password.assert(shows("\u2022".repeat(7)))
        compose.onNodeWithText("SSH password").performScrollTo().performTextReplacement(" ")
        compose.onNodeWithText("Leave blank to keep the saved password").assertDoesNotExist()
        compose.onNodeWithText("Save").performClick()
        compose.runOnIdle {
            assertEquals(alpha.id, submitted.last().id)
            assertEquals(" ", submitted.last().password)
        }
    }

    @Test
    fun hostCardMenuDeletesWithConfirmationAndSupportsCustomTitle() {
        val removed = mutableListOf<SavedHost>()
        val deleting = CompletableDeferred<SaveResult>()
        hosts(
            HostsUiState.Ready(listOf(alpha), emptyList(), false),
            onDelete = {
                removed += it
                if (removed.size == 1) SaveResult.Failed(UiMessage.Literal("Card delete failed"))
                else deleting.await()
            },
            title = "Choose host",
            openTileCounts = mapOf(alpha.id to 1),
        )
        compose.onNodeWithText("Choose host").assertIsDisplayed()
        compose.onNodeWithText("1 open").assertIsDisplayed()
        compose.onNodeWithContentDescription("More options for Alpha").performClick()
        compose.onNodeWithText("Delete").performClick()
        compose.onNodeWithText("Keep host").performClick()
        compose.onNodeWithText("Delete host?").assertDoesNotExist()
        compose.onNodeWithContentDescription("More options for Alpha").performClick()
        compose.onNodeWithText("Delete").performClick()
        compose.onNodeWithText("Delete host").performClick()
        compose.onNodeWithText("Card delete failed").assertIsDisplayed()
        compose.onNodeWithText("Delete host").performClick()
        compose.onNodeWithText("Deleting…").assertIsNotEnabled()
        compose.onNodeWithText("Keep host").assertIsNotEnabled()
        compose.runOnIdle {
            assertEquals(listOf(alpha, alpha), removed)
            deleting.complete(SaveResult.Saved)
        }
        compose.onNodeWithText("Delete host?").assertDoesNotExist()
    }

    private fun hosts(
        initial: HostsUiState,
        onOpen: (SavedHost) -> Unit = { error("Unexpected session route") },
        onSettings: ((SavedHost) -> Unit)? = null,
        onFavorite: (SavedHost) -> Unit = { error("Unexpected favorite") },
        onDiscover: () -> Unit = { error("Unexpected discovery") },
        onDismiss: () -> Unit = { error("Unexpected dismissal") },
        onSave: suspend (HostDraft) -> SaveResult = { error("Unexpected save") },
        onDelete: suspend (SavedHost) -> SaveResult = { error("Unexpected delete") },
        onSaveToken: suspend (String) -> SaveResult = { error("Unexpected token save") },
        onClearToken: suspend () -> SaveResult = { error("Unexpected token removal") },
        onDeviceKey: suspend () -> String? = { null },
        onNotice: (UiMessage) -> Unit = { error("Unexpected notice") },
        title: String? = null,
        openTileCounts: Map<String, Int> = emptyMap(),
    ): MutableState<HostsUiState> {
        val state = mutableStateOf(initial)
        content {
            MaterialTheme {
                HostsScreen(
                    state = state.value,
                    onRetry = { error("Unexpected retry") },
                    onSubmitHost = onSave,
                    onToggleFavorite = onFavorite,
                    onDeleteHost = onDelete,
                    onDiscover = onDiscover,
                    onSaveToken = onSaveToken,
                    onClearToken = onClearToken,
                    onDismissNotice = onDismiss,
                    onOpenSessions = onOpen,
                    onHostSettings = onSettings,
                    onDeviceKeyInstallCommand = onDeviceKey,
                    onShowNotice = onNotice,
                    title = title,
                    openTileCounts = openTileCounts,
                    keyPicker = unusedKeyPicker,
                )
            }
        }
        return state
    }
}

private val unusedKeyPicker =
    object : HostKeyPicker {
        @androidx.compose.runtime.Composable
        override fun show(
            chosen: String?,
            error: String?,
            enabled: Boolean,
            onChoose: (String) -> Unit,
        ): Unit = error("Unexpected key picker")
    }
