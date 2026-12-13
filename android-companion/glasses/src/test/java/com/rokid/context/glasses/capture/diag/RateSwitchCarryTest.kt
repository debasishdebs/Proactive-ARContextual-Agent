package com.rokid.context.glasses.capture.diag

import kotlin.test.Test
import kotlin.test.assertEquals

class RateSwitchCarryTest {
    @Test fun aRestartBetweenHeartbeatsKeepsTheOldFeedsCount() {
        val c = RateSwitchCarry()
        c.carry(2)                         // the feed that is stopping had counted 2
        assertEquals(3, c.take(live = 1))  // the new feed counted 1 before the heartbeat
        assertEquals(0, c.take(live = 0))  // a new interval starts empty
    }

    @Test fun withoutARestartItIsJustTheLiveCount() = assertEquals(4, RateSwitchCarry().take(4))
}
