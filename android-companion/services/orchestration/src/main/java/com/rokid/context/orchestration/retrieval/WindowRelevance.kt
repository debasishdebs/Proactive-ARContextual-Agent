package com.rokid.context.orchestration.retrieval

import com.rokid.context.memory.db.SearchNormalizer
import com.rokid.context.memory.retrieval.RetrievalMode
import com.rokid.context.memory.retrieval.RetrievalResult
import com.rokid.context.memory.retrieval.ScoredMemory

/**
 * Whether the result of one time window is relevant enough to stop widening (retrieval-quality spec section 4). A hit alone is not enough: the lexical
 * retriever matches ANY term (so "the" and "on" match), and the vector scan returns its nearest rows however far they are. Conservative: when unsure, widen
 * (the widened step still holds the in-window rows, and the last step always wins).
 *  - LEXICAL: a hit whose text holds a CONTENT term of the question (stop words, the date phrase and one-letter terms do not count).
 *  - SEMANTIC: a hit whose similarity is at least [SEMANTIC_FLOOR] (the retriever's shifted cosine, so 0.675 = cosine 0.35).
 *  - HYBRID: either of the two.
 *  - v1.6.1 (owner ruling 13 Dec 2026): the lexical check reads every dimension a memory carries, not only its caption: the caption words, the stored TAG words (`cls:car`, `verdict:verified`, `plate:...`)
 *    and TYPE (VEHICLE, OCR_TEXT, PERSON), plus plain synonyms of the question's words ([GROUPS]: "park" also matches "pillar", "basement"; "car" also matches "SUV", "vehicle"), and "my car / my bike" matches a
 *    vehicle the owner registered (a VERIFIED or PROBABLE ownership tag). The embedding check above is the fifth dimension.
 *  - A question with no content term at all (only a date: "what happened on 10 Nov?") has nothing to match, so any hit in the window counts.
 */
object WindowRelevance {
    const val SEMANTIC_FLOOR = 0.675

    private val STOP = setOf(
        "the", "and", "are", "was", "were", "been", "did", "does", "have", "has", "had", "you", "your", "mine", "its", "our", "his", "her", "who", "what", "when", "where", "which",
        "why", "how", "that", "this", "there", "then", "than", "with", "from", "for", "any", "some", "about", "ago", "last", "see", "saw", "seen", "tell", "show", "was", "can", "could",
        "would", "should", "yesterday", "today", "tonight", "morning", "evening", "afternoon", "night", "week", "day", "time", "ever", "not", "but", "into", "onto", "off", "out",
    )

    fun relevant(question: String, datePhrase: String?, result: RetrievalResult): Boolean {
        if (result.hits.isEmpty()) return false
        val terms = contentTerms(question, datePhrase)
        if (terms.isEmpty()) return true
        return result.hits.any { hitRelevant(it, terms, result.modeUsed, question) }
    }

    private fun hitRelevant(h: ScoredMemory, terms: List<String>, mode: RetrievalMode, question: String): Boolean {
        val semantic = mode != RetrievalMode.LEXICAL && (h.semantic ?: 0.0) >= SEMANTIC_FLOOR
        if (semantic) return true
        if (mode == RetrievalMode.SEMANTIC) return false
        return metadataMatch(h, terms, question)
    }

    /**
     * The non-embedding dimensions of one memory against the question (v1.6.1): caption words, tag words and memory type, synonyms, and "my car" meeting a registered vehicle (a VERIFIED or PROBABLE ownership tag).
     * Used by the window check and by the trim and rank step ([AskRerank]).
     */
    internal fun metadataMatch(h: ScoredMemory, terms: List<String>, question: String): Boolean {
        val owned = ownedVehicleAsked(question)
        // for "my car" a stranger's vehicle tag must not count, so only the caption words are read; the registered vehicle is matched by its ownership tag below
        val words = SearchNormalizer.normalize(if (owned) h.memory.text else h.memory.text + " " + h.memory.tags.replace(':', ' ') + " " + h.memory.type).split(' ')
        if (owned && isOwnedVehicleTag(h)) return true
        return terms.any { t -> groupOf(t).any { g -> words.any { it.startsWith(g) } } }
    }

    internal fun isOwnedVehicleTag(h: ScoredMemory): Boolean =
        h.memory.type == "VEHICLE" && (" verdict:verified " in " ${h.memory.tags} " || " verdict:probable " in " ${h.memory.tags} ")

    /** Plain synonym groups (editable): a question word matches any word of its group in a memory's caption, tags or type. */
    internal val GROUPS: List<Set<String>> = listOf(
        setOf("car", "cars", "suv", "sedan", "hatchback", "vehicle", "van", "jeep", "truck", "nexon"),
        setOf("scooter", "scooty", "bike", "motorcycle", "motorbike", "activa", "moped"),
        setOf("park", "parked", "parking", "pillar", "basement", "level", "slot", "bay", "garage", "lot", "floor"),
        setOf("plate", "number", "registration", "reg"),
        setOf("person", "people", "someone", "who"),
    )

    internal fun groupOf(term: String): Set<String> = GROUPS.firstOrNull { g -> g.any { term.startsWith(it) || it.startsWith(term) && term.length >= 4 } } ?: setOf(term)

    private val OWNER = Regex("\\b(my|mine|our|own)\\b")
    private val VEHICLE_WORDS = GROUPS[0] + GROUPS[1]
    /** "my car", "where is my scooter parked": the owner means a vehicle they registered. */
    internal fun ownedVehicleAsked(question: String): Boolean {
        val q = SearchNormalizer.normalize(question)
        return OWNER.containsMatchIn(q) && q.split(' ').any { it in VEHICLE_WORDS }
    }

    internal fun contentTerms(question: String, datePhrase: String?): List<String> {
        val q = if (datePhrase.isNullOrBlank()) question else question.replace(datePhrase, " ", ignoreCase = true)
        return SearchNormalizer.normalize(q).split(' ').filter { it.codePointCount(0, it.length) >= 3 && it !in STOP && it.any { c -> !c.isDigit() } }
            .map { if (it.length > 3 && it.endsWith("s")) it.dropLast(1) else it }.distinct()
    }
}
