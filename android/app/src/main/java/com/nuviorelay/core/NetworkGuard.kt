package com.nuviorelay.core

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.net.Inet4Address
import java.net.NetworkInterface

data class NetworkState(
    val isWifiOrEthernet: Boolean = false,
    val isCellular: Boolean = false,
    val isConnected: Boolean = false,
    val lanIpv4: String? = null,
    val allLanIpv4s: List<String> = emptyList()
)

class NetworkGuard(context: Context) {
    private val connectivityManager =
        context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager

    private val _state = MutableStateFlow(readCurrentState())
    val state: StateFlow<NetworkState> = _state.asStateFlow()

    private var registered = false

    private val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) { refresh() }
        override fun onLost(network: Network) { refresh() }
        override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) { refresh() }
        override fun onLinkPropertiesChanged(network: Network, lp: LinkProperties) { refresh() }
    }

    fun startMonitoring() {
        if (registered) return
        try {
            val request = NetworkRequest.Builder()
                .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .build()
            connectivityManager.registerNetworkCallback(request, callback)
            registered = true
        } catch (_: Exception) {
            // Fallback to polling
        }
        refresh()
    }

    fun stopMonitoring() {
        if (!registered) return
        try {
            connectivityManager.unregisterNetworkCallback(callback)
        } catch (_: Exception) {
        }
        registered = false
    }

    fun refresh(): NetworkState {
        val current = readCurrentState()
        _state.value = current
        return current
    }

    private fun readCurrentState(): NetworkState {
        val allNetworks = try {
            connectivityManager.allNetworks
        } catch (_: Exception) {
            emptyArray()
        }
        val activeNetwork = try {
            connectivityManager.activeNetwork
        } catch (_: Exception) {
            null
        }
        val networksToInspect = LinkedHashSet<Network>()
        if (activeNetwork != null) networksToInspect.add(activeNetwork)
        networksToInspect.addAll(allNetworks)

        var isWifiOrEth = false
        var isCell = false
        var isConnected = false
        val preferredWifiIps = mutableListOf<String>()

        for (network in networksToInspect) {
            val caps = try {
                connectivityManager.getNetworkCapabilities(network)
            } catch (_: Exception) {
                null
            } ?: continue
            isConnected = true
            val networkIsWifiOrEth = caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
                caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
            if (networkIsWifiOrEth) {
                isWifiOrEth = true
                val lp = try {
                    connectivityManager.getLinkProperties(network)
                } catch (_: Exception) {
                    null
                }
                val ifaceName = lp?.interfaceName?.lowercase().orEmpty()
                if (!isExcludedInterface(ifaceName)) {
                    lp?.linkAddresses?.forEach { la ->
                        val addr = la.address
                        if (addr is Inet4Address &&
                            !addr.isLoopbackAddress &&
                            !addr.isLinkLocalAddress &&
                            !addr.isMulticastAddress
                        ) {
                            val ip = addr.hostAddress
                            if (ip != null && SecurityManager.isPrivateLanIpv4(ip) && !ip.startsWith("127.")) {
                                preferredWifiIps.add(ip)
                            }
                        }
                    }
                }
            }
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) {
                isCell = true
            }
        }

        val fallbackIps = enumeratePrivateLanIpv4s()
        val combinedIps = (preferredWifiIps + fallbackIps).distinct()
            .sortedWith(compareBy({ ipPriority(it) }))
        return NetworkState(
            isWifiOrEthernet = isWifiOrEth,
            isCellular = isCell,
            isConnected = isConnected,
            lanIpv4 = preferredWifiIps.sortedBy { ipPriority(it) }.firstOrNull() ?: combinedIps.firstOrNull(),
            allLanIpv4s = combinedIps
        )
    }

    companion object {
        private val EXCLUDED_INTERFACE_PREFIXES = listOf(
            "tun", "tap", "wg", "ppp", "utun", "v4-", "clat",
            "p2p", "dummy", "rndis", "swlan", "ap", "rmnet", "ccmni", "pdp"
        )

        fun isExcludedInterface(rawName: String): Boolean {
            val name = rawName.lowercase()
            return EXCLUDED_INTERFACE_PREFIXES.any { name.startsWith(it) }
        }

        private fun interfacePriority(rawName: String): Int {
            val name = rawName.lowercase()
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

        fun enumeratePrivateLanIpv4s(): List<String> {
            val candidates = mutableListOf<Pair<Int, String>>()
            try {
                val interfaces = NetworkInterface.getNetworkInterfaces() ?: return emptyList()
                for (iface in interfaces) {
                    if (!iface.isUp || iface.isLoopback || iface.isVirtual) continue
                    val name = iface.name.lowercase()
                    if (isExcludedInterface(name)) {
                        continue
                    }
                    val prio = interfacePriority(name)
                    for (addr in iface.inetAddresses) {
                        if (addr !is Inet4Address) continue
                        if (addr.isLoopbackAddress || addr.isLinkLocalAddress || addr.isMulticastAddress) continue
                        val ip = addr.hostAddress ?: continue
                        if (SecurityManager.isPrivateLanIpv4(ip) && !ip.startsWith("127.")) {
                            candidates.add(prio to ip)
                        }
                    }
                }
            } catch (_: Exception) {
            }
            // Prioritize wlan*/eth*, then prefer 192.168.x.x, 10.x.x.x, 172.16-31.x.x
            return candidates
                .sortedWith(compareBy({ it.first }, { ipPriority(it.second) }))
                .map { it.second }
                .distinct()
        }
    }
}
