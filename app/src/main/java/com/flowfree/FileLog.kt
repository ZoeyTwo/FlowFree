package com.flowfree

import android.content.Context
import android.os.Environment
import java.io.File
import java.io.PrintWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 日志双写：
 *  1. 应用私有目录 files/flowfree_log.txt —— 永远可写（分区存储下 /sdcard 直写会被拒）
 *  2. 公共下载目录 Download/flowfree_log.txt —— 通过 MediaStore/legacy 路径尽力写
 * 拷回电脑任选其一：私有目录可用 adb pull，或车机文件管理器直接看 files 目录。
 */
object FileLog {
    private const val NAME = "flowfree_log.txt"
    private var privateFile: File? = null
    private var publicWriter: PrintWriter? = null
    private val ts = SimpleDateFormat("MM-dd HH:mm:ss", Locale.US)

    @Synchronized
    fun sessionStart(context: Context) {
        try {
            val f = File(context.filesDir, NAME)
            privateFile = f
            PrintWriter(java.io.FileWriter(f, true), true).use { } // no-op touch
        } catch (_: Exception) {
        }
        try {
            val dir = File(Environment.getExternalStoragePublicDirectory(
                Environment.DIRECTORY_DOWNLOADS).absolutePath)
            if (!dir.exists()) dir.mkdirs()
            val f = File(dir, NAME)
            publicWriter = PrintWriter(java.io.FileWriter(f, true), true)
            publicWriter?.println("\n===== FlowFree session ${ts.format(Date())} =====")
        } catch (_: Exception) {
            publicWriter = null   // 分区存储下允许失败，私有目录兜底
        }
    }

    private fun appendPrivate(line: String) {
        try {
            privateFile?.appendText(line + "\n")
        } catch (_: Exception) {
        }
    }

    @Synchronized
    fun i(tag: String, msg: String) {
        android.util.Log.i(tag, msg)
        val l = "${ts.format(Date())} I/$tag: $msg"
        appendPrivate(l)
        publicWriter?.println(l)
    }

    @Synchronized
    fun w(tag: String, msg: String) {
        android.util.Log.w(tag, msg)
        val l = "${ts.format(Date())} W/$tag: $msg"
        appendPrivate(l)
        publicWriter?.println(l)
    }

    @Synchronized
    fun e(tag: String, msg: String, tr: Throwable? = null) {
        android.util.Log.e(tag, msg, tr)
        val l = "${ts.format(Date())} E/$tag: $msg" +
            (tr?.let { "\n${android.util.Log.getStackTraceString(it)}" } ?: "")
        appendPrivate(l)
        publicWriter?.println(l)
        publicWriter?.flush()
    }

    @Synchronized
    fun flush() {
        publicWriter?.flush()
    }

    fun publicLogFile(): File? =
        File(Environment.getExternalStoragePublicDirectory(
            Environment.DIRECTORY_DOWNLOADS), NAME).takeIf { it.exists() }

    fun privateLogFile(): File? = privateFile?.takeIf { it.exists() }

    /** 任何未捕获异常/崩溃也落到日志文件 */
    fun installCrashHook() {
        val prev = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { t, e ->
            runCatching { e("Crash", "uncaught on ${t.name}", e) }
            runCatching { prev?.uncaughtException(t, e) }
        }
    }
}
