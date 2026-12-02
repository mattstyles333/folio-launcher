package com.folio.launcher.settings

import android.content.ClipboardManager
import android.content.Intent
import android.provider.Settings
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.folio.launcher.car.CallPlan
import com.folio.launcher.data.BrainStatus
import com.folio.launcher.data.HomeStyle
import com.folio.launcher.data.HomeUiState
import com.folio.launcher.data.LaunchableApp
import com.folio.launcher.data.OpenCodeConnectResult
import com.folio.launcher.data.OpenCodeLink
import com.folio.launcher.data.OpenCodeSaved
import com.folio.launcher.data.PrintController
import com.folio.launcher.data.Ranking
import com.folio.launcher.data.carTestLine
import com.folio.launcher.search.AppPicker
import com.folio.launcher.ui.PrintInk
import com.folio.launcher.ui.VoidBlack

@Composable
fun SettingsScreen(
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
    onSetDefault: () -> Unit,
    onUnhideApp: (LaunchableApp) -> Unit,
    onCycleAi: () -> Unit,
    /** Settings › Home: the other style (brief sh-3); the row itself decides whether there is one. */
    onHomeStyle: (HomeStyle) -> Unit = {},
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
    /** Settings › Car: one test message in 10 s, for Android Auto (briefs car-0, car-0f). */
    onCarTest: () -> Unit = {},
    /** Settings › Car: the landscape board of the sessions, for a mirrored car screen (brief cb-1). */
    onCarBoard: () -> Unit = {},
    /** Settings › Car › "Android Auto app" (brief aa-1): Folio in Android Auto as a media app. */
    onAndroidAutoApp: (Boolean) -> Unit = {},
    /** Settings › Car › "OpenCode call" (brief aa-2): the one setup step left, one tap. */
    onCallAction: () -> Unit = {},
    /** Settings › Car › "Try it now": press the OpenCode app's own call button, here and now. */
    onCallPress: () -> Unit = {},
    /** Settings › Car: release the widget Folio holds and forget the last result. */
    onCallForget: () -> Unit = {},
    /** The Updates row's status text (the update package's UpdateRules.row). */
    updateText: String = "",
    onUpdateTap: () -> Unit = {},
    onUpdateHold: () -> Unit = {},
) {
    val context = LocalContext.current
    var hiddenOpen by remember { mutableStateOf(false) }
    var keyMissing by remember { mutableStateOf(false) }
    // A pasted key leaves the clipboard once it's saved, not before: one OpenRouter refuses, or a
    // check cut short, stays there to paste again (OpenRouter shows a key only once).
    var pendingKey by remember { mutableStateOf<String?>(null) }
    // The OpenCode form (brief folio-13): an address and a password, checked before they're saved.
    var openCodeForm by remember { mutableStateOf(false) }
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
    BackHandler(enabled = !hiddenOpen && !openCodeForm, onBack = onBack)
    Box(Modifier.fillMaxSize().background(VoidBlack)) {
    Column(
        Modifier
            .fillMaxSize()
            // Under the Hidden apps picker or the OpenCode form the rows are out of reach for
            // TalkBack and Switch Access too (brief folio-13c).
            .then(if (hiddenOpen || openCodeForm) Modifier.clearAndSetSemantics { } else Modifier)
            .statusBarsPadding()
            .navigationBarsPadding()
            .padding(horizontal = 24.dp, vertical = 28.dp),
    ) {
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
                .verticalScroll(rememberScrollState()),
        ) {
            // The photo's rows only exist in Print style (brief sh-3): the pass has no print to change.
            if (state.homeStyle == HomeStyle.Print) {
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
                    if (state.rollSize > 0) "Back to Bing's prints" else "Double-tap the print for the next one",
                ) { onNextBing() }
                if (state.hasPreviousPrint) {
                    SettingsRow("Previous print", "The one before this") { onPreviousPrint() }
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
            SwitchRow(
                "Diagnostics",
                if (state.diagnosticsBuiltIn) DIAGNOSTICS_PRIVACY else "This build has no diagnostics endpoint; nothing is sent.",
                state.diagnostics && state.diagnosticsBuiltIn,
                state.accent,
                enabled = state.diagnosticsBuiltIn,
                tag = "diagnostics",
                onChange = onDiagnostics,
            )
            SettingsRow("Reset pins", "Four slots fill from use") { onResetPins() }
            // Off / Ask, a check, a ready download or a failure: all of it is the update package's
            // row (tap cycles the mode; hold installs, retries or checks now).
            SettingsRow(
                "Updates",
                updateText,
                onLongClick = onUpdateHold,
                onClick = onUpdateTap,
            )
            SettingsRow(
                "Ask",
                if (state.aiLabel.isEmpty()) {
                    "Install Grok, ChatGPT, Gemini, Claude or OpenCode"
                } else {
                    "${state.aiLabel} · swipe left, or triple-tap"
                },
            ) { onCycleAi() }
            SettingsRow(
                "Jev",
                when {
                    keyMissing -> "No OpenRouter key on the clipboard"
                    else -> when (state.brain) {
                        BrainStatus.Off -> "Copy an OpenRouter key, then tap. Search learns what you mean; quotes suit the print."
                        BrainStatus.Checking -> "Checking the key…"
                        BrainStatus.Ready -> "Search and quotes ask Jev; DeepSeek answers. Hold to remove the key."
                        BrainStatus.Unverified -> "Key saved. OpenRouter didn’t answer. Hold to remove."
                        BrainStatus.Rejected -> "OpenRouter refused that key. Copy another, then tap."
                        BrainStatus.NoCredit -> "OpenRouter says the key is out of credit or over its limit. Top up or raise it, then tap."
                    }
                },
                onLongClick = if (state.brain == BrainStatus.Off) {
                    null
                } else {
                    {
                        keyMissing = false
                        onClearOpenRouterKey()
                    }
                },
            ) {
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
            // The one way between the pass and the print (brief sh-3). Without OpenCode there is no
            // pass to show, so the row says what would turn it on and a tap changes nothing.
            SettingsRow(
                "Home",
                when {
                    state.openCodeLink == OpenCodeLink.NotSet -> "Print · connect OpenCode for Sessions"
                    state.homeStyle == HomeStyle.Sessions -> "Sessions · the pass. Tap for the print."
                    else -> "Print · the photo. Tap for the pass."
                },
            ) {
                if (state.openCodeLink != OpenCodeLink.NotSet) {
                    onHomeStyle(if (state.homeStyle == HomeStyle.Sessions) HomeStyle.Print else HomeStyle.Sessions)
                }
            }
            // Car (briefs car-0 and aa-1): a sideloaded app gets two Android Auto doors — a
            // messaging notification and a media app — and Android Auto only takes either with its
            // developer setting on. Nothing runs — no notification, no timer, no read — unless one
            // of these rows is used. The two settings the phone can't check for itself are named
            // here (brief car-0f): a blank car screen is as often Android Auto's own
            // message-notification setting as Unknown sources.
            Text(
                "Needs Android Auto > Developer settings > Unknown sources,\n" +
                    "and message notifications on in Android Auto's settings.",
                color = PrintInk.copy(alpha = 0.4f),
                fontSize = 12.sp,
                modifier = Modifier.padding(top = 8.dp),
            )
            // Always tappable (brief aa-1f note 6): off must work even after OpenCode was
            // disconnected, and switching on without it is refused where the row already says why.
            SwitchRow(
                "Android Auto app",
                when {
                    state.openCodeLink == OpenCodeLink.NotSet && state.androidAutoApp ->
                        "On, but OpenCode isn't connected. Tap to switch it off."
                    state.openCodeLink == OpenCodeLink.NotSet -> "Connect OpenCode first"
                    else ->
                        // What Android Auto needs before it lists a sideloaded media app (brief aa-1).
                        "Needs Android Auto > Developer settings > Unknown sources. " +
                            "Reconnect the car after switching on."
                },
                state.androidAutoApp,
                state.accent,
                enabled = true,
                tag = "androidAutoApp",
                onChange = onAndroidAutoApp,
            )
            // "Call OpenCode" (brief aa-2): Folio holds the OpenCode app's own Start-call widget and
            // presses it — from this row, or from the car's one Call row. One step at a time: the
            // app, the hand-over, then Appear on top (what lets a press from the car start it).
            // Hold releases the button again. Folio never sees the call start: the row says so.
            SettingsRow(
                "OpenCode call",
                CallPlan.setupLine(state.carCallSetup, state.carCallError),
                onLongClick = if (state.carCallWidget > 0 || state.carCallPending > 0) {
                    onCallForget
                } else {
                    null
                },
            ) { onCallAction() }
            SettingsRow("Try it now", CallPlan.tryLine(state.carCall)) { onCallPress() }
            SettingsRow(
                "Send a test message in 10 s",
                carTestLine(state.carTest, state.carTestPending, state.canPostNotifications),
            ) { onCarTest() }
            // The car board (brief cb-1): the phone's own picture, made for a car screen that takes
            // no touch. It reads no session without OpenCode, so it cannot open before one is set up.
            SettingsRow(
                "Car board",
                if (state.openCodeLink == OpenCodeLink.NotSet) {
                    "Connect OpenCode first"
                } else {
                    "Sessions in landscape, large type; turns its own pages"
                },
            ) {
                if (state.openCodeLink != OpenCodeLink.NotSet) onCarBoard()
            }
            SettingsRow(
                "Hidden apps",
                if (hiddenApps.isEmpty()) {
                    "Swipe an app right on the home screen to hide it"
                } else {
                    "${hiddenApps.size} hidden. Tap one to unhide."
                },
            ) { hiddenOpen = true }
            SettingsRow(
                "Better ranking",
                if (state.hasUsageAccess) {
                    "Recent opens (Android keeps about ten days), including before Folio"
                } else {
                    "Without this, ranking is only apps you open from Folio"
                },
            ) {
                context.startActivity(
                    Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                )
            }
            SettingsRow(
                "Now playing",
                if (state.hasNowPlayingAccess) {
                    "Previous, play, next above the four icons. Play starts Spotify."
                } else {
                    // Android 13+ greys the switch out for an APK installed from a browser or file manager.
                    "Allow notification access so Folio can see what’s playing. Switch greyed out? " +
                        "Settings › Apps › Folio › ⋮ › Allow restricted settings."
                },
            ) {
                context.startActivity(
                    Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                )
            }
            SettingsRow(
                "Set as default launcher",
                if (state.isDefaultHome) "Folio is Home" else "Open system picker",
            ) { onSetDefault() }
        }
        Spacer(Modifier.height(12.dp))
        Text(
            "Folio  ${state.versionName}",
            color = PrintInk.copy(alpha = 0.28f),
            fontSize = 12.sp,
        )
        Spacer(Modifier.height(8.dp))
        Text(
            "Back",
            color = state.accent,
            modifier = Modifier.clickable(onClick = onBack),
            fontSize = 14.sp,
        )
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

@Composable
private fun SwitchRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    accent: Color,
    enabled: Boolean,
    tag: String,
    onChange: (Boolean) -> Unit,
) {
    Row(
        Modifier
            .fillMaxWidth()
            .padding(vertical = 16.dp)
            .testTag(tag),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(title, color = PrintInk, fontSize = 16.sp)
            Text(subtitle, color = PrintInk.copy(0.4f), fontSize = 12.sp)
        }
        Spacer(Modifier.width(12.dp))
        Switch(
            checked = checked,
            onCheckedChange = onChange,
            enabled = enabled,
            colors = SwitchDefaults.colors(
                checkedThumbColor = VoidBlack,
                checkedTrackColor = accent,
                uncheckedTrackColor = Color.White.copy(alpha = 0.15f),
            ),
        )
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun SettingsRow(
    title: String,
    subtitle: String,
    onLongClick: (() -> Unit)? = null,
    onClick: () -> Unit,
) {
    Column(
        Modifier
            .fillMaxWidth()
            .combinedClickable(onClick = onClick, onLongClick = onLongClick)
            .padding(vertical = 16.dp),
    ) {
        Text(title, color = PrintInk, fontSize = 16.sp)
        Spacer(Modifier.height(4.dp))
        Text(subtitle, color = PrintInk.copy(alpha = 0.4f), fontSize = 12.sp)
    }
}
