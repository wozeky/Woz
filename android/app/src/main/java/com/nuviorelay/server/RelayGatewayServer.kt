package com.nuviorelay.server

import com.nuviorelay.core.PairRateLimitException
import com.nuviorelay.core.PinVerificationResult
import com.nuviorelay.core.SecurityManager
import com.nuviorelay.core.StreamHealthEngine
import com.nuviorelay.core.StreamSampleInput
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
import java.util.Collections
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadFactory
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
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
    fun preloadTorrentWithCancel(
        hash: String,
        fileIdx: Int,
        fileName: String,
        onConnReady: (HttpURLConnection) -> Unit
    ): Boolean = preloadTorrent(hash, fileIdx, fileName)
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
    override fun preloadTorrentWithCancel(
        hash: String,
        fileIdx: Int,
        fileName: String,
        onConnReady: (HttpURLConnection) -> Unit
    ): Boolean = client.preloadTorrentWithCancel(hash, fileIdx, fileName, onConnReady)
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

class RangeTelemetryTracker {
    private val lock = Any()
    private val lastTtfbMs = AtomicLong(0L)
    private val rangeRequestCount = AtomicLong(0L)
    private val abortedStreamCount = AtomicLong(0L)
    private val seekCount = AtomicLong(0L)
    private var upstreamWaitSumMs = 0.0
    private var upstreamWaitSamples = 0L
    private var downstreamWaitSumMs = 0.0
    private var downstreamWaitSamples = 0L
    private var lastRangeStartByHash = HashMap<String, Long>()

    data class Snapshot(
        val ttfbMs: Long,
        val upstreamWaitAvgMs: Double,
        val downstreamWaitAvgMs: Double,
        val rangeRequestCount: Long,
        val abortedStreamCount: Long,
        val seekCount: Long
    )

    fun recordTtfb(ms: Long) {
        if (ms >= 0L) lastTtfbMs.set(ms)
    }

    fun recordRangeRequest(hash: String, rangeHeader: String?) {
        rangeRequestCount.incrementAndGet()
        if (!rangeHeader.isNullOrBlank() && rangeHeader.startsWith("bytes=")) {
            val startStr = rangeHeader.removePrefix("bytes=").substringBefore("-").trim()
            val startByte = startStr.toLongOrNull() ?: return
            synchronized(lock) {
                val prev = lastRangeStartByHash[hash]
                if (prev != null && startByte > 0L && kotlin.math.abs(startByte - prev) > 2L * 1024L * 1024L) {
                    seekCount.incrementAndGet()
                }
                lastRangeStartByHash[hash] = startByte
            }
        }
    }

    fun recordUpstreamWait(ms: Double) {
        synchronized(lock) {
            if (upstreamWaitSamples >= 200L) {
                upstreamWaitSumMs *= 0.5
                upstreamWaitSamples = 100L
            }
            upstreamWaitSumMs += ms.coerceAtLeast(0.0)
            upstreamWaitSamples++
        }
    }

    fun recordDownstreamWait(ms: Double) {
        synchronized(lock) {
            if (downstreamWaitSamples >= 200L) {
                downstreamWaitSumMs *= 0.5
                downstreamWaitSamples = 100L
            }
            downstreamWaitSumMs += ms.coerceAtLeast(0.0)
            downstreamWaitSamples++
        }
    }

    fun recordAbortedStream() {
        abortedStreamCount.incrementAndGet()
    }

    fun snapshot(): Snapshot = synchronized(lock) {
        Snapshot(
            ttfbMs = lastTtfbMs.get(),
            upstreamWaitAvgMs = if (upstreamWaitSamples > 0L) upstreamWaitSumMs / upstreamWaitSamples else 0.0,
            downstreamWaitAvgMs = if (downstreamWaitSamples > 0L) downstreamWaitSumMs / downstreamWaitSamples else 0.0,
            rangeRequestCount = rangeRequestCount.get(),
            abortedStreamCount = abortedStreamCount.get(),
            seekCount = seekCount.get()
        )
    }

    fun clearHash(hash: String) {
        synchronized(lock) {
            lastRangeStartByHash.remove(hash)
        }
    }
}

class RelayGatewayServer(
    private val port: Int,
    private val deviceNameProvider: () -> String,
    private val securityManager: SecurityManager,
    private val engineBackend: EngineBackend,
    private val statusProvider: StatusProvider,
    private val diagnosticsProvider: DiagnosticsProvider,
    private val bindAddress: InetAddress? = null,
    private val appVersion: String = "2.0.0",
    val healthEngine: StreamHealthEngine = StreamHealthEngine(),
    private val pingTelemetryProvider: () -> JSONObject = { JSONObject() },
    private val metadataWaitTimeoutMs: Long = DEFAULT_METADATA_WAIT_TIMEOUT_MS,
    private val onStreamActivity: () -> Unit = {},
    private val maxControlThreads: Int = DEFAULT_MAX_CONTROL_THREADS,
    private val maxControlQueue: Int = DEFAULT_MAX_CONTROL_QUEUE,
    private val maxStreamThreads: Int = DEFAULT_MAX_STREAM_THREADS,
    private val maxStreamQueue: Int = DEFAULT_MAX_STREAM_QUEUE
) {
    private val running = AtomicBoolean(false)
    private val activeStreams = AtomicInteger(0)
    private val lastActivityMs = AtomicLong(System.currentTimeMillis())
    private val lanBytesWindow = AtomicLong(0L)
    private val lanWindowStartMs = AtomicLong(System.currentTimeMillis())
    @Volatile
    private var lastLanSpeedBps: Long = 0L

    private data class ActiveStreamHandle(
        val infoHash: String,
        val tvId: String,
        val sessionId: String,
        val clientSocket: Socket,
        val workerThread: Thread,
        val cancelled: AtomicBoolean = AtomicBoolean(false),
        @Volatile var upstreamConn: HttpURLConnection? = null,
        @Volatile var upstreamStream: InputStream? = null
    )

    private val activeSockets: MutableSet<Socket> = Collections.newSetFromMap(ConcurrentHashMap())
    private val activeStreamHandles: MutableSet<ActiveStreamHandle> = Collections.newSetFromMap(ConcurrentHashMap())
    private val activePreloads = ConcurrentHashMap<String, HttpURLConnection>()
    private val probeCacheByHash = ConcurrentHashMap<String, AudioProbeResult>()
    val rangeTelemetry = RangeTelemetryTracker()

    private var serverSocket: ServerSocket? = null
    private var acceptThread: Thread? = null
    private var executor: ExecutorService? = null
    private var streamExecutor: ExecutorService? = null
    private var preloadExecutor: ExecutorService? = null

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
        val controlThreads = maxControlThreads.coerceAtLeast(1)
        executor = ThreadPoolExecutor(
            controlThreads,
            controlThreads,
            60L,
            TimeUnit.SECONDS,
            ArrayBlockingQueue(maxControlQueue.coerceAtLeast(1)),
            namedDaemonFactory("NuvioGatewayWorker"),
            ThreadPoolExecutor.AbortPolicy()
        ).apply { allowCoreThreadTimeOut(true) }

        val streamThreads = maxStreamThreads.coerceAtLeast(1)
        streamExecutor = ThreadPoolExecutor(
            streamThreads,
            streamThreads,
            60L,
            TimeUnit.SECONDS,
            ArrayBlockingQueue(maxStreamQueue.coerceAtLeast(1)),
            namedDaemonFactory("NuvioStreamWorker"),
            ThreadPoolExecutor.AbortPolicy()
        ).apply { allowCoreThreadTimeOut(true) }

        preloadExecutor = ThreadPoolExecutor(
            3,
            3,
            30L,
            TimeUnit.SECONDS,
            ArrayBlockingQueue(8),
            namedDaemonFactory("NuvioPreloadWorker"),
            ThreadPoolExecutor.DiscardOldestPolicy()
        ).apply { allowCoreThreadTimeOut(true) }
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
        cancelAllPreloads()
        val streamHandlesSnapshot = activeStreamHandles.toList()
        activeStreamHandles.clear()
        for (handle in streamHandlesSnapshot) {
            teardownStreamHandleAsync(handle)
        }
        try {
            serverSocket?.close()
        } catch (_: Exception) {
        }
        serverSocket = null
        val socketsSnapshot = activeSockets.toList()
        activeSockets.clear()
        for (s in socketsSnapshot) {
            try {
                s.close()
            } catch (_: Exception) {
            }
        }
        preloadExecutor?.shutdownNow()
        preloadExecutor = null
        streamExecutor?.shutdownNow()
        streamExecutor = null
        executor?.shutdownNow()
        executor = null
        acceptThread = null
        diagnosticsProvider.log("I", TAG, "Gateway server stopped")
    }

    private fun teardownStreamHandleAsync(handle: ActiveStreamHandle) {
        handle.cancelled.set(true)
        try {
            handle.clientSocket.close()
        } catch (_: Exception) {
        }
        try {
            handle.workerThread.interrupt()
        } catch (_: Exception) {
        }
        val stream = handle.upstreamStream
        val conn = handle.upstreamConn
        if (stream != null || conn != null) {
            // HttpURLConnection.disconnect() acquires the same monitor as blocked read(),
            // so run upstream disconnect off the caller thread to never stall /torrents/drop.
            disconnectAsync(stream, conn)
        }
    }

    private fun disconnectAsync(stream: InputStream?, conn: HttpURLConnection?) {
        Thread({
            try {
                stream?.close()
            } catch (_: Exception) {
            }
            try {
                conn?.disconnect()
            } catch (_: Exception) {
            }
        }, "NuvioUpstreamClose").apply {
            isDaemon = true
            start()
        }
    }

    private fun closeActiveStreams(hash: String, tvId: String? = null, sessionId: String? = null): Int {
        val normHash = hash.lowercase(Locale.US).trim()
        var closed = 0
        for (handle in activeStreamHandles.toList()) {
            if (handle.infoHash != normHash) continue
            if (tvId != null && handle.tvId != tvId) continue
            if (sessionId != null && handle.sessionId != sessionId) continue
            activeStreamHandles.remove(handle)
            closed++
            teardownStreamHandleAsync(handle)
        }
        return closed
    }

    private fun cancelPreload(hash: String) {
        val conn = activePreloads.remove(hash.lowercase(Locale.US).trim()) ?: return
        disconnectAsync(null, conn)
    }

    private fun cancelStalePreloadsExcept(keepHash: String) {
        val normKeep = keepHash.lowercase(Locale.US).trim()
        val keys = activePreloads.keys.toList()
        for (k in keys) {
            if (k != normKeep) {
                cancelPreload(k)
            }
        }
    }

    private fun cancelAllPreloads() {
        val keys = activePreloads.keys.toList()
        for (k in keys) {
            cancelPreload(k)
        }
    }

    private fun namedDaemonFactory(prefix: String): ThreadFactory {
        val seq = AtomicInteger(1)
        return ThreadFactory { r ->
            Thread(r, "$prefix-${seq.getAndIncrement()}").apply { isDaemon = true }
        }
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
            activeSockets.add(client)
            try {
                pool.execute { handleClient(client, remoteIp) }
            } catch (_: RejectedExecutionException) {
                activeSockets.remove(client)
                try {
                    val out = client.getOutputStream()
                    sendBusy503(out)
                } catch (_: Exception) {
                } finally {
                    try {
                        client.close()
                    } catch (_: Exception) {
                    }
                }
            }
        }
    }

    private fun sendBusy503(output: OutputStream) {
        val body = jsonError("Gateway busy; retry shortly").toString().toByteArray(StandardCharsets.UTF_8)
        val headers = StringBuilder()
            .append("HTTP/1.1 503 Service Unavailable\r\n")
            .append("Content-Type: application/json; charset=utf-8\r\n")
            .append("Content-Length: ${body.size}\r\n")
            .append("Retry-After: 1\r\n")
            .append("Cache-Control: no-store\r\n")
            .appendCorsHeaders()
            .append("Connection: close\r\n\r\n")
            .toString()
        output.write(headers.toByteArray(StandardCharsets.ISO_8859_1))
        output.write(body)
        output.flush()
    }

    private fun handleClient(socket: Socket, remoteIp: String) {
        var socketHandedOff = false
        try {
            val rawOut = socket.getOutputStream()
            val input = BufferedInputStream(socket.getInputStream(), 16 * 1024)
            val output = BufferedOutputStream(rawOut, 64 * 1024)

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

            if (method == "OPTIONS") {
                sendCorsPreflight(output)
                return
            }

            val path = rawTarget.substringBefore('?')
            val queryStr = if ('?' in rawTarget) rawTarget.substringAfter('?') else ""
            val query = parseQueryParams(queryStr)

            if (path.startsWith("/stream/") && (method == "GET" || method == "HEAD")) {
                try {
                    socket.soTimeout = STREAM_SOCKET_TIMEOUT_MS
                } catch (_: Exception) {
                }
                // Offload long-lived streams to dedicated bounded stream pool when possible
                val sPool = streamExecutor
                if (sPool != null && !sPool.isShutdown) {
                    val transferred = try {
                        sPool.execute {
                            try {
                                handleStream(socket, method == "HEAD", path, headers, output, rawOut)
                            } catch (_: SocketException) {
                            } catch (e: Exception) {
                                diagnosticsProvider.log("W", TAG, "Stream error from $remoteIp: ${e.message}")
                            } finally {
                                activeSockets.remove(socket)
                                try {
                                    socket.close()
                                } catch (_: Exception) {
                                }
                            }
                        }
                        true
                    } catch (_: RejectedExecutionException) {
                        sendBusy503(output)
                        false
                    }
                    if (transferred) {
                        socketHandedOff = true
                        return // stream worker owns socket lifecycle now
                    }
                    return
                }
                handleStream(socket, method == "HEAD", path, headers, output, rawOut)
                return
            }

            val transferEncoding = headers["transfer-encoding"]?.lowercase(Locale.US).orEmpty()
            val isChunked = transferEncoding.contains("chunked")
            val contentLengthHeader = headers["content-length"]

            val bodyBytes = if (method == "POST") {
                if (isChunked) {
                    if (headers["expect"]?.equals("100-continue", ignoreCase = true) == true) {
                        output.write("HTTP/1.1 100 Continue\r\n\r\n".toByteArray(StandardCharsets.ISO_8859_1))
                        output.flush()
                    }
                    readChunkedBytes(input, MAX_REQUEST_BODY_BYTES) ?: run {
                        sendJson(output, 413, "Payload Too Large", jsonError("Request body exceeds ${MAX_REQUEST_BODY_BYTES} bytes"))
                        return
                    }
                } else if (contentLengthHeader != null) {
                    val parsedLen = contentLengthHeader.trim().toLongOrNull()
                    if (parsedLen == null || parsedLen < 0L) {
                        sendJson(output, 400, "Bad Request", jsonError("Invalid Content-Length"))
                        return
                    }
                    if (parsedLen > MAX_REQUEST_BODY_BYTES.toLong()) {
                        sendJson(output, 413, "Payload Too Large", jsonError("Request body exceeds ${MAX_REQUEST_BODY_BYTES} bytes"))
                        return
                    }
                    if (headers["expect"]?.equals("100-continue", ignoreCase = true) == true) {
                        output.write("HTTP/1.1 100 Continue\r\n\r\n".toByteArray(StandardCharsets.ISO_8859_1))
                        output.flush()
                    }
                    if (parsedLen > 0L) readFixedBytes(input, parsedLen.toInt()) else ByteArray(0)
                } else {
                    ByteArray(0)
                }
            } else {
                ByteArray(0)
            }

            routeRequest(socket, method, path, query, headers, bodyBytes, remoteIp, output, rawOut)
        } catch (_: SocketException) {
            // Client closed connection (common during seeking)
        } catch (e: Exception) {
            diagnosticsProvider.log("W", TAG, "Request error from $remoteIp: ${e.message}")
        } finally {
            if (!socketHandedOff) {
                activeSockets.remove(socket)
                try {
                    socket.close()
                } catch (_: Exception) {
                }
            }
        }
    }

    private fun routeRequest(
        clientSocket: Socket,
        method: String,
        path: String,
        query: Map<String, String>,
        headers: Map<String, String>,
        bodyBytes: ByteArray,
        remoteIp: String,
        output: OutputStream,
        rawOutput: OutputStream
    ) {
        // Stream route fallback (if streamExecutor was null)
        if (path.startsWith("/stream/") && (method == "GET" || method == "HEAD")) {
            handleStream(clientSocket, method == "HEAD", path, headers, output, rawOutput)
            return
        }

        // Public routes (minimal unauthenticated footprint: no pairedDeviceFingerprints)
        when {
            method == "GET" && path == "/api/v1/ping" -> {
                touchActivity()
                val telemetry = try {
                    pingTelemetryProvider()
                } catch (_: Exception) {
                    JSONObject()
                }
                val obj = JSONObject().apply {
                    put("deviceId", securityManager.deviceId)
                    put("deviceName", deviceNameProvider())
                    put("protocolVersion", PROTOCOL_VERSION)
                    put("apiRevision", API_REVISION)
                    put("relayVersion", appVersion)
                    put("engineReady", engineBackend.isReady())
                    put("activeStreams", activeStreams.get())
                    put("thermalStatus", telemetry.optString("thermalStatus", "OK"))
                    if (telemetry.has("batteryPct")) put("batteryPct", telemetry.optInt("batteryPct", -1))
                    if (telemetry.has("charging")) put("charging", telemetry.optBoolean("charging", false))
                    put(
                        "capabilities",
                        JSONArray(
                            listOf(
                                "udp_discovery_v2",
                                "session_drop",
                                "preload_cancel",
                                "cache_runway",
                                "stall_prediction",
                                "auto_profile",
                                "ebml_v2"
                            )
                        )
                    )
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

        // Authenticated API v1 routes (accept X-Nuvio-Token or Authorization: Bearer <token>)
        val bearerToken = headers["authorization"]?.let { auth ->
            if (auth.startsWith("Bearer ", ignoreCase = true)) {
                auth.substring(7).trim().takeIf { it.isNotEmpty() }
            } else {
                null
            }
        }
        val authToken = headers["x-nuvio-token"]?.trim()?.takeIf { it.isNotEmpty() } ?: bearerToken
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
                onStreamActivity()
                handlePrepareTorrent(bodyBytes, pairedDevice.tvId, headers["host"], output)
            }

            method == "GET" && path == "/api/v1/torrents/stat" -> {
                val hash = query["hash"]?.lowercase(Locale.US)?.trim().orEmpty()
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
                val hash = json.optString("hash", "").lowercase(Locale.US).trim()
                val sessionId = json.optString("sessionId", "").trim().ifEmpty { null }
                val force = json.optBoolean("force", false)
                if (hash.isBlank()) {
                    sendJson(output, 400, "Bad Request", jsonError("Missing hash"))
                    return
                }
                val invalidated = if (force) {
                    securityManager.streamTokens.invalidateByHash(hash)
                } else {
                    securityManager.streamTokens.invalidateBySession(pairedDevice.tvId, hash, sessionId)
                }
                val closedStreams = if (force) {
                    closeActiveStreams(hash)
                } else {
                    closeActiveStreams(hash, tvId = pairedDevice.tvId, sessionId = sessionId)
                }
                val hasRemaining = !force && securityManager.streamTokens.hasActiveTokensForHash(hash)
                var dropped = false
                if (!hasRemaining) {
                    cancelPreload(hash)
                    dropped = engineBackend.dropTorrent(hash)
                    healthEngine.clearHash(hash)
                    probeCacheByHash.remove(hash)
                    rangeTelemetry.clearHash(hash)
                }
                val remainingSessions = if (hasRemaining) 1 else 0
                diagnosticsProvider.log(
                    "I",
                    TAG,
                    "Drop request hash=$hash tv=${pairedDevice.tvId} session=${sessionId ?: "-"} (engineDropped=$dropped, closedStreams=$closedStreams, remaining=$remainingSessions, tokensInvalidated=$invalidated)"
                )
                sendJson(
                    output,
                    200,
                    "OK",
                    JSONObject().apply {
                        put("ok", if (hasRemaining) true else dropped)
                        put("hash", hash)
                        put("engineDropped", dropped)
                        put("closedStreams", closedStreams)
                        put("remainingSessions", remainingSessions)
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
            val req = try {
                securityManager.createPendingPairRequest(tvId, tvName, remoteIp)
            } catch (e: PairRateLimitException) {
                diagnosticsProvider.log("W", TAG, "Pair request rate-limited from $remoteIp: ${e.message}")
                sendJson(
                    output,
                    429,
                    "Too Many Requests",
                    JSONObject().apply {
                        put("paired", false)
                        put("error", e.message ?: "Too many pairing requests")
                        put("retryAfterSec", 60)
                    }
                )
                return
            }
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
        val rawHash = json.optString("infoHash", "").lowercase(Locale.US).trim()
        val magnetUri = json.optString("magnetUri", "").trim()
        val trackersArr = json.optJSONArray("trackers")
        val requestedFileIdx = if (json.has("fileIdx") && !json.isNull("fileIdx")) json.optInt("fileIdx", -1) else -1
        val isOneBased = json.optString("indexBase", "0").trim() == "1"
        val season = if (json.has("season") && !json.isNull("season")) json.optInt("season", -1).takeIf { it >= 0 } else null
        val episode = if (json.has("episode") && !json.isNull("episode")) json.optInt("episode", -1).takeIf { it > 0 } else null
        val hintFilename = json.optString("hintFilename", "").trim().ifEmpty { null }
        val sessionId = json.optString("sessionId", "").trim().ifEmpty {
            "sess-${UUID.randomUUID().toString().take(12)}"
        }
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
        val resolvedHash = stat.hash.ifBlank { infoHash }.lowercase(Locale.US)

        // Adaptive metadata wait: 250ms -> 500ms capped at metadataWaitTimeoutMs
        if (stat.files.isEmpty()) {
            val deadline = System.currentTimeMillis() + metadataWaitTimeoutMs.coerceAtLeast(0L)
            var attempt = 0
            while (System.currentTimeMillis() < deadline && running.get()) {
                val stepMs = if (attempt < 4) 250L else 500L
                val remaining = deadline - System.currentTimeMillis()
                if (remaining <= 0L) break
                try {
                    Thread.sleep(minOf(stepMs, remaining))
                } catch (_: InterruptedException) {
                    break
                }
                attempt++
                val refreshed = engineBackend.getTorrentStat(resolvedHash)
                if (refreshed != null) {
                    stat = refreshed
                    if (refreshed.files.isNotEmpty()) break
                }
            }
        }
        val metadataReady = stat.files.isNotEmpty()

        val chosenFile: TorrentFileInfo? = TorrServerClient.pickBestVideoFile(
            files = stat.files,
            requestedIdx = requestedFileIdx.takeIf { it >= 0 },
            season = season,
            episode = episode,
            isOneBased = isOneBased,
            hintFilename = hintFilename
        )
        val torrServerFileId = chosenFile?.id ?: if (requestedFileIdx >= 0) {
            if (isOneBased) requestedFileIdx.coerceAtLeast(1) else requestedFileIdx + 1
        } else {
            1
        }
        val zeroBasedFileIdx = if (chosenFile != null) {
            stat.files.indexOf(chosenFile).takeIf { it >= 0 } ?: (torrServerFileId - 1).coerceAtLeast(0)
        } else {
            (torrServerFileId - 1).coerceAtLeast(0)
        }
        val fileName = chosenFile?.path?.substringAfterLast('/')?.substringAfterLast('\\')
            ?.takeIf { it.isNotBlank() }
            ?: (hintFilename?.substringAfterLast('/')?.takeIf { it.isNotBlank() }
                ?: (title?.replace(Regex("[^a-zA-Z0-9._-]"), "_")?.take(48)?.plus(".mkv") ?: "video.mkv"))
        val fileSize = chosenFile?.length ?: stat.torrentSize
        val mimeType = resolveVideoContentType(fileName, null)

        if (shouldPreload) {
            cancelStalePreloadsExcept(resolvedHash)
            val preloadTask = Runnable {
                try {
                    engineBackend.preloadTorrentWithCancel(resolvedHash, torrServerFileId, fileName) { conn ->
                        activePreloads[resolvedHash]?.let { prev ->
                            if (prev !== conn) {
                                try {
                                    prev.disconnect()
                                } catch (_: Exception) {
                                }
                            }
                        }
                        activePreloads[resolvedHash] = conn
                    }
                } catch (_: Exception) {
                } finally {
                    activePreloads.remove(resolvedHash)
                }
            }
            val pool = preloadExecutor
            if (pool != null && !pool.isShutdown) {
                try {
                    pool.execute(preloadTask)
                } catch (_: Exception) {
                }
            } else {
                Thread(preloadTask, "NuvioPreloadWorker").apply {
                    isDaemon = true
                    start()
                }
            }
        }

        val streamTokenEntry = securityManager.streamTokens.mint(resolvedHash, torrServerFileId, tvId, sessionId)
        val encodedName = TorrServerClient.encodePathSegment(fileName)
        val streamPath = "/stream/${streamTokenEntry.token}/$resolvedHash/$torrServerFileId/$encodedName"
        val cleanHost = hostHeader?.trim()?.takeIf { it.isNotEmpty() }
        val streamUrl = if (cleanHost != null) "http://$cleanHost$streamPath" else streamPath

        val audioProbe = if (stat.preloadedBytes >= PROBE_BYTES) {
            probeUpstreamHeader(resolvedHash, torrServerFileId, fileName, deadlineMs = PREPARE_PROBE_DEADLINE_MS).also {
                if (it.isMatroska) probeCacheByHash[resolvedHash] = it
            }
        } else {
            probeCacheByHash[resolvedHash]
                ?: AudioProbeResult(false, emptyList(), emptyList(), null, false, null)
        }

        val (estBps, estSource) = StreamHealthEngine.estimateBitrateDemandBps(
            fileSizeBytes = fileSize,
            ebmlDurationSec = audioProbe.durationSeconds ?: stat.durationSeconds,
            ewmaLanBps = 0.0,
            fileName = fileName,
            torrServerBitRateStr = stat.bitRate
        )
        val estMbps = kotlin.math.round((estBps * 8.0 / 1_000_000.0) * 100.0) / 100.0

        val response = JSONObject().apply {
            put("streamUrl", streamUrl)
            put("streamToken", streamTokenEntry.token)
            put("sessionId", sessionId)
            put("infoHash", resolvedHash)
            put("fileIdx", zeroBasedFileIdx)
            put("torrServerFileId", torrServerFileId)
            put("indexBase", "0")
            put("mimeType", mimeType)
            put("filename", fileName)
            put("fileSizeBytes", fileSize)
            put("metadataReady", metadataReady)
            put("estimatedBitrateMbps", estMbps)
            put("bitrateSource", estSource)
            put("totalPeers", stat.totalPeers)
            put("activePeers", stat.activePeers)
            put("connectedSeeders", stat.connectedSeeders)
            put("preloadBytes", stat.preloadedBytes)
            put("audioProbe", audioProbe.toJson())
        }
        diagnosticsProvider.log(
            "I",
            TAG,
            "Prepared torrent $resolvedHash fileIdx=$zeroBasedFileIdx tsId=$torrServerFileId meta=$metadataReady est=${estMbps}Mbps ($fileName)"
        )
        sendJson(output, 200, "OK", response)
    }

    private fun handleMediaProbe(query: Map<String, String>, output: OutputStream) {
        val hash = query["hash"]?.lowercase(Locale.US)?.trim().orEmpty()
        val rawIndex = query["index"]?.toIntOrNull() ?: 0
        if (hash.isBlank()) {
            sendJson(output, 400, "Bad Request", jsonError("Missing hash parameter"))
            return
        }
        val stat = engineBackend.getTorrentStat(hash)
        val resolvedIndex = if (rawIndex <= 0) {
            TorrServerClient.pickBestVideoFile(stat?.files.orEmpty())?.id ?: 1
        } else {
            rawIndex
        }
        val fileName = stat?.files?.firstOrNull { it.id == resolvedIndex }?.path?.substringAfterLast('/')
            ?.takeIf { it.isNotBlank() } ?: "video.mkv"
        val probe = probeUpstreamHeader(hash, resolvedIndex, fileName, deadlineMs = MEDIA_PROBE_DEADLINE_MS)
        if (probe.isMatroska) {
            probeCacheByHash[hash] = probe
        }
        sendJson(output, 200, "OK", probe.toJson())
    }

    private fun probeUpstreamHeader(
        hash: String,
        index: Int,
        fileName: String,
        deadlineMs: Long = PREPARE_PROBE_DEADLINE_MS
    ): AudioProbeResult {
        val startMs = System.currentTimeMillis()
        return try {
            val url = URL(engineBackend.buildStreamUrl(hash, index, fileName))
            val conn = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = if (deadlineMs <= 1_500L) 1_000 else 2_000
                readTimeout = if (deadlineMs <= 1_500L) 1_000 else 2_500
                useCaches = false
                setRequestProperty("Range", "bytes=0-${PROBE_BYTES - 1}")
                setRequestProperty("Accept-Encoding", "identity")
                setRequestProperty("Connection", "close")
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
                        if (System.currentTimeMillis() - startMs >= deadlineMs) break
                        val read = input.read(buf, totalRead, buf.size - totalRead)
                        if (read <= 0) break
                        totalRead += read
                    }
                }
                if (totalRead <= 0) {
                    AudioProbeResult(false, emptyList(), emptyList(), null, false, null)
                } else {
                    AudioCompatAnalyzer.analyze(buf, totalRead)
                }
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
        clientSocket: Socket,
        isHead: Boolean,
        path: String,
        reqHeaders: Map<String, String>,
        output: OutputStream,
        rawOutput: OutputStream
    ) {
        // /stream/{streamToken}/{infoHash}/{fileIdx}/{filename}
        val segments = path.removePrefix("/stream/").split("/", limit = 4)
        if (segments.size < 4) {
            sendJson(output, 400, "Bad Request", jsonError("Invalid stream path"))
            return
        }
        val streamToken = segments[0]
        val infoHash = segments[1].lowercase(Locale.US).trim()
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
        rangeTelemetry.recordRangeRequest(infoHash, rangeHeader)

        val streamHandle = ActiveStreamHandle(
            infoHash = infoHash,
            tvId = tokenEntry.tvId,
            sessionId = tokenEntry.sessionId,
            clientSocket = clientSocket,
            workerThread = Thread.currentThread()
        )
        activeStreamHandles.add(streamHandle)
        activeStreams.incrementAndGet()
        onStreamActivity()
        touchActivity()

        val reqStartMs = System.currentTimeMillis()
        var conn: HttpURLConnection? = null
        var abortedEarly = false
        var headersSent = false
        try {
            conn = (URL(upstreamUrl).openConnection() as HttpURLConnection).apply {
                requestMethod = if (isHead) "HEAD" else "GET"
                connectTimeout = 8_000
                readTimeout = STREAM_UPSTREAM_READ_TIMEOUT_MS
                useCaches = false
                instanceFollowRedirects = true
                setRequestProperty("Accept-Encoding", "identity")
                setRequestProperty("Connection", "close")
                if (!rangeHeader.isNullOrBlank()) {
                    setRequestProperty("Range", rangeHeader)
                }
            }
            streamHandle.upstreamConn = conn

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
            if (code !in 200..299) {
                // Never forward mismatched upstream Content-Length on error responses
                respHeaders.append("Content-Length: 0\r\n")
            } else if (!contentLength.isNullOrBlank()) {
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
            headersSent = true

            if (!isHead && code in 200..299) {
                val upstreamStream = conn.inputStream
                streamHandle.upstreamStream = upstreamStream
                val buf = ByteArray(64 * 1024)
                var lastTouch = System.currentTimeMillis()
                var recordedFirstByte = false
                while (running.get() && !streamHandle.cancelled.get()) {
                    val readStartNs = System.nanoTime()
                    val read = upstreamStream.read(buf)
                    val upstreamWaitMs = (System.nanoTime() - readStartNs) / 1_000_000.0
                    if (read <= 0 || streamHandle.cancelled.get()) break
                    if (!recordedFirstByte) {
                        recordedFirstByte = true
                        rangeTelemetry.recordTtfb(System.currentTimeMillis() - reqStartMs)
                    }
                    if (upstreamWaitMs >= 5.0) {
                        rangeTelemetry.recordUpstreamWait(upstreamWaitMs)
                    }
                    val writeStartNs = System.nanoTime()
                    rawOutput.write(buf, 0, read)
                    val downstreamWaitMs = (System.nanoTime() - writeStartNs) / 1_000_000.0
                    if (downstreamWaitMs >= 5.0) {
                        rangeTelemetry.recordDownstreamWait(downstreamWaitMs)
                    }
                    recordLanBytes(read.toLong())
                    val now = System.currentTimeMillis()
                    if (now - lastTouch > 2_000L) {
                        tokenEntry.lastActivityMs = now
                        lastActivityMs.set(now)
                        lastTouch = now
                    }
                }
                rawOutput.flush()
            }
        } catch (e: SocketException) {
            // TV closed stream (seek / pause / stop) — normal after headers,
            // but before headers this also catches upstream ConnectException.
            abortedEarly = true
            if (!headersSent && !clientSocket.isClosed) {
                diagnosticsProvider.log("W", TAG, "Stream upstream socket error before headers: ${e.message}")
                try {
                    sendJson(output, 502, "Bad Gateway", jsonError("Upstream stream unavailable"))
                } catch (_: Exception) {
                }
            }
        } catch (e: IOException) {
            abortedEarly = true
            diagnosticsProvider.log("W", TAG, "Stream proxy IO error: ${e.message}")
            if (!headersSent && !clientSocket.isClosed) {
                try {
                    sendJson(output, 502, "Bad Gateway", jsonError("Upstream stream unavailable"))
                } catch (_: Exception) {
                }
            }
        } finally {
            activeStreamHandles.remove(streamHandle)
            if (abortedEarly) {
                rangeTelemetry.recordAbortedStream()
            }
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
        append("Access-Control-Allow-Headers: Content-Type, X-Nuvio-Token, Authorization, Range, Cache-Control, Pragma\r\n")
        append("Access-Control-Expose-Headers: Content-Range, Content-Length, Accept-Ranges\r\n")
        append("Access-Control-Allow-Private-Network: true\r\n")
        append("Access-Control-Max-Age: 600\r\n")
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
        val normHash = stat.hash.lowercase(Locale.US).trim()
        val cachedProbe = probeCacheByHash[normHash]
        val rt = rangeTelemetry.snapshot()
        val telemetry = try {
            pingTelemetryProvider()
        } catch (_: Exception) {
            JSONObject()
        }
        val primaryFile = TorrServerClient.pickBestVideoFile(stat.files)
        val health = healthEngine.recordAndEvaluate(
            StreamSampleInput(
                hash = normHash,
                nowMs = System.currentTimeMillis(),
                downloadBps = stat.downloadSpeedBps,
                lanThroughputBps = getLanSpeedBps(),
                fileSizeBytes = primaryFile?.length ?: stat.torrentSize,
                ebmlDurationSec = cachedProbe?.durationSeconds ?: stat.durationSeconds,
                fileName = primaryFile?.path ?: stat.title,
                torrServerBitRateStr = stat.bitRate,
                connectedSeeders = stat.connectedSeeders,
                activePeers = stat.activePeers,
                totalPeers = stat.totalPeers,
                cacheFilledBytes = cache?.filledBytes ?: 0L,
                cacheCapacityBytes = cache?.capacityBytes ?: 0L,
                activeReaderPiece = cache?.activeReaderPiece ?: -1,
                contiguousAheadBytes = cache?.contiguousAheadBytes ?: 0L,
                contiguousAheadPieces = cache?.contiguousAheadPieces ?: 0,
                frontierPieceCompletePct = cache?.frontierPieceCompletePct ?: 0.0,
                chunksReadUseful = stat.chunksReadUseful,
                chunksReadWasted = stat.chunksReadWasted,
                thermalStatus = telemetry.optString("thermalStatus", "OK"),
                engineReady = engineBackend.isReady(),
                hasRiskyOnlyAudio = cachedProbe?.hasRiskyOnlyAudio ?: false,
                upstreamWaitAvgMs = rt.upstreamWaitAvgMs,
                downstreamWaitAvgMs = rt.downstreamWaitAvgMs,
                activeStreams = activeStreams.get()
            )
        )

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
            put("pendingPeers", stat.pendingPeers)
            put("halfOpenPeers", stat.halfOpenPeers)
            put("preloadSize", stat.preloadSize)
            put("preloadedBytes", stat.preloadedBytes)
            put("torrentSize", stat.torrentSize)
            put("loadedSize", stat.loadedSize)
            put("chunksReadUseful", stat.chunksReadUseful)
            put("chunksReadWasted", stat.chunksReadWasted)
            put("piecesDirtiedGood", stat.piecesDirtiedGood)
            put("piecesDirtiedBad", stat.piecesDirtiedBad)
            if (cache != null) {
                put("cacheUsedBytes", cache.filledBytes)
                put("cacheCapacityBytes", cache.capacityBytes)
                put("pieceLengthBytes", cache.pieceLengthBytes)
                put("activeReaderPiece", cache.activeReaderPiece)
                put("contiguousAheadBytes", cache.contiguousAheadBytes)
                put("contiguousAheadPieces", cache.contiguousAheadPieces)
                put("frontierPieceCompletePct", cache.frontierPieceCompletePct)
            }
            put("ewmaFastDlBps", health.ewmaFastDlBps.toLong())
            put("ewmaSlowDlBps", health.ewmaSlowDlBps.toLong())
            put("mpcDlBps", health.mpcDlBps.toLong())
            put("estimatedBitrateMbps", kotlin.math.round(health.estimatedBitrateMbps * 100.0) / 100.0)
            put("bitrateSource", health.bitrateSource)
            put("runwaySec", kotlin.math.round(health.contiguousRunwaySec * 10.0) / 10.0)
            put("predictedStallSec", if (health.predictedStallSec >= 0.0) kotlin.math.round(health.predictedStallSec * 10.0) / 10.0 else -1.0)
            put("headOfLineBlocked", health.headOfLineBlocked)
            put("wastedChunkRatio", kotlin.math.round(health.wastedChunkRatio * 1000.0) / 1000.0)
            put("ttfbMs", rt.ttfbMs)
            put("upstreamWaitAvgMs", kotlin.math.round(rt.upstreamWaitAvgMs * 10.0) / 10.0)
            put("downstreamWaitAvgMs", kotlin.math.round(rt.downstreamWaitAvgMs * 10.0) / 10.0)
            put("rangeRequestCount", rt.rangeRequestCount)
            put("abortedStreamCount", rt.abortedStreamCount)
            put("seekCount", rt.seekCount)
            put("diagnosis", health.diagnosis.toJson())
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

    private fun readChunkedBytes(input: InputStream, maxBytes: Int): ByteArray? {
        val out = ByteArrayOutputStream()
        while (true) {
            val sizeLine = readLineAscii(input) ?: break
            val hexSize = sizeLine.substringBefore(';').trim()
            val chunkSize = hexSize.toIntOrNull(16) ?: break
            if (chunkSize == 0) {
                // Consume optional trailing headers until blank line
                while (true) {
                    val trailer = readLineAscii(input) ?: break
                    if (trailer.isEmpty()) break
                }
                break
            }
            if (chunkSize < 0 || out.size() + chunkSize > maxBytes) {
                return null
            }
            var remaining = chunkSize
            val buf = ByteArray(minOf(remaining, 8192))
            while (remaining > 0) {
                val read = input.read(buf, 0, minOf(remaining, buf.size))
                if (read <= 0) return out.toByteArray()
                out.write(buf, 0, read)
                remaining -= read
            }
            // Consume trailing CRLF after chunk data
            readLineAscii(input)
        }
        return out.toByteArray()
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
        val sb = if (magnetUri.startsWith("magnet:", ignoreCase = true)) {
            StringBuilder(magnetUri)
        } else {
            StringBuilder("magnet:?xt=urn:btih:$infoHash").apply {
                if (!title.isNullOrBlank()) {
                    append("&dn=").append(URLEncoder.encode(title, "UTF-8"))
                }
            }
        }

        if (trackers != null && trackers.length() > 0) {
            val existingRaw = sb.toString()
            val existingTrackers = Regex("(?i)[?&]tr=([^&]+)")
                .findAll(existingRaw)
                .map { m ->
                    val raw = m.groupValues[1]
                    try {
                        URLDecoder.decode(raw, "UTF-8").lowercase(Locale.US)
                    } catch (_: Exception) {
                        raw.lowercase(Locale.US)
                    }
                }
                .toMutableSet()

            for (i in 0 until trackers.length()) {
                val tr = trackers.optString(i, "").trim()
                if (tr.isEmpty()) continue
                val norm = tr.lowercase(Locale.US)
                if (existingTrackers.add(norm)) {
                    sb.append("&tr=").append(URLEncoder.encode(tr, "UTF-8"))
                }
            }
        }
        return sb.toString()
    }

    private fun extractInfoHashFromMagnet(magnet: String): String {
        val match = Regex("(?i)xt=urn:btih:([a-f0-9]{40}|[a-z2-7]{32})").find(magnet)
        return match?.groupValues?.get(1)?.lowercase(Locale.US).orEmpty()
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
        const val API_REVISION = 2
        const val DEFAULT_METADATA_WAIT_TIMEOUT_MS = 12_000L
        const val DEFAULT_MAX_CONTROL_THREADS = 32
        const val DEFAULT_MAX_CONTROL_QUEUE = 64
        const val DEFAULT_MAX_STREAM_THREADS = 16
        const val DEFAULT_MAX_STREAM_QUEUE = 16
        private const val SOCKET_TIMEOUT_MS = 30_000
        private const val STREAM_SOCKET_TIMEOUT_MS = 120_000
        private const val STREAM_UPSTREAM_READ_TIMEOUT_MS = 90_000
        private const val PREPARE_PROBE_DEADLINE_MS = 1_500L
        private const val MEDIA_PROBE_DEADLINE_MS = 4_000L
        private const val MAX_HEADER_LINE_BYTES = 8 * 1024
        private const val MAX_REQUEST_BODY_BYTES = 1024 * 1024
        private const val PROBE_BYTES = 256 * 1024
        const val MAX_SPEEDTEST_BYTES: Long = 64L * 1024L * 1024L

        private val SPEEDTEST_BUFFER = ByteArray(64 * 1024) { i -> (i and 0xFF).toByte() }
    }
}
