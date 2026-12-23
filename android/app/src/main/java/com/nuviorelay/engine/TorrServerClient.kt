package com.nuviorelay.engine

import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.nio.charset.StandardCharsets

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
    val preloadSize: Long,
    val preloadedBytes: Long,
    val torrentSize: Long,
    val files: List<TorrentFileInfo>
)

data class CacheStat(
    val filledBytes: Long,
    val capacityBytes: Long
)

class TorrServerClient(
    private val baseUrlProvider: () -> String,
    private val connectTimeoutMs: Int = 5_000,
    private val readTimeoutMs: Int = 15_000
) {
    constructor(port: Int) : this({ "http://127.0.0.1:$port" })

    fun echo(): Boolean {
        return try {
            val conn = openConnection("/echo", "GET", 2_000, 2_000)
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
        val resp = postJson("/torrents", payload, readTimeoutMs = 30_000) ?: return null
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
            put("hash", hash.lowercase().trim())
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
            put("hash", hash.lowercase().trim())
        }
        val resp = postJson("/torrents", payload) ?: return false
        return resp.code in 200..299
    }

    fun removeTorrent(hash: String): Boolean {
        val payload = JSONObject().apply {
            put("action", "rem")
            put("hash", hash.lowercase().trim())
        }
        val resp = postJson("/torrents", payload) ?: return false
        return resp.code in 200..299
    }

    fun listTorrents(): List<TorrentStat> {
        val payload = JSONObject().apply {
            put("action", "list")
        }
        val resp = postJson("/torrents", payload) ?: return emptyList()
        if (resp.code !in 200..299 || resp.body.isBlank()) return emptyList()
        return try {
            val arr = JSONArray(resp.body)
            buildList {
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    add(parseTorrentStat(obj))
                }
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun getCacheStat(hash: String): CacheStat? {
        val payload = JSONObject().apply {
            put("action", "get")
            put("hash", hash.lowercase().trim())
        }
        val resp = postJson("/cache", payload) ?: return null
        if (resp.code !in 200..299 || resp.body.isBlank()) return null
        return try {
            val obj = JSONObject(resp.body)
            CacheStat(
                filledBytes = obj.optLong("Filled", 0L),
                capacityBytes = obj.optLong("Capacity", 0L)
            )
        } catch (_: Exception) {
            null
        }
    }

    fun preloadTorrent(hash: String, fileIdx: Int, fileName: String): Boolean {
        val encodedName = encodePathSegment(fileName)
        val encodedHash = URLEncoder.encode(hash.lowercase().trim(), "UTF-8")
        val path = "/stream/$encodedName?link=$encodedHash&index=$fileIdx&preload"
        return try {
            val conn = openConnection(path, "GET", connectTimeoutMs, 60_000)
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
        val encodedHash = URLEncoder.encode(hash.lowercase().trim(), "UTF-8")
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

        fun encodePathSegment(name: String): String {
            val clean = name.substringAfterLast('/').substringAfterLast('\\').ifBlank { "video.mkv" }
            return URLEncoder.encode(clean, "UTF-8").replace("+", "%20")
        }

        fun pickBestVideoFile(
            files: List<TorrentFileInfo>,
            requestedIdx: Int? = null,
            season: Int? = null,
            episode: Int? = null,
            isOneBased: Boolean = false
        ): TorrentFileInfo? {
            if (files.isEmpty()) return null
            if (requestedIdx != null && requestedIdx >= 0) {
                if (isOneBased) {
                    files.firstOrNull { it.id == requestedIdx }?.let { return it }
                } else {
                    (files.getOrNull(requestedIdx) ?: files.firstOrNull { it.id == requestedIdx + 1 })
                        ?.let { return it }
                }
            }
            val videoFiles = files.filter { f ->
                val ext = f.path.substringAfterLast('.', "").lowercase()
                ext in VIDEO_EXTENSIONS
            }
            val pool = videoFiles.ifEmpty { files }
            if (season != null && episode != null && season >= 0 && episode > 0) {
                val pattern = Regex(
                    "(?i)(?:s0*${season}[ ._-]*e0*${episode}\\b|\\b${season}x0*${episode}\\b)"
                )
                pool.filter { pattern.containsMatchIn(it.path) }
                    .maxByOrNull { it.length }
                    ?.let { return it }
            }
            return pool.maxByOrNull { it.length }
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
                hash = obj.optString("hash", "").lowercase(),
                title = obj.optString("title", obj.optString("name", "")),
                stat = obj.optInt("stat", 0),
                statString = obj.optString("stat_string", ""),
                downloadSpeedBps = obj.optDouble("download_speed", 0.0).toLong().coerceAtLeast(0L),
                uploadSpeedBps = obj.optDouble("upload_speed", 0.0).toLong().coerceAtLeast(0L),
                connectedSeeders = obj.optInt("connected_seeders", 0),
                activePeers = obj.optInt("active_peers", 0),
                totalPeers = obj.optInt("total_peers", 0),
                preloadSize = obj.optLong("preload_size", 0L),
                preloadedBytes = obj.optLong("preloaded_bytes", 0L),
                torrentSize = obj.optLong("torrent_size", 0L),
                files = files
            )
        }
    }
}
