package com.rokid.context.work.frames.place

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneOffset

/** The visited-places aggregator over fakes (no database): one entry per place with every reason, the region filter, Forget (the reader no longer returns it), the window edges and the radius rule. */
class VisitedPlacesTest {
    private val h = 3_600_000L
    private val day = 24 * h

    /** A fake reader that honours the half-open window like the real queries do. */
    private class Fake(
        var cards: List<VisitedCard> = emptyList(), var moments: List<VisitedMoment> = emptyList(), var links: List<VisitedLink> = emptyList(),
        var pins: List<KnownPlace> = emptyList(), var pinMoments: Map<String, Long> = emptyMap(), var pack: List<KnownPlace> = emptyList(), var areas: List<VisitedArea> = emptyList(),
    ) : VisitedData {
        override suspend fun cards(fromMs: Long, toMs: Long) = cards.filter { it.at >= fromMs && it.at < toMs }
        override suspend fun moments(fromMs: Long, toMs: Long) = moments.filter { it.at >= fromMs && it.at < toMs }
        override suspend fun links(fromMs: Long, toMs: Long) = links.filter { it.at >= fromMs && it.at < toMs }
        override suspend fun pins() = pins
        override suspend fun pinMoments() = pinMoments
        override suspend fun packAt(lat: Double, lon: Double) = pack.filter { com.rokid.context.memory.place.Geo.distanceM(lat, lon, it.lat, it.lon) <= it.radiusM }
        override suspend fun packByIds(ids: List<String>) = pack.filter { it.id in ids }
        override suspend fun areas() = areas
    }

    private val temple = KnownPlace("wd:Q1", "Rumtek Monastery", 27.30, 88.54, 100, parentId = "wd:Q9", summary = "A gompa near Gangtok in Sikkim, India.")
    private val site = KnownPlace("wd:Q9", "East Sikkim District", 27.33, 88.61, 1500)
    private val pinA = KnownPlace("user:11111111-1111-1111-1111-111111111111", "Asha's Cafe", 12.97, 77.59, 60, user = true)
    private fun moment(id: String, at: Long, lat: Double, lon: Double, marked: Boolean = false) = VisitedMoment(id, at, lat, lon, marked, frameId = "f-$id")

    private fun list(d: Fake, from: Long = 0, to: Long = 100 * day, region: String? = null) = runBlocking { VisitedPlaces(d).list(from, to, region) }

    @Test fun cardMomentMarkAndSeedOfOnePlaceAreOneEntryWithAllReasons() {
        val d = Fake(
            cards = listOf(VisitedCard(10 * h, "wd:Q1", "Rumtek Monastery", emptyList(), "PHOTO", "f-card")), pack = listOf(temple),
            moments = listOf(moment("a", 10 * h + 600_000, 27.3001, 88.5401), moment("b", 11 * h, 27.3002, 88.5402, marked = true)),
        )
        val r = list(d)
        val p = r.places.single()
        assertEquals("Rumtek Monastery", p.name)
        assertEquals(setOf(VisitWhy.CARD, VisitWhy.MOMENT, VisitWhy.MARK, VisitWhy.SEED), p.why)
        assertEquals(10 * h, p.firstAt); assertEquals(11 * h, p.lastAt); assertEquals("events within 2 h are one visit", 1, p.visits)
        assertEquals(setOf("f-card", "f-a", "f-b"), r.frameIds)
    }

    @Test fun aPinGetsItsCardItsReferenceMomentAndItsMarkedMomentAsOneEntry() {
        val d = Fake(
            pins = listOf(pinA), pinMoments = mapOf(pinA.id to 5 * h),
            cards = listOf(VisitedCard(6 * h, pinA.id, "Asha's Cafe", emptyList(), "PIN")),
            moments = listOf(moment("m", 30 * h, 12.9701, 77.5901, marked = true)), links = listOf(VisitedLink(pinA.id, 7 * h, "f-link")),
        )
        val p = list(d).places.single()
        assertEquals(setOf(VisitWhy.CARD, VisitWhy.MOMENT, VisitWhy.MARK, VisitWhy.PIN), p.why)
        assertEquals(5 * h, p.firstAt); assertEquals(30 * h, p.lastAt); assertEquals("a stay at 5-7 h and another at 30 h", 2, p.visits)
    }

    @Test fun aMomentGoesToTheNearestCentreWhoseRadiusHoldsItAndAPinWinsATie() {
        val sameCentre = temple.copy(id = "wd:Q2", name = "Near", lat = 12.97, lon = 77.59, radiusM = 60)
        assertEquals("Asha's Cafe", list(Fake(pins = listOf(pinA), pack = listOf(sameCentre), moments = listOf(moment("a", h, 12.97, 77.59)))).places.single().name)
        // a small place inside a big site: the point is 10 m from the cafe's centre and 80 m from the site's, both radii hold it
        val site = temple.copy(id = "wd:Q3", name = "Big Site", lat = 12.9707, lon = 77.59, radiusM = 250)
        assertEquals("Asha's Cafe", list(Fake(pins = listOf(pinA), pack = listOf(site), moments = listOf(moment("a", h, 12.9701, 77.59)))).places.single().name)
        assertEquals("a pack place is named when no pin holds the point", "Big Site", list(Fake(pins = listOf(pinA), pack = listOf(site), moments = listOf(moment("a", h, 12.9707, 77.59)))).places.single().name)
    }

    @Test fun aMomentOutsideEveryRadiusIsCountedNotNamedUnlessItLiesInANamedSeedArea() {
        val away = moment("far", h, 27.40, 88.54) // ~11 km from the place
        val r = list(Fake(pack = listOf(temple), moments = listOf(away)))
        assertTrue(r.isEmpty); assertEquals(1, r.unplaced)
        val area = VisitedArea("area:z1", "Sikkim trip", 27.0, 88.0, 28.0, 89.0)
        val named = list(Fake(pack = listOf(temple), moments = listOf(away), areas = listOf(area)))
        assertEquals("Sikkim trip", named.places.single().name); assertEquals(0, named.unplaced)
        assertEquals(setOf(VisitWhy.MOMENT), named.places.single().why)
        assertEquals("a Moment of an unnamed place never gets an invented name", 1, list(Fake(moments = listOf(away))).unplaced)
    }

    @Test fun theWindowIsHalfOpenAtBothEdges() {
        val d = Fake(
            pins = listOf(pinA), pinMoments = mapOf(pinA.id to 10 * h),
            cards = listOf(VisitedCard(10 * h, "wd:Q1", "T", emptyList(), "PHOTO"), VisitedCard(20 * h, "wd:Q1", "T", emptyList(), "PHOTO")), pack = listOf(temple),
        )
        assertEquals("from is inside, to is outside", setOf("Rumtek Monastery", "Asha's Cafe"), list(d, 10 * h, 20 * h).places.map { it.name }.toSet())
        assertEquals("the card at the end is outside, so only the visit at 10 h counts", 10 * h, list(d, 10 * h, 20 * h).places.first { it.name == "Rumtek Monastery" }.lastAt)
        assertEquals("one tick after the start drops both", 0, list(d, 10 * h + 1, 20 * h).places.size)
        assertEquals(setOf("Rumtek Monastery"), list(d, 20 * h, 21 * h).places.map { it.name }.toSet())
        assertEquals("a pin's reference Moment at the end is outside", 0, list(d, 0, 10 * h).places.size)
        assertTrue("an empty or reversed window is empty", list(d, 20 * h, 20 * h).isEmpty && list(d, 30 * h, 10 * h).isEmpty)
    }

    @Test fun aForgottenCardMomentOrPinIsNotListed() {
        val d = Fake(pins = listOf(pinA), cards = listOf(VisitedCard(h, pinA.id, "Asha's Cafe", emptyList(), "PIN"), VisitedCard(2 * h, "wd:Q1", "T", emptyList(), "PHOTO")), pack = listOf(temple), moments = listOf(moment("a", 3 * h, 12.97, 77.59)))
        assertEquals(2, list(d).places.size)
        d.cards = d.cards.drop(1); d.moments = emptyList() // the card of the pin and the Moment were forgotten
        assertEquals(listOf("Rumtek Monastery"), list(d).places.map { it.name })
        d.pins = emptyList(); d.cards = emptyList() // the pin is removed and the other card forgotten too
        assertTrue(list(d).isEmpty)
        assertTrue("a card of a pin that is gone is never named by its stored title", list(Fake(cards = listOf(VisitedCard(h, pinA.id, "Asha's Cafe", emptyList(), "PIN")))).isEmpty)
    }

    @Test fun aCardOfAnEvictedPackPlaceIsNamedByItsOwnTitle() {
        val r = list(Fake(cards = listOf(VisitedCard(h, "wd:Q77", "Old Fort", emptyList(), "PHOTO"))))
        assertEquals("Old Fort", r.places.single().name); assertEquals(setOf(VisitWhy.CARD, VisitWhy.SEED), r.places.single().why)
    }

    @Test fun aClusterCardListsItsMembers() {
        val r = list(Fake(pack = listOf(temple, site), cards = listOf(VisitedCard(h, "none", "2 places", listOf("wd:Q1", "wd:Q9"), "PIN_CLUSTER"))))
        assertEquals(setOf("Rumtek Monastery", "East Sikkim District"), r.places.map { it.name }.toSet())
    }

    @Test fun regionKeepsAPlaceByNameAncestorDescriptionOrNamedSeedArea() {
        val pack = listOf(temple, site)
        val cards = listOf(VisitedCard(h, "wd:Q1", "x", emptyList(), "PHOTO"))
        val byAncestor = temple.copy(summary = "")
        assertEquals("by description", 1, list(Fake(pack = pack, cards = cards), region = "Sikkim").places.size)
        assertEquals("by the ancestor site's name", 1, list(Fake(pack = listOf(byAncestor, site), cards = cards), region = "east sikkim").places.size)
        assertEquals("by its own name", 1, list(Fake(pack = pack, cards = cards), region = "rumtek").places.size)
        assertEquals("by the owner's seed area it lies in", 1, list(Fake(pack = listOf(byAncestor.copy(parentId = null)), cards = cards, areas = listOf(VisitedArea("area:1", "Sikkim trip", 27.0, 88.0, 28.0, 89.0))), region = "Sikkim").places.size)
        assertEquals("no data names it", 0, list(Fake(pack = listOf(byAncestor.copy(parentId = null)), cards = cards), region = "Sikkim").places.size)
        assertEquals("whole words only", 0, list(Fake(pack = listOf(byAncestor.copy(parentId = null, summary = "A Sikkimese gompa.")), cards = cards), region = "Sikkim").places.size)
        assertEquals("another region", 0, list(Fake(pack = pack, cards = cards), region = "Darjeeling").places.size)
        assertEquals("a blank phrase is no filter", 1, list(Fake(pack = pack, cards = cards), region = "  ").places.size)
        assertEquals("a pin's note is never matched", 0, list(Fake(pins = listOf(pinA), cards = listOf(VisitedCard(h, pinA.id, "x", emptyList(), "PIN"))), region = "Sikkim").places.size)
    }

    @Test fun placesAreOrderedByFirstTimeAndACapKeepsTheEarliest() {
        val many = (1..60).map { KnownPlace("wd:Q$it", "P%02d".format(it), 10.0, 20.0, 50) }
        val r = list(Fake(pack = many, cards = many.mapIndexed { i, p -> VisitedCard((100 - i) * h, p.id, p.name, emptyList(), "PHOTO") }))
        assertEquals(VisitedPlaces.MAX_PLACES, r.places.size)
        assertEquals(r.places.sortedBy { it.firstAt }, r.places)
    }

    @Test fun visitsAreStaysMoreThanTwoHoursApart() {
        assertEquals(0, VisitedPlaces.visitsOf(emptyList()))
        assertEquals(1, VisitedPlaces.visitsOf(listOf(0, h, 3 * h)))
        assertEquals(2, VisitedPlaces.visitsOf(listOf(0, h, 3 * h + 1)))
        assertEquals(3, VisitedPlaces.visitsOf(listOf(9 * h, 0, 5 * h)))
    }

    @Test fun linesNameThePlaceItsTimesVisitsAndReasonsOnly() {
        val p = VisitedPlace("wd:Q1", "Rumtek Monastery", 1_700_000_000_000, 1_700_000_000_000 + h, 2, setOf(VisitWhy.SEED, VisitWhy.CARD))
        assertEquals("Rumtek Monastery · Tue 14 Nov 2023 22:13-23:13 · 2 visits · card shown, seeded place", VisitedPlaces.line(p, ZoneOffset.UTC))
        assertEquals("Rumtek Monastery · Tue 14 Nov 2023 22:13 · 1 visit · card shown", VisitedPlaces.line(p.copy(lastAt = p.firstAt, visits = 1, why = setOf(VisitWhy.CARD)), ZoneOffset.UTC))
        assertEquals("Rumtek Monastery · Tue 14 Nov 2023 22:13 - Thu 16 Nov 2023 22:13 · 1 visit · card shown", VisitedPlaces.line(p.copy(lastAt = p.firstAt + 2 * day, visits = 1, why = setOf(VisitWhy.CARD)), ZoneOffset.UTC))
    }

    @Test fun regionWordsMatchWholeWordsOnly() {
        val rx = VisitedPlaces.wordsRegex("East  Sikkim")!!
        assertTrue(rx.containsMatchIn("district of east sikkim, india")); assertTrue(rx.containsMatchIn("East-Sikkim"))
        assertTrue(!rx.containsMatchIn("Easter Sikkim")); assertNull(VisitedPlaces.wordsRegex(" ,. "))
    }
}
