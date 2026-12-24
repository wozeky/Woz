package com.nuviorelay

import com.nuviorelay.core.CacheProfile
import com.nuviorelay.core.EngineProfileMapper
import com.nuviorelay.core.RelayConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class EngineProfileMapperTest {

    @Test
    fun ecoProfileMapsCorrectly() {
        val cfg = RelayConfig(cacheProfile = CacheProfile.ECO, deviceName = "Infinix")
        val sets = EngineProfileMapper.toBtSetsJson(cfg, "/data/cache")

        assertEquals(96L * 1024L * 1024L, sets.getLong("CacheSize"))
        assertEquals(90, sets.getInt("ReaderReadAHead"))
        assertEquals(15, sets.getInt("PreloadCache"))
        assertEquals(25, sets.getInt("ConnectionsLimit"))
        assertFalse(sets.getBoolean("UseDisk"))
        assertEquals("", sets.getString("TorrentsSavePath"))
        assertTrue(sets.getBoolean("RemoveCacheOnDrop"))
        assertEquals(1, sets.getInt("RetrackersMode"))
        assertTrue(sets.getString("DefaultTrackers").contains("tracker.opentrackr.org"))
        assertFalse(sets.getBoolean("DisableDHT"))
        assertFalse(sets.getBoolean("DisablePEX"))
        assertFalse(sets.getBoolean("DisableUTP"))
        assertFalse(sets.getBoolean("DisableTCP"))
        assertTrue(sets.getBoolean("EnableLPD"))
        assertTrue(sets.getBoolean("ResponsiveMode"))
        assertEquals(45, sets.getInt("TorrentDisconnectTimeout"))
    }

    @Test
    fun remux4kAndDiskCacheMapCorrectly() {
        val cfg = RelayConfig(
            cacheProfile = CacheProfile.REMUX_4K,
            useDiskCache = true,
            enableUpload = false,
            uploadLimitKbps = 512
        )
        val body = EngineProfileMapper.toSettingsRequestBody(cfg, "/data/user/0/com.nuviorelay/files/torrserver/cache")
        assertEquals("set", body.getString("action"))
        val sets = body.getJSONObject("sets")
        assertEquals(384L * 1024L * 1024L, sets.getLong("CacheSize"))
        assertEquals(95, sets.getInt("ReaderReadAHead"))
        assertEquals(8, sets.getInt("PreloadCache"))
        assertEquals(60, sets.getInt("ConnectionsLimit"))
        assertTrue(sets.getBoolean("UseDisk"))
        assertEquals("/data/user/0/com.nuviorelay/files/torrserver/cache", sets.getString("TorrentsSavePath"))
        assertTrue(sets.getBoolean("DisableUpload"))
        assertEquals(512, sets.getInt("UploadRateLimit"))
        assertEquals(45, sets.getInt("TorrentDisconnectTimeout"))
    }

    @Test
    fun customProfileRespectsBounds() {
        val cfg = RelayConfig(
            cacheProfile = CacheProfile.CUSTOM,
            customCacheMb = 2048,
            customReadAheadPct = 20,
            customPreloadPct = 99,
            customConnectionsLimit = 5
        )
        val sets = EngineProfileMapper.toBtSetsJson(cfg, "/tmp")
        assertEquals(1024L * 1024L * 1024L, sets.getLong("CacheSize"))
        assertEquals(50, sets.getInt("ReaderReadAHead"))
        assertEquals(95, sets.getInt("PreloadCache"))
        assertEquals(10, sets.getInt("ConnectionsLimit"))
    }

    @Test
    fun autoProfileAndResolvedOverrideMapCorrectly() {
        val cfg = RelayConfig(cacheProfile = CacheProfile.AUTO, deviceName = "GT20")
        assertEquals(CacheProfile.AUTO, CacheProfile.fromName(null))
        assertEquals(CacheProfile.AUTO, CacheProfile.fromName("unknown"))
        assertEquals(CacheProfile.BALANCED, CacheProfile.fromName("BALANCED"))

        val overrideSettings = com.nuviorelay.core.StreamHealthEngine.recommendAutoSettings(
            availRamMb = 512L,
            estimatedBitrateMbps = 60.0,
            thermalStatus = "SEVERE",
            baseConfig = cfg
        )
        val sets = EngineProfileMapper.toBtSetsJson(cfg, "/tmp", overrideSettings)
        assertEquals(128L * 1024L * 1024L, sets.getLong("CacheSize"))
        assertEquals(26, sets.getInt("ConnectionsLimit"))
        assertEquals(45, sets.getInt("TorrentDisconnectTimeout"))
    }
}
