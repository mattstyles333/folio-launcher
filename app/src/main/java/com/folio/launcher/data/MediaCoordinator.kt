package com.folio.launcher.data

import android.content.Context
import com.folio.launcher.FolioApp
import com.folio.launcher.HomeViewModel.ExtraState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

/**
 * Coordinates media transport taps and device signals (charging, charge, music playing) off
 * [HomeViewModel].
 */
internal class MediaCoordinator(
    private val app: FolioApp,
    private val scope: CoroutineScope,
    private val extra: MutableStateFlow<ExtraState>,
) {
    fun start() {
        scope.launch {
            combine(app.signals.charge, app.signals.musicPlaying) { charge, playing -> charge to playing }
                .collect { (charge, playing) ->
                    extra.value = extra.value.copy(
                        charging = charge.charging,
                        charge = charge.fraction,
                        musicPlaying = playing,
                    )
                }
        }
    }

    fun skipTrack() {
        app.signals.skip()
    }

    fun previousTrack() {
        app.signals.previous()
    }

    fun playPause(host: Context) {
        app.signals.playPause(host)
    }

    fun openPlayer(host: Context) {
        app.signals.openSession(host)
    }
}
