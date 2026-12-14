package com.rokid.context.work.frames.place

import android.content.Context
import com.rokid.context.memory.MemoryGraph
import com.rokid.context.memory.db.ContextDatabase
import com.rokid.context.memory.db.VisitedCites
import com.rokid.context.memory.moment.MomentId
import com.rokid.context.memory.place.PlaceEntity
import com.rokid.context.memory.place.PlacePack
import com.rokid.context.memory.place.UserPlace

/**
 * The production [VisitedData]: `context.db` for the card history, the saved Moment locations and the place links (each query already leaves out what a Forget tombstoned or deleted), the place pack for the seeded
 * places and the owner's named seed areas, and the pin list for the pins. Read only; nothing is fetched, logged or cached, so a Forget needs no hook here: a row that is gone is simply not read.
 */
class DbVisitedData(
    private val db: ContextDatabase,
    private val pack: () -> PlacePack?,
    /** The user's pins; an unreadable list gives none. */
    private val pinList: () -> List<UserPlace>,
) : VisitedData {
    override suspend fun cards(fromMs: Long, toMs: Long): List<VisitedCard> =
        db.placeCardLogDao().shownCardLogBetween(fromMs, toMs, CARD_LIMIT).map { VisitedCard(it.at, it.placeId, it.title, it.members?.split(',')?.filter { m -> m.isNotBlank() }.orEmpty(), it.kind, if (it.photoGone == 0) it.frameId else null, it.id) }

    override suspend fun moments(fromMs: Long, toMs: Long): List<VisitedMoment> =
        db.momentLocationDao().visitedLocated(fromMs, toMs, MOMENT_LIMIT).map { VisitedMoment(it.momentId, it.atMs, it.lat, it.lon, it.markLabelId != null, frameId = if (it.anchorKind == "FRAME") it.anchorId else null, markId = it.markLabelId) }

    override suspend fun links(fromMs: Long, toMs: Long): List<VisitedLink> =
        db.placeLinkDao().linksIn(fromMs, toMs, MOMENT_LIMIT).map { VisitedLink(it.placeId, it.atMs, it.anchorId) }

    override suspend fun pins(): List<KnownPlace> = pinList().map { KnownPlace(it.id, it.name, it.lat, it.lon, it.radiusM, it.parentId, user = true) }

    override suspend fun pinMoments(): Map<String, Long> {
        val out = HashMap<String, Long>()
        for (p in pinList()) {
            val id = p.momentId ?: continue
            val at = MomentId.startMs(id) ?: continue
            if (db.placeLinkDao().momentTombstoned(id) == 0) out[p.id] = at
        }
        return out
    }

    override suspend fun packAt(lat: Double, lon: Double): List<KnownPlace> =
        pack()?.sitesNear(lat, lon, maxGapM = 0.0, limit = PACK_NEAR)?.map(::known).orEmpty()

    override suspend fun packByIds(ids: List<String>): List<KnownPlace> =
        pack()?.placesByIds(ids.filter { !UserPlace.isUserId(it) })?.map(::known).orEmpty()

    override suspend fun areas(): List<VisitedArea> =
        pack()?.areas().orEmpty().mapNotNull { a -> a.name?.trim()?.takeIf { it.isNotEmpty() }?.let { VisitedArea("area:${a.blueZoneId}", it, a.south, a.west, a.north, a.east) } }

    override suspend fun stillLive(deps: Set<String>): Boolean {
        fun ids(prefix: String) = deps.filter { it.startsWith(prefix) }.map { it.removePrefix(prefix) }
        val cards = ids(VisitedCites.CARD); val locs = ids(VisitedCites.LOC); val pins = ids(VisitedCites.PIN); val links = ids(VisitedCites.LINK)
        if (cards.isNotEmpty() && cards.chunked(CHUNK).sumOf { db.placeCardLogDao().shownCardIdsAmong(it).size } != cards.size) return false
        if (locs.isNotEmpty() && db.momentLocationDao().of(locs).size != locs.size) return false
        if (pins.isNotEmpty()) { val live = pinList().map { it.id }.toSet(); if (pins.any { it !in live || it in PlaceGraph.removing }) return false } // a pin whose removal is in flight is already gone
        if (links.isNotEmpty()) { val linked = pinMoments(); if (links.any { l -> val pinId = l.substringBeforeLast('@'); linked[pinId]?.toString() != l.substringAfterLast('@', "") }) return false } // the pin's link was removed, changed or its Moment is gone
        return true
    }

    private fun known(p: PlaceEntity) = KnownPlace(p.id, p.name, p.lat, p.lon, p.radiusM, p.parentId, p.summary)

    companion object {
        private const val CARD_LIMIT = 500
        private const val MOMENT_LIMIT = 20_000
        private const val PACK_NEAR = 12
        private const val CHUNK = 500

        /** The list over the app's own stores. The pin list is read on the caller's thread (off Main). */
        fun forApp(context: Context): VisitedPlaces {
            val app = context.applicationContext
            return VisitedPlaces(DbVisitedData(MemoryGraph.get(app).db, { PlaceGraph.pack(app) }, { PlaceGraph.pins(app).let { s -> if (s.corrupt) emptyList() else s.pins() } }))
        }
    }
}
