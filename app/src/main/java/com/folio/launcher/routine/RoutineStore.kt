package com.folio.launcher.routine

import android.content.Context
import androidx.core.content.edit
import java.time.Instant
import java.time.LocalDate
import kotlinx.coroutines.flow.MutableStateFlow

internal class RoutineStore(context: Context) {
    private val prefs = context.getSharedPreferences("routine", Context.MODE_PRIVATE)
    val revision = MutableStateFlow(0L)
    var askedForNotifications: Boolean
        get() = prefs.getBoolean("asked", false)
        set(value) = prefs.edit { putBoolean("asked", value) }
    var enabled: Boolean
        get() = prefs.getBoolean("enabled", true)
        set(value) = prefs.edit { putBoolean("enabled", value) }
    var lastSeen: Long
        get() = prefs.getLong("seen", 0)
        set(value) = prefs.edit { putLong("seen", value) }
    var pending: Set<String>
        get() = prefs.getStringSet("pending", null).orEmpty()
        set(value) = prefs.edit { putStringSet("pending", value) }

    fun wake(day: LocalDate) = prefs.getLong("$day:wake", 0).takeIf { it > 0 }?.let(Instant::ofEpochMilli)
    fun ticks(day: LocalDate) = prefs.getStringSet("$day:ticks", null).orEmpty()
    fun posted(day: LocalDate) = prefs.getStringSet("$day:posted", null).orEmpty()
    fun recordWake(day: LocalDate, at: Instant) = prefs.edit { putLong("$day:wake", at.toEpochMilli()) }
    fun recordTicks(day: LocalDate, ids: Set<String>) = prefs.edit { putStringSet("$day:ticks", ids) }
    fun markPosted(day: LocalDate, id: String) = prefs.edit { putStringSet("$day:posted", posted(day) + id) }

    fun prune(today: LocalDate) {
        val oldest = today.minusDays(59).toString()
        prefs.edit {
            prefs.all.keys.filter { ':' in it && it.substringBefore(':') < oldest }.forEach { remove(it) }
        }
    }
}
