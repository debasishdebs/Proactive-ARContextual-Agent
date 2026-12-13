package com.rokid.context.phone.hub

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.rokid.context.core.model.Channels
import com.rokid.context.core.model.Decoded
import com.rokid.context.core.model.Health
import com.rokid.context.core.model.Hello
import com.rokid.context.core.model.HudSettings
import com.rokid.context.core.model.LinkState
import com.rokid.context.core.model.MemoryLine
import com.rokid.context.core.model.WearMessage
import com.rokid.context.core.model.Wire
import com.rokid.context.data.frames.DirSync
import com.rokid.context.link.FakeGlassesLink
import com.rokid.context.link.FrameAdmission
import com.rokid.context.link.FrameReassembler
import com.rokid.context.link.GlassesEvent
import com.rokid.context.link.GlassesLink
import com.rokid.context.link.ReceivedFrameLedger
import java.io.File
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/** WP-D1 as it stands after Codex P2-4: the hello-triggered pc_state is suppressed (the 10 s heartbeat stays); pc_settings, pc_wear and a fresh pc_auto_open go out on EVERY hello (the phone cannot confirm receipt or see the HUD's own session). */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34], application = Application::class)
class HubHelloSendsTest {
    @get:Rule val tmp = TemporaryFolder()
    private val ctx = ApplicationProvider.getApplicationContext<Application>()
    private val db = testDb(ctx)
    init { DirSync.testOverride = DirSync { true } }
    @After fun close() { DirSync.testOverride = null; db.close() }
    private val base = 1_793_000_000_000L
    private val sources = object : HubSources {
        override suspend fun today() = listOf(MemoryLine("m1", base, "x")); override suspend fun queueDepth() = 0; override suspend fun aiHealth(nowMs: Long): Health = Health.Ok
    }
    private val guards = object : RelaunchGuards { override fun callIdle() = true; override fun mediaIdle() = true; override fun worn(): Boolean? = null }
    private var zoneEnforce = false
    private var failSends = false
    private val fake = FakeGlassesLink()
    private val link = object : GlassesLink by fake {
        override suspend fun send(channel: String, json: String): Boolean = if (failSends) false else fake.send(channel, json)
    }

    private fun TestScope.rig(initial: LinkState = LinkState.CONNECTED, reopen: Boolean = false, worn: Boolean? = true): Hub {
        fake.setState(initial)
        fake.wearingFlow.value = worn
        val pauses = HubPauses(db.pauseDao(), now = { base + testScheduler.currentTime })
        val ledger = ReceivedFrameLedger(File(tmp.root, "ledger.txt"))
        val ingestor = FrameIngestor(File(tmp.root, "inbox"), FrameReassembler(), FrameAdmission(ledger, pauses), ledger, onStored = {})
        val settings = HubSettingsStore(ctx.getSharedPreferences("hub_hello_${tmp.root.name}", 0)) { "hud" }
        val hub = Hub(
            backgroundScope, link, pauses, settings, ingestor, sources, clock = { base + testScheduler.currentTime }, io = StandardTestDispatcher(testScheduler),
            reopenGuards = if (reopen) guards else null, zoneEnforce = { zoneEnforce }
        )
        hub.start(userInitiated = true); runCurrent()
        return hub
    }

    private fun TestScope.hello(jitter: Long = 0) {
        kotlinx.coroutines.runBlocking { fake.emit(GlassesEvent.HelloReceived(Hello(glassesBatteryPct = 77, bufferSize = 4, glassesNowMs = base + testScheduler.currentTime + jitter, pauses = emptyList()))) }
        runCurrent()
    }

    private fun count(ch: String) = fake.sent.count { it.first == ch }
    private fun settingsSent(): List<HudSettings> = fake.sent.filter { it.first == Channels.SETTINGS }.map { (Wire.decode<HudSettings>(it.second) as Decoded.Ok).value }
    private fun wearsSent(): List<WearMessage> = fake.sent.filter { it.first == Channels.WEAR }.map { (Wire.decode<WearMessage>(it.second) as Decoded.Ok).value }

    @Test fun firstHelloPerSessionSendsAll() = runTest {
        rig(); fake.sent.clear()
        hello()
        assertEquals(1, count(Channels.SETTINGS)); assertEquals(1, count(Channels.WEAR))
    }

    @Test fun helloWithNoChangeSendsSettingsAndWearButNoStateOrAutoOpen() = runTest {
        rig(); hello(); advanceTimeBy(1_000); hello(); advanceTimeBy(1_000); fake.sent.clear() // the plain settings go out twice in a row first (a missed clear is repaired), then a hello may skip
        hello(jitter = 3); advanceTimeBy(1_000)
        assertEquals("an identical pc_settings in the plain state is skipped inside two minutes (battery, 12 Dec 2026)", 0, count(Channels.SETTINGS))
        assertEquals("pc_wear is sent on EVERY hello again (P2-4)", 1, count(Channels.WEAR)); assertEquals(0, count(Channels.AUTO_OPEN))
        assertEquals("a no-change hello adds no pc_state", 0, count(Channels.STATE))
    }

    @Test fun settingsGoOutOnEveryHelloWhileAZoneIsInPlay() = runTest {
        val hub = rig(); hello()
        zoneEnforce = true; hub.zonesChanged(); runCurrent()
        fake.sent.clear()
        hello(); hello()
        assertEquals("with a zone in play pc_settings is repeated on every hello (the link never confirms delivery)", 2, count(Channels.SETTINGS))
        assertEquals("and so is pc_wear", 2, count(Channels.WEAR))
    }

    @Test fun plainStateHellosSkipIdenticalSettingsButWearStillGoesOut() = runTest {
        rig(); hello(); hello(); fake.sent.clear()
        hello(); hello()
        assertEquals("an identical pc_settings is skipped inside two minutes", 0, count(Channels.SETTINGS))
        assertEquals("pc_wear is unchanged: sent on every hello", 2, count(Channels.WEAR))
        advanceTimeBy(130_000); hello()
        assertEquals("after two minutes it is sent again", 1, count(Channels.SETTINGS))
    }

    @Test fun theFirstPlainSettingsAfterAZoneIsRepeatedByTheNextHelloBeforeAnySkip() = runTest {
        val hub = rig(); hello()
        zoneEnforce = true; hub.zonesChanged(); runCurrent()
        zoneEnforce = false; hub.zonesChanged(); runCurrent() // the clear: the SDK accepted it, the peer may never have applied it
        fake.sent.clear()
        hello(); hello(); hello()
        assertEquals("the clear was sent once by the zone change; the first hello repeats it, the next two skip", 1, count(Channels.SETTINGS))
        assertTrue("and the repeat carries the cleared flag", !settingsSent().last().zoneEnforce)
    }

    @Test fun sdkAcceptedZoneUpdateMissedByPeerRepairedByNextHello() = runTest {
        val hub = rig(); hello()
        zoneEnforce = true; hub.zonesChanged(); runCurrent() // the SDK accepted it; the peer never applied it (the fake does not deliver)
        fake.sent.clear()
        hello()
        assertTrue("the next hello repairs the zone flags", settingsSent().last().zoneEnforce)
    }

    @Test fun expiredAutoOpenMarkerDroppedNotReplayed() = runTest {
        val hub = rig(LinkState.MINIMISED, reopen = true)
        fake.setState(LinkState.CLOSED_ON_GLASSES); runCurrent()
        advanceTimeBy(8_300); assertEquals(1, fake.automaticCalls)
        fake.setState(LinkState.CONNECTING); fake.setState(LinkState.CONNECTED); runCurrent(); fake.sent.clear()
        hello()
        assertEquals("fresh marker is sent", 1, count(Channels.AUTO_OPEN))
        fake.sent.clear(); advanceTimeBy(1_000); hello()
        assertEquals("a fresh marker is sent again on the next hello (accepted-but-dropped is retried)", 1, count(Channels.AUTO_OPEN))
        advanceTimeBy(60_000); fake.sent.clear()
        hello()
        assertEquals("an expired marker is dropped", 0, count(Channels.AUTO_OPEN))
        hub.stop()
    }

    @Test fun tenQuietMinutesAddNoTransmissions() = runTest {
        rig(); hello(); fake.sent.clear()
        advanceTimeBy(9 * 60_000L)
        assertEquals(0, count(Channels.SETTINGS)); assertEquals(0, count(Channels.WEAR)); assertEquals(0, count(Channels.AUTO_OPEN))
    }

    @Test fun noWearEnvelopeWithoutALiveRoute() = runTest {
        failSends = false
        val hub = rig(LinkState.OFFLINE); fake.wearingFlow.value = null; runCurrent()
        fake.wearingFlow.value = true; runCurrent()
        assertEquals(0, count(Channels.WEAR))
        fake.setState(LinkState.MINIMISED); runCurrent()
        assertEquals("the pending value goes out once, with the first sequence", 1L, wearsSent().single().seq)
    }

    @Test fun aHudSessionResetIsAnsweredByTheNextHelloWithTheCurrentWear() = runTest {
        rig(); hello(); fake.sent.clear()
        hello()   // the HUD cleared its own wear state and said hello again: the phone-side session is unchanged
        assertEquals(1, count(Channels.WEAR)); assertEquals(true, wearsSent().single().worn)
    }

    @Test fun minimisedLinkStillGetsZoneAndWear() = runTest {
        rig(LinkState.MINIMISED); fake.sent.clear()
        hello()
        assertEquals(1, count(Channels.SETTINGS)); assertEquals(1, count(Channels.WEAR))
        zoneEnforce = true
        fake.sent.clear(); hello()
        assertTrue(settingsSent().last().zoneEnforce)
    }

    @Test fun failedSendRetriesWithoutTransition() = runTest {
        val hub = rig(); hello(); fake.sent.clear()
        failSends = true
        hub.updateSettings { it.copy(captureIntervalSec = 33) }; fake.wearingFlow.value = false; runCurrent()
        assertEquals(0, fake.sent.count { it.first == Channels.WEAR })
        failSends = false
        hello()
        assertEquals("the failed wear is retried at the next opportunity, no link transition", 1, count(Channels.WEAR))
        fake.sent.clear(); hello()
        assertEquals(1, count(Channels.WEAR)) // every hello answers with the wear again
    }

    @Test fun concurrentSettingsChangesLastWins() = runTest {
        val hub = rig(); fake.sent.clear()
        hub.updateSettings { it.copy(captureIntervalSec = 20) }
        hub.updateSettings { it.copy(captureIntervalSec = 40) }
        runCurrent()
        val seen = settingsSent().map { it.captureIntervalSec }
        assertEquals(40, seen.last())
    }

    @Test fun olderProjectionNeverDeliveredAfterNewer() = runTest {
        val hub = rig(); fake.sent.clear()
        repeat(5) { i -> hub.updateSettings { it.copy(captureIntervalSec = 10 + i) } }
        runCurrent()
        val seen = settingsSent().map { it.captureIntervalSec }
        assertEquals("every projection is built at its send, in order", seen.sorted(), seen)
        assertEquals(14, seen.last())
    }

    @Test fun retiredSessionReplayRebuildsEnvelope() = runTest {
        failSends = true
        rig(LinkState.OFFLINE)             // the wear value could not be sent: pending
        failSends = false; fake.sent.clear()
        fake.setState(LinkState.MINIMISED); runCurrent() // transition into a data-carrying state replays the latest value
        val first = wearsSent().single()
        fake.setState(LinkState.OFFLINE); runCurrent(); failSends = true
        fake.wearingFlow.value = false; runCurrent() // a change while down: pending again
        failSends = false; fake.sent.clear()
        fake.setState(LinkState.MINIMISED); runCurrent()
        val second = wearsSent().single()
        assertTrue("the replay is a fresh envelope of the new session", second.sessionNo > first.sessionNo && second.seq > first.seq)
        assertEquals(false, second.worn)
    }
}
