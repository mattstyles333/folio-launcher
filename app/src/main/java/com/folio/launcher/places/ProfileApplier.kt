package com.folio.launcher.places

import com.folio.launcher.data.RingerController
import com.folio.launcher.data.RingerVisual
import com.folio.launcher.hub.HubConfig.Profile

/** Only called on an actual change of place. Never enforce again on a broadcast or resume. */
internal class ProfileApplier(private val ringer: RingerController) {
    fun change(profile: Profile?, returning: Boolean) {
        val mode = when (profile?.ringer) {
            "sound" -> RingerVisual.Sound
            "vibrate" -> RingerVisual.Vibrate
            "silent" -> if (ringer.hasPolicyAccess()) RingerVisual.Silent else RingerVisual.Vibrate
            else -> null
        }
        ringer.changePlace(mode.takeUnless { returning }, profile?.ringVolumeMaxPct)
    }
}
