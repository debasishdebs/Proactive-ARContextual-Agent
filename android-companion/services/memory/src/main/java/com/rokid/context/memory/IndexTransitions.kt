package com.rokid.context.memory

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * The ONE process-wide maintenance lock (D7c): every run of the index maintenance (EmbeddingWorker, NightIndexWorker) and the one-time text engine respec take it, so the respec never interleaves with a
 * text fill or a space swap. Not re-entrant: callers never nest. A Mutex lives and dies with the process, so no timeout or lease is needed.
 */
object IndexTransitions {
    private val mutex = Mutex()

    suspend fun <T> withLock(block: suspend () -> T): T = mutex.withLock { block() }

    /** Test seam: is a transition running right now. */
    fun isLocked(): Boolean = mutex.isLocked
}
