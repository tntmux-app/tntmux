package com.tntmux.core.keyvault

import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.security.keystore.KeyProtection
import com.tntmux.core.secrets.AndroidKeyStoreTokenCipher
import java.io.InputStream
import java.io.OutputStream
import java.security.Key
import java.security.KeyFactory
import java.security.KeyFactorySpi
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.KeyPairGeneratorSpi
import java.security.KeyStore
import java.security.KeyStoreException
import java.security.KeyStoreSpi
import java.security.PrivateKey
import java.security.Provider
import java.security.ProviderException
import java.security.PublicKey
import java.security.SecureRandom
import java.security.Security
import java.security.Signature
import java.security.UnrecoverableKeyException
import java.security.cert.Certificate
import java.security.spec.AlgorithmParameterSpec
import java.security.spec.ECGenParameterSpec
import java.security.spec.InvalidKeySpecException
import java.security.spec.KeySpec
import java.security.spec.X509EncodedKeySpec
import java.util.Collections
import java.util.Date
import java.util.Enumeration
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import javax.crypto.KeyGenerator
import javax.crypto.KeyGeneratorSpi
import javax.crypto.SecretKey
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37])
@LooperMode(LooperMode.Mode.PAUSED)
class AndroidKeystoreAdapterTest {
    @Test
    fun theKeystoreAdapterKeepsOnlyHardwareEd25519KeysAndSignsWithThem() {
        // Robolectric's package manager answers no versioned feature, so this "phone" has no
        // KeyMint 2.0.
        assertFalse(AndroidKeystoreOps(RuntimeEnvironment.getApplication()).hardwareEd25519)
        val keystore = StandInKeystore()
        Security.addProvider(keystore)
        try {
            val ops = AndroidKeystoreOps({ true }, keystore.name)
            assertTrue(ops.hardwareEd25519)
            // It imports Ed25519 keys into that hardware only from Android 17 (this class runs at
            // API 37).
            assertTrue(ops.importsEd25519)
            assertFalse(AndroidKeystoreOps({ true }, keystore.name, sdk = 36).importsEd25519)
            assertFalse(AndroidKeystoreOps({ false }, keystore.name, sdk = 37).importsEd25519)
            val data = "session".encodeToByteArray()
            for (level in
                listOf(
                    KeyProperties.SECURITY_LEVEL_TRUSTED_ENVIRONMENT,
                    KeyProperties.SECURITY_LEVEL_STRONGBOX,
                )) {
                keystore.level = level
                val spki = ops.generateEd25519("device-$level")!!
                val spec = keystore.specs.last()
                assertEquals("device-$level", spec.keystoreAlias)
                assertEquals(KeyProperties.PURPOSE_SIGN, spec.purposes)
                assertArrayEquals(arrayOf(KeyProperties.DIGEST_NONE), spec.digests)
                assertEquals("ed25519", (spec.algorithmParameterSpec as ECGenParameterSpec).name)
                val public =
                    KeyFactory.getInstance("Ed25519").generatePublic(X509EncodedKeySpec(spki))
                val signature = ops.sign("device-$level", "Ed25519", data)
                assertEquals(64, signature.size)
                assertTrue(
                    Signature.getInstance("Ed25519").run {
                        initVerify(public)
                        update(data)
                        verify(signature)
                    },
                )
                ops.delete("device-$level")
                assertFalse(keystore.held.containsKey("device-$level"))
                val gone = runCatching {
                    ops.sign("device-$level", "Ed25519", data)
                }
                    .exceptionOrNull()
                assertTrue("a deleted key is gone for good", gone is UnrecoverableKeyException)
            }
            // A key the Keystore made in software, or whose level it can't say, is deleted again.
            for (level in listOf(KeyProperties.SECURITY_LEVEL_SOFTWARE, null)) {
                keystore.level = level
                assertNull(ops.generateEd25519("software"))
                assertFalse(keystore.held.containsKey("software"))
            }
        } finally {
            Security.removeProvider(keystore.name)
        }
    }

    @Test
    fun theKeystoreAdapterKeepsImportedKeysOnlyInSecureHardwareAndSignsWithTheirAlgorithm() {
        val keystore = StandInKeystore()
        Security.addProvider(keystore)
        val sdk = Build.VERSION.SDK_INT
        try {
            val ops = AndroidKeystoreOps({ false }, keystore.name)
            val data = "session".encodeToByteArray()
            fun verifies(public: PublicKey, algorithm: String, signature: ByteArray) =
                Signature.getInstance(algorithm).run {
                    initVerify(public)
                    update(data)
                    verify(signature)
                }
            val rsa =
                KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
            val rsaCertificate = selfSignedCertificate(rsa.private, rsa.public, "SHA256withRSA")
            assertTrue(
                ops.importKey("rsa", rsa.private, rsaCertificate, listOf("SHA-256", "SHA-512")),
            )
            val rsaProtection = keystore.protections.last()
            assertEquals(KeyProperties.PURPOSE_SIGN, rsaProtection.purposes)
            assertArrayEquals(arrayOf("SHA-256", "SHA-512"), rsaProtection.digests)
            assertArrayEquals(
                arrayOf(KeyProperties.SIGNATURE_PADDING_RSA_PKCS1),
                rsaProtection.signaturePaddings,
            )
            for (algorithm in listOf("SHA256withRSA", "SHA512withRSA")) {
                assertTrue(
                    algorithm,
                    verifies(rsa.public, algorithm, ops.sign("rsa", algorithm, data)),
                )
            }
            val ec =
                KeyPairGenerator.getInstance("EC")
                    .apply { initialize(ECGenParameterSpec("secp384r1")) }
                    .generateKeyPair()
            val ecCertificate = selfSignedCertificate(ec.private, ec.public, "SHA256withECDSA")
            assertTrue(ops.importKey("ec", ec.private, ecCertificate, listOf("SHA-384")))
            assertArrayEquals(arrayOf("SHA-384"), keystore.protections.last().digests)
            assertArrayEquals(
                "no padding for ECDSA",
                emptyArray<String>(),
                keystore.protections.last().signaturePaddings,
            )
            assertTrue(
                verifies(ec.public, "SHA384withECDSA", ops.sign("ec", "SHA384withECDSA", data)),
            )
            // An Ed25519 key, named by its OID. Android 17 can't say where it keeps one it
            // imported, so it goes in where
            // the Keystore makes Ed25519 keys in the secure hardware, which a key made and deleted
            // again shows.
            val ed = KeyPairGenerator.getInstance("Ed25519").generateKeyPair()
            val edCertificate = selfSignedCertificate(ed.private, ed.public, "Ed25519")
            val edKey =
                object : PrivateKey {
                    override fun getAlgorithm() = ED25519_OID

                    override fun getFormat() = "PKCS#8"

                    override fun getEncoded(): ByteArray = ed.private.encoded
                }
            assertTrue(ops.importKey("ed", edKey, edCertificate, listOf(KeyProperties.DIGEST_NONE)))
            assertArrayEquals(
                arrayOf(KeyProperties.DIGEST_NONE),
                keystore.protections.last().digests,
            )
            assertArrayEquals(
                "no padding for Ed25519",
                emptyArray<String>(),
                keystore.protections.last().signaturePaddings,
            )
            assertSame(edKey, keystore.held["ed"]!!.private)
            assertEquals(
                listOf("ed"),
                keystore.held.keys.filter { it.startsWith("ed") || it.contains("probe") },
            )
            // A key the platform can't pair with its certificate, their algorithms named apart, is
            // kept elsewhere.
            val entries = keystore.protections.size
            assertFalse(
                ops.importKey("mismatch", edKey, ecCertificate, listOf(KeyProperties.DIGEST_NONE)),
            )
            assertEquals(entries, keystore.protections.size)
            assertFalse(keystore.held.containsKey("mismatch"))

            // In software an imported key is deleted again; at a level the Keystore can't say, it's
            // deleted and the
            // import fails, to be tried again.
            keystore.level = KeyProperties.SECURITY_LEVEL_SOFTWARE
            assertFalse(ops.importKey("software", ec.private, ecCertificate, listOf("SHA-384")))
            assertFalse(keystore.held.containsKey("software"))
            // Where the Keystore makes Ed25519 keys in software, an Ed25519 key never goes in.
            val protectionsBefore = keystore.protections.size
            assertFalse(
                ops.importKey(
                    "software-ed",
                    edKey,
                    edCertificate,
                    listOf(KeyProperties.DIGEST_NONE),
                ),
            )
            assertEquals(protectionsBefore, keystore.protections.size)
            assertFalse(keystore.held.keys.any { it == "software-ed" || it.contains("probe") })
            keystore.level = null
            assertTrue(
                runCatching {
                    ops.importKey("unknown", ec.private, ecCertificate, listOf("SHA-384"))
                }
                    .exceptionOrNull() is KeyStoreException,
            )
            assertFalse(keystore.held.containsKey("unknown"))
            // So is an Ed25519 import where it can't say where it makes Ed25519 keys: never
            // encrypted for good unasked.
            assertTrue(
                runCatching {
                    ops.importKey(
                        "unknown-ed",
                        edKey,
                        edCertificate,
                        listOf(KeyProperties.DIGEST_NONE),
                    )
                }
                    .exceptionOrNull() is KeyStoreException,
            )
            assertFalse(keystore.held.keys.any { it == "unknown-ed" || it.contains("probe") })
            // A Keystore that fails to make the key that shows where it'd keep an Ed25519 one fails
            // the import.
            keystore.generationFails = true
            assertTrue(
                runCatching {
                    ops.importKey(
                        "failing-ed",
                        edKey,
                        edCertificate,
                        listOf(KeyProperties.DIGEST_NONE),
                    )
                }
                    .exceptionOrNull() is ProviderException,
            )
            assertFalse(keystore.held.keys.any { it == "failing-ed" || it.contains("probe") })
            keystore.generationFails = false
            // Before Android 12 the Keystore says only whether a key is in secure hardware.
            keystore.level = KeyProperties.SECURITY_LEVEL_TRUSTED_ENVIRONMENT
            ReflectionHelpers.setStaticField(Build.VERSION::class.java, "SDK_INT", 30)
            for (inside in listOf(true, false)) {
                keystore.insideSecureHardware = inside
                assertEquals(
                    inside,
                    ops.importKey("old-$inside", ec.private, ecCertificate, listOf("SHA-384")),
                )
                assertEquals(inside, keystore.held.containsKey("old-$inside"))
            }
        } finally {
            ReflectionHelpers.setStaticField(Build.VERSION::class.java, "SDK_INT", sdk)
            Security.removeProvider(keystore.name)
        }
    }

    @Test
    fun eachKeystoreAesKeyIsMadeForAesGcmUnderItsOwnAlias() {
        val keystore = StandInKeystore("AndroidKeyStore")
        Security.addProvider(keystore)
        try {
            val aad = "tntmux/ssh-key/v1/device".encodeToByteArray()
            val wrap = AndroidKeyStoreTokenCipher(SSH_KEY_WRAP_ALIAS)
            val token = wrap.encrypt(byteArrayOf(1, 2, 3), aad)
            assertArrayEquals(byteArrayOf(1, 2, 3), wrap.decrypt(token, aad))
            val spec = keystore.aesSpecs.single()
            assertEquals(SSH_KEY_WRAP_ALIAS, spec.keystoreAlias)
            assertEquals(
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
                spec.purposes,
            )
            assertArrayEquals(arrayOf(KeyProperties.BLOCK_MODE_GCM), spec.blockModes)
            assertArrayEquals(
                arrayOf(KeyProperties.ENCRYPTION_PADDING_NONE),
                spec.encryptionPaddings,
            )
            assertEquals(256, spec.keySize)
            assertTrue(spec.isRandomizedEncryptionRequired)
            // The passwords' key is another, under its own alias.
            AndroidKeyStoreTokenCipher().encrypt(byteArrayOf(4), aad)
            assertEquals(
                listOf(SSH_KEY_WRAP_ALIAS, "tntmux-secrets-v1"),
                keystore.aesSpecs.map { it.keystoreAlias },
            )
        } finally {
            Security.removeProvider("AndroidKeyStore")
        }
    }
}

/**
 * A stand-in for the Android Keystore: the JDK's own Ed25519 and AES keys under aliases, with the
 * security level a test chooses. A test that names it "AndroidKeyStore" removes it again: the
 * direct JVM proves that one absent.
 */
private class StandInKeystore(name: String = "TntmuxStandInKeystore") :
    Provider(name, 1.0, "keys by alias") {
    val held = ConcurrentHashMap<String, KeyPair>()
    val secrets = ConcurrentHashMap<String, SecretKey>()
    val specs = mutableListOf<KeyGenParameterSpec>()
    val aesSpecs = mutableListOf<KeyGenParameterSpec>()
    val protections = mutableListOf<KeyProtection>()
    private val imported = CopyOnWriteArrayList<PrivateKey>()
    var level: Int? = KeyProperties.SECURITY_LEVEL_TRUSTED_ENVIRONMENT

    /** What KeyInfo says before Android 12, which has no security level. */
    var insideSecureHardware = false

    /** A Keystore that fails to make keys. */
    var generationFails = false

    init {
        offer("KeyPairGenerator", "EC") { Generator() }
        offer("KeyGenerator", "AES") { AesGenerator() }
        offer("KeyFactory", "EC") { Factory() }
        offer("KeyFactory", "RSA") { Factory() }
        offer("KeyStore", name) { Store() }
    }

    private fun offer(type: String, algorithm: String, make: () -> Any) {
        putService(
            object : Provider.Service(this, type, algorithm, "unused", null, null) {
                override fun newInstance(constructorParameter: Any?): Any = make()
            },
        )
    }

    private inner class Generator : KeyPairGeneratorSpi() {
        private var spec: KeyGenParameterSpec? = null

        override fun initialize(keysize: Int, random: SecureRandom?) = error("unexpected key size")

        override fun initialize(params: AlgorithmParameterSpec?, random: SecureRandom?) {
            spec = params as KeyGenParameterSpec
        }

        override fun generateKeyPair(): KeyPair {
            if (generationFails) throw ProviderException("Keystore unavailable")
            val spec = spec!!
            specs += spec
            return KeyPairGenerator.getInstance("Ed25519").generateKeyPair().also {
                held[spec.keystoreAlias] = it
            }
        }
    }

    private inner class AesGenerator : KeyGeneratorSpi() {
        private var spec: KeyGenParameterSpec? = null

        override fun engineInit(random: SecureRandom?) = error("unexpected default key")

        override fun engineInit(params: AlgorithmParameterSpec?, random: SecureRandom?) {
            spec = params as KeyGenParameterSpec
        }

        override fun engineInit(keysize: Int, random: SecureRandom?) = error("unexpected key size")

        override fun engineGenerateKey(): SecretKey {
            val spec = spec!!
            aesSpecs += spec
            return KeyGenerator.getInstance("AES")
                .apply { init(spec.keySize) }
                .generateKey()
                .also { secrets[spec.keystoreAlias] = it }
        }
    }

    /**
     * KeyInfo has no public constructor: AOSP's 23-argument one, whose twenty-second argument is
     * the security level.
     */
    private inner class Factory : KeyFactorySpi() {
        override fun <T : KeySpec?> engineGetKeySpec(key: Key?, keySpec: Class<T>?): T {
            // As Android 17 says of an Ed25519 key it imported.
            if (imported.any { it === key } && key?.algorithm == ED25519_OID) {
                throw ProviderException("Key size not available")
            }
            val level = level ?: throw InvalidKeySpecException("no security level")
            assertTrue(held.values.any { it.private === key })
            val constructor = keySpec!!.constructors.single { it.parameterCount == 23 }
            val arguments: Array<Any?> =
                constructor.parameterTypes
                    .map {
                        when (it) {
                            Boolean::class.javaPrimitiveType -> false
                            Int::class.javaPrimitiveType -> 0
                            Array<String>::class.java -> emptyArray<String>()
                            else -> null
                        }
                    }
                    .toTypedArray()
            arguments[1] = insideSecureHardware
            arguments[21] = level
            return keySpec.cast(constructor.newInstance(*arguments))
        }

        override fun engineGeneratePublic(keySpec: KeySpec?): PublicKey = error("unexpected")

        override fun engineGeneratePrivate(keySpec: KeySpec?): PrivateKey = error("unexpected")

        override fun engineTranslateKey(key: Key?): Key = error("unexpected")
    }

    private inner class Store : KeyStoreSpi() {
        override fun engineGetKey(alias: String, password: CharArray?): Key? =
            held[alias]?.private ?: secrets[alias]

        override fun engineDeleteEntry(alias: String) {
            held.remove(alias)
        }

        override fun engineLoad(stream: InputStream?, password: CharArray?) = Unit

        override fun engineContainsAlias(alias: String) = held.containsKey(alias)

        override fun engineAliases(): Enumeration<String> = Collections.enumeration(held.keys)

        override fun engineSize() = held.size

        override fun engineIsKeyEntry(alias: String) = held.containsKey(alias)

        override fun engineIsCertificateEntry(alias: String) = false

        override fun engineGetCertificateChain(alias: String): Array<Certificate>? = null

        override fun engineGetCertificate(alias: String): Certificate? = null

        override fun engineGetCreationDate(alias: String): Date? = null

        override fun engineSetKeyEntry(
            alias: String,
            key: Key,
            password: CharArray?,
            chain: Array<Certificate>?,
        ) = error("unexpected import")

        override fun engineSetKeyEntry(alias: String, key: ByteArray, chain: Array<Certificate>?) =
            error("unexpected import")

        override fun engineSetCertificateEntry(alias: String, cert: Certificate) =
            error("unexpected import")

        override fun engineSetEntry(
            alias: String,
            entry: KeyStore.Entry,
            protParam: KeyStore.ProtectionParameter?,
        ) {
            val key = entry as KeyStore.PrivateKeyEntry
            protections += protParam as KeyProtection
            imported += key.privateKey
            held[alias] = KeyPair(key.certificate.publicKey, key.privateKey)
        }

        override fun engineGetCertificateAlias(cert: Certificate): String? = null

        override fun engineStore(stream: OutputStream?, password: CharArray?) =
            error("unexpected store")
    }
}
