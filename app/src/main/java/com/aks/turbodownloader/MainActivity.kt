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
import org.json.JSONObject

class MainActivity : AppCompatActivity() {

    private lateinit var webView: WebView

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

        webView = WebView(this).apply {
            setBackgroundColor(0xFF0A0C12.toInt())
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
            addJavascriptInterface(Bridge(), "TurboBridge")
            webViewClient = WebViewClient()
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
                val res = LinkAnalyzer.analyze(url)
                evalJs("window.onAnalyzeResult && window.onAnalyzeResult(${JSONObject.quote(res.toString())});")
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
