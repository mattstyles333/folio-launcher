package com.folio.launcher.settings

import android.Manifest.permission.ACCESS_COARSE_LOCATION
import android.Manifest.permission.ACCESS_FINE_LOCATION
import android.content.Intent
import android.location.Location
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.net.toUri
import androidx.lifecycle.compose.LifecycleResumeEffect
import com.folio.launcher.FolioApp
import com.folio.launcher.hub.HubConfig.Place
import com.folio.launcher.hub.HubConfig.Profile
import com.folio.launcher.places.background
import com.folio.launcher.places.distance
import com.folio.launcher.places.precise
import com.folio.launcher.ui.PrintInk
import java.util.Locale
import kotlin.math.roundToInt
import kotlinx.coroutines.launch

private fun Profile?.words(): String = buildString {
    append(when (this@words?.ringer) {
        "sound" -> "sound on"
        "silent" -> "silent"
        "vibrate" -> "vibrate"
        else -> "ringer unchanged"
    })
    this@words?.ringVolumeMaxPct?.let { append(", ring at most $it%") }
    this@words?.firstRightPage?.let { append(" · ${it.replaceFirstChar(Char::uppercase)} next to home") }
}

private fun Float.away() = if (this < 1000) "${roundToInt()} m away"
    else String.format(Locale.UK, "%.1f km away", this / 1000)

@Composable
internal fun ColumnScope.PlacesSettings(accent: Color, back: () -> Unit) {
    val context = LocalContext.current
    val app = context.applicationContext as FolioApp
    val tracker = app.places
    val config by app.hubConfig.state.collectAsState()
    val status by app.hub.status.collectAsState()
    val places by tracker.store.places.collectAsState()
    val enabled by tracker.store.enabled.collectAsState()
    val current by tracker.current.collectAsState()
    val scope = rememberCoroutineScope()
    var precise by remember { mutableStateOf(app.precise()) }
    var background by remember { mutableStateOf(app.background()) }
    var fix by remember { mutableStateOf<Location?>(null) }
    var busy by remember { mutableStateOf(false) }
    var selection by remember { mutableStateOf<Pair<Place, Location?>?>(null) }
    fun refresh() {
        precise = app.precise()
        background = app.background()
        scope.launch { fix = tracker.fix(false) }
    }
    LifecycleResumeEffect(Unit) {
        refresh()
        onPauseOrDispose { selection = null }
    }
    val grants = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { refresh() }
    Text("Places", color = PrintInk, fontFamily = FontFamily.Serif, fontWeight = FontWeight.Light, fontSize = 28.sp)
    Spacer(Modifier.height(28.dp))
    Column(Modifier.weight(1f).verticalScroll(rememberScrollState())) {
        if (!status.configured || config == null) {
            Text("Places come from your hub. Connect it in Settings › Hub.", color = PrintInk, fontSize = 17.sp)
        } else {
            val where = when {
                !precise -> "Location is off"
                !background -> "Location is off in the background"
                current == "home" -> "You're home"
                current == "work" -> "You're at work · Hoylake"
                current == "gym" -> "You're at the gym · Thornton Hall"
                else -> "Not at a known place"
            }
            Text(where, color = PrintInk, fontSize = 17.sp)
            Spacer(Modifier.height(8.dp))
            SwitchRow("Behave by place", "Changes the ringer and the page next to home", enabled, accent,
                enabled = true, tag = "places", onChange = tracker.store::enable,
                onClick = { tracker.store.enable(!enabled) })
            SectionLabel("Places")
            for (place in places) {
                val title = place.id.replaceFirstChar(Char::uppercase)
                val distance = fix?.takeIf { precise }?.let(place::distance)?.away()
                val profile = config?.profiles?.find { it.place == place.id }.words()
                val detail = if (place.lat == null && place.id == "home") "Not set — tap here when you're home"
                    else listOfNotNull(distance, profile).joinToString(" · ")
                SettingsRow("$title is here", detail, enabled = !busy) {
                    busy = true
                    scope.launch {
                        val here = tracker.fix(true)
                        fix = here
                        selection = place to here
                        busy = false
                    }
                }
            }
        }
        SectionLabel("Location")
        SettingsRow("Background location", if (background) "Allowed" else "Needed to notice when you arrive — tap to allow") {
            if (!precise) grants.launch(arrayOf(ACCESS_FINE_LOCATION, ACCESS_COARSE_LOCATION))
            else context.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, "package:${app.packageName}".toUri()))
        }
    }
    SettingsBack(accent, back)
    selection?.let { (place, here) ->
        val title = place.id.replaceFirstChar(Char::uppercase)
        AlertDialog(
            onDismissRequest = { selection = null },
            text = { Text(if (here == null) "Can't get a location right now. Try again outside."
                else "Set $title to where you are now? (±${here.accuracy.roundToInt()} m)") },
            confirmButton = {
                TextButton(onClick = {
                    if (here != null) tracker.set(place, here)
                    selection = null
                }) { Text(if (here == null) "OK" else "Set") }
            },
            dismissButton = {
                if (here != null) TextButton(onClick = { selection = null }) { Text("Cancel") }
            },
        )
    }
}
