package com.folio.launcher.update

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import java.io.File

/**
 * The installer edge (contract facts): a PackageInstaller session for Opagent itself, the APK written
 * into it, then commit with an explicit, mutable status broadcast. USER_ACTION_NOT_REQUIRED asks
 * Android to install silently; the system may still answer with a confirmation intent, which the
 * receiver hands to the row. Never throws: false means the session never committed.
 *
 * [beforeCommit] writes the attempt marker and returns whether it is on disk; a false answer (or
 * anything thrown between createSession and commit) abandons the session, so no staged session or
 * orphaned install is left behind.
 */
internal class ApkInstaller(private val context: Context) {

    fun commit(apk: File, beforeCommit: (sessionId: Int) -> Boolean): Boolean {
        var sessionId = -1
        return try {
            val installer = context.packageManager.packageInstaller
            val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
                // Opagent updates itself: the system must know whose session this is.
                setAppPackageName(context.packageName)
                setSize(apk.length())
                setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
            }
            sessionId = installer.createSession(params)
            try {
                var marked = false
                installer.openSession(sessionId).use { session ->
                    session.openWrite(APK_IN_SESSION, 0, apk.length()).use { out ->
                        apk.inputStream().use { input -> input.copyTo(out, 64 * 1024) }
                        session.fsync(out)
                    }
                    marked = beforeCommit(sessionId)
                    if (marked) session.commit(statusIntent().intentSender)
                }
                if (!marked) runCatching { installer.abandonSession(sessionId) }
                marked
            } catch (t: Throwable) {
                runCatching { installer.abandonSession(sessionId) }
                false
            }
        } catch (t: Throwable) {
            false
        }
    }

    /**
     * Explicit (the system can only deliver it to Opagent) and mutable (the system fills in the
     * pending confirmation); Android 14 refuses an implicit mutable PendingIntent.
     */
    private fun statusIntent(): PendingIntent {
        val intent = Intent(context, UpdateInstallReceiver::class.java)
            .setAction(UpdateInstallReceiver.ACTION_STATUS)
        return PendingIntent.getBroadcast(
            context,
            REQUEST,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE,
        )
    }

    private companion object {
        const val APK_IN_SESSION = "folio.apk"
        const val REQUEST = 48
    }
}
