package com.folio.launcher.routine

import android.Manifest
import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import com.folio.launcher.FolioApp
import com.folio.launcher.MainActivity
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

internal class RoutineAlarms(private val app: FolioApp, private val scope: CoroutineScope) {
    val store = RoutineStore(app)
    private val alarms = app.getSystemService(AlarmManager::class.java)
    private val notices = app.getSystemService(NotificationManager::class.java)
    private val config get() = app.hubConfig.state.value
    private val timer = PendingIntent.getBroadcast(
        app, 1, Intent(app, RoutineReceiver::class.java).setAction("routine.next"), PendingIntent.FLAG_IMMUTABLE,
    )

    fun start() {
        notices.createNotificationChannel(NotificationChannel(CHANNEL, "Routine", NotificationManager.IMPORTANCE_DEFAULT))
        scope.launch { app.hubConfig.state.collect { replan() } }
    }

    fun exact() = alarms.canScheduleExactAlarms()
    fun allowed() = notices.areNotificationsEnabled() &&
        notices.getNotificationChannel(CHANNEL)?.importance != NotificationManager.IMPORTANCE_NONE

    @Synchronized fun enable(value: Boolean) {
        store.enabled = value
        replan()
    }

    @Synchronized fun foreground(visible: Boolean) {
        val now = Instant.now()
        val previous = store.lastSeen
        store.lastSeen = now.toEpochMilli()
        val current = config ?: return
        if (!visible || !store.enabled || current.routine == null) return
        replan()
        val local = now.atZone(current.zone)
        val day = local.toLocalDate()
        if (previous == 0L || previous > now.minusSeconds(4 * 3600L).toEpochMilli() ||
            local.toLocalTime() < LocalTime.of(4, 0) || store.wake(day) != null) return
        scope.launch {
            val end = app.healthReader.sleepEnd(day, local.zone)
            synchronized(this@RoutineAlarms) {
                if (!store.enabled || config?.zone != local.zone || config?.routine == null || store.wake(day) != null)
                    return@synchronized
                val wake = end?.takeIf { it < now } ?: now
                store.recordWake(day, wake)
                replan(newWake = day)
                app.hub.recordWake(wake.toEpochMilli())
            }
        }
    }

    @Synchronized fun tick(id: String, done: Boolean = true, atMs: Long = System.currentTimeMillis()) {
        val zone = config?.zone ?: java.time.ZoneId.of("Europe/London")
        val day = Instant.ofEpochMilli(atMs).atZone(zone).toLocalDate()
        val ticks = store.ticks(day)
        if ((id in ticks) == done) return
        store.recordTicks(day, if (done) ticks + id else ticks - id)
        app.hub.recordCheck(id, day.toString(), done, atMs)
        replan()
    }

    @Synchronized fun receive(intent: Intent) {
        if (intent.action == "routine.next") return replan(deliver = true)
        val day = LocalDate.now(config?.zone ?: return)
        val id = intent.getStringExtra("item") ?: return
        if (store.enabled && intent.getStringExtra("date") == day.toString() && id in store.posted(day) &&
            config?.routine?.items?.any { it.id == id } == true) tick(id)
    }

    // One replaceable alarm, including the midnight rollover. Keep tomorrow's entries too:
    // an inexact midnight broadcast may arrive after the first item of the new day.
    @Synchronized fun replan(deliver: Boolean = false, newWake: LocalDate? = null) {
        val current = config?.takeIf { store.enabled && it.routine != null }
        val now = Instant.now()
        val day = current?.let { now.atZone(it.zone).toLocalDate() }
        val previous = store.pending
        val plan = if (current == null || day == null) emptyList() else {
            store.prune(day)
            listOf(day, day.plusDays(1)).flatMap {
                RoutinePlanner.plan(current, it, store.wake(it), store.ticks(it))
            }
        }
        val active = plan.filter { it.time <= now }.map { it.key }.toSet()
        notices.activeNotifications.filter { it.notification.channelId == CHANNEL && it.tag !in active }
            .forEach { notices.cancel(it.tag, it.id) }
        val next = plan.filter { nudge ->
            val date = nudge.time.atZone(current!!.zone).toLocalDate()
            val id = nudge.item.id
            when {
                id in store.posted(date) -> false
                nudge.time > now -> true
                // Do not replay an evening's backlog after reboot. Allow one idle
                // batching window, also for newly resolved wake offsets (including zero).
                nudge.time < now.minusSeconds(15 * 60L) -> false
                nudge.key !in previous && !(date == newWake && nudge.item.afterWakeMin != null) -> false
                !deliver -> true
                else -> {
                    post(nudge, date, date.plusDays(1).atStartOfDay(current.zone).toInstant())
                    false
                }
            }
        }
        store.pending = next.map { it.key }.toSet()
        if (day == null) alarms.cancel(timer)
        else {
            val midnight = day.plusDays(1).atStartOfDay(current.zone).toInstant()
            schedule(minOf(midnight, next.firstOrNull()?.time ?: midnight).toEpochMilli())
        }
        store.revision.value++
    }

    private fun schedule(at: Long) {
        try {
            if (exact()) return alarms.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, timer)
        } catch (_: SecurityException) {
            // Access changed between checking and scheduling.
        }
        alarms.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, timer)
    }

    private fun post(nudge: Nudge, date: LocalDate, midnight: Instant) {
        if (!allowed() || (Build.VERSION.SDK_INT >= 33 &&
            app.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED)) return
        val done = Intent(app, RoutineReceiver::class.java).setIdentifier(nudge.key)
            .putExtra("date", date.toString()).putExtra("item", nudge.item.id)
        val open = Intent(app, MainActivity::class.java).setAction("open_page:day")
        val notification = Notification.Builder(app, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_popup_reminder)
            .setContentTitle(nudge.item.label)
            .setContentText(RoutinePlanner.body(nudge.item.id, config?.routine ?: return))
            .setContentIntent(PendingIntent.getActivity(app, 2, open, PendingIntent.FLAG_IMMUTABLE))
            .setTimeoutAfter((midnight.toEpochMilli() - System.currentTimeMillis()).coerceAtLeast(1))
            .setAutoCancel(true)
            .addAction(Notification.Action.Builder(null, "Done",
                PendingIntent.getBroadcast(app, 3, done, PendingIntent.FLAG_IMMUTABLE)).build())
            .build()
        try {
            notices.notify(nudge.key, 1, notification)
            store.markPosted(date, nudge.item.id)
        } catch (_: SecurityException) {
            // Notifications were switched off.
        }
    }

    companion object {
        const val CHANNEL = "routine"
        fun onBoot(context: Context) = (context.applicationContext as FolioApp).routine.replan()
    }
}
