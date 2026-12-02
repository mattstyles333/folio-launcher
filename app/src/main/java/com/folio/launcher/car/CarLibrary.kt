package com.folio.launcher.car

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.os.SystemClock
import com.folio.launcher.R
import com.folio.launcher.data.BoardSession
import com.folio.launcher.data.OpenCodeClient
import com.folio.launcher.data.OpenCodeLink
import com.folio.launcher.data.Prefs
import com.folio.launcher.data.PrefsStore
import com.folio.launcher.data.SessionFetch
import com.folio.launcher.data.SessionGroups
import com.folio.launcher.data.SessionRules
import com.folio.launcher.data.SessionSpeech
import java.net.URI
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

/**
 * What Android Auto reads of Folio (brief aa-1, behaviour 4): one read of the session board with
 * the same client the home uses, a cached [SessionGroups], and the session's own three-GET peek for
 * whatever is played. It is the car's reader only — the home's poll runs only while the launcher is
 * on screen, this one only while a car is connected, and both are read-only GETs against the
 * owner's own server, so running both at once costs one extra set of reads and nothing else.
 *
 * Nothing here reads unless a controller asked or the 10 s refresh is running: the service owns
 * that timer and stops it when the last controller goes. Every value it needs comes from the saved
 * address and password in `Prefs`; nothing of a session is ever logged.
 */
class CarLibrary(private val context: Context) {
    private val prefsStore = PrefsStore(context)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lock = Mutex()

    /** One client per address and password, so its parent cache outlives one read (as home's does). */
    private var client: OpenCodeClient? = null

    /** The read in flight, if any: a second caller waits on it instead of starting another tick. */
    private var inFlight: Deferred<SessionFetch>? = null

    /** The last board the car was shown, live or not. */
    @Volatile
    private var last: Snapshot? = null

    /**
     * The monochrome vectors the car draws beside a session and its three lists (no text in art, no
     * bitmap, one static glyph each).
     */
    val art: CarArtwork by lazy {
        CarArtwork(
            session = drawableUri(R.drawable.ic_car_session),
            waiting = drawableUri(R.drawable.ic_car_tab_waiting),
            running = drawableUri(R.drawable.ic_car_tab_running),
            finished = drawableUri(R.drawable.ic_car_tab_finished),
        )
    }

    /** `android.resource://com.folio.launcher/drawable/<name>`, as media-artwork asks for. */
    private fun drawableUri(id: Int): Uri = Uri.Builder()
        .scheme(ContentResolver.SCHEME_ANDROID_RESOURCE)
        .authority(context.resources.getResourcePackageName(id))
        .appendPath(context.resources.getResourceTypeName(id))
        .appendPath(context.resources.getResourceEntryName(id))
        .build()

    /**
     * One read's worth of the board, with the tabs' order already settled by [SessionRules.groups].
     * [live] is false when the read timed out or failed and this is the list from before; the tab
     * titles say so. [connected] is false when there is no address or password, or the server
     * refused the password: then the root is the one line telling the owner to open Folio.
     */
    data class Snapshot(
        val groups: SessionGroups = SessionGroups(),
        val live: Boolean = false,
        val connected: Boolean = false,
        val atElapsedMs: Long = 0L,
    ) {
        /** Every session the tabs hold, in tab order. */
        fun all(): List<BoardSession> =
            groups.waiting + groups.running + groups.finished
    }

    /** The board for the car: the last read while it is fresh, else one new read (at most 5 s). */
    suspend fun board(force: Boolean = false): Snapshot {
        val current = last
        val now = SystemClock.elapsedRealtime()
        if (!force && current != null && now - current.atElapsedMs < CarBrowse.FRESH_MS) return current
        return lock.withLock {
            val again = last
            if (!force && again != null && SystemClock.elapsedRealtime() - again.atElapsedMs < CarBrowse.FRESH_MS) {
                return again
            }
            read()
        }
    }

    /** One read, off the calling thread; a stale list is handed back marked not live. */
    private suspend fun read(): Snapshot {
        val at = SystemClock.elapsedRealtime()
        val prefs = try {
            prefsStore.data.first()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // A prefs read that failed is no configuration, not a crash in the car.
            return Snapshot(live = false, connected = false, atElapsedMs = at).also { last = it }
        }
        if (prefs.openCodeUrl.isEmpty() || prefs.openCodePassword.isEmpty()) {
            return Snapshot(live = false, connected = false, atElapsedMs = at).also { last = it }
        }
        val fetched = fetch(prefs)
        val board = fetched?.board
        if (fetched?.link == OpenCodeLink.Ok && board != null) {
            val groups = SessionRules.groups(
                sessions = board.all,
                nowMs = System.currentTimeMillis(),
                seen = prefs.openCodeSeen,
                baselineMs = prefs.openCodeSeenBaseline,
                more = board.more,
            )
            return Snapshot(groups = groups, live = true, connected = true, atElapsedMs = at).also { last = it }
        }
        if (fetched?.link == OpenCodeLink.Unauthorized) {
            // The password was refused: the car says to open Folio, as the home's rows do.
            return Snapshot(live = false, connected = false, atElapsedMs = at).also { last = it }
        }
        // Unreachable or still on its way: keep the last list, and say on the tabs it isn't live.
        val stale = (last ?: Snapshot(connected = true)).copy(live = false, atElapsedMs = at)
        last = stale
        return stale
    }

    /**
     * One tick of the client, capped at [READ_TIMEOUT_MS] for the caller but never cancelled: a
     * cancelled tick would leave the client's own caches half-written, so a slow one finishes in
     * the background and the caller gets the stale list.
     */
    private suspend fun fetch(prefs: Prefs): SessionFetch? {
        val job = startFetch(prefs)
        return withTimeoutOrNull(READ_TIMEOUT_MS) { job.await() }
    }

    private fun startFetch(prefs: Prefs): Deferred<SessionFetch> {
        inFlight?.takeIf { !it.isCompleted }?.let { return it }
        val reader = clientFor(prefs)
        val times = prefs.openCodeAskTimes
        return scope.async { reader.fetch(times) }.also { inFlight = it }
    }

    private fun clientFor(prefs: Prefs): OpenCodeClient {
        val existing = client
        if (existing != null && existing.serves(prefs.openCodeUrl, prefs.openCodePassword)) return existing
        val fresh = OpenCodeClient(prefs.openCodeUrl, prefs.openCodePassword)
        fresh.startSchedule()
        client = fresh
        return fresh
    }

    /**
     * The words for one playable media id (behaviour 5): the session's title, what it is asking, and
     * what it last said, from the existing three-GET peek, cleaned by [SessionSpeech]. Never a
     * password or the server's address, which are scrubbed from what it says.
     */
    suspend fun textFor(mediaId: String): String {
        val rootId = CarBrowse.rootIdOf(mediaId) ?: return SessionSpeech.OFFLINE
        val snapshot = board()
        val session = snapshot.all().firstOrNull { it.rootId == rootId }
            ?: return SessionSpeech.OFFLINE
        val prefs = try {
            prefsStore.data.first()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return SessionSpeech.spokenTitle(session)
        }
        val redact = secrets(prefs)
        if (!snapshot.connected) return SessionSpeech.spokenTitle(session, redact)
        val peek = try {
            withTimeoutOrNull(READ_TIMEOUT_MS) {
                clientFor(prefs).peek(session.openId, session.rootId)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            null
        }
        val data = peek?.takeIf { it.link == OpenCodeLink.Ok }?.data
        if (data == null) {
            return SessionSpeech.spoken(session, emptyList(), "", saidFailed = true, redact = redact)
        }
        return SessionSpeech.spoken(
            session = session,
            asks = data.asks,
            saidMarkdown = data.saidMarkdown,
            saidFailed = data.saidFailed,
            redact = redact,
        )
    }

    /** The strings a session must never be heard saying: the address, its host and the password. */
    private fun secrets(prefs: Prefs): List<String> {
        val host = try {
            URI(prefs.openCodeUrl).host
        } catch (e: Exception) {
            null
        }
        return listOfNotNull(prefs.openCodeUrl, host, prefs.openCodePassword)
            .map { it.trim() }
            .filter { it.isNotEmpty() }
    }

    fun close() {
        inFlight?.cancel()
        inFlight = null
        client = null
        scope.cancel()
    }

    private companion object {
        /** The car waits this long for one read before being shown the last list (behaviour 4). */
        const val READ_TIMEOUT_MS = 5_000L
    }
}
