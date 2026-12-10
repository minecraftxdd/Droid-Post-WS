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
 *  - 下次打开 App 会在首页直接显示堆栈；
 *  - 服务起来后可用 GET /api/crashlog 在浏览器里取到同样内容。
 * 写完仍交给系统默认 handler 处理，不改变正常崩溃行为。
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
            if (previous != null) {
                previous.uncaughtException(thread, error)
            } else {
                kotlin.system.exitProcess(1)
            }
        }
    }

    companion object {
        const val CRASH_FILE = "crash.txt"
        private const val TAG = "DroidPost"
    }
}
