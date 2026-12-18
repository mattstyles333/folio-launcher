package com.folio.launcher.places

import android.content.Context
import android.location.Location
import androidx.core.content.edit
import com.folio.launcher.hub.HubConfig
import com.folio.launcher.hub.HubConfig.Place
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.serialization.json.Json

internal fun Place.distance(fix: Location): Float? {
    val metres = FloatArray(1)
    Location.distanceBetween(lat ?: return null, lon ?: return null, fix.latitude, fix.longitude, metres)
    return metres[0]
}

internal class PlacesStore(context: Context) {
    private val prefs = context.getSharedPreferences("folio_places", Context.MODE_PRIVATE)
    val enabled = MutableStateFlow(prefs.getBoolean("enabled", true))
    val current = MutableStateFlow(prefs.getString("current", null))
    val places = MutableStateFlow<List<Place>>(emptyList())

    fun enable(on: Boolean) {
        prefs.edit { putBoolean("enabled", on) }
        enabled.value = on
    }

    fun move(id: String?): Boolean {
        val now = System.currentTimeMillis()
        val returning = id != null && prefs.getString("last_exit", null) == id &&
            now - prefs.getLong("exit_at", 0L) in 0L until 1_800_000L
        prefs.edit {
            current.value?.let { putString("last_exit", it).putLong("exit_at", now) }
            putString("current", id)
        }
        current.value = id
        return returning
    }

    fun set(place: Place) {
        prefs.edit { putString(place.id, Json.encodeToString(place)) }
        places.value = places.value.map { if (it.id == place.id) place else it }
    }

    fun load(config: HubConfig?) {
        if (config == null) {
            prefs.edit { remove("home").remove("work").remove("gym") }
            places.value = emptyList()
            return
        }
        places.value = listOf("home", "work", "gym").map { id ->
            val remote = config.places.find { it.id == id } ?: Place(id, id.replaceFirstChar { it.uppercase() })
            // Hold the local fix until the hub echoes it; subsequent edits there can win again.
            val local = prefs.getString(id, null)?.let { runCatching { Json.decodeFromString<Place>(it) }.getOrNull() }
            if (local == null || local.lat != remote.lat || local.lon != remote.lon) local ?: remote
            else {
                prefs.edit { remove(id) }
                remote
            }
        }
    }
}
