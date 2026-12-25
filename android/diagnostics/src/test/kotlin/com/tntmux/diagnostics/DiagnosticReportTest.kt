package com.tntmux.diagnostics

import java.nio.file.Files
import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DiagnosticReportTest {
    private val sampleEnvironment =
        DiagnosticEnvironment(
            versionName = "0.2.0",
            versionCode = 20001L,
            androidRelease = "16",
            sdkInt = 36,
            deviceModel = "Google Pixel 5",
            supportedAbis = listOf("arm64-v8a", "x86_64"),
            refreshRateHz = 90,
            platformState =
                PlatformState(
                    sdk = 36,
                    standbyBucket = 10,
                    backgroundRestricted = false,
                    batteryOptimizationExempt = true,
                    vpn = true,
                ),
            tileCount = 3,
            workspacePhase = "active",
        )

    private val sampleSetupDetails =
        DiagnosticSetupDetails(
            hosts =
                listOf(
                    DiagnosticHostDetail(
                        alias = "prod-bastion",
                        port = 2222,
                        authFlavor = "TAILSCALE_SSH",
                    ),
                    DiagnosticHostDetail(alias = "   ", port = 22, authFlavor = "SSH_KEY"),
                ),
            tiles =
                listOf(
                    DiagnosticTileDetail(
                        sessionName = "work-session",
                        windowName = "editor-win",
                        activeProgram = "Claude Code",
                        state = "live",
                        grid = "80x24",
                    ),
                    DiagnosticTileDetail(
                        sessionName = null,
                        windowName = null,
                        activeProgram = null,
                        state = "reconnecting",
                        grid = null,
                    ),
                ),
            ime =
                DiagnosticImeDetail(
                    defaultImePackage = "com.google.android.inputmethod.latin",
                    keyboardSuggestions = false,
                    keysWithoutKeyboard = true,
                    recognizePrograms = true,
                ),
        )

    @Test
    fun tierOneReportIncludesEnvironmentTelemetryBreadcrumbsAndWarningsWithoutSetupPii() {
        val report =
            formatDiagnosticReport(
                environment = sampleEnvironment,
                energySummary =
                    DiagnosticEnergySummary(listOf("state: app=fg service=bg net=wifi")),
                breadcrumbs = BreadcrumbSnapshot(listOf("+1.200s activity.start"), dropped = 4L),
                warnings = listOf("+2s tmux.reply_watchdog_overdue"),
                setupDetails = null,
            )

        assertTrue(report.contains("TNTmux 0.2.0 (code 20001)\n"))
        assertTrue(report.contains("Android 16 (API 36)\n"))
        assertTrue(report.contains("Device: Google Pixel 5\n"))
        assertTrue(report.contains("ABIs: arm64-v8a, x86_64\n"))
        assertTrue(report.contains("Display: 90 Hz\n"))
        assertTrue(report.contains("Workspace: phase=active tiles=3\n"))
        assertTrue(
            report.contains("Platform: bucket=10 bg_restricted=false exempt=true vpn=true\n"),
        )
        assertTrue(report.contains("Telemetry\nstate: app=fg service=bg net=wifi\n"))
        assertTrue(report.contains("Breadcrumbs (1, dropped 4)\n+1.200s activity.start\n"))
        assertTrue(
            report.contains("Diagnostics (elapsed seconds)\n+2s tmux.reply_watchdog_overdue"),
        )

        assertFalse(report.contains("Setup details"))
        assertFalse(report.contains("prod-bastion"))
        assertFalse(report.contains("work-session"))
        assertFalse(report.contains("editor-win"))
        assertFalse(report.contains("Claude Code"))
        assertFalse(report.contains("com.google.android.inputmethod.latin"))
    }

    @Test
    fun tierTwoAppendsSetupDetailsOnlyWhenOptedIn() {
        val report =
            formatDiagnosticReport(
                environment =
                    DiagnosticEnvironment(
                        versionName = "",
                        versionCode = 0L,
                        androidRelease = "",
                        sdkInt = 35,
                        deviceModel = "",
                        supportedAbis = emptyList(),
                        refreshRateHz = null,
                        platformState = PlatformState(sdk = 35),
                        tileCount = 0,
                        workspacePhase = "",
                    ),
                energySummary = DiagnosticEnergySummary(emptyList()),
                breadcrumbs = BreadcrumbSnapshot(listOf("+0.100s activity.start"), dropped = 0L),
                warnings = emptyList(),
                setupDetails = sampleSetupDetails,
            )

        assertTrue(report.startsWith("TNTmux unknown\nAndroid API 35\nDevice: unknown\n"))
        assertFalse(report.contains("ABIs:"))
        assertFalse(report.contains("Display:"))
        assertTrue(report.contains("Platform: bucket=- bg_restricted=- exempt=- vpn=-\n"))
        assertFalse(report.contains("Telemetry\n"))
        assertTrue(report.contains("Breadcrumbs (1)\n"))
        assertTrue(report.contains("Setup details (opt-in)\n"))
        assertTrue(
            report.contains(
                "IME: package=com.google.android.inputmethod.latin " +
                    "suggestions=false keys_without_keyboard=true recognize_programs=true\n",
            ),
        )
        assertTrue(report.contains("Hosts (2)\n"))
        assertTrue(report.contains("  - prod-bastion port=2222 auth=TAILSCALE_SSH\n"))
        assertTrue(report.contains("  - unnamed port=22 auth=SSH_KEY\n"))
        assertTrue(report.contains("Tiles (2)\n"))
        assertTrue(
            report.contains(
                "  - state=live session=work-session window=editor-win " +
                    "program=Claude Code grid=80x24\n",
            ),
        )
        assertTrue(report.contains("  - state=reconnecting\n"))
    }

    @Test
    fun sanitizationStripsControlSequencesBoundsLengthAndRedactsSecretShapedValues() {
        assertEquals("Google Pixel 5", formatDeviceModel("Google", "Pixel 5"))
        assertEquals("Pixel 5", formatDeviceModel("Pixel", "Pixel 5"))
        assertEquals("Pixel 5", formatDeviceModel("", "Pixel 5"))
        assertEquals("Google", formatDeviceModel("Google", ""))
        assertEquals("unknown", formatDeviceModel(null, null))

        assertEquals(
            "host name safe",
            sanitizeDiagnosticText("\u001B[31mhost\u001B[0m\n\tname\r\u0007\u007f\u0085 safe"),
        )
        val longText = "a".repeat(100)
        val truncated = sanitizeDiagnosticText(longText, maxChars = 20)
        assertEquals(20, truncated.length)
        assertTrue(truncated.endsWith("…"))

        // Surrogate-pair-safe truncation never leaves a lone high surrogate before the ellipsis.
        val emojiCut = sanitizeDiagnosticText("ab😀cd", maxChars = 4)
        assertEquals("ab…", emojiCut)
        assertFalse(Character.isHighSurrogate(emojiCut[emojiCut.length - 2]))

        // PEM redaction holds under Turkish locale where ASCII 'I' lowercases to dotless 'ı'.
        val previousLocale = Locale.getDefault()
        try {
            Locale.setDefault(Locale.forLanguageTag("tr-TR"))
            assertEquals(
                "[redacted]",
                sanitizeDiagnosticText("-----BEGIN OPENSSH PRIVATE KEY-----"),
            )
            assertEquals(
                "[redacted]",
                sanitizeDiagnosticText("sk-ssh-ed25519@openssh.com AAAAGnNrLXNzaC1lZDI1NTE5"),
            )
            assertEquals("[redacted]", sanitizeDiagnosticText("ssh-dss AAAAB3NzaC1kc3M="))
        } finally {
            Locale.setDefault(previousLocale)
        }

        val secretReport =
            formatDiagnosticReport(
                environment = sampleEnvironment,
                energySummary = null,
                breadcrumbs = BreadcrumbSnapshot(emptyList(), 0L),
                warnings = emptyList(),
                setupDetails =
                    DiagnosticSetupDetails(
                        hosts =
                            listOf(
                                DiagnosticHostDetail(
                                    alias = "tskey-api-k123456-supersecret",
                                    port = 22,
                                    authFlavor = "TAILSCALE_SSH",
                                ),
                                DiagnosticHostDetail(
                                    alias = "-----BEGIN OPENSSH PRIVATE KEY-----",
                                    port = 22,
                                    authFlavor = "  ",
                                ),
                            ),
                        tiles =
                            listOf(
                                DiagnosticTileDetail(
                                    sessionName = "ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAA",
                                    windowName = "ssh-rsa AAAAB3NzaC1yc2E",
                                    activeProgram = "ecdsa-sha2-nistp256 AAAA",
                                    state = "live",
                                    grid = "80x24",
                                ),
                                DiagnosticTileDetail(
                                    sessionName = "   ",
                                    windowName = "   ",
                                    activeProgram = "   ",
                                    state = "  ",
                                    grid = "   ",
                                ),
                            ),
                        ime =
                            DiagnosticImeDetail(
                                defaultImePackage = null,
                                keyboardSuggestions = false,
                                keysWithoutKeyboard = true,
                                recognizePrograms = true,
                            ),
                    ),
            )

        assertFalse(secretReport.contains("tskey-api"))
        assertFalse(secretReport.contains("BEGIN OPENSSH"))
        assertFalse(secretReport.contains("AAAAC3Nza"))
        assertFalse(secretReport.contains("AAAAB3Nza"))
        assertFalse(secretReport.contains("nistp256"))
        assertTrue(secretReport.contains("  - [redacted] port=22 auth=TAILSCALE_SSH\n"))
        assertTrue(secretReport.contains("IME: package=unknown"))
    }

    @Test
    fun shareThresholdChecksUtf8BytesAndAtomicCacheFileOverwritesCleanly() {
        val exact = "a".repeat(DIAGNOSTIC_SHARE_FILE_THRESHOLD_BYTES)
        assertFalse(exceedsInlineShareLimit(exact))
        assertTrue(exceedsInlineShareLimit(exact + "b"))
        // Multi-byte UTF-8 character counts 4 bytes, not 2 UTF-16 code units.
        assertTrue(exceedsInlineShareLimit("😀", thresholdBytes = 3))
        assertFalse(exceedsInlineShareLimit("😀", thresholdBytes = 4))

        val cacheDir = Files.createTempDirectory("diag-share-test").toFile()
        try {
            val first = writeDiagnosticShareFile(cacheDir, "first report")
            assertEquals("first report", first.readText())
            assertEquals("tntmux-bug-report.txt", first.name)
            val second = writeDiagnosticShareFile(cacheDir, "second report")
            assertNotEquals(first.absolutePath, second.absolutePath)
            assertEquals("second report", second.readText())
            assertEquals("first report", first.readText())
            assertTrue(first.parentFile!!.listFiles()!!.none { it.name.endsWith(".tmp") })

            // Stale per-share directories expire when pruned, leaving fresh shares intact.
            first.parentFile!!.setLastModified(1_000L)
            pruneStaleDiagnosticShareFiles(
                cacheDir,
                nowMillis = 10_000_000L,
                maxAgeMillis = 60_000L,
            )
            assertFalse(first.exists())
            assertTrue(second.exists())

            deleteDiagnosticShareFile(second)
            assertFalse(second.exists())
            assertFalse(second.parentFile!!.exists())
        } finally {
            cacheDir.deleteRecursively()
        }

        val blocked = Files.createTempFile("diag-share-blocked", ".tmp").toFile()
        try {
            var threw = false
            try {
                writeDiagnosticShareFile(blocked, "cannot write into a regular file")
            } catch (_: Exception) {
                threw = true
            }
            assertTrue(threw)
        } finally {
            blocked.delete()
        }
    }
}
