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
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.Person
import androidx.core.app.RemoteInput
import androidx.core.content.ContextCompat
import com.folio.launcher.R
import com.folio.launcher.data.CarTest
import com.folio.launcher.data.CarTestFailure
import com.folio.launcher.data.PrefsStore
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * The one Android Auto surface a sideloaded app can reach (brief car-0): a messaging notification,
 * built exactly as developer.android.com/training/cars/communication/notification-messaging asks, so
 * Android Auto shows it, reads it aloud and puts the driver's spoken reply into its reply Action.
 *
 * Settings › Car's row is the only thing that ever calls this: nothing here runs — no channel, no
 * notification, no timer — for someone who never taps it. It owns the wait and its one-at-a-time
 * guard too (brief car-0f), so a re-created ViewModel can't schedule a second post.
 */
object CarProbe {
    /** The channel's name as the system shows it; high importance, so Android Auto takes the post. */
    const val CHANNEL_ID = "car"
    const val CHANNEL_NAME = "Car"

    /** One conversation: one notification id, so a reply replaces the message Android Auto is showing. */
    const val NOTIFICATION_ID = 1001
    const val CONVERSATION_ID = 1

    /** The two Intent actions the guide's service handles. */
    const val ACTION_REPLY = "com.folio.launcher.car.REPLY"
    const val ACTION_MARK_AS_READ = "com.folio.launcher.car.MARK_AS_READ"

    /** The guide's conversation-id extra, and the key the driver's spoken reply arrives under. */
    const val EXTRA_CONVERSATION_ID = "conversation_id"
    const val REMOTE_INPUT_KEY = "car_reply"

    /** Who the test speaks as, and the one line it opens with: plain and short, it is read aloud. */
    const val SENDER_NAME = "Opagent test"
    const val FIRST_TEXT = "This is Opagent's car test. Reply with any short phrase."

    /**
     * How long the row waits, so there is time to be parked and looking at the car screen. Ten
     * seconds, not thirty (brief car-0f): a plain coroutine delay cannot wake a phone that suspended
     * of its own accord, so a long wait invites a late post that reads as a refusal.
     */
    const val DELAY_MS = 10_000L

    /** A spoken phrase is short; the stored one is capped rather than trusted. */
    const val MAX_REPLY = 200

    private const val REQ_REPLY = 1
    private const val REQ_MARK_AS_READ = 2

    /** How [postChecked] waits for the system to show the notification it was just handed (2 s at most). */
    private const val POST_POLL_TRIES = 10
    private const val POST_POLL_MS = 200L

    /**
     * The wait runs on a process-wide scope rather than the ViewModel's: the screen going off or the
     * activity stopping must not cancel it. No foreground service (out of scope) and no alarm — an
     * exact alarm on Android 14+ needs SCHEDULE_EXACT_ALARM and a separate user grant, which is more
     * than a five-minute probe is worth; a process death during the wait leaves [CarTest.pendingAtMs]
     * on disk, and the row then says the test didn't run rather than pretending it did.
     */
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    /** The wait in flight, as its [CarTest.pendingAtMs]; 0 = nothing pending. The one guard. */
    private val running = AtomicLong(0L)

    /** True while [pendingAtMs] is the wait this process is actually running. */
    fun isWaiting(pendingAtMs: Long): Boolean = pendingAtMs > 0L && running.get() == pendingAtMs

    /**
     * Checks what would stop a post right now: the app's notification permission (Android 13+), the
     * app's notifications themselves, and the "Car" channel — a blocked channel posts nothing while
     * every app-level check still reads fine (brief car-0f). Null = a notification would post.
     */
    fun blockedReason(context: Context): String? {
        appBlockedReason(context)?.let { return it }
        val channel = context.getSystemService(NotificationManager::class.java)
            ?.getNotificationChannel(CHANNEL_ID)
        if (channel != null && channel.importance == NotificationManager.IMPORTANCE_NONE) {
            return CarTestFailure.CHANNEL
        }
        return null
    }

    /** The app-level half only ([blockedReason]'s first two checks): the row's "notifications are off". */
    fun appBlockedReason(context: Context): String? {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            return CarTestFailure.PERMISSION
        }
        if (!NotificationManagerCompat.from(context).areNotificationsEnabled()) {
            return CarTestFailure.PERMISSION
        }
        return null
    }

    /**
     * The row's tap: one wait, ten seconds from now. A second tap while one is pending does nothing
     * (the guard is the token itself, so it survives a re-created ViewModel); false = nothing started.
     */
    fun start(context: Context, store: PrefsStore): Boolean {
        val pendingAt = System.currentTimeMillis()
        if (!running.compareAndSet(0L, pendingAt)) return false
        val app = context.applicationContext
        scope.launch { runTest(app, store, pendingAt) }
        return true
    }

    private suspend fun runTest(app: Context, store: PrefsStore, pendingAt: Long) {
        try {
            // Before the wait is scheduled at all: a blocked post is said now, not in ten seconds.
            blockedReason(app)?.let { failure ->
                record(store, failure)
                return
            }
            val due = SystemClock.elapsedRealtime() + DELAY_MS
            // On disk before the wait: a process that dies here leaves a marker the row explains.
            store.update { it.copy(carTest = CarTest(pendingAtMs = pendingAt)) }
            delay(DELAY_MS)
            // Checked again, at post time: the permission or the channel can go off during the wait.
            blockedReason(app)?.let { failure ->
                record(store, failure)
                return
            }
            val lateMs = (SystemClock.elapsedRealtime() - due).coerceAtLeast(0L)
            val test = CarTest(sentAtMs = System.currentTimeMillis(), lateMs = lateMs)
            val failure = postChecked(app, test)
            if (failure == null) {
                store.update { it.copy(carTest = test) }
            } else {
                record(store, failure)
            }
        } finally {
            running.set(0L)
        }
    }

    /** Records why nothing was posted, for the row to say. */
    private suspend fun record(store: PrefsStore, failure: String) {
        store.update { it.copy(carTest = CarTest(failure = failure)) }
    }

    /** High-importance, created on the first post (and the guide's own channel setup). */
    fun channel(context: Context) {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        if (manager.getNotificationChannel(CHANNEL_ID) != null) return
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, CHANNEL_NAME, NotificationManager.IMPORTANCE_HIGH).apply {
                description = "The Android Auto test message (Settings › Advanced)."
            },
        )
    }

    /**
     * The test's notification: a [NotificationCompat.MessagingStyle] conversation from [SENDER_NAME],
     * with the reply Action (RemoteInput, semantic reply, no UI) and the mark-as-read Action
     * (semantic mark-as-read, no UI) the guide requires. After a reply the owner's own words and
     * "Opagent heard: …" join the thread, which is what ends the system's spinner and what the car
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
            style.addMessage("Opagent heard: ${test.reply}", test.replyAtMs, sender)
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

    /**
     * Posts and proves it: "Sent" is only ever recorded when this returns null — the notify didn't
     * throw and this run's notification is in [NotificationManager.getActiveNotifications]. Any
     * other answer is the reason the row will say (briefs car-0f, car-0g).
     *
     * The system is handed the notification asynchronously, so it is looked for up to ten times,
     * 200 ms apart (a suspend delay, off the main thread), and only ever taken as this run's: the
     * previous test's notification is cancelled first so the search starts from "absent", and the
     * notification's own `when` — this run's send time — must match [test]'s, so an older test that
     * somehow survived can't pass for a post that failed.
     */
    private suspend fun postChecked(context: Context, test: CarTest): String? {
        blockedReason(context)?.let { return it }
        channel(context)
        // Only this path cancels. The reply's re-post goes through [post] below, which never does:
        // it belongs to the same run, later, and must leave the conversation (and its "Opagent
        // heard: …" line) in place.
        cancel(context)
        try {
            notifyNow(context, test)
        } catch (t: Throwable) {
            if (t is kotlinx.coroutines.CancellationException) throw t
            return t.javaClass.simpleName
        }
        repeat(POST_POLL_TRIES) {
            if (posted(context, test)) return null
            delay(POST_POLL_MS)
        }
        return if (posted(context, test)) null else CarTestFailure.MISSING
    }

    /** Present, and this run's: the `when` [build] set from [CarTest.sentAtMs], never an older test's. */
    private fun posted(context: Context, test: CarTest): Boolean =
        context.getSystemService(NotificationManager::class.java)
            ?.activeNotifications
            ?.any { it.id == NOTIFICATION_ID && it.notification.`when` >= test.sentAtMs }
            ?: false

    /** Best effort, for the conversation re-post after a reply: the reply itself is already recorded. */
    fun post(context: Context, test: CarTest) {
        channel(context)
        if (blockedReason(context) != null) return
        runCatching { notifyNow(context, test) }
    }

    /**
     * The one notify call. The platform's permission is checked here in so many words (as well as in
     * [blockedReason], which says why): lint and a reader both need to see the check beside the call.
     */
    private fun notifyNow(context: Context, test: CarTest) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            return
        }
        NotificationManagerCompat.from(context).notify(NOTIFICATION_ID, build(context, test))
    }

    fun cancel(context: Context) {
        runCatching { NotificationManagerCompat.from(context).cancel(NOTIFICATION_ID) }
    }
}
