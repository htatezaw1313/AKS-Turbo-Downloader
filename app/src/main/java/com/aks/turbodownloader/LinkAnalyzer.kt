package com.aks.turbodownloader

import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.net.URLDecoder

object LinkAnalyzer {

    private const val UA = "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Mobile Safari/537.36"

    fun analyze(rawUrl: String): JSONObject {
        val result = JSONObject()
        try {
            val urlStr = rawUrl.trim()
            if (!urlStr.startsWith("http://", true) && !urlStr.startsWith("https://", true)) {
                return result.put("ok", false).put("error", "http:// သို့မဟုတ် https:// ဖြင့်စသော Direct Link / .m3u8 Link ထည့်ပါ")
            }

            // Check if HLS playlist (.m3u8)
            if (urlStr.substringBefore("?").endsWith(".m3u8", ignoreCase = true)) {
                return analyzeHls(urlStr)
            }

            // Probe direct file link via HEAD (fallback to Range GET 0-0)
            var conn = openConn(urlStr, "HEAD")
            var code = conn.responseCode
            var contentType = conn.contentType ?: ""
            var contentLength = conn.contentLengthLong
            var acceptRanges = conn.getHeaderField("Accept-Ranges") ?: ""
            var disposition = conn.getHeaderField("Content-Disposition") ?: ""
            var finalUrl = conn.url.toString()
            conn.disconnect()

            if (code >= 400 || contentLength <= 0L) {
                conn = openConn(urlStr, "GET")
                conn.setRequestProperty("Range", "bytes=0-0")
                code = conn.responseCode
                contentType = conn.contentType ?: contentType
                val cr = conn.getHeaderField("Content-Range") ?: ""
                if (cr.contains("/")) {
                    contentLength = cr.substringAfter("/").trim().toLongOrNull() ?: contentLength
                    acceptRanges = "bytes"
                } else if (conn.contentLengthLong > 0) {
                    contentLength = conn.contentLengthLong
                }
                if (disposition.isEmpty()) disposition = conn.getHeaderField("Content-Disposition") ?: ""
                finalUrl = conn.url.toString()
                conn.disconnect()
            }

            if (code !in 200..399) {
                return result.put("ok", false).put("error", "Server error: HTTP $code")
            }

            // If server returned an HLS playlist content-type
            if (contentType.contains("mpegurl", ignoreCase = true)) {
                return analyzeHls(finalUrl)
            }

            val fileName = guessFileName(finalUrl, disposition, contentType)
            val multiThreadOk = acceptRanges.contains("bytes", ignoreCase = true) && contentLength > 1024 * 1024

            val options = JSONArray()
            val opt = JSONObject().apply {
                put("label", "Original Quality")
                put("subLabel", buildDirectSubLabel(contentType, contentLength, multiThreadOk))
                put("url", finalUrl)
                put("type", "direct")
                put("fileName", fileName)
                put("sizeBytes", contentLength)
                put("multiThread", multiThreadOk)
            }
            options.put(opt)

            result.put("ok", true)
            result.put("title", fileName)
            result.put("isHls", false)
            result.put("options", options)
            return result
        } catch (e: Exception) {
            return result.put("ok", false).put("error", e.localizedMessage ?: "Link စစ်ဆေး၍မရပါ")
        }
    }

    private fun analyzeHls(playlistUrl: String): JSONObject {
        val result = JSONObject()
        val conn = openConn(playlistUrl, "GET")
        val code = conn.responseCode
        if (code !in 200..399) {
            conn.disconnect()
            return result.put("ok", false).put("error", "HLS Playlist HTTP $code")
        }
        val finalUrl = conn.url.toString()
        val lines = BufferedReader(InputStreamReader(conn.inputStream)).readLines()
        conn.disconnect()

        val baseUri = URI(finalUrl)
        val options = JSONArray()
        var hasEncryption = false

        var i = 0
        while (i < lines.size) {
            val line = lines[i].trim()
            if (line.startsWith("#EXT-X-KEY") && !line.contains("METHOD=NONE", ignoreCase = true)) {
                hasEncryption = true
            }
            if (line.startsWith("#EXT-X-STREAM-INF:")) {
                val attrs = line.removePrefix("#EXT-X-STREAM-INF:")
                val res = Regex("RESOLUTION=(\\d+x\\d+)").find(attrs)?.groupValues?.get(1) ?: ""
                val bw = Regex("BANDWIDTH=(\\d+)").find(attrs)?.groupValues?.get(1)?.toLongOrNull() ?: 0L
                var nextIdx = i + 1
                while (nextIdx < lines.size && (lines[nextIdx].trim().isEmpty() || lines[nextIdx].trim().startsWith("#"))) {
                    nextIdx++
                }
                if (nextIdx < lines.size) {
                    val variantHref = lines[nextIdx].trim()
                    val resolvedUrl = baseUri.resolve(variantHref).toString()
                    val height = if (res.contains("x")) res.substringAfter("x") + "p" else "Stream"
                    val mbps = if (bw > 0) String.format("%.1f Mbps", bw / 1_000_000.0) else "Auto"
                    val opt = JSONObject().apply {
                        put("label", if (res.isNotEmpty()) "$height ($res)" else "Quality $mbps")
                        put("subLabel", "HLS Multi-Segment • $mbps • Parallel 8-16x")
                        put("url", resolvedUrl)
                        put("type", "hls")
                        put("fileName", "AKS_Stream_${height}_${System.currentTimeMillis() % 10000}.ts")
                        put("sizeBytes", -1L)
                        put("bandwidth", bw)
                        put("multiThread", true)
                    }
                    options.put(opt)
                }
                i = nextIdx
            }
            i++
        }

        if (hasEncryption) {
            return result.put("ok", false).put("error", "Encrypted / DRM stream များကို Download ဆွဲခွင့်မရှိပါ")
        }

        // If it's a single-quality media playlist directly (contains #EXTINF)
        if (options.length() == 0 && lines.any { it.startsWith("#EXTINF:") }) {
            val segCount = lines.count { it.startsWith("#EXTINF:") }
            val opt = JSONObject().apply {
                put("label", "Original HLS Stream")
                put("subLabel", "$segCount segments • Parallel Multi-Thread")
                put("url", finalUrl)
                put("type", "hls")
                put("fileName", "AKS_Stream_${System.currentTimeMillis() % 10000}.ts")
                put("sizeBytes", -1L)
                put("multiThread", true)
            }
            options.put(opt)
        }

        if (options.length() == 0) {
            return result.put("ok", false).put("error", "Playlist ထဲတွင် ဗီဒီယို Quality မတွေ့ပါ")
        }

        // Sort HLS qualities highest bandwidth first
        val list = ArrayList<JSONObject>()
        for (k in 0 until options.length()) list.add(options.getJSONObject(k))
        list.sortByDescending { it.optLong("bandwidth", 0L) }
        val sortedArr = JSONArray()
        for (item in list) sortedArr.put(item)

        val title = guessFileName(finalUrl, "", "video/mp2t").removeSuffix(".m3u8")
        result.put("ok", true)
        result.put("title", title)
        result.put("isHls", true)
        result.put("options", sortedArr)
        return result
    }

    private fun openConn(urlStr: String, method: String): HttpURLConnection {
        val c = (URL(urlStr).openConnection() as HttpURLConnection)
        c.requestMethod = method
        c.instanceFollowRedirects = true
        c.connectTimeout = 15000
        c.readTimeout = 15000
        c.setRequestProperty("User-Agent", UA)
        return c
    }

    private fun buildDirectSubLabel(mime: String, sizeBytes: Long, multiThread: Boolean): String {
        val sizeStr = if (sizeBytes > 0) formatBytes(sizeBytes) else "Unknown size"
        val mode = if (multiThread) "Multi-Thread Ready ⚡" else "Single Stream"
        val cleanMime = mime.substringBefore(";").ifEmpty { "file" }
        return "$sizeStr • $cleanMime • $mode"
    }

    private fun guessFileName(urlStr: String, disposition: String, mime: String): String {
        val cdMatch = Regex("""filename="?([^";]+)"?""").find(disposition)
        if (cdMatch != null) {
            return sanitize(cdMatch.groupValues[1])
        }
        val path = urlStr.substringBefore("?").substringAfterLast("/")
        if (path.isNotBlank() && path.contains(".")) {
            return sanitize(try { URLDecoder.decode(path, "UTF-8") } catch (_: Exception) { path })
        }
        val ext = when {
            mime.contains("mp4", true) -> ".mp4"
            mime.contains("webm", true) -> ".webm"
            mime.contains("mkv", true) || mime.contains("matroska", true) -> ".mkv"
            mime.contains("mpeg", true) && mime.contains("audio", true) -> ".mp3"
            mime.contains("zip", true) -> ".zip"
            mime.contains("pdf", true) -> ".pdf"
            else -> ".mp4"
        }
        return "AKS_File_${System.currentTimeMillis() % 100000}$ext"
    }

    private fun sanitize(name: String): String =
        name.replace(Regex("[^a-zA-Z0-9._\\-() ]"), "_").take(90).ifBlank { "AKS_Download.mp4" }

    fun formatBytes(bytes: Long): String {
        if (bytes < 0) return "Unknown"
        if (bytes < 1024) return "$bytes B"
        val kb = bytes / 1024.0
        if (kb < 1024) return String.format("%.1f KB", kb)
        val mb = kb / 1024.0
        if (mb < 1024) return String.format("%.2f MB", mb)
        return String.format("%.2f GB", mb / 1024.0)
    }
}
