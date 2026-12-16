package com.rokid.context.work.frames.detect

import android.content.Context
import com.rokid.context.ai.detect.DetectionTags
import com.rokid.context.ai.detect.EnrolledPerson
import com.rokid.context.ai.detect.FaceVault
import com.rokid.context.ai.detect.InMemoryFaceVault
import com.rokid.context.memory.MemoryGraph
import com.rokid.context.work.mydetails.RosterRead
import com.rokid.context.work.mydetails.roster
import com.rokid.context.orchestration.forget.ForgetActions
import com.rokid.context.orchestration.forget.OnDeviceModels
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * "Recognise people by name" (v1.4.1): the one opt-in for faces. OFF by default and OFF when the prefs cannot be read; effective only while the master switch "Use on-device models" is also on. Its own prefs file, excluded from
 * backup and transfer (a restore never turns biometric matching on). Turning it OFF stops naming at once and keeps the enrolled people until the owner removes them.
 */
object FaceNames {
    const val PREFS = "face_names"
    private const val KEY = "enabled"

    /** The switch as the owner set it (the Settings screen shows this). */
    fun switchOn(context: Context): Boolean = runCatching { context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY, false) }.getOrDefault(false)
    fun setSwitch(context: Context, on: Boolean) {
        val app = context.applicationContext
        app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(KEY, on).apply()
        // v1.20 policy: the face index exists only while naming is in force, so turning the switch off wipes it (the detection worker repeats the check if this is interrupted)
        if (!on) kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.IO).launch { runCatching { FaceIndexes.wipeIfNotNaming(app) } }
    }

    /** Whether names may be matched right now: the switch and the master switch. */
    fun enabled(context: Context): Boolean = switchOn(context) && OnDeviceModels.enabled(context)

    /** Changes when someone is enrolled or removed (ids and template counts, no names): part of the detection scan signature, so earlier photos are scanned again for the new set. */
    fun signature(people: List<EnrolledPerson>): String = if (people.isEmpty()) "n0" else "n" + people.map { it.id + ":" + it.templates.size }.sorted().hashCode() + "b$BOX_VERSION"

    /** The `person:<slug>` token the tags of [name] carry. */
    fun token(name: String): String = DetectionTags.token("person", name)

    /** Ids of people whose removal is running: the detection worker writes no note for them (checked inside the write transaction) and treats them as gone. */
    /** Per person, how many removals or reference changes are running (a count, not a flag: a retry of a sweep that ends must not unmark a change that is still running). */
    private val removing = java.util.concurrent.ConcurrentHashMap<String, Int>()
    private fun mark(id: String) { removing.merge(id, 1, Int::plus) }
    private fun unmark(id: String) { removing.compute(id) { _, n -> if (n == null || n <= 1) null else n - 1 } }
    fun isRemoving(personId: String): Boolean = removing.containsKey(personId)

    /** Per person, how many times their templates changed in this process: a match made with an earlier epoch is stale (see [DetectionRunner]). In memory only: a restart ends every run that could hold an old match. */
    private val epochs = java.util.concurrent.ConcurrentHashMap<String, Long>()
    fun epoch(personId: String): Long = epochs[personId] ?: 0L
    internal fun epochSnapshot(): Map<String, Long> = HashMap(epochs)
    private fun bumpEpoch(personId: String) { epochs.merge(personId, 1L, Long::plus) }

    /** Held by every named-note write (its gate and its commit) and awaited by a removal after the mark: a write that passed its gate before the mark has committed before the sweep starts. */
    private val nameWrites = kotlinx.coroutines.sync.Mutex()
    suspend fun <T> nameWrite(block: suspend () -> T): T = nameWrites.withLock { block() }

    /**
     * Removing a person: they are first marked as being removed (no new note can commit for them), then every note that names them is deleted through the Forget service, and ONLY when none is left is the vault entry removed. The
     * count tag ("2 people in the photo") names nobody and stays. Not cancellable. When the notes cannot all be deleted, or the process dies before the vault entry goes, the person is still listed and the owner can retry.
     */
    suspend fun removePerson(context: Context, vault: FaceVault, person: EnrolledPerson): Boolean = withContext(NonCancellable) {
        mark(person.id)
        try {
            nameWrites.withLock { }   // an in-flight write finishes (its gate ran before the mark); later ones are refused by the gate
            if (!sweep(context, token(person.name))) return@withContext false
            vault.remove(person.id)
            setPending(context, person.id, false)
            runCatching { FaceIndexes.wipeIfNotNaming(context) }     // the last person is gone (a definitely empty roster): naming is out of force, so no fingerprints stay
            true
        } finally { unmark(person.id) }
    }

    /** How a reference change ended: [DONE]; [FAILED] (nothing changed: the old templates and notes are as they were, retry); [UPDATED_PARTLY] (the new templates are stored but some old notes could not be deleted). */
    enum class ReferenceOutcome { DONE, FAILED, UPDATED_PARTLY }

    /**
     * More reference photos for [person] (v1.21): [templates] are the person's templates AFTER the change (the old ones first, at most the vault's cap). The person is marked as being changed (no note can commit for them, until the
     * very end), the new templates are stored FIRST (a failure changes nothing: [ReferenceOutcome.FAILED]), and then their named notes are deleted through the plain Forget path (no tombstone for a fact, so the same note ids can be written
     * again). The detection tag writer is write-once, so without the sweep the notes made with the old reference (false ones included) would never be looked at again; the stored template count has already changed the names signature,
     * so the names pass restarts and names them again from the face index, even when the sweep stopped part way ([ReferenceOutcome.UPDATED_PARTLY]: notes it did not reach stay, and are still valid because the new set contains the old).
     * Notes of other people are untouched. Not cancellable.
     */
    suspend fun changeReference(context: Context, vault: FaceVault, person: EnrolledPerson, templates: List<FloatArray>): ReferenceOutcome = withContext(NonCancellable) {
        mark(person.id)
        try {
            nameWrites.withLock { }
            val owed = person.id in sweepPending(context)
            setPending(context, person.id, true)      // BEFORE the store: a process death between the two keeps the owed sweep
            if (!vault.setTemplates(person.id, templates)) { if (!owed) setPending(context, person.id, false); return@withContext ReferenceOutcome.FAILED }     // nothing was stored: no marker of this change
            bumpEpoch(person.id)     // right after the store: a match made with the old templates can no longer be written
            kickNames(context)
            if (sweep(context, token(person.name))) { setPending(context, person.id, false); ReferenceOutcome.DONE } else { setPending(context, person.id, true); ReferenceOutcome.UPDATED_PARTLY }     // a concurrent retry may have cleared it while the store ran: the owed sweep is recorded again
        } finally { unmark(person.id) }
    }

    /** Starts a detection run now (the names pass follows the main scan), so a change of people or references is matched in about a minute instead of at the next periodic run. Never throws. */
    fun kickNames(context: Context) { runCatching { kicker(context.applicationContext) } }
    /** The enqueue behind [kickNames] (a test seam: a test that is not about scheduling must not wake the real worker). */
    @Volatile internal var kicker: (Context) -> Unit = { DetectionWorker.enqueueChain(it) }

    private const val PENDING = "sweep_pending"
    private val pendingLock = Any()
    /** Opaque ids of people whose old notes still wait for a sweep after a reference change (no names; in the backup-excluded prefs of the switch). */
    fun sweepPending(context: Context): Set<String> = runCatching { context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getStringSet(PENDING, emptySet()).orEmpty().toSet() }.getOrDefault(emptySet())
    private fun setPending(context: Context, id: String, on: Boolean) = synchronized(pendingLock) {
        val now = sweepPending(context); val next = if (on) now + id else now - id
        if (next != now) runCatching { context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putStringSet(PENDING, next).commit() }
    }

    /** How a sweep-only retry ended: [CLEARED] (none owed any more), [PARTLY] (some notes could not be deleted: retry), [NOT_CHECKED] (the roster could not be read right now: nothing was concluded, the marker stays). */
    enum class ClearOutcome { CLEARED, PARTLY, NOT_CHECKED }

    /**
     * The sweep-only retry of a reference change that ended [ReferenceOutcome.UPDATED_PARTLY] (the card's "Clear old notes", and the names pass before it starts): deletes the person's remaining notes under the same mark, restarts the
     * names pass from the first photo (the notes it may have made meanwhile are swept too, so it must visit every photo again) and clears the marker. The marker is dropped for a person who is DEFINITELY gone (an empty or readable
     * roster without them); an unreadable roster concludes nothing and keeps it.
     */
    suspend fun clearOldNotes(context: Context, vault: FaceVault, personId: String, stop: () -> Boolean = { false }): ClearOutcome = withContext(NonCancellable) {
        val person = when (val r = vault.roster()) {
            RosterRead.Unreadable -> return@withContext ClearOutcome.NOT_CHECKED
            RosterRead.Empty -> null
            is RosterRead.Roster -> if (personId in r.unknown) return@withContext ClearOutcome.NOT_CHECKED else r.people.firstOrNull { it.id == personId }     // an enrolment that is there but unreadable right now is not 'gone'
        } ?: return@withContext ClearOutcome.CLEARED.also { setPending(context, personId, false) }
        mark(personId)
        try {
            nameWrites.withLock { }
            if (!sweep(context, token(person.name), stop)) return@withContext ClearOutcome.PARTLY
            runCatching { context.applicationContext.getSharedPreferences(DetectionWorker.PROGRESS_PREFS, Context.MODE_PRIVATE).edit().remove(DetectionWorker.NAMES_SIGNATURE).commit() }
            setPending(context, personId, false); ClearOutcome.CLEARED
        } finally { unmark(personId) }
    }

    /** Runs [clearOldNotes] for every person who still owes a sweep (the worker, before the names pass). */
    suspend fun retryPendingSweeps(context: Context, vault: FaceVault, stop: () -> Boolean = { false }) { for (id in sweepPending(context)) { kotlinx.coroutines.currentCoroutineContext().ensureActive(); if (stop()) return; clearOldNotes(context, vault, id, stop) } }

    /**
     * The newest [limit] photos on which [person] was identified, one per photo with the face box stored on the note (null for a note from before boxes): the PERSON notes carrying `person:<slug>`, newest first.
     * The slug stays inside this call: nothing name-derived leaves it (the list is opened by the person's opaque id and reads this at open time). A person removed (their notes deleted) has none.
     */
    suspend fun photoRefs(dao: com.rokid.context.memory.db.MemoryDao, person: EnrolledPerson, limit: Int = MAX_PHOTOS): List<PersonPhotoRef> {
        val token = token(person.name)
        val seen = LinkedHashMap<String, PersonPhotoRef>(); var at = Long.MAX_VALUE; var id = "\uFFFF"
        while (seen.size < limit) {
            val page = dao.tagged(DetectionTags.PERSON, token, at, id, PAGE)
            if (page.isEmpty()) break
            page.forEach { m -> m.frameId?.let { f -> if (f !in seen) seen[f] = PersonPhotoRef(f, com.rokid.context.ai.detect.NormBox.parse(m.tags)) } }
            at = page.last().createdAt; id = page.last().id
            if (page.size < PAGE) break
        }
        return seen.values.take(limit)
    }

    /** [photoRefs] for the person with this opaque [personId], looked up in the vault now (none when they were removed). */
    suspend fun photosOfId(context: Context, personId: String): List<PersonPhotoRef> {
        val person = runCatching { FaceVaults.get().people().firstOrNull { it.id == personId } }.getOrNull() ?: return emptyList()
        return photoRefs(MemoryGraph.get(context).db.memoryDao(), person)
    }

    /** Deletes every PERSON memory carrying [token] (live ones: forgotten rows are already gone). True when none is left. */
    suspend fun sweep(context: Context, token: String, stop: () -> Boolean = { false }, page: Int = PAGE): Boolean {
        val dao = MemoryGraph.get(context).db.memoryDao()
        repeat(MAX_ROUNDS) { round ->
            if (round > 0 && stop()) return false     // an explicit step budget between Forget rounds (a Forget itself cannot be interrupted): the caller keeps its marker
            val ids = dao.tagged(DetectionTags.PERSON, token, Long.MAX_VALUE, "￿", page).map { it.id }
            if (ids.isEmpty()) return true
            if (!ForgetActions.forgetFactsOutcome(context, ids).committed) return false
        }
        return dao.tagged(DetectionTags.PERSON, token, Long.MAX_VALUE, "￿", 1).isEmpty()
    }

    /** The version of what a name tag holds (1 = with the face box): a change restarts the scan so older tags are written again. */
    private const val BOX_VERSION = 1
    /** The newest photos a person's list holds (a route carries its ids). */
    const val MAX_PHOTOS = 300
    private const val PAGE = 200
    private const val MAX_ROUNDS = 50
}

/**
 * The process-wide [FaceVault]. The app installs the encrypted one with [installLazy] (the Keystore is first touched on first use, never on the main thread at start). If it cannot be made, people live in memory only (lost on a
 * restart) and a generic line is logged. [SecureFaceVault] keeps no cache, so there is no stale instance to wipe.
 */
object FaceVaults {
    @Volatile private var vault: FaceVault? = null
    @Volatile private var factory: (() -> FaceVault)? = null
    fun get(): FaceVault = vault ?: synchronized(this) {
        vault ?: (runCatching { factory?.invoke() }.onFailure { com.rokid.context.core.log.PcLog.w("FaceVaults", "encrypted store unavailable: people kept in memory only") }.getOrNull() ?: InMemoryFaceVault()).also { vault = it }
    }
    fun install(v: FaceVault) { vault = v }
    fun installLazy(make: () -> FaceVault) { synchronized(this) { factory = make; vault = null } }
    internal fun resetForTests() { synchronized(this) { vault = null; factory = null } }
}

/** One photo of a person's list: the photo and the face box stored with the note (null for an older note). */
class PersonPhotoRef(val frameId: String, val box: com.rokid.context.ai.detect.NormBox?)

/**
 * What a person's photo list is opened with: `p~<personId>`, the person's OPAQUE random id (never derived from the name, so nothing personal sits in a navigation argument or in saved instance state). The list reads the
 * person's photos from the vault and the notes when it opens. An id without the prefix is a plain photo id (the list's selection and preview pass those back).
 */
object PersonPhotoIds {
    private const val PREFIX = "p~"
    fun of(personId: String) = PREFIX + personId
    /** The person id of an id made by [of], or null for a plain photo id. */
    fun personId(id: String): String? = id.takeIf { it.startsWith(PREFIX) && it.length > PREFIX.length }?.substring(PREFIX.length)
}
