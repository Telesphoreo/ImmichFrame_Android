package com.immichframe.immichframe

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Handler
import android.os.Looper
import android.util.Log

/**
 * Tracks whether any network is connected. Any transport counts, and a LAN without internet
 * is fine, since the ImmichFrame server is usually local. Based on the approach in
 * immichFrame/ImmichFrame_Android#86 by Carey Metcalfe.
 *
 * [onChange] runs on the main thread with true when a network appears and false when the last
 * one is lost.
 */
class NetworkMonitor(context: Context, private val onChange: (connected: Boolean) -> Unit) {
    private val connectivity = context.applicationContext
        .getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
    private val handler = Handler(Looper.getMainLooper())
    private val networks = mutableSetOf<Network>()
    private var registered = false

    val isConnected: Boolean get() = networks.isNotEmpty()

    private val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            handler.post {
                val wasEmpty = networks.isEmpty()
                networks.add(network)
                if (wasEmpty) onChange(true)
            }
        }

        override fun onLost(network: Network) {
            handler.post {
                networks.remove(network)
                if (networks.isEmpty()) onChange(false)
            }
        }
    }

    fun start() {
        if (registered) return
        try {
            connectivity.registerNetworkCallback(
                NetworkRequest.Builder()
                    .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                    .build(),
                callback,
            )
            registered = true
        } catch (e: Exception) {
            Log.w("NetworkMonitor", "Could not watch the network: ${e.message}")
        }
    }

    fun stop() {
        if (!registered) return
        try {
            connectivity.unregisterNetworkCallback(callback)
        } catch (_: Exception) {
        }
        registered = false
        networks.clear()
    }
}
