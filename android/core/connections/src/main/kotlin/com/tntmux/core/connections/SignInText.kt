package com.tntmux.core.connections

/** The site an https sign-in link opens, named before the user follows it. */
fun signInSite(url: String): String =
    url.removePrefix("https://").substringBefore('/').substringBefore('?').substringBefore('#')
