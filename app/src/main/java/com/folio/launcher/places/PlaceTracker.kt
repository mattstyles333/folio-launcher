package com.folio.launcher.places

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.location.Location
import android.os.SystemClock
import androidx.core.content.ContextCompat
import com.folio.launcher.FolioApp
import com.folio.launcher.hub.HubConfig.Place
import com.google.android.gms.location.Geofence
import com.google.android.gms.location.GeofencingEvent
import com.google.android.gms.location.LocationServices
import com.google.android.gms.location.Priority
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.tasks.await
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

internal class PlaceTracker(private val app: FolioApp) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val fences = GeofenceRegistrar(app)
    private val profiles = ProfileApplier(app.ringer)
    val store = PlacesStore(app)
    val current get() = store.current
    private var newest: Location? = null

    init {
        store.load(app.hubConfig.state.value)
    }

    fun start() {
        ContextCompat.registerReceiver(app, GeofenceReceiver(), IntentFilter(Intent.ACTION_USER_PRESENT),
            ContextCompat.RECEIVER_NOT_EXPORTED)
        scope.launch {
            combine(app.hubConfig.state, app.hub.status) { config, status -> config to status.configured }
                .distinctUntilChanged().collect { (config, connected) ->
                    store.load(config)
                    if (config == null || connected && (!app.precise() ||
                        store.places.value.none { it.id == current.value && it.lat != null })) {
                        transition(null)
                    }
                    if (connected || config == null) scope.launch { register() }
                    if (connected && config != null && app.hub.inForeground) scope.launch { checkLast() }
                }
        }
    }

    private suspend fun register() = fences.reconcile {
        if (app.hub.status.value.configured) store.places.value else emptyList()
    }

    fun enable(on: Boolean) {
        store.enable(on)
        if (!on) profiles.change(null, false)
    }

    fun resume() = scope.launch {
        if (!app.hub.status.value.configured) return@launch
        if (!app.precise()) transition(null) else checkLast()
        register()
    }

    @SuppressLint("MissingPermission")
    suspend fun fix(fresh: Boolean): Location? {
        if (!app.precise() || (!app.hub.inForeground && !app.background())) return null
        return runCatching {
            val client = LocationServices.getFusedLocationProviderClient(app)
            if (fresh) client.getCurrentLocation(Priority.PRIORITY_HIGH_ACCURACY, null).await()
            else client.lastLocation.await()
        }.getOrNull()?.takeIf {
            (app.hub.inForeground || app.background()) &&
                (SystemClock.elapsedRealtimeNanos() - it.elapsedRealtimeNanos) / 1_000_000 in 0L..120_000L
        }
    }

    private suspend fun checkLast() {
        if (!app.hub.status.value.configured) return
        val fix = fix(false) ?: return
        if (fix.hasAccuracy() && fix.accuracy <= 100) locate(fix, margin = fix.accuracy)
    }

    fun set(place: Place, fix: Location) {
        if (!app.hub.status.value.configured || !app.precise()) return
        val radius = place.radiusM ?: 150
        store.set(place.copy(lat = fix.latitude, lon = fix.longitude, radiusM = radius))
        app.hub.placeEvent("place_set", buildJsonObject {
            put("place_id", place.id)
            put("name", place.name)
            put("lat", fix.latitude)
            put("lon", fix.longitude)
            put("radius_m", radius)
        })
        locate(fix)
        scope.launch { register() }
    }

    private fun locate(fix: Location, margin: Float = 0f, dwelled: List<String>? = null) {
        if (fix.elapsedRealtimeNanos < (newest?.elapsedRealtimeNanos ?: 0L) ||
            !app.hub.status.value.configured || !app.precise()) return
        newest = fix
        // A fallback fix must clear the boundary by its own uncertainty in either direction.
        val nearest = store.places.value.mapNotNull { place ->
            if (dwelled != null && place.id !in dwelled) return@mapNotNull null
            val distance = place.distance(fix) ?: return@mapNotNull null
            val radius = place.radiusM ?: return@mapNotNull null
            if (margin > 0 && place.id == current.value && distance <= radius + margin) return
            if (distance + margin <= radius) place.id to distance else null
        }.minByOrNull { it.second }
        if (dwelled != null && nearest == null) return
        transition(nearest?.first)
    }

    private fun transition(next: String?) {
        val previous = current.value
        if (previous == next) return
        val returning = store.move(next)
        val profile = app.hubConfig.state.value?.profiles?.find { it.place == next }
        profiles.change(profile.takeIf { store.enabled.value }, returning)
        fun report(id: String, action: String) = app.hub.placeEvent("place", buildJsonObject {
            put("place_id", id)
            put("transition", action)
        })
        if (previous != null) report(previous, "exit")
        if (next != null) report(next, "enter")
    }

    suspend fun receive(intent: Intent) {
        if (!app.background() || app.hubConfig.state.value == null) return
        app.hub.status.first { it.configured }
        if (intent.action == Intent.ACTION_USER_PRESENT) return checkLast()
        val event = GeofencingEvent.fromIntent(intent) ?: return
        if (event.hasError()) return fences.invalidate()
        val ids = event.triggeringGeofences.orEmpty().map { it.requestId }
        when (event.geofenceTransition) {
            Geofence.GEOFENCE_TRANSITION_DWELL -> event.triggeringLocation?.let { locate(it, dwelled = ids) }
            Geofence.GEOFENCE_TRANSITION_EXIT -> if (current.value in ids) {
                val exit = event.triggeringLocation
                val latest = newest
                if (exit != null && latest != null && exit.elapsedRealtimeNanos < latest.elapsedRealtimeNanos) {
                    val place = store.places.value.find { it.id == current.value }
                    if (place != null && (place.distance(latest) ?: Float.MAX_VALUE) <= (place.radiusM ?: 0)) return
                } else if (exit != null) newest = exit
                transition(null)
            }
        }
    }

    companion object {
        suspend fun onBoot(context: Context) {
            val app = context.applicationContext as FolioApp
            if (app.hubOrNull == null || app.hubConfig.state.value == null) return
            app.hub.status.first { it.configured }
            app.places.register()
        }
    }
}
