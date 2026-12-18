package com.folio.launcher.hub

import android.Manifest
import android.app.NotificationManager
import android.content.Context
import android.content.pm.PackageManager
import com.folio.launcher.health.HealthReader
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull
import com.folio.launcher.phone.CalendarTool
import com.folio.launcher.phone.LocationTool
import com.folio.launcher.phone.MediaTool
import com.folio.launcher.phone.NotificationsTool
import com.folio.launcher.phone.PhoneToolResult
import com.folio.launcher.phone.StatusTool
import java.time.LocalDate
import java.time.ZoneId
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

/**
 * The phone snapshot per the hub contract, built from what Opagent already reads: the phone tools'
 * own readers for status, location, calendar, notifications and media. Never a notification's or
 * message's text: notifications carry app, person label, since and count only. Location is read
 * only with permission, and in the background only with ACCESS_BACKGROUND_LOCATION. `health` and
 * `place` come from injectable sources.
 */
internal class HubSnapshot(
    private val app: Context,
    private val healthSource: suspend (Boolean) -> JsonObject?,
    private val placeSource: () -> String? = { null },
) {
    private val statusTool = StatusTool(app)
    private val locationTool = LocationTool(app)
    private val calendarTool = CalendarTool(app)
    private val notificationsTool = NotificationsTool(app)
    private val mediaTool = MediaTool(app)

    suspend fun build(trigger: String, background: Boolean, nowMs: Long): JsonObject {
        val body = LinkedHashMap<String, JsonElement>()
        body["at"] = JsonPrimitive(HubProtocol.iso(nowMs))
        body["trigger"] = JsonPrimitive(trigger)
        val status = statusTool.call(EMPTY_ARGS).jsonObjectOrNull()
        status?.let { status ->
            (status["screen_on"] as? JsonPrimitive)?.booleanOrNull?.let {
                body["screen"] = JsonPrimitive(if (it) "on" else "off")
            }
            val pct = (status["battery_percent"] as? JsonPrimitive)?.intOrNull
            val charging = (status["charging"] as? JsonPrimitive)?.booleanOrNull
            if (pct != null || charging != null) {
                val battery = LinkedHashMap<String, JsonElement>()
                pct?.let { battery["pct"] = JsonPrimitive(it) }
                charging?.let { battery["charging"] = JsonPrimitive(it) }
                body["battery"] = JsonObject(battery)
            }
            (status["ringer"] as? JsonPrimitive)?.takeIf { it.isString }?.content?.let {
                body["ringer"] = JsonPrimitive(it)
            }
        }
        dndNow()?.let { body["dnd"] = JsonPrimitive(it) }
        placeSource()?.let { body["place"] = JsonPrimitive(it) }

        if (locationAllowed(background)) {
            locationTool.call(EMPTY_ARGS).jsonObjectOrNull()?.let { loc ->
                val lat = (loc["latitude"] as? JsonPrimitive)?.doubleOrNull
                val lon = (loc["longitude"] as? JsonPrimitive)?.doubleOrNull
                if (lat != null && lon != null) {
                    val accuracy = (loc["accuracy_m"] as? JsonPrimitive)?.intOrNull
                    val ageS = (loc["age_s"] as? JsonPrimitive)?.longOrNull ?: 0L
                    body["location"] = HubProtocol.location(lat, lon, accuracy, nowMs - ageS * 1000L)
                }
            }
        }

        calendarNow()?.let { body["calendar"] = it }
        notificationsNow()?.let { body["notifications"] = it }
        mediaTool.call(EMPTY_ARGS).jsonObjectOrNull()?.let { media ->
            if (media.containsKey("playing")) body["media"] = media
        }
        healthSource(background)?.let { body["health"] = it }
        return JsonObject(body)
    }

    private fun dndNow(): Boolean? = runCatching {
        val manager = app.getSystemService(NotificationManager::class.java) ?: return null
        manager.currentInterruptionFilter != NotificationManager.INTERRUPTION_FILTER_ALL
    }.getOrNull()

    private suspend fun calendarNow(): JsonArray? {
        if (!granted(Manifest.permission.READ_CALENDAR)) return null
        val tool = calendarTool.call(buildJsonObject { put("hours", 24) }).jsonObjectOrNull() ?: return null
        val events = tool["events"] as? JsonArray ?: return null
        return buildJsonArray {
            var count = 0
            for (element in events) {
                if (count >= MAX_CALENDAR) break
                val event = element as? JsonObject ?: continue
                val title = (event["title"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: continue
                val rawStart = (event["start"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: continue
                val rawEnd = (event["end"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: continue
                val allDay = (event["all_day"] as? JsonPrimitive)?.booleanOrNull ?: false
                val start = timeText(rawStart, allDay) ?: continue
                val end = timeText(rawEnd, allDay) ?: continue
                val location = (event["location"] as? JsonPrimitive)?.takeIf { it.isString }?.content
                add(HubProtocol.calendarEntry(title, start, end, location, allDay))
                count++
            }
        }
    }

    private fun notificationsNow(): JsonArray? {
        val rows = notificationsTool.hubRows() ?: return null
        data class Group(
            val app: String,
            val label: String,
            val who: String?,
            val sinceMs: Long,
            val count: Int,
        )
        val grouped = LinkedHashMap<Pair<String, String?>, Group>()
        for (row in rows) {
            val key = row.pkg to row.who
            val existing = grouped[key]
            grouped[key] = if (existing == null) {
                Group(row.pkg, row.label, row.who, row.postTimeMs, 1)
            } else {
                existing.copy(
                    sinceMs = minOf(existing.sinceMs, row.postTimeMs),
                    count = existing.count + 1,
                )
            }
        }
        val list = grouped.values.sortedWith(
            compareByDescending<Group> { it.sinceMs }.thenByDescending { it.count },
        ).take(MAX_NOTIFICATIONS)
        return buildJsonArray {
            for (g in list) {
                add(HubProtocol.notificationGroup(g.app, g.label, g.who, g.sinceMs, g.count))
            }
        }
    }

    /** The contract's ISO-8601 with offset: all-day dates become local midnight timestamps. */
    private fun timeText(raw: String, allDay: Boolean): String? {
        if (!allDay) return raw
        return runCatching {
            val date = LocalDate.parse(raw)
            HubProtocol.iso(date.atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli())
        }.getOrNull()
    }

    private fun locationAllowed(background: Boolean): Boolean {
        val fine = granted(Manifest.permission.ACCESS_FINE_LOCATION) &&
            granted(Manifest.permission.ACCESS_COARSE_LOCATION)
        if (!fine) return false
        if (!background) return true
        return granted(Manifest.permission.ACCESS_BACKGROUND_LOCATION)
    }

    private fun granted(permission: String): Boolean = try {
        app.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED
    } catch (e: Exception) {
        false
    }

    private fun PhoneToolResult.jsonObjectOrNull(): JsonObject? {
        if (isError) return null
        return runCatching { JSON.parseToJsonElement(text) as? JsonObject }.getOrNull()
    }

    private companion object {
        val EMPTY_ARGS = JsonObject(emptyMap())
        val JSON = Json { ignoreUnknownKeys = true }
        const val MAX_CALENDAR = 10
        const val MAX_NOTIFICATIONS = 20
    }
}

internal suspend fun HealthReader.snapshot(background: Boolean): JsonObject? = try {
    withTimeoutOrNull(HealthReader.TIMEOUT_MS) {
        val status = status()
        if (status.availability != HealthReader.SDK_AVAILABLE) return@withTimeoutOrNull null
        if (background && !status.backgroundSupported) return@withTimeoutOrNull null
        val needed = if (background) HealthReader.PERMISSIONS else HealthReader.PERMISSIONS - HealthReader.BACKGROUND_PERMISSION
        if (status.granted.containsAll(needed)) read(System.currentTimeMillis()) else null
    }
} catch (e: Exception) {
    currentCoroutineContext().ensureActive()
    null
}
