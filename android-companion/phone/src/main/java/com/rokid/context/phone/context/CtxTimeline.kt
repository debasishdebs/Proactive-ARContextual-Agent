package com.rokid.context.phone.context

import com.rokid.context.core.model.context.ContextDecision
import com.rokid.context.core.model.context.Evidence

/**
 * What the [ContextHub] tells the activity training timeline (design 2026-12-08). All calls come from the hub's actor and must be cheap and
 * must not block: the implementation checks "did anything change?" first and builds a record only when it writes one.
 */
interface CtxTimeline {
    /** After every evaluation (an evidence or the 10 s tick). [retained] is a live view valid only during the call; [force] = the engine was rebuilt. */
    fun evaluated(now: Long, d: ContextDecision, status: Map<String, SourceStatus>, applyToCapture: () -> Boolean, force: Boolean, retained: Collection<Evidence>)

    /** The hub's existing 10 s tick (no timer of its own): flush when the oldest buffered line is old enough. */
    fun tick()

    /**
     * Called on the hub's actor BEFORE it evaluates anything for the timeline, then [evaluated] follows for the same evaluation. Returns the wall time of the last Delete all of this process (0 = none):
     * evidence that was received or observed before it must not feed a later record (review2 P1-c). The recorder reads its admission stamp together with that boundary, so a wipe that lands after this
     * call makes the record stale instead of letting it through.
     */
    fun begin(): Long = 0L

    /** The context hub stopped: flush and start over at the next evaluation. */
    fun stopped()

    /**
     * Orderly stop only (review2 P2-a): called LAST in the hub's shutdown, suspends until the buffered lines are on disk (the disk work runs on IO, never on the caller's thread). A process that dies instead of stopping loses
     * at most the buffered and in-flight batch (about 60 s of records): best effort by design, no timer or wake lock is added to avoid it.
     */
    suspend fun flushOnStop() {}

    /** The user's fusion thresholds were applied (the `meta` record of the next day file carries the hash). */
    fun fusionApplied(hash: String)
}
