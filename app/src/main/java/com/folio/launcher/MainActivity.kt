package com.folio.launcher

import android.Manifest
import android.content.Intent
import android.content.pm.ActivityInfo
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.os.Process
import android.os.SystemClock
import android.provider.Settings
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.BackHandler
import androidx.activity.addCallback
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.currentStateAsState
import androidx.core.view.WindowCompat
import androidx.core.net.toUri
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavController
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import androidx.compose.runtime.rememberCoroutineScope
import com.folio.launcher.telemetry.Telemetry
import com.folio.launcher.car.CallButton
import com.folio.launcher.car.CallPlan
import com.folio.launcher.car.CallStep
import com.folio.launcher.car.CarBoard
import com.folio.launcher.data.PrintController
import com.folio.launcher.data.RingerController
import com.folio.launcher.home.HomeScreen
import com.folio.launcher.onboarding.AccessScreen
import com.folio.launcher.safemode.SafeModeHome
import com.folio.launcher.settings.SettingsScreen
import com.folio.launcher.ui.FolioTheme
import com.folio.launcher.ui.VoidBlack
import com.folio.launcher.update.AfterUpdateReceiver
import com.folio.launcher.update.HomeInFront
import java.lang.ref.WeakReference
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.collectLatest

class MainActivity : ComponentActivity() {
    private val viewModel: HomeViewModel by viewModels()

    /** Bare mode: two starts in a row died before the home was up (read from FolioApp). */
    private var bare = false

    /** When the Home role was last asked for (elapsedRealtime). */
    private var roleAskedAt = 0L

    /** The car board's route is showing (brief cb-1): the one landscape screen. */
    private var carRoute = false

    /** Whether the activity is started: a stopped board never holds landscape or the screen on. */
    private var started = false

    /**
     * The car board's enter and leave, and every stop, pass through here (brief cb-1's screen rule):
     * the board is landscape and keeps the screen on only while it is showing *and* the activity is
     * started; every other combination is portrait with the screen-on flag cleared.
     */
    private fun setCarBoard(visible: Boolean) {
        carRoute = visible
        applyCarWindow()
    }

    /**
     * Close, Back and Home give the board back before the next route is shown (brief cb-1f note 1):
     * the peek it opened closes, portrait is asked for and the screen-on flag is cleared, and only
     * then does the caller pop. The board's own dispose repeats this as the safety net.
     */
    private fun releaseCarBoard() {
        viewModel.closePeek()
        setCarBoard(false)
    }

    private fun applyCarWindow() {
        if (isDestroyed) return
        val car = carRoute && started
        requestedOrientation = if (car) {
            ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        } else {
            ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
        }
        if (car) {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
        )
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowCompat.getInsetsController(window, window.decorView).apply {
            isAppearanceLightStatusBars = false
            isAppearanceLightNavigationBars = false
        }
        requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
        if (Build.VERSION.SDK_INT >= 31) {
            window.attributes = window.attributes.apply { preferredRefreshRate = 120f }
        }
        // Back on the idle print stays there, as on any home screen (unhandled, the system finishes
        // Opagent). Added before setContent, so the sheet, search, Ask and Settings handlers come first.
        onBackPressedDispatcher.addCallback {}

        // Rules B' and C': every activity create re-arms the crash window and restarts the one
        // healthy timer the process owns (FolioApp holds it, so it outlives and holds no activity,
        // and the countdown is not cancelled on stop: living on in the background is a healthy start).
        val app = application as FolioApp
        bare = app.safeMode
        app.armStart()

        // The after-update repair's instance is an ordinary task (an app can't make a Home one).
        // Decided once, at this create: the extra on the launching intent, the receiver's one-shot
        // flag (consumed here), and no saved state — a re-create from the recorded intent is an
        // ordinary instance. The repair instance then lives like any MainActivity until a proper
        // one is created, which retires it below.
        val repairPending = AfterUpdateReceiver.consumeRepairPending()
        val repair = intent?.getBooleanExtra(AfterUpdateReceiver.EXTRA_AFTER_UPDATE, false) == true &&
            savedInstanceState == null &&
            repairPending
        if (repair) {
            // Never two: a second repair start replaces the first.
            runCatching { repairInstance?.get()?.finishAndRemoveTask() }
            repairInstance = WeakReference(this)
        } else {
            // A proper home instance exists now: the repair one has done its job.
            runCatching { repairInstance?.get()?.finishAndRemoveTask() }
            repairInstance = null
        }

        // Rule E: in bare mode the normal tree is never composed and the ViewModel is never touched.
        if (bare) {
            setContent { FolioTheme { SafeModeHome() } }
            return
        }

        setContent {
            FolioTheme {
                val state by viewModel.state.collectAsStateWithLifecycle()
                val searchHint by viewModel.searchHint.collectAsStateWithLifecycle()
                val updatePanel by app.updates.panel.collectAsStateWithLifecycle()
                val nav = rememberNavController()
                var idleEpoch by remember { mutableIntStateOf(0) }

                // True while the peek in the state was opened by the car board (brief cb-1f note 1):
                // home never draws that card, even for the frame before the close lands.
                var carPeek by remember { mutableStateOf(false) }
                LaunchedEffect(state.peek?.openId) {
                    if (state.peek == null) carPeek = false
                }

                // The car board's window transition (brief cb-1g A). "Portrait" is read from the
                // window's own container size, which recomposes only when the window changes shape;
                // both effects clear the target before popping, so neither can run twice or loop.
                val windowSize = LocalWindowInfo.current.containerSize
                val portrait = windowSize.width <= windowSize.height
                var carLeave by remember { mutableStateOf<String?>(null) }
                fun beginCarLeave(target: String) {
                    if (carLeave != null) return
                    releaseCarBoard()
                    carLeave = target
                }
                fun finishCarLeave(target: String) {
                    if (target == "back") {
                        nav.popBackStack()
                    } else {
                        nav.popToHome()
                        if (target == "idle") idleEpoch++
                    }
                }
                // Step two: the next route composes only once the window is portrait again...
                LaunchedEffect(carLeave, portrait) {
                    val target = carLeave ?: return@LaunchedEffect
                    if (!portrait) return@LaunchedEffect
                    carLeave = null
                    finishCarLeave(target)
                }
                // ...or after 800 ms, so a phone that will not rotate is never stuck on black.
                LaunchedEffect(carLeave) {
                    val target = carLeave ?: return@LaunchedEffect
                    delay(800)
                    if (carLeave != target) return@LaunchedEffect
                    carLeave = null
                    finishCarLeave(target)
                }

                LaunchedEffect(Unit) {
                    // Home (the idle tick) releases the board into the same two-step leave; only when
                    // the board is not showing does it go home at once.
                    nav.followIdle(
                        idleTick = viewModel.idleTick,
                        release = {
                            if (carRoute) {
                                beginCarLeave("idle")
                                true
                            } else {
                                false
                            }
                        },
                    ) { idleEpoch++ }
                }

                val pickPhoto = rememberLauncherForActivityResult(
                    ActivityResultContracts.PickVisualMedia(),
                ) { uri -> uri?.let { viewModel.setWallpaper(it) } }

                // Your photos: copied in at once, so nothing waits on the picker's grant.
                val pickPhotos = rememberLauncherForActivityResult(
                    ActivityResultContracts.PickMultipleVisualMedia(PrintController.ROLL_MAX),
                ) { uris -> if (uris.isNotEmpty()) viewModel.setPhotos(uris) }

                val roleLauncher = rememberLauncherForActivityResult(
                    ActivityResultContracts.StartActivityForResult(),
                ) {
                    viewModel.refreshSystemState()
                    val elapsed = SystemClock.elapsedRealtime() - roleAskedAt
                    if (roleRefusedWithoutAsking(RingerController.isDefaultHome(this@MainActivity), elapsed)) {
                        openHomeSettings()
                    }
                }

                val accessLauncher = rememberLauncherForActivityResult(
                    ActivityResultContracts.StartActivityForResult(),
                ) { viewModel.onAccessReturned() }
                // Settings › Car (brief car-0): Android 13+ asks once, at the row's first tap. A
                // refusal leaves the row saying notifications are off, and nothing is scheduled.
                val notificationsLauncher = rememberLauncherForActivityResult(
                    ActivityResultContracts.RequestPermission(),
                ) { granted -> viewModel.onNotificationPermissionResult(granted) }

                // One "Hold" at a time (note 2): a second tap while one is in flight does nothing,
                // so two ids can never be allocated and only one of them be settled.
                var callSetupBusy by remember { mutableStateOf(false) }

                // The platform's own consent screen for holding a widget (brief aa-2f note 2): the
                // id was persisted (awaited) before this opened, and the result settles that same
                // id — kept when it is bound, deleted otherwise. Nothing here reads the row.
                val callBindLauncher = rememberLauncherForActivityResult(
                    ActivityResultContracts.StartActivityForResult(),
                ) { result ->
                    // The setup attempt ended with the consent screen (note 2).
                    callSetupBusy = false
                    viewModel.resolveCallConsent(result.resultCode == android.app.Activity.RESULT_OK)
                }
                val callScope = rememberCoroutineScope()

                LaunchedEffect(Unit) {
                    viewModel.accessRequests.collect { screen ->
                        accessLauncher.launch(Intent(screen.settingsAction()))
                    }
                }

                LaunchedEffect(state.needsDndAccess) {
                    if (state.needsDndAccess) viewModel.consumeDndRequest()
                }

                fun openPhotoPicker() {
                    pickPhoto.launch(
                        PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly),
                    )
                }

                // Numbered as they're picked, where the picker can: the roll goes round in that order.
                fun openPhotosPicker() {
                    pickPhotos.launch(
                        PickVisualMediaRequest(
                            ActivityResultContracts.PickVisualMedia.ImageOnly,
                            isOrderedSelection = true,
                        ),
                    )
                }

                /**
                 * Hold (brief aa-2f notes 1, 2, 8): one attempt at a time, every step wrapped, a
                 * stored id the widget service no longer knows is released before a fresh one is
                 * allocated, the pending id is written and awaited before the consent screen opens,
                 * and any id this attempt allocated is released when it fails.
                 */
                fun holdCallButton() {
                    if (callSetupBusy) return
                    callSetupBusy = true
                    callScope.launch {
                        var allocated = 0
                        // True once the consent screen has the attempt: its result clears the flag.
                        var consentOpen = false
                        try {
                            val info = withContext(Dispatchers.IO) {
                                CallButton.provider(this@MainActivity)
                            }
                            if (info == null) {
                                viewModel.setCallError("Couldn't find OpenCode's call widget.")
                                return@launch
                            }
                            val stored = state.carCallWidget
                            val known = stored > 0 && withContext(Dispatchers.IO) {
                                CallButton.info(this@MainActivity, stored) != null
                            }
                            if (stored > 0 && !known) {
                                // A dead id is not an unbound one: release it and start again (note 8).
                                CallButton.forget(this@MainActivity, stored)
                            }
                            // An id the service still knows and OpenCode hasn't bound is reused, so a
                            // refused consent can't leak ids.
                            val reusable = stored > 0 && known &&
                                !withContext(Dispatchers.IO) { CallButton.held(this@MainActivity, stored) }
                            val id = if (reusable) stored else CallButton.allocate(this@MainActivity)
                            if (!reusable) allocated = id
                            if (!viewModel.saveCallPending(id)) {
                                CallButton.forget(this@MainActivity, id)
                                viewModel.setCallError("Couldn't save that on the phone.")
                                return@launch
                            }
                            if (CallButton.bind(this@MainActivity, id, info)) {
                                viewModel.callBound(id)
                            } else {
                                callBindLauncher.launch(CallButton.bindIntent(id, info))
                                consentOpen = true
                            }
                        } catch (e: Exception) {
                            if (allocated > 0) CallButton.forget(this@MainActivity, allocated)
                            viewModel.setCallError(CallPlan.setupError(e.javaClass.simpleName))
                        } finally {
                            // The attempt ends here unless the consent screen is now holding it.
                            if (!consentOpen) callSetupBusy = false
                        }
                    }
                }

                /**
                 * Settings › Car › "OpenCode call" (brief aa-2): the one step left. Install opens
                 * OpenCode's store page, Appear on top opens that page for Opagent, Update and Ready
                 * have nothing to do, and Hold goes through [holdCallButton].
                 */
                fun setupOpenCodeCall() {
                    when (CallPlan.step(state.carCallSetup)) {
                        CallStep.Install -> openOpenCodeStore()
                        CallStep.Update -> Unit
                        CallStep.Overlay ->
                            runCatching { startActivity(CallButton.overlayIntent(this@MainActivity)) }
                        CallStep.Ready -> Unit
                        CallStep.Hold -> holdCallButton()
                    }
                }

                fun openHomeRole() {
                    roleAskedAt = SystemClock.elapsedRealtime()
                    roleLauncher.launch(RingerController.roleIntent(this@MainActivity))
                }

                NavHost(
                    navController = nav,
                    startDestination = "home",
                    modifier = Modifier.fillMaxSize(),
                    enterTransition = { fadeIn(tween(220)) },
                    exitTransition = { fadeOut(tween(180)) },
                ) {
                    composable("home") {
                        HomeScreen(
                            // While the board's peek is the one open, home never draws it (cb-1f note 1).
                            state = if (carPeek) state.copy(peek = null) else state,
                            idleEpoch = idleEpoch,
                            launches = state.launches,
                            onLaunch = { viewModel.launch(it) },
                            onAppInfo = { viewModel.openAppInfo(it) },
                            onPin = { slot, app -> viewModel.pin(slot, app) },
                            onReorder = { from, to -> viewModel.reorderRail(from, to) },
                            onSetRinger = { viewModel.setRinger(it) },
                            onOpenSettings = { nav.navigate("settings") },
                            onPickPhoto = { openPhotoPicker() },
                            onSetDefault = { openHomeRole() },
                            onSkipRole = { viewModel.skipRole() },
                            onSkipWallpaper = { viewModel.skipWallpaper() },
                            onUseSystemWallpaper = { viewModel.useSystemWallpaper() },
                            onOpenDnd = { viewModel.startAccessWalk() },
                            onSkipAccess = { viewModel.skipAccess() },
                            onSilentHint = {
                                viewModel.dismissSilentHint()
                                viewModel.openAccess(AccessScreen.Dnd)
                            },
                            onMediaHint = {
                                viewModel.dismissMediaHint()
                                viewModel.openAccess(AccessScreen.Media)
                            },
                            onNextBing = { viewModel.nextPrint() },
                            onPreviousTrack = { viewModel.previousTrack() },
                            onPlayPause = { viewModel.playPause(this@MainActivity) },
                            onSkipTrack = { viewModel.skipTrack() },
                            onOpenPlayer = { viewModel.openPlayer(this@MainActivity) },
                            onHideApp = { viewModel.hideApp(it) },
                            onAskAi = { viewModel.openAi(this@MainActivity, it) },
                            onAskOpenCode = { text, project, ticket, token ->
                                viewModel.askOpenCode(text, project, ticket, token)
                            },
                            onAskResultShown = { viewModel.clearAskResult() },
                            onNewAskToken = { viewModel.mintAskToken() },
                            onOpenGoogleSearch = { viewModel.openGoogleSearch(this@MainActivity) },
                            searchHint = searchHint,
                            onSearchQuery = viewModel::onSearchQuery,
                            onSearchOpen = viewModel::onSearchOpened,
                            onSearchRoute = { route, query -> viewModel.follow(this@MainActivity, route, query) },
                            shortcuts = { viewModel.shortcuts(it) },
                            onShortcut = { viewModel.startShortcut(it) },
                            // A card opened here is home's, so home draws it whatever the board left.
                            onOpenPeek = { session ->
                                carPeek = false
                                viewModel.openPeek(session)
                            },
                            onOpenInOpenCode = { viewModel.openSession(this@MainActivity, it) },
                            onHoldSession = { viewModel.openInOpenCode(this@MainActivity, it) },
                            onSendPeekAnswer = viewModel::sendFormAnswer,
                            onDenyPeekPermission = { id, fingerprint -> viewModel.answerPermission(id, fingerprint, approve = false) },
                            onApprovePeekPermission = { id, fingerprint -> viewModel.answerPermission(id, fingerprint, approve = true) },
                            onInterruptSession = viewModel::interruptSession,
                            onSendFollowUp = viewModel::sendFollowUp,
                            onTogglePassHeld = viewModel::togglePassHeld,
                            onServicePlayed = viewModel::markServicePlayed,
                            onQuickAnswer = viewModel::sendQuickAnswer,
                            onClosePeek = { viewModel.closePeek() },
                        )
                    }
                    composable("settings") {
                        val settingsLifecycle = LocalLifecycleOwner.current.lifecycle
                        SettingsScreen(
                            state = state,
                            onBack = { nav.popToHome() },
                            onPickPhoto = { openPhotoPicker() },
                            onPickPhotos = { openPhotosPicker() },
                            onNextBing = { viewModel.nextBingPrint() },
                            onPreviousPrint = { viewModel.previousPrint() },
                            onShowClock = { viewModel.setShowClock(it) },
                            onDiagnostics = { viewModel.setDiagnostics(it) },
                            onResetPins = { viewModel.resetPins() },
                            onSetDefault = { openHomeRole() },
                            onUnhideApp = { viewModel.unhideApp(it) },
                            onCycleAi = { viewModel.cycleAi() },
                            onHomeStyle = { viewModel.setHomeStyle(it) },
                            onCycleMotionSpeed = { viewModel.cycleMotionSpeed() },
                            onSetOpenRouterKey = viewModel::setOpenRouterKey,
                            onClearOpenRouterKey = { viewModel.clearOpenRouterKey() },
                            onRetryOpenRouterKey = { viewModel.retryOpenRouterKey() },
                            onConnectOpenCode = viewModel::connectOpenCode,
                            onOpenCodeSaved = viewModel::savedOpenCode,
                            onClearOpenCode = { viewModel.clearOpenCode() },
                            onCarTest = {
                                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                                    !viewModel.canPostNotifications()
                                ) {
                                    notificationsLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                                } else {
                                    viewModel.startCarTest()
                                }
                            },
                            onCarBoard = { nav.navigate("car") },
                            onAndroidAutoApp = viewModel::setAndroidAutoApp,
                            onCallAction = { setupOpenCodeCall() },
                            onCallPress = { viewModel.pressCall() },
                            onCallForget = { viewModel.forgetCallWidget() },
                            updatePanel = updatePanel,
                            onUpdateAutomatic = { app.updates.setAutomatic(it) },
                            onUpdateCheck = { app.updates.checkNow() },
                            onUpdateDownload = { app.updates.download() },
                            // Rule 8: only a finger here ever opens the system's sheet, and only once
                            // the controller has rechecked the session's release is still newest; a
                            // dead activity keeps the tap for later.
                            onUpdateInstall = {
                                if (updatePanel.needsConfirm) {
                                    app.updates.confirm(
                                        canLaunch = {
                                            settingsLifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)
                                        },
                                    ) { confirm ->
                                        runCatching { startActivity(confirm) }.isSuccess
                                    }
                                } else {
                                    app.updates.install()
                                }
                            },
                            onUpdatePermission = { openUnknownSources() },
                        )
                    }
                    // The car board (brief cb-1): the settings row's landscape, large-type board of the
                    // sessions, for the phone's picture mirrored onto the car screen. The route owns
                    // the window (cb-1g A): it asks for landscape as it composes, gives it back
                    // whenever it goes, and holds a plain black frame — never the board's layout at
                    // portrait bounds, never the next route at landscape bounds — until the window is
                    // the right shape (800 ms at most).
                    composable("car") {
                        DisposableEffect(Unit) {
                            setCarBoard(true)
                            onDispose {
                                setCarBoard(false)
                                viewModel.closePeek()
                            }
                        }
                        // Back can arrive while the first black frame is still up.
                        BackHandler { beginCarLeave("back") }

                        // The board's layout is never drawn at portrait bounds: nor on the first
                        // entry, nor when a stop gave the window back to portrait (cb-1g A).
                        var entered by remember { mutableStateOf(!portrait) }
                        LaunchedEffect(portrait) { if (!portrait) entered = true }
                        val started = LocalLifecycleOwner.current.lifecycle.currentStateAsState().value
                            .isAtLeast(Lifecycle.State.STARTED)
                        LaunchedEffect(started) {
                            if (!started) {
                                entered = false
                            } else {
                                delay(800)
                                entered = true
                            }
                        }

                        if (carLeave != null || (!entered && portrait)) {
                            Box(Modifier.fillMaxSize().background(VoidBlack))
                        } else {
                            CarBoard(
                                state = state,
                                onClose = { beginCarLeave("home") },
                                onBack = { beginCarLeave("back") },
                                onOpenPeek = { session ->
                                    carPeek = true
                                    viewModel.openPeek(session, forCarBoard = true)
                                },
                                onClosePeek = { viewModel.closePeek() },
                                onOpenSession = { viewModel.openSession(this@MainActivity, it) },
                            )
                        }
                    }
                }
            }
        }
    }

    private fun AccessScreen.settingsAction(): String = when (this) {
        AccessScreen.Dnd -> Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS
        AccessScreen.Usage -> Settings.ACTION_USAGE_ACCESS_SETTINGS
        AccessScreen.Media -> Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS
    }

    /** The system's Home app page, which can't refuse; its default apps list where there is none. */
    private fun openHomeSettings() {
        runCatching { startActivity(Intent(Settings.ACTION_HOME_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
            .recoverCatching {
                startActivity(Intent(Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            }
    }

    /**
     * OpenCode's own page in the store (brief aa-2's "Install or update" step): the release build's
     * id, then the play.google.com page when no store app answers. Never the GitHub dev build: that
     * one is for emulators, not the owner's phone.
     */
    private fun openOpenCodeStore() {
        val id = "ai.opencode.mobilecode"
        val market = Intent(Intent.ACTION_VIEW, "market://details?id=$id".toUri())
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val web = Intent(Intent.ACTION_VIEW, "https://play.google.com/store/apps/details?id=$id".toUri())
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        runCatching { startActivity(market) }.recoverCatching { startActivity(web) }
    }

    /** The one-time "install unknown apps" allow for Opagent (contract 12), on the system's page. */
    private fun openUnknownSources() {
        runCatching {
            startActivity(
                Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, "package:$packageName".toUri())
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            )
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        // The system's own Home start routed to this instance (singleTask): it is home now, so it
        // must never be retired as the repair one. A repair broadcast that reaches it again carries
        // the extra and changes nothing.
        if (repairInstance?.get() === this &&
            !intent.getBooleanExtra(AfterUpdateReceiver.EXTRA_AFTER_UPDATE, false) &&
            intent.action == Intent.ACTION_MAIN && intent.hasCategory(Intent.CATEGORY_HOME)
        ) {
            repairInstance = null
        }
        if (!bare) viewModel.requestIdle()
    }

    override fun onStart() {
        super.onStart()
        started = true
        // A return to a board that is still the route takes landscape again (onStop gave it up).
        applyCarWindow()
        // Visible again, in normal and bare mode alike: an update installed from here must never
        // pull Opagent over the app in front (see AfterUpdateReceiver).
        HomeInFront.homeStarted = true
        HomeInFront.set(this, false)
        if (bare) return
        viewModel.onStarted(true)
    }

    override fun onStop() {
        // Leaving the board by Home, another app or a call: portrait and no screen-on, whatever the
        // route still says (brief cb-1's screen rule).
        started = false
        applyCarWindow()
        // The display is sleeping on Opagent's own home: only then may an update installed asleep
        // bring it back. Both modes, before any bare-mode return. A stop while the phone is in use
        // means the user left for another app, so the in-memory half goes false too.
        if (isInteractive()) {
            HomeInFront.homeStarted = false
        } else {
            HomeInFront.set(this, true)
        }
        if (!bare) viewModel.onStarted(false)
        super.onStop()
    }

    /** True while the display is on; unreadable counts as on, so doubt never arms the repair. */
    private fun isInteractive(): Boolean = try {
        getSystemService(PowerManager::class.java)?.isInteractive ?: true
    } catch (e: Exception) {
        true
    }

    override fun onDestroy() {
        // This instance is gone: never point a later create at a dead one.
        if (repairInstance?.get() === this) repairInstance = null
        super.onDestroy()
    }

    override fun onResume() {
        super.onResume()
        // Both modes: today's check happens on the normal home, in Settings and in the bare home
        // (contract 3, 10). The controller is safe when the process was just rebuilt for a result.
        runCatching { (application as FolioApp).updates.onResume() }
        if (bare) return
        if (!startReported) {
            startReported = true
            // Process start to the first resumed home screen (cold start when the process is new).
            Telemetry.event("home.start", mapOf("start_ms" to SystemClock.uptimeMillis() - Process.getStartUptimeMillis()))
        }
        viewModel.refreshSystemState()
        viewModel.ensureTodaysPrint()
    }

    private companion object {
        /** Once per process. */
        var startReported = false

        /**
         * The one repair instance of this process (main thread only): a later ordinary create
         * finishes it, so the phone never keeps a non-home Opagent task beside the real home one.
         */
        var repairInstance: WeakReference<MainActivity>? = null
    }
}

/** Back to the idle print. Does nothing once home is on top, so a second tap can't pop home itself. */
internal fun NavController.popToHome(): Boolean = popBackStack("home", inclusive = false)

/** Home ([idleTick], from onNewIntent): back to the idle print, Settings included, then [toIdle] resets home's own state. */
internal suspend fun NavController.followIdle(
    idleTick: Flow<Unit>,
    release: () -> Boolean = { false },
    toIdle: () -> Unit,
) {
    idleTick.collectLatest {
        // True = the car board took the press and will pop itself once the window is portrait
        // (brief cb-1g A); nothing is popped here.
        if (release()) return@collectLatest
        popToHome()
        toIdle()
    }
}

/**
 * The Home role request came back with Opagent still not Home, sooner than anyone could read the
 * dialog: the system refused without asking ("Don't ask again").
 */
internal fun roleRefusedWithoutAsking(isDefaultHome: Boolean, elapsedMs: Long): Boolean =
    !isDefaultHome && elapsedMs < ROLE_UNASKED_MS

/** A refusal with no dialog is back within a few hundred ms; the dialog alone takes longer to read. */
private const val ROLE_UNASKED_MS = 500L
