package com.folio.launcher.data

/**
 * The Sessions home's one start rule (brief b5): the pass is a page to the right of the photograph
 * now, never an automatic takeover, so the only state that opens on it is a refused password,
 * which carries the "refused the password" line. Every other start opens on the photograph.
 *
 * Pure: values in, the next value out. Print style is never the pass.
 */
data class PassPresence(
    /** Start on the pass page (page 1) rather than the photograph (page 0). */
    val startOnPass: Boolean = false,
) {
    /**
     * One observation of the home style and link. Print style or no OpenCode server is never the
     * pass; in Sessions style a refused password starts on the pass so its line is seen; every
     * other link state starts on the photograph. The 30 s linger and the live-board swap that
     * used to decide whether the pass replaced home are gone (brief b5).
     */
    fun step(style: HomeStyle, link: OpenCodeLink): PassPresence {
        if (style != HomeStyle.Sessions || link == OpenCodeLink.NotSet) return PassPresence()
        return PassPresence(startOnPass = link == OpenCodeLink.Unauthorized)
    }
}
