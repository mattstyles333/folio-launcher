package com.folio.launcher.safemode

import android.app.ApplicationExitInfo

/** How many counted mis-starts in a row open the bare home (rule D). */
internal const val FAILURES_FOR_BARE = 2

/**
 * The one start window (rules B', C'): a crash-kind death within this of the latest arm counts as a
 * failed start, and the same span with the process still alive makes the start healthy. One number,
 * so a start that dies late in the window can't be both healthy and failing.
 */
internal const val START_WINDOW_MS = 20_000L

/**
 * The ledger as the previous process left it (rule A). Every value has a fail-safe default: a
 * ledger that can't be read must never count a failure or hold Opagent in bare mode.
 */
internal data class LedgerSnapshot(
    /** versionCode of the build that wrote this ledger; 0 = nothing written yet. */
    val versionCode: Int = 0,
    /** Counted mis-starts in a row. */
    val count: Int = 0,
    /** Bare mode in force: sticky until "Try normal mode" or an update (rule D). */
    val bare: Boolean = false,
    /** Wall-clock time of the latest arm: the process start, or the last MainActivity.onCreate (rule B'). */
    val armWallMs: Long = 0L,
    /** The newest previous exit already judged, so one exit is never counted twice. */
    val lastExitMs: Long = 0L,
    /** The previous process's uncaught-exception handler ran within its crash window (rule B'). */
    val crashMarked: Boolean = false,
    /** The previous process was ended on purpose (Try normal mode), so its exit isn't a crash. */
    val selfExit: Boolean = false,
    /** Settings › Diagnostics as copied by the last healthy start; bare mode can't read DataStore. */
    val diagnostics: Boolean = true,
)

/** The previous process's exit as Android recorded it (`ActivityManager.getHistoricalProcessExitReasons`). */
internal data class ExitObserved(val timestampMs: Long, val reason: Int)

/** What this start must do. */
internal data class StartDecision(
    /** Show the bare home and nothing else. */
    val bare: Boolean,
    /** This start is the one that entered bare mode: report it once (rule G). */
    val enteredBare: Boolean,
    /** Counted failures left in the ledger after this start. */
    val count: Int,
    val lastExitMs: Long,
) {
    companion object {
        /** The ledger could not be used: normal mode, as if it had never run (rule A). */
        val NORMAL = StartDecision(bare = false, enteredBare = false, count = 0, lastExitMs = 0L)
    }
}

/**
 * Exits that mean Opagent's own process was taken down by a crash (rule B'): a JVM crash, a native
 * crash, an ANR, or a failure while initialising. Force-stop / a user or system kill
 * (`REASON_USER_REQUESTED`, `REASON_USER_STOPPED`, `REASON_SIGNALED`), low memory, an update, a
 * dependency dying (`REASON_DEPENDENCY_DIED`: the system killing Opagent because something it was
 * bound to went away, not a crash of Opagent) and a normal background death are deliberately absent.
 */
internal val COUNTED_EXIT_REASONS: Set<Int> = setOf(
    ApplicationExitInfo.REASON_CRASH,
    ApplicationExitInfo.REASON_CRASH_NATIVE,
    ApplicationExitInfo.REASON_ANR,
    ApplicationExitInfo.REASON_INITIALIZATION_FAILURE,
)

/**
 * The whole decision, pure: the ledger the previous process left, this build's versionCode, and the
 * newest previous exits Android knows about (rules B', C', D).
 *
 * - A changed versionCode starts over: an update is a fresh chance, not a failure (rule D).
 * - A counted failure is a crash-kind death within [START_WINDOW_MS] of the ledger's latest arm —
 *   the process start or a MainActivity.onCreate — read from the exit record's timestamp or from
 *   the JVM crash mark, which the handler only writes within the same window. A death later in the
 *   process's life never counts.
 * - A death on purpose ("Try normal mode") never counts, and neither does anything while bare mode
 *   is already sticky.
 * - Every exit newer than [LedgerSnapshot.lastExitMs] is judged here, counted or not, so none is
 *   judged twice.
 */
internal fun decideStart(
    ledger: LedgerSnapshot,
    currentVersionCode: Int,
    exits: List<ExitObserved>,
): StartDecision {
    val newestJudged = maxOf(ledger.lastExitMs, exits.maxOfOrNull { it.timestampMs } ?: 0L)
    if (ledger.versionCode != currentVersionCode) {
        // Judge the old version's exits here, so an update after a crash loop can't count them later.
        return StartDecision(bare = false, enteredBare = false, count = 0, lastExitMs = newestJudged)
    }
    val eligible = !ledger.bare && !ledger.selfExit
    val windowEnd = ledger.armWallMs + START_WINDOW_MS
    val wrecksRecorded = exits.count { exit ->
        exit.timestampMs > ledger.lastExitMs &&
            exit.reason in COUNTED_EXIT_REASONS &&
            exit.timestampMs >= ledger.armWallMs &&
            exit.timestampMs <= windowEnd
    }
    // The mark and the exit record are two views of one death: the larger, never the sum.
    val wrecks = if (!eligible) 0 else maxOf(wrecksRecorded, if (ledger.crashMarked) 1 else 0)
    val count = ledger.count + wrecks
    val bare = ledger.bare || count >= FAILURES_FOR_BARE
    return StartDecision(
        bare = bare,
        enteredBare = bare && !ledger.bare,
        count = count,
        lastExitMs = newestJudged,
    )
}
