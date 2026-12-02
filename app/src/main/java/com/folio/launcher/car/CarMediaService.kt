package com.folio.launcher.car

import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.os.Bundle
import androidx.media3.common.MediaItem
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.LibraryResult
import androidx.media3.session.MediaConstants
import androidx.media3.session.MediaLibraryService
import androidx.media3.session.MediaLibraryService.LibraryParams
import androidx.media3.session.MediaLibraryService.MediaLibrarySession
import androidx.media3.session.MediaSession
import androidx.media3.session.SessionError
import com.google.common.collect.ImmutableList
import com.google.common.util.concurrent.ListenableFuture
import com.google.common.util.concurrent.SettableFuture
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
 * The docs this meets, line by line, are quoted in AndroidManifest.xml and automotive_app_desc.xml.
 */
@androidx.annotation.OptIn(markerClass = [UnstableApi::class])
class CarMediaService : MediaLibraryService() {
    /** Reads and answers the car's callbacks off the app thread; never completed on it (legacy browsers). */
    private val io = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** Session calls (notifications) run here, on the player's own thread. */
    private val main = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private lateinit var library: CarLibrary
    private var player: TtsPlayer? = null
    private var session: MediaLibrarySession? = null

    /** The 10 s refresh (behaviour 4): only while at least one controller is connected. */
    private var poll: Job? = null
    private val controllers = java.util.concurrent.atomic.AtomicInteger(0)

    /** The last list each parent was served or announced, so only a changed tab is notified. */
    private val seen = HashMap<String, String>()

    override fun onCreate() {
        super.onCreate()
        val reader = CarLibrary(this)
        library = reader
        val speech = TtsPlayer(this, io, TtsPlayer.Voice { mediaId -> reader.textFor(mediaId) })
        player = speech
        session = MediaLibrarySession.Builder(this, speech, Library()).build()
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaLibrarySession? = session

    override fun onDestroy() {
        poll?.cancel()
        poll = null
        session?.release()
        session = null
        player?.release()
        player = null
        if (::library.isInitialized) library.close()
        io.cancel()
        main.cancel()
        super.onDestroy()
    }

    /**
     * A controller connected (Android Auto, the media notification, a headset): the board is read
     * again every [POLL_MS] from now on, and a tab whose list changed is announced. Nothing is read
     * while none is connected.
     */
    private fun controllerConnected() {
        controllers.incrementAndGet()
        if (poll == null) {
            poll = main.launch {
                while (isActive) {
                    delay(POLL_MS)
                    refresh()
                }
            }
        }
    }

    private fun controllerDisconnected() {
        if (controllers.updateAndGet { current -> (current - 1).coerceAtLeast(0) } == 0) {
            poll?.cancel()
            poll = null
            seen.clear()
        }
    }

    /** One 10 s read: the tabs and their sessions, notifying only the parents whose line changed. */
    private suspend fun refresh() {
        val snapshot = library.board(force = true)
        val now = System.currentTimeMillis()
        announce(
            CarBrowse.ROOT,
            CarBrowse.rootChildren(snapshot.groups, snapshot.live, snapshot.connected, library.art),
            snapshot.live,
        )
        for (tab in CarTab.entries) {
            val items = if (snapshot.connected) {
                CarBrowse.tabChildren(tab, snapshot.groups, now, library.art)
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

    /** One parent's children, read once (the car's three tab reads share one board). */
    private suspend fun childrenOf(parentId: String): List<MediaItem> {
        val snapshot = library.board()
        val now = System.currentTimeMillis()
        val items = when {
            parentId == CarBrowse.ROOT ->
                CarBrowse.rootChildren(snapshot.groups, snapshot.live, snapshot.connected, library.art)
            CarBrowse.tabOf(parentId) != null -> {
                val tab = CarBrowse.tabOf(parentId)!!
                if (snapshot.connected) {
                    CarBrowse.tabChildren(tab, snapshot.groups, now, library.art)
                } else {
                    emptyList()
                }
            }
            else -> emptyList()
        }
        seen[parentId] = CarBrowse.signature(items, snapshot.live)
        return items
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
        /** A controller is connected (Android Auto, the media notification): the car is reading. */
        override fun onPostConnect(session: MediaSession, controller: MediaSession.ControllerInfo) {
            controllerConnected()
        }

        /** The last controller went: no more reads at all (behaviour 4). */
        override fun onDisconnected(session: MediaSession, controller: MediaSession.ControllerInfo) {
            controllerDisconnected()
        }

        override fun onGetLibraryRoot(
            session: MediaLibrarySession,
            browser: MediaSession.ControllerInfo,
            params: LibraryParams?,
        ): ListenableFuture<LibraryResult<MediaItem>> = answerIO {
            LibraryResult.ofItem(CarBrowse.root(library.art), rootParams())
        }

        override fun onGetItem(
            session: MediaLibrarySession,
            browser: MediaSession.ControllerInfo,
            mediaId: String,
        ): ListenableFuture<LibraryResult<MediaItem>> = answerIO {
            val item = itemFor(mediaId)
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
            // Android Auto doesn't paginate: the whole list, every time.
            LibraryResult.ofItemList(childrenOf(parentId), params)
        }

        /**
         * The car played one of Folio's items: the queue becomes that tab's list, starting at the
         * session it pressed (behaviour 5), so next/previous walk the neighbouring sessions.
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
                val wanted = mediaItems.getOrNull(startIndex.coerceAtLeast(0)) ?: mediaItems.firstOrNull()
                val tab = wanted?.let { CarBrowse.tabOfSession(it.mediaId) }
                val queue = if (tab == null) {
                    emptyList()
                } else {
                    val snapshot = library.board()
                    val now = System.currentTimeMillis()
                    CarBrowse.tabChildren(tab, snapshot.groups, now, library.art)
                }
                val at = queue.indexOfFirst { it.mediaId == wanted?.mediaId }
                result.set(
                    if (queue.isEmpty()) {
                        MediaSession.MediaItemsWithStartPosition(mediaItems, startIndex, startPositionMs)
                    } else {
                        MediaSession.MediaItemsWithStartPosition(queue, at.coerceAtLeast(0), 0L)
                    },
                )
            }
            return result
        }

        override fun onAddMediaItems(
            mediaSession: MediaSession,
            controller: MediaSession.ControllerInfo,
            mediaItems: MutableList<MediaItem>,
        ): ListenableFuture<MutableList<MediaItem>> {
            val result = SettableFuture.create<MutableList<MediaItem>>()
            io.launch {
                val resolved = mediaItems.map { it }
                result.set(resolved.toMutableList())
            }
            return result
        }
    }

    /** One item by id, from the board the car already has (root, a tab, a session, or the notes). */
    private suspend fun itemFor(mediaId: String): MediaItem? {
        if (mediaId == CarBrowse.ROOT) return CarBrowse.root(library.art)
        CarBrowse.tabOf(mediaId)?.let { tab ->
            val snapshot = library.board()
            return CarBrowse.tabItem(tab, CarBrowse.sessions(tab, snapshot.groups).size, snapshot.live, library.art)
        }
        val rootId = CarBrowse.rootIdOf(mediaId)
        if (rootId != null) {
            val snapshot = library.board()
            val now = System.currentTimeMillis()
            for (tab in CarTab.entries) {
                val session = CarBrowse.sessions(tab, snapshot.groups).firstOrNull { it.rootId == rootId }
                if (session != null) return CarBrowse.sessionItem(tab, session, now, library.art)
            }
            return null
        }
        // The offline and "Nothing here" items, whose own metadata is all they need.
        val snapshot = library.board()
        if (!snapshot.connected) {
            return CarBrowse.rootChildren(snapshot.groups, snapshot.live, connected = false, library.art).firstOrNull()
        }
        return null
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

    private companion object {
        /** The board is re-read this often while the car is connected (behaviour 4). */
        const val POLL_MS = 10_000L
    }
}

/**
 * Settings › Car's "Android Auto app" switch (brief aa-1, behaviour 1): the media service is
 * declared `android:enabled="false"`, and this is the only thing that turns it on or off. The
 * setting is written with `DONT_KILL_APP` so switching it never restarts Folio.
 */
object CarMediaSwitch {
    /** The one component the switch owns. */
    val COMPONENT: ComponentName = ComponentName(
        com.folio.launcher.BuildConfig.APPLICATION_ID,
        CarMediaService::class.java.name,
    )

    /** Whether Android Auto can currently see and bind the media service. */
    fun isEnabled(context: Context): Boolean =
        context.packageManager.getComponentEnabledSetting(COMPONENT) ==
            PackageManager.COMPONENT_ENABLED_STATE_ENABLED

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
