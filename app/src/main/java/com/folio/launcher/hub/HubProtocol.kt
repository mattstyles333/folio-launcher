package com.folio.launcher.hub

import java.net.URI
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

/** The hub's lines block in a sync reply: a whole new set and its version. */
internal data class HubLines(val version: String, val items: List<JsonObject>)

/** Core fields and the original 200 response for registered parts. */
internal data class HubResponse(
    val acceptedEvents: Int,
    val lines: HubLines?,
    val raw: JsonObject,
)

/**
 * The hub contract v1 as pure JSON: address check, request shape, reply shape and event shapes.
 * Nothing here touches Android or storage, and no value is ever logged.
 */
internal object HubProtocol {
    private val json = Json { ignoreUnknownKeys = true }

    /** Same rules as the OpenCode address: https, host, optional port, no path, query or user info. */
    fun parseAddress(text: String): String? {
        val raw = text.trim()
        if (raw.isEmpty() || raw.length > 300) return null
        val uri = runCatching { URI(raw) }.getOrNull() ?: return null
        if (!uri.scheme.equals("https", ignoreCase = true)) return null
        val host = uri.host ?: return null
        if (host.isBlank()) return null
        if (uri.userInfo != null || uri.query != null || uri.fragment != null) return null
        val path = uri.path.orEmpty()
        if (path.isNotEmpty() && path != "/") return null
        if (uri.port > 65_535) return null
        return if (uri.port > 0) "https://$host:${uri.port}" else "https://$host"
    }

    fun iso(ms: Long): String =
        OffsetDateTime.ofInstant(Instant.ofEpochMilli(ms), ZoneId.systemDefault())
            .truncatedTo(ChronoUnit.SECONDS)
            .format(DateTimeFormatter.ISO_OFFSET_DATE_TIME)

    fun localDate(ms: Long): String =
        Instant.ofEpochMilli(ms).atZone(ZoneId.systemDefault()).toLocalDate().toString()

    fun lineStateEvent(id: String, atMs: Long, lineId: String, state: String): JsonObject = buildJsonObject {
        put("id", id)
        put("at", iso(atMs))
        put("type", "line_state")
        putJsonObject("data") {
            put("line_id", lineId)
            put("state", state)
        }
    }

    fun wakeEvent(id: String, atMs: Long): JsonObject = buildJsonObject {
        put("id", id)
        put("at", iso(atMs))
        put("type", "wake")
        putJsonObject("data") {}
    }

    fun routineCheckEvent(id: String, atMs: Long, itemId: String, date: String, done: Boolean): JsonObject = buildJsonObject {
        put("id", id)
        put("at", iso(atMs))
        put("type", "routine_check")
        putJsonObject("data") {
            put("item_id", itemId)
            put("date", date)
            put("done", done)
        }
    }

    fun syncRequest(
        deviceId: String,
        appVersion: String,
        model: String?,
        sentAtMs: Long,
        linesVersion: String?,
        fields: Map<String, JsonElement>,
        snapshot: JsonObject?,
        events: List<JsonObject>,
    ): JsonObject = buildJsonObject {
        putJsonObject("device") {
            put("id", deviceId)
            put("app_version", appVersion)
            if (!model.isNullOrBlank()) put("model", model)
        }
        put("sent_at", iso(sentAtMs))
        if (linesVersion.isNullOrEmpty()) put("lines_version", JsonNull) else put("lines_version", linesVersion)
        fields.forEach { (key, value) -> put(key, value) }
        if (snapshot != null) put("snapshot", snapshot) else put("snapshot", JsonNull)
        putJsonArray("events") { events.forEach { add(it) } }
        if ("acks" !in fields) putJsonArray("acks") {}
    }

    fun parseSyncResponse(body: String): HubResponse? {
        val root = runCatching { json.parseToJsonElement(body) as? JsonObject }.getOrNull() ?: return null
        val accepted = (root["accepted_events"] as? JsonPrimitive)?.intOrNull ?: 0
        val linesElement = root["lines"]
        val lines = (linesElement as? JsonObject)?.let { obj ->
            val version = (obj["version"] as? JsonPrimitive)?.takeIf { it.isString }?.content
            val items = (obj["items"] as? JsonArray)?.mapNotNull { it as? JsonObject }
            if (version != null && items != null) HubLines(version, items) else null
        }
        return HubResponse(acceptedEvents = accepted, lines = lines, raw = root)
    }

    /** The `/health` body is the hub's own: `{"ok":true,...}`. Anything else is not the hub. */
    fun isHubHealth(body: String): Boolean {
        val root = runCatching { json.parseToJsonElement(body) as? JsonObject }.getOrNull() ?: return false
        val ok = root["ok"] as? JsonPrimitive ?: return false
        return !ok.isString && ok.content == "true"
    }

    /** A calendar event for the snapshot: title and times only, no attendees or descriptions. */
    fun calendarEntry(title: String, start: String, end: String, location: String?, allDay: Boolean): JsonObject =
        buildJsonObject {
            put("title", title)
            put("start", start)
            put("end", end)
            if (location != null) put("location", location) else put("location", JsonNull)
            put("all_day", allDay)
        }

    fun notificationGroup(app: String, label: String, who: String?, sinceMs: Long, count: Int): JsonObject =
        buildJsonObject {
            put("app", app)
            put("label", label)
            if (who != null) put("who", who) else put("who", JsonNull)
            put("since", iso(sinceMs))
            put("count", count)
        }

    fun location(lat: Double, lon: Double, accuracyM: Int?, atMs: Long): JsonObject = buildJsonObject {
        put("lat", lat)
        put("lon", lon)
        accuracyM?.let { put("accuracy_m", it) }
        put("at", iso(atMs))
    }

    /** The request line count is bounded; an oversized snapshot is dropped rather than the sync. */
    fun requestSizeOk(body: JsonObject): Boolean = body.toString().toByteArray(Charsets.UTF_8).size <= MAX_REQUEST_BYTES

    fun asObject(element: JsonElement?): JsonObject? = element as? JsonObject

    private const val MAX_REQUEST_BYTES = 256 * 1024
}
