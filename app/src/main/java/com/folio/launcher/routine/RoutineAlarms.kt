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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

internal class RoutineAlarms(private val app: FolioApp, private val scope: CoroutineScope) {
    val store = RoutineStore(app)
    private val alarms = app.getSystemService(AlarmManager::class.java)
    private val notices = app.getSystemService(NotificationManager::class.java)
    private val config get() = app.hubConfig.state.value
    // A broadcast already dispatched by Android retains its keys even if a cold-start
    // config emission replaces the alarm and trims stale replay entries before onReceive.
    private fun timer(keys: Set<String>) = PendingIntent.getBroadcast(
        app, 1, Intent(app, RoutineReceiver::class.java).setAction("routine.next")
            .putExtra("scheduled", keys.toTypedArray()),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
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
        val morning = RoutinePlanner.morning(current, day) ?: return
        if (now < morning.start || store.wake(day) != null) return
        val rested = previous > 0 && previous <= now.minusSeconds(4 * 3600L).toEpochMilli()
        scope.launch {
            val end = app.healthReader.sleepEnd(day, local.zone)
            val wake = end?.takeIf { it <= now && it in morning }
                ?: now.takeIf { rested && it in morning } ?: return@launch
            synchronized(this@RoutineAlarms) {
                if (!store.enabled || config != current || store.wake(day) != null) return@synchronized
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
        if (intent.action == "routine.next") {
            val scheduled = intent.getStringArrayExtra("scheduled").orEmpty().toSet()
            return replan(delivery = scheduled)
        }
        val day = LocalDate.now(config?.zone ?: return)
        val id = intent.getStringExtra("item") ?: return
        if (store.enabled && intent.getStringExtra("date") == day.toString() && id in store.posted(day) &&
            config?.routine?.items?.any { it.id == id } == true) tick(id)
    }

    // One replaceable alarm, including the midnight rollover. Keep tomorrow's entries too:
    // an inexact midnight broadcast may arrive after the first item of the new day.
    private var chainStarted = false

    @Synchronized fun replan(delivery: Set<String>? = null, newWake: LocalDate? = null) = guardRoutine {
        updatePlan(delivery, newWake)
    }

    private fun updatePlan(delivery: Set<String>?, newWake: LocalDate?) {
        val current = config?.takeIf { store.enabled && it.routine != null }
        val now = Instant.now()
        val day = current?.let { now.atZone(it.zone).toLocalDate() }
        val previous = store.pending + delivery.orEmpty()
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
            val date = nudge.date
            val id = nudge.item.id
            when {
                id in store.posted(date) -> false
                nudge.time > now -> true
                // A live chain can be delayed by Doze. Only trim stale persisted work on recovery.
                delivery == null && !chainStarted && nudge.time < now.minusSeconds(15 * 60L) -> false
                nudge.key !in previous && !(date == newWake && nudge.item.afterWakeMin != null) -> false
                delivery == null -> true
                else -> {
                    post(nudge, date, date.plusDays(1).atStartOfDay(current!!.zone).toInstant())
                    false
                }
            }
        }
        store.pending = next.map { it.key }.toSet()
        val timer = timer(store.pending)
        if (day == null) alarms.cancel(timer)
        else {
            val midnight = day.plusDays(1).atStartOfDay(current.zone).toInstant()
            schedule(minOf(midnight, next.firstOrNull()?.time ?: midnight).toEpochMilli(), timer)
        }
        chainStarted = day != null
        store.revision.value++
    }

    private fun schedule(at: Long, timer: PendingIntent) {
        try {
            if (exact()) return alarms.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, timer)
        } catch (_: SecurityException) {
            // Access changed between checking and scheduling.
        }
        val now = System.currentTimeMillis()
        val chainStart = at - 60 * 60_000L
        val checkAt = if (now < chainStart) chainStart else minOf(at, now + 10 * 60_000L)
        alarms.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, checkAt, timer)
    }

    private fun post(nudge: Nudge, date: LocalDate, midnight: Instant) {
        if (!allowed() || (Build.VERSION.SDK_INT >= 33 &&
            app.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED)) return
        val done = Intent(app, RoutineReceiver::class.java).setIdentifier(nudge.key)
            .putExtra("date", date.toString()).putExtra("item", nudge.item.id)
        val open = Intent(app, MainActivity::class.java).putExtra("open_page", "day")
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
