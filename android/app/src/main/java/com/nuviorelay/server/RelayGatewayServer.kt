package com.nuviorelay.server

import com.nuviorelay.core.PinVerificationResult
import com.nuviorelay.core.SecurityManager
import com.nuviorelay.engine.CacheStat
import com.nuviorelay.engine.TorrentFileInfo
import com.nuviorelay.engine.TorrentStat
import com.nuviorelay.engine.TorrServerClient
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.net.URL
import java.net.URLDecoder
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

interface EngineBackend {
    fun isReady(): Boolean
    fun addTorrent(link: String, title: String?): TorrentStat?
    fun getTorrentStat(hash: String): TorrentStat?
    fun dropTorrent(hash: String): Boolean
    fun getCacheStat(hash: String): CacheStat?
    fun preloadTorrent(hash: String, fileIdx: Int, fileName: String): Boolean
    fun buildStreamUrl(hash: String, fileIdx: Int, fileName: String): String
}

class TorrServerEngineBackend(
    private val client: TorrServerClient,
    private val readyProvider: () -> Boolean
) : EngineBackend {
    override fun isReady(): Boolean = readyProvider()
    override fun addTorrent(link: String, title: String?): TorrentStat? = client.addTorrent(link, title = title)
    override fun getTorrentStat(hash: String): TorrentStat? = client.getTorrentStat(hash)
    override fun dropTorrent(hash: String): Boolean = client.dropTorrent(hash)
    override fun getCacheStat(hash: String): CacheStat? = client.getCacheStat(hash)
    override fun preloadTorrent(hash: String, fileIdx: Int, fileName: String): Boolean =
        client.preloadTorrent(hash, fileIdx, fileName)
    override fun buildStreamUrl(hash: String, fileIdx: Int, fileName: String): String =
        client.buildStreamUrl(hash, fileIdx, fileName)
}

interface StatusProvider {
    fun getStatusJson(activeStreams: Int, lanSpeedBps: Long): JSONObject
}

interface DiagnosticsProvider {
    fun getDiagnosticsJson(): JSONObject
    fun log(level: String, tag: String, message: String)
}

class RelayGatewayServer(
    private val port: Int,
    private val deviceNameProvider: () -> String,
    private val securityManager: SecurityManager,
    private val engineBackend: EngineBackend,
    private val statusProvider: StatusProvider,
    private val diagnosticsProvider: DiagnosticsProvider,
    private val bindAddress: InetAddress? = null
) {
    private val running = AtomicBoolean(false)
    private val activeStreams = AtomicInteger(0)
    private val lastActivityMs = AtomicLong(System.currentTimeMillis())
    private val lanBytesWindow = AtomicLong(0L)
    private val lanWindowStartMs = AtomicLong(System.currentTimeMillis())
    @Volatile
    private var lastLanSpeedBps: Long = 0L

    private var serverSocket: ServerSocket? = null
    private var acceptThread: Thread? = null
    private var executor: ExecutorService? = null

    val actualPort: Int
        get() = serverSocket?.localPort ?: port

    fun isRunning(): Boolean = running.get()

    fun getActiveStreamCount(): Int = activeStreams.get()

    fun getLastActivityMs(): Long = lastActivityMs.get()

    fun getLanSpeedBps(): Long {
        val now = System.currentTimeMillis()
        val elapsed = now - lanWindowStartMs.get()
        if (elapsed >= 1_000L) {
            val bytes = lanBytesWindow.getAndSet(0L)
            lanWindowStartMs.set(now)
            lastLanSpeedBps = if (elapsed > 0L) (bytes * 1000L) / elapsed else 0L
        }
        return lastLanSpeedBps
    }

    fun start() {
        if (!running.compareAndSet(false, true)) return
        lastActivityMs.set(System.currentTimeMillis())
        executor = Executors.newCachedThreadPool { r ->
            Thread(r, "NuvioGatewayWorker").apply { isDaemon = true }
        }
        val socket = ServerSocket().apply {
            reuseAddress = true
            bind(java.net.InetSocketAddress(bindAddress, port), 64)
        }
        serverSocket = socket
        acceptThread = Thread({ acceptLoop(socket) }, "NuvioGatewayAccept").apply {
            isDaemon = true
            start()
        }
        diagnosticsProvider.log("I", TAG, "Gateway server listening on port ${socket.localPort}")
    }

    fun stop() {
        if (!running.compareAndSet(true, false)) return
        try {
            serverSocket?.close()
        } catch (_: Exception) {
        }
        serverSocket = null
        executor?.shutdownNow()
        executor = null
        acceptThread = null
        diagnosticsProvider.log("I", TAG, "Gateway server stopped")
    }

    private fun acceptLoop(server: ServerSocket) {
        while (running.get()) {
            val client = try {
                server.accept()
            } catch (_: SocketException) {
                break
            } catch (e: IOException) {
                if (running.get()) {
                    diagnosticsProvider.log("W", TAG, "Accept error: ${e.message}")
                }
                continue
            }

            val remoteIp = client.inetAddress?.hostAddress.orEmpty()
            if (!SecurityManager.isPrivateLanIpv4(remoteIp)) {
                diagnosticsProvider.log("W", TAG, "Blocked non-LAN connection from $remoteIp")
                try {
                    client.close()
                } catch (_: Exception) {
                }
                continue
            }

            try {
                client.tcpNoDelay = true
                client.soTimeout = SOCKET_TIMEOUT_MS
            } catch (_: Exception) {
            }

            val pool = executor
            if (pool == null || pool.isShutdown) {
                try {
                    client.close()
                } catch (_: Exception) {
                }
                break
            }
            pool.execute { handleClient(client, remoteIp) }
        }
    }

    private fun handleClient(socket: Socket, remoteIp: String) {
        try {
            val input = BufferedInputStream(socket.getInputStream(), 16 * 1024)
            val output = BufferedOutputStream(socket.getOutputStream(), 64 * 1024)

            val requestLine = readLineAscii(input) ?: return
            if (requestLine.isBlank()) return
            val parts = requestLine.split(" ")
            if (parts.size < 2) {
                sendJson(output, 400, "Bad Request", jsonError("Malformed request line"))
                return
            }

            val method = parts[0].uppercase(Locale.US)
            val rawTarget = parts[1]

            val headers = LinkedHashMap<String, String>()
            while (true) {
                val line = readLineAscii(input) ?: break
                if (line.isEmpty()) break
                val colon = line.indexOf(':')
                if (colon > 0) {
                    val key = line.substring(0, colon).trim().lowercase(Locale.US)
                    val value = line.substring(colon + 1).trim()
                    headers[key] = value
                }
            }

            val contentLength = headers["content-length"]?.toIntOrNull()?.coerceIn(0, MAX_REQUEST_BODY_BYTES) ?: 0
            val bodyBytes = if (contentLength > 0 && method == "POST") {
                readFixedBytes(input, contentLength)
            } else {
                ByteArray(0)
            }

            val path = rawTarget.substringBefore('?')
            val queryStr = if ('?' in rawTarget) rawTarget.substringAfter('?') else ""
            val query = parseQueryParams(queryStr)

            if (method == "OPTIONS") {
                sendCorsPreflight(output)
                return
            }

            routeRequest(method, path, query, headers, bodyBytes, remoteIp, output)
        } catch (_: SocketException) {
            // Client closed connection (common during seeking)
        } catch (e: Exception) {
            diagnosticsProvider.log("W", TAG, "Request error from $remoteIp: ${e.message}")
        } finally {
            try {
                socket.close()
            } catch (_: Exception) {
            }
        }
    }

    private fun routeRequest(
        method: String,
        path: String,
        query: Map<String, String>,
        headers: Map<String, String>,
        bodyBytes: ByteArray,
        remoteIp: String,
        output: OutputStream
    ) {
        // Stream route: /stream/{streamToken}/{infoHash}/{fileIdx}/{filename}
        if (path.startsWith("/stream/") && (method == "GET" || method == "HEAD")) {
            handleStream(method == "HEAD", path, headers, output)
            return
        }

        // Public routes
        when {
            method == "GET" && path == "/api/v1/ping" -> {
                touchActivity()
                val obj = JSONObject().apply {
                    put("deviceId", securityManager.deviceId)
                    put("deviceName", deviceNameProvider())
                    put("protocolVersion", PROTOCOL_VERSION)
                    put("engineReady", engineBackend.isReady())
                    put("activeStreams", activeStreams.get())
                    put("pairedDeviceFingerprints", JSONArray(securityManager.pairedFingerprints()))
                }
                sendJson(output, 200, "OK", obj)
                return
            }

            method == "POST" && path == "/api/v1/pair/request" -> {
                handlePairRequest(bodyBytes, remoteIp, output)
                return
            }

            method == "GET" && path == "/api/v1/pair/status" -> {
                handlePairStatus(query, output)
                return
            }
        }

        // Authenticated API v1 routes
        val authToken = headers["x-nuvio-token"]
        val pairedDevice = securityManager.validateAuthToken(authToken)
        if (pairedDevice == null) {
            sendJson(output, 401, "Unauthorized", jsonError("Invalid or missing X-Nuvio-Token"))
            return
        }
        touchActivity()

        when {
            method == "GET" && path == "/api/v1/status" -> {
                val obj = statusProvider.getStatusJson(activeStreams.get(), getLanSpeedBps())
                sendJson(output, 200, "OK", obj)
            }

            method == "POST" && path == "/api/v1/torrents/prepare" -> {
                handlePrepareTorrent(bodyBytes, pairedDevice.tvId, headers["host"], output)
            }

            method == "GET" && path == "/api/v1/torrents/stat" -> {
                val hash = query["hash"]?.lowercase()?.trim().orEmpty()
                if (hash.isBlank()) {
                    sendJson(output, 400, "Bad Request", jsonError("Missing hash parameter"))
                    return
                }
                val stat = engineBackend.getTorrentStat(hash)
                if (stat == null) {
                    sendJson(output, 404, "Not Found", jsonError("Torrent not found"))
                    return
                }
                val cache = engineBackend.getCacheStat(hash)
                sendJson(output, 200, "OK", torrentStatToJson(stat, cache))
            }

            method == "POST" && path == "/api/v1/torrents/drop" -> {
                val json = parseJsonBody(bodyBytes)
                val hash = json.optString("hash", "").lowercase().trim()
                if (hash.isBlank()) {
                    sendJson(output, 400, "Bad Request", jsonError("Missing hash"))
                    return
                }
                val invalidated = securityManager.streamTokens.invalidateByHash(hash)
                val dropped = engineBackend.dropTorrent(hash)
                diagnosticsProvider.log("I", TAG, "Dropped torrent $hash (dropped=$dropped, tokensInvalidated=$invalidated)")
                sendJson(
                    output,
                    200,
                    "OK",
                    JSONObject().apply {
                        put("ok", dropped)
                        put("hash", hash)
                        put("invalidatedTokens", invalidated)
                    }
                )
            }

            method == "GET" && path == "/api/v1/media/probe" -> {
                handleMediaProbe(query, output)
            }

            method == "GET" && path == "/api/v1/speedtest/ping" -> {
                sendJson(
                    output,
                    200,
                    "OK",
                    JSONObject().apply {
                        put("ok", true)
                        put("ts", System.currentTimeMillis())
                    }
                )
            }

            method == "GET" && path == "/api/v1/speedtest" -> {
                handleSpeedTest(query, output)
            }

            method == "GET" && path == "/api/v1/diagnostics" -> {
                sendJson(output, 200, "OK", diagnosticsProvider.getDiagnosticsJson())
            }

            else -> {
                sendJson(output, 404, "Not Found", jsonError("Unknown route: $path"))
            }
        }
    }

    private fun handlePairRequest(bodyBytes: ByteArray, remoteIp: String, output: OutputStream) {
        val json = parseJsonBody(bodyBytes)
        val tvId = json.optString("tvId", "").trim()
        val tvName = json.optString("tvName", "Samsung TV").trim().ifEmpty { "Samsung TV" }
        val pin = json.optString("pin", "").trim()

        if (pin.isNotEmpty()) {
            when (val res = securityManager.verifyPinAndPair(pin, tvId, tvName)) {
                is PinVerificationResult.Success -> {
                    diagnosticsProvider.log("I", TAG, "TV paired via PIN: ${res.device.tvName} ($remoteIp)")
                    sendJson(
                        output,
                        200,
                        "OK",
                        JSONObject().apply {
                            put("paired", true)
                            put("token", res.device.token)
                            put("deviceId", securityManager.deviceId)
                            put("deviceName", deviceNameProvider())
                        }
                    )
                }
                is PinVerificationResult.InvalidPin -> {
                    diagnosticsProvider.log("W", TAG, "Invalid PIN attempt from $remoteIp (${res.remainingAttempts} left)")
                    sendJson(
                        output,
                        401,
                        "Unauthorized",
                        JSONObject().apply {
                            put("paired", false)
                            put("error", "Invalid PIN")
                            put("remainingAttempts", res.remainingAttempts)
                        }
                    )
                }
                is PinVerificationResult.LockedOut -> {
                    diagnosticsProvider.log("W", TAG, "PIN lockout triggered from $remoteIp")
                    sendJson(
                        output,
                        429,
                        "Too Many Requests",
                        JSONObject().apply {
                            put("paired", false)
                            put("error", "PIN locked due to too many failed attempts")
                            put("retryAfterSec", res.retryAfterSec)
                        }
                    )
                }
                PinVerificationResult.ExpiredOrMissing -> {
                    sendJson(
                        output,
                        401,
                        "Unauthorized",
                        JSONObject().apply {
                            put("paired", false)
                            put("error", "PIN expired or not generated")
                        }
                    )
                }
            }
        } else {
            val req = securityManager.createPendingPairRequest(tvId, tvName, remoteIp)
            diagnosticsProvider.log("I", TAG, "Pending pair request created: ${req.tvName} from $remoteIp")
            sendJson(
                output,
                200,
                "OK",
                JSONObject().apply {
                    put("paired", false)
                    put("pending", true)
                    put("requestId", req.requestId)
                }
            )
        }
    }

    private fun handlePairStatus(query: Map<String, String>, output: OutputStream) {
        val requestId = query["requestId"].orEmpty().trim()
        if (requestId.isBlank()) {
            sendJson(output, 400, "Bad Request", jsonError("Missing requestId"))
            return
        }
        val result = securityManager.pollPendingRequest(requestId)
        val obj = JSONObject().apply {
            put("status", result.status.wireName())
            if (result.token != null) {
                put("token", result.token)
                put("deviceId", securityManager.deviceId)
                put("deviceName", deviceNameProvider())
            }
        }
        sendJson(output, 200, "OK", obj)
    }

    private fun handlePrepareTorrent(bodyBytes: ByteArray, tvId: String, hostHeader: String?, output: OutputStream) {
        if (!engineBackend.isReady()) {
            sendJson(output, 503, "Service Unavailable", jsonError("TorrServer engine is not ready"))
            return
        }
        val json = parseJsonBody(bodyBytes)
        val rawHash = json.optString("infoHash", "").lowercase().trim()
        val magnetUri = json.optString("magnetUri", "").trim()
        val trackersArr = json.optJSONArray("trackers")
        val requestedFileIdx = if (json.has("fileIdx") && !json.isNull("fileIdx")) json.optInt("fileIdx", -1) else -1
        val season = if (json.has("season") && !json.isNull("season")) json.optInt("season", -1).takeIf { it >= 0 } else null
        val episode = if (json.has("episode") && !json.isNull("episode")) json.optInt("episode", -1).takeIf { it > 0 } else null
        val title = json.optString("title", "").trim().ifEmpty { null }
        val shouldPreload = json.optBoolean("preload", true)

        val infoHash = rawHash.ifEmpty { extractInfoHashFromMagnet(magnetUri) }
        if (infoHash.isBlank()) {
            sendJson(output, 400, "Bad Request", jsonError("Missing infoHash or valid magnetUri"))
            return
        }

        val link = buildLink(magnetUri, infoHash, title, trackersArr)
        var stat: TorrentStat = engineBackend.addTorrent(link, title) ?: run {
            sendJson(output, 502, "Bad Gateway", jsonError("Failed to add torrent to TorrServer"))
            return
        }

        // Wait briefly for metadata if file list is not ready yet
        if (stat.files.isEmpty()) {
            repeat(6) {
                Thread.sleep(500L)
                val refreshed = engineBackend.getTorrentStat(infoHash)
                if (refreshed != null) {
                    stat = refreshed
                    if (refreshed.files.isNotEmpty()) return@repeat
                }
            }
        }

        val chosenFile: TorrentFileInfo? = TorrServerClient.pickBestVideoFile(
            files = stat.files,
            requestedIdx = requestedFileIdx.takeIf { it >= 0 },
            season = season,
            episode = episode
        )
        val fileIdx = chosenFile?.id ?: if (requestedFileIdx >= 0) requestedFileIdx else 1
        val fileName = chosenFile?.path?.substringAfterLast('/')?.substringAfterLast('\\')
            ?.takeIf { it.isNotBlank() }
            ?: (title?.replace(Regex("[^a-zA-Z0-9._-]"), "_")?.take(48)?.plus(".mkv") ?: "video.mkv")
        val fileSize = chosenFile?.length ?: stat.torrentSize

        if (shouldPreload) {
            try {
                engineBackend.preloadTorrent(infoHash, fileIdx, fileName)
            } catch (_: Exception) {
            }
            engineBackend.getTorrentStat(infoHash)?.let { stat = it }
        }

        val streamTokenEntry = securityManager.streamTokens.mint(infoHash, fileIdx, tvId)
        val encodedName = TorrServerClient.encodePathSegment(fileName)
        val streamPath = "/stream/${streamTokenEntry.token}/$infoHash/$fileIdx/$encodedName"
        val cleanHost = hostHeader?.trim()?.takeIf { it.isNotEmpty() }
        val streamUrl = if (cleanHost != null) "http://$cleanHost$streamPath" else streamPath

        val audioProbe = probeUpstreamHeader(infoHash, fileIdx, fileName)

        val response = JSONObject().apply {
            put("streamUrl", streamUrl)
            put("streamToken", streamTokenEntry.token)
            put("infoHash", infoHash)
            put("fileIdx", fileIdx)
            put("filename", fileName)
            put("fileSizeBytes", fileSize)
            put("totalPeers", stat.totalPeers)
            put("activePeers", stat.activePeers)
            put("connectedSeeders", stat.connectedSeeders)
            put("preloadBytes", stat.preloadedBytes)
            put("audioProbe", audioProbe.toJson())
        }
        diagnosticsProvider.log("I", TAG, "Prepared torrent $infoHash fileIdx=$fileIdx ($fileName)")
        sendJson(output, 200, "OK", response)
    }

    private fun handleMediaProbe(query: Map<String, String>, output: OutputStream) {
        val hash = query["hash"]?.lowercase()?.trim().orEmpty()
        val index = query["index"]?.toIntOrNull() ?: 1
        if (hash.isBlank()) {
            sendJson(output, 400, "Bad Request", jsonError("Missing hash parameter"))
            return
        }
        val stat = engineBackend.getTorrentStat(hash)
        val fileName = stat?.files?.firstOrNull { it.id == index }?.path?.substringAfterLast('/')
            ?.takeIf { it.isNotBlank() } ?: "video.mkv"
        val probe = probeUpstreamHeader(hash, index, fileName)
        sendJson(output, 200, "OK", probe.toJson())
    }

    private fun probeUpstreamHeader(hash: String, index: Int, fileName: String): AudioProbeResult {
        return try {
            val url = URL(engineBackend.buildStreamUrl(hash, index, fileName))
            val conn = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 3_000
                readTimeout = 5_000
                useCaches = false
                setRequestProperty("Range", "bytes=0-${PROBE_BYTES - 1}")
            }
            try {
                val code = conn.responseCode
                if (code !in 200..299) {
                    return AudioProbeResult(false, emptyList(), emptyList(), null, false, null)
                }
                val buf = ByteArray(PROBE_BYTES)
                var totalRead = 0
                conn.inputStream.use { input ->
                    while (totalRead < buf.size) {
                        val read = input.read(buf, totalRead, buf.size - totalRead)
                        if (read <= 0) break
                        totalRead += read
                    }
                }
                AudioCompatAnalyzer.analyze(buf, totalRead)
            } finally {
                conn.disconnect()
            }
        } catch (_: Exception) {
            AudioProbeResult(false, emptyList(), emptyList(), null, false, null)
        }
    }

    private fun handleSpeedTest(query: Map<String, String>, output: OutputStream) {
        val requested = query["bytes"]?.toLongOrNull() ?: (4L * 1024L * 1024L)
        val totalBytes = requested.coerceIn(1L, MAX_SPEEDTEST_BYTES)

        val headers = StringBuilder()
            .append("HTTP/1.1 200 OK\r\n")
            .append("Content-Type: application/octet-stream\r\n")
            .append("Content-Length: $totalBytes\r\n")
            .append("Cache-Control: no-store\r\n")
            .appendCorsHeaders()
            .append("Connection: close\r\n\r\n")
            .toString()
        output.write(headers.toByteArray(StandardCharsets.ISO_8859_1))

        val chunk = SPEEDTEST_BUFFER
        var remaining = totalBytes
        while (remaining > 0L) {
            val toWrite = minOf(remaining, chunk.size.toLong()).toInt()
            output.write(chunk, 0, toWrite)
            remaining -= toWrite
            recordLanBytes(toWrite.toLong())
        }
        output.flush()
    }

    private fun handleStream(
        isHead: Boolean,
        path: String,
        reqHeaders: Map<String, String>,
        output: OutputStream
    ) {
        // /stream/{streamToken}/{infoHash}/{fileIdx}/{filename}
        val segments = path.removePrefix("/stream/").split("/", limit = 4)
        if (segments.size < 4) {
            sendJson(output, 400, "Bad Request", jsonError("Invalid stream path"))
            return
        }
        val streamToken = segments[0]
        val infoHash = segments[1].lowercase().trim()
        val fileIdx = segments[2].toIntOrNull()
        val rawFileName = try {
            URLDecoder.decode(segments[3], "UTF-8")
        } catch (_: Exception) {
            segments[3]
        }

        if (fileIdx == null || fileIdx < 0) {
            sendJson(output, 400, "Bad Request", jsonError("Invalid file index"))
            return
        }

        val tokenEntry = securityManager.streamTokens.validateAndTouch(streamToken, infoHash, fileIdx)
        if (tokenEntry == null) {
            sendJson(output, 401, "Unauthorized", jsonError("Invalid or expired stream token"))
            return
        }

        val upstreamUrl = engineBackend.buildStreamUrl(infoHash, fileIdx, rawFileName)
        val rangeHeader = reqHeaders["range"]

        activeStreams.incrementAndGet()
        touchActivity()

        var conn: HttpURLConnection? = null
        try {
            conn = (URL(upstreamUrl).openConnection() as HttpURLConnection).apply {
                requestMethod = if (isHead) "HEAD" else "GET"
                connectTimeout = 8_000
                readTimeout = 30_000
                useCaches = false
                instanceFollowRedirects = true
                if (!rangeHeader.isNullOrBlank()) {
                    setRequestProperty("Range", rangeHeader)
                }
            }

            val code = conn.responseCode
            val statusMessage = conn.responseMessage ?: when (code) {
                200 -> "OK"
                206 -> "Partial Content"
                416 -> "Range Not Satisfiable"
                404 -> "Not Found"
                else -> "Error"
            }

            val contentType = resolveVideoContentType(rawFileName, conn.getHeaderField("Content-Type"))
            val contentLength = conn.getHeaderField("Content-Length")
            val contentRange = conn.getHeaderField("Content-Range")
            val acceptRanges = conn.getHeaderField("Accept-Ranges") ?: "bytes"

            val respHeaders = StringBuilder()
                .append("HTTP/1.1 $code $statusMessage\r\n")
                .append("Content-Type: $contentType\r\n")
                .append("Accept-Ranges: $acceptRanges\r\n")
            if (!contentLength.isNullOrBlank()) {
                respHeaders.append("Content-Length: $contentLength\r\n")
            }
            if (!contentRange.isNullOrBlank()) {
                respHeaders.append("Content-Range: $contentRange\r\n")
            }
            respHeaders
                .appendCorsHeaders()
                .append("Connection: close\r\n\r\n")
            output.write(respHeaders.toString().toByteArray(StandardCharsets.ISO_8859_1))
            output.flush()

            if (!isHead && code in 200..299) {
                val upstreamStream = conn.inputStream
                val buf = ByteArray(64 * 1024)
                var lastTouch = System.currentTimeMillis()
                while (running.get()) {
                    val read = upstreamStream.read(buf)
                    if (read <= 0) break
                    output.write(buf, 0, read)
                    recordLanBytes(read.toLong())
                    val now = System.currentTimeMillis()
                    if (now - lastTouch > 2_000L) {
                        tokenEntry.lastActivityMs = now
                        lastActivityMs.set(now)
                        lastTouch = now
                    }
                }
                output.flush()
            }
        } catch (_: SocketException) {
            // TV closed stream (seek / pause / stop) — normal
        } catch (e: IOException) {
            diagnosticsProvider.log("W", TAG, "Stream proxy IO error: ${e.message}")
        } finally {
            try {
                conn?.disconnect()
            } catch (_: Exception) {
            }
            activeStreams.decrementAndGet()
            touchActivity()
        }
    }

    private fun touchActivity() {
        lastActivityMs.set(System.currentTimeMillis())
    }

    private fun recordLanBytes(bytes: Long) {
        val now = System.currentTimeMillis()
        val total = lanBytesWindow.addAndGet(bytes)
        val start = lanWindowStartMs.get()
        val elapsed = now - start
        if (elapsed >= 1_000L && lanWindowStartMs.compareAndSet(start, now)) {
            lanBytesWindow.set(0L)
            lastLanSpeedBps = (total * 1000L) / elapsed
        }
    }

    private fun sendCorsPreflight(output: OutputStream) {
        val resp = StringBuilder()
            .append("HTTP/1.1 204 No Content\r\n")
            .appendCorsHeaders()
            .append("Content-Length: 0\r\n")
            .append("Connection: close\r\n\r\n")
            .toString()
        output.write(resp.toByteArray(StandardCharsets.ISO_8859_1))
        output.flush()
    }

    private fun sendJson(output: OutputStream, status: Int, reason: String, body: JSONObject) {
        val bytes = body.toString().toByteArray(StandardCharsets.UTF_8)
        val headers = StringBuilder()
            .append("HTTP/1.1 $status $reason\r\n")
            .append("Content-Type: application/json; charset=utf-8\r\n")
            .append("Content-Length: ${bytes.size}\r\n")
            .append("Cache-Control: no-store\r\n")
            .appendCorsHeaders()
            .append("Connection: close\r\n\r\n")
            .toString()
        output.write(headers.toByteArray(StandardCharsets.ISO_8859_1))
        output.write(bytes)
        output.flush()
    }

    private fun StringBuilder.appendCorsHeaders(): StringBuilder = apply {
        append("Access-Control-Allow-Origin: *\r\n")
        append("Access-Control-Allow-Methods: GET, POST, HEAD, OPTIONS\r\n")
        append("Access-Control-Allow-Headers: Content-Type, X-Nuvio-Token, Range\r\n")
        append("Access-Control-Expose-Headers: Content-Range, Content-Length, Accept-Ranges\r\n")
    }

    private fun jsonError(msg: String): JSONObject = JSONObject().put("error", msg)

    private fun parseJsonBody(bytes: ByteArray): JSONObject {
        if (bytes.isEmpty()) return JSONObject()
        return try {
            JSONObject(String(bytes, StandardCharsets.UTF_8))
        } catch (_: Exception) {
            JSONObject()
        }
    }

    private fun torrentStatToJson(stat: TorrentStat, cache: CacheStat?): JSONObject {
        return JSONObject().apply {
            put("hash", stat.hash)
            put("title", stat.title)
            put("stat", stat.stat)
            put("statString", stat.statString)
            put("downloadBps", stat.downloadSpeedBps)
            put("uploadBps", stat.uploadSpeedBps)
            put("connectedSeeders", stat.connectedSeeders)
            put("activePeers", stat.activePeers)
            put("totalPeers", stat.totalPeers)
            put("preloadSize", stat.preloadSize)
            put("preloadedBytes", stat.preloadedBytes)
            put("torrentSize", stat.torrentSize)
            if (cache != null) {
                put("cacheUsedBytes", cache.filledBytes)
                put("cacheCapacityBytes", cache.capacityBytes)
            }
            put("files", JSONArray().apply {
                for (f in stat.files) {
                    put(
                        JSONObject().apply {
                            put("id", f.id)
                            put("path", f.path)
                            put("length", f.length)
                        }
                    )
                }
            })
        }
    }

    private fun readLineAscii(input: InputStream): String? {
        val out = ByteArrayOutputStream(128)
        var gotAny = false
        while (out.size() < MAX_HEADER_LINE_BYTES) {
            val b = input.read()
            if (b == -1) {
                return if (gotAny) out.toString("ISO-8859-1") else null
            }
            gotAny = true
            if (b == '\n'.code) break
            if (b != '\r'.code) out.write(b)
        }
        return out.toString("ISO-8859-1")
    }

    private fun readFixedBytes(input: InputStream, count: Int): ByteArray {
        val buf = ByteArray(count)
        var offset = 0
        while (offset < count) {
            val read = input.read(buf, offset, count - offset)
            if (read <= 0) break
            offset += read
        }
        return if (offset == count) buf else buf.copyOf(offset)
    }

    private fun parseQueryParams(queryStr: String): Map<String, String> {
        if (queryStr.isBlank()) return emptyMap()
        val result = LinkedHashMap<String, String>()
        for (pair in queryStr.split("&")) {
            if (pair.isBlank()) continue
            val idx = pair.indexOf('=')
            val key = if (idx >= 0) pair.substring(0, idx) else pair
            val valRaw = if (idx >= 0) pair.substring(idx + 1) else ""
            try {
                result[URLDecoder.decode(key, "UTF-8")] = URLDecoder.decode(valRaw, "UTF-8")
            } catch (_: Exception) {
                result[key] = valRaw
            }
        }
        return result
    }

    private fun buildLink(
        magnetUri: String,
        infoHash: String,
        title: String?,
        trackers: JSONArray?
    ): String {
        if (magnetUri.startsWith("magnet:", ignoreCase = true)) {
            return magnetUri
        }
        val sb = StringBuilder("magnet:?xt=urn:btih:$infoHash")
        if (!title.isNullOrBlank()) {
            sb.append("&dn=").append(URLEncoder.encode(title, "UTF-8"))
        }
        if (trackers != null) {
            for (i in 0 until trackers.length()) {
                val tr = trackers.optString(i, "").trim()
                if (tr.isNotEmpty()) {
                    sb.append("&tr=").append(URLEncoder.encode(tr, "UTF-8"))
                }
            }
        }
        return sb.toString()
    }

    private fun extractInfoHashFromMagnet(magnet: String): String {
        val match = Regex("(?i)xt=urn:btih:([a-f0-9]{40}|[a-z2-7]{32})").find(magnet)
        return match?.groupValues?.get(1)?.lowercase().orEmpty()
    }

    private fun resolveVideoContentType(fileName: String, upstreamContentType: String?): String {
        val ext = fileName.substringAfterLast('.', "").lowercase(Locale.US)
        return when (ext) {
            "mkv" -> "video/x-matroska"
            "mp4", "m4v" -> "video/mp4"
            "webm" -> "video/webm"
            "avi" -> "video/x-msvideo"
            "mov" -> "video/quicktime"
            "ts", "m2ts" -> "video/mp2t"
            "mpg", "mpeg" -> "video/mpeg"
            else -> upstreamContentType?.takeIf { it.isNotBlank() && it != "application/octet-stream" }
                ?: "application/octet-stream"
        }
    }

    companion object {
        private const val TAG = "Gateway"
        const val PROTOCOL_VERSION = 1
        private const val SOCKET_TIMEOUT_MS = 30_000
        private const val MAX_HEADER_LINE_BYTES = 8 * 1024
        private const val MAX_REQUEST_BODY_BYTES = 1024 * 1024
        private const val PROBE_BYTES = 256 * 1024
        const val MAX_SPEEDTEST_BYTES: Long = 64L * 1024L * 1024L

        private val SPEEDTEST_BUFFER = ByteArray(64 * 1024) { i -> (i and 0xFF).toByte() }
    }
}
