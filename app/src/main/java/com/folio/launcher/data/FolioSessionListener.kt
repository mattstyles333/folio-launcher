package com.folio.launcher.data

import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification

/**
 * Binds to the system only so the now-playing strip can see media sessions, and lets the phone
 * tools read the notifications posted right now. The bound instance is a handle, never a store:
 * nothing is copied from it except during a tool call.
 */
class FolioSessionListener : NotificationListenerService() {
    override fun onListenerConnected() {
        super.onListenerConnected()
        instance = this
    }

    override fun onListenerDisconnected() {
        if (instance === this) instance = null
        super.onListenerDisconnected()
    }

    override fun onDestroy() {
        if (instance === this) instance = null
        super.onDestroy()
    }

    companion object {
        @Volatile
        private var instance: FolioSessionListener? = null

        /** Active notifications when the listener is bound, otherwise null. Never stored. */
        fun activeNotificationsSnapshot(): List<StatusBarNotification>? {
            val bound = instance ?: return null
            return runCatching { bound.activeNotifications?.toList() }.getOrNull()
        }
    }
}
