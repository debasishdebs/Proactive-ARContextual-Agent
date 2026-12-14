package com.rokid.context.work.frames.place

import com.rokid.context.memory.db.VisitedCites
import com.rokid.context.memory.place.Geo
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/** Why a place is in the visited list. [CARD]: a card was shown for it. [MOMENT]: a Moment was saved at it (or a card linked a Moment to it). [MARK]: a Moment the user marked was there. [PIN]: it is one of the user's pins. [SEED]: it is a pack (seeded or fetched) place. */
enum class VisitWhy(val words: String) { CARD("card shown"), MOMENT("moment there"), MARK("marked"), PIN("your pin"), SEED("seeded place") }

/** A place the list can name: a user pin (`user:`), a pack place, or the owner-named seed area an unplaced Moment falls in ([area]). [parentId] is the pack site it hangs under. Never holds a user's own text beyond the pin's name. */
data class KnownPlace(
    val id: String, val name: String, val lat: Double, val lon: Double, val radiusM: Int, val parentId: String? = null,
    val summary: String = "", val user: Boolean = false, val area: Boolean = false,
)

/** A seed area the owner named (`area.name`) and its box: the only region data the pack carries besides place names, parent sites and descriptions. */
data class VisitedArea(val id: String, val name: String, val south: Double, val west: Double, val north: Double, val east: Double) {
    fun contains(lat: Double, lon: Double) = lat in south..north && lon in west..east
}

/** A card that was shown (the history rows of the window, already filtered to shown ones). [members] = the cluster's places. [frameId] = its photo (null when the photo is gone or there was none). */
data class VisitedCard(val at: Long, val placeId: String, val title: String, val members: List<String>, val kind: String, val frameId: String? = null, val id: String = "")

/** A Moment with a saved location, live (the reader already left out forgotten ones). [marked] = the user marked it. [frameId] = the photo that anchors it; [markId] = the user's mark on it (the mark itself, or a mark on its photo); both for the Forget fence of the answer. */
data class VisitedMoment(val momentId: String, val at: Long, val lat: Double, val lon: Double, val marked: Boolean, val frameId: String? = null, val markId: String? = null)

/** A pointer from a place to a Moment of the window (a card's link, or an extra reference photo). [frameId] = the photo the link was made from. */
data class VisitedLink(val placeId: String, val at: Long, val frameId: String? = null)

/**
 * Everything the aggregator reads, as plain values: the production reader is [DbVisitedData] (context.db, the pack, the pin list); tests pass fakes. Every method is read only and returns only what is still live: a
 * forgotten card, Moment or pin never comes back from here.
 */
interface VisitedData {
    suspend fun cards(fromMs: Long, toMs: Long): List<VisitedCard>
    suspend fun moments(fromMs: Long, toMs: Long): List<VisitedMoment>
    suspend fun links(fromMs: Long, toMs: Long): List<VisitedLink>
    /** The user's pins (an unreadable list gives none). */
    suspend fun pins(): List<KnownPlace>
    /** The time of each pin's reference Moment that is still live, by pin id. */
    suspend fun pinMoments(): Map<String, Long>
    /** The pack places (never pins) that contain the point, nearest edge first. */
    suspend fun packAt(lat: Double, lon: Double): List<KnownPlace>
    suspend fun packByIds(ids: List<String>): List<KnownPlace>
    suspend fun areas(): List<VisitedArea>
    /** Whether every typed dependency in [deps] still exists (cards, saved locations, pins; marks are fenced by the answer's own mark check). Default: yes. */
    suspend fun stillLive(deps: Set<String>): Boolean = true
}

/** One place of the list. [visits]: separate stays (events more than [VisitedPlaces.VISIT_GAP_MS] apart count as another). */
data class VisitedPlace(val id: String, val name: String, val firstAt: Long, val lastAt: Long, val visits: Int, val why: Set<VisitWhy>)

/**
 * [unplaced]: located Moments of the window that matched no known place and no named seed area (counted, never named). [frameIds] / [markIds]: the photos and marks the listed places rest on (ids only), so the Ask
 * can fence its answer against a Forget of any of them.
 */
data class VisitedResult(
    val places: List<VisitedPlace>, val unplaced: Int, val frameIds: Set<String> = emptySet(), val markIds: Set<String> = emptySet(),
    /** Every other source the list rests on, typed ([com.rokid.context.memory.db.VisitedCites]: `card:`, `loc:`, `pin:`, `mark:`): the answer stores them as dependencies and is redacted when ANY is removed. */
    val deps: Set<String> = emptySet(),
) {
    val isEmpty: Boolean get() = places.isEmpty()
}

/** What the Ask route calls: the window as asked (half-open, `[fromMs, toMs)`) and an optional region phrase. */
fun interface VisitedList {
    suspend fun list(fromMs: Long, toMs: Long, region: String?): VisitedResult
    /** Whether every typed dependency in [deps] (a [VisitedResult.deps] set) still exists; asked inside the answer's commit. Default: yes (a fake list). */
    suspend fun stillLive(deps: Set<String>): Boolean = true
}

/**
 * "Which places did I visit": ONE visited-places history over the card history, the saved Moment locations (marks included), the pins and their linked Moments, and the pack (the seeded places). A place that
 * several sources name is ONE entry with every reason. Pure: no Android, no I/O beyond [VisitedData]; nothing is logged and no coordinate leaves it.
 *
 * A Moment's place is the nearest known place (pins and pack together, by distance to its centre) whose radius contains it; a Moment outside every radius is not attributed (it is counted in [VisitedResult.unplaced], or
 * listed under the owner's seed-area name when it falls inside a named one). A name is never invented. A region phrase keeps a place whose name, an ancestor site's name, its description or the name of the seed
 * area it lies in contains the phrase as whole words: the pack has no admin-region field, so a region the data does not name finds nothing.
 */
class VisitedPlaces(private val data: VisitedData) : VisitedList {
    override suspend fun stillLive(deps: Set<String>): Boolean = data.stillLive(deps)

    private class Ev(val at: Long, val why: VisitWhy, val frame: String? = null, val mark: String? = null, val dep: String? = null)

    override suspend fun list(fromMs: Long, toMs: Long, region: String?): VisitedResult {
        if (toMs <= fromMs) return VisitedResult(emptyList(), 0)
        val pins = data.pins().associateBy { it.id }
        val areas = data.areas()
        val events = HashMap<String, MutableList<Ev>>()
        val known = HashMap<String, KnownPlace>().apply { putAll(pins) }
        fun add(id: String, at: Long, why: VisitWhy, frame: String? = null, mark: String? = null, dep: String? = null) { events.getOrPut(id) { ArrayList() } += Ev(at, why, frame, mark, dep) }

        val cards = data.cards(fromMs, toMs)
        val links = data.links(fromMs, toMs)
        // the pack places the cards and links name (a pin is read from the pin list, so a pin that is gone is simply unknown here)
        val wanted = (cards.flatMap { listOf(it.placeId) + it.members } + links.map { it.placeId }).filter { it.isNotBlank() && it != NO_PLACE && it !in known && !it.startsWith(USER) }.distinct()
        if (wanted.isNotEmpty()) data.packByIds(wanted).forEach { known[it.id] = it }

        for (c in cards) {
            val ids = (if (c.members.isEmpty()) listOf(c.placeId) else c.members).filter { it != NO_PLACE && it.isNotBlank() }
            for (id in ids) {
                val p = known[id]
                if (p != null) add(id, c.at, VisitWhy.CARD, c.frameId, dep = card(c))
                else if (c.members.isEmpty() && !id.startsWith(USER) && c.title.isNotBlank()) { // a pack place that was evicted: the card's own title still names it
                    known.getOrPut(id) { KnownPlace(id, c.title, 0.0, 0.0, 0) }; add(id, c.at, VisitWhy.CARD, c.frameId, dep = card(c))
                }
            }
        }
        for (l in links) if (known[l.placeId] != null) add(l.placeId, l.at, VisitWhy.MOMENT, l.frameId)
        for ((pinId, at) in data.pinMoments()) if (at >= fromMs && at < toMs && pins[pinId] != null) add(pinId, at, VisitWhy.MOMENT, dep = VisitedCites.LINK + pinId + "@" + at)

        var unplaced = 0
        for (m in data.moments(fromMs, toMs)) {
            val place = nearest(m, pins.values, data.packAt(m.lat, m.lon))
            if (place != null) {
                known.getOrPut(place.id) { place }
                add(place.id, m.at, if (m.marked) VisitWhy.MARK else VisitWhy.MOMENT, m.frameId, m.markId, VisitedCites.LOC + m.momentId)
                continue
            }
            val area = areas.firstOrNull { it.contains(m.lat, m.lon) }
            if (area == null) { unplaced++; continue }
            known.getOrPut(area.id) { KnownPlace(area.id, area.name, 0.0, 0.0, 0, area = true) }
            add(area.id, m.at, if (m.marked) VisitWhy.MARK else VisitWhy.MOMENT, m.frameId, m.markId, VisitedCites.LOC + m.momentId)
        }

        val keep = if (region.isNullOrBlank()) events.keys else matching(events.keys, known, areas, region)
        val used = HashSet<Ev>()
        val pinDeps = HashSet<String>()
        val places = keep.mapNotNull { id ->
            val p = known[id] ?: return@mapNotNull null
            val evs = events[id].orEmpty().sortedBy { it.at }
            if (p.name.isBlank() || evs.isEmpty()) return@mapNotNull null
            used += evs
            if (p.user) pinDeps += VisitedCites.PIN + id
            val why = evs.map { it.why }.toMutableSet().also { if (p.user) it += VisitWhy.PIN else if (!p.area) it += VisitWhy.SEED }
            VisitedPlace(id, p.name, evs.first().at, evs.last().at, visitsOf(evs.map { it.at }), why)
        }.sortedWith(compareBy({ it.firstAt }, { it.name.lowercase(Locale.ROOT) }, { it.id })).take(MAX_PLACES)
        return VisitedResult(places, unplaced, used.mapNotNull { it.frame }.toSet(), used.mapNotNull { it.mark }.toSet(), used.mapNotNull { it.dep }.toSet() + used.mapNotNull { it.mark }.map { VisitedCites.MARK + it } + pinDeps)
    }

    private fun card(c: VisitedCard): String? = c.id.takeIf { it.isNotEmpty() }?.let { VisitedCites.CARD + it }

    /** The known place whose radius contains [m] and whose centre is nearest (a small place inside a big site wins over the site); a pin wins a tie. [pack] is what the pack holds at the point. */
    private fun nearest(m: VisitedMoment, pins: Collection<KnownPlace>, pack: List<KnownPlace>): KnownPlace? =
        (pins + pack).map { it to Geo.distanceM(m.lat, m.lon, it.lat, it.lon) }.filter { it.second <= it.first.radiusM }
            .minWithOrNull(compareBy({ it.second }, { if (it.first.user) 0 else 1 }, { it.first.id }))?.first

    private suspend fun matching(ids: Set<String>, known: Map<String, KnownPlace>, areas: List<VisitedArea>, region: String): List<String> {
        val rx = wordsRegex(region) ?: return emptyList()
        val sites = HashMap<String, KnownPlace>()
        var level = ids.mapNotNull { known[it]?.parentId }.filter { it !in known }.distinct()
        var depth = 0
        while (level.isNotEmpty() && depth++ < MAX_DEPTH) {
            val got = data.packByIds(level).filter { it.id !in sites }
            got.forEach { sites[it.id] = it }
            level = got.mapNotNull { it.parentId }.filter { it !in known && it !in sites }.distinct()
        }
        val byId = known + sites
        fun hits(p: KnownPlace) = rx.containsMatchIn(p.name) || (!p.user && rx.containsMatchIn(p.summary))
        val namedAreas = areas.filter { rx.containsMatchIn(it.name) }
        return ids.filter { id ->
            val p = known[id] ?: return@filter false
            if (hits(p)) return@filter true
            if (p.area) return@filter false
            var up = p.parentId; var d = 0
            while (up != null && d++ < MAX_DEPTH) { val a = byId[up] ?: break; if (rx.containsMatchIn(a.name)) return@filter true; up = a.parentId }
            p.radiusM > 0 && namedAreas.any { it.contains(p.lat, p.lon) }
        }
    }

    companion object {
        const val VISIT_GAP_MS = 2L * 3_600_000
        const val MAX_PLACES = 40
        private const val MAX_DEPTH = 4
        private const val NO_PLACE = "none"
        private const val USER = "user:"

        /** Whole-word, case-insensitive match of [phrase] (letters and digits are word characters); null for a phrase with none. */
        fun wordsRegex(phrase: String): Regex? {
            val words = phrase.lowercase(Locale.ROOT).split(Regex("[^\\p{L}\\p{N}]+")).filter { it.isNotEmpty() }
            if (words.isEmpty()) return null
            return Regex("(?<![\\p{L}\\p{N}])" + words.joinToString("[^\\p{L}\\p{N}]+") { Regex.escape(it) } + "(?![\\p{L}\\p{N}])", RegexOption.IGNORE_CASE)
        }

        /** Stays: times sorted, a new stay starts after a gap of more than [VISIT_GAP_MS]. */
        fun visitsOf(times: List<Long>): Int {
            val t = times.sorted()
            if (t.isEmpty()) return 0
            return 1 + t.zipWithNext().count { (a, b) -> b - a > VISIT_GAP_MS }
        }

        private val DAY: DateTimeFormatter = DateTimeFormatter.ofPattern("EEE d MMM yyyy", Locale.US)
        private val HM: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm", Locale.US)

        private fun whenText(p: VisitedPlace, zone: ZoneId): String {
            val a = Instant.ofEpochMilli(p.firstAt).atZone(zone); val b = Instant.ofEpochMilli(p.lastAt).atZone(zone)
            val first = "${DAY.format(a)} ${HM.format(a)}"
            return when {
                p.firstAt == p.lastAt || (a.toLocalDate() == b.toLocalDate() && HM.format(a) == HM.format(b)) -> first
                a.toLocalDate() == b.toLocalDate() -> "$first-${HM.format(b)}"
                else -> "$first - ${DAY.format(b)} ${HM.format(b)}"
            }
        }

        /** One line per place for the answer prompt and the list view: `Name · when · N visits · why`. No coordinate, no id. */
        fun line(p: VisitedPlace, zone: ZoneId): String =
            "${p.name} · ${whenText(p, zone)} · ${p.visits} visit${if (p.visits == 1) "" else "s"} · ${p.why.sortedBy { it.ordinal }.joinToString(", ") { it.words }}"

        fun lines(r: VisitedResult, zone: ZoneId): List<String> = r.places.map { line(it, zone) }
    }
}
