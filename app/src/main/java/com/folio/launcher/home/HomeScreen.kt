package com.folio.launcher.home

import android.os.Build
import android.view.HapticFeedbackConstants
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.PagerState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.util.lerp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.currentStateAsState
import com.folio.launcher.data.AiApps
import com.folio.launcher.data.AppShortcut
import com.folio.launcher.data.AskStart
import com.folio.launcher.data.BoardSession
import com.folio.launcher.data.FieldInput
import com.folio.launcher.data.GoogleSearch
import com.folio.launcher.data.HomeLine
import com.folio.launcher.data.HomeLink
import com.folio.launcher.data.HomeUiState
import com.folio.launcher.data.LaunchableApp
import com.folio.launcher.data.OpenCodeLink
import com.folio.launcher.data.QuickAnswer
import com.folio.launcher.data.Ranking
import com.folio.launcher.data.RingerVisual
import com.folio.launcher.data.SearchHint
import com.folio.launcher.data.SearchRoute
import com.folio.launcher.data.SessionPeek
import com.folio.launcher.data.Spotify
import com.folio.launcher.data.StatusShade
import com.folio.launcher.onboarding.Onboarding
import com.folio.launcher.recents.DockRowHeight
import com.folio.launcher.recents.ExpandingDock
import com.folio.launcher.search.AppPicker
import com.folio.launcher.search.AskOverlay
import com.folio.launcher.search.SearchOverlay
import com.folio.launcher.ui.FrostScrim
import com.folio.launcher.ui.FrostedGround
import com.folio.launcher.ui.PassOrange
import com.folio.launcher.ui.PrintInk
import com.folio.launcher.ui.VoidBlack
import com.folio.launcher.ui.rememberFrostedPrint
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

@Composable
fun HomeScreen(
    state: HomeUiState,
    idleEpoch: Int,
    requestedPage: String?,
    onPageHandled: () -> Unit,
    launches: Map<String, List<Long>>,
    onLaunch: (LaunchableApp) -> Unit,
    onAppInfo: (LaunchableApp) -> Unit,
    onPin: (Int, LaunchableApp) -> Unit,
    onReorder: (Int, Int) -> Unit,
    onSetRinger: (RingerVisual) -> Unit,
    onOpenSettings: () -> Unit,
    onOpenHealth: () -> Unit,
    onPickPhoto: () -> Unit,
    onSetDefault: () -> Unit,
    onSkipRole: () -> Unit,
    onSkipWallpaper: () -> Unit,
    onUseSystemWallpaper: () -> Unit,
    onOpenDnd: () -> Unit,
    onSkipAccess: () -> Unit,
    onSilentHint: () -> Unit,
    onMediaHint: () -> Unit,
    onNextBing: () -> Unit,
    onPreviousTrack: () -> Unit,
    onPlayPause: () -> Unit,
    onSkipTrack: () -> Unit,
    onOpenPlayer: () -> Unit,
    onHideApp: (LaunchableApp) -> Unit,
    onAskAi: (String) -> Unit,
    onOpenGoogleSearch: () -> Unit,
    searchHint: SearchHint = SearchHint(),
    onSearchQuery: (String) -> Unit = {},
    /** Search is opening: Jev's connection can be opened ahead of the first keystroke. */
    onSearchOpen: () -> Unit = {},
    onSearchRoute: (SearchRoute, String) -> Unit = { _, _ -> },
    /** Swipe down on idle: the notification shade, unless a test listens in. */
    onExpandShade: (() -> Unit)? = null,
    /** A held app's shortcuts for its menu (none unless Opagent is Home); read off the main thread. */
    shortcuts: suspend (LaunchableApp) -> List<AppShortcut> = { emptyList() },
    onShortcut: (AppShortcut) -> Unit = {},
    /** A tap on the OpenCode rail: the peek card for that row's session (brief folio-7). */
    onOpenPeek: (BoardSession) -> Unit = {},
    /** The peek card's button: that session in the OpenCode app. */
    onOpenInOpenCode: (String) -> Unit = {},
    /** A tap on an agent-set home line: records it and runs its action. */
    onHomeLineTap: (HomeLine) -> Unit = {},
    /** An agent-set home line swiped away or dismissed from TalkBack. */
    onHomeLineDismiss: (String) -> Unit = {},
    /** A hold on a session (rail, pass or board): that session straight in the OpenCode app. */
    onHoldSession: ((BoardSession) -> Unit)? = null,
    /** Send on the peek card's question: its id, the fingerprint shown at touch-down, and the fields. */
    onSendPeekAnswer: (String, String, Map<Int, FieldInput>) -> Unit = { _, _, _ -> },
    /** Deny, or approve once, the peek card's permission: its id and the fingerprint shown. */
    onDenyPeekPermission: (String, String) -> Unit = { _, _ -> },
    onApprovePeekPermission: (String, String) -> Unit = { _, _ -> },
    /** Hold-to-stop a running session from its docket. */
    onInterruptSession: (String) -> Unit = {},
    /** Follow-up prompt sent to an existing session from its docket. */
    onSendFollowUp: (String, String) -> Unit = { _, _ -> },
    /** Focus clip on the pass header: toggles holding incoming non-rush asks. */
    onTogglePassHeld: () -> Unit = {},
    /** Stamps today's epoch day once the once-a-day "Service." clear moment plays. */
    onServicePlayed: () -> Unit = {},
    /** Swipe-to-answer on a simple waiting ticket after the 3 s Undo window. */
    onQuickAnswer: (BoardSession, QuickAnswer, Boolean) -> Unit = { _, _, _ -> },
    /** The peek card's drag down, a tap outside it, Back or Home. */
    onClosePeek: () -> Unit = {},
    /** The settled page changed: false = the photograph (page 0), true = the pass (page 1). */
    onPassPageShown: (Boolean) -> Unit = {},
    /**
     * Ask's Send with OpenCode chosen (brief folio-9b): the typed text, the picked project's
     * directory, the ticket the chips were drawn from, and this overlay instance's open token.
     */
    onAskOpenCode: (String, String, Long, Long) -> Unit = { _, _, _, _ -> },
    /** The overlay has shown the last Send's line, or closed: it is forgotten. */
    onAskResultShown: () -> Unit = {},
    /**
     * A fresh token for one opening of the Ask overlay (brief folio-9c note 5): the ViewModel mints
     * it, so an Activity re-creation never hands out a number an earlier overlay used.
     */
    onNewAskToken: () -> Long = { 0L },
) {
    val density = LocalDensity.current
    val scope = rememberCoroutineScope()
    val view = LocalView.current
    val context = LocalContext.current
    // A hold on a session buzzes as the home's other holds do, then opens it in OpenCode; one
    // lambda for the rail, the pass and the board, null (no hold at all) when nobody handles it.
    val holdSessionNow = rememberUpdatedState(onHoldSession)
    val buzzThenHold = remember(view) {
        { session: BoardSession ->
            view.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
            holdSessionNow.value?.invoke(session)
            Unit
        }
    }
    val holdSession: ((BoardSession) -> Unit)? = if (onHoldSession != null) buzzThenHold else null
    val pull = remember { SheetPull() }
    // The sheet pulled off its rest, derived so a drag's frame never recomposes the home itself
    // (brief sh-2b item 6: the pass holds still while the sheet is open).
    val sheetOpen by remember { derivedStateOf { pull.px > 8f } }
    // A value of 0 is the sheet at rest closed — never read per frame in composition; it flips
    // only when a drag leaves or returns to 0. Paging is enabled only while this is true.
    val sheetAtRest by remember { derivedStateOf { pull.px <= 0f } }
    // Remove animations (and power saving) stills the pass: programmatic page changes are instant
    // and the docket drops at once, exactly as the pass's own motion does.
    val motion = rememberPassMotionAllowed()
    var searchOpen by remember { mutableStateOf(false) }
    var askOpen by remember { mutableStateOf(false) }
    /** The full board behind a "+N more" row (brief sh-2a). */
    var boardOpen by remember { mutableStateOf(false) }
    var query by remember { mutableStateOf("") }
    var askQuery by remember { mutableStateOf("") }
    /** This overlay instance (brief folio-9b): a result from another instance is dropped. */
    var askToken by remember { mutableLongStateOf(0L) }
    /** The board's server ticket the chips were drawn from, fixed when the overlay opened. */
    var askTicket by remember { mutableLongStateOf(0L) }
    var pinSlot by remember { mutableIntStateOf(-1) }
    var lookOverride by remember { mutableStateOf<RingerVisual?>(null) }
    var flashLook by remember { mutableStateOf(false) }
    var lookReady by remember { mutableStateOf(false) }
    var revealOrigin by remember { mutableStateOf(Offset.Zero) }
    var revealTarget by remember { mutableStateOf<RingerVisual?>(null) }
    val revealProgress = remember { Animatable(0f) }
    // Where the screen and the pass's own room sit in the root (brief folio-sil-1): the pass has no
    // full-screen gesture surface of its own, so its hold's finger is reported in its room's
    // coordinates and brought back to the screen's for the wash's circle. The room slides with
    // page 1, so its origin is a plain holder: onGloballyPositioned fires every frame of a swipe
    // and that must not recompose home.
    var screenInRoot by remember { mutableStateOf(Offset.Zero) }
    val passRoomInRoot = remember { RootOffset() }
    val appMenu = rememberAppMenuState()

    // The pages the home pager holds, resolved by the ViewModel (today: Home, plus Sessions in
    // Sessions style with OpenCode configured — [Home, Sessions] or Home alone). One page and no
    // pager otherwise.
    val layout = state.pageLayout
    val pages = layout.pages
    val multiPage = pages.size > 1
    val homeIndex = layout.homeIndex
    val sessionsIndex = pages.indexOf(HomePage.Sessions)
    val startPage = if (state.startOnPass && sessionsIndex >= 0) sessionsIndex else homeIndex
    // Bumped synchronously in ON_STOP: an unlock or return rebuilds the pager settled on its start
    // page, so the first frame back is the photograph with no flash of the pass and no slide.
    var homeStartEpoch by remember { mutableIntStateOf(0) }
    val pagerState = if (multiPage) {
        // Plain remember, never rememberSaveable/rememberPagerState: the page must not survive
        // process death, activity recreation or a Settings round trip (home starts on the
        // photograph, or the refused-password pass), and ON_STOP bumps the epoch so a return from
        // another app or an unlock starts settled on that start page.
        remember(homeStartEpoch, pages) {
            PagerState(currentPage = startPage, pageCount = { pages.size })
        }
    } else {
        null
    }
    // The settled page drives everything that used to answer state.showPass. It changes only when a
    // page settles, never per frame while swiping (PagerState.settledPage holds the page a scroll
    // started from until the scroll ends); single-page mode is always home, never the pass.
    val showPass by remember(pagerState, sessionsIndex) {
        derivedStateOf {
            pagerState != null && sessionsIndex >= 0 && pagerState.settledPage == sessionsIndex
        }
    }
    val notebookShown = pagerState?.settledPage?.let { pages[it] == HomePage.Notebook } == true
    val dayShown = pagerState?.settledPage?.let { pages[it] == HomePage.Day } == true
    val gymShown = pagerState?.settledPage?.let { pages[it] == HomePage.Gym } == true
    val passPageShown = rememberUpdatedState(onPassPageShown)
    LaunchedEffect(showPass) { passPageShown.value(showPass) }

    fun moveToPage(page: Int) {
        val ps = pagerState ?: return
        if (page !in pages.indices) return
        val still = motion.still
        scope.launch {
            if (still) ps.scrollToPage(page) else ps.animateScrollToPage(page)
        }
    }

    fun pageIndex(wire: String) = HomePage.fromWire(wire)?.let { pages.indexOf(it) }?.takeIf { it >= 0 }

    // A home line's action that names a page moves the pager there when that page is in the
    // layout; the tap is still recorded through the parent, whose unknown actions do nothing.
    val handleHomeLineTap: (HomeLine) -> Unit = { line ->
        onHomeLineTap(line)
        val action = line.action
        if (action != null && action.startsWith("open_page:")) {
            pageIndex(action.removePrefix("open_page:"))?.let(::moveToPage)
        }
    }

    // A refused password still needs to be seen: when it is learned (or the screen starts in it),
    // the pass page is where its "refused the password" line lives.
    LaunchedEffect(multiPage, state.startOnPass) {
        val ps = pagerState ?: return@LaunchedEffect
        if (!state.startOnPass || sessionsIndex < 0 || ps.settledPage == sessionsIndex) {
            return@LaunchedEffect
        }
        if (motion.still) ps.scrollToPage(sessionsIndex) else ps.animateScrollToPage(sessionsIndex)
    }

    // Unlock / return from another app: home is the start page on the first frame back, with no
    // flash of the pass and no slide. The epoch bump happens synchronously in ON_STOP (not a posted
    // coroutine), and the pager is rebuilt before the first frame is drawn.
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    DisposableEffect(lifecycle, multiPage) {
        val observer = LifecycleEventObserver { _, event ->
            if (multiPage && event == Lifecycle.Event.ON_STOP) homeStartEpoch += 1
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }

    // The pass is on screen and nothing covers it. These are the same conditions SessionsHome's own
    // paused input uses, so the ticker and the pass always agree on whether the pass is live.
    val passStill = sheetOpen || state.peek != null || appMenu.shown != null || pinSlot >= 0
    val passOnScreen = showPass && state.onboarding == null && !searchOpen && !askOpen &&
        (boardOpen || !passStill)
    // The board behind "+N more" belongs to the pass's rows: a refused password, a disconnect, a
    // switch to Print or a board that emptied closes it. An empty opaque screen is never a place to
    // leave someone (brief sh-3f note 3). An outage keeps it: the rows are still there, dimmed.
    val boardHasRows = state.sessionGroups.let {
        it.waiting.isNotEmpty() || it.running.isNotEmpty() || it.finished.isNotEmpty()
    }
    val boardLive = showPass && boardHasRows && state.openCodeLink != OpenCodeLink.NotSet &&
        state.openCodeLink != OpenCodeLink.Unauthorized
    LaunchedEffect(boardOpen, boardLive) {
        if (boardOpen && !boardLive) boardOpen = false
    }
    // One ticker for the whole home (brief sh-2a): a second only while a waiting or running row is
    // on the pass or the board and that surface is on screen, a minute otherwise (brief sh-2f
    // note 9: it used to tick every second under the Ask overlay too). Only timer texts read it.
    val started = LocalLifecycleOwner.current.lifecycle.currentStateAsState().value.isAtLeast(Lifecycle.State.STARTED)
    val rowsLive = state.sessionGroups.waiting.isNotEmpty() || state.sessionGroups.running.isNotEmpty()
    // Brief folio-off-3: a frozen row is no reason to tick a second. While the link is offline or not
    // answering the rows stand still at the last read; the clock keeps a minute for the cue's age.
    // Brief fl-1b: an old board before this start's first read stands still the same way.
    val linkStale = state.homeLink is HomeLink.Offline || state.homeLink is HomeLink.NotAnswering
    val rowsFrozen = linkStale || state.boardPreRead
    val passLive = started && rowsLive && passOnScreen && !rowsFrozen
    val passClock = rememberPassClock(passLive, state.homeLink to state.boardPreRead)
    val look = lookOverride ?: state.mode
    val developing = revealTarget != null
    // The pass's frosted print (brief fp-1): made once per print, off the main thread.
    val frost by rememberFrostedPrint(state.wallpaper)
    LaunchedEffect(state.mode) {
        if (lookOverride == state.mode) lookOverride = null
        if (!lookReady) {
            lookReady = true
            return@LaunchedEffect
        }
        if (developing) return@LaunchedEffect
        flashLook = true
        delay(1100)
        flashLook = false
    }

    // A notification can launch the process before the first prefs-backed layout.
    if (requestedPage == null || state.pageLayoutReady) LaunchedEffect(idleEpoch) {
        if (idleEpoch == 0) return@LaunchedEffect
        searchOpen = false
        askOpen = false
        query = ""
        askQuery = ""
        pinSlot = -1
        boardOpen = false
        appMenu.close()
        // snapTo cancels a develop mid-way, before it lets go of the look and its name.
        lookOverride = null
        flashLook = false
        revealTarget = null
        revealProgress.snapTo(0f)
        pull.cancelSettle()
        pull.locked = false
        pull.showing = false
        pull.px = 0f
        // Home is home: the peek card goes with everything else, and the photograph is the page.
        onClosePeek()
        moveToPage(if (requestedPage == null) startPage else pageIndex(requestedPage) ?: homeIndex)
        onPageHandled()
    }

    BoxWithConstraints(
        Modifier
            .fillMaxSize()
            .onGloballyPositioned { screenInRoot = it.positionInRoot() },
    ) {
        val rowPx = with(density) { DockRowHeight.toPx() }
        val railPkgs = remember(state.rail) { state.rail.mapNotNull { it.app?.packageName }.toSet() }
        val extras = remember(state.apps, railPkgs, launches, state.hiddenPackages) {
            Ranking.drawer(state.apps, railPkgs, launches, hidden = state.hiddenPackages)
        }
        val paneHeight = maxHeight
        val maxSheetPx = with(density) { (paneHeight * 0.62f).toPx() }.coerceAtLeast(rowPx * 3.2f)
        val peekSheetPx = sheetPeekPx(rowPx, maxSheetPx)

        fun grabSheet() {
            pull.cancelSettle()
            pull.locked = false
        }

        fun animateSheetTo(target: Float, velocityY: Float = 0f) {
            pull.cancelSettle()
            val full = sheetIsFull(target, maxSheetPx)
            if (target > 8f) pull.showing = true
            if (!full) pull.locked = false
            pull.settleJob = scope.launch {
                val start = pull.px
                animate(
                    initialValue = start,
                    targetValue = target,
                    initialVelocity = -velocityY,
                    animationSpec = sheetSpring(),
                ) { value, _ ->
                    pull.px = value
                }
                pull.px = target
                pull.locked = full
                pull.showing = target > 8f
                if (target > 8f && abs(target - start) > 8f) {
                    val tick = if (Build.VERSION.SDK_INT >= 34) {
                        HapticFeedbackConstants.GESTURE_START
                    } else {
                        HapticFeedbackConstants.KEYBOARD_TAP
                    }
                    view.performHapticFeedback(tick)
                }
            }
        }

        fun settleSheet(velocityY: Float = 0f) {
            animateSheetTo(
                sheetSettleTarget(pull.px, peekSheetPx, maxSheetPx, velocityY),
                velocityY,
            )
        }

        // An overlay's own input is the only input: the docket's sheet is up while `peek` is set,
        // and the home's gestures and accessibility actions step out of the way for it too
        // (brief pk-1f note 9).
        val gesturesEnabled = state.onboarding == null && !searchOpen && !askOpen && !boardOpen &&
            pinSlot < 0 && appMenu.shown == null && state.peek == null
        fun sheetDrag(): Modifier = Modifier.folioSheetPull(
            enabled = gesturesEnabled,
            pull = pull,
            maxPx = maxSheetPx,
            onGrab = { grabSheet() },
            onSettle = { settleSheet(it) },
            onSwipeDownShade = { if (onExpandShade != null) onExpandShade() else StatusShade.expand(context) },
        )

        fun collapse() {
            grabSheet()
            animateSheetTo(0f)
        }

        fun openSearch() {
            view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
            askOpen = false
            searchOpen = true
            onSearchOpen()
        }

        fun cycleRingerFrom(origin: Offset) {
            if (revealTarget != null) return
            if (pull.px > 8f) return
            val current = look
            val next = current.nextRinger()
            lookOverride = current
            revealOrigin = origin
            revealTarget = next
            flashLook = true
            view.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
            onSetRinger(next)
            scope.launch {
                revealProgress.snapTo(0f)
                revealProgress.animateTo(1f, developSpec())
                // The ringer already reads `next`: from here the hardware drives the look again.
                lookOverride = null
                revealTarget = null
                revealProgress.snapTo(0f)
                delay(1100)
                flashLook = false
            }
        }

        fun openAsk() {
            view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
            searchOpen = false
            query = ""
            askQuery = ""
            // A fresh overlay: the last Send's line (and anything typed) is gone, and the chips
            // belong to the board that is on screen now.
            onAskResultShown()
            askToken = onNewAskToken()
            askTicket = state.askTicket
            askOpen = true
            if (pull.px > 8f) collapse()
        }

        /** A sheet or search icon held: its menu, once its shortcuts are read. */
        fun openMenu(app: LaunchableApp, anchor: Rect) {
            view.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
            appMenu.open(app, anchor, shortcuts)
        }

        // Home's own gestures on whatever surface the ground is: the print on page 0, the pass's
        // panel on page 1 (brief sh-3f note 2: the panel sat over them, so inside its bounds they
        // were dead). On the pass a touch a child already took — a row, "+N more", the counts line —
        // is not the ground's at all (brief sh-3g note B), so holding a ticket never cycles the
        // ringer and tapping rows never counts toward Ask's triple tap.
        //
        // [screenOffset] is where this surface sits on the screen (brief folio-sil-1): the pass's
        // room is not the screen, and its hold's finger is reported in its own room's coordinates.
        // A null horizontal callback belongs to the Sessions pager (brief b5): the drag is left
        // unconsumed so the pager follows the finger.
        fun groundGestures(
            requireUnconsumed: Boolean = false,
            screenOffset: () -> Offset = { Offset.Zero },
            onSwipeLeft: (() -> Unit)?,
            onSwipeRight: (() -> Unit)?,
            allowNextPrint: Boolean,
        ): Modifier = Modifier
            .detectPrintSwipe(
                enabled = gesturesEnabled,
                onSwipeLeft = onSwipeLeft,
                onSwipeRight = onSwipeRight,
            )
            .detectPrintTaps(
                enabled = gesturesEnabled,
                onDoubleTap = {
                    // No print on the pass page (brief b5): a double tap turns the next print only
                    // on page 0, as Print style always does.
                    if (allowNextPrint && !showPass && pull.px < 8f) {
                        view.performHapticFeedback(HapticFeedbackConstants.CONFIRM)
                        onNextBing()
                    }
                },
                onTripleTap = { if (pull.px < 8f) openAsk() },
                requireUnconsumed = requireUnconsumed,
            )
            .detectPrintHold(
                enabled = gesturesEnabled,
                onHold = { origin -> cycleRingerFrom(origin + screenOffset()) },
                requireUnconsumed = requireUnconsumed,
            )

        BackHandler(
            enabled = boardOpen || state.peek != null || searchOpen || askOpen || pull.showing ||
                pinSlot >= 0 || showPass || notebookShown || gymShown || dayShown,
        ) {
            when {
                // The board is the topmost thing home can show (brief sh-2a): Back closes it first.
                boardOpen -> boardOpen = false
                // The peek card is next: Back closes it.
                state.peek != null -> onClosePeek()
                pinSlot >= 0 -> pinSlot = -1
                askOpen -> {
                    askOpen = false
                    askQuery = ""
                    onAskResultShown()
                }
                searchOpen -> {
                    searchOpen = false
                    query = ""
                }
                pull.locked -> animateSheetTo(peekSheetPx)
                pull.showing -> collapse()
                // After the overlays (and the sheet), Back on the pass page returns to the print.
                showPass || notebookShown || gymShown || dayShown -> moveToPage(homeIndex)
                else -> collapse()
            }
        }

        val targetLook = revealTarget
        val iconSat = if (targetLook != null) {
            lerp(look.saturation(), targetLook.saturation(), revealProgress.value)
        } else {
            look.saturation()
        }

        val parallax = rememberParallax(
            // The sensor lives only while the photo is actually on screen (brief ip-1).
            enabled = !showPass && gesturesEnabled && !developing,
        )
        val namedLook = targetLook ?: look
        // Brief b5: the photograph is the one ground under both pages (it does not slide). On the
        // pass page the frosted print and pass scrim fade in with the pager's offset, read in draw
        // (alpha on the layer, never composition) so a swipe never recomposes home.
        WallpaperLayer(
            photo = state.wallpaper,
            mode = look,
            accent = state.accent,
            parallax = parallax,
            reveal = targetLook?.let {
                GradeReveal(
                    origin = revealOrigin,
                    progress = revealProgress.value,
                    target = it,
                )
            },
            modifier = Modifier.fillMaxSize(),
        )
        if (pagerState != null) {
            val ps = pagerState
            Box(
                Modifier
                    .fillMaxSize()
                    .graphicsLayer {
                        val page = ps.currentPage + ps.currentPageOffsetFraction
                        alpha = abs(page - homeIndex).coerceIn(0f, 1f)
                    },
            ) {
                // The pass's ground (brief fp-1): the day's print, frosted and dimmed, in the
                // ringer's grade, so the pass carries the print's colour; VoidBlack lifting a touch
                // at the top until the frost is made or when there is no print. One image and one
                // gradient, never a layer per frame.
                FrostedGround(
                    frost = frost,
                    saturation = look.saturation(),
                    scrim = FrostScrim.Pass,
                )
                // The ringer's develop has no print to grade here, so it washes the ground instead
                // (brief folio-sil-1): one circle from the finger, PrintInk at a tenth where it is
                // strongest, a hairline ring at its edge, both gone by the end of the same 580 ms.
                Canvas(Modifier.fillMaxSize()) {
                    drawRingerWash(origin = revealOrigin, progress = revealProgress.value)
                }
            }
        }

        // The scrim under the sheet is drawn, not layered: a layer's alpha filled a full-screen
        // offscreen buffer every frame the sheet was open. pull.px is still read only in draw.
        Box(
            Modifier
                .fillMaxSize()
                .drawBehind {
                    val open = if (maxSheetPx <= 0f) 0f else (pull.px / maxSheetPx).coerceIn(0f, 1f)
                    if (open > 0f) drawRect(Color.Black, alpha = open * 0.38f)
                },
        )

        // The print's and the pass's gestures are pointer input only. Assistive tech gets the
        // everyday ones as actions, on the gestures' own guards, while that page is home's to
        // touch. The pass has no print to advance, so "Next print" isn't offered there.
        fun pageActions(includeNextPrint: Boolean): List<CustomAccessibilityAction> {
            if (!gesturesEnabled || pull.showing) return emptyList()
            val center = Offset(constraints.maxWidth / 2f, constraints.maxHeight / 2f)
            return buildList {
                if (includeNextPrint) {
                    add(
                        CustomAccessibilityAction("Next print") {
                            if (pull.px < 8f) {
                                view.performHapticFeedback(HapticFeedbackConstants.CONFIRM)
                                onNextBing()
                            }
                            true
                        },
                    )
                }
                add(
                    CustomAccessibilityAction("Set ringer to ${look.nextRinger().label()}") {
                        cycleRingerFrom(center)
                        true
                    },
                )
                add(
                    CustomAccessibilityAction(if (state.aiLabel.isEmpty()) "Ask" else "Ask ${state.aiLabel}") {
                        if (pull.px < 8f) openAsk()
                        true
                    },
                )
                add(
                    CustomAccessibilityAction("Open Settings") {
                        onOpenSettings()
                        true
                    },
                )
            }
        }

        val askBySwipe: () -> Unit = {
            if (pull.px < 8f) {
                view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                onAskAi("")
            }
        }
        val googleBySwipe: () -> Unit = {
            if (pull.px < 8f) {
                view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                onOpenGoogleSearch()
            }
        }

        val hint = when {
            state.silentHint &&
                state.mode == RingerVisual.Silent &&
                state.onboarding == null &&
                !searchOpen &&
                !askOpen &&
                !pull.showing ->
                "Tap to let Silent mute the ringer." to onSilentHint
            state.mediaHint &&
                state.onboarding == null &&
                !searchOpen &&
                !askOpen &&
                !pull.showing ->
                "Tap so Opagent can see what’s playing." to onMediaHint
            else -> null
        }
        // An agent's quote takes the daily quote's slot in the same styles; state.quote stays the
        // daily quote for Ask's suggestions and the pass.
        val agentQuote = state.agentQuote
        val shownQuote = agentQuote?.text ?: state.quote
        val shownQuoteAuthor = if (agentQuote != null) {
            agentQuote.detail?.takeIf { it.isNotBlank() }.orEmpty()
        } else {
            state.quoteAuthor
        }
        // Both pages draw their own clock: page 0's quote or Pulse Rail sits above it and page 1's
        // rows sit below it (the same two rooms today's switch gave them). Keeping one fixed clock
        // across a sliding pager would have to split ClockCluster's quote/rail/clock/lines column.
        val homeClock: @Composable (Boolean, String, Boolean) -> Unit = { sessionSlot, caption, captionBusy ->
            // Composed whenever home is idle: with Show clock off, the clock's slot is still the way into Settings.
            if (!searchOpen && !askOpen && state.onboarding == null) {
                ClockCluster(
                    showClock = state.showClock,
                    dimClock = namedLook == RingerVisual.Silent && (!developing || revealProgress.value > 0.45f),
                    showCharge = chargeHairlineVisible(state.charging, state.charge),
                    charge = state.charge,
                    chargeColor = chargeOvalColor(state.charging, namedLook),
                    quote = shownQuote,
                    quoteAuthor = shownQuoteAuthor,
                    sessions = state.openCodeSessions,
                    sessionsReadAtMs = state.openCodeReadAtMs,
                    homeLink = state.homeLink,
                    linkClock = passClock,
                    boardPreRead = state.boardPreRead,
                    // The pass draws its own rows below the clock; on page 0 the quote's slot is the
                    // Pulse Rail's while the board has rows, exactly as Print style has it.
                    sessionSlot = sessionSlot,
                    accent = state.accent,
                    onOpenSession = onOpenPeek,
                    onHoldSession = holdSession,
                    homeLines = state.homeLines,
                    homeLineActionLabel = { line -> homeLineTapLabel(line, state.apps, pages) },
                    onHomeLineTap = handleHomeLineTap,
                    onHomeLineDismiss = onHomeLineDismiss,
                    hintShowing = hint != null,
                    motionStill = motion.still,
                    homeLinesDrag = sheetDrag(),
                    // The date's tail while the ringer is off Sound (brief folio-sil-1): the
                    // develop's label comes and goes, this stays until the ringer moves.
                    ringerMark = if (state.mode == RingerVisual.Sound) null else state.mode.label(),
                    lookName = if (developing || flashLook) namedLook.label() else null,
                    caption = caption,
                    captionBusy = captionBusy,
                    onClockTap = { },
                    onClockLongPress = onOpenSettings,
                    onPrintLongPress = { cycleRingerFrom(it) },
                    modifier = Modifier
                        .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top))
                        .padding(top = (paneHeight * 0.045f).coerceIn(18.dp, 32.dp))
                        .graphicsLayer {
                            val span = (maxSheetPx - peekSheetPx).coerceAtLeast(1f)
                            val pastPeek = ((pull.px - peekSheetPx) / span).coerceIn(0f, 1f)
                            alpha = 1f - pastPeek * 0.92f
                            translationY = -pastPeek * 18f
                        },
                )
            }
        }

        // Page 0: the photograph home exactly as Print style draws it — quote or Pulse Rail, clock,
        // home lines, hints — over the shared ground.
        val printPage: @Composable () -> Unit = {
            Box(Modifier.fillMaxSize()) {
                val printActions = pageActions(includeNextPrint = true)
                Box(
                    Modifier
                        .fillMaxSize()
                        .then(
                            if (printActions.isEmpty()) {
                                Modifier
                            } else {
                                Modifier.semantics {
                                    contentDescription = "Print"
                                    customActions = printActions
                                }
                            },
                        )
                        .then(sheetDrag())
                        .then(
                            groundGestures(
                                // With a pager the pager takes the leftward swipe to the next page;
                                // a single page keeps opening the chosen AI app.
                                onSwipeLeft = if (homeIndex < pages.lastIndex) null else askBySwipe,
                                onSwipeRight = if (homeIndex > 0) null else googleBySwipe,
                                allowNextPrint = true,
                            ),
                        ),
                )
                // The hint stacks under the clock: on the clock's own top anchor it covered the quote.
                Column(
                    Modifier
                        .fillMaxWidth()
                        .align(Alignment.TopCenter),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    homeClock(true, state.wallpaperCaption, state.wallpaperBusy)
                    hint?.let { (text, action) ->
                        Box(
                            Modifier
                                .padding(top = 10.dp, start = 20.dp, end = 20.dp)
                                .clip(RoundedCornerShape(10.dp))
                                .background(VoidBlack.copy(alpha = 0.75f))
                                .clickable(onClick = action)
                                .padding(horizontal = 14.dp, vertical = 8.dp),
                        ) {
                            Text(
                                text,
                                color = PrintInk.copy(alpha = 0.7f),
                                fontSize = 12.sp,
                            )
                        }
                    }
                }
            }
        }

        // Page 1: the pass in the room it has today. The pager owns its horizontal swipes; the
        // room's rows and the sheet pull keep their own taps and vertical drags.
        val passPage: @Composable () -> Unit = {
            Box(Modifier.fillMaxSize()) {
                val passActions = pageActions(includeNextPrint = false)
                Box(
                    Modifier
                        .fillMaxSize()
                        .then(
                            if (passActions.isEmpty()) {
                                Modifier
                            } else {
                                Modifier.semantics {
                                    contentDescription = "Home"
                                    customActions = passActions
                                }
                            },
                        )
                        .then(sheetDrag())
                        .then(
                            groundGestures(
                                onSwipeLeft = null,
                                onSwipeRight = null,
                                allowNextPrint = false,
                            ),
                        ),
                )
                Column(
                    Modifier.fillMaxSize(),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    homeClock(false, "", false)
                    if (!searchOpen && !askOpen && state.onboarding == null) {
                        // The pass's own room: from under the clock down to the strip's top, inside the
                        // safe-drawing insets (never a share of the raw screen). Its rows pull the sheet
                        // exactly as the bare ground does, so a drag that starts on a row still opens it.
                        Box(
                            Modifier
                                .weight(1f)
                                .fillMaxWidth()
                                .windowInsetsPadding(
                                    WindowInsets.safeDrawing.only(
                                        WindowInsetsSides.Horizontal + WindowInsetsSides.Bottom,
                                    ),
                                )
                                // The wash's circle is drawn on the screen (brief folio-sil-1), so this
                                // room's place in it is kept to bring a hold's finger back to it.
                                .onGloballyPositioned { passRoomInRoot.value = it.positionInRoot() }
                                // The pass's ground takes home's gestures itself (brief sh-3f note 2): its
                                // rows and the sheet pull are inside, so they see a touch first and keep
                                // their own taps and drags — and the tap and hold detectors skip any
                                // touch a row has already taken (brief sh-3g note B).
                                .then(
                                    groundGestures(
                                        requireUnconsumed = true,
                                        screenOffset = { passRoomInRoot.value - screenInRoot },
                                        onSwipeLeft = null,
                                        onSwipeRight = null,
                                        allowNextPrint = false,
                                    ),
                                ),
                        ) {
                            BoxWithConstraints(Modifier.fillMaxSize()) {
                                val area = (maxHeight - PassMetrics.BOTTOM_RESERVE.dp).coerceAtLeast(0.dp)
                                SessionsHome(
                                    groups = state.sessionGroups,
                                    link = state.openCodeLink,
                                    homeLink = state.homeLink,
                                    readAtMs = state.openCodeReadAtMs,
                                    clock = passClock,
                                    quote = state.quote,
                                    availableDp = area.value,
                                    onOpen = onOpenPeek,
                                    onMore = { boardOpen = true },
                                    onOpenSettings = onOpenSettings,
                                    // Still while the sheet is open or an overlay covers the home.
                                    paused = passStill || boardOpen,
                                    // Brief b5: motion and the "Service." moment only while page 1 is
                                    // the settled page.
                                    visible = showPass,
                                    // An old board stands still until this start's read lands (brief fl-1b).
                                    preRead = state.boardPreRead,
                                    // The counts line opens the whole board: a group with no room is one tap away.
                                    onShowAll = { boardOpen = true },
                                    motionSpeed = state.motionSpeed,
                                    passHeld = state.passHeld,
                                    serviceDay = state.serviceDay,
                                    onToggleHold = onTogglePassHeld,
                                    onServicePlayed = onServicePlayed,
                                    onQuickAnswer = onQuickAnswer,
                                    onHold = holdSession,
                                    modifier = Modifier
                                        .padding(horizontal = 20.dp)
                                        .graphicsLayer {
                                            val span = (maxSheetPx - peekSheetPx).coerceAtLeast(1f)
                                            val pastPeek = ((pull.px - peekSheetPx) / span).coerceIn(0f, 1f)
                                            alpha = 1f - pastPeek * 0.92f
                                            translationY = -pastPeek * 18f
                                        }
                                        .folioSheetPull(
                                            enabled = gesturesEnabled,
                                            pull = pull,
                                            maxPx = maxSheetPx,
                                            onGrab = { grabSheet() },
                                            onSettle = { settleSheet(it) },
                                            onSwipeDownShade = {
                                                if (onExpandShade != null) onExpandShade() else StatusShade.expand(context)
                                            },
                                        ),
                                )
                            }
                        }
                    }
                }
            }
        }

        if (pagerState != null) {
            val ps = pagerState
            HorizontalPager(
                state = ps,
                modifier = Modifier.fillMaxSize(),
                // Brief b5: a vertical drag still goes to the sheet/shade on both pages; the pager
                // only scrolls horizontally, and paging is off while the sheet is off its rest or
                // an overlay is open (gesturesEnabled).
                userScrollEnabled = gesturesEnabled && sheetAtRest,
                beyondViewportPageCount = 0,
            ) { page ->
                when (pages[page]) {
                    HomePage.Home -> printPage()
                    HomePage.Sessions -> passPage()
                    HomePage.Notebook -> NotebookPage(notebookShown && !ps.isScrollInProgress && gesturesEnabled && sheetAtRest)
                    HomePage.Gym -> GymPage(gymShown && !ps.isScrollInProgress && gesturesEnabled && sheetAtRest)
                    HomePage.Day -> DayPage(dayShown && !ps.isScrollInProgress && gesturesEnabled && sheetAtRest, onOpenHealth)
                }
            }
        } else {
            printPage()
        }

        if (!notebookShown && !gymShown && !dayShown) Box(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .windowInsetsPadding(
                    WindowInsets.safeDrawing.only(WindowInsetsSides.Bottom + WindowInsetsSides.Horizontal),
                ),
        ) {
            // Small dots between the dock and the playback strip, clear of both: one per page,
            // shown only when there is a pager. Drawn under the dock so a rising sheet covers them.
            if (pagerState != null) {
                PageDots(
                    pagerState = pagerState,
                    pages = pages,
                    waiting = state.sessionGroups.waiting.isNotEmpty(),
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .padding(bottom = 147.dp),
                )
            }
            // Under the dock: once the sheet rises over the faded strip, taps there are for the apps.
            // Under an overlay (the pin picker too) there is no strip, so TalkBack can't reach it either.
            if (state.onboarding == null && !searchOpen && !askOpen && pinSlot < 0) {
                val namedLook = targetLook ?: look
                PlaybackStrip(
                    playing = state.musicPlaying,
                    dim = namedLook == RingerVisual.Silent,
                    onPrevious = onPreviousTrack,
                    onPlayPause = onPlayPause,
                    onNext = onSkipTrack,
                    onOpen = onOpenPlayer,
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .fillMaxWidth()
                        .padding(bottom = 156.dp)
                        .graphicsLayer {
                            val cover = if (peekSheetPx <= 0f) 0f else (pull.px / peekSheetPx).coerceIn(0f, 1f)
                            alpha = 1f - cover * 0.95f
                            translationY = cover * 28f
                        },
                )
            }
            ExpandingDock(
                pull = pull,
                maxSheetPx = maxSheetPx,
                rail = state.rail,
                extras = extras,
                iconSaturation = iconSat,
                onSettle = { settleSheet(it) },
                onLaunch = {
                    onLaunch(it)
                    searchOpen = false
                    collapse()
                },
                onMenu = { app, anchor -> openMenu(app, anchor) },
                onPinRequest = { pinSlot = it },
                onReorder = onReorder,
                onHide = { app ->
                    view.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                    onHideApp(app)
                },
                // Under an overlay a tap on the dock is the overlay's; so is TalkBack's.
                accessibilityActions = gesturesEnabled,
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .fillMaxWidth()
                    .padding(bottom = 64.dp)
                    .then(if (pull.locked) Modifier else sheetDrag()),
            )
            if (state.onboarding == null) {
                SearchButton(
                    onClick = { if (!searchOpen && !askOpen && pinSlot < 0) openSearch() },
                    onLongPress = { if (pinSlot < 0) openAsk() },
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .padding(bottom = 12.dp)
                        .graphicsLayer {
                            val open = if (maxSheetPx <= 0f) 0f else (pull.px / maxSheetPx).coerceIn(0f, 1f)
                            alpha = if (searchOpen || askOpen) 0f else 1f - open * 0.12f
                        },
                )
            }
        }

        val results = remember(query, state.apps, launches, state.rail, state.hiddenPackages) {
            if (query.isBlank()) {
                Ranking.suggest(
                    apps = state.apps.filter { it.packageName !in state.hiddenPackages },
                    rail = state.rail.mapNotNull { it.app },
                    launches = launches,
                )
            } else {
                Ranking.search(query, state.apps, launches)
            }
        }
        LaunchedEffect(searchOpen, query) { onSearchQuery(if (searchOpen) query else "") }
        val aiApp = remember(state.apps, state.aiPackage) {
            state.apps.firstOrNull { it.packageName == state.aiPackage }
        }
        val webApp = remember(state.apps) { state.apps.firstOrNull { it.packageName == GoogleSearch.PACKAGE } }
        val musicApp = remember(state.apps) { state.apps.firstOrNull { it.packageName == Spotify.PACKAGE } }
        SearchOverlay(
            visible = searchOpen,
            query = query,
            onQueryChange = { query = it },
            results = results,
            accent = state.accent,
            iconSaturation = iconSat,
            hint = searchHint,
            aiApp = aiApp,
            webApp = webApp,
            musicApp = musicApp,
            onRoute = { route ->
                val typed = query.trim()
                searchOpen = false
                query = ""
                onSearchRoute(route, typed)
            },
            onLaunch = {
                onLaunch(it)
                searchOpen = false
                query = ""
            },
            onMenu = { app, anchor -> openMenu(app, anchor) },
            onDismiss = {
                searchOpen = false
                query = ""
            },
        )

        // The menu belongs to the sheet or search result it was opened on: when that goes (or the
        // keyboard, still up under it, changes what's typed), so does the menu.
        LaunchedEffect(searchOpen, query, pull.showing) { appMenu.close() }
        appMenu.shown?.let { menu ->
            AppMenuOverlay(
                menu = menu,
                iconSaturation = iconSat,
                onShortcut = { shortcut ->
                    appMenu.close()
                    onShortcut(shortcut)
                    searchOpen = false
                    query = ""
                    collapse()
                },
                onAppInfo = {
                    appMenu.close()
                    onAppInfo(menu.app)
                },
                onDismiss = { appMenu.close() },
            )
        }

        val askChips = remember(state.aiLabel, state.quote) {
            if (state.aiLabel.isEmpty()) emptyList() else AiApps.suggestions(state.aiLabel, state.quote)
        }
        // Only this overlay instance's own result is shown or acted on (brief folio-9b).
        val askOutcome = state.askOutcome
        val askShown = askOutcome?.takeIf { it.token == askToken }?.start
        AskOverlay(
            visible = askOpen,
            aiLabel = state.aiLabel,
            query = askQuery,
            onQueryChange = { askQuery = it },
            suggestions = askChips,
            accent = state.accent,
            onAsk = { prompt ->
                onAskAi(prompt)
                askOpen = false
                askQuery = ""
                onAskResultShown()
            },
            onDismiss = {
                askOpen = false
                askQuery = ""
                onAskResultShown()
            },
            openCode = state.askOpenCode,
            projects = state.askProjects,
            sending = state.askSending,
            finished = askShown is AskStart.Started,
            note = askShown?.line.orEmpty(),
            onSend = { text, directory -> onAskOpenCode(text, directory, askTicket, askToken) },
        )

        // "Started in <project>." holds for a moment, then this overlay closes itself. A result
        // from an overlay that has since closed and reopened changes nothing here.
        LaunchedEffect(askOutcome) {
            if (askOutcome == null || askOutcome.token != askToken) return@LaunchedEffect
            if (askOutcome.start !is AskStart.Started) return@LaunchedEffect
            val at = askToken
            delay(1200)
            if (askToken != at) return@LaunchedEffect
            askOpen = false
            askQuery = ""
            onAskResultShown()
        }

        // The full board behind a "+N more" (brief sh-2a): an opaque full-screen overlay, above
        // the pass and the dock; a row here closes it and opens that session's peek card.
        if (boardOpen) {
            SessionsBoard(
                groups = state.sessionGroups,
                readAtMs = state.openCodeReadAtMs,
                clock = passClock,
                stale = linkStale,
                preRead = state.boardPreRead,
                frost = frost,
                saturation = look.saturation(),
                onOpen = { session ->
                    boardOpen = false
                    onOpenPeek(session)
                },
                onClose = { boardOpen = false },
                onHold = holdSession?.let { hold ->
                    { session: BoardSession ->
                        boardOpen = false
                        hold(session)
                    }
                },
            )
        }

        // The peek card (brief folio-7): a docket that rises from the bottom of the screen and is
        // dismissed by its dimmed home or a drag down (brief pk-1). The sheet's own 220 ms rise and
        // leave live in it, so nothing fades in with it; this wrapper only holds it composed for
        // those 220 ms (an instant hide once they are over) and drops it at once under "Remove
        // animations", like the pass's motion.
        val peek = state.peek
        var lastPeek by remember { mutableStateOf<SessionPeek?>(null) }
        SideEffect { if (peek != null) lastPeek = peek }
        AnimatedVisibility(
            visible = peek != null,
            enter = EnterTransition.None,
            exit = if (motion.still) {
                ExitTransition.None
            } else {
                // Held unchanged while the sheet slides out, then gone: the dim never animates.
                fadeOut(tween(durationMillis = 1, delayMillis = 220))
            },
        ) {
            val shown = peek ?: lastPeek
            if (shown != null) {
                SessionPeekCard(
                    peek = shown,
                    live = peek != null,
                    onDismiss = onClosePeek,
                    onOpenApp = onOpenInOpenCode,
                    onSendAnswer = onSendPeekAnswer,
                    onDenyPermission = onDenyPeekPermission,
                    onApprovePermission = onApprovePeekPermission,
                    onInterruptSession = onInterruptSession,
                    onSendFollowUp = onSendFollowUp,
                    replyChips = state.replyChips,
                )
            }
        }

        if (pinSlot >= 0) {
            AppPicker(
                title = "Pin",
                apps = state.apps,
                launches = launches,
                accent = state.accent,
                onPick = { app ->
                    onPin(pinSlot, app)
                    pinSlot = -1
                },
                onDismiss = { pinSlot = -1 },
            )
        }

        val onboardStep = state.onboarding
        var lastOnboard by remember { mutableStateOf(onboardStep) }
        SideEffect {
            if (onboardStep != null) lastOnboard = onboardStep
        }
        AnimatedVisibility(
            visible = onboardStep != null,
            enter = fadeIn(tween(280)),
            exit = fadeOut(tween(340)),
        ) {
            val step = onboardStep ?: lastOnboard
            if (step != null) {
                Onboarding(
                    step = step,
                    accent = state.accent,
                    systemWallpaperReadable = state.systemWallpaperReadable,
                    hasDndAccess = state.hasDndAccess,
                    hasUsageAccess = state.hasUsageAccess,
                    hasNowPlayingAccess = state.hasNowPlayingAccess,
                    wallpaperBusy = state.wallpaperBusy,
                    wallpaperCaption = state.wallpaperCaption,
                    onSetDefault = onSetDefault,
                    onSkipRole = onSkipRole,
                    onPickPhoto = onPickPhoto,
                    onUseBing = onNextBing,
                    onUseSystem = onUseSystemWallpaper,
                    onSkipWallpaper = onSkipWallpaper,
                    onAllowAccess = onOpenDnd,
                    onSkipAccess = onSkipAccess,
                )
            }
        }
    }
}

private fun developSpec() = tween<Float>(
    durationMillis = 580,
    easing = CubicBezierEasing(0.16f, 1f, 0.3f, 1f),
)

/**
 * The ringer's develop across the pass's own ground (brief folio-sil-1): the pass has no print to
 * grade, so a PrintInk wash spreads from [origin] instead — a tenth at its strongest at p = 0.3,
 * thinning to nothing by p = 1 — inside a hairline ring at the edge that fades out with it. The
 * radius follows the same 580 ms develop as the print. At or past p = 1 nothing is left on screen.
 */
private fun DrawScope.drawRingerWash(origin: Offset, progress: Float) {
    if (progress <= 0f || progress >= 1f) return
    val radius = hypot(
        max(origin.x, size.width - origin.x),
        max(origin.y, size.height - origin.y),
    ) * progress
    val fill = if (progress <= 0.3f) {
        0.10f * progress / 0.3f
    } else {
        0.10f * (1f - (progress - 0.3f) / 0.7f)
    }
    drawCircle(PrintInk.copy(alpha = fill.coerceAtLeast(0f)), radius = radius, center = origin)
    drawCircle(
        color = PrintInk.copy(alpha = 0.35f * (1f - progress)),
        radius = radius,
        center = origin,
        style = Stroke(width = 1.5.dp.toPx()),
    )
}

/**
 * Page dots (brief b5): 6 dp, one per page, PrintInk at full alpha on the settled page and reduced
 * on the others, with the print's hard shadow; the Sessions dot is PassOrange while a session is
 * waiting. The alpha follows the pager's offset in draw only — no composition read, no animation
 * beyond it.
 */
@Composable
private fun PageDots(
    pagerState: PagerState,
    pages: List<HomePage>,
    waiting: Boolean,
    modifier: Modifier = Modifier,
) {
    val dot = 6.dp
    val gap = 10.dp
    val count = pages.size
    Canvas(modifier.size(width = dot * count + gap * (count - 1), height = dot)) {
        val position = (pagerState.currentPage + pagerState.currentPageOffsetFraction)
            .coerceIn(0f, (count - 1).toFloat())
        val radius = dot.toPx() / 2f
        val shadowDy = 1.2.dp.toPx()
        val step = (dot + gap).toPx()
        for (i in 0 until count) {
            val center = Offset(radius + step * i, size.height / 2f)
            drawCircle(Color.Black.copy(alpha = 0.84f), radius, center + Offset(0f, shadowDy))
            val distance = abs(position - i).coerceIn(0f, 1f)
            val base = if (waiting && pages[i] == HomePage.Sessions) PassOrange else PrintInk
            drawCircle(base.copy(alpha = lerp(1f, 0.42f, distance)), radius, center)
        }
    }
}

/** A plain holder for the pass room's root origin; it slides with page 1 and must not recompose home. */
private class RootOffset {
    var value: Offset = Offset.Zero
}

private fun RingerVisual.nextRinger(): RingerVisual = when (this) {
    RingerVisual.Sound -> RingerVisual.Vibrate
    RingerVisual.Vibrate -> RingerVisual.Silent
    RingerVisual.Silent -> RingerVisual.Sound
}

/** What a home line's tap does, for TalkBack's click label; null when it has no action. */
private fun homeLineTapLabel(line: HomeLine, apps: List<LaunchableApp>, pages: List<HomePage>): String? {
    val action = line.action ?: return null
    return when {
        action.startsWith("open_app:") -> {
            val pkg = action.removePrefix("open_app:")
            apps.firstOrNull { it.packageName == pkg }?.label?.let { "Open $it" } ?: "Open app"
        }
        action.startsWith("open_session:") -> "Open the session"
        action.startsWith("open_url:") -> "Open the link"
        action.startsWith("open_page:") -> {
            val page = HomePage.fromWire(action.removePrefix("open_page:"))
                ?.takeIf { it in pages } ?: return null
            when (page) {
                HomePage.Notebook -> "Open Notebook"
                HomePage.Home -> "Open Home"
                HomePage.Sessions -> "Open Sessions"
                HomePage.Day -> "Open Day"
                HomePage.Gym -> "Open Gym"
            }
        }
        else -> null
    }
}

private fun RingerVisual.label(): String = when (this) {
    RingerVisual.Sound -> "Sound"
    RingerVisual.Vibrate -> "Vibrate"
    RingerVisual.Silent -> "Silent"
}
