package com.folio.launcher.data

import androidx.lifecycle.SavedStateHandle
import com.folio.launcher.FolioApp
import com.folio.launcher.onboarding.AccessGrants
import com.folio.launcher.onboarding.AccessScreen
import com.folio.launcher.onboarding.AccessWalk
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch

/**
 * Coordinates ringer/DND state, permission grants and the onboarding access walk off
 * [HomeViewModel].
 */
internal class RingerAccessCoordinator(
    private val app: FolioApp,
    private val scope: CoroutineScope,
    private val saved: SavedStateHandle,
    private val ringer: RingerController,
    private val prefsStore: PrefsStore,
    private val refreshSystemState: () -> Unit,
) {
    private val _accessRequests = Channel<AccessScreen>(Channel.BUFFERED)

    /** Settings screens the activity should open; it reports back with [onAccessReturned]. */
    val accessRequests: Flow<AccessScreen> = _accessRequests.receiveAsFlow()

    /** Screen currently open in Settings, and whether it's part of the onboarding walk. */
    private var pendingAccess: AccessScreen?
        get() = saved.get<String>(KEY_PENDING_ACCESS)?.let { name -> AccessScreen.entries.find { it.name == name } }
        set(value) = saved.set(KEY_PENDING_ACCESS, value?.name)
    private var walking: Boolean
        get() = saved.get<Boolean>(KEY_WALKING) ?: false
        set(value) = saved.set(KEY_WALKING, value)

    fun start() {
        scope.launch {
            // A Silent the system refused (no DND access) lasts only until the ringer moves; its hint
            // goes with it, or it would come back over a later Silent that took.
            ringer.visual.collect { visual ->
                if (visual == RingerVisual.Silent || !prefsStore.data.first().silentHint) return@collect
                prefsStore.update { p ->
                    if (p.silentHint && ringer.visual.value != RingerVisual.Silent) p.copy(silentHint = false) else p
                }
            }
        }
        scope.launch {
            // Straight into a real Silent (One UI's Mute, a mode) the look stays Silent and says nothing:
            // the refused one ending does, and takes its hint with it.
            ringer.refusedSilent.collect { refused ->
                if (refused || !prefsStore.data.first().silentHint) return@collect
                prefsStore.update { p -> if (p.silentHint && !ringer.refusedSilent.value) p.copy(silentHint = false) else p }
            }
        }
    }

    fun grants() = AccessGrants(
        dnd = ringer.hasPolicyAccess(),
        usage = RingerController.hasUsageAccess(app),
        media = app.signals.hasNowPlayingAccess(),
    )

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
        scope.launch {
            val granted = ringer.hasPolicyAccess()
            prefsStore.update { it.copy(silentHint = if (granted) false else it.silentHint) }
        }
    }

    fun dismissSilentHint() {
        scope.launch { prefsStore.update { it.copy(silentHint = false) } }
    }

    fun dismissMediaHint() {
        scope.launch { prefsStore.update { it.copy(mediaHintDismissed = true) } }
    }

    fun setRinger(visual: RingerVisual) {
        ringer.set(visual)
        if (visual == RingerVisual.Vibrate) FolioBuzz.play(app)
        scope.launch {
            val hint = visual == RingerVisual.Silent && !ringer.hasPolicyAccess()
            prefsStore.update { it.copy(silentHint = hint) }
        }
    }

    fun skipRole() {
        scope.launch {
            prefsStore.update { it.copy(skippedRole = true) }
        }
    }

    fun skipWallpaper() {
        scope.launch {
            prefsStore.update { it.copy(skippedWallpaper = true) }
        }
    }

    fun skipAccess() {
        scope.launch {
            prefsStore.update { it.copy(accessOffered = true) }
        }
    }

    companion object {
        private const val KEY_PENDING_ACCESS = "pending_access"
        private const val KEY_WALKING = "access_walking"
    }
}
