package com.tntmux.core.workspace

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** One cancellable hide deadline, never a periodic timer. Main-dispatcher confined. */
class OutputVisibility(private val scope: CoroutineScope, private val changed: (Boolean) -> Unit) {
    private var active = true
    private var hide: Job? = null

    fun update(visible: Boolean, foreground: Boolean) {
        if (visible && foreground) {
            hide?.cancel()
            hide = null
            publish(true)
        } else if (!foreground) {
            hide?.cancel()
            hide = null
            publish(false)
        } else if (active && hide == null) {
            hide = scope.launch {
                delay(HIDDEN_GRACE_MILLIS)
                hide = null
                publish(false)
            }
        }
    }

    /** Hidden at once, with no grace: nothing has shown it yet. */
    fun hide() {
        hide?.cancel()
        hide = null
        publish(false)
    }

    private fun publish(value: Boolean) {
        if (active == value) return
        active = value
        changed(value)
    }

    companion object {
        const val HIDDEN_GRACE_MILLIS = 5_000L
    }
}
