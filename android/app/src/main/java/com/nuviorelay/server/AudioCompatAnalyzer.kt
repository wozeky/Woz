package com.nuviorelay.server

import org.json.JSONArray
import org.json.JSONObject
import java.nio.charset.StandardCharsets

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
    val channels: Int?,
    val compat: AudioCompatStatus
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("trackNumber", trackNumber)
        put("trackType", trackType)
        put("codecId", codecId)
        put("language", language)
        put("name", name)
        if (channels != null) put("channels", channels)
        put("compat", compat.name)
    }
}

data class AudioProbeResult(
    val isMatroska: Boolean,
    val audioTracks: List<MediaTrackInfo>,
    val videoCodecs: List<String>,
    val recommendedAudioTrackIndex: Int?,
    val hasRiskyOnlyAudio: Boolean,
    val warning: String?
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("isMatroska", isMatroska)
        put("audioTracks", JSONArray().apply {
            audioTracks.forEach { put(it.toJson()) }
        })
        put("videoCodecs", JSONArray().apply {
            videoCodecs.forEach { put(it) }
        })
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
    private const val ID_TRACKS = 0x1654AE6BL
    private const val ID_TRACK_ENTRY = 0xAEL
    private const val ID_AUDIO = 0xE1L

    // TrackEntry Child Element IDs
    private const val ID_TRACK_NUMBER = 0xD7L
    private const val ID_TRACK_TYPE = 0x83L
    private const val ID_CODEC_ID = 0x86L
    private const val ID_LANGUAGE = 0x22B59CL
    private const val ID_LANGUAGE_BCP47 = 0x22B59DL
    private const val ID_NAME = 0x536EL
    private const val ID_CHANNELS = 0x9FL

    private const val TRACK_TYPE_VIDEO = 1
    private const val TRACK_TYPE_AUDIO = 2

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
        val norm = codecId.trim().uppercase()
        return when {
            norm in SUPPORTED_CODECS -> AudioCompatStatus.SUPPORTED
            norm.startsWith("A_AAC/") -> AudioCompatStatus.SUPPORTED
            norm.startsWith("A_PCM/") -> AudioCompatStatus.SUPPORTED
            norm in RISKY_CODECS -> AudioCompatStatus.UNSUPPORTED_OR_RISKY
            norm.startsWith("A_DTS") -> AudioCompatStatus.UNSUPPORTED_OR_RISKY
            else -> AudioCompatStatus.UNKNOWN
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
        val videoCodecs = mutableListOf<String>()

        var pos = 0
        while (pos < limit) {
            val idRes = readVint(bytes, pos, limit, keepMarker = true) ?: break
            val sizeRes = readVint(bytes, idRes.nextPos, limit, keepMarker = false) ?: break
            val dataStart = sizeRes.nextPos
            val dataEnd = if (sizeRes.unknownSize) limit else minOf(dataStart.toLong() + sizeRes.value, limit.toLong()).toInt()
            if (dataEnd < dataStart) break

            when (idRes.value) {
                ID_EBML -> {
                    pos = dataEnd
                }
                ID_SEGMENT -> {
                    parseSegmentChildren(bytes, dataStart, dataEnd, audioTracks, videoCodecs)
                    pos = dataEnd
                }
                else -> {
                    if (sizeRes.unknownSize) break
                    pos = dataEnd
                }
            }
        }

        // Compute best Tizen-compatible audio track index (0-based within audio tracks)
        val firstSupportedIdx = audioTracks.indexOfFirst { it.compat == AudioCompatStatus.SUPPORTED }
        val riskyOnly = audioTracks.isNotEmpty() &&
            audioTracks.none { it.compat == AudioCompatStatus.SUPPORTED } &&
            audioTracks.any { it.compat == AudioCompatStatus.UNSUPPORTED_OR_RISKY }
        val recommended = when {
            firstSupportedIdx >= 0 -> firstSupportedIdx
            audioTracks.isNotEmpty() -> 0
            else -> null
        }
        val warning = if (riskyOnly) {
            val codecs = audioTracks.map { it.codecId }.distinct().joinToString(", ")
            "Only potentially unsupported audio codec(s) detected for Samsung Tizen AVPlay: $codecs"
        } else {
            null
        }

        return AudioProbeResult(
            isMatroska = true,
            audioTracks = audioTracks,
            videoCodecs = videoCodecs,
            recommendedAudioTrackIndex = recommended,
            hasRiskyOnlyAudio = riskyOnly,
            warning = warning
        )
    }

    private fun parseSegmentChildren(
        bytes: ByteArray,
        start: Int,
        end: Int,
        audioTracks: MutableList<MediaTrackInfo>,
        videoCodecs: MutableList<String>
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

            if (idRes.value == ID_TRACKS) {
                parseTracks(bytes, dataStart, dataEnd, audioTracks, videoCodecs)
                return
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
        videoCodecs: MutableList<String>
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
                parseTrackEntry(bytes, dataStart, dataEnd, audioTracks, videoCodecs)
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
        videoCodecs: MutableList<String>
    ) {
        var trackNumber = 0
        var trackType = 0
        var codecId = ""
        var language = "und"
        var name = ""
        var channels: Int? = null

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
                ID_CODEC_ID -> codecId = readString(bytes, dataStart, dataEnd)
                ID_LANGUAGE -> if (language == "und") language = readString(bytes, dataStart, dataEnd).ifBlank { "und" }
                ID_LANGUAGE_BCP47 -> language = readString(bytes, dataStart, dataEnd).ifBlank { language }
                ID_NAME -> name = readString(bytes, dataStart, dataEnd)
                ID_AUDIO -> {
                    channels = parseAudioChannels(bytes, dataStart, dataEnd)
                }
            }
            if (sizeRes.unknownSize) break
            pos = dataEnd
        }

        if (trackType == TRACK_TYPE_VIDEO && codecId.isNotBlank()) {
            videoCodecs.add(codecId)
        } else if (trackType == TRACK_TYPE_AUDIO && codecId.isNotBlank()) {
            audioTracks.add(
                MediaTrackInfo(
                    trackNumber = trackNumber,
                    trackType = trackType,
                    codecId = codecId,
                    language = language,
                    name = name,
                    channels = channels,
                    compat = classifyCodec(codecId)
                )
            )
        }
    }

    private fun parseAudioChannels(bytes: ByteArray, start: Int, end: Int): Int? {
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
            if (idRes.value == ID_CHANNELS) {
                return readUnsignedInt(bytes, dataStart, dataEnd).toInt()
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

    private fun readString(bytes: ByteArray, start: Int, end: Int): String {
        val len = (end - start).coerceAtLeast(0)
        if (len == 0) return ""
        return String(bytes, start, len, StandardCharsets.UTF_8).trimEnd('\u0000')
    }
}
