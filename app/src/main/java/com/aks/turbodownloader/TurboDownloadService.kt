package com.aks.turbodownloader

import android.app.*
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.MediaScannerConnection
import android.os.*
import android.provider.MediaStore
import androidx.core.app.NotificationCompat
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import org.json.JSONObject
import java.io.*
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

class TurboDownloadService : Service() {

    companion object {
        const val CHANNEL_ID = "aks_turbo_dl_channel"
        const val NOTIF_ID = 8801
        const val NOTIF_DONE_ID = 8802
        const val ACTION_START = "com.aks.turbodownloader.START"
        const val ACTION_CANCEL = "com.aks.turbodownloader.CANCEL"
        const val EXTRA_JOB_JSON = "job_json"
        private const val YTDLP_PROC_ID = "aks_turbo_ytdlp"
        private const val UA = "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Mobile Safari/537.36"

        @Volatile var isRunning = false
        var listener: ((JSONObject) -> Unit)? = null
    }

    private val cancelled = AtomicBoolean(false)
    private var wakeLock: PowerManager.WakeLock? = null
    private val mainHandler = Handler(Looper.getMainLooper())
    private var workerThread: Thread? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createChannels()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_CANCEL -> {
                cancelled.set(true)
                try { YoutubeDL.getInstance().destroyProcessById(YTDLP_PROC_ID) } catch (_: Exception) {}
                return START_NOT_STICKY
            }
            ACTION_START -> {
                val json = intent.getStringExtra(EXTRA_JOB_JSON) ?: run { stopSelf(); return START_NOT_STICKY }
                cancelled.set(false)
                isRunning = true
                startForegroundCompat(0, "AKS Turbo Engine v2.0 စတင်နေပါသည်...")
                acquireWakeLock()
                workerThread = Thread { runJob(JSONObject(json)) }.apply { start() }
            }
        }
        return START_NOT_STICKY
    }

    private fun runJob(job: JSONObject) {
        val url = job.getString("url")
        val fileName = job.optString("fileName", "AKS_Download.mp4")
        val type = job.optString("type", "direct")
        val threads = job.optInt("threads", 16).coerceIn(1, 16)
        val totalSize = job.optLong("sizeBytes", -1L)
        val multiThread = job.optBoolean("multiThread", false) && threads > 1 && totalSize > 1024 * 1024
        val useAria2c = job.optBoolean("useAria2c", true)
        val formatSpec = job.optString("formatSpec", "bestvideo[ext=mp4]+bestaudio[ext=m4a]/best")
        val isAudio = job.optBoolean("isAudio", false)

        if (type == "ytdlp") {
            runYtDlpJob(url, formatSpec, isAudio, threads, useAria2c, fileName)
            return
        }

        val tempDir = File(cacheDir, "turbo_tmp").apply { mkdirs() }
        val tempFile = File(tempDir, "${System.currentTimeMillis()}_$fileName")

        try {
            if (type == "hls") {
                downloadHlsParallel(url, tempFile, threads, fileName)
            } else if (multiThread) {
                downloadDirectMultiThread(url, tempFile, totalSize, threads, fileName)
            } else {
                downloadDirectSingle(url, tempFile, totalSize, fileName)
            }

            if (cancelled.get()) {
                tempFile.delete()
                emitEvent(0, "Download ပယ်ဖျက်လိုက်ပါပြီ", "0 MB/s", true, "CANCELLED", null, fileName)
            } else {
                emitEvent(99, "ဖုန်း Download folder ထဲ သိမ်းနေသည်...", "", false, null, null, fileName)
                val savedPath = saveToDownloads(tempFile, fileName)
                val finalSize = LinkAnalyzer.formatBytes(tempFile.length())
                tempFile.delete()
                showDoneNotif(fileName, "$savedPath ($finalSize)")
                emitEvent(100, "ပြီးဆုံးပါပြီ ($finalSize)", "", true, null, savedPath, fileName)
            }
        } catch (e: Exception) {
            tempFile.delete()
            val msg = if (cancelled.get()) "CANCELLED" else (e.localizedMessage ?: "Download error")
            emitEvent(0, msg, "0 MB/s", true, msg, null, fileName)
        } finally {
            isRunning = false
            releaseWakeLock()
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    private fun runYtDlpJob(
        url: String,
        formatSpec: String,
        isAudio: Boolean,
        threads: Int,
        useAria2c: Boolean,
        displayFileName: String
    ) {
        val workDir = File(cacheDir, "ytdl_work_${System.currentTimeMillis()}").apply { mkdirs() }
        val baseOutName = displayFileName.substringBeforeLast(".").ifBlank { "AKS_Video" }
        try {
            val req = YoutubeDLRequest(url).apply {
                addOption("--no-playlist")
                addOption("--no-mtime")
                addOption("--newline")
                addOption("-o", "${workDir.absolutePath}/$baseOutName.%(ext)s")
                if (isAudio) {
                    addOption("-f", "bestaudio/best")
                    addOption("-x")
                    addOption("--audio-format", "mp3")
                    addOption("--audio-quality", "0")
                } else {
                    addOption("-f", formatSpec)
                    addOption("--merge-output-format", "mp4")
                }
                if (useAria2c) {
                    addOption("--downloader", "libaria2c.so")
                    addOption("--external-downloader-args", "aria2c:\"-x $threads -s $threads -k 1M\"")
                } else {
                    addOption("--concurrent-fragments", threads.toString())
                }
            }

            val engineLbl = if (useAria2c) "aria2c ${threads}x" else "yt-dlp ${threads}x"
            updateNotif(1, "$displayFileName (0%)", "$engineLbl ချိတ်ဆက်နေသည်...")
            emitEvent(1, "$engineLbl ချိတ်ဆက်နေသည်...", "", false, null, null, displayFileName)

            YoutubeDL.getInstance().execute(req, YTDLP_PROC_ID) { progress, etaInSeconds, line ->
                if (!cancelled.get()) {
                    val pct = if (progress >= 0f) progress.toInt().coerceIn(0, 99) else 0
                    val etaTxt = if (etaInSeconds > 0) " • ETA ${etaInSeconds}s" else ""
                    val cleanLine = (line ?: "").trim().take(70)
                    val status = if (cleanLine.isNotEmpty()) "$engineLbl$etaTxt • $cleanLine" else "$engineLbl • $pct%$etaTxt"
                    updateNotif(pct, "$displayFileName ($pct%)", status)
                    emitEvent(pct, status, "", false, null, null, displayFileName)
                }
            }

            if (cancelled.get()) {
                emitEvent(0, "Download ပယ်ဖျက်လိုက်ပါပြီ", "", true, "CANCELLED", null, displayFileName)
            } else {
                val produced = workDir.listFiles()
                    ?.filter { it.isFile && !it.name.endsWith(".part") && !it.name.endsWith(".aria2") }
                    ?.maxByOrNull { it.length() }

                if (produced == null || !produced.exists()) {
                    throw IOException("Download ဖိုင် မတွေ့ပါ (aria2c ကို ခဏပိတ်ပြီး ထပ်စမ်းကြည့်ပါ)")
                }

                emitEvent(99, "ဖုန်း Download folder ထဲ သိမ်းနေသည်...", "", false, null, null, produced.name)
                val savedPath = saveToDownloads(produced, produced.name)
                val finalSize = LinkAnalyzer.formatBytes(produced.length())
                showDoneNotif(produced.name, "$savedPath ($finalSize)")
                emitEvent(100, "ပြီးဆုံးပါပြီ ($finalSize)", "", true, null, savedPath, produced.name)
            }
        } catch (e: Exception) {
            val rawMsg = if (cancelled.get()) "CANCELLED" else (e.localizedMessage ?: "Download error")
            val msg = if (rawMsg == "CANCELLED") "CANCELLED" else rawMsg.lines().lastOrNull { it.isNotBlank() }?.take(140) ?: rawMsg.take(140)
            emitEvent(0, msg, "", true, msg, null, displayFileName)
        } finally {
            workDir.deleteRecursively()
            isRunning = false
            releaseWakeLock()
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    private fun downloadDirectMultiThread(urlStr: String, outFile: File, totalSize: Long, threads: Int, fileName: String) {
        RandomAccessFile(outFile, "rw").use { it.setLength(totalSize) }

        val downloaded = AtomicLong(0L)
        val errRef = AtomicReference<Exception?>(null)
        val latch = CountDownLatch(threads)
        val pool = Executors.newFixedThreadPool(threads)
        val chunkSize = totalSize / threads

        val startMs = System.currentTimeMillis()
        val monitor = startProgressMonitor(fileName, downloaded, { totalSize }, startMs, threads)

        for (i in 0 until threads) {
            val start = i * chunkSize
            val end = if (i == threads - 1) totalSize - 1 else (start + chunkSize - 1)
            pool.execute {
                try {
                    downloadRangeChunk(urlStr, outFile, start, end, downloaded)
                } catch (e: Exception) {
                    errRef.compareAndSet(null, e)
                    cancelled.set(true)
                } finally {
                    latch.countDown()
                }
            }
        }

        latch.await()
        pool.shutdownNow()
        monitor.interrupt()

        errRef.get()?.let { if (!cancelled.get()) throw it }
    }

    private fun downloadRangeChunk(urlStr: String, outFile: File, start: Long, end: Long, counter: AtomicLong) {
        var curPos = start
        var retries = 0
        while (curPos <= end && !cancelled.get()) {
            var conn: HttpURLConnection? = null
            try {
                conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                    requestMethod = "GET"
                    instanceFollowRedirects = true
                    connectTimeout = 20000
                    readTimeout = 20000
                    setRequestProperty("User-Agent", UA)
                    setRequestProperty("Range", "bytes=$curPos-$end")
                }
                val code = conn.responseCode
                if (code != 206 && code != 200) throw IOException("HTTP $code on chunk")

                conn.inputStream.use { ins ->
                    RandomAccessFile(outFile, "rw").use { raf ->
                        raf.seek(curPos)
                        val buf = ByteArray(131072)
                        while (!cancelled.get() && curPos <= end) {
                            val r = ins.read(buf)
                            if (r <= 0) break
                            val toWrite = minOf(r.toLong(), end - curPos + 1).toInt()
                            raf.write(buf, 0, toWrite)
                            curPos += toWrite
                            counter.addAndGet(toWrite.toLong())
                        }
                    }
                }
                break
            } catch (e: Exception) {
                retries++
                if (retries > 3 || cancelled.get()) throw e
                Thread.sleep(600)
            } finally {
                conn?.disconnect()
            }
        }
    }

    private fun downloadDirectSingle(urlStr: String, outFile: File, knownSize: Long, fileName: String) {
        val downloaded = AtomicLong(0L)
        val startMs = System.currentTimeMillis()
        val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            instanceFollowRedirects = true
            connectTimeout = 20000
            readTimeout = 20000
            setRequestProperty("User-Agent", UA)
        }
        val total = if (conn.contentLengthLong > 0) conn.contentLengthLong else knownSize
        val monitor = startProgressMonitor(fileName, downloaded, { total }, startMs, 1)
        try {
            conn.inputStream.use { ins ->
                BufferedOutputStream(FileOutputStream(outFile), 131072).use { bos ->
                    val buf = ByteArray(131072)
                    while (!cancelled.get()) {
                        val r = ins.read(buf)
                        if (r <= 0) break
                        bos.write(buf, 0, r)
                        downloaded.addAndGet(r.toLong())
                    }
                }
            }
        } finally {
            monitor.interrupt()
            conn.disconnect()
        }
    }

    private fun downloadHlsParallel(playlistUrl: String, outFile: File, threads: Int, fileName: String) {
        val conn = (URL(playlistUrl).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            instanceFollowRedirects = true
            connectTimeout = 15000
            readTimeout = 15000
            setRequestProperty("User-Agent", UA)
        }
        val finalUrl = conn.url.toString()
        val lines = BufferedReader(InputStreamReader(conn.inputStream)).readLines()
        conn.disconnect()

        if (lines.any { it.startsWith("#EXT-X-KEY") && !it.contains("METHOD=NONE", ignoreCase = true) }) {
            throw IOException("Encrypted / DRM HLS stream ကို Download ဆွဲခွင့်မရှိပါ")
        }

        val baseUri = URI(finalUrl)
        val segments = ArrayList<String>()
        for (l in lines) {
            val t = l.trim()
            if (t.isNotEmpty() && !t.startsWith("#")) {
                segments.add(baseUri.resolve(t).toString())
            }
        }
        if (segments.isEmpty()) throw IOException("HLS segments မတွေ့ပါ")

        val segDir = File(cacheDir, "hls_${System.currentTimeMillis()}").apply { mkdirs() }
        val doneSegs = AtomicLong(0L)
        val bytesCount = AtomicLong(0L)
        val errRef = AtomicReference<Exception?>(null)
        val pool = Executors.newFixedThreadPool(threads)
        val latch = CountDownLatch(segments.size)
        val startMs = System.currentTimeMillis()

        val monitor = Thread {
            try {
                while (!Thread.currentThread().isInterrupted && !cancelled.get()) {
                    val done = doneSegs.get()
                    val pct = ((done * 98) / segments.size).toInt().coerceIn(0, 98)
                    val elapsedSec = ((System.currentTimeMillis() - startMs) / 1000.0).coerceAtLeast(0.5)
                    val mbps = (bytesCount.get() / (1024.0 * 1024.0)) / elapsedSec
                    val speedStr = String.format("%.2f MB/s", mbps)
                    val status = "HLS ${threads}x Threads • $done/${segments.size} segments • $speedStr"
                    updateNotif(pct, "$fileName ($pct%)", status)
                    emitEvent(pct, status, speedStr, false, null, null, fileName)
                    Thread.sleep(400)
                }
            } catch (_: InterruptedException) {}
        }.apply { start() }

        for (idx in segments.indices) {
            val segUrl = segments[idx]
            val segFile = File(segDir, String.format("%06d.ts", idx))
            pool.execute {
                try {
                    if (!cancelled.get()) {
                        var tries = 0
                        while (tries < 3 && !cancelled.get()) {
                            var sc: HttpURLConnection? = null
                            try {
                                sc = (URL(segUrl).openConnection() as HttpURLConnection).apply {
                                    requestMethod = "GET"
                                    instanceFollowRedirects = true
                                    connectTimeout = 15000
                                    readTimeout = 15000
                                    setRequestProperty("User-Agent", UA)
                                }
                                sc.inputStream.use { ins ->
                                    FileOutputStream(segFile).use { fos ->
                                        val buf = ByteArray(65536)
                                        while (!cancelled.get()) {
                                            val r = ins.read(buf)
                                            if (r <= 0) break
                                            fos.write(buf, 0, r)
                                            bytesCount.addAndGet(r.toLong())
                                        }
                                    }
                                }
                                break
                            } catch (e: Exception) {
                                tries++
                                if (tries >= 3) throw e
                                Thread.sleep(400)
                            } finally {
                                sc?.disconnect()
                            }
                        }
                        doneSegs.incrementAndGet()
                    }
                } catch (e: Exception) {
                    errRef.compareAndSet(null, e)
                    cancelled.set(true)
                } finally {
                    latch.countDown()
                }
            }
        }

        latch.await()
        pool.shutdownNow()
        monitor.interrupt()

        if (!cancelled.get()) {
            BufferedOutputStream(FileOutputStream(outFile), 262144).use { bos ->
                val buf = ByteArray(131072)
                for (idx in segments.indices) {
                    val sf = File(segDir, String.format("%06d.ts", idx))
                    if (sf.exists()) {
                        FileInputStream(sf).use { fis ->
                            while (true) {
                                val r = fis.read(buf)
                                if (r <= 0) break
                                bos.write(buf, 0, r)
                            }
                        }
                        sf.delete()
                    }
                }
            }
        }
        segDir.deleteRecursively()
        errRef.get()?.let { if (!cancelled.get()) throw it }
    }

    private fun startProgressMonitor(
        fileName: String,
        downloaded: AtomicLong,
        totalProvider: () -> Long,
        startMs: Long,
        threads: Int
    ): Thread {
        return Thread {
            try {
                var lastBytes = 0L
                var lastTs = startMs
                while (!Thread.currentThread().isInterrupted && !cancelled.get()) {
                    Thread.sleep(400)
                    val now = System.currentTimeMillis()
                    val curBytes = downloaded.get()
                    val total = totalProvider()
                    val dt = ((now - lastTs) / 1000.0).coerceAtLeast(0.1)
                    val speedMb = ((curBytes - lastBytes) / (1024.0 * 1024.0)) / dt
                    lastBytes = curBytes
                    lastTs = now

                    val pct = if (total > 0) ((curBytes * 99) / total).toInt().coerceIn(0, 99) else 0
                    val speedStr = String.format("%.2f MB/s", speedMb.coerceAtLeast(0.0))
                    val dlStr = LinkAnalyzer.formatBytes(curBytes)
                    val totStr = if (total > 0) LinkAnalyzer.formatBytes(total) else "..."
                    val status = "${threads}x Threads • $dlStr / $totStr • $speedStr"
                    updateNotif(pct, "$fileName ($pct%)", status)
                    emitEvent(pct, status, speedStr, false, null, null, fileName)
                }
            } catch (_: InterruptedException) {}
        }.apply { start() }
    }

    private fun saveToDownloads(src: File, fileName: String): String {
        val mime = when {
            fileName.endsWith(".mp4", true) -> "video/mp4"
            fileName.endsWith(".ts", true) -> "video/mp2t"
            fileName.endsWith(".mkv", true) -> "video/x-matroska"
            fileName.endsWith(".mp3", true) -> "audio/mpeg"
            fileName.endsWith(".m4a", true) -> "audio/mp4"
            else -> "application/octet-stream"
        }
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, fileName)
                put(MediaStore.Downloads.MIME_TYPE, mime)
                put(MediaStore.Downloads.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/AKS_Downloads")
                put(MediaStore.Downloads.IS_PENDING, 1)
            }
            val uri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            if (uri != null) {
                contentResolver.openOutputStream(uri)?.use { os ->
                    FileInputStream(src).use { fis -> fis.copyTo(os, 131072) }
                }
                values.clear()
                values.put(MediaStore.Downloads.IS_PENDING, 0)
                contentResolver.update(uri, values, null, null)
                "Download/AKS_Downloads/$fileName"
            } else {
                src.absolutePath
            }
        } else {
            val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "AKS_Downloads").apply { mkdirs() }
            val dest = File(dir, fileName)
            src.copyTo(dest, overwrite = true)
            MediaScannerConnection.scanFile(applicationContext, arrayOf(dest.absolutePath), arrayOf(mime), null)
            "Download/AKS_Downloads/$fileName"
        }
    }

    private fun emitEvent(pct: Int, status: String, speed: String, done: Boolean, error: String?, savedPath: String?, fileName: String) {
        val obj = JSONObject().apply {
            put("pct", pct)
            put("status", status)
            put("speed", speed)
            put("done", done)
            put("error", error ?: JSONObject.NULL)
            put("savedPath", savedPath ?: JSONObject.NULL)
            put("fileName", fileName)
        }
        mainHandler.post { listener?.invoke(obj) }
    }

    private fun startForegroundCompat(pct: Int, text: String) {
        val n = buildNotif(pct, "AKS Turbo Downloader v2.0", text)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(NOTIF_ID, n)
        }
    }

    private fun buildNotif(pct: Int, title: String, text: String): Notification {
        val openPi = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java).apply { flags = Intent.FLAG_ACTIVITY_SINGLE_TOP },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val cancelPi = PendingIntent.getService(
            this, 1,
            Intent(this, TurboDownloadService::class.java).apply { action = ACTION_CANCEL },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_dl)
            .setContentTitle(title)
            .setContentText(text)
            .setProgress(100, pct, pct == 0)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openPi)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Cancel", cancelPi)
            .build()
    }

    private fun updateNotif(pct: Int, title: String, text: String) {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(NOTIF_ID, buildNotif(pct, title, text))
    }

    private fun showDoneNotif(title: String, text: String) {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val n = NotificationCompat.Builder(this, "${CHANNEL_ID}_done")
            .setSmallIcon(R.drawable.ic_stat_dl)
            .setContentTitle("Download ပြီးဆုံးပါပြီ: $title")
            .setContentText(text)
            .setAutoCancel(true)
            .build()
        nm.notify(NOTIF_DONE_ID, n)
    }

    private fun createChannels() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.createNotificationChannel(NotificationChannel(CHANNEL_ID, "Turbo Download Progress", NotificationManager.IMPORTANCE_LOW))
            nm.createNotificationChannel(NotificationChannel("${CHANNEL_ID}_done", "Download Complete", NotificationManager.IMPORTANCE_DEFAULT))
        }
    }

    private fun acquireWakeLock() {
        try {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "AKSTurbo::DownloadWakeLock")
            wakeLock?.acquire(3 * 60 * 60 * 1000L)
        } catch (_: Exception) {}
    }

    private fun releaseWakeLock() {
        try { if (wakeLock?.isHeld == true) wakeLock?.release() } catch (_: Exception) {}
        wakeLock = null
    }
}
