package com.tntmux.feature.desktop

import com.tntmux.core.workspace.TmuxManage
import com.tntmux.core.workspace.TmuxManageKind
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37])
class TmuxKillConfirmationTest {
    private val resources = RuntimeEnvironment.getApplication().resources

    @Test
    fun aKillNamesItsTargetAndExplainsWhichTilesClose() {
        val window = TmuxManage("a", TmuxManageKind.KILL_WINDOW, "logs", 92u, 7u)
        assertEquals(
            "Kill window “logs”?" to "Its programs end and its tile closes. This can't be undone.",
            resources.tmuxKillWording(window, 2),
        )
        assertEquals(
            "Kill this window?",
            resources
                .tmuxKillWording(TmuxManage("a", TmuxManageKind.KILL_WINDOW, "", 2u, 7u), 1)
                .first,
        )
        assertEquals(
            "Kill session “main”?" to
                "Every window and program in it ends, and its 2 tiles close. This can't be undone.",
            resources.tmuxKillWording(
                TmuxManage("a", TmuxManageKind.KILL_SESSION, "main", 2u, 7u),
                2,
            ),
        )
        val unnamed = TmuxManage("a", TmuxManageKind.KILL_SESSION, "", 2u, 7u)
        assertEquals(
            "Kill this session?" to
                "Every window and program in it ends, and its tile closes. This can't be undone.",
            resources.tmuxKillWording(unnamed, 1),
        )
        assertEquals(
            "Kill this pane?",
            resources
                .tmuxKillWording(TmuxManage("a", TmuxManageKind.KILL_PANE, "editor", 2u, 7u), 2)
                .first,
        )
        assertEquals(
            listOf(
                "Rename window…",
                "Rename session…",
                "Kill pane…",
                "Kill window…",
                "Kill session…",
            ),
            TmuxManageKind.entries.map { resources.getString(it.labelId) },
        )
    }
}
