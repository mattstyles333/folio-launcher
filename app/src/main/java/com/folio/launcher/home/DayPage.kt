package com.folio.launcher.home

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.*
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.*
import com.folio.launcher.FolioApp
import com.folio.launcher.health.HealthReader
import com.folio.launcher.routine.RoutinePlanner
import com.folio.launcher.routine.zone
import com.folio.launcher.ui.*
import java.time.*
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlinx.coroutines.*
import kotlinx.serialization.json.*

private val meta = DocketSmallStyle.copy(fontFeatureSettings = "tnum")
private val label = DocketOptionStyle.copy(fontSize = 17.sp, fontFeatureSettings = "tnum")
private val display = ClockTimeStyle.copy(fontFeatureSettings = "tnum")
private val clock = DateTimeFormatter.ofPattern("HH:mm", Locale.UK)
private val heading = DateTimeFormatter.ofPattern("EEEE d MMMM", Locale.UK)

@Composable
internal fun DayPage(visible: Boolean, onHealth: () -> Unit) {
    val app = LocalContext.current.applicationContext as FolioApp
    val config by app.hubConfig.state.collectAsState()
    val zone = config?.zone ?: ZoneId.systemDefault()
    val active = visible && LocalWindowInfo.current.isWindowFocused
    val now by produceState(ZonedDateTime.now(zone), zone, active) {
        while (active) {
            value = ZonedDateTime.now(zone)
            delay(60_000 - System.currentTimeMillis() % 60_000)
        }
    }
    val date = now.withZoneSameInstant(zone).toLocalDate()
    var health by remember(date, zone) { mutableStateOf<HealthReader.Day?>(null) }
    LaunchedEffect(active, date, zone) {
        if (active && health == null) health = withContext(Dispatchers.IO) { app.healthReader.day(date, zone) }
    }
    val store = app.routine.store
    val revision by store.revision.collectAsState()
    val wake = remember(date, revision) { store.wake(date) }
    val ticks = remember(date, revision) { store.ticks(date) }
    val rows = config?.let { RoutinePlanner.today(it, date, wake) }.orEmpty()
    val next = rows.firstOrNull { it.first.id !in ticks }
    val time = clock.withZone(zone)
    val morning = now.hour < 12
    Column(Modifier.fillMaxSize().safeDrawingPadding().verticalScroll(rememberScrollState()).padding(16.dp),
        Arrangement.spacedBy(16.dp)) {
        Text(heading.format(date), style = label, color = PrintInk)
        if (!morning && next != null) Column {
            next.second?.let { Text(time.format(it), style = display, color = PrintInk) }
            Text(next.first.label, style = label, color = PrintInk)
        }
        if (now.hour < 18) Sleep(health, date, morning, active, onHealth)
        Column {
            Text("Wake ${wake?.let(time::format) ?: "—"}", style = meta, color = FrostMute)
            if (rows.isEmpty()) Text("No routine set", style = label, color = PrintInk)
            for ((item, at) in rows) key(date, item.id) {
                val done = item.id in ticks
                val first = item == next?.first
                Row(Modifier.fillMaxWidth().heightIn(min = 48.dp)
                    .toggleable(done, enabled = active, role = Role.Checkbox) { checked ->
                        if (LocalDate.now(zone) == date) app.routine.tick(item.id, checked)
                    }, verticalAlignment = Alignment.CenterVertically) {
                    val whenText = at?.let(time::format) ?: if (item.afterWakeMin != null) "after waking" else "—"
                    Text(whenText, Modifier.weight(1f), style = meta, color = FrostMute)
                    Text(item.label, Modifier.weight(3f).padding(8.dp), style = label,
                        fontWeight = if (first) FontWeight.Bold else FontWeight.Normal,
                        color = when { done -> FrostMute; first -> PassOrange; else -> PrintInk })
                    Box(Modifier.size(24.dp).border(1.dp, FrostMute, CircleShape), Alignment.Center) {
                        if (done) Text("✓", style = label, color = FrostMute)
                    }
                }
            }
        }
        if (now.hour >= 18) Sleep(health, date, false, active, onHealth)
        health?.let { data ->
            val steps = data.steps?.let { String.format(Locale.UK, "%,d", it) } ?: "—"
            val hr = "Resting HR ${data.restingHr ?: "—"}"
            if (LocalDensity.current.fontScale >= 1.3f) {
                Text("$steps steps\n$hr", style = meta, color = FrostMute)
            } else Row(Modifier.fillMaxWidth()) {
                Text("$steps steps", Modifier.weight(1f), style = meta, color = FrostMute)
                Text(hr, Modifier.weight(1f), style = meta, color = FrostMute)
            }
            Streak(data, date, zone, config?.routine?.bedBy)
        }
    }
}

@Composable
private fun Sleep(data: HealthReader.Day?, date: LocalDate, large: Boolean, active: Boolean, onHealth: () -> Unit) {
    if (data == null) return
    val sleep = data.nights[date]
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (sleep == null) {
            Text("No sleep from last night yet", style = meta, color = FrostMute)
            if (!data.sleepGranted) Box(Modifier.clickable(enabled = active, onClick = onHealth).heightIn(min = 48.dp),
                contentAlignment = Alignment.CenterStart) {
                Text("Connect Health", style = meta, color = PrintInk)
            }
            return@Column
        }
        val mins = sleep.getValue("minutes").jsonPrimitive.int
        val start = OffsetDateTime.parse(sleep.getValue("start").jsonPrimitive.content)
        val end = OffsetDateTime.parse(sleep.getValue("end").jsonPrimitive.content)
        Text("${mins / 60}h ${(mins % 60).toString().padStart(2, '0')}", style = if (large) display else label, color = PrintInk)
        Text("In bed ${clock.format(start)} → up ${clock.format(end)} · goal 7h", style = meta, color = FrostMute)
        val stages = listOf("Deep", "REM", "Light", "Awake").mapNotNull { name ->
            sleep["${name.lowercase()}_min"]?.jsonPrimitive?.intOrNull?.let { name to it }
        }
        if (stages.any { it.second > 0 }) {
            Row(Modifier.fillMaxWidth()) {
                stages.forEachIndexed { i, (_, minutes) ->
                    if (minutes > 0) Box(Modifier.weight(minutes.toFloat()).height(4.dp)
                        .background(PrintInk.copy(alpha = 1f - i * .2f)))
                }
            }
            Text(stages.joinToString(" · ") { (name, n) -> "$name ${n}m" }, style = PassAskStyle, color = FrostMute)
        }
    }
}

@Composable
private fun Streak(data: HealthReader.Day, date: LocalDate, zone: ZoneId, bedBy: String?) {
    val bed = runCatching { LocalTime.parse(bedBy ?: "22:00") }.getOrNull()
    val nights = (6L downTo 0L).map { offset ->
        val day = date.minusDays(offset)
        val start = data.nights[day]?.get("start")?.jsonPrimitive?.content ?: return@map null
        if (bed == null) return@map null
        val evening = if (bed.hour < 12) day else day.minusDays(1)
        Instant.parse(start) <= evening.atTime(bed).atZone(zone).plusMinutes(15).toInstant()
    }
    if (nights.any { it == null }) {
        Text("Not enough nights yet", style = meta, color = FrostMute)
        return
    }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        val target = when (bedBy) {
            null -> "10 (default)"
            "22:00" -> "10"
            else -> bedBy
        }
        Text("Bed by $target · ${nights.count { it == true }} of the last 7 nights", style = meta, color = FrostMute)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            for (hit in nights) Box(Modifier.size(8.dp).border(1.dp, FrostMute, CircleShape)
                .then(if (hit == true) Modifier.background(PrintInk, CircleShape) else Modifier))
        }
    }
}
