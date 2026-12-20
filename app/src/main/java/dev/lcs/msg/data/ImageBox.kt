package dev.lcs.msg.data

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * 图片载荷：压缩 → 加密 → 交给附件通道。
 *
 * 加密用一次性的随机 AES-256-GCM 密钥，密钥与 IV 随消息本体走 Signal 通道分发，
 * 因此 url 公开也不影响机密性。
 */
object ImageBox {

    /** 单张上限，留出 ntfy 附件的余量。 */
    const val MAX_BYTES = 400 * 1024

    private const val LONG_EDGE = 800
    private const val QUALITY = 68
    private const val IV_LEN = 12
    private const val TAG_BITS = 128

    data class Sealed(val cipher: ByteArray, val keyB64: String, val ivB64: String)

    /** 压缩到不超过 [MAX_BYTES]，返回 JPEG 字节；返回 null 表示压不下去。 */
    fun compress(raw: ByteArray): ByteArray? {
        val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(raw, 0, raw.size, opts)
        if (opts.outWidth <= 0 || opts.outHeight <= 0) return null

        var sample = 1
        var edge = maxOf(opts.outWidth, opts.outHeight)
        while (edge / sample > LONG_EDGE * 2) sample *= 2

        val decodeOpts = BitmapFactory.Options().apply { inSampleSize = sample }
        var bmp = BitmapFactory.decodeByteArray(raw, 0, raw.size, decodeOpts) ?: return null

        val longEdge = maxOf(bmp.width, bmp.height)
        if (longEdge > LONG_EDGE) {
            val scale = LONG_EDGE.toFloat() / longEdge
            val w = (bmp.width * scale).toInt().coerceAtLeast(1)
            val h = (bmp.height * scale).toInt().coerceAtLeast(1)
            val scaled = Bitmap.createScaledBitmap(bmp, w, h, true)
            if (scaled !== bmp) bmp.recycle()
            bmp = scaled
        }

        // 先用 WebP：同画质通常比 JPEG 小 25–35%，接收端 Android 原生能解
        var q = QUALITY
        while (q >= 20) {
            val out = ByteArrayOutputStream()
            runCatching { bmp.compress(Bitmap.CompressFormat.WEBP_LOSSY, q, out) }
            val bytes = out.toByteArray()
            if (bytes.isNotEmpty() && bytes.size <= MAX_BYTES) {
                bmp.recycle()
                return bytes
            }
            q -= 10
        }
        // WebP 不可用时退回 JPEG
        q = QUALITY
        while (q >= 20) {
            val out = ByteArrayOutputStream()
            bmp.compress(Bitmap.CompressFormat.JPEG, q, out)
            val bytes = out.toByteArray()
            if (bytes.size <= MAX_BYTES) {
                bmp.recycle()
                return bytes
            }
            q -= 10
        }
        bmp.recycle()
        return null
    }

    fun seal(jpeg: ByteArray): Sealed? = try {
        val key = ByteArray(32).also { SecureRandom().nextBytes(it) }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"))
        val iv = cipher.iv
        val ct = cipher.doFinal(jpeg)
        Sealed(ct, b64(key), b64(iv))
    } catch (e: Exception) {
        null
    }

    fun open(cipherBytes: ByteArray, keyB64: String, ivB64: String): ByteArray? = try {
        val key = b64d(keyB64)
        val iv = b64d(ivB64)
        require(iv.size == IV_LEN)
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(TAG_BITS, iv))
        c.doFinal(cipherBytes)
    } catch (e: Exception) {
        null
    }

    /** 把图片附件信息编码进消息载荷。 */
    fun encode(url: String, keyB64: String, ivB64: String, size: Int): JSONObject = JSONObject()
        .put("u", url).put("k", keyB64).put("i", ivB64).put("s", size)

    private fun b64(b: ByteArray) = android.util.Base64.encodeToString(b, android.util.Base64.NO_WRAP)
    private fun b64d(s: String) = android.util.Base64.decode(s, android.util.Base64.NO_WRAP)
}
