package com.folio.launcher

import android.app.Application
import android.os.Handler
import android.os.Looper
import com.folio.launcher.telemetry.DiagnosticsEndpoint
import com.folio.launcher.telemetry.Telemetry
import com.folio.launcher.data.AppRepository
import com.folio.launcher.data.Connectivity
import com.folio.launcher.data.PrefsStore
import com.folio.launcher.data.ReplyChipsStore
import com.folio.launcher.data.RingerController
import com.folio.launcher.places.PlaceTracker
import com.folio.launcher.data.UsageStore
import com.folio.launcher.data.DeviceSignals
import com.folio.launcher.data.WallpaperRepository
import com.folio.launcher.health.HealthReader
import com.folio.launcher.hub.HubSync
import com.folio.launcher.hub.ConfigPart
import com.folio.launcher.hub.GymPart
import com.folio.launcher.hub.HubEventsStore
import com.folio.launcher.gym.GymStore
import com.folio.launcher.hub.HubConfigStore
import com.folio.launcher.hub.OutboxPart
import com.folio.launcher.hub.snapshot
import com.folio.launcher.phone.AgentChangesStore
import com.folio.launcher.phone.TidbitsStore
import com.folio.launcher.safemode.START_WINDOW_MS
import com.folio.launcher.safemode.StartDecision
import com.folio.launcher.safemode.StartLedger
import com.folio.launcher.update.UpdateController
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

class FolioApp : Application() {
    /** Cached in memory from [StartLedger] + [prefsStore] so telemetry never blocks on DataStore. */
    @Volatile
    private var diagnosticsEnabled: Boolean = true

    /** The endpoint in force (lock-free, never blocks on DataStore). */
    private fun diagnosticsEndpoint(): String? =
        diagnosticsEndpoint(BuildConfig.DIAGNOSTICS_URL) { diagnosticsEnabled }

    private var ledger: StartLedger? = null

    /** For the diagnostics copy a healthy start makes, off the main thread. */
    private val healthyScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /**
     * The one healthy timer this process has (rule C'): main looper, owned here so it holds no
     * activity. Every MainActivity.onCreate cancels the pending tick and posts a new one, so
     * "healthy" always means the window after the *latest* arm passed with the process alive.
     */
    private val healthyHandler = Handler(Looper.getMainLooper())
    private val markHealthy = Runnable { declareHealthy() }

    /** True when this process shows the bare home: two starts in a row died before the home was up. */
    var safeMode: Boolean = false
        private set

    lateinit var prefsStore: PrefsStore
        private set
    lateinit var usageStore: UsageStore
        private set
    internal lateinit var replyChipsStore: ReplyChipsStore
        private set
    internal lateinit var tidbitsStore: TidbitsStore
        private set
    internal lateinit var agentChangesStore: AgentChangesStore
        private set
    /** Health Connect reader for Settings › Health, the `health` tool and the hub snapshot. */
    internal lateinit var healthReader: HealthReader
        private set
    lateinit var appRepository: AppRepository
        private set
    lateinit var ringer: RingerController
        private set
    lateinit var wallpaper: WallpaperRepository
        private set
    lateinit var signals: DeviceSignals
        private set
    /** The one app-wide view of the default network (brief folio-off-1); the OpenCode poll runs on it. */
    lateinit var connectivity: Connectivity
        private set
    lateinit var updates: UpdateController
        private set
    /** The hub link (Settings › Hub): background sync, connect/disconnect and the Home lines it brings. */
    internal lateinit var hub: HubSync
        private set
    internal lateinit var places: PlaceTracker
        private set
    internal lateinit var hubConfig: HubConfigStore
        private set
    internal lateinit var gym: GymStore
        private set
    internal lateinit var routine: com.folio.launcher.routine.RoutineAlarms
        private set

    internal val hubOrNull: HubSync?
        get() = if (::hub.isInitialized) hub else null

    override fun onCreate() {
        super.onCreate()
        // First, before Telemetry and before anything else is constructed: the start ledger decides
        // normal or bare (rules A, D). It never throws; any failure is normal mode.
        val start = runCatching { StartLedger(this).also { ledger = it }.begin(BuildConfig.VERSION_CODE) }
            .getOrNull() ?: StartDecision.NORMAL
        diagnosticsEnabled = runCatching { ledger?.diagnostics() }.getOrNull() ?: true
        safeMode = start.bare
        // Still first, so a crash anywhere below is caught. The endpoint is asked on the telemetry
        // thread: none in debug/local builds; in release, off when Settings › Diagnostics is off.
        runCatching { Telemetry.install(this, "folio", BuildConfig.VERSION_NAME) { diagnosticsEndpoint() } }
        // The updater runs in both modes (contract 10), so a crashing build can still check and
        // download its fixed release. Installing it from the bare home is the next brief; rules 9
        // and 11 run here, before anything can draw the row.
        updates = UpdateController(this)
        updates.start()
        if (start.bare) {
            // Rule E: bare mode shares nothing with the code that may be crashing. Only telemetry
            // (one event, counts only) and the ringer's restore of the user's own DND policy start,
            // so a crash loop can never leave the phone silenced.
            if (start.enteredBare) {
                runCatching { Telemetry.event("safe_mode.enter", mapOf("failures" to start.count)) }
            }
            runCatching { RingerController(this).start() }
            return
        }
        prefsStore = PrefsStore(this)
        healthyScope.launch {
            runCatching {
                prefsStore.data.collect { prefs ->
                    diagnosticsEnabled = prefs.diagnostics
                }
            }
        }
        usageStore = UsageStore(this)
        replyChipsStore = ReplyChipsStore(this)
        tidbitsStore = TidbitsStore(this)
        agentChangesStore = AgentChangesStore(this)
        healthReader = HealthReader(this)
        appRepository = AppRepository(this)
        ringer = RingerController(this)
        wallpaper = WallpaperRepository(this)
        signals = DeviceSignals(this)
        connectivity = Connectivity(this)
        hubConfig = HubConfigStore(this)
        places = PlaceTracker(this)
        val events = HubEventsStore(this)
        gym = GymStore(this, events)
        routine = com.folio.launcher.routine.RoutineAlarms(this, healthyScope)
        hub = HubSync(
            this, prefsStore, tidbitsStore, connectivity,
            eventsStore = events,
            parts = listOf(ConfigPart(hubConfig), OutboxPart(this), GymPart(gym)),
            clearConfig = { hubConfig.clear(); gym.clear() },
            placeSource = { places.current.value },
            healthSource = healthReader::snapshot,
            tick = { id, at -> routine.tick(id, atMs = at) },
        )
        hub.start()
        routine.start()
        // Once per process, never stopped: a MainActivity going away (Back, or one opened from a
        // drawer or the installer) must not take the app list or ringer away from the home one.
        appRepository.start()
        ringer.start()
        places.start()
        signals.start()
    }

    /** The healthy tick: an activity create has been alive for the start window, in normal mode (rule C'). */
    private fun declareHealthy() {
        runCatching { ledger?.markHealthy() }
        if (safeMode || !::prefsStore.isInitialized) return
        // Settings › Diagnostics, copied into the ledger so bare mode can honour it without reading
        // DataStore (rule E); off the main thread, as the store may have to be opened.
        healthyScope.launch {
            runCatching { ledger?.copyDiagnostics(prefsStore.data.first().diagnostics) }
        }
    }

    /** Keeps the lock-free telemetry flag in step immediately when toggled in Settings. */
    fun setDiagnosticsFlag(enabled: Boolean) {
        diagnosticsEnabled = enabled
    }

    /** Every MainActivity.onCreate re-arms the crash window and restarts the healthy timer (rules B', C'). */
    fun armStart() {
        runCatching { ledger?.arm() }
        healthyHandler.removeCallbacks(markHealthy)
        healthyHandler.postDelayed(markHealthy, START_WINDOW_MS)
    }

    companion object {
        /**
         * Opagent's diagnostics endpoint: the build's default ([builtIn], from release CI; "" in
         * local and debug builds, so off) unless Settings › Diagnostics is off. No override in
         * Opagent; [enabled] is read only when there is a URL.
         */
        fun diagnosticsEndpoint(builtIn: String, enabled: () -> Boolean): String? {
            if (builtIn.isBlank()) return null
            return DiagnosticsEndpoint.effective(enabled = enabled(), override = null, buildDefault = builtIn)
        }
    }
}
