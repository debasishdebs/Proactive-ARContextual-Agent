package com.rokid.context.phone.place

import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.location.LocationManager
import android.os.SystemClock
import androidx.core.content.ContextCompat
import androidx.core.location.LocationManagerCompat
import com.google.android.gms.location.LocationServices
import com.google.android.gms.location.Priority
import com.google.android.gms.tasks.CancellationTokenSource
import com.rokid.context.phone.hub.ContextHubService
import com.rokid.context.phone.zone.ZoneController
import com.rokid.context.work.frames.place.FixRefusal
import com.rokid.context.work.frames.place.PlaceFix
import com.rokid.context.work.frames.place.PlaceFixResult
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume

/** WP-E: the access state of a one-shot request, read at the moment it is asked. The system Location switch is read FIRST (opening the app cannot enable it). */
enum class FixAccess { OK, NO_PERMISSION, NO_FG_TYPE, LOCATION_OFF }

/**
 * The fix Place Guide matches against, from the hub's foreground location only (no background location, no geofencing): the newest fix the pause-zone location stream already holds when it is
 * fresh, otherwise one on-demand request while the hub's foreground service holds the `location` type (or the app is visible). The fix is handed to the sampler as a value; it is never stored,
 * logged or sent. A permission or system switch that is off, or a request that fails or times out, is simply no fix.
 */
class PlaceFixProvider(
    private val controller: () -> ZoneController?,
    private val elapsed: () -> Long = SystemClock::elapsedRealtime,
    private val oneShot: suspend () -> PlaceFix?,
    /** WP-E: the one-shot request with its typed access refusal. Default: [oneShot] with no access information (older tests, any caller that does not care). */
    private val oneShotTyped: (suspend () -> PlaceFixResult)? = null,
) {
    /** Nullable form (pin creation and every caller that only needs the fix). Same path as [freshTyped]. */
    suspend fun fresh(): PlaceFix? = freshTyped().fix

    /**
     * WP-E: the cached zone-stream fix when it is fresh and accurate (checked FIRST, whatever the access state: a permitted cached fix keeps working), else one one-shot request whose
     * refusal is typed by the SAME access read that decided it (never a second read after the request returned: the foreground can change during its 8 s).
     */
    suspend fun freshTyped(): PlaceFixResult {
        controller()?.lastFix()?.let { f ->
            val age = elapsed() - f.timeMs
            if (age in 0..MAX_AGE_MS && !f.accuracyM.isNaN() && f.accuracyM <= MAX_ACCURACY_M) return PlaceFixResult(PlaceFix(f.lat, f.lon, age, f.accuracyM, capturedAtElapsedMs = f.timeMs))
        }
        return oneShotTyped?.invoke() ?: PlaceFixResult(oneShot())
    }

    companion object {
        fun create(ctx: Context, controller: () -> ZoneController?) =
            PlaceFixProvider(controller, oneShot = { requestOnce(ctx.applicationContext) }, oneShotTyped = { requestOnceTyped(ctx.applicationContext) })

        const val MAX_AGE_MS = 60_000L
        const val MAX_ACCURACY_M = 50f
        private const val ONE_SHOT_TIMEOUT_MS = 8_000L

        /** The pure decision behind [accessState]: Location switch first, then the permission, then the foreground type (held or the app visible). */
        internal fun decide(locationOn: Boolean, permitted: Boolean, typeHeldOrFront: Boolean): FixAccess = when {
            !locationOn -> FixAccess.LOCATION_OFF
            !permitted -> FixAccess.NO_PERMISSION
            !typeHeldOrFront -> FixAccess.NO_FG_TYPE
            else -> FixAccess.OK
        }

        fun accessState(ctx: Context): FixAccess {
            val lm = ctx.getSystemService(Context.LOCATION_SERVICE) as? LocationManager
            val on = lm != null && runCatching { LocationManagerCompat.isLocationEnabled(lm) }.getOrDefault(false)
            val perm = ContextCompat.checkSelfPermission(ctx, android.Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED ||
                ContextCompat.checkSelfPermission(ctx, android.Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
            return decide(on, perm, ContextHubService.locationHeld.value || ContextHubService.appInForeground())
        }

        internal fun refusalOf(a: FixAccess): FixRefusal? = when (a) {
            FixAccess.OK -> null
            FixAccess.NO_PERMISSION -> FixRefusal.NO_PERMISSION
            FixAccess.NO_FG_TYPE -> FixRefusal.NO_FG_TYPE
            FixAccess.LOCATION_OFF -> FixRefusal.LOCATION_OFF
        }

        suspend fun requestOnce(ctx: Context): PlaceFix? = requestOnceTyped(ctx).fix

        @SuppressLint("MissingPermission") // accessState checks the permission first
        suspend fun requestOnceTyped(ctx: Context): PlaceFixResult {
            val access = accessState(ctx)
            if (access != FixAccess.OK) return PlaceFixResult(null, refusalOf(access))
            val fix = withTimeoutOrNull(ONE_SHOT_TIMEOUT_MS) {
                suspendCancellableCoroutine { cont ->
                    val cts = CancellationTokenSource()
                    cont.invokeOnCancellation { cts.cancel() }
                    try {
                        LocationServices.getFusedLocationProviderClient(ctx).getCurrentLocation(Priority.PRIORITY_HIGH_ACCURACY, cts.token)
                            .addOnSuccessListener { l ->
                                val age = l?.let { (SystemClock.elapsedRealtimeNanos() - it.elapsedRealtimeNanos) / 1_000_000L }
                                cont.resume(if (l != null && age != null && l.hasAccuracy()) PlaceFix(l.latitude, l.longitude, age, l.accuracy, capturedAtElapsedMs = l.elapsedRealtimeNanos / 1_000_000L) else null)
                            }
                            .addOnFailureListener { cont.resume(null) }
                    } catch (_: Exception) { cont.resume(null) }
                }
            }
            return PlaceFixResult(fix) // a request that was ALLOWED and failed or timed out is a plain "no fix": never an access refusal
        }
    }
}
