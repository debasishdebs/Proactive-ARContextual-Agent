package com.rokid.context.core.model.activity

import com.rokid.context.core.model.MotionState
import com.rokid.context.core.model.context.CarLinkKind
import com.rokid.context.core.model.context.Evidence
import com.rokid.context.core.model.context.IntentLabel
import com.rokid.context.core.model.context.PhoneActivity
import com.rokid.context.core.model.context.WatchState
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ContextInputsTest {
    @Test fun noEvidenceIsAllNull() = assertEquals(ContextInputs.EMPTY, ContextInputs.of(emptyList(), 1_000))

    @Test fun agesNullsAndNewestWin() {
        val now = 100_000L
        val i = ContextInputs.of(listOf(
            Evidence.GlassesMotion(90_000, MotionState.WALKING, 0.1f),
            Evidence.GlassesMotion(95_000, MotionState.STILL, 0.9f),
            Evidence.ActivityTransition(10_000, PhoneActivity.WALKING, enter = true),
            Evidence.Steps(99_000, 70),
            Evidence.Speed(80_000, 30f, true), Evidence.Speed(98_000, 12.5f, false),
            Evidence.CarLink(1, CarLinkKind.ANDROID_AUTO, true), Evidence.CarLink(2, CarLinkKind.MY_CAR_BT, true), Evidence.CarLink(3, CarLinkKind.MY_CAR_BT, false),
            Evidence.Airplane(50_000, false),
            Evidence.WatchMotion(60_000, WatchState.WALKING, 0.8f),
            Evidence.Intent(70_000, IntentLabel.COMPUTER_WORK, 0.9f),
        ), now)
        assertEquals(ContextInputs.G("STILL", 0.9f, 5_000), i.g)
        assertEquals(ContextInputs.Ar("WALKING", true, 90_000), i.ar) // the stuck-WALKING case: an old AR enter, visible by its age
        assertEquals(ContextInputs.Stp(70, 1_000), i.stp)
        assertEquals(ContextInputs.Spd(12.5f, false, 2_000, 2), i.spd) // newest reading, two in the window
        assertEquals(listOf("ANDROID_AUTO"), i.car) // MY_CAR_BT disconnected last
        assertEquals(false, i.air)
        assertEquals(ContextInputs.W("WALKING", 0.8f, 40_000), i.w)
        assertEquals(ContextInputs.It("COMPUTER_WORK", 0.9f, 30_000), i.it)
    }

    @Test fun anEvidenceFromTheFutureHasAgeZero() {
        assertEquals(0L, ContextInputs.of(listOf(Evidence.Steps(2_000, 5)), 1_000).stp!!.age)
    }

    @Test fun missingSourcesStayNullAndAreAbsentInTheLine() {
        val line = TimelineEncoder.encode(
            CtxRecord("tick", "REST", "REST", 0.5f, 0, emptyList(), null, false, true, emptyMap(), ContextInputs.of(listOf(Evidence.Steps(0, 3)), 10),
                PhBlock(null, null, null, null, null, null), GlBlock.EMPTY), 1, 0)!!
        assertTrue(line.contains("\"in\":{\"stp\":{\"spm\":3,\"age\":10}}"), line)
        assertNull(ContextInputs.of(listOf(Evidence.Steps(0, 3)), 10).ar)
    }
}
