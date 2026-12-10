package com.monsoonmesh.location

import android.annotation.SuppressLint
import android.content.Context
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Bundle
import android.os.Looper
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

data class GeoFix(
    val lat: Double = 19.0760,
    val lon: Double = 72.8777,
    val accuracyM: Float = 0f,
    val isLiveFix: Boolean = false,
    val provider: String = "fallback"
)

/**
 * Native Android LocationManager GPS/Network provider + pure-Kotlin Haversine distance & bearing math.
 * Avoids Google Play Services dependency so it works on de-Googled / offline emergency builds.
 */
class LocationHelper(context: Context) {

    private val locationManager =
        context.applicationContext.getSystemService(Context.LOCATION_SERVICE) as? LocationManager

    private val _currentFix = MutableStateFlow(GeoFix())
    val currentFix: StateFlow<GeoFix> = _currentFix.asStateFlow()

    private var started = false

    private val listener = object : LocationListener {
        override fun onLocationChanged(location: Location) {
            updateFromLocation(location)
        }

        @Deprecated("Deprecated in API 29")
        override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}
        override fun onProviderEnabled(provider: String) {}
        override fun onProviderDisabled(provider: String) {}
    }

    @SuppressLint("MissingPermission")
    fun start() {
        if (started) return
        val lm = locationManager ?: return
        started = true

        runCatching {
            val providers = listOf(
                LocationManager.GPS_PROVIDER,
                LocationManager.NETWORK_PROVIDER,
                LocationManager.PASSIVE_PROVIDER
            )
            var bestLast: Location? = null
            for (p in providers) {
                if (lm.isProviderEnabled(p)) {
                    val last = lm.getLastKnownLocation(p)
                    if (last != null && (bestLast == null || last.time > bestLast.time)) {
                        bestLast = last
                    }
                    lm.requestLocationUpdates(p, 4_000L, 2f, listener, Looper.getMainLooper())
                }
            }
            bestLast?.let(::updateFromLocation)
        }
    }

    fun stop() {
        if (!started) return
        started = false
        runCatching { locationManager?.removeUpdates(listener) }
    }

    private fun updateFromLocation(loc: Location) {
        _currentFix.value = GeoFix(
            lat = loc.latitude,
            lon = loc.longitude,
            accuracyM = loc.accuracy,
            isLiveFix = true,
            provider = loc.provider ?: "gps"
        )
    }

    companion object {
        private const val EARTH_RADIUS_M = 6_371_000.0

        fun distanceMeters(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Float {
            val dLat = Math.toRadians(lat2 - lat1)
            val dLon = Math.toRadians(lon2 - lon1)
            val rLat1 = Math.toRadians(lat1)
            val rLat2 = Math.toRadians(lat2)
            val a = sin(dLat / 2).pow(2) + cos(rLat1) * cos(rLat2) * sin(dLon / 2).pow(2)
            val c = 2 * atan2(sqrt(a), sqrt(1 - a))
            return (EARTH_RADIUS_M * c).toFloat()
        }

        fun bearingDegrees(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Float {
            val rLat1 = Math.toRadians(lat1)
            val rLat2 = Math.toRadians(lat2)
            val dLon = Math.toRadians(lon2 - lon1)
            val y = sin(dLon) * cos(rLat2)
            val x = cos(rLat1) * sin(rLat2) - sin(rLat1) * cos(rLat2) * cos(dLon)
            val deg = Math.toDegrees(atan2(y, x))
            return ((deg + 360.0) % 360.0).toFloat()
        }
    }
}
