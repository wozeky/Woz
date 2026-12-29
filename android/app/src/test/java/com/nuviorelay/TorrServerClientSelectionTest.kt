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
        assertEquals(true, stat.hasPieceMap)
    }

    @Test
    fun matchesBareEpisodeNumbersInsideSeasonFoldersWithoutFalsePositives() {
        val seasonFiles = listOf(
            TorrentFileInfo(1, "Season 2/04.mkv", 900_000_000L),
            TorrentFileInfo(2, "Season 2/05.1080p.DDP5.1.mkv", 920_000_000L),
            TorrentFileInfo(3, "Show/Season 02/Ep 06 - Finale.mkv", 950_000_000L),
            TorrentFileInfo(4, "Show/S02/E07.1080p.x264.mkv", 930_000_000L),
            TorrentFileInfo(5, "Show/Season 20/05.mkv", 1_100_000_000L),
            TorrentFileInfo(6, "Show/Season 2/Bonus.5.1.1080p.x265.mkv", 1_200_000_000L)
        )

        assertEquals(2, TorrServerClient.pickBestVideoFile(seasonFiles, season = 2, episode = 5)?.id)
        assertEquals(3, TorrServerClient.pickBestVideoFile(seasonFiles, season = 2, episode = 6)?.id)
        assertEquals(4, TorrServerClient.pickBestVideoFile(seasonFiles, season = 2, episode = 7)?.id)
        // Must pick Season 2/01.mkv (800 MB) and NOT Season 2/Clip.2160p.5.1.x264.mkv (1.2 GB) or Season 20/01.mkv
        val exactEp1 = TorrServerClient.pickBestVideoFile(
            listOf(
                TorrentFileInfo(1, "Show/Season 20/01.mkv", 900_000_000L),
                TorrentFileInfo(2, "Show/Season 2/Clip.2160p.5.1.x264.mkv", 1_200_000_000L),
                TorrentFileInfo(3, "Show/Season 2/01.mkv", 800_000_000L)
            ),
            season = 2,
            episode = 1
        )
        assertEquals(3, exactEp1?.id)
    }

    @Test
    fun parseCacheStatKeepsContiguousZeroWhenPieceMapExists() {
        val pieceLen = 1_048_576L
        val pieces = JSONObject().apply {
            // Piece 5 (ahead/gap) filled, but active reader piece 2 is missing!
            put("5", JSONObject().put("Id", 5).put("Length", pieceLen).put("Size", pieceLen).put("Completed", true))
        }
        val readers = JSONArray().put(
            JSONObject().put("Start", 2).put("End", 20).put("Reader", 2)
        )
        val raw = JSONObject().apply {
            put("Filled", 10L * pieceLen)
            put("Capacity", 192L * 1024L * 1024L)
            put("PiecesLength", pieceLen)
            put("PiecesCount", 100)
            put("Pieces", pieces)
            put("Readers", readers)
        }
        val stat = TorrServerClient.parseCacheStat(raw)
        assertNotNull(stat)
        assertEquals(true, stat.hasPieceMap)
        assertEquals(2, stat.activeReaderPiece)
        assertEquals(0, stat.contiguousAheadPieces)
        assertEquals(0L, stat.contiguousAheadBytes)
    }
}
