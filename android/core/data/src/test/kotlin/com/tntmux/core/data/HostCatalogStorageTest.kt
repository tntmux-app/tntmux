package com.tntmux.core.data

import androidx.datastore.core.DataStoreFactory
import com.tntmux.core.model.AuthFlavor
import com.tntmux.core.model.HostCatalog
import com.tntmux.core.model.SavedHost
import com.tntmux.core.model.sortedHosts
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class HostCatalogStorageTest {
    @get:Rule val temporaryFolder = TemporaryFolder()

    private fun saved(
        id: String,
        name: String,
        address: String,
        favorite: Boolean = false,
    ): SavedHost =
        SavedHost(
            id = id,
            displayName = name,
            address = address,
            user = "tntmux",
            favorite = favorite,
        )

    @Test
    fun aHostsTitleBarColorRoundTripsAndOneThisBuildCantReadIsDropped() {
        val host = SavedHost("x", "X", "x", user = "tntmux", barColor = "#5D86CF")
        assertEquals(
            listOf(host),
            HostCatalogCodec.decode(HostCatalogCodec.encode(HostCatalog(hosts = listOf(host))))
                .hosts,
            "color round trip",
        )
        val stored = { color: String ->
            """{"schema":1,"hosts":[{"id":"x","displayName":"X","address":"x","user":"tntmux","barColor":"$color"}]}"""
                .toByteArray()
        }
        // Another build's color is normalized, or dropped when this build can't read it: never the
        // whole catalog.
        assertEquals(
            "#5D86CF",
            HostCatalogCodec.decode(stored("5d86cf")).hosts.single().barColor,
            "normalized",
        )
        assertEquals(
            listOf(host.copy(barColor = null)),
            HostCatalogCodec.decode(stored("ultraviolet")).hosts,
            "dropped",
        )
        // Writes stay strict.
        expectThrows<IllegalArgumentException> {
            HostCatalogCodec.encode(HostCatalog(hosts = listOf(host.copy(barColor = "teal"))))
        }
    }

    @Test
    fun skipsDeeplyNestedUnknownFieldsWithoutOverflowingTheStack() {
        val deep =
            """{"schema":1,"hosts":[],"x":""" + "[".repeat(200_000) + "]".repeat(200_000) + "}"
        assertEquals(
            emptyList<SavedHost>(),
            HostCatalogCodec.decode(deep.toByteArray()).hosts,
            "deep",
        )
    }

    @Test
    fun ordersHostsAndValidatesTheCatalogFormat() {
        val alpha = saved("a", "alpha", "alpha", favorite = false)
        val zed = saved("z", "zed", "zed", favorite = true)
        assertEquals(
            listOf("z", "a"),
            sortedHosts(listOf(alpha, zed)).map { it.id },
            "favorites first",
        )

        val catalog =
            HostCatalog(
                hosts =
                    listOf(
                        zed,
                        alpha.copy(
                            displayName = "Unicode λ",
                            authFlavor = AuthFlavor.SSH_KEY,
                            keyId = "key-1",
                        ),
                    ),
            )
        val encoded = HostCatalogCodec.encode(catalog)
        val decoded = HostCatalogCodec.decode(encoded)
        assertEquals(sortedHosts(catalog.hosts), decoded.hosts, "catalog round trip")
        assertFalse(
            encoded.toString(Charsets.UTF_8).contains("tskey-api-secret"),
            "catalog leaked token",
        )

        val unknown =
            """{"schema":1,"future":"ok","hosts":[{"id":"x","displayName":"X","address":"x","user":"tntmux","futureHost":7}]}"""
        assertEquals(
            "x",
            HostCatalogCodec.decode(unknown.toByteArray()).hosts.single().id,
            "unknown fields",
        )
        expectThrows<IllegalArgumentException> {
            HostCatalogCodec.decode("""{"schema":2,"hosts":[]}""".toByteArray())
        }
        expectThrows<Exception> { HostCatalogCodec.decode("{broken".toByteArray()) }
        expectThrows<IllegalArgumentException> {
            HostCatalogCodec.decode(byteArrayOf(0x7b, 0x22, 0xc3.toByte(), 0x22, 0x7d))
        }
        expectThrows<IllegalArgumentException> {
            HostCatalogCodec.decode(
                """{"schema":1,"hosts":[{"id":"x","displayName":" X ","address":"x","user":"tntmux"}]}"""
                    .toByteArray(),
            )
        }
        expectThrows<IllegalArgumentException> {
            HostCatalogCodec.decode(
                """{"schema":1,"hosts":[{"id":"x","displayName":"X","address":"x","user":"tntmux"},{"id":"x","displayName":"Y","address":"y","user":"tntmux"}]}"""
                    .toByteArray(),
            )
        }
    }

    @Test
    fun serializesConcurrentWritesAndRejectsDuplicateTargets(): Unit = runBlocking {
        val dataStoreScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val hostStoreFile = temporaryFolder.newFolder("real-host-store").resolve("hosts.json")
            val repository =
                DataStoreHostRepository(
                    DataStoreFactory.create(
                        serializer = HostCatalogSerializer,
                        scope = dataStoreScope,
                        produceFile = { hostStoreFile },
                    ),
                )
            (0 until 32)
                .map { index ->
                    async(Dispatchers.Default) {
                        repository.upsert(saved(index.toString(), "host-$index", "host-$index"))
                    }
                }
                .awaitAll()
            assertEquals(
                32,
                repository.snapshot().hosts.size,
                "concurrent DataStore updates lost a host",
            )

            repository.upsert(saved("edit", "Edit", "duplicate"))
            expectSuspendThrows<IllegalArgumentException> {
                repository.upsert(saved("other", "Other", "duplicate"))
            }
        } finally {
            dataStoreScope.cancel()
        }
    }

    private fun assertTrue(
        condition: Boolean,
        message: String,
    ) {
        if (!condition) throw AssertionError(message)
    }

    private fun assertFalse(
        condition: Boolean,
        message: String,
    ) = assertTrue(!condition, message)

    private fun assertEquals(
        expected: Any?,
        actual: Any?,
        message: String,
    ) {
        if (expected != actual) {
            throw AssertionError("$message: expected <$expected>, got <$actual>")
        }
    }

    private inline fun <reified T : Throwable> expectThrows(block: () -> Unit): T =
        try {
            block()
            throw AssertionError("expected ${T::class.java.simpleName}")
        } catch (error: Throwable) {
            if (error is T) error else throw error
        }

    private suspend inline fun <reified T : Throwable> expectSuspendThrows(
        crossinline block: suspend () -> Unit,
    ): T =
        try {
            block()
            throw AssertionError("expected ${T::class.java.simpleName}")
        } catch (error: Throwable) {
            if (error is T) error else throw error
        }
}
