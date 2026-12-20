package dev.lcs.msg.data

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * 本地字段级加密。
 *
 * 密钥由 AndroidKeyStore 生成并保管，进程内无法导出私钥材料；
 * 数据库里落盘的每一个用户字段都是 [12B IV][GCM 密文+Tag]。
 * 即便整个 /data/data 目录被拷走，没有该设备的 Keystore 也解不开。
 */
object FieldCrypto {

    private const val ALIAS = "lcs.master.v1"
    private const val ANDROID_KEYSTORE = "AndroidKeyStore"
    private const val TRANSFORM = "AES/GCM/NoPadding"
    private const val IV_LEN = 12
    private const val TAG_BITS = 128

    @Volatile
    private var cached: SecretKey? = null

    /** 密码派生的会话密钥：非空时优先于 KeyStore 密钥。 */
    @Volatile
    private var sessionKey: ByteArray? = null

    fun setSessionKey(k: ByteArray?) {
        sessionKey?.fill(0)
        sessionKey = k?.copyOf()
    }

    fun hasSessionKey(): Boolean = sessionKey != null

    /**
     * 彻底清理本地主密钥：删掉 KeyStore 别名 + 清内存缓存。
     * 这是「密钥清除」的核心——密文残块就算被恢复，没有密钥也解不开。
     */
    fun destroyKey() {
        runCatching {
            val ks = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
            if (ks.containsAlias(ALIAS)) ks.deleteEntry(ALIAS)
        }
        cached = null
        sessionKey?.fill(0)
        sessionKey = null
    }

    /** 取出当前会话密钥并清空（迁回 KeyStore 时用）。 */
    fun takeSessionKey(): ByteArray? {
        val k = sessionKey
        sessionKey = null
        return k
    }

    private fun key(): SecretKey {
        sessionKey?.let { return SecretKeySpec(it, "AES") }
        cached?.let { return it }
        synchronized(this) {
            cached?.let { return it }
            val ks = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
            val existing = (ks.getEntry(ALIAS, null) as? KeyStore.SecretKeyEntry)?.secretKey
            val k = existing ?: run {
                // StrongBox 在多数设备上不存在，setIsStrongBoxBacked 只是设标志，
                // 真正失败在 generateKey() —— 必须整体兜住再回退，否则直接崩。
                fun build(strongBox: Boolean) = KeyGenParameterSpec.Builder(
                    ALIAS,
                    KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
                )
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setKeySize(256)
                    .setRandomizedEncryptionRequired(true)
                    .apply { if (strongBox) runCatching { setIsStrongBoxBacked(true) } }
                    .build()

                val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
                val k2 = runCatching {
                    gen.init(build(true))
                    gen.generateKey()
                }.getOrElse {
                    android.util.Log.i("LCSCRYPT", "StrongBox 不可用，回退到 TEE")
                    // 失败时 alias 可能已被占用，先删掉再重建
                    runCatching { if (ks.containsAlias(ALIAS)) ks.deleteEntry(ALIAS) }
                    gen.init(build(false))
                    gen.generateKey()
                }
                k2
            }
            cached = k
            return k
        }
    }

    fun enc(plain: ByteArray): ByteArray {
        val c = Cipher.getInstance(TRANSFORM)
        c.init(Cipher.ENCRYPT_MODE, key())
        val iv = c.iv
        val ct = c.doFinal(plain)
        val out = ByteArray(iv.size + ct.size)
        System.arraycopy(iv, 0, out, 0, iv.size)
        System.arraycopy(ct, 0, out, iv.size, ct.size)
        return out
    }

    /** 解密。失败时抛出，调用方应使用 [decStr] / [decLong] 或自行 runCatching。 */
    fun dec(blob: ByteArray): ByteArray {
        require(blob.size > IV_LEN) { "blob too short" }
        val iv = blob.copyOfRange(0, IV_LEN)
        val ct = blob.copyOfRange(IV_LEN, blob.size)
        val c = Cipher.getInstance(TRANSFORM)
        c.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(TAG_BITS, iv))
        return c.doFinal(ct)
    }

    fun encStr(s: String): ByteArray = enc(s.toByteArray(Charsets.UTF_8))
    fun decStr(b: ByteArray?): String =
        if (b == null || b.isEmpty()) "" else
            runCatching { String(dec(b), Charsets.UTF_8) }.getOrDefault("")

    fun encLong(v: Long): ByteArray = enc(v.toString().toByteArray(Charsets.UTF_8))
    fun decLong(b: ByteArray?): Long =
        if (b == null || b.isEmpty()) 0L else decStr(b).toLongOrNull() ?: 0L
}
