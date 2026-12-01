package com.folio.launcher.search

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.folio.launcher.data.AskProject
import com.folio.launcher.ui.PrintInk

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun AskOverlay(
    visible: Boolean,
    aiLabel: String,
    query: String,
    onQueryChange: (String) -> Unit,
    suggestions: List<Pair<String, String>>,
    accent: Color,
    onAsk: (String) -> Unit,
    onDismiss: () -> Unit,
    /** Ask with OpenCode (brief folio-9): on only when it is chosen, connected, and the board is Ok. */
    openCode: Boolean = false,
    /** The projects a new session can start in, newest first. */
    projects: List<AskProject> = emptyList(),
    /** A Send is on its way. */
    sending: Boolean = false,
    /** The Send has started a session: the overlay is done until it closes (brief folio-9b). */
    finished: Boolean = false,
    /** What the last Send did, as one line. */
    note: String = "",
    /** Send with the typed text, in the picked project's directory. */
    onSend: (String, String) -> Unit = { _, _ -> },
) {
    AnimatedVisibility(
        visible = visible,
        enter = fadeIn(tween(180)) + slideInVertically(tween(280)) { -it / 14 },
        exit = fadeOut(tween(140)) + slideOutVertically(tween(180)) { -it / 18 },
    ) {
        val focus = remember { FocusRequester() }
        val ready = aiLabel.isNotEmpty()
        LaunchedEffect(visible, ready) {
            if (visible && ready) focus.requestFocus()
        }
        // The default is fixed when the overlay opens, and an explicit pick is never swapped for
        // another project: if either drops out of the list, Send waits for a tap (brief folio-9b).
        val initial = remember(visible) { projects.firstOrNull()?.directory }
        var picked by remember(visible) { mutableStateOf<String?>(null) }
        val chosen = picked ?: initial
        val project = chosen?.let { dir -> projects.firstOrNull { it.directory == dir } }
        val dropped = picked != null && project == null
        val typed = query.trim()
        val canSend = openCode && project != null && typed.isNotEmpty() && !sending && !finished
        Box(
            Modifier
                .fillMaxSize()
                .background(Color.Black.copy(alpha = 0.90f))
                .pointerInput(Unit) {
                    var total = 0f
                    detectVerticalDragGestures(
                        // Each drag on its own: small nudges must not add up to a dismiss.
                        onDragStart = { total = 0f },
                        onDragEnd = { if (total > 80f) onDismiss() },
                        onVerticalDrag = { _, dy -> total += dy },
                    )
                }
                .windowInsetsPadding(WindowInsets.safeDrawing)
                .imePadding()
                .padding(horizontal = 22.dp, vertical = 18.dp),
        ) {
            Column(Modifier.fillMaxSize()) {
                Text(
                    if (ready) aiLabel else "Ask",
                    color = PrintInk.copy(alpha = 0.5f),
                    fontFamily = FontFamily.Serif,
                    fontWeight = FontWeight.Light,
                    fontSize = 28.sp,
                )
                Spacer(Modifier.height(18.dp))
                if (!ready) {
                    Text(
                        "Install Grok, ChatGPT, Gemini, Claude or OpenCode, then pick it in Settings.",
                        color = PrintInk.copy(alpha = 0.55f),
                        fontSize = 16.sp,
                    )
                } else {
                    BasicTextField(
                        value = query,
                        onValueChange = onQueryChange,
                        modifier = Modifier
                            .fillMaxWidth()
                            .focusRequester(focus),
                        singleLine = true,
                        // A started session is done: nothing more can be typed into it.
                        readOnly = finished,
                        cursorBrush = SolidColor(accent),
                        textStyle = TextStyle(
                            color = PrintInk,
                            fontSize = 20.sp,
                            fontWeight = FontWeight.Light,
                        ),
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Go),
                        keyboardActions = KeyboardActions(
                            // In OpenCode mode Go only ever means Send, and does nothing when Send
                            // is disabled; otherwise it is today's launch (brief folio-9b).
                            onGo = {
                                if (openCode) {
                                    if (canSend) project?.let { onSend(typed, it.directory) }
                                } else {
                                    onAsk(query)
                                }
                            },
                        ),
                        decorationBox = { inner ->
                            Box {
                                if (query.isEmpty()) {
                                    Text(
                                        "Ask $aiLabel",
                                        color = PrintInk.copy(alpha = 0.32f),
                                        fontSize = 20.sp,
                                        fontWeight = FontWeight.Light,
                                    )
                                }
                                inner()
                            }
                        },
                    )
                    Spacer(Modifier.height(8.dp))
                    Box(Modifier.fillMaxWidth().height(1.dp).background(accent.copy(alpha = 0.4f)))
                    // Ask with OpenCode (brief folio-9): the projects a new session can start in.
                    if (openCode) {
                        Spacer(Modifier.height(16.dp))
                        if (projects.isEmpty()) {
                            Text(
                                "Open OpenCode to start a session.",
                                color = PrintInk.copy(alpha = 0.55f),
                                fontSize = 15.sp,
                            )
                        } else {
                            Text(
                                "Start in",
                                color = PrintInk.copy(alpha = 0.45f),
                                fontSize = 13.sp,
                            )
                            Spacer(Modifier.height(8.dp))
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                projects.forEach { offered ->
                                    val on = offered.directory == project?.directory
                                    Text(
                                        text = offered.label,
                                        color = PrintInk.copy(alpha = if (on) 1f else 0.78f),
                                        fontSize = 14.sp,
                                        modifier = Modifier
                                            .clip(RoundedCornerShape(20.dp))
                                            .background(
                                                if (on) accent.copy(alpha = 0.30f) else Color.White.copy(alpha = 0.10f),
                                            )
                                            .clickable(enabled = !finished) { picked = offered.directory }
                                            .padding(horizontal = 14.dp, vertical = 9.dp),
                                    )
                                }
                            }
                        }
                    }
                    // The pick dropped out of the list (a board tick): no silent swap, just say so —
                    // even when it was the last chip and no projects are left (brief folio-9c note 2).
                    if (openCode && dropped) {
                        Spacer(Modifier.height(12.dp))
                        Text(
                            "Pick a project again.",
                            color = PrintInk.copy(alpha = 0.62f),
                            fontSize = 14.sp,
                        )
                    } else if (openCode && projects.isNotEmpty() && project == null) {
                        Spacer(Modifier.height(12.dp))
                        Text(
                            "Pick a project.",
                            color = PrintInk.copy(alpha = 0.62f),
                            fontSize = 14.sp,
                        )
                    }
                    if (note.isNotEmpty()) {
                        Spacer(Modifier.height(14.dp))
                        Text(
                            note,
                            color = PrintInk.copy(alpha = 0.88f),
                            fontSize = 15.sp,
                        )
                    }
                    Spacer(Modifier.height(18.dp))
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        suggestions.forEach { (label, prompt) ->
                            Text(
                                text = label,
                                color = PrintInk.copy(alpha = 0.88f),
                                fontSize = 14.sp,
                                modifier = Modifier
                                    .clip(RoundedCornerShape(20.dp))
                                    .background(Color.White.copy(alpha = 0.12f))
                                    .clickable { onAsk(prompt) }
                                    .padding(horizontal = 14.dp, vertical = 9.dp),
                            )
                        }
                    }
                }
                Spacer(Modifier.weight(1f))
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (!finished && openCode && projects.isNotEmpty()) {
                        Text(
                            if (sending) "Sending…" else "Send",
                            color = accent.copy(alpha = if (canSend) 0.92f else 0.32f),
                            fontSize = 16.sp,
                            modifier = Modifier
                                .clip(RoundedCornerShape(18.dp))
                                .clickable(enabled = canSend) { project?.let { onSend(typed, it.directory) } }
                                .padding(horizontal = 14.dp, vertical = 8.dp),
                        )
                        Spacer(Modifier.width(12.dp))
                    }
                    Text(
                        "Cancel",
                        color = accent.copy(alpha = 0.92f),
                        fontSize = 16.sp,
                        modifier = Modifier.clickable(onClick = onDismiss),
                    )
                }
            }
        }
    }
}
