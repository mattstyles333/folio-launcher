package com.folio.launcher.routine

import android.app.AlarmManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.folio.launcher.FolioApp

internal inline fun guardRoutine(block: () -> Unit) {
    runCatching(block).onFailure { android.util.Log.e("Routine", it.javaClass.simpleName) }
}

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) = guardRoutine {
        if ((context.applicationContext as FolioApp).safeMode) return
        when (intent.action) {
            Intent.ACTION_BOOT_COMPLETED -> {
                RoutineAlarms.onBoot(context)
                // p4: restore places here.
            }
            Intent.ACTION_MY_PACKAGE_REPLACED, Intent.ACTION_TIME_CHANGED,
            AlarmManager.ACTION_SCHEDULE_EXACT_ALARM_PERMISSION_STATE_CHANGED -> RoutineAlarms.onBoot(context)
        }
    }
}

class RoutineReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) = guardRoutine {
        val app = context.applicationContext as FolioApp
        if (!app.safeMode) app.routine.receive(intent)
    }
}
