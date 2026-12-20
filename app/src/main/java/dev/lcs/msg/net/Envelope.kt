package dev.lcs.msg.net

import org.json.JSONObject
import java.security.MessageDigest

/**
 * 线上信封。
 *
 * 只承载路由所必需的信息：
 *  - f: 发送者标签 = SHA-256("st|" + 身份公钥)[0..12]，接收方靠它定位会话；
 *       添加请求（k=r）没有 f，因为接收方此时还不认识发送者；
 *  - q: 会话内单调序号，驱动 ACK 与补发；
 *  - c/t: 密文与密文类型。
 *
 * 这里刻意不再携带发送者身份公钥：中继只能看到「某个随机信箱收到了数据」，
 * 无法得知发送者是谁。代价是首次通信必须双方先通过邀请串交换身份，
 * 未建档的来信会被直接丢弃。
 */
data class Envelope(
    val kind: Kind,
    val senderTag: String,
    val seq: Long,
    val ctType: Int,
    val ciphertext: String,
    val mid: String,
    /** 群消息专属：群标识。一对一消息为空。 */
    val gid: String = "",
) {
    enum class Kind { MSG, ACK, REQ, PING, RECALL, GROUP, ACCEPT }

    fun toJson(): String = JSONObject().apply {
        put("v", 1)
        put(
            "k",
            when (kind) {
                Kind.MSG -> "m"
                Kind.ACK -> "a"
                Kind.REQ -> "r"
                Kind.PING -> "p"
                Kind.RECALL -> "x"
                Kind.GROUP -> "g"
                Kind.ACCEPT -> "ac"
            }
        )
        put("f", senderTag)
        put("q", seq)
        put("t", ctType)
        put("c", ciphertext)
        put("m", mid)
        if (gid.isNotEmpty()) put("gid", gid)
    }.toString()

    companion object {
        fun tagOf(uidB64: String): String {
            val md = MessageDigest.getInstance("SHA-256")
            val h = md.digest(("st|" + uidB64).toByteArray(Charsets.UTF_8))
            return h.copyOfRange(0, 12).joinToString("") { String.format("%02x", it) }
        }

        fun parse(s: String): Envelope? = try {
            val o = JSONObject(s)
            Envelope(
                kind = when (o.optString("k")) {
                    "a" -> Kind.ACK
                    "r" -> Kind.REQ
                    "p" -> Kind.PING
                    "x" -> Kind.RECALL
                    "g" -> Kind.GROUP
                    "ac" -> Kind.ACCEPT
                    else -> Kind.MSG
                },
                senderTag = o.optString("f", ""),
                seq = o.optLong("q", 0),
                ctType = o.optInt("t", 1),
                ciphertext = o.optString("c", ""),
                mid = o.optString("m", ""),
            )
        } catch (e: Exception) {
            null
        }
    }
}
