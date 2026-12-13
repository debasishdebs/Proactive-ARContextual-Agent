package com.rokid.context.phone.health

import android.content.Context
import android.content.SharedPreferences
import com.rokid.context.activity.ExerciseSession
import com.rokid.context.activity.HealthLabelStore
import com.rokid.context.activity.StepMinute
import java.time.Instant
import java.time.ZoneId

enum class HealthAvailability { AVAILABLE, NOT_INSTALLED, UPDATE_REQUIRED, UNSUPPORTED }

/** The slice of Health Connect the label sync needs; a seam so tests can use a fake. */
interface HealthSource {
    fun availability(): HealthAvailability
    suspend fun permissionsGranted(): Boolean
    /** Steps per minute, minutes with no steps left out. */
    suspend fun stepMinutes(fromMs: Long, toMs: Long): List<StepMinute>
    suspend fun sessions(fromMs: Long, toMs: Long): List<ExerciseSession>
}

enum class SyncStatus { OK, NOT_AVAILABLE, NO_PERMISSION, FAILED }
data class SyncResult(val status: SyncStatus, val days: Int = 0, val stepMinutes: Int = 0, val sessions: Int = 0)

/**
 * 11 Dec: reads the last [daysBack] local days of steps per minute and walk/run/hike sessions from Health Connect (the owner's watch feeds it) and REPLACES those days' label files. Off unless the owner switched it on
 * and allowed the two read permissions; on this phone only. Never throws: a failure is a status.
 */
class HealthLabelSync(private val source: HealthSource, private val store: HealthLabelStore, private val now: () -> Long = System::currentTimeMillis, private val zone: () -> ZoneId = { ZoneId.systemDefault() }) {
    suspend fun run(daysBack: Int = 2): SyncResult = try {
        when {
            source.availability() != HealthAvailability.AVAILABLE -> SyncResult(SyncStatus.NOT_AVAILABLE)
            !source.permissionsGranted() -> SyncResult(SyncStatus.NO_PERMISSION)
            else -> {
                val to = now()
                val from = Instant.ofEpochMilli(to).atZone(zone()).toLocalDate().minusDays((daysBack - 1).toLong().coerceAtLeast(0)).atStartOfDay(zone()).toInstant().toEpochMilli()
                val steps = source.stepMinutes(from, to); val sessions = source.sessions(from, to)
                val days = store.replace(steps, sessions, from, to)
                SyncResult(SyncStatus.OK, days.size, steps.count { it.steps > 0 }, sessions.size)
            }
        }
    } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (e: Exception) { SyncResult(SyncStatus.FAILED) }
}

/** The owner's choice (default OFF) and the last sync's outcome, for the settings card. Counts only. */
class HealthLabelPrefs(private val p: SharedPreferences) {
    var enabled: Boolean get() = p.getBoolean("enabled", false); set(v) { p.edit().putBoolean("enabled", v).apply() }
    /** The first successful read goes back [BACKFILL_DAYS] days (Health Connect allows 30 back by default); after that a read covers the last two days. */
    val backfilled: Boolean get() = p.getBoolean("backfilled", false)
    /** Days the next read should cover. */
    fun daysToRead(): Int = if (backfilled) 2 else BACKFILL_DAYS
    fun record(r: SyncResult, atMs: Long, daysBack: Int = 2) { p.edit().apply { if (r.status == SyncStatus.OK && daysBack >= BACKFILL_DAYS) putBoolean("backfilled", true) }.putString("status", r.status.name).putLong("at", atMs).putInt("days", r.days).putInt("steps", r.stepMinutes).putInt("sessions", r.sessions).apply() }
    val lastStatus: SyncStatus? get() = p.getString("status", null)?.let { runCatching { SyncStatus.valueOf(it) }.getOrNull() }
    val lastAtMs: Long get() = p.getLong("at", 0L)
    val lastDays: Int get() = p.getInt("days", 0)
    val lastStepMinutes: Int get() = p.getInt("steps", 0)
    val lastSessions: Int get() = p.getInt("sessions", 0)
    companion object { const val BACKFILL_DAYS = 30; fun of(c: Context) = HealthLabelPrefs(c.applicationContext.getSharedPreferences("health_labels", Context.MODE_PRIVATE)) }
}
