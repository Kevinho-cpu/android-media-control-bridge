package com.tru1s.jellyfinremote

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.core.content.ContextCompat

/**
 * Starts the HTTP bridge service automatically after boot or package replacement.
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        val supported = action == Intent.ACTION_BOOT_COMPLETED ||
            action == Intent.ACTION_LOCKED_BOOT_COMPLETED ||
            action == Intent.ACTION_MY_PACKAGE_REPLACED ||
            action == "android.intent.action.QUICKBOOT_POWERON"
        if (!supported) return

        Log.i("JFBridge", "BootReceiver: starting BridgeService after $action")
        try {
            ContextCompat.startForegroundService(context, Intent(context, BridgeService::class.java))
        } catch (e: Exception) {
            Log.e("JFBridge", "BootReceiver: failed to start BridgeService", e)
        }
    }
}
