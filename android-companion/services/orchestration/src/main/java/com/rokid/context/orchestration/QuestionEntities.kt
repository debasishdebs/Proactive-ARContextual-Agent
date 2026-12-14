package com.rokid.context.orchestration

import com.rokid.context.work.mydetails.RelationLookup

/** An enrolled person as Ask sees them: the vault id and the name the owner gave. Never logged. */
data class NamedPerson(val id: String, val name: String)

/** The enrolled people, read when a question is asked. [None] = nobody (no name in a question is recognised). */
fun interface PersonNames {
    suspend fun all(): List<NamedPerson>

    companion object { val None = PersonNames { emptyList() } }
}

/**
 * What a question names, found locally with no model: [personIds] (enrolled people named in it, or reached through a relation word such as "wife"), and the
 * remaining content [words] a keyword search can use as tag tokens or text. Person names and consumed relation words are not in [words].
 */
class Entities(val personIds: List<String>, val words: List<String>) {
    val isEmpty: Boolean get() = personIds.isEmpty() && words.isEmpty()
}

object QuestionEntities {
    private val WORD = Regex("[\\p{L}\\p{N}]+")
    private const val MAX_WORDS = 8
    private const val MAX_RELATION_CALLS = 24

    /** Words that carry no search value in a question about a photo. */
    private val STOP = setOf(
        "the", "and", "was", "were", "what", "where", "when", "who", "whom", "which", "why", "how", "did", "does", "has", "have", "had", "that", "this", "those", "these", "with", "for", "from",
        "you", "your", "are", "his", "her", "him", "she", "they", "them", "their", "our", "mine", "its", "can", "could", "would", "should", "will", "not", "but", "any", "all", "some", "there", "here",
        "photo", "photos", "picture", "pictures", "image", "images", "show", "showed", "tell", "find", "see", "saw", "seen", "ask", "about", "into", "onto", "over", "under", "last", "first", "time", "today", "yesterday", "ago", "was", "were", "been", "being", "than", "then",
    )

    /**
     * [names] and [relations] come from the owner's stored data. A person is named by their full name or their first word (3+ letters); a relation word (or two
     * adjacent words, "best friend") is resolved through [relations]. At most [MAX_RELATION_CALLS] lookups per question.
     */
    suspend fun extract(question: String, names: PersonNames, relations: RelationLookup): Entities {
        val words = WORD.findAll(question.lowercase(java.util.Locale.ROOT)).map { it.value }.toList()
        val people = names.all()
        val ids = LinkedHashSet<String>()
        val used = HashSet<Int>()
        for (p in people) {
            val parts = WORD.findAll(p.name.lowercase(java.util.Locale.ROOT)).map { it.value }.toList()
            if (parts.isEmpty()) continue
            val full = indexOfRun(words, parts)
            val first = if (full < 0 && parts[0].length >= 3) words.indexOf(parts[0]) else -1
            val at = if (full >= 0) full else first
            if (at < 0) continue
            ids += p.id
            val len = if (full >= 0) parts.size else 1
            for (i in at until at + len) used += i
        }
        var calls = 0
        var i = 0
        while (i < words.size && calls < MAX_RELATION_CALLS) {
            if (i in used || words[i] in STOP) { i++; continue }
            val pair = if (i + 1 < words.size && i + 1 !in used) words[i] + " " + words[i + 1] else null
            val byPair = if (pair != null) { calls++; relations.personIdsForRelation(pair) } else emptyList()
            if (byPair.isNotEmpty()) { ids += byPair; used += i; used += i + 1; i += 2; continue }
            if (calls < MAX_RELATION_CALLS) {
                calls++
                val one = relations.personIdsForRelation(words[i])
                if (one.isNotEmpty()) { ids += one; used += i }
            }
            i++
        }
        val rest = words.withIndex().filter { (k, w) -> k !in used && w !in STOP && (w.length >= 3 || w.any { it.isDigit() }) }.map { it.value }.distinct().take(MAX_WORDS)
        return Entities(ids.toList(), rest)
    }

    private fun indexOfRun(words: List<String>, run: List<String>): Int {
        if (run.isEmpty() || run.size > words.size) return -1
        for (s in 0..words.size - run.size) if (run.indices.all { words[s + it] == run[it] }) return s
        return -1
    }
}
