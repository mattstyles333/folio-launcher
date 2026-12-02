package com.folio.launcher.data

/**
 * What the home says about its OpenCode link (brief folio-off-1), decided by [LinkPolicy] alone:
 * not set up, live, offline (no network, or a Wi-Fi the server isn't on), not answering (a server
 * that should be there and isn't), or refused (the password is wrong). Pure: no android, no
 * clock — [decide] takes `now`.
 */
sealed interface HomeLink {
    data object NotSet : HomeLink
    data object Live : HomeLink

    /** No usable network for long enough to say so, or a Wi-Fi the server keeps failing on. */
    data class Offline(val lastSeenAtMs: Long?) : HomeLink

    /** A validated network and the server failing: it should answer and doesn't. */
    data class NotAnswering(val lastSeenAtMs: Long?) : HomeLink

    data object Refused : HomeLink
}

/** [LinkPolicy.decide]'s answer: the home's label, and how long until the next read (null = none). */
data class LinkDecision(val homeLink: HomeLink, val nextPollDelayMs: Long?)

/**
 * The one pure policy between the network edge ([Net]), the last read ([OpenCodeLink]) and the
 * poll (brief folio-off-1). Polls are skipped only when there is no network at all: an unvalidated
 * Wi-Fi may still reach a server on the LAN or Tailscale, so it polls too, and a good read is Live
 * whatever the network says.
 */
object LinkPolicy {
    /** One tick while the link is Ok (as today). */
    const val LIVE_TICK_MS = 5_000L

    /** A loss shorter than this is a Wi-Fi/mobile handover, not being offline. */
    const val OFFLINE_DEBOUNCE_MS = 3_000L

    /** One failure inside this since the last good read stays Live (hysteresis for the label only). */
    const val STALE_MS = 15_000L

    /** While failing with a network: retries at 5, 10, 20, 40, then every 60 s. */
    private val BACKOFF_MS = longArrayOf(5_000L, 10_000L, 20_000L, 40_000L, 60_000L)

    fun decide(
        configured: Boolean,
        net: Net,
        netSinceMs: Long,
        link: OpenCodeLink,
        consecutiveFailures: Int,
        lastOkAtMs: Long?,
        now: Long,
    ): LinkDecision {
        // Nothing to read until both values are saved; a refused password stops the reads (as today).
        if (!configured || link == OpenCodeLink.NotSet) return LinkDecision(HomeLink.NotSet, null)
        if (link == OpenCodeLink.Unauthorized) return LinkDecision(HomeLink.Refused, null)
        // No network: never poll a dead link. The label waits out a handover before saying Offline.
        if (net == Net.None) {
            val offline = now - netSinceMs >= OFFLINE_DEBOUNCE_MS
            return LinkDecision(if (offline) HomeLink.Offline(lastOkAtMs) else HomeLink.Live, null)
        }
        // A good read is Live whatever the network says (a LAN server on unvalidated Wi-Fi).
        if (link == OpenCodeLink.Ok) return LinkDecision(HomeLink.Live, LIVE_TICK_MS)
        val failures = consecutiveFailures.coerceAtLeast(0)
        val failing = failures > 0
        val delayMs = if (failures == 0) LIVE_TICK_MS else BACKOFF_MS[(failures - 1).coerceAtMost(BACKOFF_MS.lastIndex)]
        val label = when {
            // A validated network and the server failing: two failures, or one and 15 s since a good read.
            net == Net.Validated && failing &&
                (failures >= 2 || (lastOkAtMs != null && now - lastOkAtMs >= STALE_MS)) ->
                HomeLink.NotAnswering(lastOkAtMs)
            // A Wi-Fi with no internet: the server is on the LAN or it isn't; two failures say it isn't.
            net == Net.Unvalidated && failures >= 2 -> HomeLink.Offline(lastOkAtMs)
            else -> HomeLink.Live
        }
        return LinkDecision(label, delayMs)
    }
}
