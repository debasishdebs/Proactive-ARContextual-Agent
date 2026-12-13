package com.rokid.context.phone.ui.banner

import com.rokid.context.ai.CloudHealth
import com.rokid.context.core.model.Health
import com.rokid.context.core.ui.components.BannerTone
import com.rokid.context.phone.ui.Fixtures
import com.rokid.context.phone.ui.Fixtures.NOW
import com.rokid.context.phone.ui.glasses.FakeGlassesStatusSource
import com.rokid.context.phone.ui.status.StatusUi
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CloudBannerTest {
    private val connected = FakeGlassesStatusSource.connected(Fixtures.stateFrame(nextAtMs = NOW + 60_000))
    private fun snap(kind: CloudHealth.Kind = CloudHealth.Kind.RATE_LIMIT, sinceMs: Long = NOW - 23 * 60_000L, lastMs: Long = NOW - 5_000L) =
        CloudHealth.Snapshot(kind, sinceMs, lastMs, failed = 38, total = 41)

    @Test fun theTitleUsesAFixedVocabularyAndTheDuration() {
        assertEquals("Cloud model not responding · rate limit (429) · for 23 min", BannerResolver.cloudTitle(snap(), NOW))
        assertEquals("Cloud model not responding · server error · for 23 min", BannerResolver.cloudTitle(snap(CloudHealth.Kind.SERVER), NOW))
        assertEquals("Cloud model not responding · key rejected · for 23 min", BannerResolver.cloudTitle(snap(CloudHealth.Kind.AUTH), NOW))
        assertEquals("Cloud model not responding · requests timing out", BannerResolver.cloudTitle(snap(CloudHealth.Kind.TIMEOUT, sinceMs = NOW - 20_000L), NOW))
    }

    @Test fun aFailingCloudModelShowsAnAmberBannerWithACheckAction() {
        val b = StatusUi.build(connected, pipelineEnabled = true, storagePct = null, nowMs = NOW, cloud = snap()).banners.single { it.kind == BannerKind.CLOUD_MODEL }
        assertEquals(BannerTone.AMBER, b.tone); assertEquals("Check model", b.actionLabel); assertEquals(BannerAction.FIX_AI, b.action)
        assertTrue(b.title.startsWith("Cloud model not responding"))
    }

    @Test fun noSnapshotMeansNoBanner() {
        assertTrue(StatusUi.build(connected, true, null, NOW).banners.none { it.kind == BannerKind.CLOUD_MODEL })
    }

    @Test fun aSnapshotNobodyRefreshedForThirtyMinutesIsHidden() {
        val stale = snap(lastMs = NOW - CloudHealth.STALE_MS - 1)
        assertTrue(StatusUi.build(connected, true, null, NOW, cloud = stale).banners.none { it.kind == BannerKind.CLOUD_MODEL })
        val fresh = snap(lastMs = NOW - CloudHealth.STALE_MS + 1)
        assertTrue(StatusUi.build(connected, true, null, NOW, cloud = fresh).banners.any { it.kind == BannerKind.CLOUD_MODEL })
    }

    @Test fun theAiUnavailableBannerStaysMoreSevereThanTheCloudOne() {
        val blocked = FakeGlassesStatusSource.connected(Fixtures.stateFrame(ai = Health.Blocked("No model is set"), nextAtMs = NOW + 60_000))
        val kinds = StatusUi.build(blocked, true, null, NOW, cloud = snap()).banners.map { it.kind }
        assertEquals(BannerKind.AI_BLOCKED, kinds.first()); assertTrue(BannerKind.CLOUD_MODEL in kinds)
    }

    @Test fun theBannerCandidatesIgnoreBlankCloudText() {
        assertFalse(BannerResolver.candidates(BannerInputs(cloudText = null)).any { it.kind == BannerKind.CLOUD_MODEL })
        assertNull(BannerResolver.resolve(BannerInputs()))
    }
}
