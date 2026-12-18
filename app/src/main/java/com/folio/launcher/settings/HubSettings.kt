package com.folio.launcher.settings

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.core.net.toUri
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.folio.launcher.hub.HubConnectResult
import com.folio.launcher.hub.HubResult
import com.folio.launcher.hub.HubSaved
import com.folio.launcher.hub.HubStatus
import com.folio.launcher.hub.HubText
import com.folio.launcher.ui.PrintInk
import com.folio.launcher.ui.PrintMute
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Settings › Hub: the owner's own hub — https address and device token, a Connect that checks
 * /health then one sync and says what happened, Sync now, the last sync's status line, the
 * background-location row and Disconnect. The token typed here lives only in this composition;
 * neither it nor the saved token is ever shown, logged or returned by a tool.
 */
@Composable
internal fun HubSettingsPage(
    accent: Color,
    status: HubStatus,
    onLoad: suspend () -> HubSaved,
    onConnect: suspend (address: String, token: String) -> HubConnectResult,
    onSyncNow: () -> Unit,
    onDisconnect: () -> Unit,
    onBackToSettings: () -> Unit,
) {
    val context = LocalContext.current
    var address by remember { mutableStateOf("") }
    var token by remember { mutableStateOf("") }
    var tokenSaved by remember { mutableStateOf(false) }
    var savedAnything by remember { mutableStateOf(false) }
    var revealed by remember { mutableStateOf(false) }
    var checking by remember { mutableStateOf(false) }
    var addressError by remember { mutableStateOf<String?>(null) }
    var notice by remember { mutableStateOf<String?>(null) }
    var noticeOk by remember { mutableStateOf(false) }
    var tick by remember { mutableIntStateOf(0) }
    val addressFocus = remember { FocusRequester() }
    val tokenFocus = remember { FocusRequester() }
    val scope = rememberCoroutineScope()
    val pageScroll = rememberScrollState()

    LaunchedEffect(Unit) {
        val saved = onLoad()
        address = saved.address
        tokenSaved = saved.tokenSet
        savedAnything = saved.address.isNotEmpty() || saved.tokenSet
    }
    // The "3 min ago" line moves while the page stays open.
    LaunchedEffect(Unit) {
        while (true) {
            delay(30_000)
            tick++
        }
    }

    // Location grants can change on the system's App info page: re-read on every resume.
    var resumeTick by remember { mutableIntStateOf(0) }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    DisposableEffect(lifecycle) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) resumeTick++
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }
    val fineGranted = remember(resumeTick) {
        granted(context, Manifest.permission.ACCESS_FINE_LOCATION) &&
            granted(context, Manifest.permission.ACCESS_COARSE_LOCATION)
    }
    val backgroundGranted = remember(resumeTick, fineGranted) {
        fineGranted && granted(context, Manifest.permission.ACCESS_BACKGROUND_LOCATION)
    }
    val locationLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) { resumeTick++ }

    fun connect() {
        if (checking) return
        addressError = null
        notice = null
        checking = true
        scope.launch {
            when (val result = onConnect(address, token)) {
                is HubConnectResult.Connected -> {
                    checking = false
                    noticeOk = true
                    notice = if (result.summary.isEmpty()) "Connected." else "Connected · ${result.summary}"
                    token = ""
                    val saved = onLoad()
                    tokenSaved = saved.tokenSet
                    savedAnything = saved.address.isNotEmpty() || saved.tokenSet
                    address = saved.address
                }
                HubConnectResult.BadAddress -> {
                    checking = false
                    addressError = "That isn't an https address, e.g. https://hub.example"
                    addressFocus.requestFocus()
                }
                HubConnectResult.MissingToken -> {
                    checking = false
                    noticeOk = false
                    notice = "Enter the hub token."
                    tokenFocus.requestFocus()
                }
                HubConnectResult.RefusedToken -> {
                    checking = false
                    noticeOk = false
                    notice = "Hub refused the token."
                    tokenFocus.requestFocus()
                }
                HubConnectResult.NotHub -> {
                    checking = false
                    noticeOk = false
                    notice = "That address answered, but not as the hub. Check the address."
                }
                is HubConnectResult.Unreachable -> {
                    checking = false
                    noticeOk = false
                    notice = "Couldn't reach ${result.host}. Check the address and that the phone is online."
                }
                is HubConnectResult.Status -> {
                    checking = false
                    noticeOk = false
                    notice = "The hub answered ${result.code}. Check the address."
                }
                HubConnectResult.NoNetwork -> {
                    checking = false
                    noticeOk = false
                    notice = "No network."
                }
                HubConnectResult.SaveFailed -> {
                    checking = false
                    noticeOk = false
                    notice = "Couldn't save that on the phone."
                }
                HubConnectResult.Cancelled -> {
                    checking = false
                }
            }
        }
    }

    val statusText = remember(status, tick) { HubText.statusLine(status, System.currentTimeMillis()) }

    Column(Modifier.fillMaxSize()) {
        Column(
            Modifier
                .weight(1f)
                .verticalScroll(pageScroll),
        ) {
            Text(
                "Hub",
                color = PrintInk,
                fontFamily = FontFamily.Serif,
                fontWeight = FontWeight.Light,
                fontSize = 28.sp,
            )
            Spacer(Modifier.height(6.dp))
            Text(
                "Your own Opagent hub. Opagent syncs here in the background and draws the lines it sends.",
                color = PrintInk.copy(alpha = 0.45f),
                fontSize = 13.sp,
            )
            Spacer(Modifier.height(18.dp))
            Text(
                statusText,
                color = if (status.configured && status.result == HubResult.Ok && !status.syncing) {
                    accent
                } else {
                    PrintInk.copy(alpha = 0.8f)
                },
                fontSize = 15.sp,
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
            )
            Spacer(Modifier.height(20.dp))

            SectionLabel("HUB")
            FormLabel("Address")
            HubField(
                label = "Address",
                value = address,
                onValueChange = {
                    address = it
                    addressError = null
                },
                placeholder = "https://hub.example",
                focus = addressFocus,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                accent = accent,
            )
            addressError?.let {
                Spacer(Modifier.height(6.dp))
                Text(
                    it,
                    color = accent,
                    fontSize = 13.sp,
                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                )
            }
            Spacer(Modifier.height(16.dp))

            FormLabel("Token")
            HubField(
                label = "Token",
                value = token,
                onValueChange = { token = it },
                placeholder = if (tokenSaved) "Saved" else "Device token",
                focus = tokenFocus,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                visualTransformation = if (revealed) {
                    VisualTransformation.None
                } else {
                    PasswordVisualTransformation()
                },
                accent = accent,
                trailing = {
                    Text(
                        if (revealed) "Hide" else "Show",
                        color = PrintInk.copy(alpha = 0.6f),
                        fontSize = 13.sp,
                        modifier = Modifier
                            .clickable { revealed = !revealed }
                            .padding(start = 12.dp, top = 8.dp, bottom = 8.dp),
                    )
                },
            )
            if (tokenSaved) {
                Spacer(Modifier.height(6.dp))
                Text(
                    "Leave it empty to keep the saved one.",
                    color = PrintInk.copy(alpha = 0.45f),
                    fontSize = 12.sp,
                )
            }
            Spacer(Modifier.height(22.dp))

            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(22.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    if (checking) "Checking..." else "Connect",
                    color = if (checking) PrintInk.copy(alpha = 0.35f) else accent,
                    fontSize = 16.sp,
                    modifier = Modifier.clickable(enabled = !checking) { connect() },
                )
                Text(
                    if (status.syncing) "Syncing..." else "Sync now",
                    color = if (!status.configured || status.syncing) {
                        PrintInk.copy(alpha = 0.35f)
                    } else {
                        accent
                    },
                    fontSize = 16.sp,
                    modifier = Modifier.clickable(enabled = status.configured && !status.syncing) { onSyncNow() },
                )
                if (savedAnything) {
                    Text(
                        "Disconnect",
                        color = PrintInk.copy(alpha = 0.7f),
                        fontSize = 16.sp,
                        modifier = Modifier.clickable {
                            onDisconnect()
                            token = ""
                            tokenSaved = false
                            savedAnything = false
                            address = ""
                            notice = null
                        },
                    )
                }
            }
            notice?.let {
                Spacer(Modifier.height(16.dp))
                Text(
                    it,
                    color = if (noticeOk) accent else PrintInk,
                    fontSize = 15.sp,
                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                )
            }

            Spacer(Modifier.height(12.dp))
            SettingsRow(
                "Background location",
                when {
                    backgroundGranted -> "On · background syncs include location"
                    fineGranted -> "Allow all the time in App info so background syncs include location"
                    else -> "Off · tap to allow location"
                },
            ) {
                if (!fineGranted) {
                    locationLauncher.launch(
                        arrayOf(
                            Manifest.permission.ACCESS_FINE_LOCATION,
                            Manifest.permission.ACCESS_COARSE_LOCATION,
                        ),
                    )
                } else {
                    runCatching {
                        context.startActivity(
                            Intent(
                                Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                                "package:${context.packageName}".toUri(),
                            ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                        )
                    }
                }
            }
            Text(
                "Background sync runs every 15 minutes with WorkManager, no foreground service. " +
                    "Messages and notification text never go to the hub.",
                color = PrintMute,
                fontSize = 12.sp,
            )
        }
        Spacer(Modifier.height(12.dp))
        SettingsBack(accent, onBackToSettings)
    }
}

private fun granted(context: Context, permission: String): Boolean = try {
    context.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED
} catch (e: Exception) {
    false
}

@Composable
private fun FormLabel(text: String) {
    Text(text, color = PrintInk.copy(alpha = 0.5f), fontSize = 13.sp)
    Spacer(Modifier.height(6.dp))
}

@Composable
private fun HubField(
    label: String,
    value: String,
    onValueChange: (String) -> Unit,
    placeholder: String,
    focus: FocusRequester,
    keyboardOptions: KeyboardOptions,
    accent: Color,
    visualTransformation: VisualTransformation = VisualTransformation.None,
    trailing: (@Composable () -> Unit)? = null,
) {
    Row(
        Modifier
            .fillMaxWidth()
            .background(Color.White.copy(alpha = 0.06f), RoundedCornerShape(8.dp))
            .padding(horizontal = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        BasicTextField(
            value = value,
            onValueChange = onValueChange,
            modifier = Modifier
                .weight(1f)
                .padding(vertical = 14.dp)
                .focusRequester(focus)
                .semantics { contentDescription = label },
            singleLine = true,
            textStyle = TextStyle(color = PrintInk, fontSize = 16.sp),
            cursorBrush = SolidColor(accent),
            keyboardOptions = keyboardOptions,
            visualTransformation = visualTransformation,
            decorationBox = { inner ->
                Box {
                    if (value.isEmpty()) {
                        Text(placeholder, color = PrintInk.copy(alpha = 0.32f), fontSize = 16.sp)
                    }
                    inner()
                }
            },
        )
        trailing?.invoke()
    }
}
