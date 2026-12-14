package com.yisike.droidpost

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.View
import android.webkit.JsResult
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.TextView
import com.yisike.droidpost.core.ServerStatus
import com.yisike.droidpost.core.localIp
import com.yisike.droidpost.server.DeviceServer
import java.io.File

/**
 * App 启动页 + 内嵌管理页。
 *
 * 启动后先显示与网页深色主题一致的启动页（logo / 状态 / 地址），
 * 前台服务把 HTTP 服务拉起来后，WebView 直接加载 http://127.0.0.1:<port>/，
 * 也就是浏览器里看到的同一套手机管理页（底部 HTTP / WebSocket / 我的）。
 * 服务起不来时留在启动页显示原因，可重试或查看崩溃堆栈。
 * 原先启动页上的服务详情（地址 / 接口 / 崩溃日志）已移到网页「我的 → 本机信息」。
 */
class MainActivity : Activity() {

    private lateinit var webView: WebView
    private lateinit var splashView: View
    private lateinit var statusDot: TextView
    private lateinit var statusText: TextView
    private lateinit var addrText: TextView
    private lateinit var splashHint: TextView
    private lateinit var errorBox: View
    private lateinit var errorText: TextView
    private lateinit var retryBtn: Button
    private lateinit var crashBtn: Button

    private val handler = Handler(Looper.getMainLooper())
    private var startError: String? = null
    private var loadedPort = -1
    private var webShown = false
    private var pageError = false
    private var webErrors = 0
    private var attempts = 0

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // Android 13+ 才需要运行时申请通知权限；Android 11 直接跳过
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQ_NOTIFICATION)
        }

        setContentView(R.layout.activity_main)
        splashView = findViewById(R.id.splashView)
        webView = findViewById(R.id.webView)
        statusDot = findViewById(R.id.statusDot)
        statusText = findViewById(R.id.statusText)
        addrText = findViewById(R.id.addrText)
        splashHint = findViewById(R.id.splashHint)
        errorBox = findViewById(R.id.errorBox)
        errorText = findViewById(R.id.errorText)
        retryBtn = findViewById(R.id.retryBtn)
        crashBtn = findViewById(R.id.crashBtn)

        setupWebView()
        retryBtn.setOnClickListener { retryStart() }
        crashBtn.setOnClickListener { showCrashDialog() }

        // 部分国产 ROM（Android 11）会限制自启动 / 前台服务；
        // 兜住异常，避免「点开图标立刻闪退」，把原因留在启动页。
        startServer()
    }

    override fun onResume() {
        super.onResume()
        if (webShown) {
            val st = ServerStatus.load(this)
            // 服务重启换了端口：重新加载管理页
            if (st.ok && st.port != loadedPort) {
                webShown = false
                loadWebPage(st.port)
            }
            return
        }
        attempts = 0
        handler.removeCallbacksAndMessages(null)
        handler.postDelayed({ probe() }, 250)
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        if (this::webView.isInitialized) {
            (webView.parent as? android.view.ViewGroup)?.removeView(webView)
            webView.destroy()
        }
        super.onDestroy()
    }

    // ---------------- 启动探测 ----------------

    private fun startServer() {
        startError = try {
            startForegroundService(Intent(this, DeviceServer::class.java))
            null
        } catch (e: Throwable) {
            e.stackTraceToString()
        }
    }

    private fun retryStart() {
        handler.removeCallbacksAndMessages(null)
        attempts = 0
        errorBox.visibility = View.GONE
        splashHint.text = "正在重新启动服务…"
        startServer()
        updateSplash()
        handler.postDelayed({ probe() }, 400)
    }

    /** 每 300ms 看一次服务状态；起来后加载管理页，超时则显示失败原因 */
    private fun probe() {
        if (isFinishing || isDestroyed) return
        val st = ServerStatus.load(this)
        updateSplash(st)

        if (startError != null) {
            showStartupError(startError ?: "前台服务启动失败")
            return
        }
        if (st.ok) {
            attempts = 0
            loadWebPage(st.port)
            return
        }
        attempts++
        if (attempts > 20) {
            showStartupError(st.error ?: "服务启动超时，请点「重试启动」")
            return
        }
        handler.postDelayed({ probe() }, 300)
    }

    private fun updateSplash(st: ServerStatus.Snapshot = ServerStatus.load(this)) {
        val port = st.port
        statusText.text = when {
            startError != null -> "启动失败"
            st.ok -> "运行中（端口 $port）"
            else -> "正在启动服务…"
        }
        statusDot.setTextColor(
            when {
                startError != null -> getColor(R.color.danger)
                st.ok -> getColor(R.color.success)
                else -> getColor(R.color.warning)
            }
        )
        addrText.text = "http://${localIp()}:$port"
    }

    private fun showStartupError(reason: String) {
        webShown = false
        webView.visibility = View.GONE
        splashView.visibility = View.VISIBLE
        splashView.alpha = 1f
        statusText.text = "服务未启动"
        statusDot.setTextColor(getColor(R.color.danger))
        splashHint.text = "服务不可用时无法加载管理页"
        errorBox.visibility = View.VISIBLE
        errorText.text = reason
    }

    // ---------------- 内嵌管理页 ----------------

    private fun setupWebView() {
        webView.setBackgroundColor(getColor(R.color.bg_app))
        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            cacheMode = WebSettings.LOAD_NO_CACHE
            useWideViewPort = true
            loadWithOverviewMode = true
            setSupportZoom(false)
            builtInZoomControls = false
            displayZoomControls = false
            allowFileAccess = false
            allowContentAccess = false
            mediaPlaybackRequiresUserGesture = true
        }
        webView.webViewClient = object : WebViewClient() {
            /** 外链交给系统浏览器；本机管理页仍留在 WebView 内 */
            override fun shouldOverrideUrlLoading(
                view: WebView?, request: WebResourceRequest?
            ): Boolean {
                val url = request?.url?.toString() ?: return false
                if (url.startsWith("http://127.0.0.1:") || url.startsWith("http://localhost:")) return false
                if (url.startsWith("http://") || url.startsWith("https://")) {
                    // 若在 WebView 内打开外链，离线热点下会加载失败并触发
                    // onReceivedError 把 App 切回启动页；交给浏览器不会有这个问题。
                    try {
                        startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
                    } catch (e: Exception) {
                        Log.e("DroidPost", "open external url failed", e)
                    }
                    return true
                }
                return false
            }

            override fun onPageStarted(view: WebView?, url: String?, favicon: android.graphics.Bitmap?) {
                super.onPageStarted(view, url, favicon)
                pageError = false
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                // 失败页也会回调 onPageFinished；错误提示还开着时不要误切到网页
                if (!pageError && errorBox.visibility != View.VISIBLE) showWeb()
            }

            override fun onReceivedError(
                view: WebView?,
                request: WebResourceRequest?,
                error: WebResourceError?
            ) {
                super.onReceivedError(view, request, error)
                if (request == null || !request.isForMainFrame) return
                pageError = true
                webErrors++
                if (webErrors > 5) {
                    showStartupError("管理页加载失败（端口 $loadedPort）：${error?.description ?: "未知错误"}")
                    return
                }
                splashView.visibility = View.VISIBLE
                splashView.alpha = 1f
                splashHint.text = "服务已启动，正在重试加载管理页…"
                handler.postDelayed({ if (!isFinishing) loadWebPage(loadedPort) }, 700)
            }
        }
        webView.webChromeClient = object : WebChromeClient() {
            override fun onJsAlert(
                view: WebView?, url: String?, message: String?, result: JsResult?
            ): Boolean {
                AlertDialog.Builder(this@MainActivity)
                    .setMessage(message)
                    .setPositiveButton("确定") { _, _ -> result?.confirm() }
                    .setOnCancelListener { result?.cancel() }
                    .show()
                return true
            }

            override fun onJsConfirm(
                view: WebView?, url: String?, message: String?, result: JsResult?
            ): Boolean {
                AlertDialog.Builder(this@MainActivity)
                    .setMessage(message)
                    .setPositiveButton("确定") { _, _ -> result?.confirm() }
                    .setNegativeButton("取消") { _, _ -> result?.cancel() }
                    .setOnCancelListener { result?.cancel() }
                    .show()
                return true
            }
        }
        webView.setOverScrollMode(View.OVER_SCROLL_NEVER)
    }

    private fun loadWebPage(port: Int) {
        if (port <= 0) return
        if (webShown && port == loadedPort) return
        val changed = port != loadedPort
        loadedPort = port
        if (changed) webErrors = 0
        pageError = false
        webView.loadUrl("http://127.0.0.1:$port/")
    }

    private fun showWeb() {
        webShown = true
        webErrors = 0
        webView.visibility = View.VISIBLE
        if (splashView.visibility == View.VISIBLE) {
            splashView.animate().alpha(0f).setDuration(160).withEndAction {
                splashView.visibility = View.GONE
                splashView.alpha = 1f
            }.start()
        }
    }

    // ---------------- 返回键 ----------------

    @Suppress("DEPRECATION")
    override fun onBackPressed() {
        if (webView.visibility == View.VISIBLE) {
            // 网页用 hash 路由：有二级页面就先退二级，根 tab 再退出 App
            webView.evaluateJavascript(
                "(function(){var p=(location.hash||'').replace(/^#\\//,'').split('/').filter(Boolean);" +
                    "return p.length>1?'1':'0';})()"
            ) { value ->
                if (value != null && value.contains("1")) {
                    webView.evaluateJavascript("history.back()", null)
                } else {
                    finish()
                }
            }
            return
        }
        super.onBackPressed()
    }

    // ---------------- 崩溃日志 ----------------

    private fun showCrashDialog() {
        val text = readCrashLog() ?: "暂无崩溃日志"
        AlertDialog.Builder(this)
            .setTitle("最近一次崩溃堆栈")
            .setMessage(text)
            .setPositiveButton("关闭", null)
            .show()
    }

    private fun readCrashLog(): String? = try {
        val f = File(filesDir, DroidPostApp.CRASH_FILE)
        if (f.exists()) f.readText() else null
    } catch (e: Exception) {
        null
    }

    private companion object {
        const val REQ_NOTIFICATION = 1001
    }
}
