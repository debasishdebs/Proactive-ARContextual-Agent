package com.rokid.context.work.mydetails

import com.rokid.context.ai.detect.EnrolledPerson
import com.rokid.context.ai.detect.FaceVault
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException

/**
 * The face vault kept in the encrypted [SecureStore] (v1.4.1): per person `faces/<id>/meta` (JSON name and, optionally, relation), `faces/<id>/templates` (a small binary float table) and, optionally, `faces/<id>/thumb` (JPEG). Everything is sealed
 * at rest by the store. A missing, corrupt or tampered entry drops that person from [people] and never throws. [save] writes the templates LAST and clears them FIRST, so a failed save never leaves a visible half person.
 * Only `faces/` entries are touched (My details entries are not). Nothing here logs a name or a number.
 */
class SecureFaceVault(private val store: SecureStore) : FaceVault {
    /** The decoded people, kept for [CACHE_MS]: the detection backfill asks for them for every photo, and each read is a Keystore decryption of three entries per person (about 70 for 24 people). Any change made through this vault drops it; the version guard keeps a read that raced a change from being cached. */
    @Volatile private var cached: List<EnrolledPerson>? = null
    @Volatile private var cachedAt = 0L
    private val version = java.util.concurrent.atomic.AtomicLong()
    private fun drop() { version.incrementAndGet(); cached = null }

    override suspend fun people(): List<EnrolledPerson> {
        val hit = cached
        if (hit != null && android.os.SystemClock.elapsedRealtime() - cachedAt < CACHE_MS) return hit
        val v = version.get()
        val ids = runCatching { store.names(PREFIX) }.getOrDefault(emptyList()).filter { it.endsWith(META) }.map { it.removePrefix(PREFIX).removeSuffix(META) }.filter { ID.matches(it) }
        val read = ids.mapNotNull { id -> runCatching { read(id) }.getOrNull() }
        if (version.get() == v) { cached = read; cachedAt = android.os.SystemClock.elapsedRealtime() }
        return read
    }

    private suspend fun read(id: String): EnrolledPerson? {
        val meta = JSONObject(String(store.get("$PREFIX$id$META") ?: return null, Charsets.UTF_8))
        val name = meta.getString("name").takeIf { it.isNotBlank() } ?: return null
        val templates = decode(store.get("$PREFIX$id$TEMPLATES") ?: return null) ?: return null
        return EnrolledPerson(id, name, templates, store.get("$PREFIX$id$THUMB"), meta.optString("relation", "").takeIf { it.isNotBlank() })   // entries from before relations have none
    }

    /** Replaces the person's entries. Throws [IOException] when anything could not be stored; then no part of this person remains. */
    override suspend fun save(person: EnrolledPerson) {
        if (!ID.matches(person.id) || person.templates.isEmpty()) throw IOException("bad person")
        val base = "$PREFIX${person.id}"
        drop()
        try {
            store.delete(base + TEMPLATES)      // an older version of this person is invisible from here until the new templates are written
            store.put(base + META, JSONObject().put("name", person.name).apply { person.relation?.takeIf { it.isNotBlank() }?.let { put("relation", it) } }.toString().toByteArray(Charsets.UTF_8))
            val thumb = person.thumbnail
            if (thumb != null) store.put(base + THUMB, thumb) else store.delete(base + THUMB)
            store.put(base + TEMPLATES, encode(person.templates))
        } catch (e: Exception) {
            runCatching { removeEntries(person.id) }
            throw if (e is IOException) e else IOException("not stored", e)
        } finally { drop() }
    }

    override suspend fun remove(personId: String) { drop(); try { if (ID.matches(personId)) removeEntries(personId) } finally { drop() } }

    override suspend fun wipe() { drop(); try { store.names(PREFIX).forEach { store.delete(it) } } finally { drop() } }

    private suspend fun removeEntries(id: String) { for (s in listOf(TEMPLATES, META, THUMB)) store.delete("$PREFIX$id$s") }

    private fun encode(templates: List<FloatArray>): ByteArray = ByteArrayOutputStream().also { o ->
        DataOutputStream(o).apply { writeInt(templates.size); writeInt(templates[0].size); templates.forEach { t -> require(t.size == templates[0].size); t.forEach { writeFloat(it) } } }
    }.toByteArray()

    private fun decode(b: ByteArray): List<FloatArray>? = runCatching {
        DataInputStream(ByteArrayInputStream(b)).use { i ->
            val n = i.readInt(); val dim = i.readInt()
            if (n !in 1..MAX_TEMPLATES || dim !in 1..MAX_DIM || b.size != 8 + 4 * n * dim) return null
            List(n) { FloatArray(dim) { i.readFloat() } }.takeIf { l -> l.all { t -> t.all { it.isFinite() } } }
        }
    }.getOrNull()

    private companion object {
        const val PREFIX = "faces/"; const val META = "/meta"; const val TEMPLATES = "/templates"; const val THUMB = "/thumb"
        const val MAX_TEMPLATES = 16; const val MAX_DIM = 512; const val CACHE_MS = 5 * 60_000L
        /** Ids are made by the app (a UUID); anything else is refused so an id can never carry a path. */
        val ID = Regex("[A-Za-z0-9-]{1,64}")
    }
}
