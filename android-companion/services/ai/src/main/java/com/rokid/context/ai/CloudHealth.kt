package com.rokid.context.ai

import com.rokid.context.core.log.PcLog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * Is the CLOUD model answering? Fed by [ModelRouter] after every production role call to a remote deployment; read by the phone's Home banner ("Cloud model not responding").
 *
 * What counts: a typed answer from the provider that says it is unwell: 429 (rate limit), 5xx, 401/403 (key rejected), 408 (timed out). What does not: a per-photo or per-request
 * rejection (400, 404, 422), a data-saver or privacy block, a forgotten photo, a cancellation, and raw network errors (airplane mode, Wi-Fi off and a slow upload say nothing
 * about the provider). The Test Bed, the endpoint Test button and on-device or LAN models never report here.
 *
 * Every deployment (endpoint + model, in memory only) is judged on its own, so a healthy fallback cannot hide a primary that fails every call; the banner shows the newest failing
 * one. A deployment is failing once at least [MIN_FAILURES] of its last [RECENT] calls failed and they are a majority; it stays failing through a tie and clears only when its
 * recent successes are a strict majority. The UI hides a snapshot nobody refreshed for [STALE_MS]. Counts, times and an enum: no text, no ids.
 */
object CloudHealth {
    enum class Kind { RATE_LIMIT, SERVER, AUTH, TIMEOUT }

    /** [sinceMs] = the first failure of this episode; [failed] of [total] calls in the last [WINDOW_MS]; [lastMs] = the newest failure. */
    data class Snapshot(val kind: Kind, val sinceMs: Long, val lastMs: Long, val failed: Int, val total: Int)

    const val WINDOW_MS = 20 * 60_000L
    const val STALE_MS = 30 * 60_000L
    const val RECENT = 10
    const val MIN_FAILURES = 5
    private const val TAG = "CloudHealth"

    private class Event(val atMs: Long, val kind: Kind?) // kind == null: a success

    /** One deployment's story. Guarded by [lock]. */
    private class Track {
        val events = ArrayList<Event>()
        var failing: Snapshot? = null
        var episodeStartMs = 0L
        var lastClearMs = 0L
    }

    private val lock = Any()
    private val tracks = HashMap<String, Track>()
    private val _state = MutableStateFlow<Snapshot?>(null)
    val state: StateFlow<Snapshot?> = _state

    fun success(key: String, nowMs: Long = System.currentTimeMillis()) = add(key, Event(nowMs, null), nowMs)

    /** Records [t] for deployment [key] when it is the provider being unwell; anything else is ignored. */
    fun failure(key: String, t: Throwable, nowMs: Long = System.currentTimeMillis()) {
        val kind = classify(t) ?: return
        add(key, Event(nowMs, kind), nowMs)
    }

    fun classify(t: Throwable): Kind? {
        var typed: ProviderHttpException? = null
        var c: Throwable? = t
        var depth = 0
        while (c != null && depth++ < 8) {
            // policy first: a block that nothing was sent for, a forgotten photo and a cancellation are never the provider's health, even when wrapped
            if (c is CancellationException || c is DataSaverBlockedException || c is PhotoForgottenException || c is ImagesUnguardedException) return null
            if (typed == null && c is ProviderHttpException) typed = c
            c = c.cause
        }
        val h = typed ?: return null // raw network errors are not provider evidence
        return when (h.code) {
            429 -> Kind.RATE_LIMIT
            in 500..599 -> Kind.SERVER
            401, 403 -> Kind.AUTH
            408 -> Kind.TIMEOUT
            else -> null // 400, 404, 422: this photo or this request, not the provider
        }
    }

    /** One reducer: insertion, pruning, the verdict, the aggregate and its publication happen in order under one lock; the transition log is chosen there and written after. */
    private fun add(key: String, e: Event, nowMs: Long) {
        var transition = 0
        synchronized(lock) {
            // a verdict nobody refreshed for [STALE_MS] is over (the UI already hides it): one new failure must not bring it back with the old start
            tracks.values.forEach { t -> t.failing?.let { f -> if (nowMs - f.lastMs > STALE_MS) { t.failing = null; t.lastClearMs = f.lastMs } } }
            val tr = tracks.getOrPut(key) { Track() }
            tr.events.add(e)
            tracks.values.forEach { t -> t.events.removeAll { nowMs - it.atMs > WINDOW_MS } }
            tracks.values.removeAll { it !== tr && it.events.isEmpty() && it.failing == null } // idle tracks do not accumulate for the life of the process
            tr.failing = evaluate(tr, e.atMs)
            val before = _state.value
            val after = tracks.values.mapNotNull { it.failing }.maxByOrNull { it.lastMs }
            _state.value = after
            transition = if (before == null && after != null) 1 else if (before != null && after == null) 2 else 0
        }
        when (transition) {
            1 -> PcLog.i(TAG, "cloud model failing: the Home banner is on")
            2 -> PcLog.i(TAG, "cloud model recovered: the Home banner is off")
        }
    }

    private fun evaluate(tr: Track, nowMs: Long): Snapshot? {
        val recent = tr.events.takeLast(RECENT)
        val failed = recent.count { it.kind != null }
        val ok = recent.size - failed
        val active = tr.failing != null
        val verdict = if (active) ok <= failed else failed >= MIN_FAILURES && failed * 2 > recent.size
        if (!verdict) {
            if (active) tr.lastClearMs = nowMs
            return null
        }
        val failures = tr.events.filter { it.kind != null }
        if (!active) tr.episodeStartMs = (recent.firstOrNull { it.kind != null && it.atMs > tr.lastClearMs } ?: recent.first { it.kind != null }).atMs
        return Snapshot(failures.last().kind!!, tr.episodeStartMs, failures.last().atMs, failures.size, tr.events.size)
    }

    internal fun resetForTest() { synchronized(lock) { tracks.clear() }; _state.value = null }
}
