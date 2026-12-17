package com.folio.launcher.phone

import android.Manifest
import android.annotation.SuppressLint
import android.content.ContentUris
import android.content.Context
import android.content.pm.PackageManager
import android.os.CancellationSignal
import android.provider.CalendarContract
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.job
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

/**
 * The owner's next events from the phone's calendars, over a window of [hours] (1–72, default 24).
 * Reads visible calendars' instances so recurring events are expanded; titles, times, all-day,
 * location and calendar name only — no attendees or descriptions. Nothing is read outside [call].
 */
internal class CalendarTool(private val app: Context) : PhoneTool {
    override val name: String = "calendar"
    override val title: String = "Calendar"
    override val description: String =
        "Reads the owner's next events from the phone's calendars: title, start and end, all-day, location and calendar name."
    override val inputSchema: JsonObject = buildJsonObject {
        put("type", "object")
        putJsonObject("properties") {
            putJsonObject("hours") {
                put("type", "integer")
                put("minimum", MIN_HOURS)
                put("maximum", MAX_HOURS)
                put("default", DEFAULT_HOURS)
                put("description", "Hours ahead from now to read (1–72, default 24).")
            }
        }
        put("additionalProperties", false)
    }
    override val needs: List<String> = listOf(Manifest.permission.READ_CALENDAR)

    override suspend fun call(args: JsonObject): PhoneToolResult {
        val hours = ((args["hours"] as? JsonPrimitive)?.intOrNull ?: DEFAULT_HOURS)
            .coerceIn(MIN_HOURS, MAX_HOURS)
        if (!hasPermission()) return PhoneToolResult(PERMISSION_MESSAGE, isError = true)
        return try {
            withContext(Dispatchers.IO) { read(hours) }
        } catch (e: SecurityException) {
            PhoneToolResult(PERMISSION_MESSAGE, isError = true)
        }
    }

    @SuppressLint("MissingPermission")
    private suspend fun read(hours: Int): PhoneToolResult {
        val now = System.currentTimeMillis()
        val end = now + hours * 3_600_000L
        val uri = CalendarContract.Instances.CONTENT_URI.buildUpon().apply {
            ContentUris.appendId(this, now)
            ContentUris.appendId(this, end)
        }.build()
        val projection = arrayOf(
            CalendarContract.Instances.TITLE,
            CalendarContract.Instances.BEGIN,
            CalendarContract.Instances.END,
            CalendarContract.Instances.ALL_DAY,
            CalendarContract.Instances.EVENT_LOCATION,
            CalendarContract.Instances.CALENDAR_DISPLAY_NAME,
        )
        val selection = "${CalendarContract.Instances.VISIBLE} = ?"
        val selectionArgs = arrayOf("1")
        val sortOrder = "${CalendarContract.Instances.BEGIN} ASC"

        val signal = CancellationSignal()
        val handle = currentCoroutineContext().job.invokeOnCompletion { cause ->
            if (cause != null) signal.cancel()
        }
        val cursor = try {
            app.contentResolver.query(uri, projection, selection, selectionArgs, sortOrder, signal)
        } finally {
            handle.dispose()
        }
        val events = cursor.use { c ->
            if (c == null) return@use emptyList()
            val idxTitle = c.getColumnIndexOrThrow(CalendarContract.Instances.TITLE)
            val idxBegin = c.getColumnIndexOrThrow(CalendarContract.Instances.BEGIN)
            val idxEnd = c.getColumnIndexOrThrow(CalendarContract.Instances.END)
            val idxAllDay = c.getColumnIndexOrThrow(CalendarContract.Instances.ALL_DAY)
            val idxLocation = c.getColumnIndexOrThrow(CalendarContract.Instances.EVENT_LOCATION)
            val idxCalendar = c.getColumnIndexOrThrow(CalendarContract.Instances.CALENDAR_DISPLAY_NAME)
            val list = ArrayList<JsonObject>()
            while (list.size < MAX_EVENTS && c.moveToNext()) {
                if (c.isNull(idxBegin) || c.isNull(idxEnd)) continue
                val begin = c.getLong(idxBegin)
                val endAt = c.getLong(idxEnd)
                val allDay = !c.isNull(idxAllDay) && c.getInt(idxAllDay) != 0
                val rawTitle = if (c.isNull(idxTitle)) null else c.getString(idxTitle)
                val title = rawTitle?.takeIf { it.isNotBlank() } ?: NO_TITLE
                val location = if (c.isNull(idxLocation)) null else c.getString(idxLocation)?.takeIf { it.isNotBlank() }
                val calendar = if (c.isNull(idxCalendar)) null else c.getString(idxCalendar)?.takeIf { it.isNotBlank() }
                list.add(buildJsonObject {
                    put("title", title)
                    put("start", formatTime(begin, allDay))
                    put("end", formatTime(endAt, allDay))
                    put("all_day", allDay)
                    if (location != null) put("location", location)
                    if (calendar != null) put("calendar", calendar)
                })
            }
            list
        }

        val body = buildJsonObject {
            put("now", iso(now))
            put("hours", hours)
            putJsonArray("events") { events.forEach { add(it) } }
        }
        return PhoneToolResult(body.toString())
    }

    private fun formatTime(millis: Long, allDay: Boolean): String =
        if (allDay) {
            Instant.ofEpochMilli(millis).atZone(ZoneOffset.UTC).toLocalDate().toString()
        } else {
            iso(millis)
        }

    private fun iso(millis: Long): String =
        OffsetDateTime.ofInstant(Instant.ofEpochMilli(millis), ZoneId.systemDefault())
            .truncatedTo(ChronoUnit.SECONDS)
            .format(DateTimeFormatter.ISO_OFFSET_DATE_TIME)

    private fun hasPermission(): Boolean = try {
        app.checkSelfPermission(Manifest.permission.READ_CALENDAR) == PackageManager.PERMISSION_GRANTED
    } catch (e: Exception) {
        false
    }

    private companion object {
        const val PERMISSION_MESSAGE = "Calendar permission is not granted."
        const val NO_TITLE = "(no title)"
        const val MIN_HOURS = 1
        const val MAX_HOURS = 72
        const val DEFAULT_HOURS = 24
        const val MAX_EVENTS = 20
    }
}
