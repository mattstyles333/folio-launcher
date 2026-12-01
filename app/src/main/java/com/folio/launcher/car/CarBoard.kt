package com.folio.launcher.car

import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.activity.compose.BackHandler
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.currentStateAsState
import com.folio.launcher.data.BoardSession
import com.folio.launcher.data.HomeUiState
import com.folio.launcher.data.OpenCodeLink
import com.folio.launcher.data.SessionGroups
import com.folio.launcher.data.SessionPeek
import com.folio.launcher.home.rememberPassClock
import com.folio.launcher.home.rememberPassMotionAllowed
import com.folio.launcher.ui.CarBodyStyle
import com.folio.launcher.ui.CarCapsStyle
import com.folio.launcher.ui.CarClockStyle
import com.folio.launcher.ui.CarCountStyle
import com.folio.launcher.ui.CarMetaStyle
import com.folio.launcher.ui.CarPageTitleStyle
import com.folio.launcher.ui.CarRowTitleStyle
import com.folio.launcher.ui.PassFail
import com.folio.launcher.ui.PassOrange
import com.folio.launcher.ui.PrintInk
import com.folio.launcher.ui.PrintMute
import com.folio.launcher.ui.VoidBlack
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlinx.coroutines.delay

/** The queue's row height and its header, at font scale 1; the window is cut from the room these leave. */
private val QueueRow = 42.dp
private val QueueHeader = 44.dp
private val QueueMore = 34.dp

/** The page's bottom strip holds the two buttons; the pane keeps clear of it. */
private val BottomBarRoom = 112.dp

/** The last texts kept while the board is up: one per page at most, never persisted. */
private const val PEEK_CACHE_MAX = 12

/**
 * The car board (brief cb-1): a landscape, large-type board of the OpenCode sessions, made to be
 * mirrored onto a car screen that takes no touch. The queue is on the left, one session's page on
 * the right, and the board turns its own pages; a tap on the phone's right half goes to the next
 * page and one on the left half to the previous. Back, Home and Close leave it.
 *
 * It reads nothing new: the queue is [HomeUiState.sessionGroups] from the poll the activity's start
 * already runs, and a page is the existing peek read ([onOpenPeek] / [onClosePeek]). Leaving the
 * board hands the window back to the activity ([onCarVisible]): portrait, screen-on cleared.
 */
@Composable
fun CarBoard(
    state: HomeUiState,
    onClose: () -> Unit,
    onBack: () -> Unit,
    onCarVisible: (Boolean) -> Unit,
    onOpenPeek: (BoardSession) -> Unit,
    onClosePeek: () -> Unit,
    onOpenSession: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    // Back leaves the board through the same release as Close (brief cb-1f note 1), before the
    // route underneath composes.
    BackHandler(onBack = onBack)
    DisposableEffect(Unit) {
        onCarVisible(true)
        onDispose {
            onCarVisible(false)
            onClosePeek()
        }
    }

    // The rows are held while the board is up: a failed read leaves the last board on screen, dimmed
    // and aged ("last seen 34s ago"), instead of blanking it (brief cb-1 states).
    val live = state.sessionGroups
    val liveReadAt = state.openCodeReadAtMs
    val held = remember { mutableStateOf(live to liveReadAt) }
    SideEffect {
        if (liveReadAt > 0L && state.openCodeLink == OpenCodeLink.Ok) {
            val previous = held.value
            if (previous.first != live || previous.second != liveReadAt) held.value = live to liveReadAt
        }
    }
    val groups = held.value.first
    val readAtMs = held.value.second

    // Cold is a value that flips once, 15 s after the last read, not something read every tick: the
    // board dims and says "last seen …" without a recomposition per second.
    var cold by remember(readAtMs) { mutableStateOf(CarBoardPlan.stale(readAtMs, System.currentTimeMillis())) }
    LaunchedEffect(readAtMs) {
        if (readAtMs <= 0L) {
            cold = true
            return@LaunchedEffect
        }
        cold = CarBoardPlan.stale(readAtMs, System.currentTimeMillis())
        if (cold) return@LaunchedEffect
        val wait = readAtMs + CarBoardPlan.STALE_MS - System.currentTimeMillis()
        if (wait > 0L) delay(wait)
        cold = true
    }

    val pages = remember(groups) { CarBoardPlan.pages(groups) }
    val queue = remember(groups) { CarBoardPlan.queue(groups) }

    val allowed = rememberPassMotionAllowed()
    val clock = rememberPassClock(live = pages.isNotEmpty())

    val refused = state.openCodeLink == OpenCodeLink.Unauthorized
    val lifecycleStarted = LocalLifecycleOwner.current.lifecycle.currentStateAsState().value
        .isAtLeast(Lifecycle.State.STARTED)

    // The board tracks its page by openId (brief cb-1f notes 4, 5 and 7): the page it is showing,
    // the last data it had of it (kept through its dwell if the session leaves the list, e.g.
    // because the read just marked its finish seen), where it stood, and a queued jump by openId.
    var showing by remember { mutableStateOf<CarPage?>(null) }
    var showingAt by remember { mutableIntStateOf(0) }
    var jumpId by remember { mutableStateOf<String?>(null) }
    var turn by remember { mutableIntStateOf(0) }

    var waitingSeen by remember { mutableStateOf<Set<String>?>(null) }
    LaunchedEffect(pages) {
        val waitingNow = pages.filter { it.group == CarGroup.Waiting }.map { it.openId }
        val before = waitingSeen
        waitingSeen = waitingNow.toSet()
        val id = showing?.openId
        val at = pages.indexOfFirst { it.openId == id }
        if (at >= 0) {
            showingAt = at
            showing = pages[at]
        } else if (id == null) {
            // The board's first page, or the clock page when there is nothing to show.
            pages.firstOrNull()?.let {
                showing = it
                showingAt = 0
            }
        }
        // else: the page left the list; it keeps the screen to the end of its dwell (note 7).
        if (before != null) {
            CarBoardPlan.newWaitingId(pages, before, id)?.let { jumpId = it }
        }
    }

    // The dwell is keyed to the displayed session and to a manual tap only (note 4): a 5 s poll that
    // changes some other row never restarts it, and it never reads a page list from a past frame.
    val pagesNow = rememberUpdatedState(pages)
    val showingNow = rememberUpdatedState(showing)
    val jumpNow = rememberUpdatedState(jumpId)
    val atNow = rememberUpdatedState(showingAt)
    LaunchedEffect(showing?.openId, turn, refused) {
        val current = showingNow.value ?: return@LaunchedEffect
        if (refused) return@LaunchedEffect
        delay(CarBoardPlan.dwellMs(current))
        val list = pagesNow.value
        val next = CarBoardPlan.nextPage(list, current.openId, jumpNow.value, atNow.value)
        jumpId = null
        showing = next
        showingAt = next?.let { page -> list.indexOfFirst { it.openId == page.openId } }?.coerceAtLeast(0) ?: 0
    }

    // The page's read: the existing peek, opened for the page that is showing and closed on leaving.
    // Stopping Folio closes it too (HomeViewModel.onStarted), so it is opened again on the next start.
    // A refused password reads nothing and pages nowhere (note 6).
    val openPeekNow = rememberUpdatedState(onOpenPeek)
    val closePeekNow = rememberUpdatedState(onClosePeek)
    LaunchedEffect(showing?.openId, lifecycleStarted, refused) {
        if (refused || !lifecycleStarted) {
            if (refused) closePeekNow.value()
            return@LaunchedEffect
        }
        val page = showingNow.value ?: run {
            closePeekNow.value()
            return@LaunchedEffect
        }
        if (state.peek?.openId != page.openId) openPeekNow.value(page.session)
    }

    // The last text each page had, so going back to it shows words at once while the fresh read runs.
    // In memory only, at most [PEEK_CACHE_MAX] entries, and the whole map dies with the board.
    val saidCache = remember { LinkedHashMap<String, String>() }
    val peek = state.peek
    LaunchedEffect(peek?.openId, peek?.readAtMs, peek?.saidMarkdown, peek?.said) {
        val read = peek ?: return@LaunchedEffect
        if (read.loading || read.saidFailed) return@LaunchedEffect
        // The board's copy comes from the pre-plain() text (brief cb-1b), so a fence is still a
        // fence and the whole block can go for one "[code]"; no message text at all keeps the card's.
        val shaped = CarBoardPlan.lastSaid(read.saidMarkdown).ifEmpty { read.said }
        if (shaped.isEmpty()) return@LaunchedEffect
        if (saidCache[read.openId] != shaped) {
            saidCache[read.openId] = shaped
            while (saidCache.size > PEEK_CACHE_MAX) {
                val oldest = saidCache.keys.firstOrNull() ?: break
                saidCache.remove(oldest)
            }
        }
    }

    val page = if (refused) null else CarBoardPlan.displayedPage(pages, showing)

    Box(
        modifier
            .fillMaxSize()
            .background(VoidBlack)
            .windowInsetsPadding(WindowInsets.safeDrawing)
            .pointerInput(pages, refused, showing, showingAt) {
                detectTapGestures { offset ->
                    if (refused) return@detectTapGestures
                    val list = pages
                    if (list.isEmpty()) return@detectTapGestures
                    val target = if (offset.x >= size.width / 2f) {
                        CarBoardPlan.nextPage(list, showing?.openId, null, showingAt)
                    } else {
                        CarBoardPlan.previousPage(list, showing?.openId)
                    } ?: return@detectTapGestures
                    jumpId = null
                    showing = target
                    showingAt = list.indexOfFirst { it.openId == target.openId }.coerceAtLeast(0)
                    turn++
                }
            },
    ) {
        if (refused) {
            Box(Modifier.fillMaxSize().padding(24.dp), contentAlignment = Alignment.Center) {
                Text(CarBoardPlan.REFUSED, style = CarBodyStyle, color = PrintInk)
            }
        } else {
            Row(
                Modifier
                    .fillMaxSize()
                    // The dim is read in draw: the board does not recompose when the read goes cold.
                    .graphicsLayer { alpha = if (cold) 0.72f else 1f },
            ) {
                QueueColumn(
                    groups = groups,
                    queue = queue,
                    marked = queue.indexOfFirst { it.openId == page?.openId },
                    readAtMs = readAtMs,
                    stale = cold,
                    clock = clock,
                    modifier = Modifier.weight(0.36f).fillMaxHeight(),
                )
                Box(Modifier.weight(0.64f).fillMaxHeight()) {
                    Crossfade(
                        targetState = page,
                        animationSpec = tween(durationMillis = if (allowed.still) 0 else 200),
                        label = "carPage",
                    ) { target ->
                        if (target == null) {
                            ClockPage(clock = clock)
                        } else {
                            SessionPage(
                                page = target,
                                // Each target draws its own read, looked up by its own openId (note 3):
                                // during a turn the outgoing page shows its cached text, never the
                                // incoming session's ask or reply.
                                peek = peek?.takeIf { it.openId == target.openId },
                                cachedSaid = saidCache[target.openId].orEmpty(),
                                readAtMs = readAtMs,
                                clock = clock,
                                index = pages.indexOfFirst { it.openId == target.openId },
                                count = pages.size,
                            )
                        }
                    }
                }
            }
        }

        BottomBar(
            page = page,
            onClose = onClose,
            onOpenSession = onOpenSession,
            modifier = Modifier
                .align(Alignment.BottomEnd)
                .padding(horizontal = 24.dp, vertical = 20.dp),
        )
    }
}

/**
 * The left column: the counts line, then the queue, one line a session, with the page's own row
 * marked. Too many to fit: the window slides around the marked row and says "+N more" under it.
 * Nothing scrolls.
 */
@Composable
private fun QueueColumn(
    groups: SessionGroups,
    queue: List<CarPage>,
    marked: Int,
    readAtMs: Long,
    stale: Boolean,
    clock: State<Long>,
    modifier: Modifier = Modifier,
) {
    val counts = remember(groups) { CarBoardPlan.counts(groups) }
    BoxWithConstraints(modifier.padding(start = 16.dp, top = 12.dp, end = 8.dp, bottom = 8.dp)) {
        val capacity = ((maxHeight - QueueHeader - QueueMore) / QueueRow).toInt().coerceAtLeast(1)
        val window = CarBoardPlan.queueWindow(queue.size, marked, capacity)
        Column(Modifier.fillMaxSize()) {
            if (stale) {
                CarTicked(
                    clock = clock,
                    style = CarCountStyle,
                    color = PrintMute,
                    spoken = "The session read is out of date",
                    maxLines = 1,
                ) { now -> CarBoardPlan.seen(readAtMs, now) }
            } else {
                Text(
                    text = counts,
                    style = CarCountStyle,
                    color = PrintInk,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Spacer(Modifier.height(6.dp))
            for (position in window.start until window.start + window.count) {
                val row = queue[position]
                QueueRowView(
                    page = row,
                    marked = position == marked,
                    readAtMs = readAtMs,
                    clock = clock,
                )
            }
            if (window.more > 0) {
                Text(
                    text = "+${window.more} more",
                    style = CarMetaStyle,
                    color = PrintMute,
                    maxLines = 1,
                    modifier = Modifier.padding(start = 10.dp, top = 4.dp),
                )
            }
        }
    }
}

/** One queue line: a waiting row's orange edge, the title, and its timer or age on the right. */
@Composable
private fun QueueRowView(
    page: CarPage,
    marked: Boolean,
    readAtMs: Long,
    clock: State<Long>,
) {
    val waiting = page.group == CarGroup.Waiting
    val ink = if (page.group == CarGroup.Failed) PassFail else PrintInk
    val spoken = remember(page, readAtMs) {
        page.session.title + " · " + CarBoardPlan.queueDetail(page, readAtMs, readAtMs)
    }
    Box(
        Modifier
            .fillMaxWidth()
            .height(QueueRow)
            .background(if (marked) PrintInk.copy(alpha = 0.12f) else Color.Transparent)
            .drawBehind {
                if (waiting) {
                    drawRect(color = PassOrange, size = Size(4.dp.toPx(), size.height))
                }
                if (marked) {
                    drawRect(
                        color = PrintInk.copy(alpha = 0.9f),
                        topLeft = Offset(size.width - 3.dp.toPx(), 0f),
                        size = Size(3.dp.toPx(), size.height),
                    )
                }
            }
            .padding(start = 12.dp, end = 8.dp)
            .clearAndSetSemantics { contentDescription = spoken },
    ) {
        Row(
            Modifier.fillMaxSize(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = page.session.title,
                style = CarRowTitleStyle,
                color = ink,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            Spacer(Modifier.width(12.dp))
            CarTicked(
                clock = clock,
                style = CarMetaStyle,
                color = PrintMute,
                spoken = spoken,
                maxLines = 1,
            ) { now ->
                CarBoardPlan.queueDetail(page, now, readAtMs)
            }
        }
    }
}

/** The page's own pane: title, meta line, the ask (waiting only), what it last said, and the page number. */
@Composable
private fun SessionPage(
    page: CarPage,
    peek: SessionPeek?,
    cachedSaid: String,
    readAtMs: Long,
    clock: State<Long>,
    index: Int,
    count: Int,
) {
    val reading = peek != null && peek.loading
    val saidFailed = peek != null && (peek.failed || peek.saidFailed)
    val said = when {
        saidFailed -> CarBoardPlan.NOT_READ
        peek != null && !peek.loading ->
            CarBoardPlan.lastSaid(peek.saidMarkdown).ifEmpty { peek.said.ifEmpty { CarBoardPlan.READING } }
        cachedSaid.isNotEmpty() -> cachedSaid
        else -> CarBoardPlan.READING
    }
    val saidLabel = if (reading && cachedSaid.isNotEmpty()) {
        "LAST SAID · ${CarBoardPlan.READING}"
    } else {
        "LAST SAID"
    }
    val spokenMeta = remember(page, readAtMs) {
        CarBoardPlan.metaLine(page, readAtMs, readAtMs)
    }
    val ask = remember(peek?.asks, peek?.asksFailed) { peek?.asks?.let { CarBoardPlan.ask(it) } }

    BoxWithConstraints(
        Modifier
            .fillMaxSize()
            .padding(start = 12.dp, end = 24.dp, top = 12.dp, bottom = BottomBarRoom),
    ) {
        val density = LocalDensity.current
        val titleLine = with(density) { CarPageTitleStyle.lineHeight.toDp() }
        val metaLine = with(density) { CarMetaStyle.fontSize.toDp() } * 1.4f
        val capsLine = with(density) { CarCapsStyle.fontSize.toDp() } * 1.4f
        val bodyLine = with(density) { CarBodyStyle.lineHeight.toDp() }
        val waiting = page.group == CarGroup.Waiting
        // What the fixed parts take at worst (a two-line title, its spacers, both small labels, the
        // page number); the page has this much to share between the ask and LAST SAID.
        val fixed = titleLine * 2 + 8.dp + metaLine + 20.dp + capsLine + 4.dp + 5.dp + metaLine +
            (if (waiting) 20.dp else 0.dp)
        val free = (maxHeight - fixed).coerceAtLeast(0.dp)
        // The ask takes at most about 45 % of it and never the last three lines of LAST SAID (note 2).
        val askRoom = minOf(free * 0.45f, (free - bodyLine * 3).coerceAtLeast(0.dp))

        Column(Modifier.fillMaxSize()) {
            Text(
                text = page.session.title,
                style = CarPageTitleStyle,
                color = PrintInk,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            Spacer(Modifier.height(8.dp))
            CarTicked(
                clock = clock,
                style = CarMetaStyle,
                color = PrintMute,
                spoken = spokenMeta,
                maxLines = 1,
            ) { now ->
                CarBoardPlan.metaLine(page, now, readAtMs)
            }
            Spacer(Modifier.height(20.dp))

            if (waiting && askRoom > 1.dp) {
                AskBlock(ask = ask, peek = peek, maxHeight = askRoom)
                Spacer(Modifier.height(20.dp))
            }

            Text(saidLabel, style = CarCapsStyle, color = PrintMute, maxLines = 1)
            Spacer(Modifier.height(4.dp))
            SaidPane(
                said = said,
                muted = saidFailed || ((peek == null || reading) && cachedSaid.isEmpty()),
                modifier = Modifier.weight(1f),
            )
            Spacer(Modifier.height(5.dp))
            if (count > 0) {
                Text(
                    text = "${index + 1} / $count",
                    style = CarMetaStyle,
                    color = PrintMute,
                    maxLines = 1,
                )
            }
        }
    }
}

/**
 * The waiting page's ask, cut to the room the page can give it (brief cb-1f note 2): the label, the
 * heading, as many numbered options as fit with one "+N more in OpenCode" line reserved when the
 * list is cut. Its own height never grows past [maxHeight], so LAST SAID keeps its three lines.
 */
@Composable
private fun AskBlock(ask: CarAsk?, peek: SessionPeek?, maxHeight: Dp) {
    val density = LocalDensity.current
    val capsLine = with(density) { CarCapsStyle.fontSize.toDp() } * 1.4f
    val headingLine = with(density) { CarRowTitleStyle.lineHeight.toDp() }
    val optionLine = with(density) { CarBodyStyle.lineHeight.toDp() }
    val moreLine = with(density) { CarMetaStyle.fontSize.toDp() } * 1.4f

    Column(
        Modifier
            .fillMaxWidth()
            .heightIn(max = maxHeight)
            .clipToBounds(),
    ) {
        Text("ASKS", style = CarCapsStyle, color = PassOrange, maxLines = 1)
        Spacer(Modifier.height(4.dp))
        if (ask == null) {
            Text(
                text = if (peek?.asksFailed == true) CarBoardPlan.NOT_READ else CarBoardPlan.READING,
                style = CarBodyStyle,
                color = PrintMute,
            )
            return@Column
        }
        val room = (maxHeight - capsLine - 4.dp).coerceAtLeast(0.dp)
        val headingLines = if (room >= headingLine) minOf(2, (room / headingLine).toInt()) else 1
        val headingRoom = (headingLine * headingLines).coerceAtMost(room)
        Text(
            text = ask.heading,
            style = CarRowTitleStyle,
            color = PrintInk,
            maxLines = headingLines,
            overflow = TextOverflow.Ellipsis,
        )
        val optionsRoom = (room - headingRoom - 4.dp).coerceAtLeast(0.dp)
        val reserveMore = ask.items.isNotEmpty() || ask.moreAsks
        val roomForItems = if (reserveMore) (optionsRoom - moreLine).coerceAtLeast(0.dp) else optionsRoom
        val fits = (roomForItems / optionLine).toInt().coerceAtLeast(0)
        val shown = minOf(fits, ask.items.size)
        ask.items.take(shown).forEachIndexed { number, label ->
            Text(
                text = "${number + 1}. $label",
                style = CarBodyStyle,
                color = PrintInk,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        val cut = ask.items.size - shown
        when {
            cut > 0 -> Text(
                text = "+$cut ${CarBoardPlan.MORE_IN_OPENCODE}",
                style = CarMetaStyle,
                color = PrintMute,
                maxLines = 1,
                modifier = Modifier.padding(top = 2.dp),
            )
            ask.moreAsks -> Text(
                text = CarBoardPlan.MORE_IN_OPENCODE,
                style = CarMetaStyle,
                color = PrintMute,
                maxLines = 1,
                modifier = Modifier.padding(top = 2.dp),
            )
        }
    }
}

/** What the session last said, clipped to the room left (an ellipsis), never scrolled. */
@Composable
private fun SaidPane(said: String, muted: Boolean, modifier: Modifier = Modifier) {
    BoxWithConstraints(modifier.fillMaxWidth()) {
        val linePx = with(LocalDensity.current) { CarBodyStyle.lineHeight.toPx() }.coerceAtLeast(1f)
        val lines = (constraints.maxHeight / linePx).toInt().coerceAtLeast(1)
        Text(
            text = said,
            style = CarBodyStyle,
            color = if (muted) PrintMute else PrintInk,
            maxLines = lines,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/** No sessions at all: the clock, large, and the one line that says the pass is empty. */
@Composable
private fun ClockPage(clock: State<Long>) {
    // Read here, not held in a static field: the phone's own 24-hour shape, and a locale change is
    // a new composition (lint's ConstantLocale).
    val format = remember { DateTimeFormatter.ofPattern("HH:mm", Locale.getDefault()) }
    Column(
        Modifier
            .fillMaxSize()
            .padding(start = 12.dp, end = 24.dp, bottom = BottomBarRoom),
        verticalArrangement = Arrangement.Center,
    ) {
        CarTicked(
            clock = clock,
            style = CarClockStyle,
            color = PrintInk,
            spoken = "The time",
            maxLines = 1,
        ) { now ->
            format.format(Instant.ofEpochMilli(now).atZone(ZoneId.systemDefault()))
        }
        Spacer(Modifier.height(8.dp))
        Text(CarBoardPlan.NOTHING, style = CarBodyStyle, color = PrintMute, maxLines = 1)
    }
}

/**
 * The page's two buttons, large enough for a car screen seen at arm's length: the owner's route to
 * OpenCode's own voice call, and the way out. Only Close on a page that has no session to open.
 */
@Composable
private fun BottomBar(
    page: CarPage?,
    onClose: () -> Unit,
    onOpenSession: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val open = rememberUpdatedState(onOpenSession)
    Row(modifier, horizontalArrangement = Arrangement.spacedBy(16.dp)) {
        if (page != null) {
            val id = page.openId
            Button(
                onClick = { open.value(id) },
                modifier = Modifier.height(64.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = PrintInk,
                    contentColor = VoidBlack,
                ),
            ) {
                Text("Open in OpenCode", fontSize = 22.sp)
            }
        }
        OutlinedButton(
            onClick = onClose,
            modifier = Modifier.height(64.dp),
            border = BorderStroke(1.dp, PrintMute),
            colors = ButtonDefaults.outlinedButtonColors(contentColor = PrintInk),
        ) {
            Text("Close", fontSize = 22.sp)
        }
    }
}

/**
 * One live line of text, laid out and drawn from the ticker in the layout/draw phases: a value that
 * changes every second relayouts its own words and nothing above it (the pass's TickedText, kept
 * here because that one is private). [spoken] is a still label for TalkBack, never the tick.
 */
@Composable
private fun CarTicked(
    clock: State<Long>,
    style: TextStyle,
    color: Color,
    spoken: String,
    maxLines: Int,
    modifier: Modifier = Modifier,
    text: (Long) -> String,
) {
    val measurer = rememberTextMeasurer()
    val laid = remember { mutableStateOf<TextLayoutResult?>(null) }
    Box(
        modifier
            .clearAndSetSemantics { contentDescription = spoken }
            .drawBehind { laid.value?.let { drawText(it, color = color) } }
            .layout { measurable, constraints ->
                val result = measurer.measure(
                    text = text(clock.value),
                    style = style,
                    overflow = TextOverflow.Ellipsis,
                    maxLines = maxLines,
                    constraints = if (constraints.hasBoundedWidth) {
                        Constraints(maxWidth = constraints.maxWidth)
                    } else {
                        Constraints()
                    },
                )
                laid.value = result
                val inner = measurable.measure(Constraints())
                layout(result.size.width, result.size.height) { inner.place(0, 0) }
            },
    )
}
