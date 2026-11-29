package com.folio.launcher

import android.app.Application
import com.folio.hermes.telemetry.DiagnosticsEndpoint
import com.folio.hermes.telemetry.Telemetry
import com.folio.launcher.data.AppRepository
import com.folio.launcher.data.PrefsStore
import com.folio.launcher.data.RingerController
import com.folio.launcher.data.UsageStore
import com.folio.launcher.data.DeviceSignals
import com.folio.launcher.data.WallpaperRepository
import com.folio.launcher.safemode.StartDecision
import com.folio.launcher.safemode.StartLedger
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking

class FolioApp : Application() {
    /** The endpoint in force (telemetry thread only: it may read DataStore). */
    private fun diagnosticsEndpoint(): String? =
        if (::prefsStore.isInitialized) {
            diagnosticsEndpoint(BuildConfig.DIAGNOSTICS_URL) { runBlocking { prefsStore.data.first().diagnostics } }
        } else {
            // Bare mode never reads DataStore (rule E), so the setting can't be read there: the
            // build default stands (the setting is on by default). That is what lets the one
            // "safe_mode.enter" event out while a crash loop is what's being reported.
            diagnosticsEndpoint(BuildConfig.DIAGNOSTICS_URL) { true }
        }

    private var ledger: StartLedger? = null

    /** True when this process shows the bare home: two starts in a row died before the home was up. */
    var safeMode: Boolean = false
        private set

    lateinit var prefsStore: PrefsStore
        private set
    lateinit var usageStore: UsageStore
        private set
    lateinit var appRepository: AppRepository
        private set
    lateinit var ringer: RingerController
        private set
    lateinit var wallpaper: WallpaperRepository
        private set
    lateinit var signals: DeviceSignals
        private set

    override fun onCreate() {
        super.onCreate()
        // First, before Telemetry and before anything else is constructed: the start ledger decides
        // normal or bare (rules A, D). It never throws; any failure is normal mode.
        val start = runCatching { StartLedger(this).also { ledger = it }.begin(BuildConfig.VERSION_CODE) }
            .getOrNull() ?: StartDecision.NORMAL
        safeMode = start.bare
        // Still first, so a crash anywhere below is caught. The endpoint is asked on the telemetry
        // thread: none in debug/local builds; in release, off when Settings › Diagnostics is off.
        runCatching { Telemetry.install(this, "folio", BuildConfig.VERSION_NAME) { diagnosticsEndpoint() } }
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
        usageStore = UsageStore(this)
        appRepository = AppRepository(this)
        ringer = RingerController(this)
        wallpaper = WallpaperRepository(this)
        signals = DeviceSignals(this)
        // Once per process, never stopped: a MainActivity going away (Back, or one opened from a
        // drawer or the installer) must not take the app list or ringer away from the home one.
        appRepository.start()
        ringer.start()
        signals.start()
    }

    /** MainActivity has been started and showing for the settle time, in normal mode (rule C). */
    fun declareHealthy() {
        runCatching { ledger?.markHealthy() }
    }

    companion object {
        /**
         * Folio's diagnostics endpoint: the build's default ([builtIn], from release CI; "" in
         * local and debug builds, so off) unless Settings › Diagnostics is off. No override in
         * Folio; [enabled] is read only when there is a URL.
         */
        fun diagnosticsEndpoint(builtIn: String, enabled: () -> Boolean): String? {
            if (builtIn.isBlank()) return null
            return DiagnosticsEndpoint.effective(enabled = enabled(), override = null, buildDefault = builtIn)
        }
    }
}
