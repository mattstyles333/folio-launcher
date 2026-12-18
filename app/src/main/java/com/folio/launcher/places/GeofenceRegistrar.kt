package com.folio.launcher.places

import android.Manifest.permission.ACCESS_BACKGROUND_LOCATION
import android.Manifest.permission.ACCESS_FINE_LOCATION
import android.annotation.SuppressLint
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager.PERMISSION_GRANTED
import android.os.SystemClock
import com.folio.launcher.hub.HubConfig.Place
import com.google.android.gms.location.Geofence
import com.google.android.gms.location.GeofencingRequest
import com.google.android.gms.location.LocationServices
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.tasks.await

internal fun Context.precise() = checkSelfPermission(ACCESS_FINE_LOCATION) == PERMISSION_GRANTED
internal fun Context.background() = precise() && checkSelfPermission(ACCESS_BACKGROUND_LOCATION) == PERMISSION_GRANTED

internal class GeofenceRegistrar(private val context: Context) {
    private val lock = Mutex()
    private var registered: List<Place>? = null
    private var registeredAt = 0L
    suspend fun invalidate() = lock.withLock { registered = null }
    private val target by lazy {
        PendingIntent.getBroadcast(context, 0, Intent(context, GeofenceReceiver::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE)
    }

    @SuppressLint("MissingPermission") // background() checks both grants.
    suspend fun reconcile(desired: () -> List<Place>) = lock.withLock {
        val places = desired().filter { it.lat != null && it.lon != null && (it.radiusM ?: 0) > 0 }
            .takeIf { context.background() }.orEmpty()
        val refresh = registered == places
        if (refresh && SystemClock.elapsedRealtime() - registeredAt < 3_600_000L) return@withLock
        registered = null
        runCatching {
            val client = LocationServices.getGeofencingClient(context)
            if (!refresh) client.removeGeofences(target).await()
            if (places.isNotEmpty()) {
                val request = GeofencingRequest.Builder().setInitialTrigger(GeofencingRequest.INITIAL_TRIGGER_DWELL)
                places.forEach { p ->
                    request.addGeofence(Geofence.Builder().setRequestId(p.id)
                        .setCircularRegion(p.lat!!, p.lon!!, p.radiusM!!.toFloat())
                        .setTransitionTypes(Geofence.GEOFENCE_TRANSITION_DWELL or Geofence.GEOFENCE_TRANSITION_EXIT)
                        .setLoiteringDelay(120_000)
                        .setNotificationResponsiveness(60_000)
                        .setExpirationDuration(Geofence.NEVER_EXPIRE).build())
                }
                client.addGeofences(request.build(), target).await()
            }
            registered = places
            registeredAt = SystemClock.elapsedRealtime()
        }
        Unit
    }
}
