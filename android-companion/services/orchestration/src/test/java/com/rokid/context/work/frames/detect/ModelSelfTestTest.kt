package com.rokid.context.work.frames.detect

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ModelSelfTestTest {
    private var clock = 0L; private var pss = 600; private var unloads = 0
    private fun test(allowed: Boolean = true) = ModelSelfTest({ allowed }, { pss }, { clock }, { unloads++; pss = 600 })

    @Test fun measuresColdWarmAndMemoryAndUnloadsBeforeAndAfter() = runBlocking {
        var runs = 0
        val p = Probe("Vehicles", { true }) { runs++; if (runs == 1) { clock += 800; pss = 760 } else { clock += 90 } }
        val l = test().run(listOf(p)).single()
        assertEquals(SelfTestLine.Outcome.OK, l.outcome); assertEquals(800L, l.coldMs); assertEquals(90L, l.warmMs)
        assertEquals(600, l.pssBeforeMb); assertEquals(760, l.pssPeakMb); assertEquals(600, l.pssAfterMb); assertEquals("unloaded before, and after the test", 2, unloads)
        assertTrue("memory 600 -> 760 MB at peak" in l.text())
    }

    @Test fun aSwitchedOffOrMissingModelIsReportedNotRun() = runBlocking {
        var ran = false
        val probe = Probe("Faces", { true }) { ran = true }
        assertEquals(SelfTestLine.Outcome.SWITCH_OFF, test(allowed = false).run(listOf(probe)).single().outcome); assertEquals(false, ran)
        assertEquals(SelfTestLine.Outcome.NOT_DOWNLOADED, test().run(listOf(Probe("Text", { false }) { ran = true })).single().outcome); assertEquals(false, ran)
    }

    @Test fun aFailingModelIsAFailedLineNotACrash() = runBlocking {
        assertEquals(SelfTestLine.Outcome.FAILED, test().run(listOf(Probe("Text", { true }) { error("boom") })).single().outcome)
    }

    @Test fun theVerdictNamesAModelOverTheLimit() {
        val ok = SelfTestLine("A", SelfTestLine.Outcome.OK, 1, 1, 600, 900, 610); val big = SelfTestLine("B", SelfTestLine.Outcome.OK, 1, 1, 700, 1_700, 710)
        assertEquals("Measured models are within the 1500 MB limit.", test().verdict(listOf(ok)))
        assertEquals("Over the 1500 MB limit at peak: B.", test().verdict(listOf(ok, big)))
    }

    @Test fun aWarmRunThatPeaksHighIsReportedNotHiddenByTheColdSample() = runBlocking {
        var runs = 0
        val p = Probe("Text", { true }) { runs++; pss = if (runs == 1) 900 else 1_700 }
        val l = test().run(listOf(p)).single(); assertEquals(1_700, l.pssPeakMb); assertEquals("Over the 1500 MB limit at peak: Text.", test().verdict(listOf(l)))
    }

    @Test fun nothingMeasuredIsNeverAPass() = runBlocking {
        val lines = test(allowed = false).run(listOf(Probe("A", { true }) { })); assertTrue(test().verdict(lines).startsWith("Nothing was measured"))
    }

    @Test fun aFailingProbeIsStillUnloadedAfterwards() = runBlocking {
        test().run(listOf(Probe("A", { true }) { error("boom") })); assertEquals(2, unloads)   // once before, once after the failure
    }

    @Test fun aFailedModelIsNamedAndTheVerdictIsNotAPlainPass() {
        val ok = SelfTestLine("A", SelfTestLine.Outcome.OK, 1, 1, 600, 900, 610); val bad = SelfTestLine("Captions", SelfTestLine.Outcome.FAILED)
        val v = test().verdict(listOf(ok, bad)); assertTrue("Could not run: Captions" in v && "not measured" in v)
    }

    @Test fun eachModelsAfterUnloadReadingIsItsOwn() = runBlocking {
        var afterNext = 620
        val a = ModelSelfTest({ true }, { pss }, { clock }, { pss = afterNext })
        val l = a.run(listOf(Probe("A", { true }) { pss = 900 }, Probe("B", { true }) { pss = 1_000 }))
        assertEquals(620, l[0].pssAfterMb)
        afterNext = 840; assertEquals("the second model's own reading", 840, a.run(listOf(Probe("B", { true }) { pss = 1_000 })).single().pssAfterMb)
    }
}
