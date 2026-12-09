package com.yisike.droidpost.core

import io.ktor.server.websocket.DefaultWebSocketServerSession
import io.ktor.websocket.Frame
import org.json.JSONArray
import org.json.JSONObject
import java.util.ArrayDeque
import java.util.concurrent.ConcurrentHashMap

/**
 * 管理页实时事件通道，等价 http-web 的 Socket.IO 广播（io.emit）。
 * 浏览器连 /events 订阅；设备上报、模板变更、请求日志都会实时推送。
 * 断线时页面可用 GET /api/logs 拉最近 200 条兜底。
 */
object Events {

    private val subscribers = ConcurrentHashMap<String, DefaultWebSocketServerSession>()
    private val logs = ArrayDeque<String>()
    private const val MAX_LOGS = 200

    fun subscribe(id: String, session: DefaultWebSocketServerSession) {
        subscribers[id] = session
    }

    fun unsubscribe(id: String) {
        subscribers.remove(id)
    }

    fun subscriberCount(): Int = subscribers.size

    fun recentLogs(): String {
        val arr = JSONArray()
        synchronized(logs) { logs.forEach { arr.put(it) } }
        return JSONObject().put("count", arr.length()).put("logs", arr).toString()
    }

    suspend fun broadcast(event: JSONObject) {
        val text = event.toString()
        if (event.optString("type") == "log") {
            synchronized(logs) {
                logs.addLast(text)
                while (logs.size > MAX_LOGS) logs.removeFirst()
            }
        }
        for ((id, session) in subscribers) {
            try {
                session.send(Frame.Text(text))
            } catch (e: Exception) {
                subscribers.remove(id)
            }
        }
    }
}
