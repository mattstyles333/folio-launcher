package com.folio.launcher.phone

import com.folio.launcher.data.AnswerOutcome
import com.folio.launcher.data.AskStart
import com.folio.launcher.data.HomeRefreshState
import com.folio.launcher.data.OpenCodeClient
import com.folio.launcher.data.OpenCodeCoordinator
import com.folio.launcher.data.Prefs
import com.folio.launcher.data.PrefsStore
import com.folio.launcher.telemetry.Telemetry
import java.time.Instant
import java.time.ZoneId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/**
 * The agent-dressed home's decision rules, pure. A refresh is due when none is running, fewer
 * than 24 were sent today (local day), and the last send was at least 30 minutes ago (or never,
 * or on an earlier local day). One counts as running from the moment it is sent until either
 * `home_show` stores a newer line or three minutes pass.
 */
internal object HomeRefreshRules {
    const val MIN_INTERVAL_MS = 30L * 60 * 1000
    const val MAX_PER_DAY = 24
    const val RUNNING_TIMEOUT_MS = 3L * 60 * 1000

    /** The prompt is this one word; no phone data ever goes in it. */
    const val PROMPT = "refresh"

    fun localDay(atMs: Long, zone: ZoneId = ZoneId.systemDefault()): Long =
        Instant.ofEpochMilli(atMs).atZone(zone).toLocalDate().toEpochDay()

    fun due(
        nowMs: Long,
        lastSentAtMs: Long,
        sentToday: Int,
        dayOfLastSend: Long,
        running: Boolean,
        newestLineAtMs: Long,
    ): Boolean {
        if (running) return false
        val today = localDay(nowMs)
        val todayCount = if (lastSentAtMs > 0L && dayOfLastSend != today) 0 else sentToday
        if (todayCount >= MAX_PER_DAY) return false
        if (lastSentAtMs <= 0L) return true
        val answered = newestLineAtMs > lastSentAtMs
        val active = !answered && nowMs - lastSentAtMs < RUNNING_TIMEOUT_MS
        if (active) return false
        if (dayOfLastSend == today && nowMs - lastSentAtMs < MIN_INTERVAL_MS) return false
        return true
    }
}

/**
 * Asks the owner's home agent to dress the home (pattern: [com.folio.launcher.data.AskCoordinator]
 * for sending, [PhoneToolsCoordinator] for lifecycle). It checks only when a board read lands
 * while Opagent is on screen (the same hook [PhoneToolsCoordinator.linkLive] is called from), and
 * sends only when the link is live, phone tools and `home_show` are usable, the refresh switch is
 * on, the home folder is present and its socket is connected right now. One in-flight guard of its
 * own; it never touches Ask's or the docket's flags, outcome or overlays. Counters (and a new
 * session's id) are persisted BEFORE the send, and no failed or uncertain send is retried in the
 * same pass.
 */
internal class HomeRefresh(
    private val scope: CoroutineScope,
    private val prefsStore: PrefsStore,
    private val tidbitsStore: TidbitsStore,
    private val openCode: OpenCodeCoordinator,
    private val phone: PhoneToolsCoordinator,
    private val nowMs: () -> Long = { System.currentTimeMillis() },
) {
    /** Mutable state is confined to the main scope; read from the call-time checks too. */
    @Volatile
    private var currentPrefs: Prefs? = null

    /** Our own switch write in flight: a store emission meanwhile mustn't undo it. */
    private var pendingWrites = 0

    /** One refresh at a time (like Ask's askInFlight), set synchronously before its job. */
    private var refreshInFlight = false

    @Volatile
    private var folderPresent: Boolean? = null

    private val _state = MutableStateFlow(buildState(Prefs(), null))
    val state: StateFlow<HomeRefreshState> = _state.asStateFlow()

    fun start() {
        scope.launch {
            prefsStore.data.collect { prefs -> applyPrefs(prefs, fromStore = true) }
        }
    }

    fun setHomeRefresh(on: Boolean) {
        val next = (currentPrefs ?: Prefs()).copy(homeRefresh = on)
        applyPrefs(next, fromStore = false)
        pendingWrites++
        scope.launch {
            try {
                runCatching { prefsStore.update { it.copy(homeRefresh = on) } }
            } finally {
                pendingWrites--
            }
        }
    }

    /**
     * A board read landed with [client] on the live link: update the folder check for Settings and,
     * when every gate holds and [HomeRefreshRules.due] says so, send one `refresh`.
     */
    fun onBoardRead(client: OpenCodeClient) {
        folderPresent = client.homeFolderPresent
        val prefs = currentPrefs
        publish(prefs)
        if (!openCode.started) return
        if (prefs == null || !prefs.homeRefresh) return
        if (!phone.homeShowUsable()) return
        if (client.homeFolderPresent != true) return
        val folder = client.homeFolder ?: return
        if (!phone.isConnected(folder)) return
        if (refreshInFlight) return
        val now = nowMs()
        val today = HomeRefreshRules.localDay(now)
        val sentToday = if (prefs.homeRefreshDay == today) prefs.homeRefreshCount else 0
        if (!HomeRefreshRules.due(
                nowMs = now,
                lastSentAtMs = prefs.homeRefreshSentAtMs,
                sentToday = sentToday,
                dayOfLastSend = prefs.homeRefreshDay,
                running = false,
                newestLineAtMs = newestLineAtMs(),
            )
        ) {
            return
        }
        refreshInFlight = true
        scope.launch {
            try {
                send(client, folder)
            } finally {
                refreshInFlight = false
            }
        }
    }

    private suspend fun send(client: OpenCodeClient, folder: String) {
        try {
            val stored = prefsStore.data.first()
            // Re-check the gates after the coroutine starts: a switch turned off, Opagent left,
            // a tool turned off, the node changed or the link dropped in between sends nothing.
            if (!gatesHold(client, folder)) return
            val now = nowMs()
            val today = HomeRefreshRules.localDay(now)
            val sentToday = if (stored.homeRefreshDay == today) stored.homeRefreshCount else 0
            if (!HomeRefreshRules.due(
                    nowMs = now,
                    lastSentAtMs = stored.homeRefreshSentAtMs,
                    sentToday = sentToday,
                    dayOfLastSend = stored.homeRefreshDay,
                    running = false,
                    newestLineAtMs = newestLineAtMs(),
                )
            ) {
                return
            }
            val storedId = stored.homeSessionId
                .takeIf { stored.homeSessionDay == today && it.isNotEmpty() }
            val newSession = storedId == null
            val sessionId = storedId ?: client.newSessionId()
            val count = sentToday + 1
            // Persist the counters and (when creating) the new session's id BEFORE any POST: a
            // crash or a lost reply can never cause a burst on the next start or check.
            prefsStore.update { p ->
                p.copy(
                    homeRefreshSentAtMs = now,
                    homeRefreshDay = today,
                    homeRefreshCount = count,
                    homeSessionId = if (newSession) sessionId else p.homeSessionId,
                    homeSessionDay = if (newSession) today else p.homeSessionDay,
                )
            }
            currentPrefs = (currentPrefs ?: stored).copy(
                homeRefreshSentAtMs = now,
                homeRefreshDay = today,
                homeRefreshCount = count,
                homeSessionId = if (newSession) sessionId else (currentPrefs ?: stored).homeSessionId,
                homeSessionDay = if (newSession) today else (currentPrefs ?: stored).homeSessionDay,
            )
            publish(currentPrefs)
            // The switch, a tool, the link or the folder's socket may have changed while the
            // counters were being written: nothing is sent if any gate fell.
            if (!gatesHold(client, folder)) {
                if (newSession) clearSession(sessionId)
                return
            }
            if (newSession) {
                val outcome = client.ask(folder, HomeRefreshRules.PROMPT, sessionId = sessionId)
                when (outcome) {
                    AskStart.Unauthorized ->
                        noteUnauthorizedIfCurrent(client, stored.openCodeUrl, stored.openCodePassword)
                    // Nothing was created: clear the id so the next due check makes a fresh one.
                    AskStart.Unreachable, AskStart.NotSet, is AskStart.Refused -> clearSession(sessionId)
                    // A created session, an empty-session failure or an uncertain create keeps the
                    // id; the next due check's follow-up either works or answers gone/not found.
                    else -> Unit
                }
                noteCreate(outcome)
            } else {
                val outcome = client.sendFollowUp(sessionId, HomeRefreshRules.PROMPT)
                when (outcome) {
                    AnswerOutcome.Unauthorized ->
                        noteUnauthorizedIfCurrent(client, stored.openCodeUrl, stored.openCodePassword)
                    is AnswerOutcome.Gone, is AnswerOutcome.NotFound -> clearSession(sessionId)
                    else -> Unit
                }
                noteFollowUp(outcome)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // A throw is no answer: never a second POST in this pass, nothing shown.
        }
    }

    /** The poll's 401 path, but only for the server pair this send was made to (as Ask does). */
    private suspend fun noteUnauthorizedIfCurrent(client: OpenCodeClient, url: String, password: String) {
        val latest = runCatching { prefsStore.data.first() }.getOrNull() ?: return
        if (latest.openCodeUrl == url && latest.openCodePassword == password &&
            client.serves(url, password)
        ) {
            openCode.noteUnauthorized()
        }
    }

    private fun gatesHold(client: OpenCodeClient, folder: String): Boolean {
        val prefs = currentPrefs ?: return false
        if (!prefs.homeRefresh) return false
        if (!openCode.started) return false
        if (!phone.homeShowUsable()) return false
        if (client.homeFolderPresent != true || client.homeFolder != folder) return false
        if (!phone.isConnected(folder)) return false
        if (prefs.openCodeUrl.isEmpty() || prefs.openCodePassword.isEmpty()) return false
        return client.serves(prefs.openCodeUrl, prefs.openCodePassword)
    }

    private suspend fun clearSession(id: String) {
        runCatching {
            prefsStore.update { p ->
                if (p.homeSessionId == id) p.copy(homeSessionId = "", homeSessionDay = 0) else p
            }
        }
        val local = currentPrefs
        if (local != null && local.homeSessionId == id) {
            currentPrefs = local.copy(homeSessionId = "", homeSessionDay = 0)
        }
    }

    private fun newestLineAtMs(): Long =
        tidbitsStore.state.value.current.maxOfOrNull { it.receivedAtMs } ?: 0L

    private fun applyPrefs(prefs: Prefs, fromStore: Boolean) {
        val local = currentPrefs
        val effective = if (fromStore && pendingWrites > 0 && local != null) {
            prefs.copy(homeRefresh = local.homeRefresh)
        } else {
            prefs
        }
        currentPrefs = effective
        publish(effective)
    }

    private fun publish(prefs: Prefs? = currentPrefs) {
        _state.value = buildState(prefs ?: Prefs(), folderPresent)
    }

    private fun buildState(prefs: Prefs, folder: Boolean?): HomeRefreshState {
        val today = HomeRefreshRules.localDay(nowMs())
        return HomeRefreshState(
            on = prefs.homeRefresh,
            folderPresent = folder,
            sentToday = if (prefs.homeRefreshDay == today) prefs.homeRefreshCount else 0,
            lastSentAtMs = prefs.homeRefreshSentAtMs.takeIf { it > 0L },
        )
    }

    /** `opencode.home_refresh`: a name and a result/status only — never an id, path or prompt. */
    private fun noteCreate(outcome: AskStart) {
        val result = when (outcome) {
            is AskStart.Started -> "started"
            is AskStart.EmptyRefused -> "empty_refused"
            is AskStart.EmptyNotSent -> "empty_not_sent"
            is AskStart.EmptyLost -> "empty_lost"
            is AskStart.Refused -> "refused"
            AskStart.Unknown -> "unknown"
            AskStart.Unreachable -> "unreachable"
            AskStart.Unauthorized -> "unauthorized"
            AskStart.Changed -> "changed"
            AskStart.NotSet -> "not_set"
        }
        val status = when (outcome) {
            is AskStart.Refused -> outcome.status
            is AskStart.EmptyRefused -> outcome.status
            else -> null
        }
        note("create", result, status)
    }

    private fun noteFollowUp(outcome: AnswerOutcome) {
        val result = when (outcome) {
            is AnswerOutcome.Sent -> "sent"
            is AnswerOutcome.Gone -> "gone"
            is AnswerOutcome.NotFound -> "not_found"
            is AnswerOutcome.Refused -> "refused"
            AnswerOutcome.Changed -> "changed"
            AnswerOutcome.Unauthorized -> "unauthorized"
            AnswerOutcome.Unreachable -> "unreachable"
            AnswerOutcome.Unknown -> "unknown"
            AnswerOutcome.NotSet -> "not_set"
            AnswerOutcome.ServerChanged -> "server_changed"
        }
        val status = when (outcome) {
            is AnswerOutcome.Sent -> outcome.status
            is AnswerOutcome.Refused -> outcome.status
            is AnswerOutcome.Gone -> outcome.status
            is AnswerOutcome.NotFound -> outcome.status
            else -> null
        }
        note("followup", result, status)
    }

    private fun note(kind: String, result: String, status: Int?) {
        val attrs = buildMap<String, Any> {
            put("kind", kind)
            put("result", result)
            status?.let { put("http_status", it) }
            if (result == "unauthorized") put("http_status", 401)
        }
        if (result == "started" || result == "sent") {
            Telemetry.event("opencode.home_refresh", attrs)
        } else {
            Telemetry.warn("opencode.home_refresh", null, attrs)
        }
    }
}
