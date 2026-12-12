package com.folio.launcher.car

import android.content.Context
import com.folio.launcher.data.CarCall
import com.folio.launcher.data.PrefsStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Coordinates Settings › Car state and actions (Android Auto media service toggle, Call OpenCode
 * widget bind/press/forget, and the CarProbe test notification) off [HomeViewModel].
 */
internal class CarCoordinator(
    private val app: Context,
    private val scope: CoroutineScope,
    private val prefsStore: PrefsStore,
    private val onCallSetup: (CallSetup) -> Unit,
    private val onNotificationsAllowed: (Boolean) -> Unit,
) {
    fun init() {
        scope.launch {
            // Brief aa-1: the stored switch is what the row shows, and the media service's own
            // enabled setting is put back in step with it once per process (a reinstall resets the
            // component to the manifest's off). Cheap: one read, one idempotent check.
            val wantCar = prefsStore.data.first().androidAutoApp
            if (CarMediaSwitch.isEnabled(app) != wantCar) CarMediaSwitch.setEnabled(app, wantCar)
        }
        settlePendingCall()
        refreshCallSetup()
    }

    fun setAndroidAutoApp(enabled: Boolean) {
        scope.launch {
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

    fun pressCall() {
        scope.launch {
            val widgetId = prefsStore.data.first().carCallWidget
            prefsStore.update { it.copy(carCallError = "") }
            CallButton.attempt(app, prefsStore, widgetId)
            refreshCallSetup()
        }
    }

    suspend fun saveCallPending(widgetId: Int): Boolean = runCatching {
        prefsStore.update {
            it.copy(carCallPending = widgetId, carCallError = "")
        }
        true
    }.getOrDefault(false)

    fun setCallError(line: String) {
        scope.launch {
            prefsStore.update { it.copy(carCallError = line) }
        }
    }

    fun callBound(widgetId: Int) {
        scope.launch {
            prefsStore.update {
                it.copy(carCallWidget = widgetId, carCallPending = 0, carCallError = "")
            }
            refreshCallSetup()
        }
    }

    fun resolveCallConsent(ok: Boolean) {
        scope.launch {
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
                        carCallWidget = if (it.carCallWidget == pending) 0 else it.carCallWidget,
                    )
                }
            }
            refreshCallSetup()
        }
    }

    private fun settlePendingCall() {
        scope.launch {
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
                        carCallWidget = if (it.carCallWidget == pending) 0 else it.carCallWidget,
                    )
                }
            }
            refreshCallSetup()
        }
    }

    fun forgetCallWidget() {
        scope.launch {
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

    fun refreshCallSetup() {
        scope.launch {
            val prefs = prefsStore.data.first()
            val setup = withContext(Dispatchers.IO) { CallButton.setup(app, prefs.carCallWidget) }
            onCallSetup(setup)
        }
    }

    fun canPostNotifications(): Boolean = CarProbe.appBlockedReason(app) == null

    fun startCarTest() {
        CarProbe.start(app, prefsStore)
    }

    fun onNotificationPermissionResult(granted: Boolean) {
        refreshNotificationAllowed()
        if (granted) startCarTest()
    }

    fun refreshNotificationAllowed() {
        onNotificationsAllowed(canPostNotifications())
    }
}
