package com.tntmux.core.ui

import android.content.Context
import android.content.Intent
import android.net.Uri

/**
 * Opens an external web link (a sign-in prompt, terminal OSC 8 link, or About's repository link) in
 * the browser. Does nothing if no app handles it.
 */
fun openWebLink(context: Context, url: String) {
    // The scheme is lowercased, because intent filters match schemes exactly and browsers name
    // only `http` and `https`.
    runCatching {
        context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url).normalizeScheme()))
    }
}
