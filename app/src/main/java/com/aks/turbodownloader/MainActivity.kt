package com.aks.turbodownloader

import android.Manifest
import android.annotation.SuppressLint
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.webkit.JavascriptInterface
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.yausername.aria2c.Aria2c
import com.yausername.ffmpeg.FFmpeg
import com.yausername.youtubedl_android.YoutubeDL
import org.json.JSONObject

class MainActivity : AppCompatActivity() {

    private lateinit var webView: WebView
    @Volatile private var enginesReady = false
    private var pendingSharedUrl: String? = null

    private val notifPermLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { _ -> }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED
            ) {
                notifPermLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }

        handleIncomingIntent(intent)

        webView = WebView(this).apply {
            setBackgroundColor(0xFF0A0C12.toInt())
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
            addJavascriptInterface(Bridge(), "TurboBridge")
            webViewClient = object : WebViewClient() {
                override fun onPageFinished(view: WebView?, url: String?) {
                    super.onPageFinished(view, url)
                    if (enginesReady) {
                        evalJs("window.onEngineStatus && window.onEngineStatus('ready', 'yt-dlp + FFmpeg + aria2c Ready ✓');")
                    }
                    pendingSharedUrl?.let { shared ->
                        pendingSharedUrl = null
                        evalJs("window.onSharedUrl && window.onSharedUrl(${JSONObject.quote(shared)});")
                    }
                }
            }
        }

        val root = FrameLayout(this).apply {
            setBackgroundColor(0xFF0A0C12.toInt())
            addView(webView)
        }
        setContentView(root)
        ViewCompat.setOnApplyWindowInsetsListener(root) { v, ins ->
            val b = ins.getInsets(WindowInsetsCompat.Type.systemBars())
            v.setPadding(b.left, b.top, b.right, b.bottom)
            ins
        }

        TurboDownloadService.listener = { ev ->
            evalJs("window.onDownloadEvent && window.onDownloadEvent(${JSONObject.quote(ev.toString())});")
        }

        webView.loadUrl("file:///android_asset/index.html")
        initEnginesAsync()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIncomingIntent(intent)
        pendingSharedUrl?.let { shared ->
            pendingSharedUrl = null
            evalJs("window.onSharedUrl && window.onSharedUrl(${JSONObject.quote(shared)});")
        }
    }

    private fun handleIncomingIntent(intent: Intent?) {
        if (intent?.action == Intent.ACTION_SEND && intent.type == "text/plain") {
            val txt = intent.getStringExtra(Intent.EXTRA_TEXT)
            if (!txt.isNullOrBlank()) {
                pendingSharedUrl = txt.trim()
            }
        }
    }

    private fun initEnginesAsync() {
        Thread {
            try {
                YoutubeDL.getInstance().init(applicationContext)
                FFmpeg.getInstance().init(applicationContext)
                Aria2c.getInstance().init(applicationContext)
                enginesReady = true
                evalJs("window.onEngineStatus && window.onEngineStatus('ready', 'yt-dlp + FFmpeg + aria2c Ready ✓');")
            } catch (e: Exception) {
                val msg = e.localizedMessage ?: "Engine init error"
                evalJs("window.onEngineStatus && window.onEngineStatus('error', ${JSONObject.quote(msg)});")
            }
        }.start()
    }

    private fun evalJs(js: String) {
        runOnUiThread {
            try { webView.evaluateJavascript(js, null) } catch (_: Exception) {}
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        TurboDownloadService.listener = null
    }

    inner class Bridge {
        @JavascriptInterface
        fun analyzeUrl(url: String) {
            Thread {
                val waitStart = System.currentTimeMillis()
                while (!enginesReady && System.currentTimeMillis() - waitStart < 15000) {
                    try { Thread.sleep(200) } catch (_: Exception) {}
                }
                val res = LinkAnalyzer.analyze(url)
                evalJs("window.onAnalyzeResult && window.onAnalyzeResult(${JSONObject.quote(res.toString())});")
            }.start()
        }

        @JavascriptInterface
        fun updateYtDlp() {
            Thread {
                try {
                    val status = YoutubeDL.getInstance().updateYoutubeDL(applicationContext)
                    val msg = when (status) {
                        YoutubeDL.UpdateStatus.DONE -> "yt-dlp နောက်ဆုံး Version Update ပြီးပါပြီ ✓"
                        YoutubeDL.UpdateStatus.ALREADY_UP_TO_DATE -> "yt-dlp က နောက်ဆုံး Version ဖြစ်နေပြီးသားပါ ✓"
                        else -> "Update စစ်ဆေးပြီးပါပြီ"
                    }
                    evalJs("window.onUpdateResult && window.onUpdateResult(true, ${JSONObject.quote(msg)});")
                } catch (e: Exception) {
                    val msg = e.localizedMessage ?: "Update မအောင်မြင်ပါ (VPN ဖွင့်ပြီး ထပ်စမ်းပါ)"
                    evalJs("window.onUpdateResult && window.onUpdateResult(false, ${JSONObject.quote(msg)});")
                }
            }.start()
        }

        @JavascriptInterface
        fun startDownload(jobJson: String) {
            runOnUiThread {
                val intent = Intent(this@MainActivity, TurboDownloadService::class.java).apply {
                    action = TurboDownloadService.ACTION_START
                    putExtra(TurboDownloadService.EXTRA_JOB_JSON, jobJson)
                }
                ContextCompat.startForegroundService(this@MainActivity, intent)
            }
        }

        @JavascriptInterface
        fun cancelDownload() {
            runOnUiThread {
                val intent = Intent(this@MainActivity, TurboDownloadService::class.java).apply {
                    action = TurboDownloadService.ACTION_CANCEL
                }
                startService(intent)
            }
        }

        @JavascriptInterface
        fun minimizeApp() {
            runOnUiThread { moveTaskToBack(true) }
        }
    }
}
