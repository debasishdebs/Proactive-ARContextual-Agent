package com.rokid.context.ai.detect

/**
 * Who is in a photo (v1.4.1): each face is compared with every enrolled person and named only by the calibrated [FaceThresholds] (CONFIDENT is named, POSSIBLE is worded "possibly", the rest stays a count). A person with several
 * reference photos is compared by the L2-normalised MEAN of their templates (the [FaceThresholds.Template.MULTI_PHOTO] calibration); one photo is [FaceThresholds.Template.AVATAR_ONLY]. The runner-up for the margin is the best OTHER
 * person for that face. One person is named at most once per photo, by their best face. Pure: nothing is logged.
 */
object FaceMatcher {
    /** [faceIndex] is the face's position in the list given to [match]. */
    class Match(val faceIndex: Int, val person: EnrolledPerson, val tier: FaceThresholds.Tier, val score: Float, val box: FaceBox)

    /** Degraded mode only: the bar while some saved reference cannot be read. A look-alike of the hidden person would otherwise be a plain best match among the readable ones, so a name is written only for a CONFIDENT tier AND a score of at least [DEGRADED_MIN_SCORE] AND a lead of at least [DEGRADED_MIN_MARGIN] over the runner-up among the readable people. A missed name is better than a wrong name while a reference is hidden. */
    const val DEGRADED_MIN_SCORE = 0.60f
    const val DEGRADED_MIN_MARGIN = 0.10f

    fun match(faces: List<FaceResult>, people: List<EnrolledPerson>, degraded: Boolean = false): List<Match> {
        if (people.isEmpty()) return emptyList()
        val refs = people.map { it to reference(it) }.filter { it.second != null }
        if (refs.isEmpty()) return emptyList()
        val best = HashMap<String, Match>()
        faces.forEachIndexed { i, f ->
            val e = f.embedding ?: return@forEachIndexed
            val scored = refs.map { (p, r) -> Triple(p, FaceDetection.cosine(e, r!!), if (p.templates.size > 1) FaceThresholds.Template.MULTI_PHOTO else FaceThresholds.Template.AVATAR_ONLY) }.sortedByDescending { it.second }
            val (p, score, kind) = scored.first()
            val second = scored.getOrNull(1)?.second ?: 0f
            val tier = FaceThresholds.tier(score, second, f.box.w.toInt(), kind)
            if (tier == FaceThresholds.Tier.UNKNOWN) return@forEachIndexed
            if (degraded && (tier != FaceThresholds.Tier.CONFIDENT || score < DEGRADED_MIN_SCORE || score - second < DEGRADED_MIN_MARGIN)) return@forEachIndexed
            val cur = best[p.id]
            if (cur == null || score > cur.score) best[p.id] = Match(i, p, tier, score, f.box)
        }
        return best.values.sortedBy { it.faceIndex }
    }

    private fun reference(p: EnrolledPerson): FloatArray? {
        val ts = p.templates.filter { it.isNotEmpty() }
        if (ts.isEmpty()) return null
        if (ts.size == 1) return ts[0]
        val mean = FloatArray(ts[0].size); for (t in ts) for (k in mean.indices) mean[k] += t.getOrElse(k) { 0f }
        return FaceDetection.normalize(mean)
    }
}
