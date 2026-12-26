package com.tntmux.core.model

import java.nio.charset.CharacterCodingException
import kotlinx.serialization.SerializationException
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.intOrNull

/** Encodes and decodes portable non-secret [ConfigBackup] JSON documents. */
object ConfigBackupCodec {
    private val prettyJson = Json {
        encodeDefaults = true
        explicitNulls = false
        ignoreUnknownKeys = true
        prettyPrint = true
    }

    /**
     * Validates [hosts], [workspace], and [preferences], encodes them as pretty-printed UTF-8 JSON,
     * and enforces [MAX_CONFIG_BACKUP_BYTES].
     */
    fun encode(
        hosts: HostCatalog,
        workspace: SavedCollection,
        preferences: SavedPreferences,
    ): ByteArray {
        val validatedHosts =
            try {
                validateHostCatalog(hosts)
            } catch (error: IllegalArgumentException) {
                throw ConfigBackupException(
                    ConfigBackupError.INVALID_HOSTS,
                    "Host catalog is invalid",
                    error,
                )
            }
        val validatedWorkspace =
            try {
                CollectionCodec.validate(workspace)
            } catch (error: IllegalArgumentException) {
                throw ConfigBackupException(
                    ConfigBackupError.INVALID_WORKSPACE,
                    "Workspace is invalid",
                    error,
                )
            }
        val validatedPreferences =
            try {
                PreferencesCodec.validate(preferences)
            } catch (error: IllegalArgumentException) {
                throw ConfigBackupException(
                    ConfigBackupError.INVALID_PREFERENCES,
                    "Preferences are invalid",
                    error,
                )
            }
        val backup =
            ConfigBackup(
                hosts = validatedHosts,
                workspace = validatedWorkspace,
                preferences = validatedPreferences,
            )
        val bytes = prettyJson.encodeToString(backup).encodeToByteArray()
        if (bytes.size > MAX_CONFIG_BACKUP_BYTES) {
            throw ConfigBackupException(
                ConfigBackupError.TOO_LARGE,
                "Configuration backup exceeds $MAX_CONFIG_BACKUP_BYTES bytes",
            )
        }
        return bytes
    }

    /**
     * Enforces [MAX_CONFIG_BACKUP_BYTES], strict UTF-8, format and schema checks, and validates all
     * three embedded documents.
     */
    fun decode(bytes: ByteArray): ConfigBackup {
        if (bytes.size > MAX_CONFIG_BACKUP_BYTES) {
            throw ConfigBackupException(
                ConfigBackupError.TOO_LARGE,
                "Configuration backup exceeds $MAX_CONFIG_BACKUP_BYTES bytes",
            )
        }
        val text =
            try {
                bytes.decodeToString(throwOnInvalidSequence = true)
            } catch (error: CharacterCodingException) {
                throw ConfigBackupException(
                    ConfigBackupError.INVALID_UTF8,
                    "Configuration backup is not valid UTF-8",
                    error,
                )
            }
        val root =
            try {
                workspaceJson.parseToJsonElement(text) as? JsonObject
            } catch (error: SerializationException) {
                throw ConfigBackupException(
                    ConfigBackupError.MALFORMED_JSON,
                    "Configuration backup is not valid JSON",
                    error,
                )
            }
                ?: throw ConfigBackupException(
                    ConfigBackupError.MALFORMED_JSON,
                    "Configuration backup must be a JSON object",
                )

        val format = (root["format"] as? JsonPrimitive)?.takeIf { it.isString }?.content
        if (format != CONFIG_BACKUP_FORMAT) {
            throw ConfigBackupException(
                ConfigBackupError.UNSUPPORTED_FORMAT,
                "Unsupported configuration backup format",
            )
        }
        val schema = (root["schema"] as? JsonPrimitive)?.takeUnless { it.isString }?.intOrNull
        if (schema != CONFIG_BACKUP_SCHEMA) {
            throw ConfigBackupException(
                ConfigBackupError.UNSUPPORTED_SCHEMA,
                "Unsupported configuration backup schema",
            )
        }

        val hostsObject =
            root["hosts"] as? JsonObject
                ?: throw ConfigBackupException(
                    ConfigBackupError.INVALID_HOSTS,
                    "Configuration backup hosts section is missing",
                )
        val hosts =
            try {
                validateHostCatalog(workspaceJson.decodeFromJsonElement<HostCatalog>(hostsObject))
            } catch (error: Exception) {
                throw ConfigBackupException(
                    ConfigBackupError.INVALID_HOSTS,
                    "Configuration backup hosts are invalid",
                    error,
                )
            }

        val workspaceObject =
            root["workspace"] as? JsonObject
                ?: throw ConfigBackupException(
                    ConfigBackupError.INVALID_WORKSPACE,
                    "Configuration backup workspace section is missing",
                )
        val workspace =
            try {
                CollectionDocument.decode(workspaceObject).layout
            } catch (error: Exception) {
                throw ConfigBackupException(
                    ConfigBackupError.INVALID_WORKSPACE,
                    "Configuration backup workspace is invalid",
                    error,
                )
            }

        val preferencesObject =
            root["preferences"] as? JsonObject
                ?: throw ConfigBackupException(
                    ConfigBackupError.INVALID_PREFERENCES,
                    "Configuration backup preferences section is missing",
                )
        val preferences =
            try {
                PreferencesCodec.decode(preferencesObject)
            } catch (error: Exception) {
                throw ConfigBackupException(
                    ConfigBackupError.INVALID_PREFERENCES,
                    "Configuration backup preferences are invalid",
                    error,
                )
            }

        return ConfigBackup(
            hosts = hosts,
            workspace = workspace,
            preferences = preferences,
        )
    }

    internal fun validateHostCatalog(catalog: HostCatalog): HostCatalog {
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
        val sorted = catalog.copy(hosts = sortedHosts(catalog.hosts))
        val encodedSize = workspaceJson.encodeToString(sorted).encodeToByteArray().size
        require(encodedSize <= MAX_HOST_CATALOG_BYTES) { "Host catalog is too large" }
        return sorted
    }
}
