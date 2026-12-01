package com.folio.launcher.car

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.Person
import androidx.core.app.RemoteInput
import androidx.core.content.ContextCompat
import com.folio.launcher.R
import com.folio.launcher.data.CarTest
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * The one Android Auto surface a sideloaded app can reach (brief car-0): a messaging notification,
 * built exactly as developer.android.com/training/cars/communication/notification-messaging asks, so
 * Android Auto shows it, reads it aloud and puts the driver's spoken reply into its reply Action.
 *
 * Settings › Car's row is the only thing that ever calls this: nothing here runs — no channel, no
 * notification, no timer — for someone who never taps it.
 */
object CarProbe {
    /** The channel's name as the system shows it; high importance, so Android Auto takes the post. */
    const val CHANNEL_ID = "car"
    const val CHANNEL_NAME = "Car"

    /** One conversation: one notification id, so a reply replaces the message Audio Auto is showing. */
    const val NOTIFICATION_ID = 1001
    const val CONVERSATION_ID = 1

    /** The two Intent actions the guide's service handles. */
    const val ACTION_REPLY = "com.folio.launcher.car.REPLY"
    const val ACTION_MARK_AS_READ = "com.folio.launcher.car.MARK_AS_READ"

    /** The guide's conversation-id extra, and the key the driver's spoken reply arrives under. */
    const val EXTRA_CONVERSATION_ID = "conversation_id"
    const val REMOTE_INPUT_KEY = "car_reply"

    /** Who the test speaks as, and the one line it opens with: plain and short, it is read aloud. */
    const val SENDER_NAME = "Folio test"
    const val FIRST_TEXT = "This is Folio's car test. Reply with any short phrase."

    /** How long the row waits, so there is time to be parked and looking at the car screen. */
    const val DELAY_MS = 30_000L

    /** A spoken phrase is short; the stored one is capped rather than trusted. */
    const val MAX_REPLY = 200

    private const val REQ_REPLY = 1
    private const val REQ_MARK_AS_READ = 2

    /**
     * The 30 s wait, on a process-wide scope rather than the ViewModel's: the screen going off or the
     * activity stopping must not cancel it. No foreground service (out of scope) and no alarm — an
     * exact alarm on Android 14+ needs SCHEDULE_EXACT_ALARM and a separate user grant, which is more
     * than a five-minute probe is worth; a process death inside 30 s loses the post (the row then
     * still reads "Not run yet", so nothing claims a test that never happened).
     */
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    fun schedule(onReady: suspend () -> Unit): Job = scope.launch {
        delay(DELAY_MS)
        onReady()
    }

    /** High-importance, created on the first post (and the guide's own channel setup). */
    fun channel(context: Context) {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        if (manager.getNotificationChannel(CHANNEL_ID) != null) return
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, CHANNEL_NAME, NotificationManager.IMPORTANCE_HIGH).apply {
                description = "The Settings › Car test message."
            },
        )
    }

    /**
     * The test's notification: a [NotificationCompat.MessagingStyle] conversation from [SENDER_NAME],
     * with the reply Action (RemoteInput, semantic reply, no UI) and the mark-as-read Action
     * (semantic mark-as-read, no UI) the guide requires. After a reply the owner's own words and
     * "Folio heard: …" join the thread, which is what ends the system's spinner and what the car
     * reads back.
     */
    fun build(context: Context, test: CarTest): Notification {
        val owner = Person.Builder().setName("You").setKey("folio.owner").build()
        val sender = Person.Builder().setName(SENDER_NAME).setKey("folio.car.test").build()
        val sentAt = if (test.sentAtMs > 0L) test.sentAtMs else System.currentTimeMillis()

        val style = NotificationCompat.MessagingStyle(owner)
            .setConversationTitle(SENDER_NAME)
            .setGroupConversation(false)
            .addMessage(FIRST_TEXT, sentAt, sender)
        if (test.reply.isNotEmpty() && test.replyAtMs > 0L) {
            style.addMessage(test.reply, test.replyAtMs, owner)
            style.addMessage("Folio heard: ${test.reply}", test.replyAtMs, sender)
        }

        return NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setStyle(style)
            .setCategory(NotificationCompat.CATEGORY_MESSAGE)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setWhen(sentAt)
            .setShowWhen(true)
            .setAutoCancel(false)
            // A reply rewrites the same conversation; only the first post chimes.
            .setOnlyAlertOnce(test.replyAtMs > 0L)
            .addAction(replyAction(context))
            .addInvisibleAction(markAsReadAction(context))
            .build()
    }

    private fun conversationIntent(context: Context, action: String): Intent =
        Intent(context, CarReplyService::class.java)
            .setAction(action)
            .putExtra(EXTRA_CONVERSATION_ID, CONVERSATION_ID)

    /** Semantic reply, no UI, one RemoteInput — and the only mutable PendingIntent, as required. */
    private fun replyAction(context: Context): NotificationCompat.Action {
        val pending = PendingIntent.getService(
            context,
            REQ_REPLY,
            conversationIntent(context, ACTION_REPLY),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE,
        )
        return NotificationCompat.Action.Builder(
            R.mipmap.ic_launcher,
            "Reply",
            pending,
        )
            .setSemanticAction(NotificationCompat.Action.SEMANTIC_ACTION_REPLY)
            .setShowsUserInterface(false)
            .addRemoteInput(RemoteInput.Builder(REMOTE_INPUT_KEY).build())
            .build()
    }

    /** Semantic mark-as-read, no UI, no RemoteInput — immutable, since nothing is written into it. */
    private fun markAsReadAction(context: Context): NotificationCompat.Action {
        val pending = PendingIntent.getService(
            context,
            REQ_MARK_AS_READ,
            conversationIntent(context, ACTION_MARK_AS_READ),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Action.Builder(
            R.mipmap.ic_launcher,
            "Mark as Read",
            pending,
        )
            .setSemanticAction(NotificationCompat.Action.SEMANTIC_ACTION_MARK_AS_READ)
            .setShowsUserInterface(false)
            .build()
    }

    /** Posts (or updates) the conversation. Does nothing without the notification permission. */
    fun post(context: Context, test: CarTest) {
        channel(context)
        // Android 13+ only: before that POST_NOTIFICATIONS isn't a runtime permission at all.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            return
        }
        val manager = NotificationManagerCompat.from(context)
        if (!manager.areNotificationsEnabled()) return
        runCatching { manager.notify(NOTIFICATION_ID, build(context, test)) }
    }

    fun cancel(context: Context) {
        runCatching { NotificationManagerCompat.from(context).cancel(NOTIFICATION_ID) }
    }
}
