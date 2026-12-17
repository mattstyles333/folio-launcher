package com.folio.launcher.home

import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.State
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.onLongClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.folio.launcher.data.BoardSession
import com.folio.launcher.data.SessionRules
import com.folio.launcher.data.SessionState
import com.folio.launcher.ui.PassFail
import com.folio.launcher.ui.PassRun
import com.folio.launcher.ui.PrintInk
import com.folio.launcher.ui.QuoteAuthorStyle
import com.folio.launcher.ui.QuoteStyle
import com.folio.launcher.ui.printShadow
import kotlin.math.abs

/**
 * A mark is a short solid stroke with the playback glyphs' round cap and hard drop (brief rail-3),
 * finer than their 2.4 dp because it is a smaller glyph: near the meta line's own stem. The 10×30 dp
 * filled capsules before it were the heaviest thing on the print and two side by side were the
 * pause glyph; 2.7.2's failed mark broken in the middle read as two marks, so three failures looked
 * like six. A failed mark is red and still, against a finished one's faded ink, and the headline
 * names the state in words.
 */
private val MarkLength = 14.dp
private val MarkStroke = 1.8.dp

/** The mark's pressable box: 10 dp of gap between neighbours, 48 dp high for the finger. */
private val MarkTouchWidth = 24.dp
private val MarkTouchHeight = 48.dp

/**
 * How far down its box the mark's line sits: just under the headline, which it belongs to, with
 * the rest of the box below it as touch only.
 */
private val MarkLineY = 14.dp

/** How far one working mark trails the one before it in the sweep, as a share of the cycle. */
private const val SweepStagger = 0.12f

/** A finished mark stays quieter than the live ones and fades with its age down to this floor. */
private const val DoneAlpha = 0.7f
private const val DoneFadeFloor = 0.35f

/**
 * The Pulse Rail: where the quote sits, while there is a board to draw (contract folio-opencode-
 * sessions §6). One headline for the first row, then up to eight marks in board order, each
 * taking the tap for its own session; the headline takes the tap for the first. A tap is the peek
 * card for that row (brief folio-7); a hold on a mark or the headline is that session straight in
 * the OpenCode app ([onHoldSession]), skipping the card. Without [onHoldSession] they keep the
 * ringer's hold, as a gap does.
 *
 * One gesture per target, as `PlaybackStrip` does: `detectTapGestures` decides tap or hold in the
 * same coroutine, so a hold never also opens and there is no second hold to fire. The rail's root
 * is a pointer-input node of its own: it takes a press no target took and holds it (the ringer's
 * long-press), so a press anywhere on the rail belongs to the rail and never reaches the print's
 * taps, swipe or pull underneath, while each target's gesture still runs. A target's own detector
 * consumes its down first — a child's Main pass runs before the root's — so the root skips that
 * press and never doubles its hold, and a tap in a gap does nothing. `dim` is the clock cluster's
 * Silent dim.
 */
@Composable
fun SessionRail(
    sessions: List<BoardSession>,
    readAtMs: Long,
    dim: Boolean,
    accent: Color,
    onOpen: (BoardSession) -> Unit,
    onHold: (Offset) -> Unit,
    modifier: Modifier = Modifier,
    /** The link is down (brief folio-off-3): the rows hold still as well as dim. */
    still: Boolean = false,
    /** A hold on a mark or the headline: that session in the OpenCode app. Null: the ringer's hold. */
    onHoldSession: ((BoardSession) -> Unit)? = null,
) {
    if (sessions.isEmpty()) return
    val shadow = printShadow()
    val first = sessions.first()
    val ageMs = remember(first, readAtMs) { SessionRules.ageMs(readAtMs, first.sinceMs) }
    // "Since you left": a finished (or failed) first row with a kept line quotes the agent's own
    // words; railShown clears the line once the row is read. Working, waiting and blank rows draw
    // exactly as before, and beyond 2.0x neither the drawn quote nor TalkBack has it.
    val quoteLines = railQuoteLines(LocalDensity.current.fontScale)
    val quote = first.saidLine?.takeIf {
        quoteLines > 0 && (first.state == SessionState.Done || first.state == SessionState.Failed) && it.isNotBlank()
    }
    val live = sessions.any { it.state == SessionState.Working || it.state == SessionState.NeedsYou }
    val motion = rememberRailMotion(live && !still)
    val openNow = rememberUpdatedState(onOpen)
    val holdNow = rememberUpdatedState(onHold)
    val holdSessionNow = rememberUpdatedState(onHoldSession)
    // The row on screen now, never the one this target was keyed on: a board read can change a
    // row's counts between two taps (brief ind-2c note 4).
    val firstNow = rememberUpdatedState(first)
    // The rail's own origin in root coordinates: a hold reports a point in the rail's space.
    val railAt = remember { mutableStateOf(Offset.Zero) }
    val headlineAt = remember { mutableStateOf(Offset.Zero) }
    Column(
        modifier = modifier
            .onGloballyPositioned { railAt.value = it.positionInRoot() }
            .pointerInput(Unit) {
                // The rail's surface: it takes the press (so nothing behind it hears it) and a hold
                // in a gap is the ringer's, reported in the rail's own space; a tap in a gap does
                // nothing. Its awaitFirstDown skips a down a target consumed, and a child's Main
                // pass runs before this node's, so a target's own hold is never doubled here.
                detectTapGestures(onLongPress = { down -> holdNow.value(down) })
            },
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        // The headline reads as the quote it stands in for (brief fp-2): the session's name in the
        // quote's serif, given the whole line, and under it in the author's place what became of
        // it and when, its state word in the state's own colour. The old one line cut the name to
        // make room for " · failed · 9h", and a failure read as quietly as a finished run.
        Column(
            modifier = Modifier
                .onGloballyPositioned { headlineAt.value = it.positionInRoot() }
                .widthIn(max = 340.dp)
                .padding(horizontal = 28.dp)
                // Keyed on the session, so a board that moves on still opens the row it shows.
                .pointerInput(first.openId) {
                    detectTapGestures(
                        onTap = { openNow.value(firstNow.value) },
                        onLongPress = { down ->
                            val holdSession = holdSessionNow.value
                            if (holdSession != null) {
                                holdSession(firstNow.value)
                            } else {
                                holdNow.value(headlineAt.value - railAt.value + down)
                            }
                        },
                    )
                }
                .semantics(mergeDescendants = true) {
                    contentDescription = buildString {
                        append(first.title)
                        if (quote != null) append(" · said: ").append(quote)
                        append(" · ").append(stateWord(first.state))
                        append(" · ").append(whenWords(first.state, ageMs))
                    }
                    role = Role.Button
                    onClick {
                        openNow.value(firstNow.value)
                        true
                    }
                    if (onHoldSession != null) {
                        onLongClick(label = OPEN_IN_OPENCODE) {
                            holdSessionNow.value?.invoke(firstNow.value)
                            true
                        }
                    }
                },
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text(
                text = first.title,
                style = QuoteStyle.copy(shadow = shadow),
                color = PrintInk.copy(alpha = if (dim) 0.78f else 1f),
                textAlign = TextAlign.Center,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (quote != null) {
                Spacer(Modifier.height(4.dp))
                Text(
                    text = "“$quote”",
                    style = QuoteStyle.copy(shadow = shadow),
                    color = PrintInk.copy(alpha = if (dim) 0.78f else 1f),
                    textAlign = TextAlign.Center,
                    maxLines = quoteLines,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Spacer(Modifier.height(4.dp))
            Text(
                text = buildAnnotatedString {
                    // Dims with the rest of the line under Silent (the clock cluster's dim).
                    val word = stateColor(first.state, accent)
                    withStyle(SpanStyle(color = if (dim) word.copy(alpha = word.alpha * 0.67f) else word)) {
                        append(stateWord(first.state).uppercase())
                    }
                    append(" · ")
                    append(whenWords(first.state, ageMs).uppercase())
                },
                style = RailMetaStyle.copy(shadow = shadow),
                color = PrintInk.copy(alpha = if (dim) 0.52f else 0.78f),
                maxLines = 1,
                softWrap = false,
            )
        }
        Row {
            for ((index, session) in sessions.withIndex()) {
                val age = remember(session, readAtMs) { SessionRules.ageMs(readAtMs, session.sinceMs) }
                // Keyed by the session (brief fl-1): a board that reorders moves a mark's
                // remembered position with its row, never onto its neighbour.
                key(session.openId) {
                    Mark(
                        session = session,
                        index = index,
                        ageMs = age,
                        dim = dim,
                        accent = accent,
                        motion = motion,
                        railAt = railAt,
                        onOpen = onOpen,
                        onHold = onHold,
                        onHoldSession = onHoldSession,
                    )
                }
            }
        }
    }
}

@Composable
private fun Mark(
    session: BoardSession,
    index: Int,
    ageMs: Long,
    dim: Boolean,
    accent: Color,
    motion: RailMotion?,
    railAt: State<Offset>,
    onOpen: (BoardSession) -> Unit,
    onHold: (Offset) -> Unit,
    onHoldSession: ((BoardSession) -> Unit)?,
) {
    val openNow = rememberUpdatedState(onOpen)
    val holdNow = rememberUpdatedState(onHold)
    val holdSessionNow = rememberUpdatedState(onHoldSession)
    // The row on screen now, not the one this mark was keyed on (brief ind-2c note 4).
    val shown = rememberUpdatedState(session)
    val at = remember { mutableStateOf(Offset.Zero) }
    val dimmed = if (dim) 0.78f else 1f
    // Done is quieter than the live marks and fades with its age: still here, but quieter the
    // longer ago it finished. The whole layer fades, so the mark and its drop fade together.
    val quiet = when (session.state) {
        SessionState.Done ->
            DoneAlpha * (1f - ageMs.toFloat() / SessionRules.DONE_WINDOW_MS).coerceIn(DoneFadeFloor, 1f)
        else -> 1f
    }
    val colour = stateColor(session.state, accent)
    Box(
        modifier = Modifier
            .width(MarkTouchWidth)
            .height(MarkTouchHeight)
            .onGloballyPositioned { at.value = it.positionInRoot() }
            // Keyed on this row's session: a mark whose row changed opens what it now shows.
            .pointerInput(session.openId) {
                detectTapGestures(
                    onTap = { openNow.value(shown.value) },
                    onLongPress = { down ->
                        val holdSession = holdSessionNow.value
                        if (holdSession != null) holdSession(shown.value) else holdNow.value(at.value - railAt.value + down)
                    },
                )
            }
            .semantics {
                contentDescription = "${session.title} · ${stateWord(session.state)}"
                role = Role.Button
                onClick {
                    openNow.value(shown.value)
                    true
                }
                if (onHoldSession != null) {
                    onLongClick(label = OPEN_IN_OPENCODE) {
                        holdSessionNow.value?.invoke(shown.value)
                        true
                    }
                }
            }
            .graphicsLayer {
                // Read in draw, not in composition: the sweep moves every frame while it runs.
                val wave = motion?.sweep?.value ?: 0f
                val pulse = motion?.pulse?.value ?: 1f
                val moving = when (session.state) {
                    SessionState.Working -> sweepAlpha(wave, index)
                    SessionState.NeedsYou -> 0.6f + 0.4f * pulse
                    SessionState.Failed, SessionState.Done -> 1f
                }
                alpha = dimmed * quiet * moving
            }
            .drawBehind { markGlyph(colour) },
    )
}

/**
 * One solid mark across the middle of its box, [MarkLineY] down. The caps are inside the length, so
 * it measures what the eye sees.
 */
private fun DrawScope.markGlyph(colour: Color) {
    val y = MarkLineY.toPx()
    val cap = MarkStroke.toPx() / 2f
    val cx = size.width / 2f
    val path = Path().apply {
        moveTo(cx - MarkLength.toPx() / 2f + cap, y)
        lineTo(cx + MarkLength.toPx() / 2f - cap, y)
    }
    strokeGlyph(colour, path, MarkStroke)
}

/** The rail's two animations, off one transition: the working sweep and the needs-you pulse. */
private class RailMotion(val sweep: State<Float>, val pulse: State<Float>)

/**
 * One `rememberInfiniteTransition` for the whole rail, and none at all when nothing on the board is
 * working or waiting: a board of finished rows doesn't animate.
 */
@Composable
private fun rememberRailMotion(live: Boolean): RailMotion? {
    if (!live) return null
    val transition = rememberInfiniteTransition(label = "session-rail")
    val sweep = transition.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 2600, easing = LinearEasing),
            repeatMode = RepeatMode.Restart,
        ),
        label = "rail-sweep",
    )
    val pulse = transition.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 1500, easing = FastOutSlowInEasing),
            repeatMode = RepeatMode.Reverse,
        ),
        label = "rail-pulse",
    )
    return remember(sweep, pulse) { RailMotion(sweep, pulse) }
}

/**
 * The rail's colours, for a mark and the headline's state word alike: the wallpaper accent for a
 * question, teal for working, red failed, and the print's own ink for done (its mark fades instead).
 * PrintMute read as a dead slot on the photo.
 */
private fun stateColor(state: SessionState, accent: Color): Color = when (state) {
    SessionState.NeedsYou -> accent
    SessionState.Working -> PassRun
    SessionState.Failed -> PassFail
    SessionState.Done -> PrintInk
}

/** The headline's second line: the quote author's size, in caps with a little tracking. */
private val RailMetaStyle = QuoteAuthorStyle.copy(letterSpacing = 1.2.sp)

/**
 * How many lines the headline's quote gets at [fontScale]. On the S23 the top column has room for
 * the two serif lines at normal sizes, but on shorter phones and larger system fonts the block
 * steps down to one line and then to no quote rather than push the clock or the strip below it.
 */
private fun railQuoteLines(fontScale: Float): Int = when {
    fontScale <= 1.3f -> 2
    fontScale <= 2.0f -> 1
    else -> 0
}

/**
 * When, in the headline's words: how long a live row has been at it ("12m"), how long ago a
 * finished one ended ("9h ago", "just now").
 */
internal fun whenWords(state: SessionState, ageMs: Long): String {
    val age = ageLabel(ageMs)
    return when (state) {
        SessionState.NeedsYou, SessionState.Working -> age
        SessionState.Failed, SessionState.Done -> if (age == "now") "just now" else "$age ago"
    }
}

internal fun stateWord(state: SessionState): String = when (state) {
    SessionState.NeedsYou -> "needs you"
    SessionState.Working -> "working"
    SessionState.Failed -> "failed"
    SessionState.Done -> "finished"
}

/** `now`, `4m`, `2h`, `3d`: rule 8's age, already clamped at zero by [SessionRules.ageMs]. */
internal fun ageLabel(ageMs: Long): String = when {
    ageMs < 60_000L -> "now"
    ageMs < 3_600_000L -> "${ageMs / 60_000L}m"
    ageMs < 86_400_000L -> "${ageMs / 3_600_000L}h"
    else -> "${ageMs / 86_400_000L}d"
}

/**
 * The working marks' slow wave left to right: mark [index] peaks a beat after the one before
 * it. 0.45 is as faint as it gets, so every mark stays legible.
 */
internal fun sweepAlpha(progress: Float, index: Int): Float {
    val phase = ((progress - index * SweepStagger) % 1f + 1f) % 1f
    return 0.45f + 0.55f * (1f - abs(phase * 2f - 1f))
}
