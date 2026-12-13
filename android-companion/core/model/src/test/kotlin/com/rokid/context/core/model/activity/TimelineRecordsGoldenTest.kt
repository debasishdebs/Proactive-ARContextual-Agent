package com.rokid.context.core.model.activity

import com.rokid.context.core.model.MotionState
import com.rokid.context.core.model.context.Evidence
import com.rokid.context.core.model.context.PhoneActivity
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TimelineRecordsGoldenTest {
    private val ts = 1_765_000_000_000L
    private val tz = 330

    @Test fun metaGolden() = assertEquals(
        """{"v":1,"t":"meta","ts":1765000000000,"tz":330,"app":"1.9.3-s63","fusion":"default","glassesHash":"a1b2c3d4e5f6"}""",
        TimelineEncoder.encode(MetaRecord("1.9.3-s63", "default", "a1b2c3d4e5f6"), ts, tz),
    )

    @Test fun ctxGolden() {
        val inputs = ContextInputs.of(listOf(
            Evidence.GlassesMotion(ts - 4_000, MotionState.STILL, 0.92f),
            Evidence.ActivityTransition(ts - 600_000, PhoneActivity.WALKING, true),
            Evidence.Steps(ts - 1_000, 12),
        ), ts)
        val r = CtxRecord(
            "change", "WALKING", "REST", 0.8f, ts - 30_000, listOf("PHONE_WALK", "STEPS"), 0.25, false, true,
            mapOf("phone_activity" to "ON", "phone_steps" to "ON", "phone_speed" to "OFF"), inputs,
            PhBlock(81, false, true, true, "wifi", 0), GlBlock(true, true, false, 64, 5_000, 0, false, emptyList()),
        )
        assertEquals(
            """{"v":1,"t":"ctx","ts":1765000000000,"tz":330,"why":"change","st":"WALKING","cand":"REST","conf":0.8,"since":1764999970000,"rs":["PHONE_WALK","STEPS"],"pd":0.25,"vs":false,"apply":true,""" +
                """"src":{"phone_activity":"ON","phone_steps":"ON","phone_speed":"OFF"},"in":{"g":{"s":"STILL","sf":0.92,"age":4000},"ar":{"a":"WALKING","en":true,"age":600000},"stp":{"spm":12,"age":1000}},""" +
                """"ph":{"batt":81,"chg":false,"scr":true,"use":true,"net":"wifi","therm":0},"gl":{"link":true,"worn":true,"west":false,"batt":64,"battAge":5000,"buf":0,"paused":false,"po":[]}}""",
            TimelineEncoder.encode(r, ts, tz),
        )
    }

    @Test fun frameGolden() = assertEquals(
        """{"v":1,"t":"frame","ts":1765000000000,"tz":330,"wid":"f_0123456789abcdef","cap":1764999999000,"sid":"00ff00ff00ff00ff","seq":41,"mo":"STILL","dw":true,"bl":0.125,"lu":96,"gb":58,"w":640,"mk":false,""" +
            """"ctx":{"st":"REST","cand":"REST","conf":0.9,"rs":["GLASSES_STILL"],"age":2000},"ph":{"use":false,"scr":false,"chg":true,"batt":90,"net":"cell"},"gl":{"worn":true,"west":false}}""",
        TimelineEncoder.encode(
            FrameRecord("f_0123456789abcdef", ts - 1_000, "00ff00ff00ff00ff", 41, "STILL", true, 0.125f, 96, 58, 640, false,
                FrameCtx("REST", "REST", 0.9f, listOf("GLASSES_STILL"), 2_000), PhBlock(90, true, false, false, "cell", null), GlBlock(true, true, false, null, null, null, null, null)),
            ts, tz,
        ),
    )

    @Test fun hintGolden() = assertEquals(
        """{"v":1,"t":"hint","ts":1765000000000,"tz":330,"s":"WALKING","sf":0.1,"west":false,"ch":"default","same":true}""",
        TimelineEncoder.encode(HintRecord("WALKING", 0.1f, false, "default", true), ts, tz),
    )

    @Test fun sessGolden() {
        assertEquals("""{"v":1,"t":"sess","ts":1765000000000,"tz":330,"ev":"paused","po":["PHONE"]}""", TimelineEncoder.encode(SessRecord("paused", listOf("PHONE")), ts, tz))
        assertEquals("""{"v":1,"t":"sess","ts":1765000000000,"tz":330,"ev":"link_up"}""", TimelineEncoder.encode(SessRecord("link_up"), ts, tz))
    }

    @Test fun nullsAndNonFiniteNumbersAreAbsent() {
        val l = TimelineEncoder.encode(HintRecord("STILL", Float.NaN, null, null, false), ts, tz)!!
        assertFalse(l.contains("sf") || l.contains("west") || l.contains("\"ch\""), l)
    }

    @Test fun anUnsafeValueDropsTheRecord() {
        assertNull(TimelineEncoder.encode(MetaRecord("my phone", "default", null), ts, tz)) // a space = free text
        assertNull(TimelineEncoder.encode(SessRecord("not_an_event"), ts, tz))
        assertNull(TimelineEncoder.encode(HintRecord("Cafe Near Home", 0f, null, null, false), ts, tz))
    }

    @Test fun anUnsafeSessionIdBecomesAbsentNotARecordLoss() {
        val l = TimelineEncoder.encode(FrameRecord("f_1", null, "has space", null, "STILL", false, null, null, null, null, false, null, null, null), ts, tz)
        assertNotNull(l); assertFalse(l.contains("\"sid\""))
    }

    @Test fun anUnknownKeyIsRejectedByTheAllowList() {
        val j = JsonLine()
        var threw = false
        try { j.str("lat", "1") } catch (e: TimelineSchemaViolation) { threw = true }
        assertTrue(threw)
        threw = false
        try { JsonLine().str("caption", "x") } catch (e: TimelineSchemaViolation) { threw = true }
        assertTrue(threw)
    }

    @Test fun noKeyCanBeACoordinateTextNameOrAddress() {
        for (k in TimelineSchema.KEYS) for (b in TimelineSchema.BANNED_KEY_PARTS) assertFalse(k.contains(b), "key $k contains $b")
    }

    @Test fun synthetic1000LineScanHasNoPiiShapes() {
        // every emitted line is plain tokens: no space, no quote inside a value, no coordinate-like decimal pair
        val lines = (0 until 1000).map { i ->
            TimelineEncoder.encode(FrameRecord("f_${i.toString(16).padStart(16, '0')}", ts + i, "00ff00ff00ff00ff", i.toLong(), "STILL", false, 0.5f, 90, 50, 640, false, null, null, null), ts + i, tz)!!
        }
        val coord = Regex("-?\\d{1,3}\\.\\d{4,}")
        assertTrue(lines.none { coord.containsMatchIn(it) })
        assertTrue(lines.all { !it.contains('\n') })
    }

    // ---- P3: field-specific shapes for the opaque wire fields; token-shaped adversarial values that SAFE_VALUE alone would let through

    private val adversarial = listOf("Home_WiFi_5G", "AndroidAP_1234", "Free-Airport-WiFi", "aa:bb:cc:dd:ee:ff", "192.168.1.20", "J0hn_iPhone", "Pixel-7-Pro", "my.home.net", "Marriott_Guest")

    private fun frame(wid: String = "f_0123456789abcdef", sid: String? = "00ff00ff00ff00ff") =
        FrameRecord(wid, ts, sid, 1, "STILL", false, 0.5f, 90, 50, 640, false, null, null, null)

    @Test fun anAddressShapedAppVersionIsNotAVersion() {
        for (v in listOf("192.168.1.20", "10.0.0.1", "1.9.3.20")) assertFalse(TimelineSchema.APP.matches(v), v)
        for (ok in listOf("1.9.3", "1.0", "1.9.3-test", "1.9.3.rc1", "1.9.3+build5", "1.9.3-s63")) assertTrue(TimelineSchema.APP.matches(ok), ok)
    }

    @Test fun anSsidShapedSessionIdIsAbsentNotRecorded() {
        for (v in adversarial) {
            val l = TimelineEncoder.encode(frame(sid = v), ts, tz)!!
            assertFalse(l.contains(v), "sid $v leaked"); assertFalse(l.contains("\"sid\""), v)
        }
        for (ok in listOf("00ff00ff00ff00ff", "fixed", "mark")) assertTrue(TimelineEncoder.encode(frame(sid = ok), ts, tz)!!.contains("\"sid\":\"$ok\""))
    }

    @Test fun aNameOrAddressShapedFrameIdMakesTheRecordInvalid() {
        for (v in adversarial) assertNull(TimelineEncoder.encode(frame(wid = v), ts, tz), v)
        assertNull(TimelineEncoder.encode(frame(wid = "a".repeat(41)), ts, tz))
        assertNotNull(TimelineEncoder.encode(frame(wid = "g1765000000000_a1b2c3"), ts, tz))
    }

    @Test fun anSsidShapedHashIsDroppedFromHintAndMeta() {
        for (v in adversarial) {
            val h = TimelineEncoder.encode(HintRecord("STILL", 0.5f, null, v, true), ts, tz)!!
            assertFalse(h.contains(v)); assertFalse(h.contains("\"ch\""))
            val m = TimelineEncoder.encode(MetaRecord("1.9.3", v, v), ts, tz)!!
            assertFalse(m.contains(v)); assertTrue(m.contains("\"fusion\":\"default\"")); assertFalse(m.contains("glassesHash"))
        }
        assertTrue(TimelineEncoder.encode(HintRecord("STILL", 0.5f, null, "a1b2c3d4e5f6", true), ts, tz)!!.contains("\"ch\":\"a1b2c3d4e5f6\""))
    }

    @Test fun aThousandLinesWithAdversarialOpaqueFieldsNeverCarryOneOfThem() {
        val lines = (0 until 1000).map { i ->
            val v = adversarial[i % adversarial.size]
            listOfNotNull(
                TimelineEncoder.encode(frame(wid = if (i % 2 == 0) "f_${i.toString(16).padStart(16, '0')}" else v, sid = v), ts + i, tz),
                TimelineEncoder.encode(HintRecord("STILL", 0.5f, null, v, true), ts + i, tz),
                TimelineEncoder.encode(MetaRecord(if (i % 3 == 0) v else "1.9.3", v, v), ts + i, tz),
            )
        }.flatten()
        assertTrue(lines.isNotEmpty())
        for (l in lines) for (v in adversarial) assertFalse(l.contains(v), "$v in $l")
    }
}
