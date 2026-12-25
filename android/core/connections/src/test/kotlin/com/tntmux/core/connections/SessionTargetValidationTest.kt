package com.tntmux.core.connections

import com.tntmux.core.model.MAX_SAVED_NAME
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SessionTargetValidationTest {
    @Test
    fun targetNamesExplainWhatTmuxWouldRejectOrRewrite() {
        val existing = listOf("main")
        assertNull(targetNameProblem("logs: api", session = false, existing))
        assertNull(targetNameProblem("", session = false, existing))
        assertNull(targetNameProblem("work é", session = true, existing))
        assertNull(targetNameProblem("x".repeat(MAX_SAVED_NAME), session = true, existing))
        assertEquals(
            "Remove leading or trailing spaces.",
            targetNameProblem(" a", session = false, existing),
        )
        assertEquals("Enter a session name.", targetNameProblem("", session = true, existing))
        assertEquals(
            "Use at most 160 characters.",
            targetNameProblem("x".repeat(MAX_SAVED_NAME + 1), session = false, existing),
        )
        assertEquals(
            "Use printable characters only.",
            targetNameProblem("a\u0007", session = false, existing),
        )
        assertEquals(
            "Session names cannot contain : or .",
            targetNameProblem("a:b", session = true, existing),
        )
        assertEquals(
            "Session names cannot contain : or .",
            targetNameProblem("a.b", session = true, existing),
        )
        assertEquals(
            "A session with that name already exists.",
            targetNameProblem("main", session = true, existing),
        )
        // tmux would treat a trailing ';' as a command separator and truncate the name.
        assertEquals(
            "Names cannot end with ;",
            targetNameProblem("logs;", session = false, existing),
        )
        assertNull(targetNameProblem("a;b", session = true, existing))
    }
}
