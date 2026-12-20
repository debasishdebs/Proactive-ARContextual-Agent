package com.rokid.context.work.frames.detect

import android.content.Context
import com.rokid.context.ai.detect.DetectionTags
import com.rokid.context.ai.detect.EnrolledPerson
import com.rokid.context.ai.detect.FaceBox
import com.rokid.context.ai.detect.FaceDetection
import com.rokid.context.ai.detect.FaceMatcher
import com.rokid.context.ai.detect.FaceVault
import com.rokid.context.ai.detect.InMemoryFaceVault
import com.rokid.context.ai.detect.NormBox
import com.rokid.context.memory.MemoryGraph
import com.rokid.context.work.mydetails.RosterRead
import com.rokid.context.work.mydetails.roster
import com.rokid.context.work.mydetails.rosterFresh
import com.rokid.context.orchestration.MemoryWipe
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

    /**
     * Changes when someone is enrolled or removed, their templates change, or a correction ("Not them", "Who is this?", "Reset corrections") is made (ids, template counts and the person's [correctionVersions], no names): part of the detection scan signature, so
     * earlier photos are scanned again for the new set. The version, not a count of "Not them" faces, because a full set keeps its count. A person who never had a correction hashes as before this existed, so an update restarts nothing.
     */
    fun signature(people: List<EnrolledPerson>, versions: Map<String, Long> = emptyMap()): String = if (people.isEmpty()) "n0" else "n" + people.map { it.id + ":" + it.templates.size + (versions[it.id]?.takeIf { v -> v > 0 }?.let { v -> "-v$v" } ?: "") }.sorted().hashCode() + "b$BOX_VERSION"

    /** Per person, how many corrections were stored (opaque id to count; backup-excluded prefs of the switch). */
    fun correctionVersions(context: Context): Map<String, Long> = runCatching { context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).all.mapNotNull { (k, v) -> if (k.startsWith(CV) && v is Long) k.removePrefix(CV) to v else null }.toMap() }.getOrDefault(emptyMap())
    /** One more correction stored for [id]; false when it could not be committed. */
    private fun bumpCorrection(context: Context, id: String): Boolean = synchronized(pendingLock) {
        val p = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        runCatching { p.edit().putLong(CV + id, p.getLong(CV + id, 0L) + 1).commit() }.getOrDefault(false)
    }
    private const val CV = "cv_"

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
            runCatching { context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().remove(CV + person.id).commit() }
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
    suspend fun changeReference(context: Context, vault: FaceVault, person: EnrolledPerson, templates: List<FloatArray>): ReferenceOutcome = reMatch(context, person) { vault.setTemplates(person.id, templates) }

    /**
     * The one change-then-re-match sequence (reference photos, "Not them", "Reset corrections"): [store] runs FIRST while the person is marked as being changed and the sweep is owed, and false from it changes nothing; then the
     * person's epoch is bumped (a match made earlier can no longer be written), the names pass is kicked, and their named notes are swept so the restarted pass writes the true ones again. Not cancellable.
     */
    private suspend fun reMatch(context: Context, person: EnrolledPerson, store: suspend () -> Boolean): ReferenceOutcome = withContext(NonCancellable) {
        mark(person.id)
        try {
            nameWrites.withLock { }
            val owed = person.id in sweepPending(context)
            if (!setPending(context, person.id, true)) return@withContext ReferenceOutcome.FAILED      // BEFORE the store, and durable: a process death between the two keeps the owed sweep. Not recorded: nothing is changed
            if (!store()) { if (!owed) setPending(context, person.id, false); return@withContext ReferenceOutcome.FAILED }     // nothing was stored: no marker of this change
            bumpEpoch(person.id)     // right after the store: a match made with the old templates can no longer be written
            val versioned = bumpCorrection(context, person.id)     // the names signature changes (also when the set of "Not them" faces was already full)
            kickNames(context)
            val swept = sweepPerson(context, person.id)
            // the stored count may not have changed, so the names pass is restarted by hand too; a commit that failed keeps the marker (the retry restarts it)
            val restarted = swept && runCatching { context.applicationContext.getSharedPreferences(DetectionWorker.PROGRESS_PREFS, Context.MODE_PRIVATE).edit().remove(DetectionWorker.NAMES_SIGNATURE).commit() }.getOrDefault(false)
            if (swept && versioned && restarted && setPending(context, person.id, false)) ReferenceOutcome.DONE else { setPending(context, person.id, true); ReferenceOutcome.UPDATED_PARTLY }     // a concurrent retry may have cleared it while the store ran: the owed sweep is recorded again
        } finally { unmark(person.id) }
    }

    /** How "Not them" ended: [DONE]; [UPDATED_PARTLY] (the correction is stored, some old notes could not be deleted: "Clear old notes" retries); [FAILED] (nothing changed, or naming cannot be checked right now: retry later); [NOT_FOUND] (the person, the note or the photo's fingerprints are not there: nothing was guessed, nothing changed). */
    enum class NotThemOutcome { DONE, UPDATED_PARTLY, FAILED, NOT_FOUND }

    /** [readOrNull] for reads whose failure means "could not read": a cancellation is NEVER such a failure. */
    private suspend inline fun <T> readOrNull(block: () -> T): T? = try { block() } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (_: Exception) { null }

    /**
     * What must still hold inside the vault's lock, right before a write that came from a photo's fingerprint: Delete all has not run since [generation] was taken (before the fingerprint was read) and is not running, naming is in force (the
     * switches, the recogniser file) and the index does not owe a wipe. Else nothing is written.
     */
    private fun writeGuard(context: Context, index: FaceIndex?, generation: Long): suspend () -> Boolean = {
        MemoryWipe.generation.get() == generation && !MemoryWipe.inProgress() && enabled(context) && FaceIndexes.modelsReady(context) &&
            (try { !(index ?: FaceIndexes.get(context)).wipeOwedChecked() } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (_: Exception) { false })
    }

    /** The live name notes of [personId] on [frameId], found by the person's OPAQUE id (never by the name slug, which two people can share); null when they could not be read. */
    private suspend fun noteRows(context: Context, personId: String, frameId: String): List<com.rokid.context.memory.db.MemoryEntity>? {
        val prefix = "rokid_tag_${DetectionTagWriter.faceNameSource(personId)}_${frameId}_"
        return readOrNull { MemoryGraph.get(context).db.memoryDao().forFrames(listOf(frameId), 500).filter { it.id.startsWith(prefix) && it.type == DetectionTags.PERSON } }
    }

    /**
     * "Not them" (v1.26): the owner says the note that names [personId] in photo [frameId] is wrong. The fingerprint of the face that made the note is taken from the face index (the ONE face whose box is the note's box; a note without a box: the
     * face most like the person), stored as one of the person's negatives FIRST (a failure deletes nothing), and then the person's notes are swept and the names pass restarts over the whole library with the matcher that now knows this face is
     * not them. Without the index (naming off, a wipe owed, the photo not indexed), the note, or an unambiguous face nothing is guessed: [NotThemOutcome.NOT_FOUND]. An unreadable roster is [NotThemOutcome.FAILED]. Nothing here is logged.
     */
    suspend fun notThem(context: Context, vault: FaceVault, personId: String, frameId: String, index: FaceIndex? = null): NotThemOutcome = withContext(NonCancellable) {
        val generation = MemoryWipe.generation.get()     // BEFORE the photo's fingerprints are read
        if (!enabled(context)) return@withContext NotThemOutcome.NOT_FOUND
        val person = when (val r = vault.roster()) {
            RosterRead.Unreadable -> return@withContext NotThemOutcome.FAILED
            RosterRead.Empty -> return@withContext NotThemOutcome.NOT_FOUND
            is RosterRead.Roster -> if (personId in r.unknown) return@withContext NotThemOutcome.FAILED else r.people.firstOrNull { it.id == personId } ?: return@withContext NotThemOutcome.NOT_FOUND
        }
        val photo = readOrNull { (index ?: FaceIndexes.get(context)).get(frameId) } ?: return@withContext NotThemOutcome.NOT_FOUND
        val notes = noteRows(context, personId, frameId) ?: return@withContext NotThemOutcome.FAILED
        if (notes.isEmpty()) return@withContext NotThemOutcome.NOT_FOUND
        val noteBox = notes.firstNotNullOfOrNull { NormBox.parse(it.tags) }
        val face = (if (noteBox != null) uniqueFace(photo, noteBox) else faceMostLike(photo, FaceMatcher.reference(person))) ?: return@withContext NotThemOutcome.NOT_FOUND     // a note WITH a box and no single face there: never the nearest other face
        val guard = writeGuard(context, index, generation)
        when (reMatch(context, person) { guard() && vault.addNegative(personId, face.embedding, guard) }) {
            ReferenceOutcome.DONE -> NotThemOutcome.DONE
            ReferenceOutcome.UPDATED_PARTLY -> NotThemOutcome.UPDATED_PARTLY
            ReferenceOutcome.FAILED -> NotThemOutcome.FAILED
        }
    }

    /** Who a face is given to ("Who is this?", v1.26): an enrolled person, or a new one made from this very face ([thumbnailJpeg]: a small crop the viewer made from the photo it shows, kept only in the encrypted vault). */
    sealed class NameTarget {
        class Existing(val personId: String) : NameTarget()
        class New(val name: String, val thumbnailJpeg: ByteArray? = null) : NameTarget()
    }

    /** How naming a face ended: [DONE]; [UPDATED_PARTLY] (stored, but some old notes could not be deleted, or the result could not be checked: "Clear old notes" or a retry finishes it); [FAILED] (nothing changed, or the store cannot be read right now: retry); [NOT_FOUND] (the person, the photo's fingerprints or the face are not there, or naming is off: nothing was guessed); [INVALID_NAME]; [FULL] (the person already keeps the most reference faces); [NOT_NAMED] (stored, but the matcher still would not name this face as them, for example another person looks more like it). */
    enum class NameFaceOutcome { DONE, UPDATED_PARTLY, FAILED, NOT_FOUND, INVALID_NAME, FULL, NOT_NAMED }

    /** One naming at a time (a rare owner action): a double tap queues behind the first and then finds the person and the face already there, so it never makes two people. */
    private val naming = kotlinx.coroutines.sync.Mutex()

    /**
     * "Who is this?" (v1.26): gives the face of photo [frameId] whose box is [faceKey] (the box the viewer drew; the ONE index face with that box: the fingerprint comes from the face index, never from the caller) to [target]. An existing person
     * gets the face as one more reference template (at most [com.rokid.context.ai.detect.FaceEnrolment.MAX_TEMPLATES]) and loses a "Not them" face that is this same face, in the order and with the machinery of [changeReference] (store first, mark,
     * epoch, sweep, restart). A new name is trimmed and checked like an enrolment's; one that equals an enrolled person's name (ignoring case) is that person; otherwise a person with this one face as their template is saved. Every write is fenced
     * (Delete all or naming off since the fingerprint was read refuses it). The result is checked with the matcher: [NameFaceOutcome.NOT_NAMED] when the face would still not be named as them. The same face given twice changes nothing the second time.
     * This alone does not take the face from someone who is already named for it: [changeName] does. Nothing here is logged.
     */
    suspend fun nameFace(context: Context, vault: FaceVault, frameId: String, faceKey: NormBox, target: NameTarget, index: FaceIndex? = null): NameFaceOutcome = nameFaceResolved(context, vault, frameId, faceKey, target, index, verify = true).first

    private suspend fun nameFaceResolved(context: Context, vault: FaceVault, frameId: String, faceKey: NormBox, target: NameTarget, index: FaceIndex?, verify: Boolean): Pair<NameFaceOutcome, String?> = withContext(NonCancellable) {
        val generation = MemoryWipe.generation.get()     // BEFORE the photo's fingerprints are read
        fun end(o: NameFaceOutcome, id: String? = null) = o to id
        if (!enabled(context)) return@withContext end(NameFaceOutcome.NOT_FOUND)
        val name = (target as? NameTarget.New)?.name?.trim()
        if (name != null && !com.rokid.context.ai.detect.FaceEnrolment.validName(name)) return@withContext end(NameFaceOutcome.INVALID_NAME)
        naming.withLock {
            val roster = when (val r = vault.roster()) { RosterRead.Unreadable -> return@withLock end(NameFaceOutcome.FAILED); RosterRead.Empty -> RosterRead.Roster(emptyList()); is RosterRead.Roster -> r }
            val existing = when (target) {
                is NameTarget.Existing -> if (target.personId in roster.unknown) return@withLock end(NameFaceOutcome.FAILED) else roster.people.firstOrNull { it.id == target.personId } ?: return@withLock end(NameFaceOutcome.NOT_FOUND)
                is NameTarget.New -> if (roster.unknown.isNotEmpty()) return@withLock end(NameFaceOutcome.FAILED) else roster.people.firstOrNull { it.name.trim().equals(name, ignoreCase = true) }     // a hidden person could have this name: nothing is made while one cannot be read
            }
            val photo = readOrNull { (index ?: FaceIndexes.get(context)).get(frameId) } ?: return@withLock end(NameFaceOutcome.NOT_FOUND)
            val face = uniqueFace(photo, faceKey) ?: return@withLock end(NameFaceOutcome.NOT_FOUND)
            val guard = writeGuard(context, index, generation)
            if (existing != null) {
                val has = existing.templates.any { it.contentEquals(face.embedding) }; val vetoes = existing.negatives.any { FaceMatcher.sameFace(it, face.embedding) }
                if (!has && existing.templates.size >= com.rokid.context.ai.detect.FaceEnrolment.MAX_TEMPLATES) return@withLock end(NameFaceOutcome.FULL, existing.id)
                var outcome = if (has && !vetoes) ReferenceOutcome.DONE else reMatch(context, existing) { guard() && vault.addTemplate(existing.id, face.embedding, guard) }     // the same face again: nothing to store
                if (outcome == ReferenceOutcome.FAILED) return@withLock end(NameFaceOutcome.FAILED, existing.id)
                return@withLock end(checked(vault, face, existing.id, outcome, verify), existing.id)
            }
            val thumb = (target as NameTarget.New).thumbnailJpeg?.takeIf { it.isNotEmpty() && it.size <= MAX_THUMB_BYTES }
            val person = EnrolledPerson(java.util.UUID.randomUUID().toString(), name!!, listOf(face.embedding), thumb)
            if (!vault.create(person, guard)) return@withLock end(NameFaceOutcome.FAILED)     // refused by the fence or a failed save (the vault leaves no half person)
            kickNames(context)
            end(checked(vault, face, person.id, ReferenceOutcome.DONE, verify), person.id)
        }
    }

    /** The outcome of a naming, after asking the matcher whether the face would now be named as [personId] (skipped when [verify] is false: [changeName] checks at its end). Unverifiable (the roster cannot be read) is partly. */
    private suspend fun checked(vault: FaceVault, face: IndexedFace, personId: String, outcome: ReferenceOutcome, verify: Boolean): NameFaceOutcome {
        val base = if (outcome == ReferenceOutcome.DONE) NameFaceOutcome.DONE else NameFaceOutcome.UPDATED_PARTLY
        if (!verify) return base
        return when (wouldName(vault, face, personId)) { true -> base; false -> NameFaceOutcome.NOT_NAMED; null -> NameFaceOutcome.UPDATED_PARTLY }
    }

    /** Whether the matcher, with the roster as it is now, names [face] as [personId]; null when the roster cannot be read for sure. */
    private suspend fun wouldName(vault: FaceVault, face: IndexedFace, personId: String): Boolean? {
        val people = when (val r = vault.roster()) { is RosterRead.Roster -> if (r.unknown.isNotEmpty()) return null else r.people; RosterRead.Empty -> emptyList(); RosterRead.Unreadable -> return null }
        return FaceMatcher.match(listOf(face.result()), people).any { it.person.id == personId }
    }

    /**
     * Changing a face's name (v1.26): the old person's note must be on the SAME face as [faceKey] (else [NameFaceOutcome.NOT_FOUND], nothing changed); then [nameFace] for the new [target] FIRST, then "Not them" for [fromPersonId]. The face is never left
     * without a name because the first step failed (then nothing changed, and the old note stays). When the second step cannot finish, the face is already named correctly and the result is [NameFaceOutcome.UPDATED_PARTLY]: the old note remains (or
     * its sweep is owed and "Clear old notes" finishes it), and calling this again is safe (the first step finds the face already given). At the end the matcher is asked whether the face is now named as the new person ([NameFaceOutcome.NOT_NAMED]
     * when not). Giving the face to the person who has it now changes nothing.
     */
    suspend fun changeName(context: Context, vault: FaceVault, frameId: String, faceKey: NormBox, fromPersonId: String, target: NameTarget, index: FaceIndex? = null): NameFaceOutcome = withContext(NonCancellable) {
        if ((target as? NameTarget.Existing)?.personId == fromPersonId) return@withContext NameFaceOutcome.DONE
        val photo = readOrNull { (index ?: FaceIndexes.get(context)).get(frameId) } ?: return@withContext NameFaceOutcome.NOT_FOUND
        val keyFace = uniqueFace(photo, faceKey) ?: return@withContext NameFaceOutcome.NOT_FOUND
        val oldNotes = noteRows(context, fromPersonId, frameId) ?: return@withContext NameFaceOutcome.FAILED
        // the old person's note must be on the face the owner tapped (a note without a box cannot be placed): else the correction would teach the matcher a bystander's face
        if (oldNotes.isNotEmpty() && oldNotes.none { n -> NormBox.parse(n.tags)?.let { b -> uniqueFace(photo, b)?.embedding?.contentEquals(keyFace.embedding) } == true }) return@withContext NameFaceOutcome.NOT_FOUND
        val (first, to) = nameFaceResolved(context, vault, frameId, faceKey, target, index, verify = false)
        if (first != NameFaceOutcome.DONE && first != NameFaceOutcome.UPDATED_PARTLY) return@withContext first
        var result = first
        if (to != fromPersonId && oldNotes.isNotEmpty()) when (notThem(context, vault, fromPersonId, frameId, index)) {
            NotThemOutcome.DONE -> {}
            else -> result = NameFaceOutcome.UPDATED_PARTLY
        }
        if (to == null) return@withContext result
        when (wouldName(vault, keyFace, to)) { true -> result; false -> NameFaceOutcome.NOT_NAMED; null -> NameFaceOutcome.UPDATED_PARTLY }
    }

    /** The ONE face of [photo] that has [box] (a note's token keeps four decimals: the boxes must agree within [BOX_TOLERANCE] and overlap by at least half): null when none or more than one does. A near but different face is never taken. */
    private fun uniqueFace(photo: IndexedPhoto, box: NormBox): IndexedFace? = photo.faces.filter { f ->
        NormBox.of(FaceBox(f.x, f.y, f.w, f.h, f.score, FloatArray(0)), photo.imgW, photo.imgH)?.let { boxDistance(it, box) < BOX_TOLERANCE && iou(it, box) >= 0.5f } == true
    }.singleOrNull()

    /** For a note from before boxes only: the face most like the person's [reference]. */
    private fun faceMostLike(photo: IndexedPhoto, reference: FloatArray?): IndexedFace? = reference?.let { r -> photo.faces.filter { it.embedding.size == r.size }.maxByOrNull { FaceDetection.cosine(it.embedding, r) } }

    private fun boxDistance(a: NormBox, b: NormBox) = Math.abs(a.x - b.x) + Math.abs(a.y - b.y) + Math.abs(a.w - b.w) + Math.abs(a.h - b.h)
    private fun iou(a: NormBox, b: NormBox): Float {
        val w = Math.min(a.x + a.w, b.x + b.w) - Math.max(a.x, b.x); val h = Math.min(a.y + a.h, b.y + b.h) - Math.max(a.y, b.y)
        if (w <= 0f || h <= 0f) return 0f
        val inter = w * h; return inter / (a.w * a.h + b.w * b.h - inter)
    }

    /** "Reset corrections" (v1.26): forgets every "Not them" face of [personId] and re-matches the library, like a reference change. The roster is read afresh and the entry deleted only after a definite read of it. [ReferenceOutcome.FAILED] changes nothing (also for an unreadable roster or a person who is not there). */
    suspend fun resetCorrections(context: Context, vault: FaceVault, personId: String): ReferenceOutcome {
        val person = when (val r = vault.rosterFresh()) { is RosterRead.Roster -> r.people.firstOrNull { it.id == personId }; else -> null } ?: return ReferenceOutcome.FAILED
        return reMatch(context, person) { vault.setNegatives(personId, emptyList()) }
    }

    /** Starts a detection run now (the names pass follows the main scan), so a change of people or references is matched in about a minute instead of at the next periodic run. Never throws. */
    fun kickNames(context: Context) { runCatching { kicker(context.applicationContext) } }
    /** The enqueue behind [kickNames] (a test seam: a test that is not about scheduling must not wake the real worker). */
    @Volatile internal var kicker: (Context) -> Unit = { DetectionWorker.enqueueChain(it) }

    private const val PENDING = "sweep_pending"
    private val pendingLock = Any()
    /** Opaque ids of people whose old notes still wait for a sweep after a reference change (no names; in the backup-excluded prefs of the switch). */
    fun sweepPending(context: Context): Set<String> = runCatching { context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getStringSet(PENDING, emptySet()).orEmpty().toSet() }.getOrDefault(emptySet())
    /** True when the marker is as asked (already, or committed); false when it could not be committed. */
    private fun setPending(context: Context, id: String, on: Boolean): Boolean = synchronized(pendingLock) {
        val now = sweepPending(context); val next = if (on) now + id else now - id
        if (next == now) true else runCatching { context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putStringSet(PENDING, next).commit() }.getOrDefault(false)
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
        // a change of this person that is running right now owns the marker (it may be paused before its store): a retry never clears it from under it
        if (removing.merge(personId, 1, Int::plus)!! > 1) { unmark(personId); return@withContext ClearOutcome.NOT_CHECKED }
        try {
            nameWrites.withLock { }
            if (!sweepPerson(context, personId, stop)) return@withContext ClearOutcome.PARTLY
            if (!runCatching { context.applicationContext.getSharedPreferences(DetectionWorker.PROGRESS_PREFS, Context.MODE_PRIVATE).edit().remove(DetectionWorker.NAMES_SIGNATURE).commit() }.getOrDefault(false)) return@withContext ClearOutcome.PARTLY     // the restart is not recorded: the marker stays
            if (setPending(context, personId, false)) ClearOutcome.CLEARED else ClearOutcome.PARTLY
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

    /** Deletes the name notes of ONE person, found by their opaque id (note ids `rokid_tag_facename-<personId>_...`), never by the name slug (two people can share one). True when none is left. */
    suspend fun sweepPerson(context: Context, personId: String, stop: () -> Boolean = { false }, page: Int = PAGE): Boolean {
        val dao = MemoryGraph.get(context).db.memoryDao(); val prefix = "rokid_tag_${DetectionTagWriter.faceNameSource(personId)}_"
        repeat(MAX_ROUNDS) { round ->
            if (round > 0 && stop()) return false
            val ids = dao.idsWithPrefix(prefix, page)
            if (ids.isEmpty()) return true
            if (!ForgetActions.forgetFactsOutcome(context, ids).committed) return false
        }
        return dao.idsWithPrefix(prefix, 1).isEmpty()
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
    /** The summed difference of four 0..1 box numbers that still counts as the note's face (the token keeps four decimals). */
    private const val BOX_TOLERANCE = 0.01f
    /** A face crop the viewer sends is a small JPEG; anything larger is not kept (the person is still made). */
    private const val MAX_THUMB_BYTES = 128 * 1024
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
