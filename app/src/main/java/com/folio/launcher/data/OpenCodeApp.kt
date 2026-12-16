package com.folio.launcher.data

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri

/**
 * The OpenCode app, for the docket's button and a hold on a session (contract folio-opencode-sessions
 * §4): its own `opencode://session/<id>` scheme, its launcher entry when that doesn't resolve, and
 * nothing at all when the app isn't installed. Never throws, and never retries.
 *
 * Two builds answer to "OpenCode" (brief folio-9d): the release from Google Play, and the public
 * dev build ("OpenCode Dev") that GitHub publishes — the one an emulator can install. The release
 * wins whenever both are there.
 */
object OpenCodeApp {
    /** Release first, then the dev build. */
    val PACKAGES = listOf("ai.opencode.mobilecode", "ai.opencode.mobilecode.debug")

    /** Whichever of [PACKAGES] is installed, release first; null when neither is. */
    fun installed(pm: PackageManager): String? = PACKAGES.firstOrNull { pkg ->
        runCatching { pm.getLaunchIntentForPackage(pkg) != null }.getOrDefault(false)
    }

    /** `opencode://session/<sessionId>`: the id is one path segment, so it can't retarget the URL. */
    fun sessionUri(sessionId: String): Uri = Uri.Builder()
        .scheme("opencode")
        .authority("session")
        .appendPath(sessionId)
        .build()

    fun viewIntent(sessionId: String, pkg: String): Intent =
        Intent(Intent.ACTION_VIEW, sessionUri(sessionId)).setPackage(pkg)

    /** True when [sessionId] went to the app, one way or the other. A hold or a drag is the caller's. */
    fun open(host: Context, sessionId: String): Boolean {
        if (sessionId.isEmpty()) return false
        for (pkg in PACKAGES) {
            val bySession = runCatching {
                val intent = viewIntent(sessionId, pkg)
                if (host.packageManager.resolveActivity(intent, 0) == null) return@runCatching false
                host.startActivity(intent)
                true
            }.getOrDefault(false)
            if (bySession) return true
        }
        // No session route (or it was refused going out): the app's own front door, if there is one.
        for (pkg in PACKAGES) {
            val sent = runCatching {
                val launch = host.packageManager.getLaunchIntentForPackage(pkg) ?: return@runCatching false
                host.startActivity(launch)
                true
            }.getOrDefault(false)
            if (sent) return true
        }
        return false
    }
}
