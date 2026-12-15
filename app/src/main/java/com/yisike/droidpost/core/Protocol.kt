package com.yisike.droidpost.core

import org.json.JSONObject
import java.net.Inet4Address
import java.net.NetworkInterface
import java.security.MessageDigest

object Codes {
    const val OK = 0
    const val MISSING_PARAM = -1
    const val NOT_CONNECTED = -2
    const val TIMEOUT = -3
    const val INTERNAL_ERROR = -500
}

/** 文档第 6 节：设备上报端点 -> 记录类型（与 http-web 的 limitRecords 分类一致） */
val REPORT_ENDPOINTS: List<Pair<String, String>> = listOf(
    "/api/v1/record/face" to "face",
    "/api/v1/stranger" to "stranger",
    "/api/v1/recordvisit" to "visit",
    "/api/v1/recognition" to "recognition",
    "/api/v1/updateEnrollResult" to "enroll",
    "/api/v1/addFace" to "addFace",
    "/api/v1/verify_user" to "verify",
    "/api/v1/user/inf_photo" to "userUpdate",
    "/api/v1/uploadFaceInfo" to "uploadFace",
    "/api/v1/verify_password" to "passwordVerify",
    "/api/v1/location" to "location",
    "/api/v1/doorbell_press" to "doorbell",
    "/web_qrcode_url" to "webQrcode",
    "/api/v1/qrcode_recognition" to "qrcode",
    "/client_write_record" to "clientRecord"
)

const val RESPONSE_TIMEOUT_MS = 30_000L
const val PING_TIMEOUT_MS = 90_000L
const val MAX_RECORDS = 1000

/** 管理/桥接接口统一返回 code/msg/data；设备上报端点走 Result/Msg/Content 模板 */
fun err(code: Int, msg: String): String =
    JSONObject().put("code", code).put("msg", msg).toString()

fun ok(data: JSONObject? = null, msg: String = "ok"): String =
    JSONObject().put("code", Codes.OK).put("msg", msg)
        .put("data", data ?: JSONObject()).toString()

fun localIp(): String = try {
    NetworkInterface.getNetworkInterfaces().toList()
        .flatMap { it.inetAddresses.toList() }
        .firstOrNull { !it.isLoopbackAddress && it is Inet4Address }
        ?.hostAddress ?: "0.0.0.0"
} catch (e: Exception) {
    "0.0.0.0"
}

/**
 * 记录的设备号以上报报文里的 sn 为准：现场固件常不带 iot_sn 头，只在报文里带 sn。
 * 报文没有时才回退到头部，两者都取不到就留空，不要把 "null" 字面量当设备号。
 */
fun deviceSnOf(payload: String, headerSn: String? = null): String {
    val fromBody = try {
        JSONObject(payload).optString("sn").trim()
    } catch (e: Exception) {
        ""
    }
    val fromHeader = headerSn?.trim().orEmpty()
    return listOf(fromBody, fromHeader)
        .firstOrNull { it.isNotEmpty() && !it.equals("null", ignoreCase = true) }
        ?: ""
}

/** 文档 13：sha1(sort(iot_sn, token, iot_timestamp, iot_nonce) 拼接) */
fun verifySignature(sn: String?, ts: String?, nonce: String?, sig: String?, token: String): Boolean {
    val a = sn ?: return false
    val b = ts ?: return false
    val c = nonce ?: return false
    val d = sig ?: return false
    if (a.isBlank() || b.isBlank() || c.isBlank() || d.isBlank()) return false
    val raw = listOf(a, token, b, c).sorted().joinToString("")
    return sha1(raw).equals(d, ignoreCase = true)
}

private fun sha1(s: String): String =
    MessageDigest.getInstance("SHA-1")
        .digest(s.toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it.toInt() and 0xFF) }

/** 设备固件对 Result/Msg/Content 敏感，默认值可被 /api/templates 覆盖，勿硬编码在业务代码里 */
fun defaultTemplate(endpoint: String): String = when (endpoint) {
    "/api/v1/recognition", "/api/v1/addFace", "/api/v1/verify_user",
    "/api/v1/qrcode_recognition", "/api/v1/verify_password" ->
        """{"Result":0,"Msg":"ok","Content":{"allow":true}}"""
    "/web_qrcode_url" -> """{"Result":0,"Msg":"ok","Content":{"url":""}}"""
    else -> """{"Result":0,"Msg":"ok","Content":{}}"""
}
