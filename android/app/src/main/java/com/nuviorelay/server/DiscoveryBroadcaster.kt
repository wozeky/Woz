package com.nuviorelay.server

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import com.nuviorelay.core.DiagnosticsCollector
import com.nuviorelay.core.NetworkGuard
import com.nuviorelay.core.RelayConfig
import com.nuviorelay.core.SecurityManager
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
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.SocketException
import java.nio.charset.StandardCharsets

class DiscoveryBroadcaster(
    private val context: Context?,
    private val deviceId: String,
    private val configProvider: () -> RelayConfig,
    private val diagnostics: DiagnosticsCollector,
    private val udpPort: Int = UDP_BEACON_PORT,
    private val engineReadyProvider: () -> Boolean = { true },
    private val activeStreamsProvider: () -> Int = { 0 },
    private val thermalStatusProvider: () -> String = { "OK" }
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var nsdManager: NsdManager? = null
    private var registrationListener: NsdManager.RegistrationListener? = null
    private var responderJob: Job? = null
    private var responderSocket: DatagramSocket? = null
    private var multicastLock: WifiManager.MulticastLock? = null

    fun start() {
        stop()
        val cfg = configProvider()
        if (cfg.enableMdnsDiscovery && context != null) {
            startNsd(cfg)
        }
        startUdpResponder()
        announceOnce()
    }

    fun updateDeviceName() {
        val cfg = configProvider()
        stopNsd()
        if (cfg.enableMdnsDiscovery && context != null) {
            startNsd(cfg)
        }
        announceOnce()
    }

    /**
     * Emits a compact 2-packet startup/IP-change burst instead of spamming broadcasts every 5s.
     */
    fun announceOnce() {
        scope.launch {
            var socket: DatagramSocket? = null
            try {
                socket = DatagramSocket().apply {
                    broadcast = true
                }
                val payload = buildBeaconPayload()
                val targets = LinkedHashSet<InetAddress>()
                targets.addAll(enumerateDirectedBroadcasts())
                try {
                    targets.add(InetAddress.getByName("255.255.255.255"))
                } catch (_: Exception) {
                }

                repeat(2) { burst ->
                    for (addr in targets) {
                        try {
                            socket.send(DatagramPacket(payload, payload.size, addr, udpPort))
                        } catch (_: Exception) {
                        }
                    }
                    if (burst == 0) delay(350L)
                }
            } catch (_: Exception) {
            } finally {
                try {
                    socket?.close()
                } catch (_: Exception) {
                }
            }
        }
    }

    fun stop() {
        responderJob?.cancel()
        responderJob = null
        try {
            responderSocket?.close()
        } catch (_: Exception) {
        }
        responderSocket = null
        stopNsd()
        try {
            if (multicastLock?.isHeld == true) {
                multicastLock?.release()
            }
        } catch (_: Exception) {
        }
        multicastLock = null
    }

    private fun buildBeaconPayload(): ByteArray {
        val cfg = configProvider()
        return JSONObject().apply {
            put("type", "nuvio-relay")
            put("deviceId", deviceId)
            put("deviceName", cfg.deviceName)
            put("port", cfg.gatewayPort)
            put("protocolVersion", PROTOCOL_VERSION)
            put("apiRevision", RelayGatewayServer.API_REVISION)
            put("engineReady", engineReadyProvider())
            put("activeStreams", activeStreamsProvider())
            put("thermalStatus", thermalStatusProvider())
        }.toString().toByteArray(StandardCharsets.UTF_8)
    }

    private fun startNsd(cfg: RelayConfig) {
        val ctx = context ?: return
        // On Android 13+ (API 33+), NsdManager handles foreground multicast automatically;
        // avoid holding a permanent MulticastLock to save battery.
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            try {
                if (multicastLock?.isHeld != true) {
                    val wifi = ctx.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
                    multicastLock = wifi?.createMulticastLock("NuvioRelayNsdLock")?.apply {
                        setReferenceCounted(false)
                        acquire()
                    }
                }
            } catch (_: Exception) {
            }
        }

        try {
            val manager = ctx.getSystemService(Context.NSD_SERVICE) as? NsdManager ?: return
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

    private fun startUdpResponder() {
        responderJob = scope.launch {
            var socket: DatagramSocket? = null
            try {
                socket = DatagramSocket(null).apply {
                    reuseAddress = true
                    bind(InetSocketAddress(udpPort))
                }
                responderSocket = socket
                val recvBuf = ByteArray(1024)
                diagnostics.info(TAG, "UDP discovery v2 responder listening on port $udpPort")
                while (isActive && !socket.isClosed) {
                    val packet = DatagramPacket(recvBuf, recvBuf.size)
                    try {
                        socket.receive(packet)
                    } catch (_: SocketException) {
                        break
                    }
                    val srcAddr = packet.address ?: continue
                    val srcIp = srcAddr.hostAddress.orEmpty()
                    if (!SecurityManager.isPrivateLanIpv4(srcIp)) continue

                    val msg = String(packet.data, packet.offset, packet.length, StandardCharsets.UTF_8).trim()
                    if (!msg.startsWith(PROBE_MAGIC)) continue

                    val reply = buildBeaconPayload()
                    try {
                        val replyPacket = DatagramPacket(reply, reply.size, srcAddr, packet.port)
                        socket.send(replyPacket)
                    } catch (_: Exception) {
                    }
                }
            } catch (e: Exception) {
                diagnostics.warn(TAG, "UDP responder stopped: ${e.message}")
            } finally {
                try {
                    socket?.close()
                } catch (_: Exception) {
                }
                if (responderSocket === socket) responderSocket = null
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
        const val PROBE_MAGIC = "NUVIO_DISCOVER_V2"
    }
}
