package com.rokid.context.work.mydetails

import com.rokid.context.ai.detect.DetectionTags
import com.rokid.context.ai.detect.FaceEnrolment
import com.rokid.context.ai.detect.FaceVault
import kotlinx.coroutines.yield

/**
 * "Enrol the people from My details" (v1.4.1): each person of the imported pack who is not enrolled yet is enrolled from their pack photos (already face pictures: [FaceEnrolment.enrolFromCrops]) and saved in the vault.
 * One person at a time, so the face model's budget lease is released between people and a big pack never holds it for minutes; one run does at most [MAX_PER_RUN] people and reports how many are left. Names and photos are never logged.
 */
class FaceFromDetails(
    private val details: MyDetailsStore,
    private val vault: FaceVault,
    private val enrol: suspend (name: String, photos: List<ByteArray>) -> FaceEnrolment.Result,
) {
    /** [skipped] pack people were already enrolled (or repeat a name); [remaining] were not tried in this run (more than [MAX_PER_RUN], or the models stopped being available). Failed people stay pending. */
    class Summary(val enrolled: Int, val skipped: Int, val noFace: Int, val tooSmall: Int, val other: Int, val remaining: Int)

    /** How many pack people are not enrolled yet (a name already enrolled does not count). */
    suspend fun pending(): Int = todo().size

    private suspend fun todo(): List<MyPerson> {
        val taken = vault.people().map { DetectionTags.token("person", it.name) }.toSet()
        return details.people().filter { DetectionTags.token("person", it.name) !in taken }.distinctBy { DetectionTags.token("person", it.name) }
    }

    suspend fun run(max: Int = MAX_PER_RUN): Summary {
        val all = details.people(); val queue = todo()
        var enrolled = 0; var noFace = 0; var tooSmall = 0; var other = 0; var done = 0
        for (p in queue.take(max)) {
            yield()
            val photos = (0 until p.photos).mapNotNull { details.photo(p.id, it) }
            val r = if (photos.isEmpty()) null else enrol(p.name, photos)
            done++
            when (r?.status) {
                FaceEnrolment.Status.OK -> { vault.save(r.person!!); enrolled++ }
                FaceEnrolment.Status.NO_FACE -> noFace++
                FaceEnrolment.Status.FACE_TOO_SMALL -> tooSmall++
                FaceEnrolment.Status.MODELS_UNAVAILABLE -> { other++; break }   // every later person would fail the same way: stop and keep them pending
                else -> other++
            }
        }
        return Summary(enrolled, all.size - queue.size, noFace, tooSmall, other, queue.size - done)
    }

    companion object { const val MAX_PER_RUN = 24 }
}
