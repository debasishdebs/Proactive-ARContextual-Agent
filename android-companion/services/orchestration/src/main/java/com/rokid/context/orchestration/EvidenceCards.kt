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
    /** The active text embedder, for ranking cards against the question; null or a failure = recall order. */
    private val embedder: suspend () -> Embedder? = { null },
    private val zone: () -> ZoneId = ZoneId::systemDefault,
    /** The scene summary of a photo's cluster, if one is stored; null = none. */
    private val scene: suspend (frameId: String) -> String? = { null },
) {
    /** [cards]: the shortlisted card texts in prompt order; [memories]: every memory a kept card cites (the prompt's dependencies). */
    class Built(val cards: List<String>, val memories: List<MemoryEntity>, val keywordCards: Int)

    private class Group(val key: String, val frameId: String?, var matches: Int, var order: Int) { val memories = ArrayList<MemoryEntity>() }

    suspend fun build(question: String, recalled: List<MemoryEntity>, notAfterMs: Long? = null): Built {
        val q = AskText.collapse(question)
        val entities = QuestionEntities.extract(q, names, relations)
        val people = names.all()
        val keyword = keywordHits(entities, people, notAfterMs)
        val groups = LinkedHashMap<String, Group>()
        keyword.forEach { (frameKey, n) -> groups[frameKey] = Group(frameKey, frameKey.takeIf { !it.startsWith(MEM) }, n, groups.size) }
        for (m in recalled) {
            val key = m.frameId ?: (MEM + m.id)
            groups.getOrPut(key) { Group(key, m.frameId, 0, groups.size) }
        }
        if (groups.isEmpty()) return Built(emptyList(), emptyList(), 0)
        load(groups)
        val frames = memory.db.frameDao().byIds(groups.values.mapNotNull { it.frameId }).associateBy { it.id }
        val live = groups.values.filter { it.memories.isNotEmpty() }
        val texts = live.associateWith { card(it, frames[it.frameId], people) }
        // A state question ("where did I park") keeps the recall's newest-first order: similarity must not push the latest state down.
        val sim = if (com.rokid.context.orchestration.retrieval.OrderRules.isStateQuestion(q)) null else similarity(q, live.map { texts.getValue(it) })
        val ranked = live.withIndex().sortedWith(
            compareByDescending<IndexedValue<Group>> { it.value.matches > 0 }
                .thenByDescending { if (it.value.matches > 0) it.value.matches else 0 }
                .thenByDescending { sim?.get(it.index) ?: 0.0 }
                .thenBy { it.value.order },
        ).map { it.value }.take(SHORTLIST)
        val lines = AskText.bounded(ranked.map { texts.getValue(it) }, MAX_CHARS)
        val kept = ranked.take(lines.size)
        return Built(lines, kept.flatMap { it.memories }.distinctBy { it.id }, kept.count { it.matches > 0 })
    }

    /** Group key (frame id, or `mem:<id>` for a memory without a photo) to the number of channels that matched it. */
    private suspend fun keywordHits(e: Entities, people: List<NamedPerson>, notAfterMs: Long?): Map<String, Int> {
        val dao = memory.db.memoryDao()
        val before = notAfterMs?.plus(1) ?: Long.MAX_VALUE
        val found = ArrayList<MemoryEntity>()
        suspend fun tagged(type: String, token: String) { found += dao.tagged(type, token, before, "￿", PER_TOKEN) }
        try {
            for (id in e.personIds) people.firstOrNull { it.id == id }?.let { tagged(DetectionTags.PERSON, DetectionTags.token("person", it.name)) }
            for (w in e.words) {
                tagged(DetectionTags.OCR_TEXT, DetectionTags.token("text", w))
                tagged(DetectionTags.VEHICLE, DetectionTags.token("cls", w))
                if (w.length >= 6 && w.any { it.isDigit() } && w.any { it.isLetter() }) tagged(DetectionTags.VEHICLE, DetectionTags.token("plate", w))
            }
            SearchNormalizer.toAnyMatchQuery(e.words.joinToString(" "))?.let { match ->
                val hits = dao.search(match, PER_TOKEN).filter { it.type == DetectionTags.OCR_TEXT || it.type == DetectionTags.VEHICLE }
                found += com.rokid.context.provenance.ProvenanceGate.forGraph(memory).liveFilter(hits) { listOf(it.id) }.filter { (notAfterMs == null || it.createdAt <= notAfterMs) }
            }
        } catch (c: CancellationException) { throw c } catch (ex: Exception) { PcLog.i(TAG, "keyword channel failed (${ex.javaClass.simpleName})") }
        val counts = LinkedHashMap<String, Int>()
        found.distinctBy { it.id }.forEach { m -> counts.merge(m.frameId ?: (MEM + m.id), 1, Int::plus) }
        try {
            for (w in e.words.filter { it.length >= 3 }) for (f in memory.db.frameDao().byPlaceWord(w, PER_TOKEN)) if (notAfterMs == null || f.ts <= notAfterMs) counts.merge(f.id, 1, Int::plus)
        } catch (c: CancellationException) { throw c } catch (ex: Exception) { PcLog.i(TAG, "place channel failed (${ex.javaClass.simpleName})") }
        return counts
    }

    /** Fills each group with the live memories of its photo (all of them: captions, tags, OCR), or its one memory. */
    private suspend fun load(groups: Map<String, Group>) {
        val dao = memory.db.memoryDao()
        val frameIds = groups.values.mapNotNull { it.frameId }
        val byFrame = frameIds.chunked(500).flatMap { dao.forFrames(it, PER_FRAME_MAX * 500) }.groupBy { it.frameId }
        for (g in groups.values) g.frameId?.let { f -> byFrame[f]?.let { g.memories += it.sortedBy { m -> m.createdAt }.take(PER_FRAME_MAX) } }
        val single = groups.values.filter { it.frameId == null }
        if (single.isNotEmpty()) {
            val ids = single.map { it.key.removePrefix(MEM) }
            val rows = ids.chunked(900).flatMap { memory.db.forgetDao().memories(it) }.filter { it.reviewState == com.rokid.context.memory.db.ReviewState.OK }
            val liveRows = com.rokid.context.provenance.ProvenanceGate.forGraph(memory).liveFilter(rows) { listOf(it.id) }.associateBy { it.id }
            for (g in single) liveRows[g.key.removePrefix(MEM)]?.let { g.memories += it }
        }
    }

    private suspend fun card(g: Group, frame: FrameEntity?, people: List<NamedPerson>): String {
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
                    val rel = relations.relationOf(p.id)?.trim()?.takeIf { it.isNotEmpty() }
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
        parts += "ids ${ms.joinToString(" ") { it.id }}"
        return clip(parts.joinToString(" · "), MAX_CARD_CHARS)
    }

    /** Cosine of each card text to the question; null when there is no embedder or it fails (the order then stays the recall's). */
    private suspend fun similarity(question: String, cards: List<String>): List<Double>? {
        if (cards.isEmpty()) return null
        return try {
            val e = kotlinx.coroutines.withTimeoutOrNull(EMBED_TIMEOUT_MS) {
                val emb = embedder() ?: return@withTimeoutOrNull null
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
        private const val MEM = "mem:"
        const val SHORTLIST = 30
        /** One card's bound and the whole block's (a 30-card shortlist of short cards fits; the lowest-ranked whole cards drop first). */
        const val MAX_CARD_CHARS = 900
        const val MAX_CHARS = 9_000
        private const val PER_TOKEN = 60
        private const val PER_FRAME_MAX = 40
        private const val EMBED_TIMEOUT_MS = 8_000L
        private val WHEN: DateTimeFormatter = DateTimeFormatter.ofPattern("EEE d MMM yyyy HH:mm", Locale.US)
    }
}
