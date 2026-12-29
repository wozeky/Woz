package com.nuviorelay.core

import org.json.JSONObject
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

enum class RootCause {
    HEALTHY,
    TORRENT_SWARM_STARVED,
    TORRENT_HOL_BLOCKED,
    LAN_WIFI_BOTTLENECK,
    PHONE_THERMAL_THROTTLE,
    ENGINE_UNRESPONSIVE,
    CACHE_PRESSURE_EVICTION,
    CODEC_AUDIO_INCOMPATIBLE,
    AVPLAY_PIPELINE_STALL;

    fun wireName(): String = name
}

enum class DiagnosisSeverity {
    OK,
    INFO,
    WARNING,
    CRITICAL;

    fun wireName(): String = name.lowercase(Locale.US)
}

data class RootCauseDiagnosis(
    val cause: RootCause,
    val confidencePct: Int,
    val severity: DiagnosisSeverity,
    val titleKey: String,
    val detail: String,
    val recommendation: String
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("cause", cause.wireName())
        put("confidencePct", confidencePct.coerceIn(0, 100))
        put("severity", severity.wireName())
        put("titleKey", titleKey)
        put("detail", detail)
        put("recommendation", recommendation)
    }
}

data class StreamHealthSnapshot(
    val hash: String,
    val ewmaFastDlBps: Double,
    val ewmaSlowDlBps: Double,
    val mpcDlBps: Double,
    val ewmaLanBps: Double,
    val estimatedBitrateBps: Double,
    val estimatedBitrateMbps: Double,
    val bitrateSource: String,
    val contiguousAheadBytes: Long,
    val contiguousAheadPieces: Int,
    val contiguousRunwaySec: Double,
    val predictedStallSec: Double,
    val headOfLineBlocked: Boolean,
    val wastedChunkRatio: Double,
    val cacheFillPct: Double,
    val diagnosis: RootCauseDiagnosis
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("ewmaFastDlBps", ewmaFastDlBps.toLong())
        put("ewmaSlowDlBps", ewmaSlowDlBps.toLong())
        put("mpcDlBps", mpcDlBps.toLong())
        put("ewmaLanBps", ewmaLanBps.toLong())
        put("estimatedBitrateBps", estimatedBitrateBps.toLong())
        put("estimatedBitrateMbps", ((estimatedBitrateMbps * 100.0).roundToInt()) / 100.0)
        put("bitrateSource", bitrateSource)
        put("contiguousAheadBytes", contiguousAheadBytes)
        put("contiguousAheadPieces", contiguousAheadPieces)
        put("contiguousRunwaySec", if (contiguousRunwaySec.isFinite()) ((contiguousRunwaySec * 10.0).roundToInt()) / 10.0 else -1.0)
        put("predictedStallSec", if (predictedStallSec.isFinite() && predictedStallSec >= 0.0) ((predictedStallSec * 10.0).roundToInt()) / 10.0 else -1.0)
        put("headOfLineBlocked", headOfLineBlocked)
        put("wastedChunkRatio", ((wastedChunkRatio * 1000.0).roundToInt()) / 1000.0)
        put("diagnosis", diagnosis.toJson())
    }
}

data class StreamSampleInput(
    val hash: String,
    val nowMs: Long,
    val downloadBps: Long,
    val lanThroughputBps: Long = 0L,
    val fileSizeBytes: Long = 0L,
    val ebmlDurationSec: Double = 0.0,
    val fileName: String = "",
    val torrServerBitRateStr: String = "",
    val connectedSeeders: Int = 0,
    val activePeers: Int = 0,
    val totalPeers: Int = 0,
    val cacheFilledBytes: Long = 0L,
    val cacheCapacityBytes: Long = 0L,
    val activeReaderPiece: Int = -1,
    val contiguousAheadBytes: Long = 0L,
    val contiguousAheadPieces: Int = 0,
    val frontierPieceCompletePct: Double = 0.0,
    val chunksReadUseful: Long = 0L,
    val chunksReadWasted: Long = 0L,
    val thermalStatus: String = "OK",
    val engineReady: Boolean = true,
    val hasRiskyOnlyAudio: Boolean = false,
    val upstreamWaitAvgMs: Double = 0.0,
    val downstreamWaitAvgMs: Double = 0.0,
    val activeStreams: Int = 0,
    val isEvictingUnderPressure: Boolean = false,
    val hasContiguousMeasurement: Boolean = false,
    val fileId: Int = -1
)

/**
 * Pure JVM adaptive streaming health, stall prediction, BOLA-inspired cache tuning,
 * and deterministic local root-cause diagnostic engine.
 */
class StreamHealthEngine(
    private val alphaFast: Double = DEFAULT_ALPHA_FAST,
    private val alphaSlow: Double = DEFAULT_ALPHA_SLOW,
    private val alphaLan: Double = DEFAULT_ALPHA_LAN
) {
    private data class HashState(
        var initializedDl: Boolean = false,
        var ewmaFastDlBps: Double = 0.0,
        var ewmaSlowDlBps: Double = 0.0,
        var initializedLan: Boolean = false,
        var ewmaLanBps: Double = 0.0,
        var lastReaderPiece: Int = -1,
        var readerPieceStuckSinceMs: Long = 0L,
        var prevFrontierPct: Double = 0.0,
        var lastSampleMs: Long = 0L
    )

    private val states = ConcurrentHashMap<String, HashState>()

    fun clearHash(hash: String) {
        val prefix = hash.lowercase(Locale.US).trim() + ":"
        states.keys.removeAll { it.startsWith(prefix) }
    }

    fun clearAll() {
        states.clear()
    }

    fun recordAndEvaluate(input: StreamSampleInput): StreamHealthSnapshot {
        val normHash = input.hash.lowercase(Locale.US).trim()
        val st = states.getOrPut("$normHash:${input.fileId}") { HashState() }

        val dl = input.downloadBps.coerceAtLeast(0L).toDouble()
        val lan = input.lanThroughputBps.coerceAtLeast(0L).toDouble()

        val (fastDl, slowDl, lanEwma, holBlocked) = synchronized(st) {
            if (!st.initializedDl) {
                st.ewmaFastDlBps = dl
                st.ewmaSlowDlBps = dl
                st.initializedDl = true
            } else {
                st.ewmaFastDlBps = alphaFast * dl + (1.0 - alphaFast) * st.ewmaFastDlBps
                st.ewmaSlowDlBps = alphaSlow * dl + (1.0 - alphaSlow) * st.ewmaSlowDlBps
            }

            if (lan > 0.0) {
                if (!st.initializedLan) {
                    st.ewmaLanBps = lan
                    st.initializedLan = true
                } else {
                    st.ewmaLanBps = alphaLan * lan + (1.0 - alphaLan) * st.ewmaLanBps
                }
            }

            val stuckNow = if (input.activeReaderPiece >= 0 && input.contiguousAheadPieces == 0 && input.activePeers > 0) {
                val samePiece = st.lastReaderPiece == input.activeReaderPiece
                val notAdvancing = input.frontierPieceCompletePct <= st.prevFrontierPct + 2.0
                if (!samePiece) {
                    st.lastReaderPiece = input.activeReaderPiece
                    st.readerPieceStuckSinceMs = input.nowMs
                    st.prevFrontierPct = input.frontierPieceCompletePct
                    false
                } else {
                    if (st.readerPieceStuckSinceMs == 0L || !notAdvancing) {
                        st.readerPieceStuckSinceMs = input.nowMs
                    }
                    st.prevFrontierPct = max(st.prevFrontierPct, input.frontierPieceCompletePct)
                    val stuckDuration = input.nowMs - st.readerPieceStuckSinceMs
                    stuckDuration > HOL_STUCK_THRESHOLD_MS && (dl > 0.0 || st.ewmaFastDlBps > 0.0)
                }
            } else {
                st.lastReaderPiece = input.activeReaderPiece
                st.readerPieceStuckSinceMs = 0L
                st.prevFrontierPct = input.frontierPieceCompletePct
                false
            }
            st.lastSampleMs = input.nowMs
            Quadruple(st.ewmaFastDlBps, st.ewmaSlowDlBps, st.ewmaLanBps, stuckNow)
        }

        val mpcDlBps = min(fastDl, slowDl).coerceAtLeast(0.0)
        val (estBitrateBps, bitrateSource) = estimateBitrateDemandBps(
            fileSizeBytes = input.fileSizeBytes,
            ebmlDurationSec = input.ebmlDurationSec,
            ewmaLanBps = lanEwma,
            fileName = input.fileName,
            torrServerBitRateStr = input.torrServerBitRateStr
        )

        val hasContiguousTelemetry = input.hasContiguousMeasurement || input.activeReaderPiece >= 0
        val runwayBytes = when {
            input.contiguousAheadBytes > 0L -> input.contiguousAheadBytes
            hasContiguousTelemetry -> 0L
            else -> input.cacheFilledBytes.coerceAtLeast(0L)
        }
        val contiguousRunwaySec = if (estBitrateBps > 0.0) {
            runwayBytes.toDouble() / estBitrateBps
        } else {
            0.0
        }

        val deficitBps = estBitrateBps - mpcDlBps
        val predictedStallSec = when {
            estBitrateBps <= 0.0 -> -1.0
            input.activeStreams <= 0 -> -1.0
            deficitBps <= estBitrateBps * 0.05 -> -1.0
            contiguousRunwaySec <= 0.0 -> 0.0
            else -> contiguousRunwaySec * (estBitrateBps / deficitBps)
        }

        val totalChunks = input.chunksReadUseful + input.chunksReadWasted
        val wastedRatio = if (totalChunks > 0L) {
            input.chunksReadWasted.toDouble() / totalChunks.toDouble()
        } else {
            0.0
        }

        val cacheFillPct = if (input.cacheCapacityBytes > 0L) {
            (input.cacheFilledBytes.toDouble() / input.cacheCapacityBytes.toDouble() * 100.0).coerceIn(0.0, 100.0)
        } else {
            0.0
        }

        val diagnosis = diagnose(
            engineReady = input.engineReady,
            thermalStatus = input.thermalStatus,
            headOfLineBlocked = holBlocked,
            connectedSeeders = input.connectedSeeders,
            activePeers = input.activePeers,
            totalPeers = input.totalPeers,
            mpcDlBps = mpcDlBps,
            ewmaLanBps = lanEwma,
            estimatedBitrateBps = estBitrateBps,
            contiguousRunwaySec = contiguousRunwaySec,
            predictedStallSec = predictedStallSec,
            wastedChunkRatio = wastedRatio,
            cacheFillPct = cacheFillPct,
            hasRiskyOnlyAudio = input.hasRiskyOnlyAudio,
            upstreamWaitAvgMs = input.upstreamWaitAvgMs,
            downstreamWaitAvgMs = input.downstreamWaitAvgMs,
            activeStreams = input.activeStreams,
            isEvictingUnderPressure = input.isEvictingUnderPressure
        )

        return StreamHealthSnapshot(
            hash = normHash,
            ewmaFastDlBps = fastDl,
            ewmaSlowDlBps = slowDl,
            mpcDlBps = mpcDlBps,
            ewmaLanBps = lanEwma,
            estimatedBitrateBps = estBitrateBps,
            estimatedBitrateMbps = estBitrateBps * 8.0 / 1_000_000.0,
            bitrateSource = bitrateSource,
            contiguousAheadBytes = input.contiguousAheadBytes,
            contiguousAheadPieces = input.contiguousAheadPieces,
            contiguousRunwaySec = contiguousRunwaySec,
            predictedStallSec = predictedStallSec,
            headOfLineBlocked = holBlocked,
            wastedChunkRatio = wastedRatio,
            cacheFillPct = cacheFillPct,
            diagnosis = diagnosis
        )
    }

    private data class Quadruple<A, B, C, D>(val first: A, val second: B, val third: C, val fourth: D)

    companion object {
        const val DEFAULT_ALPHA_FAST = 0.35
        const val DEFAULT_ALPHA_SLOW = 0.10
        const val DEFAULT_ALPHA_LAN = 0.25
        const val HOL_STUCK_THRESHOLD_MS = 3_500L

        private val REMUX_4K_REGEX = Regex("(?i)(2160p|4k|uhd|remux)")
        private val HD_1080_REGEX = Regex("(?i)(1080p|bluray|blu-ray)")
        private val BITRATE_PARSE_REGEX = Regex("(?i)([0-9]+(?:\\.[0-9]+)?)\\s*([kmg]?)(?:b|bit)?(?:/s|ps)")

        /**
         * Estimates required stream throughput in BYTES/sec.
         * Priority:
         * 1) fileSizeBytes / ebmlDurationSec * safetyFactor (1.35 for >=35 Mbps or 4K REMUX, else 1.25)
         * 2) TorrServer bit_rate string (when > 0)
         * 3) Measured EWMA LAN throughput (when active and plausible)
         * 4) Filename / size heuristic fallback
         */
        fun estimateBitrateDemandBps(
            fileSizeBytes: Long,
            ebmlDurationSec: Double,
            ewmaLanBps: Double = 0.0,
            fileName: String = "",
            torrServerBitRateStr: String = ""
        ): Pair<Double, String> {
            val isRemuxOr4k = REMUX_4K_REGEX.containsMatchIn(fileName)

            if (fileSizeBytes > 0L && ebmlDurationSec > 10.0) {
                val rawBps = fileSizeBytes.toDouble() / ebmlDurationSec
                val rawMbps = rawBps * 8.0 / 1_000_000.0
                if (rawMbps in 0.2..250.0) {
                    val safety = if (rawMbps >= 35.0 || isRemuxOr4k) 1.35 else 1.25
                    return (rawBps * safety) to "ebml_duration"
                }
            }

            parseBitrateStringToBytesPerSec(torrServerBitRateStr)?.let { parsedBps ->
                val mbps = parsedBps * 8.0 / 1_000_000.0
                if (mbps in 0.2..250.0) {
                    val safety = if (mbps >= 35.0 || isRemuxOr4k) 1.35 else 1.25
                    return (parsedBps * safety) to "torrserver_bitrate"
                }
            }

            if (ewmaLanBps > 125_000.0) { // > 1 Mbps
                return (ewmaLanBps * 1.15) to "ewma_lan"
            }

            val fallbackMbps = when {
                isRemuxOr4k && fileSizeBytes > 20L * 1024L * 1024L * 1024L -> 65.0
                isRemuxOr4k -> 30.0
                HD_1080_REGEX.containsMatchIn(fileName) -> 14.0
                fileSizeBytes > 8L * 1024L * 1024L * 1024L -> 22.0
                fileSizeBytes > 2L * 1024L * 1024L * 1024L -> 10.0
                else -> 6.0
            }
            return (fallbackMbps * 1_000_000.0 / 8.0) to "heuristic"
        }

        private fun parseBitrateStringToBytesPerSec(raw: String): Double? {
            if (raw.isBlank()) return null
            val m = BITRATE_PARSE_REGEX.find(raw.trim()) ?: return null
            val value = m.groupValues[1].toDoubleOrNull() ?: return null
            val unit = m.groupValues[2].lowercase(Locale.US)
            val isBytes = raw.contains("B/s") || raw.contains("Bps")
            val bitsMultiplier = when (unit) {
                "k" -> 1_000.0
                "m" -> 1_000_000.0
                "g" -> 1_000_000_000.0
                else -> 1.0
            }
            val rawPerSec = value * bitsMultiplier
            return if (isBytes) rawPerSec else rawPerSec / 8.0
        }

        /**
         * BOLA-inspired adaptive settings calculation bounded by available device RAM
         * and current thermal status.
         */
        fun recommendAutoSettings(
            availRamMb: Long,
            estimatedBitrateMbps: Double,
            thermalStatus: String,
            baseConfig: RelayConfig = RelayConfig(cacheProfile = CacheProfile.AUTO),
            thermalAutoThrottle: Boolean = baseConfig.thermalAutoThrottle
        ): ResolvedEngineSettings {
            val safeAvailMb = if (availRamMb > 0L) availRamMb else 1536L
            val ramBudgetMb = (safeAvailMb / 4L).toInt().coerceIn(64, 384)

            // Time-based runway at the estimated demand. Keep the memory and thermal
            // ceilings, including when a REMUX cannot fit a full minute in cache.
            val mbps = estimatedBitrateMbps.takeIf { it.isFinite() && it > 0.0 } ?: 0.0
            val targetSeconds = when {
                mbps >= 45.0 -> 60
                mbps >= 25.0 -> 50
                mbps >= 12.0 -> 40
                else -> 30
            }
            val demandMb = kotlin.math.ceil(mbps * 1_000_000.0 / 8.0 * targetSeconds / (1024 * 1024)).toInt()
            var cacheMb = min(demandMb.coerceIn(96, 384), ramBudgetMb)

            var readAheadPct = when {
                estimatedBitrateMbps >= 30.0 -> 95
                estimatedBitrateMbps >= 12.0 -> 92
                else -> 88
            }
            var preloadPct = when {
                estimatedBitrateMbps >= 45.0 -> 8
                estimatedBitrateMbps >= 20.0 -> 12
                estimatedBitrateMbps >= 10.0 -> 15
                else -> 18
            }
            var connectionsLimit = when {
                estimatedBitrateMbps >= 45.0 -> 65
                estimatedBitrateMbps >= 25.0 -> 50
                estimatedBitrateMbps >= 12.0 -> 40
                else -> 30
            }

            if (mbps >= 30.0) {
                // Request about five seconds at startup, bounded by the engine's preload limits.
                val fiveSecondsMb = mbps * 5.0 * 1_000_000.0 / 8.0 / (1024 * 1024)
                preloadPct = kotlin.math.ceil(100.0 * fiveSecondsMb / cacheMb).toInt().coerceIn(8, 18)
            }
            if (thermalAutoThrottle) {
                when (thermalStatus.uppercase(Locale.US)) {
                    "MODERATE" -> {
                        connectionsLimit = min(connectionsLimit, 36)
                        cacheMb = min(cacheMb, 256)
                    }
                    "SEVERE" -> {
                        connectionsLimit = min(connectionsLimit, 26)
                        cacheMb = min(cacheMb, 192)
                        readAheadPct = max(85, readAheadPct - 3)
                    }
                    "CRITICAL", "EMERGENCY", "SHUTDOWN" -> {
                        connectionsLimit = 20
                        cacheMb = min(cacheMb, 128)
                        readAheadPct = 85
                        preloadPct = max(preloadPct, 12)
                    }
                }
            }

            return ResolvedEngineSettings(
                cacheMb = cacheMb,
                cacheBytes = cacheMb.toLong() * 1024L * 1024L,
                readAheadPct = readAheadPct.coerceIn(85, 95),
                preloadPct = preloadPct.coerceIn(8, 18),
                connectionsLimit = connectionsLimit.coerceIn(20, 65),
                useDiskCache = baseConfig.useDiskCache,
                removeCacheOnDrop = baseConfig.removeCacheOnDrop,
                enableUpload = baseConfig.enableUpload,
                uploadLimitKbps = baseConfig.uploadLimitKbps.coerceAtLeast(0)
            )
        }

        fun diagnose(
            engineReady: Boolean,
            thermalStatus: String,
            headOfLineBlocked: Boolean,
            connectedSeeders: Int,
            activePeers: Int,
            totalPeers: Int,
            mpcDlBps: Double,
            ewmaLanBps: Double,
            estimatedBitrateBps: Double,
            contiguousRunwaySec: Double,
            predictedStallSec: Double,
            wastedChunkRatio: Double,
            cacheFillPct: Double,
            hasRiskyOnlyAudio: Boolean,
            upstreamWaitAvgMs: Double,
            downstreamWaitAvgMs: Double,
            activeStreams: Int,
            isEvictingUnderPressure: Boolean = false
        ): RootCauseDiagnosis {
            if (!engineReady) {
                return RootCauseDiagnosis(
                    cause = RootCause.ENGINE_UNRESPONSIVE,
                    confidencePct = 95,
                    severity = DiagnosisSeverity.CRITICAL,
                    titleKey = "diag_cause_engine_unresponsive",
                    detail = "Embedded torrent engine is not responding.",
                    recommendation = "Wait for automatic restart or switch to a backup phone."
                )
            }

            val thermalUpper = thermalStatus.uppercase(Locale.US)
            if (thermalUpper in setOf("SEVERE", "CRITICAL", "EMERGENCY", "SHUTDOWN")) {
                val conf = if (thermalUpper == "SEVERE") 82 else 93
                return RootCauseDiagnosis(
                    cause = RootCause.PHONE_THERMAL_THROTTLE,
                    confidencePct = conf,
                    severity = if (thermalUpper == "SEVERE") DiagnosisSeverity.WARNING else DiagnosisSeverity.CRITICAL,
                    titleKey = "diag_cause_thermal",
                    detail = "Phone thermal status is $thermalUpper; CPU/Wi-Fi may throttle.",
                    recommendation = "Keep phone ventilated/unplugged during 4K playback or hand off to a cooler backup phone."
                )
            }

            if (activeStreams > 0 && headOfLineBlocked) {
                return RootCauseDiagnosis(
                    cause = RootCause.TORRENT_HOL_BLOCKED,
                    confidencePct = 86,
                    severity = DiagnosisSeverity.WARNING,
                    titleKey = "diag_cause_hol_blocked",
                    detail = "Next sequential piece at playhead is stalled despite $activePeers active peers.",
                    recommendation = "Brief wait or small seek forward can let peer selection bypass the slow piece."
                )
            }

            if (activeStreams > 0 && isEvictingUnderPressure) {
                return RootCauseDiagnosis(
                    cause = RootCause.CACHE_PRESSURE_EVICTION,
                    confidencePct = 80,
                    severity = DiagnosisSeverity.WARNING,
                    titleKey = "diag_cause_cache_pressure",
                    detail = "Cache is cycling rapidly (${cacheFillPct.roundToInt()}% full) with high wasted ratio (${(wastedChunkRatio * 100).roundToInt()}%).",
                    recommendation = "Switch to AUTO/REMUX_4K profile or reduce concurrent streams."
                )
            }

            // Distinguish downstream LAN/Wi-Fi bottleneck from upstream torrent starvation
            if (activeStreams > 0 && downstreamWaitAvgMs >= 120.0 && downstreamWaitAvgMs > upstreamWaitAvgMs * 1.5 && contiguousRunwaySec >= 4.0) {
                return RootCauseDiagnosis(
                    cause = RootCause.LAN_WIFI_BOTTLENECK,
                    confidencePct = 84,
                    severity = DiagnosisSeverity.WARNING,
                    titleKey = "diag_cause_lan_bottleneck",
                    detail = "Phone buffer has ${String.format(Locale.US, "%.1f", contiguousRunwaySec)}s ready, but TV read latency averages ${downstreamWaitAvgMs.roundToInt()}ms.",
                    recommendation = "Use 5 GHz Wi-Fi or Ethernet for TV/phone and move closer to the router."
                )
            }

            if (activeStreams > 0 && estimatedBitrateBps > 0.0) {
                val starved = mpcDlBps < estimatedBitrateBps * 0.72 && (predictedStallSec in 0.0..20.0 || contiguousRunwaySec < 5.0)
                if (starved && (connectedSeeders <= 1 || activePeers <= 2 || upstreamWaitAvgMs >= 250.0)) {
                    val conf = when {
                        connectedSeeders == 0 && activePeers == 0 -> 94
                        connectedSeeders == 0 -> 88
                        else -> 78
                    }
                    return RootCauseDiagnosis(
                        cause = RootCause.TORRENT_SWARM_STARVED,
                        confidencePct = conf,
                        severity = if (contiguousRunwaySec < 3.0) DiagnosisSeverity.CRITICAL else DiagnosisSeverity.WARNING,
                        titleKey = "diag_cause_swarm_starved",
                        detail = "Swarm speed (${String.format(Locale.US, "%.1f", mpcDlBps * 8.0 / 1_000_000.0)} Mbps) is below demand (${String.format(Locale.US, "%.1f", estimatedBitrateBps * 8.0 / 1_000_000.0)} Mbps) with $connectedSeeders seeders / $activePeers active ($totalPeers total).",
                        recommendation = "Choose a healthier torrent source or wait for peer discovery."
                    )
                }

                if (ewmaLanBps > 0.0 && ewmaLanBps < estimatedBitrateBps * 0.75 && contiguousRunwaySec >= 6.0 && mpcDlBps >= estimatedBitrateBps * 0.85) {
                    return RootCauseDiagnosis(
                        cause = RootCause.LAN_WIFI_BOTTLENECK,
                        confidencePct = 77,
                        severity = DiagnosisSeverity.WARNING,
                        titleKey = "diag_cause_lan_bottleneck",
                        detail = "Torrent download is healthy, but LAN delivery (${String.format(Locale.US, "%.1f", ewmaLanBps * 8.0 / 1_000_000.0)} Mbps) lags demand.",
                        recommendation = "Prefer 5 GHz Wi-Fi or wired Ethernet between router and TV."
                    )
                }
            }

            if (activeStreams > 0 && wastedChunkRatio > 0.25 && cacheFillPct > 85.0) {
                return RootCauseDiagnosis(
                    cause = RootCause.CACHE_PRESSURE_EVICTION,
                    confidencePct = 72,
                    severity = DiagnosisSeverity.INFO,
                    titleKey = "diag_cause_cache_pressure",
                    detail = "Elevated wasted chunks (${(wastedChunkRatio * 100).roundToInt()}%) at ${cacheFillPct.roundToInt()}% cache usage.",
                    recommendation = "Avoid frequent rapid seeks or use a larger cache profile on high-RAM phones."
                )
            }

            if (hasRiskyOnlyAudio) {
                return RootCauseDiagnosis(
                    cause = RootCause.CODEC_AUDIO_INCOMPATIBLE,
                    confidencePct = 85,
                    severity = DiagnosisSeverity.INFO,
                    titleKey = "diag_cause_audio_codec",
                    detail = "Only DTS/TrueHD audio tracks detected; Samsung Tizen AVPlay may have no audio natively.",
                    recommendation = "Enable TV DTS/TrueHD audio conversion or pick a stream with E-AC-3/AC-3/AAC."
                )
            }

            return RootCauseDiagnosis(
                cause = RootCause.HEALTHY,
                confidencePct = 90,
                severity = DiagnosisSeverity.OK,
                titleKey = "diag_cause_healthy",
                detail = if (activeStreams > 0) "Streaming pipeline healthy." else "Relay ready and idle.",
                recommendation = "No action required."
            )
        }
    }
}
