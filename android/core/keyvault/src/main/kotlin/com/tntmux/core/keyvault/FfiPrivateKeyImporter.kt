package com.tntmux.core.keyvault

import com.tntmux.ffi.ImportedKey
import com.tntmux.ffi.KeyImportException
import com.tntmux.ffi.parsePrivateKey
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** Parses keys at the bindings boundary and wipes their private material after storage. */
class FfiPrivateKeyImporter(
    private val keys: ImportedKeys,
    private val parse: (String, String?) -> ImportedKey = ::parsePrivateKey,
) : PrivateKeyImporter {
    override suspend fun importKey(
        text: String,
        passphrase: String?,
        fileName: String?,
    ): KeyImportResult {
        currentCoroutineContext().ensureActive()
        val key =
            try {
                parse(text, passphrase)
            } catch (error: KeyImportException) {
                currentCoroutineContext().ensureActive()
                return when (error) {
                    is KeyImportException.PassphraseNeeded,
                    is KeyImportException.WrongPassphrase -> KeyImportResult.PassphraseRequired
                    is KeyImportException.UnsupportedEncryption ->
                        KeyImportResult.UnsupportedEncryption
                    is KeyImportException.Dsa -> KeyImportResult.Dsa
                    is KeyImportException.SecurityKey -> KeyImportResult.SecurityKey
                    is KeyImportException.RsaSize -> KeyImportResult.RsaSize(error.bits)
                    is KeyImportException.Unsupported ->
                        KeyImportResult.Unsupported(error.algorithm)
                    is KeyImportException.NotAKey -> KeyImportResult.Unreadable
                }
            } catch (_: Exception) {
                currentCoroutineContext().ensureActive()
                return KeyImportResult.Unreadable
            }
        return try {
            currentCoroutineContext().ensureActive()
            keys.importKey(key, label(key, fileName)).also { result ->
                if (result is KeyImportResult.Failure) currentCoroutineContext().ensureActive()
            }
        } catch (_: Exception) {
            currentCoroutineContext().ensureActive()
            KeyImportResult.StorageUnavailable
        } finally {
            wipe(key)
        }
    }
}

/** Returns the key's comment, or the filename when the key has no comment. */
private fun label(key: ImportedKey, fileName: String?): String =
    key.publicKey.split(' ', limit = 3).getOrNull(2)?.trim()?.takeIf { it.isNotEmpty() }
        ?: fileName.orEmpty()
