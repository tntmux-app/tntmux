package com.tntmux.core.keyvault

import androidx.datastore.core.DataStore
import com.tntmux.core.secrets.EncryptedToken
import com.tntmux.core.secrets.TokenCipher
import com.tntmux.ffi.GeneratedKey
import com.tntmux.ffi.ImportedKey
import com.tntmux.ffi.ImportedKeyMaterial
import java.security.KeyPairGenerator
import java.security.PublicKey
import java.security.interfaces.RSAPrivateCrtKey
import java.util.Base64
import java.util.UUID
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals

/** A vault backed by an in-memory store for testing callers. */
fun inMemorySshKeyVault(
    keystore: KeystoreOps = FakeKeystoreOps(),
    cipher: TokenCipher = SealingCipher(),
): SshKeyVault = testSshKeyVault(keystore = keystore, cipher = cipher)

/** A JDK RSA key as the core hands one over; [fingerprint] names it for the vault. */
fun rsaKey(
    bits: Int,
    fingerprint: String = "SHA256:rsa-${UUID.randomUUID()}",
): Pair<ImportedKey, PublicKey> {
    val pair = KeyPairGenerator.getInstance("RSA").apply { initialize(bits) }.generateKeyPair()
    val private = pair.private as RSAPrivateCrtKey
    val material =
        ImportedKeyMaterial.Rsa(
            private.modulus.toByteArray(),
            private.publicExponent.toByteArray(),
            private.privateExponent.toByteArray(),
            private.primeP.toByteArray(),
            private.primeQ.toByteArray(),
            private.crtCoefficient.toByteArray(),
        )
    return ImportedKey(
        "ssh-rsa",
        bits.toUInt(),
        "ssh-rsa AAAAB3rsa test",
        fingerprint,
        byteArrayOf(1, 2, 3),
        material,
    ) to pair.public
}

internal val RAW_PUBLIC = ByteArray(32) { (it + 1).toByte() }
internal val ED25519_SPKI =
    byteArrayOf(0x30, 0x2a, 0x30, 0x05, 0x06, 0x03, 0x2b, 0x65, 0x70, 0x03, 0x21, 0x00) + RAW_PUBLIC
internal const val SEALED_LINE = "ssh-ed25519 AAAAsealed tntmux-android"

/** A vault over stand-ins: the core's key functions are native, which host tests don't load. */
internal fun testSshKeyVault(
    store: DataStore<SshKeys> = MemorySshKeys(),
    keystore: KeystoreOps = FakeKeystoreOps(),
    cipher: TokenCipher = SealingCipher(),
    generate: () -> GeneratedKey = { GeneratedKey(byteArrayOf(1, 2, 3), SEALED_LINE) },
): SshKeyVault =
    SshKeyVault(
        store,
        keystore,
        cipher,
        generate = { comment ->
            assertEquals(DEVICE_KEY_COMMENT, comment)
            generate()
        },
        publicLine = { raw, comment ->
            "ssh-ed25519 ${Base64.getEncoder().encodeToString(raw)} $comment"
        },
        fingerprint = { "SHA256:${it.length}" },
    )

internal class MemorySshKeys(initial: SshKeys = SshKeys()) : DataStore<SshKeys> {
    override val data = MutableStateFlow(initial)

    override suspend fun updateData(transform: suspend (SshKeys) -> SshKeys): SshKeys =
        transform(data.value).also { data.value = it }
}

/**
 * The Keystore's work: one fixed Ed25519 public key, imports kept or not as a test says, and a
 * "signature" that is 9 followed by the data.
 */
class FakeKeystoreOps(var hardware: Boolean = true) : KeystoreOps {
    var spki: () -> ByteArray? = { ED25519_SPKI }
    var signFailure: Exception? = null
    var deleteFailure: Exception? = null
    var importInHardware: () -> Boolean = { true }
    val generated = mutableListOf<String>()
    val signed = mutableListOf<String>()
    val algorithms = mutableListOf<String>()
    val deleted = mutableListOf<String>()
    val imports = mutableListOf<FakeImport>()

    class FakeImport(
        val alias: String,
        val key: java.security.PrivateKey,
        val certificate: java.security.cert.Certificate,
        val digests: List<String>,
        /** The key's encoding as the Keystore read it. */
        val encoded: ByteArray,
    )

    override fun importKey(
        alias: String,
        key: java.security.PrivateKey,
        certificate: java.security.cert.Certificate,
        digests: List<String>,
    ): Boolean {
        imports += FakeImport(alias, key, certificate, digests, key.encoded)
        return importInHardware()
    }

    override val hardwareEd25519: Boolean
        get() = hardware

    override var importsEd25519 = false

    override fun generateEd25519(alias: String): ByteArray? {
        generated += alias
        return spki()
    }

    override fun sign(
        alias: String,
        algorithm: String,
        data: ByteArray,
    ): ByteArray {
        signFailure?.let { throw it }
        signed += alias
        algorithms += algorithm
        return byteArrayOf(9) + data
    }

    override fun delete(alias: String) {
        deleted += alias
        deleteFailure?.let { throw it }
    }
}

/** An AES-GCM envelope's shape around the plaintext itself, under the SSH keys' wrap alias. */
class SealingCipher(
    private val encryptFailure: Exception? = null,
) : TokenCipher {
    var decryptFailure: Exception? = null
    val encrypted = mutableListOf<ByteArray>()
    val aads = mutableListOf<String>()

    override fun encrypt(
        plaintext: ByteArray,
        aad: ByteArray,
    ): EncryptedToken {
        encryptFailure?.let { throw it }
        encrypted += plaintext.copyOf()
        aads += aad.toString(Charsets.UTF_8)
        return EncryptedToken(
            keyAlias = SSH_KEY_WRAP_ALIAS,
            ivBase64 = Base64.getEncoder().encodeToString(ByteArray(12)),
            ciphertextBase64 = Base64.getEncoder().encodeToString(plaintext + ByteArray(16)),
        )
    }

    override fun decrypt(
        token: EncryptedToken,
        aad: ByteArray,
    ): ByteArray {
        decryptFailure?.let { throw it }
        aads += aad.toString(Charsets.UTF_8)
        val raw = Base64.getDecoder().decode(token.ciphertextBase64)
        return raw.copyOf(raw.size - 16)
    }
}
