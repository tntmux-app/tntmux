package com.tntmux.core.keyvault

import android.annotation.SuppressLint
import android.content.pm.PackageManager
import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyInfo
import android.security.keystore.KeyProperties
import android.security.keystore.KeyProtection
import android.util.Base64
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.tntmux.ffi.generateEd25519Key
import com.tntmux.ffi.parsePrivateKey
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.PrivateKey
import java.security.PublicKey
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.security.spec.X509EncodedKeySpec
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Checks key import and signing on Android. The vault keeps supported keys in secure hardware. When
 * the hardware can't hold a key, the vault encrypts Ed25519 and ECDSA keys and refuses RSA.
 */
@RunWith(AndroidJUnit4::class)
class KeystoreImportInstrumentationTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @After
    fun closeVaultScope() {
        scope.cancel()
    }

    @Test
    fun anEd25519KeyImportsIntoTheKeystoreAndIsKeptThereOnlyInSecureHardware() {
        val generated = generateEd25519Key("keystore import")
        fun parsed() = parsePrivateKey(String(generated.privateKey), null)
        val blob = Base64.decode(generated.publicKey.split(' ')[1], Base64.DEFAULT)
        val data = "keystore import".encodeToByteArray()
        val android17 = Build.VERSION.SDK_INT >= 37
        assertEquals(
            android17 && keyMintHasCurve25519(),
            AndroidKeystoreOps(context).importsEd25519,
        )

        if (android17) {
            // The Keystore takes the key as the app gives it, and signs with it. Its certificate
            // holds the key's public
            // half, which verifies the signature in software.
            val import = keystoreImport(parsed())
            val keystore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
            val alias = "tntmux-import-probe"
            try {
                keystore.setEntry(
                    alias,
                    KeyStore.PrivateKeyEntry(import.privateKey, arrayOf(import.certificate)),
                    KeyProtection.Builder(KeyProperties.PURPOSE_SIGN)
                        .setDigests(KeyProperties.DIGEST_NONE)
                        .build(),
                )
                val signature =
                    Signature.getInstance("Ed25519").run {
                        initSign(keystore.getKey(alias, null) as PrivateKey)
                        update(data)
                        sign()
                    }
                val stored = keystore.getCertificate(alias).publicKey.encoded
                assertArrayEquals(
                    "the certificate's key is the line's",
                    blob.copyOfRange(blob.size - 32, blob.size),
                    stored.copyOfRange(stored.size - 32, stored.size),
                )
                val public =
                    KeyFactory.getInstance("Ed25519").generatePublic(X509EncodedKeySpec(stored))
                assertTrue(
                    Signature.getInstance("Ed25519").run {
                        initVerify(public)
                        update(data)
                        verify(signature)
                    },
                )
            } finally {
                keystore.deleteEntry(alias)
            }
        }

        // The app's own import: in the Keystore only where it makes Ed25519 keys in its secure
        // hardware, else encrypted.
        // No test device's hardware holds them, so the first branch runs only on a phone's.
        val sshKeys = androidSshKeyVault(context, scope)
        val id =
            (runBlocking { sshKeys.importKey(parsed(), "keystore import") }
                    as KeyImportResult.Imported)
                .id
        try {
            val key = runBlocking { sshKeys.key(id) }!!
            assertEquals(generated.publicKey, key.publicKey)
            // Android 13 and later make Ed25519 keys, but only 17 imports them.
            if (android17 && ed25519InSecureHardware()) {
                assertEquals(KeyStorage.KEYSTORE, key.storage)
                assertEquals(64, runBlocking { sshKeys.sign(id, "ssh-ed25519", data) }.size)
            } else {
                assertEquals(KeyStorage.ENCRYPTED, key.storage)
                // An unencrypted OpenSSH private key holds its public key's blob as is.
                val private = runBlocking { sshKeys.unseal(id) }.toString(Charsets.UTF_8)
                val body =
                    Base64.decode(
                        private.lines().filterNot { it.startsWith("-----") }.joinToString(""),
                        Base64.DEFAULT,
                    )
                assertTrue(
                    "the decrypted key isn't the one imported",
                    (0..body.size - blob.size).any { at ->
                        blob.indices.all { body[at + it] == blob[it] }
                    },
                )
            }
        } finally {
            runBlocking { sshKeys.delete(id) }
        }
        assertNull(runBlocking { sshKeys.key(id) })
    }

    @Test
    fun rsaImportNeedsHardwareAndSignsWithBothSha2Algorithms() = runBlocking {
        val vault = androidSshKeyVault(context, scope)
        val pair = KeyPairGenerator.getInstance("RSA").apply { initialize(3072) }.generateKeyPair()
        val imported = parsePrivateKey(pkcs8(pair.private), null)
        assertEquals("ssh-rsa", imported.algorithm)
        if (!keystoreHoldsInHardware(KeyProperties.KEY_ALGORITHM_RSA)) {
            val refused = vault.importKey(imported, "test RSA")
            assertEquals(
                "RSA without hardware backing is refused",
                KeyImportResult.RsaRequiresHardware,
                refused,
            )
            return@runBlocking
        }

        val id = (vault.importKey(imported, "test RSA") as KeyImportResult.Imported).id
        try {
            assertEquals(KeyStorage.KEYSTORE, vault.key(id)?.storage)
            val data = "RSA key import".encodeToByteArray()
            for ((ssh, jca) in
                listOf("rsa-sha2-256" to "SHA256withRSA", "rsa-sha2-512" to "SHA512withRSA")) {
                assertTrue(ssh, verifies(pair.public, jca, data, vault.sign(id, ssh, data)))
                Log.i(SIGNING_TEST_TAG, "Verified hardware signature for $ssh")
            }
        } finally {
            vault.delete(id)
        }
        assertKeyRemoved(vault, id)
    }

    @Test
    fun ecdsaImportsSignInHardwareOrUnsealTheSameKey() = runBlocking {
        val vault = androidSshKeyVault(context, scope)
        val hardware = keystoreHoldsInHardware(KeyProperties.KEY_ALGORITHM_EC)
        val data = "ECDSA key import".encodeToByteArray()
        for ((curve, bits, jca) in
            listOf(
                Triple("secp256r1", 256, "SHA256withECDSA"),
                Triple("secp384r1", 384, "SHA384withECDSA"),
                Triple("secp521r1", 521, "SHA512withECDSA"),
            )) {
            val pair =
                KeyPairGenerator.getInstance("EC")
                    .apply { initialize(ECGenParameterSpec(curve)) }
                    .generateKeyPair()
            val imported = parsePrivateKey(pkcs8(pair.private), null)
            val line = imported.publicKey
            val id = (vault.importKey(imported, "test ECDSA") as KeyImportResult.Imported).id
            try {
                val stored = checkNotNull(vault.key(id))
                assertEquals(line, stored.publicKey)
                if (hardware) {
                    assertEquals(curve, KeyStorage.KEYSTORE, stored.storage)
                    assertTrue(
                        curve,
                        verifies(
                            pair.public,
                            jca,
                            data,
                            vault.sign(id, "ecdsa-sha2-nistp$bits", data),
                        ),
                    )
                    Log.i(SIGNING_TEST_TAG, "Verified hardware signature for ecdsa-sha2-nistp$bits")
                } else {
                    assertEquals(curve, KeyStorage.ENCRYPTED, stored.storage)
                    val blob = Base64.decode(line.split(' ')[1], Base64.DEFAULT)
                    val privateKey = vault.unseal(id).toString(Charsets.UTF_8)
                    val body =
                        Base64.decode(
                            privateKey
                                .lines()
                                .filterNot { it.startsWith("-----") }
                                .joinToString(""),
                            Base64.DEFAULT,
                        )
                    assertTrue(
                        "the decrypted $curve key isn't the one imported",
                        (0..body.size - blob.size).any { at ->
                            blob.indices.all { body[at + it] == blob[it] }
                        },
                    )
                }
            } finally {
                vault.delete(id)
            }
            assertKeyRemoved(vault, id)
        }
    }

    private suspend fun assertKeyRemoved(vault: SshKeyVault, id: String) {
        assertNull(vault.key(id))
        val keystore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        assertFalse(keystore.containsAlias("tntmux-ssh-key-$id"))
    }

    /** Checks whether this Keystore generates keys of the given algorithm in secure hardware. */
    private fun keystoreHoldsInHardware(algorithm: String): Boolean {
        val alias = "tntmux-test-$algorithm-probe"
        val keystore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        try {
            val pair =
                KeyPairGenerator.getInstance(algorithm, "AndroidKeyStore").run {
                    initialize(
                        KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_SIGN)
                            .setDigests(KeyProperties.DIGEST_SHA256)
                            .build(),
                    )
                    generateKeyPair()
                }
            val info =
                KeyFactory.getInstance(algorithm, "AndroidKeyStore")
                    .getKeySpec(pair.private, KeyInfo::class.java)
            return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                info.securityLevel == KeyProperties.SECURITY_LEVEL_TRUSTED_ENVIRONMENT ||
                    info.securityLevel == KeyProperties.SECURITY_LEVEL_STRONGBOX
            } else {
                @Suppress("DEPRECATION") info.isInsideSecureHardware
            }
        } finally {
            keystore.deleteEntry(alias)
        }
    }

    /**
     * Whether this phone declares KeyMint 2.0, the first with Curve 25519 (and only on Android 13
     * or later).
     */
    @SuppressLint("InlinedApi")
    private fun keyMintHasCurve25519(): Boolean =
        context.packageManager.hasSystemFeature(PackageManager.FEATURE_HARDWARE_KEYSTORE, 200)

    /** Whether the Keystore makes Ed25519 keys in its secure hardware, found by making one. */
    private fun ed25519InSecureHardware(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU || !keyMintHasCurve25519())
            return false
        val alias = "tntmux-import-level-probe"
        val keystore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        try {
            val pair =
                KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, "AndroidKeyStore")
                    .run {
                        initialize(
                            KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_SIGN)
                                .setAlgorithmParameterSpec(ECGenParameterSpec("ed25519"))
                                .setDigests(KeyProperties.DIGEST_NONE)
                                .build(),
                        )
                        generateKeyPair()
                    }
            val level =
                KeyFactory.getInstance(KeyProperties.KEY_ALGORITHM_EC, "AndroidKeyStore")
                    .getKeySpec(pair.private, KeyInfo::class.java)
                    .securityLevel
            return level == KeyProperties.SECURITY_LEVEL_TRUSTED_ENVIRONMENT ||
                level == KeyProperties.SECURITY_LEVEL_STRONGBOX
        } finally {
            keystore.deleteEntry(alias)
        }
    }
}

private const val SIGNING_TEST_TAG = "KeystoreSigningTest"

private fun pkcs8(key: PrivateKey): String =
    "-----BEGIN PRIVATE KEY-----\n${Base64.encodeToString(key.encoded, Base64.DEFAULT)}-----END PRIVATE KEY-----\n"

private fun verifies(
    key: PublicKey,
    algorithm: String,
    data: ByteArray,
    signature: ByteArray,
): Boolean =
    Signature.getInstance(algorithm).run {
        initVerify(key)
        update(data)
        verify(signature)
    }
