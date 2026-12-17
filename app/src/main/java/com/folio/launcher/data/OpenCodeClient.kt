package com.folio.launcher.data

import android.os.SystemClock
import com.folio.launcher.telemetry.Telemetry
import java.net.URI
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.WebSocket
import okhttp3.WebSocketListener

/**
 * The user's own OpenCode server, over the https address and password pasted in Settings (contract
 * folio-opencode-sessions §1, §3): plain GETs for the board and the peek, and explicit-press POSTs.
 * The password goes only into the Authorization header: never a log, an event attribute, an
 * exception message or [toString].
 *
 * Holds the parents it has already looked up, so it is meant to outlive one read: the ViewModel
 * keeps the instance for as long as the address and password stay the same, and runs one read at
 * a time (the cache is not safe to touch from two coroutines).
 */
class OpenCodeClient(baseUrl: String, private val password: String) {
    private val base = baseUrl.trim().trimEnd('/')

    /** Unified OkHttp transport for GETs, POSTs and SSE event streams. */
    private val wire = OpenCodeTransport(base, password)

    /**
     * id -> parentID for every lookup that landed (null = it is a root). Gone ids (404) are never
     * kept, and the map is bounded: a few hundred ids is every session this phone will ever see.
     */
    internal val parentCache = HashMap<String, String?>()

    /** Ticks since the schedule last started; 0 is the first tick, which reads everything (§3). */
    internal var reads = 0

    /** The roots list as last read, reused by the ticks that don't re-read it (contract §3). */
    internal val rootRows = LinkedHashMap<String, SessionRow>()

    /** The asks the last probe found, kept for the sessions a probe-skipping tick still probes. */
    internal val pendingAsks = HashMap<String, PendingAsk>()

    /**
     * The asks whose better timestamp is still owed (brief sh-1f note 1), by the session the ask
     * sits on: a question's tool-part `time.created` is looked up on a later tick, in parallel with
     * the probes, never before the board of the tick that first saw it. One attempt each.
     */
    internal val pendingLookups = HashMap<String, AskLookup>()

    /** Ask ids whose one timestamp lookup has run: a lookup is never repeated (brief sh-1f note 3). */
    internal val attemptedLookups = HashSet<String>()

    /**
     * Where the last probe tick stopped in the sorted candidates (brief folio-7d). With more running
     * sessions than the eight slots, a round-robin over a stable order asks every session within a
     * few probe ticks instead of only the ones the server happens to list first. Plain state, only
     * the board tick reads or moves it.
     */
    internal var probeCursor = 0

    /** The same round-robin over the sessions already known pending (brief sh-1, behaviour 6). */
    internal var pendingProbeCursor = 0

    /**
     * The newest `todowrite` progress and live tool activity read for each running root, with the
     * session `time.updated` it was read at: a root is only re-read when that time moved.
     */
    internal val todoCache = HashMap<String, RunningInsight>()

    /** Where the last todo pass stopped in the sorted stale roots, the same round robin (brief ind-1). */
    internal var todoCursor = 0

    /**
     * Each finished root run's said line, or the failures so far, by root id and finish time
     * (brief f2a): a settled entry keeps a line or "nothing", so the read never repeats per run.
     */
    internal val saidCache = HashMap<SaidKey, SaidEntry>()

    /** True while the roots list last read was at its limit: there may be older sessions. */
    internal var rootsFull = false

    /** The active and job ids of the last tick: the roots list and the asks are due when those changed. */
    internal var lastIds: Set<String>? = null

    /**
     * Where a session lives, by id, from every row a read has landed: the peek card's project is a
     * session's last directory segment, and a peek is not allowed a fourth GET for it. Bounded.
     */
    internal val directoryCache = ConcurrentHashMap<String, String>()

    /** Set by [startSchedule] and an id-set change; cleared only by a roots read that landed (§3). */
    internal var rootsDue = true

    /** Set by [startSchedule] and an id-set change; cleared only by a probe pass that landed (§3). */
    @Volatile
    internal var probesDue = true

    /**
     * A re-probe asked for by an answer, consumed at the start of the probe pass: a set during the
     * pass survives to the next tick, and one arriving before it is honoured by it.
     */
    internal val reprobe = java.util.concurrent.atomic.AtomicBoolean(false)

    /** True once a roots list has landed since [startSchedule]: no board from a list that hasn't. */
    internal var rootsReady = false

    /** The home agent's folder (`<server default directory>/opagent-home`), read once per client. */
    @Volatile
    internal var homeFolder: String? = null
        private set

    /** Whether [homeFolder] exists on the server, checked once per link start; null until checked. */
    @Volatile
    internal var homeFolderPresent: Boolean? = null
        private set

    /** Whether the folder's existence was checked this link start; an absent answer is kept until the next. */
    @Volatile
    private var homeFolderChecked = false

    /** Last location read attempts (elapsedRealtime), so an unknown retries at most once a minute. */
    @Volatile
    private var lastBaseLocationAttemptMs = Long.MIN_VALUE

    @Volatile
    private var lastFolderCheckAttemptMs = Long.MIN_VALUE

    /** True while a background location read is in flight, so ticks never start a second one. */
    private val homeCheckRunning = AtomicBoolean(false)

    /**
     * Client-owned scope for the quiet location read: it never holds up a board tick, and a stray
     * throw is swallowed here (nothing logged) so it can never crash the launcher.
     */
    private val homeScope = CoroutineScope(
        SupervisorJob() + Dispatchers.IO + CoroutineExceptionHandler { _, _ -> },
    )

    /**
     * The one read gate shared by a board tick and the quiet location read, so the server never
     * sees more than [MAX_IN_FLIGHT] requests from this client at once.
     */
    internal val readGate = Semaphore(MAX_IN_FLIGHT)

    /**
     * Ids of the home agent's sessions (directory equal to or inside [homeFolder]) seen on this
     * client: kept across ticks so non-roots ticks drop them without a parent-edge GET. Bounded,
     * oldest first, to the home ids still seen in the tick's inputs or referenced as a parent.
     */
    internal val homeSessionIds = LinkedHashSet<String>()

    /** The last read's outcome, so a failure is reported when the link changes into it, not per tick. */
    @Volatile
    private var lastLink: OpenCodeLink? = null

    /** Why the last failed read failed, for that one event: a call and a code or type, never a URL. */
    @Volatile
    internal var lastFail: Map<String, String>? = null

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
        // A new link start checks the home folder's existence once again; the folder path itself
        // is still read once per client (a server change builds a new client).
        homeFolderChecked = false
        homeFolderPresent = null
    }

    /**
     * Starts the quiet home-folder location read in the client's own scope when one is due and
     * none is already running: it is never awaited before a board tick returns, and it takes a
     * permit from [readGate] so it never pushes the client past four requests in flight. At most
     * one read attempt per minute while the folder or its presence is unknown.
     */
    internal fun requestHomeFolderCheck() {
        if (homeFolderChecked) return
        val folder = homeFolder
        val now = SystemClock.elapsedRealtime()
        val due = if (folder == null) {
            val last = lastBaseLocationAttemptMs
            last == Long.MIN_VALUE || now - last >= LOCATION_RETRY_MS
        } else {
            val last = lastFolderCheckAttemptMs
            last == Long.MIN_VALUE || now - last >= LOCATION_RETRY_MS
        }
        if (!due || !homeCheckRunning.compareAndSet(false, true)) return
        homeScope.launch {
            try {
                resolveHomeFolder()
            } finally {
                homeCheckRunning.set(false)
            }
        }
    }

    /**
     * Finds the home agent's folder on this server and checks it exists, both quiet (never writes
     * the board tick's `lastFail`, caches or link state, never a link failure): `GET /api/location`
     * once per client for the server's default directory, then
     * `GET /api/location?location[directory]=<folder>` once per link start. Only a 200 whose
     * `directory` is the folder means present, only a 404 means absent (kept until the next
     * [startSchedule]); any other status or a failed read is unknown and retries after
     * [LOCATION_RETRY_MS].
     */
    private suspend fun resolveHomeFolder(): HomeFolderState = withContext(Dispatchers.IO) {
        var folder = homeFolder
        if (folder == null) {
            val now = SystemClock.elapsedRealtime()
            val last = lastBaseLocationAttemptMs
            if (last != Long.MIN_VALUE && now - last < LOCATION_RETRY_MS) {
                return@withContext HomeFolderState.Unknown
            }
            lastBaseLocationAttemptMs = now
            val (status, body) = readGate.withPermit { wire.rawGet(LOCATION, MAX_BODY_BYTES) }
                ?: return@withContext HomeFolderState.Unknown
            if (status == 200 && body != null) {
                val dir = parseLocationDirectory(body)
                if (!dir.isNullOrEmpty()) {
                    val found = homeFolderOf(dir)
                    if (found != null) {
                        folder = found
                        homeFolder = found
                    }
                }
            }
        }
        folder = folder ?: return@withContext HomeFolderState.Unknown
        if (homeFolderChecked) {
            return@withContext when (homeFolderPresent) {
                true -> HomeFolderState.Present(folder)
                false -> HomeFolderState.Absent(folder)
                null -> HomeFolderState.Unknown
            }
        }
        val now = SystemClock.elapsedRealtime()
        val last = lastFolderCheckAttemptMs
        if (last != Long.MIN_VALUE && now - last < LOCATION_RETRY_MS) {
            return@withContext HomeFolderState.Unknown
        }
        lastFolderCheckAttemptMs = now
        val query = LOCATION + "?location%5Bdirectory%5D=" +
            java.net.URLEncoder.encode(folder, "UTF-8")
        val (status, body) = readGate.withPermit { wire.rawGet(query, MAX_BODY_BYTES) }
            ?: return@withContext HomeFolderState.Unknown
        return@withContext when {
            status == 200 -> {
                val got = body?.let { parseLocationDirectory(it) }
                if (got != null && sameDirectory(got, folder)) {
                    homeFolderPresent = true
                    homeFolderChecked = true
                    HomeFolderState.Present(folder)
                } else {
                    // A 200 that does not name the folder is unknown, never present.
                    HomeFolderState.Unknown
                }
            }
            status == 404 -> {
                homeFolderPresent = false
                homeFolderChecked = true
                HomeFolderState.Absent(folder)
            }
            // Any other status (including 201, 401 and other 4xx) is unknown: retry in a minute.
            else -> HomeFolderState.Unknown
        }
    }

    private fun parseLocationDirectory(body: String): String? {
        val root = runCatching { json.parseToJsonElement(body) }.getOrNull() as? JsonObject
            ?: return null
        val element = root["directory"] as? JsonPrimitive ?: return null
        if (!element.isString) return null
        return element.content.trim()
    }

    private fun homeFolderOf(directory: String): String? {
        val base = normalizeDirectory(directory)
        if (base.isEmpty()) return null
        return if (base == "/") "/opagent-home" else "$base/opagent-home"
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
     * side carried is that side's sum. Called by the peek docket's totals read.
     */
    suspend fun sessionTotals(rootId: String): Totals? = withContext(Dispatchers.IO) {
        if (base.isEmpty() || password.isEmpty() || rootId.isEmpty()) return@withContext null
        try {
            val root = when (val reply = getQuiet("/api/session/$rootId", "session")) {
                is WireReply.Body -> parseSession(reply.text)
                WireReply.Unauthorized -> throw AuthFailure()
                else -> null
            } ?: return@withContext null
            val children = ArrayList<SessionDto>()
            var cursor: String? = null
            var pages = 0
            do {
                val query = "/api/session?parentID=$rootId" +
                    (cursor?.let { "&cursor=${java.net.URLEncoder.encode(it, "UTF-8")}" } ?: "")
                val page = when (val reply = getQuiet(query, "sessions")) {
                    is WireReply.Body -> runCatching { json.decodeFromString<SessionsPageDto>(reply.text) }.getOrNull()
                    WireReply.Unauthorized -> throw AuthFailure()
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
        val (status, body) = wire.rawGet(ACTIVE, MAX_BODY_BYTES) ?: return@withContext ConnectCheck.Unreachable
        when (status) {
            401 -> ConnectCheck.Unauthorized
            200 -> if (body != null && isActiveMap(body)) ConnectCheck.Ok else ConnectCheck.NotOpenCode
            else -> ConnectCheck.Status(status)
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
        if (message is WireReply.Unauthorized || form is WireReply.Unauthorized || permission is WireReply.Unauthorized) {
            throw AuthFailure()
        }
        // The session is gone (deleted): its message list is what answers 404, so the card closes
        // rather than showing "Couldn't read that session." every five seconds forever.
        if (message is WireReply.Gone) return PeekFetch(OpenCodeLink.Ok, null, gone = true)
        val messages = (message as? WireReply.Body)?.let { parseMessages(it.text) }
        val forms = (form as? WireReply.Body)?.let { parseForms(it.text, sessionId) }
        val permissions = (permission as? WireReply.Body)?.let { parsePermissions(it.text, sessionId) }
        if (messages == null && forms == null && permissions == null) throw ReadFailure()
        val directory = directoryCache[sessionId].orEmpty().ifEmpty { directoryCache[rootId].orEmpty() }
        return PeekFetch(
            OpenCodeLink.Ok,
            PeekData(
                project = projectOf(directory),
                said = messages?.let { PeekText.lastSaid(it) }.orEmpty(),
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
                is WireReply.Unauthorized -> return@withContext AnswerOutcome.Unauthorized
                is WireReply.Gone -> return@withContext AnswerOutcome.NotFound()
                is WireReply.Body -> {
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
                WireReply.Failed, WireReply.TooLarge -> return@withContext AnswerOutcome.Unreachable
            }
            val body = buildJsonObject { put("answer", answer) }.toString()
            when (val post = post("/api/session/$sessionId/form/$formId/reply", body)) {
                is WirePost.Status -> when {
                    post.code in 200..299 -> AnswerOutcome.Sent(post.code)
                    post.code == 401 -> AnswerOutcome.Unauthorized
                    post.code == 409 -> AnswerOutcome.Gone(post.code)
                    post.code == 404 -> AnswerOutcome.NotFound(post.code)
                    else -> AnswerOutcome.Refused(post.code)
                }
                WirePost.NoReply, WirePost.NotSent -> AnswerOutcome.Unknown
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
                is WireReply.Unauthorized -> return@withContext AnswerOutcome.Unauthorized
                is WireReply.Gone -> return@withContext AnswerOutcome.NotFound()
                is WireReply.Body -> {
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
                WireReply.Failed, WireReply.TooLarge -> return@withContext AnswerOutcome.Unreachable
            }
            val body = buildJsonObject {
                put("decision", if (approve) "once" else "reject")
                put("message", JsonNull)
            }.toString()
            when (val post = post("/api/session/$sessionId/permission/$requestId/reply", body)) {
                is WirePost.Status -> when {
                    post.code in 200..299 -> AnswerOutcome.Sent(post.code)
                    post.code == 401 -> AnswerOutcome.Unauthorized
                    post.code == 404 -> AnswerOutcome.NotFound(post.code)
                    else -> AnswerOutcome.Refused(post.code)
                }
                WirePost.NoReply, WirePost.NotSent -> AnswerOutcome.Unknown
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
            is WirePost.Status -> when {
                reply.code in 200..299 -> true
                reply.code == 401 -> return@withContext AskStart.Unauthorized
                reply.code == 502 || reply.code == 504 -> null
                else -> return@withContext AskStart.Refused(reply.code)
            }
            // Nothing was written: DNS, refused, TLS. No session exists, so say that.
            WirePost.NotSent -> return@withContext AskStart.Unreachable
            WirePost.NoReply -> null
        }
        val sessionThere = created ?: when (val check = getQuiet("/api/session/$sessionId", "session")) {
            is WireReply.Body -> parseSession(check.text)?.id == sessionId
            WireReply.Unauthorized -> return@withContext AskStart.Unauthorized
            else -> false
        }
        if (!sessionThere) return@withContext AskStart.Unknown
        val messageId = newId("msg")
        when (val reply = post("/api/session/$sessionId/prompt", promptBody(messageId, prompt))) {
            is WirePost.Status -> when {
                reply.code in 200..299 -> AskStart.Started(directory)
                reply.code == 401 -> AskStart.Unauthorized
                // A gateway answered for the server: the message may or may not have arrived.
                reply.code == 502 || reply.code == 504 -> AskStart.EmptyLost(directory)
                else -> AskStart.EmptyRefused(directory, reply.code)
            }
            // The session is there; whether the message went is what the user is told, exactly.
            WirePost.NoReply -> AskStart.EmptyLost(directory)
            WirePost.NotSent -> AskStart.EmptyNotSent(directory)
        }
    }

    /**
     * Interrupts a running session on an explicit docket hold (`POST /api/session/<id>/interrupt`).
     * Sent once, never retried.
     */
    suspend fun interrupt(sessionId: String): AnswerOutcome = withContext(Dispatchers.IO) {
        if (base.isEmpty() || password.isEmpty() || sessionId.isEmpty()) return@withContext AnswerOutcome.NotSet
        when (val post = post("/api/session/$sessionId/interrupt", "{}")) {
            is WirePost.Status -> when {
                post.code in 200..299 -> AnswerOutcome.Sent(post.code)
                post.code == 401 -> AnswerOutcome.Unauthorized
                post.code == 404 -> AnswerOutcome.NotFound(post.code)
                post.code == 409 -> AnswerOutcome.Gone(post.code)
                else -> AnswerOutcome.Refused(post.code)
            }
            WirePost.NotSent -> AnswerOutcome.Unreachable
            WirePost.NoReply -> AnswerOutcome.Unknown
        }
    }

    /**
     * Sends a follow-up prompt to an existing session (`POST /api/session/<id>/prompt`).
     * Sent once, never retried.
     */
    suspend fun sendFollowUp(sessionId: String, text: String): AnswerOutcome = withContext(Dispatchers.IO) {
        val prompt = text.trim()
        if (base.isEmpty() || password.isEmpty() || sessionId.isEmpty() || prompt.isEmpty()) {
            return@withContext AnswerOutcome.NotSet
        }
        val body = promptBody(newId("msg"), prompt)
        when (val post = post("/api/session/$sessionId/prompt", body)) {
            is WirePost.Status -> when {
                post.code in 200..299 -> AnswerOutcome.Sent(post.code)
                post.code == 401 -> AnswerOutcome.Unauthorized
                post.code == 404 -> AnswerOutcome.NotFound(post.code)
                post.code == 409 -> AnswerOutcome.Gone(post.code)
                else -> AnswerOutcome.Refused(post.code)
            }
            WirePost.NotSent -> AnswerOutcome.Unreachable
            WirePost.NoReply -> AnswerOutcome.Unknown
        }
    }

    /**
     * Opens `/api/event` SSE stream while Opagent is on screen, invoking [onWake] whenever a
     * session, permission, form or job event arrives. Returns `false` on 401 (unauthorized),
     * `true` on clean EOF or transient stream drop so the caller can back off and reconnect.
     */
    suspend fun watchEvents(onWake: () -> Unit): Boolean {
        if (base.isEmpty() || password.isEmpty()) return true
        return wire.streamEvents(EVENTS) { eventName, data ->
            val kind = eventName.ifEmpty {
                runCatching {
                    (json.parseToJsonElement(data) as? JsonObject)?.string("type")
                }.getOrNull().orEmpty()
            }
            if (kind.isEmpty() ||
                kind.startsWith("session.") ||
                kind.startsWith("permission.") ||
                kind.startsWith("form.") ||
                kind.startsWith("job.")
            ) {
                onWake()
            }
        }
    }

    /**
     * Opens the per-directory client-MCP WebSocket on the saved server (wss, same Basic auth) for
     * [listener]. Callers never see the transport or the password.
     */
    fun openClientMcp(directory: String, listener: WebSocketListener): WebSocket =
        wire.openClientMcp(directory, listener)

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

    private suspend fun post(path: String, body: String): WirePost = wire.post(path, body)

    internal suspend fun get(path: String, label: String, maxBytes: Int = MAX_BODY_BYTES): WireReply =
        request(path, label, boardTick = true, maxBytes = maxBytes)

    /**
     * A peek's GET: the same request, timeouts and auth, but nothing of the board tick's state is
     * written — no `lastFail`, no caches, no schedule flags (brief folio-7-fix note 1). The client
     * is then safe to read from the card beside the poll: `base` and the auth header never change,
     * the parent cache and schedule flags belong to the board tick alone, and the directory cache
     * the card reads is a [ConcurrentHashMap].
     */
    internal suspend fun getQuiet(path: String, label: String): WireReply = request(path, label, boardTick = false)

    private suspend fun request(
        path: String,
        label: String,
        boardTick: Boolean,
        maxBytes: Int = MAX_BODY_BYTES,
    ): WireReply = wire.get(
        path = path,
        label = label,
        maxBytes = maxBytes,
        onFail = if (boardTick) { fail -> lastFail = fail } else null,
    )

    /** A wrong or changed password. Never holds one. */
    internal class AuthFailure : Exception()

    /** A read or a parse that didn't land. */
    internal class ReadFailure : Exception()

    internal sealed interface HomeFolderState {
        data class Present(val folder: String) : HomeFolderState
        data class Absent(val folder: String) : HomeFolderState
        data object Unknown : HomeFolderState
    }

    companion object {
        internal const val RUNNING = "running"

        /** How often an unknown home folder read may retry: at most once a minute. */
        internal const val LOCATION_RETRY_MS = 60L * 1000

        /** Whether two directory paths are the same on normalised absolute paths. */
        internal fun sameDirectory(a: String, b: String): Boolean =
            normalizeDirectory(a) == normalizeDirectory(b)

        /**
         * True when [path] is [folder] itself or inside it after a `/`, on normalised absolute
         * paths; false when [folder] is null. A sibling like `.../opagent-home2` is not inside.
         */
        internal fun inDirectory(path: String, folder: String?): Boolean {
            if (folder == null) return false
            val p = normalizeDirectory(path)
            val f = normalizeDirectory(folder)
            if (p.isEmpty() || f.isEmpty()) return false
            return p == f || p.startsWith("$f/")
        }

        /** A directory path normalised: trimmed, duplicate and trailing slashes removed. */
        internal fun normalizeDirectory(path: String): String {
            val trimmed = path.trim()
            if (trimmed.isEmpty()) return ""
            val absolute = trimmed.startsWith("/")
            val parts = trimmed.split('/').filter { it.isNotEmpty() && it != "." }
            if (parts.isEmpty()) return if (absolute) "/" else ""
            return (if (absolute) "/" else "") + parts.joinToString("/")
        }
        internal const val PARENT_GETS_MAX = 8
        internal const val PARENT_CACHE_MAX = 400
        internal const val HOME_IDS_MAX = 64
        internal const val MAX_IN_FLIGHT = 4
        internal const val MAX_BODY_BYTES = 1_048_576

        /** One large todo page may carry big tool outputs; still bounded (brief ind-1b note 4). */
        internal const val TODO_BODY_BYTES = 4 * 1_048_576

        /** Contract §3's fetch budget: the roots list every 6th tick, the asks every 3rd. */
        internal const val ROOTS_EVERY = 6
        internal const val PROBES_EVERY = 3

        internal const val ROOTS = "/api/session?parentID=null&archived=false&order=desc&limit=40"
        internal const val ROOTS_LIMIT = 40
        private const val SESSION = "/api/session"
        internal const val ACTIVE = "/api/session/active"
        internal const val JOBS = "/api/experimental/job"
        private const val LOCATION = "/api/location"
        private const val EVENTS = "/api/event"

        /** Verified live 2026-11-30: the newest assistant message, reasoning and tool parts included. */
        internal const val LAST_ASSISTANT = "type=assistant&limit=1&order=desc"
        private const val PEEK_MESSAGES = "type=assistant&limit=3&order=desc"

        /** A todo read's page (brief ind-1): the newest assistant messages, newest first. */
        internal const val TODO_MESSAGES = "type=assistant&order=desc"

        /** The first todo page is small; the fallback is larger and allowed [TODO_BODY_BYTES]. */
        internal const val TODO_FIRST_LIMIT = 5
        internal const val TODO_LARGE_LIMIT = 20

        /** At most this many todo reads a pass, under the read gate (brief ind-1, ind-1b note 4). */
        internal const val TODO_READS_MAX = 4

        /** A todo entry is kept per running root, bounded, and only while the root is listed. */
        internal const val TODO_CACHE_MAX = 64

        /** At most this many finished roots are considered for a said line, newest finished first. */
        internal const val SAID_CANDIDATES_MAX = 4

        /** At most this many said-line GETs a probe pass (brief f2a). */
        internal const val SAID_READS_MAX = 2

        /** A failed said-line GET is retried on at most this many later passes, then cached as nothing. */
        internal const val SAID_RETRY_MAX = 2

        /** Said-line cache entries kept per finished run, bounded like the todo cache. */
        internal const val SAID_CACHE_MAX = 64

        /** A children list's pages follow this far, then it is null rather than partial (note 1). */
        private const val TOTALS_PAGES_MAX = 5

        /** A card never draws more asks than this; more than a few is a wall, not a peek. */
        private const val MAX_PEEK_ASKS = 4

        internal val json = Json {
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
