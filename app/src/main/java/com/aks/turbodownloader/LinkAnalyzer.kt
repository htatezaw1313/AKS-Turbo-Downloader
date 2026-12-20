package com.aks.turbodownloader

import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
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

    private val directFileExts = listOf(".mp4", ".mkv", ".webm", ".mp3", ".m4a", ".zip", ".rar", ".apk", ".pdf", ".ts")

    fun analyze(rawUrl: String): JSONObject {
        val result = JSONObject()
        try {
            val urlStr = extractFirstUrl(rawUrl.trim())
            if (!urlStr.startsWith("http://", true) && !urlStr.startsWith("https://", true)) {
                return result.put("ok", false).put("error", "http:// သို့မဟုတ် https:// ဖြင့်စသော Link ထည့်ပါ")
            }

            val cleanPath = urlStr.substringBefore("?").lowercase()

            // 1. HLS Playlist (.m3u8)
            if (cleanPath.endsWith(".m3u8")) {
                return analyzeHls(urlStr)
            }

            // 2. Direct binary/video file link
            if (directFileExts.any { cleanPath.endsWith(it) }) {
                return analyzeDirect(urlStr)
            }

            // 3. Known web media sites -> go straight to yt-dlp
            val lower = urlStr.lowercase()
            if (lower.contains("youtube.com") || lower.contains("youtu.be") ||
                lower.contains("tiktok.com") || lower.contains("facebook.com") ||
                lower.contains("fb.watch") || lower.contains("instagram.com") ||
                lower.contains("bilibili.com") || lower.contains("vimeo.com") ||
                lower.contains("x.com") || lower.contains("twitter.com")
            ) {
                return analyzeWithYtDlp(urlStr)
            }

            // 4. Probe unknown URL: if HTML -> yt-dlp, if HLS -> analyzeHls, else Direct
            var conn = openConn(urlStr, "HEAD")
            val code = conn.responseCode
            val contentType = conn.contentType ?: ""
            val finalUrl = conn.url.toString()
            conn.disconnect()

            if (code in 200..399) {
                if (contentType.contains("mpegurl", ignoreCase = true)) {
                    return analyzeHls(finalUrl)
                }
                if (contentType.contains("text/html", ignoreCase = true)) {
                    return analyzeWithYtDlp(urlStr)
                }
                return analyzeDirect(urlStr)
            }

            return analyzeWithYtDlp(urlStr)
        } catch (e: Exception) {
            return result.put("ok", false).put("error", e.localizedMessage ?: "Link စစ်ဆေး၍မရပါ")
        }
    }

    private fun analyzeWithYtDlp(urlStr: String): JSONObject {
        val result = JSONObject()
        return try {
            val request = YoutubeDLRequest(urlStr).apply {
                addOption("--no-playlist")
                addOption("--no-warnings")
            }
            val info = YoutubeDL.getInstance().getInfo(request)
            val rawTitle = (info.title ?: "AKS_Video").trim()
            val safeBase = sanitize(rawTitle).take(60)
            val durStr = formatDuration(info.duration)

            val heights = HashSet<Int>()
            val formats = info.formats
            if (formats != null) {
                for (f in formats) {
                    val h = f.height
                    if (h in 144..4320) heights.add(h)
                }
            }

            val standardTiers = listOf(2160, 1440, 1080, 720, 480, 360)
            val availableTiers = if (heights.isNotEmpty()) {
                val maxH = heights.maxOrNull() ?: 1080
                standardTiers.filter { tier ->
                    heights.any { it >= tier - 40 && it <= tier + 80 } || (tier <= maxH && tier in listOf(720, 480, 360))
                }.distinct()
            } else {
                listOf(1080, 720, 480, 360)
            }

            val options = JSONArray()

            // Best MP4 option
            options.put(JSONObject().apply {
                put("label", "Best Quality (Auto MP4)")
                put("subLabel", "yt-dlp + FFmpeg + aria2c • $durStr")
                put("url", urlStr)
                put("type", "ytdlp")
                put("formatSpec", "bestvideo[ext=mp4]+bestaudio[ext=m4a]/bestvideo+bestaudio/best")
                put("isAudio", false)
                put("fileName", "${safeBase}_Best.mp4")
                put("sizeBytes", -1L)
                put("multiThread", true)
            })

            for (h in availableTiers) {
                val tag = when (h) {
                    2160 -> "2160p (4K UHD)"
                    1440 -> "1440p (2K QHD)"
                    1080 -> "1080p (Full HD)"
                    720 -> "720p (HD)"
                    480 -> "480p (SD)"
                    else -> "${h}p"
                }
                options.put(JSONObject().apply {
                    put("label", "$tag • MP4")
                    put("subLabel", "H.264/MP4 + Audio Merge • $durStr")
                    put("url", urlStr)
                    put("type", "ytdlp")
                    put("formatSpec", "bestvideo[height<=$h][ext=mp4]+bestaudio[ext=m4a]/bestvideo[height<=$h]+bestaudio/best[height<=$h]/best")
                    put("isAudio", false)
                    put("fileName", "${safeBase}_${h}p.mp4")
                    put("sizeBytes", -1L)
                    put("multiThread", true)
                })
            }

            // Audio Only MP3 option
            options.put(JSONObject().apply {
                put("label", "Audio Only (MP3)")
                put("subLabel", "Best Audio Extract • $durStr")
                put("url", urlStr)
                put("type", "ytdlp")
                put("formatSpec", "bestaudio/best")
                put("isAudio", true)
                put("fileName", "${safeBase}.mp3")
                put("sizeBytes", -1L)
                put("multiThread", true)
            })

            result.put("ok", true)
            result.put("title", rawTitle)
            result.put("engine", "yt-dlp + aria2c")
            result.put("isHls", false)
            result.put("options", options)
        } catch (e: Exception) {
            val rawMsg = e.localizedMessage ?: "yt-dlp စစ်ဆေး၍မရပါ"
            val friendly = when {
                rawMsg.contains("Unable to resolve host", true) || rawMsg.contains("timed out", true) || rawMsg.contains("Connection reset", true) ->
                    "ချိတ်ဆက်မရပါ — VPN ဖွင့်ပြီး ထပ်စမ်းကြည့်ပါ"
                rawMsg.contains("DRM", true) ->
                    "DRM ကာကွယ်ထားသော ဗီဒီယိုဖြစ်၍ Download ဆွဲ၍မရပါ"
                else -> rawMsg.lines().lastOrNull { it.isNotBlank() }?.take(140) ?: rawMsg.take(140)
            }
            result.put("ok", false).put("error", friendly)
        }
    }

    private fun analyzeDirect(urlStr: String): JSONObject {
        val result = JSONObject()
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

        if (contentType.contains("mpegurl", ignoreCase = true)) {
            return analyzeHls(finalUrl)
        }

        val fileName = guessFileName(finalUrl, disposition, contentType)
        val multiThreadOk = acceptRanges.contains("bytes", ignoreCase = true) && contentLength > 1024 * 1024

        val options = JSONArray()
        options.put(JSONObject().apply {
            put("label", "Original Quality")
            put("subLabel", buildDirectSubLabel(contentType, contentLength, multiThreadOk))
            put("url", finalUrl)
            put("type", "direct")
            put("fileName", fileName)
            put("sizeBytes", contentLength)
            put("multiThread", multiThreadOk)
        })

        result.put("ok", true)
        result.put("title", fileName)
        result.put("engine", "Direct 16x")
        result.put("isHls", false)
        result.put("options", options)
        return result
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

        val resRegex = Regex("""RESOLUTION=(\d+x\d+)""")
        val bwRegex = Regex("""BANDWIDTH=(\d+)""")

        var i = 0
        while (i < lines.size) {
            val line = lines[i].trim()
            if (line.startsWith("#EXT-X-KEY") && !line.contains("METHOD=NONE", ignoreCase = true)) {
                hasEncryption = true
            }
            if (line.startsWith("#EXT-X-STREAM-INF:")) {
                val attrs = line.removePrefix("#EXT-X-STREAM-INF:")
                val res = resRegex.find(attrs)?.groupValues?.get(1) ?: ""
                val bw = bwRegex.find(attrs)?.groupValues?.get(1)?.toLongOrNull() ?: 0L
                var nextIdx = i + 1
                while (nextIdx < lines.size && (lines[nextIdx].trim().isEmpty() || lines[nextIdx].trim().startsWith("#"))) {
                    nextIdx++
                }
                if (nextIdx < lines.size) {
                    val variantHref = lines[nextIdx].trim()
                    val resolvedUrl = baseUri.resolve(variantHref).toString()
                    val height = if (res.contains("x")) res.substringAfter("x") + "p" else "Stream"
                    val mbps = if (bw > 0) String.format("%.1f Mbps", bw / 1_000_000.0) else "Auto"
                    options.put(JSONObject().apply {
                        put("label", if (res.isNotEmpty()) "$height ($res)" else "Quality $mbps")
                        put("subLabel", "HLS Multi-Segment • $mbps • Parallel 8-16x")
                        put("url", resolvedUrl)
                        put("type", "hls")
                        put("fileName", "AKS_Stream_${height}_${System.currentTimeMillis() % 10000}.ts")
                        put("sizeBytes", -1L)
                        put("bandwidth", bw)
                        put("multiThread", true)
                    })
                }
                i = nextIdx
            }
            i++
        }

        if (hasEncryption) {
            return result.put("ok", false).put("error", "Encrypted / DRM stream များကို Download ဆွဲခွင့်မရှိပါ")
        }

        if (options.length() == 0 && lines.any { it.startsWith("#EXTINF:") }) {
            val segCount = lines.count { it.startsWith("#EXTINF:") }
            options.put(JSONObject().apply {
                put("label", "Original HLS Stream")
                put("subLabel", "$segCount segments • Parallel Multi-Thread")
                put("url", finalUrl)
                put("type", "hls")
                put("fileName", "AKS_Stream_${System.currentTimeMillis() % 10000}.ts")
                put("sizeBytes", -1L)
                put("multiThread", true)
            })
        }

        if (options.length() == 0) {
            return result.put("ok", false).put("error", "Playlist ထဲတွင် ဗီဒီယို Quality မတွေ့ပါ")
        }

        val list = ArrayList<JSONObject>()
        for (k in 0 until options.length()) list.add(options.getJSONObject(k))
        list.sortByDescending { it.optLong("bandwidth", 0L) }
        val sortedArr = JSONArray()
        for (item in list) sortedArr.put(item)

        val title = guessFileName(finalUrl, "", "video/mp2t").removeSuffix(".m3u8")
        result.put("ok", true)
        result.put("title", title)
        result.put("engine", "HLS Multi-Quality")
        result.put("isHls", true)
        result.put("options", sortedArr)
        return result
    }

    private fun extractFirstUrl(text: String): String {
        val m = Regex("""https?://\S+""").find(text)
        return m?.value ?: text
    }

    private fun formatDuration(sec: Int): String {
        if (sec <= 0) return "Live / Auto"
        val h = sec / 3600
        val m = (sec % 3600) / 60
        val s = sec % 60
        return if (h > 0) String.format("%d:%02d:%02d", h, m, s) else String.format("%02d:%02d", m, s)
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
        name.replace(Regex("""[^a-zA-Z0-9._\-() ]"""), "_").take(80).ifBlank { "AKS_Download" }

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
