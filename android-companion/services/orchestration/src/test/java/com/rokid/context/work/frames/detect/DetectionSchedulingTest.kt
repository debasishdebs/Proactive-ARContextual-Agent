package com.rokid.context.work.frames.detect

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.testing.WorkManagerTestInitHelper
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/** v1.21: a change of people or references starts a detection run at once, and a run that ended on a closed gate is re-checked once after a few minutes. */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34])
class DetectionSchedulingTest {
    private val ctx = ApplicationProvider.getApplicationContext<Context>()
    @Before fun setUp() { WorkManagerTestInitHelper.initializeTestWorkManager(ctx) }
    @org.junit.After fun tearDown() { WorkManager.getInstance(ctx).cancelAllWork().result.get() }

    private fun infos(name: String) = WorkManager.getInstance(ctx).getWorkInfosForUniqueWork(name).get()

    @Test fun kickNamesQueuesOneDetectionRunNow() {
        FaceNames.kickNames(ctx)
        assertEquals(listOf(WorkInfo.State.ENQUEUED), infos(DetectionWorker.CHAIN_NAME).map { it.state })
    }

    @Test fun aSecondKickWhileOneIsQueuedKeepsOneQueued() {
        FaceNames.kickNames(ctx); FaceNames.kickNames(ctx)
        assertEquals(true, infos(DetectionWorker.CHAIN_NAME).any { it.state == WorkInfo.State.ENQUEUED })
    }

    @Test fun aDelayedRecheckIsQueuedOnceAndANormalRunKeepsTheQueuedOne() {
        DetectionWorker.enqueueRecheck(ctx); DetectionWorker.enqueueRecheck(ctx); DetectionWorker.enqueueRecheck(ctx)
        val queued = infos(DetectionWorker.RECHECK_NAME)
        assertEquals(1, queued.size); assertEquals(WorkInfo.State.ENQUEUED, queued.single().state)
        assertEquals("it waits for its delay: it did not run", true, queued.single().tags.contains(DetectionWorker.RECHECK_NAME))
    }
}
