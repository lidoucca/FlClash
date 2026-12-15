package com.follow.clash.plugins

import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Handler
import android.os.Looper
import com.follow.clash.common.GlobalState
import java.net.HttpURLConnection
import java.net.URL

// `activeNetwork` can name the previous default for seconds after the callbacks moved on.
class DefaultNetworkWatcher(
    private val connectivity: ConnectivityManager,
    private val onChanged: (Map<String, Boolean>) -> Unit,
) {
    private val handler = Handler(Looper.getMainLooper())
    private val report = Runnable { onChanged(state()) }
    private var registered = false
    private var wifiRegistered = false

    @Volatile
    private var current: Pair<Network, NetworkCapabilities>? = null

    @Volatile
    private var physicalWifiNetwork: Network? = null

    private val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) = schedule()

        override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) {
            current = network to capabilities
            schedule()
        }

        override fun onLost(network: Network) {
            if (current?.first == network) current = null
            schedule()
        }
    }

    // Track the underlying physical non-VPN Wi-Fi network so home probes
    // always bypass TUN/VPN without needing any location permission.
    private val wifiCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            physicalWifiNetwork = network
            schedule()
        }

        override fun onLost(network: Network) {
            if (physicalWifiNetwork == network) {
                physicalWifiNetwork = null
            }
            schedule()
        }
    }

    fun start() {
        if (!registered) {
            current = connectivity.activeNetwork?.let { network ->
                connectivity.getNetworkCapabilities(network)?.let { network to it }
            }
            runCatching { connectivity.registerDefaultNetworkCallback(callback) }
                .onSuccess { registered = true }
                .onFailure { error -> GlobalState.log("Unable to watch the default network: $error") }
        }
        if (!wifiRegistered) {
            physicalWifiNetwork = findPhysicalWifiNetwork()
            val wifiRequest = NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                .build()
            runCatching { connectivity.registerNetworkCallback(wifiRequest, wifiCallback) }
                .onSuccess { wifiRegistered = true }
                .onFailure { error -> GlobalState.log("Unable to watch physical Wi-Fi: $error") }
        }
        handler.post(report)
    }

    fun stop() {
        handler.removeCallbacks(report)
        if (registered) {
            runCatching { connectivity.unregisterNetworkCallback(callback) }
            registered = false
        }
        if (wifiRegistered) {
            runCatching { connectivity.unregisterNetworkCallback(wifiCallback) }
            wifiRegistered = false
        }
        physicalWifiNetwork = null
    }

    @Suppress("DEPRECATION")
    private fun findPhysicalWifiNetwork(): Network? {
        return runCatching {
            connectivity.allNetworks.firstOrNull { network ->
                val caps = connectivity.getNetworkCapabilities(network) ?: return@firstOrNull false
                caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) &&
                    caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
            }
        }.getOrNull()
    }

    fun probeHomeWifi(url: String, timeoutMs: Int): Map<String, Any?> {
        val wifiNet = physicalWifiNetwork ?: findPhysicalWifiNetwork()
            ?: return mapOf(
                "isHome" to false,
                "hasWifi" to false,
                "statusCode" to 0,
                "elapsedMs" to 0,
                "reason" to "no_wifi",
            )
        val safeTimeout = timeoutMs.coerceIn(300, 10_000)
        val startMs = System.currentTimeMillis()
        return try {
            val connection = wifiNet.openConnection(URL(url)) as HttpURLConnection
            connection.requestMethod = "GET"
            connection.connectTimeout = safeTimeout
            connection.readTimeout = safeTimeout
            connection.instanceFollowRedirects = false
            connection.useCaches = false
            try {
                val code = connection.responseCode
                val elapsed = (System.currentTimeMillis() - startMs).toInt()
                val isHome = code in 200..299
                mapOf(
                    "isHome" to isHome,
                    "hasWifi" to true,
                    "statusCode" to code,
                    "elapsedMs" to elapsed,
                    "reason" to if (isHome) "http_$code" else "unexpected_http_$code",
                )
            } finally {
                connection.disconnect()
            }
        } catch (error: Exception) {
            val elapsed = (System.currentTimeMillis() - startMs).toInt()
            mapOf(
                "isHome" to false,
                "hasWifi" to true,
                "statusCode" to 0,
                "elapsedMs" to elapsed,
                "reason" to "${error.javaClass.simpleName}: ${error.message ?: ""}".trim(),
            )
        }
    }

    private fun schedule() {
        handler.removeCallbacks(report)
        handler.postDelayed(report, SETTLE_MILLIS)
    }

    private fun state(): Map<String, Boolean> {
        val capabilities = current?.second
        fun has(transport: Int) = capabilities?.hasTransport(transport) == true
        return mapOf(
            "wifi" to (physicalWifiNetwork != null ||
                has(NetworkCapabilities.TRANSPORT_WIFI) ||
                has(NetworkCapabilities.TRANSPORT_WIFI_AWARE)),
            "vpn" to has(NetworkCapabilities.TRANSPORT_VPN),
        )
    }
}

private const val SETTLE_MILLIS = 300L
