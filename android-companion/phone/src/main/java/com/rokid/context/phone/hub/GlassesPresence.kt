package com.rokid.context.phone.hub

import android.bluetooth.BluetoothAdapter
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import java.util.concurrent.atomic.AtomicLong

/**
 * WP-D2: whether the paired glasses are known to be away, for the watch-trigger guard ONLY. FAIL-OPEN and 3-valued, in memory, never persisted:
 * UP = a glasses connect (ACL, or the hub's own link carrying data); DOWN = an OBSERVED disconnect with no later connect (ACL disconnect, Bluetooth off, a rejected pairing);
 * UNKNOWN = a process start, an error, an unreadable value, a changed pairing identity or any ambiguity. Only DOWN denies a `kind=watch` start.
 * No platform connectivity query (the per-device `isConnected` needs API 36.1; this app is minSdk 29) and bonded is never used as presence.
 *
 * ORDER: every update carries the receipt sequence of its event ([nextSeq], taken when the broadcast arrived, not when its worker ran): an update older than one already applied is dropped,
 * so a delayed ACL_DISCONNECTED worker can never overwrite a newer connect.
 */
object GlassesPresence {
    enum class Link { UNKNOWN, UP, DOWN }

    @Volatile var state: Link = Link.UNKNOWN
        private set
    private val seqGen = AtomicLong(0)
    private var lastApplied = 0L

    /** The receipt sequence of an event: take it as soon as the event arrives. */
    fun nextSeq(): Long = seqGen.incrementAndGet()

    @Synchronized private fun apply(seq: Long, s: Link) { if (seq < lastApplied) return; lastApplied = seq; state = s }

    /** The value of [WakeInputs.glassesAclUp]: false ONLY while an observed disconnect stands. */
    fun aclUp(): Boolean = state != Link.DOWN

    fun onAclConnected(seq: Long = nextSeq()) = apply(seq, Link.UP)
    fun onAclDisconnected(seq: Long = nextSeq()) = apply(seq, Link.DOWN)
    /** The hub's glasses link carries data (CONNECTED or minimised): the glasses are there. A link that does not carry data says nothing. */
    fun onHubLink(carriesData: Boolean, seq: Long = nextSeq()) { if (carriesData) apply(seq, Link.UP) }
    fun onBluetoothOff(seq: Long = nextSeq()) = apply(seq, Link.DOWN)
    fun onUnpaired(seq: Long = nextSeq()) = apply(seq, Link.DOWN)
    /** The pairing or the bonded glasses identity changed: the old observations no longer apply. */
    fun onPairingReplaced(seq: Long = nextSeq()) = apply(seq, Link.UNKNOWN)
    /** An error, an unreadable value or any ambiguity. */
    fun onAmbiguous(seq: Long = nextSeq()) = apply(seq, Link.UNKNOWN)

    /** One Bluetooth adapter-state change: OFF = DOWN; ON, a state in between or an unreadable one = UNKNOWN (never a guess of presence). */
    fun onAdapterState(state: Int, seq: Long = nextSeq()) {
        when (state) {
            BluetoothAdapter.STATE_OFF, BluetoothAdapter.STATE_TURNING_OFF -> onBluetoothOff(seq)
            else -> onAmbiguous(seq)
        }
    }

    @Volatile private var registered = false

    /** Registered at runtime for the process lifetime (the adapter-state broadcast is not delivered to a manifest receiver on recent Android). Idempotent; never throws. */
    fun registerAdapterReceiver(app: Context) {
        if (registered) return
        runCatching {
            app.applicationContext.registerReceiver(object : BroadcastReceiver() {
                override fun onReceive(context: Context, intent: Intent) {
                    if (intent.action != BluetoothAdapter.ACTION_STATE_CHANGED) return
                    onAdapterState(intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR))
                }
            }, IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED))
            registered = true
        }
    }

    internal fun resetForTest() { state = Link.UNKNOWN; synchronized(this) { lastApplied = 0L } }
}
