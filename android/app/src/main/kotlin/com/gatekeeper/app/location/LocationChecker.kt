package com.gatekeeper.app.location

import android.annotation.SuppressLint
import android.content.Context
import android.location.Location
import com.gatekeeper.app.store.AppConfig
import com.gatekeeper.app.system.PermissionMonitor
import com.google.android.gms.location.CurrentLocationRequest
import com.google.android.gms.location.LocationServices
import com.google.android.gms.location.Priority
import com.google.android.gms.tasks.CancellationTokenSource
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withTimeoutOrNull

/**
 * One fresh, on-device location fix, used when the car connects while the geofence says outside (geofence
 * transitions can be wrong). Uses the fused location provider the geofence already relies on: no API key and
 * no network calls of our own.
 *
 * Never returns a stale position: only fixes at most [MAX_AGE_MS] old are accepted, and no fix within
 * [DURATION_MS] means null (no call).
 */
class LocationChecker(context: Context) {
    private val app = context.applicationContext

    data class Fix(val distanceMeters: Double, val accuracyMeters: Double?)

    @SuppressLint("MissingPermission") // checked with PermissionMonitor.backgroundLocationOk
    suspend fun distanceToParking(config: AppConfig): Fix? {
        val lat = config.latitude ?: return null
        val lng = config.longitude ?: return null
        // Runs while the app is in the background, so background location access is required.
        if (!PermissionMonitor.backgroundLocationOk(app)) return null
        val client = LocationServices.getFusedLocationProviderClient(app)
        val request = CurrentLocationRequest.Builder()
            .setPriority(Priority.PRIORITY_HIGH_ACCURACY)
            .setMaxUpdateAgeMillis(MAX_AGE_MS)
            .setDurationMillis(DURATION_MS)
            .build()
        val cts = CancellationTokenSource()
        val location = withTimeoutOrNull(DURATION_MS + 10_000) {
            client.getCurrentLocation(request, cts.token).await()
        }
        if (location == null) {
            cts.cancel()
            return null
        }
        val out = FloatArray(1)
        Location.distanceBetween(location.latitude, location.longitude, lat, lng, out)
        return Fix(out[0].toDouble(), if (location.hasAccuracy()) location.accuracy.toDouble() else null)
    }

    private companion object {
        const val MAX_AGE_MS = 10_000L
        const val DURATION_MS = 30_000L
    }
}
