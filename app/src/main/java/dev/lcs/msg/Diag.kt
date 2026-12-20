package dev.lcs.msg

import android.content.Context
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 轻量诊断日志。
 *
 * 普通 App 读不到 logcat（需要 READ_LOGS 系统权限），所以关键链路自己记一份，
 * 由用户手动导出成文件，方便定位「消息为什么没到」这类问题。
 */
object Diag {
    private const val MAX = 1500
    private val buf = ArrayDeque<String>(MAX)
    private val fmt = SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US)

    @Synchronized
    fun log(tag: String, msg: String) {
        buf.addLast("${fmt.format(Date())} $tag: $msg")
        while (buf.size > MAX) buf.removeFirst()
    }

    @Synchronized
    fun dump(): String = buf.joinToString("\n")

    /** 写到应用外部私有目录，返回文件路径。 */
    fun export(ctx: Context): File {
        val dir = File(ctx.getExternalFilesDir(null), "diag")
        dir.mkdirs()
        val f = File(dir, "relay-diag-${System.currentTimeMillis()}.txt")
        f.writeText(
            buildString {
                appendLine("=== Relay 诊断日志 ===")
                appendLine("设备: ${android.os.Build.MODEL} / Android ${android.os.Build.VERSION.RELEASE}")
                appendLine("包名: ${ctx.packageName}")
                appendLine("时间: ${fmt.format(Date())}")
                appendLine("=== 事件 ===")
                appendLine(dump())
            }
        )
        return f
    }
}
