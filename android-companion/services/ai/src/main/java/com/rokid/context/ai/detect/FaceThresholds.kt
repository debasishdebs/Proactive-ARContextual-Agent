package com.rokid.context.ai.detect

/**
 * The face-match tiers (v1.4; owner's ground truth calibration of 13 Dec 2026, PCA-experiments/data/face-thresholds.json, tests/test_face_spike.py). The published SFace cut-off 0.363 is NOT used: with one thumbnail per person
 * it gave 61 false identities against 42 true matches on the owner's photos. A face is named only when it is CONFIDENT; POSSIBLE is shown hedged; everything else is unknown. Scores are cosine similarities of L2-normalised SFace embeddings.
 */
object FaceThresholds {
    enum class Tier { CONFIDENT, POSSIBLE, UNKNOWN }

    /** What the reference was built from: one avatar thumbnail, or a template averaged from several confirmed photos. */
    enum class Template { AVATAR_ONLY, MULTI_PHOTO }

    const val CONFIDENT = 0.50f
    const val POSSIBLE_AVATAR_ONLY = 0.45f
    const val POSSIBLE_MULTI_PHOTO = 0.40f
    const val MIN_MARGIN = 0.05f
    const val MIN_FACE_WIDTH_PX = 40

    /** [score] is the best identity's similarity, [secondBest] the next identity's (0 when there is only one), [facePx] the detected face width in pixels. */
    fun tier(score: Float, secondBest: Float, facePx: Int, template: Template): Tier {
        if (facePx < MIN_FACE_WIDTH_PX || score - secondBest < MIN_MARGIN) return Tier.UNKNOWN
        val possible = if (template == Template.AVATAR_ONLY) POSSIBLE_AVATAR_ONLY else POSSIBLE_MULTI_PHOTO
        return when { score >= CONFIDENT -> Tier.CONFIDENT; score >= possible -> Tier.POSSIBLE; else -> Tier.UNKNOWN }
    }
}
