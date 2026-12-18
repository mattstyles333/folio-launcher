package com.folio.launcher.phone

import android.content.Context
import com.folio.launcher.data.AiKind
import com.folio.launcher.data.HomeStyle
import com.folio.launcher.data.LaunchableApp
import com.folio.launcher.data.MotionSpeed
import com.folio.launcher.data.SlotPref

/**
 * The ViewModel's setters the two changing tools call: the same code paths Settings and the home
 * use, on the main thread, never a write to `Prefs` from a tool. HomeViewModel registers the live
 * one; a tool run while none is bound answers that Opagent isn't ready.
 */
internal interface AgentHands {
    suspend fun setHomeStyle(style: HomeStyle): Boolean
    suspend fun setMotionSpeed(speed: MotionSpeed)
    suspend fun setShowClock(show: Boolean)
    suspend fun setAskProvider(kind: AiKind): Boolean
    fun passHeld(): Boolean
    suspend fun setPassHeld(held: Boolean)
    suspend fun setPins(pins: List<LaunchableApp>)
    suspend fun hidePackage(app: LaunchableApp)
    suspend fun unhidePackage(app: LaunchableApp)
    suspend fun restoreLayout(slots: List<SlotPref>, hidden: List<String>)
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
