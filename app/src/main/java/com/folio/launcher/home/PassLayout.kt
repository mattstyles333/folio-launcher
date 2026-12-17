package com.folio.launcher.home

import com.folio.launcher.data.SessionRules

/**
 * The pass's measurements at font scale 1, in dp (brief sh-2a). [SessionsHome] draws each row at
 * these heights and [passPlan] decides what fits from the same numbers, so the plan a crowded home
 * gets is always the plan it can draw in the room it has. Plain floats, no Compose in here: the fit
 * is decided from values, and a scratch harness outside the app can run it.
 *
 * Text scales with the system font size, so the heights that hold it do too: [passSizes] is the
 * set a composition uses, and the plan is made from the very same one the rows are drawn at.
 */
object PassMetrics {
    /** A waiting ticket with its two lines, and the same ticket collapsed to its title. */
    const val TICKET_TWO_LINE = 52f
    const val TICKET_ONE_LINE = 34f

    /** A running row: one line and the 1 dp track under it. */
    const val RUNNING_ROW = 30f

    /** A finished row: one compact line. */
    const val FINISHED_ROW = 24f

    /** The one extra [com.folio.launcher.ui.PassAskStyle] line an unread finished row's quote takes. */
    const val FINISHED_QUOTE_LINE = 16f

    /** A finished row carrying the agent's quote under its title: two lines. */
    const val FINISHED_QUOTED_ROW = FINISHED_ROW + FINISHED_QUOTE_LINE

    /** At most this many finished rows on the pass carry a quote; the board behind "+N more" has no cap. */
    const val FINISHED_QUOTES_MAX = 2

    /** A "+N more …" button: its row counts in the fit. */
    const val MORE_ROW = 28f

    /** Between two groups that are both drawn. An empty group draws nothing and leaves no gap. */
    const val GROUP_GAP = 8f

    /** The counts line under the clock, and the gap beneath it. */
    const val HEADER = 22f

    /**
     * From the safe-drawing bottom up to the now-playing strip's top: the strip's 156 dp bottom
     * padding, its 52 dp row, and a 12 dp gap. The pass never draws under the strip or the dock.
     */
    const val BOTTOM_RESERVE = 220f
}

/**
 * The pass's text-row heights at one font scale (brief sh-2f note 4): a 10 sp line is taller on a
 * phone set to a bigger font, so the row that holds it must be taller too, or the row would clip
 * its own words and the plan would promise room the rows cannot use.
 */
data class PassSizes(
    val twoLine: Float,
    val oneLine: Float,
    val running: Float,
    val finished: Float,
    val finishedQuoted: Float,
    val more: Float,
    val gap: Float,
    val header: Float,
) {
    /** A ticket's height for the line count the plan picked. */
    fun ticket(lines: Int): Float = if (lines >= 2) twoLine else oneLine

    /** The plan's row height for one of its groups, so the drawing and the fit never disagree. */
    fun row(group: PassGroup): Float = when (group) {
        PassGroup.Waiting -> ticket(2)
        PassGroup.Running -> running
        PassGroup.Finished -> finished
    }
}

/**
 * The measurements for one font scale. The gap is spacing, not text, so it keeps its size; every
 * row that holds a line of words scales with them.
 */
fun passSizes(fontScale: Float): PassSizes {
    val scale = fontScale.coerceAtLeast(0.1f)
    return PassSizes(
        twoLine = PassMetrics.TICKET_TWO_LINE * scale,
        oneLine = PassMetrics.TICKET_ONE_LINE * scale,
        running = PassMetrics.RUNNING_ROW * scale,
        finished = PassMetrics.FINISHED_ROW * scale,
        finishedQuoted = PassMetrics.FINISHED_QUOTED_ROW * scale,
        more = PassMetrics.MORE_ROW * scale,
        gap = PassMetrics.GROUP_GAP,
        header = PassMetrics.HEADER * scale,
    )
}

/** Which of the pass's three groups a "+N more" row stands for. */
enum class PassGroup { Waiting, Running, Finished }

/**
 * What the pass draws in the room it has: how many rows of each group, whether waiting tickets keep
 * both lines, how many finished rows carry a quote ([quotedShown]), and how many are left for a
 * "+N more" row (0 = no button). [usedDp] is the exact height of everything drawn from this plan,
 * so `usedDp <= availableDp` always holds.
 */
data class PassPlan(
    val waitingShown: Int = 0,
    val ticketLines: Int = 0,
    val waitingMore: Int = 0,
    val runningShown: Int = 0,
    val runningMore: Int = 0,
    val finishedShown: Int = 0,
    val finishedMore: Int = 0,
    val quotedShown: Int = 0,
    val usedDp: Float = 0f,
) {
    /** No row and no button: the pass has nothing to draw (the empty ticket stands instead). */
    val empty: Boolean
        get() = waitingShown + runningShown + finishedShown == 0 &&
            waitingMore + runningMore + finishedMore == 0
}

/**
 * The fit (brief sh-2a): waiting takes room first, as two-line tickets while all of them fit, then
 * as one-line tickets, then as a cap; running takes what is left, then finished. A group that is
 * cut ends in a "+N more" row, and that row's height is counted.
 *
 * A group that has rows but cannot show a single one still gets its "+N more" row whenever that row
 * fits (brief sh-2f note 2), before a lower group gets a row: a group never disappears from the
 * pass while there is room to say it is there. When even that row cannot fit, the group takes
 * nothing and the room goes to the next one; the header's counts still carry it.
 *
 * A quote never costs a row: [quotedWanted] is how many finished rows would like the taller quoted
 * height (at most [PassMetrics.FINISHED_QUOTES_MAX]), and [PassPlan.quotedShown] is how many are
 * granted. Quotes are paid for only out of room left over after the rows above, so waiting,
 * running, the row count and "+N more" are always the same as the plain plan; when the slack runs
 * out, quotes are dropped (second, then first) until nothing overflows.
 *
 * Nothing scrolls and nothing is guessed: the caller hands in the same [sizes] the rows are drawn
 * at, so a plan never overflows the space it was made for.
 */
fun passPlan(
    availableDp: Float,
    waiting: Int,
    running: Int,
    finished: Int,
    sizes: PassSizes = passSizes(1f),
    quotedWanted: Int = 0,
): PassPlan {
    val w = waiting.coerceAtLeast(0)
    val r = running.coerceAtLeast(0)
    val f = finished.coerceAtLeast(0)
    val avail = availableDp.coerceAtLeast(0f)

    var used = 0f
    var drawn = false

    // Waiting: both lines while every ticket fits, one line when they don't, then a cap.
    var wShown = 0
    var lines = 0
    var wMore = 0
    if (w > 0) {
        when {
            w * sizes.twoLine <= avail -> {
                wShown = w
                lines = 2
            }
            w * sizes.oneLine <= avail -> {
                wShown = w
                lines = 1
            }
            else -> {
                lines = 1
                // A cut group's button always stands for at least one ticket.
                val withButton = avail - sizes.more
                val fits = if (withButton >= sizes.oneLine) (withButton / sizes.oneLine).toInt() else 0
                when {
                    fits >= 1 -> {
                        wShown = fits.coerceAtMost(w - 1)
                        wMore = w - wShown
                    }
                    // No ticket fits, but its "+N more" row does: say the group is there.
                    sizes.more <= avail -> {
                        wShown = 0
                        wMore = w
                    }
                }
            }
        }
        if (wShown > 0) used += wShown * sizes.ticket(lines)
        if (wMore > 0) used += sizes.more
        drawn = wShown > 0 || wMore > 0
        if (!drawn) lines = 0
    }

    // Running: one row each, with its button when it is cut.
    var rShown = 0
    var rMore = 0
    if (r > 0) {
        val lead = if (drawn) sizes.gap else 0f
        val room = avail - used - lead
        when {
            r * sizes.running <= room -> rShown = r
            else -> {
                val fits = ((room - sizes.more) / sizes.running).toInt()
                when {
                    fits >= 1 -> {
                        rShown = fits.coerceAtMost(r - 1)
                        rMore = r - rShown
                    }
                    sizes.more <= room -> {
                        rShown = 0
                        rMore = r
                    }
                }
            }
        }
        if (rShown > 0 || rMore > 0) {
            used += lead + rShown * sizes.running + (if (rMore > 0) sizes.more else 0f)
            drawn = true
        }
    }

    // Finished: what is left after the other two.
    var fShown = 0
    var fMore = 0
    if (f > 0) {
        val lead = if (drawn) sizes.gap else 0f
        val room = avail - used - lead
        when {
            f * sizes.finished <= room -> fShown = f
            else -> {
                val fits = ((room - sizes.more) / sizes.finished).toInt()
                when {
                    fits >= 1 -> {
                        fShown = fits.coerceAtMost(f - 1)
                        fMore = f - fShown
                    }
                    sizes.more <= room -> {
                        fShown = 0
                        fMore = f
                    }
                }
            }
        }
        if (fShown > 0 || fMore > 0) {
            used += lead + fShown * sizes.finished + (if (fMore > 0) sizes.more else 0f)
        }
    }

    // Quotes: only out of the slack the plain plan already left, never at the cost of a row.
    val quoteDelta = sizes.finishedQuoted - sizes.finished
    var quotes = 0
    if (fShown > 0 && quotedWanted > 0 && quoteDelta > 0f) {
        val slack = (avail - used).coerceAtLeast(0f)
        quotes = (slack / quoteDelta).toInt()
            .coerceAtMost(quotedWanted.coerceAtMost(PassMetrics.FINISHED_QUOTES_MAX))
            .coerceAtMost(fShown)
        // Guard against a float quotient that rounds one ulp above the room actually left.
        while (quotes > 0 && used + quotes * quoteDelta > avail) quotes--
        used += quotes * quoteDelta
    }

    return PassPlan(
        waitingShown = wShown,
        ticketLines = lines,
        waitingMore = wMore,
        runningShown = rShown,
        runningMore = rMore,
        finishedShown = fShown,
        finishedMore = fMore,
        quotedShown = quotes,
        usedDp = used,
    )
}

/** A ticket's height for the line count the plan picked, at the composition's font scale. */
fun ticketHeight(lines: Int, sizes: PassSizes): Float = sizes.ticket(lines)

/**
 * An age as a pass timer (brief sh-2a): "7:12" under an hour, "1h 04m" from an hour. Negative
 * ages are already clamped at zero by the rows; this is only the shape of the text.
 */
fun passTimer(ageMs: Long): String {
    val ms = ageMs.coerceAtLeast(0L)
    if (ms < 3_600_000L) {
        val totalSeconds = ms / 1_000L
        val minutes = totalSeconds / 60L
        val seconds = totalSeconds % 60L
        return "$minutes:${seconds.toString().padStart(2, '0')}"
    }
    val hours = ms / 3_600_000L
    val minutes = (ms % 3_600_000L) / 60_000L
    return "${hours}h ${minutes.toString().padStart(2, '0')}m"
}

/** A finished age: "now", "12m ago", "3h ago". Days are not on the pass (the windows are hours). */
fun passAgo(ageMs: Long): String {
    val ms = ageMs.coerceAtLeast(0L)
    return when {
        ms < 60_000L -> "now"
        ms < 3_600_000L -> "${ms / 60_000L}m ago"
        else -> "${ms / 3_600_000L}h ago"
    }
}

/**
 * A row's age on the pass: the time the row has been in its state on the server's clock plus the
 * phone's time since that read, added first and clamped once (brief sh-2f note 6). Clamping the
 * server's part alone dropped its sign, so a start the server had not reached yet counted up from
 * zero and snapped back to 0:00 at every poll; a start still in the future now reads 0:00 until the
 * clock reaches it. [nowMs] is the ticking clock, [readAtMs] the wall clock of the last Ok read,
 * [sinceMs] the row's own start or finish.
 */
fun passAgeMs(nowMs: Long, readAtMs: Long, sinceMs: Long): Long =
    (readAtMs - sinceMs + (nowMs - readAtMs)).coerceAtLeast(0L)

/** The frozen link's header: "last seen 34s ago", "last seen 3m ago", "last seen 2h ago". */
fun passSeen(ageMs: Long): String {
    val ms = ageMs.coerceAtLeast(0L)
    return "last seen " + when {
        ms < 60_000L -> "${ms / 1_000L}s ago"
        ms < 3_600_000L -> "${ms / 60_000L}m ago"
        else -> "${ms / 3_600_000L}h ago"
    }
}
