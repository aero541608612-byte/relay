package dev.lcs.msg.crypto

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import java.security.MessageDigest

/**
 * 防重打包：校验 APK 签名证书摘要是否与发布证书一致。
 * 攻击者改了代码重新签名后，摘要必然不同，此处直接拒绝启动。
 */
object Integrity {

    /** 发布证书 SHA-256（冒号分隔大写十六进制），构建时由 keystore 导出。 */
    private const val EXPECTED =
        "7E:E0:B4:32:35:28:E8:7B:19:34:62:77:5E:A3:83:13:8C:B8:B3:CD:6C:C3:15:4B:61:8E:3D:FD:F6:46:7E:00"

    fun check(ctx: Context): Boolean {
        if (EXPECTED.startsWith("REPLACE_")) return true   // 占位符：尚未配置发布证书
        return runCatching {
            val pm = ctx.packageManager
            val info = if (Build.VERSION.SDK_INT >= 28) {
                pm.getPackageInfo(ctx.packageName, PackageManager.GET_SIGNING_CERTIFICATES)
            } else {
                @Suppress("DEPRECATION")
                pm.getPackageInfo(ctx.packageName, PackageManager.GET_SIGNATURES)
            }
            val certs = if (Build.VERSION.SDK_INT >= 28) {
                info.signingInfo?.apkContentsSigners
            } else {
                @Suppress("DEPRECATION")
                info.signatures
            } ?: return false
            if (certs.isEmpty()) return false

            val md = MessageDigest.getInstance("SHA-256")
            val d = md.digest(certs[0].toByteArray())
            val actual = d.joinToString(":") { String.format("%02X", it) }
            actual.equals(EXPECTED, ignoreCase = true)
        }.getOrDefault(false)
    }
}
