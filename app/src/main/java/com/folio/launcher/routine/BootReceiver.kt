package com.folio.launcher.routine

import android.app.AlarmManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.folio.launcher.FolioApp
import com.folio.launcher.places.PlaceTracker
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

internal inline fun guardRoutine(block: () -> Unit) {
    runCatching(block).onFailure { android.util.Log.e("Routine", it.javaClass.simpleName) }
}

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) = guardRoutine {
        if ((context.applicationContext as FolioApp).safeMode) return@guardRoutine
        when (intent.action) {
            Intent.ACTION_BOOT_COMPLETED -> {
                guardRoutine { RoutineAlarms.onBoot(context) }
                val pending = goAsync()
                CoroutineScope(Dispatchers.Main).launch {
                    try {
                        guardRoutine { withTimeoutOrNull(8_000) { PlaceTracker.onBoot(context) } }
                    } finally {
                        pending.finish()
                    }
                }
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
