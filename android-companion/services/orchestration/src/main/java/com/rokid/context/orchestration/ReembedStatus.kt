package com.rokid.context.orchestration

import android.content.Context
import com.rokid.context.memory.MemoryGraph
import com.rokid.context.memory.ReembedProgress
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map

/**
 * D7c: the ONE shared progress of the text re-embedding for every screen that shows "search is off" (Local models, Settings > Retrieval, photo search). The counts are polled every 5 s (two cheap DB counts,
 * one snapshot) only while at least one screen collects; with no collector the poll stops (5 s grace). The scope is the process's, so a screen that goes away never kills the shared flow for the next one.
 */
object ReembedStatus {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    fun progress(app: Context): StateFlow<ReembedProgress?> = MemoryGraph.get(app).spaces.reembedProgress(scope)

    /** [ReembedProgress.line] of [progress]; null when no re-embedding runs. */
    fun lines(app: Context): Flow<String?> = flow { emitAll(progress(app).map { it?.line() }.distinctUntilChanged()) } // the graph is touched at the first collection, never when the deps are built on Main
}
