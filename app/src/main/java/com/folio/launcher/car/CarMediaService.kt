package com.folio.launcher.car

import android.app.Notification
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import androidx.core.app.NotificationCompat
import androidx.media3.common.MediaItem
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.CommandButton
import androidx.media3.session.DefaultMediaNotificationProvider
import androidx.media3.session.LibraryResult
import androidx.media3.session.MediaConstants
import androidx.media3.session.MediaLibraryService
import androidx.media3.session.MediaLibraryService.LibraryParams
import androidx.media3.session.MediaLibraryService.MediaLibrarySession
import androidx.media3.session.MediaNotification
import androidx.media3.session.MediaSession
import androidx.media3.session.SessionError
import com.folio.launcher.FolioApp
import com.folio.launcher.R
import com.folio.launcher.data.BoardSession
import com.folio.launcher.data.SessionGroups
import com.google.common.collect.ImmutableList
import com.google.common.util.concurrent.ListenableFuture
import com.google.common.util.concurrent.SettableFuture
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Folio's Android Auto media app (brief aa-1): a [MediaLibraryService] whose library is the session
 * board — three tabs the car's knob walks (Needs you, Running, Finished) and one playable item per
 * session — and whose [TtsPlayer] reads a session aloud when it is played.
 *
 * It is off until Settings › Car › "Android Auto app" is switched on ([CarMediaSwitch]), which only
 * flips this component's enabled state: while it is off Android Auto can't see or bind it, and
 * nothing here runs. Everything is lazy, so a car binding this with Folio's process dead gets a
 * session at once: no read, no TTS engine and no timer before the car asks for the library.
 *
 * In Folio's bare safe mode ([FolioApp.safeMode]) the service is inert: [onGetSession] returns null,
 * no library, no engine and no session is built, and nothing reads or speaks. The bare home must
 * never touch prefs or normal code, so the media app stays out of it until a normal start.
 *
 * The docs this meets, line by line, are quoted in AndroidManifest.xml and automotive_app_desc.xml.
 */
@androidx.annotation.OptIn(markerClass = [UnstableApi::class])
class CarMediaService : MediaLibraryService() {
    /** Reads and answers the car's callbacks off the app thread; never completed on it (legacy browsers). */
    private val io = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** Session calls (notifications) run here, on the player's own thread. */
    private val main = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private var library: CarLibrary? = null
    private var player: TtsPlayer? = null
    private var session: MediaLibrarySession? = null

    /** The 10 s refresh (behaviour 4): only while an Android Auto controller is connected. */
    private var poll: Job? = null

    /** Connected Android Auto / Automotive OS controllers: the only ones that may cause a read. */
    private val cars = AtomicInteger(0)

    /** The last list each parent was served or announced, so only a changed tab is notified. */
    private val seen = HashMap<String, String>()

    /** True while this process shows the bare home: no library, no engine, no session. */
    private val bareMode: Boolean get() = (application as? FolioApp)?.safeMode == true

    override fun onCreate() {
        super.onCreate()
        if (bareMode) return
        // The notification carries a session's title, so keep it off the lock screen: the public
        // version is one neutral line. It goes when the utterance ends or is stopped, because the
        // player reports STATE_IDLE then and the service never shows a notification for an idle one.
        setMediaNotificationProvider(LibraryNotification(this))
        setShowNotificationForIdlePlayer(SHOW_NOTIFICATION_FOR_IDLE_PLAYER_NEVER)
        // If the system refuses to promote the service to the foreground (the car asked to play
        // while Folio is in the background and Android says no), the play ends cleanly instead of
        // crashing: media3 reports it here.
        setListener(
            object : Listener {
                override fun onForegroundServiceStartNotAllowedException() {
                    stopEverything()
                }
            },
        )
        ensureSession()
        // Settings' switch Off calls the live instance directly (brief aa-1g note 6).
        CarMediaSwitch.running(this)
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaLibrarySession? =
        if (bareMode) null else ensureSession()

    /**
     * The session, built on first use. The last car leaving releases it and stops the service; when
     * something is still bound and the car comes back, this builds a fresh one for it.
     */
    private fun ensureSession(): MediaLibrarySession? {
        session?.let { return it }
        val reader = library ?: CarLibrary(this).also { library = it }
        val speech = player ?: TtsPlayer(this, io, TtsPlayer.Voice { mediaId ->
            // Only the car's own play may read (brief aa-1g note 5): with no Android Auto
            // controller connected nothing may leave the phone, not even a peek.
            if (cars.get() > 0) reader.textFor(mediaId) else null
        }).also { player = it }
        return MediaLibrarySession.Builder(this, speech, Library()).build().also { session = it }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Settings › Car switched the row off: release the session, stop the speech and the reads,
        // and let the service go. It runs before the component is disabled, so this intent lands.
        if (intent?.action == CarMediaSwitch.ACTION_STOP) {
            stopEverything()
            return START_NOT_STICKY
        }
        return super.onStartCommand(intent, flags, startId)
    }

    override fun onDestroy() {
        CarMediaSwitch.stopped(this)
        poll?.cancel()
        poll = null
        session?.release()
        session = null
        player?.release()
        player = null
        library?.close()
        library = null
        io.cancel()
        main.cancel()
        super.onDestroy()
    }

    /**
     * The last Android Auto controller went, or the switch said off: the loop and the read in
     * flight are cancelled, the speech stops and the focus goes back, and the service leaves the
     * foreground (its notification goes with the released session).
     */
    internal fun stopEverything() {
        poll?.cancel()
        poll = null
        library?.cancelReads()
        seen.clear()
        // Pause first: it stops the utterance and abandons the audio focus on the player's thread.
        player?.pause()
        // Releasing first disconnects the car's bound controllers, which the service needs before
        // it can go (MediaSessionService.onTaskRemoved's note); then media3's own stop.
        session?.release()
        session = null
        pauseAllPlayersAndStopSelf()
    }

    /**
     * An Android Auto controller connected (the projector app on the phone, or an Automotive OS
     * media/launcher controller — media3's own [MediaSession.isAutoCompanionController] and
     * [MediaSession.isAutomotiveController] tests): the board is read again every [POLL_MS] from
     * now on, and a tab whose list changed is announced. Nothing is read while none is connected.
     */
    private fun carConnected() {
        if (cars.incrementAndGet() == 1 && poll == null) {
            poll = main.launch {
                while (isActive) {
                    delay(POLL_MS)
                    refresh()
                }
            }
        }
    }

    private fun carDisconnected() {
        if (cars.updateAndGet { current -> (current - 1).coerceAtLeast(0) } == 0) {
            // The car has gone: nothing should still be reading, and the service has no reason to
            // stay in the foreground. Posted, so the session isn't released inside its own callback.
            android.os.Handler(android.os.Looper.getMainLooper()).post {
                // A car that reconnected in the meantime keeps its session.
                if (cars.get() == 0) stopEverything()
            }
        }
    }

    /**
     * Whether [controller] is the car. media3 1.11.1's own tests (MediaSession.java: "Returns
     * whether the given ControllerInfo belongs to an Android Auto companion app controller" /
     * "belongs to an Automotive OS controller") match the package names
     * `com.google.android.projection.gearhead`, `com.android.car.media` and
     * `com.android.car.carlauncher`; System UI, Bluetooth, an assistant and Folio itself are none
     * of them, so they never start a read (brief aa-1g note 5).
     */
    private fun car(session: MediaSession, controller: MediaSession.ControllerInfo): Boolean =
        session.isAutoCompanionController(controller) || session.isAutomotiveController(controller)

    /**
     * The board a browse or play request is answered from: a read only when the car asked, else
     * the last snapshot (null when there is none) — never a read for another controller.
     */
    private suspend fun snapshotFor(isCar: Boolean): CarLibrary.Snapshot? {
        val lib = library ?: return null
        return if (isCar) lib.board() else lib.cached()
    }

    /** One 10 s read: the tabs and their sessions, notifying only the parents whose line changed. */
    private suspend fun refresh() {
        val lib = library ?: return
        val snapshot = lib.board(force = true)
        val now = System.currentTimeMillis()
        announce(
            CarBrowse.ROOT,
            CarBrowse.rootChildren(snapshot.groups, snapshot.live, snapshot.connected, lib.art),
            snapshot.live,
        )
        for (tab in CarTab.entries) {
            val items = if (snapshot.connected) {
                CarBrowse.tabChildren(tab, snapshot.groups, now, lib.art, snapshot.redact)
            } else {
                emptyList()
            }
            announce(CarBrowse.tabId(tab), items, snapshot.live)
        }
    }

    private fun announce(parentId: String, items: List<MediaItem>, live: Boolean) {
        val signature = CarBrowse.signature(items, live)
        val was = seen.put(parentId, signature)
        // Only a parent the car already has is announced: nothing was ever served otherwise.
        if (was != null && was != signature) {
            session?.notifyChildrenChanged(parentId, items.size, null)
        }
    }

    /**
     * One parent's children, read once (the car's three tab reads share one board). A read only
     * when the car asked; any other controller sees the last snapshot, or the "not connected" line
     * when there is none (brief aa-1g note 5).
     */
    private suspend fun childrenOf(parentId: String, isCar: Boolean): List<MediaItem> {
        val lib = library ?: return emptyList()
        val snapshot = snapshotFor(isCar)
        val now = System.currentTimeMillis()
        val items = when {
            parentId == CarBrowse.ROOT ->
                if (snapshot != null && snapshot.connected) {
                    CarBrowse.rootChildren(snapshot.groups, snapshot.live, connected = true, art = lib.art)
                } else {
                    CarBrowse.rootChildren(SessionGroups(), live = false, connected = false, art = lib.art)
                }
            CarBrowse.tabOf(parentId) != null -> {
                val tab = CarBrowse.tabOf(parentId)!!
                if (snapshot != null && snapshot.connected) {
                    CarBrowse.tabChildren(tab, snapshot.groups, now, lib.art, snapshot.redact)
                } else {
                    emptyList()
                }
            }
            else -> emptyList()
        }
        // Only the car's own reads take part in the change announcements.
        if (isCar) seen[parentId] = CarBrowse.signature(items, snapshot?.live == true)
        return items
    }

    /**
     * One page of a browse result. media3 1.11.1 throws `IllegalStateException("Invalid size=…,
     * pageSize=…")` on the library handler when a result is larger than the requested page
     * (MediaLibrarySessionImpl.verifyResultItems), so the request is honoured: page 0 is the head,
     * a page past the end is empty, and Android Auto's unpaged request (`pageSize = MAX_VALUE`)
     * gets the whole list.
     */
    private fun pageOf(items: List<MediaItem>, page: Int, pageSize: Int): List<MediaItem> {
        val size = pageSize.coerceAtLeast(1)
        if (page <= 0) return items.take(size)
        val from = page.toLong() * size.toLong()
        if (from >= items.size) return emptyList()
        return items.drop(from.toInt()).take(size)
    }

    /** The root's children as tabs, and lists rather than grids (content-styles). */
    private fun rootParams(): LibraryParams {
        val extras = Bundle()
        extras.putInt(
            MediaConstants.EXTRAS_KEY_CONTENT_STYLE_BROWSABLE,
            MediaConstants.EXTRAS_VALUE_CONTENT_STYLE_LIST_ITEM,
        )
        extras.putInt(
            MediaConstants.EXTRAS_KEY_CONTENT_STYLE_PLAYABLE,
            MediaConstants.EXTRAS_VALUE_CONTENT_STYLE_LIST_ITEM,
        )
        return LibraryParams.Builder().setExtras(extras).build()
    }

    private inner class Library : MediaLibrarySession.Callback {
        /** An Android Auto controller connected: the car is reading. */
        override fun onPostConnect(session: MediaSession, controller: MediaSession.ControllerInfo) {
            if (car(session, controller)) carConnected()
        }

        /** An Android Auto controller went: when it was the last, the reading stops and so does the service. */
        override fun onDisconnected(session: MediaSession, controller: MediaSession.ControllerInfo) {
            if (car(session, controller)) carDisconnected()
        }

        override fun onGetLibraryRoot(
            session: MediaLibrarySession,
            browser: MediaSession.ControllerInfo,
            params: LibraryParams?,
        ): ListenableFuture<LibraryResult<MediaItem>> = answerIO {
            val lib = library
            if (lib == null) {
                LibraryResult.ofError<MediaItem>(SessionError.ERROR_NOT_SUPPORTED)
            } else {
                LibraryResult.ofItem(CarBrowse.root(lib.art), rootParams())
            }
        }

        override fun onGetItem(
            session: MediaLibrarySession,
            browser: MediaSession.ControllerInfo,
            mediaId: String,
        ): ListenableFuture<LibraryResult<MediaItem>> = answerIO {
            val item = itemFor(mediaId, car(session, browser))
            if (item == null) {
                LibraryResult.ofError<MediaItem>(SessionError.ERROR_BAD_VALUE)
            } else {
                LibraryResult.ofItem(item, null)
            }
        }

        override fun onGetChildren(
            session: MediaLibrarySession,
            browser: MediaSession.ControllerInfo,
            parentId: String,
            page: Int,
            pageSize: Int,
            params: LibraryParams?,
        ): ListenableFuture<LibraryResult<ImmutableList<MediaItem>>> = answerIO {
            LibraryResult.ofItemList(
                pageOf(childrenOf(parentId, car(session, browser)), page, pageSize),
                params,
            )
        }

        /**
         * The car played one of Folio's items: the queue becomes the tab that session is in **now**,
         * starting at the session itself (behaviour 5), so next/previous walk its neighbours. If
         * the session has left the board since the car drew it, nothing plays and the controller
         * gets the documented failure, rather than reading a different session under that tap.
         */
        override fun onSetMediaItems(
            mediaSession: MediaSession,
            controller: MediaSession.ControllerInfo,
            mediaItems: MutableList<MediaItem>,
            startIndex: Int,
            startPositionMs: Long,
        ): ListenableFuture<MediaSession.MediaItemsWithStartPosition> {
            val result = SettableFuture.create<MediaSession.MediaItemsWithStartPosition>()
            io.launch {
                val lib = library
                val wanted = mediaItems.getOrNull(startIndex.coerceAtLeast(0)) ?: mediaItems.firstOrNull()
                val snapshot = snapshotFor(car(mediaSession, controller))
                val found = if (snapshot == null || wanted == null) null else findSession(snapshot, wanted.mediaId)
                val rootId = wanted?.let { CarBrowse.rootIdOf(it.mediaId) }
                if (lib == null || snapshot == null || wanted == null || found == null || rootId == null) {
                    result.setException(UnsupportedOperationException("That session is no longer in the board"))
                    return@launch
                }
                val (tab, _) = found
                val queue = CarBrowse.queue(tab, snapshot.groups, System.currentTimeMillis(), lib.art, snapshot.redact)
                // Matched by the session's root id: the id the car holds may name the tab it was
                // in when the list was drawn, and the session has moved since (brief aa-1g note 9).
                val at = queue.indexOfFirst { CarBrowse.rootIdOf(it.mediaId) == rootId }
                if (at < 0) {
                    result.setException(UnsupportedOperationException("That session is no longer in the board"))
                } else {
                    result.set(MediaSession.MediaItemsWithStartPosition(queue, at, 0L))
                }
            }
            return result
        }

        /**
         * Every requested id is resolved against the library as it is now to the full item the car
         * lists (uri-less, with its metadata); unknown ids are dropped, and a request with nothing
         * known fails the way media3 documents for unresolvable items.
         */
        override fun onAddMediaItems(
            mediaSession: MediaSession,
            controller: MediaSession.ControllerInfo,
            mediaItems: MutableList<MediaItem>,
        ): ListenableFuture<MutableList<MediaItem>> {
            val result = SettableFuture.create<MutableList<MediaItem>>()
            io.launch {
                val lib = library
                val snapshot = snapshotFor(car(mediaSession, controller))
                val resolved = if (lib == null || snapshot == null) {
                    emptyList()
                } else {
                    mediaItems.mapNotNull { playable(snapshot, it.mediaId, lib.art) }
                }
                if (resolved.isEmpty()) {
                    result.setException(UnsupportedOperationException("No known media item in that request"))
                } else {
                    result.set(resolved.toMutableList())
                }
            }
            return result
        }
    }

    /** The tab and session a playable media id names in [snapshot], or null when it is gone. */
    private fun findSession(snapshot: CarLibrary.Snapshot, mediaId: String): Pair<CarTab, BoardSession>? {
        val rootId = CarBrowse.rootIdOf(mediaId) ?: return null
        for (tab in CarTab.entries) {
            val session = CarBrowse.sessions(tab, snapshot.groups).firstOrNull { it.rootId == rootId }
            if (session != null) return tab to session
        }
        return null
    }

    /**
     * One browsable item by id (root, a tab, or the "not connected" line) from the board the car
     * already has. It is what a browse asks for; a play never goes through it, so a folder or a
     * placeholder can't be queued (brief aa-1g note 8).
     */
    private suspend fun itemFor(mediaId: String, isCar: Boolean): MediaItem? {
        val lib = library ?: return null
        if (mediaId == CarBrowse.ROOT) return CarBrowse.root(lib.art)
        val snapshot = snapshotFor(isCar)
        CarBrowse.tabOf(mediaId)?.let { tab ->
            val groups = snapshot?.groups ?: SessionGroups()
            return CarBrowse.tabItem(tab, CarBrowse.sessions(tab, groups).size, snapshot?.live == true, lib.art)
        }
        if (snapshot != null && snapshot.connected) {
            findSession(snapshot, mediaId)?.let { (tab, session) ->
                return CarBrowse.sessionItem(tab, session, System.currentTimeMillis(), lib.art, snapshot.redact)
            }
            return null
        }
        // The "not connected" line, whose own metadata is all it needs.
        return CarBrowse.rootChildren(SessionGroups(), live = false, connected = false, lib.art).firstOrNull()
    }

    /** The playable session item an id names in [snapshot], or null: folders and notes never queue. */
    private fun playable(snapshot: CarLibrary.Snapshot, mediaId: String, art: CarArtwork): MediaItem? {
        val (tab, session) = findSession(snapshot, mediaId) ?: return null
        return CarBrowse.sessionItem(tab, session, System.currentTimeMillis(), art, snapshot.redact)
    }

    /**
     * Runs [block] off the app thread and completes its future there: a legacy browser blocks its
     * main thread until a library result is delivered, so completing on ours would deadlock.
     */
    private fun <T> answerIO(block: suspend () -> T): ListenableFuture<T> {
        val result = SettableFuture.create<T>()
        io.launch {
            val value = try {
                block()
            } catch (e: Exception) {
                null
            }
            if (value != null) result.set(value) else result.setException(IllegalStateException("library"))
        }
        return result
    }

    /**
     * media3's own notification, made private: the title a session is called is not for a locked
     * screen, so the public version is one neutral line. Everything else is the library's default.
     */
    @androidx.annotation.OptIn(markerClass = [UnstableApi::class])
    private class LibraryNotification(private val context: Context) : MediaNotification.Provider {
        private val delegate = DefaultMediaNotificationProvider.Builder(context).build()

        override fun createNotification(
            mediaSession: MediaSession,
            mediaButtonPreferences: ImmutableList<CommandButton>,
            actionFactory: MediaNotification.ActionFactory,
            onNotificationChangedCallback: MediaNotification.Provider.Callback,
        ): MediaNotification {
            // The default provider can post again through its callback (an artwork bitmap, a state
            // change), so every notification leaving this wrapper is made private, not just the
            // first (brief aa-1g note 13).
            val wrapped = MediaNotification.Provider.Callback { notification ->
                onNotificationChangedCallback.onNotificationChanged(private(notification))
            }
            return private(
                delegate.createNotification(
                    mediaSession,
                    mediaButtonPreferences,
                    actionFactory,
                    wrapped,
                ),
            )
        }

        /** The session's title stays off the lock screen: the public version is one neutral line. */
        private fun private(created: MediaNotification): MediaNotification {
            created.notification.visibility = Notification.VISIBILITY_PRIVATE
            created.notification.publicVersion = NotificationCompat.Builder(
                context,
                delegate.notificationChannelInfo.id,
            )
                .setSmallIcon(R.drawable.ic_car_attribution)
                .setContentTitle(PUBLIC_TITLE)
                .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
                .setSilent(true)
                .build()
            return created
        }

        override fun handleCustomCommand(session: MediaSession, action: String, extras: Bundle): Boolean =
            delegate.handleCustomCommand(session, action, extras)

        override fun getNotificationChannelInfo(): MediaNotification.Provider.NotificationChannelInfo =
            delegate.notificationChannelInfo
    }

    private companion object {
        /** The board is re-read this often while the car is connected (behaviour 4). */
        const val POLL_MS = 10_000L

        /** The public version of the media notification: never a session's title. */
        const val PUBLIC_TITLE = "Folio · reading a session"
    }
}

/**
 * Settings › Car's "Android Auto app" switch (brief aa-1, behaviour 1): the media service is
 * declared `android:enabled="false"`, and this is the only thing that turns it on or off. Switching
 * it off first asks a running service to stop (it releases its session, its speech and its reads),
 * then disables the component; the write is `DONT_KILL_APP`, so switching never restarts Folio.
 */
object CarMediaSwitch {
    /** The one component the switch owns. */
    val COMPONENT: ComponentName = ComponentName(
        com.folio.launcher.BuildConfig.APPLICATION_ID,
        CarMediaService::class.java.name,
    )

    /** Sent to this service before the component is disabled, so a live one stops at once. */
    const val ACTION_STOP = "com.folio.launcher.car.action.STOP"

    /** Whether Android Auto can currently see and bind the media service. */
    fun isEnabled(context: Context): Boolean =
        context.packageManager.getComponentEnabledSetting(COMPONENT) ==
            PackageManager.COMPONENT_ENABLED_STATE_ENABLED

    /** The service instance in this process, set in its onCreate and cleared in its onDestroy. */
    @Volatile
    private var live: CarMediaService? = null

    internal fun running(service: CarMediaService) {
        live = service
    }

    internal fun stopped(service: CarMediaService) {
        if (live === service) live = null
    }

    /**
     * Asks a running service to release its session, stop its speech and reads, and stop itself
     * (brief aa-1g note 6). The service runs in Folio's own process, so the live instance is called
     * directly; the intent is only the fallback for when no instance is reachable.
     */
    fun requestStop(context: Context) {
        live?.let { service ->
            service.stopEverything()
            return
        }
        if (!isEnabled(context)) return
        runCatching {
            context.startService(Intent(context, CarMediaService::class.java).setAction(ACTION_STOP))
        }
    }

    /** Turns the media app on or off; DONT_KILL_APP keeps Folio running through the change. */
    fun setEnabled(context: Context, enabled: Boolean) {
        context.packageManager.setComponentEnabledSetting(
            COMPONENT,
            if (enabled) {
                PackageManager.COMPONENT_ENABLED_STATE_ENABLED
            } else {
                PackageManager.COMPONENT_ENABLED_STATE_DISABLED
            },
            PackageManager.DONT_KILL_APP,
        )
    }
}
