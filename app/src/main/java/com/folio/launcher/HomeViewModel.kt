package com.folio.launcher

import android.app.Application
import android.content.Context
import android.graphics.Rect
import android.net.Uri
import android.os.SystemClock
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import com.folio.launcher.car.CallButton
import com.folio.launcher.car.CallSetup
import com.folio.launcher.car.CarMediaSwitch
import com.folio.launcher.car.CarProbe
import com.folio.launcher.data.AiApps
import com.folio.launcher.data.AiKind
import com.folio.launcher.data.AppIndex
import com.folio.launcher.data.AppShortcut
import com.folio.launcher.data.AnswerOutcome
import com.folio.launcher.data.AskOutcome
import com.folio.launcher.data.AskStart
import com.folio.launcher.data.BoardSession
import com.folio.launcher.data.BoardStore
import com.folio.launcher.data.BrainStatus
import com.folio.launcher.data.CarCall
import com.folio.launcher.data.ConnectCheck
import com.folio.launcher.data.DefaultApps
import com.folio.launcher.data.FieldInput
import com.folio.launcher.data.FolioBuzz
import com.folio.launcher.data.GoogleSearch
import com.folio.launcher.data.HomeStyle
import com.folio.launcher.data.HomeUiState
import com.folio.launcher.data.LaunchableApp
import com.folio.launcher.data.LinkDecision
import com.folio.launcher.data.LinkPolicy
import com.folio.launcher.data.Net
import com.folio.launcher.data.OnboardingStep
import com.folio.launcher.data.OpenCodeApp
import com.folio.launcher.data.OpenCodeAttempt
import com.folio.launcher.data.OpenCodeClient
import com.folio.launcher.data.OpenCodeConnectResult
import com.folio.launcher.data.OpenCodeLink
import com.folio.launcher.data.OpenCodeSaved
import com.folio.launcher.data.OpenRouter
import com.folio.launcher.data.PassPresence
import com.folio.launcher.data.PeekAnswer
import com.folio.launcher.data.PeekAnswerResult
import com.folio.launcher.data.PeekAsk
import com.folio.launcher.data.PeekAskKind
import com.folio.launcher.data.PeekFetch
import com.folio.launcher.data.PeekNotice
import com.folio.launcher.data.PeekServer
import com.folio.launcher.data.PeekTotals
import com.folio.launcher.data.Prefs
import com.folio.launcher.data.PrintController
import com.folio.launcher.data.PrintState
import com.folio.launcher.data.QuoteBank
import com.folio.launcher.data.QuoteFit
import com.folio.launcher.data.RailSlot
import com.folio.launcher.data.Ranking
import com.folio.launcher.data.RingerController
import com.folio.launcher.data.RingerVisual
import com.folio.launcher.data.resolvedHomeStyle
import com.folio.launcher.data.SearchBrain
import com.folio.launcher.data.SearchCache
import com.folio.launcher.data.SearchHint
import com.folio.launcher.data.SearchRoute
import com.folio.launcher.data.SessionBoard
import com.folio.launcher.data.SessionGroups
import com.folio.launcher.data.SessionPeek
import com.folio.launcher.data.SessionRules
import com.folio.launcher.data.SessionState
import com.folio.launcher.data.SlotPref
import com.folio.launcher.data.Spotify
import com.folio.launcher.data.StoredBoard
import com.folio.launcher.data.UsageData
import com.folio.launcher.data.WallpaperRepository
import com.folio.launcher.telemetry.Telemetry
import com.folio.launcher.onboarding.AccessGrants
import com.folio.launcher.onboarding.AccessScreen
import com.folio.launcher.onboarding.AccessWalk
import java.time.LocalDate
import java.time.ZoneId
import kotlin.math.abs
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
        network = app.connectivity.network,
    )

    /**
     * The last good board on disk (brief fl-1), read synchronously here so the first frame has the
     * rows. [savedBoard] is what it holds (or what the last write put there), so a read that changes
     * nothing and moves no clock writes nothing. The prefs are read once, synchronously, alongside
     * the file (brief fl-1b): the first frame is this server's board in the current style, and a
     * board under another server (or none) is rejected before anything is published.
     */
    private val boardStore = BoardStore(app)

    private val loadedBoard: StoredBoard? = runCatching { boardStore.load() }.getOrNull()

    @Volatile
    private var storedBoard: StoredBoard? = loadedBoard

    @Volatile
    private var savedBoard: StoredBoard? = storedBoard

    private val extra = MutableStateFlow(
        ExtraState(
            isDefaultHome = RingerController.isDefaultHome(app),
            grants = grants(),
            systemWallpaperReadable = app.wallpaper.systemWallpaperReadable(),
            canPostNotifications = canPostNotifications(),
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

    /** When system usage was last read (elapsedRealtime); null until the first read. */
    private var usageQueriedAt: Long? = null

    /** OpenRouter said too many calls: Jev waits until then (elapsedRealtime). */
    private var jevPausedUntil = 0L

    /** A pasted key being checked. Removing the key, or pasting another, drops it before it's saved. */
    private var keyCheck: Job? = null

    /** The OpenCode poll (contract §3): runs only between [onStarted] true and false. */
    private var openCodeJob: Job? = null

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
    private val linkTick = MutableStateFlow(0L)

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
    private var presence = PassPresence()

    @Volatile
    private var firstReadPending = true

    /** Bumped on every activity start: a value the presence state hasn't applied yet is a return. */
    @Volatile
    private var presenceStart = 0L

    /** The rebuild the pass's 30 s release rides on (brief ip-1): bumped every 5 s while started. */
    private val presenceTick = MutableStateFlow(0L)

    private var presenceTickJob: Job? = null

    /** One board read at a time: the client's parent cache isn't safe to share between ticks. */
    private val openCodeLock = Mutex()

    /**
     * The peek's own read lock, never the board's (brief folio-7-fix note 1): at most one peek
     * fetch in flight, and the poll never waits on it. The client's GETs are quiet, so the two
     * readers share only the immutable base URL/auth and the concurrent directory cache.
     */
    private val peekLock = Mutex()

    /** The peek card's own read: cancelled when the card closes and when Opagent stops. */
    private var peekJob: Job? = null

    /**
     * The open card's one whole-tree totals read (brief ind-2b, spec 5): started with the card and
     * cancelled with it, so a slow tree never outlives the sheet it was read for.
     */
    private var peekTotalsJob: Job? = null

    /**
     * The answer on its way, if any (brief folio-8-fix note 3): one in flight for the whole app,
     * set synchronously at the press and cleared in the launched job's `finally`. No lock: a press
     * while it is set is refused instead of queued.
     */
    private var answerInFlight: AnswerTicket? = null

    /**
     * An Ask press on its way (brief folio-9): set synchronously at the press and cleared in the
     * launched job's `finally`, so a second fast press is refused instead of queueing a second
     * session. No lock: the press is on the main thread.
     */
    private var askInFlight = false

    /** Minted once per opening of the Ask overlay, never reused by this process (brief folio-9c). */
    private var askTokenSeq = 0L

    /** Every card gets a new token, so an answer can only write back to the card it came from. */
    private var peekSerial = 0L

    /**
     * The finished run an open card was showing when it opened (brief sh-1f note 8): the card's own
     * token, the root and that run's finish. A card opened on a live or asking row has none, so a
     * finish it never showed can never be marked read through it.
     */
    private var peekSeen: PeekSeen? = null
    private var peekRelayedAskId: String? = null

    /** One card's finished run: which card, and the pair [markSeen] takes. */
    private data class PeekSeen(val token: Long, val rootId: String, val finishedMs: Long)

    /** Where one answer came from: its card instance, and the server it was built for. */
    private data class AnswerTicket(
        val token: Long,
        val openId: String,
        val url: String,
        val password: String,
    )

    /**
     * The row and destination pairs that have buzzed, and when each was last on a board as
     * NeedsYou (elapsedRealtime). One that stops needing you is forgotten only after [BUZZ_GRACE_MS]
     * without a NeedsYou board (brief folio-7c): a flicker to Working and back must not buzz again.
     */
    private val buzzed = HashMap<Pair<String, String>, Long>()

    private var started = false

    /** Screen currently open in Settings, and whether it's part of the onboarding walk. */
    private var pendingAccess: AccessScreen?
        get() = saved.get<String>(KEY_PENDING_ACCESS)?.let { name -> AccessScreen.entries.find { it.name == name } }
        set(value) = saved.set(KEY_PENDING_ACCESS, value?.name)
    private var walking: Boolean
        get() = saved.get<Boolean>(KEY_WALKING) ?: false
        set(value) = saved.set(KEY_WALKING, value)

    /**
     * The first frame (brief fl-1): the board on disk, in its own style, so home opens on the last
     * sessions rather than the photo. [PassPresence] is stepped here too, with the link still
     * Checking, so the first frame is already the pass (or the photo when nothing was live). Every
     * later rebuild replaces all of it once prefs and the first read land.
     */
    private val firstFrame: HomeUiState = initialFrame(storedBoard)

    val state: StateFlow<HomeUiState> = combine(
        prefsStore.data,
        usageStore.data,
        appsRepo.apps,
        combine(ringer.visual, ringer.needsDndAccess) { visual, dnd -> visual to dnd },
        // The presence tick rides with the board (brief ip-1): a rebuild at least every 5 s while
        // Opagent is up, so the pass's 30 s release lands on time even when nothing else changes.
        // The link tick does the same for the label's 3 s offline debounce (brief folio-off-1).
        combine(print.state, extra, presenceTick, linkTick) { p, e, _, _ -> p to e },
    ) { prefs, usage, apps, (visual, needsDnd), (printState, extraState) ->
        buildState(prefs, usage, apps, visual, needsDnd, printState, extraState)
    }
        .flowOn(Dispatchers.Default)
        .stateIn(
            viewModelScope,
            SharingStarted.Eagerly,
            firstFrame,
        )

    init {
        print.start()
        viewModelScope.launch {
            // Brief folio-off-1: the poll follows the default network, never a dead link.
            app.connectivity.network.collect { net -> onNetChanged(net) }
        }
        viewModelScope.launch {
            // Brief aa-1: the stored switch is what the row shows, and the media service's own
            // enabled setting is put back in step with it once per process (a reinstall resets the
            // component to the manifest's off). Cheap: one read, one idempotent check.
            val wantCar = prefsStore.data.first().androidAutoApp
            if (CarMediaSwitch.isEnabled(app) != wantCar) CarMediaSwitch.setEnabled(app, wantCar)
        }
        // Brief aa-2: a consent screen a process death left behind is settled first, then what
        // Settings › Car's call row shows. Nothing is allocated, bound or pressed beyond that.
        settlePendingCall()
        refreshCallSetup()
        viewModelScope.launch {
            combine(prefsStore.data, usageStore.data, appsRepo.apps) { p, u, a -> Triple(p, u, a) }
                .collect { (prefs, usage, apps) ->
                    noteFirstSeen(apps, prefs)
                    recomputeRail(prefs, usage, apps, force = false)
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
        // Callbacks lag in doze: a return re-reads the network now (brief folio-off-1), and reads
        // OpenCode again at once, cancelling any pending backoff (brief folio-off-1b note 2).
        app.connectivity.refresh()
        pollNow()
        val grants = grants()
        val wasGranted = extra.value.grants.usage
        extra.value = extra.value.copy(
            isDefaultHome = RingerController.isDefaultHome(app),
            grants = grants,
            systemWallpaperReadable = app.wallpaper.systemWallpaperReadable(),
            canPostNotifications = canPostNotifications(),
        )
        // A return from Appear on top or the widget consent comes back through here.
        refreshCallSetup()
        app.signals.refresh()
        // Each read makes the system parse every day of events it keeps, and Home resumes all day.
        val now = SystemClock.elapsedRealtime()
        val readUsage = grants.usage && usageQueryDue(now, usageQueriedAt, justGranted = !wasGranted)
        if (readUsage) usageQueriedAt = now
        viewModelScope.launch {
            // Wall clock, as Opagent's own launch stamps are: a launch after it is not in this read.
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

    /** A held app's shortcuts for its menu: none unless Opagent is Home. Binder calls, read off the main thread. */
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

    /**
     * Settings › Car › "Android Auto app" (briefs aa-1, aa-1f note 6): one flag and one component.
     * The component is what Android Auto reads — the media service is declared
     * `android:enabled="false"` — and it is flipped with DONT_KILL_APP, so nothing here restarts
     * Opagent. Off first asks a running service to stop (release the session, stop the speech and the
     * reads, stopSelf), then disables it; on is refused while OpenCode isn't configured, and the
     * row says "Connect OpenCode first". The row draws the stored flag.
     */
    fun setAndroidAutoApp(enabled: Boolean) {
        viewModelScope.launch {
            val saved = prefsStore.data.first()
            val configured = saved.openCodeUrl.isNotEmpty() && saved.openCodePassword.isNotEmpty()
            if (enabled && !configured) return@launch
            if (!enabled) CarMediaSwitch.requestStop(app)
            CarMediaSwitch.setEnabled(app, enabled)
            // A live instance a controller kept bound was closed by Off; On reopens it (aa-1i 3).
            if (enabled) CarMediaSwitch.requestOpen()
            prefsStore.update { it.copy(androidAutoApp = enabled) }
        }
    }

    /**
     * "Call OpenCode" (brief aa-2), Settings › Car and the car's one row alike: press the OpenCode
     * app's own Start-call button, else ask OpenCode to open its last session, and record what
     * happened. Opagent cannot see the call start, so the result says only that the button's click went
     * out. Nothing is pressed unless this runs — no host was listening until now. The car row calls
     * this through the service instead.
     */
    fun pressCall() {
        viewModelScope.launch {
            val widgetId = prefsStore.data.first().carCallWidget
            prefsStore.update { it.copy(carCallError = "") }
            CallButton.attempt(app, prefsStore, widgetId)
            refreshCallSetup()
        }
    }

    /**
     * The widget id an attempt allocated and is asking Android to let Opagent bind (note 2): written
     * and **awaited** before the consent screen opens, so a process death leaves the one id the
     * result can still settle. Returns false when the write failed, and the caller releases the id.
     */
    suspend fun saveCallPending(widgetId: Int): Boolean = runCatching {
        prefsStore.update {
            it.copy(carCallPending = widgetId, carCallError = "")
        }
        true
    }.getOrDefault(false)

    /** A setup step that failed, said in the row (note 1); the row keeps its action. */
    fun setCallError(line: String) {
        viewModelScope.launch {
            prefsStore.update { it.copy(carCallError = line) }
        }
    }

    /**
     * The bind went through without a consent screen: the pending id is now the held one (note 2).
     */
    fun callBound(widgetId: Int) {
        viewModelScope.launch {
            prefsStore.update {
                it.copy(carCallWidget = widgetId, carCallPending = 0, carCallError = "")
            }
            refreshCallSetup()
        }
    }

    /**
     * Android's consent screen came back (note 2): RESULT_OK and the pending id bound keeps it — it
     * becomes the held id; anything else deletes that same id and clears the pending record. The id
     * resolved is the persisted one, never whatever the row reads now.
     */
    fun resolveCallConsent(ok: Boolean) {
        viewModelScope.launch {
            val pending = prefsStore.data.first().carCallPending
            if (pending <= 0) {
                refreshCallSetup()
                return@launch
            }
            val kept = ok && withContext(Dispatchers.IO) { CallButton.held(app, pending) }
            if (kept) {
                prefsStore.update {
                    it.copy(carCallWidget = pending, carCallPending = 0, carCallError = "")
                }
            } else {
                CallButton.forget(app, pending)
                prefsStore.update {
                    it.copy(
                        carCallPending = 0,
                        // The row must not keep naming an id that no longer exists (note 8).
                        carCallWidget = if (it.carCallWidget == pending) 0 else it.carCallWidget,
                    )
                }
            }
            refreshCallSetup()
        }
    }

    /**
     * A pending id left behind by a process that died before the consent screen returned (note 2):
     * bound to OpenCode now -> it is the held id; not bound -> it is deleted.
     */
    private fun settlePendingCall() {
        viewModelScope.launch {
            val pending = prefsStore.data.first().carCallPending
            if (pending <= 0) return@launch
            val bound = withContext(Dispatchers.IO) { CallButton.held(app, pending) }
            if (bound) {
                prefsStore.update { it.copy(carCallWidget = pending, carCallPending = 0) }
            } else {
                CallButton.forget(app, pending)
                prefsStore.update {
                    it.copy(
                        carCallPending = 0,
                        // The row must not keep naming an id that no longer exists (note 8).
                        carCallWidget = if (it.carCallWidget == pending) 0 else it.carCallWidget,
                    )
                }
            }
            refreshCallSetup()
        }
    }

    /**
     * "Forget": release the widget id (the binding goes with it), the pending id, the last result
     * and any error, and cancel an attempt already under way. The host lives in this process, so
     * this runs on the app thread, where CallButton expects it.
     */
    fun forgetCallWidget() {
        viewModelScope.launch {
            val prefs = prefsStore.data.first()
            val widgetId = prefs.carCallWidget
            if (prefs.carCallPending > 0) CallButton.forget(app, prefs.carCallPending)
            CallButton.forget(app, widgetId)
            prefsStore.update {
                it.copy(carCallWidget = 0, carCallPending = 0, carCall = CarCall(), carCallError = "")
            }
            refreshCallSetup()
        }
    }

    /**
     * Re-read the four steps (installed, provider, held, overlay) off the app thread. Every read is
     * a query, never a bind: the row can say what is missing without changing anything.
     */
    private fun refreshCallSetup() {
        viewModelScope.launch {
            val prefs = prefsStore.data.first()
            val setup = withContext(Dispatchers.IO) { CallButton.setup(app, prefs.carCallWidget) }
            extra.value = extra.value.copy(callSetup = setup)
        }
    }

    /**
     * Settings › Home (brief sh-3): store the choice. The photo starts or stops with the style it
     * resolves to — the collector in `init` does that, for this row and for an OpenCode
     * Disconnect alike, so nothing waits for a resume. While OpenCode isn't configured there is
     * nothing to switch: the row says so and a tap stores nothing.
     */
    fun setHomeStyle(style: HomeStyle) {
        viewModelScope.launch {
            val prefs = prefsStore.data.first()
            if (prefs.openCodeUrl.isEmpty() || prefs.openCodePassword.isEmpty()) return@launch
            prefsStore.update { it.copy(homeStyle = style) }
        }
    }

    fun setDiagnostics(on: Boolean) {
        app.setDiagnosticsFlag(on)
        viewModelScope.launch { prefsStore.update { it.copy(diagnostics = on) } }
    }

    /** True when the app itself may post: the runtime permission and Opagent's notifications, not the channel. */
    fun canPostNotifications(): Boolean = CarProbe.appBlockedReason(app) == null

    /**
     * Settings › Car (brief car-0f): one test message, ten seconds from now, so there is time to be
     * parked and looking at the car screen. The wait and its one-at-a-time guard belong to
     * [CarProbe] (a process-wide timer a re-created ViewModel can't duplicate); a second tap while one
     * is pending does nothing, and nothing is posted when the permission or the Car channel is off —
     * the row then says which.
     */
    fun startCarTest() {
        CarProbe.start(app, prefsStore)
    }

    /** Android 13+'s runtime request came back (the row's first tap): start the test if it was granted. */
    fun onNotificationPermissionResult(granted: Boolean) {
        refreshNotificationAllowed()
        if (granted) startCarTest()
    }

    /** The resume read behind the row's second line; nothing else here depends on it. */
    private fun refreshNotificationAllowed() {
        extra.value = extra.value.copy(canPostNotifications = canPostNotifications())
    }

    fun cycleAi() {
        viewModelScope.launch {
            val installed = AiApps.installed(appsRepo.apps.value)
            prefsStore.update { prefs ->
                prefs.copy(aiPackage = AiApps.cyclePackage(prefs.aiPackage, installed))
            }
        }
    }

    /** Hand [prompt] to the chosen AI app. */
    fun openAi(host: Context, prompt: String) {
        val packages = appsRepo.apps.value.map { it.packageName }.toSet()
        // state.aiPackage is the resolved app's package, so this lands on the same app the UI shows.
        val kind = AiApps.resolve(state.value.aiPackage, AiApps.installedFrom(packages)) ?: return
        val pkg = AiApps.matchedPackage(kind, packages) ?: return
        if (AiApps.open(host, kind, prompt, pkg) && !appsRepo.isPaused(pkg)) {
            viewModelScope.launch { usageStore.record(pkg) }
        }
    }

    /**
     * Ask's Send with OpenCode chosen (brief folio-9b): one new session in [project], then the typed
     * text as its first message. The press carries the ticket the chips were drawn from — the board's
     * server pair and the overlay's open token — and nothing goes out unless that pair is still the
     * saved one, OpenCode is still the chosen app, the directory is still offered, and the ticket is
     * still the current one. [text] is passed straight to the client and kept nowhere: not in the
     * state, a log or an event.
     */
    fun askOpenCode(text: String, project: String, ticket: Long, openToken: Long) {
        val typed = text.trim()
        if (typed.isEmpty() || project.isEmpty() || askInFlight) return
        // A session has started from *this* overlay: nothing else is sent until it closes. Another
        // overlay's press is its own (brief folio-9c note 5).
        val shown = extra.value.askOutcome
        if (shown != null && shown.token == openToken && shown.start is AskStart.Started) return
        askInFlight = true
        viewModelScope.launch {
            var outcome: AskStart = AskStart.NotSet
            try {
                val prefs = prefsStore.data.first()
                val pair = extra.value.openCodePair
                val packages = appsRepo.apps.value.mapTo(HashSet()) { it.packageName }
                val chosen = AiApps.resolve(prefs.aiPackage, AiApps.installedFrom(packages))
                val offered = extra.value.openCode?.projects?.any { it.directory == project } == true
                // The chips belong to one board on one server: anything else and nothing is sent.
                val fresh = pair != null && ticket == extra.value.openCodeTicket &&
                    pair.first == prefs.openCodeUrl && pair.second == prefs.openCodePassword &&
                    chosen == AiKind.OpenCode && offered
                when {
                    // The board is held through a failed poll, so the link says whether it is live
                    // (brief folio-9c note 1): nothing is sent to a server that isn't answering.
                    state.value.openCodeLink != OpenCodeLink.Ok -> outcome = AskStart.Unreachable
                    !fresh -> outcome = AskStart.Changed
                    else -> {
                        extra.update { it.copy(askSending = true, askOutcome = null) }
                        val client = clientFor(pair.first, pair.second)
                        outcome = client.ask(project, typed)
                        when (outcome) {
                            // The poll's own 401, but only for the server this press was made to:
                            // a pair saved in the meantime has its own poll and its own answer.
                            AskStart.Unauthorized -> {
                                val latest = prefsStore.data.first()
                                if (latest.openCodeUrl == pair.first && latest.openCodePassword == pair.second) {
                                    stopOpenCodePoll()
                                    // The cached board is this server's, and it is refused: same
                                    // invalidation as the poll's own 401 (brief fl-1b).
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
                                }
                            }
                            // The poll's own next tick re-reads the roots: no read of our own, no
                            // second auth path (brief folio-9b note 8).
                            is AskStart.Started -> client.refreshBoard()
                            else -> Unit
                        }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // A throw is no answer: never a second POST, and the user is told to check the rail.
                outcome = AskStart.Unknown
            } finally {
                askInFlight = false
                extra.update { it.copy(askSending = false, askOutcome = AskOutcome(openToken, outcome)) }
                noteAsk(outcome)
            }
        }
    }

    /** The overlay has shown (or the user closed it): the last press's outcome is forgotten. */
    fun clearAskResult() {
        extra.update { it.copy(askOutcome = null) }
    }

    /**
     * A fresh token for one opening of the Ask overlay (brief folio-9c note 5): minted here, so an
     * Activity re-creation never hands out a number an earlier overlay already used.
     */
    fun mintAskToken(): Long = ++askTokenSeq

    /** `opencode.ask`: the result and, for a status outcome, the status — never the text or a project. */
    private fun noteAsk(outcome: AskStart) {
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
        val attrs = buildMap<String, Any> {
            put("result", result)
            // Every status outcome carries it, a 401 included (brief folio-9c note 4).
            status?.let { put("http_status", it) }
            if (outcome is AskStart.Unauthorized) put("http_status", 401)
        }
        if (outcome is AskStart.Started) Telemetry.event("opencode.ask", attrs)
        else Telemetry.warn("opencode.ask", null, attrs)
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
        presenceTickJob = viewModelScope.launch {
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
        viewModelScope.launch { prefsStore.update { it.copy(openCodeUrl = "", openCodePassword = "") } }
    }

    /**
     * The peek card's button: that session in the OpenCode app, or nothing when it isn't installed
     * (contract §4). Nothing here can throw into Home. Opening the session is reading it, so its
     * finished run is marked seen (brief sh-1, behaviour 8).
     */
    fun openSession(host: Context, sessionId: String) {
        OpenCodeApp.open(host, sessionId)
        extra.value.peek?.let { markPeekSeen(it.token) }
    }

    /**
     * Marks one finished run read (brief sh-1, behaviour 8): the pair rootId + finishedMs, kept for
     * [SessionRules.SEEN_KEEP_MS] so the store can't grow, and a re-run that finishes again has a
     * new finishedMs and is unread again. Only ever a local note: nothing is sent to the server.
     */
    fun markSeen(rootId: String, finishedMs: Long) {
        if (rootId.isEmpty() || finishedMs <= 0L) return
        viewModelScope.launch {
            val now = System.currentTimeMillis()
            prefsStore.update { prefs ->
                // Already seen: the card re-reads every 5 s, and an unchanged blob isn't rewritten.
                if (prefs.openCodeSeen[rootId] == finishedMs) return@update prefs
                val kept = prefs.openCodeSeen
                    .filterValues { SessionRules.ageMs(now, it) < SessionRules.SEEN_KEEP_MS }
                prefs.copy(openCodeSeen = kept + (rootId to finishedMs))
            }
        }
    }

    /**
     * Marks the run the open card showed as read (brief sh-1f notes 8 and 9): the pair captured at
     * the tap, and only for the card that captured it — never the root's latest finish.
     */
    private fun markPeekSeen(token: Long) {
        val seen = peekSeen ?: return
        if (seen.token != token) return
        markSeen(seen.rootId, seen.finishedMs)
    }

    /**
     * A tap on the rail (brief folio-7): the peek card for that row's session, not the app. The card
     * is drawn from the row at once and filled by [peekLoop]; opening it while another is open
     * replaces it (and cancels the read for the one before).
     */
    fun openPeek(session: BoardSession, forCarBoard: Boolean = false) {
        peekJob?.cancel()
        peekJob = null
        peekTotalsJob?.cancel()
        peekTotalsJob = null
        val installed = runCatching {
            OpenCodeApp.installed(app.packageManager) != null
        }.getOrDefault(false)
        val token = ++peekSerial
        // Car board auto-paging never marks finished runs or "Your step" tickets as seen, and
        // never fetches docket token/cost totals it doesn't render.
        peekSeen = if (forCarBoard) null else session.finishedMs?.let { PeekSeen(token, session.rootId, it) }
        peekRelayedAskId = session.relayedAskId
        if (!forCarBoard && session.stepLine != null) markPeekSeen(token)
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
                    token = token,
                ),
            )
        }
        peekJob = viewModelScope.launch { peekLoop() }
        // The totals line is the running and finished docket's own (brief ind-2c note 1): a waiting
        // ticket never reads one, and neither does the car board's page, which opens no docket.
        if (!forCarBoard && session.state != SessionState.NeedsYou) {
            peekTotalsJob = viewModelScope.launch { readPeekTotals(token, session) }
        }
    }

    /** The card's drag down, a tap outside it, Back, or Home: the read stops with it. */
    fun closePeek() {
        peekJob?.cancel()
        peekJob = null
        peekTotalsJob?.cancel()
        peekTotalsJob = null
        peekSeen = null
        peekRelayedAskId = null
        extra.update { if (it.peek == null) it else it.copy(peek = null) }
    }

    /**
     * The docket's one totals read (brief ind-2b, spec 5): the whole tree's tokens and cost from
     * [OpenCodeClient.sessionTotals], off the main thread and under the peek's own lock, written to
     * the card it was started for and no other. A null tree — no pair, a refused or lost read, a
     * list too long to sum — falls back to the row's own tokens and cost, and to no subagent count;
     * with neither, no line at all. Nothing here throws into Home.
     */
    private suspend fun readPeekTotals(token: Long, session: BoardSession) {
        val prefs = try {
            prefsStore.data.first()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return
        }
        val tree = if (prefs.openCodeUrl.isEmpty() || prefs.openCodePassword.isEmpty()) {
            null
        } else {
            try {
                // Not under `peekLock` (brief ind-2c note 3): a slow tree paginating its children
                // must never hold up the docket's own 5 s read. One extra quiet client, off main.
                clientFor(prefs.openCodeUrl, prefs.openCodePassword).sessionTotals(session.rootId)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                null
            }
        }
        // The fallback: the row's own pair, and no subagents part (only the tree read knows a tree).
        val totals = if (tree != null) {
            PeekTotals(session.rootId, tree.tokensTotal, tree.costUsd, session.runningChildren)
        } else {
            PeekTotals(session.rootId, session.tokensTotal, session.costUsd)
        }
        // All null: nothing to say, and the line stays away rather than reading "0 tokens".
        if (totals.tokensTotal == null && totals.costUsd == null) return
        extra.update {
            val peek = it.peek
            if (peek == null || peek.token != token) it else it.copy(peek = peek.copy(totals = totals))
        }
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
        // The cached board has the refused server's rows too: nothing may come back on the next
        // start under the refused-password header (brief fl-1b).
        dropStoredBoard()
        // The card is gone, so its totals read goes with it (brief ind-2c note 2).
        peekTotalsJob?.cancel()
        peekTotalsJob = null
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
            if (app.connectivity.network.value == Net.None) {
                extra.update { state ->
                    val peek = state.peek ?: return@update state
                    if (!peek.loading && peek.failed) state else state.copy(peek = peek.copy(loading = false, failed = true))
                }
                app.connectivity.network.first { it != Net.None }
                if (extra.value.peek == null || extra.value.openCodeLink == OpenCodeLink.Unauthorized) return
                continue
            }
            refreshPeek()
            // The card closed, or the link was refused: this read's job is done.
            if (extra.value.peek == null || extra.value.openCodeLink == OpenCodeLink.Unauthorized) return
            delay(OPENCODE_TICK_MS)
        }
    }

    /** One peek read, applied only if the card is still the one it was for. Nothing throws into Home. */
    private suspend fun refreshPeek() {
        val opened = extra.value.peek ?: return
        // A restored cross-session card has no live ask binding yet.
        if (opened.rootId != opened.openId && extra.value.openCode == null) return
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
                val relayedAsk = peekRelayedAskId
                if (relayedAsk != null && !data.asksFailed && data.asks.none { it.id == relayedAsk }) {
                    closePeek()
                    return
                }
                extra.update {
                    val peek = it.peek
                    if (peek == null || peek.token != opened.token) {
                        it
                    } else {
                        it.copy(
                            peek = peek.copy(
                                project = data.project,
                                said = data.said,
                                saidMarkdown = data.saidMarkdown,
                                saidSignal = data.saidSignal,
                                saidFailed = data.saidFailed,
                                asks = if (relayedAsk == null) data.asks else data.asks.filter { it.id == relayedAsk },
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
                // Brief sh-1f note 9: only a read that shows the run's reply marks it read.
                if (!data.saidFailed) markPeekSeen(opened.token)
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
     * its asks are no longer drawn). Close a card if its row or ask destination has moved.
     */
    private fun syncPeekHeader(board: SessionBoard) {
        val current = extra.value.peek ?: return
        val row = board.all.firstOrNull { it.rootId == current.rootId && it.openId == current.openId }
        if (row == null || (peekRelayedAskId != null && peekRelayedAskId != row.relayedAskId)) {
            closePeek()
            return
        }
        peekRelayedAskId = row.relayedAskId
        extra.update {
            val peek = it.peek
            if (peek == null || peek.token != current.token) {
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
     * Brief folio-7, behaviour 1, with folio-7c's grace: a board row whose (row id, open id) pair
     * hasn't buzzed in this process, buzzes once. One buzz per board update at most, never for
     * Working/Failed/Done, never while Opagent is stopped. A row that stops needing you is
     * forgotten only after [BUZZ_GRACE_MS] of board updates without a NeedsYou row for it, so a
     * short flicker to Working and back does not buzz again, while a session answered at the desk
     * that asks again a minute later does.
     */
    private fun noteBuzz(board: SessionBoard) {
        if (!started) return
        val now = SystemClock.elapsedRealtime()
        val needing = board.sessions.filter { it.state == SessionState.NeedsYou }.map { it.rootId to it.openId }
        val fresh = needing.firstOrNull { it !in buzzed }
        // Still waiting: its memory is kept fresh, so the grace counts from its last NeedsYou board.
        for (id in needing) if (id in buzzed) buzzed[id] = now
        // Absent from every NeedsYou row for the whole grace: forgotten, so it can buzz again.
        buzzed.entries.removeAll { (id, seenAt) -> id !in needing && now - seenAt > BUZZ_GRACE_MS }
        if (fresh == null) return
        buzzed[fresh] = now
        FolioBuzz.play(app)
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
            rail = board.sessions,
            groups = groups,
        )
        val last = savedBoard
        // Brief ind-1b note 6: tokens, cost and todo counts are read live and never persisted, so
        // compare only what the store writes; otherwise a change to them alone queues a disk write.
        val changed = last == null || last.identity != snapshot.identity || last.style != snapshot.style ||
            last.rail.persisted() != snapshot.rail.persisted() ||
            last.groups.persisted() != snapshot.groups.persisted()
        val moved = last == null || abs(snapshot.readAtMs - last.readAtMs) > BOARD_REWRITE_MS
        if (!changed && !moved) return
        // The store's own serial writer does the disk, off main; the snapshot only counts as saved
        // once the replace actually landed, and only if no invalidation has overtaken this read.
        boardStore.save(snapshot, generation) { written ->
            if (written) savedBoard = snapshot
        }
    }

    /**
     * A row as [BoardStore] keeps it (brief ind-1b note 6): tokens, cost and todo counts are not
     * in the stored form, so they must not count as a change when deciding to write.
     */
    private fun BoardSession.persisted(): BoardSession =
        copy(tokensTotal = null, costUsd = null, todoDone = null, todoTotal = null)

    private fun List<BoardSession>.persisted(): List<BoardSession> = map { it.persisted() }

    private fun SessionGroups.persisted(): SessionGroups =
        copy(waiting = waiting.persisted(), running = running.persisted(), finished = finished.persisted())

    /** Forgets the stored board and removes its file: a 401, or a change of server or password. */
    private fun dropStoredBoard() {
        storedBoard = null
        savedBoard = null
        boardStore.invalidate()
    }

    /** Leaves the board and its status empty: nothing set up, nothing to show. */
    private fun forgetOpenCode() {
        peekJob?.cancel()
        peekJob = null
        peekTotalsJob?.cancel()
        peekTotalsJob = null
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
        // now, so the docket and the car stop gating on a live link; the net watcher starts the poll
        // again the moment one comes back.
        if (app.connectivity.network.value == Net.None) {
            openCodeFailed()
            return
        }
        // Brief folio-off-2: the last board is never dropped for age. It is replaced by the next
        // good read, and only a 401 or a change of server/password clears it, so every look (the
        // pass, the Sessions photo's rail, Print style's rail) keeps what the server last said.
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
     * First read at once, then [LinkPolicy]'s delay: 5 s while the link is Ok, a backoff while it
     * fails, and no tick at all while the phone has no network (the net watcher restarts it). Nothing
     * it does may throw into Home: a failed tick is [openCodeFailed], and the next tick is the retry.
     */
    private suspend fun pollOpenCode() {
        while (true) {
            // The gate comes before the read: no network, no request (brief folio-off-1).
            if (!pollAllowed()) return
            try {
                if (openCodeTick()) return
            } catch (e: CancellationException) {
                // Our own job cancelled (Opagent stopped, or a new poll replaced this one) ends the
                // loop; a timeout inside the tick is not that, and is a failed read like any other.
                currentCoroutineContext().ensureActive()
                openCodeFailed()
            } catch (e: Exception) {
                openCodeFailed()
            }
            val delayMs = nextDelayMs() ?: return
            delay(delayMs)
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
    private fun linkDecision(prefs: Prefs, link: OpenCodeLink = openCodeLink(prefs, extra.value.openCodeLink)): LinkDecision =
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
                offlineTickJob = viewModelScope.launch {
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
        viewModelScope.launch {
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
    private fun pollNow() {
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
        // network change and a good read reset it.
        consecutiveFailures += 1
        extra.update { it.copy(openCodeLink = OpenCodeLink.Unreachable) }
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
        val fetch = clientFor(prefs.openCodeUrl, prefs.openCodePassword).fetch(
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
                    // Brief fl-1: keep this read on disk, so the next cold start opens on it.
                    persistBoard(board, prefs, readAtMs, generation)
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

    /**
     * The first frame's state, from the board on disk alone (brief fl-1): its rows, its style, its
     * read clock, and the presence that board decides. The link is Checking — an address and
     * password were saved when that board was written — and [LinkPolicy] is asked with the network
     * already seeded, so a cold start with no network says Offline on the first frame and a cold
     * start with one is Live from the first frame.
     */
    private fun initialFrame(stored: StoredBoard?): HomeUiState {
        val mode = ringer.visual.value
        if (stored == null) return HomeUiState(versionName = BuildConfig.VERSION_NAME, mode = mode)
        val now = System.currentTimeMillis()
        val link = OpenCodeLink.Checking
        val homeLink = LinkPolicy.decide(
            configured = stored.identity.isNotEmpty(),
            net = app.connectivity.network.value,
            netSinceMs = 0L,
            link = link,
            consecutiveFailures = 0,
            lastOkAtMs = null,
            now = SystemClock.elapsedRealtime(),
        ).homeLink
        val style = stored.style
        val groups = stored.groups
        val live = groups.waiting.isNotEmpty() || groups.running.isNotEmpty()
        val stepped = presence.step(
            style = style,
            link = link,
            live = live,
            nowMs = SystemClock.elapsedRealtime(),
        )
        presence = stepped
        return HomeUiState(
            versionName = BuildConfig.VERSION_NAME,
            mode = mode,
            openCodeLink = link,
            homeLink = homeLink,
            openCodeAddressSet = stored.identity.isNotEmpty(),
            openCodeSessions = stored.rail,
            sessionGroups = groups,
            homeStyle = style,
            showPass = stepped.showPass,
            openCodeReadAtMs = stored.readAtMs,
            boardPreRead = now - stored.readAtMs > BOARD_OLD_MS,
        )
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
        val aiKind = AiApps.resolve(prefs.aiPackage, aiInstalled)
        val aiPackage = aiKind?.let { AiApps.matchedPackage(it, packages) }.orEmpty()

        val grants = extraState.grants
        val openCode = openCodeLink(prefs, extraState.openCodeLink)
        // Brief folio-off-1: the link as the policy sees it (net, failures, last good read).
        val homeLink = linkDecision(prefs, openCode).homeLink
        val roleDone = prefs.skippedRole || extraState.isDefaultHome
        val wallDone = prefs.wallpaperSet || prefs.skippedWallpaper
        val accessDone = prefs.accessOffered || grants.all
        val onboarding = when {
            !roleDone -> OnboardingStep.Role
            !wallDone -> OnboardingStep.Wallpaper
            !accessDone -> OnboardingStep.Access
            else -> null
        }

        // Brief sh-1: the same board grouped for the sessions home, and the home style resolved
        // only as a value. Timers and windows are clamped by SessionRules. Brief fl-1: until this
        // process has a read the board on disk is the held board, in every link state; a board under
        // another server (or under no server at all) is never shown and its file goes.
        val stored = storedBoard
        val loaded = if (stored != null && prefs.openCodeUrl.isNotEmpty() &&
            prefs.openCodePassword.isNotEmpty() && stored.identity == prefs.openCodeUrl
        ) {
            stored
        } else {
            if (stored != null) dropStoredBoard()
            null
        }
        val board = extraState.openCode ?: loaded?.board
        // Brief folio-off-2: while the link isn't Ok — or before this start's first read lands —
        // the held board is judged at the moment it was read, so no row ages out or flashes to the
        // photo while an unlock read is still waiting on a down server.
        val readAtMs = if (extraState.openCode != null) extraState.openCodeReadAtMs else loaded?.readAtMs ?: 0L
        val windowsNow = if ((openCode != OpenCodeLink.Ok || firstReadPending) && readAtMs > 0L) {
            readAtMs
        } else {
            System.currentTimeMillis()
        }
        val sessionGroups = if (openCode == OpenCodeLink.NotSet || board == null) {
            SessionGroups()
        } else {
            SessionRules.groups(
                sessions = board.all,
                nowMs = windowsNow,
                seen = prefs.openCodeSeen,
                baselineMs = prefs.openCodeSeenBaseline,
                more = board.more,
            )
        }
        val homeStyle = prefs.resolvedHomeStyle()
        // Brief fl-1: the one decision the home reads, from the held board as of its last read in
        // every link state — a waiting or running row is the pass, nothing live the photograph. A
        // return applies at once and a failed read never switches it. Brief fl-1b: an old board's
        // rows stand still — timers at the read, no motion — until this start's first read lands
        // (2 min is young enough to play on); that is styling only, never a reason to hide the pass.
        val live = sessionGroups.waiting.isNotEmpty() || sessionGroups.running.isNotEmpty()
        val presenceNow = presence.step(
            style = homeStyle,
            link = openCode,
            live = live,
            nowMs = SystemClock.elapsedRealtime(),
            startedTag = presenceStart,
        )
        presence = presenceNow
        val boardAgeMs = if (readAtMs > 0L) System.currentTimeMillis() - readAtMs else 0L
        val boardPreRead = firstReadPending && board != null && boardAgeMs > BOARD_OLD_MS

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
            aiLabel = aiKind?.label.orEmpty(),
            aiInstalled = aiInstalled,
            brain = brainShown(prefs.openRouterKey, extraState.brain, extraState.pasted),
            openCodeLink = openCode,
            homeLink = homeLink,
            openCodeAddressSet = prefs.openCodeUrl.isNotEmpty(),
            openCodeSummary = if (openCode == OpenCodeLink.Ok) extraState.openCode?.summary.orEmpty() else "",
            // Contract §6: the rail takes the quote's slot only while there is a board to draw.
            openCodeSessions = if (openCode == OpenCodeLink.NotSet) emptyList() else board?.sessions.orEmpty(),
            openCodeReadAtMs = if (openCode == OpenCodeLink.NotSet) 0L else readAtMs,
            sessionGroups = sessionGroups,
            homeStyle = homeStyle,
            showPass = presenceNow.showPass,
            boardPreRead = boardPreRead,
            // Brief folio-9: only OpenCode chosen, an address and password saved (so a link), and
            // the last board read Ok. Anything else and Ask is exactly as it was.
            askOpenCode = aiKind == AiKind.OpenCode && openCode == OpenCodeLink.Ok,
            askProjects = if (aiKind == AiKind.OpenCode && openCode == OpenCodeLink.Ok) {
                extraState.openCode?.projects.orEmpty()
            } else {
                emptyList()
            },
            askTicket = extraState.openCodeTicket,
            askSending = extraState.askSending,
            askOutcome = extraState.askOutcome,
            peek = extraState.peek,
            carTest = prefs.carTest,
            // The wait's guard lives with its timer in CarProbe (brief car-0f): a re-created
            // ViewModel can't schedule a second post, and this only renders what that owner says.
            carTestPending = CarProbe.isWaiting(prefs.carTest.pendingAtMs),
            canPostNotifications = extraState.canPostNotifications,
            androidAutoApp = prefs.androidAutoApp,
            carCallSetup = extraState.callSetup,
            carCallWidget = prefs.carCallWidget,
            carCall = prefs.carCall,
            carCallPending = prefs.carCallPending,
            carCallError = prefs.carCallError,
        )
    }

    private data class ExtraState(
        val isDefaultHome: Boolean = false,
        val grants: AccessGrants = AccessGrants(dnd = false, usage = false, media = false),
        val systemWallpaperReadable: Boolean = false,
        val usageTimestamps: Map<String, List<Long>> = emptyMap(),
        /** When [usageTimestamps] was read (wall clock): launches from Opagent since then aren't in it. */
        val usageReadAt: Long = 0L,
        val charging: Boolean = false,
        val charge: Float = 0f,
        val musicPlaying: Boolean = false,
        /** What OpenRouter said this session about the saved key (its check when pasted, or a call); null means trust it. */
        val brain: BrainStatus? = null,
        /** A pasted key being checked, or refused and so never saved; null once one is saved. Jev keeps the saved key meanwhile. */
        val pasted: BrainStatus? = null,
        /** What the last OpenCode read found this session; null = not checked yet (or being checked). */
        val openCodeLink: OpenCodeLink? = null,
        /** The board that read produced, kept until a later read replaces it, a 401 or a settings change clears it. */
        val openCode: SessionBoard? = null,
        /** Wall clock of that read: each row's age is this minus its `sinceMs`, clamped at 0. */
        val openCodeReadAtMs: Long = 0L,
        /** The peek card, or null when it is closed. */
        val peek: SessionPeek? = null,
        /** An Ask press on its way (brief folio-9): the Send is disabled and a second press does nothing. */
        val askSending: Boolean = false,
        /** What the last press did, with the overlay instance that sent it, until it is shown. */
        val askOutcome: AskOutcome? = null,
        /** The pair the board in [openCode] was read with (brief folio-9b); never in HomeUiState. */
        val openCodePair: Pair<String, String>? = null,
        /** Bumped whenever that pair changes: a chip drawn from another pair is refused. */
        val openCodeTicket: Long = 0L,
        /** A notification would post right now: Android 13+'s permission, checked on resume and at the tap. */
        val canPostNotifications: Boolean = true,
        /** Brief aa-2: what the OpenCode call row's three steps are up to right now. */
        val callSetup: CallSetup = CallSetup(),
    )

    companion object {
        private const val KEY_PENDING_ACCESS = "pending_access"
        private const val KEY_WALKING = "access_walking"
        private const val USAGE_RECHECK_MS = 60_000L
        private const val JEV_PAUSE_MS = 60_000L

        /** Contract §3: a tick every 5 s; the last board is held for as long as the link is down. */
        private const val OPENCODE_TICK_MS = 5_000L

        /** Brief fl-1b: a board this old before this start's first read stands still (timers, motion). */
        private const val BOARD_OLD_MS = 2L * 60 * 1000

        /** Brief fl-1: a read that changes no row is still written once its clock has moved this far. */
        private const val BOARD_REWRITE_MS = 5L * 60 * 1000

        /** Brief folio-7c: a buzzed row id is forgotten only after this long off the NeedsYou rows. */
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
