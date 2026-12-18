package com.folio.launcher.routine

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.folio.launcher.FolioApp

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if ((context.applicationContext as FolioApp).safeMode) return
        RoutineAlarms.onBoot(context)
        // p4: restore places here on Intent.ACTION_BOOT_COMPLETED.
    }
}

class RoutineReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val app = context.applicationContext as FolioApp
        if (!app.safeMode) app.routine.receive(intent)
    }
}
