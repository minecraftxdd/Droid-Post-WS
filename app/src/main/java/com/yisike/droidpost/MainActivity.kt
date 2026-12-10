package com.yisike.droidpost

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.widget.TextView
import com.yisike.droidpost.core.REPORT_ENDPOINTS
import com.yisike.droidpost.core.ServerStatus
import com.yisike.droidpost.core.localIp
import com.yisike.droidpost.server.DeviceServer
import java.io.File

class MainActivity : Activity() {

    private lateinit var infoView: TextView
    private var startError: String? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // Android 13+ 才需要运行时申请通知权限；Android 11 直接跳过
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQ_NOTIFICATION)
        }

        // 部分国产 ROM（Android 11）会限制自启动 / 前台服务。
        // 这里兜住异常，避免「点开图标立刻闪退」，并把原因显示在界面上。
        startError = try {
            startForegroundService(Intent(this, DeviceServer::class.java))
            null
        } catch (e: Throwable) {
            e.stackTraceToString()
        }

        infoView = TextView(this).apply {
            textSize = 15f
            setPadding(40, 80, 40, 40)
            // 服务异步启动，点一下或返回本页即可读到最新状态
            setOnClickListener { render() }
        }
        setContentView(infoView)
        render()
    }

    override fun onResume() {
        super.onResume()
        render()
    }

    /** 状态一律以 ServerStatus 为准，不再写死 8080 / "已启动" */
    private fun render() {
        val st = ServerStatus.load(this)
        val ip = localIp()
        val port = st.port
        val fallback = port != ServerStatus.DEFAULT_PORT

        val statusLine = when {
            st.ok -> "● 运行中（端口 $port）"
            st.ts == 0L -> "● 正在启动（首次初始化）"
            else -> "● 未运行 / 启动失败"
        }

        infoView.text = buildString {
            append("设备接入服务\n")
            append(statusLine).append('\n')
            if (fallback) {
                append("\n⚠ 8080 被占用，已自动切换到 $port。\n")
                append("设备端上报地址必须同步改成 $port，否则设备会全部离线。\n")
            }
            if (!st.error.isNullOrBlank()) append("\n原因：").append(st.error).append('\n')
            append('\n')
            append("HTTP   http://$ip:$port\n")
            append("WS     ws://$ip:$port/ws\n\n")
            append("/health           存活探针（返回真实端口）\n")
            append("上报端点           ${REPORT_ENDPOINTS.size} 个\n")
            append("/api/send/{sn}    指令桥接\n")
            append("/api/templates    响应模板\n")
            append("/api/listen       监听任务\n\n")
            append("状态以通知栏为准；点此或返回本页可刷新。")
            startError?.let { append("\n\n===== 服务启动失败 =====\n$it") }
            readCrashLog()?.let { append("\n\n===== 最近一次崩溃堆栈 =====\n$it") }
        }
    }

    /** 上次崩溃由 DroidPostApp 落盘；显示出来便于无 adb 时排障 */
    private fun readCrashLog(): String? = try {
        val f = File(filesDir, DroidPostApp.CRASH_FILE)
        if (f.exists()) f.readText() else null
    } catch (e: Exception) {
        null
    }

    companion object {
        private const val REQ_NOTIFICATION = 1001
    }
}
