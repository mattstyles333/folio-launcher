package com.folio.launcher.safemode

import android.app.ActivityManager
import android.content.Context
import android.os.Process
import androidx.core.content.edit

/**
 * The start ledger (rule A): a few counters in their own SharedPreferences, written with
 * `commit()` so they are on disk before the process can die, and independent of DataStore (which
 * the code that may be crashing reads). [begin] is the first thing `FolioApp.onCreate` does.
 *
 * Every write is a whole snapshot, and every failure falls back to normal mode, so the ledger
 * can never itself cost a start.
 */
class StartLedger(context: Context) {
    private val app = context.applicationContext ?: context
    private val prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** This process is past its settle time: a crash now is not a start crash (rule B). */
    @Volatile
    private var healthyNow = false

    /** A crash is written once per process. */
    @Volatile
    private var crashMarked = false

    @Volatile
    private var handlerInstalled = false

    /**
     * Read the previous process's ledger, judge its exit, write this process's ledger and hook the
     * crash mark in front of Telemetry's handler. Never throws: any failure is normal mode.
     */
    internal fun begin(currentVersionCode: Int): StartDecision = try {
        val snapshot = read()
        healthyNow = false
        crashMarked = false
        val decision = decideStart(snapshot, currentVersionCode, previousExit())
        write(
            LedgerSnapshot(
                versionCode = currentVersionCode,
                count = decision.count,
                bare = decision.bare,
                // This process is unhealthy until MainActivity declares it healthy (rule C).
                healthy = false,
                crashMarked = false,
                selfExit = false,
                lastExitMs = decision.lastExitMs,
            ),
        )
        installCrashMark()
        decision
    } catch (_: Exception) {
        StartDecision.NORMAL
    }

    /** The activity has been started and showing for the settle time: count back to 0 (rules C, D). */
    fun markHealthy() {
        try {
            healthyNow = true
            val snapshot = read()
            if (!snapshot.bare) write(snapshot.copy(count = 0, healthy = true))
        } catch (_: Exception) {
            // The next start then treats this one as a failed start, which is the safe direction.
        }
    }

    /**
     * "Try normal mode": leave bare mode with one failure already counted, so one more failed
     * start returns to bare (rule D). The caller kills the process afterwards for a clean start.
     */
    fun tryNormal(): Boolean = try {
        write(
            read().copy(
                count = 1,
                bare = false,
                healthy = false,
                crashMarked = false,
                // Our own kill isn't a crash: the next start must not count it (rule B).
                selfExit = true,
            ),
        )
        true
    } catch (_: Exception) {
        false
    }

    /**
     * Mark a crash in front of whatever handler is installed: Telemetry.install runs after
     * [begin], so its handler chains onto this one and both still write (rule B).
     */
    private fun installCrashMark() {
        if (handlerInstalled) return
        handlerInstalled = true
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            try {
                // Only a crash before the settle time counts: a crash after 5 minutes of use doesn't.
                if (!healthyNow && !crashMarked) {
                    crashMarked = true
                    prefs.edit(commit = true) { putBoolean(KEY_CRASH, true) }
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
    }

    /** The newest exit Android recorded for this package, or null when it can't be asked. */
    private fun previousExit(): ExitObserved? = try {
        val am = app.getSystemService(ActivityManager::class.java)
        val newest = am?.getHistoricalProcessExitReasons(app.packageName, 0, 1)?.firstOrNull()
        newest?.let { ExitObserved(timestampMs = it.timestamp, reason = it.reason) }
    } catch (_: Exception) {
        null
    }

    private fun read(): LedgerSnapshot = LedgerSnapshot(
        versionCode = prefs.getInt(KEY_VERSION, 0),
        count = prefs.getInt(KEY_COUNT, 0),
        bare = prefs.getBoolean(KEY_BARE, false),
        healthy = prefs.getBoolean(KEY_HEALTHY, true),
        crashMarked = prefs.getBoolean(KEY_CRASH, false),
        selfExit = prefs.getBoolean(KEY_SELF_EXIT, false),
        lastExitMs = prefs.getLong(KEY_LAST_EXIT, 0L),
    )

    // commit = true, not apply(): after a crash the next start can be seconds away (as
    // RingerController's DND stash does).
    private fun write(snapshot: LedgerSnapshot) {
        prefs.edit(commit = true) {
            putInt(KEY_VERSION, snapshot.versionCode)
            putInt(KEY_COUNT, snapshot.count)
            putBoolean(KEY_BARE, snapshot.bare)
            putBoolean(KEY_HEALTHY, snapshot.healthy)
            putBoolean(KEY_CRASH, snapshot.crashMarked)
            putBoolean(KEY_SELF_EXIT, snapshot.selfExit)
            putLong(KEY_LAST_EXIT, snapshot.lastExitMs)
        }
    }

    private companion object {
        const val PREFS = "folio_safe_mode"
        const val KEY_VERSION = "version_code"
        const val KEY_COUNT = "failures"
        const val KEY_BARE = "bare"
        const val KEY_HEALTHY = "healthy"
        const val KEY_CRASH = "crash"
        const val KEY_SELF_EXIT = "self_exit"
        const val KEY_LAST_EXIT = "last_exit_ms"
    }
}
