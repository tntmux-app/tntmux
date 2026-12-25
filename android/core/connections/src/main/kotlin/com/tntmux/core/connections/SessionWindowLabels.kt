package com.tntmux.core.connections

data class TerminalWindow(val id: ULong, val name: String = "", val shellTitle: String = "")

/** Presentation only. Stable tmux identifiers remain routing keys, never labels. */
fun displayTitle(windowName: String, shellTitle: String, hostname: String): String =
    listOf(windowName, shellTitle, hostname).firstOrNull { it.isNotBlank() }?.trim().orEmpty()

/** Number only genuine name collisions; ordering is independent of focus/stacking. */
fun windowLabels(windows: List<TerminalWindow>, hostname: String): Map<ULong, String> {
    val titles = windows.associate { it.id to displayTitle(it.name, it.shellTitle, hostname) }
    return disambiguate(titles)
}

fun <K : Comparable<K>> disambiguate(titles: Map<K, String>): Map<K, String> {
    val counts = titles.values.groupingBy { it }.eachCount()
    val reserved = titles.values.toMutableSet()
    val next = mutableMapOf<String, Int>()
    return titles.toSortedMap().mapValues { (_, title) ->
        if (counts.getValue(title) == 1) title
        else {
            var ordinal = next[title] ?: 1
            while ("$title ($ordinal)" in reserved) ordinal++
            next[title] = ordinal + 1
            "$title ($ordinal)".also { reserved.add(it) }
        }
    }
}
