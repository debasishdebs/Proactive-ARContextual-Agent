package com.rokid.context.work.mydetails

import com.rokid.context.ai.detect.EnrolledPerson
import com.rokid.context.ai.detect.FaceVault
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import kotlinx.coroutines.sync.withLock

/** What a roster read found: the people ([Roster], possibly none left readable), DEFINITELY nobody ([Empty]), or a failure that may pass ([Unreadable]: nothing can be concluded). */
sealed class RosterRead { /** [unknown]: ids that have template or thumbnail entries but whose meta could not be read (an enrolment that is there but cannot be listed right now), and never swept, and a names pass must not run past photos while any exists. */
    class Roster(val people: List<EnrolledPerson>, val unknown: Set<String> = emptySet()) : RosterRead(); object Empty : RosterRead(); object Unreadable : RosterRead() }

/** The roster of any vault with its certainty (only the encrypted vault can be unreadable). */
suspend fun FaceVault.roster(): RosterRead = if (this is SecureFaceVault) peopleChecked() else people().let { if (it.isEmpty()) RosterRead.Empty else RosterRead.Roster(it) }

/** [roster] read afresh, never from the cache (an owner action that deletes data decides on what is stored NOW). */
suspend fun FaceVault.rosterFresh(): RosterRead = if (this is SecureFaceVault) peopleChecked(fresh = true) else roster()

/**
 * The face vault kept in the encrypted [SecureStore] (v1.4.1): per person `faces/<id>/meta` (JSON name and, optionally, relation), `faces/<id>/templates` (a small binary float table) and, optionally, `faces/<id>/thumb` (JPEG) and `faces/<id>/negatives` (v1.26: the "Not them" faces, the same table format, at most 32). Everything is sealed
 * at rest by the store. A missing, corrupt or tampered entry drops that person from [people] and never throws. [save] writes the templates LAST and clears them FIRST, so a failed save never leaves a visible half person.
 * Only `faces/` entries are touched (My details entries are not). Nothing here logs a name or a number.
 */
class SecureFaceVault(private val store: SecureStore, private val clock: () -> Long = android.os.SystemClock::elapsedRealtime) : FaceVault {
    /** Every change (save, setTemplates, setRelation, remove, wipe) runs under this one lock: they are rare, and none can read the old person, lose a race to a removal and write the person back. */
    private val mutate = kotlinx.coroutines.sync.Mutex()
    /** An unreadable entry header cannot be attributed to a person: it blocks the roster, but not for ever. The first such failure and how many checks saw it. */
    @Volatile private var headerFailSince = 0L
    @Volatile private var headerFailChecks = 0
    /** The last roster read and when: a clean one (people or definitely nobody) is kept for [CACHE_MS], an unreadable one for [UNREADABLE_MS], so a persistently odd state costs one scan per 30 s and never one per photo. Any change made through this vault drops it; the version guard keeps a read that raced a change from being cached. */
    @Volatile private var cached: RosterRead? = null
    @Volatile private var cachedAt = 0L
    private val version = java.util.concurrent.atomic.AtomicLong()
    private val saving = java.util.concurrent.atomic.AtomicInteger()
    private fun drop() { version.incrementAndGet(); cached = null }

    override suspend fun people(): List<EnrolledPerson> = (peopleChecked() as? RosterRead.Roster)?.people ?: emptyList()

    /**
     * The roster with its certainty, from ONE classified pass over `faces/`: [RosterRead.Empty] when the listing succeeded and no readable person is there and nothing failed transiently; [RosterRead.Unreadable] when the listing
     * or a person's entries failed in a way that may pass (the Keystore, the disk). A corrupt or half-saved person is definitely not a person: it never blocks Empty and is deleted best-effort. Entries outside `faces/` never count.
     */
    suspend fun peopleChecked(fresh: Boolean = false): RosterRead {
        val hit = cached
        if (!fresh && hit != null && clock() - cachedAt < (if (hit === RosterRead.Unreadable) UNREADABLE_MS else CACHE_MS)) return hit
        val v = version.get()
        fun remember(r: RosterRead): RosterRead { if (version.get() == v) { cached = r; cachedAt = clock() }; return r }
        val listed = try { store.listChecked(PREFIX) } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (_: Exception) { return remember(RosterRead.Unreadable) }
        // an unreadable header belongs to no known person (its name is unknown), so it counts against everyone: conservative, but bounded. After the same failure has been seen by several checks over more than HEADER_BLOCK_MS it stops
        // blocking a roster that has readable people; it NEVER lets "nobody" be concluded (the index is not wiped on it).
        var headerIgnored = false
        if (listed.transientFailures > 0) {
            val now = clock()
            if (headerFailChecks == 0) headerFailSince = now
            headerFailChecks++
            headerIgnored = headerFailChecks >= HEADER_BLOCK_CHECKS && now - headerFailSince > HEADER_BLOCK_MS
            if (!headerIgnored) return remember(RosterRead.Unreadable)
        } else headerFailChecks = 0
        val ids = listed.names.filter { it.endsWith(META) }.map { it.removePrefix(PREFIX).removeSuffix(META) }.filter { ID.matches(it) }
        val read = ArrayList<EnrolledPerson>(); val notPeople = ArrayList<String>(); val badNegatives = HashSet<String>()
        // entries without a LISTED meta: after a removal that stopped part way (the meta goes first) they are no person and hold biometric data, so a CLEAN listing sweeps them; when some header could not be read the meta may simply be
        // among the unreadable ones, so they are unknown, never swept
        val metaless = listed.names.filter { it.endsWith(TEMPLATES) || it.endsWith(THUMB) || it.endsWith(NEGATIVES) }.map { it.removePrefix(PREFIX).substringBefore('/') }.filter { ID.matches(it) && it !in ids }.distinct()
        val clean = listed.transientFailures == 0
        if (clean) notPeople += metaless
        for (id in ids) when (val r = try { readChecked(id) } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (_: Exception) { Read.Unreadable }) {
            is Read.Person -> { read += r.person; if (r.negativesBad) badNegatives += id }
            Read.Skipped -> notPeople += id
            Read.Unreadable -> return remember(RosterRead.Unreadable)
        }
        // a save or a removal that overlapped this read can leave a person half there for a moment: never conclude "nobody" (or sweep) from such a read
        if (headerIgnored && read.isEmpty()) return remember(RosterRead.Unreadable)
        val overlapped = saving.get() > 0 || version.get() != v
        if (read.isEmpty() && overlapped) return RosterRead.Unreadable
        if (notPeople.isNotEmpty() && overlapped) return RosterRead.Unreadable
        if (!clean && metaless.isNotEmpty() && read.isEmpty()) return remember(RosterRead.Unreadable)
        val result = remember(if (read.isEmpty()) RosterRead.Empty else RosterRead.Roster(read, if (clean) emptySet() else metaless.toSet()))
        if (clean && notPeople.isNotEmpty() && saving.get() == 0 && version.get() == v) for (id in notPeople) runCatching { removeEntries(id) }     // a save writes the templates LAST: never sweep while one runs
        if (clean && badNegatives.isNotEmpty() && saving.get() == 0 && version.get() == v) for (id in badNegatives) resetCorruptNegatives(id)
        return result
    }

    /** [Person.negativesBad]: the negatives entry is DEFINITELY corrupt (failed authentication or malformed): it counts as no negatives and is deleted (see [resetCorruptNegatives]); a merely unreadable one is never this. */
    private sealed class Read { class Person(val person: EnrolledPerson, val negativesBad: Boolean = false) : Read(); object Skipped : Read(); object Unreadable : Read() }

    private suspend fun readChecked(id: String): Read {
        val meta = when (val m = store.getChecked("$PREFIX$id$META")) { is StoreRead.Data -> m.bytes; StoreRead.Unreadable -> return Read.Unreadable; else -> return Read.Skipped }
        val tpl = when (val t = store.getChecked("$PREFIX$id$TEMPLATES")) { is StoreRead.Data -> t.bytes; StoreRead.Unreadable -> return Read.Unreadable; else -> return Read.Skipped }
        val thumb = (store.getChecked("$PREFIX$id$THUMB") as? StoreRead.Data)?.bytes     // optional: an unreadable or corrupt thumbnail is simply no thumbnail, never a blocked roster
        // the negatives are what keeps a look-alike from being named: an entry that cannot be read right now is NOT "no negatives" (the whole roster is unreadable for now)
        var negativesBad = false
        val negatives = when (val n = store.getChecked("$PREFIX$id$NEGATIVES")) {
            is StoreRead.Data -> decode(n.bytes, MAX_NEGATIVES) ?: run { negativesBad = true; emptyList() }
            StoreRead.Absent -> emptyList()
            StoreRead.Corrupt -> { negativesBad = true; emptyList() }
            StoreRead.Unreadable -> return Read.Unreadable
        }
        val m = runCatching { JSONObject(String(meta, Charsets.UTF_8)) }.getOrNull() ?: return Read.Skipped
        val name = m.optString("name", "").takeIf { it.isNotBlank() } ?: return Read.Skipped
        val templates = decode(tpl, MAX_TEMPLATES) ?: return Read.Skipped
        return Read.Person(EnrolledPerson(id, name, templates, thumb, m.optString("relation", "").takeIf { it.isNotBlank() }, negatives), negativesBad)
    }

    private val corrReset = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    override suspend fun takeCorrectionsReset(): Set<String> = HashSet(corrReset).also { corrReset.removeAll(it) }

    /** A DEFINITELY corrupt negatives entry (the read said Corrupt, or the bytes are malformed) is deleted under the lock after a fresh look; only when the delete succeeded is the one-time "corrections reset" note kept. A failed delete leaves it for the next read. */
    private suspend fun resetCorruptNegatives(id: String) = mutate.withLock {
        val name = "$PREFIX$id$NEGATIVES"
        val bad = when (val r = store.getChecked(name)) { is StoreRead.Data -> decode(r.bytes, MAX_NEGATIVES) == null; StoreRead.Corrupt -> true; else -> false }
        if (bad) { drop(); try { store.delete(name); corrReset += id } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (_: Exception) { } finally { drop() } }
    }

    /** Replaces the person's entries. Throws [IOException] when anything could not be stored; then no part of this person remains. */
    override suspend fun save(person: EnrolledPerson) = mutate.withLock { saveLocked(person) }

    private suspend fun saveLocked(person: EnrolledPerson) {
        if (!ID.matches(person.id) || person.templates.isEmpty()) throw IOException("bad person")
        val base = "$PREFIX${person.id}"
        drop(); saving.incrementAndGet()
        try {
            store.delete(base + TEMPLATES)      // an older version of this person is invisible from here until the new templates are written
            if (person.negatives.isNotEmpty()) { if (person.negatives.size > MAX_NEGATIVES || person.negatives.any { it.size != person.negatives[0].size }) throw IOException("bad negatives"); store.put(base + NEGATIVES, encode(person.negatives)) } else store.delete(base + NEGATIVES)
            store.put(base + META, JSONObject().put("name", person.name).apply { person.relation?.takeIf { it.isNotBlank() }?.let { put("relation", it) } }.toString().toByteArray(Charsets.UTF_8))
            val thumb = person.thumbnail
            if (thumb != null) store.put(base + THUMB, thumb) else store.delete(base + THUMB)
            store.put(base + TEMPLATES, encode(person.templates))
        } catch (e: Exception) {
            runCatching { removeEntries(person.id) }
            throw if (e is IOException || e is kotlinx.coroutines.CancellationException) e else IOException("not stored", e)
        } finally { saving.decrementAndGet(); drop() }
    }

    /** Changes only the relation, by rewriting `meta` alone: the templates and the thumbnail are never touched, so the person never disappears while it is edited. If the person was removed while this ran (their templates are definitely gone), the meta just written is deleted again: no name or relation stays behind. */
    override suspend fun setRelation(personId: String, relation: String?): Boolean = mutate.withLock { setRelationLocked(personId, relation) }

    private suspend fun setRelationLocked(personId: String, relation: String?): Boolean {
        if (!ID.matches(personId)) return false
        val name = "$PREFIX$personId$META"
        val meta = (store.getChecked(name) as? StoreRead.Data)?.let { runCatching { JSONObject(String(it.bytes, Charsets.UTF_8)) }.getOrNull() } ?: return false
        if (relation.isNullOrBlank()) meta.remove("relation") else meta.put("relation", relation)
        drop(); saving.incrementAndGet()
        try {
            store.put(name, meta.toString().toByteArray(Charsets.UTF_8))
            val gone = store.getChecked("$PREFIX$personId$TEMPLATES").let { it === StoreRead.Absent || it === StoreRead.Corrupt }
            if (gone && saving.get() == 1) { runCatching { removeEntries(personId) }; return false }     // another save in progress writes its templates last: leave it alone
        } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (e: Exception) { return false } finally { saving.decrementAndGet(); drop() }
        return true
    }

    /** Changes only the templates, by rewriting that one entry (an atomic replace): the meta and the thumbnail are never touched, the person never disappears, and a failed write leaves the old templates. */
    override suspend fun setTemplates(personId: String, templates: List<FloatArray>): Boolean = mutate.withLock { setTemplatesLocked(personId, templates) }

    private suspend fun setTemplatesLocked(personId: String, templates: List<FloatArray>): Boolean {
        if (!ID.matches(personId) || templates.isEmpty() || templates.size > MAX_TEMPLATES || templates.any { it.size != templates[0].size }) return false
        if (store.getChecked("$PREFIX$personId$META") !is StoreRead.Data) return false
        drop(); saving.incrementAndGet()
        try {
            store.put("$PREFIX$personId$TEMPLATES", encode(templates))
            when (store.getChecked("$PREFIX$personId$META")) {
                is StoreRead.Data -> {}
                // a remove or Delete all ran between the check and the write: no orphaned template may stay. Only a DEFINITE absence deletes anything
                StoreRead.Absent, StoreRead.Corrupt -> { orphanGone("$PREFIX$personId$TEMPLATES"); return false }
                StoreRead.Unreadable -> {}     // inconclusive (the Keystore, the disk): the new templates are stored and stay; the next roster read verifies the person
            }
        } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (e: Exception) { return false } finally { saving.decrementAndGet(); drop() }
        return true
    }

    /** The negatives as stored: Unreadable (a read that may pass) is null and must stop the caller; Absent is none; a DEFINITELY corrupt or malformed entry is none too (and [corrupt] says so, so the caller's write replaces it). */
    private class Negs(val list: List<FloatArray>, val corrupt: Boolean)
    private suspend fun readNegatives(personId: String): Negs? = when (val r = store.getChecked("$PREFIX$personId$NEGATIVES")) {
        is StoreRead.Data -> decode(r.bytes, MAX_NEGATIVES)?.let { Negs(it, false) } ?: Negs(emptyList(), true)
        StoreRead.Absent -> Negs(emptyList(), false)
        StoreRead.Corrupt -> Negs(emptyList(), true)
        StoreRead.Unreadable -> null
    }

    /**
     * Adds one reference face (v1.26): the reads and the writes happen under the vault lock, so a concurrent change is never lost. The person's "Not them" faces that are this same face go first (one write; a crash between the two leaves the face
     * unvetoed and not yet a template, and the repeat finishes), then the template. True without a write when nothing needs changing; false when full, unreadable (never written over what cannot be read), [guard] says no, or the store fails.
     */
    override suspend fun addTemplate(personId: String, embedding: FloatArray, guard: suspend () -> Boolean): Boolean = mutate.withLock {
        if (!ID.matches(personId) || embedding.isEmpty() || embedding.size > MAX_DIM || !embedding.all { it.isFinite() }) return@withLock false
        if (store.getChecked("$PREFIX$personId$META") !is StoreRead.Data) return@withLock false
        val current = (store.getChecked("$PREFIX$personId$TEMPLATES") as? StoreRead.Data)?.let { decode(it.bytes, MAX_TEMPLATES) } ?: return@withLock false
        val negs = readNegatives(personId) ?: return@withLock false
        val kept = negs.list.filter { !com.rokid.context.ai.detect.FaceMatcher.sameFace(it, embedding) }; val has = current.any { it.contentEquals(embedding) }
        val negChanged = negs.corrupt || kept.size != negs.list.size
        if (has && !negChanged) return@withLock true
        if (!has && (current.size >= MAX_TEMPLATES || current[0].size != embedding.size)) return@withLock false
        if (!guard()) return@withLock false
        if (negChanged && !writeNegativesLocked(personId, kept)) return@withLock false
        has || setTemplatesLocked(personId, current + embedding)
    }

    /** Saves a person made from a face: [guard] is asked inside the lock right before the first write (Delete all or naming off since the photo was read refuses it). */
    override suspend fun create(person: EnrolledPerson, guard: suspend () -> Boolean): Boolean = mutate.withLock {
        if (!guard()) return@withLock false
        try { saveLocked(person); true } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (e: IOException) { false }
    }

    /** Adds one "not this person" face (v1.26): the read of the current entry and the one atomic write happen under the vault lock, so two corrections never lose one another. An entry that cannot be READ right now is never overwritten; a definitely corrupt one is replaced. */
    override suspend fun addNegative(personId: String, embedding: FloatArray, guard: suspend () -> Boolean): Boolean = mutate.withLock {
        if (!ID.matches(personId) || embedding.isEmpty() || embedding.size > MAX_DIM || !embedding.all { it.isFinite() }) return@withLock false
        if (store.getChecked("$PREFIX$personId$META") !is StoreRead.Data) return@withLock false
        val current = (readNegatives(personId) ?: return@withLock false).list
        if (current.isNotEmpty() && current[0].size != embedding.size) return@withLock false
        if (!guard()) return@withLock false
        writeNegativesLocked(personId, (current.filter { !it.contentEquals(embedding) } + embedding).takeLast(MAX_NEGATIVES))
    }

    /** Replaces the person's negatives; an empty list deletes the entry ("Reset corrections"): only after a definite read of it (present, corrupt or absent), never while it is merely unreadable. */
    override suspend fun setNegatives(personId: String, negatives: List<FloatArray>): Boolean = mutate.withLock {
        if (!ID.matches(personId) || negatives.size > MAX_NEGATIVES || negatives.any { it.isEmpty() || it.size > MAX_DIM || it.size != negatives[0].size || !it.all { x -> x.isFinite() } }) return@withLock false
        if (store.getChecked("$PREFIX$personId$META") !is StoreRead.Data) return@withLock false
        if (negatives.isEmpty()) { val n = readNegatives(personId) ?: return@withLock false; if (n.list.isEmpty() && !n.corrupt) return@withLock true }
        writeNegativesLocked(personId, negatives)
    }

    /** Deletes an entry the person's removal raced past. A failed delete is not hidden: the entry stays listed without a meta, and the next clean roster read sweeps it (that listing is the retry). */
    private suspend fun orphanGone(name: String) { try { store.delete(name) } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (_: Exception) { drop() } }

    private suspend fun writeNegativesLocked(personId: String, negatives: List<FloatArray>): Boolean {
        val name = "$PREFIX$personId$NEGATIVES"
        drop(); saving.incrementAndGet()
        try {
            if (negatives.isEmpty()) store.delete(name) else store.put(name, encode(negatives))
            when (store.getChecked("$PREFIX$personId$META")) {
                is StoreRead.Data -> {}
                // a remove or Delete all ran between the check and the write: no orphaned negatives may stay. Only a DEFINITE absence deletes anything
                StoreRead.Absent, StoreRead.Corrupt -> { orphanGone(name); return false }
                StoreRead.Unreadable -> {}
            }
        } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (e: Exception) { return false } finally { saving.decrementAndGet(); drop() }
        return true
    }

    override suspend fun remove(personId: String) = mutate.withLock { drop(); try { if (ID.matches(personId)) removeEntries(personId) } finally { drop() } }

    /**
     * Removes every `faces/` entry, meta first (a person is gone from the roster before any template goes). The CHECKED listing is used: an entry whose header cannot be read is not in a plain names() listing, so a transient header failure must
     * not look like "nothing there". Done only when the listing had no failure and a second listing shows nothing left; otherwise this throws and the caller keeps its wipe owed.
     */
    override suspend fun wipe() = mutate.withLock {
        drop()
        try {
            val listed = store.listChecked(PREFIX)
            deleteAll(listed.names.sortedBy { if (it.endsWith(META)) 0 else 1 })
            val after = store.listChecked(PREFIX)
            if (listed.transientFailures > 0 || after.transientFailures > 0 || after.names.isNotEmpty()) throw IOException("faces not all removed")
        } finally { drop() }
    }

    /** The meta goes FIRST (the roster lists by meta, and [setTemplates] re-checks it after its write), then the templates and the thumbnail. */
    private suspend fun removeEntries(id: String) = deleteAll(listOf(META, TEMPLATES, THUMB, NEGATIVES).map { "$PREFIX$id$it" })

    /** Deletes every name, each on its own (one that cannot be deleted stops nothing), then throws the first failure: the caller knows something is still on disk. */
    private suspend fun deleteAll(names: List<String>) {
        var failure: Exception? = null
        for (n in names) try { store.delete(n) } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (e: Exception) { if (failure == null) failure = e }
        failure?.let { throw it }
    }

    private fun encode(templates: List<FloatArray>): ByteArray = ByteArrayOutputStream().also { o ->
        DataOutputStream(o).apply { writeInt(templates.size); writeInt(templates[0].size); templates.forEach { t -> require(t.size == templates[0].size); t.forEach { writeFloat(it) } } }
    }.toByteArray()

    private fun decode(b: ByteArray, max: Int): List<FloatArray>? = runCatching {
        DataInputStream(ByteArrayInputStream(b)).use { i ->
            val n = i.readInt(); val dim = i.readInt()
            if (n !in 1..max || dim !in 1..MAX_DIM || b.size != 8 + 4 * n * dim) return null
            List(n) { FloatArray(dim) { i.readFloat() } }.takeIf { l -> l.all { t -> t.all { it.isFinite() } } }
        }
    }.getOrNull()

    private companion object {
        const val HEADER_BLOCK_MS = 30 * 60_000L; const val HEADER_BLOCK_CHECKS = 3
        const val PREFIX = "faces/"; const val META = "/meta"; const val TEMPLATES = "/templates"; const val THUMB = "/thumb"; const val NEGATIVES = "/negatives"
        const val MAX_TEMPLATES = com.rokid.context.ai.detect.FaceEnrolment.MAX_TEMPLATES; const val MAX_NEGATIVES = com.rokid.context.ai.detect.FaceEnrolment.MAX_NEGATIVES; const val MAX_DIM = 512; const val CACHE_MS = 5 * 60_000L; const val UNREADABLE_MS = 30_000L
        /** Ids are made by the app (a UUID); anything else is refused so an id can never carry a path. */
        val ID = Regex("[A-Za-z0-9-]{1,64}")
    }
}
