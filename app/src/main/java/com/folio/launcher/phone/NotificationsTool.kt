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
 * Opagent's own, ongoing and group-summary notifications and secret ones, and uses a private
 * notification's public version when an app supplied one.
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

    /** One notification for the hub snapshot: app and person only, never the message text. */
    internal data class HubRow(
        val pkg: String,
        val label: String,
        val who: String?,
        val postTimeMs: Long,
    )

    /**
     * What is waiting in the shade for the hub snapshot, grouped later by app and person: the
     * conversation title (a person's name) when the notification carries one, never its title
     * (which can be a subject or preview) and never its text. Null when access is off.
     */
    internal fun hubRows(): List<HubRow>? {
        val access = runCatching {
            app.packageName in NotificationManagerCompat.getEnabledListenerPackages(app)
        }.getOrDefault(false)
        if (!access) return null
        val snapshot = FolioSessionListener.activeNotificationsSnapshot() ?: return null
        return snapshot.mapNotNull { sbn -> runCatching { hubRow(sbn) }.getOrNull() }
            .sortedByDescending { it.postTimeMs }
            .take(MAX)
    }

    private fun hubRow(sbn: StatusBarNotification): HubRow? {
        val pkg = sbn.packageName ?: return null
        if (pkg == app.packageName) return null
        val notification = sbn.notification ?: return null
        val flags = notification.flags
        if (flags and Notification.FLAG_ONGOING_EVENT != 0) return null
        if (flags and Notification.FLAG_GROUP_SUMMARY != 0) return null
        if (notification.visibility == Notification.VISIBILITY_SECRET) return null
        val public = notification.visibility == Notification.VISIBILITY_PRIVATE && notification.publicVersion != null
        val extras = if (public) notification.publicVersion?.extras else notification.extras
        // Only the conversation title (a person's name): a notification's title can be a subject
        // or a message preview, and its text is the message; neither leaves the phone.
        val who = readText(extras, Notification.EXTRA_CONVERSATION_TITLE)
            ?.takeIf { it.isNotBlank() }
            ?.let(::clip)
        return HubRow(pkg = pkg, label = appLabel(pkg), who = who, postTimeMs = sbn.postTime)
    }

    private fun row(sbn: StatusBarNotification): Row? {
        val pkg = sbn.packageName ?: return null
        if (pkg == app.packageName) return null
        val notification = sbn.notification ?: return null
        val flags = notification.flags
        if (flags and Notification.FLAG_ONGOING_EVENT != 0) return null
        if (flags and Notification.FLAG_GROUP_SUMMARY != 0) return null
        if (notification.visibility == Notification.VISIBILITY_SECRET) return null

        // AOSP defaults visibility to VISIBILITY_PRIVATE (0) and most apps never change it, so a
        // missing publicVersion is the ordinary case, not a deliberate hide. When an app supplies a
        // public version, read only that; otherwise read the notification's own extras.
        val public = notification.visibility == Notification.VISIBILITY_PRIVATE && notification.publicVersion != null
        val extras = if (public) notification.publicVersion?.extras else notification.extras
        val title = readText(extras, Notification.EXTRA_TITLE)?.takeIf { it.isNotBlank() }?.let(::clip)
        val text = readText(extras, Notification.EXTRA_TEXT)?.takeIf { it.isNotBlank() }?.let(::clip)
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
        const val OFF = "Notification access is off for Opagent."
    }
}
