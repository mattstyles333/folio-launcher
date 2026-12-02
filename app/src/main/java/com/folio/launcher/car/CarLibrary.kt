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
import kotlinx.coroutines.CoroutineStart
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
 * What Android Auto reads of Opagent (brief aa-1, behaviour 4): one read of the session board with
 * the same client the home uses, a cached [SessionGroups], and the session's own three-GET peek for
 * whatever is played. It is the car's reader only — the home's poll runs only while the launcher is
 * on screen, this one only while a car is connected, and both are read-only GETs against the
 * owner's own server, so running both at once costs one extra set of reads and nothing else.
 *
 * Every snapshot remembers the address and password it came from ([Snapshot.identity]): a change of
 * either drops it, and the read in flight with it, so a row from one server is never read or
 * played with another's client. Nothing here reads unless a controller asked or the 10 s refresh is
 * running: the service owns that timer and stops it when the last controller goes. Nothing of a
 * session's content is logged.
 */
class CarLibrary(
    private val context: Context,
    /**
     * Whether a network read is allowed right now (brief aa-1h F): the service's switch state and
     * car activity window, asked again immediately before every read and every peek.
     */
    private val mayRead: () -> Boolean = { true },
) {
    private val prefsStore = PrefsStore(context)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lock = Mutex()

    /** One client per address and password, so its parent cache outlives one read (as home's does). */
    private var client: OpenCodeClient? = null

    /** The read in flight, if any: a second caller waits on it instead of starting another tick. */
    private var inFlight: Deferred<SessionFetch?>? = null

    /** Which saved server the read in flight belongs to: a changed pair cancels it. */
    private var inFlightIdentity: String? = null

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
     * refused the password: then the root is the one line telling the owner to open Opagent.
     * [identity] is the saved server this list was read from (see [serverIdentity]).
     */
    data class Snapshot(
        val groups: SessionGroups = SessionGroups(),
        val live: Boolean = false,
        val connected: Boolean = false,
        val atElapsedMs: Long = 0L,
        val identity: String = "",
        /** The saved address, host and password: never on the car's screen or in a spoken word. */
        val redact: List<String> = emptyList(),
    ) {
        /** Every session the tabs hold, in tab order. */
        fun all(): List<BoardSession> =
            groups.waiting + groups.running + groups.finished
    }

    /** The board for the car, from the saved server as it is now. */
    suspend fun board(force: Boolean = false): Snapshot {
        val prefs = prefs()
        if (prefs == null) {
            return Snapshot(live = false, connected = false, atElapsedMs = SystemClock.elapsedRealtime())
        }
        return board(prefs, force)
    }

    /**
     * The board for the car, read from exactly [prefs]: the last read while it is fresh and from the
     * same server, else one new read (at most 5 s). A list from another address or password is
     * never handed back.
     */
    suspend fun board(prefs: Prefs, force: Boolean = false): Snapshot {
        val identity = serverIdentity(prefs)
        val now = SystemClock.elapsedRealtime()
        val current = last?.takeIf { it.identity == identity }
        if (!force && current != null && now - current.atElapsedMs < REUSE_MS) return current
        return lock.withLock {
            val again = last?.takeIf { it.identity == identity }
            if (!force && again != null && SystemClock.elapsedRealtime() - again.atElapsedMs < REUSE_MS) {
                return again
            }
            read(prefs, identity)
        }
    }

    /** The last board, without any read: what a controller that isn't the car is shown. */
    fun cached(): Snapshot? = last

    /**
     * No read may outlive the car's connection (brief aa-1g note 5): the tick in flight is
     * cancelled and its client dropped, so its half-written caches are never reused.
     */
    fun cancelReads() {
        inFlight?.cancel()
        inFlight = null
        inFlightIdentity = null
        client = null
    }

    /** One read, off the calling thread; a stale list is handed back marked not live. */
    private suspend fun read(prefs: Prefs, identity: String): Snapshot {
        val at = SystemClock.elapsedRealtime()
        if (prefs.openCodeUrl.isEmpty() || prefs.openCodePassword.isEmpty()) {
            return Snapshot(live = false, connected = false, atElapsedMs = at, identity = identity).also { last = it }
        }
        val fetched = fetch(prefs, identity)
        val board = fetched?.board
        if (fetched?.link == OpenCodeLink.Ok && board != null) {
            val groups = SessionRules.groups(
                sessions = board.all,
                nowMs = System.currentTimeMillis(),
                seen = prefs.openCodeSeen,
                baselineMs = prefs.openCodeSeenBaseline,
                more = board.more,
            )
            return Snapshot(
                groups = groups,
                live = true,
                connected = true,
                atElapsedMs = at,
                identity = identity,
                redact = secrets(prefs),
            ).also { last = it }
        }
        if (fetched?.link == OpenCodeLink.Unauthorized) {
            // The password was refused: the car says to open Opagent, as the home's rows do.
            return Snapshot(live = false, connected = false, atElapsedMs = at, identity = identity).also { last = it }
        }
        // Unreachable or still on its way: keep this server's last list, and say on the tabs it
        // isn't live. Another server's list is never reused.
        val previous = last?.takeIf { it.identity == identity }
        val stale = (previous ?: Snapshot(connected = true, identity = identity))
            .copy(live = false, atElapsedMs = at)
        last = stale
        return stale
    }

    /**
     * One tick of the client, capped at [READ_TIMEOUT_MS] for the caller but never cancelled: a
     * cancelled tick would leave the client's own caches half-written, so a slow one finishes in
     * the background and the caller gets the stale list.
     */
    private suspend fun fetch(prefs: Prefs, identity: String): SessionFetch? {
        // The gate is asked here too, but the job's own check is the one that decides.
        if (!mayRead()) return null
        val job = startFetch(prefs, identity)
        return withTimeoutOrNull(READ_TIMEOUT_MS) { job.await() }
    }

    /**
     * The read job, registered as in-flight **before** it can run (brief aa-1i 4): it is created
     * lazy, the reference is set, and only then started. Its first statement asks the gate, and it
     * asks again after the network, so an Off landing anywhere in between is honoured and a result
     * that arrives after it is discarded rather than published.
     */
    private fun startFetch(prefs: Prefs, identity: String): Deferred<SessionFetch?> {
        val running = inFlight
        if (running != null && !running.isCompleted && inFlightIdentity == identity) return running
        // The saved server changed: the old read's answer belongs to a server this card no longer is.
        if (running != null && inFlightIdentity != identity) running.cancel()
        val reader = clientFor(prefs)
        val times = prefs.openCodeAskTimes
        val job = scope.async(start = CoroutineStart.LAZY) {
            if (!mayRead()) return@async null
            val result = reader.fetch(times)
            if (mayRead()) result else null
        }
        inFlight = job
        inFlightIdentity = identity
        job.start()
        return job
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
     * what it last said, from the existing three-GET peek, cleaned by [SessionSpeech]. Browse and
     * play read the same saved server: the board comes from the same [Prefs] this read used, and
     * the peek from the client for it. Never a password or the server's address, which are scrubbed
     * from what it says.
     */
    suspend fun textFor(mediaId: String): String? {
        val rootId = CarBrowse.rootIdOf(mediaId) ?: return SessionSpeech.OFFLINE
        val prefs = prefs()
        if (prefs == null) {
            // The saved address and password couldn't be read, so no title can be trusted to be
            // free of them: only the generic line is said (brief aa-1g note 12).
            val known = last?.all()?.any { it.rootId == rootId } == true
            return if (known) SessionSpeech.GENERIC else SessionSpeech.OFFLINE
        }
        val snapshot = (if (mayRead()) board(prefs) else cached()) ?: return SessionSpeech.OFFLINE
        val session = snapshot.all().firstOrNull { it.rootId == rootId }
            ?: return SessionSpeech.OFFLINE
        val redact = secrets(prefs)
        if (!snapshot.connected) return SessionSpeech.spokenTitle(session, redact)
        // No peek may leave the phone once the car's window has closed or the switch is off.
        if (!mayRead()) return null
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

    private suspend fun prefs(): Prefs? = try {
        prefsStore.data.first()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        // A prefs read that failed is no configuration, not a crash in the car.
        null
    }

    fun close() {
        inFlight?.cancel()
        inFlight = null
        inFlightIdentity = null
        client = null
        scope.cancel()
    }

    companion object {
        /** The car waits this long for one read before being shown the last list (behaviour 4). */
        const val READ_TIMEOUT_MS = 5_000L

        /** A snapshot younger than this is reused instead of read again (brief aa-1h C). */
        const val REUSE_MS = 5_000L

        /**
         * Which saved server a snapshot came from: the address as the client normalises it, and the
         * password, so a change of either is a different server.
         */
        fun serverIdentity(prefs: Prefs): String =
            prefs.openCodeUrl.trim().trimEnd('/') + '\u0000' + prefs.openCodePassword
    }
}
