package com.rokid.context.orchestration

import android.content.Context
import com.rokid.context.work.frames.recall.PhotoHit

/**
 * Whether and which photos an Ask may send to the ANSWER model (fix round 1, controller ruling C1).
 *
 * - The user switch "Send matching photos with questions" (Settings > AI) is **off by default**. Off: no image-vector scan, no image, no photo line
 *   (the caption memories still go as ordinary text lines).
 * - On: only photos at or above [MIN_SCORE] and within [MARGIN] of the best hit are used (neither image nor line below the floor).
 * - Never while the pipeline is paused, inside quiet hours, or when the ANSWER endpoint cannot see images.
 *
 * The floor values are PROVISIONAL: to be calibrated on device with the Developer-mode photo labelling screen (Task 10).
 * The switch lives in its own prefs file ([PREFS]), excluded from backup and device transfer like the other opt-in privacy switches.
 */
object AskPhotoPolicy {
    const val PREFS = "ask_photos"
    private const val KEY = "send_photos"

    /** Provisional minimum Nomic text-to-image cosine of a photo to be used at all (to be calibrated on device). */
    const val MIN_SCORE = 0.22
    /** v1.6.4: the cosine at which a text-to-image hit counts as "this window holds a matching photo" (window decision only). Calibrated on the owner's photos for SigLIP 2 base p16-224; not meaningful for Nomic. */
    const val IMAGE_MATCH_FLOOR = 0.13

    /** The floor of the ACTIVE photo space: [IMAGE_MATCH_FLOOR] for SigLIP 2, none for Nomic (null = "never relevant by image"; the window decision rests on the other dimensions). */
    fun imageFloor(siglipActive: Boolean): Double? = if (siglipActive) IMAGE_MATCH_FLOOR else null
    /** Provisional: a photo must be within this of the top hit (to be calibrated on device). */
    const val MARGIN = 0.05
    /** v1.9: the attach rule for SigLIP 2 (Mac replay on the owner's photos: about half the questions get a photo, ~85% of them right; 0.08 is ~60% right, 0.12 almost never fires). Photos go to the cloud answer model, so precision wins. */
    const val SIGLIP_MIN_SCORE = 0.10
    const val SIGLIP_MARGIN = 0.02

    /** The attach rule of the ACTIVE photo space, in one place: (minimum score, margin to the top hit). */
    fun attachRule(siglipActive: Boolean): Pair<Double, Double> = if (siglipActive) SIGLIP_MIN_SCORE to SIGLIP_MARGIN else MIN_SCORE to MARGIN
    /** At most this many photos per ask. */
    const val MAX_PHOTOS = 2
    /** The image scan's own budget, so partial hits survive the outer timeout. */
    const val SCAN_BUDGET_MS = 1_200L
    /** The outer backstop around the whole photo search. */
    const val ASK_TIMEOUT_MS = 1_500L
    /** v1.9: while the SigLIP text tower is still loading from a warm-up (the Ask box was typed in), the first image search waits for it this long; later searches keep the normal budget. */
    const val WARM_SCAN_BUDGET_MS = 4_000L
    const val WARM_TIMEOUT_MS = 4_300L
    fun scanBudgetMs(warming: Boolean): Long = if (warming) WARM_SCAN_BUDGET_MS else SCAN_BUDGET_MS
    fun timeoutMs(warming: Boolean): Long = if (warming) WARM_TIMEOUT_MS else ASK_TIMEOUT_MS
    /** True while a warm-up is loading the active photo space's text tower. */
    fun warming(context: Context): Boolean = com.rokid.context.ai.embed.siglip.PhotoSearch.get(context).warmingNow()

    fun enabled(context: Context): Boolean = prefs(context).getBoolean(KEY, false)
    fun set(context: Context, on: Boolean) { prefs(context).edit().putBoolean(KEY, on).apply() }
    private fun prefs(context: Context) = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** Every condition must hold; unknown quiet hours are treated as quiet by the caller (fail-closed). */
    fun allowed(enabled: Boolean, pipelineOn: Boolean, quietNow: Boolean, answerHasVision: Boolean): Boolean =
        enabled && pipelineOn && !quietNow && answerHasVision

    /** The floor (non-finite scores are dropped first): best first, at or above [MIN_SCORE], within [MARGIN] of the top, at most [MAX_PHOTOS]. */
    fun select(hits: List<PhotoHit>, siglipActive: Boolean = false): List<PhotoHit> =
        hits.filter { it.score.isFinite() }.sortedByDescending { it.score }
            // each hit is judged by the space that PRODUCED its score (a model switched mid-Ask must not apply SigLIP's low floor to a Nomic score); a hit of unknown space follows the active model
            .groupBy { it.spaceId?.let(::isSiglipSpace) ?: siglipActive }
            .flatMap { (siglip, group) -> val (minScore, margin) = attachRule(siglip); val top = group.first().score; group.filter { it.score >= minScore && it.score >= top - margin } }
            .sortedByDescending { it.score }.take(MAX_PHOTOS)

    /** SigLIP 2 vectors are stored under the tower's fingerprint, which starts `siglip`; Nomic's space ids do not. */
    fun isSiglipSpace(spaceId: String): Boolean = spaceId.startsWith("siglip")
}
