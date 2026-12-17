package com.folio.launcher.settings

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import android.text.format.DateFormat as SystemDateFormat
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.folio.launcher.data.AgentChange
import com.folio.launcher.data.HomeRefreshState
import com.folio.launcher.data.HomeUiState
import com.folio.launcher.ui.PrintInk
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * Settings › OpenCode › Phone tools: the master switch, an "Allow all" row for every missing
 * permission of the tools left on, one row per tool from the state (no tool named here), quiet
 * rows for the two special accesses while missing, and how many projects are attached now.
 */
@Composable
internal fun ColumnScope.SettingsPhoneToolsPage(
    state: HomeUiState,
    scroll: ScrollState,
    permissionsDeniedForGood: Set<String>,
    onSetPhoneTools: (Boolean) -> Unit,
    onSetPhoneTool: (String, Boolean) -> Unit,
    onSetHomeRefresh: (Boolean) -> Unit,
    onRequestPermissions: (List<String>) -> Unit,
    onOpenUsageAccess: () -> Unit,
    onOpenNotificationAccess: () -> Unit,
    onUndoAgentChange: (String) -> Unit = {},
    onBackToSettings: () -> Unit,
) {
    val context = LocalContext.current
    val phone = state.phoneTools
    Text(
        "Phone tools",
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
            "Lets your agents ask this phone things while this screen is showing. " +
                "Nothing is sent unless an agent asks, and only for what you leave on.",
            color = PrintInk.copy(alpha = 0.4f),
            fontSize = 12.sp,
        )
        Spacer(Modifier.height(8.dp))
        SwitchRow(
            "Phone tools",
            "Only while Opagent is on screen and connected",
            phone.on,
            state.accent,
            enabled = true,
            tag = "phoneTools",
            onChange = onSetPhoneTools,
            onClick = { onSetPhoneTools(!phone.on) },
        )
        val homeShowOn = phone.tools.firstOrNull { it.name == "home_show" }?.on ?: true
        val refresh = state.homeRefresh
        SwitchRow(
            title = "Agent dresses the home",
            subtitle = homeRefreshDetail(context, refresh, homeShowOn),
            checked = refresh.on,
            accent = state.accent,
            enabled = phone.on,
            tag = "homeRefresh",
            onChange = onSetHomeRefresh,
            onClick = { onSetHomeRefresh(!refresh.on) },
        )
        val onMissingPermission = phone.tools.filter { it.on && it.needs.isNotEmpty() && !it.granted }
        if (phone.on && onMissingPermission.isNotEmpty()) {
            val missing = onMissingPermission.flatMap { it.needs }.distinct()
            val count = onMissingPermission.size
            SettingsRow(
                "Allow all",
                "$count ${if (count == 1) "tool needs" else "tools need"} permission",
            ) { onRequestPermissions(missing) }
        }
        for (tool in phone.tools) {
            val needsPermission = tool.needs.isNotEmpty() && !tool.granted
            val deniedForGood = tool.needs.any { it in permissionsDeniedForGood }
            val detail = if (needsPermission) {
                "Needs permission: tap to allow"
            } else {
                val lastRead = remember(tool.lastReadAtMs, context) { lastReadLabel(context, tool.lastReadAtMs) }
                lastRead
            }
            val openAppInfo: () -> Unit = {
                runCatching {
                    context.startActivity(
                        Intent(
                            Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                            Uri.fromParts("package", context.packageName, null),
                        ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                    )
                }
            }
            val askPermission: () -> Unit = {
                if (deniedForGood) openAppInfo() else onRequestPermissions(tool.needs)
            }
            SwitchRow(
                title = tool.title,
                subtitle = tool.description,
                checked = tool.on && !needsPermission,
                accent = state.accent,
                enabled = phone.on,
                tag = "phoneTool_${tool.name}",
                onChange = { on ->
                    when {
                        !on -> onSetPhoneTool(tool.name, false)
                        !needsPermission -> onSetPhoneTool(tool.name, true)
                        deniedForGood -> {
                            // No dialogs left to answer: open App info and leave the tool off.
                            if (tool.on) onSetPhoneTool(tool.name, false)
                            openAppInfo()
                        }
                        else -> {
                            onSetPhoneTool(tool.name, true)
                            onRequestPermissions(tool.needs)
                        }
                    }
                },
                detail = detail,
                onClick = {
                    if (needsPermission) {
                        if (deniedForGood && tool.on) onSetPhoneTool(tool.name, false)
                        askPermission()
                    } else {
                        onSetPhoneTool(tool.name, !tool.on)
                    }
                },
            )
        }
        val changes = state.agentChanges
        if (changes.isNotEmpty()) {
            SectionLabel("Changed by an agent")
            var showAll by remember { mutableStateOf(false) }
            val visible = if (showAll) changes else changes.take(5)
            for (change in visible) {
                AgentChangeRow(change, context, state.accent, onUndoAgentChange)
            }
            if (changes.size > 5) {
                if (showAll) {
                    SettingsRow("Show less", "Newest first") { showAll = false }
                } else {
                    SettingsRow("Show all", "${changes.size - 5} more") { showAll = true }
                }
            }
        }
        if (!state.hasUsageAccess) {
            SettingsRow("Usage access", "Lets apps report screen time") { onOpenUsageAccess() }
        }
        if (!state.hasNowPlayingAccess) {
            SettingsRow("Notification access", "Lets notifications and media work") { onOpenNotificationAccess() }
        }
    }
    Spacer(Modifier.height(12.dp))
    val attached = phone.connectedLinks
    Text(
        if (attached > 0) {
            "Attached to $attached ${if (attached == 1) "project" else "projects"} now"
        } else {
            "Not attached: tools are reachable only while Opagent is on screen and connected."
        },
        color = PrintInk.copy(alpha = 0.4f),
        fontSize = 12.sp,
    )
    Spacer(Modifier.height(8.dp))
    SettingsBack(state.accent, onBackToSettings)
}

/** Settings' one-line home refresh state: off, missing tool/folder, or today's count and time. */
private fun homeRefreshDetail(context: Context, refresh: HomeRefreshState, homeShowOn: Boolean): String {
    if (!refresh.on) return "Off"
    if (!homeShowOn) return "Needs the Home lines tool on"
    if (refresh.folderPresent == false) return "On · no opagent-home folder on this OpenCode"
    if (refresh.sentToday <= 0) return "On · none yet today"
    val lastMs = refresh.lastSentAtMs
    if (lastMs == null) return "On · ${refresh.sentToday} refreshes today"
    val zone = ZoneId.systemDefault()
    val locale = Locale.getDefault()
    val timePattern = if (SystemDateFormat.is24HourFormat(context)) "HH:mm" else "h:mm a"
    val time = Instant.ofEpochMilli(lastMs).atZone(zone)
        .format(DateTimeFormatter.ofPattern(timePattern, locale))
    return "On · ${refresh.sentToday} refreshes today · last $time"
}

/** One logged agent change: its line, quiet time line and an Undo action (48 dp) unless undone. */
@Composable
private fun AgentChangeRow(
    change: AgentChange,
    context: Context,
    accent: Color,
    onUndo: (String) -> Unit,
) {
    Row(
        Modifier
            .fillMaxWidth()
            .padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(
                change.line,
                color = PrintInk.copy(alpha = if (change.undone) 0.4f else 1f),
                fontSize = 16.sp,
            )
            Spacer(Modifier.height(4.dp))
            val time = remember(change.atMs, context) { changeTimeLabel(context, change.atMs) }
            Text(
                if (change.undone) "$time · undone" else time,
                color = PrintInk.copy(alpha = 0.4f),
                fontSize = 12.sp,
            )
        }
        if (!change.undone) {
            Spacer(Modifier.width(12.dp))
            Box(
                Modifier
                    .heightIn(min = 48.dp)
                    .widthIn(min = 48.dp)
                    .clickable(role = Role.Button) { onUndo(change.id) },
                contentAlignment = Alignment.Center,
            ) {
                Text("Undo", color = accent, fontSize = 14.sp)
            }
        }
    }
}

/** "14:02" today, "yesterday 18:40", or "12 Dec 18:40", in the phone's locale. */
private fun changeTimeLabel(context: Context, atMs: Long): String {
    val zone = ZoneId.systemDefault()
    val locale = Locale.getDefault()
    val at = Instant.ofEpochMilli(atMs).atZone(zone)
    val today = LocalDate.now(zone)
    val timePattern = if (SystemDateFormat.is24HourFormat(context)) "HH:mm" else "h:mm a"
    val time = at.format(DateTimeFormatter.ofPattern(timePattern, locale))
    return when (at.toLocalDate()) {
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
}

/** "Last read 14:02", "Last read yesterday 18:40", or "Never read", in the phone's locale. */
private fun lastReadLabel(context: Context, atMs: Long?): String {
    if (atMs == null) return "Never read"
    val zone = ZoneId.systemDefault()
    val locale = Locale.getDefault()
    val at = Instant.ofEpochMilli(atMs).atZone(zone)
    val today = LocalDate.now(zone)
    val timePattern = if (SystemDateFormat.is24HourFormat(context)) "HH:mm" else "h:mm a"
    val time = at.format(DateTimeFormatter.ofPattern(timePattern, locale))
    return when (at.toLocalDate()) {
        today -> "Last read $time"
        today.minusDays(1) -> "Last read yesterday $time"
        else -> {
            val date = runCatching {
                val pattern = SystemDateFormat.getBestDateTimePattern(locale, "dMMM")
                at.format(DateTimeFormatter.ofPattern(pattern, locale))
            }.getOrNull()
            if (date != null) "Last read $date $time" else "Last read $time"
        }
    }
}
