package com.rokid.context.orchestration

import android.content.Context
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.rokid.context.ai.SafeLog
import com.rokid.context.ai.embed.LocalModelPower
import com.rokid.context.ai.embed.siglip.PhotoSearch
import com.rokid.context.core.log.PcLog
import com.rokid.context.data.runtime.AppConfigStore
import com.rokid.context.memory.MemoryGraph
import com.rokid.context.work.budget.BackgroundWork
import com.rokid.context.work.frames.KeyframeGraph
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.concurrent.TimeUnit
import kotlin.coroutines.cancellation.CancellationException

/**
 * Builds the SigLIP 2 photo index in the background ([PhotoSpaceIndexer]): the photos taken since the last run first, then the old library, one quota per run. Does nothing unless SigLIP 2 is the active photo-search
 * model (its three files verify and it is not switched to Nomic), while the phone is paused, or during a Delete all. Gated per batch like the other backfills (charging or battery, thermal, power save); a closed
 * gate re-checks after [RECHECK_MS]. Woken by every index wake ([EmbeddingWorker.enqueue]: app start, new memories), by a finished model download and by the switch on the Local models page.
 */
class PhotoSpaceWorker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {
    override suspend fun doWork(): Result {
        val entryGeneration = MemoryWipe.generation.get()
        if (MemoryWipe.inProgress() || !AppConfigStore.isPipelineEnabled(applicationContext)) return Result.success()
        val search = PhotoSearch.get(applicationContext)
        withContext(Dispatchers.IO) { runCatching { search.model.verifyNow() } } // hashes a file only when its stamp is missing or stale
        val siglip = search.active() ?: return Result.success()
        val keyframes = KeyframeGraph.get(applicationContext)
        val gate = BulkGate({ LocalModelPower.read(applicationContext) }, { keyframes.power.mayRunBackground(BackgroundWork.BACKFILL) })
        val indexer = PhotoSpaceIndexer(
            MemoryGraph.get(applicationContext).spaces, siglip.spaceId, siglip.dim, siglip::embedImages, keyframes::photoReads,
            bulkAllowed = gate::allowed,
            stopped = { MemoryWipe.inProgress() || MemoryWipe.generation.get() > entryGeneration || !AppConfigStore.isPipelineEnabled(applicationContext) },
            readAttempts = PrefsReadAttempts(applicationContext),
        )
        return try {
            when (indexer.run()) {
                PhotoSpaceIndexer.Outcome.DONE -> Result.success()
                PhotoSpaceIndexer.Outcome.MORE -> { enqueue(applicationContext, delayMs = 0L, successor = true); Result.success() }
                PhotoSpaceIndexer.Outcome.PAUSED -> {
                    if (!MemoryWipe.inProgress() && AppConfigStore.isPipelineEnabled(applicationContext)) PcLog.i(TAG, "photo index waits for power")
                    if (AppConfigStore.isPipelineEnabled(applicationContext)) enqueue(applicationContext, RECHECK_MS, successor = true)
                    Result.success()
                }
            }
        } catch (c: CancellationException) { throw c } catch (e: Exception) {
            PcLog.w(TAG, "photo index run failed: ${SafeLog.describe(e)}")
            if (runAttemptCount + 1 < MAX_RUNS) Result.retry() else Result.failure()
        } finally { siglip.releaseVision() }
    }

    companion object {
        private const val TAG = "PhotoSpaceWorker"
        const val NAME = "photo_space_index"
        const val RECHECK_MS = 15 * 60_000L
        private const val MAX_RUNS = 5

        /** [successor]: this worker's own continuation (replaces the finished request); an ordinary wake keeps a request already queued, so wakes never pile up. */
        fun enqueue(context: Context, delayMs: Long = 0L, successor: Boolean = false) {
            val req = OneTimeWorkRequestBuilder<PhotoSpaceWorker>()
                .setConstraints(Constraints.Builder().setRequiresBatteryNotLow(true).build())
                .apply { if (delayMs > 0) setInitialDelay(delayMs, TimeUnit.MILLISECONDS) }
                .build()
            WorkManager.getInstance(context).enqueueUniqueWork(NAME, if (successor) ExistingWorkPolicy.APPEND_OR_REPLACE else ExistingWorkPolicy.KEEP, req)
        }
    }
}
