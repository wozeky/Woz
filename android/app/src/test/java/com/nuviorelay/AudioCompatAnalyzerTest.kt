package com.nuviorelay

import com.nuviorelay.server.AudioCompatAnalyzer
import com.nuviorelay.server.AudioCompatStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets

class AudioCompatAnalyzerTest {

    @Test
    fun classifiesCodecsCorrectly() {
        assertEquals(AudioCompatStatus.SUPPORTED, AudioCompatAnalyzer.classifyCodec("A_AC3"))
        assertEquals(AudioCompatStatus.SUPPORTED, AudioCompatAnalyzer.classifyCodec("A_EAC3"))
        assertEquals(AudioCompatStatus.SUPPORTED, AudioCompatAnalyzer.classifyCodec("A_AAC"))
        assertEquals(AudioCompatStatus.SUPPORTED, AudioCompatAnalyzer.classifyCodec("A_MPEG/L3"))
        assertEquals(AudioCompatStatus.SUPPORTED, AudioCompatAnalyzer.classifyCodec("A_FLAC"))
        assertEquals(AudioCompatStatus.SUPPORTED, AudioCompatAnalyzer.classifyCodec("A_PCM/INT/LIT"))
        assertEquals(AudioCompatStatus.SUPPORTED, AudioCompatAnalyzer.classifyCodec("A_OPUS"))

        assertEquals(AudioCompatStatus.UNSUPPORTED_OR_RISKY, AudioCompatAnalyzer.classifyCodec("A_TRUEHD"))
        assertEquals(AudioCompatStatus.UNSUPPORTED_OR_RISKY, AudioCompatAnalyzer.classifyCodec("A_MLP"))
        assertEquals(AudioCompatStatus.UNSUPPORTED_OR_RISKY, AudioCompatAnalyzer.classifyCodec("A_DTS"))
        assertEquals(AudioCompatStatus.UNSUPPORTED_OR_RISKY, AudioCompatAnalyzer.classifyCodec("A_DTS/LOSSLESS"))
        assertEquals(AudioCompatStatus.UNKNOWN, AudioCompatAnalyzer.classifyCodec("A_SOMETHING_NEW"))
    }

    @Test
    fun parsesSyntheticMatroskaWithTrueHdAndEac3Tracks() {
        val videoEntry = buildTrackEntry(trackNum = 1, trackType = 1, codecId = "V_MPEGH/ISO/HEVC")
        val trueHdAudio = buildTrackEntry(
            trackNum = 2,
            trackType = 2,
            codecId = "A_TRUEHD",
            language = "eng",
            name = "TrueHD Atmos",
            channels = 8
        )
        val eac3Audio = buildTrackEntry(
            trackNum = 3,
            trackType = 2,
            codecId = "A_EAC3",
            language = "tur",
            name = "Turkish DD+",
            channels = 6
        )

        val mkv = buildSyntheticMkv(listOf(videoEntry, trueHdAudio, eac3Audio))
        val result = AudioCompatAnalyzer.analyze(mkv)

        assertTrue(result.isMatroska)
        assertEquals(listOf("V_MPEGH/ISO/HEVC"), result.videoCodecs)
        assertEquals(2, result.audioTracks.size)

        assertEquals("A_TRUEHD", result.audioTracks[0].codecId)
        assertEquals("eng", result.audioTracks[0].language)
        assertEquals(8, result.audioTracks[0].channels)
        assertEquals(AudioCompatStatus.UNSUPPORTED_OR_RISKY, result.audioTracks[0].compat)

        assertEquals("A_EAC3", result.audioTracks[1].codecId)
        assertEquals("tur", result.audioTracks[1].language)
        assertEquals(6, result.audioTracks[1].channels)
        assertEquals(AudioCompatStatus.SUPPORTED, result.audioTracks[1].compat)

        // Recommends index 1 (EAC3) over index 0 (TrueHD)
        assertEquals(1, result.recommendedAudioTrackIndex)
        assertFalse(result.hasRiskyOnlyAudio)
        assertNull(result.warning)
    }

    @Test
    fun flagsRiskyOnlyAudioWarningWhenNoSupportedTrackExists() {
        val dtsOnly = buildTrackEntry(trackNum = 1, trackType = 2, codecId = "A_DTS", language = "eng", channels = 6)
        val mkv = buildSyntheticMkv(listOf(dtsOnly))
        val result = AudioCompatAnalyzer.analyze(mkv)

        assertTrue(result.isMatroska)
        assertTrue(result.hasRiskyOnlyAudio)
        assertNotNull(result.warning)
        assertTrue(result.warning!!.contains("A_DTS"))
    }

    @Test
    fun handlesNonMatroskaGracefully() {
        val result = AudioCompatAnalyzer.analyze("not an mkv file".toByteArray())
        assertFalse(result.isMatroska)
        assertTrue(result.audioTracks.isEmpty())
    }

    private fun buildSyntheticMkv(trackEntries: List<ByteArray>): ByteArray {
        val tracksBody = ByteArrayOutputStream()
        trackEntries.forEach { tracksBody.write(it) }
        val tracksEl = ebmlElement(byteArrayOf(0x16, 0x54, 0xAE.toByte(), 0x6B), tracksBody.toByteArray())
        val segmentEl = ebmlElement(byteArrayOf(0x18, 0x53, 0x80.toByte(), 0x67), tracksEl)

        val ebmlHeader = ebmlElement(
            byteArrayOf(0x1A, 0x45, 0xDF.toByte(), 0xA3.toByte()),
            ebmlElement(byteArrayOf(0x42, 0x86.toByte()), byteArrayOf(0x01))
        )
        return ByteArrayOutputStream().apply {
            write(ebmlHeader)
            write(segmentEl)
        }.toByteArray()
    }

    private fun buildTrackEntry(
        trackNum: Int,
        trackType: Int,
        codecId: String,
        language: String? = null,
        name: String? = null,
        channels: Int? = null
    ): ByteArray {
        val body = ByteArrayOutputStream()
        body.write(ebmlElement(byteArrayOf(0xD7.toByte()), byteArrayOf(trackNum.toByte())))
        body.write(ebmlElement(byteArrayOf(0x83.toByte()), byteArrayOf(trackType.toByte())))
        body.write(ebmlElement(byteArrayOf(0x86.toByte()), codecId.toByteArray(StandardCharsets.UTF_8)))
        if (language != null) {
            body.write(ebmlElement(byteArrayOf(0x22, 0xB5.toByte(), 0x9C.toByte()), language.toByteArray(StandardCharsets.UTF_8)))
        }
        if (name != null) {
            body.write(ebmlElement(byteArrayOf(0x53, 0x6E), name.toByteArray(StandardCharsets.UTF_8)))
        }
        if (channels != null) {
            val audioEl = ebmlElement(byteArrayOf(0xE1.toByte()), ebmlElement(byteArrayOf(0x9F.toByte()), byteArrayOf(channels.toByte())))
            body.write(audioEl)
        }
        return ebmlElement(byteArrayOf(0xAE.toByte()), body.toByteArray())
    }

    private fun ebmlElement(id: ByteArray, content: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(id)
        val size = content.size
        if (size < 127) {
            out.write(byteArrayOf((0x80 or size).toByte()))
        } else {
            out.write(byteArrayOf((0x40 or ((size shr 8) and 0x3F)).toByte(), (size and 0xFF).toByte()))
        }
        out.write(content)
        return out.toByteArray()
    }
}
