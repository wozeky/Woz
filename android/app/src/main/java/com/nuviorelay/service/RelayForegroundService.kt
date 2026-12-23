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
import com.nuviorelay.core.DiagnosticsCollector
import com.nuviorelay.core.RelayConfig
import com.nuviorelay.server.DiagnosticsProvider
import com.nuviorelay.server.DiscoveryBroadcaster
import com.nuviorelay.server.RelayGatewayServer
import com.nuviorelay.server.StatusProvider
import com.nuviorelay.server.TorrServerEngineBackend
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.util.Locale

class RelayForegroundService : Service() {
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var gatewayServer: RelayGatewayServer? = null
    private var discoveryBroadcaster: DiscoveryBroadcaster? = null
    private var monitorJob: Job? = null
    private var startedAtMs: Long = 0L

    private val app: RelayApp
        get() = application as RelayApp

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        ensureNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                app.diagnostics.info(TAG, "Stop requested via intent/notification")
                stopRelayAndSelf()
                return START_NOT_STICKY
            }
            ACTION_APPLY_CONFIG -> {
                val cfg = app.configStore.current()
                serviceScope.launch {
                    app.processManager.applyConfig(cfg)
                }
                return START_STICKY
            }
            else -> {
                if (app.serviceState.value == RelayServiceState.RUNNING ||
                    app.serviceState.value == RelayServiceState.STARTING
                ) {
                    return START_STICKY
                }
                startRelay()
                return START_STICKY
            }
        }
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        app.diagnostics.warn(TAG, "Foreground service timeout triggered by OS (type=$fgsType); shutting down cleanly")
        stopRelayAndSelf()
    }

    override fun onDestroy() {
        cleanup()
        serviceScope.cancel()
        super.onDestroy()
    }

    private fun startRelay() {
        val cfg = app.configStore.current()
        val net = app.networkGuard.refresh()
        if (cfg.blockOnMobileData && net.isCellular && !net.isWifiOrEthernet) {
            val msg = "Blocked start: mobile data is active"
            app.diagnostics.warn(TAG, msg)
            app.diagnostics.updateMetrics { it.copy(serviceRunning = false, lastError = msg) }
            app.setServiceState(RelayServiceState.ERROR)
            stopSelf()
            return
        }

        app.setServiceState(RelayServiceState.STARTING)
        updateTileState()

        val initialNotif = buildNotification(
            title = app.localizedContext(this).getString(R.string.notif_title_starting),
            text = "127.0.0.1:${cfg.enginePort} / :${cfg.gatewayPort}"
        )
        startForegroundCompat(initialNotif)
        acquireLocks()

        serviceScope.launch {
            startedAtMs = System.currentTimeMillis()
            val engineOk = app.processManager.start()
            if (!engineOk) {
                app.diagnostics.error(TAG, "Failed to start TorrServer engine; aborting service")
                app.setServiceState(RelayServiceState.ERROR)
                stopRelayAndSelf(keepErrorState = true)
                return@launch
            }

            try {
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
                    }
                )
                gateway.start()
                gatewayServer = gateway

                val broadcaster = DiscoveryBroadcaster(
                    context = this@RelayForegroundService,
                    deviceId = app.securityManager.deviceId,
                    configProvider = { app.configStore.current() },
                    diagnostics = app.diagnostics
                )
                broadcaster.start()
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
                app.setServiceState(RelayServiceState.ERROR)
                stopRelayAndSelf(keepErrorState = true)
            }
        }
    }

    private fun startMonitorLoop() {
        monitorJob?.cancel()
        monitorJob = serviceScope.launch {
            while (isActive) {
                delay(2_000L)
                val cfg = app.configStore.current()
                val net = app.networkGuard.refresh()

                // Mobile data guard
                if (cfg.blockOnMobileData && net.isCellular && !net.isWifiOrEthernet) {
                    app.diagnostics.warn(TAG, "Mobile data detected while running; stopping relay")
                    stopRelayAndSelf()
                    break
                }

                val gw = gatewayServer
                val activeStreams = gw?.getActiveStreamCount() ?: 0
                val lanSpeedBps = gw?.getLanSpeedBps() ?: 0L
                val uptimeSec = if (startedAtMs > 0L) (System.currentTimeMillis() - startedAtMs) / 1000L else 0L

                // Aggregate stats from TorrServer
                var dlBps = 0L
                var ulBps = 0L
                var seeds = 0
                var activePeers = 0
                var totalPeers = 0
                var cacheUsed = 0L
                var cacheCap = cfg.resolve().cacheBytes

                if (app.processManager.ready.value) {
                    val torrents = app.processManager.client.listTorrents()
                    for (t in torrents) {
                        dlBps += t.downloadSpeedBps
                        ulBps += t.uploadSpeedBps
                        seeds += t.connectedSeeders
                        activePeers += t.activePeers
                        totalPeers += t.totalPeers
                        val c = app.processManager.client.getCacheStat(t.hash)
                        if (c != null) {
                            cacheUsed += c.filledBytes
                            if (c.capacityBytes > 0L) cacheCap = maxOf(cacheCap, c.capacityBytes)
                        }
                    }
                }

                val fillPct = if (cacheCap > 0L) (cacheUsed.toDouble() / cacheCap.toDouble() * 100.0).coerceIn(0.0, 100.0) else 0.0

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
                        activeStreams = activeStreams,
                        lanSpeedBps = lanSpeedBps,
                        idleRemainingSec = idleRemainingSec
                    )
                }

                val localized = app.localizedContext(this@RelayForegroundService)
                val ipText = net.lanIpv4?.let { "$it:${cfg.gatewayPort}" } ?: ":${cfg.gatewayPort}"
                val statusLine = "$ipText · ↓ ${formatSpeed(dlBps)} · S:$seeds P:$activePeers"
                val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                nm.notify(
                    NOTIFICATION_ID,
                    buildNotification(localized.getString(R.string.notif_title_running), statusLine)
                )

                if (idleTimeoutSec > 0L && idleRemainingSec == 0L && activeStreams == 0) {
                    app.diagnostics.info(TAG, "Idle shutdown reached (${cfg.idleShutdownMinutes}m); stopping relay")
                    stopRelayAndSelf()
                    break
                }
            }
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
            put("temperatureC", m.temperatureC.toDouble())
            put("thermalStatus", m.thermalStatus)
            put("activeStreams", activeStreams)
            put("cacheProfile", cfg.cacheProfile.name)
            put("useDiskCache", cfg.useDiskCache)
            put("lanSpeedBps", lanSpeedBps)
            put("idleRemainingSec", m.idleRemainingSec)
            put("appVersion", BuildConfig.VERSION_NAME)
        }
    }

    private fun stopRelayAndSelf(keepErrorState: Boolean = false) {
        cleanup(keepErrorState)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } else {
            @Suppress("DEPRECATION")
            stopForeground(true)
        }
        stopSelf()
    }

    private fun cleanup(keepErrorState: Boolean = false) {
        monitorJob?.cancel()
        monitorJob = null

        discoveryBroadcaster?.stop()
        discoveryBroadcaster = null

        gatewayServer?.stop()
        gatewayServer = null

        app.processManager.stop()
        releaseLocks()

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
        if (!keepErrorState) {
            app.setServiceState(RelayServiceState.STOPPED)
        }
        updateTileState()
    }

    private fun startForegroundCompat(notification: Notification) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun acquireLocks() {
        try {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "NuvioRelay::CpuLock").apply {
                setReferenceCounted(false)
                acquire(12L * 60L * 60L * 1000L)
            }
        } catch (_: Exception) {
        }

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

    private fun releaseLocks() {
        try {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        } catch (_: Exception) {
        }
        wakeLock = null

        try {
            if (wifiLock?.isHeld == true) wifiLock?.release()
        } catch (_: Exception) {
        }
        wifiLock = null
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

        const val ACTION_START = "com.nuviorelay.action.START"
        const val ACTION_STOP = "com.nuviorelay.action.STOP"
        const val ACTION_APPLY_CONFIG = "com.nuviorelay.action.APPLY_CONFIG"

        fun start(context: Context) {
            val intent = Intent(context, RelayForegroundService::class.java).apply {
                action = ACTION_START
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun stop(context: Context) {
            val intent = Intent(context, RelayForegroundService::class.java).apply {
                action = ACTION_STOP
            }
            context.startService(intent)
        }

        fun applyConfig(context: Context) {
            if (RelayApp.instance.serviceState.value != RelayServiceState.RUNNING) return
            val intent = Intent(context, RelayForegroundService::class.java).apply {
                action = ACTION_APPLY_CONFIG
            }
            context.startService(intent)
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
