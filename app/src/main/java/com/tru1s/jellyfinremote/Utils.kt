package com.tru1s.jellyfinremote

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.NetworkCapabilities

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