package com.rokid.context.work.frames.detect

import android.content.Context
import com.rokid.context.ai.detect.FaceBox
import com.rokid.context.ai.detect.FaceResult
import com.rokid.context.memory.forget.ForgetListener
import com.rokid.context.work.mydetails.KeystoreSecureStore
import com.rokid.context.work.mydetails.SecureStore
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

/**
 * The face fingerprint index (v1.20): for every photo with a face, its faces' boxes and SFace embeddings, so a new person is matched against stored fingerprints without opening a photo or running a model. Kept in the
 * Keystore-encrypted [SecureStore] (the phone database is not encrypted), in [BUCKETS] large blobs `faceindex/<n>` (a photo lives in the bucket of its id's hash): each blob is decrypted at most once per process and
 * rewritten by [flush], never once per photo. A blob that cannot be read or authenticated reads as empty and its photos are indexed again; nothing here throws to a caller. The `my_details` folder is excluded from backup and
 * device transfer (BackupRulesTest); Forget of a photo and Delete all come through [listener]. Nothing is logged.
 */
class FaceIndex(
    private val store: SecureStore,
    /** Asked with the generation captured before a photo was read: false when Delete all ran since (production: the provenance gate). */
    private val fence: suspend (generation: Long) -> Boolean = { true },
) {
    private val lock = Mutex()
    private val loaded = HashMap<Int, MutableMap<String, IndexedPhoto>>()
    private val dirty = HashSet<Int>()

    private fun bucket(frameId: String) = (frameId.hashCode() and 0x7fffffff) % BUCKETS

    private suspend fun load(n: Int): MutableMap<String, IndexedPhoto> = loaded.getOrPut(n) {
        (runCatching { store.get("$PREFIX$n") }.getOrNull()?.let { decode(it) } ?: emptyMap()).toMutableMap()
    }

    suspend fun get(frameId: String): IndexedPhoto? = lock.withLock { load(bucket(frameId))[frameId] }

    /** Keeps [photo] for [frameId] in memory until [flush]. Refused (false) when Delete all ran since [generation] was captured, or there is nothing usable to keep. */
    suspend fun put(frameId: String, photo: IndexedPhoto, generation: Long): Boolean = lock.withLock {
        if (!fence(generation) || photo.faces.isEmpty() || photo.faces.size > MAX_FACES || photo.faces.any { it.embedding.isEmpty() || it.embedding.size > MAX_DIM }) return@withLock false
        val n = bucket(frameId); load(n)[frameId] = photo; dirty += n; true
    }

    /** Writes the buckets that changed. A bucket that cannot be stored stays dirty and is tried again next time. */
    suspend fun flush() = lock.withLock { writeDirty() }

    private suspend fun writeDirty() {
        for (n in dirty.toList()) {
            val bytes = encode(loaded[n] ?: continue)
            try { if (bytes.isEmpty()) store.delete("$PREFIX$n") else store.put("$PREFIX$n", bytes); dirty -= n } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (_: Exception) { }
        }
    }

    /** Drops the photos' entries at once (a Forget must not wait for the next flush). */
    suspend fun remove(frameIds: Collection<String>) = lock.withLock {
        for (id in frameIds) { val n = bucket(id); if (load(n).remove(id) != null) dirty += n }
        writeDirty()
    }

    /** Every indexed photo id (loads all buckets once). */
    suspend fun ids(): List<String> = lock.withLock { (0 until BUCKETS).flatMap { load(it).keys } }

    /** Removes the entries of photos that no longer exist: [existing] answers which of the given ids are still stored. */
    suspend fun prune(existing: suspend (List<String>) -> Set<String>) {
        val gone = ids().chunked(500).flatMap { chunk -> val live = existing(chunk); chunk.filter { it !in live } }
        if (gone.isNotEmpty()) remove(gone)
    }

    /** Delete all: the memory copy and every stored bucket. */
    suspend fun wipe() = lock.withLock {
        loaded.clear(); dirty.clear()
        try { store.names(PREFIX).forEach { store.delete(it) } } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (_: Exception) { }
    }

    /** The buckets still on disk after [wipe] (a test reads it; Delete all counts a leftover). */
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
        const val BUCKETS = 64
        private const val VERSION = 1
        private const val MAX_PHOTOS = 200_000; private const val MAX_FACES = 64; private const val MAX_DIM = 512; private const val MAX_SIDE = 20_000; private const val MAX_ID = 200
        private const val MAX_BYTES = 64 * 1024 * 1024
    }
}

/** The process-wide index over the app's encrypted store (made on first use, so the Keystore is not touched at start). */
object FaceIndexes {
    @Volatile private var index: FaceIndex? = null
    fun get(context: Context): FaceIndex = index ?: synchronized(this) { index ?: FaceIndex(KeystoreSecureStore(context.applicationContext), fence(context.applicationContext)).also { index = it } }

    /** The Delete all fence through the provenance gate (the one place that compares the wipe generation). */
    fun fence(context: Context): suspend (Long) -> Boolean = { g -> com.rokid.context.provenance.ProvenanceGate.forGraph(com.rokid.context.memory.MemoryGraph.get(context)).check(emptyList<String>(), g) !is com.rokid.context.provenance.ProvenanceGate.Verdict.Denied }
    internal fun installForTests(i: FaceIndex?) { synchronized(this) { index = i } }
}
