package com.folio.launcher.update

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.PowerManager
import com.folio.launcher.MainActivity
import com.folio.launcher.data.RingerController

/**
 * Installing force-stops Folio and takes its home task away. With the screen on the system starts
 * Home again by itself; with the display asleep nothing does, and unlocking resumes the other
 * launcher's old home task (seen on the emulator, folio-emu-14). The system's own
 * `MY_PACKAGE_REPLACED`, only while this app is the default Home app and the screen is off, starts
 * Folio's own [MainActivity] — the platform always allows a home app to start an activity, though
 * whether it is honoured while asleep is the device's to say, so a refused start changes nothing
 * and is never retried. The extra marks the instance so it can remove itself once it is left
 * (a non-home task must not linger); the first real Home press then starts the proper one.
 */
class AfterUpdateReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        runCatching {
            if (intent.action != Intent.ACTION_MY_PACKAGE_REPLACED) return@runCatching
            val app = context.applicationContext
            // Screen on: the system restarts Home itself, and an update must never pull Folio in
            // front of the app the user is using.
            val interactive = app.getSystemService(PowerManager::class.java)?.isInteractive ?: true
            if (interactive) return@runCatching
            // Not Home any more: starting Folio would be an app jumping in front of the launcher
            // the user chose.
            if (!RingerController.isDefaultHome(app)) return@runCatching
            app.startActivity(
                Intent(Intent.ACTION_MAIN)
                    .addCategory(Intent.CATEGORY_HOME)
                    .setClass(app, MainActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    .putExtra(EXTRA_AFTER_UPDATE, true),
            )
        }
    }

    companion object {
        /** Marks the instance this repair started; [MainActivity] removes it once it is no longer in front. */
        const val EXTRA_AFTER_UPDATE = "com.folio.launcher.update.AFTER_UPDATE"
    }
}
