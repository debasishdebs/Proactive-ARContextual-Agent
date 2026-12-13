package com.rokid.context.work.frames.place

import com.rokid.context.ai.contract.PlaceMatchOutput
import com.rokid.context.memory.place.CellOutcome
import com.rokid.context.memory.place.Geo
import com.rokid.context.memory.place.UserPlace
import com.rokid.context.memory.place.PlaceCandidates
import com.rokid.context.memory.place.PlaceEntity
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

private const val LAT = 17.361944
private const val LON = 78.474722
private const val SUMMARY = "Charminar is a monument in Hyderabad. It was built in 1591."

/** About [m] metres north of the test position. */
private fun north(m: Double) = LAT + m / 111_320.0

private fun place(id: String, name: String, lat: Double = LAT, lon: Double = LON, radius: Int = 50, kind: String = "monument", parent: String? = null, summary: String = SUMMARY) =
    PlaceEntity(id, parent, name, kind, lat, lon, radius, summary, "wikipedia:en", "page:1", 1_700_000_000_000L, false, false, 0, 100)

@OptIn(ExperimentalCoroutinesApi::class)
class PlaceSamplerTest {
    private val T0 = 10_000_000L
    private var now = T0
    private var enabled = true
    private var zone = false
    private var online = true
    private var admit = true
    private var gen = 0L
    private var tomb = false
    private var frame: PlaceFrame? = PlaceFrame("f1", T0 - 5_000)
    private var fix: PlaceFix? = PlaceFix(LAT, LON, 3_000, 10f)
    private var places: List<PlaceEntity> = listOf(place("wd:Q1", "Charminar"))
    private var reply: PlaceMatchResult? = PlaceMatchResult(PlaceMatchOutput("1", 0.86f), true)
    private var thrown: Exception? = null
    private var saved = true
    private var photoOk = true
    private var v2 = false
    private var retry = false
    private var cell = CellOutcome.FRESH
    private var seed: List<PlaceSeed> = emptyList()
    private var nearby: List<PlaceEntity> = emptyList()
    private val chosenIds = mutableListOf<List<String>>()

    private var fixCalls = 0
    private var candidateCalls = 0
    private val matchCalls = mutableListOf<Pair<String, List<String>>>()
    private val memories = mutableListOf<PlaceMemoryRequest>()
    private val cards = mutableListOf<PlaceCard>()
    private val outcomes = mutableListOf<PlaceOutcome>()
    private val logs = mutableListOf<String>()
    private var flight = PlaceFlight()

    private var zoneList: List<com.rokid.context.core.model.zone.PauseZone>? = emptyList()
    private fun zoneAt(lat: Double, lon: Double, buffer: Int = 100) = com.rokid.context.core.model.zone.PauseZone("z1", "Z", lat - 0.0005, lon - 0.0005, lat + 0.0005, lon + 0.0005, buffer)

    private val store = object : PlaceFrameStore {
        override suspend fun newestDwell(sinceReceivedMs: Long) = frame
        override suspend fun tombstoned(frameId: String) = tomb
        override suspend fun movedSince(sinceReceivedMs: Long) = moved
    }
    private var moved = false
    private var pf = false
    private val historyEvents = mutableListOf<PlaceHistoryEvent>()
    private var reuse = false
    private var histOn = true // the history tests set the flag ON explicitly; the production default is OFF

    /** V2b seam: null = the sampler has no offline tier (like production with the flags off); else the fake tier answers with [guessResult] and counts its calls. */
    private var guessResult: OfflineTierResult? = null
    private var guessCalls = 0
    private val guessHits = mutableListOf<List<Pair<PlaceEntity, Double>>>()

    /** WP-E seam: null = the untyped fix only (like every older test); else the typed variant answers [fix] with this access refusal. */
    private var typedRefusal: FixRefusal? = null
    private var useTyped = false
    private val accessReports = mutableListOf<Boolean>()

    private fun sampler(scope: TestScope) = PlaceSampler(
        scope = scope, store = store, fix = { fixCalls++; fix },
        fixTyped = if (useTyped) ({ fixCalls++; PlaceFixResult(fix, typedRefusal) }) else null, onFixAccess = { accessReports += it },
        candidates = { _, _, _ -> candidateCalls++; PlaceCandidates(places, cell, nearby) },
        match = { id, lines -> matchCalls += id to lines; thrown?.let { throw it }; reply },
        saveMemory = { memories += it; saved }, onCard = { cards += it }, clock = { now }, enabled = { enabled }, zoneBlocked = { zone }, networkUp = { online }, zones = { zoneList },
        admit = { admit }, photoAllowed = { photoOk }, generation = { gen }, flight = flight, log = { logs += it }, stats = { outcomes += it },
        dedupeV2On = { v2 }, seedRecent = { seed }, retryOn = { retry }, fixReuseOn = { reuse }, pinFirstOn = { pf }, history = { historyEvents += it }, historyOn = { histOn }, chosenSink = { chosenIds += it },
        offlineGuess = guessResult?.let { r -> { _, hits -> guessCalls++; guessHits += hits; r } },
    )

    private fun TestScope.poke(s: PlaceSampler = sampler(this)) { s.poke(); runCurrent() }
    private fun fresh(id: String) { frame = PlaceFrame(id, now - 5_000) }

    // ---- gating ----

    @Test fun offDoesNothingAtAll() = runTest {
        enabled = false; poke()
        assertEquals(0, fixCalls + candidateCalls + matchCalls.size); assertTrue(cards.isEmpty()); assertTrue(outcomes.isEmpty())
    }

    @Test fun attemptLine_newFieldsPresentAndContentFree() = runTest {
        poke()
        val line = logs.last { it.startsWith("place attempt ") }
        for (k in listOf("fixSrc", "fixRealAgeB", "pinFirst", "weakWin", "retry", "hist", "textHit")) assertTrue(k, Regex("""\b$k=\S+""").containsMatchIn(line))
        assertTrue("fixSrc=fresh" in line)
        assertTrue(line.length < 1024)
        assertFalse(line.contains("Charminar"))
        assertFalse(Regex("""\d{5,}""").containsMatchIn(line.replace(Regex("""(ids|chosen)=\S+"""), "")))
        val ids = (1..12).map { place("wd:Q$it", "Place $it", north(it * 10.0)) }
        places = ids; poke()
        assertTrue(logs.last { it.startsWith("place attempt ") }.length < 1024)
    }

    // ---- S2: dedupe v2 ----
    private fun again(afterMs: Long, id: String) { now += afterMs; fresh(id) }
    private val match1 = PlaceMatchResult(PlaceMatchOutput("1", 0.86f), true)
    private val none = PlaceMatchResult(PlaceMatchOutput("NONE", 0.9f), true)
    private fun lastLine() = logs.last { it.startsWith("place attempt ") }

    @Test fun weakNone_doesNotConsumeCardDedupe() = runTest {
        v2 = true; reply = none; poke()
        assertEquals(PlaceOutcome.NONE, outcomes.last())
        reply = match1; again(31_000, "f2"); poke()
        assertEquals(PlaceOutcome.MATCHED, outcomes.last()); assertEquals(1, cards.size)
    }

    @Test fun notAdmitted_setsNoWindow() = runTest {
        v2 = true; admit = false; poke()
        assertEquals(PlaceOutcome.NOT_ADMITTED, outcomes.last()); assertEquals(null, flight.weak)
        admit = true; again(1_000, "f2"); poke()
        assertEquals(PlaceOutcome.MATCHED, outcomes.last())
    }

    @Test fun weakBackoff_doublesTo120sThenResetsOnMove() = runTest {
        v2 = true; reply = none; poke()
        again(25_000, "f2"); poke()
        assertEquals(PlaceOutcome.DUPLICATE, outcomes.last()); assertTrue(lastLine().contains("reason=weak_backoff") && lastLine().contains("weakWin=30"))
        again(10_000, "f3"); poke(); assertEquals(PlaceOutcome.NONE, outcomes.last()); assertEquals(2, flight.weak!!.streak)
        again(50_000, "f4"); poke(); assertEquals(PlaceOutcome.DUPLICATE, outcomes.last()); assertTrue(lastLine().contains("weakWin=60"))
        again(20_000, "f5"); poke(); assertEquals(PlaceOutcome.NONE, outcomes.last()); assertEquals(3, flight.weak!!.streak)
        assertEquals(120_000L, PlaceSampler.weakWindowMs(3)); assertEquals(120_000L, PlaceSampler.weakWindowMs(9))
        fix = PlaceFix(north(100.0), LON, 3_000, 10f); again(21_000, "f6"); poke()
        assertEquals(PlaceOutcome.NONE, outcomes.last()); assertEquals(1, flight.weak!!.streak)
    }

    @Test fun samePlaceWithin30m_cardSuppressedMemoryRevealed() = runTest {
        v2 = true; poke(); assertEquals(1, cards.size)
        again(121_000, "f2"); poke()
        assertEquals(PlaceOutcome.MATCHED, outcomes.last()); assertEquals(1, cards.size)
        assertTrue(lastLine().contains("card=suppressed cardWhy=already_shown_here")); assertTrue(lastLine().contains("reveal=ok"))
        assertEquals(2, memories.size)
    }

    @Test fun samePlaceAfter30min_cardsAgain() = runTest {
        v2 = true; poke(); again(31 * 60_000L, "f2"); poke()
        assertEquals(2, cards.size)
    }

    @Test fun movedAway_cardsAgain() = runTest {
        v2 = true; poke(); fix = PlaceFix(north(200.0), LON, 3_000, 10f); again(121_000, "f2"); poke()
        assertEquals(2, cards.size)
    }

    @Test fun seededFromHistory_suppressesAfterRestart() = runTest {
        v2 = true; seed = listOf(PlaceSeed("wd:Q1", T0 - 60_000, "PHOTO")); poke()
        assertEquals(PlaceOutcome.MATCHED, outcomes.last()); assertTrue(cards.isEmpty()); assertTrue(lastLine().contains("card=suppressed"))
    }

    // ---- S3: F4 retry ----
    private val pinId = "user:00000000-0000-0000-0000-000000000001"
    private fun TestScope.retryNow(pin: String? = pinId, s: PlaceSampler = sampler(this)) { s.retryRecent(RetryReason.PIN_CREATED, pin); runCurrent() }

    @Test fun retryOnPin_bypassesSeenOnce() = runTest {
        retry = true; places = emptyList(); val s = sampler(this); poke(s)
        assertEquals(PlaceOutcome.NO_CANDIDATES, outcomes.last())
        places = listOf(place(pinId, "Test pin", radius = 30)); poke(s)
        assertEquals("the same frame without a retry is SEEN", PlaceOutcome.SEEN, outcomes.last())
        retryNow(s = s)
        assertEquals(PlaceOutcome.MATCHED, outcomes.last()); assertTrue(lastLine().contains("retry=pin_created")); assertEquals(1, cards.size)
    }

    @Test fun retryOnPin_notNear_noCall() = runTest {
        retry = true; retryNow("user:00000000-0000-0000-0000-0000000000ff")
        assertEquals(PlaceOutcome.NO_CANDIDATES, outcomes.last()); assertTrue(lastLine().contains("reason=retry_pin_not_near") && lastLine().contains("retry=pin_not_near")); assertEquals(0, matchCalls.size)
    }

    @Test fun retryOff_isNoOp() = runTest {
        retry = false; retryNow(); assertTrue(outcomes.isEmpty())
    }

    @Test fun retry_respectsZoneAndCallGap_delayedOnce() = runTest {
        retry = true; places = listOf(place(pinId, "Test pin", radius = 30)); poke()
        assertEquals(1, matchCalls.size)
        again(5_000, "f2"); retryNow()
        assertEquals(PlaceOutcome.RATE_LIMITED, outcomes.last()); assertEquals(1, matchCalls.size)
        now += 20_000; advanceTimeBy(20_001); runCurrent()
        assertEquals(PlaceOutcome.MATCHED, outcomes.last()); assertEquals(2, matchCalls.size)
        zone = true; retryNow(); assertEquals(PlaceOutcome.ZONE, outcomes.last()); assertEquals(2, matchCalls.size)
    }

    @Test fun packFailed_frameNotHandled_retriedNextPoke() = runTest {
        retry = true; places = emptyList(); cell = CellOutcome.FAILED; val s = sampler(this); poke(s)
        assertEquals(PlaceOutcome.NO_CANDIDATES, outcomes.last())
        places = listOf(place("wd:Q1", "Charminar")); cell = CellOutcome.FRESH; poke(s)
        assertEquals(PlaceOutcome.MATCHED, outcomes.last()); assertTrue(lastLine().contains("retry=cell_retry"))
    }

    @Test fun packFreshEmpty_staysHandled() = runTest {
        retry = true; places = emptyList(); cell = CellOutcome.FRESH; val s = sampler(this); poke(s); poke(s)
        assertEquals(PlaceOutcome.SEEN, outcomes.last())
    }

    // ---- S4: F2 fix reuse ----
    private fun still(id: String, session: String = "s1") { frame = PlaceFrame(id, now - 5_000, "STILL", session) }

    private suspend fun TestScope.firstGood(acc: Float = 10f) { reuse = true; still("f1"); fix = PlaceFix(LAT, LON, 3_000, acc); poke(); assertEquals(PlaceOutcome.MATCHED, outcomes.last()) }

    // ---- WP-E: fix_no_access ----

    @Test fun noAccessReasonToken() = runTest {
        useTyped = true; fix = null; typedRefusal = FixRefusal.NO_FG_TYPE; poke()
        assertEquals(PlaceOutcome.NO_FIX, outcomes.last()); assertTrue(lastLine().contains("reason=fix_no_access")); assertEquals(listOf(true), accessReports)
        assertFalse("no secondary token without a reuse refusal", lastLine().contains(" reuse="))
    }

    @Test fun locationOffHasItsOwnTokenAndNoPermissionKeepsTheExistingOne() = runTest {
        useTyped = true; fix = null
        typedRefusal = FixRefusal.LOCATION_OFF; now += 31_000; fresh("fa"); poke(); assertTrue(lastLine().contains("reason=fix_location_off"))
        typedRefusal = FixRefusal.NO_PERMISSION; now += 31_000; fresh("fb"); poke(); assertTrue(lastLine().contains("reason=fix_unavailable"))
        assertEquals("neither counts toward the restore prompt", listOf(false, false), accessReports)
    }

    @Test fun locationOffKeepsTheReuseRefusalAsASecondaryToken() = runTest {
        useTyped = true; firstGood()
        now += 180_000; still("f2"); fix = null; typedRefusal = FixRefusal.LOCATION_OFF; moved = true; poke()
        assertTrue(lastLine().contains("reason=fix_location_off") && lastLine().contains(" reuse=fix_reuse_moved"))
    }

    @Test fun cachedFixStillUsedWhenNoFgType() = runTest {
        useTyped = true; typedRefusal = FixRefusal.NO_FG_TYPE // a usable (cached) fix came back: the refusal is irrelevant
        poke()
        assertEquals(PlaceOutcome.MATCHED, outcomes.last()); assertTrue(lastLine().contains("fixSrc=fresh")); assertEquals(listOf(false), accessReports)
    }

    @Test fun reusedFixPrecedence() = runTest {
        useTyped = true; firstGood()
        now += 180_000; still("f2"); fix = null; typedRefusal = FixRefusal.NO_FG_TYPE; poke()
        assertEquals("a reusable fix works: no access problem", PlaceOutcome.MATCHED, outcomes.last()); assertTrue(lastLine().contains("fixSrc=reused")); assertEquals(false, accessReports.last())
        now += 180_000; still("f3"); moved = true; poke()
        assertTrue("fix_no_access wins over the reuse refusal reason", lastLine().contains("reason=fix_no_access"))
        assertTrue("the reuse reason stays as a secondary token", lastLine().contains(" reuse=fix_reuse_moved")); assertEquals(true, accessReports.last())
    }

    @Test fun accessRereadNotLatched() = runTest {
        useTyped = true; fix = null; typedRefusal = FixRefusal.NO_FG_TYPE; poke()
        typedRefusal = null; fix = PlaceFix(LAT, LON, 3_000, 10f); now += 31_000; fresh("f2"); poke(); assertEquals(PlaceOutcome.MATCHED, outcomes.last())
        fix = null; typedRefusal = FixRefusal.NO_FG_TYPE; now += 31_000; fresh("f3"); poke()
        assertEquals(listOf(true, false, true), accessReports)
    }

    @Test fun fixReuse_stillSameSessionWithin10min() = runTest {
        firstGood(); now += 180_000; still("f2"); fix = null; poke()
        assertEquals(PlaceOutcome.MATCHED, outcomes.last()); assertTrue(lastLine().contains("fixSrc=reused") && lastLine().contains("fixRealAgeB=le5min"))
    }

    @Test fun fixReuse_off_isHeadBehaviour() = runTest {
        firstGood(); reuse = false; now += 180_000; still("f2"); fix = null; poke()
        assertEquals(PlaceOutcome.NO_FIX, outcomes.last()); assertTrue(lastLine().contains("reason=fix_unavailable"))
    }

    @Test fun fixReuse_blockedByWalkingFrame() = runTest {
        firstGood(); now += 180_000; still("f2"); fix = null; moved = true; poke()
        assertEquals(PlaceOutcome.NO_FIX, outcomes.last()); assertTrue(lastLine().contains("reason=fix_reuse_moved"))
    }

    @Test fun fixReuse_blockedOtherSession() = runTest {
        firstGood(); now += 180_000; still("f2", "s2"); fix = null; poke()
        assertTrue(lastLine().contains("reason=fix_reuse_session"))
        now += 1_000; frame = PlaceFrame("f3", now - 5_000, "WALKING", "s1"); poke(); assertTrue(lastLine().contains("reason=fix_reuse_not_still"))
    }

    @Test fun fixReuse_accuracyGrowsAndExpires() = runTest {
        firstGood(); now += 9 * 60_000L; still("f2"); fix = null; poke()
        assertTrue("10 m + 4 m/min x 9 = 46 m is still usable", lastLine().contains("fixSrc=reused") && lastLine().contains("fixRealAgeB=le10min"))
        now += 2 * 60_000L; still("f3"); poke()
        assertTrue(lastLine().contains("reason=fix_reuse_too_old"))
    }

    @Test fun fixReuse_inaccurateAfterGrowth() = runTest {
        firstGood(30f); now += 6 * 60_000L; still("f2"); fix = null; poke()
        assertTrue(lastLine().contains("reason=fix_reuse_inaccurate"))
    }

    @Test fun fixReuse_conflictWithFarCurrentFix() = runTest {
        firstGood(); now += 180_000; still("f2"); fix = PlaceFix(north(500.0), LON, 3_000, 60f); poke()
        assertEquals(PlaceOutcome.STALE_FIX, outcomes.last()); assertTrue(lastLine().contains("reason=fix_reuse_conflict"))
    }

    @Test fun fixReuse_zoneUsesEffectiveAccuracy() = runTest {
        firstGood(); zoneList = listOf(zoneAt(LAT, LON)); now += 180_000; still("f2"); fix = null; poke()
        assertEquals(PlaceOutcome.ZONE, outcomes.last()); assertTrue(lastLine().contains("reason=zone_fix"))
        // a good fix inside a zone is never stored
        flight = PlaceFlight(); reuse = true; still("f9"); fix = PlaceFix(LAT, LON, 3_000, 10f); poke()
        assertEquals(null, flight.good)
    }

    // ---- S5: F1 pin-first ----
    private val pinA = "user:00000000-0000-0000-0000-00000000000a"
    private val pinB = "user:00000000-0000-0000-0000-00000000000b"
    private fun userPin(id: String, name: String, lat: Double, radius: Int) = place(id, name, lat, LON, radius, summary = "A note").copy(source = "user")

    @Test fun pinFirst_single_noCallNoMemory() = runTest {
        pf = true; v2 = true; places = listOf(userPin(pinA, "Test pin", LAT, 30)); poke()
        assertEquals(PlaceOutcome.PIN_FIRST, outcomes.last()); assertEquals(0, matchCalls.size); assertTrue(memories.isEmpty())
        assertEquals(1, cards.size); assertEquals(PlaceConfidence.PIN, cards[0].confidence); assertTrue(lastLine().contains("pinFirst=card") && lastLine().contains("call=none"))
        again(121_000, "f2"); poke()
        assertTrue("one card per visit", lastLine().contains("pinFirst=visit")); assertEquals(1, cards.size)
    }

    @Test fun pinFirst_off_isHeadBehaviour() = runTest {
        pf = false; places = listOf(userPin(pinA, "Test pin", LAT, 30)); poke()
        assertEquals(PlaceOutcome.MATCHED, outcomes.last()); assertTrue(lastLine().contains("pinFirst=off"))
    }

    @Test fun offlineOnly_pinFirstStillCards_noCall() = runTest {
        pf = true; online = false; places = listOf(userPin(pinA, "Test pin", LAT, 30)); poke()
        assertEquals(PlaceOutcome.PIN_FIRST, outcomes.last()); assertEquals(0, matchCalls.size); assertEquals(1, cards.size)
    }

    @Test fun zone_blocksPinFirst() = runTest {
        pf = true; zone = true; places = listOf(userPin(pinA, "Test pin", LAT, 30)); poke()
        assertEquals(PlaceOutcome.ZONE, outcomes.last()); assertTrue(cards.isEmpty())
        zone = false; zoneList = listOf(zoneAt(LAT, LON)); again(1_000, "f2"); poke()
        assertEquals(PlaceOutcome.ZONE, outcomes.last()); assertTrue(cards.isEmpty())
    }

    @Test fun smallRadius_noPinCard() = runTest {
        pf = true; places = listOf(userPin(pinA, "Object", LAT, 10)); poke()
        assertTrue(lastLine().contains("pinFirst=small_radius")); assertEquals(PlaceOutcome.MATCHED, outcomes.last())
    }

    @Test fun fixReuse_neverUsedByPinFirst() = runTest {
        reuse = true; pf = false; still("f1"); poke()
        pf = true; places = listOf(userPin(pinA, "Test pin", LAT, 30)); now += 180_000; still("f2"); fix = null; poke()
        assertTrue(lastLine().contains("fixSrc=reused") && lastLine().contains("pinFirst=not_fresh")); assertTrue(outcomes.last() != PlaceOutcome.PIN_FIRST)
    }

    private val twoRooms get() = listOf(userPin(pinA, "Room A1", LAT, 15), userPin(pinB, "Room A2", north(30.0), 20))

    /** Codex place fixes r1 P1-1: several pins is answered at once: the fenced cluster card, no photo upload, no model call, no memory (whatever the model would have said). */
    @Test fun cluster_answersAtOnce_noPhotoNoCallNoMemory() = runTest {
        pf = true; places = twoRooms; reply = match1; poke()
        assertEquals(0, matchCalls.size); assertTrue(memories.isEmpty())
        assertEquals(PlaceOutcome.PIN_FIRST, outcomes.last()); assertEquals(1, cards.size)
        assertEquals(PlaceConfidence.PIN, cards[0].confidence); assertTrue(cards[0].title.contains("pins", ignoreCase = true))
        assertTrue(lastLine().contains("card=shown") && lastLine().contains("pinFirst=cluster(2)") && lastLine().contains("call=none"))
        assertEquals(listOf(pinA, pinB), chosenIds.last().sorted())
        reply = none; again(121_000, "f2"); poke(); assertTrue(lastLine().contains("pinFirst=visit")); assertEquals("one cluster card per visit (a visit falls through to the model path, which here says NONE)", 1, cards.size)
    }

    @Test fun cluster_zoneAndStopFenceStillRunFirst() = runTest {
        pf = true; places = twoRooms; zone = true; poke()
        assertEquals(PlaceOutcome.ZONE, outcomes.last()); assertTrue(cards.isEmpty()); assertEquals(0, candidateCalls)
        zone = false; zoneList = listOf(zoneAt(LAT, LON)); again(1_000, "f2"); poke()
        assertEquals(PlaceOutcome.ZONE, outcomes.last()); assertTrue(cards.isEmpty()); assertEquals(0, matchCalls.size)
        zoneList = emptyList(); enabled = false; again(1_000, "f3"); poke()
        assertTrue(cards.isEmpty())
    }

    @Test fun cluster_withdrawnWhileDeciding_noCard() = runTest {
        pf = true; places = twoRooms
        val holder = PlaceCardHolder(); val published = mutableListOf<PlaceCard>()
        val s = PlaceSampler(scope = this, store = store, fix = { fix }, candidates = { _, _, _ -> holder.clear(); PlaceCandidates(places, cell) }, match = { _, _ -> matchCalls += "x" to emptyList(); reply },
            saveMemory = { true }, onCard = { published += it }, clock = { now }, enabled = { true }, zoneBlocked = { false }, networkUp = { true }, zones = { emptyList() }, pinFirstOn = { true }, cards = holder, log = { logs += it })
        s.poke(); runCurrent()
        assertTrue("a Forget between the epoch capture and the publication refuses the card", holder.card.value == null); assertEquals(0, matchCalls.size)
    }

    /** P1-2: no user-pin identifier in any log line, whatever the path; counts and the word `pin` instead. */
    @Test fun logs_neverCarryAUserPinId() = runTest {
        pf = true; places = twoRooms; poke()                                     // cluster card
        pf = false; places = listOf(userPin(pinA, "Room A1", LAT, 15), place("wd:Q9", "Other", north(60.0))); again(121_000, "f2"); reply = match1; poke() // model path with a pin among the candidates
        pf = true; places = listOf(userPin(pinA, "Test pin", LAT, 30)); again(2 * 3_600_000L, "f3"); poke()     // single pin card
        val all = logs.joinToString("\n")
        assertFalse(all, all.contains("user:") || all.contains("00000000-0000"))
        assertTrue(all.contains("pinCand=") && all.contains("chosen=pin") && all.contains("ids=wd:Q9"))
        assertTrue("the replay seam still gets the ids", chosenIds.flatten().contains(pinA))
    }

    /** P2-8: the ambiguity is judged against EVERY eligible nearby pin, also one the capped pack list left out. */
    @Test fun pinFirst_neighbourOutsideTheCappedList_makesACluster() = runTest {
        pf = true; places = listOf(userPin(pinA, "Room A1", LAT, 15)); nearby = listOf(userPin(pinA, "Room A1", LAT, 15), userPin(pinB, "Room A2", north(30.0), 20)); poke()
        assertTrue(lastLine().contains("pinFirst=cluster(2)")); assertEquals(1, cards.size); assertTrue(cards[0].title.contains("pins", ignoreCase = true)); assertEquals(0, matchCalls.size)
    }

    /** P2-6: the sampler asks the shared reservation: a pin another path (the sign text) holds is not carded a second time, and the claim is released. */
    @Test fun pinCard_refusedWhileAnotherPathHoldsThePin_thenReleased() = runTest {
        pf = true; places = listOf(userPin(pinA, "Test pin", LAT, 30))
        assertTrue(flight.reserve(listOf(pinA), now))
        poke(); assertTrue(cards.isEmpty()); assertTrue(lastLine().contains("card=suppressed"))
        flight.unreserve(listOf(pinA)); again(121_000, "f2"); poke()
        assertEquals(1, cards.size)
        assertTrue("released after the card", flight.reserve(listOf(pinB), now)) // an unrelated pin is free, and nothing is left reserved for pinA beyond its visit
        flight.unreserve(listOf(pinB))
    }

    @Test fun clusterCard_refusedWhileAnotherPathHoldsAMember() = runTest {
        pf = true; places = twoRooms
        assertTrue(flight.reserve(listOf(pinB), now)); poke()
        assertTrue(cards.isEmpty()); assertTrue(lastLine().contains("card=suppressed") && lastLine().contains("pinFirst=cluster(2)"))
    }

    /** P2-7: only an actual card event seeds the dedupe after a restart. */
    @Test fun seed_possibleAndUnsentTextRows_doNotSuppress() = runTest {
        v2 = true
        seed = listOf(PlaceSeed("wd:Q1", T0 - 60_000, "POSSIBLE"), PlaceSeed("wd:Q1", T0 - 50_000, "TEXT", delivery = com.rokid.context.memory.place.CardDelivery.NOT_SENT_LATE))
        poke()
        assertEquals(1, cards.size); assertTrue(lastLine().contains("card=shown"))
    }

    @Test fun seed_sentTextRowAndRealCards_suppress() = runTest {
        v2 = true; seed = listOf(PlaceSeed("wd:Q1", T0 - 60_000, "TEXT", delivery = com.rokid.context.memory.place.CardDelivery.SENT)); poke()
        assertTrue(cards.isEmpty()); assertTrue(lastLine().contains("card=suppressed"))
    }

    // ---- S6: LOW_CONFIDENCE is never silent ----
    @Test fun online054_and058_publish() = runTest {
        reply = PlaceMatchResult(PlaceMatchOutput("1", 0.54f), true); poke()
        assertEquals(PlaceOutcome.MATCHED, outcomes.last()); assertTrue(lastLine().contains("card=shown")); assertEquals(1, cards.size)
        reply = PlaceMatchResult(PlaceMatchOutput("1", 0.58f), true); now += 121_000; fresh("f2"); poke()
        assertEquals(PlaceOutcome.MATCHED, outcomes.last()); assertEquals(2, cards.size)
    }

    @Test fun offlineFloor_documented() {
        assertEquals(0.5f, com.rokid.context.core.net.BackendThresholds.minConfidence(com.rokid.context.core.net.Backend.ONLINE), 0f)
        assertEquals(0.7f, com.rokid.context.core.net.BackendThresholds.minConfidence(com.rokid.context.core.net.Backend.OFFLINE), 0f)
    }

    @Test fun lowConfidence_writesPossibleRowOnly() = runTest {
        v2 = true; reply = PlaceMatchResult(PlaceMatchOutput("1", 0.40f), true); poke()
        assertEquals(PlaceOutcome.LOW_CONFIDENCE, outcomes.last()); assertTrue(cards.isEmpty()); assertTrue(memories.isEmpty())
        val e = historyEvents.single()
        assertEquals(HistoryKind.POSSIBLE, e.kind); assertEquals("wd:Q1", e.placeId); assertEquals(40, e.confPct); assertEquals("f1", e.frameId); assertEquals(null, e.cardId)
        assertTrue(lastLine().contains("hist=ok"))
        // it does not consume the card dedupe (v2): the next good answer still gets its card
        reply = match1; again(31_000, "f2"); poke()
        assertEquals(PlaceOutcome.MATCHED, outcomes.last()); assertEquals(1, cards.size)
    }

    @Test fun historyOff_neverCallsTheSinkNotEvenForAPossibleRow() = runTest {
        histOn = false; v2 = true; reply = PlaceMatchResult(PlaceMatchOutput("1", 0.40f), true); poke()
        assertEquals(PlaceOutcome.LOW_CONFIDENCE, outcomes.last()); assertTrue(historyEvents.isEmpty()); assertTrue(lastLine().contains("hist=off"))
        reply = match1; again(31_000, "f2"); poke()
        assertEquals(PlaceOutcome.MATCHED, outcomes.last()); assertEquals(1, cards.size); assertTrue("a card writes no row either", historyEvents.isEmpty())
    }

    @Test fun anActiveOrApproachingZoneNeverReadsAFixNorCallsTheNetworkOrTheModel() = runTest {
        zone = true; poke()
        assertEquals(listOf(PlaceOutcome.ZONE), outcomes)
        assertEquals(0, fixCalls); assertEquals(0, candidateCalls); assertEquals(0, matchCalls.size); assertTrue(cards.isEmpty()); assertTrue(memories.isEmpty())
    }

    // S2: the one-shot fix is judged against the zones itself.
    @Test fun aFixInsideAZoneNeverFetchesNorMatches() = runTest {
        zoneList = listOf(zoneAt(LAT, LON)); poke()
        assertEquals(listOf(PlaceOutcome.ZONE), outcomes); assertEquals(1, fixCalls)
        assertEquals(0, candidateCalls); assertEquals(0, matchCalls.size); assertTrue(cards.isEmpty()); assertTrue(memories.isEmpty())
    }

    @Test fun aFixWithinTheApproachMarginOfAZoneIsRefused() = runTest {
        zoneList = listOf(zoneAt(north(1_500.0), LON)); poke()
        assertEquals(listOf(PlaceOutcome.ZONE), outcomes); assertEquals(0, candidateCalls); assertEquals(0, matchCalls.size)
    }

    @Test fun anUnreadableZoneListRefusesTheFix() = runTest {
        zoneList = null; poke()
        assertEquals(listOf(PlaceOutcome.ZONE), outcomes); assertEquals(0, candidateCalls); assertEquals(0, matchCalls.size)
    }

    @Test fun aFixFarFromEveryZoneProceeds() = runTest {
        zoneList = listOf(zoneAt(north(30_000.0), LON)); poke()
        assertEquals(1, candidateCalls); assertEquals(1, matchCalls.size)
    }

    @Test fun aZoneThatStartsDuringTheCallDropsTheResult() = runTest {
        val s = PlaceSampler(
            scope = this, store = store, fix = { fix }, candidates = { _, _, _ -> PlaceCandidates(places, CellOutcome.FRESH) },
            match = { _, _ -> zone = true; reply }, saveMemory = { memories += it; true }, onCard = { cards += it }, clock = { now }, enabled = { enabled },
            zoneBlocked = { zone }, networkUp = { true }, stats = { outcomes += it },
        )
        poke(s)
        assertEquals(listOf(PlaceOutcome.DROPPED), outcomes); assertTrue(cards.isEmpty()); assertTrue(memories.isEmpty())
    }

    @Test fun noDwellFrameMeansNothing() = runTest {
        frame = null; poke()
        assertEquals(listOf(PlaceOutcome.NO_FRAME), outcomes); assertEquals(0, fixCalls)
    }

    @Test fun aFrameWithAnUnknownOrOldCaptureTimeIsSkipped() = runTest {
        frame = PlaceFrame("f1", null); poke()
        frame = PlaceFrame("f2", now - 200_000); flight = PlaceFlight(); poke()
        assertEquals(listOf(PlaceOutcome.STALE_FRAME, PlaceOutcome.STALE_FRAME), outcomes); assertEquals(0, fixCalls)
    }

    @Test fun noFixOrAStaleOrInaccurateFixIsSkippedBeforeAnyLookup() = runTest {
        fix = null; poke()
        fix = PlaceFix(LAT, LON, 61_000, 10f); poke()
        fix = PlaceFix(LAT, LON, 3_000, 51f); poke()
        fix = PlaceFix(LAT, LON, 3_000, Float.NaN); poke()
        assertEquals(listOf(PlaceOutcome.NO_FIX, PlaceOutcome.STALE_FIX, PlaceOutcome.STALE_FIX, PlaceOutcome.STALE_FIX), outcomes)
        assertEquals(0, candidateCalls); assertEquals(0, matchCalls.size)
    }

    @Test fun aFixOfExactlyTheLimitsIsAccepted() = runTest {
        fix = PlaceFix(LAT, LON, 60_000, 50f); poke()
        assertEquals(1, matchCalls.size)
    }

    @Test fun noCandidatesMeansNoUpload() = runTest {
        places = emptyList(); poke()
        assertEquals(listOf(PlaceOutcome.NO_CANDIDATES), outcomes); assertEquals(0, matchCalls.size); assertTrue(cards.isEmpty())
    }

    @Test fun theSameFrameIsNotMatchedTwice() = runTest {
        val s = sampler(this); poke(s); now += 25_000; frame = PlaceFrame("f1", now - 5_000); poke(s)
        assertEquals(1, matchCalls.size); assertEquals(PlaceOutcome.SEEN, outcomes.last())
    }

    @Test fun closedOrWipedOrDisabledMidCallDropsTheResult() = runTest {
        val s = PlaceSampler(
            scope = this, store = store, fix = { fix }, candidates = { _, _, _ -> PlaceCandidates(places, CellOutcome.FRESH) },
            match = { _, _ -> gen++; reply }, saveMemory = { memories += it; true }, onCard = { cards += it }, clock = { now }, enabled = { enabled },
            zoneBlocked = { false }, networkUp = { true }, generation = { gen }, stats = { outcomes += it },
        )
        poke(s)
        assertEquals(listOf(PlaceOutcome.DROPPED), outcomes); assertTrue(cards.isEmpty() && memories.isEmpty())
    }

    @Test fun aPhotoForgottenDuringTheCallDropsTheResult() = runTest {
        val s = PlaceSampler(
            scope = this, store = store, fix = { fix }, candidates = { _, _, _ -> PlaceCandidates(places, CellOutcome.FRESH) },
            match = { _, _ -> tomb = true; reply }, saveMemory = { memories += it; true }, onCard = { cards += it }, clock = { now }, enabled = { enabled },
            zoneBlocked = { false }, networkUp = { true }, stats = { outcomes += it },
        )
        poke(s)
        assertEquals(listOf(PlaceOutcome.DROPPED), outcomes); assertTrue(cards.isEmpty() && memories.isEmpty())
    }

    // ---- rate limits and dedupe ----

    @Test fun oneCallPerTwentySecondsAndNeverTwoInFlight() = runTest {
        val s = sampler(this); poke(s)
        now += 10_000; fresh("f2"); fix = PlaceFix(north(200.0), LON, 1_000, 10f); poke(s)
        assertEquals(1, matchCalls.size); assertEquals(PlaceOutcome.RATE_LIMITED, outcomes.last())
        now += 11_000; fresh("f3"); poke(s)
        assertEquals(2, matchCalls.size)
    }

    @Test fun theSamePlaceWithinTwoMinutesAndThirtyMetresSkipsTheCall() = runTest {
        val s = sampler(this); poke(s)
        now += 60_000; fresh("f2"); fix = PlaceFix(north(20.0), LON, 1_000, 10f); poke(s)
        assertEquals(1, matchCalls.size); assertEquals(PlaceOutcome.DUPLICATE, outcomes.last())
        now += 61_000; fresh("f3"); poke(s)                       // 2 min 1 s after the first
        assertEquals(2, matchCalls.size)
    }

    @Test fun movingMoreThanThirtyMetresCallsAgainAfterTheRateGap() = runTest {
        val s = sampler(this); poke(s)
        now += 25_000; fresh("f2"); fix = PlaceFix(north(40.0), LON, 1_000, 10f); poke(s)
        assertEquals(2, matchCalls.size)
    }

    // ---- the call and the contract ----

    @Test fun aPhotoMatchMakesTheCardAndTheMemory() = runTest {
        places = listOf(place("wd:Q1", "Charminar", parent = "wd:Q2"), place("wd:Q2", "Old City", kind = "historic_site"))
        poke()
        assertEquals(listOf(PlaceOutcome.MATCHED), outcomes)
        val c = cards.single()
        assertEquals(PlaceCard("wd:Q1", "Charminar", "Charminar is a monument in Hyderabad.", c.sourceLabel, PlaceConfidence.PHOTO, "f1"), c)
        assertTrue(c.sourceLabel.startsWith("Wikipedia · fetched "))
        val m = memories.single()
        assertEquals("f1", m.frameId); assertEquals("wd:Q1", m.place.id); assertEquals("Old City", m.parentName); assertEquals(0.86f, m.confidence, 0f); assertTrue(m.delivered)
    }

    @Test fun thePromptCarriesOnlyNumberedNamesAndKindsNeverSummaries() = runTest {
        places = listOf(place("wd:Q1", "Charminar"), place("wd:Q9", "Mecca Masjid", lat = north(100.0), kind = "mosque", summary = "SECRET SUMMARY TEXT"))
        poke()
        val lines = matchCalls.single().second
        assertEquals(listOf("1. Charminar | monument", "2. Mecca Masjid | mosque"), lines)
        assertFalse(lines.joinToString().contains("SECRET"))
    }

    @Test fun aChoiceOutsideTheSetIsAContractFailureAndMakesNoCard() = runTest {
        val s = sampler(this)
        for ((i, bad) in listOf("2", "0", "-1", "wd:Q1", "Charminar", "1.0", " 1", "a woman in a red sari", "").withIndex()) {
            reply = PlaceMatchResult(PlaceMatchOutput(bad, 0.95f), true)
            now += 25_000 * (i + 1); fix = PlaceFix(north(40.0 * (i + 1)), LON, 1_000, 10f); fresh("g$i"); poke(s)
        }
        assertTrue("every one is a contract failure: $outcomes", outcomes.all { it == PlaceOutcome.CONTRACT })
        assertTrue(cards.isEmpty()); assertTrue(memories.isEmpty())
    }

    @Test fun noneAndLowConfidenceMakeNoCard() = runTest {
        val s = sampler(this)
        reply = PlaceMatchResult(PlaceMatchOutput("NONE", 0.9f), true); poke(s)
        now += 25_000; fresh("f2"); fix = PlaceFix(north(100.0), LON, 1_000, 10f); reply = PlaceMatchResult(PlaceMatchOutput("1", 0.3f), true); poke(s)
        assertEquals(listOf(PlaceOutcome.NONE, PlaceOutcome.LOW_CONFIDENCE), outcomes); assertTrue(cards.isEmpty() && memories.isEmpty())
    }

    @Test fun aReplyWithoutDeliveryProofIsAFailureNotAPhotoMatchNorANearbyGuess() = runTest {
        reply = PlaceMatchResult(PlaceMatchOutput("1", 0.99f), false); poke()
        assertEquals(PlaceOutcome.FAILED, outcomes.single()); assertTrue(cards.isEmpty()); assertTrue(memories.isEmpty())
    }

    @Test fun aMemoryThatCouldNotBeWrittenMeansNoCard() = runTest {
        saved = false; poke()
        assertEquals(listOf(PlaceOutcome.DROPPED), outcomes); assertTrue(cards.isEmpty())
    }

    // ---- fallback card ----

    @Test fun offlineNeverCallsTheModelAndShowsTheStoredIntroAndDistance() = runTest {
        online = false; fix = PlaceFix(north(130.0), LON, 1_000, 10f); poke()      // 130 m centre, 50 m radius: 80 m to the edge
        assertEquals(0, matchCalls.size); assertEquals(listOf(PlaceOutcome.NEARBY), outcomes)
        val c = cards.single()
        assertEquals(PlaceCard("wd:Q1", "Charminar", "$SUMMARY · 80 m away", "nearby · not checked", PlaceConfidence.NEARBY, "f1"), c) // V2a: the stored intro, then the distance; "not checked" stays
        assertTrue(memories.isEmpty())
    }

    @Test fun onlineButPhotosNotAllowedByTheDataSaverShowsTheNearbyCardWithNoCall() = runTest {
        photoOk = false; fix = PlaceFix(north(130.0), LON, 1_000, 10f); poke()
        assertEquals("no photo was matched", 0, matchCalls.size)
        assertEquals(listOf(PlaceOutcome.NEARBY), outcomes)
        assertEquals(PlaceCard("wd:Q1", "Charminar", "$SUMMARY · 80 m away", "nearby · not checked", PlaceConfidence.NEARBY, "f1"), cards.single())
        assertTrue(memories.isEmpty())
        assertTrue(logs.last(), logs.last().contains("reason=nearby_card call=skipped_data_saver online=true"))
    }

    @Test fun aGenuineProviderFailureFallsBackTheSameWay() = runTest {
        thrown = com.rokid.context.ai.ModelCallException("down", retryable = true); poke()
        assertEquals(PlaceOutcome.NEARBY, outcomes.single()); assertEquals("nearby · not checked", cards.single().sourceLabel)
    }

    @Test fun aNetworkFailureFallsBack() = runTest {
        thrown = java.io.IOException("reset"); poke()
        assertEquals(PlaceOutcome.NEARBY, outcomes.single())
    }

    @Test fun aPolicyDenialInTheRouterIsNeverANearbyIdentification() = runTest {
        thrown = com.rokid.context.ai.ImagesUnsupportedException(); poke()
        assertEquals(PlaceOutcome.FAILED, outcomes.single()); assertTrue(cards.isEmpty()); assertTrue(memories.isEmpty())
    }

    @Test fun anInvalidReplyOrAnUnknownExceptionIsNeverANearbyIdentification() = runTest {
        thrown = com.rokid.context.ai.ModelCallException("bad", retryable = false, kind = com.rokid.context.ai.FailureKind.INVALID_OUTPUT); poke()
        assertEquals(PlaceOutcome.FAILED, outcomes.single()); assertTrue(cards.isEmpty())
    }

    @Test fun aMatchWithNoResultIsNoCard() = runTest {
        reply = null; poke()
        assertEquals(PlaceOutcome.FAILED, outcomes.single()); assertTrue(cards.isEmpty())
    }

    @Test fun thePowerOrThermalGateMakesNoCallAndNoNearbyCard() = runTest {
        admit = false; poke()
        assertEquals(0, matchCalls.size); assertEquals(PlaceOutcome.NOT_ADMITTED, outcomes.single()); assertTrue(cards.isEmpty() && memories.isEmpty())
    }

    @Test fun noFallbackWhenTheNearestIsFarOrNotUnique() = runTest {
        online = false
        fix = PlaceFix(north(400.0), LON, 1_000, 10f); poke()                      // 350 m to the edge
        assertEquals(PlaceOutcome.NOTHING_NEARBY, outcomes.last())
        places = listOf(place("wd:Q1", "Charminar"), place("wd:Q3", "Laad Bazaar", lat = north(30.0), kind = "attraction"))
        fix = PlaceFix(LAT, LON, 1_000, 10f); fresh("f2"); now += 25_000; poke()   // two places within 100 m
        assertEquals(PlaceOutcome.NOTHING_NEARBY, outcomes.last()); assertTrue(cards.isEmpty())
    }

    @Test fun aFarSecondPlaceDoesNotBlockTheFallback() = runTest {
        online = false; places = listOf(place("wd:Q1", "Charminar"), place("wd:Q4", "Far", lat = north(250.0), kind = "attraction")); poke()
        assertEquals("Charminar", cards.single().title); assertEquals("$SUMMARY · here", cards.single().line)
    }

    // ---- no people path, logs ----

    @Test fun thereIsNoPathForModelTextOntoACard() = runTest {
        // the only model output is a candidate number: free text is a contract failure, and every card field is built from the pack row
        reply = PlaceMatchResult(PlaceMatchOutput("a smiling man in a blue shirt", 0.99f, kotlinx.serialization.json.JsonObject(mapOf("note" to kotlinx.serialization.json.JsonPrimitive("a man")))), true)
        poke()
        assertTrue(cards.isEmpty())
        val fields = PlaceCard::class.java.declaredFields.map { it.name }.toSet()
        assertEquals(setOf("placeId", "title", "line", "sourceLabel", "confidence", "frameId", "cardId"), fields)
    }

    @Test fun logsAreOutcomeNamesOnly() = runTest {
        poke(); now += 25_000; fresh("f2"); fix = PlaceFix(north(300.0), LON, 1_000, 10f); poke()
        assertTrue(logs.all { it.matches(Regex("place outcome=[A-Z_]+")) || it.startsWith("place attempt outcome=") })
    }

    // ---- trip diagnostics: the decision record of every attempt (ids, buckets, reasons; never content) ----

    private val PIN = "user:11111111-2222-3333-4444-555555555555"

    @Test fun aMatchedAttemptLogsIdsBucketsTimingsAndTheCardResultButNeverNamesNotesOrCoordinates() = runTest {
        places = listOf(place(PIN, "SECRET-NAME-XYZ", summary = "SECRET-NOTE-XYZ", kind = "user_pin"), place("wd:Q9", "Other Landmark", lat = north(300.0)))
        poke()
        val line = logs.single { it.startsWith("place attempt ") }
        assertTrue(line, line.contains("outcome=MATCHED reason=matched call=made online=true cell=FRESH cand=2 ids=wd:Q9 pinCand=1 "))
        assertTrue(line, line.contains("frameAgeS=5 fixAgeB=le5s accB=le10m ") && line.contains("chosen=pin distB=lt25m confPct=86 "))
        assertTrue(line, line.contains("card=shown cardWhy=- reveal=ok err=-"))
        assertTrue(line, Regex("candMs=\\d+ callMs=\\d+ totalMs=\\d+").containsMatchIn(line))
        val all = logs.joinToString("\n")
        for (secret in listOf("SECRET", "Other Landmark", "Charminar", "17.36", "78.47", "f1", "monument in")) assertFalse("log leaks $secret: $all", all.contains(secret))
        assertTrue("one line stays far under the 1 KiB cap", line.length < 700)
    }

    @Test fun everyRefusalNamesItsReasonAndStateOfTheRateLimit() = runTest {
        zone = true; poke()
        assertTrue(logs.last().contains("outcome=ZONE reason=zone_blocked "))
        zone = false; fix = null; fresh("f2"); poke()
        assertTrue(logs.last().contains("outcome=NO_FIX reason=fix_unavailable "))
        fix = PlaceFix(LAT, LON, 3_000, 80f); fresh("f3"); poke()
        assertTrue(logs.last().contains("outcome=STALE_FIX reason=fix_inaccurate ") && logs.last().contains("accB=le100m"))
        fix = PlaceFix(LAT, LON, 3_000, 10f); fresh("f4"); poke()      // matched: starts the 20 s gap and the dedupe memory
        now += 25_000; fresh("f5"); poke()
        assertTrue(logs.last(), logs.last().contains("outcome=DUPLICATE reason=same_place_recently ") && logs.last().contains("dedupeAgeS=25 dedupeDistB=lt25m"))
        now += 130_000; fresh("f6"); fix = PlaceFix(LAT, LON, 1_000, 10f); online = false; poke()
        assertTrue(logs.last(), logs.last().contains("outcome=NEARBY reason=nearby_card call=skipped_offline online=false") && logs.last().contains("chosen=wd:Q1 distB=lt25m") && logs.last().contains("card=shown"))
        online = true; admit = false; now += 25_000; fresh("f7"); fix = PlaceFix(north(900.0), LON, 1_000, 10f); poke()
        assertTrue(logs.last(), logs.last().contains("outcome=NOT_ADMITTED reason=not_admitted call=skipped_not_admitted"))
    }

    @Test fun cardWhenRevealFailsOrTheModelSaysNoneIsExplained() = runTest {
        reply = PlaceMatchResult(PlaceMatchOutput("NONE", 0.2f), true); poke()
        assertTrue(logs.last(), logs.last().contains("outcome=NONE reason=model_none call=made") && logs.last().contains("confPct=20"))
        now += 25_000; fresh("f2"); fix = PlaceFix(north(300.0), LON, 1_000, 10f); reply = PlaceMatchResult(PlaceMatchOutput("1", 0.3f), true); poke()
        assertTrue(logs.last(), logs.last().contains("outcome=LOW_CONFIDENCE reason=confidence_below_50 ") && logs.last().contains("chosen=wd:Q1"))
    }

    @Test fun cardTextRules() {
        assertEquals("One.", PlaceCards.firstSentence("One. Two."))
        assertEquals("No full stop here", PlaceCards.firstSentence("No full stop here"))
        assertEquals("", PlaceCards.firstSentence("   "))
        val long = PlaceCards.firstSentence("word ".repeat(60).trim() + ". Next.")
        assertTrue(long.length <= PlaceCards.LINE_MAX); assertTrue(long.endsWith("…"))
        assertEquals("Monument", PlaceCards.photo(place("wd:Q1", "X", summary = ""), "f").line)
        assertEquals("OpenStreetMap", PlaceCards.sourceLabel(place("osm:w1", "X").copy(source = "osm", fetchedAt = 0)))
    }
    // ---- V2b: the offline Maybe tier ----

    private fun offlinePoke(r: OfflineTierResult?, onlineNow: Boolean = false) = runTest {
        online = onlineNow; fix = PlaceFix(north(130.0), LON, 1_000, 10f); guessResult = r; poke()
    }

    @Test fun noTierSeamMeansTheNearbyCardAsBefore() { offlinePoke(null); assertEquals(listOf(PlaceOutcome.NEARBY), outcomes); assertEquals(0, guessCalls); assertFalse(logs.last { it.startsWith("place attempt ") }.contains(" maybe=")) }

    @Test fun aMaybeShowsOneMaybeCardAndRecordsAMaybeRow() {
        offlinePoke(OfflineTierResult.maybe(place("wd:Q1", "Charminar"), "lt60", "lt03", 1))
        assertEquals(listOf(PlaceOutcome.MAYBE), outcomes); assertEquals(1, guessCalls); assertEquals(0, matchCalls.size)
        val c = cards.single()
        assertEquals("Maybe: Charminar", c.title); assertEquals(PlaceConfidence.MAYBE, c.confidence); assertEquals(PlaceCards.MAYBE_LABEL, c.sourceLabel); assertEquals(SUMMARY, c.line)
        assertFalse("no confidence number in the card", Regex("""\d\.\d|%""").containsMatchIn(c.title + c.line))
        assertEquals(HistoryKind.MAYBE, historyEvents.single().kind); assertTrue(memories.isEmpty())
        val line = logs.last { it.startsWith("place attempt ") }
        assertTrue(line, line.contains("maybe=maybe(n=1,score=lt60,margin=lt03)") && line.contains("reason=maybe_card")); assertFalse(line.contains("Charminar"))
    }

    @Test fun noGuessFallsBackToTheNearbyCard() {
        offlinePoke(OfflineTierResult.below("lt50", "lt03", 1))
        assertEquals(listOf(PlaceOutcome.NEARBY), outcomes); assertEquals(PlaceConfidence.NEARBY, cards.single().confidence)
        assertTrue(logs.last { it.startsWith("place attempt ") }.contains("maybe=below(n=1,score=lt50,margin=lt03)"))
    }

    @Test fun theTierIsNeverAskedOnline() {
        offlinePoke(OfflineTierResult.maybe(place("wd:Q1", "Charminar"), "lt60", "lt03", 1), onlineNow = true)
        assertEquals(0, guessCalls); assertEquals(listOf(PlaceOutcome.MATCHED), outcomes); assertEquals(PlaceConfidence.PHOTO, cards.single().confidence)
    }

    @Test fun theDataSaverPathIsAnOfflinePathToo() = runTest {
        photoOk = false; fix = PlaceFix(north(130.0), LON, 1_000, 10f); guessResult = OfflineTierResult.maybe(place("wd:Q1", "Charminar"), "lt60", "lt03", 1); poke()
        assertEquals(1, guessCalls); assertEquals(0, matchCalls.size); assertEquals(PlaceOutcome.MAYBE, outcomes.single())
    }

    @Test fun aZoneBlocksTheTierAndEveryCard() = runTest {
        online = false; zone = true; guessResult = OfflineTierResult.maybe(place("wd:Q1", "Charminar"), "lt60", "lt03", 1); poke()
        assertEquals(0, guessCalls); assertTrue(cards.isEmpty())
    }

    @Test fun theTierGetsTheHitsOfTheAttemptWithTheirDistances() {
        offlinePoke(OfflineTierResult.OFF)
        assertEquals(1, guessCalls); assertEquals("wd:Q1", guessHits.single().single().first.id)
        assertEquals(PlaceOutcome.NEARBY, outcomes.single()) // OFF is no guess
    }
}

/** Codex place v2 r1 P2: the reserved pin slots apply to the FINAL model list, after the sub-place expansion and the cut to 16. */
class PlaceSamplerPinSlotsTest {
    private val pinId = { n: Int -> "user:00000000-0000-0000-0000-%012d".format(n) }

    @Test fun threeReservedPinsSurviveFiveRootsAndTwelveNearerChildren() {
        // five public roots 100..140 m north, three pins 280..290 m away (farther), twelve public children of the roots standing right at the point (nearer than everything)
        val roots = (1..5).map { place("wd:R$it", "Root $it", lat = north(100.0 + it * 10), radius = 50) }
        val pins = (1..3).map { place(pinId(it), "Pin $it", lat = north(280.0 + it * 5), radius = 10, kind = "viewpoint") }
        val children = (1..12).map { place("wd:C$it", "Child $it", lat = north(1.0 * it), radius = 50, parent = "wd:R${(it % 5) + 1}") }
        val chosen = Geo.candidates(roots + pins, LAT, LON)
        assertEquals("the pack keeps the pins in the 8", 3, chosen.count { UserPlace.isUserId(it.place.id) })
        val expanded = Geo.expandSubPlaces(chosen.map { it.place }, children)
        assertTrue(expanded.size > PlaceSampler.MAX_LIST)
        val cut = PlaceSampler.cutKeepingPins(expanded.map { it to Geo.distanceM(LAT, LON, it.lat, it.lon) })
        assertEquals(PlaceSampler.MAX_LIST, cut.size)
        assertEquals("all three reserved pins are in the model list", setOf(pinId(1), pinId(2), pinId(3)), cut.map { it.first.id }.filter(UserPlace::isUserId).toSet())
        assertEquals("the list stays nearest edge first", cut.map { it.first.id }, PlaceSampler.cutKeepingPins(cut).map { it.first.id })
    }

    @Test fun withNoPinsTheCutIsTheNearest16() {
        val all = (1..20).map { place("wd:P$it", "P$it", lat = north(it * 5.0)) }
        assertEquals(all.take(16).map { it.id }, PlaceSampler.cutKeepingPins(all.map { it to Geo.distanceM(LAT, LON, it.lat, it.lon) }).map { it.first.id })
    }
}
