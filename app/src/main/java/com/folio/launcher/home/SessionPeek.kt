package com.folio.launcher.home

import android.os.SystemClock
import androidx.compose.animation.core.animate
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Velocity
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.folio.launcher.data.FieldInput
import com.folio.launcher.data.PeekAnswer
import com.folio.launcher.data.PeekAnswerResult
import com.folio.launcher.data.PeekAsk
import com.folio.launcher.data.PeekAskKind
import com.folio.launcher.data.PeekFieldType
import com.folio.launcher.data.PeekFieldView
import com.folio.launcher.data.PeekFingerprint
import com.folio.launcher.data.PeekText
import com.folio.launcher.data.PeekTextChunk
import com.folio.launcher.data.SessionPeek
import com.folio.launcher.data.SessionRules
import com.folio.launcher.data.SessionState
import com.folio.launcher.ui.PrintInk
import com.folio.launcher.ui.PrintMute
import com.folio.launcher.ui.QuoteStyle
import com.folio.launcher.ui.printShadow

/** How far a drag has to travel down, in px, before it counts as a dismiss (the Ask overlay's 80). */
private const val DismissAtPx = 80f

/** How far the card follows the finger down before it lets go. */
private val CardDismissHeight = 120.dp

/** A press on the scrim this soon after the card appears is the double tap that opened it, not a dismissal. */
private const val ScrimTapGraceMs = 350L

/** How long the approve button must be held, in ms. */
private const val HoldMs = 800

private val CardShape = RoundedCornerShape(16.dp)

/**
 * The peek card (briefs folio-7, folio-8 and folio-8-fix): what one OpenCode session last said and
 * what it is asking, in the print's ink, serif and hard shadow over a dark scrim. A pending
 * question is answered here — each field by its type, Send only when every required field has a
 * valid value — and a pending permission is denied, or approved once by holding, without opening
 * the OpenCode app. Nothing is ever answered automatically, and no POST leaves the phone until
 * Send, Deny or a completed approve hold.
 *
 * Every press acts on exactly what was on screen when it began: each ask is keyed by its id, each
 * gesture detector by that id too, and the press captures a fingerprint of the shown ask that the
 * client re-checks before it sends. A list shift under a coming-down finger restarts the grace.
 *
 * It dismisses by dragging down, on the scrim or on the card itself, by tapping the scrim outside
 * it, and by Back or Home (the caller's). A downward drag on the card moves it once its text is at
 * its top: the stock nested-scroll connection takes that drag before the card's own scroll does, so
 * with the text scrolled down the same drag scrolls up first, and an upward drag is the scroll's.
 * Past [CardDismissHeight] the card goes; short of it, it settles back.
 *
 * Presses on the card are the card's: its tap detector consumes the down, so the scrim's tap and
 * drag never see a press that started on the card. A scrim tap in the first [ScrimTapGraceMs]
 * after the card appears is ignored: the second tap of a double tap on a capsule lands there, and
 * must not close the card the first tap opened. The same grace, restarted whenever the asks change,
 * guards every answer control, so that second tap can never land on Send, Deny or the hold.
 * Controls act only while [live] (the card is the open one, not the one fading out).
 */
@Composable
fun SessionPeekCard(
    peek: SessionPeek,
    onDismiss: () -> Unit,
    onOpenApp: (String) -> Unit,
    live: Boolean = true,
    onSendAnswer: (String, String, Map<Int, FieldInput>) -> Unit = { _, _, _ -> },
    onDenyPermission: (String, String) -> Unit = { _, _ -> },
    onApprovePermission: (String, String) -> Unit = { _, _ -> },
) {
    val shadow = printShadow()
    val dismissNow = rememberUpdatedState(onDismiss)
    val openedAt = remember(peek.openId) { SystemClock.uptimeMillis() }
    // A list shift, or any change to what an ask shows, puts a different press under a finger
    // already coming down: the grace starts over. The key covers each ask's fingerprint, not just
    // its id (folio-8b note 4). The state object is the card's (one per open), so a gesture detector
    // holding it reads the current value at touch-down, not the one it was composed with.
    val askKeys = peek.asks.joinToString("\u0000") { ask -> ask.id + '\u0001' + PeekFingerprint.of(ask) }
    val graceAt = remember(peek.openId) { mutableLongStateOf(SystemClock.uptimeMillis()) }
    LaunchedEffect(askKeys) { graceAt.longValue = SystemClock.uptimeMillis() }
    val scroll = rememberScrollState()
    var pull by remember(peek.openId) { mutableFloatStateOf(0f) }
    val dismissPx = with(LocalDensity.current) { CardDismissHeight.toPx() }
    // A press whose own event time is inside the grace can't act: the double tap that opened the
    // card. The time is the event's (`down.uptimeMillis`), never the handling time (note 4).
    val armed = { atMs: Long -> live && atMs - graceAt.longValue >= ScrimTapGraceMs }
    val connection = remember(scroll, dismissPx, peek.openId) {
        object : NestedScrollConnection {
            override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
                // Downward with the text at its top: the card follows the finger, not the scroll.
                if (available.y <= 0f || scroll.value > 0) return Offset.Zero
                pull = (pull + available.y).coerceIn(0f, dismissPx * 1.5f)
                return Offset(0f, available.y)
            }

            override suspend fun onPreFling(available: Velocity): Velocity {
                if (pull <= 0f) return Velocity.Zero
                if (pull > dismissPx) dismissNow.value() else animate(pull, 0f) { value, _ -> pull = value }
                return Velocity(0f, available.y)
            }
        }
    }
    Box(
        Modifier
            .fillMaxSize()
            .background(Color.Black.copy(alpha = 0.90f))
            .pointerInput(Unit) {
                detectTapGestures(
                    onTap = {
                        if (SystemClock.uptimeMillis() - openedAt >= ScrimTapGraceMs) dismissNow.value()
                    },
                )
            }
            .pointerInput(Unit) {
                var total = 0f
                detectVerticalDragGestures(
                    // Each drag on its own: small nudges must not add up to a dismiss.
                    onDragStart = { total = 0f },
                    onDragEnd = { if (total > DismissAtPx) dismissNow.value() },
                    onVerticalDrag = { _, dy -> total += dy },
                )
            }
            .windowInsetsPadding(WindowInsets.safeDrawing)
            .padding(horizontal = 18.dp, vertical = 16.dp),
    ) {
        BoxWithConstraints(Modifier.fillMaxSize()) {
            val cardMaxHeight = maxHeight * 0.82f
            Column(
                modifier = Modifier
                    .align(Alignment.Center)
                    .widthIn(max = 360.dp)
                    .heightIn(max = cardMaxHeight)
                    .clip(CardShape)
                    .graphicsLayer {
                        translationY = pull
                        alpha = 1f - (pull / (dismissPx * 3f)).coerceIn(0f, 0.35f)
                    }
                    .background(Color.Black.copy(alpha = 0.62f))
                    .border(1.dp, PrintInk.copy(alpha = 0.14f), CardShape)
                    // The card's own press: consumed here, so the scrim's dismiss never fires on it.
                    .pointerInput(Unit) { detectTapGestures { } }
                    .nestedScroll(connection)
                    .verticalScroll(scroll)
                    .padding(horizontal = 20.dp, vertical = 18.dp),
            ) {
                val ageMs = SessionRules.ageMs(peek.readAtMs, peek.sinceMs)
                Text(
                    text = peek.title,
                    style = QuoteStyle.copy(shadow = shadow, fontSize = 19.sp, lineHeight = 25.sp),
                    color = PrintInk,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.semantics { heading() },
                )
                Spacer(Modifier.height(4.dp))
                Text(
                    text = metaLine(peek, ageMs),
                    style = MetaStyle.copy(shadow = shadow),
                    color = PrintInk.copy(alpha = 0.62f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )

                // The last answer's line, once: it says what happened, never what was typed. It
                // stays even when the refresh has already taken the ask off the card (note 8).
                peek.notice?.let { notice ->
                    Spacer(Modifier.height(8.dp))
                    Text(notice.text, style = NoteStyle, color = PrintInk.copy(alpha = 0.82f))
                }

                // What it is asking: only while the row still needs you (the board is the truth).
                if (peek.state == SessionState.NeedsYou) {
                    if (peek.asks.isNotEmpty()) {
                        Spacer(Modifier.height(14.dp))
                        for (ask in peek.asks) {
                            key(ask.id) {
                                AskBlock(
                                    ask = ask,
                                    shadow = shadow,
                                    live = live,
                                    busy = peek.sendingId.isNotEmpty() || peek.awaitingRefresh,
                                    sending = peek.sendingId == ask.id,
                                    armed = armed,
                                    onSend = onSendAnswer,
                                    onDeny = onDenyPermission,
                                    onApprove = onApprovePermission,
                                )
                            }
                            Spacer(Modifier.height(10.dp))
                        }
                    } else if (peek.asksFailed) {
                        Spacer(Modifier.height(10.dp))
                        Text("Couldn't read what it is asking.", style = NoteStyle, color = PrintMute)
                    }
                }

                Spacer(Modifier.height(12.dp))
                Box(
                    Modifier
                        .fillMaxWidth()
                        .height(1.dp)
                        .background(PrintInk.copy(alpha = 0.14f)),
                )
                Spacer(Modifier.height(12.dp))
                // The three GETs are judged on their own: the asks above can be here while this
                // line says the message couldn't be read, and the other way round.
                if (peek.saidFailed) {
                    Text("Couldn't read what it last said.", style = NoteStyle, color = PrintMute)
                } else {
                    Text(
                        text = peek.said.ifEmpty { PeekText.NOTHING_SAID },
                        style = QuoteStyle.copy(shadow = shadow),
                        color = PrintInk,
                    )
                }

                if (peek.loading) {
                    Spacer(Modifier.height(10.dp))
                    Text("Reading…", style = NoteStyle, color = PrintMute)
                }
                if (peek.failed) {
                    Spacer(Modifier.height(10.dp))
                    Text("Couldn't read that session.", style = NoteStyle, color = PrintInk.copy(alpha = 0.72f))
                }

                if (peek.openInstalled) {
                    Spacer(Modifier.height(18.dp))
                    Row {
                        Text(
                            text = "Open in OpenCode",
                            style = ButtonStyle.copy(shadow = shadow),
                            color = PrintInk,
                            modifier = Modifier
                                .clip(RoundedCornerShape(20.dp))
                                .background(Color.White.copy(alpha = 0.10f))
                                .clickable(role = Role.Button) { onOpenApp(peek.openId) }
                                .padding(horizontal = 16.dp, vertical = 10.dp),
                        )
                    }
                }
            }
        }
    }
}

/** "<project> · <state> · <age>", the project segment left out when the directory isn't known yet. */
private fun metaLine(peek: SessionPeek, ageMs: Long): String {
    val parts = ArrayList<String>(3)
    if (peek.project.isNotEmpty()) parts += peek.project
    parts += stateWord(peek.state)
    parts += ageLabel(ageMs)
    return parts.joinToString(" · ")
}

/**
 * One ask and its controls (briefs folio-8 and folio-8-fix). A question draws each field by type
 * and a Send that is enabled only when the pure builder would send a valid answer; a permission
 * keeps its whole action, resources and message, with Deny and a hold-to-approve-once only when
 * every line of it is shown. Any ask the card can't answer faithfully (hidden fields, `when`,
 * `external`, a number, an unknown shape) shows its fields read-only and the line "Answer this one
 * in OpenCode."
 */
@Composable
private fun AskBlock(
    ask: PeekAsk,
    shadow: Shadow,
    live: Boolean,
    busy: Boolean,
    sending: Boolean,
    armed: (Long) -> Boolean,
    onSend: (String, String, Map<Int, FieldInput>) -> Unit,
    onDeny: (String, String) -> Unit,
    onApprove: (String, String) -> Unit,
) {
    // The ask this block shows right now: a press reads it at touch-down, never a stale closure.
    val current = rememberUpdatedState(ask)
    Text(
        text = ask.title,
        style = QuoteStyle.copy(shadow = shadow, fontSize = 15.sp, lineHeight = 21.sp),
        color = PrintInk,
    )
    when (ask.kind) {
        PeekAskKind.Question -> QuestionAsk(current, shadow, live && !busy, sending, armed, onSend)
        PeekAskKind.Permission -> PermissionAsk(current, shadow, live && !busy, sending, armed, onDeny, onApprove)
    }
}

@Composable
private fun QuestionAsk(
    ask: State<PeekAsk>,
    shadow: Shadow,
    enabled: Boolean,
    sending: Boolean,
    armed: (Long) -> Boolean,
    onSend: (String, String, Map<Int, FieldInput>) -> Unit,
) {
    val shown = ask.value.display()
    if (!shown.answerable) {
        // A form Folio doesn't fully understand, or one it had to cap: its text, but no way to
        // answer it wrong.
        for (view in shown.fields) ReadOnlyField(view, shadow)
        Spacer(Modifier.height(8.dp))
        Text("Answer this one in OpenCode.", style = NoteStyle, color = PrintMute)
        return
    }
    val inputs = remember(shown.id) { mutableStateMapOf<Int, FieldInput>() }
    shown.fields.forEachIndexed { index, view ->
        QuestionField(
            field = view,
            input = inputs[index] ?: FieldInput(),
            enabled = enabled,
            shadow = shadow,
            onChange = { inputs[index] = it },
        )
    }
    val ready = PeekAnswer.build(shown.fields.map { it.field }, inputs) is PeekAnswerResult.Ready
    Spacer(Modifier.height(10.dp))
    if (sending) {
        Text("Sending…", style = NoteStyle, color = PrintMute)
    } else {
        PressChip("Send", enabled && ready, ask, armed) { id, fingerprint ->
            onSend(id, fingerprint, inputs.toMap())
        }
    }
}

@Composable
private fun PermissionAsk(
    ask: State<PeekAsk>,
    shadow: Shadow,
    enabled: Boolean,
    sending: Boolean,
    armed: (Long) -> Boolean,
    onDeny: (String, String) -> Unit,
    onApprove: (String, String) -> Unit,
) {
    val shown = ask.value.display()
    // The command or path is shown whole: monospace, wrapped, never ellipsised.
    if (shown.resources.text.isNotEmpty()) {
        Spacer(Modifier.height(6.dp))
        CappedBlock(shown.resources, MonoStyle, PrintInk.copy(alpha = 0.9f))
    }
    if (shown.message.text.isNotEmpty()) {
        Spacer(Modifier.height(6.dp))
        CappedBlock(shown.message, MonoStyle, PrintInk.copy(alpha = 0.82f))
    }
    if (!shown.answerable) {
        // No id to answer: the text only, as 2.5.6 showed it.
        return
    }
    Spacer(Modifier.height(10.dp))
    if (sending) {
        Text("Sending…", style = NoteStyle, color = PrintMute)
        return
    }
    // Approving is only offered when the whole request is on screen (note 5): a capped or reduced
    // one could hide a line of the command, so it can be denied here and approved nowhere else.
    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        PressChip("Deny", enabled, ask, armed) { id, fingerprint -> onDeny(id, fingerprint) }
        if (shown.approvable) {
            HoldChip("Hold to approve once", enabled, ask, armed) { id, fingerprint -> onApprove(id, fingerprint) }
        }
    }
    if (!shown.approvable) {
        Spacer(Modifier.height(8.dp))
        Text("Open it in OpenCode to approve.", style = NoteStyle, color = PrintMute)
    }
}

/** One field of a question, drawn by its type; the input is the card's, keyed by field index. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun QuestionField(
    field: PeekFieldView,
    input: FieldInput,
    enabled: Boolean,
    shadow: Shadow,
    onChange: (FieldInput) -> Unit,
) {
    val model = field.field
    Spacer(Modifier.height(8.dp))
    Text(model.title, style = FieldStyle.copy(shadow = shadow), color = PrintInk)
    if (field.description.text.isNotEmpty()) {
        Spacer(Modifier.height(2.dp))
        CappedBlock(field.description, BodyStyle, PrintInk.copy(alpha = 0.72f))
    }
    when (model.type) {
        PeekFieldType.Boolean -> {
            Spacer(Modifier.height(4.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Chip("Yes", enabled = enabled, fill = if (input.flag == true) ChipOn else null) {
                    onChange(input.copy(flag = true))
                }
                Chip("No", enabled = enabled, fill = if (input.flag == false) ChipOn else null) {
                    onChange(input.copy(flag = false))
                }
            }
        }
        PeekFieldType.Multiselect -> {
            if (model.options.isNotEmpty()) {
                Spacer(Modifier.height(4.dp))
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    for (option in model.options) {
                        val on = option.value in input.picked
                        Chip(option.label, enabled = enabled, fill = if (on) ChipOn else null) {
                            val picked = if (on) input.picked - option.value else input.picked + option.value
                            onChange(input.copy(picked = picked))
                        }
                    }
                    // A typed custom value is one more chosen answer, shown as its own chip.
                    if (model.custom && input.text.isNotBlank()) {
                        Chip(input.text.trim(), enabled = enabled, fill = ChipOn) {
                            onChange(input.copy(text = ""))
                        }
                    }
                }
            }
            if (model.custom) {
                Spacer(Modifier.height(6.dp))
                AnswerField(
                    value = input.text,
                    enabled = enabled,
                    placeholder = "Another answer",
                    onChange = { onChange(input.copy(text = it)) },
                )
            }
        }
        PeekFieldType.Text -> {
            if (model.options.isNotEmpty()) {
                Spacer(Modifier.height(4.dp))
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    for (option in model.options) {
                        val on = option.value in input.picked
                        Chip(option.label, enabled = enabled, fill = if (on) ChipOn else null) {
                            // One choice: picking clears any typed text, and picking again clears it.
                            onChange(FieldInput(picked = if (on) emptyList() else listOf(option.value)))
                        }
                    }
                }
            }
            if (model.options.isEmpty() || model.custom) {
                Spacer(Modifier.height(6.dp))
                AnswerField(
                    value = input.text,
                    enabled = enabled,
                    placeholder = if (model.options.isEmpty()) "Your answer" else "Another answer",
                    // Typing clears the chosen option, so the two can never disagree.
                    onChange = { onChange(FieldInput(text = it)) },
                )
            }
        }
    }
}

/** What an unsupported form's field reads as: its title, description and option labels, no control. */
@Composable
private fun ReadOnlyField(field: PeekFieldView, shadow: Shadow) {
    Spacer(Modifier.height(8.dp))
    Text(field.field.title, style = FieldStyle.copy(shadow = shadow), color = PrintInk)
    if (field.description.text.isNotEmpty()) {
        Spacer(Modifier.height(2.dp))
        CappedBlock(field.description, BodyStyle, PrintInk.copy(alpha = 0.72f))
    }
    if (field.field.options.isNotEmpty()) {
        Spacer(Modifier.height(3.dp))
        CappedBlock(
            field.field.options.joinToString("\n") { "· ${it.label}" },
            BodyStyle,
            PrintInk.copy(alpha = 0.86f),
        )
    }
}

/** The free-text box; empty shows its [placeholder], and [enabled] false makes it read-only. */
@Composable
private fun AnswerField(
    value: String,
    enabled: Boolean,
    placeholder: String,
    onChange: (String) -> Unit,
) {
    BasicTextField(
        value = value,
        onValueChange = onChange,
        modifier = Modifier.fillMaxWidth(),
        enabled = enabled,
        singleLine = true,
        textStyle = TextStyle(color = PrintInk, fontSize = 15.sp),
        cursorBrush = SolidColor(PrintInk),
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Text, imeAction = ImeAction.Done),
        decorationBox = { inner ->
            Box(
                Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(10.dp))
                    .background(Color.White.copy(alpha = if (enabled) 0.08f else 0.04f))
                    .padding(horizontal = 10.dp, vertical = 9.dp),
            ) {
                if (value.isEmpty()) {
                    Text(placeholder, color = PrintInk.copy(alpha = 0.32f), fontSize = 15.sp)
                }
                inner()
            }
        },
    )
}

/** A plain chip: field input (options, Yes/No), with no server action of its own. */
@Composable
private fun Chip(label: String, enabled: Boolean, fill: Color? = null, onClick: () -> Unit) {
    Text(
        text = label,
        style = ButtonStyle.copy(shadow = printShadow()),
        color = if (enabled) PrintInk else PrintInk.copy(alpha = 0.38f),
        modifier = Modifier
            .clip(RoundedCornerShape(20.dp))
            .background(if (enabled) (fill ?: Color.White.copy(alpha = 0.12f)) else Color.White.copy(alpha = 0.05f))
            .then(
                if (enabled) {
                    Modifier.clickable(role = Role.Button, onClick = onClick)
                } else {
                    Modifier
                },
            )
            .padding(horizontal = 16.dp, vertical = 10.dp),
    )
}

/**
 * A press that sends (brief folio-8-fix notes 1 and 4): it acts on the ask as it was at touch-down
 * — its id and the fingerprint of what was shown — and only when the down fell outside the grace.
 * The physical tap is decided from pointer events, so a click delivered late never acts; TalkBack
 * and a keyboard get the same action through semantics. A drag past touch slop or off the chip is
 * not a press, and the movement is left to the card's scroll.
 */
@Composable
private fun PressChip(
    label: String,
    enabled: Boolean,
    ask: State<PeekAsk>,
    armed: (Long) -> Boolean,
    onPress: (String, String) -> Unit,
) {
    val shape = RoundedCornerShape(20.dp)
    Text(
        text = label,
        style = ButtonStyle.copy(shadow = printShadow()),
        color = if (enabled) PrintInk else PrintInk.copy(alpha = 0.38f),
        modifier = Modifier
            .clip(shape)
            .background(if (enabled) Color.White.copy(alpha = 0.12f) else Color.White.copy(alpha = 0.05f))
            .semantics {
                if (enabled) {
                    role = Role.Button
                    // Accessibility is the same press: the same grace, read at the click's time,
                    // and the same in-flight guard in the ViewModel (folio-8b note 4).
                    onClick(label = label) {
                        if (armed(SystemClock.uptimeMillis())) {
                            val shown = ask.value.display()
                            onPress(shown.id, PeekFingerprint.of(shown))
                        }
                        true
                    }
                }
            }
            .pointerInput(enabled, ask.value.id) {
                if (!enabled) return@pointerInput
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    if (!armed(down.uptimeMillis)) return@awaitEachGesture
                    val pressed = ask.value.display().let { it.id to PeekFingerprint.of(it) }
                    val bounds = { position: Offset ->
                        position.x in 0f..size.width.toFloat() && position.y in 0f..size.height.toFloat()
                    }
                    var inside = bounds(down.position)
                    var cancelled = false
                    while (true) {
                        val event = awaitPointerEvent()
                        val change = event.changes.firstOrNull { it.id == down.id } ?: break
                        if (change.isConsumed) {
                            cancelled = true
                            break
                        }
                        inside = bounds(change.position)
                        if (!inside || (change.position - down.position).getDistance() > viewConfiguration.touchSlop) {
                            cancelled = true
                            break
                        }
                        if (!change.pressed) {
                            if (!cancelled) onPress(pressed.first, pressed.second)
                            break
                        }
                    }
                }
            }
            .padding(horizontal = 16.dp, vertical = 10.dp),
    )
}

/**
 * Hold to approve once (briefs folio-8-fix note 2 and folio-8b notes 2/4): decided only from
 * pointer events and their uptime — a down inside the chip and outside the grace, then an up
 * inside it at least [HoldMs] later. A tap does nothing; leaving the chip, any historical sample
 * past touch slop or outside it, a consumed change or a cancel ends this gesture for good. The fill
 * is cosmetic, drawn from the frame clock, and never decides anything. It has no click semantics at
 * all: TalkBack's double-tap and a keyboard can't approve.
 */
@Composable
private fun HoldChip(
    label: String,
    enabled: Boolean,
    ask: State<PeekAsk>,
    armed: (Long) -> Boolean,
    onHold: (String, String) -> Unit,
) {
    var startedAt by remember { mutableStateOf<Long?>(null) }
    var progress by remember { mutableFloatStateOf(0f) }
    val shape = RoundedCornerShape(20.dp)
    LaunchedEffect(startedAt) {
        val start = startedAt
        if (start == null) {
            progress = 0f
            return@LaunchedEffect
        }
        // Frame time, not an animation spec: with animations off the fill still follows real time.
        while (true) {
            withFrameNanos { frame ->
                progress = ((frame / 1_000_000L - start).toFloat() / HoldMs.toFloat()).coerceIn(0f, 1f)
            }
        }
    }
    Text(
        text = label,
        style = ButtonStyle.copy(shadow = printShadow()),
        color = if (enabled) PrintInk else PrintInk.copy(alpha = 0.38f),
        modifier = Modifier
            .clip(shape)
            .background(if (enabled) Color.White.copy(alpha = 0.12f) else Color.White.copy(alpha = 0.05f))
            .drawBehind {
                if (progress > 0f) drawRect(color = ChipOn, size = Size(size.width * progress, size.height))
            }
            // No onClick: holding is the only way, and it can't be reached by a double-tap.
            .semantics { contentDescription = "Hold to approve; or open in OpenCode" }
            .pointerInput(enabled, ask.value.id) {
                if (!enabled) return@pointerInput
                awaitEachGesture {
                    // Only a down that nothing else took, and that landed inside the chip itself.
                    val down = awaitFirstDown(requireUnconsumed = true)
                    if (!armed(down.uptimeMillis)) return@awaitEachGesture
                    val bounds = { position: Offset ->
                        position.x in 0f..size.width.toFloat() && position.y in 0f..size.height.toFloat()
                    }
                    if (!bounds(down.position)) return@awaitEachGesture
                    val pressed = ask.value.display().let { it.id to PeekFingerprint.of(it) }
                    val start = down.uptimeMillis
                    startedAt = start
                    var inside = true
                    var cancelled = false
                    var upAt = 0L
                    while (true) {
                        val event = awaitPointerEvent()
                        val change = event.changes.firstOrNull { it.id == down.id }
                        if (change == null || change.isConsumed) {
                            cancelled = true
                            break
                        }
                        // Every sample, historical included, must stay inside and within slop.
                        var left = false
                        for (sample in change.historical) {
                            val position = sample.position
                            if (!bounds(position) ||
                                (position - down.position).getDistance() > viewConfiguration.touchSlop
                            ) {
                                left = true
                                break
                            }
                        }
                        if (!left) {
                            val position = change.position
                            if (!bounds(position) ||
                                (position - down.position).getDistance() > viewConfiguration.touchSlop
                            ) {
                                left = true
                            }
                        }
                        if (left) {
                            cancelled = true
                            inside = false
                            break
                        }
                        if (!change.pressed) {
                            upAt = change.uptimeMillis
                            break
                        }
                    }
                    startedAt = null
                    if (!cancelled && inside && upAt - start >= HoldMs) onHold(pressed.first, pressed.second)
                }
            }
            .padding(horizontal = 16.dp, vertical = 10.dp),
    )
}

/** The fill of a chosen chip and of the hold, over the print: white, never a hue of its own. */
private val ChipOn = Color.White.copy(alpha = 0.24f)

/** One ask's block, capped by the pure shaping: a whole diff can't fill the card. */
@Composable
private fun CappedBlock(chunk: PeekTextChunk, style: TextStyle, color: Color) {
    Text(chunk.text, style = style, color = color)
    if (chunk.more) {
        Spacer(Modifier.height(4.dp))
        Text(PeekText.MORE_IN_OPENCODE, style = NoteStyle, color = PrintMute)
    }
}

/** A block that isn't part of an ask's answer (a read-only option list): capped here, never hashed. */
@Composable
private fun CappedBlock(text: String, style: TextStyle, color: Color) {
    CappedBlock(PeekText.capAsk(text), style, color)
}

private val MetaStyle = TextStyle(
    fontFamily = FontFamily.SansSerif,
    fontWeight = FontWeight.Normal,
    fontSize = 12.sp,
    letterSpacing = 0.8.sp,
)

private val FieldStyle = TextStyle(
    fontFamily = FontFamily.SansSerif,
    fontWeight = FontWeight.Medium,
    fontSize = 13.sp,
)

private val BodyStyle = TextStyle(
    fontFamily = FontFamily.SansSerif,
    fontWeight = FontWeight.Normal,
    fontSize = 13.sp,
    lineHeight = 18.sp,
)

private val MonoStyle = TextStyle(
    fontFamily = FontFamily.Monospace,
    fontWeight = FontWeight.Normal,
    fontSize = 12.5.sp,
    lineHeight = 17.sp,
)

private val NoteStyle = TextStyle(
    fontFamily = FontFamily.SansSerif,
    fontWeight = FontWeight.Normal,
    fontSize = 12.sp,
)

private val ButtonStyle = TextStyle(
    fontFamily = FontFamily.SansSerif,
    fontWeight = FontWeight.Medium,
    fontSize = 14.sp,
    letterSpacing = 0.4.sp,
)
