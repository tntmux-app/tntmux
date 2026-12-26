package com.tntmux.core.model

import com.tntmux.core.input.MAX_EXTRA_KEYS
import com.tntmux.core.input.SavedKeyBinding
import java.util.UUID

private const val MERGED_TILE_GAP = 64f
private const val MAX_COORDINATE = 1_000_000f
private const val MAX_FALLBACK_ID_BASE = 120
private const val MAX_MACRO_NUMBER = 999_999

/** How an imported [ConfigBackup] applies to the existing local configuration. */
enum class ConfigImportMode {
    REPLACE,
    MERGE,
}

/** Summary of what an import applied or kept. */
data class ConfigImportOutcome(
    val mode: ConfigImportMode,
    val importedHostCount: Int,
    val skippedHostCount: Int,
    val importedTileCount: Int,
    val skippedTileCount: Int,
)

/** Validated target documents and summary produced by [planConfigImport]. */
data class ConfigImportPlan(
    val hosts: List<SavedHost>,
    val workspace: SavedCollection,
    val preferences: SavedPreferences,
    val outcome: ConfigImportOutcome,
)

private data class HostRemap(
    val imported: SavedHost,
    val target: SavedHost,
)

private data class WindowOwnerKey(
    private val hostId: String,
    private val serverPid: ULong,
    private val serverStarted: ULong,
    private val sessionId: ULong,
    private val windowId: ULong?,
)

private fun SavedTile.windowOwnerKey(): WindowOwnerKey =
    WindowOwnerKey(hostId, identity.serverPid, identity.serverStarted, sessionId, windowId)

/**
 * Computes the next hosts, workspace collection, and preferences for importing [backup] in [mode].
 *
 * Security invariant: saved passwords in `secrets.json` are keyed solely by `hostId`. Any imported
 * [AuthFlavor.PASSWORD] host always gets a fresh `id` unless [ConfigImportMode.REPLACE] restores a
 * live host with the exact same `id`, `key()`, and [AuthFlavor.PASSWORD]. Any other imported host
 * whose `id` collides with a local host having a different `key()` or `authFlavor` also gets a
 * fresh `id`, and matching tiles (including `hostFingerprint`) and session colors are remapped.
 *
 * Import normalizations:
 * - Sets `workspace.autoResume = true` so imported tiles do not stay paused in an active session.
 * - Resets `preferences.autoSendCrashReports = false` in [ConfigImportMode.REPLACE] and preserves
 *   the local `autoSendCrashReports` opt-in in [ConfigImportMode.MERGE].
 */
fun planConfigImport(
    currentHosts: HostCatalog,
    currentWorkspace: SavedCollection,
    currentPreferences: SavedPreferences,
    backup: ConfigBackup,
    mode: ConfigImportMode,
    newId: () -> String = { UUID.randomUUID().toString() },
): ConfigImportPlan {
    if (backup.format != CONFIG_BACKUP_FORMAT) {
        throw ConfigBackupException(
            ConfigBackupError.UNSUPPORTED_FORMAT,
            "Unsupported configuration backup format",
        )
    }
    if (backup.schema != CONFIG_BACKUP_SCHEMA) {
        throw ConfigBackupException(
            ConfigBackupError.UNSUPPORTED_SCHEMA,
            "Unsupported configuration backup schema",
        )
    }
    val validatedBackupHosts =
        try {
            ConfigBackupCodec.validateHostCatalog(backup.hosts)
        } catch (error: IllegalArgumentException) {
            throw ConfigBackupException(
                ConfigBackupError.INVALID_HOSTS,
                "Host catalog is invalid",
                error,
            )
        }
    val validatedBackupWorkspace =
        try {
            CollectionCodec.validate(backup.workspace)
        } catch (error: IllegalArgumentException) {
            throw ConfigBackupException(
                ConfigBackupError.INVALID_WORKSPACE,
                "Workspace is invalid",
                error,
            )
        }
    val validatedBackupPreferences =
        try {
            PreferencesCodec.validate(backup.preferences)
        } catch (error: IllegalArgumentException) {
            throw ConfigBackupException(
                ConfigBackupError.INVALID_PREFERENCES,
                "Preferences are invalid",
                error,
            )
        }
    return when (mode) {
        ConfigImportMode.REPLACE ->
            planReplace(
                currentHosts = currentHosts,
                backupHosts = validatedBackupHosts,
                backupWorkspace = validatedBackupWorkspace,
                backupPreferences = validatedBackupPreferences,
                newId = newId,
            )
        ConfigImportMode.MERGE ->
            planMerge(
                currentHosts = currentHosts,
                currentWorkspace = currentWorkspace,
                currentPreferences = currentPreferences,
                backupHosts = validatedBackupHosts,
                backupWorkspace = validatedBackupWorkspace,
                backupPreferences = validatedBackupPreferences,
                newId = newId,
            )
    }
}

private fun planReplace(
    currentHosts: HostCatalog,
    backupHosts: HostCatalog,
    backupWorkspace: SavedCollection,
    backupPreferences: SavedPreferences,
    newId: () -> String,
): ConfigImportPlan {
    val currentById = currentHosts.hosts.associateBy { it.id }
    val usedHostIds = buildSet {
        currentHosts.hosts.forEach { add(it.id) }
        backupHosts.hosts.forEach { add(it.id) }
        backupWorkspace.tiles.forEach { add(it.hostId) }
        backupWorkspace.sessionColors.forEach { add(it.hostId) }
    }
        .toMutableSet()
    val hostMap = HashMap<String, HostRemap>(backupHosts.hosts.size)
    val plannedHosts =
        backupHosts.hosts.map { imported ->
            val existing = currentById[imported.id]
            val needsFreshId =
                if (imported.authFlavor == AuthFlavor.PASSWORD) {
                    existing == null ||
                        existing.key() != imported.key() ||
                        existing.authFlavor != AuthFlavor.PASSWORD
                } else {
                    existing != null &&
                        (existing.key() != imported.key() ||
                            existing.authFlavor != imported.authFlavor)
                }
            val target =
                if (needsFreshId) imported.copy(id = freshId(usedHostIds, newId)) else imported
            hostMap[imported.id] = HostRemap(imported, target)
            target
        }
    val validatedPlannedHosts = validatePlannedHosts(plannedHosts)
    val remappedTiles = backupWorkspace.tiles.map { it.remapHost(hostMap) }
    val remappedColors =
        backupWorkspace.sessionColors
            .map { color -> color.copy(hostId = hostMap[color.hostId]?.target?.id ?: color.hostId) }
            .distinctBy { it.hostId to it.session }
    val workspace =
        CollectionCodec.validate(
            backupWorkspace.copy(
                tiles = remappedTiles,
                autoResume = true,
                sessionColors = remappedColors,
            ),
        )
    val preferences =
        PreferencesCodec.validate(backupPreferences.copy(autoSendCrashReports = false))
    return ConfigImportPlan(
        hosts = validatedPlannedHosts,
        workspace = workspace,
        preferences = preferences,
        outcome =
            ConfigImportOutcome(
                mode = ConfigImportMode.REPLACE,
                importedHostCount = validatedPlannedHosts.size,
                skippedHostCount = 0,
                importedTileCount = workspace.tiles.size,
                skippedTileCount = 0,
            ),
    )
}

private fun planMerge(
    currentHosts: HostCatalog,
    currentWorkspace: SavedCollection,
    currentPreferences: SavedPreferences,
    backupHosts: HostCatalog,
    backupWorkspace: SavedCollection,
    backupPreferences: SavedPreferences,
    newId: () -> String,
): ConfigImportPlan {
    val currentByKey = currentHosts.hosts.associateBy { it.key() }
    val currentIds = currentHosts.hosts.mapTo(HashSet()) { it.id }
    val usedHostIds = buildSet {
        currentHosts.hosts.forEach { add(it.id) }
        currentWorkspace.tiles.forEach { add(it.hostId) }
        currentWorkspace.sessionColors.forEach { add(it.hostId) }
        backupHosts.hosts.forEach { add(it.id) }
        backupWorkspace.tiles.forEach { add(it.hostId) }
        backupWorkspace.sessionColors.forEach { add(it.hostId) }
    }
        .toMutableSet()
    val hostMap = HashMap<String, HostRemap>(backupHosts.hosts.size)
    val addedHosts = ArrayList<SavedHost>()
    var skippedHostCount = 0

    for (imported in backupHosts.hosts) {
        val existingByKey = currentByKey[imported.key()]
        if (existingByKey != null) {
            hostMap[imported.id] = HostRemap(imported, existingByKey)
            skippedHostCount++
        } else {
            val needsFreshId =
                imported.authFlavor == AuthFlavor.PASSWORD || imported.id in currentIds
            val target =
                if (needsFreshId) imported.copy(id = freshId(usedHostIds, newId)) else imported
            hostMap[imported.id] = HostRemap(imported, target)
            addedHosts.add(target)
        }
    }

    val mergedHosts = validatePlannedHosts(currentHosts.hosts + addedHosts)

    val existingOwners = currentWorkspace.tiles.mapTo(HashSet()) { it.windowOwnerKey() }
    val usedTileIds = currentWorkspace.tiles.mapTo(HashSet()) { it.id }
    val tileIdMap = HashMap<String, String>()
    val placedBackup =
        if (currentWorkspace.tiles.isNotEmpty()) backupWorkspace.withTileBounds()
        else backupWorkspace
    val keptImportedTiles = ArrayList<SavedTile>()
    var skippedTileCount = 0

    for (rawTile in placedBackup.tiles) {
        val remapped = rawTile.remapHost(hostMap)
        val ownerKey = remapped.windowOwnerKey()
        if (!existingOwners.add(ownerKey)) {
            skippedTileCount++
            continue
        }
        val finalTileId =
            if (remapped.id in usedTileIds) freshId(usedTileIds, newId)
            else remapped.id.also { usedTileIds.add(it) }
        tileIdMap[remapped.id] = finalTileId
        keptImportedTiles.add(
            if (finalTileId == remapped.id) remapped else remapped.copy(id = finalTileId),
        )
    }

    val mergedSessionColors =
        (currentWorkspace.sessionColors +
                backupWorkspace.sessionColors.map { color ->
                    color.copy(hostId = hostMap[color.hostId]?.target?.id ?: color.hostId)
                })
            .distinctBy { it.hostId to it.session }
            .take(MAX_SESSION_COLORS)

    val mergedWorkspace =
        if (currentWorkspace.tiles.isEmpty()) {
            val focused = backupWorkspace.focusedTileId?.let { tileIdMap[it] }
            val fullscreen = backupWorkspace.fullscreenTileId?.let { tileIdMap[it] }
            currentWorkspace.copy(
                tiles = keptImportedTiles,
                viewport = backupWorkspace.viewport,
                focusedTileId = focused,
                autoResume = true,
                fullscreenTileId = fullscreen,
                sessionColors = mergedSessionColors,
            )
        } else if (keptImportedTiles.isEmpty()) {
            currentWorkspace.copy(
                autoResume = true,
                sessionColors = mergedSessionColors,
            )
        } else {
            val placedCurrent = currentWorkspace.withTileBounds()
            val maxRight = placedCurrent.tiles.maxOf { it.bounds!!.right }
            val minX = keptImportedTiles.minOf { it.bounds!!.x }
            val shiftX = (maxRight + MERGED_TILE_GAP) - minX
            val shiftedTiles = keptImportedTiles.map { tile ->
                val rect = tile.bounds!!
                tile.copy(
                    bounds =
                        rect.copy(
                            x = (rect.x + shiftX).coerceIn(-MAX_COORDINATE, MAX_COORDINATE),
                        ),
                )
            }
            placedCurrent.copy(
                tiles = placedCurrent.tiles + shiftedTiles,
                autoResume = true,
                sessionColors = mergedSessionColors,
            )
        }

    val validatedWorkspace = CollectionCodec.validate(mergedWorkspace)
    val mergedPreferences =
        PreferencesCodec.validate(mergePreferences(currentPreferences, backupPreferences))

    return ConfigImportPlan(
        hosts = mergedHosts,
        workspace = validatedWorkspace,
        preferences = mergedPreferences,
        outcome =
            ConfigImportOutcome(
                mode = ConfigImportMode.MERGE,
                importedHostCount = addedHosts.size,
                skippedHostCount = skippedHostCount,
                importedTileCount = keptImportedTiles.size,
                skippedTileCount = skippedTileCount,
            ),
    )
}

private fun SavedTile.remapHost(hostMap: Map<String, HostRemap>): SavedTile {
    val mapping = hostMap[hostId] ?: return this
    if (mapping.imported.hasSameConnectionSettings(mapping.target)) return this
    val nextFingerprint =
        if (matchesHost(mapping.imported)) mapping.target.connectionFingerprint()
        else hostFingerprint
    return copy(hostId = mapping.target.id, hostFingerprint = nextFingerprint)
}

/**
 * Merges preferences while keeping the local `autoSendCrashReports` opt-in intact. When local
 * preferences are still all defaults, adopts the imported preferences. Otherwise keeps local
 * scalar/struct settings and merges non-conflicting keyboard shortcuts and extra-key macros.
 */
private fun mergePreferences(
    current: SavedPreferences,
    imported: SavedPreferences,
): SavedPreferences {
    if (current.copy(autoSendCrashReports = false) == SavedPreferences()) {
        return imported.copy(autoSendCrashReports = current.autoSendCrashReports)
    }
    val mergedBindings = mergeKeyBindings(current.keyBindings, imported.keyBindings)
    val (mergedExtraKeys, mergedMacros) = mergeExtraKeysAndMacros(current, imported)
    return current.copy(
        extraKeys = mergedExtraKeys,
        extraKeyMacros = mergedMacros,
        keyBindings = mergedBindings,
    )
}

private fun mergeKeyBindings(
    current: List<SavedKeyBinding>,
    imported: List<SavedKeyBinding>,
): List<SavedKeyBinding> {
    val usedChords = current.mapTo(HashSet()) { it.key to it.modifiers }
    val usedActions = current.mapTo(HashSet()) { it.action }
    val result = current.toMutableList()
    for (binding in imported) {
        val chord = binding.key to binding.modifiers
        if (chord !in usedChords && binding.action !in usedActions) {
            usedChords.add(chord)
            usedActions.add(binding.action)
            result.add(binding)
        }
    }
    return result
}

private fun mergeExtraKeysAndMacros(
    current: SavedPreferences,
    imported: SavedPreferences,
): Pair<List<String>?, List<com.tntmux.core.input.SavedMacro>> {
    if (current.extraKeys == null) {
        return if (imported.extraKeys != null || imported.extraKeyMacros.isNotEmpty()) {
            imported.extraKeys to imported.extraKeyMacros
        } else {
            null to emptyList()
        }
    }
    val keys = current.extraKeys.toMutableList()
    val macros = current.extraKeyMacros.toMutableList()
    val existingPairs = macros.mapTo(HashSet()) { it.label to it.text }
    val usedIds = (keys + macros.map { it.id }).toMutableSet()
    val maxExisting =
        macros.mapNotNull { it.id.removePrefix("macro_").toIntOrNull() }.maxOrNull() ?: 0
    var nextMacroNumber = if (maxExisting >= MAX_MACRO_NUMBER) 1 else maxExisting + 1

    for (macro in imported.extraKeyMacros) {
        val pair = macro.label to macro.text
        if (pair in existingPairs) continue
        if (keys.size >= MAX_EXTRA_KEYS || macros.size >= MAX_EXTRA_KEYS) break
        val id =
            if (macro.id !in usedIds) {
                macro.id
            } else {
                var candidate = "macro_$nextMacroNumber"
                while (candidate in usedIds) {
                    nextMacroNumber =
                        if (nextMacroNumber >= MAX_MACRO_NUMBER) 1 else nextMacroNumber + 1
                    candidate = "macro_$nextMacroNumber"
                }
                nextMacroNumber =
                    if (nextMacroNumber >= MAX_MACRO_NUMBER) 1 else nextMacroNumber + 1
                candidate
            }
        usedIds.add(id)
        existingPairs.add(pair)
        macros.add(macro.copy(id = id))
        keys.add(id)
    }
    return keys to macros
}

private fun validatePlannedHosts(hosts: List<SavedHost>): List<SavedHost> =
    try {
        ConfigBackupCodec.validateHostCatalog(HostCatalog(hosts = hosts)).hosts
    } catch (error: IllegalArgumentException) {
        throw ConfigBackupException(
            ConfigBackupError.INVALID_HOSTS,
            "Planned host catalog is invalid",
            error,
        )
    }

private fun freshId(usedIds: MutableSet<String>, newId: () -> String): String {
    val candidate = newId()
    if (usedIds.add(candidate)) return candidate
    val base = candidate.take(MAX_FALLBACK_ID_BASE)
    var suffix = 1
    while (true) {
        val fallback = "$base-$suffix"
        if (usedIds.add(fallback)) return fallback
        suffix++
    }
}
