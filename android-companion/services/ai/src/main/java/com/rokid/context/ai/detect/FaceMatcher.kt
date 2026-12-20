package com.rokid.context.ai.detect

/**
 * Who is in a photo (v1.4.1): each face is compared with every enrolled person and named only by the calibrated [FaceThresholds] (CONFIDENT is named, POSSIBLE is worded "possibly", the rest stays a count). A person with several
 * reference photos is compared by the L2-normalised MEAN of their templates (the [FaceThresholds.Template.MULTI_PHOTO] calibration); one photo is [FaceThresholds.Template.AVATAR_ONLY]. The runner-up for the margin is the best OTHER
 * person for that face. One person is named at most once per photo, by their best face. A person's [EnrolledPerson.negatives] ("Not them", v1.26) veto a face that is as close to one of them as to the person ([NEG_MARGIN]). Pure: nothing is logged.
 */
object FaceMatcher {
    /**
     * How much closer than the person's reference a "Not them" face may be and still veto: a face whose best cosine with a negative is at least (its score for the person - this) is the face the owner rejected, or one
     * as like it as like the person. Small, so a true photo of the person (much closer to the reference than to a look-alike's face) is never vetoed; it only has to absorb the noise between two photos of one face.
     */
    const val NEG_MARGIN = 0.02f

    /** Two fingerprints at least this alike are the same face (a face given to a person again removes the identical "Not them" face). */
    const val SAME_FACE = 0.98f
    fun sameFace(a: FloatArray, b: FloatArray): Boolean = a.size == b.size && (a.contentEquals(b) || FaceDetection.cosine(a, b) >= SAME_FACE)

    /** [faceIndex] is the face's position in the list given to [match]. */
    class Match(val faceIndex: Int, val person: EnrolledPerson, val tier: FaceThresholds.Tier, val score: Float, val box: FaceBox)

    fun match(faces: List<FaceResult>, people: List<EnrolledPerson>): List<Match> {
        if (people.isEmpty()) return emptyList()
        val refs = people.map { it to reference(it) }.filter { it.second != null }
        if (refs.isEmpty()) return emptyList()
        val best = HashMap<String, Match>()
        faces.forEachIndexed { i, f ->
            val e = f.embedding ?: return@forEachIndexed
            // A person the owner said "not them" for this face is no candidate at all: the owner already ruled them out, so they neither win nor count as the runner-up (the margin is over the people who remain eligible).
            val scored = refs.map { (p, r) -> Triple(p, FaceDetection.cosine(e, r!!), if (p.templates.size > 1) FaceThresholds.Template.MULTI_PHOTO else FaceThresholds.Template.AVATAR_ONLY) }.sortedByDescending { it.second }
                .filterNot { (p, score, _) -> vetoed(e, p, score) }
            if (scored.isEmpty()) return@forEachIndexed
            val (p, score, kind) = scored.first()
            val second = scored.getOrNull(1)?.second ?: 0f
            val tier = FaceThresholds.tier(score, second, f.box.w.toInt(), kind)
            if (tier == FaceThresholds.Tier.UNKNOWN) return@forEachIndexed
            val cur = best[p.id]
            if (cur == null || score > cur.score) best[p.id] = Match(i, p, tier, score, f.box)
        }
        return best.values.sortedBy { it.faceIndex }
    }

    /** Whether [e], scored [score] for [p], is as close to one of [p]'s negatives as to [p] (a negative of another size is a different model's and never compared). */
    private fun vetoed(e: FloatArray, p: EnrolledPerson, score: Float): Boolean = p.negatives.any { it.size == e.size && FaceDetection.cosine(e, it) >= score - NEG_MARGIN }

    /** The reference a face is compared with: the template, or the L2-normalised mean of several. Null when the person has none. */
    fun reference(p: EnrolledPerson): FloatArray? {
        val ts = p.templates.filter { it.isNotEmpty() }
        if (ts.isEmpty()) return null
        if (ts.size == 1) return ts[0]
        val mean = FloatArray(ts[0].size); for (t in ts) for (k in mean.indices) mean[k] += t.getOrElse(k) { 0f }
        return FaceDetection.normalize(mean)
    }
}
