package com.folio.launcher.home

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.os.SystemClock
import android.view.WindowManager
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Velocity
import androidx.compose.ui.unit.dp
import com.folio.launcher.HomeViewModel
import com.folio.launcher.data.FieldInput
import com.folio.launcher.data.PeekAsk
import com.folio.launcher.data.PeekAskKind
import com.folio.launcher.data.PeekFingerprint
import com.folio.launcher.data.PeekNeeds
import com.folio.launcher.data.PeekText
import com.folio.launcher.data.SessionSignal
import com.folio.launcher.data.PeekTotalsText
import com.folio.launcher.data.SessionPeek
import com.folio.launcher.data.SessionRules
import com.folio.launcher.data.SessionState
import com.folio.launcher.ui.DocketCapsStyle
import com.folio.launcher.ui.DocketPaper
import com.folio.launcher.ui.DocketReadStyle
import com.folio.launcher.ui.DocketSmallStyle
import com.folio.launcher.ui.DocketTitleStyle
import com.folio.launcher.ui.PassAskStyle
import com.folio.launcher.ui.PassOrange
import com.folio.launcher.ui.PassTimerStyle
import com.folio.launcher.ui.PrintInk
import com.folio.launcher.ui.PrintMute
import kotlin.math.roundToInt
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** How far a drag has to travel down, in px, before it counts as a dismiss (the Ask overlay's 80). */
private const val DismissAtPx = 80f

/** How far the sheet follows the finger down before it lets go. */
private val SheetDismissHeight = 120.dp

/** The most of the screen the docket takes: the home stays visible above it. */
private const val SheetMaxShare = 0.88f

/** How tall the "more below" fade is at the sheet's foot. */
private val FootFade = 28.dp

/**
 * A press on the dimmed home this soon after the sheet appears is the double tap that opened it,
 * not a dismissal.
 */
private const val ScrimTapGraceMs = 350L

/**
 * The sheet's rise and its leave (brief pk-1): 220 ms on the app's own develop easing
 * (`developSpec` in `HomeScreen.kt`), and nothing at all under "Remove animations".
 */
private const val RiseMs = 220
private val RiseEasing = CubicBezierEasing(0.16f, 1f, 0.3f, 1f)

/** The sheet's top corners: paper laid on the pass, not a card floating over it. */
private val SheetShape = RoundedCornerShape(topStart = 22.dp, topEnd = 22.dp)

/** The dimmed home above the sheet. */
private val Scrim = Color.Black.copy(alpha = 0.78f)

/** The perforation between a docket's header and its body: the ticket's own rule. */
private val Perforation = PathEffect.dashPathEffect(floatArrayOf(6f, 5f))

/**
 * The peek docket (brief pk-1, building on folio-7, folio-8 and folio-16; guarded by pk-1f): what one
 * OpenCode session last said and what it is asking, as a sheet anchored to the bottom of the pass
 * rather than a centred dialog. It belongs to the tickets it was opened from — the same ground, the
 * same Monospace timers, the same small caps, the same orange and only for a session that needs you.
 *
 * A pending question is answered here, field by field, each option a full-width row (square marks
 * for a multi-select, round for one choice), and a pending permission is denied or approved once by
 * holding the primary slab — but only after the whole request has been on screen. Nothing is ever
 * answered automatically, and no POST leaves the phone until Send, Deny or a completed approve hold.
 * The action bar is pinned above the navigation and IME insets, so a long answer scrolls inside the
 * sheet and never puts the controls out of reach.
 *
 * Every press acts on exactly what was on screen when it began: each ask is keyed by its id, each
 * gesture detector by that id too, and the press captures a fingerprint of the shown ask — and the
 * answer it would send (pk-1f note 2) — that the client re-checks before it sends. A list shift
 * under a coming-down finger restarts the grace, and no control acts on a press that began before
 * the sheet came to rest plus that grace (pk-1f note 3).
 *
 * It dismisses by dragging the sheet down (on its grab handle, or on its body once the text is at
 * its top: the stock nested-scroll connection takes that drag before the sheet's own scroll does,
 * so with the text scrolled down the same drag scrolls up first), by tapping the dimmed home above
 * it after [ScrimTapGraceMs], and by Back or Home (the caller's).
 *
 * Presses on the sheet are the sheet's: its tap detector consumes the down, so the scrim's tap and
 * drag never see a press that started on it. A scrim tap in the first [ScrimTapGraceMs] after the
 * sheet appears is ignored: the second tap of a double tap on a mark lands there, and must not
 * close the sheet the first tap opened. The same grace, restarted whenever the asks change, guards
 * every control, so that second tap can never pick an option, open the app, focus a field, land on
 * Send, Deny or the hold. Controls act only while [live]: once the sheet is leaving, all of it is
 * inert.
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
    onInterruptSession: (String) -> Unit = {},
    onSendFollowUp: (String, String) -> Unit = { _, _ -> },
    replyChips: List<String> = emptyList(),
) {
    val dismissNow = rememberUpdatedState(onDismiss)
    val openedAt = remember(peek.token) { SystemClock.uptimeMillis() }
    // A list shift, or any change to what an ask shows, puts a different press under a finger
    // already coming down: the grace starts over. The key covers each ask's fingerprint, not just
    // its id (folio-8b note 4). The state object is the sheet's (one per open), so a gesture
    // detector holding it reads the current value at touch-down, not the one it was composed with.
    val askKeys = peek.asks.joinToString("\u0000") { ask -> ask.id + '\u0001' + PeekFingerprint.of(ask) }
    val graceAt = remember(peek.token) { mutableLongStateOf(SystemClock.uptimeMillis()) }
    LaunchedEffect(askKeys) { graceAt.longValue = SystemClock.uptimeMillis() }
    val scroll = rememberScrollState()
    var pull by remember(peek.token) { mutableFloatStateOf(0f) }
    val density = LocalDensity.current
    val dismissPx = with(density) { SheetDismissHeight.toPx() }
    // The slack a bottom has to be inside the window by, so a request is "read" at the very end of
    // the scroll rather than a fraction short of it.
    val readPadPx = with(density) { 4.dp.toPx() }
    val scope = rememberCoroutineScope()
    // The sheet's own visible window, written from layout for the reveal below and for "read it
    // first". Snapshot state, but read only outside composition (in effects and at press time), so
    // a measurement never asks composition to run again.
    val window = remember(peek.token) { CardWindow() }
    val focusManager = LocalFocusManager.current
    val allowed = rememberPassMotionAllowed()
    // The rise and the leave: a sheet that is already going when the card appears, and that slides
    // down when it stops being live, from wherever it is (brief pk-1f note 8). Under "Remove
    // animations" it is simply there and simply gone. Nothing else on the sheet animates.
    val rise = remember(peek.token) { Animatable(if (allowed.still) 0f else 1f) }
    // When the sheet came to rest: no control acts on a press that began before this plus the grace
    // (brief pk-1f note 3). While it is still rising the stamp is far away, so nothing acts at all.
    val restAt = remember(peek.token) {
        mutableLongStateOf(if (allowed.still) SystemClock.uptimeMillis() else Long.MAX_VALUE)
    }
    LaunchedEffect(peek.token) {
        if (rise.value > 0f) rise.animateTo(0f, tween(RiseMs, easing = RiseEasing))
        restAt.longValue = SystemClock.uptimeMillis()
    }
    LaunchedEffect(live) {
        if (!live) {
            // Dismissal always runs the sheet's own leave, from wherever it is (pk-1f note 8).
            if (!allowed.still) rise.animateTo(1f, tween(RiseMs, easing = RiseEasing))
            // Nothing of the sheet keeps a keyboard up while it leaves (pk-1f note 5).
            focusManager.clearFocus()
        }
    }
    // While the docket is on screen the window takes adjustResize, so Compose is handed the IME's
    // inset the action bar and the focused field are placed by (brief pk-1f note 4).
    DocketSoftInputMode()
    // A press whose own event time is inside the grace can't act: the double tap that opened the
    // sheet, and no press at all until it has been at rest for the grace. The time is the event's
    // (`down.uptimeMillis`), never the handling time (note 4).
    val armed = { atMs: Long ->
        live && atMs - maxOf(graceAt.longValue, restAt.longValue) >= ScrimTapGraceMs
    }
    val connection = remember(scroll, dismissPx, peek.token) {
        object : NestedScrollConnection {
            override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
                // Downward with the text at its top: the sheet follows the finger, not the scroll.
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
    // A question's place worked out for the sheet's content rather than its window, so it stays
    // right after the sheet has been scrolled.
    val contentAt: (Float) -> Float = { rootY -> scroll.value + (rootY - window.top.floatValue) }
    /**
     * Brings one question into the sheet's window (brief folio-16): a tap on the words that say Send
     * isn't ready, a pick walking down the form, and the field the keyboard is for (brief pk-1f note
     * 4). Only scrolls when the question isn't already fully visible, so a pick never yanks a
     * question that is on screen. [content] is the question's top in the sheet's content; [height]
     * is its own.
     */
    val reveal: (Float, Float) -> Unit = { content, height ->
        val windowTop = window.top.floatValue
        val windowHeight = window.height.floatValue
        if (windowHeight > 0f) {
            val pad = with(density) { 4.dp.toPx() }
            val topEdge = windowTop + pad
            val bottomEdge = windowTop + windowHeight - pad
            val top = windowTop + (content - scroll.value)
            val fit = bottomEdge - topEdge
            // A question taller than the sheet can't be shown whole: its top goes to the top of the
            // visible area, so its number and title are the part on screen (folio-16f §5).
            val delta = when {
                height > fit -> topEdge - top
                top < topEdge -> topEdge - top
                top + height > bottomEdge -> (top + height) - bottomEdge
                else -> 0f
            }
            if (delta != 0f) {
                val target = (scroll.value + delta.roundToInt()).coerceIn(0, scroll.maxValue)
                scope.launch { scroll.animateScrollTo(target) }
            }
        }
    }
    // The docket's body: only while the row still needs you (the board is the truth).
    val needsYou = peek.state == SessionState.NeedsYou
    val asks = if (needsYou) peek.asks else emptyList()
    // A form's picks and its questions' places, per ask id: a refresh keeps both (folio-16f §2),
    // while a form that has gone is dropped and a sheet opened again starts empty (pk-1f note 6).
    val forms = remember(peek.token) { mutableMapOf<String, AskFormState>() }
    val askIds = asks.map { it.id }
    LaunchedEffect(askIds) { forms.keys.retainAll(askIds.toSet()) }
    val barAsk = asks.firstOrNull()
    val canStop = barAsk == null && peek.state == SessionState.Working && peek.openId.isNotEmpty()
    val canReply = barAsk == null && !needsYou && peek.openId.isNotEmpty() && !peek.failed
    // A chip tap stages its line for the 3 s undo bar instead of sending at once. Keyed on the
    // card's token and open id: another session (or a reopened card) starts clear and cancels the
    // old timer, and leaving the sheet (or losing the follow-up field) cancels it too. The timer
    // lives here in composition, never in the ViewModel; the send is the Send button's own path.
    var pendingChip by remember(peek.token, peek.openId) { mutableStateOf<String?>(null) }
    val sendFollowUpNow = rememberUpdatedState(onSendFollowUp)
    val cardOpenId = peek.openId
    LaunchedEffect(peek.token, peek.openId, live, canReply, pendingChip) {
        val line = pendingChip ?: return@LaunchedEffect
        if (!live || !canReply) {
            pendingChip = null
            return@LaunchedEffect
        }
        delay(QUICK_UNDO_MS)
        pendingChip = null
        sendFollowUpNow.value(cardOpenId, line)
    }
    val barHasControl = if (barAsk == null) {
        peek.openInstalled || canStop || canReply
    } else if (barAsk.kind == PeekAskKind.Permission) {
        barAsk.display().answerable
    } else {
        peek.openInstalled || barAsk.display().answerable
    }
    // The pass's own ticker, so the meta line's timer runs exactly as the rows' do.
    val clock = rememberPassClock(
        live = peek.state == SessionState.NeedsYou || peek.state == SessionState.Working,
    )
    // The action bar sits above the navigation inset and the keyboard's.
    val bottomInset = WindowInsets.navigationBars
        .only(WindowInsetsSides.Bottom)
        .union(WindowInsets.ime)
    // The field the keyboard is for, if any: when the IME's inset changes the sheet's window, it is
    // brought back into view above the keyboard (brief pk-1f note 4).
    val focusedField = remember(peek.token) { mutableStateOf<Pair<String, Int>?>(null) }
    LaunchedEffect(peek.token) {
        snapshotFlow { window.height.floatValue }.collect { height ->
            val (askId, index) = focusedField.value ?: return@collect
            if (height > 0f) {
                val form = forms[askId]
                (form?.editor?.get(index) ?: form?.where?.get(index))?.let { (top, own) -> reveal(top, own) }
            }
        }
    }
    // "Read it first": scroll the request's end into the window; the read above notices it (note 1).
    val readRequest: (String) -> Unit = { askId ->
        val bottom = forms[askId]?.requestBottom ?: 0f
        if (bottom > 0f) {
            val target = (bottom - window.height.floatValue + readPadPx)
                .roundToInt()
                .coerceIn(0, scroll.maxValue)
            scope.launch { scroll.animateScrollTo(target) }
        }
    }
    // The keyboard's Send is the slab's own press (brief pk-1f note 4): one snapshot, the same
    // grace, and no send while another answer is on the wire.
    val sendNow: (PeekAsk, AskFormState) -> Unit = send@{ ask, form ->
        val shown = ask.display()
        if (!shown.answerable || !live || peek.sendingId.isNotEmpty() || peek.awaitingRefresh) return@send
        if (!armed(SystemClock.uptimeMillis())) return@send
        val fields = shown.fields.map { it.field }
        if (!PeekNeeds.of(fields, form.inputs).ready) return@send
        onSendAnswer(shown.id, PeekFingerprint.of(shown), PeekNeeds.byIndex(fields, form.inputs))
    }

    Box(
        Modifier
            .fillMaxSize()
            .background(Scrim)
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
            },
    ) {
        BoxWithConstraints(Modifier.fillMaxSize()) {
            val sheetMaxHeight = maxHeight * SheetMaxShare
            val travel = with(density) { maxHeight.toPx() }
            Column(
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .fillMaxWidth()
                    .heightIn(max = sheetMaxHeight)
                    // The layer is outside the clip: the sheet is clipped to its paper shape and
                    // the whole of it moves as one when it rises or follows a drag down.
                    .graphicsLayer { translationY = pull + rise.value * travel }
                    .clip(SheetShape)
                    .background(DocketPaper)
                    // A waiting docket keeps the ticket's orange edge: orange means "answer me",
                    // and nothing else on the docket is orange.
                    .drawWithContent {
                        if (needsYou) {
                            drawRect(color = PassOrange, size = Size(3.dp.toPx(), size.height))
                        }
                        this@drawWithContent.drawContent()
                    }
                    // The sheet's own press: consumed here, so the scrim's dismiss never fires on it.
                    .pointerInput(Unit) { detectTapGestures { } }
                    .windowInsetsPadding(
                        WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal + WindowInsetsSides.Top),
                    ),
            ) {
                GrabHandle(
                    openId = peek.token,
                    pull = { pull },
                    dismissPx = dismissPx,
                    dismissNow = dismissNow,
                    scope = scope,
                    onPull = { pull = it },
                )
                Column(
                    Modifier
                        .fillMaxWidth()
                        // Short content leaves a short sheet; long content scrolls inside it.
                        .weight(1f, fill = false)
                        // The sheet's own window, for bringing a question into view.
                        .onGloballyPositioned { coordinates ->
                            window.top.floatValue = coordinates.positionInRoot().y
                            window.height.floatValue = coordinates.size.height.toFloat()
                        }
                        .nestedScroll(connection)
                        // More below: a fade to the paper at the sheet's foot, only while the body
                        // is taller than its window and hasn't been scrolled to the end.
                        .drawWithContent {
                            drawContent()
                            if (scroll.canScrollForward) {
                                val height = FootFade.toPx()
                                drawRect(
                                    brush = Brush.verticalGradient(
                                        colors = listOf(Color.Transparent, DocketPaper),
                                        startY = size.height - height,
                                        endY = size.height,
                                    ),
                                    topLeft = Offset(0f, size.height - height),
                                    size = Size(size.width, height),
                                )
                            }
                        }
                        .verticalScroll(scroll)
                        .padding(start = 20.dp, end = 20.dp, top = 4.dp, bottom = 16.dp),
                ) {
                    DocketHeader(peek, clock)
                    // The last answer's line, once: it says what happened, never what was typed. It
                    // stays even when the refresh has already taken the ask off the sheet (note 8).
                    peek.notice?.let { notice ->
                        Spacer(Modifier.height(8.dp))
                        Text(notice.text, style = DocketSmallStyle, color = PrintInk.copy(alpha = 0.82f))
                    }
                    Spacer(Modifier.height(14.dp))
                    Rule()
                    Spacer(Modifier.height(14.dp))

                    // ASKS first, then LAST SAID, when a session needs you; LAST SAID alone when it
                    // does not (brief pk-1).
                    if (needsYou && (asks.isNotEmpty() || peek.asksFailed)) {
                        SectionLabel("ASKS")
                        if (asks.isEmpty()) {
                            Spacer(Modifier.height(8.dp))
                            Text("Couldn't read what it is asking.", style = DocketSmallStyle, color = PrintMute)
                        } else {
                            asks.forEachIndexed { index, ask ->
                                key(ask.id) {
                                    val form = forms.getOrPut(ask.id) { AskFormState() }
                                    // The approve slab waits until the whole request has been in
                                    // this window (pk-1f note 1): its measured bottom edge between
                                    // the window's top and foot — a request scrolled past into
                                    // LAST SAID is not "seen" (pk-1g note 1). An ask whose words or
                                    // options change starts unread again, since the reset is keyed
                                    // on its fingerprint. Only a read here, never a recomposition
                                    // per scrolled pixel.
                                    LaunchedEffect(ask.id, PeekFingerprint.of(ask)) {
                                        form.read = false
                                        form.requestBottom = 0f
                                        form.requestHeight = 0f
                                        form.editor.clear()
                                        snapshotFlow {
                                            ReadWindow(
                                                scrolled = scroll.value.toFloat(),
                                                height = window.height.floatValue,
                                                bottom = form.requestBottom,
                                                own = form.requestHeight,
                                            )
                                        }.collect { seen ->
                                            if (!form.read && seen.height > 0f && seen.own > 0f &&
                                                seen.bottom >= seen.scrolled &&
                                                seen.bottom <= seen.scrolled + seen.height - readPadPx
                                            ) {
                                                form.read = true
                                            }
                                        }
                                    }
                                    AskBlock(
                                        ask = ask,
                                        form = form,
                                        live = live,
                                        busy = peek.sendingId.isNotEmpty() || peek.awaitingRefresh,
                                        sending = peek.sendingId == ask.id,
                                        armed = armed,
                                        openInstalled = peek.openInstalled,
                                        inlineActions = index > 0,
                                        onSend = onSendAnswer,
                                        onDeny = onDenyPermission,
                                        onApprove = onApprovePermission,
                                        onOpen = { onOpenApp(peek.openId) },
                                        onReveal = reveal,
                                        contentAt = contentAt,
                                        onScrollTo = { target ->
                                            form.where[target]?.let { (top, height) -> reveal(top, height) }
                                        },
                                        onReadFirst = { readRequest(ask.id) },
                                        onImeSend = { sendNow(ask, form) },
                                        onFieldFocus = { field, focused ->
                                            focusedField.value = if (focused) ask.id to field else null
                                        },
                                    )
                                }
                                if (index < asks.lastIndex) Spacer(Modifier.height(18.dp))
                            }
                        }
                        Spacer(Modifier.height(18.dp))
                    }

                    val signal = peek.saidSignal.takeUnless { peek.loading || peek.failed || peek.saidFailed }
                    val reportLines = (signal as? SessionSignal.Final)?.let(::peekReportLines).orEmpty()
                    when {
                        reportLines.isNotEmpty() -> {
                            SectionLabel("REPORT")
                            reportLines.forEach { line ->
                                Spacer(Modifier.height(6.dp))
                                Text(line, style = DocketReadStyle, color = PrintInk)
                            }
                        }
                        signal is SessionSignal.NeedsOwner && asks.isEmpty() && signal.questions.isNotEmpty() -> {
                            SectionLabel("ASKS YOU")
                            Spacer(Modifier.height(6.dp))
                            signal.questions.forEachIndexed { index, question ->
                                Text("${index + 1}. ${PeekText.plain(question)}", style = DocketReadStyle, color = PrintInk)
                            }
                        }
                        else -> {
                            SectionLabel("LAST SAID")
                            Spacer(Modifier.height(6.dp))
                            // A failed message read doesn't hide the asks above it.
                            if (peek.saidFailed) {
                                Text("Couldn't read what it last said.", style = DocketSmallStyle, color = PrintMute)
                            } else {
                                Text(
                                    text = peek.said.ifEmpty { PeekText.NOTHING_SAID },
                                    style = DocketReadStyle,
                                    color = PrintInk,
                                )
                            }
                        }
                    }
                    if (peek.loading) {
                        Spacer(Modifier.height(10.dp))
                        Text("Reading…", style = DocketSmallStyle, color = PrintMute)
                    }
                    if (peek.failed) {
                        Spacer(Modifier.height(10.dp))
                        Text("Couldn't read that session.", style = DocketSmallStyle, color = PrintInk.copy(alpha = 0.72f))
                    }
                }

                // The action bar, pinned above the navigation and IME insets: always within the
                // thumb's reach, however long the answer is. Nothing inside the sheet scrolls it
                // away.
                if (barHasControl) {
                    val busy = peek.sendingId.isNotEmpty() || peek.awaitingRefresh
                    Column(
                        Modifier
                            .fillMaxWidth()
                            .windowInsetsPadding(bottomInset),
                    ) {
                        Rule()
                        if (canReply) {
                            val pending = pendingChip
                            if (pending != null) {
                                Box(Modifier.padding(start = 20.dp, end = 20.dp)) {
                                    QuickUndoBar(label = pending, onUndo = { pendingChip = null })
                                }
                            } else {
                                FollowUpBar(
                                    enabled = live && !busy,
                                    sending = peek.sendingId == HomeViewModel.FOLLOWUP_ACTION_ID,
                                    armed = armed,
                                    onSend = { text -> onSendFollowUp(peek.openId, text) },
                                    modifier = Modifier.padding(start = 20.dp, end = 20.dp, top = 12.dp),
                                    chips = replyChips,
                                    onChip = { line -> pendingChip = line },
                                )
                            }
                        }
                        if (barAsk != null || peek.openInstalled || canStop) {
                            Row(
                                Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 20.dp, vertical = 12.dp),
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                if (barAsk != null) {
                                    AskActions(
                                        ask = barAsk,
                                        form = forms.getOrPut(barAsk.id) { AskFormState() },
                                        live = live,
                                        busy = busy,
                                        sending = peek.sendingId == barAsk.id,
                                        armed = armed,
                                        openInstalled = peek.openInstalled,
                                        onOpen = { onOpenApp(peek.openId) },
                                        onSend = onSendAnswer,
                                        onDeny = onDenyPermission,
                                        onApprove = onApprovePermission,
                                        onScrollTo = { target ->
                                            forms[barAsk.id]?.where?.get(target)?.let { (top, height) ->
                                                reveal(top, height)
                                            }
                                        },
                                        onReadFirst = { readRequest(barAsk.id) },
                                        modifier = Modifier.weight(1f),
                                    )
                                } else {
                                    if (peek.openInstalled) {
                                        QuietSlab(
                                            label = "Open in OpenCode",
                                            enabled = live,
                                            armed = armed,
                                            modifier = Modifier.weight(1f),
                                            onOpen = { onOpenApp(peek.openId) },
                                        )
                                    }
                                    if (canStop) {
                                        StopHoldSlab(
                                            label = if (peek.sendingId == HomeViewModel.STOP_ACTION_ID) {
                                                "Stopping…"
                                            } else {
                                                "Hold to stop"
                                            },
                                            enabled = live && !busy,
                                            armed = armed,
                                            modifier = Modifier.weight(1f),
                                            onHold = { onInterruptSession(peek.openId) },
                                        )
                                    }
                                }
                            }
                        } else {
                            Spacer(Modifier.height(12.dp))
                        }
                    }
                }
            }
        }
    }
}

/**
 * The window's soft input mode while the docket is open (brief pk-1f note 4).
 *
 * The activity is `windowSoftInputMode="adjustNothing"` (a launcher must not be resized by the
 * keyboard), and the platform's edge-to-edge setup says adjustResize is what lets an app receive IME
 * insets: "Set `android:windowSoftInputMode="adjustResize"` ... This setting allows your app to
 * receive IME insets" (developer.android.com/develop/ui/compose/system/setup-e2e, "Mode"), while the
 * note on `SOFT_INPUT_ADJUST_RESIZE` sends apps to `setDecorFitsSystemWindows(false)` plus an
 * `OnApplyWindowInsetsListener` for `WindowInsets.Type.ime()`. The docket takes adjustResize for as
 * long as it is composed — the window still doesn't move (the activity doesn't fit system windows),
 * so the home behind the dim is untouched and only the inset arrives — and puts the old mode back
 * when the sheet closes or leaves composition.
 */
@Suppress("DEPRECATION")
@Composable
private fun DocketSoftInputMode() {
    val view = LocalView.current
    val window = (view.context.activity())?.window
    DisposableEffect(window) {
        if (window == null) return@DisposableEffect onDispose { }
        val before = window.attributes.softInputMode
        val adjust = WindowManager.LayoutParams.SOFT_INPUT_MASK_ADJUST
        if (before and adjust != WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE) {
            val resized = (before and adjust.inv()) or WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
            window.setSoftInputMode(resized)
        }
        onDispose { window.setSoftInputMode(before) }
    }
}

/** The activity behind a composition's context, however it is wrapped. */
private fun Context.activity(): Activity? {
    var context: Context = this
    while (context is ContextWrapper) {
        if (context is Activity) return context
        context = context.baseContext
    }
    return null
}

/**
 * The request's measured foot and height against the sheet's scroll window, as one value for the
 * read flow above (brief pk-1g note 1): a request is seen only while its bottom edge is inside the
 * window, not merely past its top.
 */
private data class ReadWindow(
    val scrolled: Float,
    val height: Float,
    val bottom: Float,
    val own: Float,
)

/** The sheet's own visible window in the root's coordinates: where a question is brought into. */
private class CardWindow {
    val top = mutableFloatStateOf(0f)
    val height = mutableFloatStateOf(0f)
}

/**
 * The grab handle at the sheet's top edge: the one place a drag down on a short docket can start
 * without a scroll first. Past [SheetDismissHeight] the sheet goes; short of it, it settles back.
 */
@Composable
private fun GrabHandle(
    openId: Long,
    pull: () -> Float,
    dismissPx: Float,
    dismissNow: State<() -> Unit>,
    scope: kotlinx.coroutines.CoroutineScope,
    onPull: (Float) -> Unit,
) {
    Box(
        Modifier
            .fillMaxWidth()
            .height(48.dp)
            .pointerInput(openId) {
                detectVerticalDragGestures(
                    onVerticalDrag = { _, dy -> onPull((pull() + dy).coerceIn(0f, dismissPx * 1.5f)) },
                    onDragEnd = {
                        if (pull() > dismissPx) {
                            dismissNow.value()
                        } else {
                            scope.launch { animate(pull(), 0f) { value, _ -> onPull(value) } }
                        }
                    },
                    onDragCancel = {
                        scope.launch { animate(pull(), 0f) { value, _ -> onPull(value) } }
                    },
                )
            },
        contentAlignment = Alignment.Center,
    ) {
        Box(
            Modifier
                .width(36.dp)
                .height(4.dp)
                .clip(RoundedCornerShape(2.dp))
                .background(PrintMute.copy(alpha = 0.55f)),
        )
    }
}

/** The docket's head: its number, the session's name in serif, then the pass's own meta line. */
@Composable
private fun DocketHeader(peek: SessionPeek, clock: State<Long>) {
    Text(
        text = docketNumber(peek.openId),
        style = PassTimerStyle,
        color = PrintMute,
        maxLines = 1,
    )
    Spacer(Modifier.height(6.dp))
    Text(
        text = peek.title,
        style = DocketTitleStyle,
        color = PrintInk,
        maxLines = 2,
        overflow = TextOverflow.Ellipsis,
        modifier = Modifier.semantics { heading() },
    )
    Spacer(Modifier.height(6.dp))
    DocketMeta(peek, clock)
    // The whole tree's size in one quiet line (brief ind-2b): tokens, cost, subagents, when known.
    val totalsLine = PeekTotalsText.line(peek.totals)
    if (totalsLine.isNotEmpty()) {
        Spacer(Modifier.height(4.dp))
        Text(
            text = totalsLine,
            style = PassAskStyle,
            color = PrintMute,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/**
 * "project · needs you · waiting 7:12" / "project · running 12:04" / "project · failed" /
 * "project · finished 12m ago", in the pass's Monospace and ticking as the rows do. Only the
 * timer is read on a tick, so the words around it never re-lay.
 */
@Composable
private fun DocketMeta(peek: SessionPeek, clock: State<Long>) {
    val project = peek.project
    val words = when (peek.state) {
        SessionState.NeedsYou -> "needs you · waiting "
        SessionState.Working -> "running "
        SessionState.Failed -> "failed"
        SessionState.Done -> "finished "
    }
    val prefix = if (project.isEmpty()) words else "$project · $words"
    val timed = peek.state != SessionState.Failed
    val orange = peek.state == SessionState.NeedsYou
    // The same words, still, for TalkBack: the timer comes from the read, not the tick.
    val still = if (timed) {
        val age = SessionRules.ageMs(peek.readAtMs, peek.sinceMs)
        prefix + if (peek.state == SessionState.Done) passAgo(age) else passTimer(age)
    } else {
        prefix
    }
    Row(
        Modifier
            .fillMaxWidth()
            .clearAndSetSemantics { contentDescription = still },
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = prefix,
            style = PassTimerStyle,
            color = PrintMute,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f, fill = false),
        )
        if (timed) {
            DocketTicked(
                clock = clock,
                style = PassTimerStyle,
                color = if (orange) PassOrange else PrintMute,
            ) { now ->
                val age = passAgeMs(now, peek.readAtMs, peek.sinceMs)
                if (peek.state == SessionState.Done) passAgo(age) else passTimer(age)
            }
        }
    }
}

/** A small-caps label over a run of the docket's words. */
@Composable
internal fun SectionLabel(text: String) {
    Text(text = text, style = DocketCapsStyle, color = PrintMute, maxLines = 1)
}

/** The dashed perforation between a docket's head and its body, and the rule over the action bar. */
@Composable
private fun Rule() {
    Box(
        Modifier
            .fillMaxWidth()
            .height(1.dp)
            .drawBehind {
                val y = 0.5f.dp.toPx()
                drawLine(
                    color = PrintMute.copy(alpha = 0.45f),
                    start = Offset(0f, y),
                    end = Offset(size.width, y),
                    strokeWidth = 1.dp.toPx(),
                    pathEffect = Perforation,
                )
            },
    )
}

/**
 * A docket number: four characters of the session id's own arithmetic, so one session always reads
 * the same number ("№ 4F2A"), and two sessions rarely share one.
 */
private fun docketNumber(openId: String): String {
    var hash = 0
    for (ch in openId) hash = hash * 31 + ch.code
    return "№ " + (hash and 0xFFFF).toString(16).uppercase().padStart(4, '0')
}
