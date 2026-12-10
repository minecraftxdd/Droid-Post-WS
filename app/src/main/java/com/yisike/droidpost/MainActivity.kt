package com.yisike.droidpost

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.widget.TextView
import com.yisike.droidpost.core.REPORT_ENDPOINTS
import com.yisike.droidpost.core.localIp
import com.yisike.droidpost.server.DeviceServer
import java.io.File

class MainActivity : Activity() {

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
        val startError = try {
            startForegroundService(Intent(this, DeviceServer::class.java))
            null
        } catch (e: Throwable) {
            e.stackTraceToString()
        }

        val ip = localIp()
        val crash = readCrashLog()
        setContentView(TextView(this).apply {
            text = "设备接入服务已启动\n\n" +
                    "HTTP   http://$ip:${DeviceServer.PORT}\n" +
                    "WS     ws://$ip:${DeviceServer.PORT}/ws\n\n" +
                    "/health           存活探针\n" +
                    "上报端点           ${REPORT_ENDPOINTS.size} 个\n" +
                    "/api/send/{sn}    指令桥接\n" +
                    "/api/templates    响应模板\n" +
                    "/api/listen       监听任务" +
                    (startError?.let { "\n\n===== 服务启动失败 =====\n$it" } ?: "") +
                    (crash?.let { "\n\n===== 最近一次崩溃堆栈 =====\n$it" } ?: "")
            textSize = 15f
            setPadding(40, 80, 40, 40)
        })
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
