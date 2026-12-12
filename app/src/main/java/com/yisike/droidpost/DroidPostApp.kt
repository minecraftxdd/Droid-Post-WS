package com.yisike.droidpost

import android.app.Application
import android.os.Build
import android.util.Log
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter

/**
 * 全局崩溃兜底：把未捕获异常的完整堆栈写到 filesDir/crash.txt。
 *
 * 真机联调时手机往往没连 adb，闪退后无法取 logcat。这里落盘后：
 *  - 下次打开 App 会在启动页的「查看崩溃日志」或「我的 → 本机信息」显示堆栈；
 *  - 服务起来后可用 GET /api/crashlog 在浏览器里取到同样内容。
 * 写完仍交给系统默认 handler 处理，不改变正常崩溃行为。
 * 唯一例外：明确的端口占用异常只留堆栈、不杀进程，让服务端自动换端口能跑完。
 */
class DroidPostApp : Application() {

    override fun onCreate() {
        super.onCreate()
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            runCatching {
                val sw = StringWriter()
                error.printStackTrace(PrintWriter(sw))
                val text = buildString {
                    append("Android ").append(Build.VERSION.RELEASE)
                    append(" / API ").append(Build.VERSION.SDK_INT)
                    append(" / ").append(Build.MANUFACTURER).append(' ')
                    append(Build.MODEL).append('\n')
                    append("thread: ").append(thread.name).append('\n')
                    append("time: ").append(System.currentTimeMillis()).append('\n')
                    append(sw.toString())
                }
                File(filesDir, CRASH_FILE).writeText(text)
                Log.e(TAG, "crash saved to $CRASH_FILE\n$text")
            }
            if (isPortConflict(error)) {
                // 端口冲突是可恢复错误。Ktor CIO 引擎协程 bind 失败会把异常抛到这里，
                // 若交系统默认 handler 杀进程，START_STICKY 重建后又撞同一端口，
                // 会陷入「重启 → 失败」死循环。DeviceServer 已用 java.net 预探测
                // 规避该路径，这里只作兜底。
                Log.w(TAG, "port conflict swallowed, service keeps retrying: ${error.message}")
            } else if (previous != null) {
                previous.uncaughtException(thread, error)
            } else {
                kotlin.system.exitProcess(1)
            }
        }
    }

    /** 只放行明确的端口占用异常，其余仍按正常崩溃处理 */
    private fun isPortConflict(error: Throwable): Boolean {
        var cause: Throwable? = error
        var depth = 0
        while (cause != null && depth++ < 8) {
            if (cause is java.net.BindException) return true
            val m = cause.message
            if (m != null && (m.contains("Address already in use", ignoreCase = true) ||
                              m.contains("EADDRINUSE", ignoreCase = true))) return true
            cause = cause.cause
        }
        return false
    }

    companion object {
        const val CRASH_FILE = "crash.txt"
        private const val TAG = "DroidPost"
    }
}
