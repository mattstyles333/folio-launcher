package com.folio.launcher.phone

import android.app.Notification
import android.content.Context
import android.os.Bundle
import android.service.notification.StatusBarNotification
import androidx.core.app.NotificationManagerCompat
import com.folio.launcher.data.FolioSessionListener
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

/**
 * What is waiting in the phone's notification shade right now: app, title, text and when it was
 * posted. Read-only and on demand; the listener holds only a bound handle, never a copy. Skips
 * Opagent's own, ongoing and group-summary notifications, secret ones, and hides the text of
 * private ones that offer no public version.
 */
internal class NotificationsTool(private val app: Context) : PhoneTool {
    override val name: String = "notifications"
    override val title: String = "Notifications"
    override val description: String =
        "Reads what is waiting in the phone's notification shade right now: each notification's app, title, text and when it was posted. Only available when the owner has given Opagent notification access."
    override val inputSchema: JsonObject = buildJsonObject {
        put("type", "object")
        putJsonObject("properties") {}
        put("additionalProperties", false)
    }
    override val needs: List<String> = emptyList()

    override suspend fun call(args: JsonObject): PhoneToolResult {
        val access = runCatching {
            app.packageName in NotificationManagerCompat.getEnabledListenerPackages(app)
        }.getOrDefault(false)
        val snapshot = if (access) FolioSessionListener.activeNotificationsSnapshot() else null
        if (snapshot == null) return PhoneToolResult(OFF, isError = true)

        val rows = snapshot.mapNotNull { sbn -> runCatching { row(sbn) }.getOrNull() }
            .sortedByDescending { it.postTime }
            .take(MAX)
        val out = rows.map { r ->
            buildJsonObject {
                put("app", r.app)
                if (r.title != null) put("title", r.title)
                if (r.text != null) put("text", r.text)
                val posted = runCatching {
                    OffsetDateTime.ofInstant(Instant.ofEpochMilli(r.postTime), ZoneId.systemDefault())
                        .truncatedTo(ChronoUnit.SECONDS)
                        .format(DateTimeFormatter.ISO_OFFSET_DATE_TIME)
                }.getOrNull()
                if (posted != null) put("posted", posted)
            }
        }
        val body = buildJsonObject {
            put("count", out.size)
            putJsonArray("notifications") {
                out.forEach { add(it) }
            }
        }
        return PhoneToolResult(body.toString())
    }

    private data class Row(val app: String, val title: String?, val text: String?, val postTime: Long)

    private fun row(sbn: StatusBarNotification): Row? {
        val pkg = sbn.packageName ?: return null
        if (pkg == app.packageName) return null
        val notification = sbn.notification ?: return null
        val flags = notification.flags
        if (flags and Notification.FLAG_ONGOING_EVENT != 0) return null
        if (flags and Notification.FLAG_GROUP_SUMMARY != 0) return null
        if (notification.visibility == Notification.VISIBILITY_SECRET) return null

        var title: String? = null
        var text: String? = null
        if (notification.visibility == Notification.VISIBILITY_PRIVATE) {
            val pub = notification.publicVersion
            val pubExtras = pub?.extras
            val pubTitle = readText(pubExtras, Notification.EXTRA_TITLE)?.takeIf { it.isNotBlank() }
            val pubText = readText(pubExtras, Notification.EXTRA_TEXT)?.takeIf { it.isNotBlank() }
            if (pub == null || (pubTitle == null && pubText == null)) {
                title = HIDDEN
                text = HIDDEN
            } else {
                title = pubTitle?.let(::clip)
                text = pubText?.let(::clip)
            }
        } else {
            val extras = notification.extras
            title = readText(extras, Notification.EXTRA_TITLE)?.takeIf { it.isNotBlank() }?.let(::clip)
            text = readText(extras, Notification.EXTRA_TEXT)?.takeIf { it.isNotBlank() }?.let(::clip)
        }
        if (title == null && text == null) return null

        return Row(appLabel(pkg), title, text, sbn.postTime)
    }

    private fun readText(extras: Bundle?, key: String): String? =
        runCatching { extras?.get(key)?.toString() }.getOrNull()?.takeIf { it.isNotEmpty() }

    private fun appLabel(pkg: String): String = runCatching {
        val pm = app.packageManager
        val info = pm.getApplicationInfo(pkg, 0)
        pm.getApplicationLabel(info).toString().takeIf { it.isNotBlank() }
    }.getOrNull() ?: pkg

    private fun clip(value: String): String =
        if (value.length <= MAX_CHARS) value else value.take(MAX_CHARS - 1) + "…"

    private companion object {
        const val MAX = 20
        const val MAX_CHARS = 200
        const val HIDDEN = "hidden"
        const val OFF = "Notification access is off for Opagent."
    }
}
