package com.tntmux

import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.setContent
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onLast
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performScrollToNode
import com.tntmux.core.testing.firstContact
import com.tntmux.core.testing.host
import com.tntmux.core.testing.twoTileCollection
import com.tntmux.core.workspace.TerminalUiState
import com.tntmux.diagnostics.SupportDiagnostics
import com.tntmux.ffi.CloseReason
import com.tntmux.terminal.termlib.TerminalLogSource
import com.tntmux.terminal.termlib.TerminalWarning
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowLog

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37], qualifiers = "w411dp-h891dp")
@GraphicsMode(GraphicsMode.Mode.LEGACY)
@LooperMode(LooperMode.Mode.PAUSED)
class AppAboutTest : AppRobolectricHostTest() {
    @Test
    fun aboutUsesTheManifestVersionPackagedDocumentsAndAppDiagnostics() {
        val f = SavedNavigationFixture(twoTileCollection())
        try {
            f.render()
            compose.waitUntil(2_000) { f.desktopShown }
            f.request(DesktopRequest.Settings)
            compose.onNodeWithText("About TNTmux").performScrollTo().performClick()
            compose.onNodeWithText("Version 0.0.1").assertIsDisplayed()
            compose.onNodeWithText("Open in browser").performScrollTo().performClick()
            assertEquals(
                "https://github.com/tntmux-app/tntmux",
                compose.runOnUiThread { shadowOf(activity.get()).nextStartedActivity.dataString },
            )
            val diagnostic = "tmux.protocol_issue kind=bad_format_line"
            SupportDiagnostics.onDiagnostic(diagnostic)
            SupportDiagnostics.warn(TerminalWarning.SHADER_COMPILE, null)
            SupportDiagnostics.warn(
                TerminalWarning.TERMLIB_WARNING,
                TerminalLogSource.INLINE_IMAGE_PROTOCOL,
            )
            val logged = ShadowLog.getLogsForTag("TNTmuxDiagnostics").takeLast(3).map { it.msg }
            assertTrue(Regex("""\+\d+s $diagnostic""").matches(logged[0]))
            assertTrue(logged[1].endsWith(" ${TerminalWarning.SHADER_COMPILE.label}"))
            assertTrue(logged[2].endsWith(" termlib.warning tag=InlineImageProtocol"))
            compose.onNodeWithText("MIT License").performScrollTo().performClick()
            compose
                .onNodeWithText("Permission is hereby granted", substring = true)
                .assertIsDisplayed()
            f.back()

            compose.onNodeWithText("Third-party notices").performScrollTo().performClick()
            compose
                .onNodeWithText("TNTmux third-party notices\n==========================")
                .assertIsDisplayed()
            val assets = activity.get().assets
            assertEquals(
                java.io.File("../../LICENSE").readText(),
                assets.open("LICENSE").reader().use { it.readText() },
            )
            val notices = assets.open("THIRD_PARTY_NOTICES").reader().use { it.readText() }
            assertEquals(java.io.File("../../THIRD_PARTY_NOTICES").readText(), notices)
            val paragraphs = notices.trimEnd().split(Regex("\n{2,}"))
            compose.onNodeWithTag("About document").performScrollToIndex(paragraphs.lastIndex)
            compose.onAllNodesWithText(paragraphs.last()).onLast().assertIsDisplayed()
            f.back()
            f.back()

            compose.onNodeWithText("Diagnostics and bug reports").performScrollTo().performClick()
            compose.onNodeWithText("Copy diagnostics").performScrollTo().performClick()
            compose.waitUntil(2_000) {
                compose.runOnUiThread {
                    val clipboard =
                        activity.get().getSystemService(Context.CLIPBOARD_SERVICE)
                            as ClipboardManager
                    clipboard.primaryClip
                        ?.getItemAt(0)
                        ?.text
                        ?.toString()
                        ?.contains(logged.last()) == true
                }
            }
            compose.runOnIdle {
                val clipboard =
                    activity.get().getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                val clip = clipboard.primaryClip!!
                val report = clip.getItemAt(0).text.toString()
                assertTrue(report.startsWith("TNTmux 0.0.1"))
                assertTrue(report.contains("API 37"))
                assertTrue(report.contains("Device: "))
                assertTrue(report.contains("Workspace: phase="))
                assertTrue(report.contains("tiles=2"))
                assertTrue(report.contains("Platform:"))
                assertTrue(report.contains("Diagnostics (elapsed seconds)\n"))
                assertEquals(logged, report.trimEnd().lines().takeLast(3))
                assertFalse(report.contains("Setup details"))
                assertTrue(clip.description.extras!!.getBoolean(ClipDescription.EXTRA_IS_SENSITIVE))
            }
        } finally {
            compose.runOnIdle { activity.get().setContent {} }
            f.close()
        }
    }

    @Test
    fun aboutCopyDiagnosticsFetchesRedactedEnergySummaryOffMainThread() {
        val dir = java.nio.file.Files.createTempDirectory("about-energy").toFile()
        val energy =
            com.tntmux.diagnostics.EnergyRecorder(
                com.tntmux.diagnostics.EnergyStore(java.io.File(dir, "diagnostics/energy.json")),
                com.tntmux.core.testing.FakeEnergyPlatform(),
                { null },
                { it.run() },
                com.tntmux.core.testing.FakeEnergyClock(),
            )
        val f = SavedNavigationFixture(twoTileCollection())
        try {
            f.render(energy = energy, serviceForeground = { true })
            compose.waitUntil(2_000) { f.desktopShown }
            f.request(DesktopRequest.Settings)
            compose.onNodeWithText("Diagnostics and bug reports").performScrollTo().performClick()
            compose.onNodeWithText("Copy diagnostics").performScrollTo().performClick()
            compose.waitUntil(2_000) {
                compose.runOnUiThread {
                    val clipboard =
                        activity.get().getSystemService(Context.CLIPBOARD_SERVICE)
                            as ClipboardManager
                    clipboard.primaryClip
                        ?.getItemAt(0)
                        ?.text
                        ?.toString()
                        ?.contains("Telemetry\nstate: app=") == true
                }
            }
            compose.runOnIdle {
                val clipboard =
                    activity.get().getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                val text = clipboard.primaryClip!!.getItemAt(0).text.toString()
                assertTrue(text.contains("service=fg"))
            }
        } finally {
            compose.runOnIdle { activity.get().setContent {} }
            f.close()
            dir.deleteRecursively()
        }
    }

    @Test
    fun aboutExportBugReportPreviewsTier1RequiresConsentForTier2AndShares() {
        val saved = twoTileCollection()
        val firstHostAlias = host().displayName
        val f = SavedNavigationFixture(saved)
        val switchLabel = "Include setup details (hosts, sessions, IME)"
        try {
            Settings.Secure.putString(
                activity.get().contentResolver,
                Settings.Secure.DEFAULT_INPUT_METHOD,
                "com.example.ime/com.example.ime.Service",
            )
            f.render()
            compose.waitUntil(2_000) { f.desktopShown }
            f.request(DesktopRequest.Settings)
            compose.onNodeWithText("Diagnostics and bug reports").performScrollTo().performClick()
            compose.onNodeWithText("Export bug report…").performScrollTo().performClick()

            compose.waitUntil(2_000) {
                compose
                    .onAllNodesWithText("TNTmux 0.0.1", substring = true)
                    .fetchSemanticsNodes()
                    .isNotEmpty()
            }
            compose.onNodeWithText(switchLabel).assertIsOff()
            // Copy Tier 1 and assert no setup PII leaked.
            compose.onNodeWithText("Copy").performClick()
            compose.runOnIdle {
                val clipboard =
                    activity.get().getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                val report = clipboard.primaryClip!!.getItemAt(0).text.toString()
                assertTrue(report.contains("TNTmux 0.0.1"))
                assertFalse(report.contains("Setup details"))
                assertFalse(report.contains(firstHostAlias))
                assertFalse(report.contains("com.example.ime"))
            }

            // Consent dialog cancels cleanly.
            compose.onNodeWithText(switchLabel).performClick()
            compose.onNodeWithText("Include setup details?").assertIsDisplayed()
            compose.onNodeWithText("Cancel").performClick()
            compose.onNodeWithText(switchLabel).assertIsOff()

            // Confirming consent reveals Tier 2 live preview and shares it via ACTION_SEND.
            compose.onNodeWithText(switchLabel).performClick()
            compose.onNodeWithText("Include").performClick()
            compose.onNodeWithText(switchLabel).assertIsOn()
            compose.waitUntil(5_000) {
                compose
                    .onAllNodesWithText("TNTmux 0.0.1", substring = true)
                    .fetchSemanticsNodes()
                    .isNotEmpty()
            }
            compose
                .onNodeWithTag("Bug report preview")
                .performScrollToNode(hasText("Setup details (opt-in)", substring = true))
            compose
                .onNodeWithTag("Bug report preview")
                .performScrollToNode(hasText("com.example.ime", substring = true))
            compose
                .onNodeWithTag("Bug report preview")
                .performScrollToNode(hasText(firstHostAlias, substring = true))

            compose.onNodeWithText("Share").performClick()
            compose.waitUntil(2_000) {
                compose.runOnUiThread { shadowOf(activity.get()).peekNextStartedActivity() != null }
            }
            compose.runOnIdle {
                val chooser = shadowOf(activity.get()).nextStartedActivity
                assertEquals(Intent.ACTION_CHOOSER, chooser.action)
                @Suppress("DEPRECATION")
                val send = chooser.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)!!
                assertEquals(Intent.ACTION_SEND, send.action)
                val shared = send.getStringExtra(Intent.EXTRA_TEXT)!!
                assertTrue(shared.contains("Setup details (opt-in)"))
                assertTrue(shared.contains(firstHostAlias))
                assertTrue(shared.contains("com.example.ime"))
            }

            // Reopening BugReportRoute starts with setup details off again.
            f.back()
            compose.onNodeWithText("Export bug report…").performScrollTo().performClick()
            compose.onNodeWithText(switchLabel).assertIsOff()
        } finally {
            compose.runOnIdle { activity.get().setContent {} }
            f.close()
        }
    }

    @Test
    fun devBuildUsesDevApplicationIdAndLabels() {
        val ctx = activity.get()
        assertEquals("com.tntmux.dev", ctx.packageName)
        assertEquals("TNTmux Dev", ctx.getString(R.string.app_name))
        assertEquals("TNTmux Dev workspace", ctx.getString(R.string.app_workspace_title))
    }

    @Test
    fun shareDiagnosticReportUsesFileProviderAttachmentAboveThreshold() = runBlocking {
        val ctx = activity.get()
        val firstReport = "TNTmux 0.0.1\n" + "x".repeat(256)
        shareDiagnosticReport(ctx, firstReport, fileThresholdBytes = 64)
        val firstChooser = shadowOf(ctx).nextStartedActivity
        assertEquals(Intent.ACTION_CHOOSER, firstChooser.action)
        @Suppress("DEPRECATION")
        val firstSend = firstChooser.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)!!
        assertEquals(Intent.ACTION_SEND, firstSend.action)
        @Suppress("DEPRECATION")
        val firstUri = firstSend.getParcelableExtra<Uri>(Intent.EXTRA_STREAM)!!
        assertEquals("${ctx.packageName}.fileprovider", firstUri.authority)
        val firstSegments = firstUri.pathSegments
        assertEquals(3, firstSegments.size)
        assertEquals("diagnostics", firstSegments[0])
        assertTrue(firstSegments[1].matches(Regex("[0-9a-f]{32}")))
        assertEquals("tntmux-bug-report.txt", firstSegments[2])
        assertTrue(firstSend.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION != 0)
        assertEquals(
            firstReport,
            java.io
                .File(ctx.cacheDir, "diagnostics/${firstSegments[1]}/tntmux-bug-report.txt")
                .readText(),
        )

        // A second oversized share gets a distinct URI so earlier read grants never alias later
        // PII.
        val secondReport = "TNTmux 0.0.1\nSetup details (opt-in)\n" + "y".repeat(256)
        shareDiagnosticReport(ctx, secondReport, fileThresholdBytes = 64)
        val secondChooser = shadowOf(ctx).nextStartedActivity
        @Suppress("DEPRECATION")
        val secondSend = secondChooser.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)!!
        @Suppress("DEPRECATION")
        val secondUri = secondSend.getParcelableExtra<Uri>(Intent.EXTRA_STREAM)!!
        assertTrue(firstUri != secondUri)
        assertEquals(
            firstReport,
            java.io
                .File(ctx.cacheDir, "diagnostics/${firstSegments[1]}/tntmux-bug-report.txt")
                .readText(),
        )

        val blockedCache = java.nio.file.Files.createTempFile("diag-blocked-cache", ".tmp").toFile()
        try {
            val brokenContext =
                object : android.content.ContextWrapper(ctx) {
                    override fun getApplicationContext(): Context = this

                    override fun getCacheDir(): java.io.File = blockedCache
                }
            shareDiagnosticReport(brokenContext, firstReport, fileThresholdBytes = 16)
            assertEquals(
                "Could not share bug report",
                org.robolectric.shadows.ShadowToast.getTextOfLatestToast(),
            )
        } finally {
            blockedCache.delete()
        }
    }

    @Test
    fun diagnosticTileStateLabelMapsEveryTerminalState() {
        assertEquals("idle", diagnosticTileStateLabel(null))
        assertEquals("attaching", diagnosticTileStateLabel(TerminalUiState.Attaching))
        assertEquals(
            "trust-prompt",
            diagnosticTileStateLabel(TerminalUiState.TrustPrompt(firstContact())),
        )
        assertEquals(
            "hard-fail",
            diagnosticTileStateLabel(
                TerminalUiState.HardFail("h", 22u, "ed25519", listOf("a"), "b"),
            ),
        )
        assertEquals("live", diagnosticTileStateLabel(TerminalUiState.Live("s", 1u, false)))
        assertEquals("live-paused", diagnosticTileStateLabel(TerminalUiState.Live("s", 1u, true)))
        assertEquals(
            "reconnecting",
            diagnosticTileStateLabel(
                TerminalUiState.Reconnecting(TerminalUiState.Live("s", 1u, false), 1L, true),
            ),
        )
        assertEquals(
            "closed",
            diagnosticTileStateLabel(TerminalUiState.Closed(CloseReason.DETACHED)),
        )
        assertEquals("failed", diagnosticTileStateLabel(TerminalUiState.Failed("err")))
    }

    @Test
    fun collectSetupDetailsHandlesLoadingHostsBlankAliasesAndLiveTiles() = runBlocking {
        val f = SavedNavigationFixture(twoTileCollection())
        try {
            val loading =
                collectSetupDetails(
                    activity.get(),
                    com.tntmux.feature.hosts.HostsUiState.Loading,
                    f.owner,
                )
            assertTrue(loading.hosts.isEmpty())

            val blankHost = host().copy(displayName = "   ")
            val ready =
                collectSetupDetails(
                    activity.get(),
                    com.tntmux.feature.hosts.HostsUiState.Ready(
                        hosts = listOf(blankHost),
                        suggestions = emptyList(),
                        tokenConfigured = false,
                    ),
                    f.owner,
                )
            assertEquals(listOf("unnamed"), ready.hosts.map { it.alias })
        } finally {
            f.close()
        }
    }
}
