package com.nuviorelay.server

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import com.nuviorelay.core.DiagnosticsCollector
import com.nuviorelay.core.NetworkGuard
import com.nuviorelay.core.RelayConfig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.nio.charset.StandardCharsets

class DiscoveryBroadcaster(
    private val context: Context,
    private val deviceId: String,
    private val configProvider: () -> RelayConfig,
    private val diagnostics: DiagnosticsCollector
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var nsdManager: NsdManager? = null
    private var registrationListener: NsdManager.RegistrationListener? = null
    private var beaconJob: Job? = null
    private var multicastLock: WifiManager.MulticastLock? = null

    fun start() {
        stop()
        val cfg = configProvider()
        startNsd(cfg)
        startUdpBeacon()
    }

    fun updateDeviceName() {
        val cfg = configProvider()
        stopNsd()
        startNsd(cfg)
    }

    fun stop() {
        beaconJob?.cancel()
        beaconJob = null
        stopNsd()
        try {
            if (multicastLock?.isHeld == true) {
                multicastLock?.release()
            }
        } catch (_: Exception) {
        }
        multicastLock = null
    }

    private fun startNsd(cfg: RelayConfig) {
        try {
            if (multicastLock?.isHeld != true) {
                val wifi = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
                multicastLock = wifi?.createMulticastLock("NuvioRelayNsdLock")?.apply {
                    setReferenceCounted(false)
                    acquire()
                }
            }
        } catch (_: Exception) {
        }

        try {
            val manager = context.getSystemService(Context.NSD_SERVICE) as? NsdManager ?: return
            nsdManager = manager
            val serviceInfo = NsdServiceInfo().apply {
                serviceName = "NuvioRelay-${deviceId.take(6)}"
                serviceType = SERVICE_TYPE
                port = cfg.gatewayPort
                setAttribute("id", deviceId)
                setAttribute("name", cfg.deviceName)
                setAttribute("ver", PROTOCOL_VERSION.toString())
            }
            val listener = object : NsdManager.RegistrationListener {
                override fun onServiceRegistered(info: NsdServiceInfo) {
                    diagnostics.info(TAG, "NSD registered: ${info.serviceName} (${info.serviceType}) port ${cfg.gatewayPort}")
                }

                override fun onRegistrationFailed(info: NsdServiceInfo, errorCode: Int) {
                    diagnostics.warn(TAG, "NSD registration failed code=$errorCode")
                }

                override fun onServiceUnregistered(info: NsdServiceInfo) {
                    diagnostics.info(TAG, "NSD unregistered: ${info.serviceName}")
                }

                override fun onUnregistrationFailed(info: NsdServiceInfo, errorCode: Int) {
                    diagnostics.warn(TAG, "NSD unregistration failed code=$errorCode")
                }
            }
            registrationListener = listener
            manager.registerService(serviceInfo, NsdManager.PROTOCOL_DNS_SD, listener)
        } catch (e: Exception) {
            diagnostics.warn(TAG, "NSD start error: ${e.message}")
        }
    }

    private fun stopNsd() {
        val manager = nsdManager
        val listener = registrationListener
        nsdManager = null
        registrationListener = null
        if (manager != null && listener != null) {
            try {
                manager.unregisterService(listener)
            } catch (_: Exception) {
            }
        }
    }

    private fun startUdpBeacon() {
        beaconJob = scope.launch {
            var socket: DatagramSocket? = null
            try {
                socket = DatagramSocket().apply {
                    broadcast = true
                }
                val limitedBroadcast = InetAddress.getByName("255.255.255.255")
                while (isActive) {
                    val cfg = configProvider()
                    val payload = JSONObject().apply {
                        put("type", "nuvio-relay")
                        put("deviceId", deviceId)
                        put("deviceName", cfg.deviceName)
                        put("port", cfg.gatewayPort)
                        put("protocolVersion", PROTOCOL_VERSION)
                    }.toString().toByteArray(StandardCharsets.UTF_8)

                    val targets = LinkedHashSet<InetAddress>()
                    targets.addAll(enumerateDirectedBroadcasts())
                    targets.add(limitedBroadcast)

                    for (addr in targets) {
                        try {
                            val packet = DatagramPacket(payload, payload.size, addr, UDP_BEACON_PORT)
                            socket.send(packet)
                        } catch (_: Exception) {
                            // Ignore transient broadcast errors when Wi-Fi changes
                        }
                    }
                    delay(BEACON_INTERVAL_MS)
                }
            } catch (e: Exception) {
                diagnostics.warn(TAG, "UDP beacon stopped: ${e.message}")
            } finally {
                try {
                    socket?.close()
                } catch (_: Exception) {
                }
            }
        }
    }

    private fun enumerateDirectedBroadcasts(): List<InetAddress> {
        val results = mutableListOf<InetAddress>()
        try {
            val interfaces = NetworkInterface.getNetworkInterfaces() ?: return emptyList()
            for (iface in interfaces) {
                if (!iface.isUp || iface.isLoopback || iface.isVirtual) continue
                if (NetworkGuard.isExcludedInterface(iface.name)) continue
                for (ifAddr in iface.interfaceAddresses) {
                    val addr = ifAddr.address
                    val bcast = ifAddr.broadcast
                    if (addr is Inet4Address && !addr.isLoopbackAddress && bcast != null) {
                        results.add(bcast)
                    }
                }
            }
        } catch (_: Exception) {
        }
        return results
    }

    companion object {
        private const val TAG = "Discovery"
        const val SERVICE_TYPE = "_nuviorelay._tcp."
        const val UDP_BEACON_PORT = 8766
        const val PROTOCOL_VERSION = 1
        private const val BEACON_INTERVAL_MS = 5_000L
    }
}
