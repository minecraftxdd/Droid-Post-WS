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

    /** 一个挂起的 HTTP 下发请求；to 主关联与 SN 兜底共用同一份 deferred */
    private class Pending(
        val deferred: CompletableDeferred<JSONObject>,
        val fromId: String,
        val sn: String,
        val expectCmd: String
    )

    private val sessions = ConcurrentHashMap<String, Session>()
    /** 消息ID(下发帧 from) → 挂起请求：设备回执把该 ID 放进 to（或旧协议 from）时精确配对 */
    private val byId = ConcurrentHashMap<String, Pending>()
    /** SN → 该设备所有挂起请求（列表，不再单槽覆盖）：固件未回传消息 ID 时按 SN + cmd 兜底 */
    private val bySn = ConcurrentHashMap<String, CopyOnWriteArrayList<Pending>>()
    /** 已消费的回执消息 ID → 完成时间：设备重复回执同一 ID 时直接吞掉，杜绝二次分发 */
    private val consumedFrom = ConcurrentHashMap<String, Long>()
    private val tasks = ConcurrentHashMap<String, ListenTask>()
    private var sweepJob: Job? = null

    /**
     * 后台自动生成的**随机消息 ID**，格式 Message + 12 位随机十六进制串。
     * 不能用递增序号：服务重启后从 1 重新计数，设备侧按消息 ID 去重会把新指令
     * 当成重复消息丢弃，表现为「设备收不到消息」。随机值保证每次下发都是新消息。
     * 配对机制不变：服务端把该 ID 放进 from，设备回执时放进 to，按 ID 精确找到挂起的 HTTP 请求。
     */
    private fun nextFromId(): String =
        FROM_ID_PREFIX + java.util.UUID.randomUUID().toString().replace("-", "").take(12)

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
     * from 由服务端自己生成并维护映射；设备回执时把该消息 ID 放进 **to** 字段
     * （ws-proxy: `pendingMessages.has(message.to)`），服务端据此精确完成 HTTP 响应。
     * 兼容旧模拟端把 ID 回传到 from 的写法；两者都没有时才按 SN + cmd 兜底。
     */
    suspend fun send(sn: String, body: JSONObject): SendResult {
        val session = sessions[sn] ?: return SendResult.NotConnected
        val id = nextFromId()
        val deferred = CompletableDeferred<JSONObject>()
        val payload = devicePayload(body)
        val expectCmd = payload.optString("cmd").trim()
        val p = Pending(deferred, id, sn, expectCmd)
        byId[id] = p
        bySn.computeIfAbsent(sn) { CopyOnWriteArrayList<Pending>() }.add(p)

        val frame = JSONObject()
            .put("cmd", "to_device")
            .put("from", id)
            .put("extra", "")
            .put("to", sn)
            .put("data", payload)
            .toString()
        logBridge("send", sn, id, frame)

        return try {
            // 整条链路只在这里向设备发一帧；不要在任何回执分支里再 send 业务帧
            session.ws.send(Frame.Text(frame))
            val reply = withTimeoutOrNull(RESPONSE_TIMEOUT_MS) { deferred.await() }
            if (reply == null) {
                logBridge("timeout", sn, id, "30s 内未收到匹配回执，检查设备是否把消息 ID 回传到 to")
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
     * 组装下发给设备的 data。参考 ws-proxy：HTTP body 为 `{cmd, data}` 时
     * 摊平为 `{cmd, ...data}`；当前网页直接传 `{cmd, ...}` 时原样转发。
     */
    private fun devicePayload(body: JSONObject): JSONObject {
        val cmd = body.optString("cmd").trim()
        val nested = body.optJSONObject("data")
        if (cmd.isEmpty() || nested == null) return body
        val out = JSONObject().put("cmd", cmd)
        val keys = nested.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            out.put(k, nested.get(k))
        }
        return out
    }

    /**
     * 【主关联】按 ws-proxy 逻辑用设备回执的 `to` 配对下发时的 `from` 消息 ID：
     *   下发 {"cmd":"to_device","from":"<ID>","to":"<sn>",...}
     *   回执 {"cmd":"setDoorRet","to":"<ID>",...}
     * 兼容旧 / 模拟设备把 ID 放在 from 或 data.to / data.from 的写法。
     *
     * 命中即吞掉该帧（即使 deferred 已完成，重复回执也不再进入 cmd 分发 /
     * 监听任务），避免设备收到多余指令或网页拿到重复响应。
     *
     * @return 是否已消费该帧
     */
    fun resolveByFrom(msg: JSONObject): Boolean {
        val ids = extractReplyIds(msg)
        if (ids.isEmpty()) return false
        for (id in ids) {
            if (consumedFrom.containsKey(id)) {
                logBridge("duplicate", "", id, "重复回执帧，已忽略，不再自动回复")
                return true
            }
        }
        var p: Pending? = null
        var matched = ""
        for (id in ids) {
            val hit = byId[id] ?: continue
            p = hit
            matched = id
            break
        }
        val pending = p ?: run {
            // 只有看起来像本服务下发的消息 ID 才记诊断，避免设备主动上报刷屏
            if (ids.any { it.startsWith(FROM_ID_PREFIX) }) {
                logBridge(
                    "unknown-id", "", ids.first(),
                    "回执 ID 无对应挂起请求，cmd=" + msg.optString("cmd") + ", ids=" + ids.joinToString(",")
                )
            }
            return false
        }
        consumedFrom[matched] = System.currentTimeMillis()
        byId.remove(matched, pending)
        bySn[pending.sn]?.let { list ->
            list.remove(pending)
            if (list.isEmpty()) bySn.remove(pending.sn, list)
        }
        val reply = if (msg.optString("cmd") == "response") {
            msg.optJSONObject("data") ?: msg
        } else {
            msg
        }
        val done = pending.deferred.complete(reply)
        logBridge("reply", pending.sn, matched, "cmd=" + msg.optString("cmd") + ", consumed=" + done)
        return true
    }

    /**
     * 提取回执里可用于配对的消息 ID，顺序即优先级：
     * 顶层 to（ws-proxy 主协议）> 顶层 from（兼容旧模拟端）> data.to > data.from。
     */
    private fun extractReplyIds(msg: JSONObject): List<String> {
        val ids = LinkedHashSet<String>()
        fun add(raw: String?) {
            val v = raw?.trim().orEmpty()
            if (v.isNotEmpty() && !v.equals("null", ignoreCase = true)) ids.add(v)
        }
        add(msg.optString("to"))
        add(msg.optString("from"))
        val data = msg.optJSONObject("data")
        if (data != null) {
            add(data.optString("to"))
            add(data.optString("from"))
        } else {
            val raw = msg.optString("data")
            if (raw.isNotBlank()) {
                val parsed = runCatching { JSONObject(raw) }.getOrNull()
                if (parsed != null) {
                    add(parsed.optString("to"))
                    add(parsed.optString("from"))
                }
            }
        }
        return ids.toList()
    }

    /** 兼容：老协议 response 帧未命中主关联时按 from / to 再兜一次（正常由 resolveByFrom 覆盖） */
    fun onResponse(id: String?, data: JSONObject?) {
        if (id.isNullOrBlank()) return
        val p = byId.remove(id) ?: return
        bySn[p.sn]?.let { list ->
            list.remove(p)
            if (list.isEmpty()) bySn.remove(p.sn, list)
        }
        p.deferred.complete(data ?: JSONObject())
        consumedFrom[id] = System.currentTimeMillis()
        logBridge("reply", p.sn, id, "cmd=response（老协议）")
    }

    /**
     * 【兜底】固件确实没回传消息 ID 时，按设备 SN + cmd 相关性关联回执，整帧送回网页。
     * 同一 SN 可能有多个挂起请求，从列表里挑 cmd 匹配的第一个，且只完成一次。
     * @return 是否命中挂起请求（命中后 /ws 不再走监听任务）
     */
    fun completeByDevice(sn: String, msg: JSONObject): Boolean {
        val list = bySn[sn] ?: return false
        // 有些固件把回执 cmd 放在 data.cmd，而顶层 cmd 固定是 to_device
        val replyCmds = buildList {
            add(msg.optString("cmd").trim())
            msg.optJSONObject("data")?.optString("cmd")?.trim()?.let { add(it) }
        }.filter { it.isNotEmpty() }
        if (replyCmds.isEmpty()) return false
        val p = list.firstOrNull { pending ->
            replyCmds.any { isReplyFor(pending.expectCmd, it) }
        } ?: return false
        list.remove(p)
        if (list.isEmpty()) bySn.remove(sn, list)
        byId.remove(p.fromId, p)
        consumedFrom[p.fromId] = System.currentTimeMillis()
        val done = p.deferred.complete(msg)
        logBridge("reply-sn", sn, p.fromId, "cmd=${replyCmds.first()}（按 SN+cmd 兜底）, consumed=$done")
        return true
    }

    /** 「下发 cmd 本身或已知回执后缀」，避免把设备主动上报误吞成回执 */
    private fun isReplyFor(expectCmd: String, replyCmd: String): Boolean {
        if (expectCmd.isBlank() || replyCmd.isBlank()) return false
        if (replyCmd.equals(expectCmd, ignoreCase = true)) return true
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

    /** 桥接诊断：伪装成控制台 log 事件推给管理页，真机可直接看出回执 ID 是否配对成功 */
    private fun logBridge(phase: String, sn: String, id: String, detail: String) {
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
                    .put("from", id)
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
                // 清掉 60s 前的已消费消息 ID，避免无限增长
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
        /** 下发消息 ID 前缀（from），设备回执应放进 to */
        private const val FROM_ID_PREFIX = "Message"
        /** 已知的回执命名后缀，用于与 uploadXxx / reportXxx 等主动上报区分 */
        private val REPLY_SUFFIXES = listOf("Ret", "Ack", "Result", "Response", "Rsp")
    }
}
