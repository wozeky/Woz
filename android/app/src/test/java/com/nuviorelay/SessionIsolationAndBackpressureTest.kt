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
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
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
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class SessionIsolationAndBackpressureTest {

    private val hash = "abcdef0123456789abcdef0123456789abcdef01"

    private fun startRangeServer(payload: ByteArray): Pair<ServerSocket, Int> {
        val ss = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
        val t = Thread({
            while (!ss.isClosed) {
                val c = try { ss.accept() } catch (_: SocketException) { break }
                Thread {
                    c.use { s ->
                        val r = BufferedReader(InputStreamReader(s.getInputStream(), StandardCharsets.ISO_8859_1))
                        r.readLine() ?: return@use
                        var range: String? = null
                        while (true) {
                            val line = r.readLine() ?: break
                            if (line.isEmpty()) break
                            if (line.startsWith("Range:", ignoreCase = true)) range = line.substringAfter(":").trim()
                        }
                        val out = s.getOutputStream()
                        val start = range?.removePrefix("bytes=")?.substringBefore("-")?.toIntOrNull() ?: 0
                        val end = range?.substringAfter("-")?.toIntOrNull()?.coerceAtMost(payload.lastIndex) ?: payload.lastIndex
                        val len = (end - start + 1).coerceAtLeast(0)
                        val hdr = "HTTP/1.1 206 Partial Content\r\nContent-Type: video/x-matroska\r\nAccept-Ranges: bytes\r\nContent-Range: bytes $start-$end/${payload.size}\r\nContent-Length: $len\r\nConnection: close\r\n\r\n"
                        out.write(hdr.toByteArray(StandardCharsets.ISO_8859_1))
                        out.write(payload, start, len)
                        out.flush()
                    }
                }.apply { isDaemon = true; start() }
            }
        }, "TestUpstream").apply { isDaemon = true; start() }
        return ss to ss.localPort
    }

    private fun req(baseUrl: String, method: String, path: String, headers: Map<String, String> = emptyMap(), body: String? = null): Triple<Int, Map<String, String>, String> {
        val target = if (path.startsWith("http://") || path.startsWith("https://")) path else "$baseUrl$path"
        val conn = (URL(target).openConnection() as HttpURLConnection).apply {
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
            val s = if (code in 200..399) conn.inputStream else conn.errorStream
            val text = s?.use { inp ->
                val out = ByteArrayOutputStream()
                val buf = ByteArray(4096)
                while (true) {
                    val n = inp.read(buf)
                    if (n <= 0) break
                    out.write(buf, 0, n)
                }
                out.toString("UTF-8")
            }.orEmpty()
            val hdrs = mutableMapOf<String, String>()
            conn.headerFields.forEach { (k, v) -> if (k != null && v.isNotEmpty()) hdrs[k] = v.joinToString(",") }
            Triple(code, hdrs, text)
        } finally {
            conn.disconnect()
        }
    }

    @Test
    fun twoTvsSharingHashDropEngineOnlyWhenLastSessionLeaves() {
        val payload = ByteArray(16_384) { (it % 251).toByte() }
        val (upstream, upPort) = startRangeServer(payload)
        val dropCalls = AtomicInteger(0)
        val sec = SecurityManager(InMemorySecretStorage())
        val diag = DiagnosticsCollector()
        val backend = object : EngineBackend {
            override fun isReady() = true
            override fun addTorrent(link: String, title: String?) = TorrentStat(
                hash = hash,
                title = "Movie",
                stat = 3,
                statString = "Working",
                downloadSpeedBps = 1_000_000L,
                uploadSpeedBps = 0L,
                connectedSeeders = 5,
                activePeers = 10,
                totalPeers = 20,
                preloadSize = 1000L,
                preloadedBytes = 1000L,
                torrentSize = payload.size.toLong(),
                files = listOf(TorrentFileInfo(1, "movie.mkv", payload.size.toLong()))
            )
            override fun getTorrentStat(hash: String) = addTorrent("", null)
            override fun dropTorrent(hash: String): Boolean {
                dropCalls.incrementAndGet()
                return true
            }
            override fun getCacheStat(hash: String) = CacheStat(1024L, 4096L)
            override fun preloadTorrent(hash: String, fileIdx: Int, fileName: String) = true
            override fun buildStreamUrl(hash: String, fileIdx: Int, fileName: String) = "http://127.0.0.1:$upPort/stream"
        }
        val gw = RelayGatewayServer(
            port = 0,
            deviceNameProvider = { "Relay" },
            securityManager = sec,
            engineBackend = backend,
            statusProvider = object : StatusProvider { override fun getStatusJson(activeStreams: Int, lanSpeedBps: Long) = JSONObject().put("engineReady", true) },
            diagnosticsProvider = object : DiagnosticsProvider {
                override fun getDiagnosticsJson() = JSONObject()
                override fun log(level: String, tag: String, message: String) { diag.log(level, tag, message) }
            },
            bindAddress = InetAddress.getByName("127.0.0.1")
        )
        gw.start()
        try {
            val base = "http://127.0.0.1:${gw.actualPort}"
            val pin1 = sec.generatePin()
            val tok1 = JSONObject(req(base, "POST", "/api/v1/pair/request", body = JSONObject().put("tvId", "tv-1").put("tvName", "Living").put("pin", pin1).toString()).third).getString("token")
            val pin2 = sec.generatePin()
            val tok2 = JSONObject(req(base, "POST", "/api/v1/pair/request", body = JSONObject().put("tvId", "tv-2").put("tvName", "Bedroom").put("pin", pin2).toString()).third).getString("token")

            val prep1 = JSONObject(req(base, "POST", "/api/v1/torrents/prepare", mapOf("X-Nuvio-Token" to tok1), JSONObject().put("infoHash", hash).put("sessionId", "s-tv1").put("preload", false).toString()).third)
            val prep2 = JSONObject(req(base, "POST", "/api/v1/torrents/prepare", mapOf("X-Nuvio-Token" to tok2), JSONObject().put("infoHash", hash).put("sessionId", "s-tv2").put("preload", false).toString()).third)

            // TV 1 drops -> engine must remain active for TV 2
            val drop1 = JSONObject(req(base, "POST", "/api/v1/torrents/drop", mapOf("X-Nuvio-Token" to tok1), JSONObject().put("hash", hash).put("sessionId", "s-tv1").toString()).third)
            assertFalse(drop1.getBoolean("engineDropped"))
            assertEquals(1, drop1.getInt("remainingSessions"))
            assertEquals(0, dropCalls.get())

            // TV 2 stream must still return 206
            val stream2 = req(base, "GET", prep2.getString("streamUrl"), mapOf("Range" to "bytes=0-127"))
            assertEquals(206, stream2.first)
            // TV 1 stream is revoked
            assertEquals(401, req(base, "GET", prep1.getString("streamUrl")).first)

            // TV 2 drops -> now engine torrent drops
            val drop2 = JSONObject(req(base, "POST", "/api/v1/torrents/drop", mapOf("X-Nuvio-Token" to tok2), JSONObject().put("hash", hash).put("sessionId", "s-tv2").toString()).third)
            assertTrue(drop2.getBoolean("engineDropped"))
            assertEquals(0, drop2.getInt("remainingSessions"))
            assertEquals(1, dropCalls.get())
        } finally {
            gw.stop()
            upstream.close()
        }
    }

    @Test
    fun sameTvRePrepareSupersedesOldSessionAndAllowsCleanDrop() {
        val payload = ByteArray(16_384) { (it % 251).toByte() }
        val (upstream, upPort) = startRangeServer(payload)
        val dropCalls = AtomicInteger(0)
        val sec = SecurityManager(InMemorySecretStorage())
        val backend = object : EngineBackend {
            override fun isReady() = true
            override fun addTorrent(link: String, title: String?) = TorrentStat(
                hash = hash, title = "Movie", stat = 3, statString = "Working",
                downloadSpeedBps = 1_000_000L, uploadSpeedBps = 0L, connectedSeeders = 5,
                activePeers = 10, totalPeers = 20, preloadSize = 1000L, preloadedBytes = 1000L,
                torrentSize = payload.size.toLong(),
                files = listOf(TorrentFileInfo(1, "movie.mkv", payload.size.toLong()))
            )
            override fun getTorrentStat(hash: String) = addTorrent("", null)
            override fun dropTorrent(hash: String): Boolean {
                dropCalls.incrementAndGet()
                return true
            }
            override fun getCacheStat(hash: String) = CacheStat(1024L, 4096L)
            override fun preloadTorrent(hash: String, fileIdx: Int, fileName: String) = true
            override fun buildStreamUrl(hash: String, fileIdx: Int, fileName: String) = "http://127.0.0.1:$upPort/stream"
        }
        val gw = RelayGatewayServer(
            port = 0,
            deviceNameProvider = { "Relay" },
            securityManager = sec,
            engineBackend = backend,
            statusProvider = object : StatusProvider { override fun getStatusJson(activeStreams: Int, lanSpeedBps: Long) = JSONObject().put("engineReady", true) },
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
            val tok = JSONObject(req(base, "POST", "/api/v1/pair/request", body = JSONObject().put("tvId", "tv-same").put("tvName", "Living").put("pin", pin).toString()).third).getString("token")

            val prepOld = JSONObject(req(base, "POST", "/api/v1/torrents/prepare", mapOf("X-Nuvio-Token" to tok), JSONObject().put("infoHash", hash).put("sessionId", "s-old").put("preload", false).toString()).third)
            val prepNew = JSONObject(req(base, "POST", "/api/v1/torrents/prepare", mapOf("X-Nuvio-Token" to tok), JSONObject().put("infoHash", hash).put("sessionId", "s-new").put("preload", false).toString()).third)

            // Old token for same TV+hash must be revoked immediately
            assertEquals(401, req(base, "GET", prepOld.getString("streamUrl")).first)
            assertEquals(206, req(base, "GET", prepNew.getString("streamUrl"), mapOf("Range" to "bytes=0-63")).first)

            // Dropping the current session must drop the torrent cleanly (no stale orphan session left)
            val drop = JSONObject(req(base, "POST", "/api/v1/torrents/drop", mapOf("X-Nuvio-Token" to tok), JSONObject().put("hash", hash).put("sessionId", "s-new").toString()).third)
            assertTrue(drop.getBoolean("engineDropped"))
            assertEquals(0, drop.getInt("remainingSessions"))
            assertEquals(1, dropCalls.get())
        } finally {
            gw.stop()
            upstream.close()
        }
    }

    @Test
    fun saturatedControlPoolReturns503WithRetryAfter() {
        val blocker = CountDownLatch(1)
        val entered = CountDownLatch(1)
        val sec = SecurityManager(InMemorySecretStorage())
        val backend = object : EngineBackend {
            override fun isReady() = true
            override fun addTorrent(link: String, title: String?) = null
            override fun getTorrentStat(hash: String) = null
            override fun dropTorrent(hash: String) = true
            override fun getCacheStat(hash: String) = null
            override fun preloadTorrent(hash: String, fileIdx: Int, fileName: String) = true
            override fun buildStreamUrl(hash: String, fileIdx: Int, fileName: String) = ""
        }
        val gw = RelayGatewayServer(
            port = 0,
            deviceNameProvider = { "BusyPhone" },
            securityManager = sec,
            engineBackend = backend,
            statusProvider = object : StatusProvider {
                override fun getStatusJson(activeStreams: Int, lanSpeedBps: Long): JSONObject {
                    entered.countDown()
                    blocker.await(5, TimeUnit.SECONDS)
                    return JSONObject().put("ok", true)
                }
            },
            diagnosticsProvider = object : DiagnosticsProvider {
                override fun getDiagnosticsJson() = JSONObject()
                override fun log(level: String, tag: String, message: String) {}
            },
            bindAddress = InetAddress.getByName("127.0.0.1"),
            maxControlThreads = 1,
            maxControlQueue = 1
        )
        gw.start()
        try {
            val base = "http://127.0.0.1:${gw.actualPort}"
            val pin = sec.generatePin()
            val tok = JSONObject(req(base, "POST", "/api/v1/pair/request", body = JSONObject().put("tvId", "tv-bp").put("tvName", "TV").put("pin", pin).toString()).third).getString("token")

            val saw503 = AtomicBoolean(false)
            val workers = (1..6).map {
                Thread {
                    try {
                        val (code, hdrs, _) = req(base, "GET", "/api/v1/status", mapOf("X-Nuvio-Token" to tok))
                        if (code == 503 && hdrs["Retry-After"] == "1") {
                            saw503.set(true)
                        }
                    } catch (_: Exception) {}
                }.apply { start() }
            }
            entered.await(2, TimeUnit.SECONDS)
            Thread.sleep(300L)
            blocker.countDown()
            workers.forEach { it.join(5_000L) }
            assertTrue("Expected at least one 503 Retry-After: 1 response under saturation", saw503.get())
        } finally {
            blocker.countDown()
            gw.stop()
        }
    }

    @Test
    fun streamPoolServesMoreThanTwoConcurrentStreamsWithoutQueueStarvation() {
        val allEntered = CountDownLatch(5)
        val release = CountDownLatch(1)
        val upstream = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
        val upPort = upstream.localPort
        Thread({
            while (!upstream.isClosed) {
                val c = try { upstream.accept() } catch (_: SocketException) { break }
                Thread {
                    c.use { s ->
                        val r = BufferedReader(InputStreamReader(s.getInputStream(), StandardCharsets.ISO_8859_1))
                        r.readLine() ?: return@use
                        while (true) {
                            val line = r.readLine() ?: break
                            if (line.isEmpty()) break
                        }
                        allEntered.countDown()
                        release.await(5, TimeUnit.SECONDS)
                        val body = "hello-hdr-stream".toByteArray(StandardCharsets.UTF_8)
                        val hdr = "HTTP/1.1 200 OK\r\nContent-Type: video/x-matroska\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n"
                        s.getOutputStream().write(hdr.toByteArray(StandardCharsets.ISO_8859_1))
                        s.getOutputStream().write(body)
                        s.getOutputStream().flush()
                    }
                }.apply { isDaemon = true; start() }
            }
        }, "ConcurrentUpstream").apply { isDaemon = true; start() }

        val sec = SecurityManager(InMemorySecretStorage())
        val backend = object : EngineBackend {
            override fun isReady() = true
            override fun addTorrent(link: String, title: String?) = TorrentStat(
                hash = hash,
                title = "4K HDR Movie",
                stat = 3,
                statString = "Working",
                downloadSpeedBps = 2_000_000L,
                uploadSpeedBps = 0L,
                connectedSeeders = 10,
                activePeers = 15,
                totalPeers = 25,
                preloadSize = 1000L,
                preloadedBytes = 1000L,
                torrentSize = 16L,
                files = listOf(TorrentFileInfo(1, "movie.2160p.HDR10.mkv", 16L))
            )
            override fun getTorrentStat(hash: String) = addTorrent("", null)
            override fun dropTorrent(hash: String) = true
            override fun getCacheStat(hash: String) = CacheStat(1024L, 4096L)
            override fun preloadTorrent(hash: String, fileIdx: Int, fileName: String) = true
            override fun buildStreamUrl(hash: String, fileIdx: Int, fileName: String) = "http://127.0.0.1:$upPort/stream"
        }
        val gw = RelayGatewayServer(
            port = 0,
            deviceNameProvider = { "Relay" },
            securityManager = sec,
            engineBackend = backend,
            statusProvider = object : StatusProvider { override fun getStatusJson(activeStreams: Int, lanSpeedBps: Long) = JSONObject().put("engineReady", true) },
            diagnosticsProvider = object : DiagnosticsProvider {
                override fun getDiagnosticsJson() = JSONObject()
                override fun log(level: String, tag: String, message: String) {}
            },
            bindAddress = InetAddress.getByName("127.0.0.1"),
            maxStreamThreads = 6,
            maxStreamQueue = 6
        )
        gw.start()
        try {
            val base = "http://127.0.0.1:${gw.actualPort}"
            val pin = sec.generatePin()
            val tok = JSONObject(req(base, "POST", "/api/v1/pair/request", body = JSONObject().put("tvId", "tv-hdr").put("tvName", "TV").put("pin", pin).toString()).third).getString("token")
            val prep = JSONObject(req(base, "POST", "/api/v1/torrents/prepare", mapOf("X-Nuvio-Token" to tok), JSONObject().put("infoHash", hash).put("preload", false).toString()).third)
            val streamPath = prep.getString("streamUrl")

            val okCount = AtomicInteger(0)
            val threads = (1..5).map {
                Thread {
                    val (code, _, body) = req(base, "GET", streamPath)
                    if (code == 200 && body == "hello-hdr-stream") okCount.incrementAndGet()
                }.apply { start() }
            }
            val concurrent = allEntered.await(3, TimeUnit.SECONDS)
            release.countDown()
            threads.forEach { it.join(5_000L) }
            assertTrue("All 5 concurrent streams must enter upstream without core-pool queue deadlock", concurrent)
            assertEquals(5, okCount.get())
        } finally {
            release.countDown()
            gw.stop()
            upstream.close()
        }
    }

    @Test
    fun dropTorrentImmediatelyClosesActiveStreamForSession() {
        val streamStarted = CountDownLatch(1)
        val releaseUpstream = CountDownLatch(1)
        val upstream = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
        val upPort = upstream.localPort
        Thread({
            while (!upstream.isClosed) {
                val c = try { upstream.accept() } catch (_: SocketException) { break }
                Thread {
                    c.use { s ->
                        val r = BufferedReader(InputStreamReader(s.getInputStream(), StandardCharsets.ISO_8859_1))
                        r.readLine() ?: return@use
                        while (true) {
                            val line = r.readLine() ?: break
                            if (line.isEmpty()) break
                        }
                        val hdr = "HTTP/1.1 200 OK\r\nContent-Type: video/x-matroska\r\nContent-Length: 1048576\r\nConnection: close\r\n\r\n"
                        s.getOutputStream().write(hdr.toByteArray(StandardCharsets.ISO_8859_1))
                        s.getOutputStream().write(ByteArray(1024) { 7 })
                        s.getOutputStream().flush()
                        streamStarted.countDown()
                        releaseUpstream.await(10, TimeUnit.SECONDS)
                    }
                }.apply { isDaemon = true; start() }
            }
        }, "HangingUpstream").apply { isDaemon = true; start() }

        val sec = SecurityManager(InMemorySecretStorage())
        val backend = object : EngineBackend {
            override fun isReady() = true
            override fun addTorrent(link: String, title: String?) = TorrentStat(
                hash = hash,
                title = "Long Stream",
                stat = 3,
                statString = "Working",
                downloadSpeedBps = 1_000_000L,
                uploadSpeedBps = 0L,
                connectedSeeders = 2,
                activePeers = 4,
                totalPeers = 5,
                preloadSize = 1024L,
                preloadedBytes = 1024L,
                torrentSize = 1048576L,
                files = listOf(TorrentFileInfo(1, "movie.mkv", 1048576L))
            )
            override fun getTorrentStat(hash: String) = addTorrent("", null)
            override fun dropTorrent(hash: String) = true
            override fun getCacheStat(hash: String) = CacheStat(1024L, 4096L)
            override fun preloadTorrent(hash: String, fileIdx: Int, fileName: String) = true
            override fun buildStreamUrl(hash: String, fileIdx: Int, fileName: String) = "http://127.0.0.1:$upPort/stream"
        }
        val gw = RelayGatewayServer(
            port = 0,
            deviceNameProvider = { "Relay" },
            securityManager = sec,
            engineBackend = backend,
            statusProvider = object : StatusProvider { override fun getStatusJson(activeStreams: Int, lanSpeedBps: Long) = JSONObject().put("engineReady", true) },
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
            val tok = JSONObject(req(base, "POST", "/api/v1/pair/request", body = JSONObject().put("tvId", "tv-drop").put("tvName", "TV").put("pin", pin).toString()).third).getString("token")
            val prep = JSONObject(req(base, "POST", "/api/v1/torrents/prepare", mapOf("X-Nuvio-Token" to tok), JSONObject().put("infoHash", hash).put("sessionId", "s-drop").put("preload", false).toString()).third)
            val streamPath = prep.getString("streamUrl")
            val targetStreamUrl = if (streamPath.startsWith("http://") || streamPath.startsWith("https://")) {
                streamPath
            } else {
                "$base$streamPath"
            }

            val clientUnblocked = CountDownLatch(1)
            val readerThread = Thread {
                try {
                    val conn = (URL(targetStreamUrl).openConnection() as HttpURLConnection).apply {
                        connectTimeout = 5_000
                        readTimeout = 8_000
                    }
                    conn.inputStream.use { inp ->
                        val buf = ByteArray(1024)
                        while (inp.read(buf) > 0) {
                            // keep reading until server drops the stream
                        }
                    }
                } catch (_: Exception) {
                } finally {
                    clientUnblocked.countDown()
                }
            }.apply { start() }

            assertTrue(streamStarted.await(3, TimeUnit.SECONDS))
            Thread.sleep(150L)
            val dropResp = JSONObject(req(base, "POST", "/api/v1/torrents/drop", mapOf("X-Nuvio-Token" to tok), JSONObject().put("hash", hash).put("sessionId", "s-drop").toString()).third)
            assertTrue("Expected active stream to be closed on drop", dropResp.getInt("closedStreams") >= 1)
            assertTrue("Client stream reader should unblock immediately after drop", clientUnblocked.await(3, TimeUnit.SECONDS))
            readerThread.join(2_000L)
        } finally {
            releaseUpstream.countDown()
            gw.stop()
            upstream.close()
        }
    }

    @Test
    fun upstreamConnectionFailureBeforeHeadersReturns502() {
        val closedSocket = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        val unusedPort = closedSocket.localPort
        closedSocket.close()

        val sec = SecurityManager(InMemorySecretStorage())
        val backend = object : EngineBackend {
            override fun isReady() = true
            override fun addTorrent(link: String, title: String?) = TorrentStat(
                hash = hash,
                title = "Broken Upstream",
                stat = 3,
                statString = "Working",
                downloadSpeedBps = 0L,
                uploadSpeedBps = 0L,
                connectedSeeders = 0,
                activePeers = 0,
                totalPeers = 0,
                preloadSize = 0L,
                preloadedBytes = 0L,
                torrentSize = 1024L,
                files = listOf(TorrentFileInfo(1, "movie.mkv", 1024L))
            )
            override fun getTorrentStat(hash: String) = addTorrent("", null)
            override fun dropTorrent(hash: String) = true
            override fun getCacheStat(hash: String) = CacheStat(0L, 4096L)
            override fun preloadTorrent(hash: String, fileIdx: Int, fileName: String) = true
            override fun buildStreamUrl(hash: String, fileIdx: Int, fileName: String) = "http://127.0.0.1:$unusedPort/stream"
        }
        val gw = RelayGatewayServer(
            port = 0,
            deviceNameProvider = { "Relay" },
            securityManager = sec,
            engineBackend = backend,
            statusProvider = object : StatusProvider { override fun getStatusJson(activeStreams: Int, lanSpeedBps: Long) = JSONObject().put("engineReady", true) },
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
            val tok = JSONObject(req(base, "POST", "/api/v1/pair/request", body = JSONObject().put("tvId", "tv-502").put("tvName", "TV").put("pin", pin).toString()).third).getString("token")
            val prep = JSONObject(req(base, "POST", "/api/v1/torrents/prepare", mapOf("X-Nuvio-Token" to tok), JSONObject().put("infoHash", hash).put("preload", false).toString()).third)
            val (code, _, body) = req(base, "GET", prep.getString("streamUrl"))
            assertEquals(502, code)
            assertTrue(body.contains("Upstream stream unavailable"))
        } finally {
            gw.stop()
        }
    }

    @Test
    fun supersededPreloadDisconnectsLateConnectionAndDoesNotRemoveNewerEntry() {
        val sec = SecurityManager(InMemorySecretStorage())
        val firstStarted = CountDownLatch(1)
        val releaseFirst = CountDownLatch(1)
        val secondStarted = CountDownLatch(1)
        val releaseSecond = CountDownLatch(1)
        val firstDisconnected = AtomicBoolean(false)
        val secondDisconnected = AtomicBoolean(false)
        val callCount = AtomicInteger(0)

        fun fakeConn(disconnectedFlag: AtomicBoolean): HttpURLConnection =
            object : HttpURLConnection(URL("http://127.0.0.1/preload")) {
                override fun connect() {}
                override fun usingProxy(): Boolean = false
                override fun disconnect() {
                    disconnectedFlag.set(true)
                }
            }

        val backend = object : EngineBackend {
            override fun isReady() = true
            override fun addTorrent(link: String, title: String?) = TorrentStat(
                hash = hash, title = "Movie", stat = 3, statString = "Working",
                downloadSpeedBps = 1_000_000L, uploadSpeedBps = 0L, connectedSeeders = 5,
                activePeers = 10, totalPeers = 20, preloadSize = 1000L, preloadedBytes = 1000L,
                torrentSize = 10_000L, files = listOf(TorrentFileInfo(1, "movie.mkv", 10_000L))
            )
            override fun getTorrentStat(hash: String) = addTorrent("", null)
            override fun dropTorrent(hash: String) = true
            override fun getCacheStat(hash: String) = CacheStat(1024L, 4096L, hasPieceMap = true)
            override fun preloadTorrent(hash: String, fileIdx: Int, fileName: String) = true
            override fun preloadTorrentWithCancel(hash: String, fileIdx: Int, fileName: String, onConnReady: (HttpURLConnection) -> Unit): Boolean {
                val n = callCount.incrementAndGet()
                if (n == 1) {
                    firstStarted.countDown()
                    releaseFirst.await(5, TimeUnit.SECONDS)
                    onConnReady(fakeConn(firstDisconnected))
                } else {
                    onConnReady(fakeConn(secondDisconnected))
                    secondStarted.countDown()
                    releaseSecond.await(5, TimeUnit.SECONDS)
                }
                return true
            }
            override fun buildStreamUrl(hash: String, fileIdx: Int, fileName: String) = "http://127.0.0.1/stream"
        }

        val gw = RelayGatewayServer(
            port = 0,
            deviceNameProvider = { "PreloadPhone" },
            securityManager = sec,
            engineBackend = backend,
            statusProvider = object : StatusProvider { override fun getStatusJson(activeStreams: Int, lanSpeedBps: Long) = JSONObject().put("engineReady", true) },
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
            val tok = JSONObject(req(base, "POST", "/api/v1/pair/request", body = JSONObject().put("tvId", "tv-pre").put("tvName", "TV").put("pin", pin).toString()).third).getString("token")

            assertEquals(200, req(base, "POST", "/api/v1/torrents/prepare", mapOf("X-Nuvio-Token" to tok), JSONObject().put("infoHash", hash).put("preload", true).toString()).first)
            assertTrue(firstStarted.await(3, TimeUnit.SECONDS))

            // Second prepare supersedes first while first is still before onConnReady
            assertEquals(200, req(base, "POST", "/api/v1/torrents/prepare", mapOf("X-Nuvio-Token" to tok), JSONObject().put("infoHash", hash).put("preload", true).toString()).first)
            assertTrue(secondStarted.await(3, TimeUnit.SECONDS))

            // Now let first finish: it must disconnect its late connection AND keep second entry tracked
            releaseFirst.countDown()
            val deadline = System.currentTimeMillis() + 3_000L
            while (!firstDisconnected.get() && System.currentTimeMillis() < deadline) {
                Thread.sleep(20L)
            }
            assertTrue("Superseded preload must disconnect late connection", firstDisconnected.get())
            assertEquals("First worker must not remove second preload handle", 1, gw.activePreloadCount())

            releaseSecond.countDown()
            val deadline2 = System.currentTimeMillis() + 3_000L
            while (gw.activePreloadCount() > 0 && System.currentTimeMillis() < deadline2) {
                Thread.sleep(20L)
            }
            assertEquals(0, gw.activePreloadCount())
            assertFalse(secondDisconnected.get())
        } finally {
            releaseFirst.countDown()
            releaseSecond.countDown()
            gw.stop()
        }
    }
}
