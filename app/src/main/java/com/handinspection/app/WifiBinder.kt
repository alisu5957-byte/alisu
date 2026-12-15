package com.handinspection.app

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import java.net.HttpURLConnection
import java.net.URL

/**
 * Binds HTTP sockets to Wi-Fi even when the ESP32-CAM AP (HandInspection_CAM)
 * has no internet access and mobile data is enabled.
 */
class WifiBinder(
    context: Context,
    private val onStateChanged: (bound: Boolean) -> Unit
) {
    private val cm = context.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
    @Volatile
    private var wifiNetwork: Network? = null
    private var registered = false

    private val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            wifiNetwork = network
            runCatching { cm.bindProcessToNetwork(network) }
            onStateChanged(true)
        }

        override fun onLost(network: Network) {
            if (wifiNetwork == network) {
                wifiNetwork = null
                runCatching { cm.bindProcessToNetwork(null) }
                onStateChanged(false)
            }
        }
    }

    fun start() {
        if (registered) return
        val request = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .build()
        runCatching {
            cm.registerNetworkCallback(request, callback)
            registered = true
        }
    }

    fun stop() {
        if (registered) {
            runCatching { cm.unregisterNetworkCallback(callback) }
            registered = false
        }
        wifiNetwork = null
        runCatching { cm.bindProcessToNetwork(null) }
    }

    fun openConnection(urlStr: String): HttpURLConnection {
        val url = URL(urlStr)
        val net = wifiNetwork
        val conn = if (net != null) {
            runCatching { net.openConnection(url) }.getOrElse { url.openConnection() }
        } else {
            url.openConnection()
        }
        return conn as HttpURLConnection
    }
}
