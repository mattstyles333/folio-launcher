package com.folio.launcher.places

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.folio.launcher.FolioApp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

class GeofenceReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val app = context.applicationContext as FolioApp
        if (app.hubOrNull == null) return
        val pending = goAsync()
        CoroutineScope(Dispatchers.Main).launch {
            try {
                withTimeoutOrNull(8_000) {
                    if (intent.action == Intent.ACTION_BOOT_COMPLETED) PlaceTracker.onBoot(app)
                    else app.places.receive(intent)
                }
            } finally {
                pending.finish()
            }
        }
    }
}
