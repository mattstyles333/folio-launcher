package com.folio.launcher.car

import android.app.Service
import android.content.Intent
import android.os.IBinder
import androidx.core.app.RemoteInput
import com.folio.launcher.data.PrefsStore
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/**
 * Android Auto's two messaging Actions, as the guide requires them: a Service, never an Activity,
 * with the driver's spoken words arriving in [CarProbe.REMOTE_INPUT_KEY] through the reply Action's
 * RemoteInput. The system puts an app started from a notification's PendingIntent on its allowlist,
 * so a plain Service does the work the guide's (deprecated) IntentService did.
 *
 * One consumer, in arrival order (brief car-0f): a spoken reply and a mark-as-read can arrive
 * together, and the reply's record and re-post must land before the cancel — never racing it. The
 * service stops only once the queue is empty, and work in flight is never cancelled by a stop.
 *
 * The probe carries fixed test text only: the reply is the owner's own phrase, stored in Prefs for
 * the Settings row and the conversation, never logged and never sent anywhere.
 */
class CarReplyService : Service() {
    /** Arrival order, unbounded: two quick actions are both handled, in the order they came. */
    private val queue = Channel<Action>(Channel.UNLIMITED)

    private val queued = AtomicInteger(0)

    /** Owned by the service's lifetime; [onDestroy] stops the consumer only after the queue drains. */
    private val worker = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private data class Action(val intent: Intent, val startId: Int)

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        worker.launch {
            for (action in queue) {
                runCatching { handle(action.intent) }
                // The last start id seen so far: stopping now takes every earlier start with it.
                if (queued.decrementAndGet() == 0) stopSelf(action.startId)
            }
        }
    }

    /**
     * Nothing is cancelled here: a stop waits for the queue to drain, and closing the queue only ends
     * the consumer once the item it is handling has finished (brief car-0f).
     */
    override fun onDestroy() {
        queue.close()
        super.onDestroy()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent == null) {
            stopSelf(startId)
            return START_NOT_STICKY
        }
        queued.incrementAndGet()
        if (queue.trySend(Action(intent, startId)).isFailure) {
            queued.decrementAndGet()
            stopSelf(startId)
        }
        return START_NOT_STICKY
    }

    private suspend fun handle(intent: Intent) {
        val conversation = intent.getIntExtra(CarProbe.EXTRA_CONVERSATION_ID, -1)
        if (conversation != CarProbe.CONVERSATION_ID) return
        when (intent.action) {
            CarProbe.ACTION_REPLY -> reply(spokenText(intent))
            CarProbe.ACTION_MARK_AS_READ -> markAsRead()
        }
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
     * "Opagent heard: …": the update is what ends the car's spinner, and the new line is what it reads.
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
}
