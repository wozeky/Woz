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
