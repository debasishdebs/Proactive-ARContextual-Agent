package com.rokid.context.orchestration

import android.content.Context
import android.content.SharedPreferences
import com.rokid.context.core.log.PcLog
import com.rokid.context.ai.SafeLog
import com.rokid.context.ai.embed.Canaries
import com.rokid.context.ai.embed.Embedders
import com.rokid.context.ai.embed.LocalModelPausedException
import com.rokid.context.memory.Coverage
import com.rokid.context.memory.EmbeddingSpaces
import com.rokid.context.memory.IndexHealth
import com.rokid.context.memory.IndexTransitions
import com.rokid.context.memory.Embedder
import com.rokid.context.memory.ImageDecodeException
import com.rokid.context.memory.Modality
import com.rokid.context.memory.SpaceEmbedderProvider
import com.rokid.context.memory.db.EmbeddingSpaceEntity
import com.rokid.context.memory.db.ImagePut
import com.rokid.context.memory.db.ImageSwapHealth
import com.rokid.context.memory.db.SpaceState
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import com.rokid.context.ai.local.NativeCallAdmission
import com.rokid.context.ai.local.OnnxTextAssetsException
import com.rokid.context.ai.local.NativeCallAdmissionException
import kotlin.coroutines.cancellation.CancellationException

data class BoundEmbedder(val embedder: Embedder, val configJson: String, val dim: Int)

/**
 * A vector whose size differs from its space's dimension (`EmbeddingSpaces.put` refuses it). The endpoint's config no
 * longer matches the space, so retrying cannot help: the worker records it and stops (Task 8 carry).
 */
class IndexConfigException(message: String) : Exception(message)

/** The image embedder misbehaved (a wrong-count result): retryable, and never a reason to mark a photo. */
class ImageEmbedderException(message: String) : Exception(message)

/** What [IndexMaintenance] needs from `:services:ai`. */
interface IndexEmbedders : SpaceEmbedderProvider {
    /** The EMBED binding, probed (dimension, revision); null = no binding (semantic stays off). */
    suspend fun bound(): BoundEmbedder?
    /** D7c: the files of [space]'s text engine (ONNX pair) verify right now; engines without files are always ready. */
    suspend fun engineReady(space: EmbeddingSpaceEntity): Boolean = true
}

class AiIndexEmbedders(private val embedders: Embedders) : IndexEmbedders {
    override suspend fun bound(): BoundEmbedder? = embedders.forBinding()?.let { BoundEmbedder(embedders.gated(it), it.spec.configJson(), it.spec.dim) }
    override suspend fun forSpace(space: EmbeddingSpaceEntity): Embedder? = embedders.forSpace(space)
    override suspend fun engineReady(space: EmbeddingSpaceEntity): Boolean = embedders.engineVerified(space)
}

/** One photo as the backfill sees it: the bytes, a file that is gone (the frame row or JPEG is missing), or one that could not be opened just now (read or Keystore-unseal failure). */
sealed interface PhotoRead {
    class Bytes(val data: ByteArray) : PhotoRead
    object Missing : PhotoRead
    object Unreadable : PhotoRead
}

/** Counts failed reads per photo; attempts less than [IndexMaintenance.READ_RETRY_GAP_MS] apart count once. */
interface ReadAttempts {
    /** Records a failed read at [at]; returns how many attempts (spaced apart) the photo has now. */
    fun record(frameId: String, at: Long): Int
    fun forget(frameId: String)
    /** True while the photo should not be read again yet: it failed within the last [IndexMaintenance.READ_RETRY_GAP_MS], or (after [IndexMaintenance.UNREADABLE_MARK_AFTER] attempts) within the last day. Keeps a persistently unreadable photo from taking every run's quota. */
    fun blocked(frameId: String, at: Long): Boolean = false
}

class InMemoryReadAttempts : ReadAttempts {
    private val map = java.util.concurrent.ConcurrentHashMap<String, Pair<Int, Long>>()
    override fun record(frameId: String, at: Long): Int = map.compute(frameId) { _, v ->
        if (v == null) 1 to at else if (at - v.second >= IndexMaintenance.READ_RETRY_GAP_MS) (v.first + 1) to at else v
    }!!.first
    override fun forget(frameId: String) { map.remove(frameId) }
    override fun blocked(frameId: String, at: Long): Boolean = map[frameId]?.let { ReadAttemptRule.blocked(it.first, it.second, at) } ?: false
}

/** The back-off of a photo that could not be read: see [ReadAttempts.blocked]. */
internal object ReadAttemptRule {
    const val LONG_BACKOFF_MS = 24 * 60 * 60 * 1000L
    fun blocked(attempts: Int, lastAt: Long, at: Long): Boolean =
        attempts >= 1 && at - lastAt < (if (attempts >= IndexMaintenance.UNREADABLE_MARK_AFTER) LONG_BACKOFF_MS else IndexMaintenance.READ_RETRY_GAP_MS)
}

class PrefsReadAttempts(context: Context) : ReadAttempts {
    private val prefs = context.applicationContext.getSharedPreferences("image_read_attempts", Context.MODE_PRIVATE)
    @Synchronized override fun record(frameId: String, at: Long): Int {
        val v = prefs.getString(frameId, null)?.split(',')?.takeIf { it.size == 2 }?.let { (it[0].toIntOrNull() ?: 0) to (it[1].toLongOrNull() ?: 0L) }
        val next = if (v == null) 1 to at else if (at - v.second >= IndexMaintenance.READ_RETRY_GAP_MS) (v.first + 1) to at else v
        prefs.edit().putString(frameId, "${next.first},${next.second}").commit()
        return next.first
    }
    @Synchronized override fun forget(frameId: String) { prefs.edit().remove(frameId).commit() }
    @Synchronized override fun blocked(frameId: String, at: Long): Boolean =
        prefs.getString(frameId, null)?.split(',')?.takeIf { it.size == 2 }?.let { ReadAttemptRule.blocked(it[0].toIntOrNull() ?: 0, it[1].toLongOrNull() ?: 0L, at) } ?: false
}

/** The last pre-swap drift discard: which model, when, and how many in a row for that model. */
data class DiscardRecord(val fingerprint: String, val at: Long, val streak: Int)

/** Small durable state of the index job (what must survive a process death or a pause). */
interface IndexClock {
    fun lastCanaryAt(): Long
    fun markCanary(at: Long)
    /** A Rebuild asked for while the pipeline was paused; honoured by the first run after resume. */
    fun rebuildPending(): Boolean
    fun setRebuildPending(pending: Boolean)
    /** The last Rebuild request already applied, so a re-delivered request does not rebuild twice. */
    fun consumedRebuild(): String?
    fun consumeRebuild(token: String)
    /** The request id of the pending Rebuild (Phase 5 T11 carry): the run that honours it records it as consumed. */
    fun pendingRebuildToken(): String? = null
    fun setPendingRebuildToken(token: String?) = Unit
    fun lastDiscard(): DiscardRecord?
    /** null clears it (a successful swap, or the user's Rebuild). */
    fun recordDiscard(record: DiscardRecord?)
    /** "Index unstable": auto-rebuild stopped after repeated drift discards; only a manual Rebuild resumes it. */
    fun unstable(): Boolean = (lastDiscard()?.streak ?: 0) >= IndexMaintenance.MAX_DISCARD_STREAK
}

class PrefsIndexClock(context: Context) : IndexClock {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    override fun lastCanaryAt() = prefs.getLong(K_CANARY, 0L)
    override fun markCanary(at: Long) { prefs.edit().putLong(K_CANARY, at).apply() }
    override fun rebuildPending() = prefs.getBoolean(K_PENDING, false)
    override fun setRebuildPending(pending: Boolean) { prefs.edit().putBoolean(K_PENDING, pending).commit() }
    override fun consumedRebuild(): String? = prefs.getString(K_TOKEN, null)
    override fun consumeRebuild(token: String) { prefs.edit().putString(K_TOKEN, token).commit() }
    override fun pendingRebuildToken(): String? = prefs.getString(K_PENDING_TOKEN, null)
    override fun setPendingRebuildToken(token: String?) { prefs.edit().apply { if (token == null) remove(K_PENDING_TOKEN) else putString(K_PENDING_TOKEN, token) }.commit() }
    override fun lastDiscard(): DiscardRecord? {
        val fp = prefs.getString(K_DISCARD_FP, null) ?: return null
        return DiscardRecord(fp, prefs.getLong(K_DISCARD_AT, 0L), prefs.getInt(K_DISCARD_STREAK, 0))
    }
    override fun recordDiscard(record: DiscardRecord?) {
        prefs.edit().apply {
            if (record == null) { remove(K_DISCARD_FP); remove(K_DISCARD_AT); remove(K_DISCARD_STREAK) }
            else { putString(K_DISCARD_FP, record.fingerprint); putLong(K_DISCARD_AT, record.at); putInt(K_DISCARD_STREAK, record.streak) }
        }.commit()
    }

    /** Consecutive runs that ended with work left (MORE); the worker's continuation delay grows with it. */
    fun moreStreak(): Int = prefs.getInt(K_MORE_STREAK, 0)
    fun setMoreStreak(n: Int) { if (moreStreak() != n) prefs.edit().putInt(K_MORE_STREAK, n).apply() }

    /** Gaps G6: on-device index work is waiting for a charger (banner "On-device search paused to save battery"). */
    fun batteryPaused(): Boolean = prefs.getBoolean(K_BATTERY_PAUSED, false)
    fun setBatteryPaused(paused: Boolean) { if (batteryPaused() != paused) prefs.edit().putBoolean(K_BATTERY_PAUSED, paused).commit() }

    fun observeBatteryPaused(): Flow<Boolean> = callbackFlow {
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ -> trySend(batteryPaused()) }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        trySend(batteryPaused())
        awaitClose { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }.distinctUntilChanged()

    /** For the T19 banner: true while the index is unstable (see [IndexClock.unstable]). */
    fun observeUnstable(): Flow<Boolean> = callbackFlow {
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ -> trySend(unstable()) }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        trySend(unstable())
        awaitClose { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }.distinctUntilChanged()

    private companion object {
        const val PREFS = "index_maintenance"
        const val K_CANARY = "last_canary_at"
        const val K_PENDING = "rebuild_pending"
        const val K_TOKEN = "consumed_rebuild"
        const val K_PENDING_TOKEN = "rebuild_pending_token"
        const val K_DISCARD_FP = "discard_fingerprint"
        const val K_DISCARD_AT = "discard_at"
        const val K_DISCARD_STREAK = "discard_streak"
        const val K_BATTERY_PAUSED = "battery_paused"
        const val K_MORE_STREAK = "more_streak"
    }
}

/**
 * spec §4.6 generations, one bounded run at a time: purge the vectors of spaces retired over 7 days ago; canary-check the ACTIVE space (≤ once per 24 h, or on Rebuild);
 * start or resume a BUILDING space when the binding's fingerprint differs from the current space or it is STALE;
 * embed missing memories into the ACTIVE space (when it still answers) and into the BUILDING one; swap at 100 %
 * coverage after the new space's canaries still match.
 *
 * Canary drift is bounded so an unstable embedder can never re-embed the store in a loop: a mismatch is confirmed
 * with a second probe (back on the stored set = a noisy embedder, not drift); a real drift
 * discard holds new builds of that model for 24 h; after [MAX_DISCARD_STREAK] discards in a row auto-rebuild stops
 * ("index unstable") until the user's Rebuild.
 */
class IndexMaintenance(
    private val spaces: EmbeddingSpaces,
    private val embedders: IndexEmbedders,
    private val clock: IndexClock,
    private val now: () -> Long = System::currentTimeMillis,
    private val batch: Int = 16,
    private val maxPerRun: Int = 256,
    /** The stored JPEG bytes of the given photo ids (sealed "PCAF" ones decrypted in memory only); a photo that cannot be read is left out. */
    private val photos: suspend (List<String>) -> Map<String, PhotoRead> = { emptyMap() },
    /** Persisted across runs: how often a photo could not be read (transient Keystore or I/O faults); only repeated failures hours apart mark it. */
    private val readAttempts: ReadAttempts = InMemoryReadAttempts(),
    /** Ruling 18: image backfill is bulk work (charging or battery above 70 %, thermal below MODERATE). Live per-frame embedding is not gated here. */
    private val bulkAllowed: () -> Boolean = { true },
    private val imageBatch: Int = 8,
    private val imageMaxPerRun: Int = 160,
    /** Log only: why [bulkAllowed] is closed right now (a fixed phrase, never content). */
    private val bulkReason: () -> String = { "bulk gate closed" },
    /**
     * D7c C7: admission of the text RE-EMBEDDING (migration work): on a charger and not too hot. Asked before any migration probe or canary, before EACH embed (and by the engine inside its lock before each native call).
     * Ordinary indexing keeps [bulkAllowed] and its own power policy. The default is open (tests, and graphs that never migrate).
     */
    private val migrationAllowed: () -> Boolean = { true },
    /** Round-2 P2: the admission is closed for a reason that is not power (the phone pause or a Delete all): the run ends as IDLE, writes no wait status and schedules no successor. */
    private val migrationBlocked: () -> Boolean = { false },
    /** Log only: the rate limit of the progress lines and what was already said (shared by the process; tests pass their own). */
    private val progress: ProgressLimiter = IndexLogShared.progress,
    private val logState: IndexLogState = IndexLogShared.state,
    /** v1.9: false while SigLIP 2 is the active photo-search model: the text space's own (Nomic) image tower is retired from photo search, so the ACTIVE space's photo backfill stops (a BUILDING space still needs its images to swap). */
    private val nomicPhotoBackfill: () -> Boolean = { true },
) {
    /** RETRY: a pre-swap canary check could not run; the worker retries with backoff (bounded) and never swaps unchecked. */
    enum class Outcome { IDLE, DONE, MORE, RETRY,
        /** Only image-vector backfill is left (paused, deferred photos, or the swap waiting on them): the worker continues after a growing delay, not at once. */
        BACKFILL,
        /** D7c C7: the text re-embedding waits for a charger (or a cooler phone): nothing was run or the run stopped after at most the call in flight; the worker re-checks with its OWN delayed job. */
        WAIT_CHARGER }

    private enum class Check { MATCH, NOISY, DRIFTED, UNCHECKED }

    /**
     * [rebuild] = the user's Rebuild; [rebuildToken] identifies that request so a re-delivery after it was applied is a
     * normal run. A Rebuild left pending by a pause ([IndexClock.rebuildPending]) counts as one.
     */
    suspend fun run(rebuild: Boolean = false, rebuildToken: String? = null): Outcome = IndexTransitions.withLock { runLocked(rebuild, rebuildToken) } // D7c: one process-wide maintenance lock (shared with the text engine respec)

    private suspend fun runLocked(rebuild: Boolean, rebuildToken: String?): Outcome {
        spaces.purgeRetired(now()) // spec §F.2: retired spaces keep their vectors 7 days for Roll back, then go (cheap; runs with the daily job)
        // D7c C7 (Codex P2 "charger admission"): migration work is admitted FIRST, before the binding probe, any canary or embed; a closed gate is not a failure and never touches the battery wait of ordinary work.
        val migrating = spaces.reembedding()
        if (migrating != null && !migrationAllowed()) return closedOutcome()
        // Codex P1-2: the DURABLE row decides, before the binding is consulted: a changed binding can neither skip the migration nor start a build that retires the flagged row. The embedder comes from that row; an
        // unavailable target (endpoint moved, files missing) pauses the work (the row and its vectors stay as they are).
        if (migrating != null && migrating.state == SpaceState.ACTIVE) {
            val e = try { embedders.forSpace(migrating) } catch (c: CancellationException) { throw c } catch (_: Exception) { null }
            if (e == null) { PcLog.i(TAG, "text re-embedding paused: its engine is not available (files or endpoint)"); return Outcome.IDLE }
            return runReembedding(e, migrating, rebuild, rebuildToken)
        }
        val bound = embedders.bound() ?: run {
            // No EMBED model: a drift streak (and "index unstable") belonged to a model that is gone.
            if (clock.lastDiscard() != null) clock.recordDiscard(null)
            logPause("model", "no EMBED model bound (semantic search stays off)")
            return Outcome.IDLE
        }
        logResume("model", "an EMBED model is bound again")
        if (Modality.IMAGE in bound.embedder.modalities && bound.embedder.imageDims == null) {
            throw IndexConfigException("image embedder must declare imageDims") // before anything is purged or written
        }
        val fp = bound.embedder.fingerprint
        // The drift streak (and so "index unstable") belongs to one model: binding another one starts afresh.
        clock.lastDiscard()?.takeIf { it.fingerprint != fp }?.let { clock.recordDiscard(null) }
        // D7c (Codex P1-1): while the durable `reembedding` flag is set the space's text vectors are being rebuilt in place. A normal Rebuild or a STALE canary would mark the space STALE and start a build that DISCARDS it,
        // image vectors included (an expired photo has no file to rebuild from): that handling comes AFTER this dispatch and never runs for a flagged space.
        val pending = clock.rebuildPending()
        val pendingToken = if (pending) clock.pendingRebuildToken() else null
        val requested = rebuild && (rebuildToken == null || rebuildToken != clock.consumedRebuild())
        val manual = requested || pending
        var current = spaces.current()
        if (current != null && current.state == SpaceState.ACTIVE && !(manual && current.fingerprint == fp) &&
            (manual || now() - clock.lastCanaryAt() >= DAY_MS)
        ) {
            val e = embedders.forSpace(current)
            when (if (e == null) Check.UNCHECKED else check(current, e)) {
                Check.DRIFTED -> { PcLog.i(TAG, "canaries drifted: space marked stale"); spaces.markStale(current.id) }
                Check.MATCH, Check.NOISY -> clock.markCanary(now())
                Check.UNCHECKED -> PcLog.i(TAG, "canary check could not run; trying again next time")
            }
            current = spaces.current()
        }
        if (manual) {
            // F26: a same-model Rebuild marks the space STALE first, because the fingerprint is unique.
            if (current != null && current.state == SpaceState.ACTIVE && current.fingerprint == fp) { spaces.markStale(current.id); current = spaces.current() }
            if (rebuild && rebuildToken != null) clock.consumeRebuild(rebuildToken)
            if (pending) {
                pendingToken?.let(clock::consumeRebuild) // that request's own run is now a normal one (Phase 5 T11 carry)
                clock.setRebuildPending(false)
                clock.setPendingRebuildToken(null)
            }
            clock.recordDiscard(null) // the user's Rebuild resets the drift streak
        }
        val needsBuild = current == null || current.state == SpaceState.STALE || current.fingerprint != fp
        // D7c: an older build's BUILDING row (left over a rollback and a re-upgrade) that the current model does not need is discarded, state-checked in one transaction.
        if (!needsBuild && spaces.discardStrayBuilding(fp)) PcLog.i(TAG, "a stray BUILDING space of another model was discarded")
        val why = when { current == null -> "no index yet"; manual -> "rebuild requested"; current.state == SpaceState.STALE -> "space stale"; else -> "model changed" }
        val resumed = needsBuild && quietly { spaces.building()?.fingerprint == fp } == true
        val building = if (needsBuild) start(bound, fp) else null
        if (building != null) logBuildStart(building, bound, why, resumed)
        syncHealth {
            when {
                building != null -> if (resumed) "build resumed: $why" else "build started: $why"
                needsBuild -> if (clock.unstable()) "auto-rebuild stopped after $MAX_DISCARD_STREAK drift discards; only Rebuild resumes" else "build held 24 h after a drift discard"
                else -> "no rebuild needed"
            }
        }

        var budget = maxPerRun
        val images = ImageProgress(imageMaxPerRun)
        var activeLeft = false
        var activeImagesLeft = false
        var activeChecked = false
        var activeImageCapable = false
        if (current != null && current.state == SpaceState.ACTIVE) {
            val e = if (current.fingerprint == fp) bound.embedder else embedders.forSpace(current)
            if (e != null) {
                try {
                    budget = fill(current, e, budget, "active")
                    val nomicPhotos = nomicPhotoBackfill()
                    if (nomicPhotos) fillImages(current, e, images, "active") // catch-up after downtime; the ACTIVE space is read for routing, so its photos come first
                    activeLeft = spaces.missing(current.id, 1).isNotEmpty() // re-checked so a memory written meanwhile is not left behind
                    activeImagesLeft = nomicPhotos && Modality.IMAGE in e.modalities && !images.paused && spaces.missingImages(current.id, 1).isNotEmpty()
                    activeChecked = true
                    activeImageCapable = Modality.IMAGE in e.modalities
                } catch (c: CancellationException) { throw c } catch (c: IndexConfigException) { throw c } catch (t: Exception) {
                    if (building == null) throw t // nothing else to do: let the worker retry with backoff
                    PcLog.i(TAG, "old space not reachable; it keeps its vectors: ${SafeLog.describe(t)}")
                }
            }
        }
        if (building == null) {
            if (activeChecked && !activeLeft && current != null) logReady(current, imagesDone = !activeImagesLeft && !images.paused, imageCapable = activeImageCapable)
            return if (activeLeft) Outcome.MORE else if (activeImagesLeft) Outcome.BACKFILL else Outcome.DONE
        }

        fill(building, bound.embedder, budget, "building")
        fillImages(building, bound.embedder, images, "building")
        if (!spaces.coverage(building.id).complete) return Outcome.MORE
        when (check(building, bound.embedder)) {
            Check.UNCHECKED -> { PcLog.i(TAG, "pre-swap canary check could not run; not swapping"); return Outcome.RETRY }
            Check.DRIFTED -> {
                spaces.discard(building.id)
                val last = clock.lastDiscard()
                val streak = if (last?.fingerprint == fp) last.streak + 1 else 1
                clock.recordDiscard(DiscardRecord(fp, now(), streak))
                PcLog.i(TAG, "canaries drifted while building: build discarded (streak $streak)")
                forgetBuildLog(building.id)
                syncHealth { if (clock.unstable()) "build discarded after canary drift (streak $streak): auto-rebuild stopped until Rebuild" else "build discarded after canary drift (streak $streak)" }
                return Outcome.DONE
            }
            Check.NOISY -> PcLog.i(TAG, "canaries are noisy, not drifted: swapping")
            Check.MATCH -> Unit
        }
        // Ruling 15: image coverage is required per space, iff the building embedder declares IMAGE. Paused backfill waits for the next trigger (no spin).
        val imageSpace = Modality.IMAGE in bound.embedder.modalities
        val missingImages = if (imageSpace) spaces.missingImageCount(building.id) else 0
        if (imageSpace && missingImages == 0) {
            // Every photo is covered or marked: with no image vector at all (or a mostly-marked library) that is a broken decoder, not a finished build.
            val health = spaces.imageSwapHealth(building.id)
            if (health != ImageSwapHealth.OK) {
                PcLog.w(TAG, "image backfill unhealthy ($health): not swapping")
                throw IndexConfigException("image backfill unhealthy: $health")
            }
        }
        if (!spaces.swapIfComplete(building.id, requireImages = imageSpace)) {
            safeLog {
                val missingPhotos = missingImages; val paused = images.paused; val spaceId = building.id
                // Only a change is news: the same paused state with a similar number of photos left (same power-of-two bucket) is not logged again.
                if (!logState.changed("$spaceId:swapwait", "$paused:${32 - Integer.numberOfLeadingZeros(missingPhotos)}")) return@safeLog
                PcLog.milestone(TAG, "index swap waiting: text complete, $missingPhotos photo vectors still missing (photo backfill paused=$paused); space=$spaceId")
            }
            return if (images.paused) Outcome.DONE else Outcome.BACKFILL
        }
        clock.markCanary(now())
        clock.recordDiscard(null)
        val textLeft = spaces.missing(building.id, 1).isNotEmpty()
        logSwapped(building, previous = current, bound = bound, imageSpace = imageSpace)
        syncHealth { "swap complete: space ${building.id} is ACTIVE" }
        if (!textLeft) logReady(building, imagesDone = true, imageCapable = imageSpace)
        return if (textLeft) Outcome.MORE else Outcome.DONE
    }

    /**
     * D7c: the text vectors of the serving space are being rebuilt after the engine switch ([SpaceFlags.REEMBEDDING] in its row). Only this runs for such a space: the daily canary, a requested or pending Rebuild and
     * the build/swap logic all wait (a Rebuild is kept pending and honoured after the flag is cleared), so the space and its image vectors are never discarded meanwhile. Retries stay on the same space id.
     */
    private suspend fun runReembedding(embedder: Embedder, space: EmbeddingSpaceEntity, rebuild: Boolean, rebuildToken: String?): Outcome {
        if (rebuild && (rebuildToken == null || rebuildToken != clock.consumedRebuild())) { clock.setPendingRebuildToken(rebuildToken); clock.setRebuildPending(true) }
        PcLog.i(TAG, "text re-embedding in progress: canary and rebuild handling wait")
        if (spaces.discardStrayBuilding(space.fingerprint)) PcLog.i(TAG, "a stray BUILDING space of another model was discarded")
        val images = ImageProgress(imageMaxPerRun)
        noteWaiting(false); noteRepair(false)
        try {
            // The engine asks the same admission inside its lock before EACH native call; vectors of texts that finished are already committed when it says no.
            withContext(NativeCallAdmission(migrationAllowed)) { fill(space, embedder, maxPerRun, "reembed") }
        } catch (c: CancellationException) { throw c } catch (e: NativeCallAdmissionException) { return closedOutcome()
        } catch (e: OnnxTextAssetsException) { return needRepair() // the files disappeared or stopped verifying: no retries, Repair (and its wake) is the way out
        } catch (e: LocalModelPausedException) { return closedOutcome() } // the battery gate of the on-device model fell between the check and the call: the same wait, never the battery wait
        fillImages(space, embedder, images, "reembed") // photos taken meanwhile keep getting their image vector
        if (spaces.missing(space.id, 1).isNotEmpty()) return Outcome.MORE
        // Codex C3-C5 P2: the flag is cleared only while the engine pair still verifies; files that vanished after the last batch would leave search "back" with an engine that cannot embed a query.
        if (!embedders.engineReady(space)) return needRepair()
        noteRepair(false)
        if (!spaces.completeReembedding(space)) return Outcome.MORE
        clock.markCanary(now()); clock.recordDiscard(null)
        // Codex P1-3: the re-embed rebuilt every text vector, which is what a Rebuild deferred meanwhile asks for; it is consumed here, so the NEXT normal wake cannot mark the row STALE and discard its image vectors.
        clock.pendingRebuildToken()?.let(clock::consumeRebuild)
        clock.setRebuildPending(false); clock.setPendingRebuildToken(null)
        PcLog.milestone(TAG, "text re-embedding complete: search is back")
        syncHealth { "text re-embedding complete" }
        return if (!images.paused && Modality.IMAGE in embedder.modalities && spaces.missingImages(space.id, 1).isNotEmpty()) Outcome.BACKFILL else Outcome.DONE
    }

    /** A closed migration admission: power means wait for a charger (status written, the worker schedules its wait); a pause or a Delete all means stop quietly (nothing written, nothing scheduled). */
    private fun closedOutcome(): Outcome {
        if (try { migrationBlocked() } catch (_: Exception) { true }) return Outcome.IDLE
        noteWaiting(true); return Outcome.WAIT_CHARGER
    }

    private fun needRepair(): Outcome { noteRepair(true); PcLog.i(TAG, "text re-embedding paused: the text engine files need Repair"); return Outcome.IDLE }
    private fun noteRepair(repair: Boolean) { try { spaces.setReembedNeedsRepair(repair) } catch (c: CancellationException) { throw c } catch (_: Exception) { } }

    /** Log-only state for the progress line ("waiting for charger"); never throws into the control flow. */
    private fun noteWaiting(waiting: Boolean) { try { spaces.setReembedWaiting(waiting) } catch (c: CancellationException) { throw c } catch (_: Exception) { } }

    /** Resumes the BUILDING space of this model, or starts one unless drift discards are holding this model back (then null). */
    private suspend fun start(bound: BoundEmbedder, fp: String): EmbeddingSpaceEntity? {
        spaces.building()?.takeIf { it.fingerprint == fp }?.let { return it }
        clock.lastDiscard()?.takeIf { it.fingerprint == fp }?.let { d ->
            if (d.streak >= MAX_DISCARD_STREAK) { PcLog.i(TAG, "index unstable: auto-rebuild stopped until Rebuild"); return null }
            if (now() - d.at < DAY_MS) { PcLog.i(TAG, "build held for 24 h after a drift discard"); return null }
        }
        val canaries = bound.embedder.embedDocumentsUncached(Canaries.TEXTS)
        return spaces.startBuilding(fp, bound.configJson, bound.dim, Canaries.encode(canaries), now(), bound.embedder.imageDims)
    }

    /** Embeds up to [budget] missing memories into [space]; returns what is left of the budget. */
    private suspend fun fill(space: EmbeddingSpaceEntity, embedder: Embedder, budget: Int, role: String): Int {
        var left = budget
        var cov: Coverage? = null // log only: the space's coverage, counted only when a progress line could be written (no library-wide count per batch)
        var since = 0 // stored after [cov] was counted
        val key = "text:${space.id}"
        while (left > 0) {
            val todo = spaces.missing(space.id, minOf(batch, left))
            if (todo.isEmpty()) break
            // D7c C7: a re-embedding goes ONE text at a time, each stored before the next call, so an unplug loses at most the call in flight and nothing finished is redone.
            val perText = role == "reembed"
            val vectors = if (perText) null else embedder.embedDocuments(todo.map { it.text })
            var writable = true
            var stored = 0
            for ((i, m) in todo.withIndex()) {
                if (perText && !migrationAllowed()) throw NativeCallAdmissionException()
                val v = vectors?.get(i) ?: embedder.embedDocuments(listOf(m.text)).single()
                writable = try { spaces.put(m.id, space.id, v) } catch (e: IllegalArgumentException) {
                    throw IndexConfigException("space ${space.id}: ${e.message}")
                }
                if (!writable) break
                stored++
            }
            left -= todo.size
            if (cov != null) since += stored else if (progress.mayLog(key)) { cov = quietly { spaces.coverage(space.id) }; since = 0 } // counted after this batch's writes
            cov?.let { c ->
                val done = c.have + since; val total = maxOf(c.eligible, done); val pct = IndexLogFormat.percent(done, total); val spaceId = space.id
                if (progress.due(key, done, total)) PcLog.i(TAG, "text index ($role): $done/$total embedded ($pct%) space=$spaceId")
            }
            if (!writable) break // discarded, retired or marked stale meanwhile: nothing more to write here
        }
        return left
    }

    private class ImageProgress(var budget: Int, var paused: Boolean = false)

    /**
     * Image backfill into [space]: stored photos with no vector, newest first, in batches of [imageBatch] with a yield between
     * them, at most [ImageProgress.budget] per run. Vectors only: no salience, no clusters, no AI calls (Ruling 1 covers new frames).
     * Gated per batch by [bulkAllowed]. Does nothing for a TEXT-only embedder.
     *
     * A photo is marked `unembeddable` only for a definite failure: its file is gone (confirmed by a second look), it fails to decode
     * ([ImageDecodeException]) twice, or it was unreadable on [UNREADABLE_MARK_AFTER] attempts at least [READ_RETRY_GAP_MS] apart.
     * Every other embedder exception (model, runtime, endpoint, battery) propagates and marks nothing; a photo skipped this run (transient
     * read fault, wrong-width vector) stays on the list for a later run.
     */
    private suspend fun fillImages(space: EmbeddingSpaceEntity, embedder: Embedder, p: ImageProgress, role: String) {
        if (Modality.IMAGE !in embedder.modalities) return
        // The width comes only from the embedder (never from a stored vector or the text dim); rows of another width are dropped.
        val dims = embedder.imageDims ?: throw IndexConfigException("image embedder must declare imageDims") // no purge, no write
        val purged = spaces.purgeWrongWidthImages(space.id, dims)
        if (purged > 0) PcLog.w(TAG, "image backfill: dropped $purged vectors of the wrong width")
        val skip = HashSet<String>() // skipped this run: not re-listed, or they would starve the photos behind them
        var cov: Coverage? = null // log only: photo-vector coverage, counted only when a progress line could be written
        var since = 0 // stored after [cov] was counted
        val key = "image:${space.id}"

        while (p.budget > 0) {
            if (!bulkAllowed()) {
                p.paused = true; PcLog.i(TAG, "image backfill paused by the bulk gate")
                logPause("images", try { bulkReason() } catch (c: CancellationException) { throw c } catch (_: Exception) { "bulk gate closed" })
                return
            }
            logResume("images", "the bulk gate is open again")
            val want = minOf(imageBatch, p.budget)
            val ids = spaces.missingImages(space.id, want + skip.size).filter { it !in skip }.take(want)
            if (ids.isEmpty()) return
            yield()
            p.budget -= ids.size
            val first = photos(ids)
            val readable = ids.filter { first[it] is PhotoRead.Bytes }
            val batch = readable.takeIf { it.isNotEmpty() }
                ?.let { r -> tryImages(embedder, r.map { (first.getValue(it) as PhotoRead.Bytes).data })?.let { r.zip(it).toMap() } }
            var transient = 0; var rejected = 0; var stored = 0
            val toMark = ArrayList<String>()
            for (id in ids) {
                val v = batch?.get(id) ?: when (val r = embedOne(embedder, id, first[id])) {
                    is One.Vector -> r.v
                    One.Skip -> { skip += id; transient++; continue }
                    One.Unembeddable -> { toMark += id; continue }
                    One.DecodeFailed -> { toMark += id; continue }
                }
                when (spaces.putImage(id, space.id, v, dims)) {
                    ImagePut.STORED -> { stored++; readAttempts.forget(id) }
                    ImagePut.WIDTH_MISMATCH -> { skip += id; rejected++ } // never stored, never marked
                    ImagePut.DROPPED -> if (spaces.queryable()?.id != space.id && spaces.building()?.id != space.id) return // discarded, retired or marked stale meanwhile
                }
            }
            // A decoder that fails everything shows as no image vector at all: the swap refuses (see imageSwapHealth) and a new build clears the marks.
            toMark.forEach { spaces.markUnembeddable(it); readAttempts.forget(it) }
            PcLog.i(TAG, "image backfill: ${ids.size} photos, $stored stored, ${toMark.size} unembeddable, $transient deferred, $rejected wrong width")
            if (cov != null) since += stored else if (progress.mayLog(key)) { cov = quietly { spaces.imageCoverage(space.id) }; since = 0 } // counted after this batch's writes
            cov?.let { c ->
                val done = c.have + since; val total = maxOf(c.eligible, done); val pct = IndexLogFormat.percent(done, total); val spaceId = space.id
                if (progress.due(key, done, total)) PcLog.i(TAG, "image index ($role): $done/$total embedded ($pct%) space=$spaceId")
            }
            if (rejected > 0 && stored == 0 && rejected == ids.size - toMark.size - transient) {
                throw IndexConfigException("space ${space.id}: image vectors have the wrong width")
            }
        }
    }

    // ---- Index log lines (logging only: counts, space and model ids, durations, fixed reasons; never memory text, captions, queries or photos) ----

    private suspend fun safeLog(block: suspend () -> Unit) { try { block() } catch (c: CancellationException) { throw c } catch (_: Exception) { /* a log line never changes the run */ } }
    private suspend fun <T> quietly(block: suspend () -> T): T? = try { block() } catch (c: CancellationException) { throw c } catch (_: Exception) { null }

    /** A space ended (swapped in or discarded): its progress keys and "already said" records go. */
    private fun forgetBuildLog(spaceId: String) {
        progress.forget("text:$spaceId"); progress.forget("image:$spaceId")
        logState.resetReady(spaceId)
    }

    private fun logPause(key: String, reason: String) { if (logState.pause(key, reason)) PcLog.milestone(TAG, "index paused ($key): $reason") }
    private fun logResume(key: String, what: String) {
        val (reason, ms) = logState.resume(key) ?: return
        val waited = IndexLogFormat.duration(ms)
        PcLog.milestone(TAG, "index resumed ($key): $what; was paused for \"$reason\" for $waited")
    }

    /** NONE / NEEDED / RUNNING ([IndexHealth]) or UNSTABLE (auto-rebuild stopped); a line only when it changes. */
    private suspend fun syncHealth(reasonOf: () -> String) = safeLog { // [reasonOf] runs inside the guard: no log-only read happens in an argument
        val reason = reasonOf() // before the state is recorded: a failure here leaves the change to be logged next time
        val base = IndexHealth.of(listOfNotNull(spaces.current(), spaces.building()))
        val state = if (base != IndexHealth.RUNNING && clock.unstable()) "UNSTABLE" else base.name
        val change = logState.health(state) ?: return@safeLog
        val before = change.before
        if (before == null) PcLog.milestone(TAG, "index health: $state ($reason)") else PcLog.milestone(TAG, "index health: $before -> $state ($reason)")
    }

    private suspend fun logBuildStart(b: EmbeddingSpaceEntity, bound: BoundEmbedder, why: String, resumed: Boolean) = safeLog {
        if (!logState.changed("${b.id}:build", "seen")) return@safeLog // once per space and process: a build resumed by every run is not news
        val text = spaces.coverage(b.id)
        val images = if (Modality.IMAGE in bound.embedder.modalities) spaces.imageCoverage(b.id) else null
        val verb = if (resumed) "resumed" else "start"
        val spaceId = b.id; val model = IndexLogFormat.model(b.fingerprint)
        val textTotal = text.eligible; val textTodo = (text.eligible - text.have).coerceAtLeast(0)
        val imagesTotal = images?.eligible?.toString() ?: "n/a"; val imagesTodo = images?.let { it.eligible - it.have }?.toString() ?: "n/a"
        PcLog.milestone(TAG, "index build $verb: space=$spaceId model=$model why=$why text_total=$textTotal text_todo=$textTodo images_total=$imagesTotal images_todo=$imagesTodo")
    }

    private suspend fun logSwapped(b: EmbeddingSpaceEntity, previous: EmbeddingSpaceEntity?, bound: BoundEmbedder, imageSpace: Boolean) {
        // The cleanup never depends on the summary's queries; the space this swap retired is over too (its catch-up progress key and ready record).
        try { safeLog { logSwappedLine(b, previous, imageSpace) } } finally { forgetBuildLog(b.id); previous?.let { forgetBuildLog(it.id) } }
    }

    private suspend fun logSwappedLine(b: EmbeddingSpaceEntity, previous: EmbeddingSpaceEntity?, imageSpace: Boolean) {
        val text = spaces.coverage(b.id)
        val images = if (imageSpace) spaces.imageCoverage(b.id) else null
        val spaceId = b.id; val model = IndexLogFormat.model(b.fingerprint); val prev = previous?.id ?: "none"
        val textHave = text.have; val textTotal = text.eligible
        val imageCounts = images?.let { "${it.have}/${it.eligible}" } ?: "n/a"
        val unembeddable = if (imageSpace) spaces.unembeddableImages() else 0
        val duration = IndexLogFormat.duration(now() - b.createdAt)
        PcLog.milestone(TAG, "index build complete, swapped in: space=$spaceId model=$model previous=$prev text=$textHave/$textTotal images=$imageCounts unembeddable=$unembeddable duration=$duration")
    }

    /** One summary line when [space] can answer semantic search: once per process per space, and again when its photo backfill completes. */
    private suspend fun logReady(space: EmbeddingSpaceEntity, imagesDone: Boolean, imageCapable: Boolean) = safeLog {
        if (!logState.firstReady("${space.id}:${if (imagesDone) "full" else "text"}")) return@safeLog
        val text = spaces.coverage(space.id)
        val images = if (imageCapable) spaces.imageCoverage(space.id) else null
        val spaceId = space.id; val model = IndexLogFormat.model(space.fingerprint)
        val textHave = text.have; val textTotal = text.eligible
        val imageCounts = images?.let { "${it.have}/${it.eligible}" } ?: "n/a"
        val tail = (if (imageCapable && !imagesDone) " (photo backfill pending)" else "") + (if (imageCapable) " unembeddable=${spaces.unembeddableImages()}" else "")
        PcLog.milestone(TAG, "semantic search ready: space=$spaceId model=$model text=$textHave/$textTotal images=$imageCounts$tail")
    }

    private sealed interface One {
        class Vector(val v: FloatArray) : One
        object Skip : One
        object Unembeddable : One
        object DecodeFailed : One
    }

    /** The photo on its own after a failed batch (or one that could not be read for the batch): see [fillImages] for what marks it. */
    private suspend fun embedOne(embedder: Embedder, id: String, read: PhotoRead?): One {
        var r: PhotoRead = read ?: photos(listOf(id))[id] ?: return One.Skip
        if (r === PhotoRead.Missing) r = photos(listOf(id))[id] ?: return One.Skip // a gone file is confirmed by a second look
        if (r === PhotoRead.Missing) return One.Unembeddable
        if (r === PhotoRead.Unreadable) return if (readAttempts.record(id, now()) >= UNREADABLE_MARK_AFTER) One.Unembeddable else One.Skip
        val bytes = (r as PhotoRead.Bytes).data
        tryImages(embedder, listOf(bytes))?.single()?.let { return One.Vector(it) }
        // Failed to decode once: a second attempt on a fresh read.
        val again = (photos(listOf(id))[id] as? PhotoRead.Bytes)?.data ?: return One.Skip
        return tryImages(embedder, listOf(again))?.single()?.let { One.Vector(it) } ?: One.DecodeFailed
    }

    /**
     * null = a definite decode failure ([ImageDecodeException]); any other exception is the embedder's, not the photo's, and propagates.
     * A result that is not one vector per photo (empty, short, long) is also the embedder's failure: [ImageEmbedderException], never a mark.
     */
    private suspend fun tryImages(embedder: Embedder, jpegs: List<ByteArray>): List<FloatArray>? {
        val out = try { embedder.embedImages(jpegs) } catch (_: ImageDecodeException) { return null }
        if (out.size != jpegs.size) throw ImageEmbedderException("embedder returned ${out.size} vectors for ${jpegs.size} photos")
        return out
    }

    /**
     * Re-embeds the canaries (the embedder applies the space's document prefix) against the stored set. A mismatch is
     * confirmed by a second probe: NOISY only if that one matches the stored set again, otherwise DRIFTED (whether
     * or not the two fresh sets agree). An unreachable endpoint is UNCHECKED, never evidence of drift.
     */
    private suspend fun check(space: EmbeddingSpaceEntity, embedder: Embedder): Check = try {
        val stored = Canaries.decode(space.canaryJson)
        val first = embedder.embedDocumentsUncached(Canaries.TEXTS)
        when {
            !Canaries.stale(stored, first) -> Check.MATCH
            // Noise only when the second probe is back on the stored set; two sets that both miss it are a changed model.
            !Canaries.stale(stored, embedder.embedDocumentsUncached(Canaries.TEXTS)) -> Check.NOISY
            else -> Check.DRIFTED
        }
    } catch (c: CancellationException) { throw c } catch (_: Exception) { Check.UNCHECKED }

    companion object {
        const val MAX_DISCARD_STREAK = 3
        /** An unreadable photo (Keystore, I/O) is marked only after this many failed reads, each at least [READ_RETRY_GAP_MS] after the last. */
        const val UNREADABLE_MARK_AFTER = 3
        const val READ_RETRY_GAP_MS = 60 * 60 * 1000L
        private const val TAG = "IndexMaintenance"
        private const val DAY_MS = 24 * 60 * 60 * 1000L
    }
}
