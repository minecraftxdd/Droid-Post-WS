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

    /** 一个挂起的 HTTP 下发请求；两种回执协议共用同一份 deferred */
    private class Pending(
        val deferred: CompletableDeferred<JSONObject>,
        val fromId: String,
        val sn: String,
        val expectCmd: String
    )

    private val sessions = ConcurrentHashMap<String, Session>()
    // 老协议 / 模拟设备回执 {"cmd":"response","from":<id>,"data":{...}}：按 from 精确关联
    private val byId = ConcurrentHashMap<String, Pending>()
    // 真实设备固件回执 {"cmd":"setDoorRet",...}：整帧即回执，按设备 SN + cmd 关联
    private val bySn = ConcurrentHashMap<String, Pending>()
    private val tasks = ConcurrentHashMap<String, ListenTask>()
    private var sweepJob: Job? = null

    companion object {
        // 典型的回执命名后缀，用于与 uploadXxx / reportXxx 等主动上报区分
        private val REPLY_SUFFIXES = listOf("Ret", "Ack", "Result", "Response", "Rsp")
    }

    fun online(): Int = sessions.size
    fun devices(): List<String> = sessions.keys.toList()
    fun pendingCount(): Int = byId.size

    fun register(sn: String, ws: DefaultWebSocketServerSession) {
        sessions[sn] = Session(ws)
    }

    fun unregister(sn: String) {
        sessions.remove(sn)
    }

    fun touch(sn: String) {
        sessions[sn]?.lastSeen?.set(System.currentTimeMillis())
    }

    /**
     * 下发指令并挂起等回执；未连接返回 -2，30s 无回执返回 -3。
     * 同一设备同时仅支持一个挂起指令（联调场景一问一答）。
     *
     * 兼容两种回执协议：
     *  - 老协议 / 测试台模拟设备：{"cmd":"response","from":<id>,"data":{...}} → 按 from 关联
     *  - 真实设备固件：发出 {"cmd":"setDoor",...} 回 {"cmd":"setDoorRet",...}，
     *    整帧即回执、不带 from → 按设备 SN 关联（completeByDevice）
     *
     * 发送帧里的 from 予以保留：若固件会回声 from，仍可走老协议路径。
     */
    suspend fun send(sn: String, body: JSONObject): SendResult {
        val session = sessions[sn] ?: return SendResult.NotConnected
        val id = UUID.randomUUID().toString()
        val deferred = CompletableDeferred<JSONObject>()
        val expectCmd = body.optString("cmd").trim()
        val p = Pending(deferred, id, sn, expectCmd)
        byId[id] = p
        bySn[sn] = p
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
            byId.remove(id)
            bySn.remove(sn, p)
        }
    }

    /** 老协议回执：{"cmd":"response","from":<id>,"data":{...}} */
    fun onResponse(from: String?, data: JSONObject?) {
        if (from.isNullOrBlank()) return
        val p = byId.remove(from) ?: return
        p.deferred.complete(data ?: JSONObject())
        bySn.remove(p.sn, p)
    }

    /**
     * 设备固件回执：整帧 JSON 就是响应（如 {"cmd":"setDoorRet",...}）。
     * 按设备 SN 找到挂起的 HTTP /api/send 请求，把设备返回的完整 JSON 送回网页。
     * 用 cmd 相关性过滤掉指令等待期间设备主动上报的业务帧，避免误吞。
     * @return 是否命中挂起请求（命中后 /ws 不再走监听任务）
     */
    fun completeByDevice(sn: String, msg: JSONObject): Boolean {
        val p = bySn[sn] ?: return false
        val replyCmd = msg.optString("cmd").trim()
        if (!isReplyFor(p.expectCmd, replyCmd)) return false
        bySn.remove(sn, p)
        byId.remove(p.fromId)
        return p.deferred.complete(msg)
    }

    private fun isReplyFor(expectCmd: String, replyCmd: String): Boolean {
        if (expectCmd.isBlank()) return true                        // 指令未带 cmd：有挂起即当回执
        if (replyCmd.equals(expectCmd + "Ret", ignoreCase = true)) return true
        if (replyCmd.startsWith(expectCmd, ignoreCase = true)) return true
        return REPLY_SUFFIXES.any { replyCmd.endsWith(it, ignoreCase = true) }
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

    /** 90s 无 ping 视为掉线（ws-proxy pingTimeout） */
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
        byId.values.forEach { it.deferred.cancel() }
        byId.clear()
        bySn.clear()
        sessions.clear()
    }
}
