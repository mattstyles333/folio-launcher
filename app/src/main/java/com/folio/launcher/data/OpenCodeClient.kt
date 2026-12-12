package com.folio.launcher.data

import android.os.SystemClock
import com.folio.launcher.telemetry.Telemetry
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.resume
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response

/**
 * What one read of the OpenCode server found: a board, or why there isn't one — and, when an ask's
 * timestamp was settled this tick, the map the store should now keep (brief sh-1f note 3).
 */
data class SessionFetch(
    val link: OpenCodeLink,
    val board: SessionBoard?,
    /**
     * The settled times the store should keep now, or null when they are exactly what it already
     * has (brief sh-3f note 4). A changed map is handed back even when it empties out — the last
     * settled time expired — so "unchanged" and "changed to empty" can't be mistaken for each other.
     */
    val askTimes: Map<String, Long>? = null,
)

/**
 * What one peek read found: the text and asks it shows, why there aren't any, or that the session
 * itself is gone (a 404: the card closes rather than retrying).
 */
data class PeekFetch(val link: OpenCodeLink, val data: PeekData?, val gone: Boolean = false)

/**
 * One connect check's outcome (brief folio-13), with the detail Settings' form shows. The status is
 * the server's; nothing here holds an address, a password or a body.
 */
sealed interface ConnectCheck {
    /** 200 and a JSON object carrying a `data` object: the address answered as OpenCode. */
    data object Ok : ConnectCheck

    /** 401: the password is wrong or changed. */
    data object Unauthorized : ConnectCheck

    /** 200, but the body isn't an OpenCode active map (a proxy's login page, say). */
    data object NotOpenCode : ConnectCheck

    /** Any other status the server answered with. */
    data class Status(val code: Int) : ConnectCheck

    /** No answer at all (timeout, DNS, TLS). */
    data object Unreachable : ConnectCheck
}

/** What Settings' connect form opens with (brief folio-13): the saved address, and a saved password. */
data class OpenCodeSaved(val address: String, val passwordSet: Boolean)

/**
 * The newest Settings connect attempt (brief folio-13c). Connect starts one and keeps its id;
 * Cancel, Disconnect and closing the form bump the newest synchronously, and
 * `HomeViewModel.connectOpenCode` checks its own id immediately before it writes anything — so a
 * slow check that answers after the form moved on saves and restarts nothing.
 */
object OpenCodeAttempt {
    private val newest = java.util.concurrent.atomic.AtomicLong(0)

    /** Starts an attempt and returns its id: only the newest may save. */
    fun begin(): Long = newest.incrementAndGet()

    /** Makes every attempt begun so far dead (Cancel, Disconnect, dismissal). */
    fun abort() {
        newest.incrementAndGet()
    }

    /** True while [attempt] is still the newest; asked right before the save and the restart. */
    fun isCurrent(attempt: Long): Boolean = newest.get() == attempt
}

/**
 * What Settings' connect form shows after one Connect (brief folio-13): always something. Nothing
 * is saved on any outcome but [Connected], and no case carries the password or the server's text.
 */
sealed interface OpenCodeConnectResult {
    /** Saved, and the poll restarted: [summary] is the board's own line ("3 working"). */
    data class Connected(val summary: String) : OpenCodeConnectResult

    /** Not an https address, host and optional port: nothing was sent. */
    data object BadAddress : OpenCodeConnectResult

    /** The password field was empty and none was saved: nothing was sent. */
    data object MissingPassword : OpenCodeConnectResult

    /** 401: nothing was saved, so the saved pair (if any) is untouched. */
    data object RefusedPassword : OpenCodeConnectResult

    /** 200 but not an OpenCode active map (a proxy's page, say): nothing was saved. */
    data object NotOpenCode : OpenCodeConnectResult

    /** No answer at all: [host] is the one to check, never the whole address or the password. */
    data class Unreachable(val host: String) : OpenCodeConnectResult

    /** The server answered with another status: nothing was saved. */
    data class Status(val code: Int) : OpenCodeConnectResult

    /** The new pair couldn't be written to the phone: nothing changed and the old poll still runs. */
    data object SaveFailed : OpenCodeConnectResult

    /** A newer attempt (Cancel, Disconnect, another Connect) made this one dead: nothing to show. */
    data object Cancelled : OpenCodeConnectResult
}

/**
 * What one answer attempt did (brief folio-8). Nothing is ever retried by itself: the card says
 * what happened and the board's next read shows the truth.
 */
sealed interface AnswerOutcome {
    /** The server took it (a 2xx). */
    data class Sent(val status: Int) : AnswerOutcome

    /** It wasn't pending any more before the POST (the re-read found no such id). */
    data class Gone(val status: Int? = null) : AnswerOutcome

    /** The re-read found the ask, but what the card showed has changed: nothing was sent. */
    data object Changed : AnswerOutcome

    /** A 404: the server no longer has the session, form or request. Nothing to send to. */
    data class NotFound(val status: Int? = null) : AnswerOutcome

    /** A status that is neither success nor "gone" (400 for a refused answer, 5xx, …). */
    data class Refused(val status: Int) : AnswerOutcome

    /** A refused password: stop the reads as the poll does. */
    data object Unauthorized : AnswerOutcome

    /** The re-read itself failed, so nothing was sent. */
    data object Unreachable : AnswerOutcome

    /** No response: it may or may not have reached the server. Never resend by itself. */
    data object Unknown : AnswerOutcome

    /** No address or password saved: nothing to send to. */
    data object NotSet : AnswerOutcome

    /** The saved address or password changed after the card was read: nothing was sent. */
    data object ServerChanged : AnswerOutcome
}

/**
 * The user's own OpenCode server, over the https address and password pasted in Settings (contract
 * folio-opencode-sessions §1, §3): plain GETs for the board and the peek, and exactly four POSTs —
 * a form's answer and a permission's decision, each reachable only from the peek card's Send,
 * Deny or approve hold (brief folio-8), and Ask's create-session and first-prompt pair, reachable
 * only from the Ask overlay's Send (brief folio-9), each sent once. The password goes only into the
 * Authorization header: never a log, an event attribute, an exception message or [toString].
 *
 * Holds the parents it has already looked up, so it is meant to outlive one read: the ViewModel
 * keeps the instance for as long as the address and password stay the same, and runs one read at
 * a time (the cache is not safe to touch from two coroutines).
 */
class OpenCodeClient(baseUrl: String, private val password: String) {
    private val base = baseUrl.trim().trimEnd('/')

    /** Built once; [password] itself is never held in anything that prints. */
    private val auth: String = "Basic " + Base64.getEncoder()
        .encodeToString("$AUTH_USER:$password".toByteArray(Charsets.UTF_8))

    /**
     * id -> parentID for every lookup that landed (null = it is a root). Gone ids (404) are never
     * kept, and the map is bounded: a few hundred ids is every session this phone will ever see.
     */
    private val parentCache = HashMap<String, String?>()

    /** Ticks since the schedule last started; 0 is the first tick, which reads everything (§3). */
    private var reads = 0

    /** The roots list as last read, reused by the ticks that don't re-read it (contract §3). */
    private val rootRows = LinkedHashMap<String, SessionRow>()

    /** The asks the last probe found, kept for the sessions a probe-skipping tick still probes. */
    private val pendingAsks = HashMap<String, PendingAsk>()

    /**
     * The asks whose better timestamp is still owed (brief sh-1f note 1), by the session the ask
     * sits on: a question's tool-part `time.created` is looked up on a later tick, in parallel with
     * the probes, never before the board of the tick that first saw it. One attempt each.
     */
    private val pendingLookups = HashMap<String, AskLookup>()

    /** Ask ids whose one timestamp lookup has run: a lookup is never repeated (brief sh-1f note 3). */
    private val attemptedLookups = HashSet<String>()

    /**
     * Where the last probe tick stopped in the sorted candidates (brief folio-7d). With more running
     * sessions than the eight slots, a round-robin over a stable order asks every session within a
     * few probe ticks instead of only the ones the server happens to list first. Plain state, only
     * the board tick reads or moves it.
     */
    private var probeCursor = 0

    /** The same round-robin over the sessions already known pending (brief sh-1, behaviour 6). */
    private var pendingProbeCursor = 0

    /**
     * The newest `todowrite` progress read for each running root, with the session `time.updated`
     * it was read at (brief ind-1): a root is only re-read when that time moved. A null progress is
     * a read that found no completed `todowrite` (or couldn't parse one), kept so it isn't re-read
     * until the session changes. Bounded by the sessions a board ever shows.
     */
    private val todoCache = HashMap<String, TodoRead>()

    /** Only the selected front roots and their selected children from the last roots pass. */
    private val frontTasks = mutableMapOf<String, List<FrontTaskRead>>()
    private val pendingFrontRoots = linkedSetOf<String>()
    private val retryFrontRoots = linkedSetOf<String>()
    private val taskHttp by lazy {
        OkHttpClient.Builder()
            .followRedirects(false)
            .followSslRedirects(false)
            .retryOnConnectionFailure(false)
            .build()
    }

    /** Where the last todo pass stopped in the sorted stale roots, the same round robin (brief ind-1). */
    private var todoCursor = 0

    /** True while the roots list last read was at its limit: there may be older sessions. */
    private var rootsFull = false

    /** The active and job ids of the last tick: the roots list and the asks are due when those changed. */
    private var lastIds: Set<String>? = null

    /**
     * Where a session lives, by id, from every row a read has landed: the peek card's project is a
     * session's last directory segment, and a peek is not allowed a fourth GET for it. Bounded.
     */
    private val directoryCache = ConcurrentHashMap<String, String>()

    /** Set by [startSchedule] and an id-set change; cleared only by a roots read that landed (§3). */
    private var rootsDue = true

    /** Set by [startSchedule] and an id-set change; cleared only by a probe pass that landed (§3). */
    @Volatile
    private var probesDue = true

    /**
     * A re-probe asked for by an answer, consumed at the start of the probe pass: a set during the
     * pass survives to the next tick, and one arriving before it is honoured by it.
     */
    private val reprobe = java.util.concurrent.atomic.AtomicBoolean(false)

    /** True once a roots list has landed since [startSchedule]: no board from a list that hasn't. */
    private var rootsReady = false

    /** The last read's outcome, so a failure is reported when the link changes into it, not per tick. */
    @Volatile
    private var lastLink: OpenCodeLink? = null

    /** Why the last failed read failed, for that one event: a call and a code or type, never a URL. */
    @Volatile
    private var lastFail: Map<String, String>? = null

    /** True when this client already reads [address] with [password]: keep it, and its cache. */
    fun serves(address: String, password: String): Boolean =
        base == address.trim().trimEnd('/') && this.password == password

    /** The poll (re)started: the next read is a first tick — the roots list, and the asks (§3). */
    fun startSchedule() {
        reads = 0
        lastIds = null
        rootsDue = true
        probesDue = true
        rootsReady = false
    }

    /**
     * An answer has landed: the next board tick re-probes the asks, so a row leaves needs-you
     * within one tick (brief folio-8, behaviour 2). Its own flag, consumed only when a probe pass
     * starts, so a tick already running can't overwrite the request (folio-8-fix note 8).
     */
    fun reprobeNextTick() {
        reprobe.set(true)
    }

    /**
     * A session has just been started from Ask (brief folio-9): the next tick re-reads the roots
     * list too, so the new row is on the board without waiting for the every-6th-tick budget.
     */
    fun refreshBoard() {
        rootsDue = true
        reprobe.set(true)
    }

    /**
     * One tick: the active map and the in-flight jobs, the roots list when contract §3's budget
     * calls for it, the GETs rule 1 needs, then the forms and permissions of the working sessions
     * (on the first tick and every third). [knownAskTimes] is the store's settled ask timestamps
     * (ask id → ms, brief sh-1f note 3): an ask found there is never looked up again, and a new
     * settlement comes back in [SessionFetch.askTimes]. Every outcome is a value; nothing throws
     * out of here but cancellation, and an address or password not set makes no request at all.
     */
    suspend fun fetch(
        knownAskTimes: Map<String, Long> = emptyMap(),
        seen: Map<String, Long> = emptyMap(),
        // Without the phone's baseline, retain potentially unread finishes for the caller's groups.
        baselineMs: Long = 1L,
    ): SessionFetch = withContext(Dispatchers.IO) {
        if (base.isEmpty() || password.isEmpty()) {
            lastLink = OpenCodeLink.NotSet
            return@withContext SessionFetch(OpenCodeLink.NotSet, null)
        }
        val outcome = try {
            tick(knownAskTimes, seen, baselineMs)
        } catch (e: CancellationException) {
            // Opagent stopped, or a new poll replaced this one: not a failure, and nothing to report.
            throw e
        } catch (e: AuthFailure) {
            lastFail = mapOf("call" to "auth", "http_status" to "401")
            SessionFetch(OpenCodeLink.Unauthorized, null)
        } catch (e: Exception) {
            lastFail = lastFail ?: mapOf("call" to "board", "type" to e.javaClass.simpleName)
            SessionFetch(OpenCodeLink.Unreachable, null)
        }
        noteLink(outcome.link)
        outcome
    }

    /**
     * The tokens and cost of a whole session tree (brief ind-1, spec 3): the root's own `cost` and
     * `tokens`, plus its direct children's from `GET /api/session?parentID=<rootId>` — the root's
     * own Info plus the children pages, the same fields the board reads. Children's subtrees are
     * not walked: a session's totals are its own. The children list pages (the default page is 50);
     * up to [TOTALS_PAGES_MAX] pages are followed and a list with more pages than that is null, so
     * a partial total is never reported as complete. Null when the root couldn't be read, when a
     * children page couldn't be read, or when neither tokens nor cost is known; a field only one
     * side carried is that side's sum. Called by nobody yet: the detail sheet will use it.
     */
    suspend fun sessionTotals(rootId: String): Totals? = withContext(Dispatchers.IO) {
        if (base.isEmpty() || password.isEmpty() || rootId.isEmpty()) return@withContext null
        try {
            val root = when (val reply = getQuiet("/api/session/$rootId", "session")) {
                is Reply.Body -> parseSession(reply.text)
                Reply.Unauthorized -> throw AuthFailure()
                else -> null
            } ?: return@withContext null
            val children = ArrayList<SessionDto>()
            var cursor: String? = null
            var pages = 0
            do {
                val query = "/api/session?parentID=$rootId" +
                    (cursor?.let { "&cursor=${java.net.URLEncoder.encode(it, "UTF-8")}" } ?: "")
                val page = when (val reply = getQuiet(query, "sessions")) {
                    is Reply.Body -> runCatching { json.decodeFromString<SessionsPageDto>(reply.text) }.getOrNull()
                    Reply.Unauthorized -> throw AuthFailure()
                    else -> null
                } ?: return@withContext null
                children += page.data.mapNotNull { row ->
                    runCatching { json.decodeFromString<SessionDto>(row.toString()) }.getOrNull()
                        ?.takeIf { it.id.isNotEmpty() }
                }
                cursor = page.cursor?.next?.takeIf { it.isNotEmpty() }
                pages++
            } while (cursor != null && pages < TOTALS_PAGES_MAX)
            // More pages than the cap: a partial sum would read as complete, so say unknown.
            if (cursor != null) return@withContext null
            var tokens = 0L
            var tokensKnown = false
            var cost = 0.0
            var costKnown = false
            for (dto in listOf(root) + children) {
                val row = dto.toRow() ?: continue
                row.tokensTotal?.let { tokens += it; tokensKnown = true }
                row.costUsd?.let { cost += it; costKnown = true }
            }
            if (!tokensKnown && !costKnown) return@withContext null
            Totals(tokensTotal = tokens.takeIf { tokensKnown }, costUsd = cost.takeIf { costKnown })
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            null
        }
    }

    /**
     * One check for Settings' connect form (brief folio-13c): a single `GET /api/session/active`
     * with the typed values, not a board tick — no `lastFail`, no caches, no telemetry, nothing
     * shared with the poll. [ConnectCheck.Ok] only for a 200 whose body is a JSON object carrying a
     * `data` object (empty or not); a 200 that is anything else [ConnectCheck.NotOpenCode]; a 401
     * [ConnectCheck.Unauthorized]; any other status [ConnectCheck.Status]; no answer at all
     * [ConnectCheck.Unreachable]. Nothing here holds the password.
     */
    suspend fun connectCheck(): ConnectCheck = withContext(Dispatchers.IO) {
        if (base.isEmpty() || password.isEmpty()) return@withContext ConnectCheck.Unreachable
        val conn = try {
            open(ACTIVE)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return@withContext ConnectCheck.Unreachable
        }
        try {
            when (val status = conn.responseCode) {
                401 -> ConnectCheck.Unauthorized
                200 -> when (val body = readBody(conn, "active", boardTick = false, MAX_BODY_BYTES)) {
                    is Reply.Body -> if (isActiveMap(body.text)) ConnectCheck.Ok else ConnectCheck.NotOpenCode
                    else -> ConnectCheck.NotOpenCode
                }
                else -> ConnectCheck.Status(status)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            ConnectCheck.Unreachable
        } finally {
            conn.disconnect()
        }
    }

    /**
     * One best-effort normal board fetch for the form's success line, after [connectCheck] said Ok
     * (brief folio-13c): the row's own summary, or null when it couldn't read (the form then says
     * only "Connected."). No link state and no telemetry: the caller throws this client away.
     */
    suspend fun summaryOnce(): String? = withContext(Dispatchers.IO) {
        if (base.isEmpty() || password.isEmpty()) return@withContext null
        try {
            tick(emptyMap(), emptyMap(), baselineMs = 0L).board?.summary
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            null
        }
    }

    /** True when [body] is a JSON object with a `data` object: what `/api/session/active` answers. */
    private fun isActiveMap(body: String): Boolean {
        val root = runCatching { json.parseToJsonElement(body) }.getOrNull() as? JsonObject ?: return false
        return root["data"] is JsonObject
    }

    /**
     * Telemetry (contract §3, names and codes only): one event when the link changes into a failure,
     * not one per failed GET — with a 5 s poll a dead server used to report every few seconds. Ok and
     * NotSet say nothing, and a read cancelled because Opagent stopped never gets here.
     */
    private fun noteLink(link: OpenCodeLink) {
        val failed = link == OpenCodeLink.Unreachable || link == OpenCodeLink.Unauthorized
        if (failed && link != lastLink) {
            Telemetry.warn("opencode.error", null, lastFail ?: mapOf("call" to "board"))
        }
        lastLink = link
    }

    /**
     * One peek read (brief folio-7): the newest assistant message, the pending questions and the
     * pending permissions, at most three GETs, run together, with the same timeouts and Basic auth
     * as the board. Its GETs are quiet: they never write the board tick's state (its `lastFail`, its
     * cache, its schedule flags), so it can run beside the poll without the poll's lock.
     *
     * The three are judged on their own: a message that couldn't be read still shows the asks, and
     * a form or permission read that failed still shows the text. Only all three failing is
     * [Unreachable]; a 404 on the session's own message list is [PeekFetch.gone] and closes the
     * card. A wrong password is [Unauthorized] for the caller to treat as the poll does.
     */
    suspend fun peek(sessionId: String, rootId: String): PeekFetch = withContext(Dispatchers.IO) {
        if (base.isEmpty() || password.isEmpty() || sessionId.isEmpty()) {
            return@withContext PeekFetch(OpenCodeLink.NotSet, null)
        }
        try {
            peekRead(sessionId, rootId)
        } catch (e: CancellationException) {
            // Closed, Opagent stopped, or a new card replaced this one: not a failure.
            throw e
        } catch (e: AuthFailure) {
            PeekFetch(OpenCodeLink.Unauthorized, null)
        } catch (e: Exception) {
            PeekFetch(OpenCodeLink.Unreachable, null)
        }
    }

    /** The three GETs of one peek, each parsed into the values the card draws. */
    private suspend fun peekRead(sessionId: String, rootId: String): PeekFetch {
        val (message, form, permission) = coroutineScope {
            val messageReply = async { getQuiet("/api/session/$sessionId/message?$PEEK_MESSAGES", "message") }
            val formReply = async { getQuiet("/api/session/$sessionId/form", "form") }
            val permissionReply = async { getQuiet("/api/session/$sessionId/permission", "permission") }
            Triple(messageReply.await(), formReply.await(), permissionReply.await())
        }
        if (message is Reply.Unauthorized || form is Reply.Unauthorized || permission is Reply.Unauthorized) {
            throw AuthFailure()
        }
        // The session is gone (deleted): its message list is what answers 404, so the card closes
        // rather than showing "Couldn't read that session." every five seconds forever.
        if (message is Reply.Gone) return PeekFetch(OpenCodeLink.Ok, null, gone = true)
        val messages = (message as? Reply.Body)?.let { parseMessages(it.text) }
        val forms = (form as? Reply.Body)?.let { parseForms(it.text, sessionId) }
        val permissions = (permission as? Reply.Body)?.let { parsePermissions(it.text, sessionId) }
        if (messages == null && forms == null && permissions == null) throw ReadFailure()
        val directory = directoryCache[sessionId].orEmpty().ifEmpty { directoryCache[rootId].orEmpty() }
        return PeekFetch(
            OpenCodeLink.Ok,
            PeekData(
                project = projectOf(directory),
                said = messages?.let { PeekText.lastSaid(it) }.orEmpty(),
                // Brief cb-1b: the same text before plain(), for the car board's "[code]" blocks.
                saidMarkdown = messages?.let { PeekText.lastSaidMarkdown(it) }.orEmpty(),
                saidSignal = messages?.let(PeekText::lastSaidSignal) ?: SessionSignal.None,
                saidFailed = messages == null,
                asks = (forms.orEmpty() + permissions.orEmpty()).take(MAX_PEEK_ASKS),
                asksFailed = forms == null || permissions == null,
            ),
        )
    }

    /**
     * One answer to one pending question (brief folio-8, behaviour 2; folio-8-fix notes 1 and 9).
     * The same session's forms are re-read first: the POST goes only if that form id is still
     * pending **and** its fingerprint — what the card showed at touch-down — still matches the
     * fresh read. At most one request leaves the phone, and it is never retried here. The body is
     * `Form.Reply`: `{"answer": {key: value}}`.
     */
    suspend fun replyForm(
        sessionId: String,
        formId: String,
        fingerprint: String,
        answer: JsonObject,
    ): AnswerOutcome = withContext(Dispatchers.IO) {
        if (base.isEmpty() || password.isEmpty() || sessionId.isEmpty() || formId.isEmpty()) {
            return@withContext AnswerOutcome.NotSet
        }
        try {
            when (val check = getQuiet("/api/session/$sessionId/form", "form")) {
                is Reply.Unauthorized -> return@withContext AnswerOutcome.Unauthorized
                is Reply.Gone -> return@withContext AnswerOutcome.NotFound()
                is Reply.Body -> {
                    val still = try {
                        parseForms(check.text, sessionId)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        return@withContext AnswerOutcome.Unreachable
                    }
                    val fresh = still.firstOrNull { it.id == formId } ?: return@withContext AnswerOutcome.Gone()
                    val display = fresh.display()
                    // The fresh read must still be answerable by the card's own rules, and show the
                    // same thing: otherwise it changed and nothing is sent (folio-8b notes 1b/1c).
                    if (!display.answerable || PeekFingerprint.of(display) != fingerprint) {
                        return@withContext AnswerOutcome.Changed
                    }
                }
                Reply.Failed, Reply.TooLarge -> return@withContext AnswerOutcome.Unreachable
            }
            val body = buildJsonObject { put("answer", answer) }.toString()
            when (val post = post("/api/session/$sessionId/form/$formId/reply", body)) {
                is Post.Status -> when {
                    post.code in 200..299 -> AnswerOutcome.Sent(post.code)
                    post.code == 401 -> AnswerOutcome.Unauthorized
                    post.code == 409 -> AnswerOutcome.Gone(post.code)
                    post.code == 404 -> AnswerOutcome.NotFound(post.code)
                    else -> AnswerOutcome.Refused(post.code)
                }
                Post.NoReply, Post.NotSent -> AnswerOutcome.Unknown
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            AnswerOutcome.Unknown
        }
    }

    /**
     * One answer to one pending permission: `{"decision": "once" | "reject"}` — never "always",
     * which the card has no control for. The re-read, the fingerprint and the single POST work as
     * in [replyForm].
     */
    suspend fun replyPermission(
        sessionId: String,
        requestId: String,
        fingerprint: String,
        approve: Boolean,
    ): AnswerOutcome = withContext(Dispatchers.IO) {
        if (base.isEmpty() || password.isEmpty() || sessionId.isEmpty() || requestId.isEmpty()) {
            return@withContext AnswerOutcome.NotSet
        }
        try {
            when (val check = getQuiet("/api/session/$sessionId/permission", "permission")) {
                is Reply.Unauthorized -> return@withContext AnswerOutcome.Unauthorized
                is Reply.Gone -> return@withContext AnswerOutcome.NotFound()
                is Reply.Body -> {
                    val still = try {
                        parsePermissions(check.text, sessionId)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        return@withContext AnswerOutcome.Unreachable
                    }
                    val fresh = still.firstOrNull { it.id == requestId } ?: return@withContext AnswerOutcome.Gone()
                    val display = fresh.display()
                    // An approve also needs the whole request still shown; a deny only its id.
                    val stillActionable = if (approve) display.approvable else display.answerable
                    if (!stillActionable || PeekFingerprint.of(display) != fingerprint) {
                        return@withContext AnswerOutcome.Changed
                    }
                }
                Reply.Failed, Reply.TooLarge -> return@withContext AnswerOutcome.Unreachable
            }
            val body = buildJsonObject {
                put("decision", if (approve) "once" else "reject")
                put("message", JsonNull)
            }.toString()
            when (val post = post("/api/session/$sessionId/permission/$requestId/reply", body)) {
                is Post.Status -> when {
                    post.code in 200..299 -> AnswerOutcome.Sent(post.code)
                    post.code == 401 -> AnswerOutcome.Unauthorized
                    post.code == 404 -> AnswerOutcome.NotFound(post.code)
                    else -> AnswerOutcome.Refused(post.code)
                }
                Post.NoReply, Post.NotSent -> AnswerOutcome.Unknown
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            AnswerOutcome.Unknown
        }
    }

    /**
     * One Ask press (brief folio-9): a new session in [project] (a directory from the board), then
     * the typed text as its first message — two POSTs, each sent once, never retried here. Both ids
     * are Opagent's own and idempotent by the server's spec, so a lost create reply is settled by one
     * `GET /api/session/<id>`, never a second POST. The default agent and model are the server's.
     * Nothing typed goes anywhere but the prompt body.
     */
    suspend fun ask(project: String, text: String): AskStart = withContext(Dispatchers.IO) {
        val directory = project.trim()
        val prompt = text.trim()
        if (base.isEmpty() || password.isEmpty() || directory.isEmpty() || prompt.isEmpty()) {
            return@withContext AskStart.NotSet
        }
        val sessionId = newId("ses")
        // null: the create's fate is unknown (reply lost, or a gateway answered for the server),
        // so the id decides it with one GET — never a second POST (brief folio-9c note 4).
        val created: Boolean? = when (val reply = post(SESSION, createBody(sessionId, directory))) {
            is Post.Status -> when {
                reply.code in 200..299 -> true
                reply.code == 401 -> return@withContext AskStart.Unauthorized
                reply.code == 502 || reply.code == 504 -> null
                else -> return@withContext AskStart.Refused(reply.code)
            }
            // Nothing was written: DNS, refused, TLS. No session exists, so say that.
            Post.NotSent -> return@withContext AskStart.Unreachable
            Post.NoReply -> null
        }
        val sessionThere = created ?: when (val check = getQuiet("/api/session/$sessionId", "session")) {
            is Reply.Body -> parseSession(check.text)?.id == sessionId
            Reply.Unauthorized -> return@withContext AskStart.Unauthorized
            else -> false
        }
        if (!sessionThere) return@withContext AskStart.Unknown
        val messageId = newId("msg")
        when (val reply = post("/api/session/$sessionId/prompt", promptBody(messageId, prompt))) {
            is Post.Status -> when {
                reply.code in 200..299 -> AskStart.Started(directory)
                reply.code == 401 -> AskStart.Unauthorized
                // A gateway answered for the server: the message may or may not have arrived.
                reply.code == 502 || reply.code == 504 -> AskStart.EmptyLost(directory)
                else -> AskStart.EmptyRefused(directory, reply.code)
            }
            // The session is there; whether the message went is what the user is told, exactly.
            Post.NoReply -> AskStart.EmptyLost(directory)
            Post.NotSent -> AskStart.EmptyNotSent(directory)
        }
    }

    /** `Session.create`: only the client's id and the project's directory; the agent is the server's. */
    private fun createBody(id: String, directory: String): String = buildJsonObject {
        put("id", id)
        put("location", buildJsonObject { put("directory", directory) })
    }.toString()

    /** `Session.prompt`: only the client's message id and the typed text. */
    private fun promptBody(id: String, text: String): String = buildJsonObject {
        put("id", id)
        put("text", text)
    }.toString()

    /** A fresh idempotent id: the server's own prefix and a random suffix, never reused. */
    private fun newId(prefix: String): String =
        prefix + "_" + java.util.UUID.randomUUID().toString().replace("-", "")

    /**
     * One POST, once: https to the saved address, no redirects, the GETs' timeouts, the password
     * only in the header. A fixed-length body is written once, so the platform can't replay it.
     * The status is read and kept whatever happens to the body afterwards (folio-8-fix note 9):
     * the body is drained only to leave the connection clean, and nothing is parsed from it.
     *
     * A write that throws is [Post.NotSent] — DNS, refused, TLS: the server never saw a request
     * (brief folio-9b, so Ask can say "Couldn't reach OpenCode." and know nothing was created). A
     * write that lands with no status is [Post.NoReply]: it may or may not have arrived.
     */
    private fun post(path: String, body: String): Post {
        val bytes = body.toByteArray(Charsets.UTF_8)
        val conn = try {
            (URL(base + path).openConnection() as HttpURLConnection).apply {
                connectTimeout = CONNECT_MS
                readTimeout = READ_MS
                requestMethod = "POST"
                instanceFollowRedirects = false
                doOutput = true
                setFixedLengthStreamingMode(bytes.size)
                setRequestProperty("Authorization", auth)
                setRequestProperty("Accept", "application/json")
                setRequestProperty("Content-Type", "application/json")
            }
        } catch (e: Exception) {
            return Post.NotSent
        }
        try {
            // DNS, TCP and TLS first: a failure here means no request was ever written.
            conn.connect()
        } catch (e: Exception) {
            try {
                conn.disconnect()
            } catch (e: Exception) {
                // Nothing to do: nothing was written.
            }
            return Post.NotSent
        }
        try {
            conn.outputStream.use { it.write(bytes) }
        } catch (e: Exception) {
            // Connected, but the body may not have gone whole: the server may or may not have it.
            try {
                conn.disconnect()
            } catch (e: Exception) {
                // Nothing to do: the outcome is already NoReply.
            }
            return Post.NoReply
        }
        var status: Int? = null
        try {
            val code = conn.responseCode
            status = code
            // Drained on the live connection, after the status is kept; a failure here changes
            // nothing (drain never throws, and nothing is parsed from a reply body).
            drain(conn, code)
        } catch (e: Exception) {
            // The request was written and no status came back: it may or may not have arrived.
        } finally {
            try {
                conn.disconnect()
            } catch (e: Exception) {
                // Nothing to do: the status, if read, is already kept.
            }
        }
        val code = status ?: return Post.NoReply
        return Post.Status(code)
    }

    /** Reads what the server sent (capped) and throws it away; never changes an outcome. */
    private fun drain(conn: HttpURLConnection, code: Int) {
        val stream = try {
            if (code in 200..299) conn.inputStream else conn.errorStream
        } catch (e: Exception) {
            null
        } ?: return
        try {
            stream.use { input ->
                val buffer = ByteArray(8 * 1024)
                var total = 0
                while (total < MAX_BODY_BYTES) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    total += read
                }
            }
        } catch (e: Exception) {
            // The outcome is the status; nothing is parsed from a body.
        }
    }

    private suspend fun tick(knownAskTimes: Map<String, Long>, seen: Map<String, Long>, baselineMs: Long): SessionFetch {
        val index = reads
        reads++
        lastFail = null
        /** The settled ask timestamps (ask id → ms): the store's, plus this tick's settlements. */
        val askTimes = HashMap(knownAskTimes)
        /** Rule 1's child → parent edges this tick: null is a root, absent is unresolved. */
        val parents = HashMap<String, String?>()
        val gate = Semaphore(MAX_IN_FLIGHT)

        // Contract §3: the active map and the jobs on every tick. They come first because their ids
        // say whether this tick also needs the roots list.
        val (activeBody, jobDtos) = coroutineScope {
            val activeReply = async { fetchJson(ACTIVE, "active") }
            val jobReply = async { fetchJobs() }
            activeReply.await() to jobReply.await()
        }
        // Rule 9: only "running" counts; an unknown type is not running.
        val activeIds = activeBody.data.filterValues { it.type == RUNNING }.keys.toSet()
        val jobs = jobDtos
            .filter { it.status == null || it.status == RUNNING }
            .mapNotNull { job ->
                val parent = job.sessionID ?: return@mapNotNull null
                val child = job.childSessionID ?: return@mapNotNull null
                // The job map gives this edge without a GET.
                parents[child] = parent
                RunningJob(parent, child, job.time?.started)
            }

        val ids = LinkedHashSet<String>()
        ids += activeIds
        for (job in jobs) {
            ids += job.parentId
            ids += job.childId
        }
        if (lastIds != null && lastIds != ids) {
            // Another set of running sessions can bring new roots and new asks: read both again.
            rootsDue = true
            probesDue = true
        }
        lastIds = ids

        // Contract §3: the roots list on the first tick, when the ids changed and every 6th tick —
        // and again on the tick after one that didn't land, so a failed first read costs one GET
        // rather than a 30 s blind spell. The other ticks use the roots read before this one.
        val rows = LinkedHashMap<String, SessionRow>()
        val refreshRoots = rootsDue || index % ROOTS_EVERY == 0
        if (refreshRoots) {
            val fresh = LinkedHashMap<String, SessionRow>()
            val landed = fetchRoots()
            // A list that came back at the limit may have older sessions behind it (brief sh-1).
            rootsFull = landed.size >= ROOTS_LIMIT
            for (dto in landed) {
                dto.toRow()?.let { fresh[it.id] = it }
                parents[dto.id] = dto.parentID
                rememberDirectory(dto.id, dto.location?.directory)
            }
            // A failed read leaves the last list in place: nothing is swapped in half-read.
            rootRows.clear()
            rootRows.putAll(fresh)
            rows.putAll(fresh)
            rootsDue = false
            rootsReady = true
            // Brief ind-1b note 5: a todo entry only outlives its session until the next roots
            // refresh, and the cache stays small.
            todoCache.keys.retainAll(rootRows.keys)
            while (todoCache.size > TODO_CACHE_MAX) todoCache.remove(todoCache.keys.first())
        } else {
            if (!rootsReady) {
                // Contract §3: never a board off a roots list that hasn't been read since the start.
                lastFail = mapOf("call" to "roots", "type" to "no_roots")
                return SessionFetch(OpenCodeLink.Unreachable, null)
            }
            rows.putAll(rootRows)
            // Everything the roots list holds is a root.
            for (id in rootRows.keys) parents.putIfAbsent(id, null)
        }

        val seeds = LinkedHashSet<String>()
        seeds += activeIds
        for (job in jobs) {
            seeds += job.parentId
            seeds += job.childId
        }
        resolveParents(seeds.toList(), rows, parents, gate)

        // Brief ind-1: a running root's todo progress, read only on the probes' cadence and only
        // when its own `time.updated` moved since the last todo read, at most TODO_READS_MAX a pass,
        // under the same gate. The probes consume the reprobe flag below; the shared pass flag is
        // taken first so the two can't disagree.
        val probePass = probesDue || reprobe.get() || index % PROBES_EVERY == 0
        val runningRoots = seeds.mapNotNull { SessionRules.rootOf(it, parents) }.distinct().sorted()
        if (probePass) readTodos(runningRoots, rows, gate).forEach { (id, read) -> todoCache[id] = read }
        val todos = HashMap<String, TodoProgress>()
        for (id in runningRoots) todoCache[id]?.progress?.let { todos[id] = it }

        // Brief folio-7c: a known-pending id that is no longer running is gone — answered and
        // stopped, deleted, or its job ended — so it is forgotten before the probe list is built.
        // Every other known-pending id stays pending until a probe OF THAT ID finds no ask.
        pendingAsks.keys.retainAll(ids)
        // An ask nobody is waiting on any more has no timestamp to look up (brief sh-1f note 1).
        pendingLookups.keys.retainAll(pendingAsks.keys)

        // Contract §3: probe the working sessions and the roots they roll up to, at most 8 sessions,
        // at most 4 requests in flight, on the first and every 3rd tick — and again after a pass
        // that didn't land. Known-pending ids and the candidates (active ids, job children and
        // their roots, de-duplicated, ids with no resolved root skipped, sorted by id) each rotate
        // through their share of the slots (SessionRules.probePlan): 3 slots are always kept for
        // working sessions not known pending, so 8 or more pending asks can't hide a new one
        // (brief sh-1, behaviour 6). The request budget is the same: two GETs per asked session.
        val pendingFirst = pendingAsks.keys.sorted()
        val candidateSet = LinkedHashSet<String>()
        for (id in activeIds) if (SessionRules.rootOf(id, parents) != null) candidateSet += id
        for (job in jobs) if (SessionRules.rootOf(job.childId, parents) != null) candidateSet += job.childId
        for (id in seeds) {
            val root = SessionRules.rootOf(id, parents) ?: continue
            candidateSet += root
        }
        candidateSet.removeAll(pendingAsks.keys)
        val candidates = candidateSet.sorted()

        if (probePass) {
            // Consumed here, at the start of the pass: any request made during the probe stays
            // set for the next tick, so an answer's re-probe can't be lost by this one.
            reprobe.set(false)
            val plan = SessionRules.probePlan(
                pending = pendingFirst,
                candidates = candidates,
                pendingCursor = pendingProbeCursor,
                candidateCursor = probeCursor,
            )
            pendingProbeCursor = plan.pendingCursor
            probeCursor = plan.candidateCursor
            // One value per id, collected by awaitAll: the probes run in parallel, so nothing is
            // written into a shared map from inside them (a lost concurrent write here used to drop
            // a waiting session from the board). A timestamp owed from an earlier tick is looked up
            // here too, beside the probes and under the same gate (brief sh-1f note 1) — never on
            // the tick that first saw the ask, whose board goes out without it.
            val (answers, lookedUp) = coroutineScope {
                val probes = plan.ids.map { id ->
                    async {
                        val form = gate.withPermit { get("/api/session/$id/form", "form") }
                        val permission = gate.withPermit { get("/api/session/$id/permission", "permission") }
                        // Contract §3: a 401 anywhere stops the read, so it stops here too.
                        if (form is Reply.Unauthorized || permission is Reply.Unauthorized) throw AuthFailure()
                        id to askOf(form, permission)
                    }
                }
                val times = pendingLookups.map { (id, lookup) ->
                    async { id to toolCreated(id, lookup.tool, gate) }
                }
                probes.awaitAll() to times.awaitAll()
            }
            // A landed lookup replaces the provisional row time and settles the ask; one that found
            // nothing settles it on the row time it already shows (brief sh-1f notes 1 and 3).
            for ((id, created) in lookedUp) {
                val lookup = pendingLookups.remove(id) ?: continue
                if (attemptedLookups.size >= PARENT_CACHE_MAX) attemptedLookups.clear()
                attemptedLookups += lookup.askId
                val current = pendingAsks[id] ?: continue
                if (current.askId != lookup.askId) continue
                val settled = created?.takeIf { it > 0L } ?: current.sinceMs
                if (settled > 0L) askTimes[lookup.askId] = settled
                if (settled != current.sinceMs) pendingAsks[id] = current.copy(sinceMs = settled)
            }
            // Brief sh-1g note A: an asking session a job map named has no row in a roots read, and
            // its ticket would carry no time. Read that one session once, on this pass, beside the
            // probes and under the gate — only for a first sight whose time isn't already stored.
            val firstSight = answers.filter { (id, ask) ->
                ask != null && ask.askId.isNotEmpty() &&
                    (askTimes[ask.askId] ?: 0L) <= 0L &&
                    pendingAsks[id]?.askId != ask.askId &&
                    rows[id] == null
            }.map { it.first }
            val rowTimes = if (firstSight.isEmpty()) {
                emptyMap()
            } else {
                coroutineScope {
                    firstSight.map { id -> async { id to sessionUpdated(id, gate) } }.awaitAll().toMap()
                }
            }
            // Only the ids asked this tick are judged: one that had no ask is answered and
            // forgotten, and a known-pending id that didn't fit the pass was not asked, so it
            // keeps its pending state (a clear of the whole map here is what used to flicker).
            for ((id, ask) in answers) {
                val previous = pendingAsks[id]
                if (ask == null) {
                    pendingAsks.remove(id)
                    pendingLookups.remove(id)
                    continue
                }
                val sameAsk = previous != null && previous.askId == ask.askId
                // Brief sh-1f note 3: a time the store already settled is never looked up again.
                val known = askTimes[ask.askId]?.takeIf { it > 0L }
                val sinceMs = when {
                    known != null -> known
                    sameAsk -> previous.sinceMs
                    // Brief sh-1f note 2 and sh-1g note A: the asking session's own time, from its
                    // row in this read or the one read just for it — never its root's.
                    else -> rowTimes[id] ?: rowUpdated(id, rows)
                }
                if (ask.askId.isNotEmpty() && sinceMs > 0L && askTimes[ask.askId] != sinceMs) {
                    // Brief sh-1g note B: the first time resolved for an ask, the fallback included,
                    // is stored on the pass that first sees it; a deferred tool time may replace it
                    // once, in this process, and only then is it written again.
                    askTimes[ask.askId] = sinceMs
                }
                // Brief sh-1f note 1 and sh-1g note B: a question's own tool time is still owed on
                // a later pass, unless this ask id already has a time from the store.
                if (ask.kind == AskKind.Question && ask.tool != null && ask.askId.isNotEmpty() &&
                    ask.askId !in attemptedLookups && ask.askId !in knownAskTimes
                ) {
                    pendingLookups[id] = AskLookup(ask.askId, ask.tool)
                }
                pendingAsks[id] = PendingAsk(
                    kind = ask.kind,
                    headline = if (sameAsk && previous?.kind == ask.kind) {
                        ask.headline ?: previous?.headline
                    } else {
                        // Brief sh-1f note 5b: a headline never carries to another ask or kind.
                        ask.headline
                    },
                    sinceMs = sinceMs,
                    askId = ask.askId,
                    count = ask.count,
                )
            }
            probesDue = false
        }
        // Every known-pending id, probed this tick or not: skipping a probe keeps a waiting
        // question on the board rather than dropping it for a tick.
        val pending = HashMap(pendingAsks)
        val nowMs = System.currentTimeMillis()
        // Brief sh-1f note 3: the settled times are kept by the store, pruned to asks still pending
        // or younger than a day, and handed back only when they differ from what it already has.
        val pendingAskIds = pendingAsks.values.mapTo(HashSet()) { it.askId }
        val stored = askTimes.filter { (askId, ms) ->
            askId.isNotEmpty() && ms > 0L &&
                (askId in pendingAskIds || SessionRules.ageMs(nowMs, ms) < SessionRules.SEEN_KEEP_MS)
        }
        if (refreshRoots) queueFrontRoots(nowMs)
        if (pendingFrontRoots.isNotEmpty() || retryFrontRoots.isNotEmpty() || frontTasks.isNotEmpty()) {
            withTimeoutOrNull(FRONT_TASK_DEADLINE_MS) { readFrontTasks(index) }
        }
        val board = SessionRules.board(
            rows = rows,
            activeIds = activeIds,
            jobs = jobs,
            parents = parents,
            pending = pending,
            nowMs = nowMs,
            fetchedAtElapsedMs = SystemClock.elapsedRealtime(),
            rootsFull = rootsFull,
            todos = todos,
            frontTasks = frontTasks.filterKeys { it !in retryFrontRoots }.values
                .flatten().map { read ->
                    if (read.readStamp == read.stamp) read.task
                    else (read.lastGoodTask ?: read.task).copy(awaitingSignal = true)
                },
            seen = seen,
            baselineMs = baselineMs,
        )
        return SessionFetch(
            OpenCodeLink.Ok,
            board,
            askTimes = if (stored == knownAskTimes) null else stored,
        )
    }

    private fun queueFrontRoots(nowMs: Long) {
        val selected = rootRows.values.asSequence()
            .filter { it.agent == "front" && it.parentId == null && it.updatedMs > 0 &&
                nowMs - it.updatedMs < FRONT_ROOT_WINDOW_MS }
            .sortedByDescending { it.updatedMs }
            .take(FRONT_ROOTS_MAX)
            .map { it.id }.toSet()
        frontTasks.keys.retainAll(selected)
        retryFrontRoots.retainAll(selected)
        pendingFrontRoots.retainAll(selected)
        pendingFrontRoots.addAll(selected - retryFrontRoots)
    }

    private suspend fun readFrontTasks(tickIndex: Int) {
        var remaining = FRONT_TASK_GETS_MAX - readFrontText(tickIndex, FRONT_TASK_GETS_MAX)
        val retries = retryFrontRoots.toList()
        for (rootId in pendingFrontRoots.toList().take(remaining)) {
            remaining--
            readFrontChildren(rootId)
        }

        remaining -= readFrontText(tickIndex, remaining)
        for (rootId in retries.take(remaining)) readFrontChildren(rootId)
    }

    private suspend fun readFrontText(tickIndex: Int, budget: Int): Int {
        val unread = frontTasks.values.flatten()
            .filter { it.readStamp != it.stamp && it.lastAttempt != tickIndex }
            .sortedWith(compareBy<FrontTaskRead> { it.lastAttempt }.thenBy { it.stamp })
            .take(budget)
        for (read in unread) {
            val task = read.task
            val attempted = read.copy(lastAttempt = tickIndex)
            saveFrontTask(attempted)
            val messages = readTaskRows("/api/session/${task.id}/message?$LAST_ASSISTANT") ?: continue
            saveFrontTask(attempted.copy(
                readStamp = read.stamp,
                task = task.copy(signal = PeekText.lastSaidSignal(parseMessageRows(messages))),
                lastGoodTask = null,
            ))
        }
        return unread.size
    }

    private suspend fun readFrontChildren(rootId: String) {
        pendingFrontRoots.remove(rootId)
        // Queue behind pending text even if cancellation interrupts the GET.
        retryFrontRoots.remove(rootId)
        retryFrontRoots.add(rootId)
        val children = readTaskRows("/api/session?parentID=$rootId&order=desc") ?: return
        val byId = frontTasks[rootId].orEmpty().associateBy { it.task.id }
        frontTasks[rootId] = parseSessionRows(children).asSequence()
            .filter { it.parentID == rootId && (it.time?.archived ?: 0L) <= 0L &&
                (it.agent == "ultra" || it.title.orEmpty().endsWith(ULTRA_TITLE_SUFFIX)) }
            .distinctBy { it.id }
            .sortedByDescending { it.time?.updated ?: 0L }
            .take(FRONT_TASKS_MAX)
            .map { child -> frontTask(rootId, child, byId[child.id]) }
            .toList()
        retryFrontRoots.remove(rootId)
    }

    private fun saveFrontTask(read: FrontTaskRead) {
        val task = read.task
        frontTasks[task.rootId] = frontTasks.getValue(task.rootId).map { if (it.task.id == task.id) read else it }
    }

    private fun frontTask(rootId: String, child: SessionDto, previous: FrontTaskRead?): FrontTaskRead {
        val updated = child.time?.updated ?: 0L
        val stamp = child.time?.idle ?: updated
        return FrontTaskRead(
            stamp = stamp,
            readStamp = previous?.readStamp,
            lastAttempt = previous?.takeIf { it.stamp == stamp }?.lastAttempt,
            lastGoodTask = previous?.let { if (it.readStamp == it.stamp) it.task else it.lastGoodTask },
            task = FrontTask(
                id = child.id,
                rootId = rootId,
                title = child.title.orEmpty().removeSuffix(ULTRA_TITLE_SUFFIX),
                outcome = child.outcome,
                busyMs = child.time?.busy,
                idleMs = child.time?.idle,
                updatedMs = updated,
                costUsd = child.cost,
                tokensTotal = child.tokens?.total(),
                signal = if (previous?.readStamp == stamp) previous.task.signal else SessionSignal.None,
                viewedMs = child.time?.viewed,
            ),
        )
    }

    /** Cancellable HTTP: a socket stalled in a body read cannot hold the tick past its budget. */
    private suspend fun readTaskRows(path: String): JsonArray? = suspendCancellableCoroutine { continuation ->
        val request = try {
            Request.Builder().url(base + path)
                .header("Authorization", auth)
                .header("Accept", "application/json")
                .build()
        } catch (e: IllegalArgumentException) {
            continuation.resume(null)
            return@suspendCancellableCoroutine
        }
        val call = taskHttp.newCall(request)
        continuation.invokeOnCancellation { call.cancel() }
        if (continuation.isActive) call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) = continuation.resume(null)

            override fun onResponse(call: Call, response: Response) {
                val rows = try {
                    response.use {
                        val source = it.body.source()
                        if (!it.isSuccessful || source.request(MAX_BODY_BYTES.toLong() + 1)) null
                        else (json.parseToJsonElement(source.readUtf8()) as? JsonObject)?.get("data") as? JsonArray
                    }
                } catch (e: IOException) {
                    null
                } catch (e: IllegalArgumentException) {
                    null
                }
                continuation.resume(rows)
            }
        })
    }

    /**
     * Rule 1's fallback: the job map knows some parents, this client's cache the ones it looked up
     * before, a `GET /api/session/<id>` the rest — at most [PARENT_GETS_MAX] this tick, under the
     * read gate. A refused read stops the tick; unknown, gone, looped or too-deep ids stay out of
     * [parents], so the board drops them rather than guessing.
     */
    private suspend fun resolveParents(
        ids: List<String>,
        rows: MutableMap<String, SessionRow>,
        parents: MutableMap<String, String?>,
        gate: Semaphore,
    ) {
        for (id in ids) recall(id, parents)
        var frontier = ids.distinct().filter { it !in parents }
        var issued = 0
        var hops = 0
        while (frontier.isNotEmpty() && hops < SessionRules.MAX_HOPS && issued < PARENT_GETS_MAX) {
            currentCoroutineContext().ensureActive()
            val batch = frontier.take(PARENT_GETS_MAX - issued)
            issued += batch.size
            val replies = coroutineScope {
                batch.map { id -> async { gate.withPermit { get("/api/session/$id", "session") } } }.awaitAll()
            }
            val next = LinkedHashSet<String>()
            for (index in batch.indices) {
                when (val reply = replies[index]) {
                    is Reply.Body -> {
                        val dto = parseSession(reply.text) ?: continue
                        if (dto.id.isEmpty()) continue
                        parents[dto.id] = dto.parentID
                        remember(dto.id, dto.parentID)
                        rememberDirectory(dto.id, dto.location?.directory)
                        dto.toRow()?.let { rows[it.id] = it }
                        val parent = dto.parentID
                        if (parent != null) {
                            // A parent looked up before needs no second GET.
                            recall(parent, parents)
                            if (parent !in parents) next += parent
                        }
                    }
                    Reply.Unauthorized -> throw AuthFailure()
                    // A 404 is an id still in the active map but gone: dropped, and never cached (contract §1).
                    Reply.Gone, Reply.Failed, Reply.TooLarge -> Unit
                }
            }
            frontier = next.toList()
            hops++
        }
    }

    /** Copies whatever this client already knows about [id] into this tick's [parents]. */
    private fun recall(id: String, parents: MutableMap<String, String?>) {
        if (id !in parents && parentCache.containsKey(id)) parents[id] = parentCache[id]
    }

    /** Successful lookups only, bounded; past the bound it starts over. */
    private fun remember(id: String, parent: String?) {
        if (parentCache.size >= PARENT_CACHE_MAX) parentCache.clear()
        parentCache[id] = parent
    }

    /** Where a row said the session lives, kept for the peek's project line. Empty is not kept. */
    private fun rememberDirectory(id: String, directory: String?) {
        val path = directory?.trim().orEmpty()
        if (path.isEmpty()) return
        if (directoryCache.size >= PARENT_CACHE_MAX) directoryCache.clear()
        directoryCache[id] = path
    }

    private suspend fun get(path: String, label: String, maxBytes: Int = MAX_BODY_BYTES): Reply =
        request(path, label, boardTick = true, maxBytes = maxBytes)

    /**
     * A peek's GET: the same request, timeouts and auth, but nothing of the board tick's state is
     * written — no `lastFail`, no caches, no schedule flags (brief folio-7-fix note 1). The client
     * is then safe to read from the card beside the poll: `base` and the auth header never change,
     * the parent cache and schedule flags belong to the board tick alone, and the directory cache
     * the card reads is a [ConcurrentHashMap].
     */
    private suspend fun getQuiet(path: String, label: String): Reply = request(path, label, boardTick = false)

    private suspend fun request(
        path: String,
        label: String,
        boardTick: Boolean,
        maxBytes: Int = MAX_BODY_BYTES,
    ): Reply {
        // A cancelled read stops at the next request, not after the whole tick.
        currentCoroutineContext().ensureActive()
        return try {
            withContext(Dispatchers.IO) {
                val conn = open(path)
                try {
                    when (val status = conn.responseCode) {
                        in 200..299 -> readBody(conn, label, boardTick, maxBytes)
                        401 -> Reply.Unauthorized
                        404 -> Reply.Gone
                        else -> {
                            // Kept for the one event [noteLink] may send, never sent from here: a
                            // 5 s poll would report a dead server every few seconds.
                            if (boardTick) lastFail = mapOf("call" to label, "http_status" to status.toString())
                            Reply.Failed
                        }
                    }
                } finally {
                    conn.disconnect()
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (boardTick) lastFail = mapOf("call" to label, "type" to e.javaClass.simpleName)
            Reply.Failed
        }
    }

    /** A body past [maxBytes] isn't a session list: nothing is parsed from it. */
    private fun readBody(conn: HttpURLConnection, label: String, boardTick: Boolean, maxBytes: Int): Reply {
        val out = ByteArrayOutputStream()
        conn.inputStream.use { stream ->
            val buffer = ByteArray(16 * 1024)
            while (true) {
                val read = stream.read(buffer)
                if (read < 0) break
                out.write(buffer, 0, read)
                if (out.size() > maxBytes) {
                    if (boardTick) lastFail = mapOf("call" to label, "type" to "body_too_large")
                    return Reply.TooLarge
                }
            }
        }
        return Reply.Body(out.toString(Charsets.UTF_8.name()))
    }

    private fun open(path: String): HttpURLConnection =
        (URL(base + path).openConnection() as HttpURLConnection).apply {
            connectTimeout = CONNECT_MS
            readTimeout = READ_MS
            requestMethod = "GET"
            // A proxy's login redirect must read as a failure, never be parsed as a session.
            instanceFollowRedirects = false
            setRequestProperty("Authorization", auth)
            setRequestProperty("Accept", "application/json")
        }

    private suspend fun fetchJson(path: String, label: String): ActiveResponse =
        when (val reply = get(path, label)) {
            is Reply.Body -> try {
                json.decodeFromString<ActiveResponse>(reply.text)
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                throw ReadFailure()
            }
            Reply.Unauthorized -> throw AuthFailure()
            else -> throw ReadFailure()
        }

    private suspend fun fetchRoots(): List<SessionDto> =
        when (val reply = get(ROOTS, "roots")) {
            is Reply.Body -> parseSessions(reply.text)
            Reply.Unauthorized -> throw AuthFailure()
            else -> throw ReadFailure()
        }

    private suspend fun fetchJobs(): List<JobDto> =
        when (val reply = get(JOBS, "jobs")) {
            is Reply.Body -> parseJobs(reply.text)
            Reply.Unauthorized -> throw AuthFailure()
            else -> throw ReadFailure()
        }

    private fun parseSession(body: String): SessionDto? = try {
        json.decodeFromString<SessionResponse>(body).data
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        null
    }

    /** One bad row (an explicit null, a wrong type) is dropped; the rest of the list is kept. */
    private fun parseSessions(body: String): List<SessionDto> = parseSessionRows(rowsOf(body))

    private fun parseSessionRows(rows: List<JsonElement>): List<SessionDto> =
        rows.mapNotNull { row ->
            runCatching { json.decodeFromString<SessionDto>(row.toString()) }
                .getOrNull()
                ?.takeIf { it.id.isNotEmpty() }
        }

    /** As [parseSessions]: a job that doesn't decode is dropped, the others are read. */
    private fun parseJobs(body: String): List<JobDto> =
        rowsOf(body).mapNotNull { row -> runCatching { json.decodeFromString<JobDto>(row.toString()) }.getOrNull() }

    /**
     * A peek's three reads, element by element (brief folio-7-fix note 3): a part whose text is an
     * object, options given as plain strings, resources given as objects — none of them drops the
     * row. A value that isn't a string is read by `path`/`label`/`value`/`text` when it has one,
     * else that element is skipped and the rest of the row is kept. Nothing here throws.
     */
    private fun parseMessages(body: String): List<PeekMessage> = parseMessageRows(rowsOf(body))

    private fun parseMessageRows(rows: List<JsonElement>): List<PeekMessage> =
        rows.mapNotNull { row ->
            val message = row as? JsonObject ?: return@mapNotNull null
            val parts = (message["content"] as? JsonArray).orEmpty().mapNotNull { element ->
                val part = element as? JsonObject ?: return@mapNotNull null
                PeekPart(type = part.string("type").orEmpty(), text = part["text"].peekText().orEmpty())
            }
            PeekMessage(message.string("type").orEmpty(), parts)
        }

    /**
     * One question form (briefs folio-8, folio-8-fix notes 9/11 and folio-8b notes 6/9): what the
     * card shows, and whether it can be answered. A row is drawn whatever its id, so a form 2.5.6
     * showed is still shown. Hidden fields are removed BEFORE the field cap, so a run of them can't
     * push a visible field off the card. A form with a hidden or over-cap field, a non-object field,
     * or any shape the card can't answer faithfully marks the ask not intact: its text shows, its
     * controls don't.
     */
    private fun parseForms(body: String, sessionId: String): List<PeekAsk> =
        rowsOf(body).mapNotNull { row ->
            val form = row as? JsonObject ?: return@mapNotNull null
            val id = form.string("id").orEmpty()
            val rowsElement = form["fields"]
            var intact = rowsElement == null || rowsElement is JsonNull || rowsElement is JsonArray
            val rows = (rowsElement as? JsonArray).orEmpty()
            val visible = ArrayList<JsonObject>(rows.size)
            for (element in rows) {
                val field = element as? JsonObject
                when {
                    field == null -> intact = false
                    // Hidden fields are never shown (2.5.6's rule) and don't count against the cap.
                    field.bool("hidden") -> intact = false
                    else -> visible += field
                }
            }
            if (visible.size > MAX_PEEK_FIELDS) intact = false
            val fields = visible.take(MAX_PEEK_FIELDS).map { it.toPeekField() }
            PeekAsk(
                kind = PeekAskKind.Question,
                title = form.string("title")?.trim().orEmpty().ifEmpty { "Question" },
                fields = fields,
                id = id,
                sessionId = form.string("sessionID").orEmpty().ifEmpty { sessionId },
                intact = intact,
            )
        }

    /**
     * One pending permission (briefs folio-8b note 5 and folio-8c note 2): the action, every
     * resource and the message exactly as the card shows them, and whether the request arrived
     * whole. `resources` is required to be an array; missing, JSON null or any other shape is a
     * loss, while an empty array is a request that really has none. A resource that isn't a plain
     * string, a missing action and a non-string message are shown as far as they can be but mark
     * the ask not intact, so it can be denied (its id is there) and never approved blind. The
     * action and message are kept untrimmed, so what is displayed is what is hashed.
     */
    private fun parsePermissions(body: String, sessionId: String): List<PeekAsk> =
        rowsOf(body).mapNotNull { row ->
            val permission = row as? JsonObject ?: return@mapNotNull null
            val id = permission.string("id").orEmpty()
            var intact = true
            // Show the action as far as it can be read, but only a plain string may be approved.
            val actionStrict = permission.strictString("action")
            val action = actionStrict ?: permission.string("action").orEmpty()
            if (actionStrict.isNullOrEmpty()) intact = false
            val resources = ArrayList<String>()
            when (val resourcesElement = permission["resources"]) {
                // The spec requires resources; only an array (empty or not) is whole.
                null, is JsonNull -> intact = false
                is JsonArray -> for (element in resourcesElement) {
                    if (element is JsonPrimitive && element.isString) {
                        val text = element.content
                        if (text.isNotBlank()) resources += text else intact = false
                    } else {
                        // Anything but a plain string is a loss; show what can still be read.
                        intact = false
                        element.peekText()?.let { resources += it }
                    }
                }
                else -> {
                    intact = false
                    (resourcesElement as? JsonPrimitive)?.takeIf { it !is JsonNull }?.content
                        ?.takeIf { it.isNotBlank() }?.let { resources += it }
                }
            }
            val message = when (val messageElement = permission["message"]) {
                null, is JsonNull -> ""
                is JsonPrimitive -> {
                    if (!messageElement.isString) intact = false
                    messageElement.content
                }
                else -> {
                    intact = false
                    messageElement.peekText().orEmpty()
                }
            }
            PeekAsk(
                kind = PeekAskKind.Permission,
                title = action.ifEmpty { "Permission" },
                resources = resources,
                message = message,
                id = id,
                sessionId = permission.string("sessionID").orEmpty().ifEmpty { sessionId },
                intact = intact,
            )
        }

    /**
     * One question field, shown as 2.5.6 showed it and marked [PeekField.supported] only when it is
     * one of the three shapes the card answers (folio-8-fix note 7, folio-8b note 6, folio-8g): a
     * string (options, `custom` or free text), a multiselect with valid options, or a boolean.
     * `when` or `options` present but not an array, a `type` that isn't a string, a `key` that isn't
     * a non-empty string, a `required` that isn't a JSON boolean, a malformed option,
     * `format`/`pattern`, any min/max constraint, or a numeric or external field makes it
     * unsupported. Absent means the key is missing or JSON null.
     */
    private fun JsonObject.toPeekField(): PeekField {
        val key = strictString("key").orEmpty()
        val title = string("title")?.trim().orEmpty().ifEmpty { key }
        val description = string("description")?.trim().orEmpty()
        // The raw tri-state (folio-8g): JSON true -> true, false -> false, absent/null -> null.
        // Anything present but not a JSON boolean is a malformed shape, so the form is read-only.
        val requiredElement = this["required"]
        val requiredPresent = requiredElement != null && requiredElement !is JsonNull
        val required = (requiredElement as? JsonPrimitive)
            ?.takeIf { it !is JsonNull && !it.isString }
            ?.booleanOrNull
        val requiredMalformed = requiredPresent && required == null
        val custom = bool("custom")
        val whenElement = this["when"]
        val whenPresent = whenElement != null && whenElement !is JsonNull
        val whenMalformed = whenPresent && whenElement !is JsonArray
        val conditional = whenPresent && (whenElement as? JsonArray)?.isNotEmpty() == true
        val constrained = CONSTRAINTS.any { has(it) }
        val (options, optionsValid) = optionRows(this["options"])
        val type = when (val typeElement = this["type"]) {
            null, is JsonNull -> null
            is JsonPrimitive -> if (typeElement.isString) {
                when (typeElement.content) {
                    "string" -> PeekFieldType.Text
                    "multiselect" -> PeekFieldType.Multiselect
                    "boolean" -> PeekFieldType.Boolean
                    else -> null
                }
            } else {
                null
            }
            else -> null
        }
        val supported = key.isNotEmpty() && !whenMalformed && !conditional && !constrained && !requiredMalformed &&
            optionsValid &&
            when (type) {
                // A numeric or external field, or any type not understood: shown, not answered.
                null -> false
                PeekFieldType.Text -> true
                PeekFieldType.Multiselect -> options.isNotEmpty()
                PeekFieldType.Boolean -> options.isEmpty()
            }
        return PeekField(
            key = key,
            title = title,
            description = description,
            type = type ?: PeekFieldType.Text,
            required = required,
            options = options,
            custom = custom,
            supported = supported,
        )
    }

    /**
     * The options as shown (folio-8b notes 6 and 9): an object's `value` byte for byte and its
     * `label`; a value with no label is shown by its value (2.5.6 did) and makes the field
     * unsupported. `options` present but not an array, a non-string value or label, or a bare
     * primitive option is unsupported too. An absent or null `options` is no options.
     */
    private fun optionRows(element: JsonElement?): Pair<List<PeekOption>, Boolean> {
        if (element == null || element is JsonNull) return emptyList<PeekOption>() to true
        val array = element as? JsonArray ?: return emptyList<PeekOption>() to false
        var valid = true
        val options = ArrayList<PeekOption>(array.size)
        for (row in array) {
            when (row) {
                is JsonObject -> {
                    val valueStrict = row.strictString("value")
                    val labelStrict = row.strictString("label")
                    // Lenient reads are for display only: an odd shape still shows what it can.
                    val value = valueStrict ?: row.string("value")
                    val label = labelStrict ?: row.string("label")
                    if (valueStrict.isNullOrEmpty() || labelStrict.isNullOrBlank()) valid = false
                    // A value with no label is shown by its value, and the form is read-only.
                    val shown = label?.takeIf { it.isNotBlank() } ?: value
                    if (!shown.isNullOrBlank()) options += PeekOption(value.orEmpty(), shown)
                }
                is JsonNull -> valid = false
                is JsonPrimitive -> {
                    valid = false
                    if (row.content.isNotBlank()) options += PeekOption("", row.content)
                }
                else -> valid = false
            }
        }
        return options to valid
    }

    /** A string where a string is expected; an object by `path`, `label`, `value` or `text`; else none. */
    private fun JsonElement?.peekText(): String? = when (this) {
        is JsonPrimitive -> if (this is JsonNull) null else content.takeIf { it.isNotBlank() }
        is JsonObject -> {
            val obj: JsonObject = this
            listOf("path", "label", "value", "text").firstNotNullOfOrNull { key -> obj.string(key)?.takeIf { it.isNotBlank() } }
        }
        else -> null
    }

    /** A string field of a JSON object, and nothing for a null or a non-string primitive. */
    private fun JsonObject.string(key: String): String? =
        ((this[key] as? JsonPrimitive)?.takeIf { it !is JsonNull })?.content

    /** A field that is only a real JSON string: null for a number, boolean, object or JSON null. */
    private fun JsonObject.strictString(key: String): String? =
        (this[key] as? JsonPrimitive)?.takeIf { it !is JsonNull && it.isString }?.content

    /** A boolean field; anything else, including a string, is false. */
    private fun JsonObject.bool(key: String): Boolean =
        (this[key] as? JsonPrimitive)?.let { if (it is JsonNull) null else it.booleanOrNull } == true

    /** True when the key is there and isn't JSON null. */
    private fun JsonObject.has(key: String): Boolean = this[key].let { it != null && it !is JsonNull }

    private fun rowsOf(body: String): List<JsonElement> = try {
        json.decodeFromString<RowsResponse>(body).data
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        throw ReadFailure()
    }

    private sealed interface Reply {
        class Body(val text: String) : Reply
        data object Unauthorized : Reply
        /** 404: the id is gone. */
        data object Gone : Reply
        /** Response exceeded the read's byte cap. */
        data object TooLarge : Reply
        data object Failed : Reply
    }

    /**
     * One POST's outcome: a status; no reply (the request was written and it may have arrived); or
     * not sent at all (it never left the phone, so nothing was created).
     */
    private sealed interface Post {
        data class Status(val code: Int) : Post
        data object NoReply : Post
        data object NotSent : Post
    }

    /** A wrong or changed password. Never holds one. */
    private class AuthFailure : Exception()

    /** A read or a parse that didn't land. */
    private class ReadFailure : Exception()

    /**
     * What one session is asking, as the probe needs it (brief sh-1, behaviour 5): the form first
     * (a question), else the permission. Unreadable JSON is no ask, exactly as the old
     * is-there-one read was. Nothing here keeps a resource, a command or a message.
     */
    private fun askOf(form: Reply, permission: Reply): AskSummary? =
        form.formAsk() ?: permission.permissionAsk()

    private fun Reply.formAsk(): AskSummary? = when (this) {
        is Reply.Body -> runCatching { parseFormAsk(text) }.getOrNull()
        else -> null
    }

    private fun Reply.permissionAsk(): AskSummary? = when (this) {
        is Reply.Body -> runCatching { parsePermissionAsk(text) }.getOrNull()
        else -> null
    }

    /**
     * One question form's headline and count: the first shown question's header, else the form's
     * own title; the number of shown (not hidden) questions. Its metadata names the tool part that
     * raised it, whose `time.created` is the ask's own timestamp (amendment 1).
     */
    private fun parseFormAsk(body: String): AskSummary? {
        val form = rowsOf(body).firstOrNull() as? JsonObject ?: return null
        val fields = (form["fields"] as? JsonArray).orEmpty()
            .mapNotNull { it as? JsonObject }
            .filterNot { it.bool("hidden") }
        // Brief sh-1f note 5a: the first question's own header, else the form's title. A field with
        // only a key (`q0`) is not a headline.
        val header = fields.firstOrNull()?.string("title")?.trim()?.takeIf { it.isNotEmpty() }
        val headline = header ?: form.string("title")
        val toolPart = (form["metadata"] as? JsonObject)
            ?.get("tool")
            ?.let { it as? JsonObject }
        val tool = toolPart?.strictString("id")?.takeIf { it.isNotEmpty() }?.let { partId ->
            ToolRef(messageId = toolPart.strictString("messageID").orEmpty(), partId = partId)
        }
        return AskSummary(
            kind = AskKind.Question,
            headline = capHeadline(headline),
            askId = form.strictString("id").orEmpty(),
            count = fields.size,
            tool = tool,
        )
    }

    /** The permission's action alone: never its resources or message (brief sh-1, behaviour 5). */
    private fun parsePermissionAsk(body: String): AskSummary? {
        val request = rowsOf(body).firstOrNull() as? JsonObject ?: return null
        return AskSummary(
            kind = AskKind.Permission,
            headline = capHeadline(request.string("action")),
            askId = request.strictString("id").orEmpty(),
            count = 0,
        )
    }

    /**
     * The tool part's `time.created` from the session's newest assistant message, or null (brief
     * sh-1 amendment 1, sh-1f notes 1 and 4): one GET, never a page, beside the probes and under
     * the same gate. A 401 here is a 401 like any other, so the read stops as it does elsewhere.
     */
    private suspend fun toolCreated(sessionId: String, tool: ToolRef, gate: Semaphore): Long? {
        val reply = gate.withPermit { get("/api/session/$sessionId/message?$LAST_ASSISTANT", "message") }
        return when (reply) {
            is Reply.Body -> runCatching { toolPartCreated(reply.text, tool) }.getOrNull()
            Reply.Unauthorized -> throw AuthFailure()
            else -> null
        }
    }

    private fun toolPartCreated(body: String, tool: ToolRef): Long? {
        for (element in rowsOf(body)) {
            val message = element as? JsonObject ?: continue
            if (message.string("type") != "assistant") continue
            if (tool.messageId.isNotEmpty() && message.strictString("id") != tool.messageId) continue
            for (part in (message["content"] as? JsonArray).orEmpty()) {
                val toolPart = part as? JsonObject ?: continue
                if (toolPart.string("type") != "tool") continue
                if (toolPart.strictString("id") != tool.partId) continue
                val created = ((toolPart["time"] as? JsonObject)?.get("created") as? JsonPrimitive)
                    ?.longOrNull
                if (created != null && created > 0L) return created
            }
        }
        return null
    }

    /**
     * The todo reads one pass owes (brief ind-1): the running [roots] whose `time.updated` moved
     * since their last todo read, from [rows] this tick, at most [TODO_READS_MAX], starting where
     * the last pass stopped so a busy tree can't starve a quiet one. Runs beside the probes, under
     * the same [gate]. Each id maps to what to keep for it; a root with no row or no time is left
     * for a later pass.
     */
    private suspend fun readTodos(
        roots: List<String>,
        rows: Map<String, SessionRow>,
        gate: Semaphore,
    ): Map<String, TodoRead> {
        val stale = roots.filter { id ->
            val updated = rows[id]?.updatedMs ?: return@filter false
            updated > 0L && todoCache[id]?.updatedMs != updated
        }
        if (stale.isEmpty()) return emptyMap()
        val size = stale.size
        val from = ((todoCursor % size) + size) % size
        val picks = (0 until minOf(TODO_READS_MAX, size)).map { stale[(from + it) % size] }
        todoCursor = (from + picks.size) % size
        val results = coroutineScope {
            picks.map { id -> async { id to readTodoProgress(id, gate) } }.awaitAll()
        }
        // Only a landed answer is cached; a cap hit or a read failure stays cold so the next due
        // probe tick tries again (brief ind-1b note 4).
        val out = HashMap<String, TodoRead>()
        for ((id, outcome) in results) {
            if (outcome is TodoOutcome.Found) out[id] = TodoRead(rows.getValue(id).updatedMs, outcome.progress)
        }
        return out
    }

    /**
     * One running root's newest completed `todowrite` (brief ind-1, ind-1b notes 2–4). The first
     * read is a small page, `type=assistant&limit=5&order=desc`; if the newest completed call isn't
     * in it, the same page at `limit=20` is read once with a 4 MiB cap, so a large tool output
     * can't make the whole page unreadable. A 401 stops the read as any other does. A body cap hit
     * or a failed read is [TodoOutcome.Retry] (nothing cached); a page with no completed call is a
     * landed "no todos" answer. Nothing here throws but cancellation.
     */
    private suspend fun readTodoProgress(sessionId: String, gate: Semaphore): TodoOutcome {
        val first = todoPage(sessionId, TODO_FIRST_LIMIT, MAX_BODY_BYTES, gate)
        when (first) {
            is Reply.Unauthorized -> throw AuthFailure()
            is Reply.Body -> {
                val part = runCatching { newestTodowrite(first.text) }.getOrNull()
                if (part != null) {
                    return TodoOutcome.Found(runCatching { todoProgressOf(part) }.getOrNull())
                }
            }
            // A 5-message page exceeding 1 MiB falls through to the 4 MiB page instead of failing.
            Reply.TooLarge -> Unit
            else -> return TodoOutcome.Retry
        }
        val second = todoPage(sessionId, TODO_LARGE_LIMIT, TODO_BODY_BYTES, gate)
        return when (second) {
            is Reply.Unauthorized -> throw AuthFailure()
            is Reply.Body -> {
                val parsed = runCatching { newestTodowrite(second.text) }
                if (parsed.isFailure) return TodoOutcome.Retry
                val part = parsed.getOrNull() ?: return TodoOutcome.Found(null)
                TodoOutcome.Found(runCatching { todoProgressOf(part) }.getOrNull())
            }
            else -> TodoOutcome.Retry
        }
    }

    private suspend fun todoPage(sessionId: String, limit: Int, maxBytes: Int, gate: Semaphore): Reply =
        gate.withPermit { get("/api/session/$sessionId/message?$TODO_MESSAGES&limit=$limit", "message", maxBytes) }

    /**
     * The newest completed `todowrite` tool part in a newest-first message page (brief ind-1b note
     * 2): ordering applies between messages, not inside one, where parts run oldest to newest — so
     * the part is chosen by its own time (`time.completed`, then `ran`, then `created`; the state's
     * time is the fallback), with its position in the page as the tie-break. Null when the page has
     * none.
     */
    private fun newestTodowrite(body: String): JsonObject? {
        var best: JsonObject? = null
        var bestTime = Long.MIN_VALUE
        var bestMessage = Long.MAX_VALUE
        var bestOrder = -1L
        var messageAt = 0L
        for (element in rowsOf(body)) {
            val messageIndex = messageAt++
            val message = element as? JsonObject ?: continue
            if (message.string("type") != "assistant") continue
            var partAt = 0L
            for (part in (message["content"] as? JsonArray).orEmpty()) {
                val order = partAt++
                val tool = part as? JsonObject ?: continue
                if (tool.string("type") != "tool") continue
                if (tool.string("name") != "todowrite") continue
                val state = tool["state"] as? JsonObject ?: continue
                if (state.string("status") != "completed") continue
                val time = toolTimeMs(tool, state) ?: Long.MIN_VALUE
                // Time decides across messages; without one, the newest message (lowest index)
                // wins, then the later part inside it — parts run oldest to newest (note 2).
                val better = best == null || time > bestTime ||
                    (time == bestTime && (messageIndex < bestMessage ||
                        (messageIndex == bestMessage && order > bestOrder)))
                if (better) {
                    best = tool
                    bestTime = time
                    bestMessage = messageIndex
                    bestOrder = order
                }
            }
        }
        return best
    }

    /** A tool part's own time: its `time.completed`/`ran`/`created`, else its state's time. */
    private fun toolTimeMs(tool: JsonObject, state: JsonObject): Long? {
        val partTime = tool["time"] as? JsonObject
        val fromPart = listOf("completed", "ran", "created").firstNotNullOfOrNull { key ->
            (partTime?.get(key) as? JsonPrimitive)?.longOrNull
        }
        if (fromPart != null) return fromPart
        val stateTime = state["time"] as? JsonObject
        return listOf("end", "completed", "created").firstNotNullOfOrNull { key ->
            (stateTime?.get(key) as? JsonPrimitive)?.longOrNull
        }
    }

    /**
     * One completed `todowrite`'s progress (brief ind-1, ind-1b note 3): [TodoProgress.done] counts
     * `completed`, [TodoProgress.total] counts every status but `cancelled`. A malformed newest call
     * — a `todos` that isn't an array, an element that isn't an object or has no known status — is
     * null for the session, never an older list; an empty or all-cancelled list (total 0) is null
     * too. Nothing here throws.
     */
    private fun todoProgressOf(tool: JsonObject): TodoProgress? {
        val state = tool["state"] as? JsonObject ?: return null
        val input = state["input"] as? JsonObject ?: return null
        val list = input["todos"] as? JsonArray ?: return null
        var done = 0
        var total = 0
        for (row in list) {
            val todo = row as? JsonObject ?: return null
            val status = todo.string("status") ?: return null
            when (status) {
                "pending", "in_progress", "completed" -> {
                    total++
                    if (status == "completed") done++
                }
                "cancelled" -> Unit
                else -> return null
            }
        }
        if (total == 0) return null
        return TodoProgress(done, total)
    }

    /** What a todo read settled: a landed answer (null = no usable list), or a read to retry. */
    private sealed interface TodoOutcome {
        data class Found(val progress: TodoProgress?) : TodoOutcome
        data object Retry : TodoOutcome
    }

    /**
     * The asking session's own updatedMs as this read saw it (brief sh-1f note 2): the id the ask
     * sits on, never the root's — the root's is only the ask's when the ask is on the root. 0 when
     * that row isn't in this read, and then [sessionUpdated] may still find it.
     */
    private fun rowUpdated(id: String, rows: Map<String, SessionRow>): Long =
        rows[id]?.updatedMs?.takeIf { it > 0L } ?: 0L

    /**
     * One `GET /api/session/<id>` for an asking session with no row in this read (brief sh-1g note
     * A): its own updated time, under the gate, once per ask. A 401 stops the read as any other
     * does; a failure or a row with no time leaves it unknown, and then the ticket shows no timer.
     */
    private suspend fun sessionUpdated(id: String, gate: Semaphore): Long? {
        val reply = gate.withPermit { get("/api/session/$id", "session") }
        return when (reply) {
            is Reply.Body -> runCatching { parseSession(reply.text)?.toRow() }.getOrNull()
                ?.updatedMs?.takeIf { it > 0L }
            Reply.Unauthorized -> throw AuthFailure()
            else -> null
        }
    }

    /** A headline is one line of at most [SessionRules.ASK_HEADLINE_MAX] characters. */
    private fun capHeadline(text: String?): String? {
        val trimmed = text?.trim().orEmpty()
        if (trimmed.isEmpty()) return null
        if (trimmed.length <= SessionRules.ASK_HEADLINE_MAX) return trimmed
        return trimmed.take(SessionRules.ASK_HEADLINE_MAX).trimEnd()
    }

    /** One ask as the probe read it: its kind, one-line headline, id and shown-question count. */
    private data class AskSummary(
        val kind: AskKind,
        val headline: String?,
        val askId: String,
        val count: Int,
        val tool: ToolRef? = null,
    )

    /** The tool part a question form's metadata names: its message, and the part itself. */
    private data class ToolRef(val messageId: String, val partId: String)

    /** An ask whose better timestamp a later tick still owes (brief sh-1f note 1). */
    private data class AskLookup(val askId: String, val tool: ToolRef)

    /** A todo read's result and the session `time.updated` it was read at (brief ind-1). */
    private data class TodoRead(val updatedMs: Long, val progress: TodoProgress?)

    private data class FrontTaskRead(
        val stamp: Long,
        val readStamp: Long?,
        val lastAttempt: Int?,
        val task: FrontTask,
        val lastGoodTask: FrontTask?,
    )

    companion object {
        private const val AUTH_USER = "opencode"
        private const val RUNNING = "running"
        private const val CONNECT_MS = 4_000
        private const val READ_MS = 5_000
        private const val PARENT_GETS_MAX = 8
        private const val PARENT_CACHE_MAX = 400
        private const val MAX_IN_FLIGHT = 4
        private const val MAX_BODY_BYTES = 1_048_576

        /** One large todo page may carry big tool outputs; still bounded (brief ind-1b note 4). */
        private const val TODO_BODY_BYTES = 4 * 1_048_576

        /** A field carrying any of these is a rule Opagent won't check: read-only, not answered. */
        private val CONSTRAINTS = listOf("format", "pattern", "minLength", "maxLength", "minItems", "maxItems", "minimum", "maximum")

        /** Contract §3's fetch budget: the roots list every 6th tick, the asks every 3rd. */
        private const val ROOTS_EVERY = 6
        private const val PROBES_EVERY = 3

        private const val ROOTS = "/api/session?parentID=null&archived=false&order=desc&limit=40"
        private const val ROOTS_LIMIT = 40
        private const val FRONT_ROOTS_MAX = 4
        private const val FRONT_TASKS_MAX = 12
        private const val FRONT_TASK_DEADLINE_MS = 1_500L
        private const val FRONT_TASK_GETS_MAX = 6
        private const val FRONT_ROOT_WINDOW_MS = 24L * 60 * 60 * 1000
        private const val ULTRA_TITLE_SUFFIX = " · ultra"
        private const val SESSION = "/api/session"
        private const val ACTIVE = "/api/session/active"
        private const val JOBS = "/api/experimental/job"

        /** Verified live 2026-11-30: the newest assistant message, reasoning and tool parts included. */
        private const val LAST_ASSISTANT = "type=assistant&limit=1&order=desc"
        private const val PEEK_MESSAGES = "type=assistant&limit=3&order=desc"

        /** A todo read's page (brief ind-1): the newest assistant messages, newest first. */
        private const val TODO_MESSAGES = "type=assistant&order=desc"

        /** The first todo page is small; the fallback is larger and allowed [TODO_BODY_BYTES]. */
        private const val TODO_FIRST_LIMIT = 5
        private const val TODO_LARGE_LIMIT = 20

        /** At most this many todo reads a pass, under the read gate (brief ind-1, ind-1b note 4). */
        private const val TODO_READS_MAX = 4

        /** A todo entry is kept per running root, bounded, and only while the root is listed. */
        private const val TODO_CACHE_MAX = 64

        /** A children list's pages follow this far, then it is null rather than partial (note 1). */
        private const val TOTALS_PAGES_MAX = 5

        /** A card never draws more asks than this; more than a few is a wall, not a peek. */
        private const val MAX_PEEK_ASKS = 4

        private val json = Json {
            ignoreUnknownKeys = true
            coerceInputValues = true
        }

        /**
         * The base URL a pasted address means: https, a host and an optional port, nothing else.
         * Null for any other scheme, or a path, query, fragment or user info. https only.
         */
        fun parseAddress(text: String): String? {
            val raw = text.trim()
            if (raw.isEmpty() || raw.length > 300) return null
            val uri = runCatching { URI(raw) }.getOrNull() ?: return null
            if (!uri.scheme.equals("https", ignoreCase = true)) return null
            val host = uri.host ?: return null
            if (host.isBlank()) return null
            if (uri.userInfo != null || uri.query != null || uri.fragment != null) return null
            val path = uri.path.orEmpty()
            if (path.isNotEmpty() && path != "/") return null
            if (uri.port > 65_535) return null
            return if (uri.port > 0) "https://$host:${uri.port}" else "https://$host"
        }
    }
}

@Serializable
internal data class SessionResponse(val data: SessionDto? = null)

/** `{"data":[...]}` with the rows left whole: one row that doesn't fit is dropped later, not here. */
@Serializable
internal data class RowsResponse(val data: List<JsonElement> = emptyList())

/** A sessions page with its pagination cursor (brief ind-1b note 1): `cursor.next` is the next page. */
@Serializable
internal data class SessionsPageDto(
    val data: List<JsonElement> = emptyList(),
    val cursor: SessionsCursorDto? = null,
)

@Serializable
internal data class SessionsCursorDto(val next: String? = null)

@Serializable
internal data class SessionDto(
    val id: String = "",
    val parentID: String? = null,
    val title: String? = null,
    val outcome: String? = null,
    val time: SessionTimeDto? = null,
    val location: SessionLocationDto? = null,
    /** The session's own cost in USD (brief ind-1); null when the read didn't carry it. */
    val cost: Double? = null,
    /** The session's own token counts (brief ind-1); null when the read didn't carry them. */
    val tokens: SessionTokensDto? = null,
    val agent: String? = null,
) {
    fun toRow(): SessionRow? {
        if (id.isEmpty()) return null
        return SessionRow(
            id = id,
            parentId = parentID,
            title = title.orEmpty(),
            directory = location?.directory.orEmpty(),
            outcome = outcome,
            createdMs = time?.created ?: 0L,
            updatedMs = time?.updated ?: 0L,
            busyMs = time?.busy,
            idleMs = time?.idle,
            viewedMs = time?.viewed,
            archivedMs = time?.archived,
            tokensTotal = tokens?.total(),
            costUsd = cost,
            agent = agent,
        )
    }
}

/**
 * `Session.Info.tokens` (live OpenAPI): input, output, reasoning and cache read/write. Numbers are
 * read as doubles so an integer or a decimal both decode; the board sums them to a Long.
 */
@Serializable
internal data class SessionTokensDto(
    val input: Double? = null,
    val output: Double? = null,
    val reasoning: Double? = null,
    val cache: SessionCacheDto? = null,
) {
    /** Input + output + reasoning + cache read + cache write, or null when none of them is known. */
    fun total(): Long? {
        val parts = listOfNotNull(input, output, reasoning, cache?.read, cache?.write)
        if (parts.isEmpty()) return null
        return parts.sum().toLong()
    }
}

@Serializable
internal data class SessionCacheDto(val read: Double? = null, val write: Double? = null)

@Serializable
internal data class SessionTimeDto(
    val created: Long = 0L,
    val updated: Long = 0L,
    val busy: Long? = null,
    val idle: Long? = null,
    val viewed: Long? = null,
    val archived: Long? = null,
)

@Serializable
internal data class SessionLocationDto(val directory: String? = null)

@Serializable
internal data class ActiveResponse(val data: Map<String, ActiveDto> = emptyMap())

@Serializable
internal data class ActiveDto(val type: String? = null)

@Serializable
internal data class JobDto(
    val id: String = "",
    val sessionID: String? = null,
    val childSessionID: String? = null,
    val status: String? = null,
    val time: JobTimeDto? = null,
)

/** When a running job started (brief sh-1, behaviour 7): an idle root's children began then. */
@Serializable
internal data class JobTimeDto(val started: Long? = null)

/** The card draws a few fields, whole; a form with more is cut here rather than at the layout. */
private const val MAX_PEEK_FIELDS = 12
