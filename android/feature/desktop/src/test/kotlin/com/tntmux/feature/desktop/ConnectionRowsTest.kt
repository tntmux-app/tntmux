package com.tntmux.feature.desktop

import com.tntmux.core.model.SavedCollection
import com.tntmux.core.model.SavedTile
import com.tntmux.core.model.SessionTargetIdentity
import com.tntmux.core.model.connectionFingerprint
import com.tntmux.core.testing.firstContact
import com.tntmux.core.testing.host
import com.tntmux.core.testing.identity
import com.tntmux.core.workspace.AutoRetry
import com.tntmux.core.workspace.TargetLoss
import com.tntmux.core.workspace.TerminalUiState
import com.tntmux.ffi.CloseReason
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37])
class ConnectionRowsTest {
    private val resources = RuntimeEnvironment.getApplication().resources

    @Test
    fun everyTerminalStateHasReadableStatusWithoutClassNamesOrIds() {
        val live = TerminalUiState.Live("main", 7u, false)
        val cases =
            listOf(
                resources.tileStatus(live, "Saved host is missing.", false) to
                    TileStatus("Needs attention", "Saved host is missing.", StatusTone.ATTENTION),
                resources.tileStatus(null, null, true) to
                    TileStatus("Disconnecting", null, StatusTone.BUSY),
                resources.tileStatus(null, null, false) to
                    TileStatus("Disconnected", null, StatusTone.OFFLINE),
                resources.tileStatus(TerminalUiState.Attaching, null, true) to
                    TileStatus("Connecting…", null, StatusTone.BUSY),
                resources.tileStatus(live, null, false) to
                    TileStatus("Live", null, StatusTone.LIVE),
                resources.tileStatus(TerminalUiState.Reconnecting(live, 0, true), null, false) to
                    TileStatus("Reconnecting…", null, StatusTone.BUSY),
                resources.tileStatus(
                    TerminalUiState.Reconnecting(live, 0, false, "Network lost", AutoRetry(5_000)),
                    null,
                    false,
                ) to TileStatus("Reconnecting…", "Network lost", StatusTone.BUSY),
                // Over a stale screen too, a failure that waits for the user has failed.
                resources.tileStatus(
                    TerminalUiState.Reconnecting(live, 0, false, "Host unreachable"),
                    null,
                    false,
                ) to TileStatus("Failed", "Host unreachable", StatusTone.ATTENTION),
                // A gone target says what went, even over a stale screen.
                resources.tileStatus(
                    TerminalUiState.Reconnecting(
                        live,
                        0,
                        false,
                        "No session",
                        gone = TargetLoss.SESSION,
                    ),
                    null,
                    false,
                ) to TileStatus("Session gone", "No session", StatusTone.ATTENTION),
                resources.tileStatus(
                    TerminalUiState.Failed("No window", gone = TargetLoss.WINDOW),
                    null,
                    false,
                ) to TileStatus("Window gone", "No window", StatusTone.ATTENTION),
                resources.tileStatus(TerminalUiState.TrustPrompt(firstContact()), null, false) to
                    TileStatus("Confirm host key", null, StatusTone.ATTENTION),
                resources.tileStatus(
                    TerminalUiState.HardFail("h", 22u, "a", emptyList(), "p"),
                    null,
                    false,
                ) to TileStatus("Host key changed", null, StatusTone.ATTENTION),
                resources.tileStatus(
                    TerminalUiState.HardFail("h", 22u, "a", emptyList(), "p", revoked = true),
                    null,
                    false,
                ) to TileStatus("Host key revoked", null, StatusTone.ATTENTION),
                resources.tileStatus(TerminalUiState.Closed(CloseReason.DETACHED), null, false) to
                    TileStatus("Detached", null, StatusTone.OFFLINE),
                resources.tileStatus(
                    TerminalUiState.Closed(CloseReason.REMOTE_EXIT),
                    null,
                    false,
                ) to TileStatus("Session ended", null, StatusTone.OFFLINE),
                resources.tileStatus(
                    TerminalUiState.Closed(CloseReason.TRANSPORT_LOST),
                    null,
                    false,
                ) to TileStatus("Connection lost", null, StatusTone.OFFLINE),
                resources.tileStatus(TerminalUiState.Failed("Boom"), null, false) to
                    TileStatus("Failed", "Boom", StatusTone.ATTENTION),
                // One the workspace retries by itself is reconnecting, not failed.
                resources.tileStatus(
                    TerminalUiState.Failed("Boom", AutoRetry(5_000)),
                    null,
                    false,
                ) to TileStatus("Reconnecting…", "Boom", StatusTone.BUSY),
            )
        cases.forEach { (actual, expected) -> assertEquals(expected, actual) }
    }

    // A tile attempting its connection while its host's Tailscale login is held says it waits for
    // the sign-in, and
    // where; a closed tile, a gone target or a failure waiting for the user doesn't, nor a live
    // one.
    @Test
    fun aTileAttemptingWhileItsHostsSignInIsHeldSaysSo() {
        val live = TerminalUiState.Live("main", 7u, false)
        val link = "https://login.tailscale.com/a/held"
        val waiting =
            TileStatus("Tailscale sign-in needed", "login.tailscale.com", StatusTone.ATTENTION)
        listOf(
                TerminalUiState.Attaching,
                TerminalUiState.Failed("Lost", AutoRetry()),
                TerminalUiState.Reconnecting(live, 0, inFlight = true),
                TerminalUiState.Reconnecting(live, 0, false, "Lost", AutoRetry(5_000)),
            )
            .forEach { assertEquals(waiting, resources.tileStatus(it, null, false, link)) }
        val unchanged =
            listOf(
                live,
                TerminalUiState.Closed(CloseReason.REMOTE_EXIT),
                TerminalUiState.Failed("Denied"),
                TerminalUiState.Failed("Gone", AutoRetry(), TargetLoss.SESSION),
                TerminalUiState.Reconnecting(live, 0, false, "Denied"),
                TerminalUiState.Reconnecting(live, 0, true, gone = TargetLoss.WINDOW),
            )
        unchanged.forEach {
            assertEquals(
                resources.tileStatus(it, null, false),
                resources.tileStatus(it, null, false, link),
            )
        }
        // Attention and the disconnected rows still say theirs.
        assertEquals(
            "Needs attention",
            resources
                .tileStatus(TerminalUiState.Attaching, "Saved host is missing.", false, link)
                .label,
        )
        assertEquals("Disconnected", resources.tileStatus(null, null, false, link).label)
    }

    @Test
    fun openTileRowsOrderByFriendlyHostThenLabelIndependentOfStacking() {
        val generation = SessionTargetIdentity(1u, 2u, 3u)
        val alpha =
            host().copy(id = "alpha", displayName = "Alpha box", address = "alpha.tail", user = "")
        val beta = host().copy(id = "beta", address = "beta.tail", user = "me")
        fun tile(
            id: String,
            host: com.tntmux.core.model.SavedHost,
            session: ULong,
            identity: SessionTargetIdentity = generation,
        ) =
            SavedTile(
                id,
                host.id,
                host.connectionFingerprint(),
                session,
                identity,
                session * 10u,
            )
        val saved =
            SavedCollection(
                tiles =
                    listOf(
                        tile("z", beta, 1u),
                        tile("b2", alpha, 2u),
                        tile("a1", alpha, 1u),
                        tile("b1", alpha, 2u),
                        tile("c", alpha, 3u),
                    ),
                focusedTileId = "b2",
            )
        val labels =
            mapOf(
                "z" to "zsh",
                "b2" to "logs",
                "a1" to "Vim",
                "b1" to "build",
                "c" to "x",
            )
        val statuses = labels.mapValues { TileStatus("Live", null, StatusTone.LIVE) }
        val rows = resources.openTileRows(saved, mapOf("alpha" to alpha), labels, statuses)
        assertEquals(listOf("b1", "b2", "a1", "c", "z"), rows.map { it.tile.id })
        assertEquals(
            listOf("Alpha box", "Alpha box", "Alpha box", "Alpha box", "Removed host"),
            rows.map { it.hostTitle },
        )
        assertEquals(
            rows,
            resources.openTileRows(
                saved.copy(tiles = saved.tiles.reversed()),
                mapOf("alpha" to alpha),
                labels,
                statuses,
            ),
        )
        assertEquals(
            "Host",
            resources
                .openTileRows(
                    saved,
                    mapOf("beta" to beta.copy(displayName = "Host")),
                    labels,
                    statuses,
                )
                .first { it.tile.id == "z" }
                .hostTitle,
        )
        assertEquals(
            "beta.tail",
            resources
                .openTileRows(
                    saved,
                    mapOf("beta" to beta.copy(displayName = " ")),
                    labels,
                    statuses,
                )
                .first { it.tile.id == "z" }
                .hostTitle,
        )
        // An unreadable or not-yet-loaded catalog never reports a host as removed.
        assertEquals(
            listOf("Saved host", "Saved host", "Saved host", "Saved host", "Saved host"),
            resources.openTileRows(saved, null, labels, statuses).map { it.hostTitle },
        )
        assertTrue(
            resources.openTileRows(SavedCollection(), emptyMap(), emptyMap(), emptyMap()).isEmpty(),
        )
    }
}
