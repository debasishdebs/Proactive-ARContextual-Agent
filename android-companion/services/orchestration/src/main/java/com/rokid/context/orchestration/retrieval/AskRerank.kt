package com.rokid.context.orchestration.retrieval

import com.rokid.context.memory.retrieval.ScoredMemory

/**
 * The trim and rank step of Ask (v1.6.3, owner's design 13 Dec 2026). The embeddings (text, image, and the text-to-image cross match) are the wide RECALL gate inside the window; this step then trims and orders that
 * bigger set by what the question names: keywords and synonyms in the caption, tags and memory type; "my car" meeting a registered vehicle; a photo the image embedding matched. Memories of a MARKED moment
 * come first, because the user tapped them; inside each group the higher total wins, ties go to the newer memory. Pure: no database, no clock.
 */
object AskRerank {
    const val KEYWORD_BONUS = 0.30
    const val OWNED_BONUS = 0.50
    const val IMAGE_BONUS = 0.25

    /**
     * [imageFrames]: frames the image embedding matched above its floor. [markTimes]: event times of the user's marks inside the window. [spanMs]: how near a memory's event time must be to count as that mark's moment.
     * [eventAt]: the event time of a memory. Returns at most [k] memories.
     */
    fun rank(
        hits: List<ScoredMemory>, question: String, datePhrase: String?, imageFrames: Set<String>, markTimes: List<Long>, spanMs: Long, eventAt: (ScoredMemory) -> Long, k: Int,
    ): List<ScoredMemory> {
        val terms = WindowRelevance.contentTerms(question, datePhrase)
        val owned = WindowRelevance.ownedVehicleAsked(question)
        fun total(h: ScoredMemory): Double {
            var t = h.score
            if (terms.isNotEmpty() && WindowRelevance.metadataMatch(h, terms, question)) t += KEYWORD_BONUS
            if (owned && WindowRelevance.isOwnedVehicleTag(h)) t += OWNED_BONUS
            if (h.memory.frameId != null && h.memory.frameId in imageFrames) t += IMAGE_BONUS
            return t
        }
        fun marked(h: ScoredMemory): Boolean = markTimes.isNotEmpty() && eventAt(h).let { at -> markTimes.any { kotlin.math.abs(at - it) <= spanMs } }
        return hits.distinctBy { it.memory.id }
            .sortedWith(compareBy<ScoredMemory> { if (marked(it)) 0 else 1 }.thenByDescending { total(it) }.thenByDescending { it.memory.createdAt })
            .take(k)
    }
}
