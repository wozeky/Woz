package com.nuviorelay

import com.nuviorelay.engine.TorrentFileInfo
import com.nuviorelay.engine.TorrServerClient
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test

class TorrServerClientSelectionTest {

    @Test
    fun excludesSamplesAndExtrasAndMatchesHintAndMultiEpisodePatterns() {
        val files = listOf(
            TorrentFileInfo(1, "Show/RARBG.com.mp4", 400_000_000L),
            TorrentFileInfo(2, "Show/Sample/show.s02e05.sample.mkv", 250_000_000L),
            TorrentFileInfo(3, "Show/Extras/Behind.the.Scenes.mkv", 500_000_000L),
            TorrentFileInfo(4, "Show/Season 2/Show.S02E04-E05.1080p.mkv", 1_500_000_000L),
            TorrentFileInfo(5, "Show/Season 2/Show.2x06.1080p.mkv", 1_400_000_000L),
            TorrentFileInfo(6, "Anime/Series - 05 [1080p].mkv", 900_000_000L)
        )

        val multiEp = TorrServerClient.pickBestVideoFile(files, season = 2, episode = 5)
        assertEquals(4, multiEp?.id)

        val xFormat = TorrServerClient.pickBestVideoFile(files, season = 2, episode = 6)
        assertEquals(5, xFormat?.id)

        val hinted = TorrServerClient.pickBestVideoFile(files, hintFilename = "Series - 05 [1080p].mkv")
        assertEquals(6, hinted?.id)

        val animeAbs = TorrServerClient.pickBestVideoFile(
            listOf(
                TorrentFileInfo(1, "Anime/Series - 04 [1080p].mkv", 800_000_000L),
                TorrentFileInfo(2, "Anime/Series - 05 [1080p].mkv", 850_000_000L)
            ),
            season = null,
            episode = 5
        )
        assertEquals(2, animeAbs?.id)
    }

    @Test
    fun parseCacheStatWalksContiguousAheadFromActiveReaderPiece() {
        val pieceLen = 1_048_576L // 1 MB
        val pieces = JSONObject().apply {
            put("10", JSONObject().put("Id", 10).put("Length", pieceLen).put("Size", pieceLen).put("Completed", true))
            put("11", JSONObject().put("Id", 11).put("Length", pieceLen).put("Size", pieceLen).put("Completed", true))
            put("12", JSONObject().put("Id", 12).put("Length", pieceLen).put("Size", 524_288L).put("Completed", false))
            // Gap at 13 completed=false; 14 is completed=true but NOT contiguous
            put("14", JSONObject().put("Id", 14).put("Length", pieceLen).put("Size", pieceLen).put("Completed", true))
        }
        val readers = JSONArray().put(
            JSONObject().put("Start", 10).put("End", 20).put("Reader", 10)
        )
        val raw = JSONObject().apply {
            put("Filled", pieceLen * 3 + 524_288L)
            put("Capacity", 192L * 1024L * 1024L)
            put("PiecesLength", pieceLen)
            put("PiecesCount", 100)
            put("Pieces", pieces)
            put("Readers", readers)
        }
        val stat = TorrServerClient.parseCacheStat(raw)
        assertNotNull(stat)
        assertEquals(10, stat.activeReaderPiece)
        assertEquals(2, stat.contiguousAheadPieces)
        assertEquals(2L * pieceLen + 524_288L, stat.contiguousAheadBytes)
        assertEquals(50.0, stat.frontierPieceCompletePct, 0.5)
    }
}
