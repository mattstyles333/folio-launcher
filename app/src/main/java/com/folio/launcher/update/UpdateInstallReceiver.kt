package com.folio.launcher.update

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.os.Build
import com.folio.launcher.FolioApp

/**
 * The system's answer to `session.commit()` (contract 8, 9). The intent is explicit, so it can only
 * reach this non-exported receiver. Delivered to a process the install is about to replace (or
 * killed mid-install), its Application is this one: [FolioApp.onCreate] has made the controller
 * before this runs, and a pending confirmation or a failure is stored with `commit()` for the next
 * start. A broadcast that arrives when it can't be handed over is dropped; the next start judges
 * the install by the installed versionCode anyway (rule 9).
 *
 * `STATUS_PENDING_USER_ACTION` carries the confirmation as an **Intent** in [Intent.EXTRA_INTENT]
 * (not an IntentSender): the controller keeps it in memory and the row's tap starts it.
 */
class UpdateInstallReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        runCatching {
            val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, Int.MIN_VALUE)
            if (status == Int.MIN_VALUE) return@runCatching
            // Rule 8/9: the process only takes a status for the session it asked for.
            val sessionId = intent.getIntExtra(PackageInstaller.EXTRA_SESSION_ID, -1)
            val message = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE)
            val confirm: Intent? =
                if (Build.VERSION.SDK_INT >= 33) {
                    intent.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra(Intent.EXTRA_INTENT)
                }
            val app = context.applicationContext
            if (app is FolioApp) app.updates.onInstallResult(status, sessionId, message, confirm)
        }
    }

    companion object {
        /** The explicit action Opagent's own PendingIntent carries; the receiver is found by class. */
        const val ACTION_STATUS = "com.folio.launcher.update.INSTALL_STATUS"
    }
}

/** The system's status codes as plain reasons; success and the confirm request are told apart first. */
internal fun installFailureOf(status: Int): InstallFailure = when (status) {
    PackageInstaller.STATUS_FAILURE_BLOCKED -> InstallFailure.Blocked
    PackageInstaller.STATUS_FAILURE_ABORTED -> InstallFailure.Aborted
    PackageInstaller.STATUS_FAILURE_INVALID -> InstallFailure.Invalid
    PackageInstaller.STATUS_FAILURE_CONFLICT -> InstallFailure.Conflict
    PackageInstaller.STATUS_FAILURE_STORAGE -> InstallFailure.Storage
    PackageInstaller.STATUS_FAILURE_INCOMPATIBLE -> InstallFailure.Incompatible
    PackageInstaller.STATUS_FAILURE_TIMEOUT -> InstallFailure.Timeout
    else -> InstallFailure.Other
}
