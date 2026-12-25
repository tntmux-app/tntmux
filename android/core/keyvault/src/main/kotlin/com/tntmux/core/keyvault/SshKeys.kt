package com.tntmux.core.keyvault

import androidx.datastore.core.CorruptionException
import androidx.datastore.core.DataStore
import androidx.datastore.core.Serializer
import com.tntmux.core.connections.TokenSecurityException
import com.tntmux.core.data.readBounded
import com.tntmux.core.secrets.EncryptedToken
import com.tntmux.core.secrets.TokenCipher
import com.tntmux.ffi.GeneratedKey
import com.tntmux.ffi.ImportedKey
import com.tntmux.ffi.ImportedKeyMaterial
import java.io.InputStream
import java.io.OutputStream
import java.security.UnrecoverableKeyException
import java.util.UUID
import javax.crypto.AEADBadTagException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json

/** The id the core knows the device key by. */
const val DEVICE_KEY_ID = "device"

/** The device key's comment, which names it in `authorized_keys`. */
const val DEVICE_KEY_COMMENT = "tntmux-android"

/** The Keystore alias of a device key the secure hardware holds. */
const val DEVICE_KEY_ALIAS = "tntmux-device-key-v1"

/** The Keystore alias of the AES key that encrypts keys the secure hardware can't hold. */
const val SSH_KEY_WRAP_ALIAS = "tntmux-ssh-key-wrap-v1"

private const val SSH_KEYS_SCHEMA = 1

/** The longest name an imported key keeps, in characters (code points). */
const val MAX_KEY_LABEL = 128
private const val MAX_SSH_KEYS_BYTES = 256 * 1024

private fun sealAad(keyId: String): ByteArray =
    "tntmux/ssh-key/v1/$keyId".toByteArray(Charsets.UTF_8)

/** Where a key's private half is kept. */
enum class KeyStorage {
    /** In the Android Keystore, which signs with it. */
    KEYSTORE,

    /** Encrypted with the [SSH_KEY_WRAP_ALIAS] Keystore key. */
    ENCRYPTED,
}

/**
 * A key the app holds. Nothing here is secret: an [KeyStorage.ENCRYPTED] key's private half is
 * [sealed].
 */
@Serializable
data class StoredSshKey(
    /** The OpenSSH public-key line. */
    val publicKey: String,
    /** `SHA256:…` */
    val fingerprint: String,
    val storage: KeyStorage,
    val sealed: EncryptedToken? = null,
    /** An imported key's name in lists; none for the device key. */
    val label: String? = null,
    /** An imported key's type and size, such as "RSA 3072"; none for the device key. */
    val type: String? = null,
) {
    /** Its name in a list: its label, else its type. */
    val name: String
        get() = label ?: typeName

    /** Its type, or nothing for a key that has none (the device key). */
    val typeName: String
        get() = type.orEmpty()
}

@Serializable
data class SshKeys(
    val schema: Int = SSH_KEYS_SCHEMA,
    val keys: Map<String, StoredSshKey> = emptyMap(),
)

object SshKeysCodec {
    private val json = Json {
        encodeDefaults = true
        explicitNulls = false
        ignoreUnknownKeys = true
    }

    fun encode(keys: SshKeys): ByteArray =
        json
            .encodeToString(SshKeys.serializer(), validate(keys))
            .toByteArray(Charsets.UTF_8)
            .also { bytes ->
                require(bytes.size <= MAX_SSH_KEYS_BYTES) { "SSH keys are too large" }
            }

    fun decode(bytes: ByteArray): SshKeys {
        require(bytes.size <= MAX_SSH_KEYS_BYTES) { "SSH keys are too large" }
        return validate(json.decodeFromString(SshKeys.serializer(), bytes.toString(Charsets.UTF_8)))
    }

    private fun validate(keys: SshKeys): SshKeys {
        require(keys.schema == SSH_KEYS_SCHEMA) { "Unsupported SSH-keys schema ${keys.schema}" }
        keys.keys.forEach { (id, key) ->
            require(
                id.isNotBlank() &&
                    id.length <= 128 &&
                    id.none { it.isWhitespace() || it.isISOControl() },
            ) {
                "Invalid SSH key id"
            }
            require(
                key.publicKey.isNotBlank() &&
                    '\n' !in key.publicKey &&
                    key.fingerprint.startsWith("SHA256:"),
            ) {
                "Invalid SSH public key"
            }
            listOfNotNull(key.label, key.type).forEach { text ->
                require(
                    text.codePointCount(0, text.length) <= MAX_KEY_LABEL &&
                        text.none { it.isISOControl() },
                ) {
                    "Invalid SSH key label"
                }
            }
            when (key.storage) {
                KeyStorage.KEYSTORE ->
                    require(key.sealed == null) { "A Keystore key has no sealed copy" }
                KeyStorage.ENCRYPTED ->
                    require(key.sealed?.keyAlias == SSH_KEY_WRAP_ALIAS) {
                        "Unexpected SSH-key wrap"
                    }
            }
        }
        return keys
    }
}

object SshKeysSerializer : Serializer<SshKeys> {
    override val defaultValue = SshKeys()

    override suspend fun readFrom(input: InputStream): SshKeys =
        try {
            SshKeysCodec.decode(input.readBounded(MAX_SSH_KEYS_BYTES, "SSH keys are too large"))
        } catch (error: SerializationException) {
            throw CorruptionException("SSH keys JSON is malformed", error)
        } catch (error: IllegalArgumentException) {
            throw CorruptionException("SSH keys are invalid: ${error.message}", error)
        }

    override suspend fun writeTo(
        t: SshKeys,
        output: OutputStream,
    ) {
        output.write(SshKeysCodec.encode(t))
    }
}

/** The identifying details and actual storage of the saved device key. */
data class DeviceKeyInfo(val fingerprint: String, val storage: KeyStorage)

/** The outcome of requesting the device key's public line. */
sealed interface DeviceKeyAvailability {
    data class Available(val publicKey: String) : DeviceKeyAvailability

    data object Unavailable : DeviceKeyAvailability
}

/** The device key as the features show and copy it. */
interface DeviceKeys {
    /** Returns the public key, provisioning it on the first request. Propagates cancellation. */
    suspend fun publicDeviceKey(): DeviceKeyAvailability

    /** The device key as it's saved: none until it's made, and none again once it's dropped. */
    val savedDeviceKey: Flow<DeviceKeyInfo?>
}

/** An imported key and its id. */
data class ImportedSshKey(
    val id: String,
    val key: StoredSshKey,
)

/** The imported keys available to the key picker. */
interface SshKeyCatalog {
    /** Every imported key, the device key aside, in no set order. */
    val importedKeys: Flow<List<ImportedSshKey>>

    /** See [SshKeyVault.delete]. */
    suspend fun delete(keyId: String)
}

/** Stores keys parsed by the bindings. */
interface ImportedKeys : SshKeyCatalog {
    /** See [SshKeyVault.importKey]. */
    suspend fun importKey(
        key: ImportedKey,
        label: String,
    ): KeyImportResult.StorageOutcome
}

/**
 * A key the vault or the Keystore certainly no longer has. Android reports most Keystore errors,
 * passing ones included, as a bare [UnrecoverableKeyException], so only this one says the key is
 * gone.
 */
class SshKeyGoneException(keyId: String) : UnrecoverableKeyException("No key $keyId")

/**
 * The app's SSH keys. A key whose type the secure hardware holds is generated in the Keystore and
 * never leaves it; any other is encrypted with a Keystore key, decrypted only to sign. Nothing in
 * its file is secret, and the file and the Keystore stay out of backups.
 */
class SshKeyVault
internal constructor(
    private val store: DataStore<SshKeys>,
    private val keystore: KeystoreOps,
    private val cipher: TokenCipher,
    /** A new Ed25519 key with this comment, made outside the Keystore. */
    private val generate: (String) -> GeneratedKey,
    /** An Ed25519 key's OpenSSH line, from its raw public key and its comment. */
    private val publicLine: (ByteArray, String) -> String,
    /** A public-key line's `SHA256:` fingerprint. */
    private val fingerprint: (String) -> String,
) : DeviceKeys, ImportedKeys {
    private val provisioning = Mutex()

    /** Returns the stored key, provisioning it on the first request. */
    suspend fun deviceKey(): StoredSshKey = provisioning.withLock {
        existingDeviceKey()
            ?: provision().also { key ->
                if (key.storage == KeyStorage.KEYSTORE) {
                    saveProvisionedKey(DEVICE_KEY_ID, key)
                    // The record and alias are settled before rechecking the caller's job.
                    currentCoroutineContext().ensureActive()
                } else {
                    store.updateData { it.copy(keys = it.keys + (DEVICE_KEY_ID to key)) }
                }
            }
    }

    override suspend fun publicDeviceKey(): DeviceKeyAvailability =
        try {
            DeviceKeyAvailability.Available(deviceKey().publicKey)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            DeviceKeyAvailability.Unavailable
        }

    override val savedDeviceKey: Flow<DeviceKeyInfo?> =
        store.data
            .map {
                it.keys[DEVICE_KEY_ID]?.let { key -> DeviceKeyInfo(key.fingerprint, key.storage) }
            }
            .distinctUntilChanged()

    override val importedKeys: Flow<List<ImportedSshKey>> =
        store.data
            .map { saved ->
                saved.keys
                    .filterKeys { it != DEVICE_KEY_ID }
                    .map { (id, key) -> ImportedSshKey(id, key) }
            }
            .distinctUntilChanged()

    /** The device key, if it has been made. */
    suspend fun existingDeviceKey(): StoredSshKey? = key(DEVICE_KEY_ID)

    /** The key [keyId], or null when there's none. */
    suspend fun key(keyId: String): StoredSshKey? = store.data.first().keys[keyId]

    /**
     * A Keystore key's signature of [data] for SSH's [algorithm], as the Keystore gives it.
     * Failures are [TokenSecurityException]s, and a key certainly gone is dropped.
     */
    suspend fun sign(
        keyId: String,
        algorithm: String,
        data: ByteArray,
    ): ByteArray {
        val jca = guarded("The SSH key can't sign") { jcaSignatureAlgorithm(algorithm) }
        val key = key(keyId)
        return dropIfGone(keyId, key) {
            guarded("The SSH key can't sign") {
                check(key?.storage == KeyStorage.KEYSTORE) { "No Keystore key $keyId" }
                keystore.sign(alias(keyId), jca, data)
            }
        }
    }

    /**
     * Imports [key] as [label]. A key already imported keeps its id. RSA and ECDSA keys go into the
     * secure hardware where it holds them, and Ed25519 keys from Android 17, where it holds Ed25519
     * keys (KeyMint 2.0). Otherwise an ECDSA or Ed25519 key is encrypted with a hardware key, and
     * an RSA key returns [KeyImportResult.RsaRequiresHardware] when the Keystore declines it. RSA
     * preparation failure returns [KeyImportResult.KeyPreparationFailed]. An unexpected Keystore
     * failure raises [TokenSecurityException] and leaves the key unsaved. This blocks on the
     * Keystore, so call it off the main thread. The vault wipes [key]'s private material on every
     * exit.
     */
    override suspend fun importKey(
        key: ImportedKey,
        label: String,
    ): KeyImportResult.StorageOutcome =
        try {
            provisioning.withLock {
                store.data
                    .first()
                    .keys
                    .entries
                    .firstOrNull { (id, saved) ->
                        id != DEVICE_KEY_ID && saved.fingerprint == key.fingerprint
                    }
                    ?.let {
                        return@withLock KeyImportResult.Imported(it.key)
                    }
                val id = "key-" + UUID.randomUUID().toString().replace("-", "").take(16)
                val import = importHeld(id, key)
                val held = import == HardwareImport.HELD
                if (!held && key.material is ImportedKeyMaterial.Rsa) {
                    return@withLock if (import == HardwareImport.PREPARATION_FAILED) {
                        KeyImportResult.KeyPreparationFailed
                    } else {
                        KeyImportResult.RsaRequiresHardware
                    }
                }
                val name =
                    label
                        .filterNot { it.isISOControl() }
                        .trim()
                        .let { text ->
                            text.substring(
                                0,
                                text.offsetByCodePoints(
                                    0,
                                    minOf(MAX_KEY_LABEL, text.codePointCount(0, text.length)),
                                ),
                            )
                        }
                        .ifEmpty { keyType(key) }
                // A comment can hold anything the key file did; the line is shown and copied.
                val line = key.publicKey.filterNot { it.isISOControl() }
                val stored =
                    if (held) {
                        StoredSshKey(
                            line,
                            key.fingerprint,
                            KeyStorage.KEYSTORE,
                            label = name,
                            type = keyType(key),
                        )
                    } else {
                        val sealed = cipher.encrypt(key.privateKey, sealAad(id))
                        StoredSshKey(
                            line,
                            key.fingerprint,
                            KeyStorage.ENCRYPTED,
                            sealed,
                            name,
                            keyType(key),
                        )
                    }
                saveProvisionedKey(id, stored)
                KeyImportResult.Imported(id)
            }
        } finally {
            wipe(key)
        }

    /**
     * Deletes the imported key [keyId]: its record and any Keystore entry. Hosts that use it then
     * ask for a key.
     */
    override suspend fun delete(keyId: String) {
        require(keyId != DEVICE_KEY_ID) { "The device key isn't deleted by hand" }
        key(keyId)?.let { forget(keyId, it) }
    }

    /**
     * An encrypted key's private half, OpenSSH-encoded, for one signature. A key certainly gone is
     * dropped.
     */
    suspend fun unseal(keyId: String): ByteArray {
        val key = key(keyId)
        return dropIfGone(keyId, key) {
            val sealed =
                key?.sealed
                    ?: throw TokenSecurityException(
                        "No encrypted key $keyId",
                        IllegalStateException(keyId),
                    )
            cipher.decrypt(sealed, sealAad(keyId))
        }
    }

    /**
     * Drops [key], if it's still [keyId]'s, as a key that can't be used any more; the device key is
     * made again the next time it's asked for. A failure that saw an older key never drops the one
     * made since.
     */
    suspend fun forget(
        keyId: String,
        key: StoredSshKey,
    ) {
        provisioning.withLock {
            if (key(keyId) != key) return
            // Once its record goes, its Keystore entry goes too, even if the caller is ended
            // meanwhile.
            withContext(NonCancellable) {
                store.updateData { it.copy(keys = it.keys - keyId) }
                if (key.storage == KeyStorage.KEYSTORE)
                    runCatching { keystore.delete(alias(keyId)) }
            }
        }
    }

    /**
     * A key certainly gone loses its record: one the vault or the Keystore no longer has, or a
     * ciphertext that no key opens or that's malformed. A Keystore error that may pass never costs
     * the key.
     */
    private suspend inline fun <T> dropIfGone(
        keyId: String,
        key: StoredSshKey?,
        block: () -> T,
    ): T =
        try {
            block()
        } catch (error: TokenSecurityException) {
            val gone =
                generateSequence(error.cause) { it.cause }
                    .any {
                        it is SshKeyGoneException ||
                            it is AEADBadTagException ||
                            it is IllegalArgumentException
                    }
            if (gone && key != null) forget(keyId, key)
            throw error
        }

    private enum class HardwareImport {
        HELD,
        DECLINED,
        PREPARATION_FAILED,
    }

    /** Imports [key] into secure hardware. A failed import leaves its alias free. */
    private fun importHeld(
        id: String,
        key: ImportedKey,
    ): HardwareImport {
        // An Ed25519 key goes in only where the Keystore imports one into its hardware: Android 17,
        // with KeyMint 2.0.
        if (key.material is ImportedKeyMaterial.Ed25519 && !keystore.importsEd25519)
            return HardwareImport.DECLINED
        // A key the JCA can't rebuild can't go in, whatever the Keystore.
        val import =
            try {
                keystoreImport(key)
            } catch (_: Exception) {
                return HardwareImport.PREPARATION_FAILED
            }
        return try {
            val held =
                keystore.importKey(alias(id), import.privateKey, import.certificate, import.digests)
            if (held) HardwareImport.HELD else HardwareImport.DECLINED
        } catch (error: Exception) {
            runCatching { keystore.delete(alias(id)) }
            throw TokenSecurityException("The Keystore can't import the SSH key right now", error)
        } finally {
            import.secret?.fill(0)
        }
    }

    /** In the secure hardware where it holds Ed25519 keys, else generated here and encrypted. */
    private fun provision(): StoredSshKey =
        keystore.takeIf { it.hardwareEd25519 }?.let(::held) ?: sealed()

    /** Lets the record write or new Keystore entry cleanup finish if the caller cancels. */
    private suspend fun saveProvisionedKey(keyId: String, key: StoredSshKey) {
        withContext(NonCancellable) {
            try {
                store.updateData { it.copy(keys = it.keys + (keyId to key)) }
            } catch (error: Exception) {
                if (key.storage == KeyStorage.KEYSTORE)
                    runCatching { keystore.delete(alias(keyId)) }
                throw error
            }
        }
    }

    /**
     * Null when the Keystore can't make it, or makes it in software; then no key stays under its
     * alias.
     */
    private fun held(keystore: KeystoreOps): StoredSshKey? =
        try {
            keystore.generateEd25519(DEVICE_KEY_ALIAS)?.let { spki ->
                val line = publicLine(rawEd25519(spki), DEVICE_KEY_COMMENT)
                StoredSshKey(line, fingerprint(line), KeyStorage.KEYSTORE)
            }
        } catch (error: Exception) {
            runCatching { keystore.delete(DEVICE_KEY_ALIAS) }
            if (error is CancellationException) throw error
            null
        }

    private fun sealed(): StoredSshKey {
        val generated = generate(DEVICE_KEY_COMMENT)
        try {
            val sealed = cipher.encrypt(generated.privateKey, sealAad(DEVICE_KEY_ID))
            return StoredSshKey(
                generated.publicKey,
                fingerprint(generated.publicKey),
                KeyStorage.ENCRYPTED,
                sealed,
            )
        } finally {
            generated.privateKey.fill(0)
        }
    }

    private fun alias(keyId: String): String =
        if (keyId == DEVICE_KEY_ID) DEVICE_KEY_ALIAS else "tntmux-ssh-key-$keyId"

    private inline fun <T> guarded(
        message: String,
        block: () -> T,
    ): T =
        try {
            block()
        } catch (error: Exception) {
            throw TokenSecurityException(message, error)
        }
}

/** The 32-byte public key in an Ed25519 key's X.509 encoding. */
internal fun rawEd25519(spki: ByteArray): ByteArray {
    require(
        spki.size == ED25519_SPKI_PREFIX.size + 32 &&
            spki.copyOf(ED25519_SPKI_PREFIX.size).contentEquals(ED25519_SPKI_PREFIX),
    ) {
        "Not an Ed25519 public key"
    }
    return spki.copyOfRange(ED25519_SPKI_PREFIX.size, spki.size)
}

/**
 * SubjectPublicKeyInfo's header for Ed25519 (RFC 8410): the algorithm 1.3.101.112 and a 33-byte bit
 * string.
 */
private val ED25519_SPKI_PREFIX =
    byteArrayOf(0x30, 0x2a, 0x30, 0x05, 0x06, 0x03, 0x2b, 0x65, 0x70, 0x03, 0x21, 0x00)
