package com.rokid.context.work.frames.detect

import android.content.Context

/**
 * How long saved faces have been unreadable (v1.29). While some saved face cannot be read the names pass is BUSY (an enrolment that cannot be read may be in the photo). After [BOUND_MS] of the SAME set staying unreadable the pass
 * goes on with the readable people, CONFIDENT matches only, and deletes nothing. The timer lives in the `face_names` prefs (backup-excluded): the wall clock when the set first became non-empty and a hash of the sorted ids (opaque ids,
 * never names). It restarts when the set changes or the clock goes backwards, and is cleared when the set empties. A prefs failure never counts as "long enough": it stays BUSY.
 */
object UnknownFaces {
    const val BOUND_MS = 30 * 60_000L
    private const val SINCE = "unknown_since_ms"
    private const val SIG = "unknown_sig"
    private val lock = Any()

    private fun prefs(context: Context) = context.applicationContext.getSharedPreferences(FaceNames.PREFS, Context.MODE_PRIVATE)
    private fun hashOf(ids: Set<String>) = ids.sorted().hashCode().toString(16)

    /** Notes the current unreadable set ([unknown], from a roster read that otherwise succeeded) and says whether it has outlasted [BOUND_MS]. An empty set clears the timer. */
    fun degraded(context: Context, unknown: Set<String>, now: Long = System.currentTimeMillis()): Boolean = synchronized(lock) {
        runCatching {
            val p = prefs(context)
            if (unknown.isEmpty()) { if (p.contains(SINCE) || p.contains(SIG)) p.edit().remove(SINCE).remove(SIG).commit(); return@runCatching false }
            val sig = hashOf(unknown); val since = p.getLong(SINCE, -1L)
            if (p.getString(SIG, null) != sig || since < 0 || since > now) { p.edit().putLong(SINCE, now).putString(SIG, sig).commit(); return@runCatching false }
            now - since >= BOUND_MS
        }.getOrDefault(false)
    }

    /** The stored state only (nothing is started or cleared): whether the timer has run out. */
    fun isDegraded(context: Context, now: Long = System.currentTimeMillis()): Boolean = synchronized(lock) {
        runCatching { prefs(context).getLong(SINCE, -1L).let { it in 0..now && now - it >= BOUND_MS } }.getOrDefault(false)
    }

    /** Part of the names signature while degraded: the unknown set and the mode, so entering it restarts the pass once and the set clearing restarts it again. Empty when not degraded (the signature is then unchanged). */
    fun signaturePart(unknown: Set<String>, degraded: Boolean): String = if (degraded && unknown.isNotEmpty()) "u${hashOf(unknown)}d" else ""
}
