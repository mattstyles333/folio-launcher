package com.folio.launcher.home

import com.folio.launcher.data.SessionRules

/**
 * The pass's fixed measurements, in dp (brief sh-2a). [SessionsHome] draws each row at exactly
 * these heights and [passPlan] decides what fits from the same numbers, so the plan a crowded home
 * gets is always the plan it can draw in the room it has. Plain floats, no Compose in here: the fit
 * is decided from values, and a scratch harness outside the app can run it.
 */
object PassMetrics {
    /** A waiting ticket with its two lines, and the same ticket collapsed to its title. */
    const val TICKET_TWO_LINE = 52f
    const val TICKET_ONE_LINE = 34f

    /** A running row: one line and the 1 dp track under it. */
    const val RUNNING_ROW = 30f

    /** A finished row: one compact line. */
    const val FINISHED_ROW = 24f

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

/** Which of the pass's three groups a "+N more" row stands for. */
enum class PassGroup { Waiting, Running, Finished }

/**
 * What the pass draws in the room it has: how many rows of each group, whether waiting tickets keep
 * both lines, and how many are left for a "+N more" row (0 = no button). [usedDp] is the exact
 * height of everything drawn from this plan, so `usedDp <= availableDp` always holds.
 */
data class PassPlan(
    val waitingShown: Int = 0,
    val ticketLines: Int = 0,
    val waitingMore: Int = 0,
    val runningShown: Int = 0,
    val runningMore: Int = 0,
    val finishedShown: Int = 0,
    val finishedMore: Int = 0,
    val usedDp: Float = 0f,
) {
    /** No row and no button: the pass has nothing to draw (the empty ticket stands instead). */
    val empty: Boolean get() = waitingShown + runningShown + finishedShown == 0
}

/**
 * The fit (brief sh-2a): waiting takes room first, as two-line tickets while all of them fit, then
 * as one-line tickets, then as a cap; running takes what is left, then finished. A group that is
 * cut ends in a "+N more" row, and that row's height is counted. A group with nothing in it takes
 * no room and leaves no gap. Nothing scrolls and nothing is guessed: the same numbers height the
 * rows, so a plan never overflows the space it was made for.
 */
fun passPlan(availableDp: Float, waiting: Int, running: Int, finished: Int): PassPlan {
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
            w * PassMetrics.TICKET_TWO_LINE <= avail -> {
                wShown = w
                lines = 2
            }
            w * PassMetrics.TICKET_ONE_LINE <= avail -> {
                wShown = w
                lines = 1
            }
            else -> {
                lines = 1
                val room = avail - PassMetrics.MORE_ROW
                val fits = if (room >= PassMetrics.TICKET_ONE_LINE) {
                    (room / PassMetrics.TICKET_ONE_LINE).toInt()
                } else {
                    0
                }
                // The cap always leaves at least one ticket for its button to stand for.
                wShown = fits.coerceIn(0, w - 1)
                wMore = if (wShown > 0) w - wShown else 0
            }
        }
        if (wShown > 0) {
            used += wShown * ticketHeight(lines)
            if (wMore > 0) used += PassMetrics.MORE_ROW
            drawn = true
        } else {
            lines = 0
        }
    }

    // Running: one row each, with its button when it is cut.
    var rShown = 0
    var rMore = 0
    if (r > 0) {
        val lead = if (drawn) PassMetrics.GROUP_GAP else 0f
        val room = avail - used - lead
        if (lead + r * PassMetrics.RUNNING_ROW <= avail - used) {
            rShown = r
        } else {
            val fits = ((room - PassMetrics.MORE_ROW) / PassMetrics.RUNNING_ROW).toInt()
            rShown = fits.coerceIn(0, r - 1)
            rMore = if (rShown > 0) r - rShown else 0
        }
        if (rShown > 0) {
            used += lead + rShown * PassMetrics.RUNNING_ROW
            if (rMore > 0) used += PassMetrics.MORE_ROW
            drawn = true
        }
    }

    // Finished: what is left after the other two.
    var fShown = 0
    var fMore = 0
    if (f > 0) {
        val lead = if (drawn) PassMetrics.GROUP_GAP else 0f
        val room = avail - used - lead
        if (lead + f * PassMetrics.FINISHED_ROW <= avail - used) {
            fShown = f
        } else {
            val fits = ((room - PassMetrics.MORE_ROW) / PassMetrics.FINISHED_ROW).toInt()
            fShown = fits.coerceIn(0, f - 1)
            fMore = if (fShown > 0) f - fShown else 0
        }
        if (fShown > 0) {
            used += lead + fShown * PassMetrics.FINISHED_ROW
            if (fMore > 0) used += PassMetrics.MORE_ROW
        }
    }

    return PassPlan(
        waitingShown = wShown,
        ticketLines = lines,
        waitingMore = wMore,
        runningShown = rShown,
        runningMore = rMore,
        finishedShown = fShown,
        finishedMore = fMore,
        usedDp = used,
    )
}

/** A ticket's fixed height for the line count the plan picked. */
fun ticketHeight(lines: Int): Float =
    if (lines >= 2) PassMetrics.TICKET_TWO_LINE else PassMetrics.TICKET_ONE_LINE

/** The plan's row height for one of its groups, so the drawing and the fit never disagree. */
fun passRowHeight(group: PassGroup, plan: PassPlan): Float = when (group) {
    PassGroup.Waiting -> ticketHeight(plan.ticketLines)
    PassGroup.Running -> PassMetrics.RUNNING_ROW
    PassGroup.Finished -> PassMetrics.FINISHED_ROW
}

/**
 * An age as a pass timer (brief sh-2a): "7:12" under an hour, "1h 04m" from an hour. Negative
 * ages are already clamped by [SessionRules.ageMs]; this is only the shape of the text.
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
 * A row's age on the pass: the rail's own handling (the read's clock against the server's, clamped
 * at zero) plus the phone's time since that read. [nowMs] is the ticking clock, [readAtMs] the wall
 * clock of the last Ok read, [sinceMs] the row's own start or finish.
 */
fun passAgeMs(nowMs: Long, readAtMs: Long, sinceMs: Long): Long =
    SessionRules.ageMs(readAtMs, sinceMs) + (nowMs - readAtMs).coerceAtLeast(0L)

/** The frozen link's header: "last seen 34s ago", "last seen 3m ago", "last seen 2h ago". */
fun passSeen(ageMs: Long): String {
    val ms = ageMs.coerceAtLeast(0L)
    return "last seen " + when {
        ms < 60_000L -> "${ms / 1_000L}s ago"
        ms < 3_600_000L -> "${ms / 60_000L}m ago"
        else -> "${ms / 3_600_000L}h ago"
    }
}
