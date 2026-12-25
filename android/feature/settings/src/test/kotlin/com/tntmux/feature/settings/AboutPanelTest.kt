package com.tntmux.feature.settings

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import com.tntmux.core.testing.ComposeHostTest
import com.tntmux.core.ui.RouteScaffold
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.LooperMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37], qualifiers = "w411dp-h891dp")
@GraphicsMode(GraphicsMode.Mode.LEGACY)
@LooperMode(LooperMode.Mode.PAUSED)
class AboutPanelTest : ComposeHostTest() {
    @Test
    fun aboutScreenOpensLinksAndDocumentsAndDocumentScreenScrollsParagraphs() {
        val opened = mutableListOf<String>()
        val requested = mutableListOf<AboutDocumentKind>()
        var backed = 0
        var done = 0
        val notices = (1..25).joinToString("\n\n") { "Test notices paragraph $it" }
        val documents =
            mapOf(
                AboutDocumentKind.LICENSE to "Sample license",
                AboutDocumentKind.THIRD_PARTY_NOTICES to notices,
            )
        var shownDocument by mutableStateOf<AboutDocumentKind?>(null)
        content {
            MaterialTheme {
                val active = shownDocument
                if (active == null) {
                    RouteScaffold(
                        title = "About",
                        onBack = { backed++ },
                        onDone = { done++ },
                    ) {
                        AboutScreen(
                            version = "test version",
                            openLink = { opened += it },
                            onOpenDocument = {
                                requested += it
                                shownDocument = it
                            },
                        )
                    }
                } else {
                    RouteScaffold(
                        title = active.title(),
                        onBack = { shownDocument = null },
                        onDone = { done++ },
                    ) {
                        AboutDocumentScreen(aboutDocumentParagraphs(documents.getValue(active)))
                    }
                }
            }
        }
        compose.onNodeWithText("TNTmux is free software under the MIT License.").assertIsDisplayed()
        compose.onNodeWithText("Copy diagnostics").assertDoesNotExist()
        compose.onNodeWithText("Export bug report…").assertDoesNotExist()
        val repository = "https://github.com/tntmux-app/tntmux"
        compose.onNodeWithText(repository).performScrollTo().performClick()
        compose.runOnIdle { assertEquals(listOf(repository), opened) }
        compose
            .onNodeWithText("A client for tmux. Not affiliated with the tmux project.")
            .performScrollTo()
            .assertIsDisplayed()
        compose
            .onNodeWithText(
                "Tailscale is a registered trademark of Tailscale Inc.",
                substring = true,
            )
            .assertExists()

        compose
            .onNodeWithText("TNTmux is free software under the MIT License.")
            .performScrollTo()
            .performClick()
        compose.onNodeWithText("Sample license").assertIsDisplayed()
        compose.onNodeWithText("Back").performClick()
        compose.onNodeWithText("Sample license").assertDoesNotExist()

        compose.onNodeWithText("Third-party notices").performScrollTo().performClick()
        compose.onNodeWithText("Test notices paragraph 1").assertIsDisplayed()
        compose
            .onNodeWithTag("About document")
            .performScrollToNode(hasText("Test notices paragraph 25"))
        compose.onNodeWithText("Test notices paragraph 25").assertIsDisplayed()
        compose.onNodeWithText("Back").performClick()
        compose.onNodeWithTag("About document").assertDoesNotExist()
        compose.onNodeWithText("Version test version").assertIsDisplayed()
        compose.onNodeWithText("Back").performClick()
        compose.onNodeWithText("Done").performClick()
        compose.runOnIdle {
            assertEquals(
                listOf(AboutDocumentKind.LICENSE, AboutDocumentKind.THIRD_PARTY_NOTICES),
                requested,
            )
            assertEquals(1, backed)
            assertEquals(1, done)
        }
    }

    @Test
    fun bugReportScreenRequiresExplicitConsentBeforeIncludingSetupDetails() {
        var reportText by mutableStateOf<String?>(null)
        var includeSetupDetails by mutableStateOf(false)
        var sharing by mutableStateOf(false)
        var copied = 0
        var shared = 0
        val switchLabel = "Include setup details (hosts, sessions, IME)"

        content {
            MaterialTheme {
                BugReportScreen(
                    reportText = reportText,
                    includeSetupDetails = includeSetupDetails,
                    onIncludeSetupDetailsChange = {
                        includeSetupDetails = it
                        reportText =
                            if (it) "TNTmux 0.2.0\nSetup details (opt-in)\nHosts (1)"
                            else "TNTmux 0.2.0\nDiagnostics (elapsed seconds)"
                    },
                    onCopy = { copied++ },
                    onShare = { shared++ },
                    sharing = sharing,
                )
            }
        }

        // Loading state disables actions and switch.
        compose.onNodeWithText("Preparing bug report…").assertIsDisplayed()
        compose.onNodeWithText("Copy").assertIsNotEnabled()
        compose.onNodeWithText("Share").assertIsNotEnabled()
        compose.onNodeWithText(switchLabel).assertIsNotEnabled().assertIsOff()

        // Ready state starts strictly on Tier 1.
        compose.runOnUiThread { reportText = "TNTmux 0.2.0\nDiagnostics (elapsed seconds)" }
        compose.onNodeWithText("TNTmux 0.2.0").assertIsDisplayed()
        compose.onNodeWithText("Copy").assertIsEnabled().performClick()
        compose.onNodeWithText("Share").assertIsEnabled().performClick()
        compose.runOnIdle {
            assertEquals(1, copied)
            assertEquals(1, shared)
        }

        // Tapping the switch row's text opens the consent dialog without enabling until confirmed.
        compose.onNodeWithText(switchLabel).performClick()
        compose.onNodeWithText("Include setup details?").assertIsDisplayed()
        compose.runOnIdle { assertFalse(includeSetupDetails) }
        compose.onNodeWithText("Cancel").performClick()
        compose.onNodeWithText("Include setup details?").assertDoesNotExist()
        compose.onNodeWithText(switchLabel).assertIsOff()
        compose.onNodeWithText("Setup details (opt-in)").assertDoesNotExist()

        // Confirming consent enables Tier 2 and updates the live preview.
        compose.onNodeWithText(switchLabel).performClick()
        compose.onNodeWithText("Include").performClick()
        compose.runOnIdle { assertTrue(includeSetupDetails) }
        compose.onNodeWithText(switchLabel).assertIsOn()
        compose.onNodeWithText("Setup details (opt-in)").assertIsDisplayed()

        // Toggling OFF immediately reverts to Tier 1 without another dialog.
        compose.onNodeWithText(switchLabel).performClick()
        compose.onNodeWithText("Include setup details?").assertDoesNotExist()
        compose.onNodeWithText(switchLabel).assertIsOff()
        compose.onNodeWithText("Setup details (opt-in)").assertDoesNotExist()

        // In-flight share disables both Share and the setup-details switch while Copy stays
        // enabled.
        compose.runOnUiThread { sharing = true }
        compose.onNodeWithText("Share").assertIsNotEnabled()
        compose.onNodeWithText(switchLabel).assertIsNotEnabled()
        compose.onNodeWithText("Copy").assertIsEnabled()
    }

    @Test
    fun supportScreenAndCrashPromptDialogWireActions() {
        val opened = mutableListOf<String>()
        var copied = 0
        var exportOpened = 0
        var viewed = 0
        var dismissed = 0
        val crash = RecentCrashItem("crash-1", "Crash: IllegalStateException", "2026-12-11 06:00")
        var crashes by mutableStateOf<List<RecentCrashItem>>(emptyList())
        var showPrompt by mutableStateOf(true)
        content {
            MaterialTheme {
                SupportScreen(
                    onCopyDiagnostics = { copied++ },
                    onExportBugReport = { exportOpened++ },
                    recentCrashes = crashes,
                    onOpenCrashReport = { opened += it },
                )
                if (showPrompt) {
                    CrashPromptDialog(
                        crash = crash,
                        onViewAndShare = {
                            viewed++
                            showPrompt = false
                        },
                        onDismiss = {
                            dismissed++
                            showPrompt = false
                        },
                    )
                }
            }
        }
        compose.onNodeWithText("TNTmux closed unexpectedly").assertIsDisplayed()
        compose.onNodeWithText("View & Share crash report").performClick()
        compose.onNodeWithText("TNTmux closed unexpectedly").assertDoesNotExist()
        compose.runOnIdle { assertEquals(1, viewed) }

        compose.runOnUiThread { showPrompt = true }
        compose.onNodeWithText("Dismiss").performClick()
        compose.runOnIdle { assertEquals(1, dismissed) }

        compose.onNodeWithText("Recent crash reports").assertDoesNotExist()
        compose.onNodeWithText("Copy diagnostics").performClick()
        compose.onNodeWithText("Export bug report…").performClick()
        compose.runOnIdle {
            assertEquals(1, copied)
            assertEquals(1, exportOpened)
            crashes = listOf(crash)
        }

        compose.onNodeWithText("Recent crash reports").performScrollTo().assertIsDisplayed()
        compose
            .onNodeWithText("Crash: IllegalStateException · 2026-12-11 06:00")
            .performScrollTo()
            .performClick()
        compose.runOnIdle { assertEquals(listOf("crash-1"), opened) }
    }

    @Test
    fun supportAndBugReportScreensShowCrashSendingControlsOnlyWhenConfigured() {
        var configured by mutableStateOf(false)
        var autoSend by mutableStateOf(false)
        var supportError by mutableStateOf<String?>(null)
        var crashStatus by mutableStateOf(CrashSendStatus.IDLE)
        var crashError by mutableStateOf<String?>(null)
        var sharing by mutableStateOf(false)
        var sendClicks = 0
        val sentCrash =
            RecentCrashItem("crash-2", "Crash: RuntimeException", "2026-12-16 12:00", sent = true)
        var showPreview by mutableStateOf(false)

        content {
            MaterialTheme {
                if (!showPreview) {
                    SupportScreen(
                        onCopyDiagnostics = {},
                        onExportBugReport = {},
                        recentCrashes = listOf(sentCrash),
                        onOpenCrashReport = {},
                        autoSendCrashReports = autoSend,
                        autoSendEditable = true,
                        onAutoSendCrashReportsChange =
                            if (configured) ({ autoSend = it }) else null,
                        error = supportError,
                    )
                } else {
                    BugReportScreen(
                        reportText = "TNTmux crash report\nKind: jvm",
                        includeSetupDetails = false,
                        onIncludeSetupDetailsChange = {},
                        onCopy = {},
                        onShare = {},
                        sharing = sharing,
                        crashSendStatus = crashStatus,
                        crashSendError = crashError,
                        onSendCrashReport = { sendClicks++ },
                    )
                }
            }
        }

        // Unconfigured build omits the auto-send switch while still labeling sent reports.
        compose.onNodeWithText("Automatically send crash reports").assertDoesNotExist()
        compose
            .onNodeWithText("Crash: RuntimeException · 2026-12-16 12:00 · Sent")
            .performScrollTo()
            .assertIsDisplayed()

        // Configured build shows the full-row toggleable switch and any settings save error.
        compose.runOnUiThread {
            configured = true
            supportError = "Could not save settings."
        }
        compose.onNodeWithText("Could not save settings.").assertIsDisplayed()
        compose.onNodeWithText("Automatically send crash reports").assertIsOff().performClick()
        compose.onNodeWithText("Automatically send crash reports").assertIsOn()

        // Crash report preview exposes Send crash report, error state, sending state, and sent
        // state.
        compose.runOnUiThread { showPreview = true }
        compose.onNodeWithText("Send crash report").assertIsEnabled().performClick()
        compose.runOnIdle { assertEquals(1, sendClicks) }

        compose.runOnUiThread { crashError = "Could not send crash report (HTTP 500)." }
        compose.onNodeWithText("Could not send crash report (HTTP 500).").assertIsDisplayed()

        compose.runOnUiThread {
            crashError = null
            crashStatus = CrashSendStatus.SENDING
        }
        compose.onNodeWithText("Sending…").assertIsNotEnabled()

        compose.runOnUiThread { crashStatus = CrashSendStatus.SENT }
        compose.onNodeWithText("Crash report sent").assertIsNotEnabled()
        compose.onNodeWithText("Crash report sent to Sentry.").assertIsDisplayed()
        compose.runOnUiThread { sharing = true }
        compose.onNodeWithText("Share").assertIsNotEnabled()
    }
}
