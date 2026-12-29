package com.nuviorelay.engine

import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.util.Locale

data class TorrentFileInfo(
    val id: Int,
    val path: String,
    val length: Long
)

data class TorrentStat(
    val hash: String,
    val title: String,
    val stat: Int,
    val statString: String,
    val downloadSpeedBps: Long,
    val uploadSpeedBps: Long,
    val connectedSeeders: Int,
    val activePeers: Int,
    val totalPeers: Int,
    val pendingPeers: Int = 0,
    val halfOpenPeers: Int = 0,
    val preloadSize: Long,
    val preloadedBytes: Long,
    val torrentSize: Long,
    val loadedSize: Long = 0L,
    val chunksReadUseful: Long = 0L,
    val chunksReadWasted: Long = 0L,
    val piecesDirtiedGood: Long = 0L,
    val piecesDirtiedBad: Long = 0L,
    val durationSeconds: Double = 0.0,
    val bitRate: String = "",
    val files: List<TorrentFileInfo>
)

data class CacheReaderInfo(
    val startPiece: Int,
    val endPiece: Int,
    val readerPiece: Int
)

data class CacheStat(
    val filledBytes: Long,
    val capacityBytes: Long,
    val pieceLengthBytes: Long = 0L,
    val piecesCount: Int = 0,
    val readers: List<CacheReaderInfo> = emptyList(),
    val activeReaderPiece: Int = -1,
    val contiguousAheadBytes: Long = 0L,
    val contiguousAheadPieces: Int = 0,
    val frontierPieceCompletePct: Double = 0.0,
    val hasPieceMap: Boolean = false
)

class TorrServerClient(
    private val baseUrlProvider: () -> String,
    private val connectTimeoutMs: Int = 5_000,
    private val readTimeoutMs: Int = 15_000
) {
    constructor(port: Int) : this({ "http://127.0.0.1:$port" })

    fun echo(timeoutMs: Int = 2_000): Boolean {
        return try {
            val conn = openConnection("/echo", "GET", timeoutMs, timeoutMs)
            try {
                conn.responseCode in 200..299
            } finally {
                conn.disconnect()
            }
        } catch (_: Exception) {
            false
        }
    }

    fun getSettings(): JSONObject? {
        val payload = JSONObject().put("action", "get")
        val resp = postJson("/settings", payload) ?: return null
        if (resp.code !in 200..299 || resp.body.isBlank()) return null
        return try {
            val obj = JSONObject(resp.body)
            obj.optJSONObject("sets") ?: obj
        } catch (_: Exception) {
            null
        }
    }

    fun updateSettings(settingsPayload: JSONObject): Boolean {
        val resp = postJson("/settings", settingsPayload) ?: return false
        return resp.code in 200..299
    }

    fun addTorrent(
        link: String,
        title: String? = null,
        poster: String? = null,
        saveToDb: Boolean = false
    ): TorrentStat? {
        val payload = JSONObject().apply {
            put("action", "add")
            put("link", link)
            if (!title.isNullOrBlank()) put("title", title)
            if (!poster.isNullOrBlank()) put("poster", poster)
            put("save_to_db", saveToDb)
        }
        val resp = postJson("/torrents", payload, readTimeoutMs = 22_000) ?: return null
        if (resp.code !in 200..299 || resp.body.isBlank()) return null
        return try {
            parseTorrentStat(JSONObject(resp.body))
        } catch (_: Exception) {
            null
        }
    }

    fun getTorrentStat(hash: String): TorrentStat? {
        val payload = JSONObject().apply {
            put("action", "get")
            put("hash", hash.lowercase(Locale.US).trim())
        }
        val resp = postJson("/torrents", payload) ?: return null
        if (resp.code !in 200..299 || resp.body.isBlank()) return null
        return try {
            parseTorrentStat(JSONObject(resp.body))
        } catch (_: Exception) {
            null
        }
    }

    fun dropTorrent(hash: String): Boolean {
        val payload = JSONObject().apply {
            put("action", "drop")
            put("hash", hash.lowercase(Locale.US).trim())
        }
        val resp = postJson("/torrents", payload) ?: return false
        return resp.code in 200..299
    }

    fun removeTorrent(hash: String): Boolean {
        val payload = JSONObject().apply {
            put("action", "rem")
            put("hash", hash.lowercase(Locale.US).trim())
        }
        val resp = postJson("/torrents", payload) ?: return false
        return resp.code in 200..299
    }

    fun listTorrentsOrNull(): List<TorrentStat>? {
        val payload = JSONObject().apply {
            put("action", "list")
        }
        val resp = postJson("/torrents", payload) ?: return null
        if (resp.code !in 200..299 || resp.body.isBlank()) return null
        return try {
            val arr = JSONArray(resp.body)
            buildList {
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    add(parseTorrentStat(obj))
                }
            }
        } catch (_: Exception) {
            null
        }
    }

    fun listTorrents(): List<TorrentStat> = listTorrentsOrNull() ?: emptyList()

    fun getCacheStat(hash: String): CacheStat? {
        val payload = JSONObject().apply {
            put("action", "get")
            put("hash", hash.lowercase(Locale.US).trim())
        }
        val resp = postJson("/cache", payload) ?: return null
        if (resp.code !in 200..299 || resp.body.isBlank()) return null
        return try {
            parseCacheStat(JSONObject(resp.body))
        } catch (_: Exception) {
            null
        }
    }

    fun preloadTorrent(hash: String, fileIdx: Int, fileName: String): Boolean {
        return preloadTorrentWithCancel(hash, fileIdx, fileName) {}
    }

    fun preloadTorrentWithCancel(
        hash: String,
        fileIdx: Int,
        fileName: String,
        onConnReady: (HttpURLConnection) -> Unit
    ): Boolean {
        val encodedName = encodePathSegment(fileName)
        val encodedHash = URLEncoder.encode(hash.lowercase(Locale.US).trim(), "UTF-8")
        val path = "/stream/$encodedName?link=$encodedHash&index=$fileIdx&preload"
        return try {
            val conn = openConnection(path, "GET", connectTimeoutMs, 60_000)
            onConnReady(conn)
            try {
                // Consume small response body so TorrServer finishes preload request cleanly
                val code = conn.responseCode
                conn.inputStream?.use { input ->
                    val buf = ByteArray(1024)
                    input.read(buf)
                }
                code in 200..299
            } finally {
                conn.disconnect()
            }
        } catch (_: Exception) {
            false
        }
    }

    fun buildStreamUrl(hash: String, fileIdx: Int, fileName: String): String {
        val encodedName = encodePathSegment(fileName)
        val encodedHash = URLEncoder.encode(hash.lowercase(Locale.US).trim(), "UTF-8")
        return "${baseUrlProvider().trimEnd('/')}/stream/$encodedName?link=$encodedHash&index=$fileIdx&play"
    }

    fun shutdown(): Boolean {
        return try {
            val conn = openConnection("/shutdown", "GET", 2_000, 2_000)
            try {
                conn.responseCode in 200..299
            } finally {
                conn.disconnect()
            }
        } catch (_: Exception) {
            false
        }
    }

    private data class HttpResp(val code: Int, val body: String)

    private fun postJson(
        path: String,
        body: JSONObject,
        readTimeoutMs: Int = this.readTimeoutMs
    ): HttpResp? {
        return try {
            val conn = openConnection(path, "POST", connectTimeoutMs, readTimeoutMs)
            try {
                conn.doOutput = true
                conn.setRequestProperty("Content-Type", "application/json; charset=utf-8")
                conn.setRequestProperty("Accept", "application/json")
                val bytes = body.toString().toByteArray(StandardCharsets.UTF_8)
                conn.outputStream.use { it.write(bytes) }
                val code = conn.responseCode
                val stream = if (code in 200..399) conn.inputStream else conn.errorStream
                val text = stream?.use { readAllBytes(it).toString(StandardCharsets.UTF_8) }.orEmpty()
                HttpResp(code, text)
            } finally {
                conn.disconnect()
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun openConnection(
        path: String,
        method: String,
        connectTimeout: Int,
        readTimeout: Int
    ): HttpURLConnection {
        val url = URL("${baseUrlProvider().trimEnd('/')}$path")
        return (url.openConnection() as HttpURLConnection).apply {
            requestMethod = method
            this.connectTimeout = connectTimeout
            this.readTimeout = readTimeout
            useCaches = false
        }
    }

    private fun readAllBytes(input: java.io.InputStream): ByteArray {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(8192)
        while (true) {
            val read = input.read(buf)
            if (read <= 0) break
            out.write(buf, 0, read)
        }
        return out.toByteArray()
    }

    companion object {
        private val VIDEO_EXTENSIONS = setOf(
            "mkv", "mp4", "m4v", "avi", "mov", "ts", "m2ts", "webm", "mpg", "mpeg", "wmv"
        )

        private val NON_MAIN_FILE_REGEX = Regex(
            "(?i)(?:^|[\\\\/ ._-])(?:sample|trailer|featurette|extras?|deleted[ ._-]?scenes?|ncop\\d*|nced\\d*|bonus|promo|teaser|interview)(?:$|[\\\\/ ._-])"
        )

        fun encodePathSegment(name: String): String {
            val clean = name.substringAfterLast('/').substringAfterLast('\\').ifBlank { "video.mkv" }
            return URLEncoder.encode(clean, "UTF-8").replace("+", "%20")
        }

        fun isLikelySampleOrExtra(path: String): Boolean {
            return NON_MAIN_FILE_REGEX.containsMatchIn(path)
        }

        fun pickBestVideoFile(
            files: List<TorrentFileInfo>,
            requestedIdx: Int? = null,
            season: Int? = null,
            episode: Int? = null,
            isOneBased: Boolean = false,
            hintFilename: String? = null
        ): TorrentFileInfo? {
            if (files.isEmpty()) return null
            // 1. Explicit file index (0-based or 1-based)
            if (requestedIdx != null && requestedIdx >= 0) {
                if (isOneBased) {
                    files.firstOrNull { it.id == requestedIdx }?.let { return it }
                } else {
                    (files.getOrNull(requestedIdx) ?: files.firstOrNull { it.id == requestedIdx + 1 })
                        ?.let { return it }
                }
            }

            val videoFiles = files.filter { f ->
                val ext = f.path.substringAfterLast('.', "").lowercase(Locale.US)
                ext in VIDEO_EXTENSIONS
            }
            val rawPool = videoFiles.ifEmpty { files }
            val nonSamplePool = rawPool.filterNot { isLikelySampleOrExtra(it.path) }
            val pool = nonSamplePool.ifEmpty { rawPool }

            // 2. Exact or basename match against hintFilename
            val cleanHint = hintFilename?.trim()?.takeIf { it.isNotEmpty() }
            if (cleanHint != null) {
                val hintBase = cleanHint.substringAfterLast('/').substringAfterLast('\\').lowercase(Locale.US)
                pool.firstOrNull { it.path.equals(cleanHint, ignoreCase = true) }?.let { return it }
                pool.firstOrNull {
                    it.path.substringAfterLast('/').substringAfterLast('\\').lowercase(Locale.US) == hintBase
                }?.let { return it }
                // Check normalized match ignoring punctuation differences
                val hintStem = hintBase.substringBeforeLast('.').replace(Regex("[^a-z0-9]"), "")
                if (hintStem.length >= 4) {
                    rawPool.firstOrNull {
                        val fStem = it.path.substringAfterLast('/').substringAfterLast('\\')
                            .lowercase(Locale.US).substringBeforeLast('.').replace(Regex("[^a-z0-9]"), "")
                        fStem == hintStem
                    }?.let { return it }
                }
            }

            // 3. Rich episode matching (multi-episode, season folder, standard SxxExx / sxee, anime/absolute)
            if (season != null && episode != null && season >= 0 && episode > 0) {
                val epPatterns = listOf(
                    // Standard S02E05 or multi-episode S02E04-E05 / S02E04E05
                    Regex("(?i)(?:^|[^a-z0-9])s0*${season}[ ._-]*e0*${episode}(?:[^0-9]|$)"),
                    Regex("(?i)(?:^|[^a-z0-9])s0*${season}[ ._-]*e\\d+[ ._-]*(?:-|to)?[ ._-]*e?0*${episode}(?:[^0-9]|$)"),
                    // 2x05 format
                    Regex("(?i)(?:^|[^0-9])0*${season}x0*${episode}(?:[^0-9]|$)"),
                    // Season folder + episode file (e.g., "Season 2/05.mkv", "S02/E05.mkv", "Season 02/Ep 05 - Title.mkv")
                    // Handled separately below so the slash delimiter is not consumed twice.
                )
                for (pattern in epPatterns) {
                    val matches = pool.filter { pattern.containsMatchIn(it.path) }
                    if (matches.isNotEmpty()) {
                        return matches.maxByOrNull { it.length }
                    }
                }
                val seasonFolderRegex = Regex("(?i)(?:^|[\\\\/])(?:season[ ._-]*0*${season}|s0*${season})[\\\\/](.+)$")
                val taggedEpRegex = Regex("(?i)(?:^|[\\\\/ ._\\[\\(-])(?:e|ep|episode)[ ._-]*0*${episode}(?:[^0-9]|$)")
                val techTokensRegex = Regex(
                    "(?i)(?:^|(?<=[^a-z0-9]))(?:2160p|1080p|720p|480p|576p|4k|8k|hdr10\\+?|hdr|dv|dovi|10bit|8bit|x264|x265|h\\.?264|h\\.?265|hevc|av1|ddp?[ ._-]*[257]\\.[01]|aac[ ._-]*[257]\\.[01]|[257]\\.[01](?:ch)?|flac|dts|truehd|atmos)(?=$|[^a-z0-9])"
                )
                val bareEpRegex = Regex("(?i)(?:^|[ ._\\[\\(-])0*${episode}(?:$|[ ._\\)\\]-])")
                val folderMatched = pool.mapNotNull { file ->
                    val afterSeasonSlash = seasonFolderRegex.find(file.path)?.groupValues?.get(1) ?: return@mapNotNull null
                    val fileNameOnly = afterSeasonSlash.substringAfterLast('/').substringAfterLast('\\')
                    val stem = fileNameOnly.substringBeforeLast('.', missingDelimiterValue = fileNameOnly)
                    val cleanedStem = techTokensRegex.replace(stem, " ")
                    when {
                        taggedEpRegex.containsMatchIn(afterSeasonSlash) -> file to 2
                        bareEpRegex.containsMatchIn(cleanedStem) -> file to 1
                        else -> null
                    }
                }
                if (folderMatched.isNotEmpty()) {
                    val bestPriority = folderMatched.maxOf { it.second }
                    return folderMatched.filter { it.second == bestPriority }.maxByOrNull { it.first.length }?.first
                }
            }

            // Anime / absolute episode numbering fallback (only when episode is provided and season is 0/1 or unspecified)
            if (episode != null && episode > 0 && (season == null || season <= 1)) {
                val absolutePatterns = listOf(
                    Regex("(?i)(?:^|[^a-z0-9])(?:ep|episode)[ ._-]*0*${episode}(?:[^0-9]|$)"),
                    Regex("(?i)(?:^|[ \\[_-])0*${episode}(?:[ \\]_.-])(?=.*\\.(?:mkv|mp4|avi|webm)$)"),
                    Regex("(?i)-\\s*0*${episode}\\s*(?:v\\d+)?\\s*(?:\\[|\\(|$)")
                )
                for (pattern in absolutePatterns) {
                    val matches = pool.filter { pattern.containsMatchIn(it.path) }
                    if (matches.isNotEmpty()) {
                        return matches.maxByOrNull { it.length }
                    }
                }
            }

            // 4. Largest non-sample video file
            return pool.maxByOrNull { it.length }
        }

        fun parseCacheStat(obj: JSONObject): CacheStat {
            val filled = obj.optLong("Filled", 0L).coerceAtLeast(0L)
            val capacity = obj.optLong("Capacity", 0L).coerceAtLeast(0L)
            val pieceLength = obj.optLong("PiecesLength", 0L).coerceAtLeast(0L)
            val piecesCount = obj.optInt("PiecesCount", 0).coerceAtLeast(0)

            val readers = mutableListOf<CacheReaderInfo>()
            val readersArr = obj.optJSONArray("Readers")
            if (readersArr != null) {
                for (i in 0 until readersArr.length()) {
                    val r = readersArr.optJSONObject(i) ?: continue
                    readers.add(
                        CacheReaderInfo(
                            startPiece = r.optInt("Start", -1),
                            endPiece = r.optInt("End", -1),
                            readerPiece = r.optInt("Reader", -1)
                        )
                    )
                }
            }

            val piecesObj = obj.optJSONObject("Pieces")
            val activeReaderPiece = readers
                .filter { it.readerPiece >= 0 }
                .maxByOrNull { it.readerPiece }
                ?.readerPiece
                ?: -1

            var contiguousAheadBytes = 0L
            var contiguousAheadPieces = 0
            var frontierCompletePct = 0.0

            val hasPieceMap = (piecesObj != null) || (activeReaderPiece >= 0)
            if (activeReaderPiece >= 0 && piecesObj != null) {
                var idx = activeReaderPiece
                val maxSteps = if (piecesCount > 0) piecesCount else 10_000
                var steps = 0
                while (steps < maxSteps) {
                    val piece = piecesObj.optJSONObject(idx.toString()) ?: break
                    val len = piece.optLong("Length", pieceLength).coerceAtLeast(0L)
                    val size = piece.optLong("Size", 0L).coerceAtLeast(0L)
                    val completed = piece.optBoolean("Completed", false)
                    if (completed) {
                        contiguousAheadBytes += if (len > 0L) len else size
                        contiguousAheadPieces++
                        idx++
                        steps++
                    } else {
                        val partial = size.coerceAtMost(if (len > 0L) len else size)
                        if (partial > 0L) {
                            contiguousAheadBytes += partial
                            if (len > 0L) {
                                frontierCompletePct = (partial.toDouble() / len.toDouble() * 100.0).coerceIn(0.0, 100.0)
                            }
                        }
                        break
                    }
                }
            } else if (!hasPieceMap && filled > 0L) {
                // Backward compatibility for minimal cache JSON responses without piece map or reader info
                contiguousAheadBytes = filled
            }

            return CacheStat(
                filledBytes = filled,
                capacityBytes = capacity,
                pieceLengthBytes = pieceLength,
                piecesCount = piecesCount,
                readers = readers,
                activeReaderPiece = activeReaderPiece,
                contiguousAheadBytes = contiguousAheadBytes,
                contiguousAheadPieces = contiguousAheadPieces,
                frontierPieceCompletePct = frontierCompletePct,
                hasPieceMap = hasPieceMap
            )
        }

        fun parseTorrentStat(obj: JSONObject): TorrentStat {
            val files = mutableListOf<TorrentFileInfo>()
            val arr = obj.optJSONArray("file_stats")
            if (arr != null) {
                for (i in 0 until arr.length()) {
                    val f = arr.optJSONObject(i) ?: continue
                    files.add(
                        TorrentFileInfo(
                            id = f.optInt("id", i + 1),
                            path = f.optString("path", ""),
                            length = f.optLong("length", 0L)
                        )
                    )
                }
            }
            return TorrentStat(
                hash = obj.optString("hash", "").lowercase(Locale.US),
                title = obj.optString("title", obj.optString("name", "")),
                stat = obj.optInt("stat", 0),
                statString = obj.optString("stat_string", ""),
                downloadSpeedBps = obj.optDouble("download_speed", 0.0).toLong().coerceAtLeast(0L),
                uploadSpeedBps = obj.optDouble("upload_speed", 0.0).toLong().coerceAtLeast(0L),
                connectedSeeders = obj.optInt("connected_seeders", 0),
                activePeers = obj.optInt("active_peers", 0),
                totalPeers = obj.optInt("total_peers", 0),
                pendingPeers = obj.optInt("pending_peers", 0),
                halfOpenPeers = obj.optInt("half_open_peers", 0),
                preloadSize = obj.optLong("preload_size", 0L),
                preloadedBytes = obj.optLong("preloaded_bytes", 0L),
                torrentSize = obj.optLong("torrent_size", 0L),
                loadedSize = obj.optLong("loaded_size", 0L),
                chunksReadUseful = obj.optLong("chunks_read_useful", 0L),
                chunksReadWasted = obj.optLong("chunks_read_wasted", 0L),
                piecesDirtiedGood = obj.optLong("pieces_dirtied_good", 0L),
                piecesDirtiedBad = obj.optLong("pieces_dirtied_bad", 0L),
                durationSeconds = obj.optDouble("duration_seconds", 0.0).let { if (it.isFinite() && it >= 0.0) it else 0.0 },
                bitRate = obj.optString("bit_rate", ""),
                files = files
            )
        }
    }
}
