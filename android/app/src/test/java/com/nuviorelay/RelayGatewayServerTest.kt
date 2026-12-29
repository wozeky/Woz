package com.nuviorelay

import com.nuviorelay.core.DiagnosticsCollector
import com.nuviorelay.core.InMemorySecretStorage
import com.nuviorelay.core.SecurityManager
import com.nuviorelay.engine.CacheStat
import com.nuviorelay.engine.TorrentFileInfo
import com.nuviorelay.engine.TorrentStat
import com.nuviorelay.server.DiagnosticsProvider
import com.nuviorelay.server.EngineBackend
import com.nuviorelay.server.RelayGatewayServer
import com.nuviorelay.server.StatusProvider
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.BufferedReader
import java.io.ByteArrayOutputStream
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.ServerSocket
import java.net.SocketException
import java.net.URL
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicBoolean

class RelayGatewayServerTest {

    private lateinit var upstreamServer: MockRangeServer
    private lateinit var upstreamPayload: ByteArray
    private lateinit var securityManager: SecurityManager
    private lateinit var diagnostics: DiagnosticsCollector
    private lateinit var gateway: RelayGatewayServer

    private val testHash = "0123456789abcdef0123456789abcdef01234567"

    private class MockRangeServer(private val payload: ByteArray) {
        private val socket = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
        private val running = AtomicBoolean(true)
        val port: Int get() = socket.localPort

        fun start() {
            Thread({
                while (running.get()) {
                    val client = try {
                        socket.accept()
                    } catch (_: SocketException) {
                        break
                    }
                    Thread {
                        client.use { s ->
                            val reader = BufferedReader(InputStreamReader(s.getInputStream(), StandardCharsets.ISO_8859_1))
                            val reqLine = reader.readLine() ?: return@use
                            val method = reqLine.substringBefore(" ")
                            var rangeHeader: String? = null
                            while (true) {
                                val line = reader.readLine() ?: break
                                if (line.isEmpty()) break
                                if (line.startsWith("Range:", ignoreCase = true)) {
                                    rangeHeader = line.substringAfter(":").trim()
                                }
                            }
                            val out = s.getOutputStream()
                            if (rangeHeader != null && rangeHeader.startsWith("bytes=")) {
                                val spec = rangeHeader.removePrefix("bytes=").split("-", limit = 2)
                                val start = spec[0].toIntOrNull() ?: 0
                                val end = spec.getOrNull(1)?.toIntOrNull()?.coerceAtMost(payload.lastIndex)
                                    ?: payload.lastIndex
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
            }, "MockRangeServer").apply { isDaemon = true; start() }
        }

        fun stop() {
            running.set(false)
            try { socket.close() } catch (_: Exception) {}
        }
    }

    @Before
    fun setUp() {
        upstreamPayload = ByteArray(100_000) { i -> (i % 251).toByte() }
        upstreamServer = MockRangeServer(upstreamPayload)
        upstreamServer.start()

        securityManager = SecurityManager(InMemorySecretStorage())
        diagnostics = DiagnosticsCollector()

        val fakeBackend = object : EngineBackend {
            override fun isReady(): Boolean = true
            override fun addTorrent(link: String, title: String?): TorrentStat = makeStat()
            override fun getTorrentStat(hash: String): TorrentStat? = if (hash == testHash) makeStat() else null
            override fun dropTorrent(hash: String): Boolean = hash == testHash
            override fun getCacheStat(hash: String): CacheStat = CacheStat(1024L, 2048L)
            override fun preloadTorrent(hash: String, fileIdx: Int, fileName: String): Boolean = true
            override fun buildStreamUrl(hash: String, fileIdx: Int, fileName: String): String =
                "http://127.0.0.1:${upstreamServer.port}/stream/$fileName?link=$hash&index=$fileIdx&play"
        }

        gateway = RelayGatewayServer(
            port = 0,
            deviceNameProvider = { "Test Relay Phone" },
            securityManager = securityManager,
            engineBackend = fakeBackend,
            statusProvider = object : StatusProvider {
                override fun getStatusJson(activeStreams: Int, lanSpeedBps: Long): JSONObject =
                    JSONObject()
                        .put("deviceId", securityManager.deviceId)
                        .put("deviceName", "Test Relay Phone")
                        .put("engineReady", true)
                        .put("activeStreams", activeStreams)
                        .put("lanSpeedBps", lanSpeedBps)
            },
            diagnosticsProvider = object : DiagnosticsProvider {
                override fun getDiagnosticsJson(): JSONObject = JSONObject().put("logsCount", diagnostics.logs.value.size)
                override fun log(level: String, tag: String, message: String) {
                    diagnostics.log(level, tag, message)
                }
            },
            bindAddress = InetAddress.getByName("127.0.0.1")
        )
        gateway.start()
    }

    @After
    fun tearDown() {
        gateway.stop()
        upstreamServer.stop()
    }

    private fun makeStat() = TorrentStat(
        hash = testHash,
        title = "Sample Movie",
        stat = 3,
        statString = "Torrent working",
        downloadSpeedBps = 5_000_000L,
        uploadSpeedBps = 500_000L,
        connectedSeeders = 12,
        activePeers = 24,
        totalPeers = 80,
        preloadSize = 50_000L,
        preloadedBytes = 50_000L,
        torrentSize = upstreamPayload.size.toLong(),
        files = listOf(
            TorrentFileInfo(1, "Sample.Movie.2026.2160p.mkv", upstreamPayload.size.toLong()),
            TorrentFileInfo(2, "readme.txt", 120L)
        )
    )

    private fun baseUrl() = "http://127.0.0.1:${gateway.actualPort}"

    @Test
    fun pingReturnsDeviceMetadataWithoutAuth() {
        val resp = httpRequest("GET", "/api/v1/ping")
        assertEquals(200, resp.code)
        assertEquals("*", resp.headers["Access-Control-Allow-Origin"])
        val json = JSONObject(resp.bodyString())
        assertEquals(securityManager.deviceId, json.getString("deviceId"))
        assertEquals("Test Relay Phone", json.getString("deviceName"))
        assertEquals(1, json.getInt("protocolVersion"))
        assertEquals(2, json.getInt("apiRevision"))
        assertTrue(json.has("capabilities"))
        assertFalse(json.has("pairedDeviceFingerprints"))
        assertTrue(json.getBoolean("engineReady"))
    }

    @Test
    fun torrentStatIncludesHealthTelemetry() {
        val pin = securityManager.generatePin()
        val token = JSONObject(
            httpRequest(
                "POST",
                "/api/v1/pair/request",
                body = JSONObject().put("tvId", "tv-stat").put("tvName", "TV").put("pin", pin).toString()
            ).bodyString()
        ).getString("token")
        val statResp = httpRequest(
            "GET",
            "/api/v1/torrents/stat?hash=$testHash",
            headers = mapOf("X-Nuvio-Token" to token)
        )
        assertEquals(200, statResp.code)
        val json = JSONObject(statResp.bodyString())
        assertTrue(json.has("runwaySec"))
        assertTrue(json.has("predictedStallSec"))
        assertTrue(json.has("diagnosis"))
        assertTrue(json.has("upstreamWaitAvgMs"))
        assertTrue(json.has("downstreamWaitAvgMs"))
        assertTrue(json.has("ewmaFastDlBps"))
        assertTrue(json.has("mpcDlBps"))
    }

    @Test
    fun protectedRoutesRequireValidToken() {
        val resp = httpRequest("GET", "/api/v1/status")
        assertEquals(401, resp.code)
    }

    @Test
    fun pinPairPrepareRangeHeadAndDropFlow() {
        val pin = securityManager.generatePin()
        val pairResp = httpRequest(
            "POST",
            "/api/v1/pair/request",
            body = JSONObject()
                .put("tvId", "samsung-tv-1")
                .put("tvName", "Living Room OLED")
                .put("pin", pin)
                .toString()
        )
        assertEquals(200, pairResp.code)
        val pairJson = JSONObject(pairResp.bodyString())
        assertTrue(pairJson.getBoolean("paired"))
        val token = pairJson.getString("token")
        assertTrue(token.length >= 32)

        // Status succeeds with token
        val statusResp = httpRequest("GET", "/api/v1/status", headers = mapOf("X-Nuvio-Token" to token))
        assertEquals(200, statusResp.code)
        assertTrue(JSONObject(statusResp.bodyString()).getBoolean("engineReady"))

        // Prepare torrent
        val prepResp = httpRequest(
            "POST",
            "/api/v1/torrents/prepare",
            headers = mapOf("X-Nuvio-Token" to token),
            body = JSONObject().put("infoHash", testHash).put("preload", true).toString()
        )
        assertEquals(200, prepResp.code)
        val prepJson = JSONObject(prepResp.bodyString())
        assertEquals(0, prepJson.getInt("fileIdx"))
        assertEquals(1, prepJson.getInt("torrServerFileId"))
        assertEquals("Sample.Movie.2026.2160p.mkv", prepJson.getString("filename"))
        val streamPath = prepJson.getString("streamUrl")
        val streamToken = prepJson.getString("streamToken")

        // HTTP Range 206 Partial Content proxy
        val rangeResp = httpRequest("GET", streamPath, headers = mapOf("Range" to "bytes=100-1099"))
        assertEquals(206, rangeResp.code)
        assertEquals("bytes 100-1099/100000", rangeResp.headers["Content-Range"])
        assertEquals("video/x-matroska", rangeResp.headers["Content-Type"])
        assertEquals("bytes", rangeResp.headers["Accept-Ranges"])
        assertArrayEquals(upstreamPayload.copyOfRange(100, 1100), rangeResp.bodyBytes)

        // HEAD request
        val headResp = httpRequest("HEAD", streamPath)
        assertEquals(200, headResp.code)
        assertEquals("100000", headResp.headers["Content-Length"])
        assertEquals(0, headResp.bodyBytes.size)

        // Drop invalidates streamToken immediately
        val dropResp = httpRequest(
            "POST",
            "/api/v1/torrents/drop",
            headers = mapOf("X-Nuvio-Token" to token),
            body = JSONObject().put("hash", testHash).toString()
        )
        assertEquals(200, dropResp.code)
        assertEquals(1, JSONObject(dropResp.bodyString()).getInt("invalidatedTokens"))

        val afterDrop = httpRequest("GET", streamPath)
        assertEquals(401, afterDrop.code)

        // Verify no secrets leaked in logs
        val allLogs = diagnostics.logs.value.joinToString("\n") { it.message }
        assertFalse(allLogs.contains(token))
        assertFalse(allLogs.contains(streamToken))
    }

    @Test
    fun pendingPairApprovalFlowWorks() {
        val reqResp = httpRequest(
            "POST",
            "/api/v1/pair/request",
            body = JSONObject().put("tvId", "tv-pending").put("tvName", "Bedroom TV").toString()
        )
        assertEquals(200, reqResp.code)
        val reqJson = JSONObject(reqResp.bodyString())
        assertFalse(reqJson.getBoolean("paired"))
        assertTrue(reqJson.getBoolean("pending"))
        val requestId = reqJson.getString("requestId")

        val pendingPoll = httpRequest("GET", "/api/v1/pair/status?requestId=$requestId")
        assertEquals("pending", JSONObject(pendingPoll.bodyString()).getString("status"))

        securityManager.approvePendingRequest(requestId)

        val approvedPoll1 = JSONObject(httpRequest("GET", "/api/v1/pair/status?requestId=$requestId").bodyString())
        assertEquals("approved", approvedPoll1.getString("status"))
        assertTrue(approvedPoll1.getString("token").isNotBlank())

        // Token cleared after single pickup
        val approvedPoll2 = JSONObject(httpRequest("GET", "/api/v1/pair/status?requestId=$requestId").bodyString())
        assertEquals("approved", approvedPoll2.getString("status"))
        assertFalse(approvedPoll2.has("token"))
    }

    @Test
    fun speedtestStreamsDeterministicBytes() {
        val pin = securityManager.generatePin()
        val token = JSONObject(
            httpRequest(
                "POST",
                "/api/v1/pair/request",
                body = JSONObject().put("tvId", "tv-spd").put("tvName", "TV").put("pin", pin).toString()
            ).bodyString()
        ).getString("token")

        val pingResp = httpRequest("GET", "/api/v1/speedtest/ping", headers = mapOf("X-Nuvio-Token" to token))
        assertEquals(200, pingResp.code)
        assertTrue(JSONObject(pingResp.bodyString()).getBoolean("ok"))

        val spdResp = httpRequest(
            "GET",
            "/api/v1/speedtest?bytes=131072",
            headers = mapOf("X-Nuvio-Token" to token)
        )
        assertEquals(200, spdResp.code)
        assertEquals(131072, spdResp.bodyBytes.size)
        assertEquals(0.toByte(), spdResp.bodyBytes[0])
        assertEquals(1.toByte(), spdResp.bodyBytes[1])
    }

    @Test
    fun prepareReturns503MetadataTimeoutWhenFilesEmptyAndNoExplicitIndex() {
        val emptyHash = "1111111111111111111111111111111111111111"
        val sec = SecurityManager(InMemorySecretStorage())
        val gw = RelayGatewayServer(
            port = 0,
            deviceNameProvider = { "MetaPhone" },
            securityManager = sec,
            engineBackend = object : EngineBackend {
                override fun isReady() = true
                override fun addTorrent(link: String, title: String?) = TorrentStat(
                    hash = emptyHash, title = "Pending", stat = 2, statString = "Getting info",
                    downloadSpeedBps = 0L, uploadSpeedBps = 0L, connectedSeeders = 0,
                    activePeers = 1, totalPeers = 5, preloadSize = 0L, preloadedBytes = 0L,
                    torrentSize = 0L, files = emptyList()
                )
                override fun getTorrentStat(hash: String) = addTorrent("", null)
                override fun dropTorrent(hash: String) = true
                override fun getCacheStat(hash: String) = CacheStat(0L, 0L)
                override fun preloadTorrent(hash: String, fileIdx: Int, fileName: String) = false
                override fun buildStreamUrl(hash: String, fileIdx: Int, fileName: String) = ""
            },
            statusProvider = object : StatusProvider {
                override fun getStatusJson(activeStreams: Int, lanSpeedBps: Long) = JSONObject().put("engineReady", true)
            },
            diagnosticsProvider = object : DiagnosticsProvider {
                override fun getDiagnosticsJson() = JSONObject()
                override fun log(level: String, tag: String, message: String) {}
            },
            bindAddress = InetAddress.getByName("127.0.0.1"),
            metadataWaitTimeoutMs = 150L
        )
        gw.start()
        try {
            val base = "http://127.0.0.1:${gw.actualPort}"
            val pin = sec.generatePin()
            val token = JSONObject(
                httpRequest(
                    "POST", "$base/api/v1/pair/request",
                    body = JSONObject().put("tvId", "tv-meta").put("tvName", "TV").put("pin", pin).toString()
                ).bodyString()
            ).getString("token")
            val resp = httpRequest(
                "POST", "$base/api/v1/torrents/prepare",
                headers = mapOf("X-Nuvio-Token" to token),
                body = JSONObject().put("infoHash", emptyHash).put("preload", true).toString()
            )
            assertEquals(503, resp.code)
            assertEquals("2", resp.headers["Retry-After"])
            val json = JSONObject(resp.bodyString())
            assertEquals("METADATA_TIMEOUT", json.getString("code"))
            assertFalse(json.getBoolean("metadataReady"))
        } finally {
            gw.stop()
        }
    }

    @Test
    fun rangeTelemetryIsolatesHashesAndIgnoresSequentialAndHeadRequestsAsSeeks() {
        val hashB = "2222222222222222222222222222222222222222"
        val sec = SecurityManager(InMemorySecretStorage())
        val gw = RelayGatewayServer(
            port = 0,
            deviceNameProvider = { "TelemetryPhone" },
            securityManager = sec,
            engineBackend = object : EngineBackend {
                override fun isReady() = true
                override fun addTorrent(link: String, title: String?) = TorrentStat(
                    hash = if (link.contains(hashB)) hashB else testHash,
                    title = "Movie", stat = 3, statString = "Working",
                    downloadSpeedBps = 4_000_000L, uploadSpeedBps = 0L, connectedSeeders = 5,
                    activePeers = 10, totalPeers = 20, preloadSize = 10_000L, preloadedBytes = 10_000L,
                    torrentSize = upstreamPayload.size.toLong(),
                    files = listOf(
                        TorrentFileInfo(1, "small.mkv", 20_000L),
                        TorrentFileInfo(2, "large.mkv", upstreamPayload.size.toLong())
                    )
                )
                override fun getTorrentStat(hash: String) = addTorrent(hash, null)
                override fun dropTorrent(hash: String) = true
                override fun getCacheStat(hash: String) = CacheStat(1024L, 4096L, hasPieceMap = true)
                override fun preloadTorrent(hash: String, fileIdx: Int, fileName: String) = true
                override fun buildStreamUrl(hash: String, fileIdx: Int, fileName: String) =
                    "http://127.0.0.1:${upstreamServer.port}/stream/$fileName?link=$hash&index=$fileIdx&play"
            },
            statusProvider = object : StatusProvider {
                override fun getStatusJson(activeStreams: Int, lanSpeedBps: Long) = JSONObject().put("engineReady", true)
            },
            diagnosticsProvider = object : DiagnosticsProvider {
                override fun getDiagnosticsJson() = JSONObject()
                override fun log(level: String, tag: String, message: String) {}
            },
            bindAddress = InetAddress.getByName("127.0.0.1")
        )
        gw.start()
        try {
            val base = "http://127.0.0.1:${gw.actualPort}"
            val pin = sec.generatePin()
            val token = JSONObject(
                httpRequest(
                    "POST", "$base/api/v1/pair/request",
                    body = JSONObject().put("tvId", "tv-tel").put("tvName", "TV").put("pin", pin).toString()
                ).bodyString()
            ).getString("token")

            val prepA = JSONObject(
                httpRequest(
                    "POST", "$base/api/v1/torrents/prepare",
                    headers = mapOf("X-Nuvio-Token" to token),
                    body = JSONObject().put("infoHash", testHash).put("fileIdx", 0).put("preload", false).toString()
                ).bodyString()
            )
            val streamA = prepA.getString("streamUrl")

            assertEquals(prepA.getInt("torrServerFileId"), prepA.getInt("fileId"))
            // Sequential reads + HEAD must NOT count as seeks (Bug #23)
            assertEquals(200, httpRequest("HEAD", streamA).code)
            assertEquals(206, httpRequest("GET", streamA, headers = mapOf("Range" to "bytes=0-4095")).code)
            assertEquals(206, httpRequest("GET", streamA, headers = mapOf("Range" to "bytes=4096-8191")).code)

            val deadline = System.nanoTime() + 2_000_000_000L
            while (gw.trackedStreamCount() > 0 && System.nanoTime() < deadline) Thread.sleep(5)
            assertEquals(0, gw.trackedStreamCount())
            val statABeforeSeek = JSONObject(
                httpRequest("GET", "$base/api/v1/torrents/stat?hash=$testHash&fileId=1", headers = mapOf("X-Nuvio-Token" to token)).bodyString()
            )
            assertEquals(0, statABeforeSeek.getInt("seekCount"))
            assertEquals(1, statABeforeSeek.getInt("activeFileId"))
            assertTrue(statABeforeSeek.getInt("rangeRequestCount") >= 2)
            assertTrue(statABeforeSeek.getDouble("ttfbMs") >= 0.0)

            // Hash B must NOT inherit Hash A's range/TTFB telemetry (Bug #22)
            val statB = JSONObject(
                httpRequest("GET", "$base/api/v1/torrents/stat?hash=$hashB&fileId=2", headers = mapOf("X-Nuvio-Token" to token)).bodyString()
            )
            assertEquals(0, statB.getInt("rangeRequestCount"))
            assertEquals(0.0, statB.getDouble("ttfbMs"), 0.001)
            assertEquals(2, statB.getInt("activeFileId"))
        } finally {
            gw.stop()
        }
    }

    @Test
    fun pingDoesNotTriggerStreamActivityCallback() {
        val sec = SecurityManager(InMemorySecretStorage())
        val activityCount = java.util.concurrent.atomic.AtomicInteger(0)
        val gw = RelayGatewayServer(
            port = 0,
            deviceNameProvider = { "IdlePhone" },
            securityManager = sec,
            engineBackend = object : EngineBackend {
                override fun isReady() = true
                override fun addTorrent(link: String, title: String?) = null
                override fun getTorrentStat(hash: String) = null
                override fun dropTorrent(hash: String) = true
                override fun getCacheStat(hash: String) = null
                override fun preloadTorrent(hash: String, fileIdx: Int, fileName: String) = true
                override fun buildStreamUrl(hash: String, fileIdx: Int, fileName: String) = ""
            },
            statusProvider = object : StatusProvider {
                override fun getStatusJson(activeStreams: Int, lanSpeedBps: Long) = JSONObject().put("engineReady", true)
            },
            diagnosticsProvider = object : DiagnosticsProvider {
                override fun getDiagnosticsJson() = JSONObject()
                override fun log(level: String, tag: String, message: String) {}
            },
            bindAddress = InetAddress.getByName("127.0.0.1"),
            onStreamActivity = { activityCount.incrementAndGet() }
        )
        gw.start()
        try {
            val base = "http://127.0.0.1:${gw.actualPort}"
            assertEquals(200, httpRequest("GET", "$base/api/v1/ping").code)
            assertEquals(0, activityCount.get())
        } finally {
            gw.stop()
        }
    }

    @Test
    fun probeCacheIsolatesFilesOnSameHashAndClearsOnDrop() {
        val requestedIndices = java.util.Collections.synchronizedList(mutableListOf<Int>())
        val mkv1 = buildMinimalMkvProbePayload(codecId = "A_EAC3", channels = 6)
        val mkv2 = buildMinimalMkvProbePayload(codecId = "A_TRUEHD", channels = 8)
        val server = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
        val running = AtomicBoolean(true)
        Thread({
            while (running.get()) {
                val client = try { server.accept() } catch (_: SocketException) { break }
                Thread {
                    client.use { s ->
                        val reader = BufferedReader(InputStreamReader(s.getInputStream(), StandardCharsets.ISO_8859_1))
                        val reqLine = reader.readLine() ?: return@use
                        val path = reqLine.substringAfter(" ").substringBefore(" ")
                        while (true) {
                            val line = reader.readLine() ?: break
                            if (line.isEmpty()) break
                        }
                        val bytes = if (path.contains("index=2")) mkv2 else mkv1
                        val out = s.getOutputStream()
                        val hdr = "HTTP/1.1 206 Partial Content\r\n" +
                            "Content-Type: video/x-matroska\r\n" +
                            "Accept-Ranges: bytes\r\n" +
                            "Content-Range: bytes 0-${bytes.lastIndex}/${bytes.size}\r\n" +
                            "Content-Length: ${bytes.size}\r\n" +
                            "Connection: close\r\n\r\n"
                        out.write(hdr.toByteArray(StandardCharsets.ISO_8859_1))
                        out.write(bytes)
                        out.flush()
                    }
                }.apply { isDaemon = true; start() }
            }
        }, "ProbeMockServer").apply { isDaemon = true; start() }

        val sec = SecurityManager(InMemorySecretStorage())
        val gw = RelayGatewayServer(
            port = 0,
            deviceNameProvider = { "ProbePhone" },
            securityManager = sec,
            engineBackend = object : EngineBackend {
                override fun isReady() = true
                override fun addTorrent(link: String, title: String?) = TorrentStat(
                    hash = testHash, title = "Series", stat = 3, statString = "Working",
                    downloadSpeedBps = 2_000_000L, uploadSpeedBps = 0L, connectedSeeders = 5,
                    activePeers = 10, totalPeers = 20, preloadSize = 500_000L, preloadedBytes = 500_000L,
                    torrentSize = 100_000L,
                    files = listOf(
                        TorrentFileInfo(1, "Season 1/S01E01.mkv", 50_000L),
                        TorrentFileInfo(2, "Season 1/S01E02.mkv", 50_000L)
                    )
                )
                override fun getTorrentStat(hash: String) = addTorrent(hash, null)
                override fun dropTorrent(hash: String) = true
                override fun getCacheStat(hash: String) = CacheStat(1024L, 4096L, hasPieceMap = true)
                override fun preloadTorrent(hash: String, fileIdx: Int, fileName: String) = true
                override fun buildStreamUrl(hash: String, fileIdx: Int, fileName: String): String {
                    requestedIndices.add(fileIdx)
                    return "http://127.0.0.1:${server.localPort}/stream/$fileName?link=$hash&index=$fileIdx&play"
                }
            },
            statusProvider = object : StatusProvider {
                override fun getStatusJson(activeStreams: Int, lanSpeedBps: Long) = JSONObject().put("engineReady", true)
            },
            diagnosticsProvider = object : DiagnosticsProvider {
                override fun getDiagnosticsJson() = JSONObject()
                override fun log(level: String, tag: String, message: String) {}
            },
            bindAddress = InetAddress.getByName("127.0.0.1")
        )
        gw.start()
        try {
            val base = "http://127.0.0.1:${gw.actualPort}"
            val pin = sec.generatePin()
            val token = JSONObject(
                httpRequest(
                    "POST", "$base/api/v1/pair/request",
                    body = JSONObject().put("tvId", "tv-probe").put("tvName", "TV").put("pin", pin).toString()
                ).bodyString()
            ).getString("token")

            val prep1 = JSONObject(
                httpRequest(
                    "POST", "$base/api/v1/torrents/prepare",
                    headers = mapOf("X-Nuvio-Token" to token),
                    body = JSONObject().put("infoHash", testHash).put("fileIdx", 0).put("preload", false).toString()
                ).bodyString()
            )
            assertEquals("A_EAC3", prep1.getJSONObject("audioProbe").getJSONArray("audioTracks").getJSONObject(0).getString("codecId"))

            // Second episode on the SAME infoHash must NOT reuse episode 1's cached probe
            val prep2 = JSONObject(
                httpRequest(
                    "POST", "$base/api/v1/torrents/prepare",
                    headers = mapOf("X-Nuvio-Token" to token),
                    body = JSONObject().put("infoHash", testHash).put("fileIdx", 1).put("preload", false).toString()
                ).bodyString()
            )
            assertEquals("A_TRUEHD", prep2.getJSONObject("audioProbe").getJSONArray("audioTracks").getJSONObject(0).getString("codecId"))
            assertTrue(gw.getCachedProbe(testHash, 1) != null)
            assertTrue(gw.getCachedProbe(testHash, 2) != null)

            httpRequest(
                "POST", "$base/api/v1/torrents/drop",
                headers = mapOf("X-Nuvio-Token" to token),
                body = JSONObject().put("hash", testHash).toString()
            )
            assertEquals(null, gw.getCachedProbe(testHash, 1))
            assertEquals(null, gw.getCachedProbe(testHash, 2))
        } finally {
            gw.stop()
            running.set(false)
            try { server.close() } catch (_: Exception) {}
        }
    }

    @Test
    fun rangeTelemetryTrackerIgnoresStaleRequestSeqUpdatesAfterSeek() {
        val tracker = com.nuviorelay.server.RangeTelemetryTracker()
        val h = "3333333333333333333333333333333333333333"
        val (s1, seq1) = tracker.recordRangeRequest(h, fileId = 1, rangeHeader = "bytes=0-", isHead = false)
        assertEquals(0L, s1)
        tracker.recordBytesDelivered(h, fileId = 1, requestSeq = seq1, startByte = 0L, bytesDelivered = 4L * 1024L * 1024L)

        // Sequential open-ended continuation must NOT count as a seek
        val (s2, seq2) = tracker.recordRangeRequest(h, fileId = 1, rangeHeader = "bytes=${4L * 1024L * 1024L}-", isHead = false)
        assertEquals(4L * 1024L * 1024L, s2)
        assertEquals(0L, tracker.snapshot(h).seekCount)

        // Genuine jump forward counts as 1 seek
        val (s3, seq3) = tracker.recordRangeRequest(h, fileId = 1, rangeHeader = "bytes=20000000-", isHead = false)
        assertEquals(20_000_000L, s3)
        assertEquals(1L, tracker.snapshot(h).seekCount)

        // Late bytes from superseded seq2 must NOT rewind expectedNextByteByFile
        tracker.recordBytesDelivered(h, fileId = 1, requestSeq = seq2, startByte = 4L * 1024L * 1024L, bytesDelivered = 1024L)
        tracker.recordBytesDelivered(h, fileId = 1, requestSeq = seq3, startByte = 20_000_000L, bytesDelivered = 1_000_000L)
        tracker.recordRangeRequest(h, fileId = 1, rangeHeader = "bytes=21000000-", isHead = false)
        assertEquals(1L, tracker.snapshot(h).seekCount)
    }

    @Test
    fun rangeMetricsAreScopedToFileWithinSeason() {
        val t = com.nuviorelay.server.RangeTelemetryTracker()
        t.recordRangeRequest("season", 1, "bytes=0-99")
        t.recordTtfb("season", 135, 1)
        t.recordAbortedStream("season", 1)
        t.recordRangeRequest("season", 2, "bytes=0-99")
        assertEquals(135L, t.snapshot("season", 1).ttfbMs)
        assertEquals(0L, t.snapshot("season", 2).ttfbMs)
        assertEquals(0L, t.snapshot("season", 2).abortedStreamCount)
        t.clearHash("season")
        assertEquals(0L, t.snapshot("season", 1).rangeRequestCount)
        assertEquals(0L, t.snapshot("season", 2).rangeRequestCount)
    }

    @Test
    fun prewarmRangeIsBoundedAndRejectsUnknownPlaybackPosition() {
        val size = 64L * 1024 * 1024 * 1024
        val mib = 1024L * 1024
        for (fraction in listOf(-1.0, 0.0, 1.0, Double.NaN, Double.POSITIVE_INFINITY)) {
            assertTrue(RelayGatewayServer.prewarmRange(size, fraction) == null)
        }
        assertTrue(RelayGatewayServer.prewarmRange(0, 0.5) == null)
        val window = requireNotNull(RelayGatewayServer.prewarmRange(size, 0.5))
        assertEquals(size / 2 - mib, window.first)
        assertEquals(4 * mib, window.last - window.first + 1)
        assertEquals(size - 1, RelayGatewayServer.prewarmRange(size, 0.9999999)?.last)
    }

    private fun buildMinimalMkvProbePayload(codecId: String, channels: Int): ByteArray {
        fun elem(id: ByteArray, body: ByteArray): ByteArray {
            val out = ByteArrayOutputStream()
            out.write(id)
            val len = body.size
            when {
                len < 0x7F -> out.write(byteArrayOf((0x80 or len).toByte()))
                len < 0x3FFF -> out.write(byteArrayOf((0x40 or (len shr 8)).toByte(), (len and 0xFF).toByte()))
                else -> out.write(byteArrayOf((0x20 or (len shr 16)).toByte(), ((len shr 8) and 0xFF).toByte(), (len and 0xFF).toByte()))
            }
            out.write(body)
            return out.toByteArray()
        }
        val audio = elem(byteArrayOf(0x9F.toByte()), byteArrayOf(channels.toByte()))
        val trackEntry = elem(byteArrayOf(0xAE.toByte()),
            elem(byteArrayOf(0x83.toByte()), byteArrayOf(2)) +
                elem(byteArrayOf(0x86.toByte()), codecId.toByteArray(StandardCharsets.US_ASCII)) +
                elem(byteArrayOf(0xE1.toByte()), audio)
        )
        val tracks = elem(byteArrayOf(0x16, 0x54, 0xAE.toByte(), 0x6B), trackEntry)
        val ebmlHeader = elem(byteArrayOf(0x1A, 0x45, 0xDF.toByte(), 0xA3.toByte()), elem(byteArrayOf(0x42, 0x82.toByte()), "matroska".toByteArray(StandardCharsets.US_ASCII)))
        val segment = byteArrayOf(0x18, 0x53, 0x80.toByte(), 0x67, 0x01, 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte())
        return ebmlHeader + segment + tracks
    }

    private data class Resp(val code: Int, val headers: Map<String, String>, val bodyBytes: ByteArray) {
        fun bodyString() = String(bodyBytes, StandardCharsets.UTF_8)
    }

    private fun httpRequest(
        method: String,
        path: String,
        headers: Map<String, String> = emptyMap(),
        body: String? = null
    ): Resp {
        val targetUrl = if (path.startsWith("http://") || path.startsWith("https://")) path else "${baseUrl()}$path"
        val conn = (URL(targetUrl).openConnection() as HttpURLConnection).apply {
            requestMethod = method
            connectTimeout = 5_000
            readTimeout = 5_000
            useCaches = false
            headers.forEach { (k, v) -> setRequestProperty(k, v) }
            if (body != null) {
                doOutput = true
                setRequestProperty("Content-Type", "application/json")
                outputStream.use { it.write(body.toByteArray(StandardCharsets.UTF_8)) }
            }
        }
        return try {
            val code = conn.responseCode
            val stream = if (code in 200..399) conn.inputStream else conn.errorStream
            val bytes = if (method == "HEAD" || stream == null) {
                ByteArray(0)
            } else {
                stream.use { input ->
                    val out = ByteArrayOutputStream()
                    val buf = ByteArray(8192)
                    while (true) {
                        val read = input.read(buf)
                        if (read <= 0) break
                        out.write(buf, 0, read)
                    }
                    out.toByteArray()
                }
            }
            val headerMap = mutableMapOf<String, String>()
            conn.headerFields.forEach { (k, v) ->
                if (k != null && v.isNotEmpty()) {
                    headerMap[k] = v.joinToString(",")
                }
            }
            Resp(code, headerMap, bytes)
        } finally {
            conn.disconnect()
        }
    }
}
