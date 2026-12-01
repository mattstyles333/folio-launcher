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
 * permission's action), the numbered options' labels, and whether anything was left out.
 */
data class CarAsk(val heading: String, val items: List<String>, val tooMany: Boolean)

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
     * The page after [index] when the board turns: a queued [jump] (a session that newly needs the
     * owner) first, else the next page, wrapping at the end.
     */
    fun nextIndex(count: Int, index: Int, jump: Int? = null): Int {
        if (count <= 0) return 0
        if (jump != null && jump in 0 until count) return jump
        return ((index % count) + 1) % count
    }

    /** The page before [index] on a tap on the left half, wrapping at the start. */
    fun previousIndex(count: Int, index: Int): Int {
        if (count <= 0) return 0
        return (((index - 1) % count) + count) % count
    }

    /**
     * Where the board stands after the lists changed: [showing]'s page when it is still there, else
     * the page that took its place ([index], clamped), else the first. A page whose session left the
     * queue moves on instead of holding a dead page.
     */
    fun settle(pages: List<CarPage>, showing: String?, index: Int): Int {
        if (pages.isEmpty()) return 0
        val at = pages.indexOfFirst { it.openId == showing }
        return if (at >= 0) at else index.coerceIn(0, pages.lastIndex)
    }

    /**
     * The page a session that newly needs the owner takes next (brief cb-1): the first waiting page
     * whose id was not waiting before and is not already showing. Null when nothing is new.
     */
    fun jumpTarget(pages: List<CarPage>, waitingBefore: Set<String>, showing: String?): Int? {
        val at = pages.indexOfFirst {
            it.group == CarGroup.Waiting && it.openId !in waitingBefore && it.openId != showing
        }
        return if (at >= 0) at else null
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
     * A page's age as the pass writes it: a wait or a run as a timer ("7:12"), a finished run as
     * how long ago ("12m ago"). [passAgeMs] adds the phone's time since the last read to the
     * server's own age, clamped once, so a timer never jumps.
     */
    fun ageText(group: CarGroup, sinceMs: Long, nowMs: Long, readAtMs: Long): String {
        val age = passAgeMs(nowMs, readAtMs, sinceMs)
        return when (group) {
            CarGroup.Waiting, CarGroup.Running -> passTimer(age)
            CarGroup.Unread, CarGroup.Failed -> passAgo(age)
        }
    }

    /** "project · needs you · 7:12": the page's own line, under its title. */
    fun metaLine(page: CarPage, nowMs: Long, readAtMs: Long): String {
        val project = page.session.project?.takeIf { it.isNotBlank() }
        val age = ageText(page.group, page.session.sinceMs, nowMs, readAtMs)
        return listOfNotNull(project, stateWord(page.session.state), age).joinToString(" · ")
    }

    /** A queue row's right-hand detail: its timer, "+4 agents" while it has running subagents, or its age. */
    fun queueDetail(page: CarPage, nowMs: Long, readAtMs: Long): String {
        val age = ageText(page.group, page.session.sinceMs, nowMs, readAtMs)
        return when (page.group) {
            CarGroup.Waiting, CarGroup.Failed, CarGroup.Unread -> age
            CarGroup.Running -> {
                val children = page.session.runningChildren
                if (children > 0) "$age · +$children agents" else age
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
        var body = text
        if (body.contains("```")) {
            body = FENCED_CLOSED.replace(body, "\n$CODE_LINE\n")
            body = FENCED_OPEN.replace(body, "\n$CODE_LINE\n")
        }
        return PeekText.clip(PeekText.plain(body), max)
    }

    /**
     * The open question on a waiting page: its heading, the options' labels (a permission's action
     * is its heading and it has no options), at most [MAX_ASKS] of them, and whether anything is
     * left for OpenCode itself. Null when there is no ask to show.
     */
    fun ask(asks: List<PeekAsk>): CarAsk? {
        val first = asks.firstOrNull() ?: return null
        if (first.kind == PeekAskKind.Permission) {
            return CarAsk(heading = first.title, items = emptyList(), tooMany = asks.size > 1)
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
            tooMany = shown.size < labels.size || asks.size > 1,
        )
    }

    /** A read older than [STALE_MS], or no read at all: the board says "last seen …" and dims. */
    fun stale(readAtMs: Long, nowMs: Long): Boolean =
        readAtMs <= 0L || nowMs - readAtMs > STALE_MS

    /** The cold read's one line, the same shape as the pass's: "last seen 34s ago". */
    fun seen(readAtMs: Long, nowMs: Long): String =
        if (readAtMs <= 0L) "last seen a while ago" else passSeen(nowMs - readAtMs)

    private val FENCED_CLOSED = Regex("(?ms)^[ \\t]*```[^\\n]*\\n.*?^[ \\t]*```[^\\n]*(?:\\n|\\z)")
    private val FENCED_OPEN = Regex("(?ms)^[ \\t]*```[^\\n]*\\n.*\\z")
}
