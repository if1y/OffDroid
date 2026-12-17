package com.offdroid.platform.net

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build

class NetworkMonitor(
    context: Context,
    private val onChange: (Boolean) -> Unit,
) {
    private val connectivity = context.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
    private val available = HashSet<Network>()
    private var callback: ConnectivityManager.NetworkCallback? = null

    fun start() {
        if (callback != null) return
        val newCallback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                val any: Boolean
                synchronized(available) {
                    available.add(network)
                    any = available.isNotEmpty()
                }
                onChange(any)
            }

            override fun onLost(network: Network) {
                val any: Boolean
                synchronized(available) {
                    available.remove(network)
                    any = available.isNotEmpty()
                }
                onChange(any)
            }
        }
        callback = newCallback
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                connectivity.registerDefaultNetworkCallback(newCallback)
            } else {
                val request = NetworkRequest.Builder()
                    .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                    .build()
                connectivity.registerNetworkCallback(request, newCallback)
            }
        } catch (_: Throwable) {
            callback = null
        }
        onChange(isOnline())
    }

    fun stop() {
        val current = callback ?: return
        callback = null
        runCatching { connectivity.unregisterNetworkCallback(current) }
        synchronized(available) { available.clear() }
    }

    @Suppress("DEPRECATION")
    private fun isOnline(): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            val network = connectivity.activeNetwork ?: return false
            val capabilities = connectivity.getNetworkCapabilities(network) ?: return false
            return capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        }
        return connectivity.activeNetworkInfo?.isConnected == true
    }
}
