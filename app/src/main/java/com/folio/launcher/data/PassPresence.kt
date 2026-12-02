package com.folio.launcher.data

/**
 * The Sessions home's one rule (brief ip-1): the pass is home while a session needs you or is
 * running, and for [PASS_LINGER_MS] after the last of them finishes; the print otherwise.
 *
 * Pure: values in, the next value out, the clock and the activity start passed in as numbers, so the
 * ViewModel owns the only state and a scratch harness can drive the rule. Print style is never the
 * pass.
 */
const val PASS_LINGER_MS = 30_000L

/**
 * What the Sessions home has decided: the pass or the print, and the facts it needs to decide again —
 * since when nothing has been live, and which foreground start it has already applied.
 */
data class PassPresence(
    /** The pass is home now; false = the print, drawn exactly as Print style draws it. */
    val showPass: Boolean = false,
    /**
     * The first rebuild that saw nothing live since the last live one (elapsedRealtime): the 30 s run
     * from here, never from the last live rebuild, so the pass can't drop early (brief ip-1f note 2).
     */
    val idleSinceMs: Long? = null,
    /**
     * The activity start this presence has applied (the ViewModel's counter, 0 = none). Whichever
     * rebuild runs first after a start applies it and stores it here, so it can't be lost to a board
     * read landing first, or applied twice (brief ip-1f note 1).
     */
    val startTag: Long = 0L,
) {
    /**
     * One observation of the board. [startedTag] is the ViewModel's counter, bumped whenever the
     * activity comes to the foreground: a value it hasn't applied yet is a return, where the pass
     * is not inherited — the board it was left on decides at once, a waiting or running row showing
     * the pass and nothing live the print, with no wait for a read (brief fl-1). No 30 s hold
     * survives the time away.
     *
     * [live] is what the board says: a waiting or running row, from the held board (the board this
     * process last read, or the one loaded from disk) in every link state. This start's first read
     * only updates the rows in place; it never decides whether the pass is up (brief fl-1).
     *
     * A read that fails changes nothing: the held board is what is on screen, so nothing turns on
     * staleness alone. The first read that answers again after an outage is a first idle observation
     * like any other, so a run that finished while the server was out is still seen to land.
     */
    fun step(
        style: HomeStyle,
        link: OpenCodeLink,
        live: Boolean,
        nowMs: Long,
        startedTag: Long = 0L,
    ): PassPresence {
        val freshStart = startedTag != 0L && startedTag != startTag
        val started = if (startedTag != 0L) startedTag else startTag
        // Print style is unchanged: never the pass. Without OpenCode the style is Print anyway.
        if (style != HomeStyle.Sessions || link == OpenCodeLink.NotSet) {
            return PassPresence(startTag = started)
        }
        // A refused password is the pass's own state: it carries the "refused the password" line.
        if (link == OpenCodeLink.Unauthorized) return PassPresence(showPass = true, startTag = started)
        // A return: the hold goes, and with nothing live the print is home at once.
        if (freshStart) {
            return if (live) {
                PassPresence(showPass = true, startTag = started)
            } else {
                PassPresence(startTag = started)
            }
        }
        if (live) return PassPresence(showPass = true, startTag = started)
        // Nothing live: the hold counts from the first rebuild that saw it, and releases on a rebuild.
        val idle = idleSinceMs ?: nowMs
        return PassPresence(
            showPass = showPass && nowMs - idle < PASS_LINGER_MS,
            idleSinceMs = idle,
            startTag = started,
        )
    }
}
