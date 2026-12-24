package com.nuviorelay

import com.nuviorelay.core.DiagnosticsCollector
import com.nuviorelay.core.RelayConfig
import com.nuviorelay.server.DiscoveryBroadcaster
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.SocketTimeoutException
import java.nio.charset.StandardCharsets

class DiscoveryBroadcasterTest {

    @Test
    fun udpV2ResponderRepliesUnicastToValidProbeAndIgnoresInvalidMagic() {
        val portSocket = DatagramSocket(0)
        val freePort = portSocket.localPort
        portSocket.close()

        val broadcaster = DiscoveryBroadcaster(
            context = null,
            deviceId = "phone-udp-test",
            configProvider = { RelayConfig(deviceName = "GT 20 Pro", gatewayPort = 8765, enableMdnsDiscovery = false) },
            diagnostics = DiagnosticsCollector(),
            udpPort = freePort,
            engineReadyProvider = { true },
            activeStreamsProvider = { 1 },
            thermalStatusProvider = { "LIGHT" }
        )
        broadcaster.start()
        try {
            Thread.sleep(200L)
            DatagramSocket().use { client ->
                client.soTimeout = 1_200
                val loopback = InetAddress.getByName("127.0.0.1")

                // Invalid magic must be ignored
                val bad = "WRONG_MAGIC".toByteArray(StandardCharsets.UTF_8)
                client.send(DatagramPacket(bad, bad.size, loopback, freePort))
                var timedOut = false
                try {
                    client.receive(DatagramPacket(ByteArray(1024), 1024))
                } catch (_: SocketTimeoutException) {
                    timedOut = true
                }
                assertTrue(timedOut)

                // Valid v2 probe gets unicast JSON response
                val probe = DiscoveryBroadcaster.PROBE_MAGIC.toByteArray(StandardCharsets.UTF_8)
                client.send(DatagramPacket(probe, probe.size, loopback, freePort))
                val recvBuf = ByteArray(1024)
                val replyPacket = DatagramPacket(recvBuf, recvBuf.size)
                client.receive(replyPacket)
                val json = JSONObject(String(replyPacket.data, 0, replyPacket.length, StandardCharsets.UTF_8))
                assertEquals("nuvio-relay", json.getString("type"))
                assertEquals("phone-udp-test", json.getString("deviceId"))
                assertEquals("GT 20 Pro", json.getString("deviceName"))
                assertEquals(8765, json.getInt("port"))
                assertEquals(2, json.getInt("apiRevision"))
                assertTrue(json.getBoolean("engineReady"))
                assertEquals(1, json.getInt("activeStreams"))
                assertEquals("LIGHT", json.getString("thermalStatus"))
            }
        } finally {
            broadcaster.stop()
        }
    }
}
