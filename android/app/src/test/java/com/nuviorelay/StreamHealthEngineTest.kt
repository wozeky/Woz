package com.nuviorelay

import com.nuviorelay.core.CacheProfile
import com.nuviorelay.core.RelayConfig
import com.nuviorelay.core.RootCause
import com.nuviorelay.core.StreamHealthEngine
import com.nuviorelay.core.StreamSampleInput
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class StreamHealthEngineTest {
    @Test
    fun aDifferentEpisodeDoesNotInheritThroughputHistory() {
        val engine = StreamHealthEngine()
        val sample = StreamSampleInput(hash = "season", fileId = 1, nowMs = 1000L, downloadBps = 10000000L)
        engine.recordAndEvaluate(sample)
        val next = engine.recordAndEvaluate(sample.copy(fileId = 2, nowMs = 2000L, downloadBps = 0L))
        assertEquals(0.0, next.ewmaFastDlBps, 0.0)
        engine.clearHash("season")
        assertEquals(0.0, engine.recordAndEvaluate(sample.copy(downloadBps = 0L)).ewmaFastDlBps, 0.0)
    }


    @Test
    fun dualEwmaAndMpcLowerBoundTrackSpeedDropsImmediately() {
        val engine = StreamHealthEngine()
        val s1 = engine.recordAndEvaluate(
            StreamSampleInput(
                hash = "h1",
                nowMs = 1_000L,
                downloadBps = 10_000_000L,
                fileSizeBytes = 10L * 1024L * 1024L * 1024L,
                ebmlDurationSec = 7_200.0,
                activeStreams = 1
            )
        )
        assertEquals(10_000_000.0, s1.mpcDlBps, 1.0)

        // Sudden drop drags fast EWMA down faster than slow EWMA -> MPC takes min(fast, slow)
        val s2 = engine.recordAndEvaluate(
            StreamSampleInput(
                hash = "h1",
                nowMs = 3_000L,
                downloadBps = 1_000_000L,
                fileSizeBytes = 10L * 1024L * 1024L * 1024L,
                ebmlDurationSec = 7_200.0,
                activeStreams = 1
            )
        )
        assertTrue(s2.ewmaFastDlBps < s2.ewmaSlowDlBps)
        assertEquals(s2.ewmaFastDlBps, s2.mpcDlBps, 1.0)
    }

    @Test
    fun bitrateDemandUsesSafetyFactor135For4kRemuxAnd125ForStandard() {
        val size = 50L * 1000L * 1000L * 1000L // 50 GB
        val duration = 7_200.0 // 2h -> raw ~55.6 Mbps
        val (remuxBps, remuxSrc) = StreamHealthEngine.estimateBitrateDemandBps(size, duration, fileName = "Movie.2160p.REMUX.mkv")
        assertEquals("ebml_duration", remuxSrc)
        assertEquals((size / duration) * 1.35, remuxBps, 100.0)

        val stdSize = 4L * 1000L * 1000L * 1000L // 4 GB -> raw ~4.4 Mbps
        val (stdBps, stdSrc) = StreamHealthEngine.estimateBitrateDemandBps(stdSize, duration, fileName = "Movie.1080p.WEB.mkv")
        assertEquals("ebml_duration", stdSrc)
        assertEquals((stdSize / duration) * 1.25, stdBps, 100.0)
    }

    @Test
    fun detectsHeadOfLineBlockAfterThreshold() {
        val engine = StreamHealthEngine()
        val first = engine.recordAndEvaluate(
            StreamSampleInput(
                hash = "hol",
                nowMs = 10_000L,
                downloadBps = 2_000_000L,
                activeReaderPiece = 5,
                contiguousAheadPieces = 0,
                frontierPieceCompletePct = 10.0,
                activePeers = 6,
                activeStreams = 1
            )
        )
        assertFalse(first.headOfLineBlocked)

        val stuck = engine.recordAndEvaluate(
            StreamSampleInput(
                hash = "hol",
                nowMs = 14_500L, // 4.5s later, same piece, still 0 ahead
                downloadBps = 2_000_000L,
                activeReaderPiece = 5,
                contiguousAheadPieces = 0,
                frontierPieceCompletePct = 10.5,
                activePeers = 6,
                activeStreams = 1
            )
        )
        assertTrue(stuck.headOfLineBlocked)
        assertEquals(RootCause.TORRENT_HOL_BLOCKED, stuck.diagnosis.cause)
    }

    @Test
    fun stallPredictionComputesFiniteEtaWhenDownloadingBelowDemand() {
        val engine = StreamHealthEngine()
        val snap = engine.recordAndEvaluate(
            StreamSampleInput(
                hash = "stall",
                nowMs = 1_000L,
                downloadBps = 1_000_000L, // 8 Mbps
                fileSizeBytes = 10_800_000_000L, // 10.8 GB over 3600s -> 24 Mbps raw * 1.25 = 30 Mbps (3.75 MB/s)
                ebmlDurationSec = 3_600.0,
                contiguousAheadBytes = 15_000_000L, // 4s runway
                connectedSeeders = 0,
                activePeers = 1,
                activeStreams = 1
            )
        )
        assertTrue(snap.predictedStallSec in 1.0..15.0)
        assertEquals(RootCause.TORRENT_SWARM_STARVED, snap.diagnosis.cause)
    }

    @Test
    fun adaptiveCacheBudgetsSecondsWithoutCrossingMemoryCeilings() {
        val fast = StreamHealthEngine.recommendAutoSettings(4096, 80.0, "OK")
        val slow = StreamHealthEngine.recommendAutoSettings(4096, 12.0, "OK")
        assertEquals(384, fast.cacheMb)
        assertTrue(slow.cacheMb < fast.cacheMb)
        assertTrue(fast.preloadPct in 12..18)
        assertEquals(192, StreamHealthEngine.recommendAutoSettings(4096, 80.0, "SEVERE").cacheMb)
    }

    @Test
    fun recommendAutoSettingsCapsByRamAndThermalStatus() {
        val lowRam = StreamHealthEngine.recommendAutoSettings(
            availRamMb = 400L,
            estimatedBitrateMbps = 65.0,
            thermalStatus = "OK",
            baseConfig = RelayConfig(cacheProfile = CacheProfile.AUTO)
        )
        assertEquals(100, lowRam.cacheMb) // 400 / 4

        val hot = StreamHealthEngine.recommendAutoSettings(
            availRamMb = 4096L,
            estimatedBitrateMbps = 65.0,
            thermalStatus = "CRITICAL",
            baseConfig = RelayConfig(cacheProfile = CacheProfile.AUTO)
        )
        assertEquals(128, hot.cacheMb)
        assertEquals(20, hot.connectionsLimit)
    }

    @Test
    fun diagnoseDistinguishesAllRootCausesDeterministically() {
        assertEquals(
            RootCause.ENGINE_UNRESPONSIVE,
            StreamHealthEngine.diagnose(false, "OK", false, 5, 10, 20, 0.0, 0.0, 1e6, 0.0, -1.0, 0.0, 0.0, false, 0.0, 0.0, 1).cause
        )
        assertEquals(
            RootCause.PHONE_THERMAL_THROTTLE,
            StreamHealthEngine.diagnose(true, "SEVERE", false, 5, 10, 20, 5e6, 0.0, 1e6, 10.0, -1.0, 0.0, 50.0, false, 0.0, 0.0, 1).cause
        )
        assertEquals(
            RootCause.TORRENT_HOL_BLOCKED,
            StreamHealthEngine.diagnose(true, "OK", true, 5, 10, 20, 5e6, 0.0, 1e6, 0.0, -1.0, 0.0, 50.0, false, 0.0, 0.0, 1).cause
        )
        assertEquals(
            RootCause.CACHE_PRESSURE_EVICTION,
            StreamHealthEngine.diagnose(true, "OK", false, 5, 10, 20, 5e6, 0.0, 1e6, 5.0, -1.0, 0.3, 95.0, false, 0.0, 0.0, 1, isEvictingUnderPressure = true).cause
        )
        assertEquals(
            RootCause.LAN_WIFI_BOTTLENECK,
            StreamHealthEngine.diagnose(true, "OK", false, 5, 10, 20, 5e6, 0.0, 1e6, 8.0, -1.0, 0.0, 50.0, false, 20.0, 180.0, 1).cause
        )
        assertEquals(
            RootCause.TORRENT_SWARM_STARVED,
            StreamHealthEngine.diagnose(true, "OK", false, 0, 1, 5, 500_000.0, 0.0, 2_000_000.0, 2.0, 3.0, 0.0, 10.0, false, 300.0, 10.0, 1).cause
        )
        assertEquals(
            RootCause.CODEC_AUDIO_INCOMPATIBLE,
            StreamHealthEngine.diagnose(true, "OK", false, 10, 20, 50, 8e6, 0.0, 2e6, 20.0, -1.0, 0.0, 60.0, true, 10.0, 5.0, 1).cause
        )
        assertEquals(
            RootCause.HEALTHY,
            StreamHealthEngine.diagnose(true, "OK", false, 10, 20, 50, 8e6, 0.0, 2e6, 20.0, -1.0, 0.0, 60.0, false, 10.0, 5.0, 1).cause
        )
    }

    @Test
    fun zeroContiguousAheadDoesNotFallbackToTotalCacheBytes() {
        val engine = StreamHealthEngine()
        val snap = engine.recordAndEvaluate(
            StreamSampleInput(
                hash = "zero-runway",
                nowMs = 2_000L,
                downloadBps = 2_000_000L,
                fileSizeBytes = 10_800_000_000L,
                ebmlDurationSec = 3_600.0,
                cacheFilledBytes = 74_550_000L, // Would have looked like ~19.88s runway if misused!
                cacheCapacityBytes = 192L * 1024L * 1024L,
                activeReaderPiece = 10,
                contiguousAheadBytes = 0L,
                contiguousAheadPieces = 0,
                hasContiguousMeasurement = true,
                activeStreams = 1
            )
        )
        assertEquals(0.0, snap.contiguousRunwaySec, 0.001)
    }
}
