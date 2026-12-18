package com.folio.launcher

import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.os.Process
import android.os.SystemClock
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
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
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.core.view.WindowCompat
import androidx.core.net.toUri
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavController
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import com.folio.launcher.telemetry.Telemetry
import com.folio.launcher.data.HomeLine
import com.folio.launcher.data.PrintController
import com.folio.launcher.data.RingerController
import com.folio.launcher.home.HomeScreen
import com.folio.launcher.onboarding.AccessScreen
import com.folio.launcher.phone.ScreenSource
import com.folio.launcher.safemode.SafeModeHome
import com.folio.launcher.settings.SettingsScreen
import com.folio.launcher.ui.FolioTheme
import com.folio.launcher.update.AfterUpdateReceiver
import com.folio.launcher.update.HomeInFront
import java.lang.ref.WeakReference
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collectLatest

class MainActivity : ComponentActivity() {
    private val viewModel: HomeViewModel by viewModels()

    /** Bare mode: two starts in a row died before the home was up (read from FolioApp). */
    private var bare = false

    /** When the Home role was last asked for (elapsedRealtime). */
    private var roleAskedAt = 0L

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
                val hubStatus by app.hub.status.collectAsStateWithLifecycle()
                val nav = rememberNavController()
                var requestedPage by remember { mutableStateOf<String?>(null) }
                var idleEpoch by remember { mutableIntStateOf(0) }
                var passPage by remember { mutableStateOf(false) }
                val backStack by nav.currentBackStackEntryAsState()
                val screenLabel = when {
                    backStack?.destination?.route == "settings?start={start}" -> "settings"
                    state.onboarding != null -> "onboarding"
                    state.peek != null -> "docket"
                    passPage -> "home_pass"
                    else -> "home_print"
                }
                LaunchedEffect(screenLabel) {
                    ScreenSource.setLabel(this@MainActivity, screenLabel)
                }


                LaunchedEffect(Unit) {
                    fun routeHome() {
                        requestedPage = intent.getStringExtra("open_page") ?: intent.action
                            ?.takeIf { it.startsWith("open_page:") }?.removePrefix("open_page:")
                        intent.removeExtra("open_page")
                        if (intent.action?.startsWith("open_page:") == true) intent.action = null
                        idleEpoch++
                    }
                    if (intent.hasExtra("open_page") || intent.action?.startsWith("open_page:") == true) {
                        nav.popToHome()
                        routeHome()
                    }
                    nav.followIdle(idleTick = viewModel.idleTick) { routeHome() }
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

                // Phone tools: Android permissions a tool's switch needs. A denial Android will no
                // longer ask about is remembered so the row opens App info instead of re-asking.
                var phonePermissionsDeniedForGood by remember { mutableStateOf(emptySet<String>()) }
                val phonePermissionLauncher = rememberLauncherForActivityResult(
                    ActivityResultContracts.RequestMultiplePermissions(),
                ) { result ->
                    viewModel.refreshPhonePermissions()
                    val next = phonePermissionsDeniedForGood.toMutableSet()
                    val denied = HashSet<String>()
                    for ((permission, granted) in result) {
                        if (granted) {
                            next.remove(permission)
                        } else {
                            denied.add(permission)
                            if (!shouldShowRequestPermissionRationale(permission)) next.add(permission)
                        }
                    }
                    phonePermissionsDeniedForGood = next
                    // A tool whose permission was refused goes back off: it is staged on only while
                    // its permissions are granted (a system revocation still leaves it off in state
                    // until the coordinator sees the grants again).
                    if (denied.isNotEmpty()) {
                        for (tool in state.phoneTools.tools) {
                            if (tool.on && tool.needs.any { it in denied }) {
                                viewModel.setPhoneTool(tool.name, false)
                            }
                        }
                    }
                }
                // A permission granted on the App info page: forget any old "denied for good".
                LaunchedEffect(state.phoneTools) {
                    if (phonePermissionsDeniedForGood.any { checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }) {
                        phonePermissionsDeniedForGood = phonePermissionsDeniedForGood
                            .filterTo(HashSet()) { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
                    }
                }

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

                fun openHomeRole() {
                    roleAskedAt = SystemClock.elapsedRealtime()
                    roleLauncher.launch(RingerController.roleIntent(this@MainActivity))
                }

                // One home line's tap: record it, then carry out its action. Line text and action
                // are content and never logged; a missing app or docket simply does nothing.
                fun tapHomeLine(line: HomeLine) {
                    viewModel.tapHomeLine(line.id)
                    val action = line.action ?: return
                    when {
                        action.startsWith("open_app:") -> {
                            val pkg = action.removePrefix("open_app:")
                            state.apps.firstOrNull { it.packageName == pkg }?.let { viewModel.launch(it) }
                        }
                        action.startsWith("open_session:") -> {
                            val id = action.removePrefix("open_session:")
                            val sessions = state.openCodeSessions +
                                state.sessionGroups.waiting +
                                state.sessionGroups.running +
                                state.sessionGroups.finished
                            sessions.firstOrNull { it.openId == id || it.rootId == id }
                                ?.let { viewModel.openPeek(it) }
                        }
                        action.startsWith("open_url:") -> {
                            val url = action.removePrefix("open_url:")
                            val uri = url.toUri()
                            if (uri.scheme.equals("https", ignoreCase = true)) {
                                val intent = Intent(Intent.ACTION_VIEW, uri)
                                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                try {
                                    startActivity(intent)
                                } catch (_: ActivityNotFoundException) {
                                }
                            }
                        }
                    }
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
                            state = state,
                            idleEpoch = idleEpoch,
                            requestedPage = requestedPage,
                            onPageHandled = { requestedPage = null },
                            launches = state.launches,
                            onLaunch = { viewModel.launch(it) },
                            onAppInfo = { viewModel.openAppInfo(it) },
                            onPin = { slot, app -> viewModel.pin(slot, app) },
                            onReorder = { from, to -> viewModel.reorderRail(from, to) },
                            onSetRinger = { viewModel.setRinger(it) },
                            onOpenSettings = { nav.navigate("settings") },
                            onOpenHealth = { nav.navigate("settings?start=health") },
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
                            onOpenPeek = { session ->
                                viewModel.openPeek(session)
                            },
                            onOpenInOpenCode = { viewModel.openSession(this@MainActivity, it) },
                            onHoldSession = { viewModel.openInOpenCode(this@MainActivity, it) },
                            onHomeLineTap = { line -> tapHomeLine(line) },
                            onHomeLineDismiss = viewModel::dismissHomeLine,
                            onSendPeekAnswer = viewModel::sendFormAnswer,
                            onDenyPeekPermission = { id, fingerprint -> viewModel.answerPermission(id, fingerprint, approve = false) },
                            onApprovePeekPermission = { id, fingerprint -> viewModel.answerPermission(id, fingerprint, approve = true) },
                            onInterruptSession = viewModel::interruptSession,
                            onSendFollowUp = viewModel::sendFollowUp,
                            onTogglePassHeld = viewModel::togglePassHeld,
                            onServicePlayed = viewModel::markServicePlayed,
                            onQuickAnswer = viewModel::sendQuickAnswer,
                            onClosePeek = { viewModel.closePeek() },
                            onPassPageShown = { passPage = it },
                        )
                    }
                    composable(
                        "settings?start={start}",
                        arguments = listOf(androidx.navigation.navArgument("start") { defaultValue = "main" }),
                    ) { entry ->
                        val settingsLifecycle = LocalLifecycleOwner.current.lifecycle
                        SettingsScreen(
                            startHealth = entry.arguments?.getString("start") == "health",
                            state = state,
                            onBack = { nav.popToHome() },
                            onPickPhoto = { openPhotoPicker() },
                            onPickPhotos = { openPhotosPicker() },
                            onNextBing = { viewModel.nextBingPrint() },
                            onPreviousPrint = { viewModel.previousPrint() },
                            onShowClock = { viewModel.setShowClock(it) },
                            onDiagnostics = { viewModel.setDiagnostics(it) },
                            onResetPins = { viewModel.resetPins() },
                            onClearReplyChips = { viewModel.clearReplyChips() },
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
                            onSetPhoneTools = viewModel::setPhoneTools,
                            onSetPhoneTool = viewModel::setPhoneTool,
                            onSetHomeRefresh = viewModel::setHomeRefresh,
                            onRequestPhonePermissions = { permissions ->
                                phonePermissionLauncher.launch(permissions.toTypedArray())
                            },
                            phonePermissionsDeniedForGood = phonePermissionsDeniedForGood,
                            onOpenUsageAccess = { viewModel.openAccess(AccessScreen.Usage) },
                            onOpenNotificationAccess = { viewModel.openAccess(AccessScreen.Media) },
                            onUndoAgentChange = viewModel::undoAgentChange,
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
                            hubStatus = hubStatus,
                            onHubLoad = { app.hub.saved() },
                            onHubConnect = { address, token -> app.hub.connect(address, token) },
                            onHubSyncNow = { app.hub.syncNow() },
                            onHubDisconnect = { app.hub.disconnect() },
                        )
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
        // Visible again, in normal and bare mode alike: an update installed from here must never
        // pull Opagent over the app in front (see AfterUpdateReceiver).
        HomeInFront.homeStarted = true
        HomeInFront.set(this, false)
        ScreenSource.attach(this, if (bare) "safe_mode" else null)
        if (bare) return
        viewModel.onStarted(true)
    }

    override fun onStop() {
        ScreenSource.detach(this)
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
    toIdle: () -> Unit,
) {
    idleTick.collectLatest {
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
