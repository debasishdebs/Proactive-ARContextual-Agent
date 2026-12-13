package com.rokid.context.glasses.capture.diag

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PowerLedgerTest {
    @Test fun emptyWindowGivesNoLine() { assertNull(PowerLedger().take(300)) }

    @Test fun chargingNotWornAndZeroReadingsAreNotCounted() {
        val l = PowerLedger()
        l.sample(50_000, "REST", "STILL", "still", false, worn = true, charging = true)
        l.sample(50_000, "REST", "STILL", "still", false, worn = false, charging = false)
        l.sample(0, "REST", "STILL", "still", false, worn = true, charging = false)
        assertNull(l.take(300))
    }

    @Test fun meansAreKeptPerBucketAndSignIsIgnored() {
        val l = PowerLedger()
        l.sample(40_000, "REST", "STILL", "still", false, true, false); l.sample(-60_000, "REST", "STILL", "still", false, true, false)
        l.sample(100_000, "WALKING", "WALKING", "full", true, true, false)
        val line = l.take(300)!!
        assertTrue("REST/STILL/still/nocam:n=2,mA=50,max=60" in line, line)
        assertTrue("WALKING/WALKING/full/cam:n=1,mA=100,max=100" in line, line)
        assertTrue("n=3 meanMa=66.7" in line, line)
    }

    @Test fun takeStartsANewWindowAndCapsTheBucketCount() {
        val l = PowerLedger()
        repeat(15) { l.sample(10_000 + it, "C$it", "STILL", "full", false, true, false) }
        assertEquals(PowerLedger.MAX_BUCKETS, l.take(300)!!.split(" ").count { it.contains(":n=") })
        assertNull(l.take(300))
    }
}
