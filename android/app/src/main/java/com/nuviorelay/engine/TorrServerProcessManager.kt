package com.nuviorelay.engine

import android.content.Context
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
import kotlin.math.pow

class TorrServerProcessManager(
    private val context: Context,
    private val diagnostics: DiagnosticsCollector,
    private val configProvider: () -> RelayConfig
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile
    private var process: Process? = null

    @Volatile
    private var stopping = false

    @Volatile
    private var restartCount = 0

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
        connectTimeoutMs = 2_000,
        readTimeoutMs = 3_000
    )

    fun start(): Boolean {
        stopping = false
        restartCount = 0
        diagnostics.updateMetrics { it.copy(engineRestarts = 0, lastError = null) }
        val ok = launchAndWaitReady()
        if (ok) {
            startWatchdog()
        }
        return ok
    }

    fun stop() {
        stopping = true
        watchdogJob?.cancel()
        watchdogJob = null
        _ready.value = false
        diagnostics.updateMetrics { it.copy(engineReady = false) }
        try {
            client.shutdown()
        } catch (_: Exception) {
        }
        destroyProcess()
        diagnostics.info(TAG, "TorrServer stopped")
    }

    fun applyConfig(config: RelayConfig): Boolean {
        if (!_ready.value) return false
        val desiredSets = EngineProfileMapper.toBtSetsJson(config, cacheDir.absolutePath)
        val currentSets = client.getSettings()
        if (currentSets != null && btRelevantSettingsEqual(currentSets, desiredSets)) {
            diagnostics.info(TAG, "BTSets unchanged; skipping settings update")
            return true
        }
        val body = EngineProfileMapper.toSettingsRequestBody(config, cacheDir.absolutePath)
        val ok = client.updateSettings(body)
        if (ok) {
            diagnostics.info(
                TAG,
                "Applied BTSets profile=${config.cacheProfile.name} cache=${config.resolve().cacheMb}MB disk=${config.useDiskCache}"
            )
        } else {
            diagnostics.warn(TAG, "Failed to apply BTSets settings to TorrServer")
        }
        return ok
    }

    private fun btRelevantSettingsEqual(current: org.json.JSONObject, desired: org.json.JSONObject): Boolean {
        val longKeys = listOf("CacheSize")
        val intKeys = listOf("ReaderReadAHead", "PreloadCache", "ConnectionsLimit", "UploadRateLimit")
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

            val deadline = System.currentTimeMillis() + START_TIMEOUT_MS
            while (System.currentTimeMillis() < deadline && !stopping) {
                if (!proc.isAlive) {
                    val exit = try { proc.exitValue() } catch (_: Exception) { -1 }
                    diagnostics.error(TAG, "TorrServer exited prematurely with code $exit")
                    break
                }
                if (client.echo()) {
                    if (!proc.isAlive) {
                        val exit = try { proc.exitValue() } catch (_: Exception) { -1 }
                        diagnostics.error(TAG, "TorrServer responded to echo but child exited with code $exit")
                        break
                    }
                    _ready.value = true
                    diagnostics.updateMetrics { it.copy(engineReady = true, lastError = null) }
                    diagnostics.info(TAG, "TorrServer ready on loopback 127.0.0.1:${config.enginePort}")
                    applyConfig(config)
                    return true
                }
                Thread.sleep(250L)
            }
            _ready.value = false
            diagnostics.updateMetrics { it.copy(engineReady = false, lastError = "TorrServer start timeout") }
            destroyProcess()
            false
        } catch (e: Exception) {
            val msg = "Failed to launch TorrServer: ${e.message}"
            diagnostics.error(TAG, msg)
            _ready.value = false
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
                        if (line.isNotBlank()) {
                            diagnostics.info("TorrServer", line)
                        }
                    }
                }
            } catch (_: Exception) {
            }
        }
    }

    private fun startWatchdog() {
        watchdogJob?.cancel()
        watchdogJob = scope.launch {
            while (isActive && !stopping) {
                delay(2_000L)
                val proc = process
                if (proc == null || !proc.isAlive) {
                    _ready.value = false
                    diagnostics.updateMetrics { it.copy(engineReady = false) }
                    if (stopping) break
                    if (restartCount >= MAX_RESTARTS) {
                        val msg = "TorrServer crashed $MAX_RESTARTS times; giving up"
                        diagnostics.error(TAG, msg)
                        diagnostics.updateMetrics { it.copy(lastError = msg) }
                        break
                    }
                    restartCount++
                    val backoffMs = (1_000L * 2.0.pow(restartCount - 1)).toLong().coerceAtMost(8_000L)
                    diagnostics.warn(TAG, "TorrServer exited unexpectedly; restart #$restartCount in ${backoffMs}ms")
                    diagnostics.updateMetrics { it.copy(engineRestarts = restartCount) }
                    delay(backoffMs)
                    if (!stopping) {
                        launchAndWaitReady()
                    }
                }
            }
        }
    }

    private fun destroyProcess() {
        val proc = process
        process = null
        if (proc != null) {
            try {
                proc.destroy()
                var waited = 0L
                while (proc.isAlive && waited < 1_500L) {
                    Thread.sleep(100L)
                    waited += 100L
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
        private const val START_TIMEOUT_MS = 15_000L
        private const val MAX_RESTARTS = 3
    }
}
