package com.nuviorelay.core

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiInfo
import android.net.wifi.WifiManager
import android.os.Build
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.net.Inet4Address
import java.net.NetworkInterface
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

data class NetworkState(
    val isWifiOrEthernet: Boolean = false,
    val isCellular: Boolean = false,
    val isConnected: Boolean = false,
    val isDefaultWifiOrEthernet: Boolean = false,
    val isDefaultCellular: Boolean = false,
    val isDefaultMetered: Boolean = false,
    val isVpnActive: Boolean = false,
    val lanIpv4: String? = null,
    val lanPrefixLength: Int = 24,
    val lanBroadcastIpv4: String? = null,
    val wifiLinkSpeedMbps: Int = -1,
    val wifiFrequencyMhz: Int = -1,
    val allLanIpv4s: List<String> = emptyList()
)

class NetworkGuard(context: Context) {
    private val appContext = context.applicationContext
    private val connectivityManager =
        appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
    private val wifiManager: WifiManager? = try {
        appContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
    } catch (_: Exception) {
        null
    }

    private val trackedLanNetworks = ConcurrentHashMap<Network, NetworkCapabilities>()

    private var wifiRegistered = false
    private var ethernetRegistered = false
    private var defaultRegistered = false

    @Volatile
    private var defaultNetwork: Network? = null

    @Volatile
    private var defaultNetworkCaps: NetworkCapabilities? = null

    private val _state = MutableStateFlow(readCurrentState())
    val state: StateFlow<NetworkState> = _state.asStateFlow()

    private val wifiCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            safeGetCaps(network)?.let { trackedLanNetworks[network] = it }
            refresh()
        }
        override fun onLost(network: Network) {
            trackedLanNetworks.remove(network)
            refresh()
        }
        override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
            trackedLanNetworks[network] = caps
            refresh()
        }
        override fun onLinkPropertiesChanged(network: Network, lp: LinkProperties) {
            refresh()
        }
    }

    private val ethernetCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            safeGetCaps(network)?.let { trackedLanNetworks[network] = it }
            refresh()
        }
        override fun onLost(network: Network) {
            trackedLanNetworks.remove(network)
            refresh()
        }
        override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
            trackedLanNetworks[network] = caps
            refresh()
        }
        override fun onLinkPropertiesChanged(network: Network, lp: LinkProperties) {
            refresh()
        }
    }

    private val defaultCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            defaultNetwork = network
            defaultNetworkCaps = safeGetCaps(network)
            refresh()
        }
        override fun onLost(network: Network) {
            if (defaultNetwork == network) {
                defaultNetwork = null
                defaultNetworkCaps = null
            }
            refresh()
        }
        override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
            defaultNetwork = network
            defaultNetworkCaps = caps
            refresh()
        }
        override fun onLinkPropertiesChanged(network: Network, lp: LinkProperties) {
            refresh()
        }
    }

    fun startMonitoring() {
        if (!defaultRegistered) {
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                    connectivityManager.registerDefaultNetworkCallback(defaultCallback)
                    defaultRegistered = true
                }
            } catch (_: Exception) {
                // Fallback to polling via activeNetwork
            }
        }
        // Register Wi-Fi and Ethernet separately: a single NetworkRequest with BOTH
        // addTransportType(WIFI) and addTransportType(ETHERNET) requires both simultaneously
        // (logical AND) and never fires on real Android devices.
        if (!wifiRegistered) {
            try {
                val wifiReq = NetworkRequest.Builder()
                    .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                    .build()
                connectivityManager.registerNetworkCallback(wifiReq, wifiCallback)
                wifiRegistered = true
            } catch (_: Exception) {
            }
        }
        if (!ethernetRegistered) {
            try {
                val ethReq = NetworkRequest.Builder()
                    .addTransportType(NetworkCapabilities.TRANSPORT_ETHERNET)
                    .build()
                connectivityManager.registerNetworkCallback(ethReq, ethernetCallback)
                ethernetRegistered = true
            } catch (_: Exception) {
            }
        }
        refresh()
    }

    fun stopMonitoring() {
        if (wifiRegistered) {
            try {
                connectivityManager.unregisterNetworkCallback(wifiCallback)
            } catch (_: Exception) {
            }
            wifiRegistered = false
        }
        if (ethernetRegistered) {
            try {
                connectivityManager.unregisterNetworkCallback(ethernetCallback)
            } catch (_: Exception) {
            }
            ethernetRegistered = false
        }
        if (defaultRegistered) {
            try {
                connectivityManager.unregisterNetworkCallback(defaultCallback)
            } catch (_: Exception) {
            }
            defaultRegistered = false
        }
        trackedLanNetworks.clear()
        defaultNetwork = null
        defaultNetworkCaps = null
    }

    fun refresh(): NetworkState {
        val current = readCurrentState()
        _state.value = current
        return current
    }

    private fun safeGetCaps(network: Network?): NetworkCapabilities? {
        if (network == null) return null
        return try {
            connectivityManager.getNetworkCapabilities(network)
        } catch (_: Exception) {
            null
        }
    }

    private data class CandidateIpv4(
        val ip: String,
        val prefixLength: Int,
        val ifacePriority: Int
    )

    private fun readCurrentState(): NetworkState {
        val allNetworks = try {
            @Suppress("DEPRECATION")
            connectivityManager.allNetworks
        } catch (_: Exception) {
            emptyArray()
        }
        val activeNetwork = try {
            connectivityManager.activeNetwork
        } catch (_: Exception) {
            null
        }
        // Always prefer live capabilities for the current activeNetwork so switching
        // from cellular to Wi-Fi never blocks server startup with stale cached cellular caps.
        val liveActiveCaps = safeGetCaps(activeNetwork)
        val cachedDefaultCaps = if (activeNetwork != null && activeNetwork == defaultNetwork) {
            defaultNetworkCaps
        } else {
            null
        }
        val activeCaps = liveActiveCaps ?: cachedDefaultCaps
        val isDefaultWifiOrEth = activeCaps != null && (
            activeCaps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
                activeCaps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
            )
        val isDefaultCellular = activeCaps != null && activeCaps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)
        val isDefaultMetered = activeCaps != null && !activeCaps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
        val isVpnActiveFromDefault = activeCaps != null && activeCaps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)

        val networksToInspect = LinkedHashSet<Network>()
        if (activeNetwork != null) networksToInspect.add(activeNetwork)
        networksToInspect.addAll(trackedLanNetworks.keys)
        networksToInspect.addAll(allNetworks)

        var isWifiOrEth = isDefaultWifiOrEth
        var isCell = isDefaultCellular
        var isConnected = activeCaps != null
        var isVpnActive = isVpnActiveFromDefault
        var wifiLinkSpeedMbps = -1
        var wifiFrequencyMhz = -1
        val preferredWifiIps = mutableListOf<CandidateIpv4>()

        for (network in networksToInspect) {
            val caps = safeGetCaps(network) ?: trackedLanNetworks[network] ?: continue
            isConnected = true
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) {
                isVpnActive = true
            }
            val networkIsWifiOrEth = caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
                caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
            if (networkIsWifiOrEth) {
                isWifiOrEth = true
                if (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    val info = caps.transportInfo as? WifiInfo
                    if (info != null) {
                        if (info.linkSpeed > 0) wifiLinkSpeedMbps = info.linkSpeed
                        if (info.frequency > 0) wifiFrequencyMhz = info.frequency
                    }
                }
                val lp = try {
                    connectivityManager.getLinkProperties(network)
                } catch (_: Exception) {
                    null
                }
                val ifaceName = lp?.interfaceName?.lowercase(Locale.US).orEmpty()
                if (!isExcludedInterface(ifaceName)) {
                    val prio = interfacePriority(ifaceName)
                    lp?.linkAddresses?.forEach { la ->
                        val addr = la.address
                        if (addr is Inet4Address &&
                            !addr.isLoopbackAddress &&
                            !addr.isLinkLocalAddress &&
                            !addr.isMulticastAddress
                        ) {
                            val ip = addr.hostAddress
                            if (ip != null && SecurityManager.isPrivateLanIpv4(ip) && !ip.startsWith("127.")) {
                                preferredWifiIps.add(
                                    CandidateIpv4(
                                        ip = ip,
                                        prefixLength = la.prefixLength.coerceIn(8, 30),
                                        ifacePriority = prio
                                    )
                                )
                            }
                        }
                    }
                }
            }
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) {
                isCell = true
            }
        }

        if (wifiLinkSpeedMbps <= 0 || wifiFrequencyMhz <= 0) {
            try {
                @Suppress("DEPRECATION")
                val info = wifiManager?.connectionInfo
                if (info != null) {
                    if (wifiLinkSpeedMbps <= 0 && info.linkSpeed > 0) wifiLinkSpeedMbps = info.linkSpeed
                    if (wifiFrequencyMhz <= 0 && info.frequency > 0) wifiFrequencyMhz = info.frequency
                }
            } catch (_: Exception) {
            }
        }

        val fallbackCandidates = enumeratePrivateLanCandidates()
        val chosen = preferredWifiIps
            .sortedWith(compareBy({ it.ifacePriority }, { ipPriority(it.ip) }))
            .firstOrNull()
            ?: fallbackCandidates.firstOrNull()

        val combinedIps = (preferredWifiIps.map { it.ip } + fallbackCandidates.map { it.ip })
            .distinct()
            .sortedWith(compareBy({ ipPriority(it) }))

        val prefixLen = chosen?.prefixLength ?: 24
        val broadcastIp = chosen?.let { computeBroadcastIpv4(it.ip, prefixLen) }

        return NetworkState(
            isWifiOrEthernet = isWifiOrEth,
            isCellular = isCell,
            isConnected = isConnected,
            isDefaultWifiOrEthernet = isDefaultWifiOrEth,
            isDefaultCellular = isDefaultCellular,
            isDefaultMetered = isDefaultMetered,
            isVpnActive = isVpnActive,
            lanIpv4 = chosen?.ip,
            lanPrefixLength = prefixLen,
            lanBroadcastIpv4 = broadcastIp,
            wifiLinkSpeedMbps = wifiLinkSpeedMbps,
            wifiFrequencyMhz = wifiFrequencyMhz,
            allLanIpv4s = combinedIps
        )
    }

    companion object {
        private val EXCLUDED_INTERFACE_PREFIXES = listOf(
            "tun", "tap", "wg", "ppp", "utun", "v4-", "clat",
            "p2p", "dummy", "rndis", "swlan", "ap", "rmnet", "ccmni", "pdp"
        )

        fun isExcludedInterface(rawName: String): Boolean {
            val name = rawName.lowercase(Locale.US)
            return EXCLUDED_INTERFACE_PREFIXES.any { name.startsWith(it) }
        }

        private fun interfacePriority(rawName: String): Int {
            val name = rawName.lowercase(Locale.US)
            return when {
                name.startsWith("wlan") -> 0
                name.startsWith("eth") -> 1
                else -> 2
            }
        }

        private fun ipPriority(ip: String): Int {
            return when {
                ip.startsWith("192.168.") -> 0
                ip.startsWith("10.") -> 1
                else -> 2
            }
        }

        fun computeBroadcastIpv4(ip: String, prefixLength: Int): String? {
            val parts = ip.split(".")
            if (parts.size != 4) return null
            val prefix = prefixLength.coerceIn(0, 32)
            var addr = 0L
            for (p in parts) {
                val v = p.toIntOrNull() ?: return null
                if (v !in 0..255) return null
                addr = (addr shl 8) or v.toLong()
            }
            val mask = if (prefix == 0) 0L else (0xFFFFFFFFL shl (32 - prefix)) and 0xFFFFFFFFL
            val bcast = (addr and mask) or (mask.inv() and 0xFFFFFFFFL)
            return "${(bcast shr 24) and 0xFF}.${(bcast shr 16) and 0xFF}.${(bcast shr 8) and 0xFF}.${bcast and 0xFF}"
        }

        private fun enumeratePrivateLanCandidates(): List<CandidateIpv4> {
            val candidates = mutableListOf<CandidateIpv4>()
            try {
                val interfaces = NetworkInterface.getNetworkInterfaces() ?: return emptyList()
                for (iface in interfaces) {
                    if (!iface.isUp || iface.isLoopback || iface.isVirtual) continue
                    val name = iface.name.lowercase(Locale.US)
                    if (isExcludedInterface(name)) continue
                    val prio = interfacePriority(name)
                    for (ifAddr in iface.interfaceAddresses) {
                        val addr = ifAddr.address
                        if (addr !is Inet4Address) continue
                        if (addr.isLoopbackAddress || addr.isLinkLocalAddress || addr.isMulticastAddress) continue
                        val ip = addr.hostAddress ?: continue
                        if (SecurityManager.isPrivateLanIpv4(ip) && !ip.startsWith("127.")) {
                            val prefix = ifAddr.networkPrefixLength.toInt().let {
                                if (it in 8..30) it else 24
                            }
                            candidates.add(CandidateIpv4(ip, prefix, prio))
                        }
                    }
                }
            } catch (_: Exception) {
            }
            return candidates
                .sortedWith(compareBy({ it.ifacePriority }, { ipPriority(it.ip) }))
                .distinctBy { it.ip }
        }

        fun enumeratePrivateLanIpv4s(): List<String> =
            enumeratePrivateLanCandidates().map { it.ip }
    }
}
