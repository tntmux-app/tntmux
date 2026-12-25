package com.tntmux.core.workspace

import kotlinx.coroutines.CompletableDeferred

/**
 * The collection's durable Exit write, which both coordinators share. [CollectionCoordinator.exit]
 * starts it, and [WorkspaceCoordinator.disconnectAll] waits for it before it reports idle, since
 * the service stops once the workspace is idle. A drain under way when Exit starts waits for it
 * too.
 */
class ExitBarrier {
    /** The write under way, or the last one, until Exit completes. */
    internal var write: CompletableDeferred<Unit>? = null

    /** Returns once the write, if any, lands, and throws if it fails. */
    internal suspend fun await() {
        write?.await()
    }
}
