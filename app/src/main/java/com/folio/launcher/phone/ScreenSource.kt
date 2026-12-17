package com.folio.launcher.phone

import android.app.Activity
import java.lang.ref.WeakReference

/**
 * The activity currently showing Opagent and a short label of what it is showing. The activity
 * is held weakly and cleared in [MainActivity.onStop], so it is never leaked; the label is written
 * only on route/state changes, never per frame.
 */
internal object ScreenSource {
    private var ref: WeakReference<Activity>? = null
    private var label: String = "home"

    @Synchronized
    fun attach(activity: Activity, label: String? = null) {
        if (label != null) this.label = label
        ref = WeakReference(activity)
    }

    @Synchronized
    fun setLabel(activity: Activity, label: String) {
        if (ref?.get() === activity) this.label = label
    }

    @Synchronized
    fun detach(activity: Activity) {
        if (ref?.get() === activity) ref = null
    }

    @Synchronized
    fun snapshot(): Snapshot? {
        val activity = ref?.get() ?: return null
        return Snapshot(activity, label)
    }

    class Snapshot(val activity: Activity, val label: String)
}
