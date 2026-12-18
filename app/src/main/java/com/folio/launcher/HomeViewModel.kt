package com.folio.launcher

import android.app.Application
import android.content.Context
import android.graphics.Rect
import android.net.Uri
import android.os.SystemClock
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import com.folio.launcher.data.AgentChange
import com.folio.launcher.data.AiApps
import com.folio.launcher.data.AiKind
import com.folio.launcher.data.AppIndex
import com.folio.launcher.data.AppShortcut
import com.folio.launcher.data.AppsRailCoordinator
import com.folio.launcher.data.AskCoordinator
import com.folio.launcher.data.AskOutcome
import com.folio.launcher.data.BoardSession
import com.folio.launcher.data.BrainStatus
import com.folio.launcher.data.DefaultApps
import com.folio.launcher.data.DocketCoordinator
import com.folio.launcher.data.FieldInput
import com.folio.launcher.data.HomeLine
import com.folio.launcher.data.HomeLineKind
import com.folio.launcher.data.HomeRefreshState
import com.folio.launcher.data.HomeStyle
import com.folio.launcher.data.HomeUiState
import com.folio.launcher.data.LaunchableApp
import com.folio.launcher.data.LinkPolicy
import com.folio.launcher.data.MediaCoordinator
import com.folio.launcher.data.MotionSpeed
import com.folio.launcher.data.OnboardingStep
import com.folio.launcher.data.OpenCodeConnectResult
import com.folio.launcher.data.OpenCodeCoordinator
import com.folio.launcher.data.OpenCodeLink
import com.folio.launcher.data.OpenCodeSaved
import com.folio.launcher.data.OpenRouter
import com.folio.launcher.data.Prefs
import com.folio.launcher.data.PhoneToolsState
import com.folio.launcher.data.PrintController
import com.folio.launcher.data.PrintState
import com.folio.launcher.data.QuickAnswer
import com.folio.launcher.data.QuoteBank
import com.folio.launcher.data.RailSlot
import com.folio.launcher.data.Ranking
import com.folio.launcher.data.RingerAccessCoordinator
import com.folio.launcher.data.RingerController
import com.folio.launcher.data.RingerVisual
import com.folio.launcher.data.resolvedHomeStyle
import com.folio.launcher.data.SearchCoordinator
import com.folio.launcher.data.SearchHint
import com.folio.launcher.data.SearchRoute
import com.folio.launcher.data.SessionBoard
import com.folio.launcher.data.SessionGroups
import com.folio.launcher.data.SessionPeek
import com.folio.launcher.data.SessionRules
import com.folio.launcher.data.SlotPref
import com.folio.launcher.data.StoredBoard
import com.folio.launcher.data.UsageData
import com.folio.launcher.data.WallpaperRepository
import com.folio.launcher.home.HomePage
import com.folio.launcher.home.PageLayout
import com.folio.launcher.home.PageOrder
import com.folio.launcher.onboarding.AccessGrants
import com.folio.launcher.onboarding.AccessScreen
import com.folio.launcher.phone.AgentChangeEntry
import com.folio.launcher.phone.AgentHands
import com.folio.launcher.phone.HomeRefresh
import com.folio.launcher.phone.PhoneTools
import com.folio.launcher.phone.PhoneToolsCoordinator
import com.folio.launcher.phone.SettingsSetTool
import com.folio.launcher.phone.Tidbit
import com.folio.launcher.phone.TidbitKind
import com.folio.launcher.phone.TidbitRules
import com.folio.launcher.phone.TidbitState
import com.folio.launcher.phone.TidbitsSnapshot
import java.time.LocalDate
import java.time.ZoneId
import kotlinx.coroutines.Dispatchers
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
    private val replyChipsStore = app.replyChipsStore
    private val tidbitsStore = app.tidbitsStore
    private val agentChangesStore = app.agentChangesStore
    private val appsRepo = app.appRepository
    private val ringer = app.ringer

    private val access = RingerAccessCoordinator(
        app = app,
        scope = viewModelScope,
        saved = saved,
        ringer = ringer,
        prefsStore = prefsStore,
        refreshSystemState = ::refreshSystemState,
    )

    private val extra = MutableStateFlow(
        ExtraState(
            isDefaultHome = RingerController.isDefaultHome(app),
            grants = access.grants(),
            systemWallpaperReadable = app.wallpaper.systemWallpaperReadable(),
        ),
    )

    private val search = SearchCoordinator(
        app = app,
        scope = viewModelScope,
        prefsStore = prefsStore,
        usageStore = usageStore,
        appsRepo = appsRepo,
        launchesNow = { state.value.launches },
        aiLabelNow = { state.value.aiLabel },
        brainState = { extra.value.brain to extra.value.pasted },
        updateBrain = { brain, pasted -> extra.update { it.copy(brain = brain, pasted = pasted) } },
        openAi = { host, prompt -> ask.openAi(host, prompt) },
    )

    private val print = PrintController(
        scope = viewModelScope,
        repo = app.wallpaper,
        prefsStore = prefsStore,
        fitQuote = search::fitQuote,
        network = app.connectivity.network,
    )

    private val appsRail = AppsRailCoordinator(
        app = app,
        scope = viewModelScope,
        prefsStore = prefsStore,
        usageStore = usageStore,
        appsRepo = appsRepo,
        extra = extra,
        todayNow = { today() },
    )

    private val media = MediaCoordinator(
        app = app,
        scope = viewModelScope,
        extra = extra,
    )

    private val openCode: OpenCodeCoordinator = OpenCodeCoordinator(
        app = app,
        scope = viewModelScope,
        prefsStore = prefsStore,
        extra = extra,
        cancelPeekJob = { docket.cancelPeekJob() },
        cancelPeekTotalsJob = { docket.cancelPeekTotalsJob() },
        closePeek = { docket.closePeek() },
        noteBuzz = { docket.noteBuzz(it) },
        syncPeekHeader = { docket.syncPeekHeader(it) },
        onLinkLive = { client, directories ->
            phone.linkLive(client, directories)
            homeRefresh.onBoardRead(client)
        },
        onLinkDown = { phone.linkDown() },
    )

    private val phone = PhoneToolsCoordinator(
        app = app,
        scope = viewModelScope,
        prefsStore = prefsStore,
        passHeld = { extra.value.passHeld },
    )

    private val homeRefresh = HomeRefresh(
        scope = viewModelScope,
        prefsStore = prefsStore,
        tidbitsStore = tidbitsStore,
        openCode = openCode,
        phone = phone,
    )

    private val docket: DocketCoordinator = DocketCoordinator(
        app = app,
        scope = viewModelScope,
        prefsStore = prefsStore,
        extra = extra,
        openCode = openCode,
        onFollowUpSent = { line ->
            viewModelScope.launch { replyChipsStore.record(line, System.currentTimeMillis()) }
        },
        onSeenChanged = { openCode.seenChanged(it) },
    )

    private val ask: AskCoordinator = AskCoordinator(
        scope = viewModelScope,
        prefsStore = prefsStore,
        appsRepo = appsRepo,
        usageStore = usageStore,
        extra = extra,
        openCode = openCode,
        openCodeLinkNow = { state.value.openCodeLink },
        aiPackageNow = { state.value.aiPackage },
    )

    private val _idleTick = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    val idleTick = _idleTick.asSharedFlow()

    val accessRequests: Flow<AccessScreen> = access.accessRequests

    /** Jev's route (and DeepSeek's line) for what's typed in search. Empty without a key. */
    val searchHint: StateFlow<SearchHint> = search.searchHint

    /** When system usage was last read (elapsedRealtime); null until the first read. */
    private var usageQueriedAt: Long? = null

    /**
     * The first frame (brief fl-1): the board on disk, in its own style, so the pass page already
     * has its rows when swiped to (or started on for a refused password). [PassPresence] is stepped
     * here too, with the link still Checking, so the first frame starts on the photograph (brief
     * b5: the pass never takes over the home by itself). Every later rebuild replaces all of it once
     * prefs and the first read land.
     */
    private val firstFrame: HomeUiState = initialFrame(openCode.storedBoard)

    val state: StateFlow<HomeUiState> = combine(
        prefsStore.data,
        usageStore.data,
        appsRepo.apps,
        combine(ringer.visual, ringer.needsDndAccess) { visual, dnd -> visual to dnd },
        // The presence tick rides with the board (brief ip-1): a rebuild at least every 5 s while
        // Opagent is up, so the pass's 30 s release lands on time even when nothing else changes.
        // The link tick does the same for the label's 3 s offline debounce (brief folio-off-1).
        combine(
            print.state,
            extra,
            openCode.presenceTick,
            openCode.linkTick,
            combine(
                replyChipsStore.chips,
                replyChipsStore.count,
                phone.state,
                combine(
                    tidbitsStore.state,
                    homeRefresh.state,
                    agentChangesStore.changes,
                ) { tidbits, home, changes -> Triple(tidbits, home, changes) },
            ) { chips, kept, phoneTools, (tidbits, home, changes) ->
                HomeAux(chips, kept, phoneTools, tidbits, home, changes)
            },
        ) { p, e, _, _, aux -> Triple(p, e, aux) },
    ) { prefs, usage, apps, (visual, needsDnd), (printState, extraState, aux) ->
        buildState(prefs, usage, apps, visual, needsDnd, printState, extraState, aux)
    }
        .flowOn(Dispatchers.Default)
        .stateIn(
            viewModelScope,
            SharingStarted.Eagerly,
            firstFrame,
        )

    private val agentHands = object : AgentHands {
        override suspend fun setHomeStyle(style: HomeStyle): Boolean = applyHomeStyle(style)
        override suspend fun setMotionSpeed(speed: MotionSpeed) = applyMotionSpeed(speed)
        override suspend fun setShowClock(show: Boolean) = applyShowClock(show)
        override suspend fun setAskProvider(kind: AiKind): Boolean = applyAskProvider(kind)
        override fun passHeld(): Boolean = extra.value.passHeld
        override suspend fun setPassHeld(held: Boolean) = withContext(Dispatchers.Main.immediate) {
            applyPassHeld(held)
        }
        override suspend fun setPins(pins: List<LaunchableApp>) = applyPins(pins)
        override suspend fun hidePackage(app: LaunchableApp) = applyHide(app)
        override suspend fun unhidePackage(app: LaunchableApp) = applyUnhide(app)
        override suspend fun restoreLayout(slots: List<SlotPref>, hidden: List<String>) =
            applyRestoreLayout(slots, hidden)
    }

    private val agentUndoLock = Mutex()

    init {
        PhoneTools.bindHands(agentHands)
        print.start()
        openCode.start()
        phone.start()
        homeRefresh.start()
        search.start()
        appsRail.start()
        access.start()
        media.start()
    }

    fun skipTrack() = media.skipTrack()

    fun previousTrack() = media.previousTrack()

    fun playPause(host: Context) = media.playPause(host)

    fun openPlayer(host: Context) = media.openPlayer(host)

    fun hideApp(target: LaunchableApp) {
        viewModelScope.launch { applyHide(target) }
    }

    fun unhideApp(app: LaunchableApp) {
        viewModelScope.launch { applyUnhide(app) }
    }

    fun requestIdle() {
        _idleTick.tryEmit(Unit)
    }

    fun refreshSystemState() {
        ringer.refresh()
        // Callbacks lag in doze: a return re-reads the network now (brief folio-off-1), and reads
        // OpenCode again at once, cancelling any pending backoff (brief folio-off-1b note 2).
        app.connectivity.refresh()
        openCode.pollNow()
        phone.refreshPermissions()
        tidbitsStore.prune(System.currentTimeMillis())
        val grants = access.grants()
        val wasGranted = extra.value.grants.usage
        extra.value = extra.value.copy(
            isDefaultHome = RingerController.isDefaultHome(app),
            grants = grants,
            systemWallpaperReadable = app.wallpaper.systemWallpaperReadable(),
        )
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
            appsRail.recomputeRail(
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

    fun startAccessWalk() = access.startAccessWalk()

    fun openAccess(screen: AccessScreen) = access.openAccess(screen)

    fun onAccessReturned() = access.onAccessReturned()

    fun consumeDndRequest() = access.consumeDndRequest()

    fun dismissSilentHint() = access.dismissSilentHint()

    fun dismissMediaHint() = access.dismissMediaHint()

    fun setRinger(visual: RingerVisual) = access.setRinger(visual)

    fun launch(app: LaunchableApp, bounds: Rect? = null): Boolean = appsRail.launch(app, bounds)

    fun openAppInfo(app: LaunchableApp, bounds: Rect? = null): Boolean = appsRail.openAppInfo(app, bounds)

    suspend fun shortcuts(app: LaunchableApp): List<AppShortcut> = appsRail.shortcuts(app)

    fun startShortcut(shortcut: AppShortcut, bounds: Rect? = null): Boolean = appsRail.startShortcut(shortcut, bounds)

    fun pin(slotIndex: Int, app: LaunchableApp) = appsRail.pin(slotIndex, app)

    fun reorderRail(from: Int, to: Int) = appsRail.reorderRail(from, to)

    fun resetPins() = appsRail.resetPins()

    /** Settings › Advanced: forget every learned reply chip line. */
    fun clearReplyChips() {
        viewModelScope.launch { replyChipsStore.clear() }
    }

    fun setShowClock(show: Boolean) {
        viewModelScope.launch { applyShowClock(show) }
    }

    /**
     * Settings › Home (brief sh-3): store the choice. The photo starts or stops with the style it
     * resolves to — the collector in `init` does that, for this row and for an OpenCode
     * Disconnect alike, so nothing waits for a resume. While OpenCode isn't configured there is
     * nothing to switch: the row says so and a tap stores nothing.
     */
    fun setHomeStyle(style: HomeStyle) {
        viewModelScope.launch { applyHomeStyle(style) }
    }

    fun setDiagnostics(on: Boolean) {
        app.setDiagnosticsFlag(on)
        viewModelScope.launch { prefsStore.update { it.copy(diagnostics = on) } }
    }

    /** Settings › Home: cycles motion pacing Calm → Normal → Lively. */
    fun cycleMotionSpeed() {
        viewModelScope.launch {
            val entries = MotionSpeed.entries
            val current = prefsStore.data.first().motionSpeed
            applyMotionSpeed(entries[(entries.indexOf(current) + 1) % entries.size])
        }
    }

    /** Focus clip on the pass header: pauses non-rush buzzes and tucks waiting tickets under a clip. */
    fun togglePassHeld() {
        setPassHeld(!extra.value.passHeld)
    }

    fun setPassHeld(held: Boolean) = applyPassHeld(held)

    private suspend fun applyShowClock(show: Boolean) = withContext(Dispatchers.Main.immediate) {
        prefsStore.update { it.copy(showClock = show) }
    }

    /** False when no OpenCode server is configured (the same guard as the Settings › Home row). */
    private suspend fun applyHomeStyle(style: HomeStyle): Boolean = withContext(Dispatchers.Main.immediate) {
        val prefs = prefsStore.data.first()
        if (prefs.openCodeUrl.isEmpty() || prefs.openCodePassword.isEmpty()) return@withContext false
        prefsStore.update { it.copy(homeStyle = style) }
        true
    }

    private suspend fun applyMotionSpeed(speed: MotionSpeed) = withContext(Dispatchers.Main.immediate) {
        prefsStore.update { it.copy(motionSpeed = speed) }
    }

    private suspend fun applyAskProvider(kind: AiKind): Boolean = withContext(Dispatchers.Main.immediate) {
        val installed = AiApps.installed(appsRepo.apps.value)
        if (kind !in installed) return@withContext false
        prefsStore.update { it.copy(aiPackage = kind.packages.first()) }
        true
    }

    private fun applyPassHeld(held: Boolean) {
        extra.update { it.copy(passHeld = held) }
    }

    private suspend fun applyPins(pins: List<LaunchableApp>) = withContext(Dispatchers.Main.immediate) {
        prefsStore.update { prefs ->
            prefs.copy(slots = Ranking.railSlots(pins.map { SlotPref(it.packageName, it.activityName, pinned = true) }))
        }
    }

    private suspend fun applyHide(target: LaunchableApp) = withContext(Dispatchers.Main.immediate) {
        prefsStore.update { prefs ->
            prefs.copy(
                hiddenPackages = (prefs.hiddenPackages + target.packageName).distinct(),
                slots = prefs.slots.map { slot ->
                    if (slot.packageName == target.packageName) SlotPref() else slot
                },
            )
        }
    }

    private suspend fun applyUnhide(app: LaunchableApp) = withContext(Dispatchers.Main.immediate) {
        prefsStore.update {
            it.copy(hiddenPackages = it.hiddenPackages.filterNot { pkg -> pkg == app.packageName })
        }
    }

    private suspend fun applyRestoreLayout(slots: List<SlotPref>, hidden: List<String>) =
        withContext(Dispatchers.Main.immediate) {
            prefsStore.update {
                it.copy(slots = Ranking.railSlots(slots), hiddenPackages = hidden.distinct())
            }
        }

    /** Undoes one logged agent change once, through the same setters; never logs another entry. */
    fun undoAgentChange(id: String) {
        viewModelScope.launch {
            agentUndoLock.withLock {
                val entry = runCatching { agentChangesStore.entries().firstOrNull { it.id == id } }
                    .getOrNull() ?: return@withLock
                if (entry.undone) return@withLock
                val restored = runCatching { undoEntry(entry) }.getOrDefault(false)
                if (restored) runCatching { agentChangesStore.markUndone(id) }
            }
        }
    }

    private suspend fun undoEntry(entry: AgentChangeEntry): Boolean = when (entry.tool) {
        SettingsSetTool.NAME -> when (entry.settingKey) {
            "home_style" -> when (entry.previousString) {
                "print" -> applyHomeStyle(HomeStyle.Print)
                "sessions" -> applyHomeStyle(HomeStyle.Sessions)
                else -> false
            }
            "motion_speed" -> {
                val speed = MotionSpeed.entries.firstOrNull { it.label.lowercase() == entry.previousString }
                    ?: return false
                applyMotionSpeed(speed)
                true
            }
            "show_clock" -> {
                val show = entry.previousBool ?: return false
                applyShowClock(show)
                true
            }
            "ask_provider" -> {
                val label = entry.previousString ?: return false
                val kind = AiApps.installed(appsRepo.apps.value).firstOrNull { it.label == label }
                    ?: return false
                applyAskProvider(kind)
            }
            "pass_held" -> {
                val held = entry.previousBool ?: return false
                applyPassHeld(held)
                true
            }
            else -> false
        }
        "layout_set" -> {
            val slots = entry.previousSlots ?: return false
            val hidden = entry.previousHidden ?: return false
            applyRestoreLayout(slots, hidden)
            true
        }
        else -> false
    }

    /** Stamps today's epoch day once the "Service." inbox-zero moment plays so it runs at most once/day. */
    fun markServicePlayed() {
        val day = today()
        viewModelScope.launch {
            prefsStore.update { prefs -> if (prefs.serviceDay == day) prefs else prefs.copy(serviceDay = day) }
        }
    }

    fun sendQuickAnswer(session: BoardSession, quick: QuickAnswer, decline: Boolean = false) =
        docket.sendQuickAnswer(session, quick, decline)

    fun cycleAi() = ask.cycleAi()

    fun openAi(host: Context, prompt: String) = ask.openAi(host, prompt)

    fun askOpenCode(text: String, project: String, ticket: Long, openToken: Long) =
        ask.askOpenCode(text, project, ticket, openToken)

    fun clearAskResult() = ask.clearAskResult()

    fun mintAskToken(): Long = ask.mintAskToken()

    fun onStarted(isStarted: Boolean) {
        openCode.onStarted(isStarted)
        if (isStarted) {
            app.hub.onForeground()
            viewModelScope.launch { com.folio.launcher.notebook.NotesOutbox.flush(app) }
        } else app.hub.onBackground()
    }

    fun openGoogleSearch(host: Context) = ask.openGoogleSearch(host)

    fun onSearchQuery(query: String) = search.onSearchQuery(query)

    fun onSearchOpened() = search.onSearchOpened()

    fun follow(host: Context, route: SearchRoute, query: String) = search.follow(host, route, query)

    fun setOpenRouterKey(text: String): Boolean = search.setOpenRouterKey(text)

    fun retryOpenRouterKey() = search.retryOpenRouterKey()

    fun clearOpenRouterKey() = search.clearOpenRouterKey()

    suspend fun connectOpenCode(address: String, password: String): OpenCodeConnectResult =
        openCode.connectOpenCode(address, password)

    suspend fun savedOpenCode(): OpenCodeSaved = openCode.savedOpenCode()

    fun clearOpenCode() = openCode.clearOpenCode()

    fun setPhoneTools(on: Boolean) = phone.setPhoneTools(on)

    fun setPhoneTool(name: String, on: Boolean) = phone.setPhoneTool(name, on)

    fun setHomeRefresh(on: Boolean) = homeRefresh.setHomeRefresh(on)

    fun refreshPhonePermissions() = phone.refreshPermissions()

    fun tapHomeLine(id: String) {
        val now = System.currentTimeMillis()
        val line = tidbitsStore.state.value.current.firstOrNull { it.id == id }
        tidbitsStore.mark(id, TidbitState.Tapped, now)
        app.hub.onLineState(id, TidbitState.Tapped, line, now)
    }

    fun dismissHomeLine(id: String) {
        val now = System.currentTimeMillis()
        val line = tidbitsStore.state.value.current.firstOrNull { it.id == id }
        tidbitsStore.mark(id, TidbitState.Dismissed, now)
        app.hub.onLineState(id, TidbitState.Dismissed, line, now)
    }

    fun openSession(host: Context, sessionId: String) = docket.openSession(host, sessionId)

    fun openInOpenCode(host: Context, session: BoardSession) = docket.openInOpenCode(host, session)

    fun markSeen(rootId: String, finishedMs: Long) = docket.markSeen(rootId, finishedMs)

    fun openPeek(session: BoardSession) = docket.openPeek(session)

    fun closePeek() = docket.closePeek()

    fun sendFormAnswer(askId: String, fingerprint: String, inputs: Map<Int, FieldInput>) =
        docket.sendFormAnswer(askId, fingerprint, inputs)

    fun answerPermission(askId: String, fingerprint: String, approve: Boolean) =
        docket.answerPermission(askId, fingerprint, approve)

    fun interruptSession(sessionId: String) = docket.interruptSession(sessionId)

    fun sendFollowUp(sessionId: String, text: String) = docket.sendFollowUp(sessionId, text)

    fun skipRole() = access.skipRole()

    fun skipWallpaper() = access.skipWallpaper()

    fun skipAccess() = access.skipAccess()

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

    /**
     * The first frame's state, from the board on disk alone (brief fl-1): its rows, its style, its
     * read clock, and the presence that board decides. The link is Checking — an address and
     * password were saved when that board was written — and [LinkPolicy] is asked with the network
     * already seeded, so a cold start with no network says Offline on the first frame and a cold
     * start with one is Live from the first frame.
     */
    private fun initialFrame(stored: StoredBoard?): HomeUiState {
        val mode = ringer.visual.value
        val now = System.currentTimeMillis()
        val liveTidbits = TidbitRules.live(tidbitsStore.state.value.current, now)
        val firstLines = TidbitRules.lines(liveTidbits).map { it.toHomeLine() }
        val firstQuote = TidbitRules.quote(liveTidbits)?.toHomeLine()
        if (stored == null) {
            return HomeUiState(
                versionName = BuildConfig.VERSION_NAME,
                mode = mode,
                homeLines = firstLines,
                agentQuote = firstQuote,
            )
        }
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
        val stepped = openCode.presence.step(style = style, link = link)
        openCode.presence = stepped
        return HomeUiState(
            versionName = BuildConfig.VERSION_NAME,
            mode = mode,
            openCodeLink = link,
            homeLink = homeLink,
            openCodeAddressSet = stored.identity.isNotEmpty(),
            openCodeSessions = stored.rail,
            sessionGroups = groups,
            homeStyle = style,
            pageLayout = pageLayoutFor(style, link),
            startOnPass = stepped.startOnPass,
            openCodeReadAtMs = stored.readAtMs,
            boardPreRead = now - stored.readAtMs > BOARD_OLD_MS,
            homeLines = firstLines,
            agentQuote = firstQuote,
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
        aux: HomeAux,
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
        val liveTidbits = TidbitRules.live(aux.tidbits.current, System.currentTimeMillis())
        val homeLines = TidbitRules.lines(liveTidbits).map { it.toHomeLine() }
        val agentQuote = TidbitRules.quote(liveTidbits)?.toHomeLine()
        val packages = apps.mapTo(HashSet()) { it.packageName }
        val aiInstalled = AiApps.installedFrom(packages)
        val aiKind = AiApps.resolve(prefs.aiPackage, aiInstalled)
        val aiPackage = aiKind?.let { AiApps.matchedPackage(it, packages) }.orEmpty()

        val grants = extraState.grants
        val openCode = openCodeLink(prefs, extraState.openCodeLink)
        // Brief folio-off-1: the link as the policy sees it (net, failures, last good read).
        val homeLink = this.openCode.linkDecision(prefs, openCode).homeLink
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
        val stored = this.openCode.storedBoard
        val loaded = if (stored != null && prefs.openCodeUrl.isNotEmpty() &&
            prefs.openCodePassword.isNotEmpty() && stored.identity == prefs.openCodeUrl
        ) {
            stored
        } else {
            if (stored != null) this.openCode.dropStoredBoard()
            null
        }
        val board = extraState.openCode ?: loaded?.board
        // Brief folio-off-2: while the link isn't Ok — or before this start's first read lands —
        // the held board is judged at the moment it was read, so no row ages out or flashes to the
        // photo while an unlock read is still waiting on a down server.
        val readAtMs = if (extraState.openCode != null) extraState.openCodeReadAtMs else loaded?.readAtMs ?: 0L
        val windowsNow = if ((openCode != OpenCodeLink.Ok || this.openCode.firstReadPending) && readAtMs > 0L) {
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
        // Brief b5: the pass is a page to the right, so the presence only decides the one start
        // state that still opens on it — a refused password. The photograph is home on every other
        // start and the pass never takes over by itself. Brief fl-1b: an old board's rows stand
        // still — timers at the read, no motion — until this start's first read lands (2 min is
        // young enough to play on); that is styling only.
        val presenceNow = this.openCode.presence.step(style = homeStyle, link = openCode)
        this.openCode.presence = presenceNow
        val boardAgeMs = if (readAtMs > 0L) System.currentTimeMillis() - readAtMs else 0L
        val boardPreRead = this.openCode.firstReadPending && board != null && boardAgeMs > BOARD_OLD_MS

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
            openCodeSessions = if (openCode == OpenCodeLink.NotSet) {
                emptyList()
            } else {
                SessionRules.railShown(board?.sessions.orEmpty(), prefs.openCodeSeen)
            },
            openCodeReadAtMs = if (openCode == OpenCodeLink.NotSet) 0L else readAtMs,
            sessionGroups = sessionGroups,
            homeStyle = homeStyle,
            pageLayout = pageLayoutFor(homeStyle, openCode, prefs),
            motionSpeed = prefs.motionSpeed,
            passHeld = extraState.passHeld,
            serviceDay = prefs.serviceDay,
            startOnPass = presenceNow.startOnPass,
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
            replyChips = aux.chips,
            replyChipsKept = aux.kept,
            phoneTools = aux.phoneTools,
            homeLines = homeLines,
            agentQuote = agentQuote,
            homeRefresh = aux.homeRefresh,
            agentChanges = aux.agentChanges,
        )
    }

    /**
     * Today's pages: Home always, and Sessions only under the rule the two-page pager always had
     * (Sessions style with an OpenCode server set). Notebook, Day and Gym are not built yet.
     * Config `pages.order` and place `first_right_page` feed this later.
     */
    private fun pageLayoutFor(style: HomeStyle, link: OpenCodeLink, prefs: Prefs? = null): PageLayout {
        val available = buildSet {
            add(HomePage.Home)
            if (prefs != null && prefs.hubAddress.isNotEmpty() && prefs.hubToken.isNotEmpty()) add(HomePage.Notebook)
            if (style == HomeStyle.Sessions && link != OpenCodeLink.NotSet) add(HomePage.Sessions)
        }
        return PageOrder.resolve(PageOrder.DEFAULT_ORDER, available, firstRight = null)
    }

    private data class HomeAux(
        val chips: List<String>,
        val kept: Int,
        val phoneTools: PhoneToolsState,
        val tidbits: TidbitsSnapshot,
        val homeRefresh: HomeRefreshState,
        val agentChanges: List<AgentChange>,
    )

    private fun Tidbit.toHomeLine(): HomeLine = HomeLine(
        id = id,
        kind = when (kind) {
            TidbitKind.Nudge -> HomeLineKind.Nudge
            TidbitKind.Quote -> HomeLineKind.Quote
            TidbitKind.Session -> HomeLineKind.Session
            TidbitKind.Weather -> HomeLineKind.Weather
            TidbitKind.Info -> HomeLineKind.Info
            TidbitKind.Routine -> HomeLineKind.Routine
            TidbitKind.Gym -> HomeLineKind.Gym
            TidbitKind.Health -> HomeLineKind.Health
        },
        text = text,
        detail = detail,
        action = action,
    )

    internal data class ExtraState(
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
        /** Session-scoped focus clip: pauses non-rush buzzing and tucks waiting tickets. */
        val passHeld: Boolean = false,
    )

    override fun onCleared() {
        PhoneTools.unbindHands(agentHands)
        super.onCleared()
    }

    companion object {
        private const val USAGE_RECHECK_MS = 60_000L

        /** Contract §3: a tick every 5 s; the last board is held for as long as the link is down. */
        internal const val OPENCODE_TICK_MS = 5_000L

        /** Brief fl-1b: a board this old before this start's first read stands still (timers, motion). */
        private const val BOARD_OLD_MS = 2L * 60 * 1000

        /** Wait threshold past which the single oldest waiting ticket marks RUSH and breaks through a hold. */
        const val RUSH_WAIT_MS = 15L * 60 * 1000
        const val STOP_ACTION_ID = "__stop__"
        const val FOLLOWUP_ACTION_ID = "__followup__"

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
    }
}
