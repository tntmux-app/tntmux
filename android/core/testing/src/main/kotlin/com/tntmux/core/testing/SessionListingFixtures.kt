package com.tntmux.core.testing

import com.tntmux.core.connections.SessionSummary
import com.tntmux.core.model.SavedHost
import com.tntmux.ffi.ClientSize
import com.tntmux.ffi.CreatedTarget
import com.tntmux.ffi.HostConfig
import com.tntmux.ffi.NoHandle
import com.tntmux.ffi.SessionIdentity
import com.tntmux.ffi.SessionInfo
import com.tntmux.ffi.SessionWindows
import com.tntmux.ffi.TntmuxCore
import com.tntmux.ffi.WindowInfo

abstract class SessionListingFixtures {
    protected fun savedHost(
        id: String = "host",
        address: String = "devbox",
    ): SavedHost =
        SavedHost(
            id = id,
            displayName = "Agent VM",
            address = address,
            port = 2222,
            user = "tntmux",
        )

    protected fun info(
        id: ULong,
        name: String,
        windows: UInt = 1u,
        attached: UInt = 0u,
        created: ULong = 0u,
    ): SessionInfo =
        SessionInfo(
            id,
            name,
            windows,
            attached,
            created,
            com.tntmux.ffi.SessionIdentity(123u, 1u, created),
        )

    protected fun summary(
        id: ULong,
        name: String,
    ): SessionSummary = SessionSummary(id, name, 1u, 0u, "1970-01-01T00:00:00Z")

    protected fun assertTrue(
        condition: Boolean,
        message: String,
    ) {
        if (!condition) throw AssertionError(message)
    }

    protected fun assertFalse(
        condition: Boolean,
        message: String,
    ) = assertTrue(!condition, message)

    protected fun assertEquals(
        expected: Any?,
        actual: Any?,
        message: String,
    ) {
        if (expected != actual)
            throw AssertionError("$message: expected <$expected>, got <$actual>")
    }

    protected suspend inline fun <reified T : Throwable> expectSuspendThrows(
        crossinline block: suspend () -> Unit,
    ): T =
        try {
            block()
            throw AssertionError("expected ${T::class.java.simpleName}")
        } catch (error: Throwable) {
            if (error is T) error else throw error
        }
}

class ListingFakeCore : TntmuxCore(NoHandle) {
    var failure: Exception? = null
    var callThread: String? = null
    var lastHost: HostConfig? = null
    var lastSocket: String? = null
    val creations = mutableListOf<List<Any?>>()

    override fun listSessionWindows(
        host: HostConfig,
        socketName: String,
    ): List<SessionWindows> {
        callThread = Thread.currentThread().name
        lastHost = host
        lastSocket = socketName
        failure?.let { throw it }
        return listOf(
            SessionWindows(
                SessionInfo(1u, "alpha", 1u, 0u, 0u, SessionIdentity(123u, 1u, 0u)),
                listOf(WindowInfo(5u, 0u, "shell", true)),
            ),
        )
    }

    override fun newSession(host: HostConfig, socketName: String, name: String): CreatedTarget {
        lastHost = host
        creations += listOf("session", socketName, name)
        failure?.let { throw it }
        return CreatedTarget(7u, SessionIdentity(123u, 1u, 99u), 11u, 0u)
    }

    override fun newWindow(
        host: HostConfig,
        socketName: String,
        sessionId: ULong,
        expected: SessionIdentity,
        name: String?,
    ): CreatedTarget {
        lastHost = host
        creations += listOf("window", socketName, sessionId, expected, name)
        failure?.let { throw it }
        return CreatedTarget(sessionId, expected, 12u, 3u)
    }

    override fun listClientSizes(
        host: HostConfig,
        socketName: String,
        expected: SessionIdentity,
    ): List<ClientSize> {
        creations += listOf("clients", socketName, expected)
        failure?.let { throw it }
        return listOf(
            ClientSize("/dev/pts/1", 120u, 40u, 5u),
            ClientSize("bad\u0007", 9_999u, 1u, 4u),
        )
    }
}
