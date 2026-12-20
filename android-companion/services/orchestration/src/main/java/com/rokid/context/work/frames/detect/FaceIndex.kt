package com.rokid.context.work.frames.detect

import android.content.Context
import com.rokid.context.ai.detect.FaceBox
import com.rokid.context.ai.detect.FaceResult
import com.rokid.context.ai.detect.NormBox
import com.rokid.context.memory.forget.ForgetListener
import com.rokid.context.work.mydetails.KeystoreSecureStore
import com.rokid.context.work.mydetails.SecureStore
import com.rokid.context.work.mydetails.RosterRead
import com.rokid.context.work.mydetails.StoreRead
import com.rokid.context.work.mydetails.roster
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream

/** One face of an indexed photo: its box in the pixels of the decoded photo, the detector's score and the SFace fingerprint (a biometric template: never logged, never a database column). */
class IndexedFace(val x: Float, val y: Float, val w: Float, val h: Float, val score: Float, val embedding: FloatArray) {
    /** The matcher's input; the landmarks are not needed to compare fingerprints. */
    fun result() = FaceResult(FaceBox(x, y, w, h, score, FloatArray(0)), embedding)
}

/** The faces of one photo and the size of the decoded image their boxes are measured in (the tag writer turns them into 0..1 boxes). */
class IndexedPhoto(val imgW: Int, val imgH: Int, val faces: List<IndexedFace>)

/** One indexed face as geometry only (fractions 0..1 of the decoded photo, the detector's score): the viewer's view of the index. It has no fingerprint field, so none can leave through it. */
class FaceGeometry(val x: Float, val y: Float, val w: Float, val h: Float, val score: Float)

/** What [FaceIndex.boxes] knows of one photo: [Faces] (at least one), [None] (the photo is not in the readable index), or [Unavailable] (naming is not in force, a wipe is owed, the bucket cannot be read or the photo is pending Forget: nothing is known, so nothing is drawn). */
sealed class FaceBoxesRead {
    class Faces(val faces: List<FaceGeometry>) : FaceBoxesRead()
    object None : FaceBoxesRead()
    object Unavailable : FaceBoxesRead()
}

/** Whether naming is in force: [ON]; [OFF] (switch off, recogniser missing, or the roster is DEFINITELY empty: the index must go); [UNKNOWN] (the roster could not be read just now: nothing is stored or wiped, dirty data waits). */
enum class NamingState { ON, OFF, UNKNOWN }

/**
 * The face fingerprint index (v1.20): for every photo with a face, its faces' boxes and SFace embeddings, so a new person is matched against stored fingerprints without opening a photo or running a model. Kept in the
 * Keystore-encrypted [SecureStore] (the phone database is not encrypted), in [BUCKETS] large blobs `faceindex/<n>` (a photo lives in the bucket of its id's hash): each blob is decrypted at most once per process and
 * rewritten by [flush], never once per photo. A blob that FAILS AUTHENTICATION (or is malformed, or authenticates but its payload does not decode) reads as empty and its photos are indexed again (the index is derived data: the names pass re-indexes every photo that has a face tag but no entry; no flag or marker is cleared by this); a blob that merely could not be read (a Keystore or disk error) is NOT cached
 * as empty and is never overwritten: its photos are neither read nor written until it can be read. Nothing here throws to a caller. A Forget that cannot rewrite its blob leaves a persistent pending-delete entry
 * (`faceindex/pending`) that is retried at every [flush] and refuses the photo meanwhile. The `my_details` folder is excluded from backup and device transfer (BackupRulesTest); Forget of a photo and Delete all come through
 * [listener]; the policy that the index exists only while naming is in force is kept by the callers. Nothing is logged.
 */
class FaceIndex(
    private val store: SecureStore,
    /** Asked inside [put] with the photo and the generation captured before it was read: false when Delete all ran since or the photo was forgotten or is gone (production: the provenance gate). */
    private val fence: suspend (frameId: String, generation: Long) -> Boolean = { _, _ -> true },
    /** Told true when something is kept and false when everything is wiped, so a cheap check can tell whether a wipe is needed. */
    private val marker: (present: Boolean) -> Unit = {},
    /** Whether naming is in force RIGHT NOW (switch on, recogniser present, someone enrolled), read fresh inside [put] and [flush]: a run that started earlier cannot keep storing after the last person was removed or the switch went off. */
    private val naming: suspend () -> NamingState = { NamingState.ON },
    /** A durable "a wipe did not finish" flag (production: prefs): read once at start, written when it changes. */
    private val wipeFlagLoad: () -> Boolean = { false },
    /** True when the flag was durably stored. */
    private val wipeFlagSave: (Boolean) -> Boolean = { true },
    /** A MONOTONIC clock in milliseconds (a wall clock that is set back must not keep the start check blocked). */
    private val clock: () -> Long = { System.nanoTime() / 1_000_000 },
) {
    private val lock = Mutex()
    private val loaded = HashMap<Int, MutableMap<String, IndexedPhoto>>()
    private val dirty = HashSet<Int>()
    private val pending = HashSet<String>()
    private var pendingLoaded = false
    /** True from the start of a wipe until it is confirmed complete: nothing is read or stored meanwhile (a surviving bucket must never be served again), and every flush retries the wipe. */
    @Volatile private var wipeUnfinished = wipeFlagLoad()
    @Volatile private var startChecked = false
    private var startFailedAt: Long? = null
    private val _version = MutableStateFlow(0L)
    /** Bumped whenever what [boxes] would answer may have changed (a photo put, a Forget, a wipe, a flush): the viewer re-reads on it, so a Forget makes its boxes go without a notes change. In-process only; carries no data. */
    val version: StateFlow<Long> = _version
    private fun changed() { _version.value += 1 }

    /**
     * Marks a wipe as owed, in two places (the prefs, and an entry in the encrypted store itself), so that one failing does not lose it; kept in memory regardless. At the first use the disk is also asked: buckets on disk while naming is
     * definitely out of force mean a wipe never finished (a flag that could not be stored anywhere).
     */
    private suspend fun setWipeOwed() {
        wipeUnfinished = true
        runCatching { wipeFlagSave(true) }
        try { store.put(WIPE_OWED, byteArrayOf(1)) } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (_: Exception) { }     // either copy is enough; both failing leaves the in-memory flag
    }

    /**
     * Clears the owed-wipe flag, but ONLY once the marker in the store is definitely gone (the delete returned, which also means it was absent): a marker that could not be deleted keeps the flag, so the next flush retries.
     * A successful delete also ends the start check's backoff, so the index is usable again at once.
     */
    private suspend fun clearWipeOwed(): Boolean {
        try { store.delete(WIPE_OWED) } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (_: Exception) { return false }
        wipeUnfinished = false
        runCatching { wipeFlagSave(false) }
        startFailedAt = null
        return true
    }

    /**
     * True once the start check is complete. A marker that cannot be read just now (a transient Keystore or disk error) leaves the check INCOMPLETE: nothing is served or stored (callers refuse) and it is retried on a later
     * call, at most once per [START_RETRY_MS]; only a definite "no marker" completes it. A marker that exists but is corrupt still says a wipe is owed.
     */
    private suspend fun checkStart(): Boolean {
        if (startChecked) return true
        val t = clock()
        if (startFailedAt != null && t >= startFailedAt!! && t - startFailedAt!! < START_RETRY_MS) return false     // a clock that went backwards allows the retry
        val marker = try { store.getChecked(WIPE_OWED) } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (_: Exception) { StoreRead.Unreadable }
        if (marker === StoreRead.Unreadable) { startFailedAt = t; return false }
        startFailedAt = null
        val owedOnDisk = marker !== StoreRead.Absent
        if (owedOnDisk) { wipeUnfinished = true; runCatching { wipeFlagSave(true) }; changed() }     // found on disk: the prefs flag the People screen reads is written again
        else if (!wipeUnfinished && naming() == NamingState.OFF) {
            val left = try { store.names(PREFIX).any { it != PENDING && it != WIPE_OWED } } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (_: Exception) { true }
            if (left) { wipeUnfinished = true; runCatching { wipeFlagSave(true) }; changed() }
        }
        startChecked = true
        changed()
        return true
    }
    /** True while [put] is refused for a reason that passes (the start check is incomplete or a wipe is owed), so a caller must try the photo again later, not skip it. */
    fun notReady(): Boolean = !startChecked || wipeUnfinished

    /** Whether a wipe is still owed (fingerprints may remain on disk). */
    fun wipeOwed(): Boolean = wipeUnfinished

    /** [wipeOwed] after the disk was consulted (the stored flag, or buckets left while naming is off): what a screen must read. */
    suspend fun wipeOwedChecked(): Boolean = lock.withLock { if (!checkStart()) true else wipeUnfinished }     // not knowing counts as owed

    private fun bucket(frameId: String) = (frameId.hashCode() and 0x7fffffff) % BUCKETS

    /** The bucket, or null when it could not be read (not cached: the next call tries again). */
    private suspend fun load(n: Int): MutableMap<String, IndexedPhoto>? {
        loaded[n]?.let { return it }
        val m = when (val r = runCatching { store.getChecked("$PREFIX$n") }.getOrDefault(StoreRead.Unreadable)) {
            is StoreRead.Data -> decode(r.bytes)?.toMutableMap() ?: HashMap()
            StoreRead.Absent, StoreRead.Corrupt -> HashMap()
            StoreRead.Unreadable -> return null
        }
        loaded[n] = m
        return m
    }

    private suspend fun ensurePending() {
        if (pendingLoaded) return
        when (val r = runCatching { store.getChecked(PENDING) }.getOrDefault(StoreRead.Unreadable)) {
            is StoreRead.Data -> { pending += String(r.bytes, Charsets.UTF_8).lines().filter { it.isNotEmpty() }; pendingLoaded = true }
            StoreRead.Absent, StoreRead.Corrupt -> pendingLoaded = true
            StoreRead.Unreadable -> {}
        }
    }

    private suspend fun persistPending() {
        try { if (pending.isEmpty()) store.delete(PENDING) else store.put(PENDING, pending.joinToString("\n").toByteArray(Charsets.UTF_8)) } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (_: Exception) { }
    }

    suspend fun get(frameId: String): IndexedPhoto? = lock.withLock { if (!checkStart()) return@withLock null; if (wipeUnfinished) return@withLock null; ensurePending(); if (frameId in pending) null else load(bucket(frameId))?.get(frameId) }

    /**
     * The boxes of one photo for the viewer, geometry only (never a fingerprint). Read-only: nothing is stored, repaired or wiped here, and a bucket is decrypted at most once per process like [get]. Unavailable (never "no faces")
     * whenever the index cannot be trusted right now: naming not definitely in force, a wipe owed, the pending-Forget list or the bucket unreadable, or the photo pending Forget. The naming check comes after the index lock, as in [put].
     */
    suspend fun boxes(frameId: String): FaceBoxesRead = lock.withLock {
        if (!checkStart() || wipeUnfinished) return@withLock FaceBoxesRead.Unavailable
        ensurePending(); if (!pendingLoaded || frameId in pending) return@withLock FaceBoxesRead.Unavailable
        if (naming() != NamingState.ON) return@withLock FaceBoxesRead.Unavailable
        val photo = (load(bucket(frameId)) ?: return@withLock FaceBoxesRead.Unavailable)[frameId] ?: return@withLock FaceBoxesRead.None
        // both corners are clipped to the photo, exactly as the stored name boxes are (NormBox.of), so a face at the edge has the same box in both and the viewer's dedupe matches them
        val faces = photo.faces.mapNotNull { f -> NormBox.of(FaceBox(f.x, f.y, f.w, f.h, f.score, FloatArray(0)), photo.imgW, photo.imgH)?.let { FaceGeometry(it.x, it.y, it.w, it.h, f.score) } }.take(MAX_BOX_FACES)
        if (faces.isEmpty()) FaceBoxesRead.None else FaceBoxesRead.Faces(faces)
    }

    /** Keeps [photo] for [frameId] in memory until [flush]. Refused (false) when the fence says the photo was forgotten, gone or Delete all ran since [generation] was captured, when a Forget of it is still pending, when its bucket cannot be read, or when there is nothing usable to keep. */
    suspend fun put(frameId: String, photo: IndexedPhoto, generation: Long): Boolean = lock.withLock {
        if (!checkStart() || wipeUnfinished) return@withLock false
        ensurePending()
        if (!pendingLoaded || frameId in pending || photo.faces.isEmpty() || photo.faces.size > MAX_FACES || photo.faces.any { it.embedding.isEmpty() || it.embedding.size > MAX_DIM } || naming() != NamingState.ON || !fence(frameId, generation)) return@withLock false
        val n = bucket(frameId); val b = load(n) ?: return@withLock false
        b[frameId] = photo; dirty += n; marker(true); changed(); true
    }

    /** Writes the buckets that changed (and retries any Forget that could not be applied). A bucket that cannot be stored stays dirty and is tried again next time. */
    suspend fun flush() = lock.withLock {
        val started = checkStart()
        if (wipeUnfinished) { wipeLocked(); return@withLock }     // a wipe that did not finish is retried before anything else, from the durable flag alone: it never waits for the marker to become readable
        if (!started) return@withLock     // the marker cannot be read yet: nothing is written, a later flush retries
        when (naming()) {
            NamingState.OFF -> { wipeLocked(); return@withLock }     // naming went out of force since the puts: nothing is written, whatever is stored goes
            NamingState.UNKNOWN -> return@withLock                   // the roster is unreadable for now: keep the dirty buckets for a later flush, wipe nothing
            NamingState.ON -> {}
        }
        ensurePending(); if (pending.isNotEmpty()) applyPending() else writeDirty()
        changed()
    }

    private suspend fun writeDirty() {
        for (n in dirty.toList()) {
            val bytes = encode(loaded[n] ?: continue)
            try { if (bytes.isEmpty()) store.delete("$PREFIX$n") else store.put("$PREFIX$n", bytes); dirty -= n } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (_: Exception) { }
        }
    }

    /** Takes every pending photo out of its bucket and rewrites the buckets; an id stays pending until its bucket was read and rewritten. */
    private suspend fun applyPending() {
        for (id in pending.toList()) { val n = bucket(id); val b = load(n) ?: continue; if (b.remove(id) != null) dirty += n }
        writeDirty()
        val before = pending.size
        pending.removeAll { id -> val n = bucket(id); loaded[n] != null && n !in dirty }
        if (pending.size != before) persistPending()
    }

    /** A Forget: the photos are refused and marked pending at once (persistently), then removed from their buckets. When a bucket cannot be rewritten the marker stays and [flush] retries it (also after a restart). */
    suspend fun remove(frameIds: Collection<String>) = lock.withLock {
        ensurePending(); pending += frameIds; persistPending(); changed(); applyPending(); changed()
    }

    /** Every indexed photo id (loads all buckets once; a bucket that cannot be read is skipped). */
    suspend fun ids(): List<String> = lock.withLock { (0 until BUCKETS).flatMap { load(it)?.keys ?: emptySet() } }

    /** Removes the entries of photos that no longer exist: [existing] answers which of the given ids are still stored. */
    suspend fun prune(existing: suspend (List<String>) -> Set<String>) {
        val gone = ids().chunked(500).flatMap { chunk -> val live = existing(chunk); chunk.filter { it !in live } }
        if (gone.isNotEmpty()) remove(gone)
    }

    /** Delete all, or naming no longer in force: the memory copy and every stored bucket (the names are deleted directly, so a failing Keystore cannot leave one listed-but-unseen). */
    suspend fun wipe() = lock.withLock { wipeLocked() }

    /**
     * Deletes every stored bucket, each on its own (one failing file stops nothing); the pending-Forget list goes LAST and only when every bucket is confirmed gone (it is the only record of photos whose fingerprints must not be served).
     * The durable flag [wipeUnfinished] is set first and cleared only when nothing is left on disk, and the "something is stored" marker stays on until then, so the next run retries.
     */
    private suspend fun wipeLocked() { try { wipeBody() } finally { changed() } }     // every wipe, whoever asked, tells the viewer

    private suspend fun wipeBody() {
        setWipeOwed()
        loaded.clear(); dirty.clear()
        var failed = false
        suspend fun drop(name: String) { try { store.delete(name) } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (_: Exception) { failed = true } }
        suspend fun buckets(): List<String>? = try { store.names(PREFIX).filter { it != PENDING && it != WIPE_OWED } } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (_: Exception) { null }
        for (n in 0 until BUCKETS) drop("$PREFIX$n")
        (buckets() ?: run { failed = true; emptyList() }).forEach { drop(it) }
        val remaining = buckets()
        if (!failed && remaining != null && remaining.isEmpty()) {
            drop(PENDING)
            val pendingLeft = try { store.names(PREFIX).any { it != WIPE_OWED } } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (_: Exception) { true }
            if (!failed && !pendingLeft && clearWipeOwed()) { pending.clear(); pendingLoaded = true; marker(false); return }
        }
        pendingLoaded = false     // the pending list on disk is still the truth: read it again
        pending.clear()
        marker(true)
    }

    /** The entries still on disk after [wipe] (a test reads it; Delete all counts a leftover). */
    suspend fun stored(): Int = runCatching { store.names(PREFIX).size }.getOrDefault(0)

    private fun encode(m: Map<String, IndexedPhoto>): ByteArray {
        if (m.isEmpty()) return ByteArray(0)
        return ByteArrayOutputStream().also { o ->
            DataOutputStream(o).apply {
                writeByte(VERSION); writeInt(m.size)
                for ((id, p) in m) {
                    writeUTF(id); writeInt(p.imgW); writeInt(p.imgH); writeInt(p.faces.size)
                    for (f in p.faces) { writeFloat(f.x); writeFloat(f.y); writeFloat(f.w); writeFloat(f.h); writeFloat(f.score); writeInt(f.embedding.size); f.embedding.forEach { writeFloat(it) } }
                }
            }
        }.toByteArray()
    }

    /** Null for anything that is not a well-formed bucket (wrong version, absurd counts, trailing bytes, a non-finite number). */
    private fun decode(b: ByteArray): Map<String, IndexedPhoto>? = runCatching {
        if (b.size > MAX_BYTES) return null
        DataInputStream(ByteArrayInputStream(b)).use { i ->
            if (i.readUnsignedByte() != VERSION) return null
            val n = i.readInt(); if (n !in 0..MAX_PHOTOS) return null
            val out = HashMap<String, IndexedPhoto>()
            repeat(n) {
                val id = i.readUTF(); val w = i.readInt(); val h = i.readInt(); val nf = i.readInt()
                if (id.isEmpty() || id.length > MAX_ID || w !in 1..MAX_SIDE || h !in 1..MAX_SIDE || nf !in 1..MAX_FACES) return null
                val faces = List(nf) {
                    val x = i.readFloat(); val y = i.readFloat(); val fw = i.readFloat(); val fh = i.readFloat(); val s = i.readFloat(); val dim = i.readInt()
                    if (dim !in 1..MAX_DIM || i.available() < dim * 4) return null
                    val e = FloatArray(dim) { i.readFloat() }
                    if (!(x.isFinite() && y.isFinite() && fw.isFinite() && fh.isFinite() && s.isFinite() && e.all { it.isFinite() })) return null
                    IndexedFace(x, y, fw, fh, s, e)
                }
                out[id] = IndexedPhoto(w, h, faces)
            }
            if (i.available() != 0) return null
            out
        }
    }.getOrNull()

    /** Forget of a photo drops its fingerprints; Delete all drops them all. Retention expiry of a photo's file leaves them (the tags stay too). */
    fun listener() = object : ForgetListener {
        override suspend fun onFramesForgotten(frameIds: List<String>) { remove(frameIds) }
        override suspend fun onDeleteAll() { wipe() }
    }

    companion object {
        const val PREFIX = "faceindex/"
        private const val PENDING = "faceindex/pending"
        private const val WIPE_OWED = "faceindex/wipeowed"
        const val BUCKETS = 64
        private const val START_RETRY_MS = 1_000L
        /** The most boxes the viewer is given for one photo. */
        const val MAX_BOX_FACES = 50
        private const val VERSION = 1
        private const val MAX_PHOTOS = 200_000; private const val MAX_FACES = 64; private const val MAX_DIM = 512; private const val MAX_SIDE = 20_000; private const val MAX_ID = 200
        private const val MAX_BYTES = 64 * 1024 * 1024
    }
}

/** The process-wide index over the app's encrypted store (made on first use, so the Keystore is not touched at start). */
object FaceIndexes {
    @Volatile private var index: FaceIndex? = null
    private const val KEY = "index_present"
    private const val WIPE_KEY = "index_wipe_owed"
    fun get(context: Context): FaceIndex = index ?: synchronized(this) {
        val app = context.applicationContext
        index ?: FaceIndex(KeystoreSecureStore(app), fence(app), naming = { namingState(app) }, marker = { on -> runCatching { app.getSharedPreferences(FaceNames.PREFS, Context.MODE_PRIVATE).edit().putBoolean(KEY, on).apply() } },
            wipeFlagLoad = { runCatching { app.getSharedPreferences(FaceNames.PREFS, Context.MODE_PRIVATE).getBoolean(WIPE_KEY, false) }.getOrDefault(true) },
            wipeFlagSave = { on -> app.getSharedPreferences(FaceNames.PREFS, Context.MODE_PRIVATE).edit().putBoolean(WIPE_KEY, on).commit() }).also { index = it }
    }

    /** Naming in force now: the switch, the recogniser file and at least one person. The vault caches a clean roster (no Keystore read per photo); an unreadable one is UNKNOWN, never "nobody". */
    suspend fun namingState(app: Context): NamingState {
        if (!FaceNames.enabled(app) || !modelsReady(app)) return NamingState.OFF
        return when (val r = runCatching { FaceVaults.get().roster() }.getOrDefault(RosterRead.Unreadable)) {
            RosterRead.Empty -> NamingState.OFF
            RosterRead.Unreadable -> NamingState.UNKNOWN
            is RosterRead.Roster -> if (r.people.isEmpty()) NamingState.UNKNOWN else NamingState.ON     // only corrupt entries left: not provably empty
        }
    }

    /** The index's change signal (see [FaceIndex.version]): the viewer re-reads its boxes when it moves. */
    fun version(context: Context): StateFlow<Long> = get(context).version

    /** The viewer's read of one photo's face boxes (geometry only). Unavailable while naming is off (nothing is opened then); a cheap prefs check says when nothing is stored at all. Call off the main thread. */
    suspend fun boxes(context: Context, frameId: String): FaceBoxesRead {
        val app = context.applicationContext
        if (!FaceNames.enabled(app)) return FaceBoxesRead.Unavailable
        if (!mayExist(app)) return FaceBoxesRead.None
        return runCatching { get(app).boxes(frameId) }.getOrElse { if (it is kotlinx.coroutines.CancellationException) throw it; FaceBoxesRead.Unavailable }
    }

    /** True when something may be stored (a cheap check, so "naming is off, wipe whatever is left" does not open the Keystore every time). */
    fun mayExist(context: Context): Boolean = runCatching { context.applicationContext.getSharedPreferences(FaceNames.PREFS, Context.MODE_PRIVATE).getBoolean(KEY, false) }.getOrDefault(true)

    /** The index exists only while naming is in force (policy v1.20): wipes it when the switch goes off, the recogniser is gone or the roster is DEFINITELY empty (an unreadable roster wipes nothing). */
    suspend fun wipeIfNotNaming(context: Context) { if (mayExist(context) && namingState(context.applicationContext) == NamingState.OFF) get(context).wipe() }

    /** True while a wipe did not finish: fingerprints may still be on disk (a cheap prefs read). */
    suspend fun wipeOwed(context: Context): Boolean = runCatching { context.applicationContext.getSharedPreferences(FaceNames.PREFS, Context.MODE_PRIVATE).getBoolean(WIPE_KEY, false) }.getOrDefault(true) || runCatching { get(context).wipeOwedChecked() }.getOrDefault(true)

    /** The Delete all and Forget fence through the provenance gate (the one place that compares the wipe generation and checks the photo is still there and not forgotten). */
    fun fence(context: Context): suspend (String, Long) -> Boolean = { frameId, g ->
        com.rokid.context.provenance.ProvenanceGate.forGraph(com.rokid.context.memory.MemoryGraph.get(context)).check(com.rokid.context.model.PayloadSources.stored(listOf(frameId), emptyList()), g, requirePresent = true) !is com.rokid.context.provenance.ProvenanceGate.Verdict.Denied
    }
    /** The recogniser files are on the phone (a test seam). */
    @Volatile internal var modelsReady: (Context) -> Boolean = { DetectionEngines.faceNamesReady(it) }
    internal fun installForTests(i: FaceIndex?) { synchronized(this) { index = i; modelsReady = { DetectionEngines.faceNamesReady(it) } } }
}
