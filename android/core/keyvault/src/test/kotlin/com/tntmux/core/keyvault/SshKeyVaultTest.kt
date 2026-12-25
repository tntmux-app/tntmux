package com.tntmux.core.keyvault

import androidx.datastore.core.CorruptionException
import androidx.datastore.core.DataStore
import com.tntmux.core.connections.TokenSecurityException
import com.tntmux.ffi.GeneratedKey
import com.tntmux.ffi.ImportedKey
import com.tntmux.ffi.ImportedKeyMaterial
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.security.KeyStoreException
import java.security.UnrecoverableKeyException
import java.util.Base64
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class SshKeyVaultTest {
    @Test
    fun theDeviceKeyIsMadeOnceInTheSecureHardwareWhereItHoldsEd25519(): Unit = runBlocking {
        val keystore = FakeKeystoreOps()
        val cipher = SealingCipher()
        val vault = testSshKeyVault(keystore = keystore, cipher = cipher)
        assertNull(vault.existingDeviceKey())
        assertNull(vault.savedDeviceKey.first())
        assertEquals(emptyList<String>(), keystore.generated)

        // However many ask at once, one key is made.
        val keys = coroutineScope {
            List(8) { async(Dispatchers.Default) { vault.deviceKey() } }.awaitAll()
        }
        val key = keys.first()
        assertEquals(List(8) { key }, keys)
        assertEquals(listOf(DEVICE_KEY_ALIAS), keystore.generated)
        assertEquals(
            "ssh-ed25519 ${Base64.getEncoder().encodeToString(RAW_PUBLIC)} tntmux-android",
            key.publicKey,
        )
        assertEquals("SHA256:${key.publicKey.length}", key.fingerprint)
        assertEquals(KeyStorage.KEYSTORE, key.storage)
        assertNull("nothing secret leaves the Keystore", key.sealed)
        assertEquals(key, vault.existingDeviceKey())
        assertEquals(
            DeviceKeyInfo(key.fingerprint, KeyStorage.KEYSTORE),
            vault.savedDeviceKey.first(),
        )
        assertEquals(DeviceKeyAvailability.Available(key.publicKey), vault.publicDeviceKey())
        assertEquals(key, vault.key(DEVICE_KEY_ID))
        assertEquals(0, cipher.encrypted.size)

        // The Keystore signs with it; it has no encrypted copy to unseal.
        assertArrayEquals(
            byteArrayOf(9, 1, 2),
            vault.sign(DEVICE_KEY_ID, "ssh-ed25519", byteArrayOf(1, 2)),
        )
        assertEquals(listOf(DEVICE_KEY_ALIAS), keystore.signed)
        // Asked for what it doesn't have, it refuses without losing the key.
        val unseal = expectSuspend<TokenSecurityException> { vault.unseal(DEVICE_KEY_ID) }
        assertTrue(unseal.cause is IllegalStateException)
        assertEquals(key, vault.existingDeviceKey())
    }

    @Test
    fun elsewhereTheDeviceKeyIsMadeHereAndEncryptedWithAHardwareKey(): Unit = runBlocking {
        // No KeyMint 2.0; a key the Keystore made in software; one it failed to make; one that
        // isn't Ed25519.
        // A key it made but can't use is deleted again.
        fun case(
            deleted: List<String>,
            setup: FakeKeystoreOps.() -> Unit,
        ) = setup to deleted
        val cases =
            listOf(
                case(emptyList()) { hardware = false },
                case(emptyList()) { spki = { null } },
                case(listOf(DEVICE_KEY_ALIAS)) {
                    spki = { throw KeyStoreException("no Curve 25519") }
                },
                case(listOf(DEVICE_KEY_ALIAS)) { spki = { ByteArray(44) } },
                case(listOf(DEVICE_KEY_ALIAS)) {
                    spki = { ByteArray(44) }
                    deleteFailure = KeyStoreException("busy")
                },
            )
        for ((case, deleted) in cases) {
            val keystore = FakeKeystoreOps().apply(case)
            val cipher = SealingCipher()
            val private = byteArrayOf(5, 6, 7)
            val vault =
                testSshKeyVault(
                    keystore = keystore,
                    cipher = cipher,
                    generate = { GeneratedKey(private, SEALED_LINE) },
                )
            val key = vault.deviceKey()
            assertEquals(deleted, keystore.deleted)
            assertEquals(SEALED_LINE, key.publicKey)
            assertEquals(KeyStorage.ENCRYPTED, key.storage)
            assertEquals(
                DeviceKeyInfo(key.fingerprint, KeyStorage.ENCRYPTED),
                vault.savedDeviceKey.first(),
            )
            assertEquals(SSH_KEY_WRAP_ALIAS, key.sealed?.keyAlias)
            assertEquals(listOf("tntmux/ssh-key/v1/device"), cipher.aads)
            assertArrayEquals("encrypted as made", byteArrayOf(5, 6, 7), cipher.encrypted.single())
            assertArrayEquals("the private half is wiped once encrypted", ByteArray(3), private)
            assertEquals(
                key,
                SshKeysCodec.decode(
                        SshKeysCodec.encode(SshKeys(keys = mapOf(DEVICE_KEY_ID to key))),
                    )
                    .keys[DEVICE_KEY_ID],
            )

            assertArrayEquals(byteArrayOf(5, 6, 7), vault.unseal(DEVICE_KEY_ID))
            assertEquals("bound to its id", "tntmux/ssh-key/v1/device", cipher.aads.last())
            // Only a Keystore key signs there; asking doesn't cost this one its only copy.
            val sign =
                expectSuspend<TokenSecurityException> {
                    vault.sign(DEVICE_KEY_ID, "ssh-ed25519", byteArrayOf(1))
                }
            assertTrue(sign.cause is IllegalStateException)
            assertFalse(sign.lostForGood)
            assertEquals(emptyList<String>(), keystore.signed)
            assertEquals(key, vault.deviceKey())
        }
    }

    @Test
    fun aDeviceKeyThatCantBeEncryptedIsNeverKept(): Unit = runBlocking {
        val store = MemorySshKeys()
        val failure =
            TokenSecurityException("AndroidKeyStore is unavailable", KeyStoreException("busy"))
        val private = byteArrayOf(5, 6, 7)
        val vault =
            testSshKeyVault(
                store = store,
                keystore = FakeKeystoreOps(hardware = false),
                cipher = SealingCipher(encryptFailure = failure),
                generate = { GeneratedKey(private, SEALED_LINE) },
            )
        assertSame(failure, expectSuspend<TokenSecurityException> { vault.deviceKey() })
        assertEquals(DeviceKeyAvailability.Unavailable, vault.publicDeviceKey())
        assertArrayEquals(ByteArray(3), private)
        assertEquals(SshKeys(), store.data.value)
    }

    @Test
    fun requestingThePublicDeviceKeyPropagatesCancellation() = runBlocking {
        val cancellation = CancellationException("cancel provisioning")
        val vault =
            testSshKeyVault(
                keystore = FakeKeystoreOps(hardware = false),
                generate = { throw cancellation },
            )

        assertSame(cancellation, expectSuspend<CancellationException> { vault.publicDeviceKey() })
        assertNull(vault.savedDeviceKey.first())
    }

    @Test
    fun hardwareProvisioningCancellationDoesNotSaveASoftwareKey() = runBlocking {
        val cancellation = CancellationException("cancel hardware provisioning")
        val keystore = FakeKeystoreOps().apply { spki = { throw cancellation } }
        val cipher = SealingCipher()
        val store = MemorySshKeys()
        val vault = testSshKeyVault(store = store, keystore = keystore, cipher = cipher)

        assertSame(cancellation, expectSuspend<CancellationException> { vault.publicDeviceKey() })
        assertEquals(SshKeys(), store.data.value)
        assertEquals(listOf(DEVICE_KEY_ALIAS), keystore.generated)
        assertEquals(listOf(DEVICE_KEY_ALIAS), keystore.deleted)
        assertTrue(cipher.encrypted.isEmpty())
    }

    @Test
    fun aFailedHardwareDeviceKeyRecordWriteDeletesItsAlias() = runBlocking {
        val store = storeWithFailedWrite(IOException("disk full"))
        val keystore = FakeKeystoreOps()
        val vault = testSshKeyVault(store = store, keystore = keystore)

        assertEquals(DeviceKeyAvailability.Unavailable, vault.publicDeviceKey())
        assertEquals(SshKeys(), store.data.first())
        assertEquals(listOf(DEVICE_KEY_ALIAS), keystore.generated)
        assertEquals(listOf(DEVICE_KEY_ALIAS), keystore.deleted)
    }

    @Test
    fun aCancelledHardwareDeviceKeyRecordWriteDeletesItsAlias() = runBlocking {
        val cancellation = CancellationException("cancel record write")
        val store = storeWithFailedWrite(cancellation)
        val keystore = FakeKeystoreOps()
        val vault = testSshKeyVault(store = store, keystore = keystore)

        assertEquals(
            cancellation.message,
            expectSuspend<CancellationException> { vault.publicDeviceKey() }.message,
        )
        assertEquals(SshKeys(), store.data.first())
        assertEquals(listOf(DEVICE_KEY_ALIAS), keystore.generated)
        assertEquals(listOf(DEVICE_KEY_ALIAS), keystore.deleted)
    }

    @Test
    fun callerCancellationAfterTheDeviceKeyIsSavedKeepsTheAliasAndRecord() = runBlocking {
        val backing = MemorySshKeys()
        val written = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val store =
            object : DataStore<SshKeys> by backing {
                override suspend fun updateData(transform: suspend (SshKeys) -> SshKeys): SshKeys =
                    backing.updateData(transform).also {
                        written.complete(Unit)
                        withTimeout(5_000) { release.await() }
                    }
            }
        val keystore = FakeKeystoreOps()
        val vault = testSshKeyVault(store = store, keystore = keystore)
        var returned: DeviceKeyAvailability? = null
        val request = launch { returned = vault.publicDeviceKey() }
        try {
            withTimeout(5_000) { written.await() }
            request.cancel()
        } finally {
            release.complete(Unit)
        }
        withTimeout(5_000) { request.join() }

        assertTrue(request.isCancelled)
        assertNull(returned)
        val saved = checkNotNull(vault.existingDeviceKey())
        assertEquals(KeyStorage.KEYSTORE, saved.storage)
        assertEquals(DeviceKeyAvailability.Available(saved.publicKey), vault.publicDeviceKey())
        assertEquals(listOf(DEVICE_KEY_ALIAS), keystore.generated)
        assertTrue(keystore.deleted.isEmpty())
    }

    @Test
    fun signingAndUnsealingFailuresSayWhetherTheKeyIsGoneForGood(): Unit = runBlocking {
        val imported =
            StoredSshKey("ssh-ed25519 AAAAimported label", "SHA256:imported", KeyStorage.KEYSTORE)
        val keystore = FakeKeystoreOps()
        val vault =
            testSshKeyVault(
                store = MemorySshKeys(SshKeys(keys = mapOf("imported" to imported))),
                keystore = keystore,
            )
        vault.sign("imported", "ssh-ed25519", byteArrayOf(3))
        assertEquals("a key's own alias", listOf("tntmux-ssh-key-imported"), keystore.signed)

        val missing =
            expectSuspend<TokenSecurityException> {
                vault.sign("absent", "ssh-ed25519", byteArrayOf(1))
            }
        assertTrue(missing.cause is IllegalStateException)
        val absent = expectSuspend<TokenSecurityException> { vault.unseal("absent") }
        assertTrue(absent.cause is IllegalStateException)

        // A busy Keystore, and the bare UnrecoverableKeyException Android gives for most Keystore
        // errors, keep the
        // key; only a Keystore that no longer has it drops its record and entry.
        keystore.signFailure = KeyStoreException("Keystore busy")
        assertFalse(
            expectSuspend<TokenSecurityException> {
                    vault.sign("imported", "ssh-ed25519", byteArrayOf(1))
                }
                .lostForGood,
        )
        keystore.signFailure = UnrecoverableKeyException("Failed to obtain information about key")
        assertTrue(
            expectSuspend<TokenSecurityException> {
                    vault.sign("imported", "ssh-ed25519", byteArrayOf(1))
                }
                .lostForGood,
        )
        assertEquals(imported, vault.key("imported"))
        assertEquals(emptyList<String>(), keystore.deleted)
        keystore.signFailure = SshKeyGoneException("tntmux-ssh-key-imported")
        assertTrue(
            expectSuspend<TokenSecurityException> {
                    vault.sign("imported", "ssh-ed25519", byteArrayOf(1))
                }
                .lostForGood,
        )
        assertNull(vault.key("imported"))
        assertEquals(listOf("tntmux-ssh-key-imported"), keystore.deleted)
    }

    @Test
    fun aForgottenKeyLeavesTheFileAndTheKeystoreAndIsMadeAgain(): Unit = runBlocking {
        val keystore = FakeKeystoreOps()
        val vault = testSshKeyVault(keystore = keystore)
        val held =
            StoredSshKey(
                "ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAIAEC tntmux-android",
                "SHA256:61",
                KeyStorage.KEYSTORE,
            )
        vault.forget(DEVICE_KEY_ID, held)
        assertEquals("nothing to forget", emptyList<String>(), keystore.deleted)
        assertEquals(held.storage, vault.deviceKey().storage)
        val made = vault.existingDeviceKey()!!
        keystore.deleteFailure = KeyStoreException("busy")
        vault.forget(DEVICE_KEY_ID, made)
        assertEquals(listOf(DEVICE_KEY_ALIAS), keystore.deleted)
        assertNull(vault.existingDeviceKey())
        assertNull(vault.savedDeviceKey.first())
        keystore.hardware = false
        val sealed = vault.deviceKey()
        assertEquals(KeyStorage.ENCRYPTED, sealed.storage)
        // A failure that saw the old key never drops the one made since.
        vault.forget(DEVICE_KEY_ID, made)
        assertEquals(sealed, vault.existingDeviceKey())
        vault.forget(DEVICE_KEY_ID, sealed)
        assertEquals(
            "an encrypted key has no Keystore entry",
            listOf(DEVICE_KEY_ALIAS),
            keystore.deleted,
        )
        assertNull(vault.existingDeviceKey())
    }

    @Test
    fun theKeysFileHoldsNoSecretAndRefusesMalformedEntries(): Unit = runBlocking {
        val held =
            StoredSshKey("ssh-ed25519 AAAAheld tntmux-android", "SHA256:held", KeyStorage.KEYSTORE)
        val sealed =
            StoredSshKey(
                SEALED_LINE,
                "SHA256:sealed",
                KeyStorage.ENCRYPTED,
                SealingCipher().encrypt(byteArrayOf(1), byteArrayOf()),
            )
        val keys = SshKeys(keys = mapOf(DEVICE_KEY_ID to held, "imported" to sealed))
        val bytes = SshKeysCodec.encode(keys)
        assertEquals(keys, SshKeysCodec.decode(bytes))
        assertFalse(
            "a Keystore key has no sealed copy",
            bytes.toString(Charsets.UTF_8).contains("\"sealed\":null"),
        )
        val out = ByteArrayOutputStream()
        SshKeysSerializer.writeTo(keys, out)
        assertEquals(keys, SshKeysSerializer.readFrom(ByteArrayInputStream(out.toByteArray())))
        assertEquals(SshKeys(), SshKeysSerializer.defaultValue)

        val invalid =
            listOf(
                SshKeys(schema = 2),
                SshKeys(keys = mapOf("" to held)),
                SshKeys(keys = mapOf("two words" to held)),
                SshKeys(keys = mapOf("x".repeat(129) to held)),
                SshKeys(keys = mapOf("ctl\u0007" to held)),
                SshKeys(keys = mapOf("k" to held.copy(publicKey = " "))),
                SshKeys(keys = mapOf("k" to held.copy(publicKey = "ssh-ed25519 AAAA\nrm -rf ~"))),
                SshKeys(keys = mapOf("k" to held.copy(fingerprint = "MD5:aa"))),
                SshKeys(keys = mapOf("k" to held.copy(sealed = sealed.sealed))),
                SshKeys(keys = mapOf("k" to sealed.copy(sealed = null))),
                SshKeys(
                    keys =
                        mapOf(
                            "k" to
                                sealed.copy(
                                    sealed = sealed.sealed!!.copy(keyAlias = "tntmux-secrets-v1"),
                                ),
                        ),
                ),
            )
        for (bad in invalid) {
            expect<IllegalArgumentException> { SshKeysCodec.encode(bad) }
        }
        val huge =
            SshKeys(
                keys =
                    (0 until 2048).associate {
                        "key-$it" to held.copy(publicKey = "ssh-ed25519 " + "A".repeat(128))
                    },
            )
        expect<IllegalArgumentException> { SshKeysCodec.encode(huge) }
        expect<IllegalArgumentException> { SshKeysCodec.decode(ByteArray(256 * 1024 + 1)) }
        val schema =
            expectSuspend<CorruptionException> {
                SshKeysSerializer.readFrom(ByteArrayInputStream("""{"schema":2}""".toByteArray()))
            }
        assertEquals("SSH keys are invalid: Unsupported SSH-keys schema 2", schema.message)
        expectSuspend<CorruptionException> {
            SshKeysSerializer.readFrom(ByteArrayInputStream("{".toByteArray()))
        }
        expectSuspend<CorruptionException> {
            SshKeysSerializer.readFrom(ByteArrayInputStream(ByteArray(256 * 1024 + 1)))
        }
    }

    @Test
    fun onlyAnEd25519PublicKeyIsReadFromItsX509Encoding() {
        assertArrayEquals(RAW_PUBLIC, rawEd25519(ED25519_SPKI))
        expect<IllegalArgumentException> { rawEd25519(ED25519_SPKI.copyOf(43)) }
        expect<IllegalArgumentException> { rawEd25519(ED25519_SPKI.copyOf().also { it[8] = 0x71 }) }
    }

    @Test
    fun rsaAndEcdsaKeysAreImportedIntoTheSecureHardwareWithACertificateForTheirKey(): Unit =
        runBlocking {
            val keystore = FakeKeystoreOps(hardware = false)
            val cipher = SealingCipher()
            val vault = testSshKeyVault(keystore = keystore, cipher = cipher)
            // The device key is never taken for an imported one.
            val device = vault.deviceKey()
            cipher.encrypted.clear()
            val (rsa, rsaPublic) = rsaKey(2048, device.fingerprint)
            val rsaId = vault.importId(rsa, "  work laptop\u0007 ")
            assertTrue(rsaId != DEVICE_KEY_ID)
            val rsaImport = keystore.imports.single()
            assertEquals("tntmux-ssh-key-$rsaId", rsaImport.alias)
            assertEquals(listOf("SHA-256", "SHA-512"), rsaImport.digests)
            assertEquals(
                rsaImport.digests.map { it.replace("-", "") },
                listOf("rsa-sha2-256", "rsa-sha2-512").map {
                    jcaSignatureAlgorithm(it).substringBefore("with")
                },
            )
            assertEquals(rsaPublic, rsaImport.certificate.publicKey)
            rsaImport.certificate.verify(rsaPublic)
            val signed =
                java.security.Signature.getInstance("SHA256withRSA").run {
                    initSign(rsaImport.key)
                    update(byteArrayOf(1))
                    sign()
                }
            assertTrue(
                "the imported half matches",
                java.security.Signature.getInstance("SHA256withRSA").run {
                    initVerify(rsaPublic)
                    update(byteArrayOf(1))
                    verify(signed)
                },
            )
            val stored = vault.key(rsaId)!!
            assertEquals(
                StoredSshKey(
                    rsa.publicKey,
                    rsa.fingerprint,
                    KeyStorage.KEYSTORE,
                    label = "work laptop",
                    type = "RSA 2048",
                ),
                stored,
            )
            assertEquals(
                stored,
                SshKeysCodec.decode(SshKeysCodec.encode(SshKeys(keys = mapOf(rsaId to stored))))
                    .keys[rsaId],
            )
            for (label in listOf("bell\u0007", "x".repeat(MAX_KEY_LABEL + 1))) {
                for (bad in listOf(stored.copy(label = label), stored.copy(type = label))) {
                    assertEquals(
                        "Invalid SSH key label",
                        expect<IllegalArgumentException> {
                                SshKeysCodec.encode(SshKeys(keys = mapOf(rsaId to bad)))
                            }
                            .message,
                    )
                }
            }
            assertTrue("wiped once imported", rsa.privateKey.all { it == 0.toByte() })
            assertTrue(
                (rsa.material as ImportedKeyMaterial.Rsa).privateExponent.all { it == 0.toByte() },
            )
            assertEquals(0, cipher.encrypted.size)
            // The same key again keeps its id; nothing is imported twice.
            assertEquals(
                KeyImportResult.Imported(rsaId),
                vault.importKey(rsaKey(2048, rsa.fingerprint).first, "again"),
            )
            assertEquals(1, keystore.imports.size)

            // The Keystore signs with each SSH algorithm's JCA one.
            vault.sign(rsaId, "rsa-sha2-512", byteArrayOf(1))
            vault.sign(rsaId, "rsa-sha2-256", byteArrayOf(1))
            for ((curve, bits, digest) in
                listOf(
                    Triple("secp256r1", 256, "SHA-256"),
                    Triple("secp384r1", 384, "SHA-384"),
                    Triple("secp521r1", 521, "SHA-512"),
                )) {
                val (ec, ecPublic) = ecKey(curve, bits)
                val id = vault.importId(ec, "")
                val import = keystore.imports.last()
                assertEquals(listOf(digest), import.digests)
                assertEquals(ecPublic, import.certificate.publicKey)
                import.certificate.verify(ecPublic)
                assertEquals(
                    "a blank name is the key's type",
                    "ECDSA P-$bits",
                    vault.key(id)!!.label,
                )
                // The Keystore signs only with a digest the key was imported for.
                assertEquals(
                    digest.replace("-", ""),
                    jcaSignatureAlgorithm("ecdsa-sha2-nistp$bits").substringBefore("with"),
                )
                vault.sign(id, "ecdsa-sha2-nistp$bits", byteArrayOf(1))
            }
            assertEquals(
                listOf(
                    "SHA512withRSA",
                    "SHA256withRSA",
                    "SHA256withECDSA",
                    "SHA384withECDSA",
                    "SHA512withECDSA",
                ),
                keystore.algorithms,
            )
        }

    @Test
    fun rsaPreparationFailureHasItsOwnOutcome() = runBlocking {
        val keystore = FakeKeystoreOps()
        val cipher = SealingCipher()
        val store = MemorySshKeys()
        val vault = testSshKeyVault(store = store, keystore = keystore, cipher = cipher)
        val good = rsaKey(2048).first
        val rsa =
            good.copy(
                material = (good.material as ImportedKeyMaterial.Rsa).copy(primeP = byteArrayOf(0)),
            )

        assertEquals(KeyImportResult.KeyPreparationFailed, vault.importKey(rsa, "rsa"))
        assertTrue(keystore.imports.isEmpty())
        assertTrue(cipher.encrypted.isEmpty())
        assertEquals(SshKeys(), store.data.value)
        assertTrue(rsa.privateKey.all { it == 0.toByte() })
    }

    @Test
    fun keysTheSecureHardwareCantHoldAreEncryptedExceptRsaWhichIsRefused(): Unit = runBlocking {
        // The Keystore declines (it would keep the key in software), or the JCA can't rebuild the
        // key for it.
        val unbuildable =
            ecKey("secp256r1", 256).first.copy(publicKey = "ecdsa-sha2-nistp256 AAAA test")
        val declines: FakeKeystoreOps.() -> Unit = { importInHardware = { false } }
        val accepts: FakeKeystoreOps.() -> Unit = {}
        for ((setup, ec) in
            listOf(declines to ecKey("secp256r1", 256).first, accepts to unbuildable)) {
            val keystore = FakeKeystoreOps().apply(setup)
            val cipher = SealingCipher()
            val store = MemorySshKeys()
            val vault = testSshKeyVault(store = store, keystore = keystore, cipher = cipher)
            if (!keystore.importInHardware()) {
                val (rsa, _) = rsaKey(2048)
                assertEquals(KeyImportResult.RsaRequiresHardware, vault.importKey(rsa, "rsa"))
                assertTrue("wiped when refused", rsa.privateKey.all { it == 0.toByte() })
            }
            assertEquals(SshKeys(), store.data.value)

            val private = ec.privateKey.copyOf()
            val id = vault.importId(ec, "phone")
            val stored = vault.key(id)!!
            assertEquals(KeyStorage.ENCRYPTED, stored.storage)
            assertEquals("ECDSA P-256", stored.type)
            assertArrayEquals(private, cipher.encrypted.single())
            assertEquals(listOf("tntmux/ssh-key/v1/$id"), cipher.aads)
            assertArrayEquals(private, vault.unseal(id))
        }

        // A Keystore that fails rather than declines is busy, not a weaker home: nothing is kept,
        // nothing stays
        // under the alias as far as the Keystore lets it, and the key is wiped.
        for (deleteFailure in listOf(null, java.security.KeyStoreException("busy"))) {
            val keystore =
                FakeKeystoreOps().apply {
                    importInHardware = { throw java.security.KeyStoreException("no import") }
                    this.deleteFailure = deleteFailure
                }
            val store = MemorySshKeys()
            val cipher = SealingCipher()
            val vault = testSshKeyVault(store = store, keystore = keystore, cipher = cipher)
            for (key in listOf(ecKey("secp256r1", 256).first, rsaKey(2048).first)) {
                val failure = expectSuspend<TokenSecurityException> { vault.importKey(key, "") }
                assertFalse(failure.lostForGood)
                assertTrue(failure.cause is java.security.KeyStoreException)
                assertEquals(keystore.imports.last().alias, keystore.deleted.last())
                assertTrue(key.privateKey.all { it == 0.toByte() })
            }
            assertEquals(SshKeys(), store.data.value)
            assertEquals(0, cipher.encrypted.size)
        }

        // Ed25519 is encrypted without asking the Keystore. A name keeps whole characters, and the
        // line loses
        // control characters a comment brought.
        val keystore = FakeKeystoreOps()
        val ed =
            ImportedKey(
                "ssh-ed25519",
                256u,
                "ssh-ed25519 AAAAed te\nst",
                "SHA256:ed",
                byteArrayOf(7, 7),
                ImportedKeyMaterial.Ed25519(byteArrayOf(8)),
            )
        val cipher = SealingCipher()
        val edVault = testSshKeyVault(keystore = keystore, cipher = cipher)
        val long = "x".repeat(MAX_KEY_LABEL - 1) + "\uD83D\uDE00" + "y"
        val edId = edVault.importId(ed, long)
        val edKey = edVault.key(edId)!!
        assertEquals(KeyStorage.ENCRYPTED, edKey.storage)
        assertEquals("Ed25519", edKey.type)
        assertEquals("x".repeat(MAX_KEY_LABEL - 1) + "\uD83D\uDE00", edKey.label)
        assertEquals(
            "the file keeps it",
            edKey,
            SshKeysCodec.decode(SshKeysCodec.encode(SshKeys(keys = mapOf(edId to edKey))))
                .keys[edId],
        )
        assertEquals("ssh-ed25519 AAAAed test", edKey.publicKey)
        assertArrayEquals(byteArrayOf(7, 7), cipher.encrypted.single())
        assertArrayEquals(byteArrayOf(0, 0), ed.privateKey)
        assertArrayEquals(byteArrayOf(0), (ed.material as ImportedKeyMaterial.Ed25519).seed)
        assertEquals(0, keystore.imports.size)
    }

    @Test
    fun anEd25519KeyGoesIntoTheKeystoreOnlyWhereItImportsThemIntoItsHardware(): Unit = runBlocking {
        // From Android 17 with KeyMint 2.0, the Keystore is given the key as it imports one: named
        // by its OID, as
        // RFC 8410's PKCS#8, with a certificate for its public key, to sign without a digest. Its
        // bytes are zeroed
        // once the import is done.
        val (key, pair) = edKey()
        val keystore = FakeKeystoreOps().apply { importsEd25519 = true }
        val vault = testSshKeyVault(keystore = keystore)
        val id = vault.importId(key, "laptop")
        assertEquals(KeyStorage.KEYSTORE, vault.key(id)!!.storage)
        val import = keystore.imports.single()
        assertEquals(com.tntmux.core.keyvault.ED25519_OID, import.key.algorithm)
        assertEquals("PKCS#8", import.key.format)
        assertArrayEquals(pair.private.encoded, import.encoded)
        assertTrue(import.key.encoded.all { it == 0.toByte() })
        assertEquals(listOf("NONE"), import.digests)
        assertArrayEquals(pair.public.encoded, import.certificate.publicKey.encoded)
        import.certificate.verify(pair.public)
        // Kept in software, as on the emulator, it's encrypted instead.
        keystore.importInHardware = { false }
        val software = vault.importId(edKey().first, "software")
        assertEquals(KeyStorage.ENCRYPTED, vault.key(software)!!.storage)
        assertEquals(2, keystore.imports.size)
        // A key whose public line the JCA can't read never reaches the Keystore, and is encrypted.
        val (good, _) = edKey()
        val unreadable = good.copy(publicKey = "ssh-ed25519 AAAAC3NzaC1lZDI1NTE5 test")
        assertEquals(
            KeyStorage.ENCRYPTED,
            vault.key(vault.importId(unreadable, "unreadable"))!!.storage,
        )
        assertEquals(2, keystore.imports.size)
        // Before Android 17 the Keystore isn't asked.
        val older = FakeKeystoreOps()
        val olderVault = testSshKeyVault(keystore = older)
        assertEquals(
            KeyStorage.ENCRYPTED,
            olderVault.key(olderVault.importId(edKey().first, "older"))!!.storage,
        )
        assertEquals(0, older.imports.size)
    }

    @Test
    fun anImportThatCantBeSavedLeavesNothingBehindAndDeletingAKeyRemovesItEverywhere(): Unit =
        runBlocking {
            val keystore = FakeKeystoreOps()
            val failing = storeWithFailedWrite(IOException("disk full"))
            // The save's error is the one raised, whether or not the Keystore entry could be
            // deleted.
            for (deleteFailure in listOf(null, java.security.KeyStoreException("busy"))) {
                val (rsa, _) = rsaKey(2048)
                keystore.deleteFailure = deleteFailure
                expectSuspend<IOException> {
                    testSshKeyVault(store = failing, keystore = keystore).importKey(rsa, "rsa")
                }
                assertEquals(keystore.imports.last().alias, keystore.deleted.last())
                assertTrue(rsa.privateKey.all { it == 0.toByte() })
            }
            keystore.deleteFailure = null
            keystore.deleted.clear()
            expectSuspend<IOException> {
                testSshKeyVault(
                        store = failing,
                        keystore = keystore.apply { importInHardware = { false } },
                    )
                    .importKey(ecKey("secp256r1", 256).first, "")
            }
            assertEquals(
                "an encrypted key has no Keystore entry to delete",
                emptyList<String>(),
                keystore.deleted,
            )

            val store = MemorySshKeys()
            val vault = testSshKeyVault(store = store, keystore = FakeKeystoreOps())
            val held = vault.importId(rsaKey(2048).first, "held")
            val sealed =
                vault.importId(
                    ImportedKey(
                        "ssh-ed25519",
                        256u,
                        "ssh-ed25519 AAAAed test",
                        "SHA256:ed",
                        byteArrayOf(1),
                        ImportedKeyMaterial.Ed25519(byteArrayOf(1)),
                    ),
                    "",
                )
            val ops = FakeKeystoreOps()
            val deleting = testSshKeyVault(store = store, keystore = ops)
            deleting.delete(held)
            deleting.delete(sealed)
            deleting.delete("absent")
            assertEquals(SshKeys(), store.data.value)
            assertEquals(listOf("tntmux-ssh-key-$held"), ops.deleted)
            assertEquals(
                "The device key isn't deleted by hand",
                expectSuspend<IllegalArgumentException> { deleting.delete(DEVICE_KEY_ID) }.message,
            )
            // A delete ended once its record is going still deletes its Keystore entry: no key is
            // left in the Keystore
            // without its record.
            val again = vault.importId(rsaKey(2048).first, "again")
            val written = kotlinx.coroutines.CompletableDeferred<Unit>()
            val release = kotlinx.coroutines.CompletableDeferred<Unit>()
            val slow =
                object : DataStore<SshKeys> {
                    override val data = store.data

                    override suspend fun updateData(
                        transform: suspend (SshKeys) -> SshKeys,
                    ): SshKeys =
                        store.updateData(transform).also {
                            written.complete(Unit)
                            release.await()
                        }
                }
            val ending = FakeKeystoreOps()
            val job = launch { testSshKeyVault(store = slow, keystore = ending).delete(again) }
            written.await()
            job.cancel()
            release.complete(Unit)
            job.join()
            assertEquals(SshKeys(), store.data.value)
            assertEquals(listOf("tntmux-ssh-key-$again"), ending.deleted)
        }

    @Test
    fun aCertificateParsesAndVerifiesForEachKeyAndOnlyKnownAlgorithmsSign() {
        val rsa =
            java.security.KeyPairGenerator.getInstance("RSA")
                .apply { initialize(3072) }
                .generateKeyPair()
        val certificate = selfSignedCertificate(rsa.private, rsa.public, "SHA256withRSA")
        certificate.verify(rsa.public)
        assertEquals(3, certificate.version)
        assertEquals("CN=tntmux", certificate.subjectX500Principal.name)
        assertEquals(certificate.subjectX500Principal, certificate.issuerX500Principal)
        assertEquals("SHA256withRSA", certificate.sigAlgName)
        certificate.checkValidity(java.util.Date())
        val ec =
            java.security.KeyPairGenerator.getInstance("EC")
                .apply { initialize(java.security.spec.ECGenParameterSpec("secp256r1")) }
                .generateKeyPair()
        assertEquals(
            "SHA256withECDSA",
            selfSignedCertificate(ec.private, ec.public, "SHA256withECDSA")
                .also { it.verify(ec.public) }
                .sigAlgName,
        )
        expect<IllegalArgumentException> {
            selfSignedCertificate(ec.private, ec.public, "SHA1withECDSA")
        }

        assertEquals("Ed25519", jcaSignatureAlgorithm("ssh-ed25519"))
        assertEquals(
            "No Keystore signature for ssh-rsa",
            expect<IllegalStateException> { jcaSignatureAlgorithm("ssh-rsa") }.message,
        )
        // A compressed point, and one of the wrong length, aren't read.
        for (point in listOf(byteArrayOf(2, 1, 2), byteArrayOf(4, 1))) {
            expect<IllegalArgumentException> {
                ecPoint("ecdsa-sha2-nistp256 ${sshBlobLine(point)} c")
            }
        }
    }
}

private fun storeWithFailedWrite(error: Exception): DataStore<SshKeys> =
    object : DataStore<SshKeys> {
        override val data = MutableStateFlow(SshKeys())

        override suspend fun updateData(transform: suspend (SshKeys) -> SshKeys): SshKeys =
            throw error
    }

private inline fun <reified T : Throwable> expect(action: () -> Unit): T {
    try {
        action()
    } catch (error: Throwable) {
        if (error is T) return error
        throw error
    }
    throw AssertionError("Expected ${T::class.java.name}")
}

private suspend inline fun <reified T : Throwable> expectSuspend(
    crossinline action: suspend () -> Unit,
): T {
    try {
        action()
    } catch (error: Throwable) {
        if (error is T) return error
        throw error
    }
    throw AssertionError("Expected ${T::class.java.name}")
}

/** A JDK Ed25519 key as the core hands one over: its seed, and its OpenSSH line. */
private fun edKey(): Pair<ImportedKey, java.security.KeyPair> {
    val pair = java.security.KeyPairGenerator.getInstance("Ed25519").generateKeyPair()
    // The JDK encodes both as RFC 8410 has them: 16 bytes before the seed, 12 before the public
    // key.
    val seed = pair.private.encoded.copyOfRange(16, 48)
    val raw = pair.public.encoded.copyOfRange(12, 44)
    val name = "ssh-ed25519".encodeToByteArray()
    val blob =
        java.nio.ByteBuffer.allocate(8 + name.size + raw.size)
            .putInt(name.size)
            .put(name)
            .putInt(raw.size)
            .put(raw)
            .array()
    val line = "ssh-ed25519 " + Base64.getEncoder().encodeToString(blob) + " test"
    val key =
        ImportedKey(
            "ssh-ed25519",
            256u,
            line,
            "SHA256:ed-${java.util.UUID.randomUUID()}",
            byteArrayOf(7, 7),
            ImportedKeyMaterial.Ed25519(seed),
        )
    return key to pair
}

/** An Ed25519 key as the core hands one over, with [line] as its public line. */
internal fun edImported(line: String): ImportedKey =
    ImportedKey(
        "ssh-ed25519",
        256u,
        line,
        "SHA256:ed-${java.util.UUID.randomUUID()}",
        byteArrayOf(7, 7),
        ImportedKeyMaterial.Ed25519(byteArrayOf(8)),
    )

/** A JDK ECDSA key as the core hands one over, its OpenSSH line holding its point. */
private fun ecKey(
    curve: String,
    bits: Int,
): Pair<ImportedKey, java.security.PublicKey> {
    val pair =
        java.security.KeyPairGenerator.getInstance("EC")
            .apply { initialize(java.security.spec.ECGenParameterSpec(curve)) }
            .generateKeyPair()
    val public = pair.public as java.security.interfaces.ECPublicKey
    val size = (bits + 7) / 8
    fun fixed(value: java.math.BigInteger) =
        value.toByteArray().takeLast(size).toByteArray().let { ByteArray(size - it.size) + it }
    val point = byteArrayOf(4) + fixed(public.w.affineX) + fixed(public.w.affineY)
    val name = "nistp$bits"
    val line =
        "ecdsa-sha2-$name " +
            Base64.getEncoder().encodeToString(sshBlob("ecdsa-sha2-$name", name, point)) +
            " test"
    val scalar = (pair.private as java.security.interfaces.ECPrivateKey).s.toByteArray()
    return ImportedKey(
        "ecdsa-sha2-$name",
        bits.toUInt(),
        line,
        "SHA256:ec-$bits-${java.util.UUID.randomUUID()}",
        byteArrayOf(4, 5),
        ImportedKeyMaterial.Ecdsa(curve, scalar),
    ) to pair.public
}

/** SSH's wire encoding of [algorithm], [curve] and [point], each a length-prefixed string. */
private fun sshBlob(
    algorithm: String,
    curve: String,
    point: ByteArray,
): ByteArray {
    val parts = listOf(algorithm.encodeToByteArray(), curve.encodeToByteArray(), point)
    val out = java.nio.ByteBuffer.allocate(parts.sumOf { 4 + it.size })
    parts.forEach { out.putInt(it.size).put(it) }
    return out.array()
}

/** An ECDSA line whose point is [point]. */
private fun sshBlobLine(point: ByteArray): String =
    Base64.getEncoder().encodeToString(sshBlob("ecdsa-sha2-nistp256", "nistp256", point))

private suspend fun SshKeyVault.importId(key: ImportedKey, label: String): String =
    (importKey(key, label) as KeyImportResult.Imported).id
