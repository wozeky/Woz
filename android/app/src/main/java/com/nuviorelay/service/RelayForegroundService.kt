package com.nuviorelay.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.service.quicksettings.TileService
import androidx.core.app.NotificationCompat
import com.nuviorelay.BuildConfig
import com.nuviorelay.MainActivity
import com.nuviorelay.R
import com.nuviorelay.RelayApp
import com.nuviorelay.RelayServiceState
import com.nuviorelay.core.CacheProfile
import com.nuviorelay.core.NetworkState
import com.nuviorelay.core.RelayConfig
import com.nuviorelay.core.StreamHealthEngine
import com.nuviorelay.core.StreamSampleInput
import com.nuviorelay.server.DiagnosticsProvider
import com.nuviorelay.server.DiscoveryBroadcaster
import com.nuviorelay.server.RelayGatewayServer
import com.nuviorelay.server.StatusProvider
import com.nuviorelay.server.TorrServerEngineBackend
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class RelayForegroundService : Service() {
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    @Volatile
    private var gatewayServer: RelayGatewayServer? = null
    private var discoveryBroadcaster: DiscoveryBroadcaster? = null
    private var startJob: Job? = null
    private var monitorJob: Job? = null
    private var networkGuardJob: Job? = null
    private var thermalRestoreJob: Job? = null
    private var startedAtMs: Long = 0L
    private var thermalListener: Any? = null
    private val cleanedUp = AtomicBoolean(false)

    @Volatile
    private var latestStartId: Int = -1

    @Volatile
    private var preserveErrorOnDestroy = false

    @Volatile
    private var lastNotifTitle: String? = null

    @Volatile
    private var lastNotifText: String? = null

    @Volatile
    private var lastNotifPostedMs: Long = 0L

    @Volatile
    private var lastNotifHadActiveStreams: Boolean = false

    @Volatile
    private var lastAnnouncedIp: String? = null

    @Volatile
    private var lastThermalStatus: String = "OK"

    @Volatile
    private var lastEstimatedBitrateMbps: Double = 15.0

    @Volatile
    private var lastDeepIdleMs: Long = 0L

    @Volatile
    private var lastWakeLockAcquiredMs: Long = 0L

    private val wifiLockGuard = Any()
    private val wakeLockGuard = Any()

    private val app: RelayApp
        get() = application as RelayApp

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        activeInstance = this
        ensureNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        latestStartId = startId
        when (intent?.action) {
            ACTION_STOP -> {
                app.diagnostics.info(TAG, "Stop requested via intent/notification")
                stopRelayAndSelf()
                return START_NOT_STICKY
            }
            ACTION_APPLY_CONFIG -> {
                applyConfigInternal()
                return START_STICKY
            }
            else -> {
                val cfg = app.configStore.current()
                val initialNotif = buildNotification(
                    title = app.localizedContext(this).getString(R.string.notif_title_starting),
                    text = "127.0.0.1:${cfg.enginePort} / :${cfg.gatewayPort}"
                )
                // Always call startForeground() unconditionally first to avoid ForegroundServiceDidNotStartInTimeException
                if (!startForegroundCompat(initialNotif)) {
                    stopRelayAndSelf(keepErrorState = true)
                    return START_NOT_STICKY
                }

                if (app.serviceState.value == RelayServiceState.RUNNING ||
                    app.serviceState.value == RelayServiceState.STARTING
                ) {
                    return START_STICKY
                }
                startRelay(cfg)
                return START_STICKY
            }
        }
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        app.diagnostics.warn(TAG, "Foreground service timeout triggered by OS (type=$fgsType); shutting down cleanly")
        stopRelayAndSelf()
    }

    override fun onDestroy() {
        if (activeInstance === this) {
            activeInstance = null
        }
        cleanup(keepErrorState = preserveErrorOnDestroy)
        serviceScope.cancel()
        super.onDestroy()
    }

    private fun resolveEffectiveSettings(cfg: RelayConfig) = if (cfg.cacheProfile == CacheProfile.AUTO) {
        val m = app.diagnostics.metrics.value
        StreamHealthEngine.recommendAutoSettings(
            availRamMb = m.sysRamAvailMb,
            estimatedBitrateMbps = lastEstimatedBitrateMbps,
            thermalStatus = lastThermalStatus,
            baseConfig = cfg,
            thermalAutoThrottle = cfg.thermalAutoThrottle
        )
    } else if (cfg.thermalAutoThrottle && lastThermalStatus in setOf("SEVERE", "CRITICAL", "EMERGENCY", "SHUTDOWN")) {
        val base = cfg.resolve()
        val cappedConn = minOf(base.connectionsLimit, if (lastThermalStatus == "SEVERE") 26 else 20)
        base.copy(connectionsLimit = cappedConn)
    } else {
        cfg.resolve()
    }

    private fun applyConfigInternal() {
        val cfg = app.configStore.current()
        serviceScope.launch {
            val activeStreams = gatewayServer?.getActiveStreamCount() ?: 0
            val resolved = resolveEffectiveSettings(cfg)
            app.processManager.applyConfig(cfg, activeStreams = activeStreams, settingsOverride = resolved)
            discoveryBroadcaster?.updateDeviceName()
        }
    }

    private fun updateDeviceNameInternal() {
        serviceScope.launch {
            discoveryBroadcaster?.updateDeviceName()
        }
    }

    private fun shouldBlockForMobileData(cfg: RelayConfig, net: NetworkState): Boolean {
        if (!cfg.blockOnMobileData) return false
        if (net.isDefaultCellular && !net.isDefaultWifiOrEthernet) return true
        return net.isCellular && !net.isWifiOrEthernet
    }

    private fun startRelay(cfg: RelayConfig) {
        cleanedUp.set(false)
        preserveErrorOnDestroy = false

        val net = app.networkGuard.refresh()
        if (shouldBlockForMobileData(cfg, net)) {
            val msg = "Blocked start: mobile data is active"
            app.diagnostics.warn(TAG, msg)
            app.diagnostics.updateMetrics { it.copy(serviceRunning = false, lastError = msg) }
            preserveErrorOnDestroy = true
            app.setServiceState(RelayServiceState.ERROR)
            stopRelayAndSelf(keepErrorState = true)
            return
        }

        lastNotifTitle = null
        lastNotifText = null
        lastNotifPostedMs = 0L
        lastNotifHadActiveStreams = false
        lastAnnouncedIp = net.lanIpv4
        lastDeepIdleMs = 0L
        app.setServiceState(RelayServiceState.STARTING)
        updateTileState()
        acquireLocks()
        registerThermalListener()
        // Start mobile data & IP change guard immediately so protection is active during TorrServer boot (0-40s).
        startNetworkGuardLoop()

        startJob?.cancel()
        startJob = serviceScope.launch {
            // Wait for any previous async stop/destroy teardown to release ports 8765/8766/8090
            awaitPendingTeardown()
            if (!isActive || cleanedUp.get()) {
                return@launch
            }
            startedAtMs = System.currentTimeMillis()
            // Populate real RAM/thermal metrics before TorrServer applies initial AUTO profile settings.
            val initialStats = app.diagnostics.refreshDeviceStats(force = true)
            lastThermalStatus = initialStats.thermalStatus
            val engineOk = app.processManager.start()
            if (!isActive || cleanedUp.get()) {
                return@launch
            }
            if (!engineOk) {
                app.diagnostics.error(TAG, "Failed to start TorrServer engine; aborting service")
                preserveErrorOnDestroy = true
                app.setServiceState(RelayServiceState.ERROR)
                stopRelayAndSelf(keepErrorState = true)
                return@launch
            }

            try {
                if (!isActive || cleanedUp.get()) {
                    return@launch
                }
                val backend = TorrServerEngineBackend(
                    client = app.processManager.client,
                    readyProvider = { app.processManager.ready.value }
                )
                val gateway = RelayGatewayServer(
                    port = cfg.gatewayPort,
                    deviceNameProvider = { app.configStore.current().deviceName },
                    securityManager = app.securityManager,
                    engineBackend = backend,
                    statusProvider = object : StatusProvider {
                        override fun getStatusJson(activeStreams: Int, lanSpeedBps: Long): JSONObject {
                            return buildStatusJson(activeStreams, lanSpeedBps)
                        }
                    },
                    diagnosticsProvider = object : DiagnosticsProvider {
                        override fun getDiagnosticsJson(): JSONObject {
                            val currentCfg = app.configStore.current()
                            return app.diagnostics.buildReportJson(
                                deviceId = app.securityManager.deviceId,
                                deviceName = currentCfg.deviceName,
                                config = currentCfg,
                                appVersion = BuildConfig.VERSION_NAME
                            )
                        }

                        override fun log(level: String, tag: String, message: String) {
                            app.diagnostics.log(level, tag, message)
                        }
                    },
                    appVersion = BuildConfig.VERSION_NAME,
                    pingTelemetryProvider = {
                        val m = app.diagnostics.metrics.value
                        val liveThermal = lastThermalStatus.ifBlank { m.thermalStatus }
                        JSONObject()
                            .put("thermalStatus", liveThermal)
                            .put("batteryPct", m.batteryPct)
                            .put("charging", m.isCharging)
                    },
                    onStreamActivity = {
                        lastDeepIdleMs = 0L
                        ensureWakeLockAcquired()
                        ensureWifiLockAcquired()
                    }
                )
                if (!isActive || cleanedUp.get()) {
                    return@launch
                }
                gateway.start()
                if (!isActive || cleanedUp.get()) {
                    gateway.stop()
                    return@launch
                }
                gatewayServer = gateway

                val broadcaster = DiscoveryBroadcaster(
                    context = this@RelayForegroundService,
                    deviceId = app.securityManager.deviceId,
                    configProvider = { app.configStore.current() },
                    diagnostics = app.diagnostics,
                    engineReadyProvider = { app.processManager.ready.value },
                    activeStreamsProvider = { gatewayServer?.getActiveStreamCount() ?: 0 },
                    thermalStatusProvider = { lastThermalStatus }
                )
                broadcaster.start()
                if (!isActive || cleanedUp.get()) {
                    broadcaster.stop()
                    gateway.stop()
                    gatewayServer = null
                    return@launch
                }
                discoveryBroadcaster = broadcaster

                app.setServiceState(RelayServiceState.RUNNING)
                app.diagnostics.updateMetrics {
                    it.copy(
                        serviceRunning = true,
                        engineReady = true,
                        lastError = null
                    )
                }
                updateTileState()
                startMonitorLoop()
            } catch (e: Exception) {
                val msg = "Gateway startup failed: ${e.message}"
                app.diagnostics.error(TAG, msg)
                app.diagnostics.updateMetrics { it.copy(serviceRunning = false, lastError = msg) }
                preserveErrorOnDestroy = true
                app.setServiceState(RelayServiceState.ERROR)
                stopRelayAndSelf(keepErrorState = true)
            }
        }
    }

    /**
     * Decoupled from TorrServer stats polling so a stalled torrent engine can never delay
     * mobile data protection or IP-change re-announcements. Also reacts immediately when
     * blockOnMobileData is toggled on in settings.
     */
    private fun startNetworkGuardLoop() {
        networkGuardJob?.cancel()
        networkGuardJob = serviceScope.launch {
            var cellularStopJob: Job? = null
            combine(app.networkGuard.state, app.configStore.config) { net, cfg -> net to cfg }
                .collect { (net, cfg) ->
                    if (!isActive || cleanedUp.get()) return@collect

                    if (net.lanIpv4 != null && net.lanIpv4 != lastAnnouncedIp) {
                        lastAnnouncedIp = net.lanIpv4
                        app.diagnostics.info(TAG, "LAN IP changed to ${net.lanIpv4}/${net.lanPrefixLength}; re-announcing")
                        discoveryBroadcaster?.announceOnce()
                    }

                    if (shouldBlockForMobileData(cfg, net)) {
                        if (cellularStopJob == null) {
                            cellularStopJob = serviceScope.launch {
                                delay(CELLULAR_DEBOUNCE_MS)
                                val latestNet = app.networkGuard.refresh()
                                val latestCfg = app.configStore.current()
                                if (shouldBlockForMobileData(latestCfg, latestNet)) {
                                    app.diagnostics.warn(TAG, "Mobile data default route persisted for 4s; stopping relay")
                                    stopRelayAndSelf()
                                }
                            }
                        }
                    } else {
                        cellularStopJob?.cancel()
                        cellularStopJob = null
                    }
                }
        }
    }

    private fun startMonitorLoop() {
        monitorJob?.cancel()
        monitorJob = serviceScope.launch {
            while (isActive) {
                var nextDelayMs = 5_000L
                try {
                    val cfg = app.configStore.current()
                    val net = app.networkGuard.state.value
                    val gw = gatewayServer
                    val activeStreams = gw?.getActiveStreamCount() ?: 0
                    val lanSpeedBps = gw?.getLanSpeedBps() ?: 0L
                    val uptimeSec = if (startedAtMs > 0L) (System.currentTimeMillis() - startedAtMs) / 1000L else 0L

                    var dlBps = 0L
                    var ulBps = 0L
                    var seeds = 0
                    var activePeers = 0
                    var totalPeers = 0
                    var cacheUsed = 0L
                    var cacheCap = resolveEffectiveSettings(cfg).cacheBytes
                    var contiguousAhead = 0L
                    var runwaySec = 0.0
                    var predictedStallSec = -1.0
                    var rootCause = "HEALTHY"
                    var rootCauseConf = 90
                    var rootCauseDetail = ""
                    var primaryRtSnap: com.nuviorelay.server.RangeTelemetryTracker.Snapshot? = null

                    if (app.processManager.ready.value) {
                        val monClient = app.processManager.monitorClient
                        val torrents = monClient.listTorrents()
                        val primaryTarget = gw?.getPrimaryActiveStreamTarget()
                        val cacheByHash = HashMap<String, com.nuviorelay.engine.CacheStat>()
                        for (t in torrents) {
                            dlBps += t.downloadSpeedBps
                            ulBps += t.uploadSpeedBps
                            seeds += t.connectedSeeders
                            activePeers += t.activePeers
                            totalPeers += t.totalPeers
                            if (activeStreams > 0 || torrents.isNotEmpty()) {
                                val c = monClient.getCacheStat(t.hash)
                                if (c != null) {
                                    cacheByHash[t.hash.lowercase(Locale.US)] = c
                                    cacheUsed += c.filledBytes
                                    if (c.capacityBytes > 0L) cacheCap = maxOf(cacheCap, c.capacityBytes)
                                }
                            }
                        }

                        // Bug #12 fix: evaluate the actively streamed torrent (not blindly torrents[0]).
                        val primaryTorrent = if (torrents.isNotEmpty()) {
                            primaryTarget?.first?.let { targetHash ->
                                torrents.firstOrNull { it.hash.equals(targetHash, ignoreCase = true) }
                            }
                                ?: torrents.firstOrNull { (cacheByHash[it.hash.lowercase(Locale.US)]?.readers?.isNotEmpty()) == true }
                                ?: torrents.maxByOrNull { it.downloadSpeedBps }
                                ?: torrents.first()
                        } else {
                            null
                        }

                        if (primaryTorrent != null && gw != null) {
                            val normHash = primaryTorrent.hash.lowercase(Locale.US)
                            val c = cacheByHash[normHash]
                            contiguousAhead = c?.contiguousAheadBytes ?: 0L
                            // Bug #10 fix: estimate bitrate from active file instead of entire torrent size.
                            val activeFileId = if (primaryTarget != null && primaryTarget.first.equals(normHash, ignoreCase = true)) {
                                primaryTarget.second
                            } else {
                                com.nuviorelay.engine.TorrServerClient.pickBestVideoFile(primaryTorrent.files)?.id
                            }
                            val activeFile = activeFileId?.let { id -> primaryTorrent.files.firstOrNull { it.id == id } }
                                ?: com.nuviorelay.engine.TorrServerClient.pickBestVideoFile(primaryTorrent.files)
                            val cachedProbe = activeFileId?.let { gw.getCachedProbe(normHash, it) }
                            val rtForPrimary = gw.rangeTelemetry.snapshot(normHash, activeFile?.id)
                            primaryRtSnap = rtForPrimary
                            val snap = gw.healthEngine.recordAndEvaluate(
                                StreamSampleInput(
                                    hash = normHash,
                                    fileId = activeFile?.id ?: -1,
                                    nowMs = System.currentTimeMillis(),
                                    downloadBps = primaryTorrent.downloadSpeedBps,
                                    lanThroughputBps = lanSpeedBps,
                                    fileSizeBytes = activeFile?.length ?: primaryTorrent.torrentSize,
                                    ebmlDurationSec = cachedProbe?.durationSeconds ?: primaryTorrent.durationSeconds,
                                    fileName = activeFile?.path ?: primaryTorrent.title,
                                    torrServerBitRateStr = primaryTorrent.bitRate,
                                    connectedSeeders = primaryTorrent.connectedSeeders,
                                    activePeers = primaryTorrent.activePeers,
                                    totalPeers = primaryTorrent.totalPeers,
                                    cacheFilledBytes = c?.filledBytes ?: 0L,
                                    cacheCapacityBytes = c?.capacityBytes ?: cacheCap,
                                    activeReaderPiece = c?.activeReaderPiece ?: -1,
                                    contiguousAheadBytes = c?.contiguousAheadBytes ?: 0L,
                                    contiguousAheadPieces = c?.contiguousAheadPieces ?: 0,
                                    frontierPieceCompletePct = c?.frontierPieceCompletePct ?: 0.0,
                                    chunksReadUseful = primaryTorrent.chunksReadUseful,
                                    chunksReadWasted = primaryTorrent.chunksReadWasted,
                                    thermalStatus = lastThermalStatus,
                                    engineReady = app.processManager.ready.value,
                                    hasRiskyOnlyAudio = cachedProbe?.hasRiskyOnlyAudio ?: false,
                                    upstreamWaitAvgMs = rtForPrimary.upstreamWaitAvgMs,
                                    downstreamWaitAvgMs = rtForPrimary.downstreamWaitAvgMs,
                                    activeStreams = activeStreams,
                                    hasContiguousMeasurement = c?.hasPieceMap ?: false
                                )
                            )
                            lastEstimatedBitrateMbps = snap.estimatedBitrateMbps
                            runwaySec = snap.contiguousRunwaySec
                            predictedStallSec = snap.predictedStallSec
                            rootCause = snap.diagnosis.cause.wireName()
                            rootCauseConf = snap.diagnosis.confidencePct
                            rootCauseDetail = snap.diagnosis.detail
                        }

                        // Flush any deferred BTSets update once completely idle using FRESH effective settings (Bug #27 fix).
                        if (activeStreams == 0 && torrents.isEmpty() && app.processManager.hasPendingConfig()) {
                            app.processManager.flushPendingConfigIfIdle(
                                activeStreams = 0,
                                settingsOverride = resolveEffectiveSettings(cfg)
                            )
                        }
                    }

                    val fillPct = if (cacheCap > 0L) (cacheUsed.toDouble() / cacheCap.toDouble() * 100.0).coerceIn(0.0, 100.0) else 0.0

                    // WifiLock deep-idle release after 3 minutes with no streams; WakeLock renewal during active playback
                    if (activeStreams == 0) {
                        val idleForMs = gw?.let { System.currentTimeMillis() - it.getLastActivityMs() } ?: 0L
                        if (idleForMs >= WIFI_LOCK_IDLE_RELEASE_MS) {
                            releaseWifiLockOnly()
                            lastDeepIdleMs = idleForMs
                        }
                    } else {
                        lastDeepIdleMs = 0L
                        ensureWakeLockAcquired()
                        ensureWifiLockAcquired()
                    }

                    // Idle auto-shutdown
                    val idleTimeoutSec = cfg.idleShutdownMinutes * 60L
                    val idleRemainingSec = if (idleTimeoutSec > 0L && gw != null) {
                        if (activeStreams > 0) {
                            idleTimeoutSec
                        } else {
                            val idleForSec = (System.currentTimeMillis() - gw.getLastActivityMs()) / 1000L
                            (idleTimeoutSec - idleForSec).coerceAtLeast(0L)
                        }
                    } else {
                        -1L
                    }

                    app.diagnostics.updateMetrics {
                        val effectiveThermal = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                            lastThermalStatus.ifBlank { it.thermalStatus }
                        } else {
                            it.thermalStatus
                        }
                        lastThermalStatus = effectiveThermal
                        it.copy(
                            serviceRunning = true,
                            engineReady = app.processManager.ready.value,
                            uptimeSec = uptimeSec,
                            downloadBps = dlBps,
                            uploadBps = ulBps,
                            connectedSeeders = seeds,
                            activePeers = activePeers,
                            totalPeers = totalPeers,
                            cacheUsedBytes = cacheUsed,
                            cacheCapacityBytes = cacheCap,
                            cacheFillPct = fillPct,
                            contiguousAheadBytes = contiguousAhead,
                            runwaySec = runwaySec,
                            predictedStallSec = predictedStallSec,
                            upstreamWaitAvgMs = primaryRtSnap?.upstreamWaitAvgMs ?: 0.0,
                            downstreamWaitAvgMs = primaryRtSnap?.downstreamWaitAvgMs ?: 0.0,
                            rootCause = rootCause,
                            rootCauseConfidence = rootCauseConf,
                            rootCauseDetail = rootCauseDetail,
                            activeStreams = activeStreams,
                            lanSpeedBps = lanSpeedBps,
                            idleRemainingSec = idleRemainingSec,
                            thermalStatus = effectiveThermal
                        )
                    }

                    val localized = app.localizedContext(this@RelayForegroundService)
                    val title = localized.getString(R.string.notif_title_running)
                    val ipText = net.lanIpv4?.let { "$it:${cfg.gatewayPort}" } ?: ":${cfg.gatewayPort}"
                    val statusLine = "$ipText · ↓ ${formatSpeed(dlBps)} · S:$seeds P:$activePeers"
                    val nowMs = System.currentTimeMillis()
                    val hasStreams = activeStreams > 0
                    val stateFlipped = hasStreams != lastNotifHadActiveStreams
                    val contentChanged = title != lastNotifTitle || statusLine != lastNotifText
                    // Throttle notification updates during active streaming to save CPU/battery.
                    if (contentChanged && (stateFlipped || lastNotifPostedMs == 0L || nowMs - lastNotifPostedMs >= NOTIF_UPDATE_MIN_INTERVAL_MS)) {
                        lastNotifTitle = title
                        lastNotifText = statusLine
                        lastNotifPostedMs = nowMs
                        lastNotifHadActiveStreams = hasStreams
                        try {
                            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                            nm.notify(NOTIFICATION_ID, buildNotification(title, statusLine))
                        } catch (_: Exception) {
                        }
                    }

                    if (idleTimeoutSec > 0L && idleRemainingSec == 0L && activeStreams == 0) {
                        app.diagnostics.info(TAG, "Idle shutdown reached (${cfg.idleShutdownMinutes}m); stopping relay")
                        stopRelayAndSelf()
                        break
                    }

                    nextDelayMs = when {
                        activeStreams > 0 && lastThermalStatus in setOf("MODERATE", "SEVERE", "CRITICAL", "EMERGENCY", "SHUTDOWN") -> 5_000L
                        activeStreams > 0 -> 2_500L
                        else -> 12_000L
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    app.diagnostics.warn(TAG, "Monitor loop error: ${e.message}")
                    nextDelayMs = 5_000L
                }
                delay(nextDelayMs)
            }
        }
    }

    private fun thermalSeverityRank(label: String): Int = when (label.uppercase(Locale.US)) {
        "OK" -> 0
        "LIGHT" -> 1
        "MODERATE" -> 2
        "SEVERE" -> 3
        "CRITICAL" -> 4
        "EMERGENCY" -> 5
        "SHUTDOWN" -> 6
        else -> 0
    }

    private fun registerThermalListener() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
        try {
            val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return
            val listener = PowerManager.OnThermalStatusChangedListener { status ->
                val label = when (status) {
                    PowerManager.THERMAL_STATUS_NONE -> "OK"
                    PowerManager.THERMAL_STATUS_LIGHT -> "LIGHT"
                    PowerManager.THERMAL_STATUS_MODERATE -> "MODERATE"
                    PowerManager.THERMAL_STATUS_SEVERE -> "SEVERE"
                    PowerManager.THERMAL_STATUS_CRITICAL -> "CRITICAL"
                    PowerManager.THERMAL_STATUS_EMERGENCY -> "EMERGENCY"
                    PowerManager.THERMAL_STATUS_SHUTDOWN -> "SHUTDOWN"
                    else -> "OK"
                }
                val prev = lastThermalStatus
                lastThermalStatus = label
                if (prev != label) {
                    app.diagnostics.info(TAG, "Thermal status changed: $prev -> $label")
                    app.diagnostics.updateMetrics { it.copy(thermalStatus = label) }
                    val cfg = app.configStore.current()
                    if (!cfg.thermalAutoThrottle) return@OnThermalStatusChangedListener

                    val prevRank = thermalSeverityRank(prev)
                    val nextRank = thermalSeverityRank(label)
                    val isAuto = cfg.cacheProfile == CacheProfile.AUTO

                    if (nextRank > prevRank && (status >= PowerManager.THERMAL_STATUS_SEVERE || (isAuto && status >= PowerManager.THERMAL_STATUS_MODERATE))) {
                        // Heating up: cancel any pending cool-down restore and apply throttle immediately.
                        thermalRestoreJob?.cancel()
                        thermalRestoreJob = null
                        serviceScope.launch {
                            val activeStreams = gatewayServer?.getActiveStreamCount() ?: 0
                            val cooler = resolveEffectiveSettings(app.configStore.current())
                            app.processManager.applyConfig(app.configStore.current(), activeStreams = activeStreams, settingsOverride = cooler)
                        }
                    } else if (nextRank < prevRank && prevRank >= 2) {
                        // Bug #27 fix: cooling down restores full cache/connection settings after hysteresis delay.
                        thermalRestoreJob?.cancel()
                        thermalRestoreJob = serviceScope.launch {
                            delay(THERMAL_COOLDOWN_HYSTERESIS_MS)
                            if (!isActive || cleanedUp.get()) return@launch
                            val latestCfg = app.configStore.current()
                            val activeStreams = gatewayServer?.getActiveStreamCount() ?: 0
                            val restored = resolveEffectiveSettings(latestCfg)
                            app.processManager.applyConfig(latestCfg, activeStreams = activeStreams, settingsOverride = restored)
                        }
                    }
                }
            }
            pm.addThermalStatusListener(listener)
            thermalListener = listener
        } catch (_: Exception) {
        }
    }

    private fun unregisterThermalListener() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
        val listener = thermalListener as? PowerManager.OnThermalStatusChangedListener ?: return
        thermalListener = null
        try {
            val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager
            pm?.removeThermalStatusListener(listener)
        } catch (_: Exception) {
        }
    }

    private fun buildStatusJson(activeStreams: Int, lanSpeedBps: Long): JSONObject {
        val cfg = app.configStore.current()
        val m = app.diagnostics.refreshDeviceStats()
        return JSONObject().apply {
            put("deviceId", app.securityManager.deviceId)
            put("deviceName", cfg.deviceName)
            put("engineReady", m.engineReady)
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
            put("rootCause", m.rootCause)
            put("rootCauseConfidence", m.rootCauseConfidence)
            put("temperatureC", m.temperatureC.toDouble())
            put("thermalStatus", m.thermalStatus)
            put("thermalHeadroom", m.thermalHeadroom.toDouble())
            put("batteryPct", m.batteryPct)
            put("charging", m.isCharging)
            put("batteryOptimizationExempt", m.batteryOptimizationExempt)
            put("activeStreams", activeStreams)
            put("cacheProfile", cfg.cacheProfile.name)
            put("useDiskCache", cfg.useDiskCache)
            put("lanSpeedBps", lanSpeedBps)
            put("idleRemainingSec", m.idleRemainingSec)
            put("appVersion", BuildConfig.VERSION_NAME)
        }
    }

    private fun stopRelayAndSelf(keepErrorState: Boolean = false) {
        if (keepErrorState) {
            preserveErrorOnDestroy = true
        }
        cleanup(keepErrorState)
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                stopForeground(STOP_FOREGROUND_REMOVE)
            } else {
                @Suppress("DEPRECATION")
                stopForeground(true)
            }
        } catch (_: Exception) {
        }
        val id = latestStartId
        if (id > 0) {
            stopSelfResult(id)
        } else {
            stopSelf()
        }
    }

    private fun cleanup(keepErrorState: Boolean = false) {
        if (!cleanedUp.compareAndSet(false, true)) return
        val preserveError = keepErrorState || preserveErrorOnDestroy

        unregisterThermalListener()

        startJob?.cancel()
        startJob = null

        networkGuardJob?.cancel()
        networkGuardJob = null

        monitorJob?.cancel()
        monitorJob = null

        thermalRestoreJob?.cancel()
        thermalRestoreJob = null

        val broadcasterToStop = discoveryBroadcaster
        discoveryBroadcaster = null

        val gatewayToStop = gatewayServer
        gatewayServer = null

        val processMgr = app.processManager
        releaseLocks()

        // Offload blocking socket/process teardown so onDestroy() / ACTION_STOP never
        // blocks the Android Main Thread (no ANR, no NetworkOnMainThreadException), while
        // keeping teardown serialized so a subsequent startRelay() awaits completion first.
        pendingTeardown = teardownExecutor.submit {
            try {
                broadcasterToStop?.stop()
            } catch (_: Exception) {
            }
            try {
                gatewayToStop?.stop()
            } catch (_: Exception) {
            }
            try {
                processMgr.stop()
            } catch (_: Exception) {
            }
        }

        app.diagnostics.updateMetrics {
            it.copy(
                serviceRunning = false,
                engineReady = false,
                downloadBps = 0L,
                uploadBps = 0L,
                activeStreams = 0,
                lanSpeedBps = 0L,
                idleRemainingSec = -1L
            )
        }
        if (!preserveError) {
            app.setServiceState(RelayServiceState.STOPPED)
        }
        updateTileState()
    }

    private fun startForegroundCompat(notification: Notification): Boolean {
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                startForeground(
                    NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
                )
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
            true
        } catch (e: Exception) {
            val msg = "Foreground service start failed: ${e.message}"
            app.diagnostics.error(TAG, msg)
            app.diagnostics.updateMetrics { it.copy(serviceRunning = false, lastError = msg) }
            preserveErrorOnDestroy = true
            app.setServiceState(RelayServiceState.ERROR)
            false
        }
    }

    private fun acquireLocks() {
        ensureWakeLockAcquired()
        ensureWifiLockAcquired()
    }

    private fun ensureWakeLockAcquired() = synchronized(wakeLockGuard) {
        val now = System.currentTimeMillis()
        if (wakeLock?.isHeld == true && now - lastWakeLockAcquiredMs < WAKE_LOCK_RENEW_INTERVAL_MS) {
            return
        }
        try {
            val lock = wakeLock ?: (getSystemService(Context.POWER_SERVICE) as PowerManager)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "NuvioRelay::CpuLock").apply {
                    setReferenceCounted(false)
                }.also { wakeLock = it }
            lock.acquire(WAKE_LOCK_TIMEOUT_MS)
            lastWakeLockAcquiredMs = now
        } catch (_: Exception) {
        }
    }

    private fun ensureWifiLockAcquired() = synchronized(wifiLockGuard) {
        if (wifiLock?.isHeld == true) return
        try {
            val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                WifiManager.WIFI_MODE_FULL_LOW_LATENCY
            } else {
                @Suppress("DEPRECATION")
                WifiManager.WIFI_MODE_FULL_HIGH_PERF
            }
            wifiLock = wm.createWifiLock(mode, "NuvioRelay::WifiLock").apply {
                setReferenceCounted(false)
                acquire()
            }
        } catch (_: Exception) {
        }
    }

    private fun releaseWifiLockOnly() = synchronized(wifiLockGuard) {
        try {
            if (wifiLock?.isHeld == true) wifiLock?.release()
        } catch (_: Exception) {
        }
    }

    private fun releaseLocks() {
        synchronized(wakeLockGuard) {
            try {
                if (wakeLock?.isHeld == true) wakeLock?.release()
            } catch (_: Exception) {
            }
            wakeLock = null
            lastWakeLockAcquiredMs = 0L
        }

        synchronized(wifiLockGuard) {
            try {
                if (wifiLock?.isHeld == true) wifiLock?.release()
            } catch (_: Exception) {
            }
            wifiLock = null
        }
    }

    private fun ensureNotificationChannel() {
        val localized = app.localizedContext(this)
        val channel = NotificationChannel(
            CHANNEL_ID,
            localized.getString(R.string.notif_channel_name),
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = localized.getString(R.string.notif_channel_desc)
            setShowBadge(false)
        }
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.createNotificationChannel(channel)
    }

    private fun buildNotification(title: String, text: String): Notification {
        val localized = app.localizedContext(this)
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val contentPi = PendingIntent.getActivity(
            this,
            0,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val stopIntent = Intent(this, RelayForegroundService::class.java).apply {
            action = ACTION_STOP
        }
        val stopPi = PendingIntent.getService(
            this,
            1,
            stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_relay_tile)
            .setContentTitle(title)
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(contentPi)
            .addAction(0, localized.getString(R.string.notif_action_stop), stopPi)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .build()
    }

    private fun updateTileState() {
        try {
            TileService.requestListeningState(
                this,
                ComponentName(this, RelayTileService::class.java)
            )
        } catch (_: Exception) {
        }
    }

    companion object {
        private const val TAG = "RelayService"
        private const val CHANNEL_ID = "nuvio_relay_channel"
        private const val NOTIFICATION_ID = 1001
        private const val CELLULAR_DEBOUNCE_MS = 4_000L
        private const val WIFI_LOCK_IDLE_RELEASE_MS = 3L * 60L * 1000L
        private const val WAKE_LOCK_TIMEOUT_MS = 12L * 60L * 60L * 1000L
        private const val WAKE_LOCK_RENEW_INTERVAL_MS = 6L * 60L * 60L * 1000L
        private const val NOTIF_UPDATE_MIN_INTERVAL_MS = 5_000L
        private const val THERMAL_COOLDOWN_HYSTERESIS_MS = 15_000L

        const val ACTION_START = "com.nuviorelay.action.START"
        const val ACTION_STOP = "com.nuviorelay.action.STOP"
        const val ACTION_APPLY_CONFIG = "com.nuviorelay.action.APPLY_CONFIG"

        private val teardownExecutor = Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "NuvioRelayTeardown").apply { isDaemon = true }
        }

        @Volatile
        private var pendingTeardown: Future<*>? = null

        @Volatile
        private var activeInstance: RelayForegroundService? = null

        private fun awaitPendingTeardown() {
            val future = pendingTeardown ?: return
            try {
                future.get(5L, TimeUnit.SECONDS)
            } catch (_: Exception) {
            }
        }

        fun currentActiveStreams(): Int = activeInstance?.gatewayServer?.getActiveStreamCount() ?: 0

        fun start(context: Context): Boolean {
            val app = context.applicationContext as? RelayApp
            if (app != null) {
                val cfg = app.configStore.current()
                val net = app.networkGuard.refresh()
                val blocked = cfg.blockOnMobileData && (
                    (net.isDefaultCellular && !net.isDefaultWifiOrEthernet) ||
                        (net.isCellular && !net.isWifiOrEthernet)
                    )
                if (blocked) {
                    val msg = "Blocked start: mobile data is active"
                    app.diagnostics.warn(TAG, msg)
                    app.diagnostics.updateMetrics { it.copy(serviceRunning = false, lastError = msg) }
                    app.setServiceState(RelayServiceState.ERROR)
                    return false
                }
            }
            val intent = Intent(context, RelayForegroundService::class.java).apply {
                action = ACTION_START
            }
            return try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    context.startForegroundService(intent)
                } else {
                    context.startService(intent)
                }
                true
            } catch (e: Exception) {
                val msg = "Unable to start foreground service: ${e.message ?: e.javaClass.simpleName}"
                app?.diagnostics?.error(TAG, msg)
                app?.diagnostics?.updateMetrics { it.copy(serviceRunning = false, lastError = msg) }
                app?.setServiceState(RelayServiceState.ERROR)
                false
            }
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, RelayForegroundService::class.java))
        }

        fun applyConfig(@Suppress("UNUSED_PARAMETER") context: Context) {
            val instance = activeInstance ?: return
            if (RelayApp.instance.serviceState.value != RelayServiceState.RUNNING) return
            instance.applyConfigInternal()
        }

        fun updateDeviceName() {
            val instance = activeInstance ?: return
            if (RelayApp.instance.serviceState.value != RelayServiceState.RUNNING) return
            instance.updateDeviceNameInternal()
        }

        private fun formatSpeed(bps: Long): String {
            return when {
                bps >= 1024L * 1024L -> String.format(Locale.US, "%.1f MB/s", bps / (1024.0 * 1024.0))
                bps >= 1024L -> String.format(Locale.US, "%.0f KB/s", bps / 1024.0)
                else -> "$bps B/s"
            }
        }
    }
}
