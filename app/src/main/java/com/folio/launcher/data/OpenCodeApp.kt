package com.folio.launcher.data

import android.content.Context
import android.content.Intent
import android.net.Uri

/**
 * The OpenCode app, for a tap on one of the home rail's capsules (contract folio-opencode-sessions
 * §4): its own `opencode://session/<id>` scheme, its launcher entry when that doesn't resolve, and
 * nothing at all when the app isn't installed. Never throws, and never retries.
 */
object OpenCodeApp {
    const val PACKAGE = "ai.opencode.mobilecode"

    /** `opencode://session/<sessionId>`: the id is one path segment, so it can't retarget the URL. */
    fun sessionUri(sessionId: String): Uri = Uri.Builder()
        .scheme("opencode")
        .authority("session")
        .appendPath(sessionId)
        .build()

    fun viewIntent(sessionId: String): Intent =
        Intent(Intent.ACTION_VIEW, sessionUri(sessionId)).setPackage(PACKAGE)

    /** True when [sessionId] went to the app, one way or the other. A hold or a drag is the caller's. */
    fun open(host: Context, sessionId: String): Boolean {
        if (sessionId.isEmpty()) return false
        val bySession = runCatching {
            val intent = viewIntent(sessionId)
            if (host.packageManager.resolveActivity(intent, 0) == null) return@runCatching false
            host.startActivity(intent)
            true
        }.getOrDefault(false)
        if (bySession) return true
        // No session route (or it was refused going out): the app's own front door, if there is one.
        return runCatching {
            val launch = host.packageManager.getLaunchIntentForPackage(PACKAGE) ?: return@runCatching false
            host.startActivity(launch)
            true
        }.getOrDefault(false)
    }
}
