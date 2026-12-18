package com.folio.launcher.settings

import android.content.Context
import android.text.format.DateFormat as SystemDateFormat
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.health.connect.client.PermissionController
import com.folio.launcher.FolioApp
import com.folio.launcher.health.HealthReader
import com.folio.launcher.health.HealthStatus
import com.folio.launcher.health.HealthSummary
import com.folio.launcher.ui.ChargeGreen
import com.folio.launcher.ui.PrintInk
import com.folio.launcher.ui.PrintMute
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private data class HealthPermissionRow(val label: String, val permission: String)

private val PERMISSION_ROWS = listOf(
    HealthPermissionRow("Steps", HealthReader.PERMISSION_STEPS),
    HealthPermissionRow("Sleep", HealthReader.PERMISSION_SLEEP),
    HealthPermissionRow("Heart rate", HealthReader.PERMISSION_HEART_RATE),
    HealthPermissionRow("Resting heart rate", HealthReader.PERMISSION_RESTING_HEART_RATE),
    HealthPermissionRow("Heart rate variability", HealthReader.PERMISSION_HEART_RATE_VARIABILITY),
    HealthPermissionRow("Exercise", HealthReader.PERMISSION_EXERCISE),
    HealthPermissionRow("Active calories", HealthReader.PERMISSION_ACTIVE_CALORIES),
    HealthPermissionRow("Background reading", HealthReader.BACKGROUND_PERMISSION),
)

/**
 * Settings › Health: Health Connect availability, the Connect button that opens Health Connect's
 * own permission screen, each read type's ✓/✗, background reading, and the last read's numbers.
 * Nothing read here is logged or sent anywhere from this page.
 */
@Composable
internal fun ColumnScope.SettingsHealthPage(
    scroll: ScrollState,
    accent: Color,
    onBackToSettings: () -> Unit,
) {
    val context = LocalContext.current
    val app = context.applicationContext as? FolioApp
    val scope = rememberCoroutineScope()
    var status by remember { mutableStateOf<HealthStatus?>(null) }
    var summary by remember { mutableStateOf<HealthSummary?>(null) }
    var reading by remember { mutableStateOf(false) }
    var note by remember { mutableStateOf("") }

    suspend fun refresh() {
        val reader = app?.healthReader ?: return
        val next = withContext(Dispatchers.IO) { reader.status() }
        status = next
        summary = next.lastSummary
    }

    val permissionLauncher = rememberLauncherForActivityResult(
        contract = PermissionController.createRequestPermissionResultContract(),
    ) { granted ->
        note = if (granted.isEmpty()) "Nothing granted." else "Permissions updated."
        scope.launch { refresh() }
    }

    LaunchedEffect(Unit) {
        refresh()
    }

    Text(
        "Health",
        color = PrintInk,
        fontFamily = FontFamily.Serif,
        fontWeight = FontWeight.Light,
        fontSize = 28.sp,
    )
    Spacer(Modifier.height(28.dp))
    Column(
        Modifier
            .weight(1f)
            .verticalScroll(scroll),
    ) {
        Text(
            "Reads sleep, steps, heart and workouts from Health Connect on this phone — where the " +
                "Google Health app writes. Health numbers, times and an exercise session's own " +
                "title and type go only to your own hub and the agents you allow; nothing is " +
                "logged or sent to telemetry.",
            color = PrintInk.copy(alpha = 0.4f),
            fontSize = 12.sp,
        )
        Spacer(Modifier.height(8.dp))
        val availability = status?.availability
        val available = availability == HealthReader.SDK_AVAILABLE
        val statusLine = when {
            status == null -> "Checking Health Connect…"
            available -> "Health Connect is available"
            availability == HealthReader.SDK_UPDATE_REQUIRED -> "Health Connect needs an update"
            else -> "Health Connect is not available on this phone"
        }
        if (status != null && !available) {
            Text(
                statusLine,
                color = PrintInk.copy(alpha = 0.4f),
                fontSize = 12.sp,
                modifier = Modifier.padding(bottom = 8.dp),
            )
        }
        SettingsRow(
            "Connect",
            if (status == null) {
                statusLine
            } else if (available) {
                "Choose what Opagent can read in Health Connect"
            } else {
                statusLine
            },
            enabled = available,
        ) {
            if (status == null) return@SettingsRow
            val request = if (status?.backgroundSupported == true) {
                HealthReader.PERMISSIONS.toSet()
            } else {
                HealthReader.PERMISSIONS.toSet() - HealthReader.BACKGROUND_PERMISSION
            }
            permissionLauncher.launch(request)
        }
        val currentStatus = status
        val granted = currentStatus?.granted.orEmpty()
        SectionLabel("PERMISSIONS")
        for (row in PERMISSION_ROWS) {
            val isBackground = row.permission == HealthReader.BACKGROUND_PERMISSION
            val isGranted = row.permission in granted
            val detail = when {
                isBackground && currentStatus != null && !currentStatus.backgroundSupported ->
                    "Not available on this phone"
                else -> null
            }
            HealthCheckRow(row.label, isGranted, detail)
        }
        if (note.isNotEmpty()) {
            Text(
                note,
                color = PrintInk.copy(alpha = 0.4f),
                fontSize = 12.sp,
                modifier = Modifier.padding(top = 4.dp),
            )
        }
        SectionLabel("LAST READ")
        val readingLine = if (reading) "Reading…" else "Read now"
        SettingsRow(
            readingLine,
            lastReadLine(context, summary),
            enabled = available && !reading,
        ) {
            if (reading) return@SettingsRow
            val reader = app?.healthReader ?: return@SettingsRow
            reading = true
            note = ""
            scope.launch {
                try {
                    withContext(Dispatchers.IO) { reader.read(System.currentTimeMillis()) }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    note = "Could not read Health Connect."
                } finally {
                    reading = false
                }
                refresh()
            }
        }
    }
    Spacer(Modifier.height(12.dp))
    SettingsBack(accent, onBackToSettings)
}

@Composable
private fun HealthCheckRow(label: String, granted: Boolean, detail: String?) {
    Row(
        Modifier
            .fillMaxWidth()
            .padding(vertical = 12.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(label, color = PrintInk, fontSize = 16.sp)
            if (detail != null) {
                Text(detail, color = PrintInk.copy(alpha = 0.4f), fontSize = 12.sp)
            }
        }
        Text(
            if (granted) "✓" else "✗",
            color = if (granted) ChargeGreen else PrintMute,
            fontSize = 16.sp,
        )
    }
}

/** "Last read 14:02 · 5321 steps · 310 kcal · …", numbers only, or "Never read". */
private fun lastReadLine(context: Context, summary: HealthSummary?): String {
    if (summary == null) return "Never read"
    val zone = ZoneId.systemDefault()
    val locale = Locale.getDefault()
    val at = Instant.ofEpochMilli(summary.readAtMs).atZone(zone)
    val today = LocalDate.now(zone)
    val timePattern = if (SystemDateFormat.is24HourFormat(context)) "HH:mm" else "h:mm a"
    val time = at.format(DateTimeFormatter.ofPattern(timePattern, locale))
    val whenText = when (at.toLocalDate()) {
        today -> time
        today.minusDays(1) -> "yesterday $time"
        else -> {
            val date = runCatching {
                val pattern = SystemDateFormat.getBestDateTimePattern(locale, "dMMM")
                at.format(DateTimeFormatter.ofPattern(pattern, locale))
            }.getOrNull()
            if (date != null) "$date $time" else time
        }
    }
    val numbers = ArrayList<String>()
    summary.steps?.let { numbers += "$it steps" }
    summary.activeKcal?.let { numbers += "$it kcal" }
    summary.restingHr?.let { numbers += "resting $it bpm" }
    summary.hrvMs?.let { numbers += "HRV $it ms" }
    summary.sleepMinutes?.let { numbers += "sleep $it min" }
    summary.exerciseCount?.let { count ->
        numbers += "$count ${if (count == 1) "workout" else "workouts"}"
    }
    val data = if (numbers.isEmpty()) "no data" else numbers.joinToString(" · ")
    return "Last read $whenText · $data"
}
