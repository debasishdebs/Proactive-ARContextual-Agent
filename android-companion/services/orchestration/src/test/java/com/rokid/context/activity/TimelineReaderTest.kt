package com.rokid.context.activity

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files

class TimelineReaderTest {
    private lateinit var dir: File
    @Before fun setUp() { dir = File(Files.createTempDirectory("tlr").toFile(), TimelineStore.DIR).also { it.mkdirs() } }
    @After fun tearDown() { dir.parentFile.deleteRecursively() }

    private fun rec(kind: String, ts: Long, extra: String = "") = """{"v":1,"t":"$kind","ts":$ts,"tz":0$extra}"""
    private fun day(lines: List<String>, tail: String = "") = File(dir, "2025-12-06.ndjson").writeText(lines.joinToString("") { it + "\n" } + tail)
    private fun reader(flush: () -> Unit = {}) = TimelineReader({ dir }, flush)

    @Test fun readsFromAByteOffsetAndTheSameOffsetGivesTheSameLines() {
        day(listOf(rec("meta", 1), rec("ctx", 2), rec("hint", 3), rec("frame", 4)))
        val r = reader()
        val a = r.read("2025-12-06", 0, 200, TimelineReader.ALL_KINDS)!!
        val b = r.read("2025-12-06", 0, 200, TimelineReader.ALL_KINDS)!!
        assertEquals(a.lines.map { it.line }, b.lines.map { it.line })
        assertEquals(4, a.lines.size); assertTrue(a.eof)
        assertEquals(0L, a.lines[0].offset); assertEquals(a.lines[0].endOffset, a.lines[1].offset)
        val c = r.read("2025-12-06", a.lines[1].endOffset, 200, TimelineReader.ALL_KINDS)!!
        assertEquals(listOf("hint", "frame"), c.lines.map { it.kind })
    }

    @Test fun pagingByLimitContinuesExactlyWhereItStopped() {
        day((1..10).map { rec("ctx", it.toLong()) })
        val r = reader()
        val all = ArrayList<String>(); var after = 0L; var pages = 0
        while (true) {
            val p = r.read("2025-12-06", after, 3, TimelineReader.ALL_KINDS)!!
            all += p.lines.map { it.line }; after = p.next; pages++
            if (p.eof) break
        }
        assertEquals(10, all.size); assertEquals(4, pages) // 3+3+3+1; a page that reaches the end says eof
        assertEquals((1..10).map { rec("ctx", it.toLong()) }, all)
    }

    @Test fun aTornLastLineIsNeverReturnedAndAnOffsetPastTheEndIsEmpty() {
        day(listOf(rec("ctx", 1), rec("ctx", 2)), tail = """{"v":1,"t":"ctx","ts":3""")
        val r = reader()
        val p = r.read("2025-12-06", 0, 200, TimelineReader.ALL_KINDS)!!
        assertEquals(2, p.lines.size); assertTrue(p.eof)
        assertEquals(p.lines.last().endOffset, p.next) // the client resumes at the torn line's start
        assertBadOffset { r.read("2025-12-06", File(dir, "2025-12-06.ndjson").length() + 100, 200, TimelineReader.ALL_KINDS) }
    }

    private fun assertBadOffset(f: () -> Any?) { try { f(); org.junit.Assert.fail("expected BadOffsetException") } catch (e: TimelineReader.BadOffsetException) { /* ok */ } }

    @Test fun anOffsetInsideALineOrInsideTheTornTailIsRefused() {
        day(listOf(rec("ctx", 1), rec("ctx", 2)), tail = """{"v":1,"t":"ctx","ts":3""")
        val r = reader()
        val first = r.read("2025-12-06", 0, 1, TimelineReader.ALL_KINDS)!!.lines.single()
        assertBadOffset { r.read("2025-12-06", 5, 10, TimelineReader.ALL_KINDS) }
        assertBadOffset { r.read("2025-12-06", first.endOffset - 1, 10, TimelineReader.ALL_KINDS) } // just before the newline
        assertBadOffset { r.read("2025-12-06", File(dir, "2025-12-06.ndjson").length(), 10, TimelineReader.ALL_KINDS) } // end of the torn tail
        assertEquals(1, r.read("2025-12-06", first.endOffset, 10, TimelineReader.ALL_KINDS)!!.lines.size) // a real boundary is fine
    }

    @Test fun theFileLengthIsSnapshottedAtOpenAnAppendDuringTheReadDoesNotMoveThePage() {
        day((1..5).map { rec("ctx", it.toLong()) })
        val f = File(dir, "2025-12-06.ndjson")
        val r = TimelineReader({ dir }, {})
        r.afterSnapshot = { f.appendText(rec("ctx", 99) + "\n") } // the writer appends right after the open
        val snap = r.read("2025-12-06", 0, 200, TimelineReader.ALL_KINDS)!!
        assertEquals(5, snap.lines.size); assertEquals(snap.length, snap.next); assertTrue(snap.eof)
        r.afterSnapshot = {}
        val after = r.read("2025-12-06", snap.next, 200, TimelineReader.ALL_KINDS)!!
        assertEquals(1, after.lines.size) // the appended line is exactly the next page's first line, never half in this one
    }

    @Test fun badLinesAreSkippedAndCounted() {
        day(listOf(rec("ctx", 1), "garbage", """{"v":2,"t":"ctx","ts":1}""", """{"torn":""", rec("hint", 2)))
        val p = reader().read("2025-12-06", 0, 200, TimelineReader.ALL_KINDS)!!
        assertEquals(listOf("ctx", "hint"), p.lines.map { it.kind }); assertEquals(3, p.bad)
    }

    @Test fun kindsFilterSkipsOthersWithoutCountingThemAgainstTheLimit() {
        day(listOf(rec("ctx", 1), rec("ctx", 2), rec("hint", 3), rec("ctx", 4), rec("hint", 5)))
        val p = reader().read("2025-12-06", 0, 2, setOf("hint"))!!
        assertEquals(listOf(3L, 5L), p.lines.map { TimelineReader.tsOf(it.line) }); assertTrue(p.eof)
    }

    @Test fun unknownDayAndBadDayNamesAreNull() {
        assertNull(reader().read("2025-12-07", 0, 10, TimelineReader.ALL_KINDS))
        assertNull(reader().read("../../etc", 0, 10, TimelineReader.ALL_KINDS))
        assertNull(reader().file("2025-1-6"))
    }

    @Test fun daysCountsKindsBadAndTimes() {
        day(listOf(rec("meta", 10), rec("ctx", 20), rec("frame", 30, ""","feat":{"f":[1]}"""), "junk", rec("frame", 40)))
        val d = reader().days().single()
        assertEquals("2025-12-06", d.day); assertEquals(5, d.lines); assertEquals(1, d.bad); assertEquals(10L, d.firstTs); assertEquals(40L, d.lastTs)
        assertEquals(mapOf("meta" to 1, "ctx" to 1, "frame" to 2), d.kinds); assertEquals(1, d.withFeat)
    }

    @Test fun beforeReadRunsFirstSoTodayIsComplete() {
        var flushed = 0
        val r = reader { flushed++ }
        day(listOf(rec("ctx", 1)))
        r.days(); r.read("2025-12-06", 0, 5, TimelineReader.ALL_KINDS)
        assertEquals(2, flushed)
        assertFalse(r.dayNames().isEmpty())
    }
}
