package com.folio.launcher

import android.app.Application
import android.content.Context
import android.database.ContentObserver
import android.graphics.Rect
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import com.folio.launcher.data.AiApps
import com.folio.launcher.data.AppIndex
import com.folio.launcher.data.AppShortcut
import com.folio.launcher.data.AskProvider
import com.folio.launcher.data.AskProviders
import com.folio.launcher.data.AnswerOutcome
import com.folio.launcher.data.BoardSession
import com.folio.launcher.data.BrainStatus
import com.folio.launcher.data.DefaultApps
import com.folio.launcher.data.FieldInput
import com.folio.launcher.data.FolioBuzz
import com.folio.launcher.data.GoogleSearch
import com.folio.launcher.data.HomeUiState
import com.folio.launcher.data.LaunchableApp
import com.folio.launcher.data.OnboardingStep
import com.folio.launcher.data.OpenCodeApp
import com.folio.launcher.data.OpenCodeClient
import com.folio.launcher.data.OpenCodeLink
import com.folio.launcher.data.OpenRouter
import com.folio.launcher.data.PeekAnswer
import com.folio.launcher.data.PeekAnswerResult
import com.folio.launcher.data.PeekAsk
import com.folio.launcher.data.PeekAskKind
import com.folio.launcher.data.PeekFetch
import com.folio.launcher.data.PeekNotice
import com.folio.launcher.data.PeekServer
import com.folio.launcher.data.Prefs
import com.folio.launcher.data.PrintController
import com.folio.launcher.data.PrintState
import com.folio.launcher.data.QuoteBank
import com.folio.launcher.data.QuoteFit
import com.folio.launcher.data.RailSlot
import com.folio.launcher.data.Ranking
import com.folio.launcher.data.RingerController
import com.folio.launcher.data.RingerVisual
import com.folio.launcher.data.SearchBrain
import com.folio.launcher.data.SearchCache
import com.folio.launcher.data.SearchHint
import com.folio.launcher.data.SearchRoute
import com.folio.launcher.data.SessionBoard
import com.folio.launcher.data.SessionPeek
import com.folio.launcher.data.SessionState
import com.folio.launcher.data.SlotPref
import com.folio.launcher.data.Spotify
import com.folio.launcher.data.UsageData
import com.folio.launcher.data.WallpaperRepository
import com.folio.launcher.hermes.HermesAsk
import com.folio.launcher.hermes.HermesAskState
import com.folio.launcher.hermes.HermesAvailability
import com.folio.launcher.hermes.HermesLive
import com.folio.hermes.ApprovalChoice
import com.folio.launcher.telemetry.Telemetry
import com.folio.launcher.onboarding.AccessGrants
import com.folio.launcher.onboarding.AccessScreen
import com.folio.launcher.onboarding.AccessWalk
import java.time.LocalDate
import java.time.ZoneId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

class HomeViewModel(
    application: Application,
    private val saved: SavedStateHandle,
) : AndroidViewModel(application) {
    private val app = application as FolioApp
    private val prefsStore = app.prefsStore
    private val usageStore = app.usageStore
    private val appsRepo = app.appRepository
    private val ringer = app.ringer

    private val print = PrintController(
        scope = viewModelScope,
        repo = app.wallpaper,
        prefsStore = prefsStore,
        fitQuote = ::fitQuote,
    )

    private val extra = MutableStateFlow(
        ExtraState(
            isDefaultHome = RingerController.isDefaultHome(app),
            grants = grants(),
            systemWallpaperReadable = app.wallpaper.systemWallpaperReadable(),
        ),
    )

    private val railLock = Mutex()

    private val _idleTick = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    val idleTick = _idleTick.asSharedFlow()

    private val _accessRequests = Channel<AccessScreen>(Channel.BUFFERED)

    /** Settings screens the activity should open; it reports back with [onAccessReturned]. */
    val accessRequests: Flow<AccessScreen> = _accessRequests.receiveAsFlow()

    private val searchQuery = MutableStateFlow("")
    private val _searchHint = MutableStateFlow(SearchHint())

    /** Jev's route (and DeepSeek's line) for what's typed in search. Empty without a key. */
    val searchHint: StateFlow<SearchHint> = _searchHint.asStateFlow()

    /** What Jev and DeepSeek said this session, by query; a query typed again needs no call. */
    private val searchCache = SearchCache(viewModelScope)

    /** When OpenRouter's connection was last opened ahead of Jev (elapsedRealtime); null: not yet. */
    private var jevWarmedAt: Long? = null

    private val hermesAsk = HermesAsk(
        parent = viewModelScope,
        connection = { withContext(Dispatchers.IO) { hermesConnection() } },
        renewedConnection = { withContext(Dispatchers.IO) { hermesConnection(forceRefresh = true) } },
        loadSessionId = { prefsStore.data.first().hermesSessionId },
        saveSessionId = { id -> prefsStore.update { it.copy(hermesSessionId = id) } },
    )

    /** The Hermes Ask overlay: exchanges, tool line, approvals. */
    val hermes: StateFlow<HermesAskState> = hermesAsk.state

    private var hermesJob: Job? = null

    /** When Hermes Live was last asked (elapsedRealtime); null until the first ask. */
    private var hermesCheckedAt: Long? = null

    /** When system usage was last read (elapsedRealtime); null until the first read. */
    private var usageQueriedAt: Long? = null

    /** OpenRouter said too many calls: Jev waits until then (elapsedRealtime). */
    private var jevPausedUntil = 0L

    /** A pasted key being checked. Removing the key, or pasting another, drops it before it's saved. */
    private var keyCheck: Job? = null

    /** The OpenCode poll (contract §3): runs only between [onStarted] true and false. */
    private var openCodeJob: Job? = null

    /** When the last board landed (elapsedRealtime): an unreachable link keeps that board 60 s. */
    private var openCodeOkAt: Long? = null

    /** The client for the saved address and password, so its parent cache outlives one read. */
    private var openCodeClient: OpenCodeClient? = null

    /** One board read at a time: the client's parent cache isn't safe to share between ticks. */
    private val openCodeLock = Mutex()

    /**
     * The peek's own read lock, never the board's (brief folio-7-fix note 1): at most one peek
     * fetch in flight, and the poll never waits on it. The client's GETs are quiet, so the two
     * readers share only the immutable base URL/auth and the concurrent directory cache.
     */
    private val peekLock = Mutex()

    /** The peek card's own read: cancelled when the card closes and when Folio stops. */
    private var peekJob: Job? = null

    /**
     * The answer on its way, if any (brief folio-8-fix note 3): one in flight for the whole app,
     * set synchronously at the press and cleared in the launched job's `finally`. No lock: a press
     * while it is set is refused instead of queued.
     */
    private var answerInFlight: AnswerTicket? = null

    /** Every card gets a new token, so an answer can only write back to the card it came from. */
    private var peekSerial = 0L

    /** Where one answer came from: its card instance, and the server it was built for. */
    private data class AnswerTicket(
        val token: Long,
        val openId: String,
        val url: String,
        val password: String,
    )

    /**
     * The openIds that have already buzzed in this process, and when each was last on a board as
     * NeedsYou (elapsedRealtime). One that stops needing you is forgotten only after [BUZZ_GRACE_MS]
     * without a NeedsYou board (brief folio-7c): a flicker to Working and back must not buzz again.
     */
    private val buzzed = HashMap<String, Long>()

    /** Hermes Live signed in or out: check again now, not on the next resume. */
    private val hermesObserver = object : ContentObserver(Handler(Looper.getMainLooper())) {
        override fun onChange(selfChange: Boolean) = refreshHermes(force = true)
    }
    private var hermesObserved = false
    private var hermesVisible = false
    private var started = false

    /** Screen currently open in Settings, and whether it's part of the onboarding walk. */
    private var pendingAccess: AccessScreen?
        get() = saved.get<String>(KEY_PENDING_ACCESS)?.let { name -> AccessScreen.entries.find { it.name == name } }
        set(value) = saved.set(KEY_PENDING_ACCESS, value?.name)
    private var walking: Boolean
        get() = saved.get<Boolean>(KEY_WALKING) ?: false
        set(value) = saved.set(KEY_WALKING, value)

    val state: StateFlow<HomeUiState> = combine(
        prefsStore.data,
        usageStore.data,
        appsRepo.apps,
        combine(ringer.visual, ringer.needsDndAccess) { visual, dnd -> visual to dnd },
        combine(print.state, extra) { p, e -> p to e },
    ) { prefs, usage, apps, (visual, needsDnd), (printState, extraState) ->
        buildState(prefs, usage, apps, visual, needsDnd, printState, extraState)
    }
        .flowOn(Dispatchers.Default)
        .stateIn(
            viewModelScope,
            SharingStarted.Eagerly,
            // The ringer is known now. A Sound placeholder would flash "Vibrate" or "Silent"
            // under the clock when the real state lands.
            HomeUiState(versionName = BuildConfig.VERSION_NAME, mode = ringer.visual.value),
        )

    init {
        print.start()
        viewModelScope.launch {
            combine(prefsStore.data, usageStore.data, appsRepo.apps) { p, u, a -> Triple(p, u, a) }
                .collect { (prefs, usage, apps) ->
                    noteFirstSeen(apps, prefs)
                    recomputeRail(prefs, usage, apps, force = false)
                }
        }
        viewModelScope.launch {
            // Hermes Live installed, updated or removed: check again.
            appsRepo.apps.map { list -> list.any { it.packageName == HermesLive.PACKAGE } }
                .distinctUntilChanged()
                .collect { installed ->
                    watchHermes(installed)
                    refreshHermes(force = true)
                }
        }
        viewModelScope.launch {
            // A Silent the system refused (no DND access) lasts only until the ringer moves; its hint
            // goes with it, or it would come back over a later Silent that took.
            ringer.visual.collect { visual ->
                if (visual == RingerVisual.Silent || !prefsStore.data.first().silentHint) return@collect
                prefsStore.update { p ->
                    if (p.silentHint && ringer.visual.value != RingerVisual.Silent) p.copy(silentHint = false) else p
                }
            }
        }
        viewModelScope.launch {
            // Straight into a real Silent (One UI's Mute, a mode) the look stays Silent and says nothing:
            // the refused one ending does, and takes its hint with it.
            ringer.refusedSilent.collect { refused ->
                if (refused || !prefsStore.data.first().silentHint) return@collect
                prefsStore.update { p -> if (p.silentHint && !ringer.refusedSilent.value) p.copy(silentHint = false) else p }
            }
        }
        viewModelScope.launch { searchQuery.collectLatest(::think) }
        viewModelScope.launch(Dispatchers.Default) {
            // Each app list's labels folded once, here: not on the main thread at search's first keystroke.
            // Jev's last offer goes with the list it was built over, so that list's icons aren't kept.
            appsRepo.apps.collect {
                Ranking.prepareSearch(it)
                searchCache.appsChanged(it)
            }
        }
        viewModelScope.launch {
            combine(app.signals.charge, app.signals.musicPlaying) { charge, playing -> charge to playing }
                .collect { (charge, playing) ->
                    extra.value = extra.value.copy(
                        charging = charge.charging,
                        charge = charge.fraction,
                        musicPlaying = playing,
                    )
                }
        }
    }

    /**
     * Watch Hermes Live's sign-in only while it's installed: Android throws if Folio registers an
     * observer for a provider that isn't there (that crashed Folio 2.3.0 at launch).
     */
    private fun watchHermes(installed: Boolean) {
        if (installed && !hermesObserved) {
            hermesObserved = HermesLive.observe(app, hermesObserver)
        } else if (!installed && hermesObserved) {
            app.contentResolver.unregisterContentObserver(hermesObserver)
            hermesObserved = false
        }
    }

    // The app list and ringer listeners stay: they are FolioApp's, and another MainActivity may still need them.
    override fun onCleared() {
        if (hermesObserved) app.contentResolver.unregisterContentObserver(hermesObserver)
        hermesAsk.close()
        super.onCleared()
    }

    fun skipTrack() {
        app.signals.skip()
    }

    fun previousTrack() {
        app.signals.previous()
    }

    fun playPause(host: Context) {
        app.signals.playPause(host)
    }

    fun openPlayer(host: Context) {
        app.signals.openSession(host)
    }

    fun hideApp(target: LaunchableApp) {
        viewModelScope.launch {
            prefsStore.update { prefs ->
                prefs.copy(
                    hiddenPackages = (prefs.hiddenPackages + target.packageName).distinct(),
                    slots = prefs.slots.map { slot ->
                        if (slot.packageName == target.packageName) SlotPref() else slot
                    },
                )
            }
        }
    }

    fun unhideApp(app: LaunchableApp) {
        viewModelScope.launch {
            prefsStore.update {
                it.copy(hiddenPackages = it.hiddenPackages.filterNot { pkg -> pkg == app.packageName })
            }
        }
    }

    fun requestIdle() {
        _idleTick.tryEmit(Unit)
    }

    private fun grants() = AccessGrants(
        dnd = ringer.hasPolicyAccess(),
        usage = RingerController.hasUsageAccess(app),
        media = app.signals.hasNowPlayingAccess(),
    )

    fun refreshSystemState() {
        ringer.refresh()
        val grants = grants()
        val wasGranted = extra.value.grants.usage
        extra.value = extra.value.copy(
            isDefaultHome = RingerController.isDefaultHome(app),
            grants = grants,
            systemWallpaperReadable = app.wallpaper.systemWallpaperReadable(),
        )
        app.signals.refresh()
        refreshHermes(force = false)
        // Each read makes the system parse every day of events it keeps, and Home resumes all day.
        val now = SystemClock.elapsedRealtime()
        val readUsage = grants.usage && usageQueryDue(now, usageQueriedAt, justGranted = !wasGranted)
        if (readUsage) usageQueriedAt = now
        viewModelScope.launch {
            // Wall clock, as Folio's own launch stamps are: a launch after it is not in this read.
            val readAt = System.currentTimeMillis()
            val stats = when {
                readUsage -> withContext(Dispatchers.IO) { RingerController.queryUsageTimestamps(app, now = readAt) }
                grants.usage -> extra.value.usageTimestamps
                else -> emptyMap()
            }
            extra.value = extra.value.copy(
                usageTimestamps = stats,
                usageReadAt = if (readUsage) readAt else extra.value.usageReadAt,
            )
            recomputeRail(
                prefsStore.data.first(),
                usageStore.data.first(),
                appsRepo.apps.value,
                force = grants.usage && !wasGranted,
            )
            val prefs = prefsStore.data.first()
            if (grants.media && !prefs.mediaHintDismissed) {
                prefsStore.update { it.copy(mediaHintDismissed = true) }
            }
            if (!prefs.accessOffered && grants.all) {
                prefsStore.update { it.copy(accessOffered = true) }
            }
        }
    }

    /** Onboarding "Allow": walk DND → usage → notification access, skipping what's granted. */
    fun startAccessWalk() {
        val next = AccessWalk.next(null, grants())
        if (next == null) {
            skipAccess()
            return
        }
        walking = true
        requestAccess(next)
    }

    /** A single screen, from a hint. */
    fun openAccess(screen: AccessScreen) {
        walking = false
        requestAccess(screen)
    }

    private fun requestAccess(screen: AccessScreen) {
        pendingAccess = screen
        _accessRequests.trySend(screen)
    }

    fun onAccessReturned() {
        val returned = pendingAccess
        pendingAccess = null
        if (returned == AccessScreen.Dnd) onDndAccessReturned()
        refreshSystemState()
        if (returned == AccessScreen.Media) {
            walking = false
            skipAccess()
            return
        }
        if (!walking || returned == null) return
        val next = AccessWalk.next(returned, grants())
        if (next == null) {
            walking = false
            skipAccess()
        } else {
            requestAccess(next)
        }
    }

    fun consumeDndRequest() = ringer.consumeDndRequest()

    private fun onDndAccessReturned() {
        ringer.onDndAccessReturned()
        viewModelScope.launch {
            val granted = ringer.hasPolicyAccess()
            prefsStore.update { it.copy(silentHint = if (granted) false else it.silentHint) }
        }
    }

    fun dismissSilentHint() {
        viewModelScope.launch { prefsStore.update { it.copy(silentHint = false) } }
    }

    fun dismissMediaHint() {
        viewModelScope.launch { prefsStore.update { it.copy(mediaHintDismissed = true) } }
    }

    fun setRinger(visual: RingerVisual) {
        ringer.set(visual)
        if (visual == RingerVisual.Vibrate) FolioBuzz.play(app)
        viewModelScope.launch {
            val hint = visual == RingerVisual.Silent && !ringer.hasPolicyAccess()
            prefsStore.update { it.copy(silentHint = hint) }
        }
    }

    fun launch(app: LaunchableApp, bounds: Rect? = null): Boolean {
        val ok = appsRepo.launch(app, bounds)
        // A paused app (app timer, Focus mode) only shows the system's "App paused": that isn't an open.
        if (ok && !appsRepo.isPaused(app.packageName)) {
            viewModelScope.launch { usageStore.record(app.packageName) }
        }
        return ok
    }

    fun openAppInfo(app: LaunchableApp, bounds: Rect? = null): Boolean {
        return appsRepo.openAppInfo(app, bounds)
    }

    /** A held app's shortcuts for its menu: none unless Folio is Home. Binder calls, read off the main thread. */
    suspend fun shortcuts(app: LaunchableApp): List<AppShortcut> =
        withContext(Dispatchers.IO) { appsRepo.shortcuts(app) }

    /** A shortcut from an app's long-press menu: an open of that app, as a tap on its icon is. */
    fun startShortcut(shortcut: AppShortcut, bounds: Rect? = null): Boolean {
        val ok = appsRepo.startShortcut(shortcut, bounds)
        // A paused app (app timer, Focus mode) only shows the system's "App paused": that isn't an open.
        if (ok && !appsRepo.isPaused(shortcut.packageName)) {
            viewModelScope.launch { usageStore.record(shortcut.packageName) }
        }
        return ok
    }

    fun pin(slotIndex: Int, app: LaunchableApp) {
        viewModelScope.launch {
            prefsStore.update { prefs ->
                val slots = Ranking.railSlots(prefs.slots).map { slot ->
                    if (slot.packageName == app.packageName) SlotPref() else slot
                }.toMutableList()
                slots[slotIndex] = SlotPref(app.packageName, app.activityName, pinned = true)
                prefs.copy(slots = slots)
            }
        }
    }

    fun reorderRail(from: Int, to: Int) {
        val last = Ranking.RAIL_SLOTS - 1
        if (from == to || from !in 0..last || to !in 0..last) return
        viewModelScope.launch {
            prefsStore.update { prefs ->
                val slots = Ranking.railSlots(prefs.slots).toMutableList()
                val item = slots.removeAt(from)
                slots.add(to, item)
                prefs.copy(slots = slots, lastRailDay = today())
            }
        }
    }

    fun resetPins() {
        viewModelScope.launch {
            prefsStore.update { it.copy(slots = Ranking.railSlots(emptyList()), lastRailDay = -1) }
            recomputeRail(prefsStore.data.first(), usageStore.data.first(), appsRepo.apps.value, force = true)
        }
    }

    fun setShowClock(show: Boolean) {
        viewModelScope.launch { prefsStore.update { it.copy(showClock = show) } }
    }

    fun setDiagnostics(on: Boolean) {
        viewModelScope.launch { prefsStore.update { it.copy(diagnostics = on) } }
    }

    private fun askProviders(): List<AskProvider> = AskProviders.list(
        // Signed in counts while the server is out of reach: Ask stays on Hermes and says so.
        hermesReady = extra.value.hermes.signedIn,
        installed = AiApps.installed(appsRepo.apps.value),
    )

    fun cycleAi() {
        viewModelScope.launch {
            val providers = askProviders()
            prefsStore.update { prefs ->
                prefs.copy(aiPackage = AskProviders.cycle(prefs.aiPackage, providers))
            }
        }
    }

    /** Hand [prompt] to the chosen Ask provider. With Hermes chosen this is a Hermes Live call, never another app. */
    fun openAi(host: Context, prompt: String) {
        val packages = appsRepo.apps.value.map { it.packageName }.toSet()
        // state.aiPackage is the resolved provider's key, so this lands on the same provider the UI shows.
        when (val provider = AskProviders.resolve(state.value.aiPackage, askProviders()) ?: return) {
            AskProvider.Hermes -> callHermes(host, prompt)
            is AskProvider.App -> {
                val pkg = AiApps.matchedPackage(provider.kind, packages) ?: return
                if (AiApps.open(host, provider.kind, prompt, pkg) && !appsRepo.isPaused(pkg)) {
                    viewModelScope.launch { usageStore.record(pkg) }
                }
            }
        }
    }

    /** Start a Hermes Live voice call, with [prompt] as its first request when typed. */
    fun callHermes(host: Context, prompt: String) {
        if (HermesLive.startCall(host, prompt)) {
            viewModelScope.launch { usageStore.record(HermesLive.PACKAGE) }
        }
    }

    /** Settings → Hermes: open Hermes Live (to sign in), or its release page when absent. */
    fun openHermesLive(host: Context) {
        if (!HermesLive.open(host)) HermesLive.openReleases(host)
    }

    /**
     * Re-read whether Hermes Live is installed and signed in. Off the main thread; never blocks resume.
     * A resume (not [force]) asks only while Hermes is out of reach or signed out, at most every few
     * minutes ([HermesLive.resumeCheckDue]); Hermes Live announces sign-in and sign-out itself.
     */
    fun refreshHermes(force: Boolean = true) {
        val now = SystemClock.elapsedRealtime()
        if (!force && !HermesLive.resumeCheckDue(extra.value.hermes, hermesCheckedAt, now)) return
        if (hermesJob?.isActive == true) return
        hermesCheckedAt = now
        hermesJob = viewModelScope.launch {
            val availability = withContext(Dispatchers.IO) {
                val installed = HermesLive.isInstalled(app)
                HermesLive.availability(installed, if (installed) HermesLive.query(app) else null)
            }
            extra.value = extra.value.copy(hermes = availability)
        }
    }

    /** Only Hermes Live's own provider; nothing when it is not installed. */
    private fun hermesConnection(forceRefresh: Boolean = false) =
        if (HermesLive.isInstalled(app)) HermesLive.query(app, forceRefresh) else null

    /** The Hermes overlay is on screen (or gone). The gateway is connected only while it is, and Folio is started. */
    fun onHermesVisible(visible: Boolean) {
        hermesVisible = visible
        if (visible) refreshHermes(force = true)
        syncHermes()
    }

    fun onStarted(isStarted: Boolean) {
        started = isStarted
        syncHermes()
        // The OpenCode board is read only while Folio is up: at once, then every 5 s (contract §3).
        if (isStarted) {
            startOpenCodePoll()
        } else {
            stopOpenCodePoll()
            // The peek's fetch runs only while Folio is showing too: leaving closes the card.
            closePeek()
        }
    }

    private fun syncHermes() {
        if (hermesVisible && started) hermesAsk.attach() else hermesAsk.detach()
    }

    fun askHermes(text: String) = hermesAsk.ask(text)

    fun stopHermes() = hermesAsk.stop()

    fun newHermesSession() = hermesAsk.newSession()

    fun answerHermesApproval(choice: ApprovalChoice) = hermesAsk.approve(choice)

    fun answerHermesClarify(answers: Map<String, String?>) = hermesAsk.clarify(answers)

    fun openGoogleSearch(host: Context) {
        if (GoogleSearch.open(host)) {
            viewModelScope.launch { usageStore.record(GoogleSearch.PACKAGE) }
        }
    }

    fun onSearchQuery(query: String) {
        searchQuery.value = query.trim()
    }

    /** Search opened: with a key, open OpenRouter's connection now, so Jev's first answer doesn't wait on DNS, TCP and TLS. */
    fun onSearchOpened() {
        viewModelScope.launch {
            val key = prefsStore.data.first().openRouterKey
            val now = SystemClock.elapsedRealtime()
            if (!jevMayAsk(key) || !SearchBrain.warmDue(now, jevWarmedAt)) return@launch
            jevWarmedAt = now
            OpenRouter(key).warm()
        }
    }

    /**
     * Once per keystroke; collectLatest moves on when the next one arrives. A query asked before
     * shows its route at once; a new one is asked once typing pauses, and that call finishes even
     * if typing moves on (into [searchCache], for a backspace).
     */
    private suspend fun think(query: String) {
        _searchHint.value = SearchHint(query = query)
        val key = prefsStore.data.first().openRouterKey
        if (!jevMayAsk(key)) return
        if (query.length < SearchBrain.MIN_CHARS) return
        val apps = appsRepo.apps.value
        val offer = withContext(Dispatchers.Default) {
            if (!SearchBrain.worthAsking(query, apps)) return@withContext null
            searchCache.offer(apps, state.value.launches)
        } ?: return
        // In already (a backspace, a retype) or on its way: no pause, and no second call.
        val known = searchCache.answers(key, offer, query)
        if (known == null) delay(SearchBrain.PAUSE_MS)
        val asked = known ?: searchCache.ask(key, offer, query) {
            val router = OpenRouter(key)
            router.decide(SearchBrain.state(query), offer.questions).also { noteJevStatus(key, router) }
        }
        val answers = asked.await() ?: return
        val route = when (val picked = SearchBrain.route(query, answers)) {
            SearchRoute.Ask -> if (state.value.aiLabel.isEmpty()) SearchRoute.Web else picked
            else -> picked
        } ?: return
        when (route) {
            is SearchRoute.App -> {
                val app = offer.options[route.name] ?: return
                _searchHint.value = SearchHint(query, route, app = app)
            }
            SearchRoute.Answer -> {
                val written = searchCache.line(key, query)
                if (written?.isCompleted != true) _searchHint.value = SearchHint(query, route, answering = true)
                // Jev's route came from memory, so typing may not have paused yet.
                if (written == null && known != null) delay(SearchBrain.PAUSE_MS)
                val writing = written ?: searchCache.write(key, query) {
                    val router = OpenRouter(key)
                    // DeepSeek's SKIP is kept, as ""; no answer at all is null, and asked again next time.
                    router.write(SearchBrain.ANSWER_SYSTEM, query).also { noteJevStatus(key, router) }
                        ?.let { SearchBrain.cleanAnswer(it).orEmpty() }
                }
                val line = writing.await()
                _searchHint.value = if (!line.isNullOrEmpty()) {
                    SearchHint(query, route, answer = line)
                } else {
                    SearchHint(query, SearchRoute.Web)
                }
            }
            else -> _searchHint.value = SearchHint(query, route)
        }
    }

    /** A search route that was tapped or entered. App routes launch through [launch]. */
    fun follow(host: Context, route: SearchRoute, query: String) {
        when (route) {
            is SearchRoute.App -> Unit
            SearchRoute.Web -> openWeb(host, query)
            // HomeScreen sends these to the Hermes overlay when Hermes is chosen; openAi never opens another app then.
            SearchRoute.Answer, SearchRoute.Ask ->
                if (state.value.aiLabel.isNotEmpty()) openAi(host, query) else openWeb(host, query)
            is SearchRoute.Music -> if (Spotify.search(host, route.term)) {
                viewModelScope.launch { usageStore.record(Spotify.PACKAGE) }
            }
        }
    }

    private fun openWeb(host: Context, query: String) {
        if (GoogleSearch.search(host, query)) {
            viewModelScope.launch { usageStore.record(GoogleSearch.PACKAGE) }
        }
    }

    /** Jev's quote for a new Bing print, from the shortlist the daily pick heads. Null without a key. */
    private suspend fun fitQuote(shot: WallpaperRepository.BingShot, salt: Int): Int? {
        val key = prefsStore.data.first().openRouterKey
        if (!jevMayAsk(key)) return null
        val quotes = QuoteBank.load(app)
        val shortlist = QuoteFit.shortlist(quotes.size, QuoteBank.todayIndex(), salt)
        val (photo, questions) = QuoteFit.request(QuoteFit.describe(shot.caption, shot.credit), quotes, shortlist)
        val router = OpenRouter(key)
        val answers = router.decide(photo, questions)
        noteJevStatus(key, router)
        return answers?.let { QuoteFit.pick(it, shortlist) }
    }

    /** With a key OpenRouter hasn't refused or found out of credit, and not just after "too many calls". */
    private fun jevMayAsk(key: String): Boolean =
        jevMayAsk(key, extra.value.brain) && SystemClock.elapsedRealtime() >= jevPausedUntil

    /**
     * After [router]'s call with [key]. A refused key, or one out of credit or over its limit, stops
     * Jev until Settings: every call would fail the same way. Too many calls pauses it for a minute.
     */
    private suspend fun noteJevStatus(key: String, router: OpenRouter) {
        val httpStatus = router.lastStatus
        if (httpStatus == OpenRouter.RATE_LIMITED) jevPausedUntil = SystemClock.elapsedRealtime() + JEV_PAUSE_MS
        val status = OpenRouter.keyStatus(httpStatus, overLimit = router.lastOverLimit) ?: return
        // A call that went out with the key before a new paste says nothing about the new one.
        if (extra.value.pasted == BrainStatus.Checking || prefsStore.data.first().openRouterKey != key) return
        // News about the saved key: the row says so over an older refused paste.
        extra.value = extra.value.copy(brain = status, pasted = null)
    }

    /** Text from the clipboard in Settings. False if it isn't an OpenRouter key. */
    fun setOpenRouterKey(text: String): Boolean {
        val key = text.trim()
        if (!OpenRouter.looksLikeKey(key)) return false
        extra.value = extra.value.copy(pasted = BrainStatus.Checking)
        keyCheck?.cancel()
        keyCheck = viewModelScope.launch {
            val checked = OpenRouter(key).check()
            val paste = pasteChecked(checked, extra.value.brain)
            if (paste.save) {
                prefsStore.update { it.copy(openRouterKey = key) }
                jevPausedUntil = 0L
            }
            extra.value = extra.value.copy(brain = paste.brain, pasted = paste.pasted)
        }
        return true
    }

    /** Settings › Jev tapped with no new key after OpenRouter said this one is out of credit: try it again. */
    fun retryOpenRouterKey() {
        if (extra.value.brain == BrainStatus.NoCredit) extra.value = extra.value.copy(brain = null)
    }

    fun clearOpenRouterKey() {
        keyCheck?.cancel()
        extra.value = extra.value.copy(brain = null, pasted = null)
        _searchHint.value = SearchHint()
        searchCache.clear()
        viewModelScope.launch { prefsStore.update { it.copy(openRouterKey = "") } }
    }

    /** Settings' OpenCode row: an https address (scheme, host and optional port). False if it isn't one. */
    fun setOpenCodeAddress(text: String): Boolean {
        val url = OpenCodeClient.parseAddress(text) ?: return false
        viewModelScope.launch {
            val saved = prefsStore.data.first().openCodeUrl
            // A new host can't be read with the old password: forget it, and its board, and ask again.
            val moved = saved.isNotEmpty() && saved != url
            prefsStore.update { prefs ->
                if (moved) prefs.copy(openCodeUrl = url, openCodePassword = "") else prefs.copy(openCodeUrl = url)
            }
            if (moved) {
                stopOpenCodePoll()
                openCodeClient = null
                forgetOpenCode()
            } else {
                restartOpenCodePoll()
            }
        }
        return true
    }

    /** Settings' OpenCode row: the server password, then a read now. */
    fun setOpenCodePassword(text: String) {
        val password = text.trim()
        if (password.isEmpty()) return
        viewModelScope.launch {
            prefsStore.update { it.copy(openCodePassword = password) }
            restartOpenCodePoll()
        }
    }

    /** Settings' OpenCode row tapped with both saved: ask again now, refused password or not. */
    fun retryOpenCode() = restartOpenCodePoll()

    /** Hold on Settings' OpenCode row: both go, and so does the poll. */
    fun clearOpenCode() {
        stopOpenCodePoll()
        openCodeClient = null
        forgetOpenCode()
        viewModelScope.launch { prefsStore.update { it.copy(openCodeUrl = "", openCodePassword = "") } }
    }

    /**
     * The peek card's button: that session in the OpenCode app, or nothing when it isn't installed
     * (contract §4). Nothing here can throw into Home.
     */
    fun openSession(host: Context, sessionId: String) {
        OpenCodeApp.open(host, sessionId)
    }

    /**
     * A tap on the rail (brief folio-7): the peek card for that row's session, not the app. The card
     * is drawn from the row at once and filled by [peekLoop]; opening it while another is open
     * replaces it (and cancels the read for the one before).
     */
    fun openPeek(session: BoardSession) {
        peekJob?.cancel()
        peekJob = null
        val installed = runCatching {
            app.packageManager.getLaunchIntentForPackage(OpenCodeApp.PACKAGE) != null
        }.getOrDefault(false)
        extra.update {
            it.copy(
                peek = SessionPeek(
                    openId = session.openId,
                    rootId = session.rootId,
                    title = session.title,
                    state = session.state,
                    sinceMs = session.sinceMs,
                    openInstalled = installed,
                    readAtMs = System.currentTimeMillis(),
                    token = ++peekSerial,
                ),
            )
        }
        peekJob = viewModelScope.launch { peekLoop() }
    }

    /** The card's drag down, a tap outside it, Back, or Home: the read stops with it. */
    fun closePeek() {
        peekJob?.cancel()
        peekJob = null
        extra.update { if (it.peek == null) it else it.copy(peek = null) }
    }

    /**
     * Send on the peek card's question (briefs folio-8 and folio-8-fix): the pure builder decides,
     * and only a valid form goes out — as one POST, only if the same form id and the fingerprint of
     * what was shown still match the server's read. Nothing here throws into Home, nothing is ever
     * retried, and a press while another answer is in flight is refused, not queued.
     */
    fun sendFormAnswer(askId: String, fingerprint: String, inputs: Map<Int, FieldInput>) {
        val peek = extra.value.peek ?: return
        if (answerInFlight != null) {
            noticeStillSending(askId)
            return
        }
        if (peek.sendingId.isNotEmpty() || peek.awaitingRefresh) return
        val ask = peek.asks.firstOrNull { it.id == askId && it.kind == PeekAskKind.Question && it.display().answerable } ?: return
        val answer = (PeekAnswer.build(ask.fields, inputs) as? PeekAnswerResult.Ready)?.answer ?: return
        startAnswer(ask, fingerprint) { client -> client.replyForm(ask.sessionId, ask.id, fingerprint, answer) }
    }

    /** Deny or approve a permission once (never "always"): one POST, only if id and fingerprint match. */
    fun answerPermission(askId: String, fingerprint: String, approve: Boolean) {
        val peek = extra.value.peek ?: return
        if (answerInFlight != null) {
            noticeStillSending(askId)
            return
        }
        if (peek.sendingId.isNotEmpty() || peek.awaitingRefresh) return
        val ask = peek.asks.firstOrNull { it.id == askId && it.kind == PeekAskKind.Permission } ?: return
        // Deny needs only the request id; approve also needs the whole request shown (note 5).
        val usable = ask.display().let { if (approve) it.approvable else it.answerable }
        if (!usable) return
        startAnswer(ask, fingerprint) { client -> client.replyPermission(ask.sessionId, ask.id, fingerprint, approve) }
    }

    /**
     * One answer, one POST, one at a time app-wide (folio-8-fix notes 3 and 10; folio-8b notes 3
     * and 8). The ticket is set synchronously before the launch, so a second press — on this card
     * or another — is refused and told so. Its server is copied from the card's own read, never
     * chosen by a fresh preferences read; if the preferences have moved since, nothing is sent. The
     * job outlives the card: a dismiss does not cancel a request already on the wire, and
     * [applyAnswer] writes only to the card instance the press came from. Nothing it calls can
     * throw out of it: cancellation is rethrown and every other failure becomes "unknown".
     */
    private fun startAnswer(ask: PeekAsk, fingerprint: String, call: suspend (OpenCodeClient) -> AnswerOutcome) {
        val peek = extra.value.peek ?: return
        val server = peek.server ?: return
        val kind = if (ask.kind == PeekAskKind.Permission) "permission" else "form"
        if (answerInFlight != null) {
            noticeStillSending(ask.id)
            return
        }
        val ticket = AnswerTicket(peek.token, peek.openId, server.url, server.password)
        answerInFlight = ticket
        extra.update { state ->
            val card = state.peek ?: return@update state
            state.copy(peek = card.copy(sendingId = ask.id, notice = null))
        }
        viewModelScope.launch {
            try {
                val latest = try {
                    prefsStore.data.first()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    null
                }
                val sameServer = latest != null && latest.openCodeUrl == ticket.url &&
                    latest.openCodePassword == ticket.password
                val outcome = if (!sameServer) {
                    // The card was read from a server that is no longer the saved one: nothing sent.
                    AnswerOutcome.ServerChanged
                } else {
                    try {
                        // That client, for the ticket's server, never one chosen by a prefs read.
                        call(clientFor(ticket.url, ticket.password))
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        AnswerOutcome.Unknown
                    }
                }
                try {
                    applyAnswer(ticket, ask, fingerprint, kind, outcome)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    answerUnknown(ticket, ask, fingerprint, kind)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // The prefs read or the bookkeeping failed: nothing more is known, so say so once.
                answerUnknown(ticket, ask, fingerprint, kind)
            } finally {
                answerInFlight = null
                // The card's in-flight mark goes with the ticket, whatever happened, if it is open.
                clearSendingId(ticket)
            }
        }
    }

    /** The last-resort outcome: "couldn't tell", itself unable to throw out of the launched job. */
    private suspend fun answerUnknown(ticket: AnswerTicket, ask: PeekAsk, fingerprint: String, kind: String) {
        try {
            applyAnswer(ticket, ask, fingerprint, kind, AnswerOutcome.Unknown)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // Nothing more can be said; the card's finally clears its in-flight mark.
        }
    }

    /** Clears the card's in-flight mark when the card the ticket came from is still the open one. */
    private fun clearSendingId(ticket: AnswerTicket) {
        extra.update { state ->
            val card = state.peek
            if (card == null || card.token != ticket.token) {
                state
            } else {
                state.copy(peek = card.copy(sendingId = ""))
            }
        }
    }

    /** What the answer attempt said, what the board does next, and the one telemetry event it sends. */
    private suspend fun applyAnswer(
        ticket: AnswerTicket,
        ask: PeekAsk,
        fingerprint: String,
        kind: String,
        outcome: AnswerOutcome,
    ) {
        // Telemetry records the attempt whatever happens to it below: names and codes only. A
        // server change and "not set" sent nothing, so they say nothing.
        if (outcome != AnswerOutcome.NotSet && outcome != AnswerOutcome.ServerChanged) {
            val result = when (outcome) {
                is AnswerOutcome.Sent -> "sent"
                is AnswerOutcome.Gone, is AnswerOutcome.NotFound, is AnswerOutcome.Changed -> "gone"
                is AnswerOutcome.Refused -> "refused"
                AnswerOutcome.Unauthorized -> "refused"
                AnswerOutcome.Unknown, AnswerOutcome.Unreachable -> "unknown"
                AnswerOutcome.NotSet, AnswerOutcome.ServerChanged -> "unknown"
            }
            val status = when (outcome) {
                is AnswerOutcome.Sent -> outcome.status
                is AnswerOutcome.Gone -> outcome.status
                is AnswerOutcome.NotFound -> outcome.status
                is AnswerOutcome.Refused -> outcome.status
                AnswerOutcome.Unauthorized -> 401
                else -> null
            }
            // Never let telemetry (or its endpoint) take the answer's bookkeeping down with it.
            runCatching {
                Telemetry.event(
                    "opencode.answer",
                    buildMap {
                        put("kind", kind)
                        put("result", result)
                        if (status != null) put("http_status", status.toString())
                    },
                )
            }
        }
        val latest = try {
            prefsStore.data.first()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            null
        }
        val sameServer = latest != null && ticket.url.isNotEmpty() &&
            latest.openCodeUrl == ticket.url && latest.openCodePassword == ticket.password
        val sameCard = extra.value.peek?.let { it.token == ticket.token && it.openId == ticket.openId } == true
        if (outcome == AnswerOutcome.ServerChanged) {
            // Nothing was sent: say so once on the card the press came from, and leave the board be.
            if (sameCard) {
                extra.update { state ->
                    val card = state.peek ?: return@update state
                    if (card.token != ticket.token) return@update state
                    state.copy(peek = card.copy(notice = PeekNotice(ask.id, SERVER_CHANGED)))
                }
            }
            return
        }
        if (outcome == AnswerOutcome.Unauthorized) {
            // A 401 may close or change only the card the press came from; another card's is
            // dropped (telemetry only). A moved server's card is closed without stopping the new one.
            if (sameCard) {
                if (sameServer) noteUnauthorized() else closePeek()
            }
            return
        }
        if (outcome == AnswerOutcome.NotSet) {
            if (sameCard) closePeek()
            return
        }
        val text = when (outcome) {
            is AnswerOutcome.Sent -> "Sent."
            is AnswerOutcome.Gone -> "Already answered."
            is AnswerOutcome.Changed -> "That changed. Look again."
            is AnswerOutcome.NotFound -> "Not sent: OpenCode no longer has that. Check there."
            is AnswerOutcome.Refused -> "OpenCode refused that (${outcome.status})."
            AnswerOutcome.Unknown -> "Couldn't tell if that was sent. Check in OpenCode."
            AnswerOutcome.Unreachable -> "OpenCode isn't answering."
            AnswerOutcome.Unauthorized, AnswerOutcome.NotSet, AnswerOutcome.ServerChanged -> ""
        }
        // Anything that changed the asks (or may have) makes the board re-probe on its next tick.
        if (sameServer && changes(outcome)) clientFor(ticket.url, ticket.password).reprobeNextTick()
        // Only the card instance the press came from is written to, and only its own server; a
        // card closed and reopened (or a paste in between) is a different one, and is left alone.
        if (sameCard && sameServer) {
            extra.update { state ->
                val card = state.peek ?: return@update state
                if (card.token != ticket.token) return@update state
                state.copy(
                    peek = card.copy(
                        sendingId = "",
                        notice = if (text.isEmpty()) card.notice else PeekNotice(ask.id, text),
                        // An uncertain outcome leaves no control live until the card re-reads.
                        awaitingRefresh = card.awaitingRefresh || outcome == AnswerOutcome.Unknown,
                    ),
                )
            }
            if (changes(outcome)) refreshPeek()
        }
    }

    /** A press while another answer is in flight says so on the open card, and sends nothing. */
    private fun noticeStillSending(askId: String) {
        extra.update { state ->
            val card = state.peek ?: return@update state
            state.copy(peek = card.copy(notice = PeekNotice(askId, STILL_SENDING)))
        }
    }

    /** True when the ask may have changed on the server: the card re-reads and the board re-probes. */
    private fun changes(outcome: AnswerOutcome): Boolean = when (outcome) {
        is AnswerOutcome.Sent, is AnswerOutcome.Gone, is AnswerOutcome.Changed, is AnswerOutcome.NotFound -> true
        AnswerOutcome.Unknown -> true
        else -> false
    }

    /** A refused password anywhere (a read or an answer): stop, as the poll does, until a new paste. */
    private fun noteUnauthorized() {
        openCodeOkAt = null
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
     * The card's read: at once, then every 5 s while it is open, cancelled on close and on stop.
     * It takes the same lock as the board, so the client is never touched by two reads at once.
     */
    private suspend fun peekLoop() {
        while (true) {
            refreshPeek()
            // The card closed, or the link was refused: this read's job is done.
            if (extra.value.peek == null || extra.value.openCodeLink == OpenCodeLink.Unauthorized) return
            delay(OPENCODE_TICK_MS)
        }
    }

    /** One peek read, applied only if the card is still the one it was for. Nothing throws into Home. */
    private suspend fun refreshPeek() {
        val opened = extra.value.peek ?: return
        val prefs = try {
            prefsStore.data.first()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return
        }
        if (prefs.openCodeUrl.isEmpty() || prefs.openCodePassword.isEmpty()) {
            closePeek()
            return
        }
        val fetch = try {
            peekLock.withLock {
                clientFor(prefs.openCodeUrl, prefs.openCodePassword).peek(opened.openId, opened.rootId)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            PeekFetch(OpenCodeLink.Unreachable, null)
        }
        // A paste while the read was on its way has its own card: this answer is another server's
        // (the poll's guard at openCodeTick). Drop it without touching the link or the board.
        val latest = try {
            prefsStore.data.first()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return
        }
        if (latest.openCodeUrl != prefs.openCodeUrl || latest.openCodePassword != prefs.openCodePassword) return
        val current = extra.value.peek ?: return
        if (current.token != opened.token) return
        // 404 on the session: it is gone, so the card closes instead of retrying every 5 s.
        if (fetch.gone) {
            closePeek()
            return
        }
        when (fetch.link) {
            OpenCodeLink.Ok -> {
                val data = fetch.data ?: return
                extra.update {
                    val peek = it.peek
                    if (peek == null || peek.token != opened.token) {
                        it
                    } else {
                        it.copy(
                            peek = peek.copy(
                                project = data.project,
                                said = data.said,
                                saidFailed = data.saidFailed,
                                asks = data.asks,
                                asksFailed = data.asksFailed,
                                readAtMs = System.currentTimeMillis(),
                                loading = false,
                                failed = false,
                                // Only a read where both the forms and the permissions landed
                                // clears an uncertain outcome (folio-8b note 7).
                                awaitingRefresh = if (data.asksFailed) peek.awaitingRefresh else false,
                                // The server this card's data came from, for the press's ticket.
                                server = PeekServer(prefs.openCodeUrl, prefs.openCodePassword),
                            ),
                        )
                    }
                }
            }
            // As the poll handles it: a refused password stops the reads until it is pasted again.
            OpenCodeLink.Unauthorized -> {
                noteUnauthorized()
                return
            }
            OpenCodeLink.NotSet -> closePeek()
            else -> extra.update {
                val peek = it.peek
                if (peek == null || peek.token != opened.token) it else it.copy(peek = peek.copy(loading = false, failed = true))
            }
        }
    }

    /**
     * The card's header follows the board while it is open (a row answered at the desk moves on, and
     * its asks are no longer drawn). A row that left the board keeps its last header.
     */
    private fun syncPeekHeader(board: SessionBoard) {
        val current = extra.value.peek ?: return
        val row = board.sessions.firstOrNull { it.openId == current.openId } ?: return
        extra.update {
            val peek = it.peek
            if (peek == null || peek.openId != current.openId) {
                it
            } else {
                it.copy(
                    peek = peek.copy(
                        rootId = row.rootId,
                        title = row.title,
                        state = row.state,
                        sinceMs = row.sinceMs,
                    ),
                )
            }
        }
    }

    /**
     * Brief folio-7, behaviour 1, with folio-7c's grace: a board row that needs you, whose openId
     * hasn't buzzed in this process, buzzes once. One buzz per board update at most, never for
     * Working/Failed/Done, never while Folio is stopped. An openId that stops needing you is
     * forgotten only after [BUZZ_GRACE_MS] of board updates without a NeedsYou row for it, so a
     * short flicker to Working and back does not buzz again, while a session answered at the desk
     * that asks again a minute later does.
     */
    private fun noteBuzz(board: SessionBoard) {
        if (!started) return
        val now = SystemClock.elapsedRealtime()
        val needing = board.sessions.filter { it.state == SessionState.NeedsYou }.map { it.openId }
        val fresh = needing.firstOrNull { it !in buzzed }
        // Still waiting: its memory is kept fresh, so the grace counts from its last NeedsYou board.
        for (id in needing) if (id in buzzed) buzzed[id] = now
        // Absent from every NeedsYou row for the whole grace: forgotten, so it can buzz again.
        buzzed.entries.removeAll { (id, seenAt) -> id !in needing && now - seenAt > BUZZ_GRACE_MS }
        if (fresh == null) return
        buzzed[fresh] = now
        FolioBuzz.play(app)
    }

    /** Leaves the board and its status empty: nothing set up, nothing to show. */
    private fun forgetOpenCode() {
        openCodeOkAt = null
        peekJob?.cancel()
        peekJob = null
        extra.update { it.copy(openCodeLink = null, openCode = null, openCodeReadAtMs = 0L, peek = null) }
    }

    /**
     * The single OpenCode mechanism (contract §3): one loop in the ViewModel's scope, cancelled on
     * stop. It refuses to start again after a 401 — the password is wrong or changed, and every
     * read would fail the same way — until a paste clears that ([restartOpenCodePoll]).
     */
    private fun startOpenCodePoll() {
        stopOpenCodePoll()
        // Contract §3: only while Folio is started. A paste while stopped is read on the next start.
        if (!started) return
        if (extra.value.openCodeLink == OpenCodeLink.Unauthorized) return
        // A board outlives a stop only inside the 60 s hold: older than that, it goes before the
        // first read, so home doesn't show yesterday's sessions while the link is being re-read.
        val okAt = openCodeOkAt
        if (okAt == null || SystemClock.elapsedRealtime() - okAt > OPENCODE_HOLD_MS) {
            openCodeOkAt = null
            extra.update { it.copy(openCode = null, openCodeReadAtMs = 0L) }
        }
        openCodeClient?.startSchedule()
        openCodeJob = viewModelScope.launch { pollOpenCode() }
    }

    private fun stopOpenCodePoll() {
        openCodeJob?.cancel()
        openCodeJob = null
    }

    /** A paste, a retry or a hold: Settings says Checking, and the first tick is straight away. */
    private fun restartOpenCodePoll() {
        extra.update { it.copy(openCodeLink = null) }
        startOpenCodePoll()
    }

    /**
     * First read at once, then every 5 s while Folio is started. Nothing it does may throw into
     * Home: a failed tick is [openCodeFailed], and the next tick is the retry.
     */
    private suspend fun pollOpenCode() {
        while (true) {
            try {
                if (openCodeTick()) return
            } catch (e: CancellationException) {
                // Our own job cancelled (Folio stopped, or a new poll replaced this one) ends the
                // loop; a timeout inside the tick is not that, and is a failed read like any other.
                currentCoroutineContext().ensureActive()
                openCodeFailed()
            } catch (e: Exception) {
                openCodeFailed()
            }
            delay(OPENCODE_TICK_MS)
        }
    }

    /**
     * A read that failed, however it failed: the link is [OpenCodeLink.Unreachable] and the last
     * board is held 60 s after the last Ok one, then let go (contract §3). One function on purpose:
     * a tick that throws must not leave its board on home forever.
     */
    private fun openCodeFailed() {
        val okAt = openCodeOkAt
        val held = okAt != null && SystemClock.elapsedRealtime() - okAt <= OPENCODE_HOLD_MS
        extra.update {
            it.copy(
                openCodeLink = OpenCodeLink.Unreachable,
                openCode = if (held) it.openCode else null,
                openCodeReadAtMs = if (held) it.openCodeReadAtMs else 0L,
            )
        }
        if (!held) openCodeOkAt = null
    }

    /** One read. True ends the loop, after a refused password; every other outcome goes on. */
    private suspend fun openCodeTick(): Boolean = openCodeLock.withLock {
        val prefs = prefsStore.data.first()
        if (prefs.openCodeUrl.isEmpty() || prefs.openCodePassword.isEmpty()) {
            // Contract §3: no request at all until both are set. The next tick looks again.
            forgetOpenCode()
            return@withLock false
        }
        val fetch = clientFor(prefs.openCodeUrl, prefs.openCodePassword).fetch()
        // A paste while the read was on its way has its own first tick: this one's rows are
        // another server's now.
        val latest = prefsStore.data.first()
        if (latest.openCodeUrl != prefs.openCodeUrl || latest.openCodePassword != prefs.openCodePassword) {
            return@withLock false
        }
        val now = SystemClock.elapsedRealtime()
        when (fetch.link) {
            OpenCodeLink.Ok -> {
                openCodeOkAt = now
                extra.update {
                    it.copy(
                        openCodeLink = OpenCodeLink.Ok,
                        openCode = fetch.board,
                        openCodeReadAtMs = System.currentTimeMillis(),
                    )
                }
                // Brief folio-7: a row that has just started needing you buzzes, once per update.
                val board = fetch.board
                if (board != null) {
                    noteBuzz(board)
                    syncPeekHeader(board)
                }
            }
            // Contract §3: stop until the address or password changes. Never another server's rows.
            OpenCodeLink.Unauthorized -> {
                openCodeOkAt = null
                extra.update { it.copy(openCodeLink = OpenCodeLink.Unauthorized, openCode = null, openCodeReadAtMs = 0L) }
                return@withLock true
            }
            OpenCodeLink.NotSet -> forgetOpenCode()
            else -> openCodeFailed()
        }
        false
    }

    /** The one client for [url] and [password]: a different pair replaces it, and its parent cache. */
    private fun clientFor(url: String, password: String): OpenCodeClient {
        val cached = openCodeClient
        if (cached != null && cached.serves(url, password)) return cached
        return OpenCodeClient(url, password).also { openCodeClient = it }
    }

    fun skipRole() {
        viewModelScope.launch {
            prefsStore.update { it.copy(skippedRole = true) }
        }
    }

    fun skipWallpaper() {
        viewModelScope.launch {
            prefsStore.update { it.copy(skippedWallpaper = true) }
        }
    }

    fun skipAccess() {
        viewModelScope.launch {
            prefsStore.update { it.copy(accessOffered = true) }
        }
    }

    fun setWallpaper(uri: Uri) = print.setFromUri(uri)

    /** Settings › Your photos: what the picker handed back, copied in before its grant ends. */
    fun setPhotos(uris: List<Uri>) = print.setRoll(uris)

    fun useSystemWallpaper() = print.useSystem()

    /** Double-tap: the next of your photos while the print is one, else the next Bing. */
    fun nextPrint() = print.next()

    /** Settings › Bing print: a Bing, leaving your photos. */
    fun nextBingPrint() = print.nextBing()

    fun previousPrint() = print.previous()

    fun ensureTodaysPrint() = print.ensureToday()

    private suspend fun noteFirstSeen(apps: List<LaunchableApp>, prefs: Prefs) {
        if (apps.isEmpty()) return
        val known = prefs.firstSeen
        val isInitial = known.isEmpty()
        val now = System.currentTimeMillis()
        val added = HashMap<String, Long>()
        for (item in apps) {
            if (item.packageName !in known && item.packageName !in added) {
                added[item.packageName] = if (isInitial) 0L else now
            }
        }
        if (added.isNotEmpty()) {
            prefsStore.update { it.copy(firstSeen = it.firstSeen + added) }
        }
    }

    private suspend fun recomputeRail(
        prefs: Prefs,
        usage: UsageData,
        apps: List<LaunchableApp>,
        force: Boolean,
    ) {
        if (apps.isEmpty() || !railLock.tryLock()) return
        try {
            val today = today()
            val index = AppIndex(apps)
            val currentSlots = Ranking.railSlots(prefs.slots)
            val stale = currentSlots.any { slot ->
                slot.packageName != null && (
                    index.find(slot.packageName, slot.activityName) == null ||
                        slot.packageName in prefs.hiddenPackages
                    )
            }
            if (!force && !stale && prefs.lastRailDay == today && currentSlots.all { it.packageName != null }) return
            val ranked = withContext(Dispatchers.Default) {
                Ranking.rankForRail(
                    apps,
                    Ranking.combinedLaunches(usage.launches, extra.value.usageTimestamps, extra.value.usageReadAt),
                    prefs.firstSeen,
                    DefaultApps.pick(apps, app.packageManager),
                    hidden = prefs.hiddenPackages.toSet(),
                )
            }
            val next = Ranking.fillRail(
                current = currentSlots,
                ranked = ranked.map { SlotPref(it.packageName, it.activityName) },
                resolveKey = { slot -> slot.packageName?.let { index.find(it, slot.activityName)?.key } },
            )
            if (next != currentSlots || prefs.lastRailDay != today) {
                prefsStore.update { it.copy(slots = next, lastRailDay = today) }
            }
        } finally {
            railLock.unlock()
        }
    }

    private fun buildState(
        prefs: Prefs,
        usage: UsageData,
        apps: List<LaunchableApp>,
        visual: RingerVisual,
        needsDnd: Boolean,
        printState: PrintState,
        extraState: ExtraState,
    ): HomeUiState {
        val index = AppIndex(apps)
        val hidden = prefs.hiddenPackages.toSet()
        val launches = Ranking.combinedLaunches(usage.launches, extraState.usageTimestamps, extraState.usageReadAt)

        val rail = Ranking.railSlots(prefs.slots).map { slot ->
            RailSlot(
                app = slot.packageName?.let { index.find(it, slot.activityName) },
                pinned = slot.pinned,
            )
        }

        val bank = QuoteBank.load(app)
        val quote = bank.getOrNull(prefs.quoteFit)?.takeIf { prefs.isBingPrint }
            ?: QuoteBank.pick(bank, QuoteBank.todayIndex(), prefs.quoteSalt)
        val packages = apps.mapTo(HashSet()) { it.packageName }
        val aiInstalled = AiApps.installedFrom(packages)
        val provider = AskProviders.resolve(
            prefs.aiPackage,
            AskProviders.list(extraState.hermes.signedIn, aiInstalled),
        )
        val aiPackage = when (provider) {
            AskProvider.Hermes -> HermesLive.PACKAGE
            is AskProvider.App -> AiApps.matchedPackage(provider.kind, packages).orEmpty()
            null -> ""
        }

        val grants = extraState.grants
        val openCode = openCodeLink(prefs, extraState.openCodeLink)
        val roleDone = prefs.skippedRole || extraState.isDefaultHome
        val wallDone = prefs.wallpaperSet || prefs.skippedWallpaper
        val accessDone = prefs.accessOffered || grants.all
        val onboarding = when {
            !roleDone -> OnboardingStep.Role
            !wallDone -> OnboardingStep.Wallpaper
            !accessDone -> OnboardingStep.Access
            else -> null
        }

        return HomeUiState(
            apps = apps,
            rail = rail,
            mode = visual,
            showClock = prefs.showClock,
            diagnostics = prefs.diagnostics,
            diagnosticsBuiltIn = BuildConfig.DIAGNOSTICS_URL.isNotBlank(),
            wallpaper = printState.photo,
            accent = printState.accent ?: PrintController.argb(prefs.accent),
            launches = launches,
            onboarding = onboarding,
            silentHint = prefs.silentHint,
            mediaHint = !grants.media && !prefs.mediaHintDismissed,
            needsDndAccess = needsDnd,
            isDefaultHome = extraState.isDefaultHome,
            hasUsageAccess = grants.usage,
            hasDndAccess = grants.dnd,
            systemWallpaperReadable = extraState.systemWallpaperReadable,
            versionName = BuildConfig.VERSION_NAME,
            wallpaperBusy = printState.busy,
            wallpaperCaption = printState.caption,
            hasPreviousPrint = printState.hasPrevious,
            rollNote = printState.rollNote,
            rollSize = if (prefs.isRollPrint) prefs.rollFiles.size else 0,
            charging = extraState.charging,
            charge = extraState.charge,
            musicPlaying = extraState.musicPlaying,
            hasNowPlayingAccess = grants.media,
            quote = quote?.text.orEmpty(),
            quoteAuthor = quote?.author.orEmpty(),
            hiddenPackages = hidden,
            aiPackage = aiPackage,
            aiLabel = provider?.label.orEmpty(),
            aiInstalled = aiInstalled,
            hermes = extraState.hermes,
            askHermes = provider == AskProvider.Hermes,
            brain = brainShown(prefs.openRouterKey, extraState.brain, extraState.pasted),
            openCodeLink = openCode,
            openCodeAddressSet = prefs.openCodeUrl.isNotEmpty(),
            openCodeSummary = if (openCode == OpenCodeLink.Ok) extraState.openCode?.summary.orEmpty() else "",
            // Contract §6: the rail takes the quote's slot only while there is a board to draw.
            openCodeSessions = if (openCode == OpenCodeLink.NotSet) emptyList() else extraState.openCode?.sessions.orEmpty(),
            openCodeReadAtMs = if (openCode == OpenCodeLink.NotSet) 0L else extraState.openCodeReadAtMs,
            peek = extraState.peek,
        )
    }

    private data class ExtraState(
        val isDefaultHome: Boolean = false,
        val grants: AccessGrants = AccessGrants(dnd = false, usage = false, media = false),
        val systemWallpaperReadable: Boolean = false,
        val usageTimestamps: Map<String, List<Long>> = emptyMap(),
        /** When [usageTimestamps] was read (wall clock): launches from Folio since then aren't in it. */
        val usageReadAt: Long = 0L,
        val charging: Boolean = false,
        val charge: Float = 0f,
        val musicPlaying: Boolean = false,
        /** What OpenRouter said this session about the saved key (its check when pasted, or a call); null means trust it. */
        val brain: BrainStatus? = null,
        /** A pasted key being checked, or refused and so never saved; null once one is saved. Jev keeps the saved key meanwhile. */
        val pasted: BrainStatus? = null,
        val hermes: HermesAvailability = HermesAvailability.NotInstalled,
        /** What the last OpenCode read found this session; null = not checked yet (or being checked). */
        val openCodeLink: OpenCodeLink? = null,
        /** The board that read produced, kept until a later read replaces it (or 60 s without one). */
        val openCode: SessionBoard? = null,
        /** Wall clock of that read: each row's age is this minus its `sinceMs`, clamped at 0. */
        val openCodeReadAtMs: Long = 0L,
        /** The peek card, or null when it is closed. */
        val peek: SessionPeek? = null,
    )

    companion object {
        private const val KEY_PENDING_ACCESS = "pending_access"
        private const val KEY_WALKING = "access_walking"
        private const val USAGE_RECHECK_MS = 60_000L
        private const val JEV_PAUSE_MS = 60_000L

        /** Contract §3: a tick every 5 s, and the last board kept 60 s after the link stops answering. */
        private const val OPENCODE_TICK_MS = 5_000L
        private const val OPENCODE_HOLD_MS = 60_000L

        /** Brief folio-7c: a buzzed openId is forgotten only after this long off the NeedsYou rows. */
        private const val BUZZ_GRACE_MS = 60_000L

        /** A press while one answer is already on its way, refused rather than queued (folio-8-fix note 3). */
        private const val STILL_SENDING = "Still sending the last one."
        private const val SERVER_CHANGED = "OpenCode's address changed. Open the card again."

        private fun today(): Int = LocalDate.now(ZoneId.systemDefault()).toEpochDay().toInt()

        /** System usage on resume: the first time, then at most once a minute; at once when access was just granted. */
        internal fun usageQueryDue(now: Long, queriedAt: Long?, justGranted: Boolean): Boolean =
            justGranted || queriedAt == null || now - queriedAt >= USAGE_RECHECK_MS

        /**
         * Jev's row in Settings. A pasted key being checked, or refused ([pasted]; a refused key is
         * never saved), says so whatever is saved; otherwise a saved key is trusted until a call says
         * not ([checked]).
         */
        internal fun brainShown(savedKey: String, checked: BrainStatus?, pasted: BrainStatus?): BrainStatus = when {
            pasted != null -> pasted
            savedKey.isEmpty() -> BrainStatus.Off
            else -> checked ?: BrainStatus.Ready
        }

        /**
         * Settings' OpenCode row: nothing until an address and a password are both set; then what the
         * last read found, or Checking while it's on its way.
         */
        internal fun openCodeLink(prefs: Prefs, checked: OpenCodeLink?): OpenCodeLink = when {
            prefs.openCodeUrl.isEmpty() || prefs.openCodePassword.isEmpty() -> OpenCodeLink.NotSet
            else -> checked ?: OpenCodeLink.Checking
        }

        /** Jev asks with [savedKey] until a call finds it refused or out of credit ([checked]); a refused paste was never saved. */
        internal fun jevMayAsk(savedKey: String, checked: BrainStatus?): Boolean =
            savedKey.isNotEmpty() && checked != BrainStatus.Rejected && checked != BrainStatus.NoCredit

        /**
         * A pasted key after OpenRouter's check ([check]: accepted, refused, or null when OpenRouter
         * didn't answer). A refused key isn't saved (after a restart it would read as Ready again) and
         * says nothing about the key already saved: what was known of that one ([brain]) stays, and
         * Jev goes on asking with it. Any other key is saved, with what the check said.
         */
        internal fun pasteChecked(check: Boolean?, brain: BrainStatus?): PastedKey = when (check) {
            false -> PastedKey(save = false, brain = brain, pasted = BrainStatus.Rejected)
            true -> PastedKey(save = true, brain = BrainStatus.Ready, pasted = null)
            null -> PastedKey(save = true, brain = BrainStatus.Unverified, pasted = null)
        }
    }

    /** What [pasteChecked] leaves: whether the pasted key is saved, and the two statuses Settings' Jev row reads. */
    internal data class PastedKey(val save: Boolean, val brain: BrainStatus?, val pasted: BrainStatus?)
}
