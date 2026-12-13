package com.rokid.context.phone.hub

import com.rokid.context.core.model.GlassesStatus
import com.rokid.context.core.model.LinkState
import org.junit.Assert.assertEquals
import org.junit.Test

@org.junit.runner.RunWith(androidx.test.ext.junit.runners.AndroidJUnit4::class)
@org.robolectric.annotation.Config(sdk = [34], application = android.app.Application::class)
class HubStateTest {
    @Test fun fieldsMapIntoTheContractStatus() = assertEquals(
        GlassesStatus(LinkState.CONNECTED, glassesBatteryPct = 70, bufferedFrames = 3, lastFrameAtMs = 9, frame = null),
        HubState(link = LinkState.CONNECTED, glassesBatteryPct = 70, bufferedFrames = 3, lastFrameAtMs = 9).toGlassesStatus(),
    )

    @Test fun aMismatchOverridesConnected() =
        assertEquals(LinkState.VERSION_MISMATCH, HubState(link = LinkState.CONNECTED, versionMismatch = true).toGlassesStatus().link)

    @Test fun aStaleMismatchIsHiddenOnceTheLinkIsDown() =
        assertEquals(LinkState.OFFLINE, HubState(link = LinkState.OFFLINE, versionMismatch = true).toGlassesStatus().link)

    // ---- WP-C: the Head-up display tip follows the unverified-close count ----
    @Test fun headUpTipShownWhenUnverifiedClosesRise() {
        assertEquals(HeadUpTip.TEXT, HubState(unverifiedCloses = 3).headUpTip(acknowledged = 2))
        assertEquals(HeadUpTip.TEXT, HubState(unverifiedCloses = 1).headUpTip(acknowledged = 0))
        assertEquals("the Diagnostics row carries it under the closes line", true, HubState(rokidCloses = 0, unverifiedCloses = 2).glassesDiagnostics(ackedUnverified = 0)!!.contains(HeadUpTip.TEXT))
    }

    @Test fun headUpTipHiddenAtZero() {
        assertEquals(null, HubState(unverifiedCloses = 0).headUpTip(acknowledged = 0))
        assertEquals("not rising since the acknowledgement", null, HubState(unverifiedCloses = 2).headUpTip(acknowledged = 2))
        assertEquals(false, (HubState(unverifiedCloses = 2).glassesDiagnostics() ?: "").contains(HeadUpTip.TEXT)) // the default asks for no tip
    }

    @Test fun headUpTipStoreKeepsTheAcknowledgedCount() {
        val sp = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.app.Application>().getSharedPreferences("head_up_tip_test", 0).also { it.edit().clear().commit() }
        val store = HeadUpTipStore { sp }
        assertEquals(0, store.acked.value); store.ack(4); assertEquals(4, store.acked.value); assertEquals(4, HeadUpTipStore { sp }.acked.value)
    }
}
