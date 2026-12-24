package com.nuviorelay.core

import org.json.JSONObject

object EngineProfileMapper {
    val DEFAULT_TRACKERS: List<String> = listOf(
        "udp://tracker.opentrackr.org:1337/announce",
        "udp://open.stealth.si:80/announce",
        "udp://tracker.torrent.eu.org:451/announce",
        "udp://exodus.desync.com:6969/announce",
        "udp://tracker.openbittorrent.com:6969/announce",
        "udp://open.demonii.com:1337/announce",
        "udp://tracker.moeking.me:6969/announce",
        "udp://explodie.org:6969/announce",
        "http://tracker.openbittorrent.com:80/announce",
        "https://tracker.tamersunion.org:443/announce"
    )

    fun toBtSetsJson(
        config: RelayConfig,
        torrentsSavePath: String,
        resolvedSettings: ResolvedEngineSettings = config.resolve()
    ): JSONObject {
        val resolved = resolvedSettings
        return JSONObject().apply {
            put("CacheSize", resolved.cacheBytes)
            put("ReaderReadAHead", resolved.readAheadPct)
            put("PreloadCache", resolved.preloadPct)
            put("UseDisk", resolved.useDiskCache)
            put("TorrentsSavePath", if (resolved.useDiskCache) torrentsSavePath else "")
            put("RemoveCacheOnDrop", resolved.removeCacheOnDrop)
            put("ForceEncrypt", false)
            put("RetrackersMode", 1)
            put("DefaultTrackers", DEFAULT_TRACKERS.joinToString("\n"))
            put("TorrentDisconnectTimeout", 45)
            put("EnableDebug", false)
            put("EnableDLNA", false)
            put("FriendlyName", config.deviceName)
            put("EnableRutorSearch", false)
            put("EnableTorznabSearch", false)
            put("EnableIPv6", false)
            put("DisableTCP", false)
            put("DisableUTP", false)
            put("DisableUPNP", true)
            put("DisableDHT", false)
            put("DisablePEX", false)
            put("EnableLPD", true)
            put("DisableUpload", !resolved.enableUpload)
            put("DownloadRateLimit", 0)
            put("UploadRateLimit", resolved.uploadLimitKbps)
            put("ConnectionsLimit", resolved.connectionsLimit)
            put("ResponsiveMode", true)
            put("PeersListenPort", 0)
            put("EnableBonjour", false)
        }
    }

    fun toSettingsRequestBody(
        config: RelayConfig,
        torrentsSavePath: String,
        resolvedSettings: ResolvedEngineSettings = config.resolve()
    ): JSONObject {
        return JSONObject().apply {
            put("action", "set")
            put("sets", toBtSetsJson(config, torrentsSavePath, resolvedSettings))
        }
    }
}
