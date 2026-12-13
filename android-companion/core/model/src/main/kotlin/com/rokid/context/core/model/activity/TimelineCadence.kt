package com.rokid.context.core.model.activity

/**
 * Decides when the hub writes a `ctx` record, without any timer: it is asked at every evaluation (an evidence or the existing 10 s tick).
 * A committed-state change is always written; other changes (candidate, reason set, source status) at most one per [minChangeGapMs];
 * a quiet period of [tickMs] writes a `tick`. Not thread-safe: the hub's actor only.
 */
class TimelineCadence(private val minChangeGapMs: Long = 5_000, private val tickMs: Long = 60_000) {
    /** What a `ctx` record's change check compares. */
    data class Key(val st: String, val cand: String, val reasons: Set<String>, val src: Map<String, String>)

    private var last: Key? = null
    private var lastWriteAt = 0L

    /** The `why` word to write now, or null = write nothing. A write is recorded here. */
    fun decide(now: Long, key: Key, force: Boolean): String? {
        val prev = last
        val why = when {
            prev == null -> "start"
            force -> "rebuild"
            key.st != prev.st -> "change"
            key != prev && now - lastWriteAt >= minChangeGapMs -> "change"
            now - lastWriteAt >= tickMs -> "tick"
            else -> return null
        }
        last = key; lastWriteAt = now
        return why
    }

    /** The hub stopped: the next evaluation writes `start` again. */
    fun reset() { last = null; lastWriteAt = 0L }
}
