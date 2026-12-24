package com.nuviorelay.core

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

class RelayConfigStore(context: Context) {
    private val prefs: SharedPreferences =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private val _config = MutableStateFlow(load())
    val config: StateFlow<RelayConfig> = _config.asStateFlow()

    fun current(): RelayConfig = _config.value

    fun update(transform: (RelayConfig) -> RelayConfig): RelayConfig {
        val updated = transform(_config.value).sanitized()
        save(updated)
        _config.value = updated
        return updated
    }

    fun set(newConfig: RelayConfig): RelayConfig {
        val sanitized = newConfig.sanitized()
        save(sanitized)
        _config.value = sanitized
        return sanitized
    }

    private fun load(): RelayConfig {
        return RelayConfig(
            cacheProfile = CacheProfile.fromName(prefs.getString(KEY_CACHE_PROFILE, CacheProfile.AUTO.name)),
            customCacheMb = prefs.getInt(KEY_CUSTOM_CACHE_MB, 192),
            customReadAheadPct = prefs.getInt(KEY_CUSTOM_READ_AHEAD, 95),
            customPreloadPct = prefs.getInt(KEY_CUSTOM_PRELOAD, 12),
            customConnectionsLimit = prefs.getInt(KEY_CUSTOM_CONNECTIONS, 40),
            useDiskCache = prefs.getBoolean(KEY_USE_DISK_CACHE, false),
            removeCacheOnDrop = prefs.getBoolean(KEY_REMOVE_ON_DROP, true),
            idleShutdownMinutes = prefs.getInt(KEY_IDLE_MINUTES, 30),
            blockOnMobileData = prefs.getBoolean(KEY_BLOCK_MOBILE, true),
            thermalAutoThrottle = prefs.getBoolean(KEY_THERMAL_AUTO_THROTTLE, true),
            enableMdnsDiscovery = prefs.getBoolean(KEY_ENABLE_MDNS, false),
            deviceName = prefs.getString(KEY_DEVICE_NAME, null)
                ?.takeIf { it.isNotBlank() }
                ?: RelayConfig.defaultDeviceName(),
            languageOverride = prefs.getString(KEY_LANGUAGE, "system") ?: "system",
            enableUpload = prefs.getBoolean(KEY_ENABLE_UPLOAD, true),
            uploadLimitKbps = prefs.getInt(KEY_UPLOAD_LIMIT_KBPS, 0),
            gatewayPort = prefs.getInt(KEY_GATEWAY_PORT, 8765),
            enginePort = prefs.getInt(KEY_ENGINE_PORT, 8090)
        ).sanitized()
    }

    private fun save(cfg: RelayConfig) {
        prefs.edit()
            .putString(KEY_CACHE_PROFILE, cfg.cacheProfile.name)
            .putInt(KEY_CUSTOM_CACHE_MB, cfg.customCacheMb)
            .putInt(KEY_CUSTOM_READ_AHEAD, cfg.customReadAheadPct)
            .putInt(KEY_CUSTOM_PRELOAD, cfg.customPreloadPct)
            .putInt(KEY_CUSTOM_CONNECTIONS, cfg.customConnectionsLimit)
            .putBoolean(KEY_USE_DISK_CACHE, cfg.useDiskCache)
            .putBoolean(KEY_REMOVE_ON_DROP, cfg.removeCacheOnDrop)
            .putInt(KEY_IDLE_MINUTES, cfg.idleShutdownMinutes)
            .putBoolean(KEY_BLOCK_MOBILE, cfg.blockOnMobileData)
            .putBoolean(KEY_THERMAL_AUTO_THROTTLE, cfg.thermalAutoThrottle)
            .putBoolean(KEY_ENABLE_MDNS, cfg.enableMdnsDiscovery)
            .putString(KEY_DEVICE_NAME, cfg.deviceName)
            .putString(KEY_LANGUAGE, cfg.languageOverride)
            .putBoolean(KEY_ENABLE_UPLOAD, cfg.enableUpload)
            .putInt(KEY_UPLOAD_LIMIT_KBPS, cfg.uploadLimitKbps)
            .putInt(KEY_GATEWAY_PORT, cfg.gatewayPort)
            .putInt(KEY_ENGINE_PORT, cfg.enginePort)
            .apply()
    }

    private fun RelayConfig.sanitized(): RelayConfig = copy(
        customCacheMb = customCacheMb.coerceIn(32, 1024),
        customReadAheadPct = customReadAheadPct.coerceIn(50, 100),
        customPreloadPct = customPreloadPct.coerceIn(5, 95),
        customConnectionsLimit = customConnectionsLimit.coerceIn(10, 120),
        idleShutdownMinutes = if (idleShutdownMinutes in RelayConfig.IDLE_TIMEOUT_OPTIONS) idleShutdownMinutes else 30,
        deviceName = deviceName.trim().take(48).ifEmpty { RelayConfig.defaultDeviceName() },
        languageOverride = when (languageOverride) {
            "tr", "en", "system" -> languageOverride
            else -> "system"
        },
        uploadLimitKbps = uploadLimitKbps.coerceAtLeast(0),
        gatewayPort = gatewayPort.coerceIn(1024, 65535),
        enginePort = enginePort.coerceIn(1024, 65535)
    )

    companion object {
        private const val PREFS_NAME = "nuvio_relay_config"
        private const val KEY_CACHE_PROFILE = "cache_profile"
        private const val KEY_CUSTOM_CACHE_MB = "custom_cache_mb"
        private const val KEY_CUSTOM_READ_AHEAD = "custom_read_ahead_pct"
        private const val KEY_CUSTOM_PRELOAD = "custom_preload_pct"
        private const val KEY_CUSTOM_CONNECTIONS = "custom_connections_limit"
        private const val KEY_USE_DISK_CACHE = "use_disk_cache"
        private const val KEY_REMOVE_ON_DROP = "remove_cache_on_drop"
        private const val KEY_IDLE_MINUTES = "idle_shutdown_minutes"
        private const val KEY_BLOCK_MOBILE = "block_on_mobile_data"
        private const val KEY_THERMAL_AUTO_THROTTLE = "thermal_auto_throttle"
        private const val KEY_ENABLE_MDNS = "enable_mdns_discovery"
        private const val KEY_DEVICE_NAME = "device_name"
        private const val KEY_LANGUAGE = "language_override"
        private const val KEY_ENABLE_UPLOAD = "enable_upload"
        private const val KEY_UPLOAD_LIMIT_KBPS = "upload_limit_kbps"
        private const val KEY_GATEWAY_PORT = "gateway_port"
        private const val KEY_ENGINE_PORT = "engine_port"
    }
}
