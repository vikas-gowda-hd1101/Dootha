package com.example.service

import android.annotation.SuppressLint
import android.content.Context
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Bundle
import android.os.Looper
import com.example.core.LocationFix
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume

/**
 * Pure Android LocationManager helper (GPS + Network providers, zero Google Location library).
 */
object DeviceLocationProvider {

    @SuppressLint("MissingPermission")
    fun getLastKnownFix(context: Context): LocationFix? {
        if (!PermissionAndRadioHelper.hasAnyLocationPermission(context)) return null
        val lm = context.getSystemService(Context.LOCATION_SERVICE) as? LocationManager ?: return null
        val providers = listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER)
        var best: Location? = null
        for (provider in providers) {
            val loc = runCatching { lm.getLastKnownLocation(provider) }.getOrNull() ?: continue
            if (best == null || isBetterLocation(loc, best)) {
                best = loc
            }
        }
        return best?.toLocationFix(live = false)
    }

    /**
     * Reads last known fix immediately and waits up to [timeoutMs] (default 5 s) for a fresh
     * GPS/Network fix. Returns the fresh fix (live = true) if received, else last known
     * (live = false), or null if no fix is available.
     */
    @SuppressLint("MissingPermission")
    suspend fun requestBestFixForSos(
        context: Context,
        timeoutMs: Long = 5_000L
    ): LocationFix? {
        if (!PermissionAndRadioHelper.hasAnyLocationPermission(context)) return null
        val fallback = getLastKnownFix(context)
        val fresh = withTimeoutOrNull(timeoutMs) {
            requestSingleFreshFix(context)
        }
        return fresh ?: fallback
    }

    @SuppressLint("MissingPermission")
    private suspend fun requestSingleFreshFix(context: Context): LocationFix? =
        suspendCancellableCoroutine { cont ->
            val lm = context.getSystemService(Context.LOCATION_SERVICE) as? LocationManager
            if (lm == null) {
                cont.resume(null)
                return@suspendCancellableCoroutine
            }

            val providers = listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER)
                .filter { runCatching { lm.isProviderEnabled(it) }.getOrDefault(false) }

            if (providers.isEmpty()) {
                cont.resume(null)
                return@suspendCancellableCoroutine
            }

            var completed = false
            val listener = object : LocationListener {
                override fun onLocationChanged(location: Location) {
                    if (completed) return
                    completed = true
                    runCatching { lm.removeUpdates(this) }
                    if (cont.isActive) {
                        cont.resume(location.toLocationFix(live = true))
                    }
                }

                @Deprecated("Deprecated in Java")
                override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) = Unit
                override fun onProviderEnabled(provider: String) = Unit
                override fun onProviderDisabled(provider: String) = Unit
            }

            var registeredAny = false
            for (provider in providers) {
                val ok = runCatching {
                    lm.requestLocationUpdates(provider, 0L, 0f, listener, Looper.getMainLooper())
                    true
                }.getOrDefault(false)
                if (ok) registeredAny = true
            }

            if (!registeredAny) {
                cont.resume(null)
                return@suspendCancellableCoroutine
            }

            cont.invokeOnCancellation {
                runCatching { lm.removeUpdates(listener) }
            }
        }

    @SuppressLint("MissingPermission")
    fun observeLocationFixes(context: Context, minTimeMs: Long = 2_000L): Flow<LocationFix> = callbackFlow {
        val lastKnown = getLastKnownFix(context)
        if (lastKnown != null) {
            trySend(lastKnown)
        }
        if (!PermissionAndRadioHelper.hasAnyLocationPermission(context)) {
            close()
            return@callbackFlow
        }
        val lm = context.getSystemService(Context.LOCATION_SERVICE) as? LocationManager
        if (lm == null) {
            close()
            return@callbackFlow
        }

        val listener = object : LocationListener {
            override fun onLocationChanged(location: Location) {
                trySend(location.toLocationFix(live = true))
            }

            @Deprecated("Deprecated in Java")
            override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) = Unit
            override fun onProviderEnabled(provider: String) = Unit
            override fun onProviderDisabled(provider: String) = Unit
        }

        val providers = listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER)
        for (provider in providers) {
            runCatching {
                if (lm.isProviderEnabled(provider)) {
                    lm.requestLocationUpdates(provider, minTimeMs, 0f, listener, Looper.getMainLooper())
                }
            }
        }

        awaitClose {
            runCatching { lm.removeUpdates(listener) }
        }
    }

    private fun Location.toLocationFix(live: Boolean): LocationFix = LocationFix(
        lat = latitude,
        lon = longitude,
        accM = if (hasAccuracy()) accuracy else 0f,
        fixTimeMs = if (time > 0L) time else System.currentTimeMillis(),
        live = live
    )

    private fun isBetterLocation(candidate: Location, currentBest: Location): Boolean {
        val timeDelta = candidate.time - currentBest.time
        if (timeDelta > 120_000L) return true
        if (timeDelta < -120_000L) return false
        val accuracyDelta = candidate.accuracy - currentBest.accuracy
        return accuracyDelta < 0f || (timeDelta > 0L && accuracyDelta < 50f)
    }
}
