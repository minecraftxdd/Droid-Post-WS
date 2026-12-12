package com.yisike.droidpost.core

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap

/**
 * 阶段 2/3 的轻量持久化：响应模板 + 设备 token 用 SharedPreferences，
 * 记录先用内存按类型限量（阶段 4 迁 Room，见文档 8 / 9.7）。
 */
class DeviceStore(context: Context) {

    private val sp = context.applicationContext.getSharedPreferences("droid_post", Context.MODE_PRIVATE)
    private val recordQueues = ConcurrentHashMap<String, ArrayDeque<String>>()

    // ---- 响应模板 ----
    fun template(endpoint: String): String =
        sp.getString("tpl:$endpoint", null) ?: defaultTemplate(endpoint)

    fun setTemplate(endpoint: String, body: String?) {
        val editor = sp.edit()
        if (body.isNullOrBlank()) editor.remove("tpl:$endpoint") else editor.putString("tpl:$endpoint", body)
        editor.apply()
    }

    fun templates(): JSONObject {
        val out = JSONObject()
        REPORT_ENDPOINTS.forEach { (path, _) -> out.put(path, template(path)) }
        return out
    }

    // ---- 设备 token（文档 13；未配 token 的设备放行）----
    fun tokenFor(sn: String): String? = sp.getString("token:$sn", null)

    fun setToken(sn: String, token: String?) {
        val editor = sp.edit()
        if (token.isNullOrBlank()) editor.remove("token:$sn") else editor.putString("token:$sn", token)
        editor.apply()
    }

    fun devices(): JSONObject {
        val out = JSONObject()
        for ((k, v) in sp.all) {
            if (k.startsWith("token:") && v is String) out.put(k.removePrefix("token:"), v)
        }
        return out
    }

    // ---- 记录（阶段 4 迁 Room 前，内存 + 每类最多 1000 条）----
    fun addRecord(type: String, sn: String?, payload: String) {
        val q = recordQueues.computeIfAbsent(type) { ArrayDeque() }
        val entry = JSONObject()
            .put("sn", sn ?: "")
            .put("ts", System.currentTimeMillis())
            .put("payload", payload)
            .toString()
        synchronized(q) {
            q.addLast(entry)
            while (q.size > MAX_RECORDS) q.removeFirst()
        }
    }

    fun records(type: String): JSONArray {
        val arr = JSONArray()
        val q = recordQueues[type] ?: return arr
        synchronized(q) { q.forEach { arr.put(it) } }
        return arr
    }

    /** 各类记录条数：管理页一次拉全，只返回数字不返回内容（未产生记录的类型也返回 0） */
    fun recordCounts(): JSONObject {
        val out = JSONObject()
        REPORT_ENDPOINTS.forEach { (_, type) ->
            val q = recordQueues[type]
            out.put(type, if (q == null) 0 else synchronized(q) { q.size })
        }
        return out
    }

    fun recordCount(): Int = recordQueues.values.sumOf { it.size }

    /** 清空某类记录（对齐 http-web 的 DELETE /api/records/:type） */
    fun clearRecords(type: String) {
        recordQueues[type]?.let { q -> synchronized(q) { q.clear() } }
    }

    /** 按时间戳删除单条（对齐 http-web 的 DELETE /api/records/:type/single） */
    fun removeRecord(type: String, ts: Long): Boolean {
        val q = recordQueues[type] ?: return false
        var removed = false
        synchronized(q) {
            val keep = ArrayDeque<String>()
            q.forEach { entry ->
                if (!removed && JSONObject(entry).optLong("ts") == ts) removed = true
                else keep.addLast(entry)
            }
            q.clear()
            q.addAll(keep)
        }
        return removed
    }
}
