package com.folio.launcher.update

import android.annotation.SuppressLint
import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit

/**
 * Whether Folio's home was the screen that went to sleep: the one thing that separates an update
 * installed over Folio's own home (Android force-stops the app and leaves no Home task, so nothing
 * is in front on unlock unless the repair starts it) from one installed while the user was in
 * another app (that app must stay in front; Folio appearing over it would be a fault).
 *
 * [MainActivity.onStop] sets it when the stop is the display sleeping, [MainActivity.onStart]
 * clears it when Folio is visible again, and [AfterUpdateReceiver] consumes it to start the repair
 * at most once per sleep. Its own small file, never DataStore: the stop it is written in may be the
 * last thing the process does before an install replaces it.
 */
internal object HomeInFront {
    private const val FILE = "folio_home_front"
    private const val KEY = "asleep_in_front"

    /** False when unreadable: the repair never runs on a guess. */
    fun isSet(context: Context): Boolean = try {
        prefs(context).getBoolean(KEY, false)
    } catch (e: Exception) {
        false
    }

    /**
     * `apply()`: this runs in a stop, never on a hot path. The framework waits for queued writes
     * when the stop completes, and the install that could replace the process comes later still.
     */
    fun set(context: Context, inFront: Boolean) {
        runCatching { prefs(context).edit { putBoolean(KEY, inFront) } }
    }

    /**
     * True once, then cleared. Written through to disk here (`commit`): one write per update, in a
     * receiver, and a start this flag allowed must not be allowed again if the process is replaced
     * before an asynchronous write landed.
     */
    @SuppressLint("ApplySharedPref")
    fun consume(context: Context): Boolean = try {
        val prefs = prefs(context)
        val inFront = prefs.getBoolean(KEY, false)
        if (inFront) prefs.edit(commit = true) { putBoolean(KEY, false) }
        inFront
    } catch (e: Exception) {
        false
    }

    private fun prefs(context: Context): SharedPreferences =
        context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)
}
