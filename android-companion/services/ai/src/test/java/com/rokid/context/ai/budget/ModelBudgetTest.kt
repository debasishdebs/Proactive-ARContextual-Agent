package com.rokid.context.ai.budget

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ModelBudgetTest {
    private class Fake(override val name: String, override val heavy: Boolean, override val estimatedBytes: Long, val log: MutableList<String>) : BudgetedModel {
        var unloads = 0
        override suspend fun unload() { unloads++; log += "unload:$name" }
    }
    private val MB = 1_000_000L
    private var t = 0L
    private fun budget(ceilingMb: Long = 1_500, idle: Long = 60_000, wait: Long = 5_000) = ModelBudget({ t }, idle, ceilingMb * MB, wait)

    @Test fun onlyOneHeavyModelIsResidentAtATime() = runTest {
        val log = mutableListOf<String>(); val b = budget(); val a = Fake("cap", true, 600 * MB, log); val d = Fake("det", true, 200 * MB, log)
        b.lease(a) { }; b.lease(d) { }
        assertEquals(listOf("det"), b.residentNames()); assertEquals(1, a.unloads)
    }

    @Test fun aLeasedModelIsNeverUnloadedByTrim() = runTest {
        val log = mutableListOf<String>(); val b = budget(); val a = Fake("cap", true, 600 * MB, log)
        val hold = CompletableDeferred<Unit>()
        val job = launch { b.lease(a) { hold.await() } }
        runCurrent()
        b.trim(); assertEquals(0, a.unloads); assertEquals(listOf("cap"), b.residentNames())
        hold.complete(Unit); job.join(); b.trim(); assertEquals(1, a.unloads)
    }

    @Test fun aCompetingHeavyModelWaitsForTheLease() = runTest {
        val log = mutableListOf<String>(); val b = budget(); val a = Fake("cap", true, 600 * MB, log); val d = Fake("det", true, 200 * MB, log)
        val hold = CompletableDeferred<Unit>()
        launch { b.lease(a) { log += "cap:start"; hold.await(); log += "cap:end" } }
        runCurrent()
        val second = launch { b.lease(d) { log += "det:run" } }
        runCurrent()
        assertTrue("det must not run beside cap", "det:run" !in log)
        hold.complete(Unit); second.join()
        assertEquals(listOf("cap:start", "cap:end", "unload:cap", "det:run"), log)
    }

    @Test fun idleModelUnloadsAfterIdleMs() = runTest {
        val log = mutableListOf<String>(); val b = budget(idle = 60_000); val a = Fake("cap", true, 600 * MB, log)
        b.lease(a) { }
        t = 59_000; b.sweepIdle(); assertEquals(0, a.unloads)
        t = 61_000; b.sweepIdle(); assertEquals(1, a.unloads); assertEquals(emptyList<String>(), b.residentNames())
    }

    @Test fun trimUnloadsEveryIdleModel() = runTest {
        val log = mutableListOf<String>(); val b = budget(); val e1 = Fake("onnx", false, 100 * MB, log); val e2 = Fake("sig", false, 150 * MB, log)
        b.lease(e1) { }; b.lease(e2) { }; b.trim()
        assertEquals(1, e1.unloads); assertEquals(1, e2.unloads)
    }

    @Test fun lightModelsAreBudgetedByBytesNotByTheHeavyRule() = runTest {
        val log = mutableListOf<String>(); val b = budget(); val e1 = Fake("onnx", false, 100 * MB, log); val e2 = Fake("sig", false, 150 * MB, log)
        b.lease(e1) { }; b.lease(e2) { }
        assertEquals(listOf("onnx", "sig"), b.residentNames())
    }

    @Test fun unloadCompletesBeforeTheNextModelIsAdmitted() = runTest {
        val log = mutableListOf<String>(); val b = budget(); val a = Fake("cap", true, 600 * MB, log); val d = Fake("det", true, 200 * MB, log)
        b.lease(a) { log += "cap:run" }; b.lease(d) { log += "det:run" }
        assertEquals(listOf("cap:run", "unload:cap", "det:run"), log)
    }

    @Test fun cancellationReleasesTheLease() = runTest {
        val log = mutableListOf<String>(); val b = budget(); val a = Fake("cap", true, 600 * MB, log); val d = Fake("det", true, 200 * MB, log)
        val job = launch { b.lease(a) { CompletableDeferred<Unit>().await() } }
        runCurrent(); job.cancel(); job.join()
        b.lease(d) { log += "det:run" }
        assertTrue("det:run" in log)
    }

    @Test fun admissionRefusesWhenEstimatedBytesExceedTheCeiling() = runTest {
        val log = mutableListOf<String>(); val b = budget(ceilingMb = 1_500); val big = Fake("big", true, 1_600 * MB, log)
        val e = runCatching { b.lease(big) { } }.exceptionOrNull()
        assertTrue(e is BudgetRefused); assertEquals(0, big.unloads)
    }

    @Test fun aWaitingHeavyModelIsRefusedAfterTheTimeout() = runTest {
        val log = mutableListOf<String>(); val b = budget(wait = 1_000); val a = Fake("cap", true, 600 * MB, log); val d = Fake("det", true, 200 * MB, log)
        val hold = CompletableDeferred<Unit>()
        launch { b.lease(a) { hold.await() } }
        runCurrent()
        val e = runCatching { b.lease(d) { } }.exceptionOrNull()
        assertTrue(e is BudgetRefused); hold.complete(Unit)
    }

    @Test fun aTrimDuringALeaseIsCarriedOutWhenTheLeaseEnds() = runTest {
        val log = mutableListOf<String>(); val b = budget(); val a = Fake("cap", true, 600 * MB, log)
        val hold = CompletableDeferred<Unit>()
        val job = launch { b.lease(a) { hold.await() } }
        runCurrent(); b.trim(); assertEquals(0, a.unloads)
        hold.complete(Unit); job.join()
        assertEquals("unloaded when the lease ended, not left resident", 1, a.unloads); assertEquals(emptyList<String>(), b.residentNames())
    }

    @Test fun aTimedOutAdmissionLeaksNoLease() = runTest {
        val log = mutableListOf<String>(); val b = budget(wait = 1_000); val a = Fake("cap", true, 600 * MB, log); val d = Fake("det", true, 200 * MB, log); val c = Fake("cls", true, 100 * MB, log)
        val hold = CompletableDeferred<Unit>()
        val ja = launch { b.lease(a) { hold.await() } }
        runCurrent()
        assertTrue(runCatching { b.lease(d) { } }.exceptionOrNull() is BudgetRefused)
        hold.complete(Unit); ja.join()
        b.lease(c) { } // would time out forever if det's lease had leaked
        assertTrue("cls" in b.residentNames())
    }

    @Test fun aCancelledCallerStillReleasesItsLease() = runTest {
        val log = mutableListOf<String>(); val b = budget(); val a = Fake("cap", true, 600 * MB, log); val d = Fake("det", true, 200 * MB, log)
        val job = launch { b.lease(a) { CompletableDeferred<Unit>().await() } }
        runCurrent(); job.cancel(); job.join()
        b.lease(d) { }
        assertEquals(listOf("det"), b.residentNames())
    }

    @Test fun twoLeasesOnTheSameHeavyModelDoNotOverlap() = runTest {
        val log = mutableListOf<String>(); val b = budget(); val g = Fake("gen", true, 900 * MB, log)
        val hold = CompletableDeferred<Unit>()
        val first = launch { b.lease(g) { log += "a:start"; hold.await(); log += "a:end" } }
        runCurrent()
        val second = launch { b.lease(g) { log += "b:run" } }
        runCurrent()
        assertTrue("b must wait for a", "b:run" !in log)
        hold.complete(Unit); first.join(); second.join()
        assertEquals(listOf("a:start", "a:end", "b:run"), log)
    }

    @Test fun aRecreatedModelUnderTheSameNameReplacesTheOldInstance() = runTest {
        val log = mutableListOf<String>(); val b = budget(); val old = Fake("ocr", true, 200 * MB, log); val fresh = Fake("ocr", true, 200 * MB, log)
        b.lease(old) { }; b.lease(fresh) { }
        assertEquals("the old instance was unloaded when the new one arrived", 1, old.unloads)
        b.trim(); assertEquals("a later trim reaches the live instance", 1, fresh.unloads)
    }
}
