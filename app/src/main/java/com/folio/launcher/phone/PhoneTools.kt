package com.folio.launcher.phone

import android.content.Context
import com.folio.launcher.FolioApp
import com.folio.launcher.data.AiApps
import com.folio.launcher.data.AiKind
import com.folio.launcher.data.HomeStyle
import com.folio.launcher.data.MotionSpeed
import com.folio.launcher.data.Prefs
import com.folio.launcher.data.Ranking
import com.folio.launcher.data.SlotPref
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Shared by Settings, phone tools and WorkManager (which may have no ViewModel).
 * Check the deadline inside the serial preference edit, after any wait for other writers.
 */
internal class AgentHands(
    private val app: FolioApp,
    val hubLive: (() -> Boolean)? = null,
    val passHeld: () -> Boolean = { false },
    private val hold: ((Boolean) -> Unit)? = null,
) {
    private fun checkLive() = check(hubLive?.invoke() != false)

    private suspend fun edit(change: (Prefs) -> Prefs) = withContext(Dispatchers.Main.immediate) {
        app.prefsStore.update {
            checkLive()
            change(it)
        }
    }

    suspend fun setHomeStyle(style: HomeStyle): Boolean {
        var allowed = false
        edit {
            allowed = it.openCodeUrl.isNotEmpty() && it.openCodePassword.isNotEmpty()
            if (allowed) it.copy(homeStyle = style) else it
        }
        return allowed
    }

    suspend fun setMotionSpeed(speed: MotionSpeed) = edit { it.copy(motionSpeed = speed) }
    suspend fun setShowClock(show: Boolean) = edit { it.copy(showClock = show) }
    suspend fun setAskProvider(kind: AiKind): Boolean {
        if (kind !in AiApps.installed(app.appRepository.apps.value)) return false
        edit { it.copy(aiPackage = kind.packages.first()) }
        return true
    }

    suspend fun setPassHeld(held: Boolean) = withContext(Dispatchers.Main.immediate) {
        val setter = checkNotNull(hold ?: PhoneTools.hands?.hold)
        checkLive()
        setter(held)
    }

    suspend fun restoreLayout(slots: List<SlotPref>, hidden: List<String>, expected: Prefs? = null) = edit {
        // A tool validates against a snapshot; don't overwrite a concurrent manual edit.
        check(expected == null || (it.slots == expected.slots && it.hiddenPackages == expected.hiddenPackages))
        it.copy(slots = Ranking.railSlots(slots), hiddenPackages = hidden.distinct())
    }
}

/** The one registry of phone tools: later slices add a line each. */
internal object PhoneTools {
    /** Bound once per HomeViewModel; tools read it at call time, after construction. */
    @Volatile
    var hands: AgentHands? = null
        private set

    fun bindHands(value: AgentHands) {
        hands = value
    }

    fun unbindHands(value: AgentHands) {
        if (hands === value) hands = null
    }

    fun all(app: Context, passHeld: () -> Boolean = { false }): List<PhoneTool> = listOf(
        StatusTool(app),
        LocationTool(app),
        CalendarTool(app),
        HealthTool(app),
        NotificationsTool(app),
        ClipboardTool(app),
        AppsTool(app),
        SettingsTool(app, passHeld),
        MediaTool(app),
        ScreenTool(app),
        HomeShowTool(app),
        HomeReadTool(app),
        SettingsSetTool(app, passHeld),
        LayoutSetTool(app),
    )
}
