package com.tntmux.core.data

import android.content.Context
import androidx.datastore.core.CorruptionException
import androidx.datastore.core.DataStore
import androidx.datastore.core.DataStoreFactory
import androidx.datastore.core.Serializer
import com.tntmux.core.model.BAR_COLOR_PROBLEM
import com.tntmux.core.model.HOST_CATALOG_SCHEMA
import com.tntmux.core.model.HostCatalog
import com.tntmux.core.model.HostKey
import com.tntmux.core.model.HostValidator
import com.tntmux.core.model.MAX_HOSTS
import com.tntmux.core.model.MAX_HOST_CATALOG_BYTES
import com.tntmux.core.model.SavedHost
import com.tntmux.core.model.barHex
import com.tntmux.core.model.key
import com.tntmux.core.model.sortedHosts
import com.tntmux.core.model.toDraft
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.serialization.SerializationException
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

private const val MAX_CATALOG_BYTES = MAX_HOST_CATALOG_BYTES

object HostCatalogCodec {
    private val json = Json {
        encodeDefaults = true
        explicitNulls = false
        ignoreUnknownKeys = true
    }

    fun encode(catalog: HostCatalog): ByteArray {
        val validated = validateCatalog(catalog)
        return json.encodeToString(validated).toByteArray(Charsets.UTF_8).also { bytes ->
            require(bytes.size <= MAX_CATALOG_BYTES) { "Host catalog is too large" }
        }
    }

    fun decode(bytes: ByteArray): HostCatalog {
        require(bytes.size <= MAX_CATALOG_BYTES) { "Host catalog is too large" }
        val text = decodeUtf8(bytes, "Host catalog")
        return validateCatalog(json.decodeFromString<HostCatalog>(text).withReadableBarColors())
    }

    /**
     * A title bar color another build wrote is normalized, or dropped when this build can't read
     * it: only a color, never worth the whole catalog. Writes stay strict.
     */
    private fun HostCatalog.withReadableBarColors(): HostCatalog =
        copy(
            hosts =
                hosts.map { host ->
                    barHex(host.barColor).let {
                        if (it == host.barColor) host else host.copy(barColor = it)
                    }
                },
        )

    internal fun validateCatalog(catalog: HostCatalog): HostCatalog {
        require(catalog.schema == HOST_CATALOG_SCHEMA) {
            "Unsupported host catalog schema ${catalog.schema}"
        }
        require(catalog.hosts.size <= MAX_HOSTS) { "Host catalog contains too many hosts" }

        val ids = mutableSetOf<String>()
        val keys = mutableSetOf<HostKey>()
        catalog.hosts.forEachIndexed { index, host ->
            val validation = HostValidator.validate(host.toDraft())
            require(validation.isValid && validation.value == host) {
                "Host record $index is invalid or non-canonical"
            }
            require(ids.add(host.id)) { "Host catalog contains duplicate ids" }
            require(keys.add(host.key())) { "Host catalog contains duplicate connection targets" }
        }
        return catalog.copy(hosts = sortedHosts(catalog.hosts))
    }
}

object HostCatalogSerializer : Serializer<HostCatalog> {
    override val defaultValue: HostCatalog = HostCatalog()

    override suspend fun readFrom(input: InputStream): HostCatalog =
        try {
            HostCatalogCodec.decode(input.readBounded(MAX_CATALOG_BYTES))
        } catch (error: SerializationException) {
            throw CorruptionException("Host catalog JSON is malformed", error)
        } catch (error: IllegalArgumentException) {
            throw CorruptionException(error.message ?: "Host catalog is invalid", error)
        }

    override suspend fun writeTo(
        t: HostCatalog,
        output: OutputStream,
    ) {
        output.write(HostCatalogCodec.encode(t))
    }
}

interface HostRepository {
    val catalog: Flow<HostCatalog>

    suspend fun snapshot(): HostCatalog

    suspend fun upsert(host: SavedHost)

    suspend fun delete(id: String)

    suspend fun setFavorite(
        id: String,
        favorite: Boolean,
    )

    /**
     * [id]'s title bar color: `#RRGGBB`, or null for the theme's. Here a read then a write; the
     * stored catalog's is one atomic update, as [setFavorite]'s.
     */
    suspend fun setBarColor(id: String, color: String?) {
        val host =
            requireNotNull(snapshot().hosts.firstOrNull { it.id == id }) { "Host no longer exists" }
        upsert(host.copy(barColor = color))
    }

    /** Atomically replaces the saved host catalog with validated and sorted [hosts]. */
    suspend fun replaceAll(hosts: List<SavedHost>) {
        throw UnsupportedOperationException("Host catalog replacement is not supported")
    }
}

class DataStoreHostRepository(
    private val store: DataStore<HostCatalog>,
) : HostRepository {
    override val catalog: Flow<HostCatalog> =
        store.data.map { it.copy(hosts = sortedHosts(it.hosts)) }

    override suspend fun snapshot(): HostCatalog = catalog.first()

    override suspend fun upsert(host: SavedHost) {
        store.updateData { current ->
            require(current.schema == HOST_CATALOG_SCHEMA) { "Unsupported host catalog schema" }
            require(
                current.hosts.none { existing ->
                    existing.id != host.id && existing.key() == host.key()
                },
            ) {
                "A host with this address, port, and user already exists"
            }
            val retained = current.hosts.filterNot { it.id == host.id }
            current.copy(hosts = sortedHosts(retained + host))
        }
    }

    override suspend fun delete(id: String) {
        store.updateData { current ->
            current.copy(hosts = current.hosts.filterNot { it.id == id })
        }
    }

    override suspend fun setFavorite(
        id: String,
        favorite: Boolean,
    ) {
        store.updateData { current ->
            require(current.hosts.any { it.id == id }) { "Host no longer exists" }
            current.copy(
                hosts =
                    sortedHosts(
                        current.hosts.map { host ->
                            if (host.id == id) host.copy(favorite = favorite) else host
                        },
                    ),
            )
        }
    }

    override suspend fun setBarColor(id: String, color: String?) {
        val hex = color?.let { requireNotNull(barHex(it)) { BAR_COLOR_PROBLEM } }
        store.updateData { current ->
            require(current.hosts.any { it.id == id }) { "Host no longer exists" }
            current.copy(
                hosts =
                    current.hosts.map { host ->
                        if (host.id == id) host.copy(barColor = hex) else host
                    },
            )
        }
    }

    override suspend fun replaceAll(hosts: List<SavedHost>) {
        store.updateData { current ->
            require(current.schema == HOST_CATALOG_SCHEMA) { "Unsupported host catalog schema" }
            HostCatalogCodec.validateCatalog(HostCatalog(hosts = hosts))
        }
    }

    companion object {
        fun create(
            context: Context,
            scope: CoroutineScope,
        ): DataStoreHostRepository {
            val appContext = context.applicationContext
            val dataStore =
                DataStoreFactory.create(
                    serializer = HostCatalogSerializer,
                    scope = scope,
                    produceFile = {
                        File(appContext.filesDir, "datastore/hosts.json")
                    },
                )
            return DataStoreHostRepository(dataStore)
        }
    }
}

private fun InputStream.readBounded(limit: Int): ByteArray {
    val output = ByteArrayOutputStream()
    val buffer = ByteArray(8192)
    var total = 0
    while (true) {
        val read = read(buffer)
        if (read < 0) break
        total += read
        require(total <= limit) { "Host catalog is too large" }
        output.write(buffer, 0, read)
    }
    return output.toByteArray()
}

private fun decodeUtf8(
    bytes: ByteArray,
    label: String,
): String =
    try {
        Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(bytes))
            .toString()
    } catch (error: Exception) {
        throw IllegalArgumentException("$label is not valid UTF-8", error)
    }
