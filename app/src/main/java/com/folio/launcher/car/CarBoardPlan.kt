package com.folio.launcher.car

import com.folio.launcher.data.BoardSession
import com.folio.launcher.data.PeekAsk
import com.folio.launcher.data.PeekAskKind
import com.folio.launcher.data.PeekText
import com.folio.launcher.data.SessionGroups
import com.folio.launcher.data.SessionState
import com.folio.launcher.home.passAgo
import com.folio.launcher.home.passAgeMs
import com.folio.launcher.home.passSeen
import com.folio.launcher.home.passTimer

/**
 * The car board's pure half (brief cb-1): the page order, the queue's window, what each page and
 * the counts line say, and the paging rules — from values alone, no Android, no Compose, no clock.
 * [CarBoard] draws exactly what this says, and a scratch harness outside the app can run it.
 *
 * The board is made to be mirrored onto a car screen that takes no touch, so it pages itself: a
 * page dwells, then the next one shows. The queue on the left is the whole list, windowed around
 * the page that is showing.
 */

/** Which of the board's four groups a page is in. The order is both the page and the queue order. */
enum class CarGroup { Waiting, Running, Unread, Failed }

/** One page: one session, and the group it is in. */
data class CarPage(val group: CarGroup, val session: BoardSession) {
    /** The session a page is about: its title's id, and what "Open in OpenCode" opens. */
    val openId: String get() = session.openId
}

/**
 * The left column's queue cut to what fits: [start] is the first row drawn, [count] how many rows
 * are drawn, and [more] the rows left out (said as one "+N more" line under the window).
 */
data class CarQueueWindow(val start: Int, val count: Int, val more: Int)

/**
 * The open ask on a waiting page, as the pane draws it: the heading (a form's title, or a
 * permission's action), the numbered options' labels, and whether more is left for OpenCode itself.
 */
data class CarAsk(val heading: String, val items: List<String>, val moreAsks: Boolean)

/** The line heights a waiting page's ask and LAST SAID are measured with, in dp (brief cb-1g B). */
data class CarAskLines(
    /** The ASKS and LAST SAID labels (one caps line). */
    val caps: Float = 24f,
    /** One heading line. */
    val heading: Float = 30f,
    /** One numbered option. */
    val option: Float = 30f,
    /** The "+N more in OpenCode" line. */
    val more: Float = 24f,
    /** One line of LAST SAID. */
    val body: Float = 30f,
)

/**
 * How much of a waiting page's free height the ask takes and what is left for LAST SAID (brief
 * cb-1g B): the ask is laid out first, always gets its heading and two options (or the whole ask
 * when it is shorter) plus the "+N more" line when it is cut, may take up to 60 % of the free
 * height, and LAST SAID — label and all — is dropped entirely when less than one body line remains.
 */
data class CarAskFit(
    val headingLines: Int,
    val options: Int,
    /** The "+N more in OpenCode" line is drawn (the list is cut, or another ask is waiting). */
    val more: Boolean,
    /** The exact height the ask block takes. */
    val usedDp: Float,
    /** Body lines left for LAST SAID; 0 = draw neither its label nor its text. */
    val saidLines: Int,
)

object CarBoardPlan {
    /** The board turns at most this many pages: the queue can be longer. */
    const val MAX_PAGES = 12

    /** The queue's default window, for the harness and for a cramped pane. */
    const val QUEUE_ROWS = 6

    /** How long a page stays: a waiting page a little longer, because it is the one to act on. */
    const val DWELL_MS = 12_000L
    const val DWELL_WAITING_MS = 20_000L

    /** A read older than this is drawn as yesterday's news (the same 15 s as the pass). */
    const val STALE_MS = 15_000L

    /** What one page's "last said" may hold: it is clipped with an ellipsis, never scrolled. */
    const val MAX_SAID_CHARS = 900

    /** Numbered options on one page; the rest is one "more in OpenCode" line. */
    const val MAX_ASKS = 6

    /** Fenced code is not read from the driver's seat: one line stands in for the whole block. */
    const val CODE_LINE = "[code]"

    const val NOTHING = "Nothing on the pass"
    const val REFUSED = "OpenCode refused the password"
    const val READING = "reading…"
    const val NOT_READ = "couldn't read this one"
    const val MORE_IN_OPENCODE = "more in OpenCode"

    /**
     * The whole queue, in the order the board shows it (brief cb-1): waiting oldest first, then
     * running longest first, then finished-unread, then failed. The lists arrive already sorted by
     * [SessionRules.groups]; a failed run that is also unread is in [CarGroup.Failed] only.
     */
    fun queue(groups: SessionGroups): List<CarPage> {
        val waiting = groups.waiting.map { CarPage(CarGroup.Waiting, it) }
        val running = groups.running.map { CarPage(CarGroup.Running, it) }
        val unread = groups.finished
            .filter { it.state != SessionState.Failed && it.unread }
            .map { CarPage(CarGroup.Unread, it) }
        val failed = groups.finished
            .filter { it.state == SessionState.Failed }
            .map { CarPage(CarGroup.Failed, it) }
        return waiting + running + unread + failed
    }

    /** The pages the board turns: the queue's head, at most [MAX_PAGES]. */
    fun pages(groups: SessionGroups): List<CarPage> = queue(groups).take(MAX_PAGES)

    /** "2 NEED YOU · 3 RUNNING · 4 DONE · 1 FAILED": a zero group is left out. */
    fun counts(groups: SessionGroups): String {
        val done = groups.finished.count { it.state != SessionState.Failed && it.unread }
        val failed = groups.finished.count { it.state == SessionState.Failed }
        return listOf(
            groups.waiting.size to "NEED YOU",
            groups.running.size to "RUNNING",
            done to "DONE",
            failed to "FAILED",
        ).filter { it.first > 0 }
            .joinToString(" · ") { "${it.first} ${it.second}" }
    }

    /** A waiting page stays longer than any other: it is the one that needs the owner. */
    fun dwellMs(page: CarPage?): Long =
        if (page?.group == CarGroup.Waiting) DWELL_WAITING_MS else DWELL_MS

    /**
     * The page a turn goes to (brief cb-1f notes 5 and 7): the queued [jumpId] when that session is
     * on a page, else the page after [showingId] (wrapping), else — when the shown session has left
     * the list and its dwell ends — the page that took its [position], just for one turn.
     */
    fun nextPage(pages: List<CarPage>, showingId: String?, jumpId: String?, position: Int = 0): CarPage? {
        if (pages.isEmpty()) return null
        pages.firstOrNull { it.openId == jumpId }?.let { return it }
        val at = pages.indexOfFirst { it.openId == showingId }
        return if (at >= 0) pages[(at + 1) % pages.size] else pages[position.coerceIn(0, pages.lastIndex)]
    }

    /** The page before [showingId] on a tap on the left half, wrapping at the start. */
    fun previousPage(pages: List<CarPage>, showingId: String?): CarPage? {
        if (pages.isEmpty()) return null
        val at = pages.indexOfFirst { it.openId == showingId }
        return if (at < 0) pages.last() else pages[(at - 1 + pages.size) % pages.size]
    }

    /**
     * The session that newly needs the owner (brief cb-1f note 5): the first waiting page whose id
     * was not waiting before and is not already showing, by id, never by position.
     */
    fun newWaitingId(pages: List<CarPage>, waitingBefore: Set<String>, showingId: String?): String? =
        pages.firstOrNull {
            it.group == CarGroup.Waiting && it.openId !in waitingBefore && it.openId != showingId
        }?.openId

    /**
     * The page to draw (brief cb-1f note 7): the list's own copy of [showing] while its session is
     * still on a page, else the page the board was already showing — it keeps its full dwell after
     * leaving the list (a finish the read just marked seen) and is dropped at the turn. Null = the
     * clock page.
     */
    fun displayedPage(pages: List<CarPage>, showing: CarPage?): CarPage? {
        if (showing == null) return pages.firstOrNull()
        return pages.firstOrNull { it.openId == showing.openId } ?: showing
    }

    /**
     * The queue's window around [marked] (the page's own row): at most [capacity] rows, the window
     * slid so the marked row stays inside it, and the rest said as one "+N more". All of it when it
     * already fits.
     */
    fun queueWindow(total: Int, marked: Int, capacity: Int = QUEUE_ROWS): CarQueueWindow {
        val rows = total.coerceAtLeast(0)
        val cap = capacity.coerceAtLeast(1)
        if (rows <= cap) return CarQueueWindow(start = 0, count = rows, more = 0)
        val at = marked.coerceIn(0, rows - 1)
        val start = (at - cap / 2).coerceIn(0, rows - cap)
        return CarQueueWindow(start = start, count = cap, more = rows - cap)
    }

    /** The word the meta line uses for a session's state. */
    fun stateWord(state: SessionState): String = when (state) {
        SessionState.NeedsYou -> "needs you"
        SessionState.Working -> "running"
        SessionState.Failed -> "failed"
        SessionState.Done -> "done"
    }

    /**
     * A page's age as the pass writes it (brief cb-1f note 8), from the same moments the pass uses:
     * a wait counts from [BoardSession.waitingSinceMs] (no timer at all when it is unknown), a run
     * from [BoardSession.startedMs], a finish from [BoardSession.finishedMs]. [passAgeMs] adds the
     * phone's time since the last read to the server's own age, clamped once, so a timer never jumps.
     */
    fun ageText(page: CarPage, nowMs: Long, readAtMs: Long): String {
        val session = page.session
        val since = when (page.group) {
            CarGroup.Waiting -> session.waitingSinceMs ?: return ""
            CarGroup.Running -> session.startedMs ?: session.sinceMs
            CarGroup.Unread, CarGroup.Failed -> session.finishedMs ?: session.sinceMs
        }
        val age = passAgeMs(nowMs, readAtMs, since)
        return when (page.group) {
            CarGroup.Waiting, CarGroup.Running -> passTimer(age)
            CarGroup.Unread, CarGroup.Failed -> passAgo(age)
        }
    }

    /** "project · needs you · 7:12": the page's own line, under its title. */
    fun metaLine(page: CarPage, nowMs: Long, readAtMs: Long): String {
        val project = page.session.project?.takeIf { it.isNotBlank() }
        val age = ageText(page, nowMs, readAtMs).takeIf { it.isNotEmpty() }
        return listOfNotNull(project, stateWord(page.session.state), age).joinToString(" · ")
    }

    /** A queue row's right-hand detail: its timer, "+4 agents" while it has running subagents, or its age. */
    fun queueDetail(page: CarPage, nowMs: Long, readAtMs: Long): String {
        val age = ageText(page, nowMs, readAtMs)
        return when (page.group) {
            CarGroup.Waiting, CarGroup.Failed, CarGroup.Unread -> age
            CarGroup.Running -> {
                val children = page.session.runningChildren
                when {
                    age.isEmpty() && children > 0 -> "+$children agents"
                    children > 0 -> "$age · +$children agents"
                    else -> age
                }
            }
        }
    }

    /**
     * What the LAST SAID pane shows, from the text the peek read handed over: every fenced code
     * block is dropped whole and one [CODE_LINE] stands in for it, then the existing clean-up
     * ([PeekText.plain]: heading marks, bold, links, inline code), then a clip with an ellipsis at
     * [max] characters. Nothing scrolls: a page shows what fits.
     */
    fun lastSaid(text: String, max: Int = MAX_SAID_CHARS): String {
        if (text.isEmpty()) return ""
        val body = if (text.contains("```") || text.contains("~~~")) dropFences(text) else text
        return PeekText.clip(PeekText.plain(body), max)
    }

    /**
     * [text] with each fenced block replaced by one [CODE_LINE] line (brief cb-1f note 9). A block
     * opens on a line whose first non-space run is three or more of ` or ~ (an info string may
     * follow) and closes on a line of the same character at least as long as the opening run, which
     * is how a ```` block holds a ``` line; an unterminated block runs to the end of the text.
     */
    internal fun dropFences(text: String): String {
        val lines = text.split('\n')
        val out = ArrayList<String>(lines.size)
        var at = 0
        while (at < lines.size) {
            val fence = fenceRun(lines[at])
            if (fence == null) {
                out += lines[at]
                at++
                continue
            }
            out += CODE_LINE
            at++
            while (at < lines.size && !closesFence(lines[at], fence)) at++
            if (at < lines.size) at++ // the closing fence line goes with the block
        }
        return out.joinToString("\n")
    }

    /** The opening fence on [line]: its character and run length, or null when the line isn't one. */
    private fun fenceRun(line: String): Pair<Char, Int>? {
        val trimmed = line.trimStart()
        val char = trimmed.firstOrNull() ?: return null
        if (char != '`' && char != '~') return null
        val end = trimmed.indexOfFirst { it != char }
        val run = if (end < 0) trimmed.length else end
        return if (run >= 3) char to run else null
    }

    /** True for a closing fence: the same character, at least as long, and nothing else. */
    private fun closesFence(line: String, fence: Pair<Char, Int>): Boolean {
        val trimmed = line.trim()
        return trimmed.length >= fence.second && trimmed.all { it == fence.first }
    }

    /**
     * The open question on a waiting page: its heading, the options' labels (a permission's action
     * is its heading and it has no options), at most [MAX_ASKS] of them, and whether any were left
     * for OpenCode itself. [CarBoard] cuts them further to the room the page has.
     */
    fun ask(asks: List<PeekAsk>): CarAsk? {
        val first = asks.firstOrNull() ?: return null
        if (first.kind == PeekAskKind.Permission) {
            return CarAsk(heading = first.title, items = emptyList(), moreAsks = asks.size > 1)
        }
        val labels = first.fields.flatMap { field ->
            if (field.options.isNotEmpty()) {
                field.options.map { it.label.ifBlank { it.value } }
            } else {
                listOfNotNull(field.title.takeIf { it.isNotBlank() })
            }
        }
        val shown = labels.take(MAX_ASKS)
        return CarAsk(
            heading = first.title,
            items = shown,
            moreAsks = shown.size < labels.size || asks.size > 1,
        )
    }

    /**
     * How a waiting page's ask fits the [freeDp] the page has for it and for LAST SAID (brief
     * cb-1g B). The ask goes first: its heading and two options are always kept (or the whole ask
     * when it is shorter), with the "+N more" line when it is cut; it may take up to 60 % of the
     * free height, and more only when nothing would be left for a line of LAST SAID — then LAST
     * SAID is dropped. Pure, so a scratch harness can print it for any height and line set.
     */
    fun askFit(
        freeDp: Float,
        optionCount: Int,
        lines: CarAskLines = CarAskLines(),
        moreAsks: Boolean = false,
    ): CarAskFit {
        val free = freeDp.coerceAtLeast(0f)
        val options = optionCount.coerceAtLeast(0)
        // The ask always keeps its heading and two options (the whole ask when it is shorter).
        val guaranteed = lines.caps + lines.heading + minOf(2, options) * lines.option +
            (if (options > 2 || moreAsks) lines.more else 0f)
        var fit = fitAsk(maxOf(free * 0.6f, guaranteed), options, lines, moreAsks)
        // No room for even one line of LAST SAID (its label included): drop it, and give the ask
        // the room that frees up.
        if (saidLinesFor(free, fit.usedDp, lines) == 0) fit = fitAsk(free, options, lines, moreAsks)
        return fit.copy(saidLines = saidLinesFor(free, fit.usedDp, lines))
    }

    /** Body lines left under an ask that used [usedDp]: the label, its gap, then whole lines. */
    private fun saidLinesFor(freeDp: Float, usedDp: Float, lines: CarAskLines): Int {
        val room = freeDp - usedDp - lines.caps - 4f
        return if (room >= lines.body) (room / lines.body).toInt() else 0
    }

    /** The ask cut to at most [capDp]: heading lines, options, and the "+N more" line. */
    private fun fitAsk(capDp: Float, options: Int, lines: CarAskLines, moreAsks: Boolean): CarAskFit {
        val mustShow = minOf(2, options)
        val roomForSecondHeading = lines.caps + 2 * lines.heading + mustShow * lines.option +
            (if (options > mustShow || moreAsks) lines.more else 0f)
        val headingLines = if (capDp >= roomForSecondHeading) 2 else 1
        val room = (capDp - lines.caps - headingLines * lines.heading).coerceAtLeast(0f)
        val withoutMore = (room / lines.option).toInt()
        val withMore = ((room - lines.more) / lines.option).toInt()
        val shown = if (!moreAsks && withoutMore >= options) options else withMore.coerceIn(0, options)
        val more = shown < options || moreAsks
        val used = lines.caps + headingLines * lines.heading + shown * lines.option +
            (if (more) lines.more else 0f)
        return CarAskFit(headingLines = headingLines, options = shown, more = more, usedDp = used, saidLines = 0)
    }

    /** A read older than [STALE_MS], or no read at all: the board says "last seen …" and dims. */
    fun stale(readAtMs: Long, nowMs: Long): Boolean =
        readAtMs <= 0L || nowMs - readAtMs > STALE_MS

    /** The cold read's one line, the same shape as the pass's: "last seen 34s ago". */
    fun seen(readAtMs: Long, nowMs: Long): String =
        if (readAtMs <= 0L) "last seen a while ago" else passSeen(nowMs - readAtMs)
}
