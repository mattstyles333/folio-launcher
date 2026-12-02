package com.folio.launcher.settings

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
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
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.pointer.pointerInput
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
import com.folio.launcher.data.OpenCodeAttempt
import com.folio.launcher.data.OpenCodeConnectResult
import com.folio.launcher.data.OpenCodeSaved
import com.folio.launcher.ui.PrintInk
import com.folio.launcher.ui.VoidBlack
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Settings' OpenCode form (brief folio-13): an address and a password, and a Connect that checks
 * both against the server before anything is saved and then says what happened — inside the form,
 * for every outcome, so a tap never does nothing. It is an opaque sheet over Settings (brief
 * folio-13c): the rows underneath are out of reach by touch, and Settings clears its semantics
 * while it is open. The fields take the system's long-press paste; nothing here reads the
 * clipboard, and the typed password lives only in this composition.
 */
@Composable
fun OpenCodeConnectForm(
    accent: Color,
    /** The saved address and whether a password is saved (empty address on a first connect). */
    onLoad: suspend () -> OpenCodeSaved,
    /** One check before saving; the result is what the form shows. */
    onConnect: suspend (address: String, password: String) -> OpenCodeConnectResult,
    onDisconnect: () -> Unit,
    onDismiss: () -> Unit,
) {
    var address by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var passwordSaved by remember { mutableStateOf(false) }
    // Either value saved: Disconnect goes, even for an address left without a password.
    var savedAnything by remember { mutableStateOf(false) }
    var revealed by remember { mutableStateOf(false) }
    var checking by remember { mutableStateOf(false) }
    // Set on Ok for the 1.5 s the summary line is read: no second check, no second save.
    var connected by remember { mutableStateOf(false) }
    var addressError by remember { mutableStateOf<String?>(null) }
    var notice by remember { mutableStateOf<String?>(null) }
    var noticeOk by remember { mutableStateOf(false) }
    // The check on its way (brief folio-13c): Cancel and closing cancel it synchronously, and the
    // attempt is marked dead so an answer that lands afterwards saves nothing.
    var checkJob by remember { mutableStateOf<Job?>(null) }
    val addressFocus = remember { FocusRequester() }
    val passwordFocus = remember { FocusRequester() }
    val scope = rememberCoroutineScope()

    LaunchedEffect(Unit) {
        val saved = onLoad()
        address = saved.address
        passwordSaved = saved.passwordSet
        savedAnything = saved.address.isNotEmpty() || saved.passwordSet
    }

    // The typed password dies with this composable, and so does any check still in flight.
    fun close() {
        checkJob?.cancel()
        checkJob = null
        OpenCodeAttempt.abort()
        password = ""
        onDismiss()
    }

    fun connect() {
        if (checking || connected) return
        addressError = null
        notice = null
        checking = true
        checkJob = scope.launch {
            when (val result = onConnect(address, password)) {
                is OpenCodeConnectResult.Connected -> {
                    checking = false
                    connected = true
                    noticeOk = true
                    notice = if (result.summary.isEmpty()) "Connected." else "Connected: ${result.summary}"
                    delay(1_500)
                    close()
                }
                OpenCodeConnectResult.BadAddress -> {
                    checking = false
                    addressError = "That isn't an https address, e.g. https://example.com"
                    addressFocus.requestFocus()
                }
                OpenCodeConnectResult.MissingPassword -> {
                    checking = false
                    noticeOk = false
                    notice = "Enter the server password."
                    passwordFocus.requestFocus()
                }
                OpenCodeConnectResult.RefusedPassword -> {
                    checking = false
                    noticeOk = false
                    notice = "OpenCode refused that password."
                    passwordFocus.requestFocus()
                }
                OpenCodeConnectResult.NotOpenCode -> {
                    checking = false
                    noticeOk = false
                    notice = "That address answered, but not as OpenCode. Check the address."
                }
                is OpenCodeConnectResult.Unreachable -> {
                    checking = false
                    noticeOk = false
                    notice = "Couldn't reach ${result.host}. Check the address and that the phone is online."
                }
                is OpenCodeConnectResult.Status -> {
                    checking = false
                    noticeOk = false
                    notice = "OpenCode answered ${result.code}. Check the address."
                }
                OpenCodeConnectResult.SaveFailed -> {
                    checking = false
                    noticeOk = false
                    notice = "Couldn't save that on the phone."
                }
                OpenCodeConnectResult.Cancelled -> Unit
            }
            checkJob = null
        }
    }

    BackHandler { if (!connected) close() }

    Box(
        Modifier
            .fillMaxSize()
            // Opaque: nothing of Settings shows through (brief folio-13c).
            .background(VoidBlack)
            // Hit-testing stops here, so a tap can't reach the Settings rows underneath.
            .pointerInput(Unit) {}
            .statusBarsPadding()
            .imePadding()
            .padding(horizontal = 24.dp, vertical = 28.dp),
    ) {
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
            Text(
                "OpenCode",
                color = PrintInk,
                fontFamily = FontFamily.Serif,
                fontWeight = FontWeight.Light,
                fontSize = 26.sp,
            )
            Spacer(Modifier.height(6.dp))
            Text(
                "Your own OpenCode server. Opagent reads your sessions from it.",
                color = PrintInk.copy(alpha = 0.45f),
                fontSize = 13.sp,
            )
            Spacer(Modifier.height(26.dp))

            FormLabel("Address")
            FormField(
                label = "Address",
                value = address,
                onValueChange = {
                    address = it
                    addressError = null
                },
                placeholder = "https://your-server",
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
            Spacer(Modifier.height(20.dp))

            FormLabel("Password")
            FormField(
                label = "Password",
                value = password,
                onValueChange = { password = it },
                placeholder = if (passwordSaved) "Saved" else "Server password",
                focus = passwordFocus,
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
            if (passwordSaved) {
                Spacer(Modifier.height(6.dp))
                Text(
                    "Leave it empty to keep the saved one.",
                    color = PrintInk.copy(alpha = 0.45f),
                    fontSize = 12.sp,
                )
            }
            Spacer(Modifier.height(26.dp))

            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(22.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    if (checking) "Checking..." else "Connect",
                    color = if (checking || connected) PrintInk.copy(alpha = 0.35f) else accent,
                    fontSize = 16.sp,
                    modifier = Modifier.clickable(enabled = !checking && !connected) { connect() },
                )
                Text(
                    "Cancel",
                    color = PrintInk.copy(alpha = 0.7f),
                    fontSize = 16.sp,
                    modifier = Modifier.clickable { close() },
                )
                if (savedAnything) {
                    Text(
                        "Disconnect",
                        color = PrintInk.copy(alpha = 0.7f),
                        fontSize = 16.sp,
                        modifier = Modifier.clickable {
                            onDisconnect()
                            close()
                        },
                    )
                }
            }

            notice?.let {
                Spacer(Modifier.height(20.dp))
                Text(
                    it,
                    color = if (noticeOk) accent else PrintInk,
                    fontSize = 15.sp,
                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                )
            }
        }
    }
}

@Composable
private fun FormLabel(text: String) {
    Text(text, color = PrintInk.copy(alpha = 0.5f), fontSize = 13.sp)
    Spacer(Modifier.height(6.dp))
}

@Composable
private fun FormField(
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
                // The drawn label above is not the field's own name for TalkBack (brief folio-13c).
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
