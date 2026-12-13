package com.rokid.context.ai.detect

import com.rokid.context.ai.detect.FaceThresholds.Template
import com.rokid.context.ai.detect.FaceThresholds.Tier
import org.junit.Assert.assertEquals
import org.junit.Test

class FaceThresholdsTest {
    @Test fun theCalibratedFloorsAreThePinnedNumbers() {
        assertEquals(0.50f, FaceThresholds.CONFIDENT); assertEquals(0.45f, FaceThresholds.POSSIBLE_AVATAR_ONLY); assertEquals(0.40f, FaceThresholds.POSSIBLE_MULTI_PHOTO)
        assertEquals(0.05f, FaceThresholds.MIN_MARGIN); assertEquals(40, FaceThresholds.MIN_FACE_WIDTH_PX)
    }

    @Test fun theOldPublishedCutOffNeverNamesAnyone() {
        assertEquals(Tier.UNKNOWN, FaceThresholds.tier(0.40f, 0.1f, 100, Template.AVATAR_ONLY))   // 0.363..0.45 was 61 false identities on one thumbnail
        assertEquals(Tier.UNKNOWN, FaceThresholds.tier(0.363f, 0.1f, 100, Template.AVATAR_ONLY))
    }

    @Test fun tiersFollowTheTemplate() {
        assertEquals(Tier.CONFIDENT, FaceThresholds.tier(0.50f, 0.1f, 80, Template.AVATAR_ONLY))
        assertEquals(Tier.POSSIBLE, FaceThresholds.tier(0.46f, 0.1f, 80, Template.AVATAR_ONLY))
        assertEquals(Tier.POSSIBLE, FaceThresholds.tier(0.41f, 0.1f, 80, Template.MULTI_PHOTO))   // a multi-photo template may hedge lower
        assertEquals(Tier.UNKNOWN, FaceThresholds.tier(0.41f, 0.1f, 80, Template.AVATAR_ONLY))
    }

    @Test fun aSmallFaceOrAnAmbiguousMatchIsNeverNamed() {
        assertEquals(Tier.UNKNOWN, FaceThresholds.tier(0.8f, 0.1f, 39, Template.MULTI_PHOTO))
        assertEquals("two people almost equally likely", Tier.UNKNOWN, FaceThresholds.tier(0.6f, 0.56f, 100, Template.MULTI_PHOTO))
    }
}
