package dev.lcs.msg.data

import java.io.File
import java.io.RandomAccessFile

/**
 * 安全删除：删除前先用零覆写文件内容，最后尽力让闪存控制器回收。
 *
 * 为什么需要：`File.delete()` 只摘掉目录项，数据块仍留在文件系统和 NAND 上，
 * 数据恢复工具在设备解锁 + root 的前提下可以把它们捞回来。覆写能显著降低这种残留。
 */
object SecureErase {
    private const val CHUNK = 64 * 1024

    /** 覆写并删除单个文件。返回是否已删掉。 */
    fun wipe(file: File): Boolean {
        runCatching {
            if (!file.isFile) return@runCatching
            val len = file.length()
            if (len <= 0L) return@runCatching
            RandomAccessFile(file, "rw").use { raf ->
                val zero = ByteArray(CHUNK)
                var left = len
                while (left > 0L) {
                    val n = if (left > CHUNK) CHUNK else left.toInt()
                    raf.write(zero, 0, n)
                    left -= n
                }
                raf.fd.sync()
            }
        }
        return runCatching { file.delete() }.getOrDefault(false)
    }

    /** 递归覆写并删除（目录或单个文件）。 */
    fun wipeTree(target: File) {
        if (target.isFile) {
            wipe(target)
            return
        }
        runCatching {
            target.listFiles()?.forEach { f ->
                if (f.isDirectory) wipeTree(f) else wipe(f)
            }
        }
        runCatching { target.delete() }
    }

    /** 尽力通知闪存控制器回收已删块；普通应用没有权限时会静默失败。 */
    fun fstrim(path: String) {
        runCatching {
            val p = ProcessBuilder("fstrim", "-v", path)
                .redirectErrorStream(true)
                .start()
            p.inputStream.use { it.readBytes() }
            p.waitFor()
        }
    }
}
