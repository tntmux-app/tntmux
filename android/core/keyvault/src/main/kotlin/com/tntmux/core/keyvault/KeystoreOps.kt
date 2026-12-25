package com.tntmux.core.keyvault

import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyInfo
import android.security.keystore.KeyProperties
import android.security.keystore.KeyProtection
import androidx.datastore.core.DataStoreFactory
import com.tntmux.core.secrets.AndroidKeyStoreTokenCipher
import com.tntmux.ffi.ed25519PublicKeyLine
import com.tntmux.ffi.generateEd25519Key
import com.tntmux.ffi.publicKeyFingerprint
import java.io.File
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.KeyStoreException
import java.security.PrivateKey
import java.security.Signature
import java.security.cert.Certificate
import java.security.spec.ECGenParameterSpec
import kotlinx.coroutines.CoroutineScope

/** The app's [SshKeyVault]: its file in the app's own storage, its keys in the Android Keystore. */
fun androidSshKeyVault(
    context: Context,
    scope: CoroutineScope,
): SshKeyVault {
    val file = File(context.applicationContext.filesDir, "datastore/ssh_keys.json")
    return SshKeyVault(
        DataStoreFactory.create(
            serializer = SshKeysSerializer,
            scope = scope,
            produceFile = { file },
        ),
        AndroidKeystoreOps(context.applicationContext),
        AndroidKeyStoreTokenCipher(SSH_KEY_WRAP_ALIAS),
        generate = ::generateEd25519Key,
        publicLine = ::ed25519PublicKeyLine,
        fingerprint = ::publicKeyFingerprint,
    )
}

/** The Android Keystore work the [SshKeyVault] needs, behind a seam tests can stand in for. */
interface KeystoreOps {
    /**
     * Whether the secure hardware holds Ed25519 keys: Android 13 or later, with KeyMint 2.0 or
     * later.
     */
    val hardwareEd25519: Boolean

    /**
     * Whether the Keystore imports Ed25519 keys into that hardware: Android 17 or later, with
     * KeyMint 2.0 or later.
     */
    val importsEd25519: Boolean

    /**
     * A new Ed25519 signing key under [alias]: its X.509-encoded public key, or null when the
     * Keystore made it in software rather than in the secure hardware, in which case the key is
     * deleted again.
     */
    fun generateEd25519(alias: String): ByteArray?

    /**
     * [key] imported under [alias] to sign with [digests] (and PKCS#1 padding for RSA; an Ed25519
     * key's algorithm is its OID, [ED25519_OID], as Android 17's Keystore imports it): true when
     * it's in the secure hardware, false when the Keystore keeps it in software, in which case it's
     * deleted again. A Keystore that can't say where it keeps the key throws, also with the key
     * deleted. An Ed25519 key goes in only where the Keystore makes Ed25519 keys in that hardware.
     */
    fun importKey(
        alias: String,
        key: PrivateKey,
        certificate: Certificate,
        digests: List<String>,
    ): Boolean

    /**
     * The key under [alias]'s signature of [data] by the JCA [algorithm], as the Keystore gives it.
     */
    fun sign(
        alias: String,
        algorithm: String,
        data: ByteArray,
    ): ByteArray

    fun delete(alias: String)
}

/**
 * The Android Keystore. On hardware without Curve 25519, Android 13's Keystore makes an Ed25519 key
 * in software without saying so, so a new key's security level is checked as well as the hardware's
 * KeyMint version.
 */
class AndroidKeystoreOps
internal constructor(
    private val keyMintEd25519: () -> Boolean,
    private val provider: String = ANDROID_KEYSTORE,
    private val sdk: Int = Build.VERSION.SDK_INT,
) : KeystoreOps {
    // KeyMint 2.0 comes only with Android 13 or later, and older versions lack the feature, which
    // reads as false.
    @SuppressLint("InlinedApi")
    constructor(
        context: Context,
    ) : this(
        {
            context.packageManager.hasSystemFeature(
                PackageManager.FEATURE_HARDWARE_KEYSTORE,
                KEYMINT_ED25519,
            )
        },
    )

    override val hardwareEd25519: Boolean
        get() = keyMintEd25519()

    override val importsEd25519: Boolean
        get() = sdk >= ANDROID_17 && keyMintEd25519()

    override fun generateEd25519(alias: String): ByteArray? {
        val pair = makeEd25519(alias)
        if (inSecureHardware(pair.private, KeyProperties.KEY_ALGORITHM_EC) != true) {
            delete(alias)
            return null
        }
        return pair.public.encoded
    }

    // Called only once hardwareEd25519 or importsEd25519 holds, which needs Android 13; lint cannot
    // see through it.
    @SuppressLint("NewApi")
    private fun makeEd25519(alias: String) =
        KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, provider).run {
            initialize(
                KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_SIGN)
                    .setAlgorithmParameterSpec(ECGenParameterSpec("ed25519"))
                    .setDigests(KeyProperties.DIGEST_NONE)
                    .build(),
            )
            generateKeyPair()
        }

    override fun importKey(
        alias: String,
        key: PrivateKey,
        certificate: Certificate,
        digests: List<String>,
    ): Boolean {
        // The digests are KeyProperties' names, from keystoreImport; lint can't check a list's.
        @SuppressLint("WrongConstant")
        val protection =
            KeyProtection.Builder(KeyProperties.PURPOSE_SIGN)
                .setDigests(*digests.toTypedArray())
                .apply {
                    if (key.algorithm == KeyProperties.KEY_ALGORITHM_RSA)
                        setSignaturePaddings(KeyProperties.SIGNATURE_PADDING_RSA_PKCS1)
                }
                .build()
        // The entry needs the key's and the certificate's algorithms to match, which for Ed25519
        // depends on how the
        // platform names them: a key it can't pair with its certificate is kept elsewhere.
        val entry =
            try {
                KeyStore.PrivateKeyEntry(key, arrayOf(certificate))
            } catch (_: IllegalArgumentException) {
                return false
            }
        // Android 17 can't say where it keeps an imported Ed25519 key ("Key size not available"),
        // so the Keystore makes
        // one first to see: it imports a key into the same place.
        val ed25519 = key.algorithm == ED25519_OID
        if (ed25519) {
            val secure =
                try {
                    inSecureHardware(
                        makeEd25519(ED25519_PROBE).private,
                        KeyProperties.KEY_ALGORITHM_EC,
                    )
                } finally {
                    delete(ED25519_PROBE)
                }
            if (secure != true)
                return secure
                    ?: throw KeyStoreException("The Keystore can't say where it keeps Ed25519 keys")
        }
        val keyStore = keyStore()
        keyStore.setEntry(alias, entry, protection)
        if (ed25519) return true
        val secure = inSecureHardware(keyStore.getKey(alias, null) as PrivateKey, key.algorithm)
        if (secure != true) delete(alias)
        return secure ?: throw KeyStoreException("The Keystore can't say where it keeps $alias")
    }

    override fun sign(
        alias: String,
        algorithm: String,
        data: ByteArray,
    ): ByteArray {
        val key = keyStore().getKey(alias, null) as? PrivateKey ?: throw SshKeyGoneException(alias)
        return Signature.getInstance(algorithm).run {
            initSign(key)
            update(data)
            sign()
        }
    }

    /**
     * Whether the Keystore keeps [key] in the TEE or StrongBox, asked of its [algorithm]'s factory
     * (a made Ed25519 key's is EC's); null when it can't say.
     */
    private fun inSecureHardware(
        key: PrivateKey,
        algorithm: String,
    ): Boolean? = runCatching {
        val info = KeyFactory.getInstance(algorithm, provider).getKeySpec(key, KeyInfo::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            info.securityLevel == KeyProperties.SECURITY_LEVEL_TRUSTED_ENVIRONMENT ||
                info.securityLevel == KeyProperties.SECURITY_LEVEL_STRONGBOX
        } else {
            @Suppress("DEPRECATION") info.isInsideSecureHardware
        }
    }
        .getOrNull()

    override fun delete(alias: String) {
        keyStore().deleteEntry(alias)
    }

    private fun keyStore(): KeyStore = KeyStore.getInstance(provider).apply { load(null) }

    private companion object {
        const val ANDROID_KEYSTORE = "AndroidKeyStore"

        /** `FEATURE_HARDWARE_KEYSTORE`'s version for KeyMint 2.0, the first with Curve 25519. */
        const val KEYMINT_ED25519 = 200

        /**
         * API 37 (`Build.VERSION_CODES.CINNAMON_BUN`), the first whose Keystore imports Ed25519
         * keys.
         */
        const val ANDROID_17 = 37

        /**
         * The Ed25519 key made, and deleted again, to see where the Keystore would keep an imported
         * one.
         */
        const val ED25519_PROBE = "tntmux-ed25519-import-probe"
    }
}
