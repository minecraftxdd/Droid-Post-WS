package com.yisike.droidpost.core

import io.ktor.server.websocket.DefaultWebSocketServerSession
import io.ktor.websocket.CloseReason
import io.ktor.websocket.Frame
import io.ktor.websocket.close
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

sealed class SendResult {
    data class Ok(val data: JSONObject) : SendResult()
    object NotConnected : SendResult()
    object Timeout : SendResult()
}

/** 连接表 + 指令桥接 + 监听任务 + 心跳清扫（对应 ws-proxy） */
class DeviceRegistry(private val scope: CoroutineScope) {

    private class Session(
        val ws: DefaultWebSocketServerSession,
        val lastSeen: AtomicLong = AtomicLong(System.currentTimeMillis())
    )

    private data class ListenTask(val dataCmd: String, val reply: String)

    private val sessions = ConcurrentHashMap<String, Session>()
    private val pending = ConcurrentHashMap<String, CompletableDeferred<JSONObject>>()
    private val tasks = ConcurrentHashMap<String, ListenTask>()
    private var sweepJob: Job? = null

    fun online(): Int = sessions.size
    fun devices(): List<String> = sessions.keys.toList()
    fun pendingCount(): Int = pending.size

    fun register(sn: String, ws: DefaultWebSocketServerSession) {
        sessions[sn] = Session(ws)
    }

    fun unregister(sn: String) {
        sessions.remove(sn)
    }

    fun touch(sn: String) {
        sessions[sn]?.lastSeen?.set(System.currentTimeMillis())
    }

    /** 下发指令并挂起等回执；未连接返回 -2，30s 无 response 返回 -3 */
    suspend fun send(sn: String, body: JSONObject): SendResult {
        val session = sessions[sn] ?: return SendResult.NotConnected
        val id = UUID.randomUUID().toString()
        val deferred = CompletableDeferred<JSONObject>()
        pending[id] = deferred
        val frame = JSONObject()
            .put("cmd", "to_device")
            .put("from", id)
            .put("to", sn)
            .put("data", body)
            .toString()
        return try {
            session.ws.send(Frame.Text(frame))
            val reply = withTimeoutOrNull(RESPONSE_TIMEOUT_MS) { deferred.await() }
            if (reply == null) SendResult.Timeout else SendResult.Ok(reply)
        } finally {
            pending.remove(id)
        }
    }

    fun onResponse(from: String?, data: JSONObject?) {
        if (from.isNullOrBlank()) return
        pending.remove(from)?.complete(data ?: JSONObject())
    }

    /** 业务上行命中 data.cmd 时按模板直接回（等价 ws-proxy 监听任务） */
    fun matchListenTask(msg: JSONObject): String? {
        val cmd = msg.optJSONObject("data")?.optString("cmd") ?: return null
        if (cmd.isBlank()) return null
        return tasks.values.firstOrNull { it.dataCmd == cmd }?.reply
    }

    fun putTask(id: String, dataCmd: String, reply: String) {
        tasks[id] = ListenTask(dataCmd, reply)
    }

    fun removeTask(id: String): Boolean = tasks.remove(id) != null

    fun getTask(id: String): JSONObject? = tasks[id]?.let {
        JSONObject().put("id", id).put("dataCmd", it.dataCmd).put("reply", it.reply)
    }

    fun listTasks(): JSONObject {
        val out = JSONObject()
        for ((k, v) in tasks) {
            out.put(k, JSONObject().put("dataCmd", v.dataCmd).put("reply", v.reply))
        }
        return out
    }

    /** 90s 无 ping 视为掉线（文档 7 / ws-proxy pingTimeout） */
    fun startSweep() {
        sweepJob?.cancel()
        sweepJob = scope.launch {
            while (isActive) {
                delay(30_000)
                val now = System.currentTimeMillis()
                for ((sn, s) in sessions) {
                    if (now - s.lastSeen.get() > PING_TIMEOUT_MS) {
                        sessions.remove(sn)
                        try {
                            s.ws.close(CloseReason(CloseReason.Codes.NORMAL, "ping timeout"))
                        } catch (e: Exception) {
                            // 连接已死，忽略
                        }
                    }
                }
            }
        }
    }

    fun stop() {
        sweepJob?.cancel()
        pending.values.forEach { it.cancel() }
        pending.clear()
        sessions.clear()
    }
}
