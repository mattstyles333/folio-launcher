package com.folio.launcher.settings

import android.content.ClipboardManager
import android.content.Intent
import android.provider.Settings
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.path
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.folio.launcher.data.BrainStatus
import com.folio.launcher.data.HomeStyle
import com.folio.launcher.data.HomeUiState
import com.folio.launcher.data.LaunchableApp
import com.folio.launcher.data.MotionSpeed
import com.folio.launcher.data.OpenCodeConnectResult
import com.folio.launcher.data.OpenCodeLink
import com.folio.launcher.data.OpenCodeSaved
import com.folio.launcher.data.PrintController
import com.folio.launcher.data.Ranking
import com.folio.launcher.hub.HubConnectResult
import com.folio.launcher.hub.HubSaved
import com.folio.launcher.hub.HubStatus
import com.folio.launcher.hub.HubText
import com.folio.launcher.home.saturation
import com.folio.launcher.search.AppPicker
import com.folio.launcher.ui.FrostScrim
import com.folio.launcher.ui.FrostedGround
import com.folio.launcher.ui.PassCapsStyle
import com.folio.launcher.ui.PrintInk
import com.folio.launcher.ui.PrintMute
import com.folio.launcher.ui.VoidBlack
import com.folio.launcher.ui.rememberFrostedPrint
import com.folio.launcher.update.UpdatePanel
import com.folio.launcher.update.UpdateStep

/** The pages of Settings: the main list, and the sub-pages it opens. */
private enum class SettingsPage { Main, Advanced, PhoneTools, Health, Hub, Routine, Places }

@Composable
fun SettingsScreen(
    startHealth: Boolean,
    state: HomeUiState,
    onBack: () -> Unit,
    onPickPhoto: () -> Unit,
    /** Your photos: the system picker, several at once. */
    onPickPhotos: () -> Unit = {},
    onNextBing: () -> Unit,
    onPreviousPrint: () -> Unit,
    onShowClock: (Boolean) -> Unit,
    onDiagnostics: (Boolean) -> Unit = {},
    onResetPins: () -> Unit,
    onClearReplyChips: () -> Unit = {},
    onSetDefault: () -> Unit,
    onUnhideApp: (LaunchableApp) -> Unit,
    onCycleAi: () -> Unit,
    /** Settings › Home: the other style (brief sh-3); the row itself decides whether there is one. */
    onHomeStyle: (HomeStyle) -> Unit = {},
    /** Settings › Home: cycles pass motion speed (Calm / Normal / Lively). */
    onCycleMotionSpeed: () -> Unit = {},
    onSetOpenRouterKey: (String) -> Boolean,
    onClearOpenRouterKey: () -> Unit,
    /** Out of credit, tapped with no new key on the clipboard (topped up since): try the saved key again. */
    onRetryOpenRouterKey: () -> Unit = {},
    /** Settings' OpenCode form: what it opens with — the saved address, and whether a password is saved. */
    onOpenCodeSaved: suspend () -> OpenCodeSaved,
    /** Settings' OpenCode form: one check before anything is saved; its result is what the form shows. */
    onConnectOpenCode: suspend (address: String, password: String) -> OpenCodeConnectResult,
    /** Settings' OpenCode form, Disconnect: both go, and so does the poll. */
    onClearOpenCode: () -> Unit = {},
    /** Settings › OpenCode › Phone tools: the master switch and one tool's switch. */
    onSetPhoneTools: (Boolean) -> Unit = {},
    onSetPhoneTool: (String, Boolean) -> Unit = { _, _ -> },
    /** Settings › OpenCode › Phone tools: the agent-dressed home switch. */
    onSetHomeRefresh: (Boolean) -> Unit = {},
    /** Asks Android for exactly the permissions a phone tool needs. */
    onRequestPhonePermissions: (List<String>) -> Unit = {},
    /** Phone permissions Android will no longer ask for: the row opens App info instead. */
    phonePermissionsDeniedForGood: Set<String> = emptySet(),
    /** Phone tools: the system page for usage access / notification access while either is missing. */
    onOpenUsageAccess: () -> Unit = {},
    onOpenNotificationAccess: () -> Unit = {},
    /** Settings › Phone tools: undo one agent-made change. */
    onUndoAgentChange: (String) -> Unit = {},
    /** Settings › Updates: the switch, the status line and the three buttons (the updater's panel). */
    updatePanel: UpdatePanel = UpdatePanel(),
    onUpdateAutomatic: (Boolean) -> Unit = {},
    onUpdateCheck: () -> Unit = {},
    onUpdateDownload: () -> Unit = {},
    onUpdateInstall: () -> Unit = {},
    onUpdatePermission: () -> Unit = {},
    /** Settings › Hub: the link's last outcome (never the address or token). */
    hubStatus: HubStatus = HubStatus(),
    onHubLoad: suspend () -> HubSaved = { HubSaved("", false) },
    onHubConnect: suspend (address: String, token: String) -> HubConnectResult = { _, _ -> HubConnectResult.Cancelled },
    onHubSyncNow: () -> Unit = {},
    onHubDisconnect: () -> Unit = {},
) {
    val context = LocalContext.current
    var hiddenOpen by remember { mutableStateOf(false) }
    var keyMissing by remember { mutableStateOf(false) }
    // A pasted key leaves the clipboard once it's saved, not before: one OpenRouter refuses, or a
    // check cut short, stays there to paste again (OpenRouter shows a key only once).
    var pendingKey by remember { mutableStateOf<String?>(null) }
    // The OpenCode form (brief folio-13): an address and a password, checked before they're saved.
    var openCodeForm by remember { mutableStateOf(false) }
    // Advanced is a page of Settings, not an overlay: one value, and Back returns here.
    var page by rememberSaveable { mutableStateOf(if (startHealth) SettingsPage.Health else SettingsPage.Main) }
    // Hoisted so leaving a page and coming back lands where the owner was.
    val mainScroll = rememberSaveable(saver = ScrollState.Saver) { ScrollState(0) }
    val advancedScroll = rememberSaveable(saver = ScrollState.Saver) { ScrollState(0) }
    val phoneScroll = rememberSaveable(saver = ScrollState.Saver) { ScrollState(0) }
    val healthScroll = rememberSaveable(saver = ScrollState.Saver) { ScrollState(0) }
    LaunchedEffect(state.brain) {
        val key = pendingKey ?: return@LaunchedEffect
        when (state.brain) {
            BrainStatus.Checking -> Unit
            BrainStatus.Ready, BrainStatus.Unverified -> {
                val clipboard = context.getSystemService(ClipboardManager::class.java)
                val clip = clipboard?.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.text?.toString()?.trim()
                // Only while the clip is still that key: anything copied since stays.
                if (clip == key) clipboard.clearPrimaryClip()
                pendingKey = null
            }
            else -> pendingKey = null
        }
    }
    val hiddenApps = remember(state.apps, state.hiddenPackages) {
        state.apps.filter { it.packageName in state.hiddenPackages }
            .distinctBy { it.packageName }
            .sortedWith(compareBy(Ranking.labelOrder()) { it.label })
    }
    val overlayOpen = hiddenOpen || openCodeForm
    // On a sub-page, system Back returns to the main Settings page; on the main page it leaves
    // Settings as before. While an overlay is open its own Back handler has it.
    BackHandler(enabled = page == SettingsPage.Main && !overlayOpen, onBack = onBack)
    BackHandler(enabled = page != SettingsPage.Main) { page = SettingsPage.Main }

    // The Jev key row's tap and hold (moved with the row to Advanced; the state stays here).
    val jevOnClick: () -> Unit = {
        val clipboard = context.getSystemService(ClipboardManager::class.java)
        // The clip's own text only: coerceToText reads a URI clip's whole stream on the main thread.
        val text = clipboard?.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.text?.toString().orEmpty()
        val pasted = onSetOpenRouterKey(text)
        // Out of credit and no new key: the saved one, after a top-up.
        val retried = !pasted && state.brain == BrainStatus.NoCredit
        if (retried) onRetryOpenRouterKey()
        // A second tap while a key is being checked isn't a missing key.
        keyMissing = !pasted && !retried && state.brain != BrainStatus.Checking
        // Cleared from the clipboard once the check has saved it (above): the key lives only in Prefs then.
        if (pasted) pendingKey = text.trim()
    }
    val jevOnLongClick: (() -> Unit)? = if (state.brain == BrainStatus.Off) {
        null
    } else {
        {
            keyMissing = false
            onClearOpenRouterKey()
        }
    }

    // Settings stands on the home's frosted print (brief fp-1), darker, for its small grey words.
    val frost by rememberFrostedPrint(state.wallpaper)
    Box(Modifier.fillMaxSize()) {
    FrostedGround(frost = frost, saturation = state.mode.saturation(), scrim = FrostScrim.Page)
    Column(
        Modifier
            .fillMaxSize()
            // Under the Hidden apps picker or the OpenCode form the rows are out of reach for
            // TalkBack and Switch Access too (brief folio-13c).
            .then(if (overlayOpen) Modifier.clearAndSetSemantics { } else Modifier)
            .statusBarsPadding()
            .navigationBarsPadding()
            .padding(horizontal = 24.dp, vertical = 28.dp),
    ) {
        when (page) {
            SettingsPage.Main -> {
                Text(
                    "Settings",
                    color = PrintInk,
                    fontFamily = FontFamily.Serif,
                    fontWeight = FontWeight.Light,
                    fontSize = 28.sp,
                )
                Spacer(Modifier.height(28.dp))
                Column(
                    Modifier
                        .weight(1f)
                        .verticalScroll(mainScroll),
                ) {
                    SectionLabel("HOME")
                    // The one way between the pass and the print (brief sh-3). Without OpenCode there
                    // is no pass to show, so the row is drawn dimmed and says what would turn it on.
                    SettingsRow(
                        "Home",
                        when {
                            state.openCodeLink == OpenCodeLink.NotSet -> "Print · connect OpenCode for Sessions"
                            state.homeStyle == HomeStyle.Sessions ->
                                "Sessions · The pass is one swipe to the right."
                            else -> "Print · The photograph only."
                        },
                        enabled = state.openCodeLink != OpenCodeLink.NotSet,
                    ) {
                        if (state.openCodeLink != OpenCodeLink.NotSet) {
                            onHomeStyle(if (state.homeStyle == HomeStyle.Sessions) HomeStyle.Print else HomeStyle.Sessions)
                        }
                    }
                    // Hidden, the clock's invisible slot is the way into Settings: say so where it's switched off.
                    SwitchRow(
                        "Show clock",
                        if (state.showClock) "Time and date" else "Long-press where the clock was for Settings",
                        state.showClock,
                        state.accent,
                        enabled = true,
                        tag = "showClock",
                        onChange = onShowClock,
                    )
                    SettingsRow(
                        "Motion",
                        when (state.motionSpeed) {
                            MotionSpeed.Calm -> "Calm · slower, softer pass motion"
                            MotionSpeed.Normal -> "Normal · tap to cycle Calm / Lively"
                            MotionSpeed.Lively -> "Lively · brisk pass motion"
                        },
                    ) { onCycleMotionSpeed() }
                    SettingsRow(
                        "Hidden apps",
                        if (hiddenApps.isEmpty()) {
                            "Swipe an app right on the home screen to hide it"
                        } else {
                            "${hiddenApps.size} hidden. Tap one to unhide."
                        },
                    ) { hiddenOpen = true }
                    SettingsRow(
                        "Ask",
                        if (state.aiLabel.isEmpty()) {
                            "Install Grok, ChatGPT, Gemini, Claude or OpenCode"
                        } else {
                            when (state.homeStyle) {
                                HomeStyle.Sessions -> "${state.aiLabel} · triple-tap, or hold Search"
                                HomeStyle.Print -> "${state.aiLabel} · swipe left, or triple-tap"
                            }
                        },
                    ) { onCycleAi() }

                    // The photo's rows (brief ip-1): both styles now show the print whenever nothing is
                    // live, so they belong in Sessions style too.
                    SectionLabel("PRINT")
                    // The picker comes back here, not to the clock, so a photo that can't be read says so here.
                    SettingsRow(
                        "Choose photo",
                        state.wallpaperCaption.takeIf { it == PrintController.PHOTO_FAILED } ?: "Replace the print",
                    ) { onPickPhoto() }
                    // The picker comes back here too: how many made it in, and how many couldn't be read.
                    SettingsRow(
                        "Your photos",
                        when {
                            state.rollNote.isNotEmpty() -> state.rollNote
                            state.rollSize > 0 -> "${state.rollSize} photos, one a day. Double-tap for the next."
                            else -> "Up to ${PrintController.ROLL_MAX}, one a day"
                        },
                    ) { onPickPhotos() }
                    SettingsRow(
                        "Bing print",
                        when {
                            state.wallpaperCaption == PrintController.NO_NETWORK ||
                                state.wallpaperCaption == "Couldn't reach Bing" ||
                                state.wallpaperCaption == "New print…" -> state.wallpaperCaption
                            state.rollSize > 0 -> "Back to Bing's prints"
                            else -> "Double-tap the print for the next one"
                        },
                    ) { onNextBing() }
                    if (state.hasPreviousPrint) {
                        SettingsRow("Previous print", "The one before this") { onPreviousPrint() }
                    }

                    SectionLabel("OPENCODE")
                    // Own server, own password: a tap opens the form, which checks both before saving them.
                    SettingsRow(
                        "OpenCode",
                        when (state.openCodeLink) {
                            OpenCodeLink.NotSet -> "Not set up. Tap to connect."
                            OpenCodeLink.Checking -> "Checking..."
                            OpenCodeLink.Ok -> state.openCodeSummary
                            OpenCodeLink.Unauthorized -> "Password refused. Tap to fix."
                            OpenCodeLink.Unreachable -> "Not answering. Tap to check."
                        },
                    ) { openCodeForm = true }
                    // Phone tools live under OpenCode: on by default, and unreachable until it is set up.
                    val phone = state.phoneTools
                    val usableTools = phone.tools.count { it.on && it.granted }
                    SettingsRow(
                        "Phone tools",
                        when {
                            state.openCodeLink == OpenCodeLink.NotSet -> "Connect OpenCode first"
                            !phone.on -> "Off"
                            phone.linkStatus == "refused" -> "On · OpenCode refused the connection"
                            phone.linkStatus == "unsupported" -> "On · this OpenCode has no phone tools yet"
                            usableTools == 0 -> "On · no tool switched on"
                            phone.connectedLinks > 0 ->
                                "On · $usableTools ${if (usableTools == 1) "tool" else "tools"} · " +
                                    "${phone.connectedLinks} ${if (phone.connectedLinks == 1) "project" else "projects"} attached"
                            else -> "On · $usableTools ${if (usableTools == 1) "tool" else "tools"} · not attached"
                        },
                        enabled = state.openCodeLink != OpenCodeLink.NotSet,
                    ) {
                        if (state.openCodeLink != OpenCodeLink.NotSet && !overlayOpen) {
                            page = SettingsPage.PhoneTools
                        }
                    }

                    SectionLabel("HUB")
                    SettingsRow(
                        "Hub",
                        HubText.statusLine(hubStatus, System.currentTimeMillis()),
                    ) { page = SettingsPage.Hub }
                    SettingsRow("Routine", "Today’s plan and nudge permissions") { page = SettingsPage.Routine }
                    SettingsRow("Places", "Home, work and gym") { page = SettingsPage.Places }

                    SectionLabel("PHONE")
                    SettingsRow(
                        "Health",
                        "Sleep, steps, heart and workouts from Health Connect",
                    ) {
                        if (!overlayOpen) page = SettingsPage.Health
                    }
                    // One switch for the automatic updater, then one line of status with the three
                    // things a finger can do by hand: check, download, install.
                    SwitchRow(
                        "Automatic updates",
                        "Checks daily, installs when the phone is idle",
                        updatePanel.automatic,
                        state.accent,
                        enabled = true,
                        tag = "updatesAutomatic",
                        onChange = onUpdateAutomatic,
                    )
                    UpdateActionsRow(
                        panel = updatePanel,
                        onCheck = onUpdateCheck,
                        onDownload = onUpdateDownload,
                        onInstall = {
                            // The live system permission, not the last install ask's latch: the
                            // first tap with the allow missing opens the Settings screen.
                            val allowed = runCatching {
                                context.packageManager.canRequestPackageInstalls()
                            }.getOrDefault(false)
                            if (!allowed) onUpdatePermission() else onUpdateInstall()
                        },
                    )
                    SettingsRow(
                        "Now playing",
                        if (state.hasNowPlayingAccess) {
                            "Previous, play, next above the four icons. Play starts Spotify."
                        } else {
                            // Android 13+ greys the switch out for an APK installed from a browser or file manager.
                            "Allow notification access so Opagent can see what’s playing. Switch greyed out? " +
                                "Settings › Apps › Opagent › ⋮ › Allow restricted settings."
                        },
                    ) {
                        context.startActivity(
                            Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)
                                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                        )
                    }
                    SettingsRow(
                        "Better ranking",
                        if (state.hasUsageAccess) {
                            "Recent opens (Android keeps about ten days), including before Opagent"
                        } else {
                            "Without this, ranking is only apps you open from Opagent"
                        },
                    ) {
                        context.startActivity(
                            Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                        )
                    }
                    SettingsRow(
                        "Set as default launcher",
                        if (state.isDefaultHome) "Opagent is Home" else "Open system picker",
                    ) { onSetDefault() }

                    SectionLabel("MORE")
                    SettingsRow("Advanced", "Keys, diagnostics, test tools") {
                        if (!overlayOpen) page = SettingsPage.Advanced
                    }
                }
                Spacer(Modifier.height(12.dp))
                Text(
                    "Opagent ${state.versionName}",
                    color = PrintInk.copy(alpha = 0.28f),
                    fontSize = 12.sp,
                )
                Spacer(Modifier.height(8.dp))
                SettingsBack(state.accent, onBack)
            }
            SettingsPage.Advanced -> SettingsAdvancedPage(
                state = state,
                scroll = advancedScroll,
                keyMissing = keyMissing,
                onJevClick = jevOnClick,
                onJevLongClick = jevOnLongClick,
                onDiagnostics = onDiagnostics,
                onResetPins = onResetPins,
                onClearReplyChips = onClearReplyChips,
                onBackToSettings = { page = SettingsPage.Main },
            )
            SettingsPage.PhoneTools -> SettingsPhoneToolsPage(
                state = state,
                scroll = phoneScroll,
                permissionsDeniedForGood = phonePermissionsDeniedForGood,
                onSetPhoneTools = onSetPhoneTools,
                onSetPhoneTool = onSetPhoneTool,
                onSetHomeRefresh = onSetHomeRefresh,
                onRequestPermissions = onRequestPhonePermissions,
                onOpenUsageAccess = onOpenUsageAccess,
                onOpenNotificationAccess = onOpenNotificationAccess,
                onUndoAgentChange = onUndoAgentChange,
                onBackToSettings = { page = SettingsPage.Main },
            )
            SettingsPage.Routine -> RoutineSettings(state.accent, hubStatus.configured) { page = SettingsPage.Main }
            SettingsPage.Health -> SettingsHealthPage(
                scroll = healthScroll,
                accent = state.accent,
                onBackToSettings = { page = SettingsPage.Main },
            )
            SettingsPage.Places -> PlacesSettings(state.accent) { page = SettingsPage.Main }
            SettingsPage.Hub -> HubSettingsPage(
                accent = state.accent,
                status = hubStatus,
                onLoad = onHubLoad,
                onConnect = onHubConnect,
                onSyncNow = onHubSyncNow,
                onDisconnect = onHubDisconnect,
                onBackToSettings = { page = SettingsPage.Main },
            )
        }
    }
    if (hiddenOpen) {
        AppPicker(
            title = "Hidden",
            placeholder = "Unhide",
            empty = "Nothing hidden. Swipe an app right on the home screen.",
            apps = hiddenApps,
            launches = state.launches,
            accent = state.accent,
            onPick = { app ->
                onUnhideApp(app)
                if (hiddenApps.size <= 1) hiddenOpen = false
            },
            onDismiss = { hiddenOpen = false },
        )
    }
    if (openCodeForm) {
        OpenCodeConnectForm(
            accent = state.accent,
            onLoad = onOpenCodeSaved,
            onConnect = onConnectOpenCode,
            onDisconnect = onClearOpenCode,
            onDismiss = { openCodeForm = false },
        )
    }
    }
}

const val DIAGNOSTICS_PRIVACY =
    "Crashes, errors and start-up time, with app version, phone model, Android version and a random install ID. " +
        "Never what you type or say, answers, or sign-in details."

/** A group's label on Settings: small caps and wide tracking, as the home's counts line. */
@Composable
internal fun SectionLabel(text: String) {
    Text(
        text,
        style = PassCapsStyle,
        color = PrintMute,
        modifier = Modifier
            .semantics { heading() }
            .padding(top = 20.dp, bottom = 4.dp),
    )
}

/** Back, on the main page and on both sub-pages: a full-width, 48 dp tall target in the accent. */
@Composable
internal fun SettingsBack(accent: Color, onBack: () -> Unit) {
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .clickable(onClick = onBack),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text("Back", color = accent, fontSize = 14.sp)
    }
}

@Composable
internal fun SwitchRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    accent: Color,
    enabled: Boolean,
    tag: String,
    onChange: (Boolean) -> Unit,
    detail: String? = null,
    onClick: (() -> Unit)? = null,
) {
    Row(
        Modifier
            .fillMaxWidth()
            .then(
                if (onClick != null) {
                    Modifier.clickable(enabled = enabled, role = Role.Button, onClick = onClick)
                } else {
                    Modifier
                },
            )
            .padding(vertical = 16.dp)
            .testTag(tag),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(
                title,
                color = PrintInk.copy(alpha = if (enabled) 1f else 0.4f),
                fontSize = 16.sp,
            )
            Text(
                subtitle,
                color = PrintInk.copy(alpha = if (enabled) 0.4f else 0.24f),
                fontSize = 12.sp,
            )
            if (detail != null) {
                Text(
                    detail,
                    color = PrintInk.copy(alpha = if (enabled) 0.4f else 0.24f),
                    fontSize = 12.sp,
                )
            }
        }
        Spacer(Modifier.width(12.dp))
        Switch(
            checked = checked,
            onCheckedChange = onChange,
            enabled = enabled,
            modifier = Modifier.semantics { contentDescription = "$title, ${if (checked) "on" else "off"}" },
            colors = SwitchDefaults.colors(
                checkedThumbColor = VoidBlack,
                checkedTrackColor = accent,
                uncheckedTrackColor = Color.White.copy(alpha = 0.15f),
            ),
        )
    }
}

/**
 * One row of Settings. A row that does nothing when tapped is passed `enabled = false`: it is drawn
 * dimmed and TalkBack announces it as disabled.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun SettingsRow(
    title: String,
    subtitle: String,
    enabled: Boolean = true,
    onLongClick: (() -> Unit)? = null,
    onClick: () -> Unit,
) {
    Column(
        Modifier
            .fillMaxWidth()
            .combinedClickable(enabled = enabled, onClick = onClick, onLongClick = onLongClick)
            .padding(vertical = 16.dp),
    ) {
        Text(
            title,
            color = PrintInk.copy(alpha = if (enabled) 1f else 0.4f),
            fontSize = 16.sp,
        )
        Spacer(Modifier.height(4.dp))
        Text(
            subtitle,
            color = PrintInk.copy(alpha = if (enabled) 0.4f else 0.24f),
            fontSize = 12.sp,
        )
    }
}

/**
 * The updater's status line and its three buttons: check, download, install. The line is the
 * panel's one sentence; each button is live only while the panel says its step can run, and the
 * step under way shows its own spinner instead of an icon.
 */
@Composable
private fun UpdateActionsRow(
    panel: UpdatePanel,
    onCheck: () -> Unit,
    onDownload: () -> Unit,
    onInstall: () -> Unit,
) {
    Row(
        Modifier
            .fillMaxWidth()
            .padding(vertical = 16.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            panel.status,
            color = PrintInk.copy(alpha = 0.4f),
            fontSize = 12.sp,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        Spacer(Modifier.width(12.dp))
        // While any step runs, none of the three answers a tap; the busy one shows its spinner.
        val idle = panel.busy == null
        Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            UpdateIconButton(
                icon = UpdateCheckIcon,
                contentDescription = "Check for updates",
                enabled = idle && panel.canCheck,
                busy = panel.busy == UpdateStep.Check,
                onClick = onCheck,
            )
            UpdateIconButton(
                icon = UpdateDownloadIcon,
                contentDescription = "Download update",
                enabled = idle && panel.canDownload,
                busy = panel.busy == UpdateStep.Download,
                onClick = onDownload,
            )
            UpdateIconButton(
                icon = UpdateInstallIcon,
                contentDescription = "Install update",
                enabled = idle && (panel.canInstall || panel.needsPermission || panel.needsConfirm),
                busy = panel.busy == UpdateStep.Install,
                onClick = onInstall,
            )
        }
    }
}

/** One 40 dp touch target with a 22 dp stroke icon; its step's spinner replaces the icon. */
@Composable
private fun UpdateIconButton(
    icon: ImageVector,
    contentDescription: String,
    enabled: Boolean,
    busy: Boolean,
    onClick: () -> Unit,
) {
    Box(
        Modifier
            .size(40.dp)
            .clickable(enabled = enabled && !busy, role = Role.Button, onClick = onClick)
            .semantics { this.contentDescription = contentDescription },
        contentAlignment = Alignment.Center,
    ) {
        if (busy) {
            CircularProgressIndicator(
                modifier = Modifier.size(18.dp),
                color = PrintInk,
                strokeWidth = 2.dp,
            )
        } else {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = if (enabled) PrintInk else PrintMute.copy(alpha = 0.4f),
                modifier = Modifier.size(22.dp),
            )
        }
    }
}

/** A stroked 24-unit icon at 2-unit strokes with round caps and joins. */
private fun updateIcon(name: String, block: androidx.compose.ui.graphics.vector.PathBuilder.() -> Unit): ImageVector =
    ImageVector.Builder(
        name = name,
        defaultWidth = 24.dp,
        defaultHeight = 24.dp,
        viewportWidth = 24f,
        viewportHeight = 24f,
    ).apply {
        path(
            stroke = SolidColor(Color.Black),
            strokeLineWidth = 2f,
            strokeLineCap = StrokeCap.Round,
            strokeLineJoin = StrokeJoin.Round,
            pathBuilder = block,
        )
    }.build()

/** Check: a circular arrow, one gap, with the arrowhead at its top right. */
private val UpdateCheckIcon: ImageVector = updateIcon("UpdateCheck") {
    moveTo(20.49f, 15f)
    arcTo(9f, 9f, 0f, isMoreThanHalf = true, isPositiveArc = true, x1 = 18.37f, y1 = 5.64f)
    lineTo(23f, 10f)
    moveTo(23f, 4f)
    lineTo(23f, 10f)
    lineTo(17f, 10f)
}

/** Download: an arrow down onto a short tray line. */
private val UpdateDownloadIcon: ImageVector = updateIcon("UpdateDownload") {
    moveTo(12f, 4f)
    lineTo(12f, 15f)
    moveTo(7.5f, 10.5f)
    lineTo(12f, 15f)
    lineTo(16.5f, 10.5f)
    moveTo(6f, 19.5f)
    lineTo(18f, 19.5f)
}

/** Install: an arrow up out of an open-topped box. */
private val UpdateInstallIcon: ImageVector = updateIcon("UpdateInstall") {
    moveTo(6f, 13f)
    lineTo(6f, 19f)
    lineTo(18f, 19f)
    lineTo(18f, 13f)
    moveTo(12f, 15f)
    lineTo(12f, 4f)
    moveTo(8f, 8f)
    lineTo(12f, 4f)
    lineTo(16f, 8f)
}
