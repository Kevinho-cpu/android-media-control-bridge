package com.tru1s.jellyfinremote

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.NetworkCapabilities
import android.content.Intent
import androidx.localbroadcastmanager.content.LocalBroadcastManager

object Utils {
    fun currentIpAddress(ctx: Context): String? {
        val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val net = cm.activeNetwork ?: return null
        val caps: NetworkCapabilities = cm.getNetworkCapabilities(net) ?: return null
        if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) &&
            !caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) return null
        val props: LinkProperties = cm.getLinkProperties(net) ?: return null
        return props.linkAddresses
            .mapNotNull { it.address.hostAddress }
            .firstOrNull { it.contains('.') } // prefer IPv4
    }
}

object UiBus {
    const val ACTION_LOG = "ui.LOG"
    const val EXTRA_LINE = "line"

    const val ACTION_STATUS = "ui.STATUS"
    const val EXTRA_RUNNING = "running"
    const val EXTRA_ENDPOINT = "endpoint"

    fun postLog(ctx: Context, line: String) {
        LocalBroadcastManager.getInstance(ctx)
            .sendBroadcast(Intent(ACTION_LOG).putExtra(EXTRA_LINE, line))
    }

    fun postStatus(ctx: Context, running: Boolean, endpoint: String?) {
        LocalBroadcastManager.getInstance(ctx).sendBroadcast(
            Intent(ACTION_STATUS)
                .putExtra(EXTRA_RUNNING, running)
                .putExtra(EXTRA_ENDPOINT, endpoint)
        )
    }
}