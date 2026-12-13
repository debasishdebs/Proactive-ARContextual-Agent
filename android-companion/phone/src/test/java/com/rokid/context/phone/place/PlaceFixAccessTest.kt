package com.rokid.context.phone.place

import com.rokid.context.work.frames.place.FixRefusal
import com.rokid.context.work.frames.place.PlaceFix
import com.rokid.context.work.frames.place.PlaceFixResult
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

/** WP-E: the typed access state of a one-shot fix request. The system Location switch is read FIRST; a cached fix is never gated. */
class PlaceFixAccessTest {
    @Test fun noFgTypeWhenBackgroundWithoutType() = assertEquals(FixAccess.NO_FG_TYPE, PlaceFixProvider.decide(locationOn = true, permitted = true, typeHeldOrFront = false))
    @Test fun okInFront() = assertEquals(FixAccess.OK, PlaceFixProvider.decide(locationOn = true, permitted = true, typeHeldOrFront = true))
    @Test fun noPermission() = assertEquals(FixAccess.NO_PERMISSION, PlaceFixProvider.decide(locationOn = true, permitted = false, typeHeldOrFront = false))
    @Test fun locationOff() {
        // Location is read FIRST: opening the app cannot enable it, so it wins even when the permission or the type is also missing
        assertEquals(FixAccess.LOCATION_OFF, PlaceFixProvider.decide(locationOn = false, permitted = true, typeHeldOrFront = false))
        assertEquals(FixAccess.LOCATION_OFF, PlaceFixProvider.decide(locationOn = false, permitted = false, typeHeldOrFront = false))
    }

    @Test fun refusalMapping() {
        assertNull(PlaceFixProvider.refusalOf(FixAccess.OK))
        assertEquals(FixRefusal.NO_FG_TYPE, PlaceFixProvider.refusalOf(FixAccess.NO_FG_TYPE))
        assertEquals(FixRefusal.LOCATION_OFF, PlaceFixProvider.refusalOf(FixAccess.LOCATION_OFF))
        assertEquals(FixRefusal.NO_PERMISSION, PlaceFixProvider.refusalOf(FixAccess.NO_PERMISSION))
    }

    @Test fun theNullablePathUsedByPinCreationIsPreserved() = runBlocking {
        val fix = PlaceFix(1.0, 2.0, 10, 5f)
        val p = PlaceFixProvider(controller = { null }, elapsed = { 1_000L }, oneShot = { null }, oneShotTyped = { PlaceFixResult(null, FixRefusal.NO_FG_TYPE) })
        assertNull("still a plain null for pin creation", p.fresh())
        assertEquals(FixRefusal.NO_FG_TYPE, p.freshTyped().refusal)
        val ok = PlaceFixProvider(controller = { null }, elapsed = { 1_000L }, oneShot = { fix }, oneShotTyped = { PlaceFixResult(fix) })
        assertEquals(fix, ok.fresh()); assertNull(ok.freshTyped().refusal)
    }

    @Test fun anOlderConstructionWithoutTheTypedRequestStillWorks() = runBlocking {
        val p = PlaceFixProvider(controller = { null }, elapsed = { 1_000L }, oneShot = { null })
        assertNull(p.freshTyped().fix); assertNull("nothing is known about access", p.freshTyped().refusal)
    }

    /** The refusal comes from the one access read that decided the request, not from a read after it returned: a foreground change during the 8 s request cannot relabel it. */
    @Test fun foregroundChangeDuringAnInFlightRequestDoesNotRelabelIt() = runBlocking {
        var front = false
        val decided = PlaceFixProvider.decide(locationOn = true, permitted = true, typeHeldOrFront = front) // read once, at the request
        front = true // the wearer opens the app while the (refused) request returns
        val p = PlaceFixProvider(controller = { null }, elapsed = { 1_000L }, oneShot = { null }, oneShotTyped = { PlaceFixResult(null, PlaceFixProvider.refusalOf(decided)) })
        assertEquals(FixRefusal.NO_FG_TYPE, p.freshTyped().refusal)
        assertNotNull(PlaceFixProvider.decide(true, true, front))
    }
}
