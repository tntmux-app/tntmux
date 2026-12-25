package com.tntmux.feature.desktop

import android.content.Context
import com.tntmux.core.connections.CreatedWindow
import com.tntmux.core.connections.SessionService
import com.tntmux.core.connections.SessionSummary
import com.tntmux.core.connections.TmuxTargetService
import com.tntmux.core.model.SavedHost
import com.tntmux.core.model.SavedTile
import com.tntmux.core.testing.NoWorkspaceEnergy
import com.tntmux.core.workspace.NavigationRequest
import com.tntmux.core.workspace.TileReconnector
import com.tntmux.core.workspace.WorkspaceCommands
import kotlinx.coroutines.MainScope

/**
 * A desktop over [owner] that counts no energy. Unless a test passes its own [picker] or
 * [reconnector], they list no sessions and create no tmux targets ([NoTargets]).
 */
internal fun testDesktopView(
    context: Context,
    owner: WorkspaceCommands,
    picker: TilePicker = TilePicker(context.resources, owner, NoTargets, MainScope()),
    reconnector: TileReconnector =
        TileReconnector(owner, SessionService { emptyList() }, NoTargets, MainScope()),
    panels: DesktopPanels = desktopTestPanels,
) = DesktopView(context, owner, picker, reconnector, panels, NoWorkspaceEnergy, TileRates())

internal fun testDesktopPopups(chooseTarget: (String) -> Unit = {}) =
    DesktopPopups(
        newWindow = {},
        commands = {},
        chooseTarget = chooseTarget,
        openLink = {},
        copyLink = {},
        runAction = {},
    )

internal val noopDrawerHost =
    object : DesktopDrawerHost {
        override fun toggleKeyboard() = Unit

        override fun navigate(request: NavigationRequest) = Unit

        override fun locate(tileId: String) = Unit

        override val resizePanes: () -> Unit = {}
        override val rearrangePanes: () -> Unit = {}
        override val endPaneEdit: () -> Unit = {}
    }

internal val noopDesktopRoutes =
    object : DesktopRoutes {
        override fun connections() = Unit

        override fun settings() = Unit

        override fun chooseSession(tile: SavedTile) = Unit

        override fun hostSettings(hostId: String) = Unit
    }

internal val noopSelectionHost =
    object : DesktopSelectionHost {
        override fun copy() = Unit

        override fun paste() = Unit

        override fun selectAll() = Unit

        override fun selectAllVisible() = Unit

        override fun share() = Unit

        override fun cycleMode() = Unit
    }

internal val noopPaneEdits = DesktopPaneEdits({}, { _, _ -> }, { _, _ -> }, { _, _ -> }, {})

/** Refuses each new tmux session or window, for tests that create none. */
internal object NoTargets : TmuxTargetService {
    override suspend fun newSession(host: SavedHost, name: String): CreatedWindow =
        error("This test creates no tmux session")

    override suspend fun newWindow(
        host: SavedHost,
        session: SessionSummary,
        name: String,
    ): CreatedWindow = error("This test creates no tmux window")
}
