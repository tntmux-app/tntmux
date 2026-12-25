package com.tntmux

import androidx.test.platform.app.InstrumentationRegistry
import com.tntmux.core.keyvault.KeyImportResult
import com.tntmux.ffi.parsePrivateKey
import java.io.File
import kotlinx.coroutines.runBlocking

/**
 * The harness's private key at [path], which `run-device-tests.sh` pushes into the app's storage,
 * imported into the app's own keys as a person imports one: its id, the same each time while the
 * app keeps the key. Hosts sign in with it as SSH-key hosts.
 */
internal fun importHarnessKey(path: String): String {
    check(File(path).isFile) { "The harness key is missing: $path" }
    val keys = InstrumentationRegistry.getInstrumentation().targetContext.appGraph.sshKeys
    val result = runBlocking {
        keys.importKey(parsePrivateKey(File(path).readText(), null), "harness")
    }
    return (result as KeyImportResult.Imported).id
}
