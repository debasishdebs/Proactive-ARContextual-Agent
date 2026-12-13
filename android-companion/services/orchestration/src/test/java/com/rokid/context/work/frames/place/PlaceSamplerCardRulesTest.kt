package com.rokid.context.work.frames.place

import com.rokid.context.ai.contract.PlaceMatchOutput
import com.rokid.context.core.model.vision.CaptionRefusal
import com.rokid.context.core.model.vision.CaptionRefused
import com.rokid.context.core.model.vision.OfflineCaptioner
import com.rokid.context.memory.place.CardDelivery
import com.rokid.context.memory.place.CellOutcome
import com.rokid.context.memory.place.PlaceCandidates
import com.rokid.context.memory.place.PlaceEntity
import com.rokid.context.memory.retrieval.PhotoConfirm
import com.rokid.context.memory.retrieval.RefKind
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

private const val CLAT = 17.361944
private const val CLON = 78.474722
private fun cp(id: String, name: String, radius: Int = 50, lat: Double = CLAT) = PlaceEntity(id, null, name, "monument", lat, CLON, radius, "$name is a monument. It is old.", "wikipedia:en", "page:1", 1_700_000_000_000L, false, false, 0, 100)

/**
 * The owner's card rules of 8 Dec (D21-D23) at the sampler: R1 own pin offline, R2 position-only, R3 repeats. Fakes only; no VLM, no network.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class PlaceSamplerCardRulesTest {
    private val t0 = 10_000_000L
    private var now = t0
    private var online = true
    private var photoOk = true
    private var admit = true
    private var why: String? = null
    private var fix: PlaceFix? = PlaceFix(CLAT, CLON, 3_000, 10f)
    private var places = listOf(cp("wd:Q1", "Alpha"))
    /** R2-1: the UNCAPPED location candidates the pack reports (empty = not supplied). */
    private var allNearby = emptyList<PlaceEntity>()
    /** R2-2: time the pack lookup takes (the test clock moves while the attempt waits). */
    private var packTakesMs = 0L
    private var retry = false
    /** R2-8: the monotonic clock = the test clock plus this skew, so a wall-clock correction (now jumps, skew compensates) moves only the wall clock. */
    private var monoSkew = 0L
    private var seedRows = emptyList<PlaceSeed>()
    private var pol = PlacePolicy(confirmedOnly = true)
    private var layer: PhotoLayerOutcome? = null
    private var withRefs: Set<String>? = null
    private var v2 = false
    private var reply: PlaceMatchResult? = PlaceMatchResult(PlaceMatchOutput("none", 0.9f), true)
    private val calls = mutableListOf<List<String>>()
    private val cards = mutableListOf<PlaceCard>()
    private val events = mutableListOf<PlaceHistoryEvent>()
    private val outcomes = mutableListOf<PlaceOutcome>()
    private val logs = mutableListOf<String>()
    private val pin = "user:00000000-0000-0000-0000-000000000001"
    private val flight = PlaceFlight()
    private var holder: PlaceCardHolder? = null
    private var frameN = 0
    private var tierOn = true
    private var caption: Result<String> = Result.success("a big fort wall")
    private var captions = 0
    private var captionTakesMs = 0L
    private var tierElapsed = 1_000_000L
    private val cap = object : OfflineCaptioner {
        override suspend fun caption(jpegPath: String): Result<String> { captions++; now += captionTakesMs; return caption }
        override suspend fun release() {}
    }
    /** One axis per word: the caption "fort" is close to a place text that holds "fort". */
    private val emb = TextEmbed { texts -> texts.map { t -> floatArrayOf(if ("fort" in t) 1f else 0f, if ("beach" in t) 1f else 0f, 0.1f) } }
    private var useTier = true
    private fun newTier() = OfflineTier(cap, emb, { tierOn }, { 0.55f }, { tierElapsed }, kotlinx.coroutines.Dispatchers.Unconfined)

    private val store = object : PlaceFrameStore {
        override suspend fun newestDwell(sinceReceivedMs: Long) = PlaceFrame("f${frameN}", now - 5_000)
        override suspend fun tombstoned(frameId: String) = false
    }

    private fun sampler(scope: TestScope) = PlaceSampler(
        scope = scope, store = store, fix = { fix }, candidates = { _, _, _ -> now += packTakesMs; PlaceCandidates(places, CellOutcome.FRESH, allNearby = allNearby) },
        match = { _, lines -> calls += lines; reply },
        saveMemory = { true }, onCard = { cards += it }, clock = { now }, enabled = { true }, zoneBlocked = { false }, networkUp = { online }, zones = { emptyList() },
        admit = { admit }, admitWhy = { why }, photoAllowed = { photoOk }, log = { logs += it }, stats = { outcomes += it }, history = { events += it }, historyOn = { true },
        pinFirstOn = { true }, dedupeV2On = { v2 }, retryOn = { retry }, elapsed = { now + monoSkew }, seedRecent = { seedRows }, flight = flight, cards = holder,
        photoLayer = layer?.let { l -> { _, _, _ -> l } }, policy = { pol },
        offlineGuess = if (!useTier) null else newTier().let { t -> { _, hits -> tierElapsed += OfflineTier.RATE_LIMIT_MS; t.guess("x.jpg", OfflineTier.select(emptyList(), hits.map { (p, d) -> p to (d - p.radiusM).coerceAtLeast(0.0) })) } }, offlineAvailable = { tierOn },
        refPlaceIds = withRefs?.let { w -> { ps -> ps.map { it.id }.filter { it in w }.toSet() } },
    )

    /** A new visit: the in-memory dedupe of the flight and the recorded results are cleared (the test clock does not move). */
    private fun reset() { cards.clear(); outcomes.clear(); events.clear(); flight.visits.clear(); flight.clearCards(); flight.lastAttempt = null }

    private fun TestScope.poke() { frameN++; sampler(this).poke(); runCurrent() }

    private fun medium(placeId: String, milli: Int?, kind: RefKind? = RefKind.OWN) = PhotoLayerOutcome.Decided(
        PhotoConfirm.Result(PhotoConfirm.Outcome.MEDIUM, null, listOf(placeId), listOf(PhotoConfirm.PlaceScore(placeId, milli, kind, if (milli == null) PhotoConfirm.Level.NO_REF else PhotoConfirm.Level.MID)), null), 1)

    // ---- R1: own pin, medium own-photo score, offline: the offline model tier decides ----

    private fun fort() = cp(pin, "Old fort", radius = 30)

    @Test fun r1OfflineModelMatchShowsTheMaybeCardForAMediumPin() = runTest {
        places = listOf(fort()); online = false; layer = medium(pin, 900)
        poke()
        assertEquals(PlaceOutcome.MAYBE, outcomes.single()); assertEquals("Maybe: Old fort", cards.single().title); assertEquals(HistoryKind.MAYBE, events.single().kind); assertEquals(1, captions)
    }

    @Test fun r1OfflineModelMismatchGivesNoCardAndAHeldRow() = runTest {
        places = listOf(fort()); online = false; layer = medium(pin, 900); caption = Result.success("a sunny beach")
        poke()
        assertTrue(cards.isEmpty()); assertEquals(PlaceOutcome.HELD, outcomes.single()); assertEquals(CardDelivery.HELD_NOT_CONFIRMED, events.single().delivery); assertEquals(1, captions)
    }

    @Test fun r1ModelAbsentIsHeldOfflineNoModelEvenWithAStrongFix() = runTest {
        places = listOf(fort()); online = false; layer = medium(pin, 900); tierOn = false
        poke()
        assertTrue(cards.isEmpty()); assertEquals(CardDelivery.HELD_OFFLINE_NO_MODEL, events.single().delivery); assertEquals(0, captions)
    }

    @Test fun r1OnlineIsUnchangedTheOnlineCheckRunsAndNoCaptionIsMade() = runTest {
        places = listOf(fort()); online = true; layer = medium(pin, 900)
        poke()
        assertEquals(1, calls.size); assertEquals(0, captions); assertTrue(cards.isEmpty()); assertEquals(PlaceOutcome.NONE, outcomes.single())
    }

    // ---- R1c: a guardrail stops the models: position-only with a strong fix ----

    @Test fun r1cThermalRefusalOfTheCaptionerGivesThePinCardWithAStrongFix() = runTest {
        places = listOf(fort()); online = false; layer = medium(pin, 900); caption = Result.failure(CaptionRefused(CaptionRefusal.THERMAL))
        poke()
        assertEquals(PlaceOutcome.PIN_FIRST, outcomes.single()); assertEquals(PlaceConfidence.PIN, cards.single().confidence); assertEquals(HistoryKind.PIN, events.single().kind); assertNull(events.single().delivery)
        assertTrue(logs.toString(), logs.any { "reason=position_only_guard" in it })
    }

    @Test fun r1cBatterySaverAndLowBatteryRefusalsAlsoCount() = runTest {
        places = listOf(fort()); online = false; layer = medium(pin, 900); caption = Result.failure(CaptionRefused(CaptionRefusal.BATTERY_SAVER))
        poke(); assertEquals(PlaceOutcome.PIN_FIRST, outcomes.last())
        reset(); caption = Result.failure(CaptionRefused(CaptionRefusal.BATTERY_LOW))
        poke(); assertEquals(PlaceOutcome.PIN_FIRST, outcomes.last()); assertEquals(1, cards.size)
    }

    @Test fun r1cAWeakOrStaleFixKeepsTheHold() = runTest {
        places = listOf(fort()); online = false; layer = medium(pin, 900); caption = Result.failure(CaptionRefused(CaptionRefusal.THERMAL)); fix = PlaceFix(CLAT, CLON, 3_000, 30f)
        poke()
        assertTrue(cards.isEmpty()); assertEquals(CardDelivery.HELD_NOT_ADMITTED, events.single().delivery)
    }

    @Test fun r1cARefusalThatIsNotAGuardrailKeepsTheHold() = runTest {
        places = listOf(fort()); online = false; layer = medium(pin, 900); caption = Result.failure(CaptionRefused(CaptionRefusal.MODEL_MISSING))
        poke()
        assertTrue(cards.isEmpty()); assertEquals(PlaceOutcome.HELD, outcomes.single())
    }

    @Test fun r1cASeededPlaceGetsTheNearbyCardOnlyWhenTheFixIsInsideItsRadius() = runTest {
        places = listOf(cp("wd:Q1", "Alpha", radius = 50)); online = false; caption = Result.failure(CaptionRefused(CaptionRefusal.THERMAL))
        poke()
        assertEquals(PlaceOutcome.NEARBY, outcomes.single()); assertEquals(PlaceConfidence.NEARBY, cards.single().confidence)
        reset()
        places = listOf(cp("wd:Q1", "Alpha", radius = 50, lat = CLAT + 0.0007)) // about 78 m from the centre, radius 50: outside
        poke()
        assertTrue(cards.isEmpty()); assertEquals(PlaceOutcome.HELD, outcomes.single())
    }

    @Test fun r1cTheOnlineAdmissionGateKeepsItsG1RuleNoCallNoCard() = runTest {
        places = listOf(fort()); layer = medium(pin, 900); admit = false; why = "heat"
        poke()
        assertTrue(cards.isEmpty()); assertTrue(calls.isEmpty()); assertEquals(PlaceOutcome.NOT_ADMITTED, outcomes.single())
    }

    @Test fun r1cSeveralClosePinsNeverGetAGuessedRoom() = runTest {
        val pin2 = "user:00000000-0000-0000-0000-000000000002"
        places = listOf(cp(pin, "Room A", radius = 30), cp(pin2, "Room B", radius = 30, lat = CLAT + 0.0002)); online = false; layer = medium(pin, 900); caption = Result.failure(CaptionRefused(CaptionRefusal.THERMAL))
        poke()
        assertTrue(cards.isEmpty())
    }

    @Test fun r1cNoReferencePhotoPlaceNeedsAStrongLockForThePositionOnlyCard() = runTest {
        pol = PlacePolicy(confirmedOnly = true, noPhotoByGps = true); withRefs = emptySet(); online = true; admit = false; why = "heat"
        places = listOf(cp("wd:Q1", "Alpha", radius = 50))
        poke()
        assertEquals("heat guard + strong lock + no reference: position-only card (the outcome stays NOT_ADMITTED)", PlaceConfidence.NEARBY, cards.single().confidence)
        reset(); fix = PlaceFix(CLAT, CLON, 3_000, 30f)
        poke()
        assertTrue("accuracy 30 m is not a strong lock", cards.isEmpty())
        reset(); fix = PlaceFix(CLAT, CLON, 3_000, 10f); places = listOf(cp("wd:Q1", "Alpha", radius = 50, lat = CLAT + 0.0007))
        poke()
        assertTrue("outside the radius", cards.isEmpty())
    }

    @Test fun p21ANearbyPlaceThatFailsTheStrongLockStillBlocksTheNoPhotoGpsCard() = runTest {
        pol = PlacePolicy(confirmedOnly = true, noPhotoByGps = true); withRefs = emptySet(); online = true; admit = false; why = "heat"
        places = listOf(cp("wd:Q1", "Alpha", radius = 50), cp("wd:Q2", "Beta", radius = 20, lat = CLAT + 0.0007)) // Beta: 78 m away, outside its radius, 58 m from its edge
        poke()
        assertTrue("two places within 100 m: ambiguous, whatever the lock", cards.isEmpty())
    }

    @Test fun p21AHeldPinWithAnotherPlaceWithin100mGetsNoPositionOnlyCard() = runTest {
        places = listOf(fort(), cp("wd:Q2", "Beta", radius = 20, lat = CLAT + 0.0003)); online = false; layer = medium(pin, 900); caption = Result.failure(CaptionRefused(CaptionRefusal.THERMAL))
        poke()
        assertTrue(cards.isEmpty()); assertEquals(PlaceOutcome.HELD, outcomes.single())
        reset(); places = listOf(fort(), cp("wd:Q2", "Beta", radius = 20, lat = CLAT + 0.0030)) // 330 m away: no longer a neighbour
        poke(); assertEquals(PlaceOutcome.PIN_FIRST, outcomes.last())
    }

    @Test fun p22AFixThatAgedPast60SecondsBeforePublicationGivesNoPositionOnlyCard() = runTest {
        places = listOf(fort()); online = false; layer = medium(pin, 900); caption = Result.failure(CaptionRefused(CaptionRefusal.THERMAL))
        captionTakesMs = 58_000L // the fix was 3 s old when taken: 61 s at publication
        poke()
        assertTrue(cards.isEmpty()); assertEquals(PlaceOutcome.HELD, outcomes.single()); assertTrue(logs.toString(), logs.any { "reason=position_fix_stale" in it })
        reset(); captionTakesMs = 40_000L // 43 s: still fresh
        poke(); assertEquals(PlaceOutcome.PIN_FIRST, outcomes.last())
    }

    @Test fun p22TheNearbyGuardCardAlsoRechecksTheFixAge() = runTest {
        places = listOf(cp("wd:Q1", "Alpha", radius = 50)); online = false; caption = Result.failure(CaptionRefused(CaptionRefusal.THERMAL)); captionTakesMs = 58_000L
        poke()
        assertTrue(cards.isEmpty()); assertEquals(PlaceOutcome.HELD, outcomes.single())
    }

    @Test fun p23APositionOnlyVisitDoesNotBlockALaterPhotoConfirmedCard() = runTest {
        holder = PlaceCardHolder { now }; legacyOffline()
        poke(); assertEquals(PlaceConfidence.NEARBY, shown()?.confidence)
        holder!!.clear(); advance(31 * 60_000L) // the 30 min window is over; the position-only visit is still live
        layer = PhotoLayerOutcome.Decided(PhotoConfirm.Result(PhotoConfirm.Outcome.ACCEPT, PhotoConfirm.PlaceScore("wd:Q1", 960, RefKind.OWN, PhotoConfirm.Level.HIGH), listOf("wd:Q1"), listOf(PhotoConfirm.PlaceScore("wd:Q1", 960, RefKind.OWN, PhotoConfirm.Level.HIGH)), null), 1)
        poke(); assertEquals("the photo confirmed the place: it shows", PlaceConfidence.PHOTO, shown()?.confidence)
    }

    @Test fun p23APositionOnlyVisitDoesNotBlockALaterOfflineMaybeCard() = runTest {
        holder = PlaceCardHolder { now }; legacyOffline(); places = listOf(cp("wd:Q1", "Old fort", radius = 50)); useTier = false
        poke(); assertEquals(PlaceConfidence.NEARBY, shown()?.confidence)
        holder!!.clear(); advance(31 * 60_000L); useTier = true
        poke(); assertEquals(PlaceConfidence.MAYBE, shown()?.confidence)
    }

    @Test fun p23APositionOnlyVisitStillWithholdsAnotherPositionOnlyCard() = runTest {
        holder = PlaceCardHolder { now }; legacyOffline(); useTier = false
        poke(); assertEquals(PlaceConfidence.NEARBY, shown()?.confidence)
        holder!!.clear(); advance(31 * 60_000L)
        poke(); assertNull(shown())
    }

    @Test fun p24AnEmptyAreaAbsenceOf40MinutesStartsANewVisitOnReturn() = runTest {
        holder = PlaceCardHolder { now }; legacyOffline()
        poke(); assertEquals("Alpha", shown()?.title); holder!!.clear()
        val home = places; val homeFix = fix
        advance(60_000L); fix = PlaceFix(CLAT + 0.003, CLON, 3_000, 10f); places = emptyList(); poke() // 330 m away, no candidates: the pack returns empty
        advance(40 * 60_000L); fix = homeFix; places = home; poke() // the FIRST fix back is inside: the elapsed outside interval ends the visit
        assertEquals("a new visit", "Alpha", shown()?.title)
    }

    @Test fun p24AShortAbsenceKeepsTheVisit() = runTest {
        holder = PlaceCardHolder { now }; legacyOffline()
        poke(); assertEquals("Alpha", shown()?.title); holder!!.clear()
        val home = places; val homeFix = fix
        advance(60_000L); fix = PlaceFix(CLAT + 0.003, CLON, 3_000, 10f); places = emptyList(); poke()
        advance(5 * 60_000L); fix = homeFix; places = home; poke()
        advance(31 * 60_000L); poke()
        assertNull("5 min away: the same visit, still once", shown())
    }

    @Test fun p26AClusterCardCarriesTheIdThatIsCheckedAndRecordedForADismissal() = runTest {
        val pin2 = "user:00000000-0000-0000-0000-000000000002"
        holder = PlaceCardHolder { now }; pol = PlacePolicy(); v2 = true; places = listOf(cp(pin, "Room A", radius = 30), cp(pin2, "Room B", radius = 30, lat = CLAT + 0.0002))
        poke(); val c = shown()!!; assertEquals(PlaceConfidence.PIN, c.confidence); assertTrue("a cluster card", c.title.contains("pins"))
        assertEquals("the suppression identity is the stable key of the member set", PlaceCards.clusterKey(listOf(pin, pin2)), c.placeId)
        advance(3_000); holder!!.dismiss(c.cardId, hide = true)
        advance(31 * 60_000L); flight.visits.clear(); poke(); assertNull("the dismissed cluster stays hidden", shown())
    }

    // ---- R2-1: the GPS ambiguity is judged on the UNCAPPED location candidates ----

    @Test fun r21ASecondVenueDroppedByTheCapStillBlocksTheNoPhotoGpsCard() = runTest {
        pol = PlacePolicy(confirmedOnly = true, noPhotoByGps = true); withRefs = emptySet(); online = true; admit = false; why = "heat"
        val alpha = cp("wd:Q1", "Alpha", radius = 50); val beta = cp("wd:Q2", "Beta", radius = 20, lat = CLAT + 0.0003) // Beta: 33 m away, inside 100 m
        places = listOf(alpha); allNearby = listOf(alpha, beta) // the capped model list lost Beta
        poke()
        assertTrue("two places within 100 m: ambiguous", cards.isEmpty()); assertEquals(PlaceOutcome.NOT_ADMITTED, outcomes.single())
        reset(); allNearby = emptyList() // the pack supplied no uncapped list: the legacy list stands
        poke(); assertEquals(PlaceConfidence.NEARBY, cards.single().confidence)
    }

    @Test fun r21ASecondVenueDroppedByTheCapStillBlocksTheGuardrailFallbackCard() = runTest {
        online = false; caption = Result.failure(CaptionRefused(CaptionRefusal.THERMAL))
        val alpha = cp("wd:Q1", "Alpha", radius = 50); val beta = cp("wd:Q2", "Beta", radius = 20, lat = CLAT + 0.0003)
        places = listOf(alpha); allNearby = listOf(alpha, beta)
        poke()
        assertTrue(cards.isEmpty()); assertEquals(PlaceOutcome.HELD, outcomes.single())
        reset(); allNearby = listOf(alpha)
        poke(); assertEquals(PlaceOutcome.NEARBY, outcomes.last())
    }

    @Test fun r21APinHeldByTheGuardrailIsAlsoJudgedOnTheUncappedList() = runTest {
        places = listOf(fort()); online = false; layer = medium(pin, 900); caption = Result.failure(CaptionRefused(CaptionRefusal.THERMAL))
        allNearby = listOf(fort(), cp("wd:Q2", "Beta", radius = 20, lat = CLAT + 0.0003))
        poke()
        assertTrue(cards.isEmpty()); assertEquals(PlaceOutcome.HELD, outcomes.single())
    }

    // ---- R2-2: a strong-fix GPS card re-checks the fix age at its fenced publication, from the provider's own capture time ----

    @Test fun r22AnOrdinaryPinFirstCardIsDroppedWhenTheFixAgedPast60SecondsBeforePublication() = runTest {
        pol = PlacePolicy(); places = listOf(fort()); packTakesMs = 58_000L // a slow pack lookup: the 3 s old fix is 61 s old at publication
        poke()
        assertTrue(cards.isEmpty()); assertEquals(PlaceOutcome.DROPPED, outcomes.single()); assertTrue(logs.toString(), logs.any { "position_fix_stale" in it })
        reset(); packTakesMs = 40_000L
        poke(); assertEquals(PlaceOutcome.PIN_FIRST, outcomes.last()); assertEquals(1, cards.size)
    }

    @Test fun r22AClusterCardIsDroppedWhenTheFixAgedPast60SecondsBeforePublication() = runTest {
        val pin2 = "user:00000000-0000-0000-0000-000000000002"
        pol = PlacePolicy(); places = listOf(cp(pin, "Room A", radius = 30), cp(pin2, "Room B", radius = 30, lat = CLAT + 0.0002)); packTakesMs = 58_000L
        poke()
        assertTrue(cards.isEmpty()); assertEquals(PlaceOutcome.DROPPED, outcomes.single())
    }

    @Test fun r22TheProvidersCaptureTimestampWinsOverTheAgeSampledEarlier() = runTest {
        pol = PlacePolicy(); places = listOf(fort()); packTakesMs = 57_000L
        fix = PlaceFix(CLAT, CLON, 3_000, 10f, capturedAtElapsedMs = now - 5_000) // the age says 3 s, the provider's monotonic stamp says it was taken 5 s ago: 62 s at publication
        poke()
        assertTrue("62 s by the provider's stamp", cards.isEmpty()); assertEquals(PlaceOutcome.DROPPED, outcomes.single())
        reset(); fix = PlaceFix(CLAT, CLON, 3_000, 10f) // no stamp: the age at the read, 60 s at publication, still allowed
        poke(); assertEquals(PlaceOutcome.PIN_FIRST, outcomes.last())
    }

    // ---- R2-3: a position-only pin card must not block stronger evidence ----

    private fun thermal() { caption = Result.failure(CaptionRefused(CaptionRefusal.THERMAL)) }
    private fun accept(id: String) = PhotoLayerOutcome.Decided(PhotoConfirm.Result(PhotoConfirm.Outcome.ACCEPT, PhotoConfirm.PlaceScore(id, 960, RefKind.OWN, PhotoConfirm.Level.HIGH), listOf(id), listOf(PhotoConfirm.PlaceScore(id, 960, RefKind.OWN, PhotoConfirm.Level.HIGH)), null), 1)

    @Test fun r23AThermalRefusalPinCardDoesNotVetoALaterPhotoConfirmedCardOfThePin() = runTest {
        holder = PlaceCardHolder { now }; places = listOf(fort()); online = false; v2 = true; layer = medium(pin, 900); thermal()
        poke(); assertEquals(PlaceOutcome.PIN_FIRST, outcomes.last()); assertEquals(PlaceConfidence.PIN, shown()?.confidence)
        holder!!.clear(); advance(31 * 60_000L); layer = accept(pin); online = true
        poke(); assertEquals("the photo confirmed the pin: it shows", PlaceConfidence.PHOTO, shown()?.confidence)
    }

    @Test fun r23AThermalRefusalPinCardDoesNotVetoALaterOfflineMaybeCard() = runTest {
        holder = PlaceCardHolder { now }; places = listOf(fort()); online = false; v2 = true; layer = medium(pin, 900); thermal()
        poke(); assertEquals(PlaceConfidence.PIN, shown()?.confidence)
        holder!!.clear(); advance(31 * 60_000L); caption = Result.success("a big fort wall")
        poke(); assertEquals(PlaceConfidence.MAYBE, shown()?.confidence)
    }

    @Test fun r23AnotherPositionOnlyPinCardIsStillWithheldByThePositionOnlyVisit() = runTest {
        holder = PlaceCardHolder { now }; places = listOf(fort()); online = false; v2 = true; layer = medium(pin, 900); thermal()
        poke(); assertEquals(PlaceConfidence.PIN, shown()?.confidence)
        holder!!.clear(); advance(31 * 60_000L)
        poke(); assertNull("same visit, same kind of card: still once", shown())
    }

    @Test fun r23TheExplicitRetryPassesAPositionOnlyVisitAtTheReservationToo() = runTest {
        holder = PlaceCardHolder { now }; pol = PlacePolicy(); places = listOf(fort()); v2 = true; retry = true
        flight.visits.begin(listOf(PinVisits.Spot(pin, CLAT, CLON, 30)), now, positionOnly = true)
        frameN++; sampler(this).retryRecent(RetryReason.PIN_CREATED, pin); runCurrent()
        assertEquals("the user just made the pin: the explicit reason shows its card", PlaceConfidence.PIN, shown()?.confidence)
    }

    @Test fun r23AnOrdinaryVisitStillBlocksTheExplicitCardNoMore() = runTest {
        holder = PlaceCardHolder { now }; pol = PlacePolicy(); places = listOf(fort()); v2 = true; retry = true
        flight.visits.begin(listOf(PinVisits.Spot(pin, CLAT, CLON, 30)), now) // a real visit
        frameN++; sampler(this).retryRecent(RetryReason.PIN_CREATED, pin); runCurrent()
        assertNull(shown())
    }

    // ---- R2-6: one stable suppression key per cluster (the sorted member ids), whichever pin the wearer is inside ----

    @Test fun r26ADismissedClusterStaysHiddenWhenTheWearerReturnsInsideAnotherMember() = runTest {
        val pin2 = "user:00000000-0000-0000-0000-000000000002"
        holder = PlaceCardHolder { now }; pol = PlacePolicy(); v2 = true; places = listOf(cp(pin, "Room A", radius = 30), cp(pin2, "Room B", radius = 30, lat = CLAT + 0.0002))
        fix = PlaceFix(CLAT, CLON, 3_000, 10f) // inside A: A is the nearest inside pin
        poke(); val c = shown()!!; assertTrue(c.title.contains("pins"))
        advance(3_000); holder!!.dismiss(c.cardId, hide = true)
        flight.visits.clear(); flight.clearCards(); advance(40 * 60_000L) // the wearer left and the visit is over
        fix = PlaceFix(CLAT + 0.0002, CLON, 3_000, 10f) // back inside B: B is now the nearest inside pin
        poke(); assertNull("the same cluster: still hidden", shown())
        assertEquals("the history keeps the real pin id", pin, events.single().placeId)
    }

    @Test fun r26TheKeyIsTheSortedMemberSetAndADifferentSetIsAnotherCluster() = runTest {
        assertEquals(PlaceCards.clusterKey(listOf("b", "a", "c")), PlaceCards.clusterKey(listOf("c", "a", "b")))
        assertTrue(PlaceCards.clusterKey(listOf("a", "b")) != PlaceCards.clusterKey(listOf("a", "c")))
    }

    // ---- R2-8: visits live on the monotonic clock ----

    /** A wall-clock correction: the wall clock jumps by [deltaMs] while the monotonic clock does not feel it. */
    private fun wallJump(deltaMs: Long) { now += deltaMs; monoSkew -= deltaMs }

    @Test fun r28AWallClockCorrectionDoesNotExtendAVisitPastItsThreeHourCap() = runTest {
        holder = PlaceCardHolder { now }; legacyOffline()
        poke(); assertEquals("Alpha", shown()?.title)
        holder!!.clear(); flight.clearCards()
        advance(3 * 3_600_000L + 60_000L) // 3 h 1 min of real time pass ...
        wallJump(-6 * 3_600_000L) // ... and the wall clock is then corrected back by 6 h
        poke(); assertEquals("the visit is over by the monotonic clock: a new visit", "Alpha", shown()?.title)
    }

    @Test fun r28ASeededVisitAgeIsConvertedOnceSoACorrectionCannotExtendIt() = runTest {
        holder = PlaceCardHolder { now }; pol = PlacePolicy(); online = false; v2 = true; useTier = false; places = listOf(fort())
        seedRows = listOf(PlaceSeed(pin, now - (2 * 3_600_000L + 50 * 60_000L), "PIN")) // a pin card 2 h 50 min ago, before the restart
        poke(); assertNull("the seeded visit is still live", shown())
        advance(11 * 60_000L); wallJump(-5 * 3_600_000L) // 3 h 1 min since the card, then the wall clock goes back
        poke(); assertEquals("the visit is over by the monotonic clock", PlaceConfidence.PIN, shown()?.confidence)
    }

    // ---- R3 (D23): repeats ----

    private fun legacyOffline() { pol = PlacePolicy(); online = false; v2 = true }
    private fun shown(): PlaceCard? = holder?.card?.value
    private fun advance(ms: Long) { now += ms }

    @Test fun r3aACardDismissedWithin10SecondsHidesThePlaceFor3Hours() = runTest {
        holder = PlaceCardHolder { now }; legacyOffline()
        poke(); val first = shown(); assertEquals("Alpha", first?.title)
        advance(5_000); assertTrue(holder!!.dismiss(first!!.cardId, hide = true)); assertNull(shown())
        advance(40 * 60_000L); poke(); assertNull("40 min later: still hidden (the 30 min dedupe is over)", shown())
        advance(2 * 3_600_000L); poke(); assertNull("2 h 45 min after the dismissal: still hidden", shown())
        advance(20 * 60_000L); poke(); assertEquals("3 h 5 min after: the place may show again", "Alpha", shown()?.title)
    }

    @Test fun r3aADismissalThatTheGlassesDoNotCallQuickHidesNothing() = runTest {
        holder = PlaceCardHolder { now }; legacyOffline()
        poke(); val first = shown()!!
        advance(10_000); assertTrue(holder!!.dismiss(first.cardId, hide = false))
        advance(31 * 60_000L); flight.visits.clear(); poke(); assertEquals("no hide (the visit is cleared to isolate the rule)", "Alpha", shown()?.title)
    }

    @Test fun r3aTheHideAlsoCoversAnOwnPinCard() = runTest {
        holder = PlaceCardHolder { now }; pol = PlacePolicy(); v2 = true; places = listOf(cp(pin, "My pin", radius = 30))
        poke(); val first = shown()!!; assertEquals(PlaceConfidence.PIN, first.confidence)
        advance(3_000); holder!!.dismiss(first.cardId, hide = true)
        advance(4 * 3_600_000L); flight.visits.clear(); poke(); assertEquals("after 3 h it may show", "My pin", shown()?.title)
        val second = shown()!!; advance(2_000); holder!!.dismiss(second.cardId, hide = true)
        advance(31 * 60_000L); flight.visits.clear(); poke(); assertNull("hidden again for 3 h", shown())
    }

    @Test fun r3aForgetAllEndsTheHide() = runTest {
        holder = PlaceCardHolder { now }; legacyOffline()
        poke(); advance(1_000); holder!!.dismiss(shown()!!.cardId, hide = true)
        holder!!.forgetDismissals(); advance(31 * 60_000L); flight.visits.clear(); poke(); assertEquals("Alpha", shown()?.title)
    }

    /** Place radius 100 m centred north of the origin; the wearer stands [dy] degrees of latitude off the centre. */
    private fun big() = cp("wd:Q1", "Alpha", radius = 100)

    @Test fun r3bTheSamePlaceIsNotShownAgainWithinItsRadiusPlus100m() = runTest {
        holder = PlaceCardHolder { now }; legacyOffline(); places = listOf(big())
        fix = PlaceFix(CLAT + 0.0009, CLON, 3_000, 10f) // about 100 m north of the centre
        poke(); assertEquals("Alpha", shown()?.title)
        holder!!.clear(); advance(5 * 60_000L); fix = PlaceFix(CLAT - 0.0009, CLON, 3_000, 10f) // 200 m from the first fix: inside radius 100 + 100, but not inside the old 30 m
        flight.visits.clear(); poke(); assertNull("inside radius + 100 m of the first card", shown())
    }

    @Test fun r3bFarEnoughFromTheFirstCardItMayShowAgainAfterTheWindow() = runTest {
        holder = PlaceCardHolder { now }; legacyOffline(); places = listOf(big())
        fix = PlaceFix(CLAT + 0.0009, CLON, 3_000, 10f)
        poke(); assertEquals("Alpha", shown()?.title)
        holder!!.clear(); advance(5 * 60_000L); fix = PlaceFix(CLAT - 0.0014, CLON, 3_000, 10f) // about 255 m from the first fix, 156 m from the centre (gap 56 m)
        flight.visits.clear(); poke(); assertEquals("Alpha", shown()?.title)
    }

    /** 9 Dec (owner): a pin that stays in frame is not a new sighting. Five minutes after its card, in frame with a score above the floor, it is NOT shown again. */
    @Test fun r3bThePinStaysQuietWhileItStaysInFrame() = runTest {
        holder = PlaceCardHolder { now }; legacyOffline(); places = listOf(big())
        fix = PlaceFix(CLAT + 0.0009, CLON, 3_000, 10f)
        poke(); assertEquals("Alpha", shown()?.title)
        holder!!.clear(); advance(5 * 60_000L); fix = PlaceFix(CLAT - 0.0009, CLON, 3_000, 10f); flight.visits.clear()
        layer = PhotoLayerOutcome.Decided(PhotoConfirm.Result(PhotoConfirm.Outcome.ACCEPT, PhotoConfirm.PlaceScore("wd:Q1", 960, RefKind.OWN, PhotoConfirm.Level.HIGH), listOf("wd:Q1"), listOf(PhotoConfirm.PlaceScore("wd:Q1", 960, RefKind.OWN, PhotoConfirm.Level.HIGH)), null), 1)
        poke(); assertNull("in frame inside the once-per-place window: no repeat", shown())
        // ten minutes later, still in frame, still inside the window: still quiet
        holder!!.clear(); advance(10 * 60_000L); flight.visits.clear(); poke(); assertNull(shown())
    }

    /** The window ending starts a new card, in frame or not. */
    @Test fun r3bAfterTheWindowAVisiblePinMayShowAgain() = runTest {
        holder = PlaceCardHolder { now }; legacyOffline(); places = listOf(big())
        fix = PlaceFix(CLAT + 0.0009, CLON, 3_000, 10f)
        poke(); assertEquals("Alpha", shown()?.title)
        holder!!.clear(); advance(31 * 60_000L); fix = PlaceFix(CLAT - 0.0009, CLON, 3_000, 10f); flight.visits.clear()
        layer = PhotoLayerOutcome.Decided(PhotoConfirm.Result(PhotoConfirm.Outcome.ACCEPT, PhotoConfirm.PlaceScore("wd:Q1", 960, RefKind.OWN, PhotoConfirm.Level.HIGH), listOf("wd:Q1"), listOf(PhotoConfirm.PlaceScore("wd:Q1", 960, RefKind.OWN, PhotoConfirm.Level.HIGH)), null), 1)
        poke(); assertEquals("Alpha", shown()?.title)
    }

    @Test fun r3bAMediumScoreUnderTheFloorIsNotInFrame() = runTest {
        holder = PlaceCardHolder { now }; legacyOffline(); places = listOf(big())
        fix = PlaceFix(CLAT + 0.0009, CLON, 3_000, 10f)
        poke(); assertEquals("Alpha", shown()?.title)
        holder!!.clear(); advance(5 * 60_000L); fix = PlaceFix(CLAT - 0.0009, CLON, 3_000, 10f); flight.visits.clear()
        layer = medium("wd:Q1", 800)
        poke(); assertNull(shown())
    }

    @Test fun r3cAPositionOnlyCardShowsOncePerVisit() = runTest {
        holder = PlaceCardHolder { now }; legacyOffline() // the place radius is 50 m, the wearer stands in it
        poke(); assertEquals("Alpha", shown()?.title)
        holder!!.clear(); advance(31 * 60_000L); poke(); assertNull("same visit, the 30 min window is over: still once", shown())
    }

    @Test fun r3cALongAbsenceStartsANewVisit() = runTest {
        holder = PlaceCardHolder { now }; legacyOffline()
        poke(); assertEquals("Alpha", shown()?.title); holder!!.clear()
        val home = fix
        advance(60_000L); fix = PlaceFix(CLAT + 0.003, CLON, 3_000, 10f); poke() // about 330 m away: outside radius + 50 m
        advance(32 * 60_000L); poke() // 10 min outside is long over
        advance(60_000L); fix = home; poke()
        assertEquals("a new visit", "Alpha", shown()?.title)
    }

    @Test fun r3cWithDedupeV2OffNothingChanges() = runTest {
        holder = PlaceCardHolder { now }; pol = PlacePolicy(); online = false; v2 = false
        poke(); assertEquals("Alpha", shown()?.title); holder!!.clear(); advance(31 * 60_000L); poke(); assertEquals("Alpha", shown()?.title)
    }
}
