package com.rokid.context.memory.db

import androidx.room.Query
import com.rokid.context.memory.forget.AskSourceStates
import com.rokid.context.memory.forget.ForgetService

/**
 * v1.11: the base of every DAO that deletes something a "which places did I visit" answer rests on (marks, saved Moment locations, place card rows, pin rows). Such an answer stores one typed id per source in its `sourcesJson`
 * dependencies ([VisitedCites]: `mark:`, `loc:`, `card:`, `pin:`, `link:`), and the deleting method calls [redactAsksCiting] in its OWN transaction, so the removal of ANY of them redacts the answer (the question stays, the row
 * says "answered from a forgotten fact", like every other redacted answer). A removal that is not a Forget (retention pruning) does not call it. Never opens a transaction itself: the caller's `@Transaction` method is the one.
 */
abstract class AskCiteRedactDao {
    @Query("UPDATE ask SET answer = :text, sourcesJson = '[]', redacted = 1, sourceStates = :states WHERE redacted = 0 AND instr(sourcesJson, :needle) > 0")
    protected abstract suspend fun redactAsksWith(needle: String, text: String, states: String): Int

    /** Redacts every unredacted answer that depends on one of [ids] (typed with [prefix]). Returns how many answers were redacted. */
    suspend fun redactAsksCiting(prefix: String, ids: Collection<String>): Int =
        ids.distinct().sumOf { redactAsksWith(VisitedCites.needle(prefix, it), ForgetService.REDACTED, AskSourceStates.forgotten()) }
}

/** The typed dependency ids of a visited-places answer (stored in the `dependsOn` part of `ask.sourcesJson`, never shown as a cited source). */
object VisitedCites {
    const val MARK = "mark:"
    const val LOC = "loc:"
    const val CARD = "card:"
    const val PIN = "pin:"
    /** A visit that rests only on a pin's linked Moment (id = the pin id): "Remove link" or a new link redacts it. */
    const val LINK = "link:"
    /** The quoted JSON string the stored array holds for [id]. */
    fun needle(prefix: String, id: String): String = "\"" + prefix + id + "\""
}
