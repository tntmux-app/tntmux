package com.tntmux.core.data

import androidx.datastore.core.CorruptionException
import androidx.datastore.core.DataMigration
import androidx.datastore.core.DataStore
import androidx.datastore.core.DataStoreFactory
import androidx.datastore.core.Serializer
import com.tntmux.core.model.CollectionCodec
import com.tntmux.core.model.CollectionDocument
import com.tntmux.core.model.PreferencesCodec
import com.tntmux.core.model.SavedCollection
import com.tntmux.core.model.SavedPreferences
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.first

internal object CollectionSerializer : Serializer<CollectionDocument> {
    override val defaultValue = CollectionDocument(SavedCollection())

    override suspend fun readFrom(input: InputStream): CollectionDocument =
        try {
            CollectionDocument.decode(input.readBytes())
        } catch (error: IllegalArgumentException) {
            throw CorruptionException("Collection could not be read", error)
        }

    override suspend fun writeTo(t: CollectionDocument, output: OutputStream) {
        check(t.preferencesToMigrate == null)
        output.write(CollectionCodec.encode(t.layout))
    }
}

private object PreferencesSerializer : Serializer<SavedPreferences?> {
    // Distinguish a missing file from a previously committed document containing all defaults.
    override val defaultValue: SavedPreferences? = null

    override suspend fun readFrom(input: InputStream): SavedPreferences =
        try {
            PreferencesCodec.decode(input.readBytes())
        } catch (error: IllegalArgumentException) {
            throw CorruptionException("Preferences could not be read", error)
        }

    override suspend fun writeTo(t: SavedPreferences?, output: OutputStream) {
        output.write(PreferencesCodec.encode(requireNotNull(t)))
    }
}

interface CollectionRepository {
    suspend fun load(): SavedCollection

    suspend fun update(transform: (SavedCollection) -> SavedCollection): SavedCollection
}

interface PreferencesRepository {
    suspend fun load(): SavedPreferences

    suspend fun update(transform: (SavedPreferences) -> SavedPreferences): SavedPreferences
}

private class DataStoreCollectionRepository(private val store: DataStore<CollectionDocument>) :
    CollectionRepository {
    override suspend fun load(): SavedCollection = store.data.first().layout

    override suspend fun update(transform: (SavedCollection) -> SavedCollection): SavedCollection =
        store
            .updateData { CollectionDocument(CollectionCodec.validate(transform(it.layout))) }
            .layout
}

private class DataStorePreferencesRepository(
    private val store: DataStore<SavedPreferences?>,
    private val collection: CollectionRepository,
) : PreferencesRepository {
    override suspend fun load(): SavedPreferences {
        collection.load()
        return store.data.first() ?: SavedPreferences()
    }

    override suspend fun update(
        transform: (SavedPreferences) -> SavedPreferences,
    ): SavedPreferences {
        collection.load()
        return requireNotNull(
            store.updateData { PreferencesCodec.validate(transform(it ?: SavedPreferences())) },
        )
    }
}

private class SplitPreferences(private val preferences: DataStore<SavedPreferences?>) :
    DataMigration<CollectionDocument> {
    override suspend fun shouldMigrate(currentData: CollectionDocument): Boolean =
        currentData.preferencesToMigrate != null

    override suspend fun migrate(currentData: CollectionDocument): CollectionDocument {
        // A crash after this write leaves v1 in place. Retrying keeps the committed preferences.
        preferences.updateData { it ?: requireNotNull(currentData.preferencesToMigrate) }
        return CollectionDocument(currentData.layout)
    }

    override suspend fun cleanUp() = Unit
}

class WorkspaceStores
private constructor(
    val collection: CollectionRepository,
    val preferences: PreferencesRepository,
) {
    companion object {
        fun create(collectionFile: File, scope: CoroutineScope): WorkspaceStores {
            val preferences =
                DataStoreFactory.create(
                    serializer = PreferencesSerializer,
                    scope = scope,
                    produceFile = { File(collectionFile.parentFile, "preferences.json") },
                )
            val collection =
                DataStoreCollectionRepository(
                    DataStoreFactory.create(
                        serializer = CollectionSerializer,
                        migrations = listOf(SplitPreferences(preferences)),
                        scope = scope,
                        produceFile = { collectionFile },
                    ),
                )
            return WorkspaceStores(
                collection,
                DataStorePreferencesRepository(preferences, collection),
            )
        }
    }
}
