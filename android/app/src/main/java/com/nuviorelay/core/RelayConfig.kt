package com.nuviorelay.core

import android.os.Build

enum class CacheProfile(
    val cacheMb: Int,
    val readAheadPct: Int,
    val preloadPct: Int,
    val connectionsLimit: Int
) {
    AUTO(cacheMb = 192, readAheadPct = 92, preloadPct = 12, connectionsLimit = 40),
    ECO(cacheMb = 96, readAheadPct = 90, preloadPct = 15, connectionsLimit = 25),
    BALANCED(cacheMb = 192, readAheadPct = 95, preloadPct = 12, connectionsLimit = 40),
    REMUX_4K(cacheMb = 384, readAheadPct = 95, preloadPct = 8, connectionsLimit = 60),
    CUSTOM(cacheMb = 192, readAheadPct = 95, preloadPct = 12, connectionsLimit = 40);

    companion object {
        fun fromName(name: String?): CacheProfile {
            if (name.isNullOrBlank()) return AUTO
            return entries.firstOrNull { it.name.equals(name, ignoreCase = true) } ?: AUTO
        }
    }
}

data class ResolvedEngineSettings(
    val cacheMb: Int,
    val cacheBytes: Long,
    val readAheadPct: Int,
    val preloadPct: Int,
    val connectionsLimit: Int,
    val useDiskCache: Boolean,
    val removeCacheOnDrop: Boolean,
    val enableUpload: Boolean,
    val uploadLimitKbps: Int
)

data class RelayConfig(
    val cacheProfile: CacheProfile = CacheProfile.AUTO,
    val customCacheMb: Int = 192,
    val customReadAheadPct: Int = 95,
    val customPreloadPct: Int = 12,
    val customConnectionsLimit: Int = 40,
    val useDiskCache: Boolean = false,
    val removeCacheOnDrop: Boolean = true,
    val idleShutdownMinutes: Int = 30,
    val blockOnMobileData: Boolean = true,
    val thermalAutoThrottle: Boolean = true,
    val enableMdnsDiscovery: Boolean = false,
    val deviceName: String = defaultDeviceName(),
    val languageOverride: String = "system",
    val enableUpload: Boolean = true,
    val uploadLimitKbps: Int = 0,
    val gatewayPort: Int = 8765,
    val enginePort: Int = 8090
) {
    fun resolve(): ResolvedEngineSettings {
        val cacheMb = if (cacheProfile == CacheProfile.CUSTOM) {
            customCacheMb.coerceIn(32, 1024)
        } else {
            cacheProfile.cacheMb
        }
        val readAhead = if (cacheProfile == CacheProfile.CUSTOM) {
            customReadAheadPct.coerceIn(50, 100)
        } else {
            cacheProfile.readAheadPct
        }
        val preload = if (cacheProfile == CacheProfile.CUSTOM) {
            customPreloadPct.coerceIn(5, 95)
        } else {
            cacheProfile.preloadPct
        }
        val connections = if (cacheProfile == CacheProfile.CUSTOM) {
            customConnectionsLimit.coerceIn(10, 120)
        } else {
            cacheProfile.connectionsLimit
        }
        return ResolvedEngineSettings(
            cacheMb = cacheMb,
            cacheBytes = cacheMb.toLong() * 1024L * 1024L,
            readAheadPct = readAhead,
            preloadPct = preload,
            connectionsLimit = connections,
            useDiskCache = useDiskCache,
            removeCacheOnDrop = removeCacheOnDrop,
            enableUpload = enableUpload,
            uploadLimitKbps = uploadLimitKbps.coerceAtLeast(0)
        )
    }

    companion object {
        val IDLE_TIMEOUT_OPTIONS = listOf(0, 15, 30, 60)

        fun defaultDeviceName(): String {
            return try {
                val model = Build.MODEL?.trim().orEmpty()
                if (model.isNotEmpty()) "$model Relay" else "Nuvio Relay"
            } catch (_: Throwable) {
                "Nuvio Relay"
            }
        }
    }
}
