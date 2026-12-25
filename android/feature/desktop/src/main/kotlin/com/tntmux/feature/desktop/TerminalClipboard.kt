package com.tntmux.feature.desktop

import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.content.res.Resources
import android.os.Build
import android.os.PersistableBundle
import android.widget.Toast
import com.tntmux.core.workspace.PasteRequestResult

/** Literal clipboard boundary: never dereference a URI or coerce an Intent. */
internal class TerminalClipboard(
    private val resources: Resources,
    private val read: () -> ClipData?,
    private val write: (ClipData) -> Unit,
    private val sdkInt: Int = Build.VERSION.SDK_INT,
) {
    constructor(
        resources: Resources,
        manager: ClipboardManager,
    ) : this(resources, { manager.primaryClip }, manager::setPrimaryClip)

    fun literalText(): String? =
        try {
            val clip = read()
            if (clip == null || clip.itemCount == 0) null else clip.getItemAt(0).text?.toString()
        } catch (_: RuntimeException) {
            null
        }

    fun copySelection(text: String) {
        val clip =
            ClipData.newPlainText(resources.getString(R.string.desktop_terminal_selection), text)
        if (sdkInt >= Build.VERSION_CODES.TIRAMISU) {
            clip.description.extras =
                PersistableBundle().apply {
                    putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true)
                }
        }
        try {
            write(clip)
        } catch (_: RuntimeException) {
            // Copy is explicit best-effort platform work, never a terminal crash.
        }
    }
}

private fun pasteResultMessage(result: PasteRequestResult): Int? =
    when (result) {
        PasteRequestResult.QUEUED -> null
        PasteRequestResult.NO_TEXT -> R.string.desktop_paste_no_text
        PasteRequestResult.TOO_LARGE -> R.string.desktop_paste_too_large
        PasteRequestResult.BUSY -> R.string.desktop_paste_busy
        PasteRequestResult.NOT_LIVE -> R.string.desktop_paste_not_live
    }

internal fun showPasteResult(context: Context, result: PasteRequestResult) {
    val message = pasteResultMessage(result)
    if (message != null) Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
}
