package com.folio.launcher.car

import android.app.Service
import android.content.Intent
import android.os.IBinder
import androidx.core.app.RemoteInput
import com.folio.launcher.data.PrefsStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/**
 * Android Auto's two messaging Actions, as the guide requires them: a Service, never an Activity,
 * with the driver's spoken words arriving in [CarProbe.REMOTE_INPUT_KEY] through the reply Action's
 * RemoteInput. The system puts an app started from a notification's PendingIntent on its allowlist,
 * so a plain Service does the work the guide's (deprecated) IntentService did, off the main thread.
 *
 * The probe carries fixed test text only: the reply is the owner's own phrase, stored in Prefs for
 * the Settings row and the conversation, never logged and never sent anywhere.
 */
class CarReplyService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action
        val conversation = intent?.getIntExtra(CarProbe.EXTRA_CONVERSATION_ID, -1) ?: -1
        if (action == null || conversation != CarProbe.CONVERSATION_ID) {
            stopSelf(startId)
            return START_NOT_STICKY
        }
        when (action) {
            CarProbe.ACTION_REPLY -> scope.launch {
                try {
                    reply(spokenText(intent))
                } finally {
                    stopSelf(startId)
                }
            }
            CarProbe.ACTION_MARK_AS_READ -> scope.launch {
                try {
                    markAsRead()
                } finally {
                    stopSelf(startId)
                }
            }
            else -> stopSelf(startId)
        }
        return START_NOT_STICKY
    }

    /** The transcription Android Auto put into the reply PendingIntent, under the RemoteInput key. */
    private fun spokenText(intent: Intent): String? =
        RemoteInput.getResultsFromIntent(intent)
            ?.getCharSequence(CarProbe.REMOTE_INPUT_KEY)
            ?.toString()
            ?.trim()
            ?.take(CarProbe.MAX_REPLY)
            ?.takeIf { it.isNotEmpty() }

    /**
     * Records what was heard, then posts the conversation again with the owner's own message and
     * "Folio heard: …": the update is what ends the car's spinner, and the new line is what it reads.
     */
    private suspend fun reply(spoken: String?) {
        if (spoken == null) return
        val now = System.currentTimeMillis()
        val store = PrefsStore(this)
        store.update { prefs ->
            prefs.copy(carTest = prefs.carTest.copy(reply = spoken, replyAtMs = now))
        }
        CarProbe.post(this, store.data.first().carTest)
    }

    /** Records the time and takes the notification away, as the brief asks. */
    private suspend fun markAsRead() {
        val now = System.currentTimeMillis()
        PrefsStore(this).update { prefs -> prefs.copy(carTest = prefs.carTest.copy(readAtMs = now)) }
        CarProbe.cancel(this)
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }
}
