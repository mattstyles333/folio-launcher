package com.folio.launcher.home

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInParent
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onLongClick
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.folio.launcher.FolioApp
import com.folio.launcher.data.BoardSession
import com.folio.launcher.data.HomeLine
import com.folio.launcher.data.HomeLink
import com.folio.launcher.data.RingerVisual
import com.folio.launcher.ui.ChargeGreen
import com.folio.launcher.ui.ClockDateStyle
import com.folio.launcher.ui.PassCapsStyle
import com.folio.launcher.ui.PrintInk
import com.folio.launcher.ui.QuoteAuthorStyle
import com.folio.launcher.ui.QuoteStyle
import com.folio.launcher.ui.printShadow

const val LowBatteryFraction = 0.15f

fun chargeHairlineVisible(charging: Boolean, fraction: Float): Boolean =
    charging || fraction <= LowBatteryFraction

/** Green only while charging on Sound; PrintInk otherwise, low and unplugged included. */
fun chargeOvalColor(charging: Boolean, look: RingerVisual): Color =
    if (charging && look == RingerVisual.Sound) ChargeGreen else PrintInk

/** At 100% the oval is closed: round caps would overlap into a bump at 12 o'clock. */
fun chargeCap(sweep: Float): StrokeCap = if (sweep >= 359.5f) StrokeCap.Butt else StrokeCap.Round

@Composable
fun ClockCluster(
    showClock: Boolean,
    dimClock: Boolean,
    showCharge: Boolean,
    charge: Float,
    chargeColor: Color,
    quote: String,
    quoteAuthor: String,
    /** The OpenCode rows: when there are any, the Pulse Rail takes the quote's slot (contract §6). */
    sessions: List<BoardSession> = emptyList(),
    /** When those rows were read, for their ages. */
    sessionsReadAtMs: Long = 0L,
    /**
     * The link as the home reads it (brief folio-off-3): Offline or NotAnswering dims the rail's
     * rows and puts one quiet line under it, or under the quote when nothing is on the board.
     */
    homeLink: HomeLink = HomeLink.NotSet,
    /** The home's ticker: the cue's "last seen" counts on it, as the pass header's does. */
    linkClock: State<Long>,
    /** An old board before this start's read (brief fl-1b): the rail holds still, never dims. */
    boardPreRead: Boolean = false,
    /** The print's wallpaper accent, for a session that needs you. */
    accent: Color = PrintInk,
    /** A tap on the rail: the peek card for that row (the card's button opens the app). */
    onOpenSession: (BoardSession) -> Unit = {},
    /** A hold on a mark or the headline: that session straight in the OpenCode app. */
    onHoldSession: ((BoardSession) -> Unit)? = null,
    /** Agent-set lines under the clock: at most three, drawn in the given order. */
    homeLines: List<HomeLine> = emptyList(),
    /** What a tap on a line does, for its accessibility click label; null: no click action. */
    homeLineActionLabel: (HomeLine) -> String? = { null },
    /** A tap on a line (records it and carries out its action). */
    onHomeLineTap: (HomeLine) -> Unit = {},
    /** A line swiped away or dismissed from TalkBack. */
    onHomeLineDismiss: (String) -> Unit = {},
    /** A hint pill under the clock is pending: the hint wins the place, no lines. */
    hintShowing: Boolean = false,
    /** Remove animations or power saving: a dismissed line simply goes, no slide-out. */
    motionStill: Boolean = false,
    /** The sheet pull for the lines' own surface, so a vertical drag on a row still opens it. */
    homeLinesDrag: Modifier = Modifier,
    /**
     * Whether the quote's slot is this cluster's at all (brief sh-2a): the sessions home draws no
     * quote and no rail above the clock — its own header and rows sit below it instead.
     */
    sessionSlot: Boolean = true,
    /** "Vibrate" or "Silent" while the ringer is off Sound (brief folio-sil-1): the date's tail. */
    ringerMark: String? = null,
    lookName: String?,
    caption: String,
    captionBusy: Boolean,
    onClockTap: () -> Unit,
    onClockLongPress: () -> Unit,
    onPrintLongPress: (Offset) -> Unit,
    modifier: Modifier = Modifier,
) {
    var originInParent by remember { mutableStateOf(Offset.Zero) }
    val shadow = printShadow()
    val linkStale = homeLink is HomeLink.Offline || homeLink is HomeLink.NotAnswering
    // Still and dim are different things (brief fl-1b): an old board before its first read holds
    // the rail's motion, while only the link's Offline/NotAnswering dims it and adds the cue.
    val railStill = linkStale || boardPreRead
    val captionVisible = lookName == null && caption.isNotEmpty()
    // Tracks the caption's entrance and exit, so lines wait for a fading caption to finish leaving
    // before they take the space under the clock (still no animation of their own).
    val captionState = remember { MutableTransitionState(false) }
    captionState.targetState = captionVisible
    var lastCaption by remember { mutableStateOf(caption) }
    SideEffect {
        if (caption.isNotEmpty()) lastCaption = caption
    }
    val showLines = homeLines.isNotEmpty() && sessionSlot && lookName == null && !hintShowing &&
        !captionState.targetState && !captionState.currentState
    Column(
        modifier.onGloballyPositioned { originInParent = it.positionInParent() },
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        // Contract §6: a board is live, so it takes the quote's slot — but only where the quote
        // would show: a ringer look hides both (the label sits under the clock).
        if (lookName == null && sessionSlot && sessions.isNotEmpty()) {
            // Contract §6: the rail takes the quote's slot, and a long press in its gaps is the
            // print's hold, reported at the cluster's origin, exactly as the quote's own hold is
            // below; a hold on a mark or the headline opens that session in OpenCode.
            SessionRail(
                sessions = sessions,
                readAtMs = sessionsReadAtMs,
                dim = dimClock,
                still = railStill,
                accent = accent,
                onOpen = onOpenSession,
                onHold = { local -> onPrintLongPress(originInParent + local) },
                modifier = if (linkStale) Modifier.alpha(0.6f) else Modifier,
                onHoldSession = onHoldSession,
            )
            if (linkStale) {
                Spacer(Modifier.height(6.dp))
                LinkCue(
                    homeLink = homeLink,
                    readAtMs = sessionsReadAtMs,
                    clock = linkClock,
                    style = PassCapsStyle.copy(shadow = shadow),
                    colour = PrintInk.copy(alpha = 0.78f),
                )
            }
            Spacer(Modifier.height(10.dp))
        } else if (lookName == null && sessionSlot && quote.isNotEmpty()) {
            val hub = (LocalContext.current.applicationContext as? FolioApp)?.hubOrNull
            val quoteId: String? = if (hub != null) {
                val id by hub.quoteId.collectAsState()
                id
            } else {
                null
            }
            LaunchedEffect(quote, quoteAuthor, quoteId) { hub?.onQuoteDrawn() }
            DisposableEffect(Unit) { onDispose { hub?.onQuoteHidden() } }
            Text(
                text = "“$quote”",
                style = QuoteStyle.copy(shadow = shadow),
                color = PrintInk.copy(alpha = if (dimClock) 0.78f else 1f),
                textAlign = TextAlign.Center,
                // Two lines cut about a fifth of the bank at 16sp on the S23; every quote fits in three.
                maxLines = 3,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier
                    .widthIn(max = 340.dp)
                    .padding(horizontal = 28.dp)
                    // The print's own hold: a slow pull that starts here is a drag, not the ringer.
                    .detectPrintHold(enabled = true, onHold = { local -> onPrintLongPress(originInParent + local) }),
            )
            if (quoteAuthor.isNotEmpty()) {
                Spacer(Modifier.height(4.dp))
                Text(
                    text = quoteAuthor,
                    style = QuoteAuthorStyle.copy(shadow = shadow),
                    color = PrintInk.copy(alpha = if (dimClock) 0.52f else 0.78f),
                )
            }
            if (linkStale) {
                Spacer(Modifier.height(4.dp))
                LinkCue(
                    homeLink = homeLink,
                    readAtMs = sessionsReadAtMs,
                    clock = linkClock,
                    style = PassCapsStyle.copy(shadow = shadow),
                    colour = PrintInk.copy(alpha = 0.78f),
                )
            }
            Spacer(Modifier.height(10.dp))
        }
        Box(contentAlignment = Alignment.Center) {
            if (showClock && showCharge) {
                ChargeHairline(
                    color = chargeColor,
                    fraction = charge,
                    modifier = Modifier.matchParentSize(),
                )
            }
            // Hidden, the clock keeps its slot and long-press: it is the only way into Settings.
            // TalkBack doesn't read the hidden time, but still finds Settings there.
            ClockDisplay(
                dim = dimClock,
                ringerMark = ringerMark,
                onTap = onClockTap,
                onLongPress = onClockLongPress,
                modifier = Modifier
                    .padding(horizontal = 28.dp, vertical = 20.dp)
                    .testTag("clock")
                    .then(
                        if (showClock) {
                            Modifier
                        } else {
                            Modifier.alpha(0f).clearAndSetSemantics {
                                contentDescription = "Settings"
                                onLongClick(label = "Open Settings") {
                                    onClockLongPress()
                                    true
                                }
                            }
                        },
                    ),
            )
        }
        if (showLines) {
            Spacer(Modifier.height(10.dp))
            HomeLinesStack(
                lines = homeLines,
                actionLabel = homeLineActionLabel,
                onTap = onHomeLineTap,
                onDismiss = onHomeLineDismiss,
                still = motionStill,
                modifier = homeLinesDrag,
            )
        }
        if (lookName != null) {
            Spacer(Modifier.height(10.dp))
            Text(
                text = lookName,
                style = ClockDateStyle.copy(shadow = shadow),
                color = PrintInk.copy(alpha = 0.88f),
                letterSpacing = 3.sp,
            )
        }
        // The caption fades as it clears (two seconds after it shows), keeping its last words while
        // it goes; the hint below slides up rather than jumps.
        AnimatedVisibility(
            visibleState = captionState,
            exit = fadeOut(tween(400)) + shrinkVertically(),
        ) {
            Text(
                text = caption.ifEmpty { lastCaption },
                style = ClockDateStyle.copy(shadow = shadow),
                color = PrintInk.copy(alpha = if (captionBusy) 0.58f else 0.82f),
                textAlign = TextAlign.Center,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(start = 28.dp, top = 10.dp, end = 28.dp),
            )
        }
    }
}

@Composable
private fun ChargeHairline(
    color: Color,
    fraction: Float,
    modifier: Modifier = Modifier,
) {
    val sweep by animateFloatAsState(
        targetValue = 360f * fraction.coerceIn(0f, 1f),
        animationSpec = tween(420),
        label = "charge",
    )
    Canvas(modifier) {
        val stroke = 1.6.dp.toPx()
        val pad = stroke / 2f + 1.dp.toPx()
        val arcSize = Size(size.width - pad * 2f, size.height - pad * 2f)
        val topLeft = Offset(pad, pad)
        val cap = chargeCap(sweep)
        drawArc(
            color = color.copy(alpha = 0.22f),
            startAngle = -90f,
            sweepAngle = 360f,
            useCenter = false,
            topLeft = topLeft,
            size = arcSize,
            style = Stroke(width = stroke, cap = StrokeCap.Butt),
        )
        if (sweep > 0.5f) {
            drawArc(
                color = color.copy(alpha = 0.95f),
                startAngle = -90f,
                sweepAngle = sweep,
                useCenter = false,
                topLeft = topLeft,
                size = arcSize,
                style = Stroke(width = stroke, cap = cap),
            )
        }
    }
}
