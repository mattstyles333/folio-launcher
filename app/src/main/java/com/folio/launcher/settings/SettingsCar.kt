package com.folio.launcher.settings

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.folio.launcher.car.CallPlan
import com.folio.launcher.data.HomeUiState
import com.folio.launcher.data.OpenCodeLink
import com.folio.launcher.ui.PrintInk

/**
 * Settings › Car (briefs car-0, aa-1, aa-2, cb-1): a sideloaded app gets two Android Auto doors —
 * a messaging notification and a media app — and Android Auto only takes either with its developer
 * setting on. Nothing runs — no notification, no timer, no read — unless one of these rows is used.
 * The two settings the phone can't check for itself are named here once (brief car-0f): a blank car
 * screen is as often Android Auto's own message-notification setting as Unknown sources.
 */
@Composable
internal fun ColumnScope.SettingsCarPage(
    state: HomeUiState,
    scroll: ScrollState,
    onBackToSettings: () -> Unit,
    onAndroidAutoApp: (Boolean) -> Unit,
    onCallAction: () -> Unit,
    onCallPress: () -> Unit,
    onCallForget: () -> Unit,
    onCarBoard: () -> Unit,
) {
    Text(
        "Car",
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
            "Needs Android Auto > Developer settings > Unknown sources,\n" +
                "and message notifications on in Android Auto's settings.",
            color = PrintInk.copy(alpha = 0.4f),
            fontSize = 12.sp,
            modifier = Modifier.padding(bottom = 8.dp),
        )
        // Always tappable (brief aa-1f note 6): off must work even after OpenCode was
        // disconnected, and switching on without it is refused where the row already says why.
        SwitchRow(
            "Android Auto app",
            when {
                state.openCodeLink == OpenCodeLink.NotSet && state.androidAutoApp ->
                    "On, but OpenCode isn't connected. Tap to switch it off."
                state.openCodeLink == OpenCodeLink.NotSet -> "Connect OpenCode first"
                state.androidAutoApp ->
                    // The developer setting is in the hint above, once; the row still says its state.
                    "On. Reconnect the car after switching on."
                else -> "Off. Opagent shows in Android Auto once this is on."
            },
            state.androidAutoApp,
            state.accent,
            enabled = true,
            tag = "androidAutoApp",
            onChange = onAndroidAutoApp,
        )
        // "Call OpenCode" (brief aa-2): Opagent holds the OpenCode app's own Start-call widget and
        // presses it — from this row, or from the car's one Call row. One step at a time: the
        // app, the hand-over, then Appear on top (what lets a press from the car start it).
        // Hold releases the button again. Opagent never sees the call start: the row says so.
        SettingsRow(
            "OpenCode call",
            CallPlan.setupLine(state.carCallSetup, state.carCallError),
            onLongClick = if (state.carCallWidget > 0 || state.carCallPending > 0) {
                onCallForget
            } else {
                null
            },
        ) { onCallAction() }
        SettingsRow("Try the call now", CallPlan.tryLine(state.carCall)) { onCallPress() }
        // The car board (brief cb-1): the phone's own picture, made for a car screen that takes
        // no touch. It reads no session without OpenCode, so it cannot open before one is set up.
        SettingsRow(
            "Car board",
            if (state.openCodeLink == OpenCodeLink.NotSet) {
                "Connect OpenCode first"
            } else {
                "Sessions in landscape, large type; turns its own pages"
            },
            enabled = state.openCodeLink != OpenCodeLink.NotSet,
        ) {
            if (state.openCodeLink != OpenCodeLink.NotSet) onCarBoard()
        }
    }
    Spacer(Modifier.height(12.dp))
    SettingsBack(state.accent, onBackToSettings)
}
