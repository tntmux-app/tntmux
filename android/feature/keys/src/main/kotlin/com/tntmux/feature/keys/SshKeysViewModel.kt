package com.tntmux.feature.keys

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.tntmux.core.keyvault.ImportedSshKey
import com.tntmux.core.keyvault.KeyImportResult
import com.tntmux.core.keyvault.KeyStorage
import com.tntmux.core.keyvault.PrivateKeyImporter
import com.tntmux.core.keyvault.SshKeyCatalog
import com.tntmux.core.model.text.isDisplaySafe
import com.tntmux.core.ui.UiMessage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.retryWhen
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** The largest file the app reads as a key: far more than any key it imports. */
const val MAX_KEY_FILE = 64 * 1024

/**
 * How long the key list first waits before reading the keys again after it couldn't; it doubles, to
 * 64 times this.
 */
const val KEY_LIST_RETRY_MILLIS = 5_000L

/** A file larger than [MAX_KEY_FILE]: no key the app imports. */
class KeyFileTooLarge : Exception()

/**
 * A key file as the system's file picker gives it: at most [MAX_KEY_FILE] bytes, and its name if it
 * has one.
 */
class KeyFile(
    val bytes: ByteArray,
    val name: String?,
)

/** An imported key as a list shows it. */
data class KeyRow(
    val id: String,
    val label: String,
    /** Such as `RSA 3072`. */
    val type: String,
    val fingerprint: String,
    val storage: KeyStorage,
    /** Its OpenSSH public line, for a host's authorized_keys. */
    val publicKey: String,
)

/** Where an import is. */
sealed interface KeyImportUi {
    data object Idle : KeyImportUi

    /** An import the screen [owner] started. */
    sealed interface Owned : KeyImportUi {
        val owner: String
    }

    /** Reading, decrypting, or storing the key. */
    data class Working(override val owner: String) : Owned

    /** An encrypted key waits for its passphrase; [wrong] after one that didn't open it. */
    data class Passphrase(val wrong: Boolean, override val owner: String) : Owned

    /** The one line saying why the key wasn't imported. */
    data class Failed(val message: UiMessage.Resource, override val owner: String) : Owned

    /** [keyId] is imported, now or before, for its screen to choose. */
    data class Imported(val keyId: String, override val owner: String) : Owned
}

data class SshKeysUi(
    /** In name order. */
    val keys: List<KeyRow> = emptyList(),
    val import: KeyImportUi = KeyImportUi.Idle,
    /** Why the last delete didn't happen, until the next, or until the keys' screen opens again. */
    val deleteError: Int? = null,
)

/** What a screen asks of an import. */
interface KeyImportActions {
    /**
     * Imports the key in the file [read] reads, blocking, on the I/O dispatcher, for the screen
     * [owner], unless an import is already under way. A file too large is [KeyFileTooLarge].
     */
    fun importFile(
        owner: String,
        read: () -> KeyFile,
    )

    fun submitPassphrase(passphrase: String)

    /**
     * Ends [owner]'s import, if it has the current one, forgetting any key file waiting for its
     * passphrase.
     */
    fun cancelImport(owner: String)

    /** The screen has shown an import's result. */
    fun importShown()
}

/** What the SSH keys screen asks: imports, and deleting an imported key. */
interface SshKeyActions : KeyImportActions {
    /** Deletes the imported key [keyId]; hosts that use it then ask for another. */
    fun deleteKey(keyId: String)

    /** Forgets why an earlier delete didn't happen: the keys' screen opened again. */
    fun clearDeleteError()
}

/**
 * The app's imported keys, and importing another from a file: one import at a time. A file waits in
 * memory only for its passphrase, and only an encrypted one asks for that. A passphrase is never
 * kept.
 */
class SshKeysViewModel(
    private val vault: SshKeyCatalog,
    private val importer: PrivateKeyImporter,
    /** The view model's own scope for its work, which clearing the view model cancels. */
    scope: CoroutineScope,
    private val dispatcher: CoroutineDispatcher = Dispatchers.IO,
) : ViewModel(scope), SshKeyActions {
    private val mutableState = MutableStateFlow(SshKeysUi())
    val state: StateFlow<SshKeysUi> = mutableState

    /** An encrypted key file waiting for its passphrase. */
    private var waiting: KeyFileText? = null
    private var job: Job? = null

    init {
        // Keys that can't be read list as none until they can, read again less often each time.
        vault.importedKeys
            .retryWhen { _, attempt ->
                emit(emptyList())
                delay(KEY_LIST_RETRY_MILLIS shl attempt.toInt().coerceAtMost(6))
                true
            }
            .onEach { keys ->
                mutableState.value =
                    mutableState.value.copy(keys = keys.map(::row).sortedWith(byName))
            }
            .launchIn(viewModelScope)
    }

    override fun importFile(
        owner: String,
        read: () -> KeyFile,
    ) {
        val current = mutableState.value.import
        if (current is KeyImportUi.Working || current is KeyImportUi.Passphrase) return
        show(KeyImportUi.Working(owner))
        job = viewModelScope.launch { finish(withContext(dispatcher) { fromFile(owner, read) }) }
    }

    override fun submitPassphrase(passphrase: String) {
        val text = waiting?.takeIf { mutableState.value.import is KeyImportUi.Passphrase } ?: return
        show(KeyImportUi.Working(text.owner))
        job = viewModelScope.launch {
            finish(withContext(dispatcher) { attempt(text, passphrase) })
        }
    }

    override fun cancelImport(owner: String) {
        val current = mutableState.value.import
        if (current !is KeyImportUi.Owned || current.owner != owner) return
        job!!.cancel()
        waiting = null
        show(KeyImportUi.Idle)
    }

    override fun importShown() {
        val shown = mutableState.value.import
        if (shown is KeyImportUi.Imported || shown is KeyImportUi.Failed) show(KeyImportUi.Idle)
    }

    override fun deleteKey(keyId: String) {
        clearDeleteError()
        viewModelScope.launch {
            try {
                withContext(dispatcher) { vault.delete(keyId) }
            } catch (error: Exception) {
                if (error is CancellationException) throw error
                mutableState.value =
                    mutableState.value.copy(deleteError = R.string.keys_delete_busy)
            }
        }
    }

    override fun clearDeleteError() {
        mutableState.value = mutableState.value.copy(deleteError = null)
    }

    /** The file's key, imported, its bytes wiped however it ends. */
    private suspend fun fromFile(
        owner: String,
        read: () -> KeyFile,
    ): Attempt {
        val file =
            try {
                read()
            } catch (error: Exception) {
                return Attempt(
                    KeyImportUi.Failed(
                        if (error is KeyFileTooLarge)
                            UiMessage.Resource(R.string.keys_file_too_large)
                        else UiMessage.Resource(R.string.keys_file_unreadable),
                        owner,
                    ),
                )
            }
        val text =
            try {
                KeyFileText(file.bytes.toString(Charsets.UTF_8), file.name, owner)
            } finally {
                file.bytes.fill(0)
            }
        return attempt(text, passphrase = null)
    }

    /** Imports a key off the main thread and returns the state to show on it. */
    private suspend fun attempt(
        text: KeyFileText,
        passphrase: String?,
    ): Attempt =
        when (val result = importer.importKey(text.text, passphrase, text.name)) {
            is KeyImportResult.Imported -> Attempt(KeyImportUi.Imported(result.id, text.owner))
            KeyImportResult.PassphraseRequired ->
                Attempt(
                    KeyImportUi.Passphrase(wrong = passphrase != null, text.owner),
                    waiting = text,
                )
            is KeyImportResult.Failure ->
                Attempt(KeyImportUi.Failed(failureMessage(result), text.owner))
        }

    private fun finish(attempt: Attempt) {
        waiting = attempt.waiting
        show(attempt.shown)
    }

    private fun show(import: KeyImportUi) {
        mutableState.value = mutableState.value.copy(import = import)
    }

    private class KeyFileText(
        /** Encrypted whenever it waits for a passphrase. */
        val text: String,
        val name: String?,
        val owner: String,
    )

    /** What an attempt shows, and the key file it leaves waiting for a passphrase. */
    private class Attempt(
        val shown: KeyImportUi,
        val waiting: KeyFileText? = null,
    )

    private companion object {
        val byName: Comparator<KeyRow> =
            compareBy<KeyRow, String>(String.CASE_INSENSITIVE_ORDER) { it.label }.thenBy { it.id }

        fun row(imported: ImportedSshKey): KeyRow =
            imported.key.let {
                KeyRow(imported.id, it.name, it.typeName, it.fingerprint, it.storage, it.publicKey)
            }
    }
}

/** Returns the error to show in the key picker. */
private fun failureMessage(failure: KeyImportResult.Failure): UiMessage.Resource =
    when (failure) {
        KeyImportResult.Unreadable -> UiMessage.Resource(R.string.keys_not_private_key)
        KeyImportResult.UnsupportedEncryption ->
            UiMessage.Resource(R.string.keys_unsupported_encryption)
        KeyImportResult.Dsa -> UiMessage.Resource(R.string.keys_dsa)
        KeyImportResult.SecurityKey -> UiMessage.Resource(R.string.keys_security_key)
        is KeyImportResult.RsaSize ->
            UiMessage.Resource(R.string.keys_rsa_size, failure.bits.toString())
        is KeyImportResult.Unsupported ->
            failure.algorithm
                .takeIf { it.length <= 64 && it.isDisplaySafe() }
                ?.let { UiMessage.Resource(R.string.keys_named_key_type, it) }
                ?: UiMessage.Resource(R.string.keys_unsupported_type)
        KeyImportResult.RsaRequiresHardware ->
            UiMessage.Resource(R.string.keys_rsa_requires_hardware)
        KeyImportResult.KeyPreparationFailed -> UiMessage.Resource(R.string.keys_key_preparation)
        KeyImportResult.StorageUnavailable -> UiMessage.Resource(R.string.keys_import_busy)
    }
