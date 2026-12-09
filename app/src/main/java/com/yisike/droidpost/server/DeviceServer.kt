package com.yisike.droidpost.server

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import io.ktor.http.ContentType
import io.ktor.server.application.install
import io.ktor.server.cio.CIO
import io.ktor.server.engine.EmbeddedServer
import io.ktor.server.engine.embeddedServer
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import io.ktor.server.websocket.DefaultWebSocketServerSession
import io.ktor.server.websocket.WebSockets
import io.ktor.server.websocket.webSocket
import io.ktor.websocket.Frame
import io.ktor.websocket.readText
import org.json.JSONObject
import java.net.Inet4Address
import java.net.NetworkInterface
import java.util.concurrent.ConcurrentHashMap

/**
 * 阶段 0/1 骨架：单进程双协议（HTTP + WS 同端口）。
 * - GET /health  存活探针（阶段 0 验收标准）
 * - WS  /ws      declare / ping / pong / 断连清理
 * 阶段 2~4 的 15 个端点、桥接、监听任务、Room 尚未接入。
 */
class DeviceServer : Service() {

    companion object {
        const val PORT = 8080
        private const val CHANNEL_ID = "device_server"
        private const val NOTI_ID = 1

        /** sn -> 会话。进程被杀即丢失，必须靠前台服务保活（文档 3.2） */
        val sessions = ConcurrentHashMap<String, DefaultWebSocketServerSession>()
    }

    private var server: EmbeddedServer<*, *>? = null
    private var wifiLock: WifiManager.WifiLock? = null

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val notification = buildNotification("端口 $PORT 已监听")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(NOTI_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(NOTI_ID, notification)
        }
        acquireWifiLock()
        if (server == null) startHttpServer()
        return START_STICKY
    }

    private fun startHttpServer() {
        server = embeddedServer(CIO, port = PORT, host = "0.0.0.0") {
            // 阶段 0 不配置 Ktor 内建心跳，设备侧应用层 ping/pong 足够验证链路
            install(WebSockets)

            routing {
                get("/") {
                    call.respondText("Droid-Post device server", ContentType.Text.Plain)
                }
                get("/health") {
                    val body = JSONObject()
                        .put("ok", true)
                        .put("port", PORT)
                        .put("ip", localIp())
                        .put("online", sessions.size)
                        .put("devices", sessions.keys.joinToString(","))
                        .toString()
                    call.respondText(body, ContentType.Application.Json)
                }
                webSocket("/ws") {
                    var sn: String? = null
                    try {
                        for (frame in incoming) {
                            val text = (frame as? Frame.Text)?.readText() ?: continue
                            val msg = runCatching { JSONObject(text) }.getOrNull() ?: continue
                            when (msg.optString("cmd")) {
                                "declare" -> {
                                    val id = msg.optString("sn").trim()
                                    if (id.isNotEmpty()) {
                                        sn = id
                                        sessions[id] = this
                                        send(Frame.Text("""{"cmd":"declare_ack","sn":"$id"}"""))
                                    }
                                }
                                "ping" -> send(Frame.Text("""{"cmd":"pong"}"""))
                                // response / 业务上行：阶段 3 桥接与监听任务再接
                                else -> Unit
                            }
                        }
                    } finally {
                        sn?.let { sessions.remove(it) }
                    }
                }
            }
        }.start(wait = false)
    }

    private fun createNotificationChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID, "设备接入服务", NotificationManager.IMPORTANCE_LOW
        )
        getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
    }

    private fun buildNotification(text: String): Notification =
        Notification.Builder(this, CHANNEL_ID)
            .setContentTitle("设备接入服务")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setOngoing(true)
            .build()

    private fun acquireWifiLock() {
        val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        wifiLock = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "droid-post:device").apply {
            setReferenceCounted(false)
            acquire()
        }
    }

    private fun localIp(): String = try {
        NetworkInterface.getNetworkInterfaces().toList()
            .flatMap { it.inetAddresses.toList() }
            .firstOrNull { !it.isLoopbackAddress && it is Inet4Address }
            ?.hostAddress ?: "0.0.0.0"
    } catch (e: Exception) {
        "0.0.0.0"
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        runCatching { server?.stop(500L, 1000L) }
        runCatching { if (wifiLock?.isHeld == true) wifiLock?.release() }
        sessions.clear()
        super.onDestroy()
    }
}
