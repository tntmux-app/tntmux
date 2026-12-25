package com.tntmux.core.data

import androidx.datastore.core.CorruptionException
import com.tntmux.core.model.CollectionCodec
import com.tntmux.core.model.CollectionDocument
import com.tntmux.core.model.DesktopViewport
import com.tntmux.core.model.PreferencesCodec
import com.tntmux.core.model.SavedCollection
import com.tntmux.core.model.SavedPreferences
import com.tntmux.core.model.SavedTile
import com.tntmux.core.model.SessionTargetIdentity
import com.tntmux.core.model.TerminalGrid
import com.tntmux.core.model.TileRect
import com.tntmux.core.model.TileTextSize
import com.tntmux.core.model.connectionFingerprint
import com.tntmux.core.testing.host
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class CollectionRepositoryTest {
    @get:Rule val directory = TemporaryFolder()

    private val file
        get() = directory.root.resolve("collection.json")

    private val preferenceFile
        get() = directory.root.resolve("preferences.json")

    private suspend fun openStores(block: suspend (WorkspaceStores) -> Unit) {
        val job = SupervisorJob()
        try {
            withTimeout(10_000) {
                block(WorkspaceStores.create(file, CoroutineScope(job + Dispatchers.IO)))
            }
        } finally {
            job.cancelAndJoin()
        }
    }

    @Test
    fun serializerReportsCorruptionAndPropagatesIoFailures() = runBlocking {
        assertEquals(CollectionDocument(SavedCollection()), CollectionSerializer.defaultValue)
        for (json in listOf("{", "{\"schema\":9}")) {
            try {
                CollectionSerializer.readFrom(ByteArrayInputStream(json.encodeToByteArray()))
                fail("Expected corruption")
            } catch (_: CorruptionException) {}
        }
        val output = ByteArrayOutputStream()
        CollectionSerializer.writeTo(CollectionDocument(SavedCollection()), output)
        assertEquals(
            CollectionDocument(SavedCollection()),
            CollectionSerializer.readFrom(ByteArrayInputStream(output.toByteArray())),
        )
        try {
            CollectionSerializer.readFrom(
                object : java.io.InputStream() {
                    override fun read(): Int = throw IOException("unreadable")
                },
            )
            fail("Expected IO failure")
        } catch (_: IOException) {}
        try {
            CollectionSerializer.writeTo(
                CollectionDocument(SavedCollection()),
                object : java.io.OutputStream() {
                    override fun write(b: Int) {
                        throw IOException("unwritable")
                    }
                },
            )
            fail("Expected write failure")
        } catch (_: IOException) {}
    }

    @Test
    fun realDataStoreReopensCommittedTilesViewportAndExitAndPreservesCorruptFile() = runBlocking {
        val tile =
            SavedTile(
                "stable-id",
                host().id,
                host().connectionFingerprint(),
                42u,
                SessionTargetIdentity(1u, 2u, 3u),
                2u,
                7u,
                grid = TerminalGrid(80, 24),
                bounds = TileRect(),
                textSize = TileTextSize(13.25f, TerminalGrid(79, 24)),
            )
        var expected = SavedCollection()
        openStores { stores ->
            val repo = stores.collection
            assertEquals(expected, repo.load())
            expected = repo.update {
                it.copy(
                    tiles = listOf(tile),
                    viewport = DesktopViewport(10f, 20f, 1.25f),
                    focusedTileId = tile.id,
                )
            }
            try {
                repo.update { it.copy(focusedTileId = "missing") }
                fail("invalid write")
            } catch (_: IllegalArgumentException) {}
            assertEquals(expected, repo.load())
        }
        openStores { stores ->
            val repo = stores.collection
            assertEquals(expected, repo.load())
            expected = repo.update { it.copy(autoResume = false) }
        }
        openStores { stores ->
            assertEquals(expected, stores.collection.load())
        }
        // Deliberately corrupt this test-owned file, not an app user's data.
        file.writeText("{\"schema\":99}")
        openStores { stores ->
            val repo = stores.collection
            try {
                repo.load()
                fail("corrupt load")
            } catch (_: CorruptionException) {}
            try {
                repo.update { SavedCollection() }
                fail("corrupt update")
            } catch (_: CorruptionException) {}
        }
        assertEquals("{\"schema\":99}", file.readText())
    }

    @Test
    fun freshInstallAndEditsTouchOnlyTheSelectedDocument() = runBlocking {
        openStores { stores ->
            assertEquals(SavedCollection(), stores.collection.load())
            assertEquals(SavedPreferences(), stores.preferences.load())
            stores.preferences.update { it.copy(scaleTilesOnResize = true) }
            assertFalse(file.exists())
            val preferenceBytes = preferenceFile.readBytes()
            stores.collection.update { it.copy(autoResume = false) }
            assertArrayEquals(preferenceBytes, preferenceFile.readBytes())
            val layout = file.readBytes()
            stores.preferences.update { it.copy(keyboardSuggestions = true) }
            assertArrayEquals(layout, file.readBytes())
        }
        openStores { stores ->
            assertEquals(SavedCollection(autoResume = false), stores.collection.load())
            assertEquals(
                SavedPreferences(scaleTilesOnResize = true, keyboardSuggestions = true),
                stores.preferences.load(),
            )
        }
    }

    @Test
    fun aPreferenceEditRacingTheFirstLayoutReadStartsFromMigratedSettings() = runBlocking {
        file.writeText(
            """{"schema":1,"autoResume":false,"scaleTilesOnResize":true,"extraKeyRows":9}""",
        )
        openStores { stores ->
            val edit = async { stores.preferences.update { it.copy(keyboardSuggestions = true) } }
            assertEquals(SavedCollection(autoResume = false), stores.collection.load())
            assertEquals(
                SavedPreferences(
                    scaleTilesOnResize = true,
                    keyboardSuggestions = true,
                    extraKeyRows = 2,
                ),
                edit.await(),
            )
        }
        assertArrayEquals(
            CollectionCodec.encode(SavedCollection(autoResume = false)),
            file.readBytes(),
        )
    }

    @Test
    fun aFailedLayoutCommitRetriesWithThePreferencesAlreadyOnDisk() = runBlocking {
        val legacy = """{"schema":1,"autoResume":false,"scaleTilesOnResize":true}"""
        file.writeText(legacy)
        // Refuse DataStore's atomic layout write after its preferences write succeeds.
        val blocked = directory.newFolder("collection.json.tmp")
        openStores { stores ->
            try {
                stores.preferences.load()
                fail("Expected the layout commit to fail")
            } catch (_: IOException) {}
        }
        check(!blocked.exists() || blocked.delete())
        assertEquals(legacy, file.readText())
        assertEquals(
            SavedPreferences(scaleTilesOnResize = true),
            PreferencesCodec.decode(preferenceFile.readBytes()),
        )

        // A restored preferences file, even one containing defaults, is authoritative.
        val committed = PreferencesCodec.encode(SavedPreferences())
        preferenceFile.writeBytes(committed)
        openStores { stores ->
            assertEquals(SavedPreferences(), stores.preferences.load())
            assertEquals(SavedCollection(autoResume = false), stores.collection.load())
        }
        assertArrayEquals(committed, preferenceFile.readBytes())
        assertArrayEquals(
            CollectionCodec.encode(SavedCollection(autoResume = false)),
            file.readBytes(),
        )
    }

    @Test
    fun anUnreadableOrFutureDocumentPreservesBothFilesDuringUpgrade() = runBlocking {
        for ((layout, preferences) in
            listOf(
                """{"schema":1,"tiles":[{}]}""" to "{}",
                """{"schema":1}""" to """{"schema":99}""",
                """{"schema":99}""" to "{}",
            )) {
            file.writeText(layout)
            preferenceFile.writeText(preferences)
            openStores { stores ->
                try {
                    stores.preferences.update { it.copy(keyboardSuggestions = true) }
                    fail("Expected a storage error")
                } catch (_: CorruptionException) {}
            }
            assertEquals(layout, file.readText())
            assertEquals(preferences, preferenceFile.readText())
        }
    }
}
