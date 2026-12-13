package com.rokid.context.canvas.dump

import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.rokid.context.activity.TimelineReader
import com.rokid.context.activity.TimelineStore
import com.rokid.context.canvas.moment.MomentBuilder
import com.rokid.context.canvas.moment.MomentFixture
import com.rokid.context.canvas.moment.MomentFixture.Companion.MS
import com.rokid.context.canvas.moment.MomentFixture.Companion.SEC
import com.rokid.context.core.model.activity.FrameCtx
import com.rokid.context.core.model.activity.FrameRecord
import com.rokid.context.core.model.activity.GlBlock
import com.rokid.context.core.model.activity.HintRecord
import com.rokid.context.core.model.activity.PhBlock
import com.rokid.context.core.model.activity.SessRecord
import com.rokid.context.core.model.activity.TimelineEncoder
import com.rokid.context.core.model.activity.TimelineRecord
import com.rokid.context.memory.db.DatabaseFactory
import com.rokid.context.memory.db.ForgetTombstoneEntity
import com.rokid.context.memory.db.FrameMetaEntity
import com.rokid.context.memory.db.MomentLocationEntity
import com.rokid.context.memory.db.MomentTombstoneEntity
import com.rokid.context.memory.db.PlaceCardLogEntity
import com.rokid.context.memory.db.SceneEntity
import com.rokid.context.memory.db.ScenePartEntity
import com.rokid.context.memory.forget.MomentForget
import com.rokid.context.memory.moment.MomentId
import com.rokid.context.memory.place.UserPlace
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import java.io.File
import java.nio.file.Files

/** The activity export join (design 2026-12-08 sections 4.3 and 4.4) over a real in-memory database and real day files. */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34])
class ActivityJoinTest {
    private val db = DatabaseFactory.inMemory(ApplicationProvider.getApplicationContext())
    private val fx = MomentFixture(db)
    private val builder = MomentBuilder(db)
    private val root = Files.createTempDirectory("aj").toFile()
    private val dir = File(root, TimelineStore.DIR)
    private val store = TimelineStore(dir, generation = { 0L })
    private val day = TimelineStore.dayOf(MS, 0)
    private var pins: List<UserPlace> = emptyList()
    private var nowMs = MS + 3_600_000L
    @After fun close() { db.close(); root.deleteRecursively() }

    private fun reader() = DumpReader(db, { pins }, "9.9.9", { nowMs }, { byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte()) }, TimelineReader({ dir }, store::flush), { Triple(store.writeFail, store.dropped, store.invalid) })
    private fun id(s: Int) = MomentId.format(SEC + s)
    private fun put(r: TimelineRecord, ts: Long, tz: Int = 0) { store.add(ts, tz, TimelineEncoder.encode(r, ts, tz)!!) }
    private fun frameRec(wid: String, capMs: Long, ts: Long = capMs + 500, ctx: String = "REST", use: Boolean = false) =
        FrameRecord(wid, capMs, "s1", 1, "STILL", false, 0.1f, 90, 55, 640, false, FrameCtx(ctx, ctx, 0.9f, listOf("GLASSES_STILL"), 1000), PhBlock(80, false, true, use, "wifi", 0), GlBlock(true, true, false, null, null, null, null, null)).also { put(it, ts) }

    /** A captured Moment second with a wire id on its frame_meta. */
    private suspend fun seed(s: Int, wire: String? = "w$s", space: String? = null) {
        fx.frame("f$s", MS + s * 1000L, captured = false)
        db.frameMetaDao().upsert(FrameMetaEntity("f$s", wire, "sess", "STILL", false, 0.1f, "dh", "ph", 640, 0.5f, null, "c1", null, space, 1, capturedAtMs = MS + s * 1000L, intentLabel = "COMPUTER_WORK", intentConf = 0.8f))
        fx.memory("m$s", "f$s", text = "memory text $s", createdAt = MS + s * 1000L)
        builder.build(listOf(id(s)))
    }
    private fun loc(m: String, anchor: String, at: Long, lat: Double, lon: Double, cls: String? = null) = MomentLocationEntity(m, at, "FRAME", anchor, lat, lon, 30.0, 5_000, "ZONE_STREAM", cls, null, 7)
    private fun q(vararg inc: String, kinds: Set<String> = TimelineReader.ALL_KINDS, after: Long = 0, limit: Int = 200, maxBytes: Int = ActivityQuery.DEFAULT_PAGE_BYTES) =
        ActivityQuery(day, after, limit, kinds, text = "-text" !in inc, vecImage = "vec_image" in inc, vecText = "vec_text" in inc, loc = "loc" in inc, join = "-join" !in inc, maxBytes = maxBytes)
    private fun page(vararg inc: String, kinds: Set<String> = TimelineReader.ALL_KINDS) = runBlocking { reader().activityPage(q(*inc, kinds = kinds))!! }
    private fun frames(p: ActivityPage) = p.items.map { it.json }.filter { it["t"]!!.jsonPrimitive.content == "frame" }
    private fun JsonObject.j() = this["join"]!!.jsonObject

    @Test fun aFrameIsJoinedByWireIdToItsMomentSceneCaptionAndMemories() = runBlocking {
        seed(5)
        db.sceneDao().replace(SceneEntity("s1", 1, MS, MS + 1000, MS + 9000, "CAP_5_MIN", null, null, "WALKING", 1, 9), listOf(ScenePartEntity("s1", "MOMENT", id(5), "h", MS + 5000)))
        frameRec("w5", MS + 5000)
        val f = frames(page()).single(); val j = f.j()
        assertEquals("f5", j["frameId"]!!.jsonPrimitive.content); assertEquals(id(5), j["momentId"]!!.jsonPrimitive.content)
        assertEquals("s1", j["sceneId"]!!.jsonPrimitive.content); assertEquals("WALKING", j["sceneActivity"]!!.jsonPrimitive.content)
        assertEquals("c1", j["clusterId"]!!.jsonPrimitive.content)
        assertEquals("COMPUTER_WORK", j["intent"]!!.jsonObject["l"]!!.jsonPrimitive.content)
        assertEquals("memory text 5", j["memories"]!!.jsonArray.single().jsonObject["text"]!!.jsonPrimitive.content)
        assertEquals("REST", j["weak"]!!.jsonObject["ctx"]!!.jsonPrimitive.content); assertEquals("STILL", j["weak"]!!.jsonObject["motion"]!!.jsonPrimitive.content)
        assertEquals("false", j["weak"]!!.jsonObject["phoneUse"]!!.jsonPrimitive.content)
        assertEquals(0, j["labels"]!!.jsonArray.size)
        assertEquals("$day:0", f["id"]!!.jsonPrimitive.content) // "<day>:<byte offset>"
        assertTrue(f["hour"] != null && f["dow"] != null)
    }

    @Test fun theMomentExportNowCarriesWireFrameIdAndSessionId() = runBlocking {
        seed(5)
        val fr = reader().moments(0, Long.MAX_VALUE, null, 200).single().json["frames"]!!.jsonArray.single().jsonObject
        assertEquals("w5", fr["wireFrameId"]!!.jsonPrimitive.content); assertEquals("sess", fr["sessionId"]!!.jsonPrimitive.content)
    }

    @Test fun aForgottenFrameAndATombstonedMomentAreDroppedAndCounted() = runBlocking {
        seed(5); seed(6); seed(7)
        db.forgetDao().insertTombstone(ForgetTombstoneEntity("f6", 1))
        db.momentDao().insertTombstones(listOf(MomentTombstoneEntity(id(7), 1)))
        frameRec("w5", MS + 5000); frameRec("w6", MS + 6000); frameRec("w7", MS + 7000)
        val p = page()
        assertEquals(listOf("w5"), frames(p).map { it["wid"]!!.jsonPrimitive.content }); assertEquals(2, p.gone)
    }

    @Test fun aYoungUnmatchedFrameKeepsNullJoinAndAnOldOneIsDropped() = runBlocking {
        nowMs = MS + 1_000 + 86_400_001L // wOld is just over 24 h old, wNew just under; both lines are in the same day file
        frameRec("w9001", MS + 5000, ts = MS + 3_000); frameRec("w9002", MS + 6000, ts = MS + 1_000)
        val p = page()
        assertEquals(listOf("w9001"), frames(p).map { it["wid"]!!.jsonPrimitive.content }); assertEquals(JsonNull, frames(p).single()["join"]); assertEquals(1, p.gone)
    }

    @Test fun noCoordinatesUnlessLocIsAskedAndThenTheyAreThere() = runBlocking {
        seed(5)
        db.momentLocationDao().insertIfAbsent(loc(id(5), "f5", MS + 5000, 12.5, 77.25))
        frameRec("w5", MS + 5000)
        val plain = page().items.joinToString { it.json.toString() }
        assertFalse(plain, "12.5" in plain || "77.25" in plain || "\"lat\"" in plain || "\"lon\"" in plain || "\"loc\"" in plain)
        val withLoc = frames(page("loc")).single().j()["loc"]!!.jsonObject
        assertEquals(12.5, withLoc["lat"]!!.jsonPrimitive.content.toDouble(), 0.0); assertEquals(77.25, withLoc["lon"]!!.jsonPrimitive.content.toDouble(), 0.0)
    }

    @Test fun placeClassFromAPinRadiusThenACardThenNoneThenUnknown() = runBlocking {
        seed(5); seed(6); seed(7); seed(8)
        db.momentLocationDao().insertIfAbsent(loc(id(5), "f5", MS + 5000, 12.5, 77.25))       // inside the home pin
        db.momentLocationDao().insertIfAbsent(loc(id(6), "f6", MS + 6000, 12.6, 77.35))       // far away, a card named it
        db.momentLocationDao().insertIfAbsent(loc(id(7), "f7", MS + 7000, 40.0, 10.0))        // far away, no card
        db.placeCardLogDao().put(PlaceCardLogEntity("pc1", MS + 6000, "wd:Q1", "Some Cafe", "cafe", null, "f6", null, "card-1", "SENT"))
        pins = listOf(UserPlace("user:00000000-0000-0000-0000-000000000001", "My home", "home", 12.5001, 77.2501, radiusM = 100))
        listOf(5, 6, 7, 8).forEach { frameRec("w$it", MS + it * 1000L) }
        val byWid = frames(page()).associateBy { it["wid"]!!.jsonPrimitive.content }
        fun place(w: String) = byWid.getValue(w).j()["place"]!!.jsonObject
        assertEquals("home", place("w5")["cls"]!!.jsonPrimitive.content); assertEquals("pin", place("w5")["src"]!!.jsonPrimitive.content)
        assertEquals("cafe", place("w6")["cls"]!!.jsonPrimitive.content); assertEquals("card", place("w6")["src"]!!.jsonPrimitive.content)
        assertEquals("none", place("w7")["cls"]!!.jsonPrimitive.content)
        assertEquals("unknown", place("w8")["cls"]!!.jsonPrimitive.content)
        assertFalse(byWid.values.joinToString { it.toString() }.contains("My home")) // the pin NAME never leaves, only its kind
    }

    @Test fun speedClassFromTwoMomentLocationsWithinTenMinutes() = runBlocking {
        seed(5); seed(65); seed(70)
        db.momentLocationDao().insertIfAbsent(loc(id(5), "f5", MS + 5000, 12.5, 77.25))
        db.momentLocationDao().insertIfAbsent(loc(id(65), "f65", MS + 65_000, 12.51, 77.25))   // 1.1 km in 60 s = 66 km/h
        db.momentLocationDao().insertIfAbsent(loc(id(70), "f70", MS + 70_000, 12.51, 77.25))   // same spot 5 s later = 0 km/h
        listOf(5, 65, 70).forEach { frameRec("w$it", MS + it * 1000L) }
        val byWid = frames(page()).associateBy { it["wid"]!!.jsonPrimitive.content }
        assertEquals(JsonNull, byWid.getValue("w5").j()["speed"])
        val v = byWid.getValue("w65").j()["speed"]!!.jsonObject
        assertEquals("VEHICLE", v["cls"]!!.jsonPrimitive.content); assertEquals(66.7, v["kmh"]!!.jsonPrimitive.content.toDouble(), 1.0)
        assertEquals("STATIONARY", byWid.getValue("w70").j()["speed"]!!.jsonObject["cls"]!!.jsonPrimitive.content)
    }

    @Test fun ownerMarksWithinSixtySecondsAreJoined() = runBlocking {
        seed(5)
        fx.mark("mk1", MS + 35_000, name = "reading"); fx.mark("mk2", MS + 100_000, name = "too far")
        frameRec("w5", MS + 5000)
        val marks = frames(page()).single().j()["marks"]!!.jsonArray.map { it.jsonObject }
        assertEquals(listOf("reading"), marks.map { it["name"]!!.jsonPrimitive.content }); assertEquals("30000", marks.single()["dtMs"]!!.jsonPrimitive.content)
    }

    @Test fun textIsOnByDefaultAndMinusTextRemovesCaptionAndMemoryText() = runBlocking {
        seed(5); frameRec("w5", MS + 5000)
        assertTrue("memory text 5" in frames(page()).single().toString())
        val off = frames(page("-text")).single().toString()
        assertFalse(off, "memory text 5" in off); assertFalse("\"text\"" in off)
    }

    @Test fun vectorsAreOffByDefaultAndLittleEndianBase64WhenAsked() = runBlocking {
        seed(5, space = "sp1"); frameRec("w5", MS + 5000)
        val blob = java.nio.ByteBuffer.allocate(16).order(java.nio.ByteOrder.LITTLE_ENDIAN).apply { putFloat(1f); putFloat(2f); putFloat(3f); putFloat(4f) }.array()
        db.embeddingDao().putImageVector("f5", "sp1", blob, 4)
        assertFalse("vec" in frames(page()).single().j())
        val v = frames(page("vec_image")).single().j()["vec"]!!.jsonObject["image"]!!.jsonObject
        assertEquals("4", v["dim"]!!.jsonPrimitive.content); assertEquals("sp1", v["space"]!!.jsonPrimitive.content)
        val back = java.nio.ByteBuffer.wrap(java.util.Base64.getDecoder().decode(v["b64"]!!.jsonPrimitive.content)).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        assertEquals(listOf(1f, 2f, 3f, 4f), List(4) { back.getFloat() })
    }

    @Test fun minusJoinReturnsTheStoredRecordsWithOnlyIdHourAndDow() = runBlocking {
        seed(5); val rec = frameRec("w5", MS + 5000)
        put(HintRecord("STILL", 0.9f, null, "default", true), MS + 6000); put(SessRecord("hub_start"), MS + 7000)
        val p = page("-join")
        val stored = TimelineEncoder.encode(rec, MS + 5500, 0)!!
        val f = frames(p).single()
        assertFalse("join" in f)
        assertEquals(stored, JsonObject(f.filterKeys { it !in setOf("id", "hour", "dow") }).toString())
        assertEquals(3, p.items.size)
    }

    @Test fun kindsFilterAndPagingByByteOffsetAreIdempotent() = runBlocking {
        seed(5); frameRec("w5", MS + 5000); put(HintRecord("STILL", 0.9f, null, null, true), MS + 6000); put(HintRecord("WALKING", 0.1f, null, null, true), MS + 7000); put(SessRecord("link_up"), MS + 8000)
        val hints = page(kinds = setOf("hint")); assertEquals(listOf("STILL", "WALKING"), hints.items.map { it.json["s"]!!.jsonPrimitive.content })
        val r = reader()
        val a = r.activityPage(q(limit = 2))!!; val b = r.activityPage(q(limit = 2))!!
        assertEquals(a.items.map { it.json.toString() }, b.items.map { it.json.toString() }); assertEquals(a.next, b.next)
        assertFalse(a.eof)
        val rest = r.activityPage(q(after = a.next, limit = 50))!!
        assertTrue(rest.eof)
        val all = r.activityPage(q())!!.items.map { it.json["id"]!!.jsonPrimitive.content }
        assertEquals(all, (a.items + rest.items).map { it.json["id"]!!.jsonPrimitive.content })
    }

    @Test fun anUnknownDayIsNullAndTheManifestCountsLinesAndKinds() = runBlocking {
        assertNull(reader().activityPage(ActivityQuery("2001-01-01", 0, 10, TimelineReader.ALL_KINDS)))
        frameRec("w1", MS + 1000); put(SessRecord("hub_start"), MS + 2000)
        val m = reader().activityManifest()
        val d = m["days"]!!.jsonArray.single().jsonObject
        assertEquals(day, d["day"]!!.jsonPrimitive.content); assertEquals("1", d["kinds"]!!.jsonObject["frame"]!!.jsonPrimitive.content); assertEquals("1", d["kinds"]!!.jsonObject["sess"]!!.jsonPrimitive.content)
        assertEquals("1", m["schema"]!!.jsonPrimitive.content); assertEquals("30", m["retentionDays"]!!.jsonPrimitive.content); assertNotNull(m["totalBytes"])
    }

    @Test fun noExportedLineNamesAPlaceOrCarriesCoordinatesByDefault() = runBlocking {
        seed(5); db.momentLocationDao().insertIfAbsent(loc(id(5), "f5", MS + 5000, 12.5, 77.25))
        pins = listOf(UserPlace("user:00000000-0000-0000-0000-000000000001", "Secret Home Name", "home", 12.5, 77.25, radiusM = 100))
        db.placeCardLogDao().put(PlaceCardLogEntity("pc1", MS + 5000, "wd:Q1", "Secret Title", "cafe", null, "f5", null, "card-1", "SENT"))
        frameRec("w5", MS + 5000)
        val all = page().items.joinToString("\n") { it.json.toString() }
        assertFalse(all, "Secret" in all || Regex("-?\\d{1,3}\\.\\d{4,}").containsMatchIn(all) || "\"lat\"" in all)
    }

    // ---- P1-1: the REAL Forget paths (frame_meta is deleted by them), both include modes, the default 24 h window

    private val proposals = com.rokid.context.memory.ProposalRepository(db.proposalDao(), db.actionDao(), db)
    private val forget = com.rokid.context.memory.forget.ForgetService(db, proposals) { MS + 4_000_000L }

    /** A production-shaped photo id (`<archiveMs>_rokid_<rxMs>_<wireId>.v2`, RokidFrameInbox.frameIdOf) with its meta, memory and Moment. */
    private suspend fun seedReal(s: Int): String {
        val fid = "${MS}_rokid_${MS + s * 1000L}_w$s.v2"
        fx.frame(fid, MS + s * 1000L, captured = false)
        db.frameMetaDao().upsert(FrameMetaEntity(fid, "w$s", "sess", "STILL", false, 0.1f, "dh", "ph", 640, 0.5f, null, "c1", null, null, 1, capturedAtMs = MS + s * 1000L))
        fx.memory("m$s", fid, text = "memory text $s", createdAt = MS + s * 1000L)
        builder.build(listOf(id(s)))
        return fid
    }

    private fun wids(p: ActivityPage) = frames(p).map { it["wid"]!!.jsonPrimitive.content }

    private fun photoForgetCase(v2: Boolean) = runBlocking {
        com.rokid.context.memory.forget.lifecycle.ForgetV2.testOverride = v2
        try {
            seedReal(5); seedReal(6); frameRec("w5", MS + 5000); frameRec("w6", MS + 6000)
            assertEquals(listOf("w5", "w6"), wids(page()))
            forget.forgetMoment(seedRealId(5))
            assertTrue("frame_meta must be gone (the real Forget path)", db.frameMetaDao().byWireId("w5") == null)
            val joined = page(); val raw = page("-join")
            assertEquals("v2=$v2", listOf("w6"), wids(joined)); assertEquals("v2=$v2", listOf("w6"), wids(raw))
            assertEquals(1, joined.gone); assertEquals(1, raw.gone)
            assertFalse(raw.items.joinToString { it.json.toString() }.contains("\"w5\""))
        } finally { com.rokid.context.memory.forget.lifecycle.ForgetV2.testOverride = null }
    }
    @Test fun aPhotoForgetThatDeletedFrameMetaNeverExportsTheFrameInEitherIncludeModeV2() = photoForgetCase(true)
    @Test fun aPhotoForgetThatDeletedFrameMetaNeverExportsTheFrameInEitherIncludeModeLegacy() = photoForgetCase(false)
    private fun seedRealId(s: Int) = "${MS}_rokid_${MS + s * 1000L}_w$s.v2"

    @Test fun aMomentForgetNeverExportsItsFramesEvenWithoutAnyRowAndInEitherMode() = runBlocking {
        seedReal(5); seedReal(6)
        frameRec("w5", MS + 5000); frameRec("w6", MS + 6000); frameRec("w9", MS + 9000) // w9 was never ingested
        MomentForget(db, forget).forgetMoments(listOf(id(5), id(9)))
        for (inc in listOf(emptyArray(), arrayOf("-join"))) {
            val p = page(*inc)
            assertEquals(listOf("w6"), wids(p)); assertEquals(2, p.gone)
        }
    }

    @Test fun aNewlyForgottenFrameStaysHiddenWithinTheDefault24hWindow() = runBlocking {
        seedReal(5); frameRec("w5", MS + 5000)
        nowMs = MS + 6_000 // 1 s old: the old rule kept it as "waiting for ingestion" for 24 h
        forget.forgetMoment(seedRealId(5))
        assertEquals(emptyList<String>(), wids(page())); assertEquals(emptyList<String>(), wids(page("-join")))
    }

    // ---- P2-c: the page budget is enforced while the page is assembled; bad/gone/oversize are counted only up to the returned cursor

    private fun drain(maxBytes: Int, vararg inc: String): List<ActivityPage> {
        val pages = ArrayList<ActivityPage>(); var after = 0L
        while (true) {
            val p = runBlocking { reader().activityPage(q(*inc, after = after, maxBytes = maxBytes))!! }
            pages += p; after = p.next
            if (p.eof) return pages
            assertTrue("a page must make progress", p.items.isNotEmpty() || p.oversize > 0 || p.next > 0)
        }
    }

    @Test fun aSmallBudgetCutsThePageAtTheLastLineThatFitsAndNothingIsCountedTwice() = runBlocking {
        seed(6); seed(7)
        db.forgetDao().insertTombstone(ForgetTombstoneEntity("f6", 1)) // a forgotten frame inside the first pages
        db.momentDao().insertTombstones(listOf(MomentTombstoneEntity(id(7), 1)))
        (1..3).forEach { put(HintRecord("STILL", 0.9f, null, null, true), MS + it * 100L) }
        frameRec("w6", MS + 6000); put(HintRecord("WALKING", 0.1f, null, null, true), MS + 6500)
        store.flush(); File(dir, "$day.ndjson").appendText("garbage\n")                 // a bad line between the cut and the end
        frameRec("w7", MS + 7000); (4..6).forEach { put(HintRecord("STILL", 0.9f, null, null, true), MS + 7000 + it * 100L) }
        store.flush()
        val whole = reader().activityPage(q())!!
        assertEquals(1, whole.bad); assertEquals(2, whole.gone); assertTrue(whole.eof)
        val sizes = whole.items.map { it.json.toString().toByteArray().size + 1 }
        val pages = drain(sizes.take(2).sum() + 10)
        assertTrue("several pages", pages.size >= 3)
        assertEquals(whole.items.map { it.json["id"] }, pages.flatMap { it.items }.map { it.json["id"] })
        assertEquals(whole.bad, pages.sumOf { it.bad }); assertEquals(whole.gone, pages.sumOf { it.gone })   // no double count after a trimmed page
        assertTrue(pages.dropLast(1).all { !it.eof }); assertTrue(pages.last().eof)
        assertTrue(pages.all { p -> p.items.sumOf { it.json.toString().toByteArray().size + 1 } <= sizes.take(2).sum() + 10 })
    }

    @Test fun aSingleRowBiggerThanTheWholeBudgetIsSkippedAndCountedNeverAllocatedIntoAPage() = runBlocking {
        seed(5, space = "sp1")
        val blob = ByteArray(12_000) // 3000 floats: base64 16 KB
        db.embeddingDao().putImageVector("f5", "sp1", blob, 3000)
        put(HintRecord("STILL", 0.9f, null, null, true), MS + 1000); frameRec("w5", MS + 5000); put(HintRecord("WALKING", 0.1f, null, null, true), MS + 6000)
        val pages = drain(6_000, "vec_image")
        assertEquals(1, pages.sumOf { it.oversize })
        assertEquals(listOf("hint", "hint"), pages.flatMap { it.items }.map { it.json["t"]!!.jsonPrimitive.content })
        assertTrue(pages.last().eof)
        assertEquals(1, frames(reader().activityPage(q("vec_image"))!!).size) // with the real budget the same row is an ordinary item
    }

    // ---- P2-d: a REAL pin (persisted through UserPinStore, `user:<uuid>`, 41 chars) of the Home class reaches the export

    @Test fun aPersistedHomePinGivesTheHomeClassAndItsFullPinId() = runBlocking {
        val prefs = ApplicationProvider.getApplicationContext<android.content.Context>().getSharedPreferences("pins_p2d", android.content.Context.MODE_PRIVATE)
        prefs.edit().clear().commit()
        val store = com.rokid.context.memory.place.UserPinStore(prefs)
        val home = UserPlace(UserPlace.newId(), "My home", com.rokid.context.memory.place.PlaceKinds.HOME, 12.5, 77.25, radiusM = 100)
        val office = UserPlace(UserPlace.newId(), "The office", com.rokid.context.memory.place.PlaceKinds.WORK, 12.9, 77.6, radiusM = 100)
        assertTrue("the real store accepts them", store.write(listOf(home, office)))
        seed(5); seed(6)
        db.momentLocationDao().insertIfAbsent(loc(id(5), "f5", MS + 5000, 12.5001, 77.2501))
        db.momentLocationDao().insertIfAbsent(loc(id(6), "f6", MS + 6000, 12.9001, 77.6001))
        pins = com.rokid.context.memory.place.UserPinStore(prefs).pins() // read back from disk, as the reader's pin source does
        frameRec("w5", MS + 5000); frameRec("w6", MS + 6000)
        val byWid = frames(page()).associateBy { it["wid"]!!.jsonPrimitive.content }
        val h = byWid.getValue("w5").j()["place"]!!.jsonObject
        assertEquals("home", h["cls"]!!.jsonPrimitive.content); assertEquals(home.id, h["pinId"]!!.jsonPrimitive.content); assertEquals(41, home.id.length)
        assertEquals("work", byWid.getValue("w6").j()["place"]!!.jsonObject["cls"]!!.jsonPrimitive.content)
        assertFalse(byWid.values.joinToString { it.toString() }.contains("My home"))
    }

    // ---- P2-e: the manifest carries a durable deletion revision that moves on every Forget and on Delete all

    private suspend fun rev() = reader().activityManifest()["deletionRev"]!!.jsonPrimitive.content.toLong()

    @Test fun theDeletionRevisionMovesOnAPhotoForgetAMomentForgetAndDeleteAllAndOnNothingElse() = runBlocking {
        seedReal(5); seedReal(6); seedReal(7); frameRec("w5", MS + 5000)
        val r0 = rev(); assertEquals(r0, rev()) // reads do not move it
        forget.forgetMoment(seedRealId(5)); val r1 = rev(); assertTrue("photo Forget: $r0 -> $r1", r1 > r0)
        MomentForget(db, forget).forgetMoments(listOf(id(6))); val r2 = rev(); assertTrue("Moment Forget: $r1 -> $r2", r2 > r1)
        db.wipeDao().wipeMemory(); val r3 = rev(); assertTrue("Delete all: $r2 -> $r3", r3 > r2)
        assertEquals(r3, rev())
    }

    // ---- review2 P1-a: a REAL range Forget over more than 3,600 s (no per-second tombstones) and a frame whose receipt is still waiting for Room

    @Test fun aRangeForgetLongerThanAnHourHidesAFrameStillWaitingForRoomInEveryIncludeMode() = runBlocking {
        val from = MS + 1_000L; val to = from + 4_000_000L // 4,000 s: only the span-start tombstone and the durable range exist
        val inside = MS + 2_000_000L; val outside = MS + 4_500_000L
        frameRec("w101", inside, ts = inside + 500); frameRec("w102", outside, ts = outside + 500); frameRec("w103", inside)
        nowMs = outside + 1_000L
        MomentForget(db, forget).forgetRange(from, to)
        assertTrue("no per-second tombstone for the frame's second", db.openHelper.readableDatabase.query("SELECT COUNT(*) FROM moment_tombstone").use { c -> c.moveToFirst(); c.getInt(0) } < 3600)
        for (inc in listOf(emptyArray(), arrayOf("-join"), arrayOf("loc", "vec_image"))) {
            val p = page(*inc)
            assertEquals(inc.toList().toString(), listOf("w102"), wids(p)); assertEquals(2, p.gone)
        }
        assertEquals(listOf("w102"), wids(page(kinds = setOf("frame"))))
    }

    // ---- review2 P1-b: photo identity through the REAL photo-only Forget (it deletes frame_meta), full receipt identity, legacy ids fail closed, nearDupOf never names a forgotten photo

    /** A photo with an explicit wire id and photo id (the production shape, or a legacy one) with its meta and Moment. */
    private suspend fun seedWire(s: Int, wire: String, fid: String, nearDupOf: String? = null) {
        fx.frame(fid, MS + s * 1000L, captured = false)
        db.frameMetaDao().upsert(FrameMetaEntity(fid, wire, "sess", "STILL", false, 0.1f, "dh", "ph", 640, 0.5f, null, "c1", nearDupOf, null, 1, capturedAtMs = MS + s * 1000L))
        fx.memory("m$s", fid, text = "memory text $s", createdAt = MS + s * 1000L)
        builder.build(listOf(id(s)))
    }

    @Test fun aForgottenReceiptWithALongerWireIdNeverHidesAnUnresolvedFrameWhoseIdIsItsSuffix() = runBlocking {
        val long = "g1765000000000_a123"; val fid = "${MS}_rokid_${MS + 5000}_$long.v2"
        seedWire(5, long, fid)
        frameRec(long, MS + 5000); frameRec("a123", MS + 6000) // a123 is a different frame, not ingested yet
        forget.forgetMoment(fid)
        assertTrue(db.frameMetaDao().byWireId(long) == null)
        for (inc in listOf(emptyArray(), arrayOf("-join"))) { val p = page(*inc); assertEquals(listOf("a123"), wids(p)); assertEquals(1, p.gone) }
    }

    @Test fun anExactReceiptIdentityStillHidesItsFrameAfterThePhotoForget() = runBlocking {
        val wire = "g1765000000000_a123"; val fid = "${MS}_rokid_${MS + 5000}_$wire.v2"
        seedWire(5, wire, fid); frameRec(wire, MS + 5000); forget.forgetMoment(fid)
        assertEquals(emptyList<String>(), wids(page())); assertEquals(emptyList<String>(), wids(page("-join")))
    }

    @Test fun aLegacyPhotoIdThatCannotNameItsWireIdFailsClosedForRecordsOlderThanItsForget() = runBlocking {
        val fid = "${MS}_rokid_${MS + 5000}_legacy99" // no .v2: the id carries no parseable wire id
        seedWire(5, "w5", fid)
        frameRec("w5", MS + 5000); frameRec("w77", MS + 5500) // w77 was recorded before the Forget and is not in Room
        forget.forgetMoment(fid)
        frameRec("w88", MS + 4_100_000L) // recorded after the Forget (the clock of `forget` is MS + 4_000_000) and not in Room: it cannot be the forgotten photo
        nowMs = MS + 4_200_000L
        assertEquals(listOf("w88"), wids(page())); assertEquals(listOf("w88"), wids(page("-join")))
    }

    @Test fun aSurvivingFrameNeverExportsAForgottenPhotosIdAsNearDupOfInTheJoinMomentsOrItems() = runBlocking {
        val gone = "${MS}_rokid_${MS + 5000}_w5.v2"; val keep = "${MS}_rokid_${MS + 6000}_w6.v2"
        seedWire(5, "w5", gone); seedWire(6, "w6", keep, nearDupOf = gone)
        frameRec("w6", MS + 6000)
        assertEquals(gone, frames(page()).single().j()["nearDupOf"]!!.jsonPrimitive.content) // before the Forget it is a live reference
        forget.forgetMoment(gone); builder.build(listOf(id(6)))
        val j = frames(page()).single().j(); assertEquals(JsonNull, j["nearDupOf"])
        val fr = reader().moments(0, Long.MAX_VALUE, null, 200).flatMap { it.json["frames"]!!.jsonArray }.map { it.jsonObject }.single { it["id"]!!.jsonPrimitive.content == keep }
        assertEquals(JsonNull, fr["nearDupOf"])
        assertFalse(reader().moments(0, Long.MAX_VALUE, null, 200).joinToString { it.json.toString() }.contains(gone))
    }

    // ---- review2 P2-c: vector sizes are checked before any payload is loaded; rows that do not fit the batch budget open the next page, nothing is lost or repeated

    @Test fun vectorRowsThatDoNotFitTheBatchBudgetAreDeferredToTheNextPageAndEveryFrameArrivesOnce() = runBlocking {
        listOf(5, 6, 7).forEach { seed(it, space = "sp1"); db.embeddingDao().putImageVector("f$it", "sp1", ByteArray(3_000), 750); frameRec("w$it", MS + it * 1000L) }
        val pages = drain(7_000, "vec_image")
        assertTrue("one frame per page", pages.size >= 3 && pages.all { p -> frames(p).size <= 1 })
        assertEquals(listOf("w5", "w6", "w7"), pages.flatMap { wids(it) })
        assertEquals(0, pages.sumOf { it.oversize }); assertTrue(pages.last().eof)
        assertTrue(pages.all { p -> p.items.sumOf { it.json.toString().toByteArray().size + 1 } <= 7_000 })
    }

    @Test fun anOversizeRowIsDecidedFromTheStoredSizeAlone() = runBlocking {
        seed(5, space = "sp1"); seed(6, space = "sp1")
        db.embeddingDao().putImageVector("f5", "sp1", ByteArray(60_000), 15_000); db.embeddingDao().putImageVector("f6", "sp1", ByteArray(100), 25)
        frameRec("w5", MS + 5000); frameRec("w6", MS + 6000)
        val pages = drain(6_000, "vec_image")
        assertEquals(1, pages.sumOf { it.oversize }); assertEquals(listOf("w6"), pages.flatMap { wids(it) })
    }

    @Test fun aMarkOnlyForgetMovesTheManifestLabelRevisionThatTheLaptopCheckpointsToo() = runBlocking {
        fx.mark("mkA", MS + 35_000, name = "reading")
        val m0 = reader().activityManifest(); val l0 = m0["labelRev"]!!.jsonPrimitive.content.toLong()
        assertEquals(l0, reader().activityManifest()["labelRev"]!!.jsonPrimitive.content.toLong())
        assertTrue(db.canvasSlice3Dao().deleteLabel("mkA"))
        assertTrue("mark-only Forget: $l0 -> ${reader().activityManifest()["labelRev"]}", reader().activityManifest()["labelRev"]!!.jsonPrimitive.content.toLong() > l0)
    }
}
