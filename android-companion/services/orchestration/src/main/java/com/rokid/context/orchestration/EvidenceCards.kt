package com.rokid.context.orchestration

import com.rokid.context.ai.detect.DetectionTags
import com.rokid.context.core.log.PcLog
import com.rokid.context.memory.Embedder
import com.rokid.context.memory.MemoryGraph
import com.rokid.context.memory.db.FrameEntity
import com.rokid.context.memory.db.MemoryEntity
import com.rokid.context.memory.db.SearchNormalizer
import com.rokid.context.work.mydetails.RelationLookup
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.coroutines.cancellation.CancellationException

/**
 * Ask's evidence cards (v1.17): ONE text per photo that joins everything stored about it, built at query time from live memories and never stored, so Forget and
 * Delete all remove it with the memories. A keyword channel (tag tokens `person:`, `cls:`, `text:`, `plate:`, OCR/object text, place names) runs beside the
 * semantic recall; cards of keyword matches come first, then the rest by similarity of the card text to the question. Names and relations are never logged.
 */
class EvidenceCards(
    private val memory: MemoryGraph,
    private val names: PersonNames = PersonNames.None,
    private val relations: RelationLookup = RelationLookup.None,
    /** The active text embedder, for ranking cards against the question; null, a REMOTE one or a failure = keyword match and recency only (no card text is sent anywhere). */
    private val embedder: suspend () -> CardEmbedder? = { null },
    private val zone: () -> ZoneId = ZoneId::systemDefault,
    /** The scene summary of a photo's cluster, if one is stored; null = none. */
    private val scene: suspend (frameId: String) -> String? = { null },
) {
    /** An embedder and whether it runs ON this phone: card text (names, places, what was in a photo) is embedded only locally. */
    class CardEmbedder(val embedder: Embedder, val local: Boolean)

    /** [cards]: the shortlisted card texts in prompt order; [memories]: every memory a kept card cites (the prompt's dependencies). */
    class Built(val cards: List<String>, val memories: List<MemoryEntity>, val keywordCards: Int)

    private class Group(val key: String, val frameId: String?, var matches: Int, var order: Int) { val memories = ArrayList<MemoryEntity>() }

    suspend fun build(question: String, recalled: List<MemoryEntity>, notAfterMs: Long? = null, window: com.rokid.context.orchestration.retrieval.TimeWindow? = null): Built {
        val q = AskText.collapse(question)
        val entities = QuestionEntities.extract(q, names, relations)
        val people = names.all()
        val keyword = keywordHits(entities, people, notAfterMs, window)
        val groups = LinkedHashMap<String, Group>()
        keyword.forEach { (frameKey, n) -> groups[frameKey] = Group(frameKey, frameKey, n, groups.size) }
        for (m in recalled) {
            val f = m.frameId ?: continue // a memory without a photo has no card: the caller keeps its normal line
            groups.getOrPut(f) { Group(f, f, 0, groups.size) }
        }
        if (groups.isEmpty()) return Built(emptyList(), emptyList(), 0)
        load(groups)
        val frames = memory.db.frameDao().byIds(groups.values.mapNotNull { it.frameId }).associateBy { it.id }
        // an explicit question window applies to the keyword channel too: a matching photo of another date never outranks (or joins) the hits inside it
        val live = groups.values.filter { g -> g.memories.isNotEmpty() && (window == null || g.matches == 0 || (frames[g.frameId]?.ts ?: g.memories.minOf { it.createdAt }).let { it >= window.fromMs && it < window.toMs }) }
        val texts = live.associateWith { card(it, frames[it.frameId], people, withRelation = true) }
        // A state question ("where did I park") keeps the recall's newest-first order: similarity must not push the latest state down.
        val sim = if (com.rokid.context.orchestration.retrieval.OrderRules.isStateQuestion(q)) null else similarity(q, live.map { card(it, frames[it.frameId], people, withRelation = false) })     // the relation word is added only to the text the ANSWER model gets, never to embed input
        val ranked = live.withIndex().sortedWith(
            compareByDescending<IndexedValue<Group>> { it.value.matches > 0 }
                .thenByDescending { if (it.value.matches > 0) it.value.matches else 0 }
                .thenByDescending { sim?.get(it.index) ?: 0.0 }
                .thenByDescending { if (sim == null) (frames[it.value.frameId]?.ts ?: 0L) else 0L }     // no similarity (no local embedder): newest first
                .thenBy { it.value.order },
        ).map { it.value }.take(SHORTLIST)
        val lines = AskText.bounded(ranked.map { texts.getValue(it) }, MAX_CHARS)
        val kept = ranked.take(lines.size)
        return Built(lines, kept.flatMap { it.memories }.distinctBy { it.id }, kept.count { it.matches > 0 })
    }

    /** Frame id to the number of channels that matched it. */
    private suspend fun keywordHits(e: Entities, people: List<NamedPerson>, notAfterMs: Long?, window: com.rokid.context.orchestration.retrieval.TimeWindow?): Map<String, Int> {
        val dao = memory.db.memoryDao()
        val before = notAfterMs?.plus(1) ?: Long.MAX_VALUE
        val found = ArrayList<MemoryEntity>()
        suspend fun tagged(type: String, token: String) { found += if (window == null) dao.tagged(type, token, before, "￿", PER_TOKEN) else dao.taggedInWindow(type, token, before, window.fromMs, window.toMs, PER_TOKEN) }     // the window is IN the query: the limit counts only photos of the asked time
        try {
            for (id in e.personIds) people.firstOrNull { it.id == id }?.let { tagged(DetectionTags.PERSON, DetectionTags.token("person", it.name)) }
            for (w in e.words) {
                tagged(DetectionTags.OCR_TEXT, DetectionTags.token("text", w))
                tagged(DetectionTags.VEHICLE, DetectionTags.token("cls", w))
                if (w.length >= 6 && w.any { it.isDigit() } && w.any { it.isLetter() }) tagged(DetectionTags.VEHICLE, DetectionTags.token("plate", w))
            }
            SearchNormalizer.toAnyMatchQuery(e.words.joinToString(" "))?.let { match ->
                val hits = dao.search(match, if (window == null) PER_TOKEN else PER_TOKEN * 5).filter { it.type == DetectionTags.OCR_TEXT || it.type == DetectionTags.VEHICLE }
                found += com.rokid.context.provenance.ProvenanceGate.forGraph(memory).liveFilter(hits) { listOf(it.id) }.filter { (notAfterMs == null || it.createdAt <= notAfterMs) }
            }
        } catch (c: CancellationException) { throw c } catch (ex: Exception) { PcLog.i(TAG, "keyword channel failed (${ex.javaClass.simpleName})") }
        val counts = LinkedHashMap<String, Int>()
        found.distinctBy { it.id }.forEach { m -> m.frameId?.let { counts.merge(it, 1, Int::plus) } }
        try {
            for (w in e.words.filter { it.length >= 3 }) for (f in (if (window == null) memory.db.frameDao().byPlaceWord(w, PER_TOKEN) else memory.db.frameDao().byPlaceWordInWindow(w, window.fromMs, window.toMs, PER_TOKEN))) if (notAfterMs == null || f.ts <= notAfterMs) counts.merge(f.id, 1, Int::plus)
        } catch (c: CancellationException) { throw c } catch (ex: Exception) { PcLog.i(TAG, "place channel failed (${ex.javaClass.simpleName})") }
        return counts
    }

    /** Fills each group with the live memories of its photo (all of them: captions, tags, OCR). */
    private suspend fun load(groups: Map<String, Group>) {
        val dao = memory.db.memoryDao()
        val frameIds = groups.values.mapNotNull { it.frameId }
        val byFrame = frameIds.chunked(500).flatMap { dao.forFrames(it, PER_FRAME_MAX * 500) }.groupBy { it.frameId }
        for (g in groups.values) g.frameId?.let { f -> byFrame[f]?.let { g.memories += it.sortedBy { m -> m.createdAt }.take(PER_FRAME_MAX) } }
    }

    private suspend fun card(g: Group, frame: FrameEntity?, people: List<NamedPerson>, withRelation: Boolean): String {
        val ms = g.memories
        val at = frame?.ts ?: ms.minOf { it.createdAt }
        val present = LinkedHashMap<String, String>() // person id to "Name (relation)" or "possibly Name"
        var unnamed = 0
        val objects = ArrayList<String>(); val texts = ArrayList<String>(); val captions = ArrayList<String>()
        for (m in ms) when (m.type) {
            DetectionTags.PERSON -> {
                val slug = m.tags.split(' ').firstOrNull { it.startsWith("person:") }
                val p = slug?.let { s -> people.firstOrNull { DetectionTags.token("person", it.name) == s } }
                if (p != null) {
                    val rel = if (withRelation) relations.relationOf(p.id)?.trim()?.takeIf { it.isNotEmpty() } else null
                    val label = p.name + (rel?.let { " ($it)" } ?: "")
                    present[p.id] = if ("tier:possible" in m.tags && present[p.id] == null) "possibly $label" else label
                } else m.tags.split(' ').firstOrNull { it.startsWith("count:") }?.removePrefix("count:")?.toIntOrNull()?.let { unnamed = maxOf(unnamed, it) }
            }
            DetectionTags.VEHICLE -> objects += clip(m.text, 100)
            DetectionTags.OCR_TEXT -> texts += clip(m.text.removePrefix("Text in the photo:").trim(), 120)
            else -> captions += clip(m.text, 300)
        }
        val parts = ArrayList<String>()
        parts += "card"
        parts += "when ${WHEN.withZone(zone()).format(Instant.ofEpochMilli(at))}"
        frame?.placeLabel?.takeIf { it.isNotBlank() }?.let { parts += "place ${clip(it, 80)}" }
        if (present.isNotEmpty()) parts += "people present: ${present.values.joinToString(", ")}"
        else if (unnamed > 0) parts += "people: $unnamed not identified"
        if (objects.isNotEmpty()) parts += "objects: ${objects.distinct().take(6).joinToString("; ")}"
        if (texts.isNotEmpty()) parts += "text in photo: ${texts.distinct().take(6).joinToString("; ")}"
        if (captions.isNotEmpty()) parts += "captions: ${captions.distinct().take(6).joinToString(" | ")}"
        g.frameId?.let { f -> try { scene(f) } catch (c: CancellationException) { throw c } catch (_: Exception) { null } }?.takeIf { it.isNotBlank() }?.let { parts += "scene: ${clip(it, 300)}" }
        // the ids are what the answer cites: the CONTENT is clipped to make room, never the ids
        return clip(parts.joinToString(" · "), MAX_CARD_CHARS) + " · ids ${ms.joinToString(" ") { it.id }}"
    }

    /** Cosine of each card text to the question; null when there is no embedder or it fails (the order then stays the recall's). */
    private suspend fun similarity(question: String, cards: List<String>): List<Double>? {
        if (cards.isEmpty()) return null
        return try {
            val e = kotlinx.coroutines.withTimeoutOrNull(EMBED_TIMEOUT_MS) {
                val emb = embedder()?.takeIf { it.local }?.embedder ?: return@withTimeoutOrNull null     // a remote endpoint never receives card text
                val qv = emb.embedQuery(question)
                emb.embedDocuments(cards).map { cosine(qv, it) }
            }
            e?.takeIf { it.size == cards.size }
        } catch (c: CancellationException) { throw c } catch (ex: Exception) { PcLog.i(TAG, "card ranking unavailable (${ex.javaClass.simpleName})"); null }
    }

    private fun cosine(a: FloatArray, b: FloatArray): Double {
        val n = minOf(a.size, b.size)
        var dot = 0.0; var na = 0.0; var nb = 0.0
        for (i in 0 until n) { dot += a[i] * b[i]; na += a[i] * a[i]; nb += b[i] * b[i] }
        return if (na == 0.0 || nb == 0.0) 0.0 else dot / (Math.sqrt(na) * Math.sqrt(nb))
    }

    private fun clip(t: String, max: Int) = AskText.clip(AskText.collapse(t), max)

    companion object {
        private const val TAG = "EvidenceCards"
        const val SHORTLIST = 30
        /** One card's CONTENT bound (its ids are added after it, whole) and the whole block's (the lowest-ranked whole cards drop first). */
        const val MAX_CARD_CHARS = 900
        const val MAX_CHARS = 9_000
        private const val PER_TOKEN = 60
        private const val PER_FRAME_MAX = 40
        private const val EMBED_TIMEOUT_MS = 8_000L
        private val WHEN: DateTimeFormatter = DateTimeFormatter.ofPattern("EEE d MMM yyyy HH:mm", Locale.US)
    }
}
