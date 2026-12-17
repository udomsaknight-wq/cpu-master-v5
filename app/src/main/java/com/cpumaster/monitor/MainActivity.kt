package com.cpumaster.monitor

import android.annotation.SuppressLint
import android.content.Intent
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import org.json.JSONObject
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

class MainActivity : AppCompatActivity() {

    private lateinit var rootContainer: FrameLayout
    private var webView: WebView? = null
    private lateinit var monitor: HardwareMonitor
    private val executor = Executors.newSingleThreadScheduledExecutor()
    private var pollTask: ScheduledFuture<*>? = null

    @Volatile
    private var pageLoaded = false

    @Volatile
    private var isActivityResumed = false

    private var rendererRecoveredCount = 0

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        monitor = HardwareMonitor(applicationContext)
        rootContainer = FrameLayout(this).apply {
            setBackgroundColor(Color.parseColor("#0F141B"))
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }

        ViewCompat.setOnApplyWindowInsetsListener(rootContainer) { view, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }

        setContentView(rootContainer)
        applySystemBars(true)
        initWebView()
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun initWebView() {
        pageLoaded = false
        val wv = WebView(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
            setBackgroundColor(Color.parseColor("#0F141B"))
            overScrollMode = View.OVER_SCROLL_NEVER
            isVerticalScrollBarEnabled = false
            isHorizontalScrollBarEnabled = false
            settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = true
                allowFileAccess = true
                allowContentAccess = false
                textZoom = 100
                cacheMode = WebSettings.LOAD_NO_CACHE
                mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
                setSupportMultipleWindows(false)
                useWideViewPort = true
                loadWithOverviewMode = true
            }
            webChromeClient = WebChromeClient()
            addJavascriptInterface(NativeBridge(this@MainActivity, monitor), "AndroidBridge")
            webViewClient = object : WebViewClient() {
                override fun onPageFinished(view: WebView?, url: String?) {
                    super.onPageFinished(view, url)
                    pageLoaded = true
                    if (isActivityResumed) {
                        executor.execute { pushTelemetrySafe() }
                    }
                }

                override fun shouldOverrideUrlLoading(
                    view: WebView?,
                    request: WebResourceRequest?
                ): Boolean {
                    val uri = request?.url ?: return false
                    return if (uri.scheme == "http" || uri.scheme == "https") {
                        try {
                            startActivity(Intent(Intent.ACTION_VIEW, uri))
                        } catch (_: Throwable) {
                        }
                        true
                    } else {
                        false
                    }
                }

                override fun onReceivedError(
                    view: WebView?,
                    request: WebResourceRequest?,
                    error: WebResourceError?
                ) {
                    if (request?.isForMainFrame == true) {
                        super.onReceivedError(view, request, error)
                    }
                }

                override fun onRenderProcessGone(
                    view: WebView?,
                    detail: RenderProcessGoneDetail?
                ): Boolean {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && rendererRecoveredCount < 2) {
                        rendererRecoveredCount++
                        cleanupWebView()
                        if (!isFinishing && !isDestroyed) {
                            initWebView()
                        }
                        return true
                    }
                    return false
                }
            }
        }

        webView = wv
        rootContainer.removeAllViews()
        rootContainer.addView(wv)
        wv.loadUrl("file:///android_asset/index.html")
    }

    fun applySystemBars(isDark: Boolean) {
        if (isFinishing || isDestroyed) return
        val bg = Color.parseColor(if (isDark) "#0F141B" else "#EEF1F5")
        val navBg = Color.parseColor(if (isDark) "#151C26" else "#FFFFFF")
        rootContainer.setBackgroundColor(bg)
        window.statusBarColor = bg
        window.navigationBarColor = navBg
        val controller = WindowCompat.getInsetsController(window, window.decorView)
        controller.isAppearanceLightStatusBars = !isDark
        controller.isAppearanceLightNavigationBars = !isDark
    }

    private fun pushTelemetrySafe() {
        try {
            if (!pageLoaded || !isActivityResumed || isFinishing || isDestroyed) return
            val rawJson = monitor.collectTelemetry().toString()
            val quoted = JSONObject.quote(rawJson)
            runOnUiThread {
                val wv = webView ?: return@runOnUiThread
                if (pageLoaded && !isFinishing && !isDestroyed) {
                    wv.evaluateJavascript(
                        "try{window.onNativeTelemetry&&window.onNativeTelemetry(JSON.parse($quoted));}catch(e){}",
                        null
                    )
                }
            }
        } catch (_: Throwable) {
        }
    }

    fun runBoostAsync() {
        executor.execute {
            val resultJson = try {
                monitor.cleanBackgroundMemory().toString()
            } catch (_: Throwable) {
                "{\"freedMb\":0,\"attemptedApps\":0,\"availGbAfter\":0}"
            }
            val quoted = JSONObject.quote(resultJson)
            runOnUiThread {
                val wv = webView ?: return@runOnUiThread
                if (pageLoaded && !isFinishing && !isDestroyed) {
                    wv.evaluateJavascript(
                        "try{window.onBoostComplete&&window.onBoostComplete(JSON.parse($quoted));}catch(e){}",
                        null
                    )
                }
            }
            pushTelemetrySafe()
        }
    }

    override fun onResume() {
        super.onResume()
        isActivityResumed = true
        webView?.onResume()
        monitor.invalidateAppsCache()
        startPolling()
    }

    override fun onPause() {
        isActivityResumed = false
        stopPolling()
        webView?.onPause()
        super.onPause()
    }

    private fun startPolling() {
        stopPolling()
        pollTask = executor.scheduleAtFixedRate({
            pushTelemetrySafe()
        }, 300, 1000, TimeUnit.MILLISECONDS)
    }

    private fun stopPolling() {
        pollTask?.cancel(false)
        pollTask = null
    }

    private fun cleanupWebView() {
        pageLoaded = false
        val wv = webView ?: return
        webView = null
        try {
            wv.stopLoading()
            wv.removeJavascriptInterface("AndroidBridge")
            (wv.parent as? ViewGroup)?.removeView(wv)
            wv.destroy()
        } catch (_: Throwable) {
        }
    }

    override fun onDestroy() {
        isActivityResumed = false
        stopPolling()
        executor.shutdownNow()
        cleanupWebView()
        super.onDestroy()
    }
}
