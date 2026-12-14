package com.rokid.context.orchestration.retrieval

import java.time.ZoneId
import java.util.Locale
import java.util.regex.Pattern

/** A "which places did I visit" question: the window the question named (null = none: all the history) and the region phrase (null = anywhere). */
data class VisitedAsk(val window: TimeWindow?, val region: String?)

/**
 * Intent by words, like `NAMES_MARKS` in `RagCore` (pure Kotlin, no I/O): "which places did I visit yesterday", "where did I go in Darjeeling", "did I visit in Sikkim", "places I've been last week". A question about
 * WHEN something happened ("when did I last visit..."), where something IS ("where did I park my car") or what was seen there is not this intent. The window comes from [TimeWindowRules]; the region is the place
 * name after "in / around / near / at" or straight after "visit / been to", cut at the first time or filler word. A wrong region only finds no place, and the Ask then falls back to the normal route.
 */
object VisitedIntent {
    private const val SUBJ = "(?:i|we)(?:'ve|'d)?"
    private const val VERB = "(?:visit(?:ed)?|been|went|gone|go|travel(?:l)?ed|traveled|stop(?:ped)?|explor(?:e|ed)|roam(?:ed)?|wander(?:ed)?)"
    private const val NOUN = "(?:places?|spots?|sites?|locations?|temples?|towns?|cities|attractions?|sights?|landmarks?)"
    private fun rx(s: String) = Pattern.compile(s, Pattern.CASE_INSENSITIVE)

    private val WHICH = rx("\\b(?:which|what)\\s+(?:all\\s+)?(?:other\\s+)?$NOUN\\b[^?.!]*?\\b(?:(?:did|do|have|had)\\s+$SUBJ|$SUBJ)\\s+(?:(?:have|had|ever|already|also)\\s+)*$VERB\\b")
    private val PLACES_I = rx("\\b$NOUN\\s+(?:that\\s+|which\\s+)?$SUBJ\\s+(?:(?:have|had|ever|already)\\s+)*(?:visited|been|went|gone|traveled|travelled|stopped|explored)\\b")
    private val PLACES_VISITED = rx("\\b$NOUN\\s+visited\\b|\\bvisited\\s+$NOUN\\b")
    private val WHERE = rx("\\bwhere\\s+(?:all\\s+)?(?:did|have|had|do)\\s+$SUBJ\\s+(?:ever\\s+)?(?:go|gone|been|visit|travel|travelled|traveled|went|stop|stopped|roam|wander|walk|walked|explore|explored)\\b|\\bwhere\\s+(?:have\\s+)?(?:i|we)\\s*(?:'ve)?\\s+been\\b")
    private val DID_VISIT = rx("\\b(?:did|have|had)\\s+$SUBJ\\s+(?:ever\\s+|already\\s+)?(?:visit(?:ed)?|been\\s+(?:to|in)|gone\\s+to|go\\s+to|went\\s+to|travel(?:l)?ed\\s+to|traveled\\s+to|stop(?:ped)?\\s+(?:at|in|by))\\b")
    /** A command is never this question, whatever it mentions ("note that the places I visited were closed"): [com.rokid.context.orchestration.ActionTriggers] plus the other note and reminder phrasings. */
    private val COMMAND = rx("\\b(?:add|take|write|jot|save|keep|put)\\s+(?:a\\s+|this\\s+|that\\s+)?(?:note|reminder)\\b|\\b(?:jot|write)\\s+(?:this\\s+|that\\s+|it\\s+)?down\\b|\\bnote\\s+(?:down|to\\s+self)\\b|\\bremember\\s+(?:that|this|to)\\b|\\bset\\s+a\\s+reminder\\b|^\\s*(?:please\\s+)?(?:note|remember|remind)\\b")
    private val WHEN = rx("^\\s*when\\b|\\bwhen\\s+(?:did|was|were)\\b")

    private val OBJECT = rx("\\b(?:visit(?:ed)?|been\\s+to|been\\s+in|gone\\s+to|go\\s+to|went\\s+to|travel(?:l)?ed\\s+to|traveled\\s+to|stop(?:ped)?\\s+(?:at|in|by))\\s+(?:the\\s+)?")
    private val PREP = rx("\\b(?:in|around|near|within|at)\\s+(?:the\\s+)?")

    /** The words a region phrase stops at (time and filler words); the first word of a region is never one of these or a pronoun. */
    private val STOP = setOf(
        "near", "around", "within", "inside", "across", "into", "towards", "yesterday", "today", "tonight", "last", "this", "that", "these", "those", "past", "on", "during", "since", "before", "after", "over", "for", "from", "between", "and", "or", "in", "at", "to", "by", "with",
        "week", "weeks", "month", "months", "year", "years", "day", "days", "hour", "hours", "morning", "afternoon", "evening", "night", "noon", "midnight", "weekend", "weekends", "total", "all", "once", "again",
        "my", "our", "your", "his", "her", "their", "its", "it", "a", "an", "some", "any", "every", "each", "the", "there", "here", "ago", "then", "so", "far", "ever", "just", "also", "please", "now", "recently", "lately",
        "monday", "tuesday", "wednesday", "thursday", "friday", "saturday", "sunday", "mon", "tue", "tues", "wed", "thu", "thurs", "fri", "sat", "sun",
        "january", "february", "march", "april", "may", "june", "july", "august", "september", "october", "november", "december",
    )
    private const val MAX_WORDS = 4
    private const val MAX_REGION = 40

    /** Null when [question] is not a visited-places question. */
    fun parse(question: String, nowMs: Long, zone: ZoneId): VisitedAsk? {
        val q = question.lowercase(Locale.ROOT).replace('’', '\'').replace(Regex("\\s+"), " ").trim()
        if (q.isEmpty() || WHEN.matcher(q).find() || com.rokid.context.orchestration.ActionTriggers.matches(q) || COMMAND.matcher(q).find()) return null
        val hit = listOf(WHICH, PLACES_I, PLACES_VISITED, WHERE, DID_VISIT).any { it.matcher(q).find() }
        if (!hit) return null
        val window = TimeWindowRules.parse(question, nowMs, zone)
        val rest = window?.phrase?.takeIf { it.isNotBlank() }?.let { q.replace(it.lowercase(Locale.ROOT), " ") } ?: q
        return VisitedAsk(window, regionOf(rest))
    }

    /** The region phrase of [text] (a lower-cased question without its date words), or null. */
    internal fun regionOf(text: String): String? {
        for (p in listOf(OBJECT, PREP)) {
            val m = p.matcher(text)
            while (m.find()) words(text.substring(m.end()))?.let { return it }
        }
        return null
    }

    private fun words(tail: String): String? {
        val out = ArrayList<String>()
        for (raw in tail.split(' ')) {
            val w = raw.trim().trimEnd('?', '.', '!', ',', ';', ':').trimStart('"', '\'', '(')
            if (w.isEmpty() || !w[0].isLetter() || w.lowercase(Locale.ROOT) in STOP || out.size >= MAX_WORDS) break
            out += w
            if (raw.last() in "?.!,;:") break
        }
        return out.joinToString(" ").take(MAX_REGION).trim().takeIf { it.isNotEmpty() }
    }
}
