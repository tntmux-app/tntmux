package com.tntmux.diagnostics

import android.app.Activity
import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.PersistableBundle
import android.os.SystemClock
import android.util.Log
import android.widget.Toast
import com.tntmux.ffi.DiagnosticListener
import com.tntmux.terminal.termlib.TerminalBreadcrumb
import com.tntmux.terminal.termlib.TerminalBreadcrumbSink
import com.tntmux.terminal.termlib.TerminalDiagnosticLogger
import com.tntmux.terminal.termlib.TerminalLogSource
import com.tntmux.terminal.termlib.TerminalWarning

private const val ANDROID_WARNING_WINDOW_SECONDS = 10
private const val ANDROID_WARNING_BURST = 16
private const val DIAGNOSTICS_TAG = "TNTmuxDiagnostics"

internal class DiagnosticHistory(private val elapsedSeconds: () -> Long) {
    private val first = ArrayList<String>(8)
    private val recent = ArrayDeque<String>(120)
    private var androidWindowStart = 0L
    private var androidAdmitted = 0
    private var androidSuppressed = 0

    @Synchronized fun appendNative(message: String): String = append(elapsedSeconds(), message)

    @Synchronized
    fun appendAndroid(warning: TerminalWarning, source: TerminalLogSource?): String? {
        val now = elapsedSeconds()
        if (now - androidWindowStart >= ANDROID_WARNING_WINDOW_SECONDS) {
            androidWindowStart = now
            androidAdmitted = 0
        }
        if (androidAdmitted == ANDROID_WARNING_BURST) {
            androidSuppressed++
            return null
        }
        androidAdmitted++
        val message = buildString {
            append(warning.label)
            if (source != null) append(" tag=${source.label}")
            if (androidSuppressed > 0) append(" suppressed=$androidSuppressed")
        }
        androidSuppressed = 0
        return append(now, message)
    }

    private fun append(now: Long, message: String): String {
        val entry = "+${now}s $message"
        if (first.size < 8) {
            first.add(entry)
        } else {
            if (recent.size == 120) recent.removeFirst()
            recent.addLast(entry)
        }
        return entry
    }

    @Synchronized fun snapshot(): List<String> = first + recent
}

/**
 * Receives the safe native warning stream, fixed warning labels, and state-transition breadcrumbs
 * from Android producers.
 */
object SupportDiagnostics : DiagnosticListener, TerminalDiagnosticLogger, TerminalBreadcrumbSink {
    private val startedAt = SystemClock.elapsedRealtime()
    private val history = DiagnosticHistory { (SystemClock.elapsedRealtime() - startedAt) / 1_000 }
    val ring = DiagnosticRing(elapsedMs = { SystemClock.elapsedRealtime() - startedAt })

    override fun onDiagnostic(message: String) {
        Log.w(DIAGNOSTICS_TAG, history.appendNative(message))
    }

    override fun warn(warning: TerminalWarning, source: TerminalLogSource?) {
        history.appendAndroid(warning, source)?.let { Log.w(DIAGNOSTICS_TAG, it) }
    }

    override fun record(event: TerminalBreadcrumb, arg0: Int, arg1: Int, entityId: String?) {
        val normalizedArg0 =
            when (event) {
                TerminalBreadcrumb.SELECTION_COPY,
                TerminalBreadcrumb.SELECTION_SHARE -> lengthBucket(arg0.toLong())
                else -> arg0
            }
        ring.record(event.toBreadcrumbCode(), normalizedArg0, arg1, entityId)
    }

    /** Returns an atomic snapshot of onset and recent native/Android warnings. */
    fun warningsSnapshot(): List<String> = history.snapshot()

    /** Copies a formatted diagnostic or bug [report] to Android's clipboard. */
    fun copyReport(context: Context, report: String) {
        val clip = ClipData.newPlainText(context.getString(R.string.diagnostics_clip_label), report)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            clip.description.extras =
                PersistableBundle().apply {
                    putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true)
                }
        }
        try {
            val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            clipboard.setPrimaryClip(clip)
        } catch (_: RuntimeException) {
            Toast.makeText(context, R.string.diagnostics_copy_failed, Toast.LENGTH_SHORT).show()
            return
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            Toast.makeText(context, R.string.diagnostics_copied, Toast.LENGTH_SHORT).show()
        }
    }

    /**
     * Shares [report] through Android's chooser (`ACTION_SEND`). Pass [attachmentUri] when the
     * report is attached as a `FileProvider` stream instead of inline text.
     */
    fun shareReport(context: Context, report: String, attachmentUri: Uri? = null) {
        val subject = context.getString(R.string.diagnostics_share_subject)
        val send =
            Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_SUBJECT, subject)
                if (attachmentUri != null) {
                    putExtra(Intent.EXTRA_STREAM, attachmentUri)
                    clipData =
                        ClipData(subject, arrayOf("text/plain"), ClipData.Item(attachmentUri))
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                } else {
                    putExtra(Intent.EXTRA_TEXT, report)
                }
            }
        val chooser =
            Intent.createChooser(send, subject).apply {
                if (context !is Activity) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        try {
            context.startActivity(chooser)
        } catch (_: RuntimeException) {
            showShareFailed(context)
        }
    }

    /** Surfaces a share preparation or dispatch failure without crashing. */
    fun showShareFailed(context: Context) {
        Toast.makeText(context, R.string.diagnostics_share_failed, Toast.LENGTH_SHORT).show()
    }
}
