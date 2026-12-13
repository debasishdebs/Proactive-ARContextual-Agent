package com.rokid.context.activity

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicLong

class TimelineStoreTest {
    private lateinit var dir: File
    private var now = 1_765_000_000_000L // 2025-12-06T05:46:40Z
    private val gen = AtomicLong(0)
    private var appends = 0
    private var mono = 10_000_000L

    @Before fun setUp() { dir = File(Files.createTempDirectory("tl").toFile(), TimelineStore.DIR) }
    @After fun tearDown() { dir.parentFile.deleteRecursively() }

    private fun store(
        maxBuffer: Int = TimelineStore.MAX_BUFFER, flushLines: Int = TimelineStore.FLUSH_LINES, retentionDays: Int = 30, cap: Long = TimelineStore.CAP_BYTES,
        append: ((File, ByteArray) -> Unit)? = null, executor: java.util.concurrent.Executor = java.util.concurrent.Executor { it.run() },
    ) = TimelineStore(
        dir, generation = { gen.get() }, clock = { now }, mono = { mono }, meta = { ts, _ -> """{"t":"meta","ts":$ts}""" },
        retentionDays = retentionDays, capBytes = cap, maxBuffer = maxBuffer, flushLines = flushLines,
        append = append ?: { f, b -> appends++; java.io.FileOutputStream(f, true).use { it.write(b) } }, executor = executor,
    )

    private fun day(s: TimelineStore) = TimelineStore.dayOf(now, 0)
    private fun file(d: String = TimelineStore.dayOf(now, 0)) = File(dir, "$d.ndjson")
    private fun lines(d: String = TimelineStore.dayOf(now, 0)) = file(d).readLines()

    @Test fun batchAppendIsOneWriteAndNothingBeforeTheTrigger() {
        val s = store()
        repeat(10) { s.add(now + it, 0, """{"n":$it}""") }
        assertEquals(0, appends); assertFalse(file().exists())
        s.flush()
        assertEquals(1, appends)
        assertEquals(11, lines().size) // meta + 10
        assertTrue(lines().first().contains("meta"))
    }

    @Test fun flushesAt64Lines() {
        val s = store()
        repeat(63) { s.add(now, 0, "{}") }
        assertEquals(0, appends)
        s.add(now, 0, "{}")
        assertEquals(1, appends)
        assertEquals(65, lines().size)
    }

    @Test fun tickFlushesOnlyWhenTheOldestLineIsSixtySecondsOld() {
        val s = store()
        s.add(now, 0, "{}")
        mono += 59_000; s.tick(); assertEquals(0, appends)
        mono += 1_000; s.tick(); assertEquals(1, appends)
        s.tick(); assertEquals(1, appends) // nothing waiting: no write
    }

    @Test fun dayRolloverWritesTheOldDayFirstAndAMetaLineForTheNewOne() {
        val s = store()
        s.add(now, 0, """{"a":1}""")
        val next = now + 86_400_000L
        s.add(next, 0, """{"a":2}""")
        s.flush()
        val d1 = TimelineStore.dayOf(now, 0); val d2 = TimelineStore.dayOf(next, 0)
        assertEquals(listOf("""{"t":"meta","ts":$now}""", """{"a":1}"""), lines(d1))
        assertEquals(listOf("""{"t":"meta","ts":$next}""", """{"a":2}"""), lines(d2))
    }

    @Test fun theDayIsTheLocalDayOfTheRecord() {
        val s = store()
        s.add(now, 330, "{}") // 05:46Z + 5h30 = 11:16 same day
        s.add(now + 18 * 3_600_000L, 330, "{}") // next local day
        s.flush()
        assertEquals(2, dir.listFiles()!!.size)
    }

    @Test fun retentionByAgeAndBySizeOldestFirstNeverToday() {
        dir.mkdirs()
        val today = TimelineStore.dayOf(now, 0)
        File(dir, "2020-01-01.ndjson").writeText("x".repeat(10))
        File(dir, "2025-12-01.ndjson").writeText("x".repeat(1000))
        File(dir, "2025-12-03.ndjson").writeText("x".repeat(1000))
        File(dir, "$today.ndjson").writeText("x".repeat(5000))
        val s = store(cap = 6_500)
        s.enforceRetention(today)
        val left = dir.listFiles()!!.map { it.name }.sorted()
        assertEquals(listOf("2025-12-03.ndjson", "$today.ndjson"), left) // age drops 2020; size drops only 12-01; today is never a candidate
    }

    @Test fun tornTailBecomesOneBadLineAndTheNextBatchStartsOnANewLine() {
        dir.mkdirs()
        file().writeText("""{"ok":1}""" + "\n" + """{"torn":""") // process died mid-line
        val s = store()
        s.add(now, 0, """{"ok":2}""")
        s.flush()
        val l = lines()
        assertEquals("""{"ok":1}""", l[0]); assertEquals("""{"torn":""", l[1]); assertEquals("""{"ok":2}""", l[2])
        assertEquals(3, l.size) // no meta: the file was not empty
    }

    @Test fun twoThreadsAddingLoseNothingAndNeverInterleaveALine() {
        val s = store(maxBuffer = 100_000)
        val go = CountDownLatch(1)
        val ts = (0 until 2).map { t -> Thread { go.await(); repeat(2_000) { s.add(now, 0, """{"t":$t,"i":$it}""") } }.also { it.start() } }
        go.countDown(); ts.forEach { it.join() }
        s.flush()
        val l = lines().drop(1)
        assertEquals(4_000, l.size)
        assertTrue(l.all { it.startsWith("{\"t\":") && it.endsWith("}") })
    }

    @Test fun anIoFailureIsCountedNotThrownAndTheStoreKeepsWorking() {
        var fail = true
        val s = store(append = { f, b -> if (fail) throw IOException("disk full") else java.io.FileOutputStream(f, true).use { it.write(b) } })
        s.add(now, 0, "{}"); s.flush()
        assertEquals(1L, s.writeFail)
        fail = false
        s.add(now, 0, """{"a":1}"""); s.flush()
        assertTrue(lines().contains("""{"a":1}"""))
        assertTrue(lines().first().contains("meta")) // the meta line was retried with the next batch
    }

    @Test fun aBufferOverflowDropsTheOldestAndCountsIt() {
        val s = store(maxBuffer = 5, flushLines = 1000)
        repeat(8) { s.add(now, 0, """{"i":$it}""") }
        assertEquals(3L, s.dropped); assertEquals(5, s.buffered)
        s.flush()
        assertEquals("""{"i":3}""", lines()[1])
    }

    @Test fun aGenerationChangeDropsBufferedLines() {
        val s = store()
        s.add(now, 0, """{"old":1}""")
        gen.incrementAndGet() // Delete all happened
        s.add(now, 0, """{"new":1}""")
        s.flush()
        assertEquals(listOf("""{"t":"meta","ts":$now}""", """{"new":1}"""), lines())
    }

    @Test fun clearBufferForgetsWhatWasNotWrittenAndTheDirectoryCanBeRecreated() {
        val s = store()
        s.add(now, 0, "{}"); s.flush()
        dir.deleteRecursively() // Delete all removes the directory
        s.clearBuffer()
        s.add(now, 0, """{"after":1}"""); s.flush()
        assertEquals(2, lines().size)
        s.add(now, 0, "{}"); s.clearBuffer(); s.flush()
        assertEquals(2, lines().size)
    }

    @Test fun oneSimulatedDayOfEventsStaysSmallAndComplete() {
        val s = store()
        var n = 0
        // 15 h: a ctx every 60 s + 300 changes + 1500 frames + 1650 hints
        val total = 900 + 300 + 1500 + 1650
        repeat(total) { i -> now += 15_000; n++; s.add(now, 0, """{"v":1,"t":"frame","ts":$now,"tz":0,"wid":"f_${"%016x".format(i)}","mo":"STILL","dw":false,"ctx":{"st":"REST","cand":"REST","conf":0.9,"rs":["GLASSES_STILL"],"age":2000},"ph":{"use":false,"scr":false,"chg":true,"batt":90,"net":"cell"},"gl":{"worn":true,"west":false}}""") }
        s.tick(); s.flush()
        val all = dir.listFiles()!!.sortedBy { it.name }.flatMap { it.readLines() }
        assertEquals(total + dir.listFiles()!!.size, all.size) // + one meta per day file
        assertTrue(dir.listFiles()!!.sumOf { it.length() } < 2_000_000L)
        assertTrue("appends ${appends}", appends in 1..(total / 64 + 6))
    }

    @Test fun aStampTakenBeforeDeleteAllIsRefusedAtAdmissionAndWipeIsOneStep() {
        val s = store()
        s.add(now, 0, "{}"); s.flush()
        s.add(now, 0, "{\"buffered\":1}")
        val before = s.stamp()
        gen.incrementAndGet() // the Delete all generation bump comes first
        s.wipe { dir.deleteRecursively() }
        assertFalse(dir.exists()); assertEquals(0, s.buffered); assertEquals(1L, s.wipeEpoch); assertTrue(s.wipedAtMs > 0)
        s.add(now, 0, "{\"old\":1}", before)
        assertEquals(0, s.buffered); assertEquals(1L, s.stale)
        // a stamp that predates only the epoch (generation bumped earlier and already observed) is refused too
        val mid = s.stamp(); s.wipe { }
        s.add(now, 0, "{\"mid\":1}", mid); assertEquals(2L, s.stale)
        s.add(now, 0, "{\"new\":1}", s.stamp()); s.flush()
        assertEquals(listOf("""{"t":"meta","ts":$now}""", """{"new":1}"""), lines())
    }

    /** Producers stamp, assemble (a pause), add; a wiper bumps the generation and wipes in a loop. After the last wipe only records of the LAST generation may exist anywhere. */
    @Test fun concurrentProducersAndWipesLeaveNothingFromAnEarlierGeneration() {
        val s = store(flushLines = 8)
        val stop = java.util.concurrent.atomic.AtomicBoolean(false)
        val producers = (0 until 4).map { t ->
            Thread {
                var i = 0
                while (!stop.get()) {
                    val st = s.stamp()
                    if (i++ % 7 == 0) Thread.yield() // "assembling": the window a wipe can fall into
                    s.add(now + i, 0, """{"g":${st.gen},"t":$t}""", st)
                }
            }.apply { start() }
        }
        repeat(60) { Thread.sleep(2); gen.incrementAndGet(); s.wipe { dir.deleteRecursively() } }
        stop.set(true); producers.forEach { it.join() }
        s.flush()
        val last = gen.get()
        val all = (dir.listFiles() ?: emptyArray()).flatMap { it.readLines() }.filter { it.contains("\"g\":") }
        assertTrue(all.toString(), all.all { it.startsWith("""{"g":$last,""") })
    }

    // ---- P2-a: the disk work is on the drain, never on the caller

    @Test fun addNeverBlocksOnADrainThatIsStuckOnTheDiskAndTheBufferStaysBounded() {
        val inAppend = CountDownLatch(1); val release = CountDownLatch(1)
        val pool = java.util.concurrent.Executors.newSingleThreadExecutor()
        try {
            val s = store(maxBuffer = 100, flushLines = 10, executor = pool, append = { f, b -> inAppend.countDown(); release.await(); java.io.FileOutputStream(f, true).use { it.write(b) } })
            repeat(10) { s.add(now, 0, "{}") } // the 10th requests the drain; it sticks in append
            assertTrue(inAppend.await(5, java.util.concurrent.TimeUnit.SECONDS))
            val t0 = System.nanoTime()
            repeat(5_000) { s.add(now, 0, "{}") } // the producer (the hub's main thread) is never held by the disk
            assertTrue("add took ${(System.nanoTime() - t0) / 1_000_000} ms", (System.nanoTime() - t0) < 2_000_000_000L)
            assertTrue(s.buffered <= 100); assertTrue(s.dropped >= 4_900 - 100)
            release.countDown()
            s.flush() // waits for the stuck drain, then writes the rest
            assertEquals(0, s.buffered)
        } finally { release.countDown(); pool.shutdownNow() }
    }

    @Test fun theTriggersOnlyRequestADrainTheCallerRunsNoDiskWork() {
        val queued = java.util.ArrayDeque<Runnable>()
        val s = store(flushLines = 4, executor = java.util.concurrent.Executor { queued.add(it) })
        repeat(4) { s.add(now, 0, "{}") }                 // 64-line trigger (here 4)
        assertEquals(1, queued.size); assertEquals(0, appends); assertFalse(file().exists())
        queued.poll().run(); assertEquals(1, appends)
        s.add(now, 0, "{}"); mono += 60_000; s.tick()      // tick trigger
        assertEquals(1, queued.size); assertEquals(1, appends)
        queued.poll().run(); assertEquals(2, appends)
        s.add(now, 0, "{}"); s.requestFlush()             // stop
        assertEquals(1, queued.size); queued.poll().run(); assertEquals(3, appends)
        s.add(now, 0, "{}"); s.add(now + 86_400_000L, 0, "{}") // day change
        assertEquals(1, queued.size); queued.poll().run()
        assertTrue(file(TimelineStore.dayOf(now + 86_400_000L, 0)).exists()); assertEquals(0, s.buffered)
    }

    @Test fun aWipeWaitsForTheDrainInFlightAndThenTheFolderIsGone() {
        val inAppend = CountDownLatch(1); val release = CountDownLatch(1)
        val pool = java.util.concurrent.Executors.newSingleThreadExecutor()
        try {
            val s = store(flushLines = 2, executor = pool, append = { f, b -> inAppend.countDown(); release.await(); java.io.FileOutputStream(f, true).use { it.write(b) } })
            s.add(now, 0, "{}"); s.add(now, 0, "{}")
            assertTrue(inAppend.await(5, java.util.concurrent.TimeUnit.SECONDS))
            gen.incrementAndGet()
            val wiped = java.util.concurrent.atomic.AtomicBoolean(false)
            val w = Thread { s.wipe { dir.deleteRecursively() }; wiped.set(true) }.apply { start() }
            Thread.sleep(150); assertFalse("the wipe must wait for the write in flight", wiped.get())
            release.countDown(); w.join(5_000)
            assertTrue(wiped.get()); assertFalse(dir.exists())
        } finally { release.countDown(); pool.shutdownNow() }
    }

    @Test fun retentionKeepsGoingPastADeleteThatFailedAndNeverCountsItAsFreed() {
        val s = store(cap = 150)
        dir.mkdirs()
        val f = { n: Int -> File(dir, "2025-11-0$n.ndjson") }
        (1..3).forEach { f(it).writeText("x".repeat(100)) }
        dir.setWritable(false) // every delete fails: the files must stay, and no exception reaches the caller
        try {
            if (f(1).delete()) { dir.setWritable(true); return } // running as a user who can delete anyway (no POSIX permissions): nothing to prove here
            s.enforceRetention("2025-11-05")
            assertTrue((1..3).all { f(it).exists() })
        } finally { dir.setWritable(true) }
        s.enforceRetention("2025-11-05") // the disk works again: the oldest go until the total fits, the newest stays
        assertFalse(f(1).exists()); assertFalse(f(2).exists()); assertTrue(f(3).exists())
    }

    @Test fun theSixtySecondFlushAgeIgnoresAWallClockStep() {
        val s = store()
        s.add(now, 0, "{}")
        now -= 3_600_000; mono += 30_000; s.tick(); assertEquals(0, appends) // the wall clock stepped back an hour: the age still counts 30 s
        now += 7_200_000; mono += 30_000; s.tick(); assertEquals(1, appends) // 60 s of elapsed time
    }
}
