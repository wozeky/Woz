package com.nuviorelay.engine

import android.content.Context
import android.os.Looper
import com.nuviorelay.core.DiagnosticsCollector
import com.nuviorelay.core.EngineProfileMapper
import com.nuviorelay.core.RelayConfig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.util.ArrayDeque
import kotlin.math.pow

class TorrServerProcessManager(
    private val context: Context,
    private val diagnostics: DiagnosticsCollector,
    private val configProvider: () -> RelayConfig,
    private val activeStreamsProvider: () -> Int = { 0 },
    private val resolvedSettingsProvider: (RelayConfig) -> com.nuviorelay.core.ResolvedEngineSettings = { it.resolve() }
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val recentOutputLock = Any()
    private val recentOutputLines = ArrayDeque<String>(RECENT_OUTPUT_LIMIT + 2)

    @Volatile
    private var process: Process? = null

    @Volatile
    private var stopping = false

    @Volatile
    private var restartCount = 0

    @Volatile
    private var healthySinceMs = 0L

    @Volatile
    private var pendingConfig: RelayConfig? = null

    @Volatile
    private var pendingSettingsOverride: com.nuviorelay.core.ResolvedEngineSettings? = null

    private var watchdogJob: Job? = null

    private val _ready = MutableStateFlow(false)
    val ready: StateFlow<Boolean> = _ready.asStateFlow()

    val dataDir: File by lazy {
        File(context.filesDir, "torrserver").apply { mkdirs() }
    }

    val cacheDir: File by lazy {
        File(dataDir, "cache").apply { mkdirs() }
    }

    val client: TorrServerClient = TorrServerClient(
        baseUrlProvider = { "http://127.0.0.1:${configProvider().enginePort}" }
    )

    val monitorClient: TorrServerClient = TorrServerClient(
        baseUrlProvider = { "http://127.0.0.1:${configProvider().enginePort}" },
        connectTimeoutMs = 4_000,
        readTimeoutMs = 6_000
    )

    fun start(): Boolean {
        stopping = false
        restartCount = 0
        pendingConfig = null
        pendingSettingsOverride = null
        diagnostics.updateMetrics { it.copy(engineRestarts = 0, lastError = null) }
        val ok = launchAndWaitReady()
        if (ok) {
            startWatchdog()
        }
        return ok
    }

    fun stop() {
        stopping = true
        pendingConfig = null
        pendingSettingsOverride = null
        watchdogJob?.cancel()
        watchdogJob = null
        healthySinceMs = 0L
        _ready.value = false
        diagnostics.updateMetrics { it.copy(engineReady = false) }
        val onMainThread = isMainThread()
        if (!onMainThread) {
            try {
                client.shutdown()
            } catch (_: Exception) {
            }
        }
        destroyProcess(allowBlockingWait = !onMainThread)
        diagnostics.info(TAG, "TorrServer stopped")
    }

    fun hasPendingConfig(): Boolean = pendingConfig != null || pendingSettingsOverride != null

    fun applyConfig(
        config: RelayConfig,
        activeStreams: Int = activeStreamsProvider(),
        settingsOverride: com.nuviorelay.core.ResolvedEngineSettings? = null
    ): Boolean {
        if (!_ready.value) return false
        val resolved = settingsOverride ?: resolvedSettingsProvider(config)
        val desiredSets = EngineProfileMapper.toBtSetsJson(config, cacheDir.absolutePath, resolved)
        val currentSets = client.getSettings()
        if (currentSets != null && btRelevantSettingsEqual(currentSets, desiredSets)) {
            pendingConfig = null
            pendingSettingsOverride = null
            diagnostics.info(TAG, "BTSets unchanged; skipping settings update")
            return true
        }
        // CRITICAL (verified from YouROK/TorrServer@MatriX.152 apihelper.go:SetSettings):
        // POST /settings drops ALL active torrents and disconnects BT client for ~2s.
        // Defer updates until idle so active playback is never interrupted.
        if (activeStreams > 0) {
            pendingConfig = config
            pendingSettingsOverride = resolved
            diagnostics.info(
                TAG,
                "Deferring BTSets update until idle (activeStreams=$activeStreams, profile=${config.cacheProfile.name}, cache=${resolved.cacheMb}MB)"
            )
            return true
        }
        val body = EngineProfileMapper.toSettingsRequestBody(config, cacheDir.absolutePath, resolved)
        val ok = client.updateSettings(body)
        if (ok) {
            pendingConfig = null
            pendingSettingsOverride = null
            diagnostics.info(
                TAG,
                "Applied BTSets profile=${config.cacheProfile.name} cache=${resolved.cacheMb}MB conn=${resolved.connectionsLimit} disk=${resolved.useDiskCache}"
            )
        } else {
            diagnostics.warn(TAG, "Failed to apply BTSets settings to TorrServer")
        }
        return ok
    }

    fun flushPendingConfigIfIdle(
        activeStreams: Int = activeStreamsProvider(),
        settingsOverride: com.nuviorelay.core.ResolvedEngineSettings? = null
    ): Boolean {
        if (activeStreams > 0 || !_ready.value) return false
        val cfg = pendingConfig ?: return false
        val freshOverride = settingsOverride ?: resolvedSettingsProvider(cfg)
        return applyConfig(cfg, activeStreams = 0, settingsOverride = freshOverride)
    }

    private fun btRelevantSettingsEqual(current: org.json.JSONObject, desired: org.json.JSONObject): Boolean {
        val longKeys = listOf("CacheSize")
        val intKeys = listOf("ReaderReadAHead", "PreloadCache", "ConnectionsLimit", "UploadRateLimit", "TorrentDisconnectTimeout")
        val boolKeys = listOf("UseDisk", "RemoveCacheOnDrop", "DisableUpload", "EnableBonjour")
        val stringKeys = listOf("TorrentsSavePath")

        for (k in longKeys) {
            if (!current.has(k) || current.optLong(k, Long.MIN_VALUE) != desired.optLong(k)) return false
        }
        for (k in intKeys) {
            if (!current.has(k) || current.optInt(k, Int.MIN_VALUE) != desired.optInt(k)) return false
        }
        for (k in boolKeys) {
            if (!current.has(k) || current.optBoolean(k) != desired.optBoolean(k)) return false
        }
        for (k in stringKeys) {
            if (!current.has(k) || current.optString(k, "\u0000") != desired.optString(k)) return false
        }
        return true
    }

    fun clearDiskCache(): Boolean {
        return try {
            val wasRunningWithDisk = _ready.value && configProvider().useDiskCache
            if (wasRunningWithDisk) {
                // Drop active torrents first so TorrServer releases open cache files
                try {
                    client.listTorrents().forEach { t ->
                        client.dropTorrent(t.hash)
                    }
                } catch (_: Exception) {
                }
                stop()
            }
            if (cacheDir.exists()) {
                cacheDir.listFiles()?.forEach { it.deleteRecursively() }
            }
            if (wasRunningWithDisk) {
                start()
            }
            diagnostics.info(TAG, "Cleared TorrServer cache directory")
            true
        } catch (e: Exception) {
            diagnostics.warn(TAG, "Failed to clear cache dir: ${e.message}")
            false
        }
    }

    private fun launchAndWaitReady(): Boolean {
        val binary = File(context.applicationInfo.nativeLibraryDir, BINARY_NAME)
        if (!binary.exists()) {
            val msg = "Missing native binary: ${binary.absolutePath}"
            diagnostics.error(TAG, msg)
            diagnostics.updateMetrics { it.copy(engineReady = false, lastError = msg) }
            return false
        }

        val config = configProvider()
        // Note: omit --httpauth when false (default is false in MatriX.152 arg.MustParse)
        val cmd = listOf(
            binary.absolutePath,
            "-p", config.enginePort.toString(),
            "--ip", "127.0.0.1",
            "-d", dataDir.absolutePath
        )

        destroyProcess()

        // Gracefully shut down any orphaned TorrServer instance listening on the same port
        if (client.echo()) {
            diagnostics.warn(TAG, "Orphaned TorrServer detected on :${config.enginePort}; shutting it down before start")
            client.shutdown()
            val shutdownDeadline = System.currentTimeMillis() + 2_000L
            while (System.currentTimeMillis() < shutdownDeadline && client.echo()) {
                Thread.sleep(100L)
            }
        }

        dataDir.mkdirs()
        cacheDir.mkdirs()
        synchronized(recentOutputLock) {
            recentOutputLines.clear()
        }

        return try {
            diagnostics.info(TAG, "Starting TorrServer on 127.0.0.1:${config.enginePort}")
            val pb = ProcessBuilder(cmd)
                .directory(dataDir)
                .redirectErrorStream(true)
            pb.environment()["HOME"] = dataDir.absolutePath
            pb.environment()["TMPDIR"] = context.cacheDir.absolutePath

            val proc = pb.start()
            process = proc
            pipeOutput(proc)

            var failureReason: String? = null
            val deadline = System.currentTimeMillis() + START_TIMEOUT_MS
            while (System.currentTimeMillis() < deadline && !stopping) {
                if (!proc.isAlive) {
                    // Allow output reader a brief moment to capture the final stderr line
                    try {
                        Thread.sleep(120L)
                    } catch (_: InterruptedException) {
                    }
                    val exit = try { proc.exitValue() } catch (_: Exception) { -1 }
                    val tail = lastOutputLine()
                    val msg = if (tail != null) {
                        "TorrServer exited (code $exit): $tail"
                    } else {
                        "TorrServer exited prematurely with code $exit"
                    }
                    diagnostics.error(TAG, msg)
                    failureReason = msg
                    break
                }
                if (client.echo()) {
                    if (!proc.isAlive) {
                        val exit = try { proc.exitValue() } catch (_: Exception) { -1 }
                        val tail = lastOutputLine()
                        val msg = if (tail != null) {
                            "TorrServer child exited (code $exit): $tail"
                        } else {
                            "TorrServer responded to echo but child exited with code $exit"
                        }
                        diagnostics.error(TAG, msg)
                        failureReason = msg
                        break
                    }
                    _ready.value = true
                    healthySinceMs = System.currentTimeMillis()
                    diagnostics.updateMetrics { it.copy(engineReady = true, lastError = null) }
                    diagnostics.info(TAG, "TorrServer ready on loopback 127.0.0.1:${config.enginePort}")
                    applyConfig(config, activeStreams = 0)
                    return true
                }
                Thread.sleep(250L)
            }
            _ready.value = false
            healthySinceMs = 0L
            if (stopping) {
                diagnostics.updateMetrics { it.copy(engineReady = false) }
            } else {
                val finalErr = failureReason ?: "TorrServer start timeout (${START_TIMEOUT_MS / 1000L}s)"
                diagnostics.updateMetrics { it.copy(engineReady = false, lastError = finalErr) }
            }
            destroyProcess()
            false
        } catch (e: Exception) {
            val msg = "Failed to launch TorrServer: ${e.message}"
            diagnostics.error(TAG, msg)
            _ready.value = false
            healthySinceMs = 0L
            diagnostics.updateMetrics { it.copy(engineReady = false, lastError = msg) }
            false
        }
    }

    private fun pipeOutput(proc: Process) {
        scope.launch {
            try {
                BufferedReader(InputStreamReader(proc.inputStream)).use { reader ->
                    while (isActive) {
                        val line = reader.readLine() ?: break
                        val trimmed = line.trim()
                        if (trimmed.isNotEmpty()) {
                            synchronized(recentOutputLock) {
                                while (recentOutputLines.size >= RECENT_OUTPUT_LIMIT) {
                                    recentOutputLines.pollFirst()
                                }
                                recentOutputLines.addLast(trimmed)
                            }
                            diagnostics.info("TorrServer", trimmed)
                        }
                    }
                }
            } catch (_: Exception) {
            }
        }
    }

    private fun lastOutputLine(): String? = synchronized(recentOutputLock) {
        recentOutputLines.peekLast()
    }

    private fun isMainThread(): Boolean {
        return try {
            Looper.getMainLooper()?.thread === Thread.currentThread()
        } catch (_: Throwable) {
            false
        }
    }

    private fun startWatchdog() {
        watchdogJob?.cancel()
        watchdogJob = scope.launch {
            var cycle = 0
            var unresponsiveStreak = 0
            while (isActive && !stopping) {
                delay(2_000L)
                cycle++
                val proc = process
                val dead = proc == null || !proc.isAlive

                var frozen = false
                if (!dead && cycle % FREEZE_PROBE_EVERY_CYCLES == 0) {
                    val echoOk = monitorClient.echo(timeoutMs = 4_000)
                    val apiOk = echoOk && monitorClient.listTorrentsOrNull() != null
                    if (!echoOk || !apiOk) {
                        unresponsiveStreak++
                        diagnostics.warn(
                            TAG,
                            "TorrServer responsiveness probe failed ($unresponsiveStreak/$MAX_UNRESPONSIVE_PROBES, echo=$echoOk, api=$apiOk)"
                        )
                        if (unresponsiveStreak >= MAX_UNRESPONSIVE_PROBES) {
                            frozen = true
                        }
                    } else {
                        unresponsiveStreak = 0
                        if (healthySinceMs > 0L &&
                            restartCount > 0 &&
                            System.currentTimeMillis() - healthySinceMs >= RESTART_RESET_UPTIME_MS
                        ) {
                            restartCount = 0
                            diagnostics.info(TAG, "TorrServer healthy for 10m; reset restart backoff counter")
                        }
                    }
                }

                if (dead || frozen) {
                    _ready.value = false
                    healthySinceMs = 0L
                    unresponsiveStreak = 0
                    diagnostics.updateMetrics { it.copy(engineReady = false) }
                    if (stopping) break
                    if (restartCount >= MAX_RESTARTS) {
                        val reason = if (frozen) "unresponsive" else "crashed"
                        val msg = "TorrServer $reason $MAX_RESTARTS times; giving up"
                        diagnostics.error(TAG, msg)
                        diagnostics.updateMetrics { it.copy(lastError = msg) }
                        break
                    }
                    restartCount++
                    val backoffMs = (1_000L * 2.0.pow(restartCount - 1)).toLong().coerceAtMost(8_000L)
                    val causeLabel = if (frozen) "appears frozen (API unresponsive)" else "exited unexpectedly"
                    diagnostics.warn(TAG, "TorrServer $causeLabel; restart #$restartCount in ${backoffMs}ms")
                    diagnostics.updateMetrics { it.copy(engineRestarts = restartCount) }
                    if (frozen) {
                        destroyProcess()
                    }
                    delay(backoffMs)
                    if (!stopping) {
                        launchAndWaitReady()
                    }
                }
            }
        }
    }

    private fun destroyProcess(allowBlockingWait: Boolean = true) {
        val proc = process
        process = null
        if (proc != null) {
            try {
                proc.destroy()
                if (allowBlockingWait) {
                    var waited = 0L
                    while (proc.isAlive && waited < 1_500L) {
                        Thread.sleep(100L)
                        waited += 100L
                    }
                }
                if (proc.isAlive) {
                    proc.destroyForcibly()
                }
            } catch (_: Exception) {
            }
        }
    }

    companion object {
        private const val TAG = "EngineMgr"
        private const val BINARY_NAME = "libtorrserver.so"
        // MatriX.152 runs a synchronous dnsResolve() probe before binding HTTP :8090,
        // which can take >15s on slow LAN/DNS resolvers.
        private const val START_TIMEOUT_MS = 40_000L
        private const val MAX_RESTARTS = 4
        private const val FREEZE_PROBE_EVERY_CYCLES = 5
        private const val MAX_UNRESPONSIVE_PROBES = 5
        private const val RESTART_RESET_UPTIME_MS = 10L * 60L * 1000L
        private const val RECENT_OUTPUT_LIMIT = 8
    }
}
