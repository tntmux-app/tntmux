package com.tntmux.diagnostics

import android.content.ClipboardManager
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import com.tntmux.terminal.termlib.TerminalBreadcrumb
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowToast
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37])
@LooperMode(LooperMode.Mode.PAUSED)
class DiagnosticsClipboardTest {
    @Test
    fun diagnosticsCopyConfirmsSuccessOnOlderAndroid() {
        val sdk = Build.VERSION.SDK_INT
        try {
            ReflectionHelpers.setStaticField(Build.VERSION::class.java, "SDK_INT", 27)
            val app = RuntimeEnvironment.getApplication()
            val env =
                collectDiagnosticEnvironment(
                    context = app,
                    versionName = "0.0.1",
                    tileCount = 1,
                    workspacePhase = "active",
                    platformState = null,
                )
            val report =
                formatDiagnosticReport(
                    environment = env,
                    energySummary = null,
                    breadcrumbs = SupportDiagnostics.ring.formatSnapshot(),
                    warnings = SupportDiagnostics.warningsSnapshot(),
                    setupDetails = null,
                )
            SupportDiagnostics.copyReport(app, report)
            val clipboard = checkNotNull(app.getSystemService(ClipboardManager::class.java))
            val clip = checkNotNull(clipboard.primaryClip)
            assertTrue(clip.getItemAt(0).text.toString().startsWith("TNTmux 0.0.1"))
            assertTrue(clip.getItemAt(0).text.toString().contains("API 27"))
            assertNull(clip.description.extras)
            assertEquals("Diagnostics copied", ShadowToast.getTextOfLatestToast())
        } finally {
            ReflectionHelpers.setStaticField(Build.VERSION::class.java, "SDK_INT", sdk)
        }
    }

    @Test
    fun diagnosticsCopySurfacesClipboardFailureWithoutThrowing() {
        val unavailable =
            object : ContextWrapper(RuntimeEnvironment.getApplication()) {
                override fun getSystemService(name: String): Any? {
                    if (name == Context.CLIPBOARD_SERVICE)
                        throw IllegalStateException("clipboard is unavailable")
                    return super.getSystemService(name)
                }
            }
        SupportDiagnostics.copyReport(unavailable, "TNTmux 0.0.1")
        assertEquals("Could not copy diagnostics", ShadowToast.getTextOfLatestToast())
    }

    @Test
    fun diagnosticsCopyIncludesTelemetryAndBreadcrumbsSections() {
        val app = RuntimeEnvironment.getApplication()
        SupportDiagnostics.ring.record(BreadcrumbCode.ACTIVITY_START)
        val env =
            collectDiagnosticEnvironment(
                context = app,
                versionName = "0.2.0",
                tileCount = 2,
                workspacePhase = "active",
                platformState = AndroidEnergyPlatform(app).state(),
            )
        val summary =
            DiagnosticEnergySummary(listOf("state: app=fg service=bg net=wifi display=120Hz"))
        val report =
            formatDiagnosticReport(
                environment = env,
                energySummary = summary,
                breadcrumbs = SupportDiagnostics.ring.formatSnapshot(),
                warnings = SupportDiagnostics.warningsSnapshot(),
                setupDetails = null,
            )
        SupportDiagnostics.copyReport(app, report)
        val clipboard = checkNotNull(app.getSystemService(ClipboardManager::class.java))
        val text = checkNotNull(clipboard.primaryClip).getItemAt(0).text.toString()
        assertTrue(text.contains("Workspace: phase=active tiles=2"))
        assertTrue(text.contains("Platform:"))
        assertTrue(text.contains("Telemetry\nstate: app=fg"))
        assertTrue(text.contains("Breadcrumbs ("))
        assertTrue(text.contains("activity.start"))
        assertTrue(text.contains("Diagnostics (elapsed seconds)"))
    }

    @Test
    fun readDefaultImePackageStripsServiceComponentName() {
        val app = RuntimeEnvironment.getApplication()
        Settings.Secure.putString(
            app.contentResolver,
            Settings.Secure.DEFAULT_INPUT_METHOD,
            "com.google.android.inputmethod.latin/com.android.inputmethod.latin.LatinIME",
        )
        assertEquals("com.google.android.inputmethod.latin", readDefaultImePackage(app))

        Settings.Secure.putString(
            app.contentResolver,
            Settings.Secure.DEFAULT_INPUT_METHOD,
            null,
        )
        assertNull(readDefaultImePackage(app))
    }

    @Test
    fun shareReportLaunchesInlineAndAttachmentChoosersAndHandlesFailure() {
        val app = RuntimeEnvironment.getApplication()
        SupportDiagnostics.shareReport(app, "inline bug report")
        val inlineChooser = shadowOf(app).nextStartedActivity
        assertEquals(Intent.ACTION_CHOOSER, inlineChooser.action)
        @Suppress("DEPRECATION")
        val inlineTarget = inlineChooser.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)!!
        assertEquals(Intent.ACTION_SEND, inlineTarget.action)
        assertEquals("text/plain", inlineTarget.type)
        assertEquals("TNTmux bug report", inlineTarget.getStringExtra(Intent.EXTRA_SUBJECT))
        assertEquals("inline bug report", inlineTarget.getStringExtra(Intent.EXTRA_TEXT))

        val uri = Uri.parse("content://com.tntmux.fileprovider/diagnostics/tntmux-bug-report.txt")
        SupportDiagnostics.shareReport(app, "large bug report", uri)
        val streamChooser = shadowOf(app).nextStartedActivity
        @Suppress("DEPRECATION")
        val streamTarget = streamChooser.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)!!
        assertEquals(Intent.ACTION_SEND, streamTarget.action)
        assertNull(streamTarget.getStringExtra(Intent.EXTRA_TEXT))
        @Suppress("DEPRECATION")
        assertEquals(uri, streamTarget.getParcelableExtra<Uri>(Intent.EXTRA_STREAM))
        assertTrue(streamTarget.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION != 0)
        assertEquals(uri, streamTarget.clipData?.getItemAt(0)?.uri)

        val broken =
            object : ContextWrapper(app) {
                override fun startActivity(intent: Intent?) {
                    throw IllegalStateException("no chooser")
                }
            }
        SupportDiagnostics.shareReport(broken, "inline bug report")
        assertEquals("Could not share bug report", ShadowToast.getTextOfLatestToast())
    }

    @Test
    fun supportDiagnosticsBucketsSelectionLengthsAndRedactsEntityIds() {
        val before = SupportDiagnostics.ring.formatSnapshot().lines.size
        SupportDiagnostics.record(
            TerminalBreadcrumb.SELECTION_COPY,
            arg0 = 200,
            arg1 = 0,
            entityId = "tile-private-name",
        )
        SupportDiagnostics.record(
            TerminalBreadcrumb.SELECTION_SHARE,
            arg0 = 20,
            arg1 = 0,
            entityId = "tile-private-name",
        )
        val tail = SupportDiagnostics.ring.formatSnapshot().lines.takeLast(2)
        assertTrue(SupportDiagnostics.ring.formatSnapshot().lines.size >= before)
        assertTrue(tail[0].contains("selection.copy len=64..255 e="))
        assertTrue(tail[1].contains("selection.share len=16..63 e="))
        assertTrue(tail.none { "tile-private-name" in it || "200" in it })
    }
}
