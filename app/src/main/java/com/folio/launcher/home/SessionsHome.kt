package com.folio.launcher.home

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.layout
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.folio.launcher.data.AskKind
import com.folio.launcher.data.BoardSession
import com.folio.launcher.data.OpenCodeLink
import com.folio.launcher.data.SessionGroups
import com.folio.launcher.data.SessionRules
import com.folio.launcher.data.SessionState
import com.folio.launcher.ui.PassAskStyle
import com.folio.launcher.ui.PassCapsStyle
import com.folio.launcher.ui.PassFail
import com.folio.launcher.ui.PassOrange
import com.folio.launcher.ui.PassTimerStyle
import com.folio.launcher.ui.PassTitleStyle
import com.folio.launcher.ui.PrintInk
import com.folio.launcher.ui.PrintMute
import com.folio.launcher.ui.QuoteStyle
import kotlinx.coroutines.delay

/** The sessions home's ground: VoidBlack, lifting a touch at the top (drawn once, no layer). */
internal val PassGroundTop = Color(0xFF0B0C0E)

/** How long a read may be old before the pass is drawn as yesterday's news. */
private const val PASS_STALE_MS = 15_000L

/**
 * The whole home's one ticker (brief sh-2a): once a second while Folio is started and a waiting or
 * a running row is on show, otherwise once a minute. It is a [State] so nothing but the timer and
 * "last seen" texts reads it — the rows themselves never recompose on a tick.
 */
@Composable
fun rememberPassClock(live: Boolean): State<Long> {
    val clock = remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(live) {
        while (true) {
            clock.longValue = System.currentTimeMillis()
            delay(if (live) 1_000L else 60_000L)
        }
    }
    return clock
}

/**
 * The pass (brief sh-2a): the clock's alone is above; here, in the room between it and the
 * now-playing strip, the counts, then the waiting tickets (orange, with their wait), the running
 * rows (with their run), and the finished rows (with how long ago). It never scrolls: [passPlan]
 * decides what fits, and a cut group ends in its "+N more" row (the board, `SessionsBoard`, holds
 * the rest). [availableDp] is the whole pass's room; the header's height comes off it first.
 */
@Composable
fun SessionsHome(
    groups: SessionGroups,
    link: OpenCodeLink,
    readAtMs: Long,
    clock: State<Long>,
    quote: String,
    availableDp: Float,
    onOpen: (BoardSession) -> Unit,
    onMore: (PassGroup) -> Unit,
    onOpenSettings: () -> Unit,
    modifier: Modifier = Modifier,
) {
    // A derived read: the pass dims once when the read goes cold, not on every tick.
    val stale by remember(link, readAtMs) {
        derivedStateOf {
            link == OpenCodeLink.Unreachable ||
                (link == OpenCodeLink.Ok && readAtMs > 0L && clock.value - readAtMs >= PASS_STALE_MS)
        }
    }
    val refused = link == OpenCodeLink.Unauthorized
    val hasCounts = groups.waiting.isNotEmpty() || groups.running.isNotEmpty() || groups.finished.isNotEmpty()
    val showHeader = stale || refused || hasCounts
    val rowsDp = (availableDp - if (showHeader) PassMetrics.HEADER else 0f).coerceAtLeast(0f)
    val plan = passPlan(rowsDp, groups.waiting.size, groups.running.size, groups.finished.size)

    Column(modifier.fillMaxWidth()) {
        if (showHeader) {
            PassHeader(
                groups = groups,
                stale = stale,
                refused = refused,
                readAtMs = readAtMs,
                clock = clock,
                onOpenSettings = onOpenSettings,
            )
        }
        Column(
            Modifier
                .fillMaxWidth()
                .alpha(if (stale) 0.6f else 1f),
        ) {
            if (plan.empty) {
                // A pass with nothing on it says so; a pass whose rows could not fit stays blank
                // rather than claim there is nothing (a phone this cramped has its header counts).
                if (!hasCounts && link == OpenCodeLink.Ok) EmptyPass(quote)
            } else {
                PlanRows(plan = plan, groups = groups, readAtMs = readAtMs, clock = clock, onOpen = onOpen, onMore = onMore)
            }
        }
    }
}

/** The counts line, the cold read's "last seen", or the refused password's way into Settings. */
@Composable
private fun PassHeader(
    groups: SessionGroups,
    stale: Boolean,
    refused: Boolean,
    readAtMs: Long,
    clock: State<Long>,
    onOpenSettings: () -> Unit,
) {
    Box(
        Modifier
            .fillMaxWidth()
            .height(PassMetrics.HEADER.dp),
        contentAlignment = Alignment.CenterStart,
    ) {
        when {
            refused -> {
                val settingsNow = rememberUpdatedState(onOpenSettings)
                Text(
                    text = "OpenCode refused the password · Settings",
                    style = PassCapsStyle,
                    color = PassOrange,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier
                        .pointerInput(Unit) { detectTapGestures(onTap = { settingsNow.value() }) }
                        .clearAndSetSemantics {
                            contentDescription = "OpenCode refused the password. Open Settings"
                            role = Role.Button
                            onClick {
                                settingsNow.value()
                                true
                            }
                        },
                )
            }
            stale -> LastSeenText(clock, readAtMs)
            else -> Text(
                text = countsLine(groups),
                style = PassCapsStyle,
                color = PrintMute,
                maxLines = 1,
            )
        }
    }
}

/**
 * The cold read's one line. Its own composable so a tick recomposes this text and nothing else;
 * with no read ever landed there is no time to be seen, just the link.
 */
@Composable
private fun LastSeenText(clock: State<Long>, readAtMs: Long) {
    // TalkBack gets a still label, not a number that changes every second.
    val spoken = if (readAtMs > 0L) "OpenCode hasn't answered for a while" else "OpenCode is unreachable"
    TickedText(clock, PassCapsStyle, PrintMute, spoken) { now ->
        if (readAtMs > 0L) passSeen(now - readAtMs) else "OpenCode unreachable"
    }
}

/** "2 NEED YOU · 3 RUNNING · 4 DONE": a zero group is left out, digits in Monospace. */
private fun countsLine(groups: SessionGroups): AnnotatedString = buildAnnotatedString {
    fun part(count: Int, label: String, color: Color) {
        if (count <= 0) return
        if (length > 0) {
            withStyle(SpanStyle(fontFamily = FontFamily.Monospace, color = PrintMute)) { append(" · ") }
        }
        withStyle(SpanStyle(fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Medium, color = color)) {
            append(count.toString())
        }
        append(" ")
        withStyle(SpanStyle(color = color, letterSpacing = 1.8.sp)) { append(label) }
    }
    part(groups.waiting.size, "NEED YOU", PassOrange)
    part(groups.running.size, "RUNNING", PrintInk)
    part(groups.finished.size, "DONE", PrintMute)
}

/** Nothing waiting, running or finished, and the link is good: a ticket-shaped line and the quote. */
@Composable
private fun EmptyPass(quote: String) {
    Column(Modifier.fillMaxWidth().padding(top = 4.dp)) {
        Box(
            Modifier
                .fillMaxWidth()
                .height(PassMetrics.TICKET_ONE_LINE.dp)
                .drawBehind {
                    val stroke = 1.dp.toPx()
                    drawRoundRect(
                        color = PrintMute.copy(alpha = 0.55f),
                        cornerRadius = CornerRadius(4.dp.toPx()),
                        style = Stroke(
                            width = stroke,
                            pathEffect = PathEffect.dashPathEffect(floatArrayOf(8f, 5f)),
                        ),
                    )
                }
                .padding(horizontal = 12.dp),
            contentAlignment = Alignment.CenterStart,
        ) {
            Text("Nothing on the pass", style = PassAskStyle, color = PrintMute)
        }
        if (quote.isNotEmpty()) {
            Text(
                text = "“$quote”",
                style = QuoteStyle,
                color = PrintInk.copy(alpha = 0.88f),
                maxLines = 3,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(top = 18.dp, start = 4.dp, end = 4.dp),
            )
        }
    }
}

/** The plan's rows, with a gap only between two groups that are actually drawn. */
@Composable
private fun PlanRows(
    plan: PassPlan,
    groups: SessionGroups,
    readAtMs: Long,
    clock: State<Long>,
    onOpen: (BoardSession) -> Unit,
    onMore: (PassGroup) -> Unit,
) {
    var drawn = false
    Column(Modifier.fillMaxWidth()) {
        if (plan.waitingShown > 0) {
            for (session in groups.waiting.take(plan.waitingShown)) {
                WaitingTicket(session, readAtMs, clock, plan.ticketLines, onOpen)
            }
            if (plan.waitingMore > 0) {
                MoreRow(
                    label = "+${plan.waitingMore} more waiting",
                    spoken = "${plan.waitingMore} more waiting",
                    onTap = { onMore(PassGroup.Waiting) },
                )
            }
            drawn = true
        }
        if (plan.runningShown > 0) {
            if (drawn) Spacer(Modifier.height(PassMetrics.GROUP_GAP.dp))
            for (session in groups.running.take(plan.runningShown)) {
                RunningRow(session, readAtMs, clock, onOpen)
            }
            if (plan.runningMore > 0) {
                MoreRow(
                    label = "+${plan.runningMore} more running",
                    spoken = "${plan.runningMore} more running",
                    onTap = { onMore(PassGroup.Running) },
                )
            }
            drawn = true
        }
        if (plan.finishedShown > 0) {
            if (drawn) Spacer(Modifier.height(PassMetrics.GROUP_GAP.dp))
            for (session in groups.finished.take(plan.finishedShown)) {
                FinishedRow(session, readAtMs, clock, onOpen)
            }
            if (plan.finishedMore > 0) {
                MoreRow(
                    label = "+${plan.finishedMore} more done",
                    spoken = "${plan.finishedMore} more finished",
                    onTap = { onMore(PassGroup.Finished) },
                )
            }
        }
    }
}

/**
 * A waiting ticket (brief sh-2a): two lines under a 3 dp orange edge and a dashed perforation; the
 * title and its wait on the first, the project and what is asked on the second. One line when the
 * plan had to collapse them. The edge is the only orange on the pass: orange means "answer me".
 */
@Composable
internal fun WaitingTicket(
    session: BoardSession,
    readAtMs: Long,
    clock: State<Long>,
    lines: Int,
    onOpen: (BoardSession) -> Unit,
) {
    val open = rememberUpdatedState(onOpen)
    val twoLines = lines >= 2
    Row(
        Modifier
            .fillMaxWidth()
            .height(ticketHeight(lines).dp)
            .pointerInput(session.openId) { detectTapGestures(onTap = { open.value(session) }) }
            .clearAndSetSemantics {
                contentDescription = waitingDescription(session, readAtMs)
                role = Role.Button
                onClick {
                    open.value(session)
                    true
                }
            }
            .drawBehind {
                drawRect(color = PassOrange, size = Size(3.dp.toPx(), size.height))
                if (twoLines) {
                    val y = size.height - 0.5.dp.toPx()
                    drawLine(
                        color = PrintMute.copy(alpha = 0.45f),
                        start = Offset(12.dp.toPx(), y),
                        end = Offset(size.width - 12.dp.toPx(), y),
                        strokeWidth = 1.dp.toPx(),
                        pathEffect = PathEffect.dashPathEffect(floatArrayOf(6f, 5f)),
                    )
                }
            }
            .padding(start = 12.dp, end = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        val since = session.waitingSinceMs ?: session.sinceMs
        if (twoLines) {
            Column(Modifier.fillMaxWidth()) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = session.title,
                        style = PassTitleStyle,
                        color = PrintInk,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    Spacer(Modifier.width(8.dp))
                    PassTimerText(clock, readAtMs, since, PassOrange)
                }
                Text(
                    text = askLine(session),
                    style = PassAskStyle,
                    color = PrintMute,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        } else {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = session.title,
                    style = PassTitleStyle,
                    color = PrintInk,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                Spacer(Modifier.width(8.dp))
                PassTimerText(clock, readAtMs, since, PassOrange)
            }
        }
    }
}

/** A running row: title, project, a dot per running subagent, the run's timer, a quiet track. */
@Composable
internal fun RunningRow(
    session: BoardSession,
    readAtMs: Long,
    clock: State<Long>,
    onOpen: (BoardSession) -> Unit,
) {
    val open = rememberUpdatedState(onOpen)
    Row(
        Modifier
            .fillMaxWidth()
            .height(PassMetrics.RUNNING_ROW.dp)
            .pointerInput(session.openId) { detectTapGestures(onTap = { open.value(session) }) }
            .clearAndSetSemantics {
                contentDescription = runningDescription(session, readAtMs)
                role = Role.Button
                onClick {
                    open.value(session)
                    true
                }
            }
            .drawBehind {
                val y = size.height - 0.5.dp.toPx()
                drawLine(
                    color = PrintMute.copy(alpha = 0.3f),
                    start = Offset(0f, y),
                    end = Offset(size.width, y),
                    strokeWidth = 1.dp.toPx(),
                )
            }
            .padding(horizontal = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = session.title,
            style = PassTitleStyle,
            color = PrintInk,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        session.project?.let {
            Spacer(Modifier.width(8.dp))
            Text(
                text = it,
                style = PassAskStyle,
                color = PrintMute,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.widthIn(max = 120.dp),
            )
        }
        if (session.runningChildren > 0) {
            Spacer(Modifier.width(8.dp))
            AgentDots(session.runningChildren)
        }
        Spacer(Modifier.width(10.dp))
        PassTimerText(clock, readAtMs, session.startedMs ?: session.sinceMs, PrintInk)
    }
}

/** Up to six dots, one per running subagent, then the count that didn't fit. */
@Composable
private fun AgentDots(count: Int) {
    Row(horizontalArrangement = Arrangement.spacedBy(3.dp), verticalAlignment = Alignment.CenterVertically) {
        repeat(count.coerceAtMost(6)) {
            Box(
                Modifier
                    .size(4.dp)
                    .clip(CircleShape)
                    .background(PrintInk.copy(alpha = 0.8f)),
            )
        }
        if (count > 6) {
            Text(
                text = "+${count - 6}",
                style = PassAskStyle,
                color = PrintMute,
                maxLines = 1,
            )
        }
    }
}

/**
 * A finished run's compact row: the mark (unread, read, failed), the title, how long ago. Read and
 * unread differ by ink alone; a failure is a cross and a struck title, never orange.
 */
@Composable
internal fun FinishedRow(
    session: BoardSession,
    readAtMs: Long,
    clock: State<Long>,
    onOpen: (BoardSession) -> Unit,
) {
    val open = rememberUpdatedState(onOpen)
    val failed = session.state == SessionState.Failed
    val ink = when {
        failed -> PassFail
        session.unread -> PrintInk
        else -> PrintMute
    }
    Row(
        Modifier
            .fillMaxWidth()
            .height(PassMetrics.FINISHED_ROW.dp)
            .pointerInput(session.openId) { detectTapGestures(onTap = { open.value(session) }) }
            .clearAndSetSemantics {
                contentDescription = finishedDescription(session, readAtMs)
                role = Role.Button
                onClick {
                    open.value(session)
                    true
                }
            }
            .padding(horizontal = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Canvas(Modifier.size(12.dp)) {
            val colour = when {
                failed -> PassFail
                session.unread -> PrintInk
                else -> PrintMute
            }
            if (failed) {
                val inset = size.width * 0.18f
                val stroke = 1.4.dp.toPx()
                drawLine(colour, Offset(inset, inset), Offset(size.width - inset, size.height - inset), stroke)
                drawLine(colour, Offset(size.width - inset, inset), Offset(inset, size.height - inset), stroke)
            } else if (session.unread) {
                drawCircle(colour, radius = size.width * 0.3f)
            } else {
                // A tick, drawn as two strokes so it needs no glyph the platform might not have.
                val stroke = 1.4.dp.toPx()
                drawLine(colour, Offset(size.width * 0.18f, size.height * 0.55f), Offset(size.width * 0.42f, size.height * 0.8f), stroke)
                drawLine(colour, Offset(size.width * 0.42f, size.height * 0.8f), Offset(size.width * 0.84f, size.height * 0.22f), stroke)
            }
        }
        Spacer(Modifier.width(8.dp))
        Text(
            text = session.title,
            style = PassAskStyle,
            color = ink,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            textDecoration = if (failed) TextDecoration.LineThrough else null,
            modifier = Modifier.weight(1f),
        )
        Spacer(Modifier.width(8.dp))
        FinishedAgo(clock, readAtMs, session.finishedMs ?: session.sinceMs, if (failed) PassFail else PrintMute)
    }
}

/** "+N more waiting": its own row (counted by the plan), and the way to the board. */
@Composable
internal fun MoreRow(label: String, spoken: String, onTap: () -> Unit) {
    val tap = rememberUpdatedState(onTap)
    Box(
        Modifier
            .fillMaxWidth()
            .height(PassMetrics.MORE_ROW.dp)
            .pointerInput(spoken) { detectTapGestures(onTap = { tap.value() }) }
            .clearAndSetSemantics {
                contentDescription = spoken
                role = Role.Button
                onClick {
                    tap.value()
                    true
                }
            }
            .padding(start = 4.dp),
        contentAlignment = Alignment.CenterStart,
    ) {
        Text(
            text = "$label  ›",
            style = PassCapsStyle,
            color = PrintMute,
            maxLines = 1,
        )
    }
}

/** The ticking wait or run. */
@Composable
private fun PassTimerText(clock: State<Long>, readAtMs: Long, sinceMs: Long, color: Color) {
    TickedText(clock, PassTimerStyle, color) { now -> passTimer(passAgeMs(now, readAtMs, sinceMs)) }
}

@Composable
private fun FinishedAgo(clock: State<Long>, readAtMs: Long, finishedMs: Long, color: Color) {
    TickedText(clock, PassTimerStyle, color) { now -> passAgo(passAgeMs(now, readAtMs, finishedMs)) }
}

/**
 * A text whose words come from the ticker, read in the layout phase (brief sh-2a, as the pull is
 * read in draw): a tick re-lays this leaf out and repaints it, and the rows, the header and the
 * board around it are never recomposed. The layout it measures is the layout it draws.
 */
@Composable
private fun TickedText(
    clock: State<Long>,
    style: TextStyle,
    color: Color,
    spoken: String? = null,
    text: (Long) -> String,
) {
    val measurer = rememberTextMeasurer()
    Box(
        Modifier
            .then(
                if (spoken == null) {
                    Modifier
                } else {
                    Modifier.clearAndSetSemantics { contentDescription = spoken }
                },
            )
            .layout { _, _ ->
                // The leaf's size follows its words: a wider hour still fits the row.
                val laid = measurer.measure(text(clock.value), style, maxLines = 1)
                layout(laid.size.width, laid.size.height) { }
            }
            .drawWithCache {
                // And the paint follows them from the draw phase: a tick that keeps the same width
                // (Monospace's whole point) still repaints, and nothing upstream recomposes.
                val laid = measurer.measure(text(clock.value), style, maxLines = 1)
                onDrawBehind { drawText(laid, color = color) }
            },
    )
}

// The rows' spoken labels are made from the read's own age, never the tick's, so a row is not
// re-announced every second (brief sh-2a, accessibility).

/** "2 questions · <headline>", "permission · <headline>", or "asking…" while it is not known. */
private fun askLine(session: BoardSession): String {
    val headline = session.askHeadline
    val asked = when {
        headline.isNullOrBlank() -> "asking…"
        session.askKind == AskKind.Permission -> "permission · $headline"
        session.askCount > 1 -> "${session.askCount} questions · $headline"
        else -> headline
    }
    return listOfNotNull(session.project?.takeIf { it.isNotBlank() }, asked).joinToString(" · ")
}

private fun waitingDescription(session: BoardSession, readAtMs: Long): String {
    val age = SessionRules.ageMs(readAtMs, session.waitingSinceMs ?: session.sinceMs)
    return parts(
        session.title,
        session.project,
        "needs you",
        "waiting ${minutesWords(age)}",
    )
}

private fun runningDescription(session: BoardSession, readAtMs: Long): String {
    val age = SessionRules.ageMs(readAtMs, session.startedMs ?: session.sinceMs)
    val agents = session.runningChildren
    return parts(
        session.title,
        session.project,
        "running ${minutesWords(age)}",
        if (agents > 0) "$agents ${if (agents == 1) "agent" else "agents"}" else null,
    )
}

private fun finishedDescription(session: BoardSession, readAtMs: Long): String {
    if (session.state == SessionState.Failed) return parts(session.title, session.project, "failed")
    val age = SessionRules.ageMs(readAtMs, session.finishedMs ?: session.sinceMs)
    return parts(
        session.title,
        session.project,
        "finished ${agoWords(age)}",
        if (session.unread) "unread" else null,
    )
}

/** The spoken parts, in order, with the empty and unknown ones left out. */
private fun parts(vararg values: String?): String =
    values.filterNotNull().filter { it.isNotBlank() }.joinToString(", ")

private fun minutesWords(ageMs: Long): String {
    val minutes = ageMs.coerceAtLeast(0L) / 60_000L
    return when {
        minutes < 1L -> "less than a minute"
        minutes == 1L -> "1 minute"
        else -> "$minutes minutes"
    }
}

private fun agoWords(ageMs: Long): String {
    val minutes = ageMs.coerceAtLeast(0L) / 60_000L
    return when {
        minutes < 1L -> "less than a minute ago"
        minutes == 1L -> "1 minute ago"
        minutes < 60L -> "$minutes minutes ago"
        else -> "${minutes / 60L} ${if (minutes / 60L == 1L) "hour" else "hours"} ago"
    }
}
