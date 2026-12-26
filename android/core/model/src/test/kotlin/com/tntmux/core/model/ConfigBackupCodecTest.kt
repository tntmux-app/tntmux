package com.tntmux.core.model

import com.tntmux.core.input.SHORTCUT_CTRL
import com.tntmux.core.input.SavedKeyBinding
import com.tntmux.core.input.SavedMacro
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class ConfigBackupCodecTest {
    private val identity = SessionTargetIdentity(1234u, 5678u, 90u)

    private val tailscaleHost =
        SavedHost(
            id = "host-ts",
            displayName = "Tailscale Box",
            address = "ts.example.net",
            port = 22,
            user = "alice",
            authFlavor = AuthFlavor.TAILSCALE_SSH,
            favorite = true,
            barColor = "#5D86CF",
        )

    private val passwordHost =
        SavedHost(
            id = "host-pw",
            displayName = "Password Box",
            address = "pw.example.net",
            port = 2222,
            user = "bob",
            authFlavor = AuthFlavor.PASSWORD,
            passwordSaved = true,
        )

    private val sshKeyHost =
        SavedHost(
            id = "host-key",
            displayName = "Key Box",
            address = "key.example.net",
            port = 22,
            user = "carol",
            authFlavor = AuthFlavor.SSH_KEY,
            keyId = "vault-key-1",
            barColor = "#1E9E8A",
        )

    private fun tileFor(host: SavedHost, id: String, sessionId: ULong, windowId: ULong) =
        SavedTile(
            id = id,
            hostId = host.id,
            hostFingerprint = host.connectionFingerprint(),
            sessionId = sessionId,
            identity = identity,
            windowId = windowId,
            paneId = 1u,
            grid = TerminalGrid(100, 32),
            bounds = TileRect(10f, 20f, 640f, 480f),
            textSize = TileTextSize(14f, TerminalGrid(100, 32)),
            sessionName = "work",
            windowName = "editor",
            label = "Main",
            barColor = "#D68A2E",
        )

    private fun richPreferences() =
        SavedPreferences(
            scaleTilesOnResize = true,
            limitOutputFrameRate = true,
            terminalTextForAllAccessibility = true,
            extraKeys = listOf("esc", "tab", "macro_1"),
            extraKeyRows = 1,
            keysWithoutKeyboard = false,
            tileFrameRates = SavedFrameRates(false, 4, 30, 15),
            showFrameRateClasses = true,
            wholePixelRows = true,
            keyBindings = listOf(SavedKeyBinding(42, SHORTCUT_CTRL, "next_tile")),
            keyboardSuggestions = true,
            recognizePrograms = false,
            extraKeyMacros = listOf(SavedMacro("macro_1", "gs", "git status\n")),
            snapTilesOnMove = false,
            windowSizing = SavedWindowSizing(WindowSizingMode.FOCUS_ONLY, 60, 30),
            showExtraKeysEditButton = false,
            autoSendCrashReports = false,
        )

    @Test
    fun roundTripsAllThreeNonSecretStoresAndSummarizesContents() {
        val hosts = HostCatalog(hosts = listOf(sshKeyHost, tailscaleHost, passwordHost))
        val tileA = tileFor(tailscaleHost, "tile-a", 1u, 1u)
        val tileB =
            tileFor(passwordHost, "tile-b", 2u, 2u).copy(bounds = TileRect(700f, 40f, 640f, 480f))
        val workspace =
            SavedCollection(
                tiles = listOf(tileA, tileB),
                viewport = DesktopViewport(12f, 34f, 1.25f),
                focusedTileId = "tile-b",
                autoResume = false,
                fullscreenTileId = "tile-b",
                sessionColors = listOf(SessionBarColor(tailscaleHost.id, "work", "#5D86CF")),
            )
        val preferences = richPreferences()

        val bytes = ConfigBackupCodec.encode(hosts, workspace, preferences)
        val text = bytes.decodeToString()
        assertTrue(text.contains("\n"))
        assertTrue(text.contains("\"format\": \"$CONFIG_BACKUP_FORMAT\""))
        assertTrue(text.contains("\"schema\": $CONFIG_BACKUP_SCHEMA"))
        assertFalse(text.contains("privateKey"))
        assertFalse(text.contains("token"))

        val decoded = ConfigBackupCodec.decode(bytes)
        assertEquals(CONFIG_BACKUP_FORMAT, decoded.format)
        assertEquals(CONFIG_BACKUP_SCHEMA, decoded.schema)
        assertEquals(sortedHosts(hosts.hosts), decoded.hosts.hosts)
        assertEquals(workspace, decoded.workspace)
        assertEquals(preferences, decoded.preferences)

        val summary = decoded.summary()
        assertEquals(3, summary.hostCount)
        assertEquals(2, summary.tileCount)
        assertEquals(1, summary.sessionColorCount)
        assertEquals(1, summary.macroCount)
        assertEquals(1, summary.shortcutCount)
        assertTrue(summary.hasCustomExtraKeys)
        assertEquals(1, summary.passwordHostCount)
        assertEquals(1, summary.sshKeyHostCount)

        val defaultSummary = ConfigBackup().summary()
        assertFalse(defaultSummary.hasCustomExtraKeys)
        val oneRowSummary = ConfigBackup(preferences = SavedPreferences(extraKeyRows = 1)).summary()
        assertTrue(oneRowSummary.hasCustomExtraKeys)
    }

    @Test
    fun encodeRejectsInvalidHostsWorkspacePreferencesAndOversizedOutput() {
        val badHostSchema =
            assertThrows(ConfigBackupException::class.java) {
                ConfigBackupCodec.encode(
                    HostCatalog(schema = 99),
                    SavedCollection(),
                    SavedPreferences(),
                )
            }
        assertEquals(ConfigBackupError.INVALID_HOSTS, badHostSchema.reason)

        val badPasswordHost =
            assertThrows(ConfigBackupException::class.java) {
                ConfigBackupCodec.encode(
                    HostCatalog(hosts = listOf(passwordHost.copy(passwordSaved = false))),
                    SavedCollection(),
                    SavedPreferences(),
                )
            }
        assertEquals(ConfigBackupError.INVALID_HOSTS, badPasswordHost.reason)

        val badBarColor =
            assertThrows(ConfigBackupException::class.java) {
                ConfigBackupCodec.encode(
                    HostCatalog(hosts = listOf(tailscaleHost.copy(barColor = "#5d86cf"))),
                    SavedCollection(),
                    SavedPreferences(),
                )
            }
        assertEquals(ConfigBackupError.INVALID_HOSTS, badBarColor.reason)

        val duplicateIds =
            assertThrows(ConfigBackupException::class.java) {
                ConfigBackupCodec.encode(
                    HostCatalog(
                        hosts = listOf(tailscaleHost, sshKeyHost.copy(id = tailscaleHost.id)),
                    ),
                    SavedCollection(),
                    SavedPreferences(),
                )
            }
        assertEquals(ConfigBackupError.INVALID_HOSTS, duplicateIds.reason)

        val duplicateKeys =
            assertThrows(ConfigBackupException::class.java) {
                ConfigBackupCodec.encode(
                    HostCatalog(
                        hosts =
                            listOf(
                                tailscaleHost,
                                tailscaleHost.copy(id = "other-id", displayName = "Duplicate"),
                            ),
                    ),
                    SavedCollection(),
                    SavedPreferences(),
                )
            }
        assertEquals(ConfigBackupError.INVALID_HOSTS, duplicateKeys.reason)

        val reservedDeviceKey =
            assertThrows(ConfigBackupException::class.java) {
                ConfigBackupCodec.encode(
                    HostCatalog(hosts = listOf(sshKeyHost.copy(keyId = RESERVED_DEVICE_KEY_ID))),
                    SavedCollection(),
                    SavedPreferences(),
                )
            }
        assertEquals(ConfigBackupError.INVALID_HOSTS, reservedDeviceKey.reason)

        val tooManyHosts =
            assertThrows(ConfigBackupException::class.java) {
                ConfigBackupCodec.encode(
                    HostCatalog(hosts = List(MAX_HOSTS + 1) { tailscaleHost }),
                    SavedCollection(),
                    SavedPreferences(),
                )
            }
        assertEquals(ConfigBackupError.INVALID_HOSTS, tooManyHosts.reason)

        val badWorkspace =
            assertThrows(ConfigBackupException::class.java) {
                ConfigBackupCodec.encode(
                    HostCatalog(),
                    SavedCollection(focusedTileId = "missing"),
                    SavedPreferences(),
                )
            }
        assertEquals(ConfigBackupError.INVALID_WORKSPACE, badWorkspace.reason)

        val badPrefs =
            assertThrows(ConfigBackupException::class.java) {
                ConfigBackupCodec.encode(
                    HostCatalog(),
                    SavedCollection(),
                    SavedPreferences(extraKeyRows = 5),
                )
            }
        assertEquals(ConfigBackupError.INVALID_PREFERENCES, badPrefs.reason)

        val oversizedCatalog =
            HostCatalog(
                hosts =
                    List(MAX_HOSTS) { index ->
                        SavedHost(
                            id = "host-$index-" + "a".repeat(100),
                            displayName = "Host $index " + "b".repeat(60),
                            address = "h$index." + "c".repeat(60) + ".example.net",
                            port = 22,
                            user = "u".repeat(64),
                            authFlavor = AuthFlavor.SSH_KEY,
                            keyId = "k".repeat(120),
                            barColor = "#5D86CF",
                        )
                    },
            )
        val catalogTooLarge =
            assertThrows(ConfigBackupException::class.java) {
                ConfigBackupCodec.encode(oversizedCatalog, SavedCollection(), SavedPreferences())
            }
        assertEquals(ConfigBackupError.INVALID_HOSTS, catalogTooLarge.reason)

        val hugeWorkspace =
            SavedCollection(
                tiles =
                    List(3200) { index ->
                        tileFor(tailscaleHost, "tile-$index-" + "t".repeat(40), index.toULong(), 1u)
                            .copy(
                                sessionName = "s".repeat(120),
                                windowName = "w".repeat(120),
                                label = "L".repeat(40),
                            )
                    },
            )
        val tooLarge =
            assertThrows(ConfigBackupException::class.java) {
                ConfigBackupCodec.encode(
                    HostCatalog(hosts = listOf(tailscaleHost)),
                    hugeWorkspace,
                    SavedPreferences(),
                )
            }
        assertEquals(ConfigBackupError.TOO_LARGE, tooLarge.reason)
    }

    @Test
    fun decodeRejectsSizeUtf8JsonFormatSchemaAndSectionErrors() {
        val tooLarge =
            assertThrows(ConfigBackupException::class.java) {
                ConfigBackupCodec.decode(ByteArray(MAX_CONFIG_BACKUP_BYTES + 1))
            }
        assertEquals(ConfigBackupError.TOO_LARGE, tooLarge.reason)

        val badUtf8 =
            assertThrows(ConfigBackupException::class.java) {
                ConfigBackupCodec.decode(byteArrayOf(0xc3.toByte(), 0x28.toByte()))
            }
        assertEquals(ConfigBackupError.INVALID_UTF8, badUtf8.reason)

        for (raw in listOf("{broken", "[]", "\"text\"")) {
            val error =
                assertThrows(ConfigBackupException::class.java) {
                    ConfigBackupCodec.decode(raw.encodeToByteArray())
                }
            assertEquals(ConfigBackupError.MALFORMED_JSON, error.reason)
        }

        for (raw in
            listOf(
                """{"schema":1}""",
                """{"format":123,"schema":1}""",
                """{"format":"other","schema":1}""",
            )) {
            val error =
                assertThrows(ConfigBackupException::class.java) {
                    ConfigBackupCodec.decode(raw.encodeToByteArray())
                }
            assertEquals(ConfigBackupError.UNSUPPORTED_FORMAT, error.reason)
        }

        for (raw in
            listOf(
                """{"format":"tntmux-config"}""",
                """{"format":"tntmux-config","schema":"1"}""",
                """{"format":"tntmux-config","schema":2}""",
                """{"format":"tntmux-config","schema":1.5}""",
            )) {
            val error =
                assertThrows(ConfigBackupException::class.java) {
                    ConfigBackupCodec.decode(raw.encodeToByteArray())
                }
            assertEquals(ConfigBackupError.UNSUPPORTED_SCHEMA, error.reason)
        }

        val missingHosts =
            assertThrows(ConfigBackupException::class.java) {
                ConfigBackupCodec.decode(
                    """{"format":"tntmux-config","schema":1,"workspace":{"schema":3},"preferences":{"schema":1}}"""
                        .encodeToByteArray(),
                )
            }
        assertEquals(ConfigBackupError.INVALID_HOSTS, missingHosts.reason)

        val invalidHosts =
            assertThrows(ConfigBackupException::class.java) {
                ConfigBackupCodec.decode(
                    """{"format":"tntmux-config","schema":1,"hosts":{"schema":1,"hosts":[{"id":"h","displayName":"A","address":"a.net","user":"u","barColor":"bad"}]},"workspace":{"schema":3},"preferences":{"schema":1}}"""
                        .encodeToByteArray(),
                )
            }
        assertEquals(ConfigBackupError.INVALID_HOSTS, invalidHosts.reason)

        val reservedKeyHost =
            assertThrows(ConfigBackupException::class.java) {
                ConfigBackupCodec.decode(
                    """{"format":"tntmux-config","schema":1,"hosts":{"schema":1,"hosts":[{"id":"h","displayName":"A","address":"a.net","user":"u","authFlavor":"SSH_KEY","keyId":"device"}]},"workspace":{"schema":3},"preferences":{"schema":1}}"""
                        .encodeToByteArray(),
                )
            }
        assertEquals(ConfigBackupError.INVALID_HOSTS, reservedKeyHost.reason)

        val missingWorkspace =
            assertThrows(ConfigBackupException::class.java) {
                ConfigBackupCodec.decode(
                    """{"format":"tntmux-config","schema":1,"hosts":{"schema":1,"hosts":[]},"preferences":{"schema":1}}"""
                        .encodeToByteArray(),
                )
            }
        assertEquals(ConfigBackupError.INVALID_WORKSPACE, missingWorkspace.reason)

        val invalidWorkspace =
            assertThrows(ConfigBackupException::class.java) {
                ConfigBackupCodec.decode(
                    """{"format":"tntmux-config","schema":1,"hosts":{"schema":1,"hosts":[]},"workspace":{"schema":99},"preferences":{"schema":1}}"""
                        .encodeToByteArray(),
                )
            }
        assertEquals(ConfigBackupError.INVALID_WORKSPACE, invalidWorkspace.reason)

        val missingPrefs =
            assertThrows(ConfigBackupException::class.java) {
                ConfigBackupCodec.decode(
                    """{"format":"tntmux-config","schema":1,"hosts":{"schema":1,"hosts":[]},"workspace":{"schema":3}}"""
                        .encodeToByteArray(),
                )
            }
        assertEquals(ConfigBackupError.INVALID_PREFERENCES, missingPrefs.reason)

        val invalidPrefs =
            assertThrows(ConfigBackupException::class.java) {
                ConfigBackupCodec.decode(
                    """{"format":"tntmux-config","schema":1,"hosts":{"schema":1,"hosts":[]},"workspace":{"schema":3},"preferences":{"schema":99}}"""
                        .encodeToByteArray(),
                )
            }
        assertEquals(ConfigBackupError.INVALID_PREFERENCES, invalidPrefs.reason)
    }

    @Test
    fun decodeAppliesTolerantWorkspaceAndPreferenceCleanupAndMigratesWorkspaceV2() {
        val raw =
            """
            {
              "format": "tntmux-config",
              "schema": 1,
              "hosts": {
                "schema": 1,
                "hosts": [
                  {
                    "id": "host-ts",
                    "displayName": "Tailscale Box",
                    "address": "ts.example.net",
                    "port": 22,
                    "user": "alice",
                    "authFlavor": "TAILSCALE_SSH",
                    "favorite": true,
                    "passwordSaved": false,
                    "barColor": "#5D86CF"
                  }
                ]
              },
              "workspace": {
                "schema": 2,
                "pages": [{"id": "main", "name": "Main"}],
                "pageId": "main",
                "tiles": [
                  {
                    "id": "tile-1",
                    "pageId": "main",
                    "hostId": "host-ts",
                    "hostFingerprint": "${tailscaleHost.connectionFingerprint()}",
                    "sessionId": 1,
                    "identity": {"serverPid": 1234, "serverStarted": 5678, "sessionCreated": 90},
                    "windowId": 1,
                    "label": "  bad padded label  ",
                    "barColor": "5d86cf"
                  }
                ],
                "sessionColors": [
                  {"hostId": "host-ts", "session": "dev", "color": "1e9e8a"},
                  {"hostId": "", "session": "bad", "color": "nope"}
                ]
              },
              "preferences": {
                "schema": 1,
                "extraKeyRows": 9,
                "extraKeys": ["esc", "INVALID KEY!", "esc"],
                "keyBindings": [
                  {"key": 42, "modifiers": 1, "action": "next_tile"},
                  {"key": 43, "modifiers": 1, "action": "future_action"}
                ],
                "extraKeyMacros": [
                  {"id": "macro_1", "label": "ok", "text": "ls"},
                  {"id": "bad", "label": "", "text": ""}
                ],
                "tileFrameRates": {"enabled": true, "leftSlopColumns": 99, "minVisibleAreaPercent": 150, "reducedFps": 0},
                "windowSizing": {"mode": "ADAPTIVE", "minViewportAreaPercent": 1, "offscreenReleaseSeconds": 9999}
              }
            }
            """
                .trimIndent()

        val decoded = ConfigBackupCodec.decode(raw.encodeToByteArray())
        assertEquals(COLLECTION_SCHEMA, decoded.workspace.schema)
        val tile = decoded.workspace.tiles.single()
        assertEquals(null, tile.label)
        assertEquals("#5D86CF", tile.barColor)
        assertEquals(
            listOf(SessionBarColor("host-ts", "dev", "#1E9E8A")),
            decoded.workspace.sessionColors,
        )
        assertEquals(2, decoded.preferences.extraKeyRows)
        assertEquals(listOf("esc"), decoded.preferences.extraKeys)
        assertEquals(
            listOf(SavedKeyBinding(42, SHORTCUT_CTRL, "next_tile")),
            decoded.preferences.keyBindings,
        )
        assertEquals(listOf(SavedMacro("macro_1", "ok", "ls")), decoded.preferences.extraKeyMacros)
        assertEquals(
            SavedFrameRates(true, MAX_SLOP_COLUMNS, 100, 1),
            decoded.preferences.tileFrameRates,
        )
        assertEquals(
            SavedWindowSizing(
                WindowSizingMode.ADAPTIVE,
                MIN_VIEWPORT_AREA_PERCENT,
                MAX_OFFSCREEN_RELEASE_SECONDS,
            ),
            decoded.preferences.windowSizing,
        )
    }

    @Test
    fun decodeRejectsNonObjectHostAndPreferencesTypes() {
        val base =
            Json.parseToJsonElement(
                    ConfigBackupCodec.encode(HostCatalog(), SavedCollection(), SavedPreferences())
                        .decodeToString(),
                )
                .jsonObject
        val badHosts = JsonObject(base + ("hosts" to JsonPrimitive("bad"))).toString()
        assertEquals(
            ConfigBackupError.INVALID_HOSTS,
            assertThrows(ConfigBackupException::class.java) {
                    ConfigBackupCodec.decode(badHosts.encodeToByteArray())
                }
                .reason,
        )
        val badWorkspace = JsonObject(base + ("workspace" to JsonPrimitive(1))).toString()
        assertEquals(
            ConfigBackupError.INVALID_WORKSPACE,
            assertThrows(ConfigBackupException::class.java) {
                    ConfigBackupCodec.decode(badWorkspace.encodeToByteArray())
                }
                .reason,
        )
        val badPrefs = JsonObject(base + ("preferences" to JsonPrimitive(true))).toString()
        assertEquals(
            ConfigBackupError.INVALID_PREFERENCES,
            assertThrows(ConfigBackupException::class.java) {
                    ConfigBackupCodec.decode(badPrefs.encodeToByteArray())
                }
                .reason,
        )
    }
}
