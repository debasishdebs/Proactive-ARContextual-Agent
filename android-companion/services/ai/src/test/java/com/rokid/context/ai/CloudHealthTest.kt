package com.rokid.context.ai

import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.CancellationException
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(sdk = [34])
class CloudHealthTest {
    @get:org.junit.Rule val pcLogShadow = PcLogToShadowRule()
    @Before fun reset() = CloudHealth.resetForTest()
    @After fun clear() = CloudHealth.resetForTest()

    private val key = "dep1"
    private fun http(code: Int) = ProviderHttpException(code, "Azure OpenAI", "{}")
    private fun fail(atMs: Long, code: Int = 429, k: String = key) = CloudHealth.failure(k, http(code), atMs)
    private fun ok(atMs: Long, k: String = key) = CloudHealth.success(k, atMs)

    @Test fun fiveRateLimitsInARowIsAFailingEpisodeThatStartsAtTheFirst() {
        repeat(5) { fail(10_000L + it * 1_000L) }
        val s = CloudHealth.state.value!!
        assertEquals(CloudHealth.Kind.RATE_LIMIT, s.kind); assertEquals(10_000L, s.sinceMs); assertEquals(14_000L, s.lastMs)
        assertEquals(5, s.failed); assertEquals(5, s.total)
    }

    @Test fun fourFailuresAreNotEnough() {
        repeat(4) { fail(it * 1_000L) }
        assertNull(CloudHealth.state.value)
    }

    /** Yesterday's pattern: about 85 % failures with some calls getting through. Once on, it never flickers off. */
    @Test fun anEightyFivePercentOutageStaysOnThroughoutOnceItStarted() {
        var t = 0L
        val seq = List(17) { false } + List(5) { true } + List(17) { false } + listOf(true)
        var on = false
        seq.forEachIndexed { i, good ->
            t += 1_000; if (good) ok(t) else fail(t)
            val now = CloudHealth.state.value != null
            if (now) on = true
            if (on) assertTrue("call ${i + 1}: the banner went off during the outage", now)
        }
        assertTrue(on)
    }

    @Test fun anExactTieKeepsAnActiveEpisode() {
        repeat(5) { fail(it * 1_000L) }
        repeat(5) { ok(10_000L + it * 1_000L) } // the last ten calls: 5 failures, 5 successes
        assertNotNull(CloudHealth.state.value)
    }

    @Test fun aStrictMajorityOfRecentSuccessesClearsIt() {
        repeat(5) { fail(it * 1_000L) }
        repeat(6) { ok(10_000L + it * 1_000L) } // the last ten calls: 4 failures, 6 successes
        assertNull(CloudHealth.state.value)
    }

    @Test fun aSecondEpisodeDoesNotBackdateIntoTheFirst() {
        repeat(5) { fail(1_000L + it * 1_000L) }
        repeat(8) { ok(10_000L + it * 1_000L) }
        assertNull(CloudHealth.state.value)
        repeat(6) { fail(200_000L + it * 1_000L) } // a majority of the last ten calls, after the earlier successes
        assertEquals(200_000L, CloudHealth.state.value!!.sinceMs)
    }

    @Test fun aWorkingFallbackCannotHideAFailingPrimary() {
        repeat(5) { fail(it * 1_000L, k = "primary") }
        repeat(40) { ok(10_000L + it * 100L, k = "fallback") }
        assertNotNull(CloudHealth.state.value)
        repeat(8) { ok(20_000L + it * 100L, k = "primary") }
        assertNull(CloudHealth.state.value)
    }

    @Test fun onlyTheProviderBeingUnwellCounts() {
        repeat(10) { fail(it * 1_000L, 400) }                                                   // this photo or request
        repeat(10) { fail(20_000L + it, 404) }
        repeat(10) { fail(20_500L + it, 422) }
        repeat(10) { CloudHealth.failure(key, DataSaverBlockedException("roaming"), 30_000L + it) }
        repeat(10) { CloudHealth.failure(key, PhotoForgottenException(setOf("f"), false), 40_000L + it) }
        repeat(10) { CloudHealth.failure(key, CancellationException("x"), 50_000L + it) }
        repeat(10) { CloudHealth.failure(key, IllegalStateException("x"), 60_000L + it) }
        repeat(10) { CloudHealth.failure(key, java.net.UnknownHostException("airplane mode"), 70_000L + it) }
        repeat(10) { CloudHealth.failure(key, java.net.SocketTimeoutException("slow upload"), 80_000L + it) }
        assertNull(CloudHealth.state.value)
    }

    @Test fun wrappingDoesNotHideOrInventTheCause() {
        assertEquals(CloudHealth.Kind.RATE_LIMIT, CloudHealth.classify(java.io.IOException("wrapped", http(429))))
        assertNull(CloudHealth.classify(java.io.IOException("wrapped", DataSaverBlockedException("roaming"))))
        assertNull(CloudHealth.classify(RuntimeException("w", PhotoForgottenException(setOf("f"), false))))
    }

    @Test fun kindsAreTheProviderVocabulary() {
        assertEquals(CloudHealth.Kind.SERVER, CloudHealth.classify(http(503)))
        assertEquals(CloudHealth.Kind.AUTH, CloudHealth.classify(http(401)))
        assertEquals(CloudHealth.Kind.AUTH, CloudHealth.classify(http(403)))
        assertEquals(CloudHealth.Kind.TIMEOUT, CloudHealth.classify(http(408)))
        assertNull(CloudHealth.classify(http(422)))
    }

    @Test fun theWindowForgetsOldEvents() {
        repeat(5) { fail(it * 1_000L) }
        assertNotNull(CloudHealth.state.value)
        ok(CloudHealth.WINDOW_MS + 60_000L) // five failures are older than the window now
        assertNull(CloudHealth.state.value)
    }

    @Test fun anEpisodeKeepsItsStartWhileItContinues() {
        repeat(5) { fail(100_000L + it * 1_000L) }
        val first = CloudHealth.state.value!!.sinceMs
        repeat(5) { fail(200_000L + it * 1_000L) }
        assertEquals(first, CloudHealth.state.value!!.sinceMs)
        assertEquals(204_000L, CloudHealth.state.value!!.lastMs)
    }

    /** Eight threads report at the same moment: the outage is never lost to a stale publish. */
    @Test fun concurrentReportsNeverLoseTheOutage() {
        val start = java.util.concurrent.CountDownLatch(1)
        val threads = List(8) { Thread { start.await(); repeat(5) { fail(1_000L) } }.apply { start() } }
        start.countDown(); threads.forEach { it.join() }
        val s = CloudHealth.state.value
        assertNotNull(s); assertEquals(40, s!!.failed)
    }

    /** After half an hour of silence the old verdict is over: one new failure neither brings the warning back nor inherits its old start. */
    @Test fun aStaleOutageDoesNotComeBackWithOneFailureAndItsOldStart() {
        repeat(5) { fail(1_000L + it * 1_000L) }
        assertNotNull(CloudHealth.state.value)
        fail(1_000L + CloudHealth.STALE_MS + 60_000L) // one failure 31 minutes later
        assertNull(CloudHealth.state.value)
        repeat(5) { fail(4_000_000L + it * 1_000L) } // a genuinely new outage starts at its own first failure
        assertEquals(4_000_000L, CloudHealth.state.value!!.sinceMs)
    }

    @Test fun idleDeploymentsDoNotAccumulate() {
        repeat(3) { ok(1_000L + it, k = "gone") }
        ok(CloudHealth.WINDOW_MS + 60_000L, k = "other")
        repeat(5) { fail(CloudHealth.WINDOW_MS + 70_000L + it, k = "other") }
        assertEquals(5, CloudHealth.state.value!!.failed) // the old deployment's three successes are gone, not mixed in
    }
}
