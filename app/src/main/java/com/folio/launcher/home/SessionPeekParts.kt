package com.folio.launcher.home

import android.os.SystemClock
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import com.folio.launcher.data.FieldInput
import com.folio.launcher.data.FolioBuzz
import com.folio.launcher.data.PeekAsk
import com.folio.launcher.data.PeekAskKind
import com.folio.launcher.data.PeekDisplay
import com.folio.launcher.data.PeekFieldType
import com.folio.launcher.data.PeekFieldView
import com.folio.launcher.data.PeekFingerprint
import com.folio.launcher.data.PeekNeeds
import com.folio.launcher.data.PeekText
import com.folio.launcher.data.PeekTextChunk
import com.folio.launcher.data.ReportDone
import com.folio.launcher.data.SessionSignal
import com.folio.launcher.data.peekFieldIdentity
import com.folio.launcher.ui.DocketAskTitleStyle
import com.folio.launcher.ui.DocketButtonStyle
import com.folio.launcher.ui.DocketLabelStyle
import com.folio.launcher.ui.DocketMetaStyle
import com.folio.launcher.ui.DocketMonoStyle
import com.folio.launcher.ui.DocketOptionStyle
import com.folio.launcher.ui.DocketSmallStyle
import com.folio.launcher.ui.PassFail
import com.folio.launcher.ui.PassOrange
import com.folio.launcher.ui.PrintInk
import com.folio.launcher.ui.PrintMute
import com.folio.launcher.ui.VoidBlack

/** How long the approve slab must be held, in ms. */
private const val HoldMs = 800

/**
 * Tactile tension curve for 800 ms holds: rises briskly through the first half, slows with
 * mechanical resistance near the detent, then snaps to 1.0 at full hold.
 */
private fun tensionProgress(linear: Float): Float {
    val t = linear.coerceIn(0f, 1f)
    return when {
        t >= 1f -> 1f
        t <= 0.55f -> (t / 0.55f) * 0.72f
        else -> 0.72f + ((t - 0.55f) / 0.45f) * 0.22f
    }
}

/** The rows' corner: paper's, a shade softer than a chip's pill. */
private val RowShape = RoundedCornerShape(10.dp)

/** The fill of a chosen option row and of the hold, over the paper: ink, never a hue of its own. */
private val ChosenInk = PrintInk

/**
 * What one press captured at touch-down (brief pk-1f note 2): the ask exactly as it was shown, the
 * answer it would send, and the inputs that answer was built from. A slab builds this at its down,
 * so a second finger changing a pick while the first is held can't change what is sent; the release
 * compares the inputs with this snapshot and sends nothing if they moved.
 */
internal class PressSnapshot(
    val display: PeekDisplay,
    val answers: Map<Int, FieldInput> = emptyMap(),
    /** The form's inputs, by question identity, as they were when the answer was built. */
    val inputs: Map<String, FieldInput> = emptyMap(),
)

/**
 * One ask's state while the docket is open (brief pk-1): a pick per question identity, so the 5 s
 * refresh keeps it (folio-16f §2), and where each question sits, read at tap time to bring one into
 * view. Plain values written from layout, so measuring never asks for a recomposition.
 */
internal class AskFormState {
    val inputs = mutableStateMapOf<String, FieldInput>()
    val where = mutableMapOf<Int, Pair<Float, Float>>()

    /** The end of this ask's request in the sheet's content: where "Read it first" scrolls to. */
    var requestBottom by mutableFloatStateOf(0f)

    /** The request's own height in the sheet's content; zero until it has been measured. */
    var requestHeight by mutableFloatStateOf(0f)

    /** Each question's text box, in the sheet's content: where the keyboard's field is revealed. */
    val editor = mutableMapOf<Int, Pair<Float, Float>>()

    /**
     * The whole request (its action, resources and message) has been inside the sheet's scroll
     * window at least once since the ask last changed (brief pk-1f note 1). Only then may the
     * approve slab act; until then it reads "Read it first".
     */
    var read by mutableStateOf(false)
}

/**
 * One ask and its words (briefs folio-8, folio-16, pk-1 and pk-1f). A question draws each field as
 * its own block — its number and tick, its header in ink, then its options as full-width rows (a
 * multi-select shows square marks, one choice round ones), a full-width box for a typed answer, Yes
 * and No as two rows. A permission keeps its whole action, resources and message in Monospace. Any
 * ask the sheet can't answer faithfully (hidden fields, `when`, `external`, a number, an unknown
 * shape) shows its fields read-only and the line "Answer this one in OpenCode."
 *
 * [inlineActions] is true for an ask after the first: the sheet pins the first ask's controls in its
 * action bar, so every further ask carries the same bar under its own block — every ask the card
 * could answer before is still answerable. [onImeSend] is the keyboard's Send for this ask, the same
 * single-snapshot path the slab takes.
 */
@Composable
internal fun AskBlock(
    ask: PeekAsk,
    form: AskFormState,
    live: Boolean,
    busy: Boolean,
    sending: Boolean,
    armed: (Long) -> Boolean,
    openInstalled: Boolean,
    inlineActions: Boolean,
    onSend: (String, String, Map<Int, FieldInput>) -> Unit,
    onDeny: (String, String) -> Unit,
    onApprove: (String, String) -> Unit,
    onOpen: () -> Unit,
    onReveal: (Float, Float) -> Unit,
    contentAt: (Float) -> Float,
    onScrollTo: (Int) -> Unit,
    onReadFirst: () -> Unit,
    onImeSend: () -> Unit,
    onFieldFocus: (Int, Boolean) -> Unit,
) {
    val shown = ask.display()
    // An ask shown as not answerable keeps no picks: if it comes back in its old shape under the
    // same id there is nothing left to send (brief pk-1g note 6).
    LaunchedEffect(ask.id, shown.answerable) {
        if (!shown.answerable) form.inputs.clear()
    }
    Column(Modifier.fillMaxWidth()) {
        // The request itself — what has to have been read before it can be approved (note 1). The
        // actions under it are not part of it, so a bar never counts as its own reason to act.
        Column(
            Modifier
                .fillMaxWidth()
                .onGloballyPositioned {
                    form.requestHeight = it.size.height.toFloat()
                    form.requestBottom = contentAt(it.positionInRoot().y + it.size.height.toFloat())
                },
        ) {
            Text(ask.title, style = DocketAskTitleStyle, color = PrintInk)
            when (shown.kind) {
                PeekAskKind.Question -> {
                    if (!shown.answerable) {
                        // A form Opagent doesn't fully understand, or one it had to cap: its text,
                        // but no way to answer it wrong.
                        for (view in shown.fields) ReadOnlyField(view)
                        Spacer(Modifier.height(8.dp))
                        Text("Answer this one in OpenCode.", style = DocketSmallStyle, color = PrintMute)
                    } else {
                        QuestionFields(
                            shown = shown,
                            form = form,
                            enabled = live && !busy,
                            armed = armed,
                            onImeSend = onImeSend,
                            onFieldFocus = onFieldFocus,
                            onReveal = onReveal,
                            contentAt = contentAt,
                        )
                    }
                }
                PeekAskKind.Permission -> {
                    // The command or path is shown whole: monospace, wrapped, never ellipsised.
                    if (shown.resources.text.isNotEmpty()) {
                        Spacer(Modifier.height(6.dp))
                        CappedBlock(shown.resources, DocketMonoStyle, PrintInk.copy(alpha = 0.9f))
                    }
                    if (shown.message.text.isNotEmpty()) {
                        Spacer(Modifier.height(6.dp))
                        CappedBlock(shown.message, DocketMonoStyle, PrintInk.copy(alpha = 0.82f))
                    }
                    // Approving is only offered when the whole request is shown (note 5 of
                    // folio-8): a capped or reduced one could hide a line of the command, so it
                    // can be denied here and approved nowhere else.
                    if (shown.answerable && !shown.approvable) {
                        Spacer(Modifier.height(8.dp))
                        Text("Open it in OpenCode to approve.", style = DocketSmallStyle, color = PrintMute)
                    }
                    // A permission's bar carries its Deny and its hold (brief pk-1), so its way
                    // into the app sits here, under the request it is about — and stays the way in
                    // when the request has no id to answer at all.
                    if (openInstalled) {
                        Spacer(Modifier.height(10.dp))
                        QuietSlab(
                            label = "Open in OpenCode",
                            enabled = live,
                            armed = armed,
                            modifier = Modifier.fillMaxWidth(),
                            onOpen = onOpen,
                        )
                    }
                }
            }
        }
        if (inlineActions) {
            Spacer(Modifier.height(12.dp))
            AskActions(
                ask = ask,
                form = form,
                live = live,
                busy = busy,
                sending = sending,
                armed = armed,
                openInstalled = openInstalled,
                onOpen = onOpen,
                onSend = onSend,
                onDeny = onDeny,
                onApprove = onApprove,
                onScrollTo = onScrollTo,
                onReadFirst = onReadFirst,
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

/**
 * A question form's fields, in order. A pick is kept by the ask's id (one map per ask, so the
 * sheet's 5 s refresh keeps it) and by each question's own identity — its key, title, type and
 * option values — never its position: a reorder can't move a pick onto another question, and a
 * question whose words or options changed starts unanswered (briefs folio-16 §5, folio-16f §2).
 */
@Composable
private fun QuestionFields(
    shown: PeekDisplay,
    form: AskFormState,
    enabled: Boolean,
    armed: (Long) -> Boolean,
    onImeSend: () -> Unit,
    onFieldFocus: (Int, Boolean) -> Unit,
    onReveal: (Float, Float) -> Unit,
    contentAt: (Float) -> Float,
) {
    val fields = shown.fields.map { it.field }
    val need = PeekNeeds.of(fields, form.inputs)
    shown.fields.forEachIndexed { index, view ->
        val identity = peekFieldIdentity(view.field)
        FieldBlock(
            view = view,
            mark = need.mark(index),
            input = form.inputs[identity] ?: FieldInput(),
            enabled = enabled,
            armed = armed,
            // The keyboard's own key says what the bar says: Send once the form would send, Done
            // until then (brief pk-1f note 4).
            imeAction = if (need.ready) ImeAction.Send else ImeAction.Done,
            onImeSend = onImeSend,
            onFocus = { focused ->
                onFieldFocus(index, focused)
                // Bring the editor itself above the keyboard at once (brief pk-1g note 4): a tall
                // option list above it must not leave the caret out of view. The sheet reveals it
                // again when the IME's inset changes the window it is scrolling in.
                if (focused) {
                    (form.editor[index] ?: form.where[index])?.let { (top, height) -> onReveal(top, height) }
                }
            },
            onEditorPlace = { top, height -> form.editor[index] = contentAt(top) to height },
            onPlace = { top, height -> form.where[index] = contentAt(top) to height },
            onChange = { next, pick ->
                val was = PeekNeeds.of(fields, form.inputs).marks.getOrNull(index)?.answered == true
                form.inputs[identity] = next
                // A pick that answers question N walks on to N+1, so the form ends at Send
                // (brief folio-16 §4); typing never scrolls out from under the keyboard.
                if (pick && !was && index + 1 < fields.size &&
                    PeekNeeds.of(fields, form.inputs).marks.getOrNull(index)?.answered == true
                ) {
                    form.where[index + 1]?.let { (top, height) -> onReveal(top, height) }
                }
            },
        )
        Spacer(Modifier.height(14.dp))
    }
}

/**
 * One field of a question, drawn by its type (brief folio-16, re-laid by pk-1): the small mark above
 * its title ("2 of 3 · ✓", "optional"), the title and its description, then its control. The input is
 * the sheet's, keyed by field identity; [onChange]'s flag says whether the change was a pick (walk on
 * to the next question).
 */
@Composable
private fun FieldBlock(
    view: PeekFieldView,
    mark: String?,
    input: FieldInput,
    enabled: Boolean,
    armed: (Long) -> Boolean,
    imeAction: ImeAction,
    onImeSend: () -> Unit,
    onFocus: (Boolean) -> Unit,
    onEditorPlace: (Float, Float) -> Unit,
    onPlace: (Float, Float) -> Unit,
    onChange: (FieldInput, Boolean) -> Unit,
) {
    val model = view.field
    Column(
        Modifier
            .fillMaxWidth()
            .onGloballyPositioned { onPlace(it.positionInRoot().y, it.size.height.toFloat()) },
    ) {
        if (mark != null) {
            // The pass's small Monospace in the quiet ink: the sheet's own words, never the
            // server's (which stay in the title below it).
            Text(mark, style = DocketMetaStyle, color = PrintMute)
            Spacer(Modifier.height(3.dp))
        }
        Text(model.title, style = DocketLabelStyle, color = PrintInk)
        if (view.description.text.isNotEmpty()) {
            Spacer(Modifier.height(3.dp))
            CappedBlock(view.description, DocketSmallStyle, PrintInk.copy(alpha = 0.72f))
        }
        Spacer(Modifier.height(8.dp))
        when (model.type) {
            PeekFieldType.Boolean -> {
                RowOption(
                    index = 1,
                    label = "Yes",
                    chosen = input.flag == true,
                    round = true,
                    enabled = enabled,
                    armed = armed,
                ) { onChange(input.copy(flag = true), true) }
                Spacer(Modifier.height(8.dp))
                RowOption(
                    index = 2,
                    label = "No",
                    chosen = input.flag == false,
                    round = true,
                    enabled = enabled,
                    armed = armed,
                ) { onChange(input.copy(flag = false), true) }
            }
            PeekFieldType.Multiselect -> {
                model.options.forEachIndexed { optionIndex, option ->
                    val on = option.value in input.picked
                    RowOption(
                        index = optionIndex + 1,
                        label = option.label,
                        chosen = on,
                        round = false,
                        enabled = enabled,
                        armed = armed,
                    ) {
                        val picked = if (on) input.picked - option.value else input.picked + option.value
                        onChange(input.copy(picked = picked), true)
                    }
                    Spacer(Modifier.height(8.dp))
                }
                // A typed custom value is one more chosen answer, shown as its own chosen row.
                if (model.custom && input.text.isNotBlank()) {
                    RowOption(
                        index = model.options.size + 1,
                        label = input.text.trim(),
                        chosen = true,
                        round = false,
                        enabled = enabled,
                        armed = armed,
                    ) { onChange(input.copy(text = ""), true) }
                    Spacer(Modifier.height(8.dp))
                }
                if (model.custom) {
                    AnswerField(
                        value = input.text,
                        enabled = enabled,
                        placeholder = "Another answer",
                        armed = armed,
                        imeAction = imeAction,
                        onImeSend = onImeSend,
                        onFocus = onFocus,
                        onPlace = onEditorPlace,
                        onChange = { onChange(input.copy(text = it), false) },
                    )
                }
            }
            PeekFieldType.Text -> {
                model.options.forEachIndexed { optionIndex, option ->
                    val on = option.value in input.picked
                    RowOption(
                        index = optionIndex + 1,
                        label = option.label,
                        chosen = on,
                        round = true,
                        enabled = enabled,
                        armed = armed,
                    ) {
                        // One choice: picking clears any typed text, and picking again clears it.
                        onChange(FieldInput(picked = if (on) emptyList() else listOf(option.value)), true)
                    }
                    Spacer(Modifier.height(8.dp))
                }
                if (model.options.isEmpty() || model.custom) {
                    AnswerField(
                        value = input.text,
                        enabled = enabled,
                        placeholder = if (model.options.isEmpty()) "Your answer" else "Another answer",
                        armed = armed,
                        imeAction = imeAction,
                        onImeSend = onImeSend,
                        onFocus = onFocus,
                        onPlace = onEditorPlace,
                        // Typing clears the chosen option, so the two can never disagree.
                        onChange = { onChange(FieldInput(text = it), false) },
                    )
                }
            }
        }
    }
}

/**
 * One option, or one answer, as a full-width row (brief pk-1): its Monospace index, its mark, its
 * label. The chosen row is filled with the paper's ink and its words turn to the ground; the rest
 * are outlined. At least 52 dp tall, so it is a thumb's target with room to miss.
 *
 * A press that began inside the grace, or after the sheet began to leave, picks nothing (brief
 * pk-1f note 5): the row decides from the down's own uptime, and TalkBack's action from the click's.
 */
@Composable
private fun RowOption(
    index: Int,
    label: String,
    chosen: Boolean,
    round: Boolean,
    enabled: Boolean,
    armed: (Long) -> Boolean,
    onPick: () -> Unit,
) {
    // The row as it is now, not as it was when the gesture handler was made: a second tap on the
    // same option toggles from what the first one left.
    val pickNow = rememberUpdatedState(onPick)
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = 52.dp)
            .clip(RowShape)
            .background(if (chosen) ChosenInk else Color.Transparent)
            .border(
                width = 1.dp,
                color = if (chosen) ChosenInk else PrintInk.copy(alpha = 0.22f),
                shape = RowShape,
            )
            .alpha(if (enabled) 1f else 0.45f)
            .semantics(mergeDescendants = true) {
                role = if (round) Role.RadioButton else Role.Checkbox
                selected = chosen
                if (enabled) {
                    onClick(label = label) {
                        if (armed(SystemClock.uptimeMillis())) pickNow.value()
                        true
                    }
                } else {
                    disabled()
                }
            }
            .pointerInput(enabled, label) {
                if (!enabled) return@pointerInput
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    if (!armed(down.uptimeMillis)) return@awaitEachGesture
                    // Lifting off the row picks it; a drag that the sheet's scroll takes is not a
                    // pick (waitForUpOrCancellation returns null).
                    if (waitForUpOrCancellation() != null) pickNow.value()
                }
            }
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = index.toString(),
            style = DocketMetaStyle,
            color = if (chosen) VoidBlack.copy(alpha = 0.62f) else PrintMute,
            maxLines = 1,
            modifier = Modifier.width(20.dp),
        )
        ChoiceMark(round = round, chosen = chosen, tint = if (chosen) VoidBlack else PrintMute)
        Spacer(Modifier.width(12.dp))
        Text(
            text = label,
            style = DocketOptionStyle,
            color = if (chosen) VoidBlack else PrintInk,
            modifier = Modifier.weight(1f),
        )
    }
}

/** Round for one choice, square for many: drawn, so it needs no glyph the platform might not have. */
@Composable
private fun ChoiceMark(round: Boolean, chosen: Boolean, tint: Color) {
    Canvas(Modifier.size(18.dp)) {
        val stroke = 1.5.dp.toPx()
        if (round) {
            drawCircle(
                color = tint,
                radius = size.minDimension / 2f - stroke / 2f,
                style = Stroke(stroke),
            )
            if (chosen) drawCircle(color = tint, radius = size.minDimension * 0.24f)
        } else {
            val inset = stroke / 2f
            drawRoundRect(
                color = tint,
                topLeft = Offset(inset, inset),
                size = Size(size.width - stroke, size.height - stroke),
                cornerRadius = CornerRadius(2.dp.toPx()),
                style = Stroke(stroke),
            )
            if (chosen) {
                drawLine(
                    tint,
                    Offset(size.width * 0.24f, size.height * 0.54f),
                    Offset(size.width * 0.44f, size.height * 0.74f),
                    stroke,
                )
                drawLine(
                    tint,
                    Offset(size.width * 0.44f, size.height * 0.74f),
                    Offset(size.width * 0.78f, size.height * 0.30f),
                    stroke,
                )
            }
        }
    }
}

/** What an unsupported form's field reads as: its title, description and option labels, no control. */
@Composable
private fun ReadOnlyField(field: PeekFieldView) {
    Spacer(Modifier.height(10.dp))
    Text(field.field.title, style = DocketLabelStyle, color = PrintInk)
    if (field.description.text.isNotEmpty()) {
        Spacer(Modifier.height(3.dp))
        CappedBlock(field.description, DocketSmallStyle, PrintInk.copy(alpha = 0.72f))
    }
    if (field.field.options.isNotEmpty()) {
        Spacer(Modifier.height(4.dp))
        CappedBlock(
            field.field.options.joinToString("\n") { "· ${it.label}" },
            DocketSmallStyle,
            PrintInk.copy(alpha = 0.86f),
        )
    }
}

/**
 * The free-text answer: a full-width field in the option rows' own look; empty shows its
 * placeholder. The keyboard's action key is the sheet's (Send or Done); a press inside the grace
 * never reaches the field to focus it (brief pk-1f notes 4 and 5).
 */
@Composable
private fun AnswerField(
    value: String,
    enabled: Boolean,
    placeholder: String,
    armed: (Long) -> Boolean,
    imeAction: ImeAction,
    onImeSend: () -> Unit,
    onFocus: (Boolean) -> Unit,
    onPlace: (Float, Float) -> Unit,
    onChange: (String) -> Unit,
) {
    val focus = LocalFocusManager.current
    Box(
        Modifier
            .fillMaxWidth()
            .pressGuard(armed, enabled)
            // The box's own bounds, so the sheet brings the editor (not its question's heading)
            // above the keyboard (brief pk-1g note 4).
            .onGloballyPositioned { onPlace(it.positionInRoot().y, it.size.height.toFloat()) },
    ) {
        BasicTextField(
            value = value,
            onValueChange = onChange,
            modifier = Modifier.fillMaxWidth().onFocusChanged { onFocus(it.isFocused) },
            enabled = enabled,
            singleLine = true,
            textStyle = DocketOptionStyle.copy(color = PrintInk),
            cursorBrush = SolidColor(PrintInk),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Text, imeAction = imeAction),
            keyboardActions = KeyboardActions(
                onSend = { onImeSend() },
                onDone = { focus.clearFocus() },
            ),
            decorationBox = { inner ->
                Row(
                    Modifier
                        .fillMaxWidth()
                        .heightIn(min = 52.dp)
                        .clip(RowShape)
                        .background(Color.Transparent)
                        .border(
                            width = 1.dp,
                            color = PrintInk.copy(alpha = if (enabled) 0.22f else 0.12f),
                            shape = RowShape,
                        )
                        .alpha(if (enabled) 1f else 0.45f)
                        .padding(horizontal = 12.dp, vertical = 14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Box(Modifier.weight(1f)) {
                        if (value.isEmpty()) {
                            Text(placeholder, style = DocketOptionStyle, color = PrintMute.copy(alpha = 0.75f))
                        }
                        inner()
                    }
                }
            },
        )
    }
}

/**
 * A press that began inside the grace, or after the docket began to leave, never reaches the field
 * under it (brief pk-1f note 5): the down is consumed in the initial pass, before the text field
 * can take focus for it. Movement is left alone, so the sheet still scrolls from here.
 */
private fun Modifier.pressGuard(armed: (Long) -> Boolean, allowed: Boolean): Modifier =
    pointerInput(allowed) {
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
            if (!allowed || !armed(down.uptimeMillis)) down.consume()
        }
    }

/**
 * An ask's controls (brief pk-1, guarded by pk-1f): the secondary on the left, the primary on the
 * right, both at least 52 dp tall so the thumb reaches either. A question's primary is its Send —
 * in the words the pure shaping gives ("Send", "Answer N more", "Pick an answer", "Type an answer",
 * "Fix answer N") — filled orange while it can act and outlined and dim while it can't, though still
 * tappable: that press scrolls to the question holding it up and buzzes, and sends nothing. A
 * permission's secondary is Deny and its primary is the hold-to-approve-once slab, which only acts
 * once the whole request has been on screen (note 1); until then it reads "Read it first" and a tap
 * scrolls the request's end into view.
 *
 * This is the one action set the sheet's pinned bar draws for its first ask, and the same set each
 * further ask carries under its block.
 */
@Composable
internal fun AskActions(
    ask: PeekAsk,
    form: AskFormState,
    live: Boolean,
    busy: Boolean,
    sending: Boolean,
    armed: (Long) -> Boolean,
    openInstalled: Boolean,
    onOpen: () -> Unit,
    onSend: (String, String, Map<Int, FieldInput>) -> Unit,
    onDeny: (String, String) -> Unit,
    onApprove: (String, String) -> Unit,
    onScrollTo: (Int) -> Unit,
    onReadFirst: () -> Unit,
    modifier: Modifier = Modifier,
) {
    // The ask this bar shows right now: a press reads it at touch-down, never a stale closure.
    val current = rememberUpdatedState(ask)
    val shown = ask.display()
    val context = LocalContext.current
    val enabled = live && !busy
    Row(
        modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        when (shown.kind) {
            PeekAskKind.Permission -> {
                if (shown.answerable && !sending) {
                    // Deny is the permission's secondary: outlined, left, and still a press that
                    // carries the ask it showed (the same grace and fingerprint as Send) — and it
                    // never waits on the request having been read (note 1).
                    PressSlab(
                        label = "Deny",
                        primary = false,
                        enabled = enabled,
                        dim = !enabled,
                        ask = current,
                        armed = armed,
                        modifier = Modifier.weight(1f),
                    ) { press -> onDeny(press.display.id, PeekFingerprint.of(press.display)) }
                }
                when {
                    sending -> PressSlab(
                        label = "Sending…",
                        primary = true,
                        enabled = false,
                        dim = true,
                        ask = current,
                        armed = armed,
                        modifier = Modifier.weight(1.6f),
                    ) {}
                    shown.approvable && form.read -> HoldSlab(
                        label = "Hold to approve once",
                        enabled = enabled,
                        ask = current,
                        armed = armed,
                        // Deny is three letters: the hold gets the room its words need.
                        modifier = Modifier.weight(1.6f),
                    ) { id, fingerprint -> onApprove(id, fingerprint) }
                    shown.approvable -> PressSlab(
                        label = "Read it first",
                        primary = true,
                        enabled = enabled,
                        dim = true,
                        ask = current,
                        armed = armed,
                        modifier = Modifier.weight(1.6f),
                    ) {
                        // The request runs past the fold: show its end, with the same short buzz
                        // an inactive Send gives. Nothing is approved from here.
                        onReadFirst()
                        FolioBuzz.play(context)
                    }
                }
            }
            PeekAskKind.Question -> {
                if (openInstalled) {
                    QuietSlab(
                        label = "Open in OpenCode",
                        enabled = live,
                        armed = armed,
                        modifier = Modifier.weight(1f),
                        onOpen = onOpen,
                    )
                }
                if (shown.answerable) {
                    val fields = shown.fields.map { it.field }
                    val need = PeekNeeds.of(fields, form.inputs)
                    when {
                        sending -> PressSlab(
                            label = "Sending…",
                            primary = true,
                            enabled = false,
                            dim = true,
                            ask = current,
                            armed = armed,
                            modifier = Modifier.weight(1f),
                        ) {}
                        need.ready -> PressSlab(
                            label = need.label,
                            primary = true,
                            enabled = enabled,
                            dim = !enabled,
                            ask = current,
                            armed = armed,
                            modifier = Modifier.weight(1f),
                            // One snapshot (briefs folio-16f §1 and pk-1f note 2): the answer is
                            // built here, at the down, from the ask this press showed. The release
                            // sends it only while the inputs are still the ones it was built from.
                            capture = { display ->
                                val pressedFields = display.fields.map { it.field }
                                PressSnapshot(
                                    display = display,
                                    answers = PeekNeeds.byIndex(pressedFields, form.inputs),
                                    inputs = form.inputs.toMap(),
                                )
                            },
                        ) { press ->
                            if (press.inputs == form.inputs.toMap()) {
                                onSend(press.display.id, PeekFingerprint.of(press.display), press.answers)
                            }
                        }
                        else -> PressSlab(
                            label = need.label,
                            primary = true,
                            enabled = enabled,
                            dim = true,
                            ask = current,
                            armed = armed,
                            modifier = Modifier.weight(1f),
                        ) {
                            // Not ready: the words say what Send waits for, and the press — the
                            // sheet's own, grace and all — sends nothing; it brings the question
                            // holding Send up into view with a short buzz. The target is read from
                            // the current form at the press, never the one this bar was made with
                            // (pk-1f note 7).
                            onScrollTo(need.targetIndex)
                            FolioBuzz.play(context)
                        }
                    }
                }
            }
        }
    }
}

/**
 * A press that sends (brief folio-8-fix notes 1 and 4; drawn as the docket's slab by pk-1): it acts
 * on the ask as it was at touch-down — its id and the fingerprint of what was shown — and only when
 * the down fell outside the grace. The physical tap is decided from pointer events, so a click
 * delivered late never acts; TalkBack and a keyboard get the same action through semantics. A drag
 * past touch slop or off the slab is not a press, and the movement is left to the sheet's scroll.
 *
 * [capture] builds the answer at the down, with the ask it belongs to (pk-1f note 2), so the release
 * sends the snapshot rather than whatever the form says by then. [primary] is the orange slab;
 * otherwise it is the outlined secondary. [dim] is the quiet look of a control that isn't ready while
 * the press still acts.
 */
@Composable
private fun PressSlab(
    label: String,
    primary: Boolean,
    enabled: Boolean,
    dim: Boolean,
    ask: State<PeekAsk>,
    armed: (Long) -> Boolean,
    modifier: Modifier = Modifier,
    capture: ((PeekDisplay) -> PressSnapshot)? = null,
    onPress: (PressSnapshot) -> Unit,
) {
    // The press a finger is on is decided at the down, but the words and the target it acts on are
    // the current ones (pk-1f note 7): both are read through these at the event's own time.
    val pressNow = rememberUpdatedState(onPress)
    val captureNow = rememberUpdatedState(capture)
    Box(
        modifier
            .heightIn(min = 52.dp)
            .clip(RowShape)
            .background(if (primary && !dim) PassOrange else Color.Transparent)
            .border(
                width = 1.dp,
                color = when {
                    primary && !dim -> PassOrange
                    dim -> PrintInk.copy(alpha = 0.22f)
                    else -> PrintInk.copy(alpha = 0.35f)
                },
                shape = RowShape,
            )
            .semantics {
                if (enabled) {
                    role = Role.Button
                    // Accessibility is the same press: the same grace, read at the click's time,
                    // and the same in-flight guard in the ViewModel (folio-8b note 4).
                    onClick(label = label) {
                        if (armed(SystemClock.uptimeMillis())) {
                            val shown = ask.value.display()
                            pressNow.value(captureNow.value?.invoke(shown) ?: PressSnapshot(shown))
                        }
                        true
                    }
                } else {
                    disabled()
                }
            }
            .pointerInput(enabled, ask.value.id) {
                if (!enabled) return@pointerInput
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    if (!armed(down.uptimeMillis)) return@awaitEachGesture
                    val shown = ask.value.display()
                    val snapshot = captureNow.value?.invoke(shown) ?: PressSnapshot(shown)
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
                            if (!cancelled) pressNow.value(snapshot)
                            break
                        }
                    }
                }
            }
            .padding(horizontal = 14.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            style = DocketButtonStyle,
            color = when {
                primary && !dim -> VoidBlack
                dim -> PrintMute
                else -> PrintInk
            },
            // A long word at a large font scale wraps and the slab grows; nothing is truncated.
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/**
 * Hold to approve once (briefs folio-8-fix note 2, folio-8b notes 2/4 and pk-1f note 9): decided only
 * from pointer events and their uptime — a down inside the slab and outside the grace, then an up
 * inside it at least [HoldMs] later. A tap does nothing; leaving the slab, any historical sample past
 * touch slop or outside it, a consumed change or a cancel ends this gesture for good. The fill is
 * cosmetic, drawn from the frame clock, and never decides anything. It has no click semantics at all:
 * TalkBack's double-tap and a keyboard can't approve, and what is spoken is exactly the slab's own
 * words, none of them hidden.
 */
@Composable
private fun HoldSlab(
    label: String,
    enabled: Boolean,
    ask: State<PeekAsk>,
    armed: (Long) -> Boolean,
    modifier: Modifier = Modifier,
    onHold: (String, String) -> Unit,
) {
    val context = LocalContext.current
    var startedAt by remember { mutableStateOf<Long?>(null) }
    var progress by remember { mutableFloatStateOf(0f) }
    LaunchedEffect(startedAt) {
        val start = startedAt
        if (start == null) {
            progress = 0f
            return@LaunchedEffect
        }
        // Frame time, not an animation spec: with animations off the fill still follows real time.
        var snapped = false
        while (true) {
            withFrameNanos { frame ->
                val linear = ((frame / 1_000_000L - start).toFloat() / HoldMs.toFloat()).coerceIn(0f, 1f)
                progress = tensionProgress(linear)
                if (linear >= 1f && !snapped) {
                    snapped = true
                    FolioBuzz.holdSnap(context)
                }
            }
        }
    }
    Box(
        modifier
            .heightIn(min = 52.dp)
            .clip(RowShape)
            .background(if (enabled) PassOrange else Color.Transparent)
            .border(
                width = 1.dp,
                color = if (enabled) PassOrange else PrintInk.copy(alpha = 0.22f),
                shape = RowShape,
            )
            // The fill travels across the slab as the hold runs: orange under ink.
            .drawBehind {
                if (progress > 0f) {
                    drawRect(color = VoidBlack.copy(alpha = 0.30f), size = Size(size.width * progress, size.height))
                }
            }
            // No onClick: holding is the only way, and it can't be reached by a double-tap. The
            // spoken label is the visible one, and nothing that is not on screen (pk-1f note 9).
            .semantics { contentDescription = label }
            .pointerInput(enabled, ask.value.id) {
                if (!enabled) return@pointerInput
                awaitEachGesture {
                    // Only a down that nothing else took, and that landed inside the slab itself.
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
            .padding(horizontal = 14.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            style = DocketButtonStyle,
            color = if (enabled) VoidBlack else PrintMute,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/**
 * Hold-to-stop slab for a running session: 800 ms pointer-uptime hold (same anti-slip rules as
 * approve-once, never a tap), styled in muted [PassFail] so [PassOrange] stays exclusively "needs you".
 */
@Composable
internal fun StopHoldSlab(
    label: String,
    enabled: Boolean,
    armed: (Long) -> Boolean,
    modifier: Modifier = Modifier,
    onHold: () -> Unit,
) {
    val context = LocalContext.current
    val holdNow = rememberUpdatedState(onHold)
    var startedAt by remember { mutableStateOf<Long?>(null) }
    var progress by remember { mutableFloatStateOf(0f) }
    LaunchedEffect(startedAt) {
        val start = startedAt
        if (start == null) {
            progress = 0f
            return@LaunchedEffect
        }
        var snapped = false
        while (true) {
            withFrameNanos { frame ->
                val linear = ((frame / 1_000_000L - start).toFloat() / HoldMs.toFloat()).coerceIn(0f, 1f)
                progress = tensionProgress(linear)
                if (linear >= 1f && !snapped) {
                    snapped = true
                    FolioBuzz.holdSnap(context)
                }
            }
        }
    }
    Box(
        modifier
            .heightIn(min = 52.dp)
            .clip(RowShape)
            .background(Color.Transparent)
            .border(
                width = 1.dp,
                color = if (enabled) PassFail.copy(alpha = 0.72f) else PrintInk.copy(alpha = 0.22f),
                shape = RowShape,
            )
            .drawBehind {
                if (progress > 0f) {
                    drawRect(color = PassFail.copy(alpha = 0.34f), size = Size(size.width * progress, size.height))
                }
            }
            .semantics { contentDescription = label }
            .pointerInput(enabled) {
                if (!enabled) return@pointerInput
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = true)
                    if (!armed(down.uptimeMillis)) return@awaitEachGesture
                    val bounds = { position: Offset ->
                        position.x in 0f..size.width.toFloat() && position.y in 0f..size.height.toFloat()
                    }
                    if (!bounds(down.position)) return@awaitEachGesture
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
                    if (!cancelled && inside && upAt - start >= HoldMs) holdNow.value()
                }
            }
            .padding(horizontal = 14.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            style = DocketButtonStyle,
            color = if (enabled) PassFail else PrintMute,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/**
 * Compact follow-up prompt row for an existing session in the docket: lets the owner steer a
 * running session or continue a finished one without leaving Opagent.
 */
@Composable
internal fun FollowUpBar(
    enabled: Boolean,
    sending: Boolean,
    armed: (Long) -> Boolean,
    onSend: (String) -> Unit,
    modifier: Modifier = Modifier,
    chips: List<String> = emptyList(),
    onChip: (String) -> Unit = {},
) {
    val focusManager = LocalFocusManager.current
    var draft by remember { mutableStateOf("") }
    val sendNow = rememberUpdatedState(onSend)
    val canSend = enabled && !sending && draft.trim().isNotEmpty()
    val submit = {
        val text = draft.trim()
        if (canSend && armed(SystemClock.uptimeMillis()) && text.isNotEmpty()) {
            draft = ""
            focusManager.clearFocus()
            sendNow.value(text)
        }
    }
    Column(modifier = modifier.fillMaxWidth()) {
        if (draft.isEmpty() && chips.isNotEmpty()) {
            ReplyChipRow(
                lines = chips,
                enabled = enabled,
                armed = armed,
                onTap = onChip,
            )
            Spacer(Modifier.height(8.dp))
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                Modifier
                    .weight(1f)
                    .heightIn(min = 44.dp)
                    .clip(RowShape)
                    .background(PrintInk.copy(alpha = 0.07f))
                    .border(1.dp, PrintInk.copy(alpha = 0.22f), RowShape)
                    .padding(horizontal = 12.dp, vertical = 10.dp),
                contentAlignment = Alignment.CenterStart,
            ) {
                BasicTextField(
                    value = draft,
                    onValueChange = { draft = it },
                    enabled = enabled && !sending,
                    singleLine = true,
                    textStyle = DocketOptionStyle.copy(color = PrintInk),
                    cursorBrush = SolidColor(PrintInk),
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                    keyboardActions = KeyboardActions(onSend = { submit() }),
                    modifier = Modifier.fillMaxWidth(),
                    decorationBox = { inner ->
                        Box {
                            if (draft.isEmpty()) {
                                Text(
                                    text = "Reply to session…",
                                    style = DocketOptionStyle,
                                    color = PrintMute,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            inner()
                        }
                    },
                )
            }
            QuietSlab(
                label = if (sending) "Sending…" else "Send",
                enabled = canSend,
                armed = armed,
                modifier = Modifier.width(86.dp),
                onOpen = submit,
            )
        }
    }
}

/**
 * Up to three reply chips in one row above the follow-up field: one tap stages the line for the
 * docket's 3 s undo bar, never an immediate send. The docket's quiet outlined slab look, equal
 * weights, one line ellipsised, at least 48 dp tall, the same grace as every other control.
 */
@Composable
private fun ReplyChipRow(
    lines: List<String>,
    enabled: Boolean,
    armed: (Long) -> Boolean,
    onTap: (String) -> Unit,
) {
    val tapNow = rememberUpdatedState(onTap)
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        lines.take(3).forEach { line ->
            ReplyChip(
                line = line,
                enabled = enabled,
                armed = armed,
                modifier = Modifier.weight(1f),
                onTap = { tapNow.value(line) },
            )
        }
    }
}

@Composable
private fun ReplyChip(
    line: String,
    enabled: Boolean,
    armed: (Long) -> Boolean,
    modifier: Modifier = Modifier,
    onTap: () -> Unit,
) {
    val tapNow = rememberUpdatedState(onTap)
    Box(
        modifier
            .heightIn(min = 48.dp)
            .clip(RowShape)
            .background(Color.Transparent)
            .border(width = 1.dp, color = PrintInk.copy(alpha = if (enabled) 0.35f else 0.18f), shape = RowShape)
            .alpha(if (enabled) 1f else 0.45f)
            .clearAndSetSemantics {
                contentDescription = "Send “$line”"
                if (enabled) {
                    role = Role.Button
                    onClick(label = "Send “$line”") {
                        if (armed(SystemClock.uptimeMillis())) tapNow.value()
                        true
                    }
                } else {
                    disabled()
                }
            }
            .pointerInput(enabled, line) {
                if (!enabled) return@pointerInput
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    if (!armed(down.uptimeMillis)) return@awaitEachGesture
                    if (waitForUpOrCancellation() != null) tapNow.value()
                }
            }
            .padding(horizontal = 8.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = line,
            style = DocketOptionStyle,
            color = PrintInk,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/**
 * The outlined secondary that doesn't send: it opens the session in OpenCode. It obeys the same
 * grace as every other control, and it is gone the moment the docket starts to leave (pk-1f note 5).
 */
@Composable
internal fun QuietSlab(
    label: String,
    enabled: Boolean,
    armed: (Long) -> Boolean,
    modifier: Modifier = Modifier,
    onOpen: () -> Unit,
) {
    val openNow = rememberUpdatedState(onOpen)
    Box(
        modifier
            .heightIn(min = 52.dp)
            .clip(RowShape)
            .background(Color.Transparent)
            .border(width = 1.dp, color = PrintInk.copy(alpha = if (enabled) 0.35f else 0.18f), shape = RowShape)
            .alpha(if (enabled) 1f else 0.45f)
            // TalkBack reads the row's own words: the same label the eye sees.
            .semantics {
                if (enabled) {
                    role = Role.Button
                    onClick(label = label) {
                        if (armed(SystemClock.uptimeMillis())) openNow.value()
                        true
                    }
                } else {
                    disabled()
                }
            }
            .pointerInput(enabled, label) {
                if (!enabled) return@pointerInput
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    if (!armed(down.uptimeMillis)) return@awaitEachGesture
                    if (waitForUpOrCancellation() != null) openNow.value()
                }
            }
            .padding(horizontal = 14.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            style = DocketButtonStyle,
            color = PrintInk,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/**
 * A text whose words come from the pass's ticker, read in the layout and draw phases, never in
 * composition (the sheet's own copy of the rows' rule): a tick re-lays this leaf out and repaints
 * it, and the docket around it is never recomposed.
 *
 * The layout step's own [androidx.compose.ui.text.TextLayoutResult] is kept and the draw paints
 * exactly that: the draw modifier is outside the layout modifier, so nothing is ever measured
 * against a size an unmeasured or zero node reported.
 */
@Composable
internal fun DocketTicked(
    clock: State<Long>,
    style: TextStyle,
    color: Color,
    text: (Long) -> String,
) {
    val measurer = rememberTextMeasurer()
    // The result the layout step reported, for the draw step to paint unchanged.
    val laid = remember { mutableStateOf<androidx.compose.ui.text.TextLayoutResult?>(null) }
    Box(
        Modifier
            // A draw modifier outside the layout modifier: its size is the laid-out text's size
            // (the coordinator it wraps), and it draws the very result that size was reported for.
            .drawBehind {
                laid.value?.let { drawText(it, color = color) }
            }
            .layout { measurable, constraints ->
                // The leaf's size follows its words, inside the width the row gives it: an hour
                // wider than its room ellipsises instead of pushing the row apart.
                val result = measurer.measure(
                    text = text(clock.value),
                    style = style,
                    overflow = TextOverflow.Ellipsis,
                    maxLines = 1,
                    constraints = if (constraints.hasBoundedWidth) {
                        Constraints(maxWidth = constraints.maxWidth)
                    } else {
                        Constraints()
                    },
                )
                laid.value = result
                // The leaf's own dot is still measured and placed inside the text's box.
                val inner = measurable.measure(Constraints())
                layout(result.size.width, result.size.height) { inner.place(0, 0) }
            },
    )
}

/** Shape the rows first so the docket can use LAST SAID when none are displayable. */
internal fun peekReportLines(report: SessionSignal.Final): List<String> {
    val done = when (val outcome = report.done) {
        ReportDone.Yes -> "yes"
        is ReportDone.No -> if (outcome.reason.isBlank()) "no" else "no, ${outcome.reason}"
        ReportDone.Unknown -> null
    }
    return listOf(
        "Your step" to report.yourStep,
        "Done" to done,
        "Reach it" to report.reachIt,
        "Deployed" to report.deployed,
    ).mapNotNull { (label, value) ->
        if (value.isNullOrBlank()) return@mapNotNull null
        val plain = PeekText.plain(PeekText.clip(value, PeekText.MAX_SAID_MARKDOWN_CHARS)).replace("**", "")
        if (plain.isBlank()) null else "$label: ${PeekText.clip(plain, 300)}"
    }
}

/** One ask's block, capped by the pure shaping: a whole diff can't fill the sheet. */
@Composable
private fun CappedBlock(chunk: PeekTextChunk, style: TextStyle, color: Color) {
    Text(chunk.text, style = style, color = color)
    if (chunk.more) {
        Spacer(Modifier.height(4.dp))
        Text(PeekText.MORE_IN_OPENCODE, style = DocketSmallStyle, color = PrintMute)
    }
}

/** A block that isn't part of an ask's answer (a read-only option list): capped here, never hashed. */
@Composable
private fun CappedBlock(text: String, style: TextStyle, color: Color) {
    CappedBlock(PeekText.capAsk(text), style, color)
}
