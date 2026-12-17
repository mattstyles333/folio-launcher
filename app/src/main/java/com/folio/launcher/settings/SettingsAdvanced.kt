package com.folio.launcher.settings

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.folio.launcher.BuildConfig
import com.folio.launcher.data.BrainStatus
import com.folio.launcher.data.HomeUiState
import com.folio.launcher.ui.PrintInk

/**
 * Settings › Advanced: the keys, diagnostics and test tools. Every row works exactly as it did on
 * the old one-page Settings (the Jev key's paste and hold included).
 */
@Composable
internal fun ColumnScope.SettingsAdvancedPage(
    state: HomeUiState,
    scroll: ScrollState,
    keyMissing: Boolean,
    onJevClick: () -> Unit,
    onJevLongClick: (() -> Unit)?,
    onDiagnostics: (Boolean) -> Unit,
    onResetPins: () -> Unit,
    onClearReplyChips: () -> Unit,
    onBackToSettings: () -> Unit,
) {
    Text(
        "Advanced",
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
            onLongClick = onJevLongClick,
            onClick = onJevClick,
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
        SettingsRow(
            "Clear reply chips",
            when (val kept = state.replyChipsKept) {
                0 -> "Nothing kept"
                1 -> "1 line kept"
                else -> "$kept lines kept"
            },
        ) { onClearReplyChips() }
    }
    Spacer(Modifier.height(12.dp))
    Text(
        "Opagent ${state.versionName} (${BuildConfig.VERSION_CODE})",
        color = PrintInk.copy(alpha = 0.28f),
        fontSize = 12.sp,
    )
    Spacer(Modifier.height(8.dp))
    SettingsBack(state.accent, onBackToSettings)
}
