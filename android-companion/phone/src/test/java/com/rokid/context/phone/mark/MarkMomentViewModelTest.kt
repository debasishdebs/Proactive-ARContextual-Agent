package com.rokid.context.phone.mark

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue

/** v1.27: Home's control. The ViewModel owns the countdown (a rotation keeps it) and remembers the last delay. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34], application = Application::class)
class MarkMomentViewModelTest {
    private val ctx = ApplicationProvider.getApplicationContext<Context>()
    private val dispatcher = StandardTestDispatcher()
    @Before fun setUp() { kotlinx.coroutines.Dispatchers.setMain(dispatcher); ctx.getSharedPreferences(MarkDelayStore.PREFS, Context.MODE_PRIVATE).edit().clear().commit() }
    @After fun tearDown() = kotlinx.coroutines.Dispatchers.resetMain()

    private val marks = ArrayList<Long>()
    private fun vm() = MarkMomentViewModel({ scope -> PhoneMarkTimer(scope, { dispatcher.scheduler.currentTime }, { null }, { at, _ -> marks += at }) }, MarkDelayStore(ctx.getSharedPreferences(MarkDelayStore.PREFS, Context.MODE_PRIVATE)))

    /** Risk: the last delay is forgotten, or a wild stored value is trusted. */
    @Test fun theLastDelayIsRememberedAndOnlyKnownValuesAreKept() {
        val a = vm(); assertEquals(0, a.delaySeconds.value)
        a.chooseDelay(5); a.chooseDelay(7)
        assertEquals(5, a.delaySeconds.value)
        assertEquals("survives a restart", 5, vm().delaySeconds.value)
        ctx.getSharedPreferences(MarkDelayStore.PREFS, Context.MODE_PRIVATE).edit().putInt("seconds", 999).commit()
        assertEquals(0, vm().delaySeconds.value)
    }

    /** Risk: a rotation (the same ViewModel, a new composition) loses the countdown. The Compose side only re-reads [MarkMomentViewModel.state]. */
    @Test fun theCountdownLivesInTheViewModelAcrossRecomposition() = runTest(dispatcher) {
        val v = vm(); v.chooseDelay(3); v.mark(); runCurrent()
        advanceTimeBy(1_100)
        v.onBackground(); advanceTimeBy(500); v.onForeground() // rotation
        assertEquals(PhoneMarkState.Counting(2, null), v.state.value)
        advanceTimeBy(2_100); runCurrent()
        assertEquals(1, marks.size)
        assertTrue(v.state.value is PhoneMarkState.Done)
    }

    @Test fun cancelThroughTheViewModelMarksNothing() = runTest(dispatcher) {
        val v = vm(); v.chooseDelay(5); v.mark(); runCurrent(); v.cancel(); advanceTimeBy(10_000); runCurrent()
        assertTrue(marks.isEmpty()); assertEquals(PhoneMarkState.Idle, v.state.value)
    }
}
