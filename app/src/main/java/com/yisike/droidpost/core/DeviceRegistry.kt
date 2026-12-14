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
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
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

    /** 一个挂起的 HTTP 下发请求；from 主关联与 SN 兜底共用同一份 deferred */
    private class Pending(
        val deferred: CompletableDeferred<JSONObject>,
        val fromId: String,
        val sn: String,
        val expectCmd: String
    )

    private val sessions = ConcurrentHashMap<String, Session>()
    /** from(消息ID) → 挂起请求：设备回执原样带回 from 时精确配对 */
    private val byId = ConcurrentHashMap<String, Pending>()
    /** SN → 该设备所有挂起请求（列表，不再单槽覆盖）：固件未回传 from 时按 SN + cmd 兜底 */
    private val bySn = ConcurrentHashMap<String, CopyOnWriteArrayList<Pending>>()
    /** 已消费的回执 from → 完成时间：设备重复回执同一消息 ID 时直接吞掉，杜绝二次分发 */
    private val consumedFrom = ConcurrentHashMap<String, Long>()
    private val tasks = ConcurrentHashMap<String, ListenTask>()
    private var sweepJob: Job? = null

    /**
     * 后台自动生成的**随机消息 ID**，格式 Message + 12 位随机十六进制串。
     * 不能用递增序号：服务重启后从 1 重新计数，设备侧按消息 ID 去重会把新指令
     * 当成重复消息丢弃，表现为「设备收不到消息」。随机值保证每次下发都是新消息。
     * 配对机制不变：服务端把该 ID 放进 from，设备原样回传，按 from 精确找到挂起的 HTTP 请求。
     */
    private fun nextFromId(): String =
        "Message" + java.util.UUID.randomUUID().toString().replace("-", "").take(12)

    fun online(): Int = sessions.size
    fun devices(): List<String> = sessions.keys.toList()
    fun pendingCount(): Int = byId.size
    fun hasPending(sn: String?): Boolean = sn != null && (bySn[sn]?.isNotEmpty() == true)

    fun register(sn: String, ws: DefaultWebSocketServerSession) {
        sessions[sn] = Session(ws)
    }

    /** 只清理自己的连接：同 SN 重连时，旧连接关闭不能把新连接从表里删掉 */
    fun unregister(sn: String, ws: DefaultWebSocketServerSession) {
        val s = sessions[sn] ?: return
        if (s.ws === ws) sessions.remove(sn, s)
    }

    fun touch(sn: String) {
        sessions[sn]?.lastSeen?.set(System.currentTimeMillis())
    }

    /**
     * 下发指令并挂起等回执；未连接返回 -2，30s 无回执返回 -3。
     *
     * 下发的 to_device 帧严格按协议：cmd / from(消息ID) / extra / to / data。
     * from 由服务端自己生成并维护映射，设备不认识但会原样回传，
     * 因此收到带该 from 的任意 ws 帧即可完成 HTTP 响应（resolveByFrom）。
     * 仅当固件没回传 from 时，才按 SN + cmd 规则兜底（completeByDevice）。
     */
    suspend fun send(sn: String, body: JSONObject): SendResult {
        val session = sessions[sn] ?: return SendResult.NotConnected
        val id = nextFromId()
        val deferred = CompletableDeferred<JSONObject>()
        val expectCmd = body.optString("cmd").trim()
        val p = Pending(deferred, id, sn, expectCmd)
        byId[id] = p
        bySn.computeIfAbsent(sn) { CopyOnWriteArrayList<Pending>() }.add(p)

        val frame = JSONObject()
            .put("cmd", "to_device")
            .put("from", id)
            .put("extra", "")
            .put("to", sn)
            .put("data", body)
            .toString()
        logBridge("send", sn, id, frame)

        return try {
            // 整条链路只在这里向设备发一帧；不要在任何回执分支里再 send 业务帧
            session.ws.send(Frame.Text(frame))
            val reply = withTimeoutOrNull(RESPONSE_TIMEOUT_MS) { deferred.await() }
            if (reply == null) {
                logBridge("timeout", sn, id, "30s 内未收到匹配回执，检查设备回传的 from")
                SendResult.Timeout
            } else {
                SendResult.Ok(reply)
            }
        } finally {
            byId.remove(id, p)
            bySn[sn]?.let { list ->
                list.remove(p)
                if (list.isEmpty()) bySn.remove(sn, list)
            }
        }
    }

    /**
     * 【主关联】设备回执原样带回下发帧的 from，按 from 精确配对挂起的 HTTP 请求。
     * 与 cmd 无关：设备回 {"cmd":"setDoorRet","from":"<同一随机ID>",...} 也能命中，
     * 整帧就是回执，直接送回网页；老协议 {"cmd":"response","from":...,"data":{...}} 取 data。
     *
     * from 位置兼容：顶层 from > data.from（data 为对象或 JSON 字符串）。
     *
     * @return 是否已消费该帧。**命中即返回 true 吞掉帧**，即使 deferred 已完成
     *         （设备重复回执）也不再进入 cmd 分发 / 监听任务，杜绝二次自动回复。
     */
    fun resolveByFrom(msg: JSONObject): Boolean {
        val from = extractFrom(msg)
        if (from.isEmpty()) return false
        if (consumedFrom.containsKey(from)) {
            logBridge("duplicate", "", from, "重复回执帧，已忽略，不再自动回复")
            return true
        }
        val p = byId[from] ?: run {
            logBridge("unknown-from", "", from, "回执 from 无对应挂起请求，cmd=" + msg.optString("cmd"))
            return false
        }
        consumedFrom[from] = System.currentTimeMillis()
        byId.remove(from, p)
        bySn[p.sn]?.let { list ->
            list.remove(p)
            if (list.isEmpty()) bySn.remove(p.sn, list)
        }
        val reply = if (msg.optString("cmd") == "response") {
            msg.optJSONObject("data") ?: msg
        } else {
            msg
        }
        val done = p.deferred.complete(reply)
        logBridge("reply", p.sn, from, "cmd=" + msg.optString("cmd") + ", consumed=" + done)
        return true
    }

    /** 提取回执里的消息 ID，兼容固件把 from 塞进 data（对象或字符串化 JSON）的情况 */
    private fun extractFrom(msg: JSONObject): String {
        val top = msg.optString("from").trim()
        if (top.isNotEmpty() && !top.equals("null", ignoreCase = true)) return top
        val data = msg.optJSONObject("data")
        if (data != null) {
            val f = data.optString("from").trim()
            if (f.isNotEmpty() && !f.equals("null", ignoreCase = true)) return f
        } else {
            val raw = msg.optString("data")
            if (raw.isNotBlank()) {
                val f = runCatching { JSONObject(raw).optString("from").trim() }.getOrNull()
                if (!f.isNullOrEmpty() && !f.equals("null", ignoreCase = true)) return f
            }
        }
        return ""
    }

    /** 兼容：老协议 response 帧未带顶层 from 时按 from 再兜一次（正常由 resolveByFrom 覆盖） */
    fun onResponse(from: String?, data: JSONObject?) {
        if (from.isNullOrBlank()) return
        val p = byId.remove(from) ?: return
        bySn[p.sn]?.let { list ->
            list.remove(p)
            if (list.isEmpty()) bySn.remove(p.sn, list)
        }
        p.deferred.complete(data ?: JSONObject())
        consumedFrom[from] = System.currentTimeMillis()
        logBridge("reply", p.sn, from, "cmd=response（老协议）")
    }

    /**
     * 【兜底】固件确实没回传 from 时，按设备 SN + cmd 相关性关联回执，整帧送回网页。
     * 同一 SN 可能有多个挂起请求，从列表里挑 cmd 匹配的第一个，且只完成一次。
     * @return 是否命中挂起请求（命中后 /ws 不再走监听任务）
     */
    fun completeByDevice(sn: String, msg: JSONObject): Boolean {
        val list = bySn[sn] ?: return false
        val replyCmd = msg.optString("cmd").trim()
        val p = list.firstOrNull { isReplyFor(it.expectCmd, replyCmd) } ?: return false
        list.remove(p)
        if (list.isEmpty()) bySn.remove(sn, list)
        byId.remove(p.fromId, p)
        consumedFrom[p.fromId] = System.currentTimeMillis()
        val done = p.deferred.complete(msg)
        logBridge("reply-sn", sn, p.fromId, "cmd=$replyCmd（按 SN+cmd 兜底）, consumed=$done")
        return true
    }

    /** 收紧为「下发 cmd + 已知回执后缀」，避免把设备主动上报误吞成回执 */
    private fun isReplyFor(expectCmd: String, replyCmd: String): Boolean {
        if (expectCmd.isBlank() || replyCmd.isBlank()) return false
        return REPLY_SUFFIXES.any { replyCmd.equals(expectCmd + it, ignoreCase = true) }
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

    /** 桥接诊断：伪装成控制台 log 事件推给管理页，真机可直接看出 from 是否配对成功 */
    private fun logBridge(phase: String, sn: String, from: String, detail: String) {
        scope.launch {
            Events.broadcast(JSONObject()
                .put("type", "log")
                .put("dir", "bridge")
                .put("method", "WS")
                .put("path", "/ws · $phase")
                .put("ts", System.currentTimeMillis())
                .put("body", JSONObject()
                    .put("phase", phase)
                    .put("sn", sn)
                    .put("from", from)
                    .put("detail", detail).toString()))
        }
    }

    /** 90s 无 ping 视为掉线（ws-proxy pingTimeout） */
    fun startSweep() {
        sweepJob?.cancel()
        sweepJob = scope.launch {
            while (isActive) {
                delay(30_000)
                val now = System.currentTimeMillis()
                // 清掉 60s 前的已消费 from，避免无限增长
                for ((id, t) in consumedFrom) {
                    if (now - t > 60_000) consumedFrom.remove(id)
                }
                for ((sn, s) in sessions) {
                    if (now - s.lastSeen.get() > PING_TIMEOUT_MS) {
                        sessions.remove(sn, s)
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
        consumedFrom.clear()
        sessions.clear()
    }

    companion object {
        /** 已知的回执命名后缀，用于与 uploadXxx / reportXxx 等主动上报区分 */
        private val REPLY_SUFFIXES = listOf("Ret", "Ack", "Result", "Response", "Rsp")
    }
}
