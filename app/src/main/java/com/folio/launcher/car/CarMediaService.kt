package com.folio.launcher.car

import android.app.Notification
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.SystemClock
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
import com.folio.launcher.data.CarCall
import com.folio.launcher.data.PrefsStore
import com.folio.launcher.data.SessionGroups
import com.google.common.collect.ImmutableList
import com.google.common.util.concurrent.ListenableFuture
import com.google.common.util.concurrent.SettableFuture
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Opagent's Android Auto media app (brief aa-1): a [MediaLibraryService] whose library is the session
 * board — three tabs the car's knob walks (Needs you, Running, Finished) and one playable item per
 * session — and whose [TtsPlayer] reads a session aloud when it is played.
 *
 * The lifecycle is one simple shape (brief aa-1h):
 * - The session and the player are built once in [onCreate] and released only in [onDestroy]. No
 *   other path releases, nulls or re-creates them, so a bind after the car left always finds the
 *   same session and media3 never sees a reused session id.
 * - Nothing counts controllers. A read happens only inside a request that came from the car
 *   ([car] on the ControllerInfo the callback was given), and each such request opens a
 *   [WINDOW_MS] window: while it is open one loop re-reads every [POLL_MS] and announces changed
 *   tabs; when it lapses the loop ends by itself and nothing reads until the car asks again. A
 *   snapshot younger than [CarLibrary.REUSE_MS] is reused, not re-read.
 * - Android Auto browses through the legacy MediaBrowser path, which registers its controller but
 *   never calls `onPostConnect` (MediaSessionServiceLegacyStub.java:112-121), so nothing here
 *   depends on that callback.
 * - The switch's Off sets [closed] first, so every callback answers without a read and every job
 *   stops at its own check; the session itself is not released there — it goes with the service.
 *
 * It is off until Settings › Car › "Android Auto app" is switched on ([CarMediaSwitch]), which only
 * flips this component's enabled state: while it is off Android Auto can't see or bind it.
 *
 * In Opagent's bare safe mode ([FolioApp.safeMode]) the service is inert: [onGetSession] returns null
 * and nothing — library, engine or session — is built. The bare home must never touch prefs or
 * normal code, so the media app stays out of it until a normal start.
 *
 * The docs this meets, line by line, are quoted in AndroidManifest.xml and automotive_app_desc.xml.
 */
@androidx.annotation.OptIn(markerClass = [UnstableApi::class])
class CarMediaService : MediaLibraryService() {
    /** Reads and answers the car's callbacks off the app thread; never completed on it (legacy browsers). */
    private val io = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** Session calls (notifications) run here, on the player's own thread. */
    private val main = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    /** Settings › Car's stored call setup, read when the Call tab or its row is asked for. */
    private val store by lazy { PrefsStore(applicationContext) }

    private var library: CarLibrary? = null
    private var player: TtsPlayer? = null
    private var session: MediaLibrarySession? = null

    /** The one 10 s loop, alive only while the car's activity window is open. */
    private var loop: Job? = null

    /** Until when the car counts as active (elapsedRealtime); each car request moves it on. */
    @Volatile
    private var activityUntil = 0L

    /**
     * Set by the switch's Off before anything else happens: every callback then answers from what
     * it already has, every job stops at its own check, and nothing starts.
     */
    @Volatile
    private var closed = false

    /** The last list each parent was served or announced, so only a changed tab is notified. */
    private val seen = HashMap<String, String>()

    /**
     * When each parent was last announced (elapsedRealtime). The legacy browser reloads a tab when
     * Opagent notifies it, and that reload must not count as the car asking again (brief aa-1i 1).
     */
    private val announcedAt = HashMap<String, Long>()

    /** True while this process shows the bare home: no library, no engine, no session. */
    private val bareMode: Boolean get() = (application as? FolioApp)?.safeMode == true

    override fun onCreate() {
        super.onCreate()
        if (bareMode) return
        // The notification carries a session's title, so keep it off the lock screen: the public
        // version is one neutral line. It goes when nothing is speaking, because the player reports
        // STATE_IDLE then and the service never shows a notification for an idle one.
        setMediaNotificationProvider(LibraryNotification(this))
        setShowNotificationForIdlePlayer(SHOW_NOTIFICATION_FOR_IDLE_PLAYER_NEVER)
        // If the system refuses to promote the service to the foreground (the car asked to play
        // while Opagent is in the background and Android says no), the play ends cleanly instead of
        // crashing: media3 reports it here.
        setListener(
            object : Listener {
                override fun onForegroundServiceStartNotAllowedException() {
                    player?.pause()
                    pauseAllPlayersAndStopSelf()
                }
            },
        )
        val reader = CarLibrary(this) { mayRead() }
        library = reader
        val speech = TtsPlayer(
            this,
            io,
            TtsPlayer.Voice { mediaId ->
                // Only the car's own play may read (brief aa-1h F): with no open window nothing may
                // leave the phone, not even a peek. The Call row is an action, not a session: it is
                // never spoken (brief aa-2f note 6), so no words are ever fetched for it.
                if (mayRead() && !CarBrowse.isCall(mediaId)) reader.textFor(mediaId) else null
            },
            // The Call row's play: press OpenCode's own button (brief aa-2f notes 5, 6).
            TtsPlayer.Call { pressCall() },
        )
        player = speech
        session = MediaLibrarySession.Builder(this, speech, Library()).build()
        // Settings' switch Off calls the live instance directly (brief aa-1g note 6).
        CarMediaSwitch.running(this)
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaLibrarySession? =
        if (bareMode) null else session

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Settings › Car switched the row off, and no live instance was reachable: the same Off.
        if (intent?.action == CarMediaSwitch.ACTION_STOP) {
            switchOff()
            return START_NOT_STICKY
        }
        return super.onStartCommand(intent, flags, startId)
    }

    /**
     * Switching the row back On while this instance is still alive (a controller held it bound):
     * the closed flag goes, so plays read again (brief aa-1i 3). Nothing else changes.
     */
    internal fun reopen() {
        closed = false
    }

    /**
     * The task was swiped away: the reading stops with it, and media3's own default then stops the
     * service when nothing is ongoing.
     */
    override fun onTaskRemoved(rootIntent: Intent?) {
        player?.pause()
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        CarMediaSwitch.stopped(this)
        closed = true
        CallButton.cancelAttempts()
        loop?.cancel()
        loop = null
        activityUntil = 0L
        library?.cancelReads()
        // The one place the session and the player are released (brief aa-1h A).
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

    /** Whether a read is allowed right now: the switch is on and the car's window is open. */
    private fun mayRead(): Boolean = !closed && SystemClock.elapsedRealtime() < activityUntil

    /**
     * The switch went Off: the flag first (so nothing new starts), then the speech, the window and
     * the read in flight, then the service. The session stays for [onDestroy] (brief aa-1h E).
     */
    internal fun switchOff() {
        if (closed) return
        closed = true
        // An attempt already waiting presses nothing, launches nothing and writes nothing (note 4).
        CallButton.cancelAttempts()
        loop?.cancel()
        loop = null
        activityUntil = 0L
        library?.cancelReads()
        player?.pause()
        pauseAllPlayersAndStopSelf()
    }

    /**
     * A car request happened: the window is opened or extended, and the one loop runs while it
     * lasts. When it lapses the loop ends by itself and nothing reads until the car asks again.
     */
    private fun touch() {
        // The window moves on at once, off any thread (the gate may ask right after this call).
        activityUntil = SystemClock.elapsedRealtime() + WINDOW_MS
        if (loop != null) return
        // The loop itself is started, and its field owned, on the app thread only.
        main.launch {
            if (loop != null) return@launch
            loop = main.launch {
                try {
                    while (isActive) {
                        delay(POLL_MS)
                        if (!mayRead()) return@launch
                        refresh()
                    }
                } finally {
                    // A request that arrived just as this loop ended starts the next one.
                    loop = null
                    if (!closed && SystemClock.elapsedRealtime() < activityUntil) touch()
                }
            }
        }
    }

    /**
     * Whether [controller] is the car. media3 1.11.1's own tests (MediaSession.java: "Returns
     * whether the given ControllerInfo belongs to an Android Auto companion app controller" /
     * "belongs to an Automotive OS controller") match the package names
     * `com.google.android.projection.gearhead`, `com.android.car.media` and
     * `com.android.car.carlauncher`; System UI, Bluetooth, an assistant and Opagent itself are none
     * of them, so they never start a read (brief aa-1g note 5).
     */
    private fun car(session: MediaSession, controller: MediaSession.ControllerInfo): Boolean =
        session.isAutoCompanionController(controller) || session.isAutomotiveController(controller)

    /**
     * The board a browse request is answered from: a read only when the car asked and the switch is
     * on, else the last snapshot (null when there is none) — never a read for anything else.
     * Opening the window here is what keeps the 10 s refresh alive while the car is in use.
     */
    private suspend fun snapshotFor(isCar: Boolean, extend: Boolean = true): CarLibrary.Snapshot? {
        val lib = library ?: return null
        if (!isCar || closed) return lib.cached()
        // An echo of our own announcement is answered from the snapshot: it is not the car asking.
        if (!extend) return lib.cached()
        touch()
        if (closed) return lib.cached()
        return lib.board()
    }

    /**
     * The board a play is answered from (brief aa-1i 2): a play of one of Opagent's sessions is the
     * car's request whatever controller carried it (the legacy transport controller's package is
     * not always Android Auto's), so it opens the window and reads when the snapshot is older than
     * that window. Browsing by any other controller stays cache-only.
     */
    private suspend fun playSnapshot(lib: CarLibrary): CarLibrary.Snapshot? {
        if (closed) return lib.cached()
        touch()
        val cached = lib.cached()
        if (cached != null && SystemClock.elapsedRealtime() - cached.atElapsedMs < WINDOW_MS) return cached
        return lib.board()
    }

    /** One 10 s read: the tabs and their sessions, notifying only the parents whose line changed. */
    private suspend fun refresh() {
        if (!mayRead()) return
        val lib = library ?: return
        val snapshot = lib.board()
        val now = System.currentTimeMillis()
        announce(
            CarBrowse.ROOT,
            CarBrowse.rootChildren(snapshot.groups, snapshot.live, snapshot.connected, lib.art),
            snapshot.live,
        )
        for (tab in CarTab.entries) {
            val items = when {
                // The one Call row needs no server, only the stored widget and the last result.
                tab == CarTab.Call -> callChildren(lib)
                snapshot.connected ->
                    CarBrowse.tabChildren(tab, snapshot.groups, now, lib.art, snapshot.redact)
                else -> emptyList()
            }
            // One signature for the Call tab in both paths (note 10): it has no server list, so
            // the board's own liveness never enters its row.
            announce(CarBrowse.tabId(tab), items, if (tab == CarTab.Call) true else snapshot.live)
        }
    }

    private fun announce(parentId: String, items: List<MediaItem>, live: Boolean) {
        val signature = CarBrowse.signature(items, live)
        val was = seen.put(parentId, signature)
        // Only a parent the car already has is announced: nothing was ever served otherwise.
        if (was != null && was != signature) {
            announcedAt[parentId] = SystemClock.elapsedRealtime()
            session?.notifyChildrenChanged(parentId, items.size, null)
        }
    }

    /**
     * The Call tab's one row (brief aa-2): "Call OpenCode", under it the same status Settings shows —
     * so a held button with "Appear on top" missing says so here too (note 9) — else the last press's
     * result. Read from Prefs, with the widget re-checked off the app thread.
     */
    private suspend fun callChildren(lib: CarLibrary): List<MediaItem> =
        listOf(CarBrowse.callItem(callSubtitle(), lib.art))

    /** What the Call row says now: the stored result and the three steps, read off the app thread. */
    private suspend fun callSubtitle(): String {
        val prefs = runCatching { store.data.first() }.getOrNull()
        val widgetId = prefs?.carCallWidget ?: 0
        val call = prefs?.carCall ?: CarCall()
        val setup = withContext(Dispatchers.IO) { CallButton.setup(this@CarMediaService, widgetId) }
        return CallPlan.carSubtitle(setup, call)
    }

    /**
     * The car played the Call row (brief aa-2f notes 5, 6): one press, then the tab's one row says
     * what came of it. Nothing is spoken and the player stays idle — this runs from [TtsPlayer],
     * never from a set, a prepare or a queue.
     */
    private suspend fun pressCall() {
        if (closed) return
        // The attempt's token is read before the Prefs read below (note 4): an Off, a Forget or a
        // bare-mode start landing during that suspension then stops the attempt instead of being
        // missed, because the token it carries is already the old one.
        val mine = CallButton.token()
        val lib = library ?: return
        val widgetId = runCatching { store.data.first().carCallWidget }.getOrDefault(0)
        // Null: Off, Forget or a bare-mode start cancelled it while it waited.
        CallButton.attempt(this, store, widgetId, mine) ?: return
        val tabId = CarBrowse.tabId(CarTab.Call)
        if (seen.containsKey(tabId)) announce(tabId, callChildren(lib), live = true)
    }

    /**
     * One parent's children, read once (the car's three tab reads share one board). A read only
     * when the car asked; any other controller sees the last snapshot, or the "not connected" line
     * when there is none (brief aa-1g note 5).
     */
    private suspend fun childrenOf(parentId: String, isCar: Boolean): List<MediaItem> {
        val lib = library ?: return emptyList()
        // The Call tab costs no read: its one row is the stored widget's state and the last result.
        if (parentId == CarBrowse.tabId(CarTab.Call)) {
            val items = callChildren(lib)
            if (isCar) seen[parentId] = CarBrowse.signature(items, live = true)
            return items
        }
        // A tab reload within 3 s of our own notifyChildrenChanged is the browser echoing it, and
        // must not extend the window (brief aa-1i 1). Root requests always are the car's own.
        val echo = CarBrowse.tabOf(parentId) != null && isCar &&
            announcedAt[parentId]?.let { SystemClock.elapsedRealtime() - it < ECHO_MS } == true
        val snapshot = snapshotFor(isCar, extend = !echo)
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
        override fun onGetLibraryRoot(
            session: MediaLibrarySession,
            browser: MediaSession.ControllerInfo,
            params: LibraryParams?,
        ): ListenableFuture<LibraryResult<MediaItem>> = answerIO {
            val lib = library
            if (lib == null) {
                LibraryResult.ofError<MediaItem>(SessionError.ERROR_NOT_SUPPORTED)
            } else {
                if (!closed && car(session, browser)) touch()
                LibraryResult.ofItem(CarBrowse.root(lib.art), rootParams())
            }
        }

        override fun onGetItem(
            session: MediaLibrarySession,
            browser: MediaSession.ControllerInfo,
            mediaId: String,
        ): ListenableFuture<LibraryResult<MediaItem>> = answerIO {
            val item = itemFor(mediaId, isCar(session, browser))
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
                pageOf(childrenOf(parentId, isCar(session, browser)), page, pageSize),
                params,
            )
        }

        /**
         * The car played one of Opagent's items: the queue becomes the tab that session is in **now**,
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
                if (closed) {
                    result.setException(UnsupportedOperationException("The Android Auto app is off"))
                    return@launch
                }
                val lib = library
                val wanted = mediaItems.getOrNull(startIndex.coerceAtLeast(0)) ?: mediaItems.firstOrNull()
                // The Call row (brief aa-2f notes 5, 6): setting it only arms it — the press happens
                // on the play that names it next, in the player. A queue of one, never mixed with
                // sessions, and armed by any controller, as a session's play is (aa-1i): Android
                // Auto's set can arrive through media3's legacy transport path, whose ControllerInfo
                // package comes from the framework session and need not be Android Auto's, so a
                // car-only test could leave the row dead in the one place it is for. Nothing presses
                // on a set or a prepare, and nothing outside this row's own play (TtsPlayer).
                if (wanted != null && CarBrowse.isCall(wanted.mediaId)) {
                    if (lib == null) {
                        result.setException(UnsupportedOperationException("That is not an Opagent session"))
                        return@launch
                    }
                    val item = CarBrowse.callItem(callSubtitle(), lib.art)
                    result.set(MediaSession.MediaItemsWithStartPosition(mutableListOf(item), 0, 0L))
                    return@launch
                }
                val rootId = wanted?.let { CarBrowse.rootIdOf(it.mediaId) }
                if (lib == null || wanted == null || rootId == null) {
                    result.setException(UnsupportedOperationException("That is not an Opagent session"))
                    return@launch
                }
                // A play of one of Opagent's sessions counts as activity whatever controller sent it.
                val snapshot = playSnapshot(lib)
                val found = if (snapshot == null) null else findSession(snapshot, wanted.mediaId)
                if (snapshot == null || found == null) {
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
         * Every requested id is resolved against the library as it is now to the full playable
         * item the car lists (uri-less, with its metadata); folders, the notes and unknown ids are
         * dropped, and a request with nothing playable fails the way media3 documents for
         * unresolvable items (brief aa-1g note 8).
         */
        override fun onAddMediaItems(
            mediaSession: MediaSession,
            controller: MediaSession.ControllerInfo,
            mediaItems: MutableList<MediaItem>,
        ): ListenableFuture<MutableList<MediaItem>> {
            val result = SettableFuture.create<MutableList<MediaItem>>()
            io.launch {
                if (closed) {
                    result.setException(UnsupportedOperationException("The Android Auto app is off"))
                    return@launch
                }
                val lib = library
                val plays = mediaItems.any { CarBrowse.rootIdOf(it.mediaId) != null }
                val snapshot = when {
                    lib == null -> null
                    // A request that is only the Call row needs no board (brief aa-2).
                    mediaItems.all { CarBrowse.isCall(it.mediaId) } -> null
                    plays -> playSnapshot(lib)
                    else -> snapshotFor(isCar(mediaSession, controller))
                }
                val resolved = if (lib == null) {
                    emptyList()
                } else {
                    mediaItems.mapNotNull { item ->
                        // The Call row is never added to a playlist: it is an action, not media
                        // (brief aa-2f note 5).
                        if (CarBrowse.isCall(item.mediaId)) null
                        else snapshot?.let { playable(it, item.mediaId, lib.art) }
                    }
                }
                if (resolved.isEmpty()) {
                    result.setException(UnsupportedOperationException("No known media item in that request"))
                } else {
                    result.set(resolved.toMutableList())
                }
            }
            return result
        }

        /** The car's own request; never one from Opagent itself, System UI, a headset or an assistant. */
        private fun isCar(session: MediaSession, controller: MediaSession.ControllerInfo): Boolean =
            !closed && car(session, controller)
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
        // The Call row, which needs no board read (brief aa-2).
        if (CarBrowse.isCall(mediaId)) return callChildren(lib).firstOrNull()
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
        /** One re-read while the car's window is open. */
        const val POLL_MS = 10_000L

        /** How long after the car's last request the list keeps refreshing: two minutes. */
        const val WINDOW_MS = 2L * 60L * 1000L

        /** The public version of the media notification: never a session's title. */
        const val PUBLIC_TITLE = "Opagent · reading a session"

        /** A tab reload this soon after our own announcement is its echo (brief aa-1i 1). */
        const val ECHO_MS = 3_000L
    }
}

/**
 * Settings › Car's "Android Auto app" switch (brief aa-1, behaviour 1): the media service is
 * declared `android:enabled="false"`, and this is the only thing that turns it on or off. Switching
 * it off first closes a running service (no new reads, speech stopped, the window shut, the read in
 * flight cancelled, the service stopped), then disables the component; the write is `DONT_KILL_APP`,
 * so switching never restarts Opagent, and the session itself goes with the service's [onDestroy].
 */
object CarMediaSwitch {
    /** The one component the switch owns. */
    val COMPONENT: ComponentName = ComponentName(
        com.folio.launcher.BuildConfig.APPLICATION_ID,
        CarMediaService::class.java.name,
    )

    /** Sent to this service before the component is disabled, so a live one stops at once. */
    const val ACTION_STOP = "com.folio.launcher.car.action.STOP"

    /** The service instance in this process, set in its onCreate and cleared in its onDestroy. */
    @Volatile
    private var live: CarMediaService? = null

    internal fun running(service: CarMediaService) {
        live = service
    }

    internal fun stopped(service: CarMediaService) {
        if (live === service) live = null
    }

    /** Whether Android Auto can currently see and bind the media service. */
    fun isEnabled(context: Context): Boolean =
        context.packageManager.getComponentEnabledSetting(COMPONENT) ==
            PackageManager.COMPONENT_ENABLED_STATE_ENABLED

    /**
     * Asks a running service to close (brief aa-1h E). The service runs in Opagent's own process, so
     * the live instance is called directly; the intent is only the fallback for when no instance is
     * reachable. The component is disabled by the caller right after.
     */
    fun requestStop(context: Context) {
        live?.let { service ->
            service.switchOff()
            return
        }
        if (!isEnabled(context)) return
        runCatching {
            context.startService(Intent(context, CarMediaService::class.java).setAction(ACTION_STOP))
        }
    }

    /** A live instance still bound when the row goes On: let it read again (brief aa-1i 3). */
    fun requestOpen() {
        live?.let { service -> service.reopen() }
    }

    /** Turns the media app on or off; DONT_KILL_APP keeps Opagent running through the change. */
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
