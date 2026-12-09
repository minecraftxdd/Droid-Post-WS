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

class MainActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // Android 13+ 才需要运行时申请通知权限；Android 11 直接跳过
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQ_NOTIFICATION)
        }

        // 在 Activity（前台）里启动，避开 Android 12+ 的后台启动前台服务限制
        startForegroundService(Intent(this, DeviceServer::class.java))

        val ip = localIp()
        setContentView(TextView(this).apply {
            text = "设备接入服务已启动\n\n" +
                    "HTTP   http://$ip:${DeviceServer.PORT}\n" +
                    "WS     ws://$ip:${DeviceServer.PORT}/ws\n\n" +
                    "/health           存活探针\n" +
                    "上报端点           ${REPORT_ENDPOINTS.size} 个\n" +
                    "/api/send/{sn}    指令桥接\n" +
                    "/api/templates    响应模板\n" +
                    "/api/listen       监听任务"
            textSize = 15f
            setPadding(40, 80, 40, 40)
        })
    }

    companion object {
        private const val REQ_NOTIFICATION = 1001
    }
}
