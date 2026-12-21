package com.rokid.context.work.frames.detect

import android.content.Context
import android.content.SharedPreferences
import com.rokid.context.ai.detect.EnrolledPerson

/**
 * How long saved faces have been unreadable (v1.29). While some saved face cannot be read the names pass is BUSY (an enrolment that cannot be read may be in the photo). After [BOUND_MS] of the SAME set staying unreadable the
 * pass goes on in DEGRADED mode with the readable people under a stricter bar (see `FaceMatcher.DEGRADED_MIN_SCORE`), writes `deg:1` notes only, and deletes nothing.
 *
 * Time is MONOTONIC (elapsed realtime plus the boot count): the wall clock is never read, so changing the clock cannot open the gate; a reboot or an elapsed value that went backwards restarts the timer. The state lives in the
 * `face_names` prefs (backup-excluded) and holds opaque ids and hashes only, never names. Every prefs write is checked: a failed write is "not long enough", and a failed CLEAR marks the stored timer untrusted (it is
 * restarted, never reused, on the next look). Once degraded it stays degraded (latched) until the set has been empty for [HYSTERESIS_MS], so a flickering face cannot restart the library scan again and again.
 */
object UnknownFaces {
    const val BOUND_MS = 30 * 60_000L
    const val HYSTERESIS_MS = 10 * 60_000L
    private const val SINCE = "unknown_since_el"
    private const val BOOT = "unknown_boot"
    private const val SIG = "unknown_sig"
    private const val LATCH = "unknown_latched"
    private const val LATCH_SIG = "unknown_latch_sig"
    private const val LATCH_IDS = "unknown_latch_ids"
    private const val EMPTY = "unknown_empty_el"
    private const val CLEAN = "names_roster_sig"
    private val lock = Any()
    /** A clear that failed: the stored timer may be stale, so it is restarted instead of trusted. */
    @Volatile private var untrusted = false
    /** A test seam for failure injection. */
    @Volatile internal var prefsOverride: ((Context) -> SharedPreferences)? = null

    private fun prefs(context: Context): SharedPreferences = prefsOverride?.invoke(context) ?: context.applicationContext.getSharedPreferences(FaceNames.PREFS, Context.MODE_PRIVATE)
    private fun hashOf(ids: Set<String>) = ids.sorted().hashCode().toString(16)
    private fun bootId(context: Context): Int = runCatching { android.provider.Settings.Global.getInt(context.applicationContext.contentResolver, "boot_count", -1) }.getOrDefault(-1)

    /** Notes the current unreadable set ([unknown], from a roster read that otherwise succeeded) and says whether the pass is in degraded mode. An empty set clears the timer at once (the latch only after [HYSTERESIS_MS]). */
    fun degraded(context: Context, unknown: Set<String>, now: Long = android.os.SystemClock.elapsedRealtime(), boot: Int = bootId(context)): Boolean = synchronized(lock) {
        runCatching { observe(prefs(context), unknown, now, boot) }.getOrDefault(false)
    }

    private fun observe(p: SharedPreferences, unknown: Set<String>, now: Long, boot: Int): Boolean {
        val latched = p.getBoolean(LATCH, false)
        val sameBoot = p.getInt(BOOT, -2) == boot
        if (unknown.isEmpty()) {
            if (latched) {
                val es = p.getLong(EMPTY, -1L)
                if (untrusted || es < 0 || !sameBoot || now < es) { untrusted = !p.edit().putLong(EMPTY, now).putInt(BOOT, boot).commit(); return true }
                if (now - es >= HYSTERESIS_MS) return !p.edit().remove(LATCH).remove(LATCH_SIG).remove(LATCH_IDS).remove(EMPTY).remove(SINCE).remove(SIG).commit()     // a failed clear stays strict
                return true
            }
            if (p.contains(SINCE) || p.contains(SIG)) untrusted = !p.edit().remove(SINCE).remove(SIG).commit()
            return false
        }
        if (latched) {
            if (p.contains(EMPTY) || untrusted) untrusted = !p.edit().remove(EMPTY).commit()
            return true
        }
        val sig = hashOf(unknown); val since = p.getLong(SINCE, -1L)
        if (untrusted || p.getString(SIG, null) != sig || since < 0 || !sameBoot || now < since) {
            untrusted = !p.edit().putLong(SINCE, now).putString(SIG, sig).putInt(BOOT, boot).commit()
            return false
        }
        if (now - since < BOUND_MS) return false
        return p.edit().putBoolean(LATCH, true).putString(LATCH_SIG, sig).putStringSet(LATCH_IDS, unknown.toSet()).remove(EMPTY).commit()     // a failed write is "not long enough"
    }

    /** The stored mode only (nothing is started or cleared). A failed read is STRICT: it never means normal matching. */
    fun isDegraded(context: Context): Boolean = synchronized(lock) { runCatching { prefs(context).getBoolean(LATCH, false) }.getOrDefault(true) }

    /** The mode part of the names signature: empty unless degraded, then the hash of the set that was unreadable when the mode began (it does not move while the mode lasts). */
    fun modePart(context: Context): String = synchronized(lock) {
        runCatching { val p = prefs(context); if (p.getBoolean(LATCH, false)) "u${p.getString(LATCH_SIG, "")}d" else "" }.getOrDefault("u?d")
    }

    private fun latchedIds(context: Context): Set<String> = runCatching { prefs(context).getStringSet(LATCH_IDS, emptySet()).orEmpty().toSet() }.getOrDefault(emptySet())

    /**
     * The roster part of the names signature. Clean: the people as enrolled (remembered while nothing is unreadable). Paused (some unreadable, not yet degraded): the LAST clean value, so the pause neither restarts the pass
     * nor depends on the readable people. Degraded: the readable people without the ones that were unreadable when the mode began, so a face flickering back does not move it.
     */
    fun rosterSignature(context: Context, people: List<EnrolledPerson>, unknown: Set<String>, degraded: Boolean): String {
        if (degraded) return FaceNames.signature(people.filter { it.id !in latchedIds(context) })
        val now = FaceNames.signature(people)
        val p = runCatching { prefs(context) }.getOrNull() ?: return now
        if (unknown.isEmpty()) { runCatching { if (p.getString(CLEAN, null) != now) p.edit().putString(CLEAN, now).commit() }; return now }
        return runCatching { p.getString(CLEAN, null) }.getOrNull() ?: now
    }

    internal fun resetForTests() { untrusted = false; prefsOverride = null }
}
