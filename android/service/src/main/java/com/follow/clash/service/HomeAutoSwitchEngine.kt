package com.follow.clash.service

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import androidx.core.content.getSystemService
import com.follow.clash.common.GlobalState
import com.follow.clash.core.Core
import com.google.gson.Gson
import com.google.gson.JsonParser
import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.URL
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

data class HomeAutoSwitchNativeConfig(
    val enabled: Boolean = true,
    val probeUrl: String = DEFAULT_PROBE_URL,
    val groupName: String = DEFAULT_GROUP_NAME,
    val homeProxy: String = DEFAULT_HOME_PROXY,
    val awayProxy: String = DEFAULT_AWAY_PROXY,
    val timeoutMs: Int = DEFAULT_TIMEOUT_MS,
    val autoDisableBypassPrivate: Boolean = true,
) {
    fun toJsonMap(): Map<String, Any?> = mapOf(
        "enabled" to enabled,
        "probeUrl" to probeUrl,
        "groupName" to groupName,
        "homeProxy" to homeProxy,
        "awayProxy" to awayProxy,
        "timeoutMs" to timeoutMs,
        "autoDisableBypassPrivate" to autoDisableBypassPrivate,
    )

    companion object {
        const val DEFAULT_PROBE_URL = "http://192.168.50.1/luci-static/resources/cbi/help.gif"
        const val DEFAULT_GROUP_NAME = "家庭直连"
        const val DEFAULT_HOME_PROXY = "DIRECT"
        const val DEFAULT_AWAY_PROXY = "wg-home"
        const val DEFAULT_TIMEOUT_MS = 1500

        fun fromMap(map: Map<*, *>): HomeAutoSwitchNativeConfig {
            val enabled = map["enabled"] as? Boolean ?: true
            val probeUrl = (map["probeUrl"] as? String)?.trim().takeUnless { it.isNullOrEmpty() }
                ?: DEFAULT_PROBE_URL
            val groupName = (map["groupName"] as? String)?.trim().takeUnless { it.isNullOrEmpty() }
                ?: DEFAULT_GROUP_NAME
            val homeProxy = (map["homeProxy"] as? String)?.trim().takeUnless { it.isNullOrEmpty() }
                ?: DEFAULT_HOME_PROXY
            val awayProxy = (map["awayProxy"] as? String)?.trim().takeUnless { it.isNullOrEmpty() }
                ?: DEFAULT_AWAY_PROXY
            val timeoutMs = ((map["timeoutMs"] as? Number)?.toInt() ?: DEFAULT_TIMEOUT_MS)
                .coerceIn(300, 10_000)
            val autoDisableBypassPrivate = map["autoDisableBypassPrivate"] as? Boolean ?: true
            return HomeAutoSwitchNativeConfig(
                enabled = enabled,
                probeUrl = probeUrl,
                groupName = groupName,
                homeProxy = homeProxy,
                awayProxy = awayProxy,
                timeoutMs = timeoutMs,
                autoDisableBypassPrivate = autoDisableBypassPrivate,
            )
        }
    }
}

/**
 * Service-layer home network auto-switcher that outlives Flutter UI / Activity.
 *
 * Watches physical non-VPN Wi-Fi networks directly via ConnectivityManager,
 * probes the home router over physical Wi-Fi (zero location permission, bypasses TUN),
 * switches the configured mihomo selector group directly through Core.invokeMethod,
 * and resets stale connections / WireGuard sockets on real network transitions.
 */
object HomeAutoSwitchEngine {
    private const val TAG = "HomeAutoSwitch"
    private const val NATIVE_PREFS_NAME = "flclash_home_auto_native"
    private const val NATIVE_CONFIG_KEY = "config_json"
    private const val FLUTTER_PREFS_NAME = "FlutterSharedPreferences"
    private const val FLUTTER_CONFIG_KEY = "flutter.flclash_home_auto_switch_v1"

    private val DHCP_RETRY_DELAYS_MS = longArrayOf(1800L, 4500L)
    private val BOOT_RETRY_DELAYS_MS = longArrayOf(1200L, 3000L)

    private val gson = Gson()
    private val connectivity by lazy {
        GlobalState.application.getSystemService<ConnectivityManager>()
    }
    private val handler by lazy {
        Handler(HandlerThread("HomeAutoSwitch").apply { start() }.looper)
    }

    private val physicalWifiNetworks = ConcurrentHashMap.newKeySet<Network>()
    private val ipv4ReadyWifiNetworks = ConcurrentHashMap.newKeySet<Network>()
    private val generation = AtomicLong(0L)

    @Volatile
    private var started = false

    @Volatile
    private var config = HomeAutoSwitchNativeConfig()

    @Volatile
    private var lastAppliedProxy: String? = null

    @Volatile
    private var statusListener: ((Map<String, Any?>) -> Unit)? = null

    @Volatile
    private var lastStatus: Map<String, Any?> = mapOf(
        "probing" to false,
        "isHome" to null,
        "hasWifi" to null,
        "statusCode" to 0,
        "elapsedMs" to 0,
        "reason" to "尚未探测",
        "activeProxy" to null,
        "groupName" to HomeAutoSwitchNativeConfig.DEFAULT_GROUP_NAME,
        "updatedAtMs" to 0L,
        "source" to "init",
        "nativeManaged" to true,
    )

    private var pendingTask: Runnable? = null
    private var pendingRetryTask: Runnable? = null

    private val wifiRequest = NetworkRequest.Builder()
        .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
        .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
        .build()

    private val wifiCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            physicalWifiNetworks.add(network)
            log("wifi onAvailable: $network (active=${physicalWifiNetworks.size})")
            trigger(source = "wifi_available", force = false, retryOnMiss = true, delayMs = 200L)
        }

        override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) {
            if (capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) &&
                capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
            ) {
                physicalWifiNetworks.add(network)
            }
        }

        override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) {
            physicalWifiNetworks.add(network)
            val hasIpv4 = linkProperties.linkAddresses.any { it.address is Inet4Address }
            if (hasIpv4) {
                val firstIpv4 = ipv4ReadyWifiNetworks.add(network)
                val alreadyHome = lastStatus["isHome"] == true && lastAppliedProxy == config.homeProxy
                if (firstIpv4 || !alreadyHome) {
                    log("wifi onLinkPropertiesChanged ipv4 ready: $network (first=$firstIpv4)")
                    trigger(source = "wifi_link_ready", force = false, retryOnMiss = true, delayMs = 80L)
                }
            }
        }

        override fun onLost(network: Network) {
            physicalWifiNetworks.remove(network)
            ipv4ReadyWifiNetworks.remove(network)
            log("wifi onLost: $network (remaining=${physicalWifiNetworks.size})")
            trigger(source = "wifi_lost", force = true, retryOnMiss = false, delayMs = 60L)
        }
    }

    @Synchronized
    fun start() {
        if (started) return
        loadConfig()
        seedCurrentWifiNetworks()
        val cm = connectivity
        if (cm != null) {
            runCatching { cm.registerNetworkCallback(wifiRequest, wifiCallback) }
                .onSuccess {
                    started = true
                    log("native watcher started (wifi=${physicalWifiNetworks.size}, enabled=${config.enabled})")
                }
                .onFailure { error ->
                    log("failed to register wifi callback: $error")
                }
        }
    }

    fun isAutoDisableBypassPrivateEnabled(): Boolean {
        loadConfigIfNeeded()
        return config.enabled && config.autoDisableBypassPrivate
    }

    fun hasActivePhysicalWifi(): Boolean = collectPhysicalWifiNetworks().isNotEmpty()

    fun setStatusListener(listener: ((Map<String, Any?>) -> Unit)?) {
        statusListener = listener
    }

    fun getStatusMap(): Map<String, Any?> = lastStatus

    fun updateConfig(map: Map<*, *>, triggerNow: Boolean = false) {
        val next = HomeAutoSwitchNativeConfig.fromMap(map)
        config = next
        saveNativeConfig(next)
        log("config synced: enabled=${next.enabled}, group=${next.groupName}, home=${next.homeProxy}, away=${next.awayProxy}")
        if (triggerNow) {
            trigger(source = "config_update", force = true, retryOnMiss = true, delayMs = 0L)
        }
    }

    fun onPrimaryNetworkChanged() {
        start()
        val hasWifi = hasActivePhysicalWifi()
        log("primary network changed (hasWifi=$hasWifi)")
        trigger(
            source = "network_switch",
            force = true,
            retryOnMiss = hasWifi,
            delayMs = if (hasWifi) 250L else 60L,
        )
    }

    fun trigger(
        source: String,
        force: Boolean = false,
        retryOnMiss: Boolean = false,
        delayMs: Long = 0L,
    ) {
        start()
        val gen = generation.incrementAndGet()
        val task = Runnable {
            executeProbe(
                gen = gen,
                source = source,
                force = force,
                retryOnMiss = retryOnMiss,
                dhcpRetryStep = 0,
                bootRetryStep = 0,
            )
        }
        synchronized(this) {
            pendingTask?.let(handler::removeCallbacks)
            pendingRetryTask?.let(handler::removeCallbacks)
            pendingRetryTask = null
            pendingTask = task
            if (delayMs > 0L) {
                handler.postDelayed(task, delayMs)
            } else {
                handler.post(task)
            }
        }
    }

    fun triggerAndReturn(source: String, force: Boolean = true): Map<String, Any?> {
        start()
        val gen = generation.incrementAndGet()
        synchronized(this) {
            pendingTask?.let(handler::removeCallbacks)
            pendingRetryTask?.let(handler::removeCallbacks)
            pendingTask = null
            pendingRetryTask = null
        }
        val latch = CountDownLatch(1)
        var snapshot = lastStatus
        handler.post {
            try {
                executeProbe(
                    gen = gen,
                    source = source,
                    force = force,
                    retryOnMiss = hasActivePhysicalWifi(),
                    dhcpRetryStep = 0,
                    bootRetryStep = 0,
                )
                snapshot = lastStatus
            } finally {
                latch.countDown()
            }
        }
        latch.await(12, TimeUnit.SECONDS)
        return snapshot
    }

    fun probeHomeWifi(url: String, timeoutMs: Int): Map<String, Any?> {
        val candidates = collectPhysicalWifiNetworks()
        if (candidates.isEmpty()) {
            return mapOf(
                "isHome" to false,
                "hasWifi" to false,
                "statusCode" to 0,
                "elapsedMs" to 0,
                "reason" to "no_wifi",
            )
        }
        val safeTimeout = timeoutMs.coerceIn(300, 10_000)
        val startMs = System.currentTimeMillis()
        var lastCode = 0
        var lastReason = "probe_failed"

        for (wifiNet in candidates) {
            val probeResult = probeSingleNetwork(wifiNet, url, safeTimeout)
            if (probeResult.isHome) {
                val totalElapsed = (System.currentTimeMillis() - startMs).toInt()
                return mapOf(
                    "isHome" to true,
                    "hasWifi" to true,
                    "statusCode" to probeResult.statusCode,
                    "elapsedMs" to totalElapsed,
                    "reason" to probeResult.reason,
                )
            }
            lastCode = probeResult.statusCode
            lastReason = probeResult.reason
        }

        val totalElapsed = (System.currentTimeMillis() - startMs).toInt()
        return mapOf(
            "isHome" to false,
            "hasWifi" to true,
            "statusCode" to lastCode,
            "elapsedMs" to totalElapsed,
            "reason" to lastReason,
        )
    }

    private data class SingleProbeResult(
        val isHome: Boolean,
        val statusCode: Int,
        val reason: String,
    )

    private fun probeSingleNetwork(
        wifiNet: Network,
        url: String,
        timeoutMs: Int,
    ): SingleProbeResult {
        return try {
            val connection = wifiNet.openConnection(URL(url)) as HttpURLConnection
            connection.requestMethod = "GET"
            connection.connectTimeout = timeoutMs
            connection.readTimeout = timeoutMs
            connection.instanceFollowRedirects = false
            connection.useCaches = false
            try {
                val code = connection.responseCode
                val isHome = code in 200..299
                SingleProbeResult(
                    isHome = isHome,
                    statusCode = code,
                    reason = if (isHome) "http_$code" else "unexpected_http_$code",
                )
            } finally {
                connection.disconnect()
            }
        } catch (error: Exception) {
            val reason = "${error.javaClass.simpleName}: ${error.message ?: ""}".trim()
            SingleProbeResult(isHome = false, statusCode = 0, reason = reason)
        }
    }

    private fun executeProbe(
        gen: Long,
        source: String,
        force: Boolean,
        retryOnMiss: Boolean,
        dhcpRetryStep: Int,
        bootRetryStep: Int,
    ) {
        if (gen != generation.get()) return
        loadConfig()
        val cfg = config
        if (!cfg.enabled) {
            publishStatus(
                lastStatus.toMutableMap().apply {
                    put("probing", false)
                    put("reason", "已关闭自动切换")
                    put("updatedAtMs", System.currentTimeMillis())
                    put("source", source)
                },
            )
            return
        }

        publishStatus(
            lastStatus.toMutableMap().apply {
                put("probing", true)
                put("source", source)
            },
        )

        val probe = probeHomeWifi(cfg.probeUrl, cfg.timeoutMs)
        if (gen != generation.get()) return

        val isHome = probe["isHome"] == true
        val hasWifi = probe["hasWifi"] as? Boolean ?: false
        val statusCode = (probe["statusCode"] as? Number)?.toInt() ?: 0
        val elapsedMs = (probe["elapsedMs"] as? Number)?.toInt() ?: 0
        val probeReason = probe["reason"] as? String ?: ""

        val desired = if (isHome) cfg.homeProxy else cfg.awayProxy
        val selectOutcome = selectProxyInCore(cfg.groupName, desired)

        var finalReason = probeReason
        var appliedProxy: String? = desired

        if (!selectOutcome.ok) {
            finalReason = "${selectOutcome.errorMessage} ($probeReason)"
            appliedProxy = null
            log("[$source] probe isHome=$isHome ($probeReason, ${elapsedMs}ms) but core select failed: ${selectOutcome.errorMessage}")
            // During early cold-start via tile/VPN, core config may still be loading.
            val isBootSource = source == "quick_setup" ||
                source == "service_start" ||
                source == "vpn_tun_started" ||
                source == "startup"
            if (isBootSource && bootRetryStep < BOOT_RETRY_DELAYS_MS.size) {
                val delay = BOOT_RETRY_DELAYS_MS[bootRetryStep]
                scheduleFollowUp(gen, delay) {
                    executeProbe(
                        gen = gen,
                        source = source,
                        force = true,
                        retryOnMiss = retryOnMiss,
                        dhcpRetryStep = dhcpRetryStep,
                        bootRetryStep = bootRetryStep + 1,
                    )
                }
            }
        } else {
            val proxyChanged = selectOutcome.changed || lastAppliedProxy != desired
            lastAppliedProxy = desired
            val leavingWifiToTunnel = !isHome && source == "wifi_lost"

            if (proxyChanged || leavingWifiToTunnel) {
                log("[$source] isHome=$isHome ($probeReason, ${elapsedMs}ms) -> ${cfg.groupName}=$desired (changed=${selectOutcome.changed}, reset=${selectOutcome.changed || leavingWifiToTunnel})")
                closeAllConnectionsInCore()
                if (selectOutcome.changed || leavingWifiToTunnel) {
                    runCatching { Core.resetNetwork() }
                        .onFailure { err -> log("Core.resetNetwork failed: $err") }
                }
            } else {
                log("[$source] keep ${cfg.groupName}=$desired (isHome=$isHome, $probeReason, ${elapsedMs}ms)")
            }
        }

        publishStatus(
            mapOf(
                "probing" to false,
                "isHome" to isHome,
                "hasWifi" to hasWifi,
                "statusCode" to statusCode,
                "elapsedMs" to elapsedMs,
                "reason" to finalReason,
                "activeProxy" to appliedProxy,
                "groupName" to cfg.groupName,
                "updatedAtMs" to System.currentTimeMillis(),
                "source" to source,
                "nativeManaged" to true,
            ),
        )

        // If physical Wi-Fi is attached but probe missed (e.g. slow DHCP lease),
        // we already failed-open onto wg-home above; schedule short follow-up probes
        // so we seamlessly switch to DIRECT once DHCP finishes.
        if (retryOnMiss && hasWifi && !isHome && dhcpRetryStep < DHCP_RETRY_DELAYS_MS.size) {
            val delay = DHCP_RETRY_DELAYS_MS[dhcpRetryStep]
            log("[$source] Wi-Fi present but probe failed ($probeReason); scheduling DHCP retry #${dhcpRetryStep + 1} in ${delay}ms")
            scheduleFollowUp(gen, delay) {
                if (hasActivePhysicalWifi()) {
                    executeProbe(
                        gen = gen,
                        source = "wifi_dhcp_retry_${dhcpRetryStep + 1}",
                        force = false,
                        retryOnMiss = true,
                        dhcpRetryStep = dhcpRetryStep + 1,
                        bootRetryStep = 0,
                    )
                }
            }
        }
    }

    private fun scheduleFollowUp(gen: Long, delayMs: Long, block: () -> Unit) {
        val retryRunnable = Runnable {
            if (gen == generation.get()) {
                block()
            }
        }
        synchronized(this) {
            if (gen != generation.get()) return
            pendingRetryTask?.let(handler::removeCallbacks)
            pendingRetryTask = retryRunnable
            handler.postDelayed(retryRunnable, delayMs)
        }
    }

    private data class SelectOutcome(
        val ok: Boolean,
        val changed: Boolean,
        val errorMessage: String = "",
    )

    private fun selectProxyInCore(groupName: String, proxyName: String): SelectOutcome {
        val payload = gson.toJson(
            mapOf(
                "method" to "proxy.select",
                "arguments" to mapOf(
                    "group-name" to groupName,
                    "proxy-name" to proxyName,
                ),
            ),
        )
        val latch = CountDownLatch(1)
        var rawResponse: ByteArray? = null
        try {
            Core.invokeMethod(payload) { res ->
                rawResponse = res
                latch.countDown()
            }
        } catch (error: Throwable) {
            return SelectOutcome(ok = false, changed = false, errorMessage = "core_invoke_error: ${error.message}")
        }

        if (!latch.await(3, TimeUnit.SECONDS)) {
            return SelectOutcome(ok = false, changed = false, errorMessage = "core_timeout")
        }
        val bytes = rawResponse
            ?: return SelectOutcome(ok = false, changed = false, errorMessage = "core_empty_response")
        return try {
            val root = JsonParser.parseString(bytes.decodeToString()).asJsonObject
            if (root.has("error") && !root.get("error").isJsonNull) {
                val errObj = root.getAsJsonObject("error")
                val msg = errObj.get("message")?.asString ?: "core_error"
                return SelectOutcome(ok = false, changed = false, errorMessage = msg)
            }
            val resultObj = if (root.has("result") && root.get("result").isJsonObject) {
                root.getAsJsonObject("result")
            } else {
                null
            }
            val message = resultObj?.get("message")?.takeIf { !it.isJsonNull }?.asString.orEmpty()
            val changed = resultObj?.get("changed")?.takeIf { !it.isJsonNull }?.asBoolean ?: false
            if (message.isNotEmpty()) {
                SelectOutcome(ok = false, changed = false, errorMessage = message)
            } else {
                SelectOutcome(ok = true, changed = changed)
            }
        } catch (error: Exception) {
            SelectOutcome(ok = false, changed = false, errorMessage = "parse_error: ${error.message}")
        }
    }

    private fun closeAllConnectionsInCore() {
        val payload = gson.toJson(mapOf("method" to "connection.closeAll"))
        val latch = CountDownLatch(1)
        runCatching {
            Core.invokeMethod(payload) { latch.countDown() }
            latch.await(1500, TimeUnit.MILLISECONDS)
        }.onFailure { err ->
            log("connection.closeAll failed: $err")
        }
    }

    private fun publishStatus(next: Map<String, Any?>) {
        lastStatus = next
        statusListener?.let { listener ->
            runCatching { listener(next) }
        }
    }

    @Suppress("DEPRECATION")
    private fun seedCurrentWifiNetworks() {
        val cm = connectivity ?: return
        runCatching {
            cm.allNetworks.forEach { network ->
                val caps = cm.getNetworkCapabilities(network) ?: return@forEach
                if (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) &&
                    caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                ) {
                    physicalWifiNetworks.add(network)
                }
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun collectPhysicalWifiNetworks(): List<Network> {
        val cm = connectivity ?: return emptyList()
        val result = LinkedHashSet<Network>()
        val stale = mutableListOf<Network>()

        for (network in physicalWifiNetworks) {
            val caps = runCatching { cm.getNetworkCapabilities(network) }.getOrNull()
            if (caps != null &&
                caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) &&
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
            ) {
                result.add(network)
            } else {
                stale.add(network)
            }
        }
        stale.forEach { physicalWifiNetworks.remove(it) }

        runCatching {
            cm.allNetworks.forEach { network ->
                val caps = cm.getNetworkCapabilities(network) ?: return@forEach
                if (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) &&
                    caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                ) {
                    result.add(network)
                    physicalWifiNetworks.add(network)
                }
            }
        }
        return result.toList()
    }

    private fun loadConfigIfNeeded() {
        if (!started) {
            loadConfig()
        }
    }

    private fun loadConfig() {
        val app = runCatching { GlobalState.application }.getOrNull() ?: return
        val nativeRaw = runCatching {
            app.getSharedPreferences(NATIVE_PREFS_NAME, Context.MODE_PRIVATE)
                .getString(NATIVE_CONFIG_KEY, null)
        }.getOrNull()
        val raw = nativeRaw?.takeIf { it.isNotBlank() } ?: runCatching {
            app.getSharedPreferences(FLUTTER_PREFS_NAME, Context.MODE_PRIVATE)
                .getString(FLUTTER_CONFIG_KEY, null)
        }.getOrNull()

        if (!raw.isNullOrBlank()) {
            runCatching {
                val parsed = gson.fromJson(raw, Map::class.java)
                if (parsed != null) {
                    config = HomeAutoSwitchNativeConfig.fromMap(parsed)
                }
            }.onFailure { err ->
                log("failed to parse saved config: $err")
            }
        }
    }

    private fun saveNativeConfig(cfg: HomeAutoSwitchNativeConfig) {
        val app = runCatching { GlobalState.application }.getOrNull() ?: return
        runCatching {
            app.getSharedPreferences(NATIVE_PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putString(NATIVE_CONFIG_KEY, gson.toJson(cfg.toJsonMap()))
                .apply()
        }
    }

    private fun log(message: String) {
        Log.i(TAG, message)
        GlobalState.log("$TAG: $message")
    }
}
