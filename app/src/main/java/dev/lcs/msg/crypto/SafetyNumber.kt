package dev.lcs.msg.crypto

import java.security.MessageDigest

/**
 * 会话安全码（fingerprint）。
 *
 * 由双方身份公钥按固定顺序拼接后做 SHA-512 派生出 60 位数字。
 * 双方算出的结果必然相同；若中间人插入了自己的公钥，两边算出的序列会不同。
 * 这是抵抗中间人的唯一有效手段——必须由用户通过线下渠道比对一次。
 */
object SafetyNumber {

    /** 60 位、12 组、每组 5 位，按 3 组一行输出便于朗读比对。 */
    fun of(ikA: ByteArray, ikB: ByteArray): String {
        val (x, y) = if (compareBytes(ikA, ikB) <= 0) ikA to ikB else ikB to ikA
        val md = MessageDigest.getInstance("SHA-512")
        md.update("lcs-sn|".toByteArray(Charsets.UTF_8))
        md.update(x)
        md.update(y)
        val h = md.digest()

        val sb = StringBuilder()
        for (i in 0 until 12) {
            var v = 0L
            for (k in 0 until 4) {
                v = v or ((h[i * 4 + k].toLong() and 0xFF) shl (8 * k))
            }
            val group = (v % 100000).toString().padStart(5, '0')
            if (i > 0) sb.append(if (i % 3 == 0) '\n' else ' ')
            sb.append(group)
        }
        return sb.toString()
    }

    private fun compareBytes(a: ByteArray, b: ByteArray): Int {
        val n = minOf(a.size, b.size)
        for (i in 0 until n) {
            val x = a[i].toInt() and 0xFF
            val y = b[i].toInt() and 0xFF
            if (x != y) return x - y
        }
        return a.size - b.size
    }
}
