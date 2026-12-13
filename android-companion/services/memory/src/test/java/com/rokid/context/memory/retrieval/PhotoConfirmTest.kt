package com.rokid.context.memory.retrieval

import com.rokid.context.memory.retrieval.PhotoConfirm.Level
import com.rokid.context.memory.retrieval.PhotoConfirm.Outcome
import com.rokid.context.memory.retrieval.PhotoConfirm.PlaceRefs
import com.rokid.context.memory.retrieval.PhotoConfirm.Ref
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.sqrt

/** Pure decision tests with exact cosines: the query is (1,0); a reference at angle gives a chosen milli score. */
class PhotoConfirmTest {
    private val q = floatArrayOf(1f, 0f)
    /** A unit vector whose cosine with (1,0) rounds to [milli] / 1000. */
    private fun ref(milli: Int, kind: RefKind = RefKind.OWN): Ref { val c = milli / 1000.0; return Ref(kind, floatArrayOf(c.toFloat(), sqrt(1 - c * c).toFloat())) }
    private fun place(id: String, vararg r: Ref) = PlaceRefs(id, r.toList())
    private fun decide(vararg p: PlaceRefs, cfg: PhotoMatchConfig = PhotoMatchConfig.DEFAULT) = PhotoConfirm.decide(listOf(q), p.toList(), cfg)

    @Test fun `example defaults are the design numbers and clamp stays inside`() {
        val d = PhotoMatchConfig.DEFAULT
        assertEquals(KindThresholds(945, 846, 20), d.own); assertEquals(KindThresholds(967, 879, 20), d.ownCentroid); assertEquals(KindThresholds(945, 0, 20), d.web)
        assertTrue(d.web.floorOff)
        assertEquals(KindThresholds(999, 999, 200), KindThresholds(5000, 5000, 5000).clamped())
        assertEquals(KindThresholds(500, 500, 0), KindThresholds(1, 2, -5).clamped())
        assertEquals(KindThresholds(700, 700, 20), KindThresholds(700, 900, 20).clamped()) // floor never above high
        assertEquals(KindThresholds(700, 0, 20), KindThresholds(700, -3, 20).clamped())
    }

    @Test fun `HIGH is inclusive and a single place accepts`() {
        val r = decide(place("a", ref(945)))
        assertEquals(Outcome.ACCEPT, r.outcome); assertEquals("a", r.accepted!!.placeId); assertEquals(listOf("a"), r.candidates); assertNull(r.margin)
        assertEquals(Outcome.MEDIUM, decide(place("a", ref(944))).outcome)
    }

    @Test fun `margin is inclusive and a thin lead sends both to the narrowed list`() {
        val ok = decide(place("a", ref(960)), place("b", ref(940)))
        assertEquals(Outcome.ACCEPT, ok.outcome); assertEquals(20, ok.margin)
        val thin = decide(place("a", ref(960)), place("b", ref(941)))
        assertEquals(Outcome.MEDIUM, thin.outcome); assertEquals(listOf("a", "b"), thin.candidates); assertEquals(19, thin.margin)
    }

    @Test fun `two places at HIGH accept nothing and both stay`() {
        val r = decide(place("a", ref(990)), place("b", ref(950)), place("c", ref(600)))
        assertEquals(Outcome.MEDIUM, r.outcome); assertNull(r.accepted); assertEquals(listOf("a", "b"), r.candidates)
        assertEquals(Outcome.MEDIUM, decide(place("a", ref(950)), place("b", ref(950))).outcome) // an exact tie
    }

    @Test fun `FLOOR is inclusive and below it a place is dropped`() {
        val r = decide(place("a", ref(846)), place("b", ref(845)))
        assertEquals(listOf("a"), r.candidates); assertEquals(Level.MID, r.scores[0].level); assertEquals(Level.BELOW, r.scores[1].level)
        val all = decide(place("a", ref(500)), place("b", ref(100)))
        assertEquals(Outcome.BELOW, all.outcome); assertTrue(all.candidates.isEmpty())
    }

    @Test fun `places without a reference stay in the list`() {
        val r = decide(place("a", ref(500)), place("b"), place("c", ref(900)))
        assertEquals(Outcome.MEDIUM, r.outcome); assertEquals(listOf("b", "c"), r.candidates); assertEquals(1, r.noRef); assertEquals(2, r.withRef)
        val none = decide(place("a"), place("b"))
        assertEquals(Outcome.NO_REF, none.outcome); assertEquals(listOf("a", "b"), none.candidates)
        val lone = decide(place("a", ref(500)), place("b")) // the only referenced place is below the floor; the no-reference one stays
        assertEquals(Outcome.BELOW, lone.outcome); assertEquals(listOf("b"), lone.candidates)
    }

    @Test fun `any reference matching matches the whole place and a bad side does not drop it`() {
        val r = decide(place("a", ref(300), ref(950), ref(400)), place("b", ref(930)))
        assertEquals(Outcome.ACCEPT, r.outcome); assertEquals("a", r.accepted!!.placeId); assertEquals(20, r.margin)
        val keep = decide(place("a", ref(300), ref(900))) // one side far, another side mid: the place is mid, not below
        assertEquals(Level.MID, keep.scores[0].level)
    }

    @Test fun `each kind has its own HIGH and FLOOR`() {
        assertEquals(Outcome.MEDIUM, decide(place("a", ref(950, RefKind.OWN_CENTROID))).outcome) // centroid needs 967
        assertEquals(Outcome.ACCEPT, decide(place("a", ref(967, RefKind.OWN_CENTROID))).outcome)
        assertEquals(Level.BELOW, decide(place("a", ref(870, RefKind.OWN_CENTROID))).scores[0].level) // centroid floor 879
        assertEquals(Level.MID, decide(place("a", ref(870, RefKind.OWN))).scores[0].level)
        assertEquals(Outcome.ACCEPT, decide(place("a", ref(945, RefKind.WEB))).outcome)
    }

    @Test fun `the WEB floor is off so a low web photo never drops a place`() {
        val r = decide(place("a", ref(100, RefKind.WEB)))
        assertEquals(Level.MID, r.scores[0].level); assertEquals(listOf("a"), r.candidates); assertEquals(Outcome.MEDIUM, r.outcome)
        val mixed = decide(place("a", ref(100, RefKind.WEB), ref(500, RefKind.OWN)))
        assertEquals(Level.MID, mixed.scores[0].level) // the web reference keeps the place; the low own reference alone would drop it
        assertEquals(Level.BELOW, decide(place("a", ref(500, RefKind.OWN))).scores[0].level)
    }

    @Test fun `the margin of the winning reference's kind applies`() {
        val cfg = PhotoMatchConfig(own = KindThresholds(945, 846, 20), ownCentroid = KindThresholds(967, 879, 60), web = KindThresholds(945, 0, 5))
        assertEquals(Outcome.MEDIUM, decide(place("a", ref(980, RefKind.OWN_CENTROID)), place("b", ref(930)), cfg = cfg).outcome) // lead 50 < 60
        assertEquals(Outcome.ACCEPT, decide(place("a", ref(980, RefKind.OWN_CENTROID)), place("b", ref(900)), cfg = cfg).outcome)
        assertEquals(Outcome.ACCEPT, decide(place("a", ref(946, RefKind.WEB)), place("b", ref(941)), cfg = cfg).outcome) // web margin 5, lead 5
        assertEquals(Outcome.MEDIUM, decide(place("a", ref(946, RefKind.WEB)), place("b", ref(942)), cfg = cfg).outcome) // lead 4
    }

    @Test fun `a custom config is clamped before use`() {
        val wild = PhotoMatchConfig(KindThresholds(10, 5, 9999), KindThresholds(5000, 5000, -1), KindThresholds(700, 800, 0))
        val r = decide(place("a", ref(999)), cfg = wild)
        assertEquals(Outcome.ACCEPT, r.outcome)
    }

    @Test fun `empty and unusable inputs never throw`() {
        assertEquals(Outcome.SKIP, PhotoConfirm.decide(emptyList(), listOf(place("a", ref(990)))).outcome)
        assertEquals(Outcome.SKIP, PhotoConfirm.decide(listOf(floatArrayOf()), listOf(place("a", ref(990)))).outcome)
        assertEquals(Outcome.SKIP, PhotoConfirm.decide(listOf(floatArrayOf(0f, 0f)), listOf(place("a", ref(990)))).outcome)
        assertEquals(Outcome.SKIP, PhotoConfirm.decide(listOf(floatArrayOf(Float.NaN, 1f)), listOf(place("a", ref(990)))).outcome)
        val skip = PhotoConfirm.decide(emptyList(), listOf(place("a"), place("b")))
        assertEquals(listOf("a", "b"), skip.candidates)
        assertEquals(Outcome.NO_REF, PhotoConfirm.decide(listOf(q), emptyList()).outcome)
        val bad = decide(place("a", Ref(RefKind.OWN, floatArrayOf()), Ref(RefKind.OWN, floatArrayOf(0f, 0f)), Ref(RefKind.OWN, floatArrayOf(1f, 0f, 0f)), Ref(RefKind.OWN, floatArrayOf(Float.POSITIVE_INFINITY, 0f))))
        assertEquals(Outcome.NO_REF, bad.outcome); assertEquals(Level.NO_REF, bad.scores[0].level)
    }

    @Test fun `best of k scores each query vector and keeps the best`() {
        val far = floatArrayOf(0f, 1f)
        val r = PhotoConfirm.decide(listOf(far, q), listOf(place("a", ref(950))))
        assertEquals(Outcome.ACCEPT, r.outcome)
        val mean = PhotoConfirm.decide(listOf(far), listOf(place("a", ref(950))))
        assertEquals(Outcome.BELOW, mean.outcome)
    }

    @Test fun `duplicate place ids merge and the order of equal inputs does not matter`() {
        val r = decide(place("a", ref(400)), place("a", ref(950)))
        assertEquals(Outcome.ACCEPT, r.outcome); assertEquals(1, r.scores.size)
        val x = decide(place("a", ref(960)), place("b", ref(940))); val y = decide(place("b", ref(940)), place("a", ref(960)))
        assertEquals(x.accepted!!.placeId, y.accepted!!.placeId); assertEquals(x.margin, y.margin)
    }

    @Test fun `buckets are fixed words`() {
        assertEquals("na", PhotoConfirm.scoreBucket(null)); assertEquals("lt945", PhotoConfirm.scoreBucket(944)); assertEquals("ge970", PhotoConfirm.scoreBucket(970))
        assertEquals("na", PhotoConfirm.marginBucket(null)); assertEquals("neg", PhotoConfirm.marginBucket(-1)); assertEquals("lt25", PhotoConfirm.marginBucket(24)); assertEquals("ge50", PhotoConfirm.marginBucket(50))
    }
}

/** The match mode for several reference photos of one place (RefAggregate). Defaults: OWN high 945, floor 846. */
class PhotoConfirmAggregateTest {
    private val q = floatArrayOf(1f, 0f)
    private fun ref(milli: Int, kind: RefKind = RefKind.OWN): PhotoConfirm.Ref { val c = milli / 1000.0; return PhotoConfirm.Ref(kind, floatArrayOf(c.toFloat(), sqrt(1 - c * c).toFloat())) }
    private fun level(mode: RefAggregate, vararg r: PhotoConfirm.Ref) =
        PhotoConfirm.decide(listOf(q), listOf(PhotoConfirm.PlaceRefs("a", r.toList())), PhotoMatchConfig(aggregate = mode)).scores.single().level

    @Test fun `one reference is the same in every mode`() {
        for (m in RefAggregate.entries) { assertEquals(PhotoConfirm.Level.HIGH, level(m, ref(960))); assertEquals(PhotoConfirm.Level.BELOW, level(m, ref(500))) }
    }

    @Test fun `best match - one angle that matches is enough, the others may be far off`() {
        assertEquals(PhotoConfirm.Level.HIGH, level(RefAggregate.BEST, ref(960), ref(500), ref(480)))
    }

    @Test fun `majority - more than half must be high`() {
        assertEquals(PhotoConfirm.Level.BELOW, level(RefAggregate.MAJORITY, ref(960), ref(500), ref(480)))   // 1 of 3
        assertEquals(PhotoConfirm.Level.HIGH, level(RefAggregate.MAJORITY, ref(960), ref(950), ref(480)))    // 2 of 3
        assertEquals(PhotoConfirm.Level.BELOW, level(RefAggregate.MAJORITY, ref(960), ref(500)))             // exactly half is not more than half
    }

    @Test fun `majority middle level counts the floor and a high reference also counts as at the floor`() {
        assertEquals(PhotoConfirm.Level.MID, level(RefAggregate.MAJORITY, ref(900), ref(880), ref(500)))     // two of three at or above the floor, none high
        assertEquals(PhotoConfirm.Level.MID, level(RefAggregate.MAJORITY, ref(960), ref(880), ref(500)))     // 1 high + 1 mid of 3: a majority at the floor but not a majority high
    }

    @Test fun `average - the mean against the numbers of the best reference's kind`() {
        assertEquals(PhotoConfirm.Level.HIGH, level(RefAggregate.AVERAGE, ref(990), ref(900)))               // mean 945 = HIGH, inclusive
        assertEquals(PhotoConfirm.Level.MID, level(RefAggregate.AVERAGE, ref(990), ref(800)))                // mean 895: mid
        assertEquals(PhotoConfirm.Level.BELOW, level(RefAggregate.AVERAGE, ref(990), ref(500)))              // mean 745: below
    }

    @Test fun `the mode survives clamping and defaults to best`() {
        assertEquals(RefAggregate.BEST, PhotoMatchConfig.DEFAULT.aggregate)
        assertEquals(RefAggregate.MAJORITY, PhotoMatchConfig(aggregate = RefAggregate.MAJORITY).clamped().aggregate)
    }

    @Test fun `an accepted place under majority needs the same margin over the other place`() {
        val cfg = PhotoMatchConfig(aggregate = RefAggregate.MAJORITY)
        val r = PhotoConfirm.decide(listOf(q), listOf(PhotoConfirm.PlaceRefs("a", listOf(ref(960), ref(955))), PhotoConfirm.PlaceRefs("b", listOf(ref(700)))), cfg)
        assertEquals(PhotoConfirm.Outcome.ACCEPT, r.outcome); assertEquals("a", r.accepted!!.placeId)
    }

    @Test fun `average - the margin compares mean with mean, not the winner's mean with the runner-up's best`() {
        val cfg = PhotoMatchConfig(aggregate = RefAggregate.AVERAGE)
        val r = PhotoConfirm.decide(listOf(q), listOf(PhotoConfirm.PlaceRefs("a", listOf(ref(960), ref(960))), PhotoConfirm.PlaceRefs("b", listOf(ref(990), ref(500)))), cfg)
        assertEquals(PhotoConfirm.Outcome.ACCEPT, r.outcome); assertEquals("a", r.accepted!!.placeId)
        assertEquals(215, r.margin) // 960 - mean(990, 500) = 745
        // the best-match mode keeps its old comparison: b's best (990) beats a (960), so the thin lead is not enough and nothing is accepted
        val best = PhotoConfirm.decide(listOf(q), listOf(PhotoConfirm.PlaceRefs("a", listOf(ref(960), ref(960))), PhotoConfirm.PlaceRefs("b", listOf(ref(990), ref(500)))), PhotoMatchConfig())
        assertTrue(best.outcome != PhotoConfirm.Outcome.ACCEPT || best.accepted!!.placeId == "b")
    }
}
