package dev.lcs.msg.crypto

import org.signal.libsignal.protocol.ecc.ECKeyPair
import org.signal.libsignal.protocol.ecc.ECPublicKey
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * 密封箱：用接收方的身份公钥加密一段数据，只有持有对应私钥的一方解得开。
 *
 * 构造（ECIES）：
 *   临时 Curve25519 密钥对 eph
 *   shared = ECDH(eph.priv, recipient.pub)
 *   key    = HKDF-SHA256(shared, info="lcs-sealed")
 *   blob   = eph.pub(33B) ‖ iv(12B) ‖ AES-256-GCM(payload)
 *
 * 用途：添加联系人请求。中继只能看到密文，看不到发起者是谁、要加谁。
 * 这里只做「用标准原语组装」，不自创任何密码学算法。
 */
object Sealed {

    private const val INFO = "lcs-sealed"
    private const val PUB_LEN = 33
    private const val IV_LEN = 12
    private const val TAG_BITS = 128

    private fun hkdf(ikm: ByteArray, info: String, len: Int = 32): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(ByteArray(32), "HmacSHA256"))
        val prk = mac.doFinal(ikm)
        mac.init(SecretKeySpec(prk, "HmacSHA256"))
        mac.update(info.toByteArray(Charsets.UTF_8))
        mac.update(1)
        return mac.doFinal().copyOf(len)
    }

    /** 加密给某个身份公钥（base64）。返回 base64 信封。 */
    fun seal(recipientIkB64: String, plain: ByteArray): String? = try {
        val recipient = ECPublicKey(b64d(recipientIkB64))
        val eph = ECKeyPair.generate()
        val shared = eph.privateKey.calculateAgreement(recipient)
        val key = hkdf(shared, INFO)

        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"))
        val iv = cipher.iv
        val ct = cipher.doFinal(plain)

        val out = ByteArray(PUB_LEN + IV_LEN + ct.size)
        System.arraycopy(eph.publicKey.serialize(), 0, out, 0, PUB_LEN)
        System.arraycopy(iv, 0, out, PUB_LEN, IV_LEN)
        System.arraycopy(ct, 0, out, PUB_LEN + IV_LEN, ct.size)
        b64(out)
    } catch (e: Exception) {
        null
    }

    /** 用本机身份私钥解开。失败返回 null（密文损坏或不是给你的）。 */
    fun open(blobB64: String): ByteArray? = try {
        val blob = b64d(blobB64)
        require(blob.size > PUB_LEN + IV_LEN)
        val epk = ECPublicKey(blob.copyOfRange(0, PUB_LEN))
        val iv = blob.copyOfRange(PUB_LEN, PUB_LEN + IV_LEN)
        val ct = blob.copyOfRange(PUB_LEN + IV_LEN, blob.size)

        val me = dev.lcs.msg.crypto.IdentityState.current()
        val shared = me.keyPair.privateKey.calculateAgreement(epk)
        val key = hkdf(shared, INFO)

        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(TAG_BITS, iv))
        cipher.doFinal(ct)
    } catch (e: Exception) {
        null
    }
}
