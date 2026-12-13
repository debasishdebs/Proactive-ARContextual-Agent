package com.rokid.context.work.frames.place

import androidx.room.withTransaction
import com.rokid.context.memory.db.CardLabel
import com.rokid.context.memory.db.ContextDatabase
import com.rokid.context.memory.db.PlaceCardLogEntity
import com.rokid.context.memory.db.PlaceLinkEntity
import com.rokid.context.provenance.ProvenanceGate
import com.rokid.context.memory.place.CardDelivery
import com.rokid.context.memory.place.UserPlace
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong

/** What kind of card a history row records. */
/**
 * [MAYBE] (V2b): an offline guess card. [IMAGE] (layered confirmation): a Layer 1 accept, the photo matched a reference photo on the phone. [NO_MATCH]: an attempt that reached the candidate stage and showed nothing and
 * had no single nearby place to name. They live in the existing `kind` text column; no schema change.
 */
enum class HistoryKind { PHOTO, NEARBY, PIN, PIN_CLUSTER, TEXT, POSSIBLE, MAYBE, IMAGE, NO_MATCH }

/**
 * The authority an attempt acts under, captured at its START (before the frame, fix or pins are read): the durable `frame_forget_rev` (moved by every photo Forget, range Forget and Delete all), the wipe
 * generation and the Place Guide fence epoch. [PlaceCardHistory.add] refuses the row when any of them moved (v18, CH 6).
 */
data class HistoryAuthority(val rev: Long, val generation: Long, val fenceEpoch: Long) {
    companion object { /** Only for tests of the pure flow whose sink is a fake; a real history refuses it as soon as any Forget has run. */ val NONE = HistoryAuthority(0L, 0L, 0L) }
}

/**
 * One card event for the phone history. Holds no coordinates and no card line. [delivery] null = derived from the kind: POSSIBLE is never sent to the glasses
 * (`NOT_SENT_POSSIBLE`), everything else starts `PENDING` until the Hub reports it. [authority] is NOT optional: an unguarded add does not compile.
 */
data class PlaceHistoryEvent(
    val kind: HistoryKind,
    val placeId: String,
    val title: String,
    val members: List<String> = emptyList(),
    val frameId: String? = null,
    val cardId: String? = null,
    val confPct: Int? = null,
    val delivery: String? = null,
    val authority: HistoryAuthority,
    /** Developer IMPORT only: the ORIGINAL row id and time of a restored card (null = a new card: a fresh id and now). The same fences apply; the 90-day retention still prunes it. */
    val importedId: String? = null,
    val importedAt: Long? = null,
    /** Developer IMPORT only: asked INSIDE the add transaction (after the authority fences); false refuses the row (`reason=moment`), so a Moment Forget cannot land between the check and the write. */
    val momentGuard: (suspend () -> Boolean)? = null,
    /** v19: the per-attempt layer record (JSON, see [PlaceEval]); null = none (import of an older row, a test card). Written with the row. */
    val eval: String? = null,
    /** B3 loop guard: Layer 2 confirmed this place and Layer 1 scored it at or above a real floor, so this glance may become a REF link (set by the sampler only). */
    val glanceRef: Boolean = false,
)

/** The counts line of the label screen: how many rows carry each label and how many attempts showed a card. Counts only. */
data class LabelSummary(val right: Int, val wrong: Int, val notPlace: Int, val shown: Int)

/**
 * The phone-only place card history over `place_card_log` in `context.db` (Room v18). It is independent of the memory tiers: nudges and answers expire with SHORT 24 h and place memories with LONG 30 d, history
 * lives 90 days / 500 rows. One guarded writer ([add]), one reader ([recent] / [get] / [photoIds]). Every Forget source deletes or unlinks its rows INSIDE the transaction that deletes the photo, the range or
 * everything else, so no deletion is ever owed. Every failure is logged (a literal line) and swallowed: history never blocks a card. Log lines carry kinds, states and counts only, never a title, an id or a position.
 */
class PlaceCardHistory(
    private val db: ContextDatabase,
    private val clock: () -> Long = System::currentTimeMillis,
    private val log: (String) -> Unit = {},
    /** The Developer flag; OFF = no row is written. Deletions ignore it. */
    private val enabled: () -> Boolean = { true },
    private val newId: () -> String = { UUID.randomUUID().toString() },
    /** Is this user pin still active? Asked INSIDE the insert transaction. */
    private val pinActive: suspend (String) -> Boolean = { true },
    /** Pins whose removal is in flight ([PlaceGraph.savePins] step 2): an insert that names one is refused. In memory, ids only, never logged. */
    private val removing: Set<String> = emptySet(),
    private val generation: () -> Long = { 0L },
    private val fenceEpoch: () -> Long = { 0L },
) {
    /** Whether the history writes at all (the Developer flag); the import reports `history_off` instead of a silent refusal. */
    val isEnabled: Boolean get() = enabled()
    private val dao = db.placeCardLogDao()
    private val links = db.placeLinkDao()
    private val gate = ProvenanceGate(db)
    private val lastPruneDay = AtomicLong(-1)
    @Volatile private var opened = false

    private suspend fun <T> safe(what: String, fallback: T, body: suspend () -> T): T =
        try { body() } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (e: Exception) { log("place history $what failed"); fallback }

    /** The authority to act under: capture it at the START of an attempt, before anything is read. Throws when the database cannot be read (the attempt then writes no history). */
    suspend fun capture(): HistoryAuthority = HistoryAuthority(db.canvasSlice3Dao().frameForgetRev(), generation(), fenceEpoch())

    /**
     * Stores [e]; returns the row id, or null when the history is off, the write failed, or one of these no longer holds, all checked inside ONE `context.db` transaction (SQLite serialises it against every Forget):
     * `rev` (`frame_forget_rev` moved), `gen` (Delete all), `fence` (zone / switch / Forget fence), `frame` (the photo is forgotten; an expired photo is written with `photoGone = 1`), `pin` (a user pin it names is
     * being removed or gone). Prunes at most once a day, in the same transaction.
     */
    suspend fun add(e: PlaceHistoryEvent): String? {
        if (!enabled()) return null
        return safe("add", null as String?) {
            var count = 0
            val id = db.withTransaction {
                val a = e.authority
                val reason = when {
                    db.canvasSlice3Dao().frameForgetRev() != a.rev -> "rev"
                    generation() != a.generation -> "gen"
                    fenceEpoch() != a.fenceEpoch -> "fence"
                    else -> null
                }
                if (reason != null) { log("place history add refused reason=$reason"); return@withTransaction null }
                if (e.momentGuard != null && !e.momentGuard.invoke()) { log("place history add refused reason=moment"); return@withTransaction null }
                var photoGone = 0
                if (e.frameId != null) {
                    val ids = setOf(e.frameId)
                    if (gate.goneFrames(ids, requirePresent = false).isNotEmpty()) { // tombstoned: expired keeps the row (photo link gone), forgotten refuses it
                        if (gate.forgottenFrames(ids).isEmpty()) photoGone = 1 else { log("place history add refused reason=frame"); return@withTransaction null }
                    }
                }
                val pins = (listOf(e.placeId) + e.members).filter { UserPlace.isUserId(it) }.distinct()
                if (pins.any { it in removing || !pinActive(it) }) { log("place history add refused reason=pin"); return@withTransaction null }
                readyLine()
                val delivery = e.delivery ?: takeEarly(e.cardId) ?: if (e.kind == HistoryKind.POSSIBLE) CardDelivery.NOT_SENT_POSSIBLE else CardDelivery.PENDING // a held row carries its HELD_* token in [PlaceHistoryEvent.delivery]
                val row = PlaceCardLogEntity(
                    id = e.importedId ?: newId(), at = e.importedAt ?: clock(), placeId = e.placeId, title = e.title.take(TITLE_MAX), kind = e.kind.name,
                    members = e.members.takeIf { it.isNotEmpty() }?.joinToString(","), frameId = e.frameId, confPct = e.confPct?.coerceIn(0, 100),
                    cardId = e.cardId, delivery = delivery, photoGone = photoGone,
                    eval = e.eval?.takeIf { it.length <= PlaceEval.MAX_BYTES },
                )
                dao.put(row)
                linkMoment(e, photoGone)
                if (e.glanceRef) addRef(row, "signal") // loop guard, second signal: Layer 2 confirmed and Layer 1 at or above a real floor
                count = dao.cardLogCount()
                pruneNow(onlyOncePerDay = true)
                log("place history add kind=${e.kind.name} delivery=$delivery rows=$count")
                row.id
            }
            if (id != null) bump()
            id
        }
    }

    /**
     * Place object S1: a single-place card for a user pin links the pin to the Moment of its photo (`place_link`, INSERT OR IGNORE, role CARD), in the caller's transaction and so behind every fence the card row
     * passed. No link for a cluster card, a `wd:` or `osm:` place, a card with no photo, an expired photo or a Moment a Forget already tombstoned. Never throws for a bad time: no link is written then.
     */
    private suspend fun linkMoment(e: PlaceHistoryEvent, photoGone: Int) {
        val frame = e.frameId ?: return
        if (photoGone != 0 || e.members.isNotEmpty() || !UserPlace.isUserId(e.placeId)) return
        val at = links.capturedAtOf(frame) ?: return
        val moment = try { com.rokid.context.memory.moment.MomentId.ofMs(at) } catch (_: IllegalArgumentException) { return }
        if (links.momentTombstoned(moment) != 0) return
        links.insertIfAbsent(PlaceLinkEntity(e.placeId, moment, Math.floorDiv(at, 1000L) * 1000L, frame, ROLE_CARD, clock()))
    }

    /**
     * B3 loop guard (design D14): [row]'s Moment becomes an extra reference photo of its place by a `place_link` row with role `REF` (a pin that already has a CARD link for the Moment gets `CARD_REF`, restored to CARD when
     * the REF goes). Only a single place with a live Moment (the photo present and not tombstoned, not expired), at most [REF_CAP] per place (the oldest goes first). Runs inside the caller's transaction. Returns whether a link was written.
     */
    private suspend fun addRef(row: PlaceCardLogEntity, why: String): Boolean {
        val frame = row.frameId ?: return false
        if (row.photoGone != 0 || row.members != null || row.placeId == NO_PLACE || row.kind == HistoryKind.NO_MATCH.name) return false
        if (gate.goneFrames(setOf(frame), requirePresent = true).isNotEmpty()) return false
        val at = links.capturedAtOf(frame) ?: return false
        val moment = try { com.rokid.context.memory.moment.MomentId.ofMs(at) } catch (_: IllegalArgumentException) { return false }
        if (links.momentTombstoned(moment) != 0) return false
        when (links.roleOf(row.placeId, moment)) {
            null -> links.insertIfAbsent(PlaceLinkEntity(row.placeId, moment, Math.floorDiv(at, 1000L) * 1000L, frame, ROLE_REF, clock()))
            ROLE_CARD -> { links.setRole(row.placeId, moment, ROLE_CARD_REF); links.setAnchor(row.placeId, moment, frame) } // the reference photo is the one the owner approved, not the card's unchecked frame
            else -> { links.setAnchor(row.placeId, moment, frame); return true } // already a reference: it now points at this approved frame
        }
        val all = links.refLinksOf(row.placeId)
        if (all.size > REF_CAP) all.filter { it.momentId != moment }.take(all.size - REF_CAP).forEach { dropRefLink(it) } // the protected Moment is excluded BEFORE the oldest slice is taken
        log("place history ref added why=$why")
        return true
    }

    private suspend fun dropRefLink(l: PlaceLinkEntity) { if (l.role == ROLE_CARD_REF) links.setRole(l.placeId, l.momentId, ROLE_CARD) else links.deleteRefLink(l.placeId, l.momentId) }

    /** The label was removed or changed away from RIGHT: the REF of this row's Moment goes, unless another RIGHT row of the same place and Moment still holds it. */
    private suspend fun dropRef(row: PlaceCardLogEntity) {
        val frame = row.frameId ?: return
        val at = links.capturedAtOf(frame) ?: return
        val moment = try { com.rokid.context.memory.moment.MomentId.ofMs(at) } catch (_: IllegalArgumentException) { return }
        val stillRight = dao.rightFramesOf(row.placeId).firstOrNull { f -> f != frame && links.capturedAtOf(f)?.let { t -> try { com.rokid.context.memory.moment.MomentId.ofMs(t) == moment } catch (_: IllegalArgumentException) { false } } == true }
        if (stillRight != null) { // another approved frame of the Moment keeps the reference; it must not stay pointed at the frame that just lost its approval
            if (links.refLinksOf(row.placeId).any { it.momentId == moment && it.anchorId == frame }) links.setAnchor(row.placeId, moment, stillRight)
            return
        }
        links.refLinksOf(row.placeId).firstOrNull { it.momentId == moment }?.let { dropRefLink(it); log("place history ref dropped") }
    }

    /**
     * The owner's one-tap label of a history row: [label] is one of [CardLabel] or null to clear it. ONE transaction: the label and its time, and the REF link of the loop guard (RIGHT on a row whose Moment is live adds
     * it; changing or clearing the label drops it; WRONG and NOT_A_PLACE never make a reference). Returns false for an unknown label or a row that is gone (a Forget deleted it). Nothing is logged but a count line.
     */
    suspend fun setLabel(id: String, label: String?): Boolean {
        if (label != null && label !in CardLabel.ALL) return false
        return safe("label", false) {
            val ok = db.withTransaction {
                val row = dao.cardLog(id) ?: return@withTransaction false
                if (dao.setCardLabel(id, label, if (label == null) null else clock()) == 0) return@withTransaction false
                if (label == CardLabel.RIGHT) addRef(row, "label") else if (label != null || row.label == CardLabel.RIGHT) dropRef(row) // WRONG / NOT_A_PLACE never leave a reference (also one the L2 + L1 signal made); clearing only undoes a RIGHT
                true
            }
            if (ok) { bump(); log("place history label set=${label ?: "none"}") }
            ok
        }
    }

    /** Counts for the label line: right, wrong, not a place, and how many attempts showed a card. */
    suspend fun labelSummary(): LabelSummary = safe("read", LabelSummary(0, 0, 0, 0)) {
        LabelSummary(dao.cardLabelCount(CardLabel.RIGHT), dao.cardLabelCount(CardLabel.WRONG), dao.cardLabelCount(CardLabel.NOT_A_PLACE), dao.shownCount())
    }

    /** B3: the frame ids (anchors) of the live REF links of [placeIds], oldest first. The matcher reads their stored vectors as extra OWN references. */
    suspend fun refFrames(placeIds: Collection<String>): Map<String, List<String>> = if (placeIds.isEmpty()) emptyMap() else safe("read", emptyMap()) {
        placeIds.distinct().chunked(500).flatMap { links.refLinks(it) }.groupBy({ it.placeId }, { it.anchorId })
    }

    /** Place object S2: the Moment ids a pin is linked to by cards (for the delete confirmation's count). */
    suspend fun linkedMomentIds(pinId: String): List<String> = links.momentIdsOf(pinId)

    /**
     * "Add another photo" on a pin (Settings > Place Guide): the owner's pick of a Moment becomes one more reference photo of the pin, a `place_link` row with role REF (a Moment the pin already has as a CARD link becomes
     * CARD_REF). The photo checks already read these rows beside the pin's own Moment, so a second angle needs nothing else. At most [REF_CAP] extra photos; a manual add never drops an older one (the owner chose them): FULL
     * says so. A Forgotten, tombstoned or photo-less Moment is GONE. Ids only, never logged with a value.
     */
    suspend fun addManualRef(pinId: String, momentId: String): ExtraRefOutcome = safe("manual ref", ExtraRefOutcome(ExtraRef.GONE, 0)) {
        if (!UserPlace.isUserId(pinId)) return@safe ExtraRefOutcome(ExtraRef.NOT_A_PIN, 0)
        // ONE transaction: the checks, the cap and the write cannot interleave with a second add or with a Forget (Room serialises writers); a pin's removal enters `removing` BEFORE its rows are deleted, so a check made in here sees it
        val out = db.withTransaction {
            if (!pinActive(pinId) || pinId in removing) return@withTransaction ExtraRefOutcome(ExtraRef.NOT_A_PIN, 0)
            suspend fun count() = links.refLinksOf(pinId).size
            val frame = db.momentDao().photoFrameOf(momentId)?.id ?: return@withTransaction ExtraRefOutcome(ExtraRef.GONE, count())
            if (links.momentTombstoned(momentId) != 0 || gate.goneFrames(setOf(frame), requirePresent = true).isNotEmpty()) return@withTransaction ExtraRefOutcome(ExtraRef.GONE, count())
            val at = links.capturedAtOf(frame) ?: db.momentDao().frameTs(frame) ?: return@withTransaction ExtraRefOutcome(ExtraRef.GONE, count()) // an imported photo may have no capture time: its own time stands in
            val have = count()
            when (links.roleOf(pinId, momentId)) {
                null -> if (have >= REF_CAP) ExtraRefOutcome(ExtraRef.FULL, have)
                    else if (links.insertIfAbsent(PlaceLinkEntity(pinId, momentId, Math.floorDiv(at, 1000L) * 1000L, frame, ROLE_REF, clock())) < 0) ExtraRefOutcome(ExtraRef.ALREADY, have)
                    else ExtraRefOutcome(ExtraRef.ADDED, have + 1)
                ROLE_CARD -> if (have >= REF_CAP) ExtraRefOutcome(ExtraRef.FULL, have)
                    else if (links.setRole(pinId, momentId, ROLE_CARD_REF) < 1) ExtraRefOutcome(ExtraRef.GONE, have)
                    else { links.setAnchor(pinId, momentId, frame); ExtraRefOutcome(ExtraRef.ADDED, have + 1) }
                else -> ExtraRefOutcome(ExtraRef.ALREADY, have)
            }
        }
        if (out.result == ExtraRef.ADDED) notifyChanged()
        out
    }

    /**
     * The rows of removed pins and the cluster rows that list them: ONE transaction, run by [PlaceGraph.savePins] BEFORE the pin store is written. Throws when it fails (the caller then refuses the pin removal).
     */
    suspend fun deletePins(pinIds: Collection<String>): Int {
        if (pinIds.isEmpty()) return 0
        val n = db.withTransaction { links.deleteLinksForPlaces(pinIds.distinct()); dao.deleteCardLogForPins(pinIds.distinct()) }
        log("place history pin removed=$n"); bump()
        return n
    }

    /**
     * Sets the delivery state of the row of [cardId] (a card the Hub sent): one UPDATE, so a row a Forget deleted is never brought back. The Hub can report a card before the sampler has written its row (publish
     * comes first): the state is then remembered (bounded, in memory, ids only) and used by the guarded [add] for that [cardId].
     */
    suspend fun markDelivery(cardId: String, state: String): Boolean = if (!enabled()) false else safe("mark", false) {
        val ok = dao.setCardDelivery(cardId, state) > 0
        if (!ok) remember(cardId, state) else bump()
        ok
    }

    /** Sets [state] only when the row is still PENDING (the Hub's expiry or replacement path). Remembered like [markDelivery] when no row exists yet. */
    suspend fun markIfPending(cardId: String, state: String): Boolean = if (!enabled()) false else safe("mark", false) {
        val ok = dao.setCardDeliveryIfPending(cardId, state) > 0
        if (!ok && dao.cardLogByCard(cardId) == null) remember(cardId, state)
        if (ok) bump()
        ok
    }

    private val early = object : LinkedHashMap<String, String>() { override fun removeEldestEntry(e: MutableMap.MutableEntry<String, String>?) = size > EARLY_MAX }
    private fun remember(cardId: String, state: String) { synchronized(early) { early[cardId] = state } }
    private fun takeEarly(cardId: String?): String? = cardId?.let { synchronized(early) { early.remove(it) } }

    suspend fun recent(limit: Int = MAX_ROWS): List<PlaceCardLogEntity> = safe("read", emptyList()) { dao.recentCardLog(limit.coerceIn(1, MAX_ROWS)) }
    suspend fun get(id: String): PlaceCardLogEntity? = safe("read", null as PlaceCardLogEntity?) { dao.cardLog(id) }
    suspend fun delete(id: String): Boolean = safe("delete", false) { (dao.deleteCardLog(id) > 0).also { if (it) bump() } }

    /** Rows since [sinceMs] (wall clock), newest first: seeds the in-memory dedupe and visits at process start. */
    suspend fun seedRecent(sinceMs: Long): List<PlaceCardLogEntity> = safe("read", emptyList()) { dao.cardLogSince(sinceMs) }

    /** Deletes rows older than 90 days and keeps the newest 500. [onlyOncePerDay] makes a second call the same day a no-op. */
    suspend fun prune(onlyOncePerDay: Boolean = false): Int = safe("prune", 0) { db.withTransaction { pruneNow(onlyOncePerDay) }.also { if (it > 0) bump() } }

    private suspend fun pruneNow(onlyOncePerDay: Boolean): Int {
        val today = clock() / DAY_MS
        if (onlyOncePerDay && lastPruneDay.get() == today) return 0
        lastPruneDay.set(today)
        val removed = dao.deleteCardLogBefore(clock() - RETAIN_MS) + dao.trimCardLogTo(MAX_ROWS)
        if (removed > 0) log("place history prune removed=$removed")
        return removed
    }

    /** Quota eviction (K6): the photos the history names. Throws when the database cannot be read (the caller then evicts nothing: fail closed). */
    suspend fun photoIds(): List<String> = dao.cardLogFrameIds()

    private suspend fun readyLine() { if (!opened) { opened = true; log("place history ready rows=${dao.cardLogCount()}") } }

    private fun bump() { _changes.value = _changes.value + 1 }

    companion object {
        private val _changes = MutableStateFlow(0L)
        /**
         * Process-wide change counter: bumped after every committed write of this class (add, delivery update, delete, prune, pin removal). Event-driven UIs (the Place Guide list, Home's "Last place card")
         * collect it instead of polling; a new collector gets the current value at once, which doubles as the refresh on resume. A Forget deletes inside its own transaction and does not bump it: the
         * Forget listeners refresh the screens.
         */
        val changes: StateFlow<Long> get() = _changes
        /** Tells the screens to re-read (a Forget deleted rows inside its own transaction). */
        fun notifyChanged() { _changes.value = _changes.value + 1 }
        const val ROLE_REF = "REF"
        const val ROLE_CARD = "CARD"
        const val ROLE_CARD_REF = "CARD_REF"
        /** At most this many REF links per place; the oldest is dropped first. */
        const val REF_CAP = 5
        private const val NO_PLACE = "none"
        const val TITLE_MAX = 80
        const val MAX_ROWS = 500
        const val RETAIN_MS = 90L * 24 * 3_600_000
        private const val DAY_MS = 24L * 3_600_000
        private const val EARLY_MAX = 32
    }
}

/** What "Add another photo" did: [count] = the pin's extra reference photos after the call. */
enum class ExtraRef { ADDED, ALREADY, FULL, GONE, NOT_A_PIN }
data class ExtraRefOutcome(val result: ExtraRef, val count: Int)
