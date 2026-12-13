package com.rokid.context.phone.canvas.api

import com.rokid.context.canvas.dump.ActivityItem
import com.rokid.context.canvas.dump.ActivityPage
import com.rokid.context.canvas.dump.ActivityQuery
import com.rokid.context.canvas.dump.DumpItem
import com.rokid.context.canvas.dump.DumpPhoto
import com.rokid.context.canvas.dump.DumpSource
import com.rokid.context.phone.canvas.server.HttpRequest
import com.rokid.context.phone.canvas.server.HttpResponse
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The activity routes inside the existing dump API (design 2026-12-08, C6): same gates, NDJSON with a trailer, byte-offset paging. */
class ActivityRoutesTest {
    private class Fake : DumpSource {
        /** The "file": each record is one line of 40 bytes. */
        var records: List<JsonObject> = (0 until 7).map { buildJsonObject { put("t", "ctx"); put("i", it) } }
        var pad = 0
        var calls = 0
        val queries = ArrayList<ActivityQuery>()
        var wipeOnRead: (() -> Unit)? = null
        var offsetFault = false
        var pending = false
        override suspend fun manifest(): JsonObject = JsonObject(emptyMap())
        override suspend fun moments(fromMs: Long, toMs: Long, after: String?, limit: Int, ascending: Boolean): List<DumpItem> = emptyList()
        override suspend fun scenes(fromMs: Long, toMs: Long, after: String?, limit: Int, ascending: Boolean): List<DumpItem> = emptyList()
        override suspend fun marks(fromMs: Long, toMs: Long, after: String?, limit: Int, ascending: Boolean): List<DumpItem> = emptyList()
        override suspend fun pins(): List<JsonObject> = emptyList()
        override suspend fun photo(frameId: String): DumpPhoto? = null
        override suspend fun activityManifest(): JsonObject { if (pending) throw com.rokid.context.canvas.dump.ActivityCleanupPending(); calls++; return buildJsonObject { put("schema", 1) } }
        override suspend fun activityPage(q: ActivityQuery): ActivityPage? {
            if (pending) throw com.rokid.context.canvas.dump.ActivityCleanupPending()
            calls++; queries += q; wipeOnRead?.invoke()
            if (offsetFault) throw com.rokid.context.activity.TimelineReader.BadOffsetException("inside a line")
            if (q.day != "2025-12-06") return null
            val start = (q.after / 40).toInt()
            val items = records.drop(start).take(q.limit).mapIndexed { k, r -> ActivityItem(JsonObject(r + mapOf("id" to kotlinx.serialization.json.JsonPrimitive("${q.day}:${(start + k) * 40}")) + (if (pad > 0) mapOf("pad" to kotlinx.serialization.json.JsonPrimitive("x".repeat(pad))) else emptyMap())), ((start + k + 1) * 40).toLong()) }
            val end = start + items.size
            return ActivityPage(items, end * 40L, end >= records.size, bad = 0, gone = 0)
        }
    }

    private val src = Fake()
    private var dev = true
    private var gen = 0L
    private var now = 1_000_000L
    private var exportOn = true
    private fun routes(max: Int = 60) = DumpRoutes({ dev }, src, { gen }, { java.time.ZoneOffset.UTC }, { now }, max, activityExportEnabled = { exportOn })
    private fun get(path: String, q: Map<String, String> = emptyMap(), m: String = "GET", r: DumpRoutes = routes()) = runBlocking { r.handle(HttpRequest(m, path, q, emptyMap(), ByteArray(0))) }
    private fun lines(r: HttpResponse?) = String(r!!.body).trimEnd('\n').split('\n')
    private fun trailer(r: HttpResponse?) = Json.parseToJsonElement(lines(r).last()).jsonObject
    private val day = "/api/dump/activity/2025-12-06"

    @Test fun theActivityRoutesAreOffUnlessTheDeveloperFlagIsOnAndNothingIsReadWhenOff() {
        exportOn = false
        val before = src.calls
        val m = get("/api/dump/activity/manifest")!!; val d = get(day)!!
        assertEquals(403, m.status); assertEquals(403, d.status)
        assertTrue(String(d.body).contains("activity_export_off"))
        assertEquals(before, src.calls)                      // the source was never asked
        assertEquals(200, get("/api/dump/manifest")!!.status.let { if (it == 200) 200 else it })   // the rest of the dump API is untouched (answered by the fake)
        exportOn = true
        assertEquals(200, get(day)!!.status)
    }

    @Test fun theTrailerIsAlwaysTheLastLineAndTheContentTypeIsNdjson() {
        val r = get(day)!!
        assertEquals(200, r.status); assertTrue(r.contentType.startsWith("application/x-ndjson")); assertEquals("no-store", r.headers["Cache-Control"])
        val l = lines(r); assertEquals(8, l.size)
        val t = trailer(r)
        assertEquals("page", t["t"]!!.jsonPrimitive.content); assertEquals("7", t["count"]!!.jsonPrimitive.content); assertEquals("280", t["next"]!!.jsonPrimitive.content)
        assertEquals("true", t["eof"]!!.jsonPrimitive.content); assertEquals("2025-12-06", t["day"]!!.jsonPrimitive.content); assertEquals("1", t["schema"]!!.jsonPrimitive.content)
        assertTrue(l.dropLast(1).all { Json.parseToJsonElement(it).jsonObject["t"]!!.jsonPrimitive.content == "ctx" })
    }

    @Test fun afterIsAByteOffsetAndTheSameRequestGivesTheSameBytes() {
        val a = get(day, mapOf("after" to "80", "limit" to "2"))!!; val b = get(day, mapOf("after" to "80", "limit" to "2"))!!
        assertEquals(String(a.body), String(b.body))
        val t = trailer(a); assertEquals("2", t["count"]!!.jsonPrimitive.content); assertEquals("160", t["next"]!!.jsonPrimitive.content); assertEquals("false", t["eof"]!!.jsonPrimitive.content)
        val last = trailer(get(day, mapOf("after" to "160", "limit" to "50")))
        assertEquals("3", last["count"]!!.jsonPrimitive.content); assertEquals("true", last["eof"]!!.jsonPrimitive.content)
        val empty = trailer(get(day, mapOf("after" to "280")))
        assertEquals("0", empty["count"]!!.jsonPrimitive.content); assertEquals("280", empty["next"]!!.jsonPrimitive.content); assertEquals("true", empty["eof"]!!.jsonPrimitive.content)
    }

    @Test fun defaultsAreTextOnVectorsAndLocationOffJoinOnAllKinds() {
        get(day)
        val q = src.queries.last()
        assertTrue(q.text); assertFalse(q.vecImage); assertFalse(q.vecText); assertFalse(q.loc); assertTrue(q.join)
        assertEquals(setOf("meta", "ctx", "frame", "hint", "sess"), q.kinds); assertEquals(0L, q.after); assertEquals(200, q.limit)
    }

    @Test fun kindsAndIncludeAreParsed() {
        get(day, mapOf("kinds" to "frame,hint", "include" to "-text,vec_image,vec_text,loc,-join"))
        val q = src.queries.last()
        assertEquals(setOf("frame", "hint"), q.kinds); assertFalse(q.text); assertTrue(q.vecImage); assertTrue(q.vecText); assertTrue(q.loc); assertFalse(q.join)
    }

    @Test fun badInputIs400AndReadsNothing() {
        assertEquals(400, get("/api/dump/activity/2025-12-0x")!!.status)
        listOf(
            mapOf("after" to "-5"), mapOf("after" to "1.5"), mapOf("after" to "abc"), mapOf("limit" to "0"),
            mapOf("kinds" to "ctx,ctx"), mapOf("kinds" to "audio"), mapOf("kinds" to ","), mapOf("include" to "photos"), mapOf("include" to "text,-text"), mapOf("include" to "join,-join"), mapOf("include" to "loc,loc"),
        ).forEach { q -> assertEquals(q.toString(), 400, get(day, q)!!.status) }
        assertEquals(0, src.calls)
    }

    @Test fun unknownDayIs404() { assertEquals(404, get("/api/dump/activity/2001-01-01")!!.status) }

    @Test fun manifestRoute() {
        val r = get("/api/dump/activity/manifest")!!
        assertEquals(200, r.status); assertEquals("1", Json.parseToJsonElement(String(r.body)).jsonObject["schema"]!!.jsonPrimitive.content)
    }

    @Test fun theSameGatesAsEveryDumpRoute() {
        for (m in listOf("POST", "PUT", "DELETE")) assertEquals(m, 405, get(day, m = m)!!.status)
        dev = false
        assertEquals(403, get(day)!!.status); assertEquals(403, get("/api/dump/activity/manifest")!!.status); assertEquals(0, src.calls)
        dev = true
        val r = routes(max = 2)
        repeat(2) { assertEquals(200, get(day, r = r)!!.status) }
        assertEquals(429, get(day, r = r)!!.status)
        src.wipeOnRead = { gen++ }
        now += 5_000
        assertEquals(409, get(day, r = routes())!!.status) // a Delete all during the read: nothing is answered
    }

    @Test fun theReaderGetsTheByteBudgetAndAPageOverItIsAServerErrorNeverAnUnboundedBody() {
        get(day); assertEquals(DumpSource.MAX_PAGE_BYTES - 4096, src.queries.last().maxBytes)
        src.pad = 900_000 // seven rows of 0.9 MB from a source that ignored the budget: the route does not trim (the reader owns the cursor and the counts), it refuses
        assertEquals(500, get(day)!!.status)
        src.pad = 3_000_000; assertEquals(500, get(day)!!.status) // the former "one oversize item is still delivered" is gone
    }

    @Test fun theTrailerCarriesTheOversizeCountAndAWithinBudgetPageIsAnswered() {
        src.pad = 200_000
        src.records = src.records.take(3)
        val t = trailer(get(day)); assertEquals("3", t["count"]!!.jsonPrimitive.content); assertEquals("0", t["oversize"]!!.jsonPrimitive.content)
    }

    @Test fun blankValuesImpossibleDaysAndOffsetsInsideALineAre400() {
        listOf(mapOf("after" to ""), mapOf("kinds" to ""), mapOf("include" to ""), mapOf("limit" to ""), mapOf("batch_size" to ""), mapOf("after" to " ")).forEach { q -> assertEquals(q.toString(), 400, get(day, q)!!.status) }
        assertEquals(400, get("/api/dump/activity/2025-02-30")!!.status); assertEquals(400, get("/api/dump/activity/2025-13-01")!!.status)
        assertEquals(0, src.calls)
        src.offsetFault = true
        assertEquals(400, get(day, mapOf("after" to "7"))!!.status)
    }

    @Test fun bothActivityRoutesAnswer503WhileADeleteAllCleanupIsPending() {
        src.pending = true
        for (p in listOf("/api/dump/activity/manifest", day)) { val r = get(p)!!; assertEquals(p, 503, r.status); assertTrue(String(r.body), "cleanup_pending" in String(r.body)) }
        src.pending = false
        assertEquals(200, get(day)!!.status)
    }

    @Test fun aRepeatedQueryNameIsA400BeforeAnythingIsRead() {
        val r = runBlocking { routes().handle(HttpRequest("GET", "/api/dump/activity/2025-12-06", mapOf("after" to "0"), emptyMap(), ByteArray(0), repeatedQueryKeys = setOf("after"))) }!!
        assertEquals(400, r.status); assertEquals(0, src.calls)
        assertEquals(setOf("after"), com.rokid.context.phone.canvas.server.CanvasServer.repeatedKeys(mapOf("after" to listOf("0", "7"), "limit" to listOf("5"))))
        assertEquals(emptySet<String>(), com.rokid.context.phone.canvas.server.CanvasServer.repeatedKeys(mapOf("after" to listOf("0"))))
    }
}
