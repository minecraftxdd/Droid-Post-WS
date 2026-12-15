package com.yisike.droidpost.server

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.util.Log
import com.yisike.droidpost.DroidPostApp
import com.yisike.droidpost.R
import com.yisike.droidpost.core.Codes
import com.yisike.droidpost.core.DeviceRegistry
import com.yisike.droidpost.core.DeviceStore
import com.yisike.droidpost.core.Events
import com.yisike.droidpost.core.REPORT_ENDPOINTS
import com.yisike.droidpost.core.SendResult
import com.yisike.droidpost.core.deviceSnOf
import com.yisike.droidpost.core.err
import com.yisike.droidpost.core.localIp
import com.yisike.droidpost.core.ok
import com.yisike.droidpost.core.ServerStatus
import com.yisike.droidpost.core.verifySignature
import io.ktor.http.ContentType
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.install
import io.ktor.server.cio.CIO
import io.ktor.server.engine.EmbeddedServer
import io.ktor.server.engine.embeddedServer
import io.ktor.server.request.receiveText
import io.ktor.server.response.respondText
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import io.ktor.server.websocket.WebSockets
import io.ktor.server.websocket.webSocket
import io.ktor.websocket.Frame
import io.ktor.websocket.readText
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.json.JSONObject
import java.io.File
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.util.UUID

/**
 * 阶段 2/3 + 内嵌 Web 管理界面：单进程双协议（HTTP 与 WS 同端口）。
 * HTTP：15 个设备上报端点 + 管理/桥接/监听任务接口 + 管理页静态资源
 * WS  ：/ws 为设备协议；/events 为管理页实时事件（等价 http-web 的 Socket.IO 广播）
 * 默认端口 8080；被占用时自动退让到 8081 / 8082 / 8888，真实端口写入 ServerStatus。
 * 阶段 4 再补 Room 落库、Compose 界面、通知。
 */
class DeviceServer : Service() {

    companion object {
        /** 兼容旧引用；运行时真实端口一律读 ServerStatus.port */
        const val PORT = ServerStatus.DEFAULT_PORT
        private const val CHANNEL_ID = "device_server"
        private const val NOTI_ID = 1
    }

    private lateinit var store: DeviceStore
    private lateinit var registry: DeviceRegistry
    private lateinit var scope: CoroutineScope
    private var server: EmbeddedServer<*, *>? = null
    private var wifiLock: WifiManager.WifiLock? = null

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        store = DeviceStore(this)
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        registry = DeviceRegistry(scope)
        registry.startSweep()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Android 11 用两参数 startForeground 即可；Manifest 不再声明
        // foregroundServiceType，避免部分 API 30 ROM 校验失败直接杀进程。
        try {
            startForeground(NOTI_ID, buildNotification("正在启动，探测端口…"))
        } catch (e: Throwable) {
            Log.e("DroidPost", "startForeground failed", e)
        }
        // WifiLock 失败不该让整个进程崩掉
        runCatching { acquireWifiLock() }.onFailure { Log.e("DroidPost", "WifiLock failed", it) }
        if (server == null) startHttpServer()
        return START_STICKY
    }

    /**
     * 端口可用性探测 + 自动退让。
     *
     * 关键点：Ktor 3.1.3 CIO 在 bind 失败时，除了把异常同步抛回 start()，
     * 引擎内部的 LAZY launch 还会再 throw 一次；那个 scope 没有
     * CoroutineExceptionHandler，异常会落到线程默认 UncaughtExceptionHandler
     * （即 DroidPostApp）并杀掉进程。所以必须先用 java.net 把端口探测干净，
     * 只对确认可用的端口创建 Ktor 引擎，从源头避开这条路径。
     * 全部候选端口都失败时明确落状态，不再假装「已监听」。
     */
    private fun startHttpServer() {
        val s = store
        val r = registry
        val webHtml = loadWebPage()
        // 版本号由 git 提交数在构建时自动派生，经 /health 给到关于页
        val appVersion = try {
            packageManager.getPackageInfo(packageName, 0).versionName ?: "-"
        } catch (e: Exception) {
            "-"
        }
        val crashLog = try {
            val f = File(filesDir, DroidPostApp.CRASH_FILE)
            if (f.exists()) f.readText() else ""
        } catch (e: Exception) {
            ""
        }

        val failures = mutableListOf<String>()
        for (p in ServerStatus.PORT_CANDIDATES) {
            if (!isPortFree(p)) {
                failures.add("$p 被占用")
                continue
            }
            val candidate = try {
                embeddedServer(CIO, port = p, host = "0.0.0.0") {
                    deviceModule(s, r, webHtml, crashLog, appVersion)
                }.start(wait = false)
            } catch (e: Throwable) {
                Log.e("DroidPost", "start http server on $p failed", e)
                failures.add("$p 启动失败(${e.javaClass.simpleName})")
                null
            }
            if (candidate != null) {
                server = candidate
                ServerStatus.publish(this, p, true, null)
                updateNotification(
                    if (p != ServerStatus.DEFAULT_PORT) "端口 $p 已监听（8080 被占用，已自动切换）"
                    else "端口 $p 已监听"
                )
                Log.i("DroidPost", "http server listening on $p")
                return
            }
        }

        // 全部候选都失败：明确落状态，App 启动页与通知都会看到原因
        val reason = "所有候选端口均不可用：${failures.joinToString("；")}。" +
                "请关闭占用 8080 的程序后重新打开 App；设备端上报地址需与通知中的实际端口一致。"
        ServerStatus.publish(this, ServerStatus.DEFAULT_PORT, false, reason)
        updateNotification("端口冲突，服务未启动（详见 App 启动页）")
        Log.e("DroidPost", reason)
    }

    /** 用 SO_REUSEADDR 探测，顺带规避 TIME_WAIT 导致的快速重启误判。 */
    private fun isPortFree(port: Int): Boolean = try {
        ServerSocket().use { probe ->
            probe.reuseAddress = true
            probe.bind(InetSocketAddress(InetAddress.getByName("0.0.0.0"), port))
            true
        }
    } catch (e: Exception) {
        Log.w("DroidPost", "port $port unavailable: ${e.message}")
        false
    }

    /** 前台服务已起来后用同一 ID 更新通知，把真实状态展示出来。 */
    private fun updateNotification(text: String) {
        runCatching {
            getSystemService(NotificationManager::class.java)
                .notify(NOTI_ID, buildNotification(text))
        }.onFailure { Log.e("DroidPost", "update notification failed", it) }
    }

    /** 管理页由 assets 提供：零 CDN 依赖，手机热点无外网也能打开 */
    private fun loadWebPage(): String = try {
        assets.open("web/index.html").bufferedReader(Charsets.UTF_8).use { it.readText() }
    } catch (e: Exception) {
        """<!DOCTYPE html><html lang="zh-CN"><meta charset="utf-8"><body style="font-family:sans-serif;padding:24px"><h1>管理页资源缺失</h1><p>未找到 assets/web/index.html</p></body></html>"""
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID, "Droid-Post", NotificationManager.IMPORTANCE_LOW
            )
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
    }

    private fun buildNotification(text: String): Notification =
        Notification.Builder(this, CHANNEL_ID)
            .setContentTitle("Droid-Post")
            .setContentText(text)
            .setSmallIcon(R.drawable.ic_notification)
            .setOngoing(true)
            .build()

    private fun acquireWifiLock() {
        val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        wifiLock = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "droid-post:device").apply {
            setReferenceCounted(false)
            acquire()
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        runCatching { server?.stop(500L, 1000L) }
        runCatching { if (wifiLock?.isHeld == true) wifiLock?.release() }
        registry.stop()
        scope.cancel()
        super.onDestroy()
    }
}

/** 路由单独抽成 Application 扩展，避免多层嵌套 lambda 的隐式接收者歧义 */
private fun Application.deviceModule(
    store: DeviceStore, registry: DeviceRegistry, webHtml: String, crashLog: String, appVersion: String
) {
    install(WebSockets)

    routing {
        // ---- Web 管理界面（对齐 http-web 的 GET /）----
        get("/") {
            call.respondText(webHtml, ContentType.Text.Html)
        }

        /** 无 adb 时取崩溃堆栈：浏览器打开 http://<IP>:<实际端口>/api/crashlog */
        get("/api/crashlog") {
            call.respondText(
                JSONObject().put("hasCrash", crashLog.isNotBlank())
                    .put("stack", crashLog).toString(),
                ContentType.Application.Json
            )
        }

        get("/health") {
            val body = JSONObject()
                .put("ok", true)
                .put("version", appVersion)
                .put("port", ServerStatus.port)
                .put("requestedPort", ServerStatus.DEFAULT_PORT)
                .put("portFallback", ServerStatus.port != ServerStatus.DEFAULT_PORT)
                .put("ip", localIp())
                .put("online", registry.online())
                .put("devices", registry.devices().joinToString(","))
                .put("pending", registry.pendingCount())
                .put("records", store.recordCount())
                .put("subscribers", Events.subscriberCount())
                .put("error", ServerStatus.error ?: "")
                .put("since", ServerStatus.ts)
                .toString()
            call.respondText(body, ContentType.Application.Json)
        }

        /** 最近请求日志，管理页 WS 断线时轮询兜底 */
        get("/api/logs") {
            call.respondText(Events.recentLogs(), ContentType.Application.Json)
        }

        // ---- 阶段 2：15 个设备上报端点，统一走「签名校验 → 记录 → 模板响应」----
        for ((path, type) in REPORT_ENDPOINTS) {
            post(path) {
                handleReport(store, path, type, call)
            }
        }

        // ---- 响应模板管理（文档 6：Result/Msg/Content 现场可改）----
        get("/api/templates") {
            call.respondText(store.templates().toString(), ContentType.Application.Json)
        }
        post("/api/templates") {
            val body = readJson(call) ?: JSONObject()
            val endpoint = body.optString("endpoint")
            if (endpoint.isBlank()) {
                call.respondText(err(Codes.MISSING_PARAM, "endpoint required"), ContentType.Application.Json)
                return@post
            }
            val override = if (body.has("body")) body.optString("body") else null
            store.setTemplate(endpoint, override)
            logEvent("POST", "/api/templates", "request", body.toString())
            Events.broadcast(JSONObject()
                .put("type", "templateUpdated")
                .put("endpoint", endpoint)
                .put("body", store.template(endpoint)))
            call.respondText(ok(msg = "saved"), ContentType.Application.Json)
        }

        // ---- 设备 token（文档 13；未配 token 的设备放行，便于联调）----
        get("/api/devices") {
            call.respondText(store.devices().toString(), ContentType.Application.Json)
        }
        post("/api/devices") {
            val body = readJson(call) ?: JSONObject()
            val sn = body.optString("sn")
            if (sn.isBlank()) {
                call.respondText(err(Codes.MISSING_PARAM, "sn required"), ContentType.Application.Json)
                return@post
            }
            val token = if (body.has("token")) body.optString("token") else null
            store.setToken(sn, token)
            logEvent("POST", "/api/devices", "request", body.toString())
            call.respondText(ok(msg = "saved"), ContentType.Application.Json)
        }
        delete("/api/devices/{sn}") {
            val sn = call.parameters["sn"] ?: ""
            store.setToken(sn, null)
            logEvent("DELETE", "/api/devices/$sn", "request")
            call.respondText(ok(msg = "deleted"), ContentType.Application.Json)
        }

        // ---- 记录查询 / 清空 / 单条删除（对齐 http-web 的记录管理）----
        /** 各类记录条数（管理页 HTTP 列表实时角标；只返回计数，不返回记录内容） */
        get("/api/records/counts") {
            call.respondText(store.recordCounts().toString(), ContentType.Application.Json)
        }
        get("/api/records/{type}") {
            val type = call.parameters["type"] ?: ""
            val arr = store.records(type)
            call.respondText(
                JSONObject().put("type", type).put("count", arr.length())
                    .put("records", arr).toString(),
                ContentType.Application.Json
            )
        }
        delete("/api/records/{type}") {
            val type = call.parameters["type"] ?: ""
            store.clearRecords(type)
            logEvent("DELETE", "/api/records/$type", "request")
            call.respondText(ok(msg = "cleared"), ContentType.Application.Json)
        }
        delete("/api/records/{type}/single") {
            val type = call.parameters["type"] ?: ""
            val body = readJson(call) ?: JSONObject()
            val ts = body.optLong("ts", -1L)
            val done = store.removeRecord(type, ts)
            logEvent("DELETE", "/api/records/$type/single", "request", body.toString())
            call.respondText(
                if (done) ok(msg = "deleted") else err(Codes.MISSING_PARAM, "record not found"),
                ContentType.Application.Json
            )
        }

        // ---- 阶段 3：HTTP → WS 桥接，挂起等回执 ----
        post("/api/send/{sn}") {
            val sn = call.parameters["sn"]
            if (sn.isNullOrBlank()) {
                call.respondText(err(Codes.MISSING_PARAM, "sn required"), ContentType.Application.Json)
                return@post
            }
            val body = readJson(call) ?: JSONObject()
            logEvent("POST", "/api/send/$sn", "request", body.toString())
            when (val result = registry.send(sn, body)) {
                is SendResult.Ok -> {
                    val text = ok(result.data)
                    logEvent("POST", "/api/send/$sn", "response", text)
                    call.respondText(text, ContentType.Application.Json)
                }
                SendResult.NotConnected ->
                    call.respondText(err(Codes.NOT_CONNECTED, "设备 $sn 未连接"), ContentType.Application.Json)
                SendResult.Timeout ->
                    call.respondText(err(Codes.TIMEOUT, "设备响应超时"), ContentType.Application.Json)
            }
        }

        // ---- 阶段 3：监听任务（命中 data.cmd 自动按模板回复，等价 ws-proxy）----
        get("/api/listen") {
            call.respondText(registry.listTasks().toString(), ContentType.Application.Json)
        }
        get("/api/listen/{taskId}") {
            val task = registry.getTask(call.parameters["taskId"] ?: "")
            call.respondText(
                task?.toString() ?: err(Codes.MISSING_PARAM, "task not found"),
                ContentType.Application.Json
            )
        }
        post("/api/listen/{taskId}") {
            val id = call.parameters["taskId"]
            val body = readJson(call) ?: JSONObject()
            val dataCmd = body.optString("dataCmd")
            val reply = body.optString("reply")
            if (id.isNullOrBlank() || dataCmd.isBlank() || reply.isBlank()) {
                call.respondText(
                    err(Codes.MISSING_PARAM, "taskId/dataCmd/reply required"),
                    ContentType.Application.Json
                )
                return@post
            }
            registry.putTask(id, dataCmd, reply)
            logEvent("POST", "/api/listen/$id", "request", body.toString())
            call.respondText(ok(msg = "saved"), ContentType.Application.Json)
        }
        delete("/api/listen/{taskId}") {
            val id = call.parameters["taskId"] ?: ""
            logEvent("DELETE", "/api/listen/$id", "request")
            call.respondText(
                if (registry.removeTask(id)) ok(msg = "deleted")
                else err(Codes.MISSING_PARAM, "task not found"),
                ContentType.Application.Json
            )
        }

        // ---- 管理页实时事件通道（等价 http-web 的 io.emit 广播）----
        webSocket("/events") {
            val id = UUID.randomUUID().toString()
            Events.subscribe(id, this)
            try {
                send(Frame.Text(JSONObject()
                    .put("type", "hello")
                    .put("ip", localIp())
                    .put("port", ServerStatus.port)
                    .put("portFallback", ServerStatus.port != ServerStatus.DEFAULT_PORT)
                    .put("subscribers", Events.subscriberCount())
                    .toString()))
                for (frame in incoming) {
                    // 仅保持连接，浏览器不发送业务消息
                }
            } finally {
                Events.unsubscribe(id)
            }
        }

        // ---- WS 协议（文档 7）----
        webSocket("/ws") {
            var sn: String? = null
            try {
                for (frame in incoming) {
                    val text = (frame as? Frame.Text)?.readText() ?: continue
                    val msg = runCatching { JSONObject(text) }.getOrNull() ?: continue
                    sn?.let { registry.touch(it) }

                    // ① 主关联（对齐 ws-proxy）：下发帧的 from 是服务端生成的随机消息 ID，
                    //    设备回执时把它放进 to 原样带回；也兼容旧模拟端把 ID 放进 from。
                    //    命中即完成挂起的 HTTP 响应并吞掉帧，不再走 cmd 分发或监听任务。
                    if (registry.resolveByFrom(msg)) continue

                    when (msg.optString("cmd")) {
                        "declare" -> {
                            val id = msg.optString("sn").trim()
                            if (id.isEmpty()) {
                                send(Frame.Text(err(Codes.MISSING_PARAM, "missing sn")))
                            } else {
                                sn = id
                                registry.register(id, this)
                                send(Frame.Text("""{"cmd":"declare_ack","sn":"$id","code":0}"""))
                            }
                        }
                        "ping" -> send(Frame.Text("""{"cmd":"pong"}"""))
                        // 老协议兜底：response 帧未命中主关联时再按 from / to 试一次
                        "response" -> registry.onResponse(
                            msg.optString("from").ifBlank { msg.optString("to") },
                            msg.optJSONObject("data")
                        )
                        else -> {
                            // ② 兜底：固件确实没回传消息 ID 时，按设备 SN + cmd 相关性关联回执
                            //    （如发出 setDoor → 收到 setDoorRet），整帧送回网页。
                            val handled = sn?.let { registry.completeByDevice(it, msg) } ?: false
                            // 等待回执期间一律不向设备自动回复：否则监听任务的 reply
                            // 会被设备当成新指令，出现「下发一次却收到多条指令 / 响应多次」。
                            if (!handled && !registry.hasPending(sn)) {
                                val reply = registry.matchListenTask(msg)
                                if (reply != null) send(Frame.Text(reply))
                            }
                        }
                    }
                }
            } finally {
                sn?.let { registry.unregister(it, this) }
            }
        }
    }
}

private suspend fun handleReport(store: DeviceStore, path: String, type: String, call: ApplicationCall) {
    val headers = call.request.headers
    val sn = headers["iot_sn"]
    val token = sn?.let { store.tokenFor(it) }
    if (!token.isNullOrBlank()) {
        val valid = verifySignature(
            sn,
            headers["iot_timestamp"],
            headers["iot_nonce"],
            headers["iot_signature"],
            token
        )
        if (!valid) {
            val rejected = err(Codes.MISSING_PARAM, "invalid signature")
            logEvent("POST", path, "response", rejected)
            call.respondText(rejected, ContentType.Application.Json)
            return
        }
    }
    val payload = try {
        call.receiveText()
    } catch (e: Exception) {
        ""
    }
    // 设备号取报文里的 sn，iot_sn 头只作兜底：固件上报常不带该头
    val deviceSn = deviceSnOf(payload, sn)
    store.addRecord(type, deviceSn, payload)

    // 等价 http-web 的 io.emit('newXxxRecord', record)：管理页实时追加
    Events.broadcast(JSONObject()
        .put("type", "record")
        .put("recordType", type)
        .put("sn", deviceSn)
        .put("ts", System.currentTimeMillis())
        .put("payload", payload))
    logEvent("POST", path, "request", payload)

    val tpl = store.template(path)
    logEvent("POST", path, "response", tpl)
    // 门铃按钮触发推通知：阶段 4 再接
    call.respondText(tpl, ContentType.Application.Json)
}

/** 等价 http-web 的 io.emit('log', entry)：请求/响应日志推给控制台页 */
private suspend fun logEvent(method: String, path: String, dir: String, body: String = "") {
    Events.broadcast(JSONObject()
        .put("type", "log")
        .put("dir", dir)
        .put("method", method)
        .put("path", path)
        .put("ts", System.currentTimeMillis())
        .put("body", body.take(500)))
}

private suspend fun readJson(call: ApplicationCall): JSONObject? = try {
    JSONObject(call.receiveText())
} catch (e: Exception) {
    null
}
