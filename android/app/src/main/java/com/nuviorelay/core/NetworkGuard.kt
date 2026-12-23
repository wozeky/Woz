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
        val activeNetwork = connectivityManager.activeNetwork
        val activeCaps = activeNetwork?.let { connectivityManager.getNetworkCapabilities(it) }
        val isWifiOrEth = activeCaps?.let {
            it.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
                it.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
        } ?: false
        val isCell = activeCaps?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) ?: false

        val lanIps = enumeratePrivateLanIpv4s()
        return NetworkState(
            isWifiOrEthernet = isWifiOrEth,
            isCellular = isCell,
            isConnected = activeCaps != null,
            lanIpv4 = lanIps.firstOrNull(),
            allLanIpv4s = lanIps
        )
    }

    companion object {
        fun enumeratePrivateLanIpv4s(): List<String> {
            val results = mutableListOf<String>()
            try {
                val interfaces = NetworkInterface.getNetworkInterfaces() ?: return emptyList()
                for (iface in interfaces) {
                    if (!iface.isUp || iface.isLoopback || iface.isVirtual) continue
                    val name = iface.name.lowercase()
                    if (name.startsWith("rmnet") || name.startsWith("ccmni") || name.startsWith("pdp")) {
                        continue
                    }
                    for (addr in iface.inetAddresses) {
                        if (addr !is Inet4Address) continue
                        if (addr.isLoopbackAddress || addr.isLinkLocalAddress || addr.isMulticastAddress) continue
                        val ip = addr.hostAddress ?: continue
                        if (SecurityManager.isPrivateLanIpv4(ip) && !ip.startsWith("127.")) {
                            results.add(ip)
                        }
                    }
                }
            } catch (_: Exception) {
            }
            // Prefer 192.168.x.x, then 10.x.x.x, then 172.16-31.x.x
            return results.distinct().sortedBy { ip ->
                when {
                    ip.startsWith("192.168.") -> 0
                    ip.startsWith("10.") -> 1
                    else -> 2
                }
            }
        }
    }
}
