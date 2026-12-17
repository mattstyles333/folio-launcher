package com.folio.launcher.data

import android.os.SystemClock
import com.folio.launcher.FolioApp
import com.folio.launcher.HomeViewModel.Companion.OPENCODE_TICK_MS
import com.folio.launcher.HomeViewModel.Companion.openCodeLink
import com.folio.launcher.HomeViewModel.ExtraState
import kotlin.math.abs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Coordinates the OpenCode link off [com.folio.launcher.HomeViewModel]: the poll and SSE stream,
 * network changes and backoff, connect/clear/saved, board persistence and the presence tick.
 */
internal class OpenCodeCoordinator(
    private val app: FolioApp,
    private val scope: CoroutineScope,
    private val prefsStore: PrefsStore,
    private val extra: MutableStateFlow<ExtraState>,
    private val cancelPeekJob: () -> Unit,
    private val cancelPeekTotalsJob: () -> Unit,
    private val closePeek: () -> Unit,
    private val noteBuzz: (SessionBoard) -> Unit,
    private val syncPeekHeader: (SessionBoard) -> Unit,
    private val onLinkLive: (OpenCodeClient, List<String>) -> Unit,
    private val onLinkDown: () -> Unit,
) {
    private val boardStore = BoardStore(app)

    private val loadedBoard: StoredBoard? = runCatching { boardStore.load() }.getOrNull()

    @Volatile
    var storedBoard: StoredBoard? = loadedBoard
        private set

    @Volatile
    private var savedBoard: StoredBoard? = storedBoard

    /**
     * The latest snapshot handed to the store, confirmed or still queued: a save triggered before
     * the writer answers builds on this, not on a lagging [savedBoard]. Nulled with it on a drop.
     */
    @Volatile
    private var queuedBoard: StoredBoard? = storedBoard

    /** Guards [savedBoard], [queuedBoard] and a drop against the store writer's callback thread. */
    private val boardLock = Any()

    /** The OpenCode poll (contract §3): runs only between [onStarted] true and false. */
    private var openCodeJob: Job? = null

    /** SSE `/api/event` listener that wakes [openCodeJob] immediately while on screen. */
    private var eventStreamJob: Job? = null

    /** Conflated wakeup channel: SSE events cut the 5 s poll sleep short without overlapping ticks. */
    private val pollWake = Channel<Unit>(Channel.CONFLATED)

    /**
     * Brief folio-off-1: this start's read failures in a row, and when the last good read landed
     * (elapsedRealtime). [LinkPolicy] turns them into the home label and the next delay; a network
     * change resets the count, and a good read sets both.
     */
    @Volatile
    private var consecutiveFailures = 0

    @Volatile
    private var lastOkAtMs: Long? = null

    /** When the default network last changed (elapsedRealtime); 0 = none since this process began. */
    @Volatile
    private var netSinceMs = 0L

    /** The last [Net] the watcher saw, so the first emission (the seed) isn't a change. */
    private var lastNet: Net? = null

    /** The rebuild that flips the label to Offline once a 3 s network loss has lasted ([LinkPolicy]). */
    private var offlineTickJob: Job? = null

    /** Bumped whenever the link's label could have changed without a state change of its own. */
    val linkTick = MutableStateFlow(0L)

    /** The client for the saved address and password, so its parent cache outlives one read. */
    private var openCodeClient: OpenCodeClient? = null

    /**
     * The Sessions home's one decision (brief ip-1), stepped in [buildState] and read by every use of
     * the old style flag in home. [presenceStart] is the foreground-start counter the step applies
     * once and remembers. [firstReadPending] is true from a start until this start's first Ok read:
     * it only decides whether an old board's timers stand still (brief fl-1), never whether the pass
     * is up — the held board is on screen at once in every link state.
     */
    @Volatile
    var presence = PassPresence()

    @Volatile
    var firstReadPending = true
        private set

    /** Bumped on every activity start: a value the presence state hasn't applied yet is a return. */
    @Volatile
    var presenceStart = 0L
        private set

    /** The rebuild the pass's 30 s release rides on (brief ip-1): bumped every 5 s while started. */
    val presenceTick = MutableStateFlow(0L)

    private var presenceTickJob: Job? = null

    /** One board read at a time: the client's parent cache isn't safe to share between ticks. */
    private val openCodeLock = Mutex()

    var started = false
        private set

    fun start() {
        scope.launch {
            // Brief folio-off-1: the poll follows the default network, never a dead link.
            app.connectivity.network.collect { net -> onNetChanged(net) }
        }
    }

    fun wake() {
        pollWake.trySend(Unit)
    }

    fun onStarted(isStarted: Boolean) {
        started = isStarted
        // The OpenCode board is read only while Opagent is up: at once, then every 5 s (contract §3).
        if (isStarted) {
            // Back on screen: the presence applies this start once and drops the hold (brief ip-1f
            // note 1). The board it was left on (from memory or disk) is on screen at once in every
            // link state (brief fl-1); this start's first read only decides whether that old board's
            // timers stand still (brief fl-1b).
            presenceStart += 1
            firstReadPending = true
            // Callbacks lag in doze: a return re-reads the network, and the poll starts again with
            // no backoff from the stop (brief folio-off-1/off-1b).
            app.connectivity.refresh()
            consecutiveFailures = 0
            reconcilePoll()
            startPresenceTick()
        } else {
            stopOpenCodePoll()
            stopPresenceTick()
            // The peek's fetch runs only while Opagent is showing too: leaving closes the card.
            closePeek()
        }
    }

    /** A rebuild at least every 5 s while started, on which the pass's 30 s release lands (brief ip-1). */
    private fun startPresenceTick() {
        stopPresenceTick()
        // Once now, so a return to the foreground swaps to the print before any read answers.
        presenceTick.update { it + 1 }
        presenceTickJob = scope.launch {
            while (true) {
                delay(OPENCODE_TICK_MS)
                presenceTick.update { it + 1 }
                // The heartbeat that guarantees polling can't stay stopped while online, even if a
                // handover were missed entirely (brief folio-off-1b note 1).
                reconcilePoll()
            }
        }
    }

    private fun stopPresenceTick() {
        presenceTickJob?.cancel()
        presenceTickJob = null
    }

    /**
     * Settings' OpenCode form, on Connect (brief folio-13c): trims the address and the password,
     * then one check against that server with the typed values BEFORE anything is saved. An empty
     * password keeps the saved one only for the address it was saved with; a check that answers
     * Ok has its pair written first, and only then does the old poll go and the new one start, so
     * a failed write leaves the old connection as it was. Every call starts an attempt
     * ([OpenCodeAttempt]) and writes only while it is still the newest: Cancel, Disconnect or
     * closing the form make it dead, so a slow check that answers afterwards returns
     * [OpenCodeConnectResult.Cancelled] and touches nothing. The password is never logged,
     * returned or put in an exception.
     */
    suspend fun connectOpenCode(address: String, password: String): OpenCodeConnectResult {
        val attempt = OpenCodeAttempt.begin()
        val url = OpenCodeClient.parseAddress(address) ?: return OpenCodeConnectResult.BadAddress
        val saved = prefsStore.data.first()
        val typed = password.trim()
        // "Leave it empty to keep the saved one" only for the address that password was saved with.
        val secret = when {
            typed.isNotEmpty() -> typed
            url == saved.openCodeUrl -> saved.openCodePassword
            else -> ""
        }
        if (secret.isEmpty()) return OpenCodeConnectResult.MissingPassword
        if (!OpenCodeAttempt.isCurrent(attempt)) return OpenCodeConnectResult.Cancelled
        val client = OpenCodeClient(url, secret)
        return when (val check = client.connectCheck()) {
            ConnectCheck.Ok -> {
                if (!OpenCodeAttempt.isCurrent(attempt)) return OpenCodeConnectResult.Cancelled
                val written = try {
                    prefsStore.update { it.copy(openCodeUrl = url, openCodePassword = secret) }
                    true
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    false
                }
                if (!written) return OpenCodeConnectResult.SaveFailed
                if (!OpenCodeAttempt.isCurrent(attempt)) return OpenCodeConnectResult.Cancelled
                // The new pair is on disk now: only here does the old server's poll go, and so does
                // the old server's stored board (brief fl-1: a pair change deletes it).
                stopOpenCodePoll()
                openCodeClient = null
                dropStoredBoard()
                forgetOpenCode()
                restartOpenCodePoll()
                OpenCodeConnectResult.Connected(client.summaryOnce().orEmpty())
            }
            ConnectCheck.Unauthorized -> OpenCodeConnectResult.RefusedPassword
            ConnectCheck.NotOpenCode -> OpenCodeConnectResult.NotOpenCode
            ConnectCheck.Unreachable -> OpenCodeConnectResult.Unreachable(hostOf(url))
            is ConnectCheck.Status -> OpenCodeConnectResult.Status(check.code)
        }
    }

    /** The host the form names when nothing answered: URI's own, port and IPv6 brackets included. */
    private fun hostOf(url: String): String =
        runCatching { java.net.URI(url).host }.getOrNull()?.takeIf { it.isNotBlank() } ?: url

    /** Settings' OpenCode form: what it opens with — the saved address, and whether a password is saved. */
    suspend fun savedOpenCode(): OpenCodeSaved = prefsStore.data.first().let {
        OpenCodeSaved(it.openCodeUrl, it.openCodePassword.isNotEmpty())
    }

    /** Settings' OpenCode form, Disconnect: both go, and so does the poll and the stored board. */
    fun clearOpenCode() {
        // Any check still in flight is dead: it must not save the pair being disconnected.
        OpenCodeAttempt.abort()
        stopOpenCodePoll()
        openCodeClient = null
        dropStoredBoard()
        forgetOpenCode()
        scope.launch { prefsStore.update { it.copy(openCodeUrl = "", openCodePassword = "") } }
    }

    /** A refused password anywhere (a read or an answer): stop, as the poll does, until a new paste. */
    fun noteUnauthorized() {
        // The cached board has the refused server's rows too: nothing may come back on the next
        // start under the refused-password header (brief fl-1b).
        dropStoredBoard()
        // The card is gone, so its totals read goes with it (brief ind-2c note 2).
        cancelPeekTotalsJob()
        extra.update {
            it.copy(
                openCodeLink = OpenCodeLink.Unauthorized,
                openCode = null,
                openCodeReadAtMs = 0L,
                peek = null,
            )
        }
        stopOpenCodePoll()
    }

    /**
     * Keeps one Ok read on disk for the next cold start (brief fl-1), at most when it changed
     * something — the rows, the style, the identity — or moved the read clock past
     * [BOARD_REWRITE_MS]. Off the main thread: the file is a few KB but it is still disk.
     */
    private fun persistBoard(board: SessionBoard, prefs: Prefs, readAtMs: Long, generation: Long) {
        val groups = SessionRules.groups(
            sessions = board.all,
            nowMs = readAtMs,
            seen = prefs.openCodeSeen,
            baselineMs = prefs.openCodeSeenBaseline,
            more = board.more,
        )
        val snapshot = StoredBoard(
            identity = prefs.openCodeUrl,
            readAtMs = readAtMs,
            style = prefs.resolvedHomeStyle(),
            // What the photo would show now (brief f2b): a failed row already read is off the rail and a
            // read row has lost its quote, so a cold start's first frame, drawn before prefs load,
            // never shows either from disk.
            rail = SessionRules.railShown(board.sessions, prefs.openCodeSeen),
            groups = groups,
        )
        val last = queuedBoard
        // Brief ind-1b note 6: tokens, cost and todo counts are read live and never persisted, so
        // compare only what the store writes; otherwise a change to them alone queues a disk write.
        val changed = last == null || last.identity != snapshot.identity || last.style != snapshot.style ||
            last.rail.persisted() != snapshot.rail.persisted() ||
            last.groups.persisted() != snapshot.groups.persisted()
        val moved = last == null || abs(snapshot.readAtMs - last.readAtMs) > BOARD_REWRITE_MS
        if (!changed && !moved) return
        queueSave(snapshot, generation)
    }

    /**
     * Queues one snapshot through the store's own serial writer, off main. It only counts as saved
     * once the replace landed, and only if no drop or newer snapshot has overtaken it meanwhile.
     */
    private fun queueSave(snapshot: StoredBoard, generation: Long) {
        synchronized(boardLock) {
            if (generation != boardStore.generation()) return
            queuedBoard = snapshot
            boardStore.save(snapshot, generation) { written ->
                synchronized(boardLock) {
                    if (written) {
                        if (queuedBoard === snapshot) savedBoard = snapshot
                    } else if (queuedBoard === snapshot) {
                        queuedBoard = savedBoard
                    }
                }
            }
        }
    }

    /**
     * A row just read here changed the seen map: re-save the kept rail as [SessionRules.railShown]
     * shows it now (a read row loses its quote, a read failed row leaves the rail), so a cold
     * start's first frame, drawn from disk before prefs load, never shows it. Nothing changes the
     * saved board when that leaves the stored rail alike; a dropped board (null here) is left gone.
     */
    fun seenChanged(seen: Map<String, Long>) {
        synchronized(boardLock) {
            val generation = boardStore.generation()
            val saved = queuedBoard ?: return
            val rail = SessionRules.railShown(saved.rail, seen)
            if (rail.persisted() == saved.rail.persisted()) return
            queueSave(saved.copy(rail = rail), generation)
        }
    }

    /**
     * A row as [BoardStore] keeps it (brief ind-1b note 6): tokens, cost and todo counts are not
     * in the stored form, so they must not count as a change when deciding to write.
     */
    private fun BoardSession.persisted(): BoardSession =
        copy(tokensTotal = null, costUsd = null, todoDone = null, todoTotal = null, quickAnswer = null)

    private fun List<BoardSession>.persisted(): List<BoardSession> = map { it.persisted() }

    private fun SessionGroups.persisted(): SessionGroups =
        copy(waiting = waiting.persisted(), running = running.persisted(), finished = finished.persisted())

    /** Forgets the stored board and removes its file: a 401, or a change of server or password. */
    fun dropStoredBoard() {
        synchronized(boardLock) {
            storedBoard = null
            savedBoard = null
            queuedBoard = null
            boardStore.invalidate()
        }
    }

    /** Leaves the board and its status empty: nothing set up, nothing to show. */
    private fun forgetOpenCode() {
        onLinkDown()
        cancelPeekJob()
        cancelPeekTotalsJob()
        extra.update {
            it.copy(
                openCodeLink = null,
                openCode = null,
                openCodeReadAtMs = 0L,
                peek = null,
                openCodePair = null,
                openCodeTicket = it.openCodeTicket + 1,
            )
        }
    }

    /**
     * The single OpenCode mechanism (contract §3): one loop in the ViewModel's scope, cancelled on
     * stop. It refuses to start again after a 401 — the password is wrong or changed, and every
     * read would fail the same way — until a paste clears that ([restartOpenCodePoll]).
     */
    private fun startOpenCodePoll() {
        stopOpenCodePoll()
        // Contract §3: only while Opagent is started. A paste while stopped is read on the next start.
        if (!started) return
        if (extra.value.openCodeLink == OpenCodeLink.Unauthorized) return
        // Brief folio-off-1: no network, nothing to read, and a dead link is not hammered. Unreachable
        // now, so the docket stops gating on a live link; the net watcher starts the poll
        // again the moment one comes back.
        if (app.connectivity.network.value == Net.None) {
            openCodeFailed()
            return
        }
        // Brief folio-off-2: the last board is never dropped for age. It is replaced by the next
        // good read, and only a 401 or a change of server/password clears it, so every look (the
        // pass, the Sessions photo's rail, Print style's rail) keeps what the server last said.
        openCodeClient?.startSchedule()
        openCodeJob = scope.launch { pollOpenCode() }
        eventStreamJob = scope.launch { streamOpenCodeEvents() }
    }

    fun stopOpenCodePoll() {
        openCodeJob?.cancel()
        openCodeJob = null
        eventStreamJob?.cancel()
        eventStreamJob = null
        onLinkDown()
    }

    /**
     * Subscribes to `/api/event` SSE while on screen so asks, finishes and running tool activity
     * wake the poll immediately instead of waiting for the 5 s sleep. Falls back transparently to
     * polling if the stream drops or overflows.
     */
    private suspend fun streamOpenCodeEvents() {
        var backoffMs = SSE_BACKOFF_MIN_MS
        var lastWakeAt = 0L
        while (started && app.connectivity.network.value != Net.None &&
            extra.value.openCodeLink != OpenCodeLink.Unauthorized
        ) {
            val prefs = try {
                prefsStore.data.first()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                return
            }
            if (prefs.openCodeUrl.isEmpty() || prefs.openCodePassword.isEmpty()) return
            val client = clientFor(prefs.openCodeUrl, prefs.openCodePassword)
            val openedAt = SystemClock.elapsedRealtime()
            val ok = try {
                client.watchEvents {
                    val now = SystemClock.elapsedRealtime()
                    if (now - lastWakeAt >= SSE_WAKE_DEBOUNCE_MS) {
                        lastWakeAt = now
                        client.reprobeNextTick()
                        pollWake.trySend(Unit)
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                true
            }
            if (!ok) {
                noteUnauthorized()
                return
            }
            // A stream that stayed up for >30 s resets its reconnect backoff.
            if (SystemClock.elapsedRealtime() - openedAt > SSE_STABLE_MS) backoffMs = SSE_BACKOFF_MIN_MS
            delay(backoffMs)
            backoffMs = (backoffMs * 2L).coerceAtMost(SSE_BACKOFF_MAX_MS)
        }
    }

    /** A paste, a retry or a hold: Settings says Checking, and the first tick is straight away. */
    private fun restartOpenCodePoll() {
        extra.update { it.copy(openCodeLink = null) }
        startOpenCodePoll()
    }

    /**
     * First read at once, then [LinkPolicy]'s delay: 5 s while the link is Ok, a backoff while it
     * fails, and no tick at all while the phone has no network (the net watcher restarts it). Nothing
     * it does may throw into Home: a failed tick is [openCodeFailed], and the next tick is the retry.
     */
    private suspend fun pollOpenCode() {
        while (true) {
            // The gate comes before the read: no network, no request (brief folio-off-1).
            if (!pollAllowed()) {
                stopOpenCodePoll()
                return
            }
            try {
                if (openCodeTick()) {
                    stopOpenCodePoll()
                    return
                }
            } catch (e: CancellationException) {
                // Our own job cancelled (Opagent stopped, or a new poll replaced this one) ends the
                // loop; a timeout inside the tick is not that, and is a failed read like any other.
                currentCoroutineContext().ensureActive()
                openCodeFailed()
            } catch (e: Exception) {
                openCodeFailed()
            }
            val delayMs = nextDelayMs()
            if (delayMs == null) {
                stopOpenCodePoll()
                return
            }
            withTimeoutOrNull(delayMs) { pollWake.receive() }
        }
    }

    /** Whether the poll may read now: false only when the policy says to stop (no network, not set). */
    private suspend fun pollAllowed(): Boolean = try {
        linkDecision(prefsStore.data.first()).nextPollDelayMs != null
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        // An unreadable store isn't "offline": the tick treats it as a failed read, as before.
        true
    }

    /** [LinkPolicy]'s delay after this tick; null ends the poll, and an unreadable store retries at 5 s. */
    private suspend fun nextDelayMs(): Long? = try {
        linkDecision(prefsStore.data.first()).nextPollDelayMs
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        LinkPolicy.LIVE_TICK_MS
    }

    /**
     * The one place the home's link answer is made (brief folio-off-1): pure, taking the values.
     * [LinkPolicy.decide] is the rule; the poll takes [LinkDecision.nextPollDelayMs] and
     * [buildState] takes [LinkDecision.homeLink].
     */
    fun linkDecision(prefs: Prefs, link: OpenCodeLink = openCodeLink(prefs, extra.value.openCodeLink)): LinkDecision =
        LinkPolicy.decide(
            configured = prefs.openCodeUrl.isNotEmpty() && prefs.openCodePassword.isNotEmpty(),
            net = app.connectivity.network.value,
            netSinceMs = netSinceMs,
            link = link,
            consecutiveFailures = consecutiveFailures,
            lastOkAtMs = lastOkAtMs,
            now = SystemClock.elapsedRealtime(),
        )

    /**
     * The default network moved (brief folio-off-1). None stops the poll at once, so a dead link is
     * never hammered, and says Unreachable now; any other move reads at once with the backoff reset.
     * [reconcilePoll] runs on every emission, changed or not (brief folio-off-1b note 1): a conflated
     * StateFlow can miss a quick None→Validated and must not leave the poll stopped while online.
     */
    private fun onNetChanged(net: Net) {
        val previous = lastNet
        lastNet = net
        if (previous != null && previous != net) {
            netSinceMs = SystemClock.elapsedRealtime()
            offlineTickJob?.cancel()
            if (net == Net.None) {
                if (extra.value.openCodeLink != OpenCodeLink.Unauthorized) openCodeFailed()
                stopOpenCodePoll()
                // Live for the handover window, then Offline; reconcile again once it lapses, in
                // case the network came back without an observed transition.
                offlineTickJob = scope.launch {
                    delay(LinkPolicy.OFFLINE_DEBOUNCE_MS)
                    linkTick.update { it + 1 }
                    reconcilePoll()
                }
            } else {
                linkTick.update { it + 1 }
                pollNow()
            }
        }
        reconcilePoll()
    }

    /**
     * One decision that the poll should be running — Opagent started, a pair saved, not refused, a
     * network — and starts it when no job is active (brief folio-off-1b note 1). Called on every
     * network emission, on start/resume and on the offline tick, so a missed handover can't leave
     * polling stopped while the link is usable.
     */
    private fun reconcilePoll() {
        if (!started) return
        if (openCodeJob?.isActive == true) return
        if (app.connectivity.network.value == Net.None) return
        if (extra.value.openCodeLink == OpenCodeLink.Unauthorized) return
        scope.launch {
            val prefs = prefsStore.data.first()
            if (prefs.openCodeUrl.isEmpty() || prefs.openCodePassword.isEmpty()) return@launch
            // Looked at again after the read: a stop or a new poll may have landed meanwhile.
            if (openCodeJob?.isActive == true) return@launch
            startOpenCodePoll()
        }
    }

    /**
     * One read now, whatever delay is pending (brief folio-off-1b note 2): a resume's rule. The
     * backoff starts over, and the poll's own gates still hold (stopped, refused, no network).
     */
    fun pollNow() {
        consecutiveFailures = 0
        stopOpenCodePoll()
        startOpenCodePoll()
    }

    /**
     * A read that failed, however it failed: the link is [OpenCodeLink.Unreachable], and the last
     * board stays, however long, until a good read replaces it or a 401 or a change of
     * server/password clears it (brief folio-off-2). Every look keeps it — the pass, the Sessions
     * photo's rail, Print style's rail — and its rows are judged at the moment it was read, so
     * nothing ages out during an outage. One function on purpose: a tick that throws must not
     * leave its board on home forever, and must not take it away either.
     */
    private fun openCodeFailed() {
        // Brief folio-off-1: the count drives the backoff and the label ([LinkPolicy] reads it); a
        // network change and a good read reset it. A link that is not Ok keeps no phone sockets.
        consecutiveFailures += 1
        extra.update { it.copy(openCodeLink = OpenCodeLink.Unreachable) }
        onLinkDown()
    }

    /** One read. True ends the loop, after a refused password; every other outcome goes on. */
    private suspend fun openCodeTick(): Boolean = openCodeLock.withLock {
        val prefs = prefsStore.data.first()
        if (prefs.openCodeUrl.isEmpty() || prefs.openCodePassword.isEmpty()) {
            // Contract §3: no request at all until both are set. The next tick looks again.
            forgetOpenCode()
            // Nothing to freeze either: the style is Print until both are saved.
            firstReadPending = false
            return@withLock false
        }
        // The epoch this read belongs to (brief fl-1b): a 401 or a pair change while it is in
        // flight bumps the store's, and the save this read would make is dropped rather than
        // recreating the file that change removed.
        val generation = boardStore.generation()
        val client = clientFor(prefs.openCodeUrl, prefs.openCodePassword)
        val fetch = client.fetch(
            prefs.openCodeAskTimes, prefs.openCodeSeen, prefs.openCodeSeenBaseline,
        )
        // A paste while the read was on its way has its own first tick: this one's rows are
        // another server's now, and so the stored board is that server's, not this one's.
        val latest = prefsStore.data.first()
        if (latest.openCodeUrl != prefs.openCodeUrl || latest.openCodePassword != prefs.openCodePassword) {
            dropStoredBoard()
            return@withLock false
        }
        val now = SystemClock.elapsedRealtime()
        when (fetch.link) {
            OpenCodeLink.Ok -> {
                // Brief folio-off-1: a good read is Live, whatever the network says, and the
                // backoff starts over.
                consecutiveFailures = 0
                lastOkAtMs = now
                // Brief sh-1, behaviour 8: the first board fixes the moment before which a finish
                // is old news. Written once; a session that finishes after it can be unread.
                if (latest.openCodeSeenBaseline == 0L) {
                    prefsStore.update { it.copy(openCodeSeenBaseline = System.currentTimeMillis()) }
                }
                // Brief sh-1f note 3: an ask's time is settled once and kept, so a restart never
                // re-reads a newer one; only a changed map is written. Brief sh-3f note 4: null is
                // "unchanged", and an empty map is written like any other change.
                fetch.askTimes?.let { times -> prefsStore.update { it.copy(openCodeAskTimes = times) } }
                val pair = prefs.openCodeUrl to prefs.openCodePassword
                val readAtMs = System.currentTimeMillis()
                extra.update {
                    it.copy(
                        openCodeLink = OpenCodeLink.Ok,
                        openCode = fetch.board,
                        openCodeReadAtMs = readAtMs,
                        // Ask's chips belong to this pair (brief folio-9b): a new one makes every
                        // chip drawn from the old one refusable.
                        openCodeTicket = if (it.openCodePair == pair) it.openCodeTicket else it.openCodeTicket + 1,
                        openCodePair = pair,
                    )
                }
                // This start's read has landed: an old board's timers may move again (brief fl-1b).
                // After the update, so a rebuild racing this read sees the new board and the flag.
                firstReadPending = false
                // Brief folio-7: a row that has just started needing you buzzes, once per update.
                val board = fetch.board
                if (board != null) {
                    noteBuzz(board)
                    syncPeekHeader(board)
                    // Brief fl-1: keep this read on disk, so the next cold start opens on it. Read
                    // the prefs fresh: a row marked seen while this read was in flight must keep its
                    // cleared quote in the saved rail, not come back from this read's older snapshot.
                    persistBoard(board, prefsStore.data.first(), readAtMs, generation)
                    onLinkLive(client, board.projects.map { it.directory })
                }
            }
            // Contract §3: stop until the address or password changes. Never another server's rows.
            OpenCodeLink.Unauthorized -> {
                // Refused is an answer: the pass says so, the stored board is no longer this
                // server's, and nothing should open on it (brief fl-1).
                firstReadPending = false
                dropStoredBoard()
                extra.update {
                    it.copy(
                        openCodeLink = OpenCodeLink.Unauthorized,
                        openCode = null,
                        openCodeReadAtMs = 0L,
                        openCodePair = null,
                        openCodeTicket = it.openCodeTicket + 1,
                    )
                }
                return@withLock true
            }
            OpenCodeLink.NotSet -> forgetOpenCode()
            else -> openCodeFailed()
        }
        false
    }

    /** The one client for [url] and [password]: a different pair replaces it, and its parent cache. */
    fun clientFor(url: String, password: String): OpenCodeClient {
        val cached = openCodeClient
        if (cached != null && cached.serves(url, password)) return cached
        return OpenCodeClient(url, password).also { openCodeClient = it }
    }

    companion object {
        /** Brief fl-1: a read that changes no row is still written once its clock has moved this far. */
        private const val BOARD_REWRITE_MS = 5L * 60 * 1000

        private const val SSE_WAKE_DEBOUNCE_MS = 350L
        private const val SSE_BACKOFF_MIN_MS = 10_000L
        private const val SSE_BACKOFF_MAX_MS = 30_000L
        private const val SSE_STABLE_MS = 30_000L
    }
}
