package dev.lcs.msg.crypto

import java.io.File

/**
 * 运行环境体检。
 *
 * 注意：这不是防护，只是把「当前设备处于什么状态」如实告知用户。
 * 设备被 root / bootloader 解锁后，本机攻击者可以 hook 进程、dump 内存，
 * 任何纯软件加密都无法阻止——把状态显示出来，比假装安全更有用。
 */
object EnvCheck {

    data class Status(
        val rooted: Boolean,
        val blUnlocked: Boolean,
        val debuggerAttached: Boolean,
        val emulator: Boolean,
    ) {
        val risky: Boolean get() = rooted || blUnlocked || debuggerAttached || emulator

        fun summary(): String {
            val parts = ArrayList<String>()
            if (rooted) parts.add("设备已 root")
            if (blUnlocked) parts.add("bootloader 已解锁")
            if (debuggerAttached) parts.add("检测到调试器")
            if (emulator) parts.add("运行于模拟器")
            return parts.joinToString(" · ")
        }
    }

    fun inspect(): Status = Status(
        rooted = hasSu() || testKeys(),
        blUnlocked = blUnlocked(),
        debuggerAttached = tracerPid(),
        emulator = isEmulator(),
    )

    private fun prop(key: String): String = try {
        val cls = Class.forName("android.os.SystemProperties")
        val get = cls.getMethod("get", String::class.java)
        (get.invoke(null, key) as? String).orEmpty()
    } catch (e: Throwable) {
        ""
    }

    private fun hasSu(): Boolean {
        val paths = arrayOf(
            "/system/bin/su", "/system/xbin/su", "/sbin/su",
            "/system/app/Superuser.apk", "/data/local/su",
            "/data/local/bin/su", "/data/local/xbin/su",
        )
        if (paths.any { File(it).exists() }) return true
        // Magisk / KernelSU 的常见落点（普通 App 往往无权限访问，属尽力而为）
        val traces = arrayOf(
            "/sbin/magisk", "/data/adb/magisk", "/data/adb/ksu",
            "/data/adb/ksud", "/data/adb/modules", "/debug_ramdisk/su",
        )
        return traces.any { File(it).exists() }
    }

    private fun testKeys(): Boolean = prop("ro.build.tags").contains("test-keys")

    /**
     * 只在 verifiedbootstate 明确非 green（orange/red）时才判定为已解锁。
     * 读不到就不报——宁可漏报，也不要对着已锁定的设备喊"你被解锁了"。
     */
    private fun blUnlocked(): Boolean {
        val state = prop("ro.boot.verifiedbootstate")
        if (state.isEmpty()) return false
        return !state.equals("green", true)
    }

    private fun tracerPid(): Boolean = try {
        File("/proc/self/status").readLines()
            .firstOrNull { it.startsWith("TracerPid:") }
            ?.substringAfter("TracerPid:")?.trim()?.toIntOrNull()?.let { it != 0 } ?: false
    } catch (e: Throwable) {
        false
    }

    private fun isEmulator(): Boolean {
        val fp = prop("ro.build.fingerprint") + prop("ro.product.model") + prop("ro.hardware")
        return fp.contains("generic", true) || fp.contains("sdk", true) ||
            fp.contains("goldfish", true) || fp.contains("ranchu", true) ||
            prop("ro.kernel.qemu") == "1"
    }
}
