package com.tru1s.jellyfinremote
import android.content.ComponentName
import android.content.Context
import android.provider.Settings
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification

class NotifAccess : NotificationListenerService() {
    override fun onListenerConnected() { super.onListenerConnected() }
    override fun onNotificationPosted(sbn: StatusBarNotification?) { }
    override fun onNotificationRemoved(sbn: StatusBarNotification?) { }

    companion object {
        fun isEnabled(ctx: Context): Boolean {
            val enabled = Settings.Secure.getString(
                ctx.contentResolver,
                "enabled_notification_listeners"
            ) ?: return false
            val cn = ComponentName(ctx, NotifAccess::class.java).flattenToString()
            return enabled.split(":").any { it.equals(cn, ignoreCase = true) }
        }
    }
}