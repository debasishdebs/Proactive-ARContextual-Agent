package com.rokid.context.work.frames.intent

import android.content.Context
import android.os.PowerManager
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.rokid.context.memory.MemoryGraph
import com.rokid.context.memory.db.DatabaseFactory
import com.rokid.context.work.budget.PhoneThermal
import com.rokid.context.work.budget.ThermalStatusProvider
import com.rokid.context.work.frames.KeyframeGraph
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(sdk = [34])
class KeyframeSignalPokeTest {
    private val ctx = ApplicationProvider.getApplicationContext<Context>()

    @Before fun setUp() { MemoryGraph.resetForTests(DatabaseFactory.inMemory(ctx)) }
    @After fun tearDown() {
        try { KeyframeGraph.intentSampler = null; KeyframeGraph.thermal = ThermalStatusProvider { PhoneThermal.NONE } }
        finally { try { KeyframeGraph.resetForTests() } finally { MemoryGraph.get(ctx).db.close(); MemoryGraph.resetForTests(null) } }
    }

    @Test fun aStoredFrameSignalPokesTheInstalledSamplerAndANullOneIsHarmless() {
        var pokes = 0
        val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Unconfined)
        val store = RoomIntentFrameStore { MemoryGraph.get(ctx).db }
        KeyframeGraph.intentSampler = IntentSampler(scope, store, { null }, { 0L }, { false }, { _, _, _ -> }, enabled = { pokes++; false }, stats = { })
        KeyframeGraph.get(ctx).signal()
        assertEquals(1, pokes)
        KeyframeGraph.intentSampler = null
        KeyframeGraph.get(ctx).signal()
        assertEquals(1, pokes)
    }

    // ---- admitBackgroundCall: the shared gates
    private fun network(validated: Boolean) {
        val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as android.net.ConnectivityManager
        val caps = org.robolectric.shadows.ShadowNetworkCapabilities.newInstance()
        shadowOf(caps).addCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET)
        if (validated) shadowOf(caps).addCapability(android.net.NetworkCapabilities.NET_CAPABILITY_VALIDATED)
        shadowOf(cm).setNetworkCapabilities(cm.activeNetwork, caps)
    }

    @Test fun admitFollowsHeatBatterySaverAndNetwork() {
        network(true)
        val h = KeyframeGraph.get(ctx)
        assertTrue("baseline: nothing in the way", h.admitBackgroundCall())
        KeyframeGraph.thermal = ThermalStatusProvider { PhoneThermal.SEVERE }
        assertFalse("SEVERE heat pauses it", KeyframeGraph.get(ctx).admitBackgroundCall())
        KeyframeGraph.thermal = ThermalStatusProvider { PhoneThermal.NONE }
        shadowOf(ctx.getSystemService(Context.POWER_SERVICE) as PowerManager).setIsPowerSaveMode(true)
        assertFalse("Battery Saver defers it", KeyframeGraph.get(ctx).admitBackgroundCall())
    }

    @Test fun admitRefusesWithoutAValidatedNetwork() {
        network(false)
        assertFalse(KeyframeGraph.get(ctx).admitBackgroundCall())
    }

    @Test fun moderateHeatAdmitsOneCallThenRefusesUntilThirtySecondsPass() {
        network(true)
        KeyframeGraph.thermal = ThermalStatusProvider { PhoneThermal.MODERATE }
        val h = KeyframeGraph.get(ctx)
        assertTrue(h.admitBackgroundCall())
        assertFalse("the allowance is shared with extraction", h.admitBackgroundCall())
    }

    @Test fun aLowBatteryNotChargingDefersIt() {
        network(true)
        fun battery(level: Int, status: Int) = ctx.sendStickyBroadcast(android.content.Intent(android.content.Intent.ACTION_BATTERY_CHANGED)
            .putExtra(android.os.BatteryManager.EXTRA_LEVEL, level).putExtra(android.os.BatteryManager.EXTRA_SCALE, 100).putExtra(android.os.BatteryManager.EXTRA_STATUS, status))
        ctx.registerReceiver(null, android.content.IntentFilter(android.content.Intent.ACTION_BATTERY_CHANGED))   // ensure sticky lookup works
        battery(20, android.os.BatteryManager.BATTERY_STATUS_DISCHARGING)
        assertFalse("at or below the user's limit (default 20 %) and not charging", KeyframeGraph.get(ctx).admitBackgroundCall())
        assertEquals("the reason is recorded as a token", com.rokid.context.work.budget.AdmitRefusal.PHONE_LOW, KeyframeGraph.get(ctx).lastRefusal)
        battery(25, android.os.BatteryManager.BATTERY_STATUS_DISCHARGING)
        assertTrue("above the default limit it runs (it was 30 % before the limit became the user's)", KeyframeGraph.get(ctx).admitBackgroundCall())
        battery(20, android.os.BatteryManager.BATTERY_STATUS_CHARGING)
        assertTrue("charging lifts it", KeyframeGraph.get(ctx).admitBackgroundCall())
    }
}
