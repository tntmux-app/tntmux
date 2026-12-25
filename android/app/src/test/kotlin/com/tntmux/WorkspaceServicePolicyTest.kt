package com.tntmux

import com.tntmux.core.workspace.WorkspacePhase
import org.junit.Assert.assertEquals
import org.junit.Test

class WorkspaceServicePolicyTest {
    @Test
    fun restorationCountsOnlyStartingAndRunningWorkspaces() {
        assertEquals(
            listOf(false, true, true, false, false),
            WorkspacePhase.entries.map(::restoredPhase),
        )
    }

    @Test
    fun labelsTheStartCauseFromTheIntentAndProcessState() {
        assertEquals(
            "sticky-restart",
            serviceStartCause(null, nullIntent = true, priorProcess = false),
        )
        assertEquals(
            "stale-start",
            serviceStartCause(WorkspaceService.ACTION_START, false, priorProcess = true),
        )
        assertEquals("exit-action", serviceStartCause(WorkspaceService.ACTION_EXIT, false, false))
        assertEquals("start", serviceStartCause(WorkspaceService.ACTION_START, false, false))
        assertEquals("other", serviceStartCause("x", false, false))
    }
}
