package com.nuviorelay.core

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class LogEntry(
    val timestampMs: Long,
    val level: String,
    val tag: String,
    val message: String
)

data class LiveMetrics(
    val serviceRunning: Boolean = false,
    val engineReady: Boolean = false,
    val engineRestarts: Int = 0,
    val uptimeSec: Long = 0L,
    val downloadBps: Long = 0L,
    val uploadBps: Long = 0L,
    val connectedSeeders: Int = 0,
    val activePeers: Int = 0,
    val totalPeers: Int = 0,
    val cacheUsedBytes: Long = 0L,
    val cacheCapacityBytes: Long = 0L,
    val cacheFillPct: Double = 0.0,
    val activeStreams: Int = 0,
    val lanSpeedBps: Long = 0L,
    val idleRemainingSec: Long = -1L,
    val temperatureC: Float = 0f,
    val thermalStatus: String = "OK",
    val thermalHeadroom: Float = -1f,
    val batteryPct: Int = -1,
    val isCharging: Boolean = false,
    val batteryOptimizationExempt: Boolean = true,
    val contiguousAheadBytes: Long = 0L,
    val runwaySec: Double = 0.0,
    val predictedStallSec: Double = -1.0,
    val upstreamWaitAvgMs: Double = 0.0,
    val downstreamWaitAvgMs: Double = 0.0,
    val rootCause: String = "HEALTHY",
    val rootCauseConfidence: Int = 90,
    val rootCauseDetail: String = "",
    val appRamUsedMb: Long = 0L,
    val sysRamAvailMb: Long = 0L,
    val sysRamTotalMb: Long = 0L,
    val lastError: String? = null
)

class DiagnosticsCollector(
    private val context: Context? = null,
    private val maxEntries: Int = 500
) {
    private val lock = Any()
    private val buffer = ArrayDeque<LogEntry>(maxEntries)

    private val _logs = MutableStateFlow<List<LogEntry>>(emptyList())
    val logs: StateFlow<List<LogEntry>> = _logs.asStateFlow()

    private val _metrics = MutableStateFlow(LiveMetrics())
    val metrics: StateFlow<LiveMetrics> = _metrics.asStateFlow()

    fun log(level: String, tag: String, message: String) {
        val redacted = SecurityManager.redactSecrets(message)
        val entry = LogEntry(
            timestampMs = System.currentTimeMillis(),
            level = level.uppercase(Locale.US),
            tag = tag,
            message = redacted
        )
        synchronized(lock) {
            if (buffer.size >= maxEntries) {
                buffer.removeFirst()
            }
            buffer.addLast(entry)
            _logs.value = buffer.toList()
        }
    }

    fun info(tag: String, message: String) = log("I", tag, message)
    fun warn(tag: String, message: String) = log("W", tag, message)
    fun error(tag: String, message: String) = log("E", tag, message)

    fun clearLogs() {
        synchronized(lock) {
            buffer.clear()
            _logs.value = emptyList()
        }
    }

    fun updateMetrics(transform: (LiveMetrics) -> LiveMetrics) {
        synchronized(lock) {
            val base = refreshDeviceStatsLocked(_metrics.value)
            _metrics.value = transform(base)
        }
    }

    private var lastDeviceStatsRefreshMs: Long = 0L
    private var lastHeadroomReadMs: Long = 0L
    private var cachedHeadroom: Float = -1f

    fun refreshDeviceStats(force: Boolean = false): LiveMetrics {
        synchronized(lock) {
            val updated = refreshDeviceStatsLocked(_metrics.value, force = force)
            _metrics.value = updated
            return updated
        }
    }

    private fun refreshDeviceStatsLocked(current: LiveMetrics, force: Boolean = false): LiveMetrics {
        val ctx = context ?: return current
        val now = System.currentTimeMillis()
        if (!force && lastDeviceStatsRefreshMs > 0L && now - lastDeviceStatsRefreshMs < DEVICE_STATS_CACHE_MS) {
            return current
        }
        lastDeviceStatsRefreshMs = now
        val battery = readBatteryInfo(ctx)
        val thermal = readThermalStatus(ctx)
        val headroom = if (force || lastHeadroomReadMs == 0L || now - lastHeadroomReadMs >= HEADROOM_CACHE_MS) {
            lastHeadroomReadMs = now
            readThermalHeadroom(ctx).also { cachedHeadroom = it }
        } else {
            cachedHeadroom
        }
        val exempt = LocalNetworkPermissionHelper.isIgnoringBatteryOptimizations(ctx)
        val runtime = Runtime.getRuntime()
        val appUsedMb = (runtime.totalMemory() - runtime.freeMemory()) / (1024L * 1024L)
        val memInfo = ActivityManager.MemoryInfo()
        val am = ctx.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        am?.getMemoryInfo(memInfo)
        return current.copy(
            temperatureC = battery.tempC,
            batteryPct = battery.pct,
            isCharging = battery.charging,
            thermalStatus = thermal,
            thermalHeadroom = headroom,
            batteryOptimizationExempt = exempt,
            appRamUsedMb = appUsedMb,
            sysRamAvailMb = memInfo.availMem / (1024L * 1024L),
            sysRamTotalMb = memInfo.totalMem / (1024L * 1024L)
        )
    }

    private data class BatterySnapshot(val tempC: Float, val pct: Int, val charging: Boolean)

    private fun readBatteryInfo(ctx: Context): BatterySnapshot {
        return try {
            val intent = ctx.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            val tenths = intent?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0) ?: 0
            val level = intent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
            val scale = intent?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100
            val pct = if (level >= 0 && scale > 0) ((level * 100f) / scale).toInt().coerceIn(0, 100) else -1
            val status = intent?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
            val charging = status == BatteryManager.BATTERY_STATUS_CHARGING ||
                status == BatteryManager.BATTERY_STATUS_FULL
            BatterySnapshot(tenths / 10f, pct, charging)
        } catch (_: Exception) {
            BatterySnapshot(0f, -1, false)
        }
    }

    private fun readThermalHeadroom(ctx: Context): Float {
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val pm = ctx.getSystemService(Context.POWER_SERVICE) as? PowerManager
                val value = pm?.getThermalHeadroom(30) ?: Float.NaN
                if (value.isFinite() && value >= 0f) value else -1f
            } else {
                -1f
            }
        } catch (_: Exception) {
            -1f
        }
    }

    private fun readThermalStatus(ctx: Context): String {
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val pm = ctx.getSystemService(Context.POWER_SERVICE) as? PowerManager
                when (pm?.currentThermalStatus ?: PowerManager.THERMAL_STATUS_NONE) {
                    PowerManager.THERMAL_STATUS_NONE -> "OK"
                    PowerManager.THERMAL_STATUS_LIGHT -> "LIGHT"
                    PowerManager.THERMAL_STATUS_MODERATE -> "MODERATE"
                    PowerManager.THERMAL_STATUS_SEVERE -> "SEVERE"
                    PowerManager.THERMAL_STATUS_CRITICAL -> "CRITICAL"
                    PowerManager.THERMAL_STATUS_EMERGENCY -> "EMERGENCY"
                    PowerManager.THERMAL_STATUS_SHUTDOWN -> "SHUTDOWN"
                    else -> "OK"
                }
            } else {
                "OK"
            }
        } catch (_: Exception) {
            "OK"
        }
    }

    fun buildReportJson(
        deviceId: String,
        deviceName: String,
        config: RelayConfig,
        appVersion: String
    ): JSONObject {
        val m = refreshDeviceStats()
        val entriesSnapshot = synchronized(lock) { buffer.toList() }
        val logArr = JSONArray()
        for (e in entriesSnapshot) {
            logArr.put(
                JSONObject().apply {
                    put("ts", e.timestampMs)
                    put("level", e.level)
                    put("tag", e.tag)
                    put("message", SecurityManager.redactSecrets(e.message))
                }
            )
        }
        return JSONObject().apply {
            put("appVersion", appVersion)
            put("generatedAtMs", System.currentTimeMillis())
            put("deviceId", deviceId)
            put("deviceName", deviceName)
            put("deviceModel", "${Build.MANUFACTURER} ${Build.MODEL}")
            put("androidSdk", Build.VERSION.SDK_INT)
            put("config", JSONObject().apply {
                put("cacheProfile", config.cacheProfile.name)
                put("cacheMb", config.resolve().cacheMb)
                put("readAheadPct", config.resolve().readAheadPct)
                put("preloadPct", config.resolve().preloadPct)
                put("connectionsLimit", config.resolve().connectionsLimit)
                put("useDiskCache", config.useDiskCache)
                put("removeCacheOnDrop", config.removeCacheOnDrop)
                put("idleShutdownMinutes", config.idleShutdownMinutes)
                put("blockOnMobileData", config.blockOnMobileData)
                put("thermalAutoThrottle", config.thermalAutoThrottle)
                put("enableMdnsDiscovery", config.enableMdnsDiscovery)
                put("gatewayPort", config.gatewayPort)
                put("enginePort", config.enginePort)
            })
            put("metrics", JSONObject().apply {
                put("serviceRunning", m.serviceRunning)
                put("engineReady", m.engineReady)
                put("engineRestarts", m.engineRestarts)
                put("uptimeSec", m.uptimeSec)
                put("downloadBps", m.downloadBps)
                put("uploadBps", m.uploadBps)
                put("connectedSeeders", m.connectedSeeders)
                put("activePeers", m.activePeers)
                put("totalPeers", m.totalPeers)
                put("cacheUsedBytes", m.cacheUsedBytes)
                put("cacheCapacityBytes", m.cacheCapacityBytes)
                put("cacheFillPct", m.cacheFillPct)
                put("contiguousAheadBytes", m.contiguousAheadBytes)
                put("runwaySec", m.runwaySec)
                put("predictedStallSec", m.predictedStallSec)
                put("upstreamWaitAvgMs", m.upstreamWaitAvgMs)
                put("downstreamWaitAvgMs", m.downstreamWaitAvgMs)
                put("rootCause", m.rootCause)
                put("rootCauseConfidence", m.rootCauseConfidence)
                put("activeStreams", m.activeStreams)
                put("lanSpeedBps", m.lanSpeedBps)
                put("temperatureC", m.temperatureC.toDouble())
                put("thermalStatus", m.thermalStatus)
                put("thermalHeadroom", m.thermalHeadroom.toDouble())
                put("batteryPct", m.batteryPct)
                put("isCharging", m.isCharging)
                put("batteryOptimizationExempt", m.batteryOptimizationExempt)
                put("appRamUsedMb", m.appRamUsedMb)
                put("sysRamAvailMb", m.sysRamAvailMb)
                put("sysRamTotalMb", m.sysRamTotalMb)
            })
            put("logs", logArr)
        }
    }

    fun buildReportTxt(
        deviceId: String,
        deviceName: String,
        config: RelayConfig,
        appVersion: String
    ): String {
        val m = refreshDeviceStats()
        val df = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US)
        val entriesSnapshot = synchronized(lock) { buffer.toList() }
        val sb = StringBuilder()
        sb.appendLine("=== Nuvio Relay Diagnostics Report ===")
        sb.appendLine("Generated: ${df.format(Date())}")
        sb.appendLine("App Version: $appVersion")
        sb.appendLine("Device: $deviceName ($deviceId)")
        sb.appendLine("Model: ${Build.MANUFACTURER} ${Build.MODEL} (SDK ${Build.VERSION.SDK_INT})")
        sb.appendLine("Profile: ${config.cacheProfile.name} (${config.resolve().cacheMb} MB, readAhead ${config.resolve().readAheadPct}%, preload ${config.resolve().preloadPct}%, conn ${config.resolve().connectionsLimit})")
        sb.appendLine("Disk Cache: ${config.useDiskCache}, RemoveOnDrop: ${config.removeCacheOnDrop}, MobileGuard: ${config.blockOnMobileData}, ThermalAuto: ${config.thermalAutoThrottle}")
        sb.appendLine("Battery Exempt: ${m.batteryOptimizationExempt}, Battery: ${m.batteryPct}% (charging=${m.isCharging})")
        sb.appendLine("Engine Ready: ${m.engineReady}, Restarts: ${m.engineRestarts}, Uptime: ${m.uptimeSec}s")
        sb.appendLine("Speed: DL ${m.downloadBps} B/s, UL ${m.uploadBps} B/s, LAN ${m.lanSpeedBps} B/s")
        sb.appendLine("Swarm: Seeds ${m.connectedSeeders}, Active Peers ${m.activePeers}, Total Peers ${m.totalPeers}")
        sb.appendLine("Cache: ${m.cacheUsedBytes}/${m.cacheCapacityBytes} bytes (${String.format(Locale.US, "%.1f", m.cacheFillPct)}%), Ahead: ${m.contiguousAheadBytes} B, Runway: ${String.format(Locale.US, "%.1f", m.runwaySec)}s, StallETA: ${String.format(Locale.US, "%.1f", m.predictedStallSec)}s")
        sb.appendLine("Proxy Wait: upstream ${String.format(Locale.US, "%.1f", m.upstreamWaitAvgMs)}ms, downstream ${String.format(Locale.US, "%.1f", m.downstreamWaitAvgMs)}ms")
        sb.appendLine("Diagnosis: ${m.rootCause} (${m.rootCauseConfidence}%) ${m.rootCauseDetail}")
        sb.appendLine("Thermal: ${m.temperatureC} C (${m.thermalStatus}, headroom=${if (m.thermalHeadroom >= 0f) String.format(Locale.US, "%.2f", m.thermalHeadroom) else "n/a"})")
        sb.appendLine("RAM: App ${m.appRamUsedMb} MB, Sys Avail ${m.sysRamAvailMb}/${m.sysRamTotalMb} MB")
        sb.appendLine("")
        sb.appendLine("--- Logs (${entriesSnapshot.size}) ---")
        for (e in entriesSnapshot) {
            sb.appendLine("${df.format(Date(e.timestampMs))} [${e.level}/${e.tag}] ${SecurityManager.redactSecrets(e.message)}")
        }
        return sb.toString()
    }

    fun exportReportFile(
        format: String,
        deviceId: String,
        deviceName: String,
        config: RelayConfig,
        appVersion: String
    ): File {
        val ctx = requireNotNull(context) { "Context required for file export" }
        val reportsDir = File(ctx.cacheDir, "reports").apply { mkdirs() }
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val isJson = format.equals("json", ignoreCase = true)
        val ext = if (isJson) "json" else "txt"
        val file = File(reportsDir, "nuvio-relay-diag-$stamp.$ext")
        val content = if (isJson) {
            buildReportJson(deviceId, deviceName, config, appVersion).toString(2)
        } else {
            buildReportTxt(deviceId, deviceName, config, appVersion)
        }
        file.writeText(content)
        return file
    }

    companion object {
        private const val DEVICE_STATS_CACHE_MS = 5_000L
        private const val HEADROOM_CACHE_MS = 15_000L
    }
}
