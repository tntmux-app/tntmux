package org.slf4j

import android.util.Log
import com.tntmux.terminal.termlib.TerminalDiagnostics
import com.tntmux.terminal.termlib.TerminalLogSource
import com.tntmux.terminal.termlib.TerminalWarning

// This shim forwards the upstream SLF4J calls to Android's log without a separate runtime
// dependency.
// The upgrade build catches any upstream SLF4J API this shim does not implement.
internal class Logger(private val tag: String, private val source: TerminalLogSource?) {
    fun debug(message: String) {
        Log.d(tag, message)
    }

    fun warn(message: String, failure: Throwable? = null) {
        Log.w(tag, message, failure)
        TerminalDiagnostics.warn(TerminalWarning.TERMLIB_WARNING, source)
    }

    fun error(message: String, failure: Throwable? = null) {
        Log.e(tag, message, failure)
        TerminalDiagnostics.warn(TerminalWarning.TERMLIB_ERROR, source)
    }
}

internal object LoggerFactory {
    // Android's log tags read best short: the class's simple name.
    fun getLogger(name: String): Logger =
        Logger(name.substringAfterLast('.'), TerminalLogSource.fromLoggerName(name))
}
