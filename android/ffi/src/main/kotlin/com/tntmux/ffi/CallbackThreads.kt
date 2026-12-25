package com.tntmux.ffi

import com.sun.jna.Callback
import com.sun.jna.CallbackThreadInitializer
import com.sun.jna.Native

/**
 * Keep the core's native threads attached to the JVM between callbacks.
 *
 * By default JNA attaches a native thread for each callback and detaches it afterwards, so every
 * `onPaneDelta` paid an attach and a detach, and ART renamed the thread `Thread-N` each time (which
 * the energy readout's per-thread CPU saw as new threads). Attached once and kept, the core's tokio
 * workers keep the name `tntmux-core`; JNA detaches them when they exit.
 *
 * JNA reads the initializer only when it first creates a callback's native entry point, which
 * happens when the bindings register these tables on the first FFI call, so this must run before
 * any FFI call: [productionCore] runs it before it installs the diagnostics listener and constructs
 * the core. Every callback in the generated tables is covered, so a new listener method needs no
 * change here; reading the tables does not load the library.
 */
fun keepCallbackThreadsAttached() {
    val initializer = CallbackThreadInitializer(true, false, "tntmux-core")
    var registered = 0
    val tables =
        listOf<Any>(
            uniffiCallbackInterfaceEventListener.vtable,
            uniffiCallbackInterfaceSignInListener.vtable,
            uniffiCallbackInterfaceCredentialSource.vtable,
            uniffiCallbackInterfaceDiagnosticListener.vtable,
        )
    for (table in tables) {
        for (field in table.javaClass.fields) {
            val callback = field.get(table) as? Callback ?: continue
            Native.setCallbackThreadInitializer(callback, initializer)
            registered++
        }
    }
    check(registered > 0) { "no generated callbacks found to keep attached" }
}

/**
 * The app's core: its worker threads stay attached to the JVM between callbacks, and its sessions'
 * pane output can take the raw path ([RawPaneOutput]).
 */
fun productionCore(config: CoreConfig, diagnostics: DiagnosticListener): TntmuxCore {
    keepCallbackThreadsAttached()
    installDiagnosticListener(diagnostics)
    return TntmuxCore(config).also(RawPaneOutput::register)
}
