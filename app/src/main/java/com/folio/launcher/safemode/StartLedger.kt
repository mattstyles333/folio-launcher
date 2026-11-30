package com.folio.launcher.safemode

import android.annotation.SuppressLint
import android.app.ActivityManager
import android.content.Context
import android.os.Process
import android.os.SystemClock

/**
 * The start ledger (rule A): a few counters in their own SharedPreferences, written with
 * `commit()` so they are on disk before the process can die, and independent of DataStore (which
 * the code that may be crashing reads). [begin] is the first thing `FolioApp.onCreate` does, and
 * [arm] runs on every MainActivity.onCreate (rule B').
 *
 * Writers and their threads: [begin], [arm], [markHealthy] and [tryNormal] all run on the main
 * thread (Application.onCreate, MainActivity.onCreate, the healthy tick, the bare home's tap), and
 * the two writers that can run elsewhere touch one key each — the uncaught handler's crash mark on
 * the crashing thread, [copyDiagnostics] on an IO thread.
 *
 * Every write is a whole snapshot and its result is checked; any failure falls back to normal
 * mode, and a failed write never leaves a mark that could count the same death again.
 */
class StartLedger(context: Context) {
    private val app = context.applicationContext ?: context
    private val prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** Elapsed time of the latest arm: the crash handler's window is measured from it (rule B'). */
    @Volatile
    private var armElapsed = 0L

    /** A crash is written once per process. */
    @Volatile
    private var crashMarked = false

    @Volatile
    private var handlerInstalled = false

    /**
     * Read the previous process's ledger, judge its exits, write this process's ledger and hook the
     * crash mark in front of Telemetry's handler. Never throws: any failure is normal mode.
     */
    internal fun begin(currentVersionCode: Int): StartDecision = try {
        val snapshot = read()
        crashMarked = false
        armElapsed = SystemClock.elapsedRealtime()
        val decision = decideStart(snapshot, currentVersionCode, exits())
        val fresh = LedgerSnapshot(
            versionCode = currentVersionCode,
            count = decision.count,
            bare = decision.bare,
            armWallMs = System.currentTimeMillis(),
            lastExitMs = decision.lastExitMs,
            crashMarked = false,
            selfExit = false,
            diagnostics = snapshot.diagnostics,
        )
        if (write(fresh)) {
            // Its own guard: a handler that can't be installed must not undo the decision above.
            installCrashMark()
            decision
        } else {
            // The storage refused the snapshot: this start runs normally, and the mark that was
            // read is cleared (best effort) so the next start can't count the same death again.
            clearCrashMark()
            StartDecision.NORMAL
        }
    } catch (_: Exception) {
        StartDecision.NORMAL
    }

    /**
     * A new arm (rule B'): the process start is armed by [begin], each MainActivity.onCreate by
     * this. Wall clock on disk for exit records, elapsed time in memory for the JVM handler.
     */
    fun arm() {
        try {
            armElapsed = SystemClock.elapsedRealtime()
            write(read().copy(armWallMs = System.currentTimeMillis()))
        } catch (_: Exception) {
            // The process-start arm (already written) still covers the exit-record window.
        }
    }

    /** A MainActivity has been alive for the settle time: count back to 0 in normal mode (rule C'). */
    fun markHealthy() {
        try {
            val snapshot = read()
            if (!snapshot.bare) write(snapshot.copy(count = 0))
        } catch (_: Exception) {
            // The next start then keeps the count, which is the safe direction.
        }
    }

    /**
     * "Try normal mode": leave bare mode with one failure already counted, so one more failed
     * start returns to bare (rule D). False when the ledger could not be written, and then the
     * caller must not kill the process.
     */
    fun tryNormal(): Boolean = try {
        write(
            read().copy(
                count = 1,
                bare = false,
                crashMarked = false,
                // Our own kill isn't a crash: the next start must not count it (rule B').
                selfExit = true,
            ),
        )
    } catch (_: Exception) {
        false
    }

    /**
     * Settings › Diagnostics, copied here by a healthy start so bare mode can honour it (rule E).
     * Its own key only: this runs on an IO thread, and a whole-snapshot write could put back a
     * stale arm time or count taken before a main-thread [arm] or [markHealthy].
     */
    @SuppressLint("ApplySharedPref", "UseKtx")
    fun copyDiagnostics(enabled: Boolean) {
        try {
            prefs.edit().putBoolean(KEY_DIAGNOSTICS, enabled).commit()
        } catch (_: Exception) {
            // The last copy stays; on when there is none.
        }
    }

    /** The copied Settings › Diagnostics value: on unless a healthy start has copied one. */
    fun diagnostics(): Boolean = try {
        prefs.getBoolean(KEY_DIAGNOSTICS, true)
    } catch (_: Exception) {
        true
    }

    /**
     * Mark a crash in front of whatever handler is installed: Telemetry.install runs after
     * [begin], so its handler chains onto this one and both still write (rule B'). Only a crash
     * inside the window after the latest arm is marked; a later one is not a start crash.
     */
    @SuppressLint("ApplySharedPref", "UseKtx")
    private fun installCrashMark() {
        try {
            if (handlerInstalled) return
            handlerInstalled = true
            val previous = Thread.getDefaultUncaughtExceptionHandler()
            Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
                try {
                    if (!crashMarked && SystemClock.elapsedRealtime() - armElapsed <= START_WINDOW_MS) {
                        crashMarked = true
                        prefs.edit().putBoolean(KEY_CRASH, true).commit()
                    }
                } catch (_: Throwable) {
                    // The crash still goes to the handler behind us.
                }
                if (previous != null) {
                    previous.uncaughtException(thread, throwable)
                } else {
                    Process.killProcess(Process.myPid())
                }
            }
        } catch (_: Throwable) {
            // No mark this process; exit records still cover native crashes and ANRs.
        }
    }

    /** Up to the 5 newest exits Android recorded for this package; empty when it can't be asked. */
    private fun exits(): List<ExitObserved> = try {
        val am = app.getSystemService(ActivityManager::class.java)
        am?.getHistoricalProcessExitReasons(app.packageName, 0, MAX_EXITS)
            ?.map { ExitObserved(timestampMs = it.timestamp, reason = it.reason) }
            .orEmpty()
    } catch (_: Exception) {
        emptyList()
    }

    private fun read(): LedgerSnapshot = LedgerSnapshot(
        versionCode = prefs.getInt(KEY_VERSION, 0),
        count = prefs.getInt(KEY_COUNT, 0),
        bare = prefs.getBoolean(KEY_BARE, false),
        armWallMs = prefs.getLong(KEY_ARM_WALL, 0L),
        lastExitMs = prefs.getLong(KEY_LAST_EXIT, 0L),
        crashMarked = prefs.getBoolean(KEY_CRASH, false),
        selfExit = prefs.getBoolean(KEY_SELF_EXIT, false),
        diagnostics = prefs.getBoolean(KEY_DIAGNOSTICS, true),
    )

    // commit(), not apply(): after a crash the next start can be seconds away. The boolean says
    // whether the snapshot is on disk at all (as RingerController's DND stash commits, but checks).
    @SuppressLint("ApplySharedPref", "UseKtx")
    private fun write(snapshot: LedgerSnapshot): Boolean = prefs.edit()
        .putInt(KEY_VERSION, snapshot.versionCode)
        .putInt(KEY_COUNT, snapshot.count)
        .putBoolean(KEY_BARE, snapshot.bare)
        .putLong(KEY_ARM_WALL, snapshot.armWallMs)
        .putLong(KEY_LAST_EXIT, snapshot.lastExitMs)
        .putBoolean(KEY_CRASH, snapshot.crashMarked)
        .putBoolean(KEY_SELF_EXIT, snapshot.selfExit)
        .putBoolean(KEY_DIAGNOSTICS, snapshot.diagnostics)
        .commit()

    @SuppressLint("ApplySharedPref", "UseKtx")
    private fun clearCrashMark() {
        try {
            prefs.edit().remove(KEY_CRASH).commit()
        } catch (_: Exception) {
            // Nothing more can be done on a storage that refuses it.
        }
    }

    private companion object {
        const val PREFS = "folio_safe_mode"
        const val KEY_VERSION = "version_code"
        const val KEY_COUNT = "failures"
        const val KEY_BARE = "bare"
        const val KEY_ARM_WALL = "arm_wall_ms"
        const val KEY_LAST_EXIT = "last_exit_ms"
        const val KEY_CRASH = "crash"
        const val KEY_SELF_EXIT = "self_exit"
        const val KEY_DIAGNOSTICS = "diagnostics"

        /** `ActivityManager` keeps more; five is what Telemetry reads and plenty for a crash loop. */
        const val MAX_EXITS = 5
    }
}
