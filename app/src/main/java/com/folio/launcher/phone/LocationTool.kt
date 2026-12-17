package com.folio.launcher.phone

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationManager
import android.os.CancellationSignal
import android.os.SystemClock
import kotlin.coroutines.resume
import kotlin.math.roundToInt
import kotlin.math.roundToLong
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject

/**
 * Where the phone is now, from the platform LocationManager only: one current read with a 10 s
 * limit, falling back to the newest last-known fix across the fused, network and GPS providers.
 * Coordinates only (no geocoding, no network); any field the fix does not carry is left out, and
 * `age_s` and `fresh` are always there so a stale fix is never read as now.
 */
internal class LocationTool(private val app: Context) : PhoneTool {
    override val name: String = "location"
    override val title: String = "Location"
    override val description: String =
        "Reads where the phone is now: latitude, longitude, accuracy in metres and how old the fix is. Ask only when the task needs the owner's place."
    override val inputSchema: JsonObject = buildJsonObject {
        put("type", "object")
        putJsonObject("properties") {}
        put("additionalProperties", false)
    }
    override val needs: List<String> = listOf(
        Manifest.permission.ACCESS_COARSE_LOCATION,
        Manifest.permission.ACCESS_FINE_LOCATION,
    )

    override suspend fun call(args: JsonObject): PhoneToolResult = withContext(Dispatchers.IO) {
        if (!hasPermission()) return@withContext PhoneToolResult(PERMISSION_MESSAGE, isError = true)
        try {
            read()
        } catch (e: SecurityException) {
            PhoneToolResult(PERMISSION_MESSAGE, isError = true)
        }
    }

    @SuppressLint("MissingPermission")
    private suspend fun read(): PhoneToolResult {
        val manager = app.getSystemService(LocationManager::class.java)
            ?: return PhoneToolResult("Location is off on the phone.", isError = true)
        val enabled = try {
            manager.isLocationEnabled
        } catch (e: SecurityException) {
            return PhoneToolResult(PERMISSION_MESSAGE, isError = true)
        }
        if (!enabled) return PhoneToolResult("Location is off on the phone.", isError = true)

        val providers = try {
            manager.getProviders(true)
        } catch (e: SecurityException) {
            return PhoneToolResult(PERMISSION_MESSAGE, isError = true)
        }
        val provider = pickProvider(providers)
        val fresh = if (provider != null) currentLocation(manager, provider) else null
        val fix = fresh ?: lastKnown(manager, providers)
            ?: return PhoneToolResult("No location fix is available on the phone.", isError = true)

        val body = buildJsonObject {
            put("latitude", round6(fix.latitude))
            put("longitude", round6(fix.longitude))
            if (fix.hasAccuracy()) put("accuracy_m", fix.accuracy.roundToInt())
            put("age_s", ageSeconds(fix))
            if (fix.hasSpeed()) put("speed_mps", (fix.speed * 100.0).roundToInt() / 100.0)
            put("provider", fix.provider ?: provider ?: "unknown")
            put("fresh", fresh != null)
        }
        return PhoneToolResult(body.toString())
    }

    private fun pickProvider(providers: List<String>): String? = when {
        LocationManager.FUSED_PROVIDER in providers -> LocationManager.FUSED_PROVIDER
        LocationManager.NETWORK_PROVIDER in providers -> LocationManager.NETWORK_PROVIDER
        LocationManager.GPS_PROVIDER in providers -> LocationManager.GPS_PROVIDER
        else -> null
    }

    @SuppressLint("MissingPermission")
    private suspend fun currentLocation(manager: LocationManager, provider: String): Location? =
        withTimeoutOrNull(FIX_TIMEOUT_MS) {
            suspendCancellableCoroutine { continuation ->
                val signal = CancellationSignal()
                continuation.invokeOnCancellation { signal.cancel() }
                try {
                    manager.getCurrentLocation(provider, signal, app.mainExecutor) { location ->
                        if (continuation.isActive) continuation.resume(location)
                    }
                } catch (e: IllegalArgumentException) {
                    if (continuation.isActive) continuation.resume(null)
                }
            }
        }

    @SuppressLint("MissingPermission")
    private fun lastKnown(manager: LocationManager, enabled: List<String>): Location? =
        PROVIDER_ORDER
            .filter { it in enabled }
            .mapNotNull { provider ->
                try {
                    manager.getLastKnownLocation(provider)
                } catch (e: IllegalArgumentException) {
                    null
                }
            }
            .maxByOrNull { it.elapsedRealtimeNanos }

    private fun ageSeconds(location: Location): Long {
        val elapsed = location.elapsedRealtimeNanos
        if (elapsed > 0L) {
            val age = (SystemClock.elapsedRealtimeNanos() - elapsed) / 1_000_000_000L
            return age.coerceAtLeast(0L)
        }
        val wall = location.time
        if (wall > 0L) {
            val age = (System.currentTimeMillis() - wall) / 1000L
            return age.coerceAtLeast(0L)
        }
        return 0L
    }

    private fun round6(value: Double): Double = (value * 1_000_000.0).roundToLong() / 1_000_000.0

    private fun hasPermission(): Boolean = needs.all { permission ->
        try {
            app.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED
        } catch (e: Exception) {
            false
        }
    }

    private companion object {
        const val PERMISSION_MESSAGE = "Location permission is not granted."
        const val FIX_TIMEOUT_MS = 10_000L
        val PROVIDER_ORDER = listOf(
            LocationManager.FUSED_PROVIDER,
            LocationManager.NETWORK_PROVIDER,
            LocationManager.GPS_PROVIDER,
        )
    }
}
