package com.nuviorelay

import com.nuviorelay.core.DiagnosticsCollector
import com.nuviorelay.core.InMemorySecretStorage
import com.nuviorelay.core.RelayConfig
import com.nuviorelay.core.SecurityManager
import com.nuviorelay.engine.CacheStat
import com.nuviorelay.engine.TorrentFileInfo
import com.nuviorelay.engine.TorrentStat
import com.nuviorelay.server.DiagnosticsProvider
import com.nuviorelay.server.DiscoveryBroadcaster
import com.nuviorelay.server.EngineBackend
import com.nuviorelay.server.RelayGatewayServer
import com.nuviorelay.server.StatusProvider
import org.json.JSONObject
import java.io.BufferedReader
import java.io.ByteArrayOutputStream
import java.io.InputStreamReader
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.ServerSocket
import java.net.SocketException
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Pure JVM cross-stack E2E test harness.
 * Starts two real Kotlin RelayGatewayServer instances + two DiscoveryBroadcaster UDP v2
 * responders + a synthetic HDR10 MKV HTTP Range upstream + a fault-injection control server.
 */
object RealGatewayE2eHarness {
    private const val TEST_HASH = "0123456789abcdef0123456789abcdef01234567"
    private const val MEDIA_SIZE = 2 * 1024 * 1024

    private class PhoneFaultState(
        @Volatile var engineReady: Boolean = true,
        @Volatile var thermalStatus: String = "OK",
        @Volatile var downloadBps: Long = 18_000_000L,
        @Volatile var connectedSeeders: Int = 12,
        @Volatile var activePeers: Int = 24,
        @Volatile var delayMs: Long = 0L,
        @Volatile var holBlocked: Boolean = false
    )

    private class PhoneNode(
        val label: String,
        val deviceName: String,
        upstreamPort: Int,
        payloadSize: Int
    ) {
        val state = PhoneFaultState()
        val security = SecurityManager(InMemorySecretStorage())
        val diagnostics = DiagnosticsCollector()
        val dropCount = AtomicInteger(0)
        val udpPort: Int = findFreeUdpPort()

        private val backend = object : EngineBackend {
            override fun isReady(): Boolean = state.engineReady
            override fun addTorrent(link: String, title: String?): TorrentStat = buildStat()
            override fun getTorrentStat(hash: String): TorrentStat? =
                if (hash.equals(TEST_HASH, ignoreCase = true)) buildStat() else null
            override fun dropTorrent(hash: String): Boolean {
                dropCount.incrementAndGet()
                return true
            }
            override fun getCacheStat(hash: String): CacheStat {
                val pieceLen = 1_048_576L
                return if (state.holBlocked) {
                    CacheStat(
                        filledBytes = pieceLen,
                        capacityBytes = 192L * 1024L * 1024L,
                        pieceLengthBytes = pieceLen,
                        piecesCount = 10,
                        activeReaderPiece = 0,
                        contiguousAheadBytes = 0L,
                        contiguousAheadPieces = 0,
                        frontierPieceCompletePct = 10.0,
                        hasPieceMap = true
                    )
                } else {
                    CacheStat(
                        filledBytes = 20L * 1024L * 1024L,
                        capacityBytes = 192L * 1024L * 1024L,
                        pieceLengthBytes = pieceLen,
                        piecesCount = 100,
                        activeReaderPiece = 0,
                        contiguousAheadBytes = 18L * 1024L * 1024L,
                        contiguousAheadPieces = 18,
                        frontierPieceCompletePct = 100.0,
                        hasPieceMap = true
                    )
                }
            }
            override fun preloadTorrent(hash: String, fileIdx: Int, fileName: String): Boolean = true
            override fun buildStreamUrl(hash: String, fileIdx: Int, fileName: String): String =
                "http://127.0.0.1:$upstreamPort/stream/${label.lowercase(Locale.US)}/$fileName?delayMs=${state.delayMs}"
        }

        val gateway = RelayGatewayServer(
            port = 0,
            deviceNameProvider = { deviceName },
            securityManager = security,
            engineBackend = backend,
            statusProvider = object : StatusProvider {
                override fun getStatusJson(activeStreams: Int, lanSpeedBps: Long): JSONObject =
                    JSONObject()
                        .put("deviceId", security.deviceId)
                        .put("deviceName", deviceName)
                        .put("engineReady", state.engineReady)
                        .put("thermalStatus", state.thermalStatus)
                        .put("activeStreams", activeStreams)
                        .put("lanSpeedBps", lanSpeedBps)
                        .put("batteryPct", 82)
                        .put("charging", false)
            },
            diagnosticsProvider = object : DiagnosticsProvider {
                override fun getDiagnosticsJson(): JSONObject =
                    diagnostics.buildReportJson(security.deviceId, deviceName, RelayConfig(deviceName = deviceName), "2.0.2")
                override fun log(level: String, tag: String, message: String) {
                    diagnostics.log(level, tag, message)
                }
            },
            bindAddress = InetAddress.getByName("127.0.0.1"),
            appVersion = "2.0.2",
            pingTelemetryProvider = {
                JSONObject()
                    .put("thermalStatus", state.thermalStatus)
                    .put("batteryPct", 82)
                    .put("charging", false)
            },
            metadataWaitTimeoutMs = 2_000L
        )

        val broadcaster = DiscoveryBroadcaster(
            context = null,
            deviceId = security.deviceId,
            configProvider = { RelayConfig(deviceName = deviceName, gatewayPort = gateway.actualPort, enableMdnsDiscovery = false) },
            diagnostics = diagnostics,
            udpPort = udpPort,
            engineReadyProvider = { state.engineReady },
            activeStreamsProvider = { gateway.getActiveStreamCount() },
            thermalStatusProvider = { state.thermalStatus }
        )

        private val fileSizeBytes = payloadSize.toLong()

        private fun buildStat(): TorrentStat = TorrentStat(
            hash = TEST_HASH,
            title = "Cosmos.Laundromat.2160p.HDR10.REMUX",
            stat = 3,
            statString = "Torrent working",
            downloadSpeedBps = state.downloadBps,
            uploadSpeedBps = 250_000L,
            connectedSeeders = state.connectedSeeders,
            activePeers = state.activePeers,
            totalPeers = maxOf(state.activePeers * 2, 4),
            preloadSize = 512_000L,
            preloadedBytes = 512_000L,
            torrentSize = fileSizeBytes,
            chunksReadUseful = 120L,
            chunksReadWasted = 2L,
            durationSeconds = 5400.0,
            files = listOf(
                TorrentFileInfo(1, "Cosmos.Laundromat.S01E01.2160p.HDR10.mkv", fileSizeBytes),
                TorrentFileInfo(2, "Sample/sample.mkv", 120_000L),
                TorrentFileInfo(3, "readme.txt", 128L)
            )
        )

        fun start() {
            gateway.start()
            broadcaster.start()
        }

        fun stop() {
            broadcaster.stop()
            gateway.stop()
        }
    }

    @JvmStatic
    fun main(args: Array<String>) {
        val payload = buildMkvFixture(MEDIA_SIZE)
        val mediaSha256 = sha256Hex(payload)
        val running = AtomicBoolean(true)

        val upstreamSocket = ServerSocket(0, 32, InetAddress.getByName("127.0.0.1"))
        val phoneA = PhoneNode("A", "Infinix GT 20 Pro Relay", upstreamSocket.localPort, payload.size)
        val phoneB = PhoneNode("B", "Backup Galaxy Relay", upstreamSocket.localPort, payload.size)

        val upstreamThread = Thread({
            while (running.get() && !upstreamSocket.isClosed) {
                val client = try { upstreamSocket.accept() } catch (_: SocketException) { break }
                Thread {
                    client.use { s ->
                        val reader = BufferedReader(InputStreamReader(s.getInputStream(), StandardCharsets.ISO_8859_1))
                        val reqLine = reader.readLine() ?: return@use
                        val method = reqLine.substringBefore(" ")
                        val target = reqLine.substringAfter(" ").substringBefore(" ")
                        var rangeHeader: String? = null
                        while (true) {
                            val line = reader.readLine() ?: break
                            if (line.isEmpty()) break
                            if (line.startsWith("Range:", ignoreCase = true)) {
                                rangeHeader = line.substringAfter(":").trim()
                            }
                        }
                        val delayMs = Regex("delayMs=(\\d+)").find(target)?.groupValues?.get(1)?.toLongOrNull() ?: 0L
                        if (delayMs > 0L) {
                            try { Thread.sleep(delayMs) } catch (_: InterruptedException) {}
                        }
                        val out = s.getOutputStream()
                        if (rangeHeader != null && rangeHeader.startsWith("bytes=")) {
                            val spec = rangeHeader.removePrefix("bytes=").split("-", limit = 2)
                            val start = spec[0].toIntOrNull()?.coerceIn(0, payload.lastIndex) ?: 0
                            val end = spec.getOrNull(1)?.toIntOrNull()?.coerceIn(start, payload.lastIndex) ?: payload.lastIndex
                            val len = (end - start + 1).coerceAtLeast(0)
                            val hdr = "HTTP/1.1 206 Partial Content\r\n" +
                                "Content-Type: video/x-matroska\r\n" +
                                "Accept-Ranges: bytes\r\n" +
                                "Content-Range: bytes $start-$end/${payload.size}\r\n" +
                                "Content-Length: $len\r\n" +
                                "Connection: close\r\n\r\n"
                            out.write(hdr.toByteArray(StandardCharsets.ISO_8859_1))
                            if (!method.equals("HEAD", ignoreCase = true)) {
                                out.write(payload, start, len)
                            }
                        } else {
                            val hdr = "HTTP/1.1 200 OK\r\n" +
                                "Content-Type: video/x-matroska\r\n" +
                                "Accept-Ranges: bytes\r\n" +
                                "Content-Length: ${payload.size}\r\n" +
                                "Connection: close\r\n\r\n"
                            out.write(hdr.toByteArray(StandardCharsets.ISO_8859_1))
                            if (!method.equals("HEAD", ignoreCase = true)) {
                                out.write(payload)
                            }
                        }
                        out.flush()
                    }
                }.apply { isDaemon = true; start() }
            }
        }, "E2eUpstream").apply { isDaemon = true; start() }

        phoneA.start()
        phoneB.start()
        val pinA = phoneA.security.generatePin()
        val pinB = phoneB.security.generatePin()

        val controlSocket = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
        val shutdown = {
            if (running.compareAndSet(true, false)) {
                phoneA.stop()
                phoneB.stop()
                try { controlSocket.close() } catch (_: Exception) {}
                try { upstreamSocket.close() } catch (_: Exception) {}
            }
        }

        val controlThread = Thread({
            while (running.get() && !controlSocket.isClosed) {
                val client = try { controlSocket.accept() } catch (_: SocketException) { break }
                try {
                    client.use { s ->
                        val reader = BufferedReader(InputStreamReader(s.getInputStream(), StandardCharsets.UTF_8))
                        val reqLine = reader.readLine() ?: return@use
                        val path = reqLine.substringAfter(" ").substringBefore(" ")
                        var contentLen = 0
                        while (true) {
                            val line = reader.readLine() ?: break
                            if (line.isEmpty()) break
                            if (line.startsWith("Content-Length:", ignoreCase = true)) {
                                contentLen = line.substringAfter(":").trim().toIntOrNull() ?: 0
                            }
                        }
                        val bodyBuf = CharArray(contentLen.coerceAtLeast(0))
                        var off = 0
                        while (off < bodyBuf.size) {
                            val n = reader.read(bodyBuf, off, bodyBuf.size - off)
                            if (n <= 0) break
                            off += n
                        }
                        val json = if (off > 0) JSONObject(String(bodyBuf, 0, off)) else JSONObject()
                        val targetPhone = if (json.optString("phone", "A").equals("B", ignoreCase = true)) phoneB else phoneA
                        val resp = when (path) {
                            "/fault" -> {
                                if (json.has("engineReady")) targetPhone.state.engineReady = json.getBoolean("engineReady")
                                if (json.has("thermalStatus")) targetPhone.state.thermalStatus = json.getString("thermalStatus")
                                if (json.has("downloadBps")) targetPhone.state.downloadBps = json.getLong("downloadBps")
                                if (json.has("connectedSeeders")) targetPhone.state.connectedSeeders = json.getInt("connectedSeeders")
                                if (json.has("activePeers")) targetPhone.state.activePeers = json.getInt("activePeers")
                                if (json.has("delayMs")) targetPhone.state.delayMs = json.getLong("delayMs")
                                if (json.has("holBlocked")) targetPhone.state.holBlocked = json.getBoolean("holBlocked")
                                JSONObject().put("ok", true)
                            }
                            "/pair-approve" -> {
                                val reqId = json.getString("requestId")
                                val dev = targetPhone.security.approvePendingRequest(reqId)
                                JSONObject().put("ok", dev != null)
                            }
                            "/stats" -> {
                                JSONObject()
                                    .put("dropCountA", phoneA.dropCount.get())
                                    .put("dropCountB", phoneB.dropCount.get())
                            }
                            "/stop-phone" -> {
                                targetPhone.stop()
                                JSONObject().put("ok", true)
                            }
                            "/shutdown" -> {
                                Thread {
                                    Thread.sleep(50L)
                                    shutdown()
                                }.start()
                                JSONObject().put("ok", true)
                            }
                            else -> JSONObject().put("ok", false).put("error", "unknown control route")
                        }
                        val respBytes = resp.toString().toByteArray(StandardCharsets.UTF_8)
                        val hdr = "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: ${respBytes.size}\r\nConnection: close\r\n\r\n"
                        val out = s.getOutputStream()
                        out.write(hdr.toByteArray(StandardCharsets.ISO_8859_1))
                        out.write(respBytes)
                        out.flush()
                    }
                } catch (_: Exception) {}
            }
        }, "E2eControl").apply { isDaemon = true; start() }

        val ready = JSONObject()
            .put("phoneA", JSONObject()
                .put("deviceId", phoneA.security.deviceId)
                .put("deviceName", phoneA.deviceName)
                .put("port", phoneA.gateway.actualPort)
                .put("udpPort", phoneA.udpPort))
            .put("phoneB", JSONObject()
                .put("deviceId", phoneB.security.deviceId)
                .put("deviceName", phoneB.deviceName)
                .put("port", phoneB.gateway.actualPort)
                .put("udpPort", phoneB.udpPort))
            .put("pinA", pinA)
            .put("pinB", pinB)
            .put("controlPort", controlSocket.localPort)
            .put("infoHash", TEST_HASH)
            .put("mediaSha256", mediaSha256)
            .put("mediaSize", payload.size)

        println(ready.toString())
        System.out.flush()

        // Exit cleanly if parent stdin closes
        Thread({
            try {
                while (System.`in`.read() != -1) {
                    // ignore
                }
            } catch (_: Exception) {}
            shutdown()
        }, "E2eStdinWatch").apply { isDaemon = true; start() }

        upstreamThread.join()
        controlThread.join()
    }

    private fun findFreeUdpPort(): Int {
        DatagramSocket(0).use { return it.localPort }
    }

    private fun sha256Hex(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        val sb = StringBuilder(digest.size * 2)
        for (b in digest) sb.append(String.format(Locale.US, "%02x", b))
        return sb.toString()
    }

    private fun buildMkvFixture(totalSize: Int): ByteArray {
        val seekHead = ebml(
            byteArrayOf(0x11, 0x4D, 0x9B.toByte(), 0x74),
            ebml(
                byteArrayOf(0x4D, 0xBB.toByte()),
                ebml(byteArrayOf(0x53, 0xAB.toByte()), byteArrayOf(0x1C, 0x53, 0xBB.toByte(), 0x6B))
            )
        )
        val infoEl = ebml(
            byteArrayOf(0x15, 0x49, 0xA9.toByte(), 0x66),
            ebml(byteArrayOf(0x2A, 0xD7.toByte(), 0xB1.toByte()), byteArrayOf(0x0F, 0x42, 0x40)) +
                ebml(byteArrayOf(0x44, 0x89.toByte()), ByteBuffer.allocate(8).putDouble(5400_000.0).array())
        )
        val videoEntry = ebml(
            byteArrayOf(0xAE.toByte()),
            ebml(byteArrayOf(0xD7.toByte()), byteArrayOf(1)) +
                ebml(byteArrayOf(0x83.toByte()), byteArrayOf(1)) +
                ebml(byteArrayOf(0x86.toByte()), "V_MPEGH/ISO/HEVC".toByteArray(StandardCharsets.UTF_8)) +
                ebml(
                    byteArrayOf(0xE0.toByte()),
                    ebml(byteArrayOf(0xB0.toByte()), byteArrayOf(0x0F, 0x00)) +
                        ebml(byteArrayOf(0xBA.toByte()), byteArrayOf(0x08, 0x70)) +
                        ebml(byteArrayOf(0x55, 0xB0.toByte()), ebml(byteArrayOf(0x55, 0xBA.toByte()), byteArrayOf(16)))
                )
        )
        val trueHd = trackEntry(2, 2, "A_TRUEHD", "eng", "TrueHD Atmos", 8)
        val eac3 = trackEntry(3, 2, "A_EAC3", "tur", "Turkish DD+", 6)
        val commentary = trackEntry(4, 2, "A_AAC", "eng", "Director Commentary", 2)
        val subtitle = trackEntry(5, 17, "S_TEXT/UTF8", "tur", "Turkish SRT", null)
        val tracksBody = ByteArrayOutputStream().apply {
            write(videoEntry); write(trueHd); write(eac3); write(commentary); write(subtitle)
        }.toByteArray()
        val tracksEl = ebml(byteArrayOf(0x16, 0x54, 0xAE.toByte(), 0x6B), tracksBody)
        val segBody = ByteArrayOutputStream().apply {
            write(seekHead); write(infoEl); write(tracksEl)
        }.toByteArray()
        val segEl = ebml(byteArrayOf(0x18, 0x53, 0x80.toByte(), 0x67), segBody)
        val ebmlHeader = ebml(
            byteArrayOf(0x1A, 0x45, 0xDF.toByte(), 0xA3.toByte()),
            ebml(byteArrayOf(0x42, 0x86.toByte()), byteArrayOf(1))
        )
        val result = ByteArray(totalSize)
        var pos = 0
        ebmlHeader.copyInto(result, pos); pos += ebmlHeader.size
        segEl.copyInto(result, pos); pos += segEl.size
        val pattern = "CC0-1.0 synthetic HDR10 MKV E2E payload ".toByteArray(StandardCharsets.UTF_8)
        while (pos < totalSize) {
            val n = minOf(pattern.size, totalSize - pos)
            pattern.copyInto(result, pos, 0, n)
            pos += n
        }
        return result
    }

    private fun trackEntry(num: Int, type: Int, codec: String, lang: String, name: String, channels: Int?): ByteArray {
        val b = ByteArrayOutputStream()
        b.write(ebml(byteArrayOf(0xD7.toByte()), byteArrayOf(num.toByte())))
        b.write(ebml(byteArrayOf(0x83.toByte()), byteArrayOf(type.toByte())))
        b.write(ebml(byteArrayOf(0x86.toByte()), codec.toByteArray(StandardCharsets.UTF_8)))
        b.write(ebml(byteArrayOf(0x22, 0xB5.toByte(), 0x9C.toByte()), lang.toByteArray(StandardCharsets.UTF_8)))
        b.write(ebml(byteArrayOf(0x53, 0x6E), name.toByteArray(StandardCharsets.UTF_8)))
        if (channels != null) {
            b.write(ebml(byteArrayOf(0xE1.toByte()), ebml(byteArrayOf(0x9F.toByte()), byteArrayOf(channels.toByte()))))
        }
        return ebml(byteArrayOf(0xAE.toByte()), b.toByteArray())
    }

    private fun ebml(id: ByteArray, content: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(id)
        val size = content.size
        if (size < 127) {
            out.write(byteArrayOf((0x80 or size).toByte()))
        } else {
            out.write(byteArrayOf((0x40 or ((size shr 8) and 0x3F)).toByte(), (size and 0xFF).toByte()))
        }
        out.write(content)
        return out.toByteArray()
    }
}
