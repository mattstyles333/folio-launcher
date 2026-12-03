package com.folio.launcher.safemode

import android.content.Intent
import android.net.Uri
import android.os.Process
import android.provider.Settings
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.folio.launcher.FolioApp
import com.folio.launcher.ui.PrintInk
import com.folio.launcher.ui.PrintMute
import com.folio.launcher.ui.VoidBlack
import com.folio.launcher.update.UpdateController
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * The bare home (rule F): what Opagent shows when two starts in a row died before the real home was
 * up. A plain dark screen, a search field over the installed apps, and four ways out: the updater
 * (rule 10), normal mode, Opagent's system App info page, and the system Settings. It shares nothing
 * with the normal tree (rule E): no ViewModel, no prefs, no wallpaper; only the updater touches the
 * network, so a fixed release can be fetched and installed from here.
 */
@Composable
fun SafeModeHome() {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val ledger = remember(context) { StartLedger(context) }
    val updates = remember(context) { (context.applicationContext as? FolioApp)?.updates }
    val updateStatus = updateStatus(updates)
    var query by remember { mutableStateOf("") }
    var apps by remember { mutableStateOf(emptyList<BareApp>()) }
    var notice by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(Unit) {
        // Its own query, off the main thread; an empty list is still a usable safe mode.
        apps = withContext(Dispatchers.IO) { installedApps(context) }
    }

    val shown = remember(apps, query) { filterApps(apps, query) }

    Column(
        Modifier
            .fillMaxSize()
            .background(VoidBlack)
            .windowInsetsPadding(WindowInsets.safeDrawing)
            .imePadding()
            .padding(horizontal = 20.dp, vertical = 16.dp),
    ) {
        Text(
            text = "Safe mode",
            color = PrintInk,
            fontSize = 24.sp,
            fontFamily = FontFamily.Serif,
            fontWeight = FontWeight.Light,
        )
        Spacer(Modifier.height(6.dp))
        Text(
            text = "Opagent stopped twice while starting, so it is running bare.",
            color = PrintMute,
            fontSize = 14.sp,
            lineHeight = 19.sp,
        )
        if (updateStatus.isNotEmpty()) {
            Spacer(Modifier.height(6.dp))
            // Rule 10's status: the Settings row's plain words, so the button's outcome is visible.
            Text(text = updateStatus, color = PrintMute, fontSize = 14.sp, lineHeight = 19.sp)
        }
        Spacer(Modifier.height(18.dp))

        Row(
            Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(12.dp))
                .background(Color.White.copy(alpha = 0.10f))
                .padding(horizontal = 12.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            BasicTextField(
                value = query,
                onValueChange = { next -> runCatching { query = next } },
                modifier = Modifier.weight(1f),
                singleLine = true,
                cursorBrush = SolidColor(PrintInk),
                textStyle = TextStyle(color = PrintInk, fontSize = 17.sp),
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                decorationBox = { inner ->
                    Box {
                        if (query.isEmpty()) Text("Search apps", color = PrintInk.copy(alpha = 0.38f), fontSize = 17.sp)
                        inner()
                    }
                },
            )
        }
        Spacer(Modifier.height(12.dp))

        if (apps.isEmpty()) {
            Text(
                text = "No apps were listed. Settings still works below.",
                color = PrintMute,
                fontSize = 14.sp,
            )
        }
        LazyColumn(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            items(shown, key = { "${it.component.flattenToString()}/${it.user.hashCode()}" }) { app ->
                Row(
                    Modifier
                        .fillMaxWidth()
                        .heightIn(min = 48.dp)
                        .clip(RoundedCornerShape(10.dp))
                        .clickable { runCatching { app.launch(context) } }
                        .padding(horizontal = 8.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(app.label, color = PrintInk, fontSize = 16.sp)
                }
            }
        }

        notice?.let { line ->
            Spacer(Modifier.height(8.dp))
            Text(text = line, color = PrintMute, fontSize = 14.sp, lineHeight = 19.sp)
        }
        // Rule 10: an explicit ask, whatever the mode is. Nothing verified in hand is checked for
        // and downloaded at once; otherwise the same install function a hold uses runs. Every step
        // is wrapped: nothing in the bare home may crash it.
        Spacer(Modifier.height(12.dp))
        SafeModeAction("Update Opagent") {
            runCatching {
                val controller = updates ?: return@runCatching
                if (!controller.installAllowed()) {
                    context.startActivity(
                        Intent(
                            Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                            Uri.fromParts("package", context.packageName, null),
                        ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                    )
                } else {
                    // The system's one tap left from an earlier attempt: only a finger opens it, and
                    // only once the controller has rechecked the session's release is still newest.
                    val confirming = controller.confirm(
                        canLaunch = { lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED) },
                    ) { confirm ->
                        runCatching { context.startActivity(confirm) }.isSuccess
                    }
                    // Nothing was waiting on the system: check, download and install in one ask.
                    if (!confirming) controller.updateNow()
                }
            }
        }
        Spacer(Modifier.height(8.dp))
        SafeModeAction("Try normal mode") {
            // One failure is already counted, so a start that dies again comes straight back here.
            // A ledger that can't be written must not kill the process: that would just come back.
            if (ledger.tryNormal()) {
                Process.killProcess(Process.myPid())
            } else {
                notice = "Couldn't switch: the phone's storage did not take the change. " +
                    "Free some space, or use App info."
            }
        }
        Spacer(Modifier.height(8.dp))
        SafeModeAction("App info") {
            context.startActivity(
                Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", context.packageName, null))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            )
        }
        Spacer(Modifier.height(8.dp))
        SafeModeAction("System settings") {
            context.startActivity(Intent(Settings.ACTION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }
    }
}

/** One action of the bare home; the tap itself is wrapped by the caller's lambda. */
@Composable
private fun SafeModeAction(label: String, onClick: () -> Unit) {
    Button(
        onClick = { runCatching(onClick) },
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp),
        shape = RoundedCornerShape(12.dp),
        colors = ButtonDefaults.buttonColors(
            containerColor = Color.White.copy(alpha = 0.10f),
            contentColor = PrintInk,
        ),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
    ) {
        Text(label, fontSize = 16.sp)
    }
}

/** The bare home's update line, collected from the one updater the process already runs. */
@Composable
private fun updateStatus(controller: UpdateController?): String {
    if (controller == null) return ""
    val status by controller.status.collectAsState()
    return status
}

/** Typed text filters the apps: a prefix match first, then anywhere in the label, both A–Z. */
internal fun filterApps(apps: List<BareApp>, query: String): List<BareApp> {
    val typed = query.trim().lowercase()
    if (typed.isEmpty()) return apps
    return apps.filter { it.label.lowercase().contains(typed) }
        .sortedBy { if (it.label.lowercase().startsWith(typed)) 0 else 1 }
}
