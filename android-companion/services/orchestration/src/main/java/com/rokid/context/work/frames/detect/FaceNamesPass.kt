package com.rokid.context.work.frames.detect

import android.content.Context
import com.rokid.context.ai.detect.DetectionRefused
import com.rokid.context.ai.detect.DetectionTags
import com.rokid.context.ai.detect.EnrolledPerson
import com.rokid.context.ai.detect.FaceMatcher
import com.rokid.context.ai.detect.FaceResult
import com.rokid.context.ai.detect.FaceThresholds
import com.rokid.context.ai.detect.NormBox
import com.rokid.context.memory.db.FrameEntity
import com.rokid.context.orchestration.MemoryWipe
import com.rokid.context.work.mydetails.roster

/**
 * The names pass (v1.20): a second scan, with its own cursor and its own signature (the enrolled people), that only names people. It visits photos that carry a face tag, nothing else (no vehicle model, no text reading). A photo
 * whose fingerprints are in the [FaceIndex] is matched without opening the photo or running any model; an older photo with a face tag but no index entry is decoded once, run through the face models only, and indexed. The
 * names are written by the same [DetectionRunner] code as before (same fences, write-once per person, box token, naming gate and removal checks).
 */
object FaceNamesPass {
    /** Marks a note written in degraded mode (no personal data): a later clean pass re-checks these, and only these, with the full roster. */
    const val DEGRADED_TOKEN = "deg:1"

    /** Whether the main pass found a face in this photo (its count tag exists): no tag, no names, and nothing is decoded to find out. */
    suspend fun hasFaceTag(dao: com.rokid.context.memory.db.MemoryDao, frameId: String): Boolean = dao.existsFor(frameId, "rokid_tag_${DetectionTagWriter.SOURCE_FACE}_${frameId}_") > 0

    /** The enrolled people the faces match, as name tags with their face box (0..1 of an image [w] x [h]). */
    fun match(faces: List<FaceResult>, w: Int, h: Int, enrolled: List<EnrolledPerson>, degraded: Boolean = false): List<NamedTag> =
        FaceMatcher.match(faces, enrolled, degraded).mapNotNull { m -> DetectionTags.personNamed(m.person.name, m.tier, m.score, NormBox.of(m.box, w, h))?.let { NamedTag(m.person.id, if (degraded) it.copy(tags = it.tags + " " + DEGRADED_TOKEN) else it) } }

    /** The roster for matching: a DEFINITE answer only. An unreadable roster is unknown, never "nobody": the run stops (BUSY) without advancing, so no photo is passed unnamed and no note is swept.
     * Some entries unreadable while the rest read fine ([RosterRead.Roster.unknown]) is the same BUSY until [degradedFor] says the set has stayed unreadable long enough (v1.29, [UnknownFaces]); then the readable people are returned and the caller matches CONFIDENT only. */
    suspend fun peopleOrRefuse(vault: com.rokid.context.ai.detect.FaceVault, degradedFor: ((Set<String>) -> Boolean)? = null): List<EnrolledPerson> = when (val r = vault.roster()) {
        is com.rokid.context.work.mydetails.RosterRead.Roster -> if (degradedFor?.invoke(r.unknown) != true && r.unknown.isNotEmpty()) throw DetectionRefused(DetectionRefused.Reason.BUSY) else r.people     // an enrolment that cannot be read right now may be in the photo: nothing is passed
        com.rokid.context.work.mydetails.RosterRead.Empty -> { degradedFor?.invoke(emptySet()); emptyList() }
        com.rokid.context.work.mydetails.RosterRead.Unreadable -> throw DetectionRefused(DetectionRefused.Reason.BUSY)
    }

    /** Whether the person may be named right now: not being changed, and listed by a readable roster. An unreadable roster throws (see [peopleOrRefuse]) instead of answering "gone". */
    suspend fun present(vault: com.rokid.context.ai.detect.FaceVault, personId: String, degradedFor: ((Set<String>) -> Boolean)? = null): Boolean = !FaceNames.isRemoving(personId) && peopleOrRefuse(vault, degradedFor).any { it.id == personId }

    /** The runner's [DetectionRunner] `analyse` seam for the names pass: [faces] runs the face models on a decoded photo (with fingerprints). */
    fun analyser(
        index: FaceIndex, people: suspend () -> List<EnrolledPerson>, decode: (path: String) -> Rgb?, faces: suspend (Rgb) -> List<FaceResult>, times: StageTimes, active: () -> Boolean = { true }, degraded: () -> Boolean = { false }, modeOk: () -> Boolean = { true },
    ): suspend (FrameEntity) -> PhotoAnalysis? = { f ->
        if (!active()) throw DetectionRefused(DetectionRefused.Reason.SWITCHED_OFF)     // naming went off: nothing is read, indexed or passed
        val generation = MemoryWipe.generation.get()     // BEFORE the photo is read
        val before = FaceNames.epochSnapshot()     // BEFORE the roster is read: a change that lands in between makes this match stale (a person never changed counts as epoch 0)
        val enrolled = people()
        val deg = degraded()     // read AFTER the roster: a partial roster is only admitted once the mode is stored (a failed read means strict)
        if (!modeOk()) throw DetectionRefused(DetectionRefused.Reason.BUSY)     // the mode changed since this run began: stop without moving the cursor, the next run starts under its own signature
        val epochs = enrolled.associate { it.id to (before[it.id] ?: 0L) }
        val stored = index.get(f.id)
        if (stored != null) named(stored.faces.map { it.result() }, stored.imgW, stored.imgH, enrolled, times, epochs, deg)
        else times.time(StageTimes.Stage.DECODE) { decode(f.path) }?.let { rgb ->
            val found = times.time(StageTimes.Stage.FACE) { faces(rgb) }.filter { it.embedding != null && it.box.w >= FaceThresholds.MIN_FACE_WIDTH_PX }
            if (!active()) throw DetectionRefused(DetectionRefused.Reason.SWITCHED_OFF)
            if (!index.put(f.id, IndexedPhoto(rgb.w, rgb.h, found.map { IndexedFace(it.box.x, it.box.y, it.box.w, it.box.h, it.box.score, it.embedding!!) }), generation) && index.notReady()) throw DetectionRefused(DetectionRefused.Reason.BUSY)     // refused only because the index is not ready yet: the photo is tried again, not passed
            named(found, rgb.w, rgb.h, enrolled, times, epochs, deg)
        }
    }

    private suspend fun named(faces: List<FaceResult>, w: Int, h: Int, enrolled: List<EnrolledPerson>, times: StageTimes, epochs: Map<String, Long>, degraded: Boolean) =
        PhotoAnalysis(emptyList(), emptyList(), names = times.time(StageTimes.Stage.MATCH) { match(faces, w, h, enrolled, degraded) }, epochs = epochs, degraded = degraded)
}
