package com.tntmux.core.data

import androidx.datastore.core.CorruptionException
import androidx.datastore.core.DataStore
import com.tntmux.core.model.HostCatalog
import com.tntmux.core.testing.InMemoryDataStore
import com.tntmux.core.testing.stateExpect
import com.tntmux.core.testing.stateExpectSuspend
import com.tntmux.core.testing.stateHost
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test

class HostRepositoryTest {
    @Test
    fun catalogMappingPreservesEveryUpdateWithInlineAndSuspendingFlowsAndCollectors() = runTest {
        val other = stateHost.copy(id = "other", address = "other-host", displayName = "Zulu")
        val favored = other.copy(favorite = true)
        for (suspendUpstream in listOf(false, true)) {
            for (suspendCollector in listOf(false, true)) {
                val store =
                    object : DataStore<HostCatalog> {
                        override val data = flow {
                            if (suspendUpstream) delay(1)
                            emit(HostCatalog(hosts = listOf(other, stateHost)))
                            if (suspendUpstream) delay(1)
                            emit(HostCatalog(hosts = listOf(stateHost, favored)))
                        }

                        override suspend fun updateData(
                            transform: suspend (HostCatalog) -> HostCatalog,
                        ): HostCatalog = error("catalog collection must never write storage")
                    }
                val received = mutableListOf<HostCatalog>()
                DataStoreHostRepository(store).catalog.collect { catalog ->
                    if (suspendCollector) delay(1)
                    received += catalog
                }
                assertEquals(
                    listOf(
                        HostCatalog(hosts = listOf(stateHost, other)),
                        HostCatalog(hosts = listOf(favored, stateHost)),
                    ),
                    received,
                )
            }
        }
    }

    @Test
    fun repositoryTitleBarColorIsOneAtomicNormalizedUpdateOfItsHostOnly() = runTest {
        val other = stateHost.copy(id = "other", address = "other-host", displayName = "Zulu")
        val store = InMemoryDataStore(HostCatalog(hosts = listOf(other, stateHost)))
        val repository = DataStoreHostRepository(store)
        repository.setBarColor(other.id, "1e9e8a")
        assertEquals(
            listOf(stateHost, other.copy(barColor = "#1E9E8A")),
            repository.snapshot().hosts,
        )
        stateExpectSuspend<IllegalArgumentException> { repository.setBarColor(other.id, "teal") }
        stateExpectSuspend<IllegalArgumentException> {
            repository.setBarColor("missing", "#1E9E8A")
        }
        assertEquals(
            listOf(stateHost, other.copy(barColor = "#1E9E8A")),
            repository.snapshot().hosts,
        )
        repository.setBarColor(other.id, null)
        assertEquals(listOf(stateHost, other), repository.snapshot().hosts)
    }

    @Test
    fun repositoryDeleteFavoriteUpdateAndDuplicateRejectionAreAtomic() = runTest {
        val other = stateHost.copy(id = "other", address = "other-host", displayName = "Zulu")
        val store = InMemoryDataStore(HostCatalog(hosts = listOf(other, stateHost)))
        val repository = DataStoreHostRepository(store)
        assertEquals(listOf(stateHost, other), repository.snapshot().hosts)
        repository.setFavorite(other.id, true)
        assertEquals(listOf(other.copy(favorite = true), stateHost), repository.snapshot().hosts)
        repository.setFavorite(other.id, false)
        assertEquals(listOf(stateHost, other), repository.snapshot().hosts)
        val changed = stateHost.copy(port = 2222)
        repository.upsert(changed)
        assertEquals(listOf(changed, other), repository.snapshot().hosts)
        stateExpectSuspend<IllegalArgumentException> {
            repository.upsert(changed.copy(id = "duplicate"))
        }
        assertEquals(listOf(changed, other), repository.snapshot().hosts)
        stateExpectSuspend<IllegalArgumentException> { repository.setFavorite("missing", true) }
        assertEquals(listOf(changed, other), repository.snapshot().hosts)
        repository.delete("missing")
        repository.delete(stateHost.id)
        assertEquals(listOf(other), repository.snapshot().hosts)
        assertEquals(listOf(other), repository.catalog.first().hosts)
        val invalidStore = InMemoryDataStore(HostCatalog(schema = 99))
        stateExpectSuspend<IllegalArgumentException> {
            DataStoreHostRepository(invalidStore).upsert(stateHost)
        }
        assertEquals(HostCatalog(schema = 99), invalidStore.value)
    }

    @Test
    fun codecByteAndRecordBoundsAndDuplicateConnectionTargetsAreEnforced() {
        stateExpect<IllegalArgumentException> {
            HostCatalogCodec.decode(ByteArray(1024 * 1024 + 1))
        }
        stateExpect<IllegalArgumentException> {
            HostCatalogCodec.encode(HostCatalog(hosts = List(4097) { stateHost }))
        }
        stateExpect<IllegalArgumentException> {
            HostCatalogCodec.encode(
                HostCatalog(hosts = listOf(stateHost, stateHost.copy(id = "different"))),
            )
        }
        stateExpect<IllegalArgumentException> {
            HostCatalogCodec.encode(
                HostCatalog(hosts = listOf(stateHost.copy(displayName = " padded "))),
            )
        }
        val large =
            HostCatalog(
                hosts =
                    List(4096) { index ->
                        stateHost.copy(
                            id = "host-$index-" + "i".repeat(100),
                            displayName = "x".repeat(80),
                            address = "host-$index",
                        )
                    },
            )
        assertEquals(
            "Host catalog is too large",
            stateExpect<IllegalArgumentException> { HostCatalogCodec.encode(large) }.message,
        )
    }

    @Test
    fun serializerDistinguishesMalformedJsonInvalidUtf8AndOversizedStreams() = runTest {
        for ((bytes, message) in
            listOf(
                "{broken".encodeToByteArray() to "Host catalog JSON is malformed",
                byteArrayOf(0xc3.toByte()) to "Host catalog is not valid UTF-8",
                ByteArray(1024 * 1024 + 1) to "Host catalog is too large",
            )) {
            val error =
                stateExpectSuspend<CorruptionException> {
                    HostCatalogSerializer.readFrom(ByteArrayInputStream(bytes))
                }
            assertEquals(message, error.message)
            assertNotNull(error.cause)
        }
        assertEquals(HostCatalog(), HostCatalogSerializer.defaultValue)
        val output = ByteArrayOutputStream()
        HostCatalogSerializer.writeTo(HostCatalog(hosts = listOf(stateHost)), output)
        assertEquals(
            HostCatalog(hosts = listOf(stateHost)),
            HostCatalogSerializer.readFrom(ByteArrayInputStream(output.toByteArray())),
        )
    }

    @Test
    fun repositoryReplaceAllAtomicallyValidatesSortsAndPreservesCatalogOnFailure() = runTest {
        val other = stateHost.copy(id = "other", address = "other-host", displayName = "Zulu")
        val favored = other.copy(favorite = true)
        val store = InMemoryDataStore(HostCatalog(hosts = listOf(stateHost)))
        val repository = DataStoreHostRepository(store)

        repository.replaceAll(listOf(stateHost, favored))
        assertEquals(listOf(favored, stateHost), repository.snapshot().hosts)

        // Duplicate target rejects atomically without altering existing catalog.
        stateExpectSuspend<IllegalArgumentException> {
            repository.replaceAll(listOf(stateHost, stateHost.copy(id = "dup-id")))
        }
        assertEquals(listOf(favored, stateHost), repository.snapshot().hosts)

        // Invalid host rejects atomically.
        stateExpectSuspend<IllegalArgumentException> {
            repository.replaceAll(listOf(stateHost.copy(displayName = " bad ")))
        }
        assertEquals(listOf(favored, stateHost), repository.snapshot().hosts)

        // Replacing with an empty list clears the catalog.
        repository.replaceAll(emptyList())
        assertEquals(emptyList<com.tntmux.core.model.SavedHost>(), repository.snapshot().hosts)

        // Invalid schema store refuses replaceAll.
        val invalidStore = InMemoryDataStore(HostCatalog(schema = 99))
        stateExpectSuspend<IllegalArgumentException> {
            DataStoreHostRepository(invalidStore).replaceAll(listOf(stateHost))
        }
        assertEquals(HostCatalog(schema = 99), invalidStore.value)

        // Default interface implementation throws UnsupportedOperationException.
        val unsupported =
            object : HostRepository {
                override val catalog = flow<HostCatalog> {}

                override suspend fun snapshot(): HostCatalog = HostCatalog()

                override suspend fun upsert(host: com.tntmux.core.model.SavedHost) = Unit

                override suspend fun delete(id: String) = Unit

                override suspend fun setFavorite(id: String, favorite: Boolean) = Unit
            }
        stateExpectSuspend<UnsupportedOperationException> { unsupported.replaceAll(emptyList()) }
    }
}
