package com.folio.launcher.settings

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.net.toUri
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import com.folio.launcher.FolioApp
import com.folio.launcher.routine.Nudge
import com.folio.launcher.routine.RoutinePlanner
import com.folio.launcher.routine.zone
import com.folio.launcher.ui.PrintInk
import java.time.Instant
import java.time.temporal.ChronoUnit

@Composable
internal fun ColumnScope.RoutineSettings(accent: Color, connected: Boolean, back: () -> Unit) {
    val context = LocalContext.current
    val app = context.applicationContext as FolioApp
    val engine = app.routine
    val store = engine.store
    val config by app.hubConfig.state.collectAsState()
    val routine = config?.routine
    store.revision.collectAsState().value
    val allowed = engine.allowed()
    val exact = engine.exact()
    val request = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { engine.replan() }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { engine.replan() }
    fun open(intent: Intent) {
        runCatching { context.startActivity(intent) }.onFailure {
            context.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, "package:${app.packageName}".toUri()))
        }
    }

    Text("Routine", color = PrintInk, fontFamily = FontFamily.Serif, fontWeight = FontWeight.Light, fontSize = 28.sp)
    Spacer(Modifier.height(28.dp))
    Column(Modifier.weight(1f).verticalScroll(rememberScrollState())) {
        val exactTimes: @Composable () -> Unit = {
            SettingsRow("Exact times", if (exact) "Allowed" else "Nudges can be up to ~10 min late — tap to allow exact times") {
                open(Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM, "package:${app.packageName}".toUri()))
            }
        }
        if (!exact) exactTimes()
        val summary = when {
            !connected -> "Routine comes from your hub. Connect it in Settings › Hub."
            routine == null || routine.items.isEmpty() -> "No routine set."
            else -> "Bed by ${routine.bedBy} · wake ${routine.wakeWindow.joinToString("–")}"
        }
        SwitchRow("Routine nudges", summary, store.enabled, accent, true, "routine", engine::enable)
        config?.let { current ->
            val now = Instant.now()
            val day = now.atZone(current.zone).toLocalDate()
            val wake = store.wake(day)
            fun clock(at: Instant) = at.atZone(current.zone).toLocalTime().truncatedTo(ChronoUnit.MINUTES)
            SectionLabel("Today")
            for ((item, time) in RoutinePlanner.today(current, day, wake)) {
                val detail = when {
                    item.id in store.ticks(day) -> "Done ✓"
                    time == null && wake == null && item.afterWakeMin != null -> "Waiting for morning wake"
                    item.id in store.posted(day) -> "Nudge sent"
                    !store.enabled || !allowed || !item.notify -> "No nudge"
                    time != null && Nudge(item, time, day).key in store.pending -> "Will nudge"
                    time == null || time <= now -> "Missed"
                    else -> "Will nudge"
                }
                val timing = if (item.afterWakeMin != null && wake != null && time != null)
                    "Woke ${clock(wake)} → ${clock(time)} · " else ""
                SettingsRow("${item.at ?: "After waking"}  ${item.label}", timing + detail, enabled = false) {}
            }
        }
        SectionLabel("Permissions")
        SettingsRow("Notifications", if (allowed) "Allowed" else "Tap to allow") {
            if (Build.VERSION.SDK_INT >= 33 &&
                app.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED &&
                !store.askedForNotifications) {
                store.askedForNotifications = true
                request.launch(Manifest.permission.POST_NOTIFICATIONS)
            } else open(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, app.packageName))
        }
        if (exact) exactTimes()
    }
    SettingsBack(accent, back)
}
