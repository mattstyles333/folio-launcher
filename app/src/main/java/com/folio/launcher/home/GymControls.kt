package com.folio.launcher.home

import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.*
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.*
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.dp
import com.folio.launcher.gym.*
import com.folio.launcher.ui.*
import kotlinx.coroutines.delay

internal val gymMeta = DocketSmallStyle.copy(fontFeatureSettings = "tnum")
internal fun Double.kg() = toBigDecimal().stripTrailingZeros().toPlainString()

@Composable
internal fun GymAction(label: String, click: () -> Unit) {
    Button(click, Modifier.fillMaxWidth().heightIn(min = 64.dp),
        colors = ButtonDefaults.buttonColors(containerColor = PassOrange, contentColor = VoidBlack)) {
        Text(label, style = DocketButtonStyle)
    }
}

@Composable
internal fun GymControls(
    lift: Lift, kind: String?, sets: List<GymSet>, edit: GymSet?, visible: Boolean,
    restUntil: Long, restSeconds: Int, skip: () -> Unit, save: (GymSet) -> Unit,
) {
    val seed = edit ?: lift.target ?: sets.lastOrNull() ?: lift.last?.sets?.lastOrNull()
    val weight = when (kind) { "barbell" -> 20.0; "dumbbell" -> 10.0; else -> 0.0 }
    var kg by rememberSaveable { mutableDoubleStateOf(seed?.weight_kg?.coerceIn(0.0, 500.0) ?: weight) }
    var reps by rememberSaveable { mutableIntStateOf(seed?.reps ?: 10) }
    val controls: @Composable (Modifier) -> Unit = { width ->
        Stepper(width, "${kg.kg()} kg", "weight", lift.increment_kg > 0) {
            kg = (kg.toBigDecimal() + lift.increment_kg.toBigDecimal() * it.toBigDecimal()).toDouble().coerceIn(0.0, 500.0)
        }
        Stepper(width, "$reps", "reps", true) { reps = (reps + it).coerceIn(0, 100) }
    }
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        if (LocalDensity.current.fontScale >= 1.3f || maxWidth < 328.dp) Column { controls(Modifier.fillMaxWidth()) }
        else Row { controls(Modifier.weight(1f)) }
    }
    if (restUntil > 0 && edit == null) Rest(restUntil, restSeconds, visible, skip)
    else GymAction(if (edit == null) "Log set" else "Save set") {
        save(edit?.copy(weight_kg = kg, reps = reps) ?: GymSet(kg, reps, lift.exercise_id,
            (sets.maxOfOrNull { it.set_index } ?: 0) + 1))
    }
}

@Composable
private fun Stepper(width: Modifier, value: String, label: String, enabled: Boolean, change: (Int) -> Unit) {
    Row(width, verticalAlignment = Alignment.CenterVertically) {
        RepeatKey("−", "Decrease $label", enabled) { change(-1) }
        Text(value, Modifier.weight(1f), style = gymMeta, color = PrintInk,
            textAlign = androidx.compose.ui.text.style.TextAlign.Center)
        RepeatKey("+", "Increase $label", enabled) { change(1) }
    }
}

@Composable
private fun RepeatKey(symbol: String, label: String, enabled: Boolean, step: () -> Unit) {
    val source = remember { MutableInteractionSource() }
    val pressed by source.collectIsPressedAsState()
    val current by rememberUpdatedState(step)
    var repeating by remember { mutableStateOf(false) }
    LaunchedEffect(pressed) {
        if (pressed) {
            repeating = false
            delay(400)
            repeating = true
            while (true) { current(); delay(110) }
        }
    }
    Box(Modifier.size(56.dp, 64.dp).semantics { contentDescription = label }
        .clickable(source, androidx.compose.foundation.LocalIndication.current, enabled, role = Role.Button) {
            if (!repeating) step()
            repeating = false
        }, contentAlignment = Alignment.Center) {
        Text(symbol, style = DocketTitleStyle, color = if (enabled) PrintInk else PrintMute)
    }
}

@Composable
private fun Rest(until: Long, duration: Int, visible: Boolean, skip: () -> Unit) {
    val feedback = LocalHapticFeedback.current
    var left by remember(until) { mutableLongStateOf(until - System.currentTimeMillis()) }
    LaunchedEffect(until, visible) {
        if (!visible) return@LaunchedEffect
        left = until - System.currentTimeMillis()
        val running = left > 0
        while (left > 0) {
            delay(minOf(1000L, left))
            left = until - System.currentTimeMillis()
        }
        if (running) feedback.performHapticFeedback(HapticFeedbackType.LongPress)
        skip()
    }
    val seconds = (left.coerceAtLeast(0) + 999) / 1000
    TextButton(skip, Modifier.fillMaxWidth().heightIn(min = 64.dp)) {
        Text("Rest ${seconds / 60}:${(seconds % 60).toString().padStart(2, '0')} · tap to skip",
            style = gymMeta, color = PassRun)
    }
    LinearProgressIndicator({ (left / (duration * 1000f)).coerceIn(0f, 1f) }, Modifier.fillMaxWidth(), color = PassRun)
}
