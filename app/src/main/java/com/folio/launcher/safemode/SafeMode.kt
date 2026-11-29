package com.folio.launcher.safemode

import android.app.ApplicationExitInfo

/** How many counted mis-starts in a row open the bare home (rule D). */
internal const val FAILURES_FOR_BARE = 2

/**
 * The ledger as the previous process left it (rule A). Every value has a fail-safe default: a
 * ledger that can't be read must never count a failure or hold Folio in bare mode.
 */
internal data class LedgerSnapshot(
    /** versionCode of the build that wrote this ledger; 0 = nothing written yet. */
    val versionCode: Int = 0,
    /** Counted mis-starts in a row. */
    val count: Int = 0,
    /** Bare mode in force: sticky until "Try normal mode" or an update (rule D). */
    val bare: Boolean = false,
    /** The previous process got past its settle time, so its death can't be a start crash. */
    val healthy: Boolean = true,
    /** The previous process's uncaught-exception handler ran before it was healthy (rule B). */
    val crashMarked: Boolean = false,
    /** The previous process was ended on purpose (Try normal mode), so its exit isn't a crash. */
    val selfExit: Boolean = false,
    /** The newest previous exit already judged, so one exit is never counted twice. */
    val lastExitMs: Long = 0L,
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
 * Exits that mean the process was taken down, not ended (rule B): a JVM crash, a native crash, an
 * ANR, a failure while initialising, or a dependency dying. Force-stop / a user or system kill
 * (`REASON_USER_REQUESTED`, `REASON_USER_STOPPED`, `REASON_SIGNALED`), low memory, an update and a
 * normal background death are deliberately absent.
 */
internal val COUNTED_EXIT_REASONS: Set<Int> = setOf(
    ApplicationExitInfo.REASON_CRASH,
    ApplicationExitInfo.REASON_CRASH_NATIVE,
    ApplicationExitInfo.REASON_ANR,
    ApplicationExitInfo.REASON_INITIALIZATION_FAILURE,
    ApplicationExitInfo.REASON_DEPENDENCY_DIED,
)

/**
 * The whole decision, pure: the ledger the previous process left, this build's versionCode, and
 * the newest previous exit Android knows about (rule B, C, D).
 *
 * - A changed versionCode starts over: an update is a fresh chance, not a failure (rule D).
 * - One counted failure = the previous process never declared healthy **and** it crashed (our
 *   mark, or an exit reason that means it was taken down), **and** it wasn't ended on purpose,
 *   **and** bare mode isn't already sticky.
 * - Two in a row opens bare mode; bare mode stays until "Try normal mode" or an update.
 */
internal fun decideStart(
    ledger: LedgerSnapshot,
    currentVersionCode: Int,
    exit: ExitObserved?,
): StartDecision {
    if (ledger.versionCode != currentVersionCode) {
        // Judge the old version's exit here, so an update after a crash loop can't count it later.
        return StartDecision(
            bare = false,
            enteredBare = false,
            count = 0,
            lastExitMs = maxOf(ledger.lastExitMs, exit?.timestampMs ?: 0L),
        )
    }
    val crashed = ledger.crashMarked ||
        (exit != null && exit.timestampMs > ledger.lastExitMs && exit.reason in COUNTED_EXIT_REASONS)
    val counted = !ledger.bare && !ledger.selfExit && !ledger.healthy && crashed
    val count = if (counted) ledger.count + 1 else ledger.count
    val bare = ledger.bare || count >= FAILURES_FOR_BARE
    return StartDecision(
        bare = bare,
        enteredBare = bare && !ledger.bare,
        count = count,
        lastExitMs = maxOf(ledger.lastExitMs, exit?.timestampMs ?: 0L),
    )
}
