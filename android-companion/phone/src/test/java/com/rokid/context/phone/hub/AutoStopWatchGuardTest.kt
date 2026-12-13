package com.rokid.context.phone.hub

import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.content.Context
import android.content.Intent
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** WP-D2: the watch-trigger guard. FAIL-OPEN: only an OBSERVED glasses disconnect (DOWN) denies a `kind=watch` start; ACL starts and the scheduled process-start wake are unchanged. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class AutoStopWatchGuardTest {
    private val app: Context = ApplicationProvider.getApplicationContext()
    private val min = 60_000L
    private val t0 = 10_000 * min
    private val up = WakeInputs(exempt = false, minutes = 20, linkAllowed = true, serviceRunning = false)
    private val down = up.copy(glassesAclUp = false)
    private val stopped = AutoStopSnapshot(autoStoppedAtMs = 1L, reason = BackgroundPolicy.Away.NOT_WORN, wakeStep = 3, nextWakeAtMs = t0 + 240 * min)
    private val glasses = "AA:BB:CC:00:00:01"
    private val savedSeams = Pair(GlassesAclReceiver.pairedAddress, GlassesAclReceiver.submit)

    @Before fun setUp() { GlassesPresence.resetForTest() }
    @After fun tearDown() { GlassesPresence.resetForTest(); GlassesAclReceiver.pairedAddress = savedSeams.first; GlassesAclReceiver.submit = savedSeams.second }

    private fun trig(kind: String, snap: AutoStopSnapshot, w: WakeInputs?, now: Long = t0) =
        AutoStopMachine.reduce(AutoStopState(saved = snap, wake = w), AutoStopEvent.GlassesNearby(kind, w), now)
    private fun starts(r: Transition<AutoStopState, AutoStopEvent, AutoStopEffect>) = r.effects.filterIsInstance<AutoStopEffect.StartWake>()
    private fun decision(r: Transition<AutoStopState, AutoStopEvent, AutoStopEffect>) =
        r.effects.filterIsInstance<AutoStopEffect.Log>().firstOrNull { it.line == AutoStopEffect.Line.TRIGGER_DECISION }?.via

    @Test fun watchTriggerDeniedWhenGlassesAbsent() {
        val r = trig("watch", stopped, down)
        assertTrue(starts(r).isEmpty()); assertEquals("kind=watch decision=denied reason=glasses_absent", decision(r))
    }

    @Test fun watchTriggerAllowedWhenAclUp() {
        val r = trig("watch", stopped, up)
        assertEquals(1, starts(r).size); assertEquals("kind=watch decision=allowed reason=ok starts_last_hour=1", decision(r))
    }

    @Test fun aclTriggerUnaffected() {
        val r = trig("acl", stopped, down)
        assertEquals("an ACL connect starts whatever the presence flag says", 1, starts(r).size)
    }

    @Test fun denialDoesNotTouchLadder() {
        val r = trig("watch", stopped, down)
        assertEquals(stopped.wakeStep, r.state.saved.wakeStep); assertEquals(stopped.nextWakeAtMs, r.state.saved.nextWakeAtMs)
        assertFalse(r.state.saved.wakeProbe); assertTrue(r.state.saved.triggerStartsAtMs.isEmpty())
    }

    @Test fun watchThenCallDeferralThenAclDisconnectThenRetryStaysDenied() {
        val call = trig("watch", stopped, up.copy(callIdle = false))
        assertEquals(t0, call.state.saved.nearbyPendingAtMs); assertTrue("the deferral keeps its kind", call.state.saved.nearbyPendingWatch)
        // the glasses disconnect while the request waits; the call ends; the persisted deferral is retried at a process start
        val retry = AutoStopMachine.reduce(call.state, AutoStopEvent.ProcessStarted("process start", down), t0 + 20_000)
        assertTrue("denied: no nearby start", starts(retry).none { it.nearby })
        assertEquals(0L, retry.state.saved.nearbyPendingAtMs); assertFalse(retry.state.saved.nearbyPendingWatch)
    }

    @Test fun deniedPersistedWatchDeferralStillClaimsDueWake() {
        val due = stopped.copy(nextWakeAtMs = t0 - 1, nearbyPendingAtMs = t0 - 10_000, nearbyPendingWatch = true)
        val r = AutoStopMachine.reduce(AutoStopState(saved = due, wake = down.copy(exempt = true)), AutoStopEvent.ProcessStarted("process start", down.copy(exempt = true)), t0)
        val s = starts(r).single()
        assertEquals("the due scheduled wake starts the hub", "process start", s.via); assertFalse(s.nearby)
    }

    @Test fun aPersistedAclDeferralIsNotAffectedByTheWatchGuard() {
        val pend = stopped.copy(nearbyPendingAtMs = t0 - 10_000, nearbyPendingWatch = false)
        val r = AutoStopMachine.reduce(AutoStopState(saved = pend, wake = down), AutoStopEvent.ProcessStarted("process start", down), t0)
        assertTrue(starts(r).single().nearby)
    }

    @Test fun coldWatchDeliveryWithDueProcessStartWake() {
        val w = down.copy(exempt = true)
        val due = stopped.copy(nextWakeAtMs = t0 - 1)
        val process = AutoStopMachine.reduce(AutoStopState(saved = due, wake = w), AutoStopEvent.ProcessStarted("process start", w), t0)
        assertEquals("the process-start wake governs: it starts the hub", 1, starts(process).size)
        val watch = AutoStopMachine.reduce(AutoStopState(saved = due, wake = w), AutoStopEvent.GlassesNearby("watch", w), t0)
        assertTrue("and the watch submission alone is denied", starts(watch).isEmpty())
    }

    @Test fun alreadyConnectedGlassesAtColdStartIsUnknownAndAllowed() {
        assertEquals(GlassesPresence.Link.UNKNOWN, GlassesPresence.state)
        assertTrue(GlassesPresence.aclUp())
        assertEquals(1, starts(trig("watch", stopped, up.copy(glassesAclUp = GlassesPresence.aclUp()))).size)
    }

    @Test fun errorBehaviourIsUnknown() {
        GlassesPresence.onAclDisconnected(); assertFalse(GlassesPresence.aclUp())
        GlassesPresence.onAmbiguous(); assertEquals(GlassesPresence.Link.UNKNOWN, GlassesPresence.state); assertTrue(GlassesPresence.aclUp())
    }

    @Test fun pairingReplacedOrUnpaired() {
        GlassesPresence.onAclConnected(); GlassesPresence.onUnpaired(); assertFalse("a rejected pairing is an observed absence", GlassesPresence.aclUp())
        GlassesPresence.onPairingReplaced(); assertTrue("a replaced pairing forgets the old observation", GlassesPresence.aclUp())
    }

    @Test fun bluetoothOff() {
        GlassesPresence.onAclConnected()
        GlassesPresence.onAdapterState(BluetoothAdapter.STATE_OFF); assertFalse(GlassesPresence.aclUp())
        GlassesPresence.onAdapterState(BluetoothAdapter.STATE_ON)
        assertEquals("turning on proves nothing: unknown, fail-open", GlassesPresence.Link.UNKNOWN, GlassesPresence.state)
        GlassesPresence.onAdapterState(BluetoothAdapter.ERROR); assertTrue("an unreadable state is unknown", GlassesPresence.aclUp())
    }

    @Test fun aDelayedDisconnectNeverOverwritesANewerConnect() {
        val disconnectSeq = GlassesPresence.nextSeq() // the disconnect broadcast arrived first ...
        val connectSeq = GlassesPresence.nextSeq()    // ... then the connect
        GlassesPresence.onAclConnected(connectSeq)
        GlassesPresence.onAclDisconnected(disconnectSeq) // its worker runs late
        assertEquals(GlassesPresence.Link.UP, GlassesPresence.state)
        val d2 = GlassesPresence.nextSeq(); val c2 = GlassesPresence.nextSeq()
        GlassesPresence.onAclDisconnected(d2); assertFalse(GlassesPresence.aclUp()); GlassesPresence.onAclConnected(c2); assertTrue(GlassesPresence.aclUp())
    }

    @Test fun theProductionPairingPathFeedsThePresence() {
        com.rokid.context.link.CxrGlassesLink.pairingListener = { c -> if (c == com.rokid.context.link.PairingChange.UNPAIRED) GlassesPresence.onUnpaired() else GlassesPresence.onPairingReplaced() }
        try {
            GlassesPresence.onAclConnected()
            com.rokid.context.link.CxrGlassesLink.pairingListener!!.invoke(com.rokid.context.link.PairingChange.UNPAIRED); assertFalse(GlassesPresence.aclUp())
            com.rokid.context.link.CxrGlassesLink.pairingListener!!.invoke(com.rokid.context.link.PairingChange.REPLACED); assertEquals(GlassesPresence.Link.UNKNOWN, GlassesPresence.state)
        } finally { com.rokid.context.link.CxrGlassesLink.pairingListener = null }
    }

    @Test fun theReceiverTracksTheConnectAndTheDisconnectOfThePairedGlassesOnly() {
        fun fire(action: String, address: String) {
            val latch = CountDownLatch(1)
            GlassesAclReceiver.pairedAddress = { glasses }; GlassesAclReceiver.submit = { latch.countDown() }
            GlassesAclReceiver().onReceive(app, Intent(action).putExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothAdapter.getDefaultAdapter().getRemoteDevice(address)))
            latch.await(300, TimeUnit.MILLISECONDS); Thread.sleep(150)
        }
        fire(BluetoothDevice.ACTION_ACL_CONNECTED, glasses); assertEquals(GlassesPresence.Link.UP, GlassesPresence.state)
        fire(BluetoothDevice.ACTION_ACL_DISCONNECTED, "AA:BB:CC:00:00:02"); assertEquals("another device's disconnect is ignored", GlassesPresence.Link.UP, GlassesPresence.state)
        fire(BluetoothDevice.ACTION_ACL_DISCONNECTED, glasses); assertEquals(GlassesPresence.Link.DOWN, GlassesPresence.state)
    }

    @Test fun theLastMomentRecheckRefusesAWatchStartAfterADisconnect() {
        val started = java.util.concurrent.atomic.AtomicInteger()
        var present = true
        val before = stopped.copy(nearbyPendingAtMs = 0L)
        val store = InMemoryAutoStopStore(before)
        val engine = AutoStopEngine(store, { t0 }, SerialStateMachine.DIRECT, { up.copy(glassesAclUp = present) }, { started.incrementAndGet(); true }, {}, { }, { },
            hubStart = object : HubStartGate { override fun dueInMs(nowMs: Long) = 0L; override fun record(nowMs: Long) = true; override fun callIdle() = true.also { present = false } })
        val reply = kotlinx.coroutines.runBlocking { engine.submit(AutoStopEvent.GlassesNearby("watch")).await() } as AutoStopClaimed
        assertEquals("the glasses went away between the decision and the start", 0, started.get()); assertEquals(AutoStopWake.Claim.NONE, reply.claim)
        val after = engine.machine.state()!!
        assertEquals("ladder step restored", before.wakeStep, after.saved.wakeStep); assertEquals("next rung restored", before.nextWakeAtMs, after.saved.nextWakeAtMs)
        assertEquals("quota slot returned", before.triggerStartsAtMs, after.saved.triggerStartsAtMs); assertFalse("probe restored", after.saved.wakeProbe)
        assertEquals("deferral restored", before.nearbyPendingAtMs, after.saved.nearbyPendingAtMs); assertEquals(null, after.claim)
    }

    @Test fun aLateDenialKeepsAPreExistingDeferral() {
        val pend = stopped.copy(nearbyPendingAtMs = t0 - 5_000, nearbyPendingWatch = true)
        val claimed = AutoStopMachine.reduce(AutoStopState(saved = pend, wake = up), AutoStopEvent.GlassesNearby("watch", up), t0)
        val denied = AutoStopMachine.reduce(claimed.state, AutoStopEvent.NearbyDeniedLate, t0 + 1)
        assertEquals(pend.nearbyPendingAtMs, denied.state.saved.nearbyPendingAtMs); assertTrue(denied.state.saved.nearbyPendingWatch)
        assertEquals(pend.wakeStep, denied.state.saved.wakeStep); assertTrue(denied.state.saved.triggerStartsAtMs.isEmpty())
    }

    @Test fun manifestDeclaresDisconnected() {
        val m = File("src/main/AndroidManifest.xml").readText()
        assertTrue(m.contains("android.bluetooth.device.action.ACL_DISCONNECTED"))
        assertTrue(m.contains("android.bluetooth.device.action.ACL_CONNECTED"))
        assertFalse("the adapter state is a runtime receiver, not a manifest one", m.contains("adapter.action.STATE_CHANGED"))
    }

    @Test fun theSnapshotKeepsTheDeferralKindAcrossTheStore() {
        val store = PrefsAutoStopStore { app.getSharedPreferences("hub_auto_stop_test_watchkind", Context.MODE_PRIVATE) }
        store.save(AutoStopSnapshot(nearbyPendingAtMs = 7L, nearbyPendingWatch = true)); assertTrue(store.load().nearbyPendingWatch)
        store.save(AutoStopSnapshot()); assertFalse(store.load().nearbyPendingWatch)
    }
}
