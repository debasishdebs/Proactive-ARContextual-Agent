package com.rokid.context.phone.activity

import com.rokid.context.activity.TimelineStore
import com.rokid.context.core.model.FrameMeta
import com.rokid.context.core.model.MarkRef
import com.rokid.context.core.model.MotionHint
import com.rokid.context.core.model.PauseRecord
import com.rokid.context.core.model.activity.ContextInputs
import com.rokid.context.core.model.activity.CtxRecord
import com.rokid.context.core.model.activity.FrameCtx
import com.rokid.context.core.model.activity.FrameRecord
import com.rokid.context.core.model.activity.GlBlock
import com.rokid.context.core.model.activity.HintRecord
import com.rokid.context.core.model.activity.MetaRecord
import com.rokid.context.core.model.activity.PhBlock
import com.rokid.context.core.model.activity.SessRecord
import com.rokid.context.core.model.activity.TimelineCadence
import com.rokid.context.core.model.activity.TimelineEncoder
import com.rokid.context.core.model.activity.TimelineRecord
import com.rokid.context.core.model.activity.TimelineSchema
import com.rokid.context.core.model.context.ContextDecision
import com.rokid.context.core.model.context.Evidence
import com.rokid.context.phone.context.CtxTimeline
import com.rokid.context.phone.context.SourceStatus

/** The phone's own signals; read only when a record is written (never per frame beyond the cache). */
fun interface PhoneSignalReader { fun read(): PhBlock }

/**
 * Turns hub events into timeline records and hands the lines to the [store] (design 2026-12-08, C3). No timers, no polling: every call is made by an event
 * that already happens (an evaluation, a hint, a frame, a link change). The expensive parts (the per-source inputs, the phone signals) are built only when
 * a record is actually written, and the phone signals are cached for [PHONE_TTL_MS].
 */
class TimelineRecorder(
    private val store: TimelineStore,
    private val phoneReader: PhoneSignalReader,
    private val appVersion: String,
    private val clock: () -> Long = System::currentTimeMillis,
    private val offsetMin: (Long) -> Int = { ts -> java.util.TimeZone.getDefault().getOffset(ts) / 60_000 },
    /** MONOTONIC milliseconds (elapsed realtime) for every cache lifetime; [clock] is wall time for record timestamps only. */
    private val mono: () -> Long = TimelineStore::monoNow,
) : CtxTimeline {
    /** The glasses block: set by the hub (it owns link, wear, battery and pauses). */
    @Volatile var gl: () -> GlBlock = { GlBlock.EMPTY }

    private val cadence = TimelineCadence()
    private var cadenceEpoch = 0L
    @Volatile private var fusionHash = "default"
    @Volatile private var glassesHash: String? = null

    private class LastDecision(val d: ContextDecision, val at: Long)
    @Volatile private var last: LastDecision? = null
    @Volatile private var decisionEpoch = 0L

    // cached status strings (the hub publishes one map object per change)
    private var statusRef: Map<String, SourceStatus>? = null
    private var statusStrings: Map<String, String> = emptyMap()

    /** The UTC offset at record time [ts], resolved from the zone rules for EACH record (review2 P2-b): a DST transition or a zone change moves the next record at once; no cached sample. */
    private fun tz(ts: Long): Int = offsetMin(ts)

    private var phAt = Long.MIN_VALUE
    private var phEpoch = 0L
    private var phVal = PhBlock(null, null, null, null, null, null)
    private var lastChg: Boolean? = null
    /** A Delete all happened since the cache was filled: nothing derived before it may be written into a record started after it (P1-2). */
    private fun phoneNow(now: Long, st: TimelineStore.Stamp): PhBlock {
        synchronized(this) {
            if (st.epoch != phEpoch) { phAt = Long.MIN_VALUE; phVal = PhBlock(null, null, null, null, null, null); lastChg = null; phEpoch = st.epoch }
            val m = mono() // the cache lives on the monotonic clock: neither the event's wall time nor the dispatcher that captured it matters
            if (m - phAt !in 0..PHONE_TTL_MS) {
                phVal = try { phoneReader.read() } catch (e: Exception) { PhBlock(null, null, null, null, null, null) } // a failed read is UNKNOWN, never the previous sample extended
                phAt = m
                val c = phVal.chg
                val prev = lastChg
                if (c != null && prev != null && c != prev) sess(if (c) "phone_chg_on" else "phone_chg_off")
                if (c != null) lastChg = c
            }
            return phVal
        }
    }

    init { store.metaLine = { ts, tzMin -> TimelineEncoder.encode(MetaRecord(appVersion.takeIf { TimelineSchema.APP.matches(it) } ?: "unknown", fusionHash, glassesHash), ts, tzMin) } }


    /** [st] was read BEFORE the record's inputs were gathered (the store refuses it when a Delete all happened since). */
    private fun write(r: TimelineRecord, ts: Long, st: TimelineStore.Stamp) {
        val tzMin = tz(ts)
        val line = TimelineEncoder.encode(r, ts, tzMin)
        if (line == null) store.noteInvalid() else store.add(ts, tzMin, line, st)
    }

    // ---- ctx

    /** The stamp [begin] read for the evaluation in progress (the hub's actor calls both, in order, on one thread). */
    @Volatile private var began: TimelineStore.Stamp? = null
    override fun begin(): Long { val st = store.stamp(); began = st; return st.wipedAt }

    override fun evaluated(now: Long, d: ContextDecision, status: Map<String, SourceStatus>, applyToCapture: () -> Boolean, force: Boolean, retained: Collection<Evidence>) {
        val st = began ?: store.stamp(); began = null
        if (st.epoch != cadenceEpoch) { cadence.reset(); cadenceEpoch = st.epoch; last = null }
        last = LastDecision(d, now); decisionEpoch = st.epoch
        if (status !== statusRef) { statusRef = status; statusStrings = status.mapValues { it.value.name } }
        val key = TimelineCadence.Key(d.state.name, d.candidate.name, d.reasons.mapTo(HashSet()) { it.name }, statusStrings)
        val why = cadence.decide(now, key, force) ?: return
        // evidence retained by the hub from before the last Delete all is not part of any later record
        val floor = st.wipedAt
        val evidence = if (floor > 0L) retained.filter { it.atMs >= floor } else retained
        write(
            CtxRecord(
                why, d.state.name, d.candidate.name, d.confidence.coerceIn(0f, 1f), d.sinceMs, d.reasons.map { it.name }.sorted(), d.pDriver, d.vehicleSuspected, applyToCapture(),
                statusStrings, ContextInputs.of(evidence, now), phoneNow(now, st), gl(),
            ),
            now, st,
        )
    }

    override suspend fun flushOnStop() { kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { store.flush() } }

    override fun tick() = store.tick()
    override fun stopped() { cadence.reset(); store.requestFlush() } // the write itself runs on the store's IO drain
    override fun fusionApplied(hash: String) { fusionHash = hash.takeIf { TimelineSchema.HASH.matches(it) } ?: "default" }

    // ---- frame / hint / sess

    /** A frame is durable (FrameIngestor). [capturedAtPhoneMs] is the capture time on the phone clock; null (a resend completing a receipt) records nothing. */
    fun frame(meta: FrameMeta, capturedAtPhoneMs: Long?, rxMs: Long) {
        if (capturedAtPhoneMs == null) return
        val st = store.stamp()
        val now = rxMs
        val l = last?.takeIf { st.epoch == decisionEpoch }
        val ctx = l?.let { FrameCtx(it.d.state.name, it.d.candidate.name, it.d.confidence.coerceIn(0f, 1f), it.d.reasons.map { r -> r.name }.sorted(), (now - it.at).coerceAtLeast(0)) }
        write(
            FrameRecord(
                meta.frameId, capturedAtPhoneMs, meta.sessionId, meta.sampleSeq, meta.motion.name, meta.dwell, meta.blur, meta.luma, meta.batteryPct, meta.width,
                MarkRef.isValid(meta.markRef ?: ""), ctx, phoneNow(now, st), gl(),
            ),
            now, st,
        )
    }

    fun hint(h: MotionHint, sameSession: Boolean) {
        val st = store.stamp()
        glassesHash = h.classifierHash?.takeIf { TimelineSchema.HASH.matches(it) } ?: glassesHash
        write(HintRecord(h.state.name, h.stillFrac5m, h.wearEst, h.classifierHash, sameSession), clock(), st)
    }

    fun sess(ev: String, po: List<String>? = null) { val st = store.stamp(); write(SessRecord(ev, po), clock(), st) }

    private var lastWorn: Boolean? = null
    private var wornSeen = false
    /** The Rokid SDK wear state (null = unknown): one record per change. */
    fun wear(w: Boolean?) {
        if (wornSeen && w == lastWorn) return
        wornSeen = true; lastWorn = w
        sess(when (w) { true -> "worn"; false -> "unworn"; null -> "wear_unknown" })
    }

    private var paused: Boolean? = null
    /** The active pauses after a refresh: a record when capture goes from running to paused (with the origins) or back. */
    fun pauses(active: List<PauseRecord>) {
        val now = active.isNotEmpty()
        val prev = paused
        paused = now
        if (prev == null || prev == now) return
        sess(if (now) "paused" else "resumed", if (now) active.map { it.origin.name }.distinct().sorted() else null)
    }

    companion object {
        const val PHONE_TTL_MS = 30_000L
    }
}
