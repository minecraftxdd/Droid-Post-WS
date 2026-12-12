package com.yisike.droidpost.core

import android.content.Context

/**
 * 服务端运行状态的「单一事实来源」。
 *
 * 之前端口和状态都是写死的 8080 / "已监听"，一旦端口被占用，绑定失败被
 * catch 掉之后界面仍然显示成功，形成「假活」。这里统一记录真实端口、启动结果
 * 和失败原因：
 *  - 进程内：DeviceServer 写，/health 与 WS /events 的 hello 帧读；
 *  - 跨进程重建：落 SharedPreferences，MainActivity 与通知读取。
 */
object ServerStatus {

    /** 默认端口。设备端上报地址通常烧死 8080，因此必须优先尝试它。 */
    const val DEFAULT_PORT = 8080

    /**
     * 端口候选，按顺序退让：8080 优先，冲突时依次尝试 8081 / 8082 / 8888。
     * 不使用 port=0 随机端口 —— 设备端地址写死时随机端口等于设备全离线。
     */
    val PORT_CANDIDATES = intArrayOf(8080, 8081, 8082, 8888)

    private const val SP_NAME = "droid_post_server"
    private const val KEY_PORT = "port"
    private const val KEY_OK = "ok"
    private const val KEY_ERROR = "error"
    private const val KEY_TS = "ts"

    @Volatile
    var port: Int = DEFAULT_PORT

    @Volatile
    var ok: Boolean = false

    @Volatile
    var error: String? = null

    /** 最近一次 publish 的时间（启动成功/失败都算），供 /health 与管理页展示 */
    @Volatile
    var ts: Long = 0L

    data class Snapshot(val port: Int, val ok: Boolean, val error: String?, val ts: Long)

    /** 服务进程内 + 落盘同步更新；apply 在同一进程内内存立即可见。 */
    fun publish(context: Context, port: Int, ok: Boolean, error: String?) {
        this.port = port
        this.ok = ok
        this.error = error
        this.ts = System.currentTimeMillis()
        runCatching {
            context.applicationContext.getSharedPreferences(SP_NAME, Context.MODE_PRIVATE)
                .edit()
                .putInt(KEY_PORT, port)
                .putBoolean(KEY_OK, ok)
                .putString(KEY_ERROR, error)
                .putLong(KEY_TS, this.ts)
                .apply()
        }
    }

    /** Activity 用：进程被杀重建后仍能读到上一次的启动结果。 */
    fun load(context: Context): Snapshot = try {
        val sp = context.applicationContext.getSharedPreferences(SP_NAME, Context.MODE_PRIVATE)
        Snapshot(
            port = sp.getInt(KEY_PORT, DEFAULT_PORT),
            ok = sp.getBoolean(KEY_OK, false),
            error = sp.getString(KEY_ERROR, null),
            ts = sp.getLong(KEY_TS, 0L)
        )
    } catch (e: Exception) {
        Snapshot(DEFAULT_PORT, false, null, 0L)
    }
}
