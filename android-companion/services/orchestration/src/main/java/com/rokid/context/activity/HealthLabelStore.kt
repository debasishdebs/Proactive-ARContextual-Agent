package com.rokid.context.activity

import android.content.Context
import java.io.File
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

/** Steps in one minute (the epoch minute and the count; zero minutes are not stored). */
data class StepMinute(val minuteEpoch: Long, val steps: Int)

/** A walk, run or hike session the watch or a health app recorded. [kind] is a token (WALKING, RUNNING, HIKING, OTHER). */
data class ExerciseSession(val startMs: Long, val endMs: Long, val kind: String)

/**
 * 11 Dec: calibration labels read from Health Connect (the owner's watch steps and walk sessions), one NDJSON file per local day under `noBackupFilesDir/health_labels/`. They are the ground truth the activity
 * recogniser is scored against, so the owner no longer has to send screenshots. Health data: it stays on this phone, never leaves it, is never logged (counts only on screen) and "Delete all" removes the folder.
 * A day's file is REPLACED on every sync (the source de-duplicates, so a re-read never doubles a minute). Lines: `{"v":1,"t":"steps","m":<epoch minute>,"n":<steps>}` and `{"v":1,"t":"ex","s":<ms>,"e":<ms>,"k":"WALKING"}`.
 */
class HealthLabelStore(private val dir: File, private val zone: () -> ZoneId = { ZoneId.systemDefault() }) {
    private fun fileFor(day: LocalDate) = File(dir, "$day.ndjson")

    /** Groups by LOCAL day and rewrites each touched day atomically. A session is filed under the day it starts. Returns the days written. */
    @Synchronized fun replace(steps: List<StepMinute>, sessions: List<ExerciseSession>, windowFromMs: Long, windowToMs: Long): List<LocalDate> {
        val z = zone()
        fun day(ms: Long) = Instant.ofEpochMilli(ms).atZone(z).toLocalDate()
        val stepsByDay = steps.filter { it.steps > 0 }.groupBy { day(it.minuteEpoch * 60_000L) }
        val sessByDay = sessions.groupBy { day(it.startMs) }
        // every day the window touches is rewritten (an empty day removes a stale file): a re-read of the same window must give the same files
        val touched = generateSequence(day(windowFromMs)) { d -> d.plusDays(1).takeIf { !it.isAfter(day(windowToMs)) } }.toList()
        dir.mkdirs()
        for (d in touched) {
            val st = (stepsByDay[d] ?: emptyList()).sortedBy { it.minuteEpoch }
            val se = (sessByDay[d] ?: emptyList()).sortedBy { it.startMs }
            val f = fileFor(d)
            if (st.isEmpty() && se.isEmpty()) { f.delete(); continue }
            val tmp = File(dir, "$d.ndjson.tmp")
            tmp.bufferedWriter().use { w ->
                se.forEach { w.write("{\"v\":1,\"t\":\"ex\",\"s\":${it.startMs},\"e\":${it.endMs},\"k\":\"${it.kind}\"}\n") }
                st.forEach { w.write("{\"v\":1,\"t\":\"steps\",\"m\":${it.minuteEpoch},\"n\":${it.steps}}\n") }
            }
            if (!tmp.renameTo(f)) { f.delete(); tmp.renameTo(f) }
        }
        return touched.filter { fileFor(it).exists() }
    }

    @Synchronized fun days(): List<LocalDate> = dir.listFiles()?.mapNotNull { runCatching { LocalDate.parse(it.name.removeSuffix(".ndjson")) }.getOrNull() }?.sorted() ?: emptyList()

    /** The parsed day, or empty lists. */
    @Synchronized fun read(day: LocalDate): Pair<List<StepMinute>, List<ExerciseSession>> {
        val f = fileFor(day); if (!f.isFile) return emptyList<StepMinute>() to emptyList()
        val steps = ArrayList<StepMinute>(); val sess = ArrayList<ExerciseSession>()
        f.forEachLine { l ->
            runCatching {
                val m = Regex("\"m\":(\\d+),\"n\":(\\d+)").find(l); if (l.contains("\"t\":\"steps\"") && m != null) steps += StepMinute(m.groupValues[1].toLong(), m.groupValues[2].toInt())
                val e = Regex("\"s\":(\\d+),\"e\":(\\d+),\"k\":\"(\\w+)\"").find(l); if (l.contains("\"t\":\"ex\"") && e != null) sess += ExerciseSession(e.groupValues[1].toLong(), e.groupValues[2].toLong(), e.groupValues[3])
            }
        }
        return steps to sess
    }

    /** Delete all: the folder goes. True when nothing is left. */
    @Synchronized fun wipe(): Boolean { dir.deleteRecursively(); return !dir.exists() }

    companion object {
        const val DIR = "health_labels"
        fun dir(context: Context) = File(context.noBackupFilesDir, DIR)
    }
}
