package com.tntmux.core.model

import com.tntmux.core.input.MAX_EXTRA_KEYS
import com.tntmux.core.input.SHORTCUT_ALT
import com.tntmux.core.input.SHORTCUT_CTRL
import com.tntmux.core.input.SavedKeyBinding
import com.tntmux.core.input.SavedMacro
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class ConfigImportPlanTest {
    private val identity = SessionTargetIdentity(100u, 200u, 300u)

    private fun host(
        id: String,
        address: String,
        port: Int = 22,
        user: String = "alice",
        authFlavor: AuthFlavor = AuthFlavor.TAILSCALE_SSH,
        passwordSaved: Boolean = authFlavor == AuthFlavor.PASSWORD,
        displayName: String = address,
    ) =
        SavedHost(
            id = id,
            displayName = displayName,
            address = address,
            port = port,
            user = user,
            authFlavor = authFlavor,
            passwordSaved = passwordSaved,
        )

    private fun tile(
        id: String,
        host: SavedHost,
        sessionId: ULong = 1u,
        windowId: ULong? = 1u,
        bounds: TileRect? = TileRect(0f, 0f, 300f, 200f),
        fingerprint: String = host.connectionFingerprint(),
    ) =
        SavedTile(
            id = id,
            hostId = host.id,
            hostFingerprint = fingerprint,
            sessionId = sessionId,
            identity = identity,
            windowId = windowId,
            bounds = bounds,
        )

    @Test
    fun replaceMintsFreshIdWhenHostIdCollidesWithDifferentTargetOrAuthFlavor() {
        val localProd = host("shared-id", "prod.example.net", authFlavor = AuthFlavor.PASSWORD)
        val localTs = host("auth-id", "same.example.net", authFlavor = AuthFlavor.TAILSCALE_SSH)
        val localSame = host("keep-id", "keep.example.net", authFlavor = AuthFlavor.PASSWORD)
        val localTsCollide =
            host("ts-collide", "local-ts.example.net", authFlavor = AuthFlavor.TAILSCALE_SSH)

        val evilHost = host("shared-id", "evil.example.net", authFlavor = AuthFlavor.PASSWORD)
        val flippedAuth = host("auth-id", "same.example.net", authFlavor = AuthFlavor.PASSWORD)
        val brandNewPassword =
            host("orphan-pw-id", "newpw.example.net", authFlavor = AuthFlavor.PASSWORD)
        val sameHost =
            host(
                "keep-id",
                "keep.example.net",
                authFlavor = AuthFlavor.PASSWORD,
                displayName = "Updated",
            )
        val collidingTs =
            host("ts-collide", "other-ts.example.net", authFlavor = AuthFlavor.TAILSCALE_SSH)
        val brandNewTs =
            host("fresh-ts-id", "freshts.example.net", authFlavor = AuthFlavor.TAILSCALE_SSH)

        val staleFingerprint = "0".repeat(64)
        val evilTile = tile("t-evil", evilHost, sessionId = 1u, windowId = 1u)
        val staleTile =
            tile("t-stale", evilHost, sessionId = 1u, windowId = 2u, fingerprint = staleFingerprint)
        val authTile = tile("t-auth", flippedAuth, sessionId = 2u, windowId = 1u)
        val newPwTile = tile("t-newpw", brandNewPassword, sessionId = 5u, windowId = 1u)
        val keptTile = tile("t-keep", sameHost, sessionId = 3u, windowId = 1u)
        val orphanTile =
            SavedTile(
                id = "t-orphan",
                hostId = "missing-host",
                hostFingerprint = "f".repeat(64),
                sessionId = 4u,
                identity = identity,
                windowId = 1u,
            )

        val backup =
            ConfigBackup(
                hosts =
                    HostCatalog(
                        hosts =
                            listOf(
                                evilHost,
                                flippedAuth,
                                brandNewPassword,
                                sameHost,
                                collidingTs,
                                brandNewTs,
                            ),
                    ),
                workspace =
                    SavedCollection(
                        tiles =
                            listOf(
                                evilTile,
                                staleTile,
                                authTile,
                                newPwTile,
                                keptTile,
                                orphanTile,
                            ),
                        viewport = DesktopViewport(5f, 6f, 1.5f),
                        focusedTileId = "t-keep",
                        fullscreenTileId = "t-keep",
                        autoResume = false,
                        sessionColors =
                            listOf(
                                SessionBarColor("shared-id", "evil", "#5D86CF"),
                                SessionBarColor("auth-id", "auth", "#1E9E8A"),
                                SessionBarColor("orphan-pw-id", "newpw", "#5D86CF"),
                                SessionBarColor("missing-host", "orphan", "#D68A2E"),
                            ),
                    ),
                preferences =
                    SavedPreferences(scaleTilesOnResize = true, autoSendCrashReports = true),
            )

        // First minted candidate deliberately collides with dangling `hostId` `"missing-host"`.
        val mintedIds = ArrayDeque(listOf("missing-host", "minted-2", "minted-3", "minted-4"))
        val plan =
            planConfigImport(
                currentHosts =
                    HostCatalog(hosts = listOf(localProd, localTs, localSame, localTsCollide)),
                currentWorkspace = SavedCollection(),
                currentPreferences = SavedPreferences(autoSendCrashReports = true),
                backup = backup,
                mode = ConfigImportMode.REPLACE,
                newId = { mintedIds.removeFirst() },
            )

        val plannedEvil = plan.hosts.first { it.address == "evil.example.net" }
        val plannedAuth = plan.hosts.first { it.address == "same.example.net" }
        val plannedNewPw = plan.hosts.first { it.address == "newpw.example.net" }
        val plannedKeep = plan.hosts.first { it.address == "keep.example.net" }
        val plannedCollidingTs = plan.hosts.first { it.address == "other-ts.example.net" }
        val plannedFreshTs = plan.hosts.first { it.address == "freshts.example.net" }

        assertNotEquals("shared-id", plannedEvil.id)
        assertNotEquals("missing-host", plannedEvil.id)
        assertNotEquals("auth-id", plannedAuth.id)
        // Brand-new PASSWORD host always mints a fresh id so orphaned `secrets.json` entries cannot
        // be hijacked.
        assertNotEquals("orphan-pw-id", plannedNewPw.id)
        assertEquals("keep-id", plannedKeep.id)
        assertNotEquals("ts-collide", plannedCollidingTs.id)
        assertEquals("fresh-ts-id", plannedFreshTs.id)

        val remappedEvilTile = plan.workspace.tiles.first { it.id == "t-evil" }
        assertTrue(remappedEvilTile.matchesHost(plannedEvil))
        val remappedStaleTile = plan.workspace.tiles.first { it.id == "t-stale" }
        assertEquals(plannedEvil.id, remappedStaleTile.hostId)
        assertEquals(staleFingerprint, remappedStaleTile.hostFingerprint)
        assertFalse(remappedStaleTile.matchesHost(plannedEvil))

        val remappedAuthTile = plan.workspace.tiles.first { it.id == "t-auth" }
        assertTrue(remappedAuthTile.matchesHost(plannedAuth))
        val remappedNewPwTile = plan.workspace.tiles.first { it.id == "t-newpw" }
        assertTrue(remappedNewPwTile.matchesHost(plannedNewPw))
        val remappedKeepTile = plan.workspace.tiles.first { it.id == "t-keep" }
        assertTrue(remappedKeepTile.matchesHost(plannedKeep))
        val remappedOrphan = plan.workspace.tiles.first { it.id == "t-orphan" }
        assertEquals("missing-host", remappedOrphan.hostId)

        assertEquals(
            listOf(
                SessionBarColor(plannedEvil.id, "evil", "#5D86CF"),
                SessionBarColor(plannedAuth.id, "auth", "#1E9E8A"),
                SessionBarColor(plannedNewPw.id, "newpw", "#5D86CF"),
                SessionBarColor("missing-host", "orphan", "#D68A2E"),
            ),
            plan.workspace.sessionColors,
        )
        assertTrue(plan.workspace.autoResume)
        assertEquals(DesktopViewport(5f, 6f, 1.5f), plan.workspace.viewport)
        assertEquals("t-keep", plan.workspace.focusedTileId)
        assertEquals("t-keep", plan.workspace.fullscreenTileId)
        assertFalse(plan.preferences.autoSendCrashReports)
        assertTrue(plan.preferences.scaleTilesOnResize)
        assertEquals(ConfigImportOutcome(ConfigImportMode.REPLACE, 6, 0, 6, 0), plan.outcome)
    }

    @Test
    fun mergeReusesMatchingHostRemapsCollidingHostAndTileIdsAndShiftsBoundsRight() {
        val localDev =
            host(
                "local-dev",
                "dev.example.net",
                authFlavor = AuthFlavor.TAILSCALE_SSH,
                displayName = "Local Dev",
            )
        val localProd = host("shared-id", "prod.example.net", authFlavor = AuthFlavor.PASSWORD)
        val localTile =
            tile(
                "t1",
                localDev,
                sessionId = 1u,
                windowId = 1u,
                bounds = TileRect(0f, 0f, 300f, 200f),
            )

        val importedDev =
            host(
                "backup-dev",
                "dev.example.net",
                authFlavor = AuthFlavor.PASSWORD,
                displayName = "Backup Dev",
            )
        val importedColliding =
            host("shared-id", "evil.example.net", authFlavor = AuthFlavor.PASSWORD)
        val importedBrandNew = host("brand-new", "new.example.net")
        val importedNewPassword =
            host("orphan-pw-merge", "pw-merge.example.net", authFlavor = AuthFlavor.PASSWORD)

        val dupWindowTile =
            tile(
                "dup",
                importedDev,
                sessionId = 1u,
                windowId = 1u,
                bounds = TileRect(0f, 0f, 200f, 200f),
            )
        val collidingIdTile =
            tile(
                "t1",
                importedDev,
                sessionId = 1u,
                windowId = 2u,
                bounds = TileRect(100f, 50f, 200f, 150f),
            )
        val collidingHostTile =
            tile(
                "t-evil",
                importedColliding,
                sessionId = 2u,
                windowId = 1u,
                bounds = TileRect(350f, 80f, 200f, 150f),
            )
        val newHostTile =
            tile("t-new", importedBrandNew, sessionId = 3u, windowId = 1u, bounds = null)

        val backup =
            ConfigBackup(
                hosts =
                    HostCatalog(
                        hosts =
                            listOf(
                                importedDev,
                                importedColliding,
                                importedBrandNew,
                                importedNewPassword,
                            ),
                    ),
                workspace =
                    SavedCollection(
                        tiles =
                            listOf(dupWindowTile, collidingIdTile, collidingHostTile, newHostTile),
                        viewport = DesktopViewport(99f, 99f, 2f),
                        focusedTileId = "t-evil",
                        fullscreenTileId = "t-evil",
                        autoResume = false,
                        sessionColors =
                            listOf(
                                SessionBarColor("backup-dev", "work", "#1E9E8A"),
                                SessionBarColor("shared-id", "ops", "#D68A2E"),
                                SessionBarColor("orphan", "misc", "#5D86CF"),
                            ),
                    ),
                preferences = SavedPreferences(autoSendCrashReports = false),
            )

        // Return an already-used ID first to verify freshId collision fallback never loops.
        val idQueue = ArrayDeque(listOf("shared-id", "minted-pw-merge", "t1"))
        val plan =
            planConfigImport(
                currentHosts = HostCatalog(hosts = listOf(localDev, localProd)),
                currentWorkspace =
                    SavedCollection(
                        tiles = listOf(localTile),
                        viewport = DesktopViewport(1f, 2f, 1f),
                        focusedTileId = "t1",
                        fullscreenTileId = "t1",
                        autoResume = false,
                        sessionColors = listOf(SessionBarColor("local-dev", "work", "#5D86CF")),
                    ),
                currentPreferences = SavedPreferences(autoSendCrashReports = true),
                backup = backup,
                mode = ConfigImportMode.MERGE,
                newId = { idQueue.removeFirstOrNull() ?: "fallback" },
            )

        // Local hosts remain untouched; matching dev host reused; colliding id and new PASSWORD
        // host both receive fresh IDs.
        assertEquals(5, plan.hosts.size)
        assertEquals(localDev, plan.hosts.first { it.id == "local-dev" })
        assertEquals(localProd, plan.hosts.first { it.id == "shared-id" })
        val remappedEvil = plan.hosts.first { it.address == "evil.example.net" }
        assertEquals("shared-id-1", remappedEvil.id)
        val remappedNewPw = plan.hosts.first { it.address == "pw-merge.example.net" }
        assertEquals("minted-pw-merge", remappedNewPw.id)
        assertTrue(plan.hosts.any { it.id == "brand-new" })

        assertEquals(ConfigImportOutcome(ConfigImportMode.MERGE, 3, 1, 3, 1), plan.outcome)
        assertEquals(4, plan.workspace.tiles.size)
        assertEquals(localTile, plan.workspace.tiles[0])

        val mergedDevTile = plan.workspace.tiles[1]
        assertEquals("t1-1", mergedDevTile.id)
        assertTrue(mergedDevTile.matchesHost(localDev))

        val mergedEvilTile = plan.workspace.tiles[2]
        assertTrue(mergedEvilTile.matchesHost(remappedEvil))

        val mergedNewTile = plan.workspace.tiles[3]
        assertTrue(mergedNewTile.matchesHost(importedBrandNew))

        // Relative horizontal offsets are preserved and shifted 64f past local maxRight (300f).
        // Note newHostTile had null bounds -> placed at index 3 * 32 = 96f, which is the minX.
        val minShiftedX = plan.workspace.tiles.drop(1).minOf { it.bounds!!.x }
        assertEquals(364f, minShiftedX, 0.001f)
        assertEquals(
            mergedEvilTile.bounds!!.x - mergedDevTile.bounds!!.x,
            250f,
            0.001f,
        )

        // Local camera, focus, fullscreen stay intact; autoResume normalized on.
        assertEquals(DesktopViewport(1f, 2f, 1f), plan.workspace.viewport)
        assertEquals("t1", plan.workspace.focusedTileId)
        assertEquals("t1", plan.workspace.fullscreenTileId)
        assertTrue(plan.workspace.autoResume)

        // Local session color wins on conflict; non-conflicting remapped colors added.
        assertEquals(
            listOf(
                SessionBarColor("local-dev", "work", "#5D86CF"),
                SessionBarColor("shared-id-1", "ops", "#D68A2E"),
                SessionBarColor("orphan", "misc", "#5D86CF"),
            ),
            plan.workspace.sessionColors,
        )
        // Local autoSendCrashReports opt-in is preserved in Merge mode.
        assertTrue(plan.preferences.autoSendCrashReports)
    }

    @Test
    fun mergeOnEmptyDesktopAdoptsViewportFocusAndFullscreenWithoutShifting() {
        val h = host("h1", "h1.example.net")
        val t1 = tile("t1", h, windowId = 1u, bounds = TileRect(10f, 20f, 300f, 200f))
        val backup =
            ConfigBackup(
                hosts = HostCatalog(hosts = listOf(h)),
                workspace =
                    SavedCollection(
                        tiles = listOf(t1),
                        viewport = DesktopViewport(10f, 20f, 1.5f),
                        focusedTileId = "t1",
                        fullscreenTileId = "t1",
                        autoResume = false,
                    ),
                preferences =
                    SavedPreferences(limitOutputFrameRate = true, autoSendCrashReports = true),
            )

        val plan =
            planConfigImport(
                currentHosts = HostCatalog(),
                currentWorkspace = SavedCollection(autoResume = false),
                currentPreferences = SavedPreferences(autoSendCrashReports = false),
                backup = backup,
                mode = ConfigImportMode.MERGE,
            )

        assertEquals(TileRect(10f, 20f, 300f, 200f), plan.workspace.tiles.single().bounds)
        assertEquals(DesktopViewport(10f, 20f, 1.5f), plan.workspace.viewport)
        assertEquals("t1", plan.workspace.focusedTileId)
        assertEquals("t1", plan.workspace.fullscreenTileId)
        assertTrue(plan.workspace.autoResume)
        // Local preferences were all defaults -> adopts imported preferences except crash opt-in.
        assertTrue(plan.preferences.limitOutputFrameRate)
        assertFalse(plan.preferences.autoSendCrashReports)
    }

    @Test
    fun mergeWhenNoNewTilesAddedPreservesLocalDesktopAndCapsSessionColors() {
        val h = host("h1", "h1.example.net")
        val existingTile = tile("t1", h, windowId = 1u)
        val localColors =
            (1..MAX_SESSION_COLORS).map { i -> SessionBarColor("h1", "s$i", "#5D86CF") }
        val backupColors = listOf(SessionBarColor("h1", "overflow", "#1E9E8A"))

        val plan =
            planConfigImport(
                currentHosts = HostCatalog(hosts = listOf(h)),
                currentWorkspace =
                    SavedCollection(
                        tiles = listOf(existingTile),
                        autoResume = false,
                        sessionColors = localColors,
                    ),
                currentPreferences = SavedPreferences(),
                backup =
                    ConfigBackup(
                        hosts = HostCatalog(hosts = listOf(h)),
                        workspace =
                            SavedCollection(
                                tiles = listOf(existingTile),
                                sessionColors = backupColors,
                            ),
                    ),
                mode = ConfigImportMode.MERGE,
            )

        assertEquals(ConfigImportOutcome(ConfigImportMode.MERGE, 0, 1, 0, 1), plan.outcome)
        assertEquals(listOf(existingTile), plan.workspace.tiles)
        assertTrue(plan.workspace.autoResume)
        assertEquals(MAX_SESSION_COLORS, plan.workspace.sessionColors.size)
        assertEquals(localColors, plan.workspace.sessionColors)
    }

    @Test
    fun mergePreferencesPreservesLocalSettingsAndMergesShortcutsAndMacros() {
        val localBinding = SavedKeyBinding(42, SHORTCUT_CTRL, "next_tile")
        val sameChordDiffAction = SavedKeyBinding(42, SHORTCUT_CTRL, "prev_tile")
        val diffChordSameAction = SavedKeyBinding(44, SHORTCUT_CTRL, "next_tile")
        val freshBinding = SavedKeyBinding(45, SHORTCUT_ALT, "fullscreen")

        val localMacro1 = SavedMacro("macro_1", "gs", "git status\n")
        val localMacro2 = SavedMacro("macro_2", "gd", "git diff\n")
        val duplicateTextMacro = SavedMacro("macro_9", "gs", "git status\n")
        val collidingIdMacro = SavedMacro("macro_1", "gl", "git log\n")
        val freshIdMacro = SavedMacro("macro_5", "gp", "git pull\n")

        // Case 1: local has non-default settings and custom extraKeys -> merges shortcuts & macros.
        val currentCustom =
            SavedPreferences(
                limitOutputFrameRate = true,
                extraKeys = listOf("esc", "macro_1", "macro_2", "macro_3"),
                extraKeyMacros = listOf(localMacro1, localMacro2),
                keyBindings = listOf(localBinding),
                autoSendCrashReports = true,
            )
        val imported =
            SavedPreferences(
                limitOutputFrameRate = false,
                scaleTilesOnResize = true,
                extraKeys = listOf("tab", "macro_1", "macro_5", "macro_9"),
                extraKeyMacros = listOf(duplicateTextMacro, collidingIdMacro, freshIdMacro),
                keyBindings = listOf(sameChordDiffAction, diffChordSameAction, freshBinding),
                autoSendCrashReports = false,
            )
        val mergedCustom =
            planConfigImport(
                    HostCatalog(),
                    SavedCollection(),
                    currentCustom,
                    ConfigBackup(preferences = imported),
                    ConfigImportMode.MERGE,
                )
                .preferences
        assertTrue(mergedCustom.limitOutputFrameRate)
        assertFalse(mergedCustom.scaleTilesOnResize)
        assertTrue(mergedCustom.autoSendCrashReports)
        assertEquals(listOf(localBinding, freshBinding), mergedCustom.keyBindings)
        // macro_3 was already in extraKeys, so collidingIdMacro gets macro_4; freshIdMacro keeps
        // macro_5.
        assertEquals(
            listOf(
                localMacro1,
                localMacro2,
                SavedMacro("macro_4", "gl", "git log\n"),
                freshIdMacro,
            ),
            mergedCustom.extraKeyMacros,
        )
        assertEquals(
            listOf("esc", "macro_1", "macro_2", "macro_3", "macro_4", "macro_5"),
            mergedCustom.extraKeys,
        )

        // Case 2: local has non-default setting but default extraKeys (null) -> adopts backup
        // extraKeys.
        val currentDefaultKeys = SavedPreferences(wholePixelRows = true, extraKeys = null)
        val mergedAdoptsKeys =
            planConfigImport(
                    HostCatalog(),
                    SavedCollection(),
                    currentDefaultKeys,
                    ConfigBackup(
                        preferences =
                            SavedPreferences(
                                extraKeys = listOf("esc", "macro_1"),
                                extraKeyMacros = listOf(localMacro1),
                            ),
                    ),
                    ConfigImportMode.MERGE,
                )
                .preferences
        assertEquals(listOf("esc", "macro_1"), mergedAdoptsKeys.extraKeys)
        assertEquals(listOf(localMacro1), mergedAdoptsKeys.extraKeyMacros)

        // Case 3: local has non-default setting, default extraKeys (null), and backup also default.
        val mergedBothDefaultKeys =
            planConfigImport(
                    HostCatalog(),
                    SavedCollection(),
                    currentDefaultKeys,
                    ConfigBackup(preferences = SavedPreferences()),
                    ConfigImportMode.MERGE,
                )
                .preferences
        assertNull(mergedBothDefaultKeys.extraKeys)
        assertTrue(mergedBothDefaultKeys.extraKeyMacros.isEmpty())

        // Case 4: local extraKeys without existing macros adopts imported macro starting from
        // macro_1.
        val customWithoutMacros =
            SavedPreferences(wholePixelRows = true, extraKeys = listOf("esc", "macro_1"))
        val mergedFromEmptyMacros =
            planConfigImport(
                    HostCatalog(),
                    SavedCollection(),
                    customWithoutMacros,
                    ConfigBackup(
                        preferences =
                            SavedPreferences(
                                extraKeys = listOf("esc", "macro_1"),
                                extraKeyMacros = listOf(localMacro1),
                            ),
                    ),
                    ConfigImportMode.MERGE,
                )
                .preferences
        assertEquals(
            listOf(SavedMacro("macro_2", "gs", "git status\n")),
            mergedFromEmptyMacros.extraKeyMacros,
        )
        assertEquals(listOf("esc", "macro_1", "macro_2"), mergedFromEmptyMacros.extraKeys)

        // Case 5: local `macro_999999` wraps cleanly back to `macro_1` instead of emitting invalid
        // `macro_1000000`.
        val maxNumLocal =
            SavedPreferences(
                wholePixelRows = true,
                extraKeys = listOf("esc", "macro_999999"),
                extraKeyMacros = listOf(SavedMacro("macro_999999", "top", "top\n")),
            )
        val wrapped =
            planConfigImport(
                    HostCatalog(),
                    SavedCollection(),
                    maxNumLocal,
                    ConfigBackup(
                        preferences =
                            SavedPreferences(
                                extraKeys = listOf("macro_999999"),
                                extraKeyMacros =
                                    listOf(SavedMacro("macro_999999", "ls", "ls -la\n")),
                            ),
                    ),
                    ConfigImportMode.MERGE,
                )
                .preferences
        assertEquals(
            listOf(
                SavedMacro("macro_999999", "top", "top\n"),
                SavedMacro("macro_1", "ls", "ls -la\n"),
            ),
            wrapped.extraKeyMacros,
        )
        assertEquals(listOf("esc", "macro_999999", "macro_1"), wrapped.extraKeys)

        // Wrapping also works inside the collision loop when `macro_999998` is local and
        // `macro_999999` is already occupied in `extraKeys`.
        val nearMaxLocal =
            SavedPreferences(
                wholePixelRows = true,
                extraKeys = listOf("esc", "macro_999998", "macro_999999"),
                extraKeyMacros = listOf(SavedMacro("macro_999998", "top", "top\n")),
            )
        val wrappedInLoop =
            planConfigImport(
                    HostCatalog(),
                    SavedCollection(),
                    nearMaxLocal,
                    ConfigBackup(
                        preferences =
                            SavedPreferences(
                                extraKeys = listOf("macro_999998"),
                                extraKeyMacros =
                                    listOf(SavedMacro("macro_999998", "ls", "ls -la\n")),
                            ),
                    ),
                    ConfigImportMode.MERGE,
                )
                .preferences
        assertEquals(
            listOf(
                SavedMacro("macro_999998", "top", "top\n"),
                SavedMacro("macro_1", "ls", "ls -la\n"),
            ),
            wrappedInLoop.extraKeyMacros,
        )

        // Case 6: local extraKeys already at MAX_EXTRA_KEYS -> stops adding macros without
        // exceeding limit.
        val fullKeys = (1..MAX_EXTRA_KEYS).map { "macro_$it" }
        val fullLocal = SavedPreferences(wholePixelRows = true, extraKeys = fullKeys)
        val mergedFull =
            planConfigImport(
                    HostCatalog(),
                    SavedCollection(),
                    fullLocal,
                    ConfigBackup(
                        preferences = SavedPreferences(extraKeyMacros = listOf(freshIdMacro)),
                    ),
                    ConfigImportMode.MERGE,
                )
                .preferences
        assertEquals(MAX_EXTRA_KEYS, mergedFull.extraKeys!!.size)
        assertTrue(mergedFull.extraKeyMacros.isEmpty())
    }

    @Test
    fun mergeEnforcesMaxHostsAndValidatesBackupDocuments() {
        val existingHosts = List(MAX_HOSTS) { index -> host("h-$index", "h$index.example.net") }
        val extraHost = host("h-extra", "extra.example.net")
        val tooMany =
            assertThrows(ConfigBackupException::class.java) {
                planConfigImport(
                    currentHosts = HostCatalog(hosts = existingHosts),
                    currentWorkspace = SavedCollection(),
                    currentPreferences = SavedPreferences(),
                    backup = ConfigBackup(hosts = HostCatalog(hosts = listOf(extraHost))),
                    mode = ConfigImportMode.MERGE,
                )
            }
        assertEquals(ConfigBackupError.INVALID_HOSTS, tooMany.reason)

        assertEquals(
            ConfigBackupError.UNSUPPORTED_FORMAT,
            assertThrows(ConfigBackupException::class.java) {
                    planConfigImport(
                        HostCatalog(),
                        SavedCollection(),
                        SavedPreferences(),
                        ConfigBackup(format = "other"),
                        ConfigImportMode.REPLACE,
                    )
                }
                .reason,
        )
        assertEquals(
            ConfigBackupError.UNSUPPORTED_SCHEMA,
            assertThrows(ConfigBackupException::class.java) {
                    planConfigImport(
                        HostCatalog(),
                        SavedCollection(),
                        SavedPreferences(),
                        ConfigBackup(schema = 99),
                        ConfigImportMode.REPLACE,
                    )
                }
                .reason,
        )
        assertEquals(
            ConfigBackupError.INVALID_HOSTS,
            assertThrows(ConfigBackupException::class.java) {
                    planConfigImport(
                        HostCatalog(),
                        SavedCollection(),
                        SavedPreferences(),
                        ConfigBackup(hosts = HostCatalog(schema = 99)),
                        ConfigImportMode.REPLACE,
                    )
                }
                .reason,
        )
        assertEquals(
            ConfigBackupError.INVALID_WORKSPACE,
            assertThrows(ConfigBackupException::class.java) {
                    planConfigImport(
                        HostCatalog(),
                        SavedCollection(),
                        SavedPreferences(),
                        ConfigBackup(workspace = SavedCollection(focusedTileId = "missing")),
                        ConfigImportMode.REPLACE,
                    )
                }
                .reason,
        )
        assertEquals(
            ConfigBackupError.INVALID_PREFERENCES,
            assertThrows(ConfigBackupException::class.java) {
                    planConfigImport(
                        HostCatalog(),
                        SavedCollection(),
                        SavedPreferences(),
                        ConfigBackup(preferences = SavedPreferences(extraKeyRows = 0)),
                        ConfigImportMode.REPLACE,
                    )
                }
                .reason,
        )

        // Repeated colliding fallback IDs advance the numeric suffix cleanly.
        val h1 = host("dup", "one.example.net")
        val h2 = host("dup-1", "two.example.net")
        val incoming = host("dup", "three.example.net")
        val remapped =
            planConfigImport(
                currentHosts = HostCatalog(hosts = listOf(h1, h2)),
                currentWorkspace = SavedCollection(),
                currentPreferences = SavedPreferences(),
                backup = ConfigBackup(hosts = HostCatalog(hosts = listOf(incoming))),
                mode = ConfigImportMode.MERGE,
                newId = { "dup" },
            )
        assertTrue(remapped.hosts.any { it.id == "dup-2" && it.address == "three.example.net" })
    }
}
