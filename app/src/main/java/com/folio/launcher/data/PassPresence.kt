package com.folio.launcher.data

/**
 * The Sessions home's one rule (brief ip-1): the pass is home while a session needs you or is
 * running, and for [PASS_LINGER_MS] after the last of them finishes; the print otherwise.
 *
 * Pure: values in, the next value out, the clock passed in as a number, so the ViewModel owns the
 * only state and a scratch harness can drive the rule. Print style is never the pass.
 */
const val PASS_LINGER_MS = 30_000L

/**
 * What the Sessions home has decided: the pass or the print, and the two facts it needs to decide
 * again — when something was last seen waiting or running, and whether the last read came while the
 * server wasn't answering.
 */
data class PassPresence(
    /** The pass is home now; false = the print, drawn exactly as Print style draws it. */
    val showPass: Boolean = false,
    /** elapsedRealtime of the last read that had a session waiting or running; null = none this stretch. */
    val liveAtMs: Long? = null,
    /** The last read came while the server wasn't answering: the board on screen is held, not current. */
    val held: Boolean = false,
) {
    /**
     * One observation of the board. [freshStart] is the activity coming back to the foreground: with
     * nothing live the pass goes at once, and a board it was left on that still reads live claims no
     * 30 s — so when this start's first read says the run has finished, the print comes straight back.
     *
     * A read that fails changes nothing but [held]: the held board is what we know, so nothing turns
     * on staleness alone. The first read that answers again after an outage starts the 30 s from
     * itself, so a run that finished while the server was out is still seen to land.
     */
    fun step(
        style: HomeStyle,
        link: OpenCodeLink,
        live: Boolean,
        nowMs: Long,
        freshStart: Boolean = false,
    ): PassPresence = when {
        // Print style is unchanged: never the pass. Without OpenCode the style is Print anyway.
        style != HomeStyle.Sessions || link == OpenCodeLink.NotSet -> PassPresence()
        // A refused password is the pass's own state: it carries the "refused the password" line.
        link == OpenCodeLink.Unauthorized -> PassPresence(showPass = true)
        // Back on screen with nothing live: the print, at once.
        freshStart && !live -> PassPresence()
        // A board this start hasn't read yet keeps the pass up while it reads live, but owns no hold.
        live -> PassPresence(
            showPass = true,
            liveAtMs = if (freshStart) null else nowMs,
            held = !freshStart && link == OpenCodeLink.Unreachable,
        )
        // The server isn't answering: keep whatever it was showing, and remember the outage.
        link == OpenCodeLink.Unreachable -> copy(held = true)
        // It answers again: the pass keeps its 30 s, counted from this read.
        held -> PassPresence(showPass = showPass, liveAtMs = if (showPass) nowMs else null)
        else -> {
            val anchor = liveAtMs
            if (anchor != null && nowMs - anchor <= PASS_LINGER_MS) {
                PassPresence(showPass = true, liveAtMs = anchor)
            } else {
                PassPresence()
            }
        }
    }
}
