package com.nuviorelay.server

import org.json.JSONArray
import org.json.JSONObject
import java.nio.charset.StandardCharsets
import java.util.Locale

enum class AudioCompatStatus {
    SUPPORTED,
    UNSUPPORTED_OR_RISKY,
    UNKNOWN
}

data class MediaTrackInfo(
    val trackNumber: Int,
    val trackType: Int,
    val codecId: String,
    val language: String,
    val name: String,
    val channels: Int? = null,
    val sampleRateHz: Double? = null,
    val isDefault: Boolean = false,
    val isForced: Boolean = false,
    val isCommentary: Boolean = false,
    val compat: AudioCompatStatus = AudioCompatStatus.UNKNOWN
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("trackNumber", trackNumber)
        put("trackType", trackType)
        put("codecId", codecId)
        put("language", language)
        put("name", name)
        if (channels != null) put("channels", channels)
        if (sampleRateHz != null) put("sampleRateHz", sampleRateHz)
        put("isDefault", isDefault)
        put("isForced", isForced)
        put("isCommentary", isCommentary)
        put("compat", compat.name)
    }
}

data class VideoProbeInfo(
    val codecId: String,
    val pixelWidth: Int? = null,
    val pixelHeight: Int? = null,
    val hdrFormat: String? = null
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("codecId", codecId)
        if (pixelWidth != null) put("pixelWidth", pixelWidth)
        if (pixelHeight != null) put("pixelHeight", pixelHeight)
        if (hdrFormat != null) put("hdrFormat", hdrFormat) else put("hdrFormat", JSONObject.NULL)
    }
}

data class AudioProbeResult(
    val isMatroska: Boolean,
    val audioTracks: List<MediaTrackInfo>,
    val videoCodecs: List<String>,
    val recommendedAudioTrackIndex: Int?,
    val hasRiskyOnlyAudio: Boolean,
    val warning: String?,
    val subtitleTracks: List<MediaTrackInfo> = emptyList(),
    val videoTracks: List<VideoProbeInfo> = emptyList(),
    val durationSeconds: Double? = null,
    val hasFrontCues: Boolean = false
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("isMatroska", isMatroska)
        put("audioTracks", JSONArray().apply {
            audioTracks.forEach { put(it.toJson()) }
        })
        put("subtitleTracks", JSONArray().apply {
            subtitleTracks.forEach { put(it.toJson()) }
        })
        put("videoCodecs", JSONArray().apply {
            videoCodecs.forEach { put(it) }
        })
        put("videoTracks", JSONArray().apply {
            videoTracks.forEach { put(it.toJson()) }
        })
        if (durationSeconds != null && durationSeconds.isFinite() && durationSeconds > 0.0) {
            put("durationSeconds", durationSeconds)
        } else {
            put("durationSeconds", JSONObject.NULL)
        }
        put("hasFrontCues", hasFrontCues)
        if (recommendedAudioTrackIndex != null) {
            put("recommendedAudioTrackIndex", recommendedAudioTrackIndex)
        } else {
            put("recommendedAudioTrackIndex", JSONObject.NULL)
        }
        put("hasRiskyOnlyAudio", hasRiskyOnlyAudio)
        if (warning != null) put("warning", warning) else put("warning", JSONObject.NULL)
    }
}

object AudioCompatAnalyzer {
    // EBML Master Element IDs (marker bit preserved)
    private const val ID_EBML = 0x1A45DFA3L
    private const val ID_SEGMENT = 0x18538067L
    private const val ID_SEEK_HEAD = 0x114D9B74L
    private const val ID_SEEK = 0x4DBBL
    private const val ID_SEEK_ID = 0x53ABL
    private const val ID_INFO = 0x1549A966L
    private const val ID_TIMESTAMP_SCALE = 0x2AD7B1L
    private const val ID_DURATION = 0x4489L
    private const val ID_CUES = 0x1C53BB6BL
    private const val ID_TRACKS = 0x1654AE6BL
    private const val ID_TRACK_ENTRY = 0xAEL
    private const val ID_VIDEO = 0xE0L
    private const val ID_AUDIO = 0xE1L
    private const val ID_COLOUR = 0x55B0L

    // TrackEntry Child Element IDs
    private const val ID_TRACK_NUMBER = 0xD7L
    private const val ID_TRACK_TYPE = 0x83L
    private const val ID_FLAG_DEFAULT = 0x88L
    private const val ID_FLAG_FORCED = 0x55AAL
    private const val ID_CODEC_ID = 0x86L
    private const val ID_LANGUAGE = 0x22B59CL
    private const val ID_LANGUAGE_BCP47 = 0x22B59DL
    private const val ID_NAME = 0x536EL

    // Audio / Video Child Element IDs
    private const val ID_SAMPLING_FREQ = 0xB5L
    private const val ID_CHANNELS = 0x9FL
    private const val ID_PIXEL_WIDTH = 0xB0L
    private const val ID_PIXEL_HEIGHT = 0xBAL
    private const val ID_TRANSFER_CHARACTERISTICS = 0x55BAL

    private const val TRACK_TYPE_VIDEO = 1
    private const val TRACK_TYPE_AUDIO = 2
    private const val TRACK_TYPE_SUBTITLE = 17

    private val CUES_ID_BYTES = byteArrayOf(0x1C, 0x53, 0xBB.toByte(), 0x6B)
    private val COMMENTARY_REGEX = Regex("(?i)(commentary|director|audio\\s*desc|descriptive|\\bvisually\\s*impaired\\b|\\bcomments\\b)")

    private val SUPPORTED_CODECS = setOf(
        "A_AC3",
        "A_EAC3",
        "A_AAC",
        "A_MPEG/L3",
        "A_MPEG/L2",
        "A_FLAC",
        "A_OPUS"
    )

    private val RISKY_CODECS = setOf(
        "A_TRUEHD",
        "A_MLP",
        "A_DTS",
        "A_DTS/EXPRESS",
        "A_DTS/LOSSLESS"
    )

    fun classifyCodec(codecId: String): AudioCompatStatus {
        val norm = codecId.trim().uppercase(Locale.US)
        return when {
            norm in SUPPORTED_CODECS -> AudioCompatStatus.SUPPORTED
            norm.startsWith("A_AAC/") -> AudioCompatStatus.SUPPORTED
            norm.startsWith("A_PCM/") -> AudioCompatStatus.SUPPORTED
            norm in RISKY_CODECS -> AudioCompatStatus.UNSUPPORTED_OR_RISKY
            norm.startsWith("A_DTS") -> AudioCompatStatus.UNSUPPORTED_OR_RISKY
            else -> AudioCompatStatus.UNKNOWN
        }
    }

    private fun isCommentaryTrack(name: String): Boolean {
        if (name.isBlank()) return false
        return COMMENTARY_REGEX.containsMatchIn(name)
    }

    private fun codecQualityRank(codecId: String): Int {
        val norm = codecId.trim().uppercase(Locale.US)
        return when {
            norm == "A_EAC3" -> 100
            norm == "A_AC3" -> 90
            norm == "A_AAC" || norm.startsWith("A_AAC/") -> 80
            norm == "A_FLAC" -> 70
            norm == "A_OPUS" -> 60
            norm == "A_MPEG/L3" || norm == "A_MPEG/L2" -> 50
            norm.startsWith("A_PCM/") -> 45
            else -> 10
        }
    }

    fun analyze(bytes: ByteArray, length: Int = bytes.size): AudioProbeResult {
        val limit = length.coerceIn(0, bytes.size)
        if (limit < 4 || !startsWithEbmlHeader(bytes, limit)) {
            return AudioProbeResult(
                isMatroska = false,
                audioTracks = emptyList(),
                videoCodecs = emptyList(),
                recommendedAudioTrackIndex = null,
                hasRiskyOnlyAudio = false,
                warning = null
            )
        }

        val audioTracks = mutableListOf<MediaTrackInfo>()
        val subtitleTracks = mutableListOf<MediaTrackInfo>()
        val videoTracks = mutableListOf<VideoProbeInfo>()
        val meta = SegmentMeta()

        var pos = 0
        while (pos < limit) {
            val idRes = readVint(bytes, pos, limit, keepMarker = true) ?: break
            val sizeRes = readVint(bytes, idRes.nextPos, limit, keepMarker = false) ?: break
            val dataStart = sizeRes.nextPos
            val dataEnd = if (sizeRes.unknownSize) limit else minOf(dataStart.toLong() + sizeRes.value, limit.toLong()).toInt()
            if (dataEnd < dataStart) break

            when (idRes.value) {
                ID_EBML -> pos = dataEnd
                ID_SEGMENT -> {
                    parseSegmentChildren(bytes, dataStart, dataEnd, audioTracks, subtitleTracks, videoTracks, meta)
                    pos = dataEnd
                }
                else -> {
                    if (sizeRes.unknownSize) break
                    pos = dataEnd
                }
            }
        }

        val videoCodecs = videoTracks.map { it.codecId }
        val durationSeconds = if (meta.rawDuration != null && meta.rawDuration!! > 0.0 && meta.timestampScale > 0L) {
            (meta.rawDuration!! * meta.timestampScale.toDouble()) / 1_000_000_000.0
        } else {
            null
        }

        // Compute best Tizen-compatible audio track index (0-based within audioTracks)
        val supportedIndices = audioTracks.withIndex().filter { it.value.compat == AudioCompatStatus.SUPPORTED }
        val recommended = when {
            supportedIndices.isNotEmpty() -> {
                supportedIndices.maxWithOrNull(
                    compareBy<IndexedValue<MediaTrackInfo>>(
                        { if (!it.value.isCommentary) 1 else 0 },
                        { codecQualityRank(it.value.codecId) },
                        { if (it.value.isDefault) 1 else 0 },
                        { -(it.index) }
                    )
                )?.index
            }
            audioTracks.isNotEmpty() -> {
                audioTracks.withIndex().maxWithOrNull(
                    compareBy<IndexedValue<MediaTrackInfo>>(
                        { if (!it.value.isCommentary) 1 else 0 },
                        { if (it.value.isDefault) 1 else 0 },
                        { -(it.index) }
                    )
                )?.index ?: 0
            }
            else -> null
        }

        val riskyOnly = audioTracks.isNotEmpty() &&
            audioTracks.none { it.compat == AudioCompatStatus.SUPPORTED } &&
            audioTracks.any { it.compat == AudioCompatStatus.UNSUPPORTED_OR_RISKY }
        val warning = if (riskyOnly) {
            val codecs = audioTracks.map { it.codecId }.distinct().joinToString(", ")
            "Only potentially unsupported audio codec(s) detected for Samsung Tizen AVPlay: $codecs"
        } else {
            null
        }

        return AudioProbeResult(
            isMatroska = true,
            audioTracks = audioTracks,
            subtitleTracks = subtitleTracks,
            videoCodecs = videoCodecs,
            videoTracks = videoTracks,
            durationSeconds = durationSeconds,
            hasFrontCues = meta.hasFrontCues,
            recommendedAudioTrackIndex = recommended,
            hasRiskyOnlyAudio = riskyOnly,
            warning = warning
        )
    }

    private class SegmentMeta(
        var timestampScale: Long = 1_000_000L, // Matroska default: 1ms in ns
        var rawDuration: Double? = null,
        var hasFrontCues: Boolean = false
    )

    private fun parseSegmentChildren(
        bytes: ByteArray,
        start: Int,
        end: Int,
        audioTracks: MutableList<MediaTrackInfo>,
        subtitleTracks: MutableList<MediaTrackInfo>,
        videoTracks: MutableList<VideoProbeInfo>,
        meta: SegmentMeta
    ) {
        var pos = start
        var parsedTracks = false
        while (pos < end) {
            val idRes = readVint(bytes, pos, end, keepMarker = true) ?: break
            val sizeRes = readVint(bytes, idRes.nextPos, end, keepMarker = false) ?: break
            val dataStart = sizeRes.nextPos
            val dataEnd = if (sizeRes.unknownSize) {
                end
            } else {
                val computed = dataStart.toLong() + sizeRes.value
                if (computed > end.toLong()) end else computed.toInt()
            }
            if (dataEnd < dataStart) break

            when (idRes.value) {
                ID_SEEK_HEAD -> {
                    if (parseSeekHeadHasCues(bytes, dataStart, dataEnd)) {
                        meta.hasFrontCues = true
                    }
                }
                ID_CUES -> meta.hasFrontCues = true
                ID_INFO -> parseSegmentInfo(bytes, dataStart, dataEnd, meta)
                ID_TRACKS -> {
                    parseTracks(bytes, dataStart, dataEnd, audioTracks, subtitleTracks, videoTracks)
                    parsedTracks = true
                }
            }
            if (sizeRes.unknownSize) break
            // Stop once we have Tracks and Info to avoid scanning media clusters
            if (parsedTracks && meta.rawDuration != null) return
            pos = dataEnd
        }
    }

    private fun parseSeekHeadHasCues(bytes: ByteArray, start: Int, end: Int): Boolean {
        var pos = start
        while (pos < end) {
            val idRes = readVint(bytes, pos, end, keepMarker = true) ?: break
            val sizeRes = readVint(bytes, idRes.nextPos, end, keepMarker = false) ?: break
            val dataStart = sizeRes.nextPos
            val dataEnd = if (sizeRes.unknownSize) end else minOf(dataStart.toLong() + sizeRes.value, end.toLong()).toInt()
            if (dataEnd < dataStart) break
            if (idRes.value == ID_SEEK) {
                var sp = dataStart
                while (sp < dataEnd) {
                    val sId = readVint(bytes, sp, dataEnd, keepMarker = true) ?: break
                    val sSize = readVint(bytes, sId.nextPos, dataEnd, keepMarker = false) ?: break
                    val sStart = sSize.nextPos
                    val sEnd = if (sSize.unknownSize) dataEnd else minOf(sStart.toLong() + sSize.value, dataEnd.toLong()).toInt()
                    if (sEnd < sStart) break
                    if (sId.value == ID_SEEK_ID && sEnd - sStart == CUES_ID_BYTES.size) {
                        var match = true
                        for (i in CUES_ID_BYTES.indices) {
                            if (bytes[sStart + i] != CUES_ID_BYTES[i]) {
                                match = false
                                break
                            }
                        }
                        if (match) return true
                    }
                    if (sSize.unknownSize) break
                    sp = sEnd
                }
            }
            if (sizeRes.unknownSize) break
            pos = dataEnd
        }
        return false
    }

    private fun parseSegmentInfo(bytes: ByteArray, start: Int, end: Int, meta: SegmentMeta) {
        var pos = start
        while (pos < end) {
            val idRes = readVint(bytes, pos, end, keepMarker = true) ?: break
            val sizeRes = readVint(bytes, idRes.nextPos, end, keepMarker = false) ?: break
            val dataStart = sizeRes.nextPos
            val dataEnd = if (sizeRes.unknownSize) end else minOf(dataStart.toLong() + sizeRes.value, end.toLong()).toInt()
            if (dataEnd < dataStart) break
            when (idRes.value) {
                ID_TIMESTAMP_SCALE -> {
                    val scale = readUnsignedInt(bytes, dataStart, dataEnd)
                    if (scale > 0L) meta.timestampScale = scale
                }
                ID_DURATION -> {
                    meta.rawDuration = readFloat(bytes, dataStart, dataEnd)
                }
            }
            if (sizeRes.unknownSize) break
            pos = dataEnd
        }
    }

    private fun parseTracks(
        bytes: ByteArray,
        start: Int,
        end: Int,
        audioTracks: MutableList<MediaTrackInfo>,
        subtitleTracks: MutableList<MediaTrackInfo>,
        videoTracks: MutableList<VideoProbeInfo>
    ) {
        var pos = start
        while (pos < end) {
            val idRes = readVint(bytes, pos, end, keepMarker = true) ?: break
            val sizeRes = readVint(bytes, idRes.nextPos, end, keepMarker = false) ?: break
            val dataStart = sizeRes.nextPos
            val dataEnd = if (sizeRes.unknownSize) {
                end
            } else {
                val computed = dataStart.toLong() + sizeRes.value
                if (computed > end.toLong()) end else computed.toInt()
            }
            if (dataEnd < dataStart) break

            if (idRes.value == ID_TRACK_ENTRY) {
                parseTrackEntry(bytes, dataStart, dataEnd, audioTracks, subtitleTracks, videoTracks)
            }
            if (sizeRes.unknownSize) break
            pos = dataEnd
        }
    }

    private fun parseTrackEntry(
        bytes: ByteArray,
        start: Int,
        end: Int,
        audioTracks: MutableList<MediaTrackInfo>,
        subtitleTracks: MutableList<MediaTrackInfo>,
        videoTracks: MutableList<VideoProbeInfo>
    ) {
        var trackNumber = 0
        var trackType = 0
        var codecId = ""
        var language = "und"
        var name = ""
        var isDefault = true // Matroska spec default for FlagDefault is 1
        var isForced = false
        var channels: Int? = null
        var sampleRateHz: Double? = null
        var pixelWidth: Int? = null
        var pixelHeight: Int? = null
        var hdrFormat: String? = null

        var pos = start
        while (pos < end) {
            val idRes = readVint(bytes, pos, end, keepMarker = true) ?: break
            val sizeRes = readVint(bytes, idRes.nextPos, end, keepMarker = false) ?: break
            val dataStart = sizeRes.nextPos
            val dataEnd = if (sizeRes.unknownSize) {
                end
            } else {
                val computed = dataStart.toLong() + sizeRes.value
                if (computed > end.toLong()) end else computed.toInt()
            }
            if (dataEnd < dataStart) break

            when (idRes.value) {
                ID_TRACK_NUMBER -> trackNumber = readUnsignedInt(bytes, dataStart, dataEnd).toInt()
                ID_TRACK_TYPE -> trackType = readUnsignedInt(bytes, dataStart, dataEnd).toInt()
                ID_FLAG_DEFAULT -> isDefault = readUnsignedInt(bytes, dataStart, dataEnd) != 0L
                ID_FLAG_FORCED -> isForced = readUnsignedInt(bytes, dataStart, dataEnd) != 0L
                ID_CODEC_ID -> codecId = readString(bytes, dataStart, dataEnd)
                ID_LANGUAGE -> if (language == "und") language = readString(bytes, dataStart, dataEnd).ifBlank { "und" }
                ID_LANGUAGE_BCP47 -> language = readString(bytes, dataStart, dataEnd).ifBlank { language }
                ID_NAME -> name = readString(bytes, dataStart, dataEnd)
                ID_AUDIO -> {
                    val audioDetails = parseAudioDetails(bytes, dataStart, dataEnd)
                    channels = audioDetails.first
                    sampleRateHz = audioDetails.second
                }
                ID_VIDEO -> {
                    val videoDetails = parseVideoDetails(bytes, dataStart, dataEnd)
                    pixelWidth = videoDetails.first
                    pixelHeight = videoDetails.second
                    hdrFormat = videoDetails.third
                }
            }
            if (sizeRes.unknownSize) break
            pos = dataEnd
        }

        if (trackType == TRACK_TYPE_VIDEO && codecId.isNotBlank()) {
            videoTracks.add(VideoProbeInfo(codecId, pixelWidth, pixelHeight, hdrFormat))
        } else if (trackType == TRACK_TYPE_AUDIO && codecId.isNotBlank()) {
            audioTracks.add(
                MediaTrackInfo(
                    trackNumber = trackNumber,
                    trackType = trackType,
                    codecId = codecId,
                    language = language,
                    name = name,
                    channels = channels,
                    sampleRateHz = sampleRateHz,
                    isDefault = isDefault,
                    isForced = isForced,
                    isCommentary = isCommentaryTrack(name),
                    compat = classifyCodec(codecId)
                )
            )
        } else if (trackType == TRACK_TYPE_SUBTITLE && codecId.isNotBlank()) {
            subtitleTracks.add(
                MediaTrackInfo(
                    trackNumber = trackNumber,
                    trackType = trackType,
                    codecId = codecId,
                    language = language,
                    name = name,
                    isDefault = isDefault,
                    isForced = isForced,
                    isCommentary = isCommentaryTrack(name),
                    compat = AudioCompatStatus.UNKNOWN
                )
            )
        }
    }

    private fun parseAudioDetails(bytes: ByteArray, start: Int, end: Int): Pair<Int?, Double?> {
        var channels: Int? = null
        var sampleRate: Double? = null
        var pos = start
        while (pos < end) {
            val idRes = readVint(bytes, pos, end, keepMarker = true) ?: break
            val sizeRes = readVint(bytes, idRes.nextPos, end, keepMarker = false) ?: break
            val dataStart = sizeRes.nextPos
            val dataEnd = if (sizeRes.unknownSize) end else minOf(dataStart.toLong() + sizeRes.value, end.toLong()).toInt()
            if (dataEnd < dataStart) break
            when (idRes.value) {
                ID_CHANNELS -> channels = readUnsignedInt(bytes, dataStart, dataEnd).toInt()
                ID_SAMPLING_FREQ -> sampleRate = readFloat(bytes, dataStart, dataEnd)
            }
            if (sizeRes.unknownSize) break
            pos = dataEnd
        }
        return channels to sampleRate
    }

    private fun parseVideoDetails(bytes: ByteArray, start: Int, end: Int): Triple<Int?, Int?, String?> {
        var width: Int? = null
        var height: Int? = null
        var hdrFormat: String? = null
        var pos = start
        while (pos < end) {
            val idRes = readVint(bytes, pos, end, keepMarker = true) ?: break
            val sizeRes = readVint(bytes, idRes.nextPos, end, keepMarker = false) ?: break
            val dataStart = sizeRes.nextPos
            val dataEnd = if (sizeRes.unknownSize) end else minOf(dataStart.toLong() + sizeRes.value, end.toLong()).toInt()
            if (dataEnd < dataStart) break
            when (idRes.value) {
                ID_PIXEL_WIDTH -> width = readUnsignedInt(bytes, dataStart, dataEnd).toInt()
                ID_PIXEL_HEIGHT -> height = readUnsignedInt(bytes, dataStart, dataEnd).toInt()
                ID_COLOUR -> hdrFormat = parseColourHdr(bytes, dataStart, dataEnd)
            }
            if (sizeRes.unknownSize) break
            pos = dataEnd
        }
        return Triple(width, height, hdrFormat)
    }

    private fun parseColourHdr(bytes: ByteArray, start: Int, end: Int): String? {
        var pos = start
        while (pos < end) {
            val idRes = readVint(bytes, pos, end, keepMarker = true) ?: break
            val sizeRes = readVint(bytes, idRes.nextPos, end, keepMarker = false) ?: break
            val dataStart = sizeRes.nextPos
            val dataEnd = if (sizeRes.unknownSize) end else minOf(dataStart.toLong() + sizeRes.value, end.toLong()).toInt()
            if (dataEnd < dataStart) break
            if (idRes.value == ID_TRANSFER_CHARACTERISTICS) {
                return when (readUnsignedInt(bytes, dataStart, dataEnd).toInt()) {
                    16 -> "HDR10"
                    18 -> "HLG"
                    else -> null
                }
            }
            if (sizeRes.unknownSize) break
            pos = dataEnd
        }
        return null
    }

    private fun startsWithEbmlHeader(bytes: ByteArray, limit: Int): Boolean {
        return limit >= 4 &&
            (bytes[0].toInt() and 0xFF) == 0x1A &&
            (bytes[1].toInt() and 0xFF) == 0x45 &&
            (bytes[2].toInt() and 0xFF) == 0xDF &&
            (bytes[3].toInt() and 0xFF) == 0xA3
    }

    private data class VintResult(val value: Long, val nextPos: Int, val unknownSize: Boolean)

    private fun readVint(bytes: ByteArray, start: Int, limit: Int, keepMarker: Boolean): VintResult? {
        if (start >= limit) return null
        val first = bytes[start].toInt() and 0xFF
        if (first == 0) return null
        var mask = 0x80
        var length = 1
        while (length <= 8 && (first and mask) == 0) {
            mask = mask shr 1
            length++
        }
        if (length > 8 || start + length > limit) return null

        var value = if (keepMarker) first.toLong() else (first and (mask - 1)).toLong()
        var allOnes = !keepMarker && (first and (mask - 1)) == (mask - 1)
        for (i in 1 until length) {
            val b = bytes[start + i].toInt() and 0xFF
            value = (value shl 8) or b.toLong()
            if (b != 0xFF) allOnes = false
        }
        return VintResult(value, start + length, !keepMarker && allOnes)
    }

    private fun readUnsignedInt(bytes: ByteArray, start: Int, end: Int): Long {
        var result = 0L
        for (i in start until end) {
            result = (result shl 8) or (bytes[i].toLong() and 0xFFL)
        }
        return result
    }

    private fun readFloat(bytes: ByteArray, start: Int, end: Int): Double? {
        val len = end - start
        return when (len) {
            4 -> {
                var bits = 0
                for (i in start until end) {
                    bits = (bits shl 8) or (bytes[i].toInt() and 0xFF)
                }
                java.lang.Float.intBitsToFloat(bits).toDouble()
            }
            8 -> {
                var bits = 0L
                for (i in start until end) {
                    bits = (bits shl 8) or (bytes[i].toLong() and 0xFFL)
                }
                java.lang.Double.longBitsToDouble(bits)
            }
            else -> null
        }
    }

    private fun readString(bytes: ByteArray, start: Int, end: Int): String {
        val len = (end - start).coerceAtLeast(0)
        if (len == 0) return ""
        return String(bytes, start, len, StandardCharsets.UTF_8).trimEnd('\u0000')
    }
}
