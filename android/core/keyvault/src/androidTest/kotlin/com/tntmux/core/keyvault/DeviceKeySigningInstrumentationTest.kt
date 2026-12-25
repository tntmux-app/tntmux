package com.tntmux.core.keyvault

import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyInfo
import android.security.keystore.KeyProperties
import android.util.Base64
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.spec.ECGenParameterSpec
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class DeviceKeySigningInstrumentationTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @After
    fun closeVaultScope() {
        scope.cancel()
    }

    @Test
    fun theDeviceKeyWorksWhereTheVaultKeepsIt() = runBlocking {
        val vault = androidSshKeyVault(context, scope)
        val keyBefore = vault.existingDeviceKey()
        try {
            proveTheDeviceKeyIsUsable(vault.deviceKey(), vault)
        } finally {
            if (keyBefore == null)
                vault.existingDeviceKey()?.let { vault.forget(DEVICE_KEY_ID, it) }
        }
    }

    private suspend fun proveTheDeviceKeyIsUsable(key: StoredSshKey, vault: SshKeyVault) {
        val blob = Base64.decode(key.publicKey.split(' ')[1], Base64.DEFAULT)
        if (!keystoreHoldsEd25519InHardware()) {
            assertEquals(
                "a key the secure hardware can't hold is encrypted",
                KeyStorage.ENCRYPTED,
                key.storage,
            )
            val private = vault.unseal(DEVICE_KEY_ID).toString(Charsets.UTF_8)
            // An unencrypted OpenSSH private key holds its public key's blob as is.
            val body =
                Base64.decode(
                    private.lines().filterNot { it.startsWith("-----") }.joinToString(""),
                    Base64.DEFAULT,
                )
            assertTrue(
                "the decrypted key isn't the one shown",
                (0..body.size - blob.size).any { at ->
                    blob.indices.all { body[at + it] == blob[it] }
                },
            )
            return
        }
        assertEquals(
            "a key the secure hardware holds stays in the Keystore",
            KeyStorage.KEYSTORE,
            key.storage,
        )
        assertEquals(
            64,
            vault.sign(DEVICE_KEY_ID, "ssh-ed25519", "device-key signing".encodeToByteArray()).size,
        )
        val public =
            KeyStore.getInstance("AndroidKeyStore")
                .apply { load(null) }
                .getCertificate(DEVICE_KEY_ALIAS)
                .publicKey
        // The line shows the Keystore key: the blob and the X.509 encoding both end with its 32
        // bytes.
        assertEquals(
            Base64.encodeToString(blob.copyOfRange(blob.size - 32, blob.size), Base64.NO_WRAP),
            Base64.encodeToString(
                public.encoded.copyOfRange(public.encoded.size - 32, public.encoded.size),
                Base64.NO_WRAP,
            ),
        )
    }

    /**
     * Whether this phone's Keystore makes Ed25519 keys in its secure hardware, found by making one.
     * The emulator declares KeyMint 4.0 yet makes every key in software, as a Pixel 5 makes its
     * Ed25519 ones. Wherever the Keystore has Ed25519, the app's adapter signs with such a key,
     * whatever its level, and says it's gone once it's deleted. Android has no Ed25519 verifier,
     * only the Keystore's signer, so only the signature's size is checked here.
     */
    private fun keystoreHoldsEd25519InHardware(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return false
        val alias = "tntmux-ed25519-signing-probe"
        val keystore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        val ops = AndroidKeystoreOps(context)
        val data = "device-key signing".encodeToByteArray()
        val level =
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
                assertEquals(64, ops.sign(alias, "Ed25519", data).size)
                KeyFactory.getInstance(KeyProperties.KEY_ALGORITHM_EC, "AndroidKeyStore")
                    .getKeySpec(pair.private, KeyInfo::class.java)
                    .securityLevel
            } finally {
                keystore.deleteEntry(alias)
            }
        assertThrows(SshKeyGoneException::class.java) { ops.sign(alias, "Ed25519", data) }
        val hardware =
            level == KeyProperties.SECURITY_LEVEL_TRUSTED_ENVIRONMENT ||
                level == KeyProperties.SECURITY_LEVEL_STRONGBOX
        if (hardware)
            assertTrue("secure hardware with Ed25519 declares KeyMint 2.0", ops.hardwareEd25519)
        return hardware
    }
}
