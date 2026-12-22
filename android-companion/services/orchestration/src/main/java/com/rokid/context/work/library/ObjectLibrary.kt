package com.rokid.context.work.library

import com.rokid.context.work.mydetails.SecureStore
import com.rokid.context.work.mydetails.StoreRead
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject
import java.io.InputStream
import java.util.UUID

/** One saved object as the Library lists it. The photo numbers are those of "Looks like this" ([positiveNumbers]) and "Not this" ([negativeNumbers]). Its words are the owner's own: never log them. */
data class LibraryObject(val id: String, val name: String, val category: String, val notes: String, val positiveNumbers: List<Int> = emptyList(), val negativeNumbers: List<Int> = emptyList()) {
    val positive get() = positiveNumbers.size
    val negative get() = negativeNumbers.size
}

/**
 * What the Library holds. [unreadable] are ids whose record cannot be read (corrupt, orphaned photos, or a Keystore error that may pass): the screen lists them with a Remove action.
 * [hidden] counts stored files that could not be read at all and so have no known id (they are removed only by Delete all).
 */
class ObjectListing(val objects: List<LibraryObject>, val unreadable: List<String>, val hidden: Int)

enum class ObjectRefusal { NAME, CATEGORY, NOTES, DUPLICATE, TOO_MANY_OBJECTS, TOO_MANY_PHOTOS, NOT_AN_IMAGE, TOO_BIG, UNREADABLE_STORE, MISSING, NOT_STORED, NOT_REMOVED }

sealed class ObjectOutcome<out T> {
    data class Done<T>(val value: T) : ObjectOutcome<T>()
    data class Refused(val why: ObjectRefusal) : ObjectOutcome<Nothing>()
}

/**
 * The owner's custom objects (v1.32 Library, Objects tab): an organised collection, no matching yet. Everything lives in the Keystore-encrypted [SecureStore] (the backup-excluded `my_details` folder, so Delete all
 * and Wipe my details remove it with the rest): `objects/<id>/meta` (JSON), `objects/<id>/pos-<n>` and `objects/<id>/neg-<n>` (photos already normalised by [PhotoNormaliser]).
 * Later: drawing boxes in photos, automatic matching, an Ask boost and capture from the glasses.
 *
 * Every read is tri-state: a read that FAILED is never "absent", so a failure never leads to a delete or an overwrite; a duplicate or cap check that cannot be completed refuses. All mutators take one process-wide
 * lock and never call each other; the caps are checked inside it.
 * Accepted limits: an add or import that overlaps Wipe my details or Delete all (which hold their own locks) can leave one entry behind; a header that changed between the listing and a read is not re-listed.
 */
class ObjectLibrary(
    private val store: SecureStore,
    private val normalise: (ByteArray) -> ByteArray? = PhotoNormaliser::normalise,
    private val newId: () -> String = { UUID.randomUUID().toString() },
) {
    private class Entry(val id: String, val names: MutableList<String> = ArrayList(), var hasMeta: Boolean = false, val pos: MutableList<Int> = ArrayList(), val neg: MutableList<Int> = ArrayList())
    private class Scan(val entries: Map<String, Entry>, val inconclusive: Int, val damaged: Int)
    private sealed class Meta { class Ok(val name: String, val category: String, val notes: String) : Meta(); object Bad : Meta(); object Unreadable : Meta() }

    /** Null when the store cannot be listed (the folder is unreadable): callers refuse or keep what they showed. Cancellation is never swallowed. */
    private suspend fun scan(): Scan? {
        val l = try { store.listChecked(PREFIX) } catch (e: CancellationException) { throw e } catch (_: Exception) { return null }
        val map = LinkedHashMap<String, Entry>()
        for (name in l.names) {
            val parts = name.removePrefix(PREFIX).split('/')
            if (parts.size != 2 || !ID.matches(parts[0])) continue
            val e = map.getOrPut(parts[0]) { Entry(parts[0]) }
            e.names += name
            val leaf = parts[1]
            when {
                leaf == META -> e.hasMeta = true
                leaf.startsWith(POS) -> leaf.removePrefix(POS).toIntOrNull()?.let { e.pos += it }
                leaf.startsWith(NEG) -> leaf.removePrefix(NEG).toIntOrNull()?.let { e.neg += it }
            }
        }
        return Scan(map, l.transientFailures, l.corruptCount)
    }

    private suspend fun meta(id: String): Meta = when (val r = try { store.getChecked(metaName(id)) } catch (e: CancellationException) { throw e } catch (_: Exception) { StoreRead.Unreadable }) {
        is StoreRead.Data -> try {
            val j = JSONObject(String(r.bytes, Charsets.UTF_8))
            val name = cleanName(j.getString("name")); val cat = cleanCategory(j.getString("category"))
            if (name == null || cat == null) Meta.Bad else Meta.Ok(name, cat, j.optString("notes"))
        } catch (_: Exception) { Meta.Bad }
        StoreRead.Absent, StoreRead.Corrupt -> Meta.Bad
        StoreRead.Unreadable -> Meta.Unreadable
    }

    /** The objects (name order), the unreadable records and the hidden files; null when the folder cannot be listed. */
    suspend fun list(): ObjectListing? = lock.withLock {
        val s = scan() ?: return null
        val ok = ArrayList<LibraryObject>(); val bad = ArrayList<String>()
        for (e in s.entries.values) when (val m = meta(e.id)) {
            is Meta.Ok -> ok += LibraryObject(e.id, m.name, m.category, m.notes, e.pos.sorted(), e.neg.sorted())
            else -> bad += e.id
        }
        ObjectListing(ok.sortedWith(compareBy({ it.name.lowercase() }, { it.id })), bad.sorted(), s.inconclusive + s.damaged)
    }

    suspend fun add(name: String, category: String, notes: String): ObjectOutcome<String> = lock.withLock {
        val n = cleanName(name) ?: return ObjectOutcome.Refused(ObjectRefusal.NAME)
        val c = cleanCategory(category) ?: return ObjectOutcome.Refused(ObjectRefusal.CATEGORY)
        val no = cleanNotes(notes) ?: return ObjectOutcome.Refused(ObjectRefusal.NOTES)
        val s = scan()?.takeIf { it.inconclusive == 0 } ?: return ObjectOutcome.Refused(ObjectRefusal.UNREADABLE_STORE)
        if (s.entries.size >= MAX_OBJECTS) return ObjectOutcome.Refused(ObjectRefusal.TOO_MANY_OBJECTS)
        duplicate(s, null, n, c)?.let { return ObjectOutcome.Refused(it) }
        val id = newId()
        if (!put(id, n, c, no)) return ObjectOutcome.Refused(ObjectRefusal.NOT_STORED)
        ObjectOutcome.Done(id)
    }

    /** Renames, re-categorises or re-words an object whose record is readable; its photos stay. */
    suspend fun update(id: String, name: String, category: String, notes: String): ObjectOutcome<Unit> = lock.withLock {
        val n = cleanName(name) ?: return ObjectOutcome.Refused(ObjectRefusal.NAME)
        val c = cleanCategory(category) ?: return ObjectOutcome.Refused(ObjectRefusal.CATEGORY)
        val no = cleanNotes(notes) ?: return ObjectOutcome.Refused(ObjectRefusal.NOTES)
        val s = scan()?.takeIf { it.inconclusive == 0 } ?: return ObjectOutcome.Refused(ObjectRefusal.UNREADABLE_STORE)
        if (id !in s.entries) return ObjectOutcome.Refused(ObjectRefusal.MISSING)
        when (meta(id)) { is Meta.Ok -> Unit; Meta.Bad -> return ObjectOutcome.Refused(ObjectRefusal.MISSING); Meta.Unreadable -> return ObjectOutcome.Refused(ObjectRefusal.UNREADABLE_STORE) }
        duplicate(s, id, n, c)?.let { return ObjectOutcome.Refused(it) }
        if (!put(id, n, c, no)) return ObjectOutcome.Refused(ObjectRefusal.NOT_STORED)
        ObjectOutcome.Done(Unit)
    }

    /** Reads, checks and stores one picked photo as a positive ("Looks like this") or negative ("Not this") example. The file is read and decoded BEFORE the lock; the caps are checked inside it. Done = the photo's number. */
    suspend fun addPhoto(id: String, positive: Boolean, open: () -> InputStream?): ObjectOutcome<Int> {
        val raw = try { open()?.use(::readBounded) } catch (e: CancellationException) { throw e } catch (_: Exception) { null } ?: return ObjectOutcome.Refused(ObjectRefusal.NOT_AN_IMAGE)
        if (raw.size > PhotoNormaliser.MAX_BYTES) return ObjectOutcome.Refused(ObjectRefusal.TOO_BIG)
        val jpeg = normalise(raw) ?: return ObjectOutcome.Refused(ObjectRefusal.NOT_AN_IMAGE)
        return lock.withLock {
            val s = scan()?.takeIf { it.inconclusive == 0 } ?: return ObjectOutcome.Refused(ObjectRefusal.UNREADABLE_STORE)
            val e = s.entries[id] ?: return ObjectOutcome.Refused(ObjectRefusal.MISSING)
            when (meta(id)) { is Meta.Ok -> Unit; Meta.Bad -> return ObjectOutcome.Refused(ObjectRefusal.MISSING); Meta.Unreadable -> return ObjectOutcome.Refused(ObjectRefusal.UNREADABLE_STORE) }
            val side = if (positive) e.pos else e.neg
            if (side.size >= MAX_PHOTOS_PER_SIDE || e.pos.size + e.neg.size >= MAX_PHOTOS) return ObjectOutcome.Refused(ObjectRefusal.TOO_MANY_PHOTOS)
            val n = (0 until MAX_PHOTO_NUMBER).first { it !in side }   // the lowest free number: numbers stay below MAX_PHOTO_NUMBER, so every photo name can be derived from the id
            try { store.put(photoName(id, positive, n), jpeg) } catch (e2: CancellationException) { throw e2 } catch (_: Exception) { return ObjectOutcome.Refused(ObjectRefusal.NOT_STORED) }
            ObjectOutcome.Done(n)
        }
    }

    /** The stored (already normalised) JPEG, or null when absent or unreadable. */
    suspend fun photo(id: String, positive: Boolean, n: Int): ByteArray? =
        (try { store.getChecked(photoName(id, positive, n)) } catch (e: CancellationException) { throw e } catch (_: Exception) { null } as? StoreRead.Data)?.bytes

    suspend fun removePhoto(id: String, positive: Boolean, n: Int): ObjectOutcome<Unit> = lock.withLock {
        try { store.delete(photoName(id, positive, n)) } catch (e: CancellationException) { throw e } catch (_: Exception) { return ObjectOutcome.Refused(ObjectRefusal.NOT_REMOVED) }
        ObjectOutcome.Done(Unit)
    }

    /**
     * Removes an object and all its photos (also an unreadable record), BY FILE NAME: the listed names plus every name a photo can have ([allNames]), so a photo whose header is corrupt or unreadable is removed too. The photos
     * go first, each on its own (one that cannot be deleted stops nothing); the record goes last and only when every photo is gone, so a failure leaves a listed object that can simply be removed again.
     */
    suspend fun delete(id: String): ObjectOutcome<Unit> = lock.withLock {
        if (!ID.matches(id)) return ObjectOutcome.Refused(ObjectRefusal.MISSING)
        val s = scan() ?: return ObjectOutcome.Refused(ObjectRefusal.UNREADABLE_STORE)
        var failure = false
        for (n in ((s.entries[id]?.names ?: emptyList<String>()) + allNames(id)).distinct().filter { it != metaName(id) }) try { store.delete(n) } catch (c: CancellationException) { throw c } catch (_: Exception) { failure = true }
        if (!failure) try { store.delete(metaName(id)) } catch (c: CancellationException) { throw c } catch (_: Exception) { failure = true }
        if (failure) ObjectOutcome.Refused(ObjectRefusal.NOT_REMOVED) else ObjectOutcome.Done(Unit)
    }

    /** A duplicate (same name and category, ignoring case) among the other readable records, or UNREADABLE_STORE when one of them could not be read (the check is then inconclusive). */
    private suspend fun duplicate(s: Scan, self: String?, name: String, category: String): ObjectRefusal? {
        for (e in s.entries.values) {
            if (e.id == self) continue
            when (val m = meta(e.id)) {
                is Meta.Ok -> if (m.name.equals(name, ignoreCase = true) && m.category.equals(category, ignoreCase = true)) return ObjectRefusal.DUPLICATE
                Meta.Unreadable -> return ObjectRefusal.UNREADABLE_STORE
                Meta.Bad -> Unit
            }
        }
        return null
    }

    private suspend fun put(id: String, name: String, category: String, notes: String): Boolean =
        try { store.put(metaName(id), JSONObject().put("v", 1).put("name", name).put("category", category).put("notes", notes).toString().toByteArray(Charsets.UTF_8)); true } catch (e: CancellationException) { throw e } catch (_: Exception) { false }

    /** At most one byte more than the limit: enough to refuse a huge file without holding it. */
    private fun readBounded(i: InputStream): ByteArray {
        val out = java.io.ByteArrayOutputStream(); val buf = ByteArray(64 * 1024); var total = 0
        while (total <= PhotoNormaliser.MAX_BYTES) { val n = i.read(buf); if (n < 0) break; out.write(buf, 0, n); total += n }
        return out.toByteArray()
    }

    companion object {
        const val PREFIX = "objects/"
        private const val META = "meta"
        private const val POS = "pos-"
        private const val NEG = "neg-"
        private val ID = Regex("[A-Za-z0-9-]{1,40}")
        const val MAX_OBJECTS = 100
        const val MAX_PHOTOS_PER_SIDE = 8
        const val MAX_PHOTOS = 16
        /** Photo numbers are 0 until this on each side. */
        const val MAX_PHOTO_NUMBER = 16
        const val MAX_NAME = 40
        const val MAX_CATEGORY = 30
        const val MAX_NOTES = 200
        val PRESET_CATEGORIES = listOf("Furniture", "Electronics", "Appliance", "Toy", "Food", "Document", "Tool", "Plant", "Pet", "Clothing", "Other")
        /** One lock for the folder, whichever instance asks (every [ObjectLibrary] shares the one `my_details` folder). */
        private val lock = Mutex()

        fun metaName(id: String) = "$PREFIX$id/$META"
        /** Every file name an object can have: its record and each possible photo, whatever their headers say. Deleting by these needs no header read. */
        fun allNames(id: String): List<String> = listOf(metaName(id)) + (0 until MAX_PHOTO_NUMBER).flatMap { listOf(photoName(id, true, it), photoName(id, false, it)) }
        fun photoName(id: String, positive: Boolean, n: Int) = "$PREFIX$id/${if (positive) POS else NEG}$n"

        private fun clean(raw: String, max: Int, allowNewline: Boolean = false): String? {
            val t = raw.trim()
            return if (t.length <= max && t.none { it.isISOControl() && !(allowNewline && it == '\n') }) t else null
        }
        /** Trimmed, 1..[MAX_NAME] characters; null when blank, too long or holding control characters. */
        fun cleanName(raw: String): String? = clean(raw, MAX_NAME)?.takeIf { it.isNotEmpty() }
        /** A preset or a custom category: trimmed, 1..[MAX_CATEGORY] characters. */
        fun cleanCategory(raw: String): String? = clean(raw, MAX_CATEGORY)?.takeIf { it.isNotEmpty() }
        /** Optional: trimmed, up to [MAX_NOTES] characters (empty is fine). */
        fun cleanNotes(raw: String): String? = clean(raw, MAX_NOTES, allowNewline = true)
    }
}
