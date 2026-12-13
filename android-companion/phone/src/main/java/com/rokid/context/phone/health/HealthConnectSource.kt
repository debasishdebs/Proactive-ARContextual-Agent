package com.rokid.context.phone.health

import android.content.Context
import androidx.health.connect.client.HealthConnectClient
import androidx.health.connect.client.permission.HealthPermission
import androidx.health.connect.client.records.ExerciseSessionRecord
import androidx.health.connect.client.records.StepsRecord
import androidx.health.connect.client.request.AggregateGroupByDurationRequest
import androidx.health.connect.client.request.ReadRecordsRequest
import androidx.health.connect.client.time.TimeRangeFilter
import com.rokid.context.activity.ExerciseSession
import com.rokid.context.activity.StepMinute
import java.time.Duration
import java.time.Instant

/** Health Connect behind [HealthSource]. Steps are the de-duplicated total across the user's sources (watch, phone), one slice per minute, read in 6 h chunks. */
class HealthConnectSource(private val context: Context) : HealthSource {
    private val client by lazy { HealthConnectClient.getOrCreate(context) }

    override fun availability(): HealthAvailability = try {
        when (HealthConnectClient.getSdkStatus(context)) {
            HealthConnectClient.SDK_AVAILABLE -> HealthAvailability.AVAILABLE
            HealthConnectClient.SDK_UNAVAILABLE_PROVIDER_UPDATE_REQUIRED -> HealthAvailability.UPDATE_REQUIRED
            else -> HealthAvailability.NOT_INSTALLED
        }
    } catch (e: Exception) { HealthAvailability.UNSUPPORTED }

    override suspend fun permissionsGranted(): Boolean = client.permissionController.getGrantedPermissions().containsAll(PERMISSIONS)

    override suspend fun stepMinutes(fromMs: Long, toMs: Long): List<StepMinute> {
        val out = ArrayList<StepMinute>()
        var a = fromMs
        while (a < toMs) {
            val b = minOf(a + CHUNK_MS, toMs)
            val groups = client.aggregateGroupByDuration(AggregateGroupByDurationRequest(setOf(StepsRecord.COUNT_TOTAL), TimeRangeFilter.between(Instant.ofEpochMilli(a), Instant.ofEpochMilli(b)), Duration.ofMinutes(1)))
            for (g in groups) { val n = g.result[StepsRecord.COUNT_TOTAL] ?: continue; if (n > 0) out += StepMinute(g.startTime.toEpochMilli() / 60_000L, n.toInt()) }
            a = b
        }
        return out
    }

    override suspend fun sessions(fromMs: Long, toMs: Long): List<ExerciseSession> {
        val out = ArrayList<ExerciseSession>(); var token: String? = null
        do {
            val r = client.readRecords(ReadRecordsRequest(ExerciseSessionRecord::class, TimeRangeFilter.between(Instant.ofEpochMilli(fromMs), Instant.ofEpochMilli(toMs)), pageToken = token))
            r.records.forEach { out += ExerciseSession(it.startTime.toEpochMilli(), it.endTime.toEpochMilli(), kind(it.exerciseType)) }
            token = r.pageToken
        } while (token != null)
        return out
    }

    companion object {
        private const val CHUNK_MS = 6 * 3_600_000L
        val PERMISSIONS: Set<String> = setOf(HealthPermission.getReadPermission(StepsRecord::class), HealthPermission.getReadPermission(ExerciseSessionRecord::class))
        fun kind(type: Int): String = when (type) {
            ExerciseSessionRecord.EXERCISE_TYPE_WALKING -> "WALKING"
            ExerciseSessionRecord.EXERCISE_TYPE_RUNNING, ExerciseSessionRecord.EXERCISE_TYPE_RUNNING_TREADMILL -> "RUNNING"
            ExerciseSessionRecord.EXERCISE_TYPE_HIKING -> "HIKING"
            else -> "OTHER"
        }
    }
}
