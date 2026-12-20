package dev.lcs.msg.net

/**
 * 中继实例配置。
 *
 * 稳定性来自「双方用同一个实例」，所以这里只维护**一个**地址，不做自动轮换——
 * 轮换会让发送方和接收方落在不同实例上，消息互相看不见。
 *
 * 改地址时请双方一起改，否则会失联。
 */
object NtfyConfig {
    @Volatile
    var instance: String = NtfyClient.DEFAULT_INSTANCE

    /** 规整成无尾斜杠的 https 地址；不合法返回 null。 */
    fun normalize(raw: String): String? {
        val t = raw.trim().trimEnd('/')
        if (t.isEmpty()) return null
        val withScheme = if (t.startsWith("http://") || t.startsWith("https://")) t else "https://$t"
        return if (withScheme.length > 8) withScheme else null
    }
}
