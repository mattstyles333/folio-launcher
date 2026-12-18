package com.folio.launcher.hub

import android.content.Context
import android.os.Build
import android.os.SystemClock
import java.security.MessageDigest
import java.util.Base64
import com.folio.launcher.BuildConfig
import com.folio.launcher.data.Connectivity
import com.folio.launcher.data.Net
import com.folio.launcher.data.PrefsStore
import com.folio.launcher.phone.Tidbit
import com.folio.launcher.phone.TidbitKind
import com.folio.launcher.phone.TidbitRules
import com.folio.launcher.phone.TidbitState
import com.folio.launcher.phone.TidbitsStore
import com.folio.launcher.phone.wire
import com.folio.launcher.telemetry.Telemetry
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive

/** The newest Settings › Hub connect attempt: only the newest may save (Disconnect aborts). */
internal object HubAttempt {
    private val newest = AtomicLong(0)

    fun begin(): Long = newest.incrementAndGet()

    fun abort() {
        newest.incrementAndGet()
    }

    fun isCurrent(attempt: Long): Boolean = newest.get() == attempt
}

/**
 * The hub link (contract v1): one sync at a time, background WorkManager scheduling, connect,
 * disconnect and the Settings status. The address and device token are read from Prefs and are
 * sent only in the Authorization header of a request to that address; nothing here logs, stores
 * elsewhere or returns them. Lines and events are applied before optional parts.
 */
internal class HubSync(
    context: Context,
    private val prefsStore: PrefsStore,
    private val tidbitsStore: TidbitsStore,
    private val connectivity: Connectivity,
    private val eventsStore: HubEventsStore,
    private val parts: List<HubSyncPart>,
    private val clearConfig: () -> Unit,
    private val healthSource: suspend (Boolean) -> JsonObject?,
    private val tick: (String, Long) -> Unit,
    private val placeSource: () -> String? = { null },
    private val client: HubClient = HubClient(),
    private val nowMs: () -> Long = { System.currentTimeMillis() },
) {
    private val app: Context = context.applicationContext
    private val stateStore = HubStateStore(app)
    private val snapshot = HubSnapshot(app, { background ->
        val needsBackground = background || !foreground
        healthSource(needsBackground)?.takeIf { needsBackground || foreground }
    }, placeSource)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val syncLock = Mutex()
    /** Only read by parts under syncLock. Scope receipts without storing the hub address. */
    var destinationKey: String = ""
        private set
    var requestStartMs: Long = 0
        private set
    private val statusLock = Any()

    @Volatile
    private var configured = false

    /** True between Opagent's onStart and onStop: shown events and fine-only location need it. */
    @Volatile
    private var foreground = false
    internal val inForeground get() = foreground

    @Volatile
    private var lastForegroundAtMs = 0L

    /** Bumped on Disconnect: an in-flight sync started before it applies nothing afterwards. */
    @Volatile
    private var generation = 0L

    /** What the visible home renderer last drew, replayed once Prefs finish loading on a cold start. */
    @Volatile
    private var lastDrawnIds: List<String> = emptyList()

    @Volatile
    private var lastQuoteDrawn = false

    private val quoteTick = MutableStateFlow(0L)
    private var quoteTickerJob: Job? = null

    private val loaded = stateStore.read()

    private val _status = MutableStateFlow(
        HubStatus(
            configured = false,
            lastSyncAtMs = loaded.lastSyncAtMs,
            linesCount = loaded.linesCount,
            result = HubResult.fromWire(loaded.lastResult),
            httpCode = loaded.lastHttpCode,
        ),
    )
    val status: StateFlow<HubStatus> = _status.asStateFlow()

    /**
     * The live agent quote's id, for the quote slot renderer to key its shown report on. It
     * re-evaluates on every store change and at each line start/expiry while in front, so a quote
     * replaced by one with the same text and author still gets its own `shown`.
     */
    val quoteId: StateFlow<String?> = combine(tidbitsStore.state, quoteTick) { snap, _ ->
        liveQuoteOf(snap.current, nowMs())?.id
    }.stateIn(scope, SharingStarted.Eagerly, liveQuoteOf(tidbitsStore.state.value.current, nowMs())?.id)

    /** Starts following Prefs: schedules the periodic sync whenever both address and token are saved. */
    fun start() {
        scope.launch {
            var lastOn: Boolean? = null
            prefsStore.data.collect { prefs ->
                val on = prefs.hubAddress.isNotEmpty() && prefs.hubToken.isNotEmpty()
                if (lastOn == on) return@collect
                lastOn = on
                configured = on
                updateStatus { it.copy(configured = on) }
                if (on) {
                    HubScheduler.configure(app)
                    // Cold start: the renderer and onStart can beat the first Prefs read; replay
                    // what was drawn and the foreground sync now that the hub is known to be set.
                    if (foreground) {
                        startQuoteTicker()
                        replayShown()
                        maybeEnqueueForeground()
                    }
                } else {
                    stopQuoteTicker()
                    HubScheduler.cancel(app)
                }
            }
        }
    }

    fun placeEvent(type: String, data: JsonObject) {
        if (!configured) return
        eventsStore.enqueue(kotlinx.serialization.json.buildJsonObject {
            put("id", JsonPrimitive(UUID.randomUUID().toString()))
            put("at", JsonPrimitive(HubProtocol.iso(nowMs())))
            put("type", JsonPrimitive(type))
            put("data", data)
        })
        quoteTick.value = nowMs()
        HubScheduler.enqueueNow(app, 0L, "place")
    }

    /** When Opagent comes to the front: one expedited sync, at most once every two minutes. */
    fun onForeground() {
        foreground = true
        if (!configured) return
        startQuoteTicker()
        maybeEnqueueForeground()
    }

    private fun maybeEnqueueForeground() {
        val now = nowMs()
        val delta = now - lastForegroundAtMs
        if (delta in 0 until FOREGROUND_GAP_MS) return
        lastForegroundAtMs = now
        HubScheduler.enqueueNow(app, 0L, "unlock")
    }

    /** Opagent left the screen: no line counts as shown and location needs the background permission. */
    fun onBackground() {
        foreground = false
        stopQuoteTicker()
    }

    /** Wakes [quoteId] at the next line start or expiry while in front (cheap; no polling when idle). */
    private fun startQuoteTicker() {
        if (quoteTickerJob?.isActive == true) return
        quoteTickerJob = scope.launch {
            while (true) {
                // Capture the snapshot first and take the deadline from that same snapshot, so a
                // sync replacing the store in between can never leave an old deadline waiting.
                val snap = tidbitsStore.state.value
                val now = nowMs()
                quoteTick.value = now
                val next = nextTrailingTransition(snap.current, now)
                val wait = if (next != null) (next - now).coerceIn(MIN_TICK_MS, MAX_TICK_MS) else MAX_TICK_MS
                // A store change (a new quote with an earlier start) wakes the ticker to reschedule.
                withTimeoutOrNull(wait) {
                    tidbitsStore.state.first { it != snap }
                }
            }
        }
    }

    private fun stopQuoteTicker() {
        quoteTickerJob?.cancel()
        quoteTickerJob = null
    }

    private fun nextTrailingTransition(tidbits: List<Tidbit>, now: Long): Long? =
        tidbits.asSequence()
            .filter { it.kind == TidbitKind.Quote }
            .flatMap { listOfNotNull(it.startsAtMs, it.expiresAtMs).asSequence() }
            .filter { it > now }
            .minOrNull()

    /** Settings › Hub: Sync now (foreground only while Opagent is actually in front). */
    fun syncNow() {
        scope.launch { sync("manual", background = false) }
    }

    /** Settings › Hub: what the form opens with. */
    suspend fun saved(): HubSaved {
        val prefs = prefsStore.data.first()
        return HubSaved(prefs.hubAddress, prefs.hubToken.isNotEmpty())
    }

    /**
     * Settings › Hub: Connect. Checks /health (no token), then one sync with the typed values
     * before anything is saved; only a 200 saves address + token + a stable device id and starts
     * the background sync. Every failure saves nothing.
     */
    suspend fun connect(address: String, token: String): HubConnectResult {
        val attempt = HubAttempt.begin()
        val url = HubProtocol.parseAddress(address) ?: return HubConnectResult.BadAddress
        val saved = prefsStore.data.first()
        val typed = token.trim()
        val secret = when {
            typed.isNotEmpty() -> typed
            url == saved.hubAddress -> saved.hubToken
            else -> ""
        }
        if (secret.isEmpty()) return HubConnectResult.MissingToken
        if (!HubAttempt.isCurrent(attempt)) return HubConnectResult.Cancelled

        when (val health = client.health(url)) {
            HubHealth.Ok -> Unit
            HubHealth.NotHub -> return HubConnectResult.NotHub
            is HubHealth.Status -> return HubConnectResult.Status(health.code)
            HubHealth.Unreachable -> {
                if (noNetwork()) return HubConnectResult.NoNetwork
                return HubConnectResult.Unreachable(hostOf(url))
            }
        }
        if (!HubAttempt.isCurrent(attempt)) return HubConnectResult.Cancelled

        // A different hub must never receive the old hub's queued events or versions: the request
        // goes out empty, and the old files are cleared only once the new hub accepted it. The
        // whole sync and the Prefs write hold the sync Mutex, so a queued sync can never send the
        // new hub's state to the old address or overwrite it between the two.
        val fresh = url != saved.hubAddress
        val deviceId = saved.hubDeviceId.ifEmpty { UUID.randomUUID().toString() }
        return syncLock.withLock {
            if (!HubAttempt.isCurrent(attempt)) return@withLock HubConnectResult.Cancelled
            val outcome = performSync(
                address = url,
                token = secret,
                deviceIdParam = deviceId,
                trigger = "manual",
                background = false,
                fresh = fresh,
                expectedGeneration = generation,
                connectAttempt = attempt,
            )
            if (!HubAttempt.isCurrent(attempt)) return@withLock HubConnectResult.Cancelled
            when (outcome) {
                is HubSyncOutcome.Ok -> {
                    generation++
                    configured = true
                    updateStatus { it.copy(configured = true) }
                    lastForegroundAtMs = nowMs()
                    HubScheduler.configure(app)
                    val lines = "${outcome.linesCount} ${if (outcome.linesCount == 1) "line" else "lines"}"
                    HubConnectResult.Connected(lines)
                }
                HubSyncOutcome.Refused -> HubConnectResult.RefusedToken
                HubSyncOutcome.NoNetwork -> HubConnectResult.NoNetwork
                HubSyncOutcome.Unreachable -> HubConnectResult.Unreachable(hostOf(url))
                HubSyncOutcome.Failed -> HubConnectResult.SaveFailed
                is HubSyncOutcome.Http -> HubConnectResult.Status(outcome.code)
                HubSyncOutcome.NotConfigured -> HubConnectResult.Cancelled
            }
        }
    }

    /**
     * Settings › Hub: Disconnect — stops the background sync and forgets the pair and hub state.
     * The file clear and the Prefs write wait for any sync in flight (the same Mutex), so a late
     * reply can never restore the old hub's state afterwards.
     */
    fun disconnect() {
        HubAttempt.abort()
        generation++
        configured = false
        lastForegroundAtMs = 0L
        stopQuoteTicker()
        HubScheduler.cancel(app)
        updateStatus { HubStatus(configured = false) }
        scope.launch {
            syncLock.withLock {
                eventsStore.clear()
                stateStore.clear()
                clearConfig()
                runCatching { prefsStore.update { it.copy(hubAddress = "", hubToken = "") } }
                updateStatus { HubStatus(configured = false) }
            }
        }
    }

    /**
     * A home line was tapped or dismissed: queue its `line_state` event (and a `routine_check` for
     * today when a `check:` line was tapped), and ask for a sync 10 seconds from now.
     */
    fun onLineState(lineId: String, state: TidbitState, line: Tidbit?, atMs: Long) {
        val action = line?.action
        if (state == TidbitState.Tapped && action != null && action.startsWith("check:")) {
            val itemId = action.removePrefix("check:")
            if (itemId.isNotEmpty()) tick(itemId, atMs)
        }
        if (!configured) return
        eventsStore.enqueue(HubProtocol.lineStateEvent(UUID.randomUUID().toString(), atMs, lineId, state.wire))
        HubScheduler.enqueueNow(app, EVENT_SYNC_DELAY_MS, "unlock")
    }

    fun recordWake(atMs: Long) = queueRoutine(HubProtocol.wakeEvent(UUID.randomUUID().toString(), atMs))

    fun recordCheck(item: String, date: String, done: Boolean, atMs: Long) =
        queueRoutine(HubProtocol.routineCheckEvent(UUID.randomUUID().toString(), atMs, item, date, done))

    private fun queueRoutine(event: JsonObject) {
        // A cold Done broadcast can arrive before the first Prefs emission.
        if (!configured && stateStore.read().lastSyncAtMs == null) return
        eventsStore.enqueue(event)
        HubScheduler.enqueueNow(app, EVENT_SYNC_DELAY_MS, "unlock")
    }

    /**
     * The home's visible line renderer drew these line ids (the rows within its font-scale limit)
     * while Opagent is in front: queues one `line_state: shown` per line id, once. Lines received
     * in Settings, on another page, while locked or in the background wait until drawn; a cold
     * start before Prefs load replays the last drawn set when Prefs arrive.
     */
    fun onLinesDrawn(lineIds: List<String>, now: Long = nowMs()) {
        lastDrawnIds = lineIds
        if (!configured || !foreground) return
        for (id in lineIds) {
            eventsStore.shownOnce(id, now)
        }
    }

    fun onLinesHidden() {
        lastDrawnIds = emptyList()
    }

    /** The home drew the quote slot: reports the live agent quote's id shown, once, if there is one. */
    fun onQuoteDrawn(now: Long = nowMs()) {
        lastQuoteDrawn = true
        if (!configured || !foreground) return
        recordQuoteShown(now)
    }

    fun onQuoteHidden() {
        lastQuoteDrawn = false
    }

    private fun replayShown(now: Long = nowMs()) {
        for (id in lastDrawnIds) eventsStore.shownOnce(id, now)
        if (lastQuoteDrawn) recordQuoteShown(now)
    }

    private fun recordQuoteShown(now: Long) {
        val quote = liveQuoteOf(tidbitsStore.state.value.current, now) ?: return
        eventsStore.shownOnce(quote.id, now)
    }

    private fun liveQuoteOf(tidbits: List<Tidbit>, now: Long): Tidbit? = runCatching {
        TidbitRules.quote(TidbitRules.live(tidbits, now, placeSource()))
    }.getOrNull()

    /** One sync at a time, from the worker, Sync now or Connect. Prefs are read under the Mutex. */
    suspend fun sync(trigger: String, background: Boolean): HubSyncOutcome = syncLock.withLock {
        val prefs = runCatching { prefsStore.data.first() }.getOrNull() ?: return@withLock HubSyncOutcome.NotConfigured
        if (prefs.hubAddress.isEmpty() || prefs.hubToken.isEmpty()) return@withLock HubSyncOutcome.NotConfigured
        performSync(
            address = prefs.hubAddress,
            token = prefs.hubToken,
            deviceIdParam = prefs.hubDeviceId,
            trigger = trigger,
            background = background,
            fresh = false,
            expectedGeneration = generation,
        )
    }.also { if (it is HubSyncOutcome.Ok) com.folio.launcher.notebook.NotesOutbox.flush(app) }

    private suspend fun performSync(
        address: String,
        token: String,
        deviceIdParam: String,
        trigger: String,
        background: Boolean,
        fresh: Boolean,
        expectedGeneration: Long,
        connectAttempt: Long? = null,
    ): HubSyncOutcome {
        if (noNetwork()) {
            recordFailure(HubResult.NoNetwork, null, trigger)
            return HubSyncOutcome.NoNetwork
        }
        updateStatus { it.copy(syncing = true) }
        return try {
            val now = nowMs()
            val state = if (fresh) HubState() else stateStore.read()
            val events = if (fresh) emptyList() else eventsStore.pending(MAX_EVENTS_PER_SYNC)
            // Location needs the background permission whenever Opagent is not actually in front.
            val locationBackground = background || !foreground
            val deviceId = deviceIdParam.ifEmpty { UUID.randomUUID().toString() }
            val model = runCatching { Build.MODEL }.getOrNull()
            val version = runCatching { BuildConfig.VERSION_NAME }.getOrDefault("")
            destinationKey = Base64.getUrlEncoder().encodeToString(
                MessageDigest.getInstance("SHA-256").digest(address.encodeToByteArray()),
            )
            val currentSnapshot = snapshot.build(trigger, locationBackground, now)
            val fields = withContext(Dispatchers.IO) {
                buildMap<String, JsonElement> {
                    parts.eachPart { putAll(it.requestFields(fresh)) }
                }
            }
            var request = HubProtocol.syncRequest(
                deviceId = deviceId,
                appVersion = version,
                model = model,
                sentAtMs = now,
                linesVersion = state.linesVersion.takeIf { it.isNotEmpty() },
                fields = fields,
                snapshot = currentSnapshot,
                events = events,
            )
            if (!HubProtocol.requestSizeOk(request)) {
                request = HubProtocol.syncRequest(
                    deviceId = deviceId,
                    appVersion = version,
                    model = model,
                    sentAtMs = now,
                    linesVersion = state.linesVersion.takeIf { it.isNotEmpty() },
                    fields = fields,
                    snapshot = null,
                    events = events,
                )
            }
            requestStartMs = SystemClock.elapsedRealtime()
            val reply = client.sync(address, token, request.toString())
            when (reply) {
                is HubPost.Ok -> {
                    // Disconnected (or a new hub connected) while this sync was in flight: apply nothing.
                    if (expectedGeneration != generation || (connectAttempt != null && !HubAttempt.isCurrent(connectAttempt))) {
                        return HubSyncOutcome.NotConfigured
                    }
                    val parsed = HubProtocol.parseSyncResponse(reply.body)
                    if (parsed == null) {
                        recordFailure(HubResult.Http, 200, trigger)
                        return HubSyncOutcome.Failed
                    }
                    val outcome = applyResponse(parsed, events, now, trigger, fresh)
                    if (connectAttempt != null) {
                        if (!HubAttempt.isCurrent(connectAttempt)) return HubSyncOutcome.NotConfigured
                        try {
                            if (fresh) withContext(Dispatchers.IO) { clearConfig() }
                            prefsStore.update { it.copy(hubAddress = address, hubToken = token, hubDeviceId = deviceId) }
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            return HubSyncOutcome.Failed
                        }
                    }
                    withContext(Dispatchers.IO) {
                        parts.eachPart { if (generation == expectedGeneration) it.apply(parsed.raw, fresh) }
                    }
                    outcome
                }
                HubPost.Unauthorized -> {
                    recordFailure(HubResult.Refused, 401, trigger)
                    HubSyncOutcome.Refused
                }
                is HubPost.Status -> {
                    recordFailure(HubResult.Http, reply.code, trigger)
                    HubSyncOutcome.Http(reply.code)
                }
                HubPost.Unreachable -> {
                    recordFailure(HubResult.Unreachable, null, trigger)
                    HubSyncOutcome.Unreachable
                }
            }
        } finally {
            updateStatus { it.copy(syncing = false) }
        }
    }

    private suspend fun applyResponse(
        response: HubResponse,
        sentEvents: List<JsonObject>,
        now: Long,
        trigger: String,
        fresh: Boolean,
    ): HubSyncOutcome {
        val sentIds = sentEvents.mapNotNull { obj ->
            (obj["id"] as? JsonPrimitive)?.takeIf { it.isString }?.content
        }.toSet()
        // Only a 200 removes the events sent; anything queued meanwhile stays. A new hub's first
        // accepted sync drops the old hub's queue and shown ids.
        if (fresh) eventsStore.clear() else if (sentIds.isNotEmpty()) {
            withContext(Dispatchers.IO) {
                try {
                    parts.forEach { it.beforeAck(response.raw, sentEvents) }
                    eventsStore.acknowledge(sentIds)
                } catch (e: Exception) {
                    currentCoroutineContext().ensureActive()
                    Telemetry.warn("hub.cache", attrs = mapOf("error" to e.javaClass.simpleName))
                }
            }
        }

        var newLinesVersion: String? = null
        response.lines?.let { block ->
            val accepted = ArrayList<Tidbit>()
            for (item in block.items) {
                val tidbit = TidbitRules.accept(item, now, hubLine = true).tidbit ?: continue
                accepted += tidbit
            }
            tidbitsStore.replace(accepted, now, limit = TidbitsStore.MAX_STORED_LINES)
            newLinesVersion = block.version
        }

        val live = TidbitRules.live(tidbitsStore.state.value.current, now, placeSource())
        val linesCount = live.size
        stateStore.update {
            it.copy(
                linesVersion = newLinesVersion ?: if (fresh) "" else it.linesVersion,
                lastSyncAtMs = now,
                linesCount = linesCount,
                lastResult = HubResult.Ok.wire,
                lastHttpCode = 200,
            )
        }
        updateStatus {
            it.copy(lastSyncAtMs = now, linesCount = linesCount, result = HubResult.Ok, httpCode = 200)
        }
        note(
            trigger = trigger,
            result = HubResult.Ok,
            httpCode = 200,
            lines = linesCount,
            sent = sentEvents.size,
            accepted = response.acceptedEvents,
        )
        return HubSyncOutcome.Ok(linesCount, sentEvents.size, response.acceptedEvents)
    }

    private fun recordFailure(result: HubResult, httpCode: Int?, trigger: String) {
        stateStore.update {
            it.copy(lastResult = result.wire, lastHttpCode = httpCode)
        }
        updateStatus { it.copy(result = result, httpCode = httpCode) }
        note(trigger = trigger, result = result, httpCode = httpCode, lines = null, sent = null, accepted = null)
    }

    private fun noNetwork(): Boolean {
        if (connectivity.network.value != Net.None) return false
        connectivity.refresh()
        return connectivity.network.value == Net.None
    }

    private fun hostOf(url: String): String =
        runCatching { java.net.URI(url).host }.getOrNull()?.takeIf { it.isNotBlank() } ?: url

    private fun updateStatus(transform: (HubStatus) -> HubStatus) {
        synchronized(statusLock) { _status.value = transform(_status.value) }
    }

    /** `hub.sync`: a result name, status codes and counts only — never the address, token or content. */
    private fun note(
        trigger: String,
        result: HubResult,
        httpCode: Int?,
        lines: Int?,
        sent: Int?,
        accepted: Int?,
    ) {
        val attrs = buildMap<String, Any> {
            put("trigger", trigger)
            put("result", result.wire)
            httpCode?.let { put("http_status", it) }
            lines?.let { put("lines", it) }
            sent?.let { put("events_sent", it) }
            accepted?.let { put("events_accepted", it) }
        }
        if (result == HubResult.Ok) {
            Telemetry.event("hub.sync", attrs)
        } else {
            Telemetry.warn("hub.sync", null, attrs)
        }
    }

    private companion object {
        const val FOREGROUND_GAP_MS = 2L * 60 * 1000
        const val EVENT_SYNC_DELAY_MS = 10_000L
        const val MAX_EVENTS_PER_SYNC = 200
        const val MIN_TICK_MS = 250L
        const val MAX_TICK_MS = 60_000L
    }
}
