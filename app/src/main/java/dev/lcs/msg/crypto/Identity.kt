package dev.lcs.msg.crypto

import android.content.Context
import dev.lcs.msg.data.Db
import dev.lcs.msg.data.FieldCrypto
import org.json.JSONArray
import org.json.JSONObject
import org.signal.libsignal.protocol.IdentityKey
import org.signal.libsignal.protocol.IdentityKeyPair
import org.signal.libsignal.protocol.ecc.ECKeyPair
import org.signal.libsignal.protocol.ecc.ECPublicKey
import org.signal.libsignal.protocol.kem.KEMKeyPair
import org.signal.libsignal.protocol.kem.KEMKeyType
import org.signal.libsignal.protocol.kem.KEMPublicKey
import org.signal.libsignal.protocol.state.KyberPreKeyRecord
import org.signal.libsignal.protocol.state.PreKeyBundle
import org.signal.libsignal.protocol.state.PreKeyRecord
import org.signal.libsignal.protocol.state.SignedPreKeyRecord
import org.signal.libsignal.protocol.util.KeyHelper
import java.security.SecureRandom

/**
 * 本机身份：长期身份密钥 + 注册号 + 随机信箱地址。
 *
 * 信箱是 128 bit 随机数，只通过已认证渠道交换，因此消息 topic 不可枚举。
 */
class Identity private constructor(
    val keyPair: IdentityKeyPair,
    val registrationId: Int,
    val deviceId: Int,
    val mailbox: String,
    var signedPreKeyId: Int,
    var kyberPreKeyId: Int,
) {

    fun identityKey(): IdentityKey = keyPair.publicKey

    /** 本机 uid = 身份公钥的 hex，用作 Signal 地址名与会话主键。 */
    val uid: String get() = hex(identityKey().serialize())

    /** 确保签名预密钥 / Kyber 预密钥 / 一次性预密钥齐备。 */
    fun ensurePreKeys(ctx: Context) {
        val st = SignalStore.get(ctx)
        if (!st.containsSignedPreKey(signedPreKeyId)) {
            val kp = ECKeyPair.generate()
            val sig = keyPair.privateKey.calculateSignature(kp.publicKey.serialize())
            st.storeSignedPreKey(
                signedPreKeyId,
                SignedPreKeyRecord(signedPreKeyId, System.currentTimeMillis(), kp, sig)
            )
        }
        if (!st.containsKyberPreKey(kyberPreKeyId)) {
            val kem = KEMKeyPair.generate(KEMKeyType.KYBER_1024)
            val sig = keyPair.privateKey.calculateSignature(kem.publicKey.serialize())
            st.storeKyberPreKey(
                kyberPreKeyId,
                KyberPreKeyRecord(kyberPreKeyId, System.currentTimeMillis(), kem, sig)
            )
        }
        val have = st.countPreKeys()
        if (have < 20) {
            var next = st.maxPreKeyId() + 1
            repeat(100 - have) {
                st.storePreKey(next, PreKeyRecord(next, ECKeyPair.generate()))
                next++
            }
        }
    }

    /** 对外发布的目录条目（只含公开材料）。 */
    fun bundleJson(ctx: Context): String {
        val st = SignalStore.get(ctx)
        val spk = st.loadSignedPreKey(signedPreKeyId)
        val kyb = st.loadKyberPreKey(kyberPreKeyId)
        val opk = JSONArray()
        st.preKeyIds().sorted().take(8).forEach { id ->
            val rec = st.loadPreKey(id)
            opk.put(JSONObject().put("id", id).put("pk", b64(rec.keyPair.publicKey.serialize())))
        }
        return JSONObject()
            .put("v", 1)
            .put("ik", b64(identityKey().serialize()))
            .put("rid", registrationId)
            .put("dev", deviceId)
            .put("spkId", spk.id)
            .put("spk", b64(spk.keyPair.publicKey.serialize()))
            .put("spkSig", b64(spk.signature))
            .put("kybId", kyb.id)
            .put("kybPk", b64(kyb.keyPair.publicKey.serialize()))
            .put("kybSig", b64(kyb.signature))
            .put("opk", opk)
            .put("mb", mailbox)
            .toString()
    }

    /** 邀请串：只带身份公钥与信箱，供对方直接发起会话。 */
    fun invite(displayName: String = ""): String = "LCS1:" + b64(
        JSONObject()
            .put("ik", b64(identityKey().serialize()))
            .put("mb", mailbox)
            .put("rid", registrationId)
            .put("dev", deviceId)
            .put("n", displayName)
            .toString().toByteArray(Charsets.UTF_8)
    )

    companion object {
        private const val KV_IK = "id.ik"
        private const val KV_RID = "id.rid"
        private const val KV_DEV = "id.dev"
        private const val KV_MB = "id.mailbox"
        private const val KV_SPK = "id.spk"
        private const val KV_KYB = "id.kyber"

        @Volatile
        private var inst: Identity? = null

        fun get(ctx: Context): Identity = inst ?: synchronized(this) {
            inst ?: load(ctx).also { inst = it }
        }

        private fun load(ctx: Context): Identity {
            val db = Db.get(ctx).readableDatabase
            fun kvGet(k: String): String? {
                db.rawQuery("SELECT v FROM kv WHERE k=?", arrayOf(k)).use { c ->
                    if (!c.moveToFirst()) return null          // 确实没有这一行
                    val raw = c.getBlob(0) ?: return null
                    // 有数据但解不开 = 锁着。此时必须抛出去，
                    // 否则会被当成「首次启动」重新生成身份，导致原身份永久丢失。
                    val plain = runCatching { FieldCrypto.dec(raw) }.getOrElse {
                        throw IllegalStateException("identity locked")
                    }
                    return String(plain, Charsets.UTF_8)
                }
            }
            fun kvPut(k: String, v: String) {
                Db.get(ctx).writableDatabase.execSQL(
                    "INSERT OR REPLACE INTO kv(k,v) VALUES(?,?)",
                    arrayOf(k, FieldCrypto.encStr(v))
                )
            }

            val ikB64 = kvGet(KV_IK)
            val id: Identity
            if (ikB64 == null) {
                val kp = IdentityKeyPair.generate()
                val rid = KeyHelper.generateRegistrationId(false)
                val rnd = SecureRandom()
                val mb = hex(ByteArray(16).also { rnd.nextBytes(it) })
                id = Identity(kp, rid, 1, mb, 1, 1)
                kvPut(KV_IK, b64(kp.serialize()))
                kvPut(KV_RID, rid.toString())
                kvPut(KV_DEV, "1")
                kvPut(KV_MB, mb)
                kvPut(KV_SPK, "1")
                kvPut(KV_KYB, "1")
            } else {
                val kp = IdentityKeyPair(b64d(ikB64))
                id = Identity(
                    kp,
                    kvGet(KV_RID)!!.toInt(),
                    (kvGet(KV_DEV) ?: "1").toInt(),
                    kvGet(KV_MB)!!,
                    (kvGet(KV_SPK) ?: "1").toInt(),
                    (kvGet(KV_KYB) ?: "1").toInt(),
                )
            }
            // 迁移：早期版本把对端身份公钥明文写进 addr 主键，这里清掉不符合
            // 「64 位摘要」格式的历史行，后续由 VACUUM 物理抹除。
            runCatching {
                val w = Db.get(ctx).writableDatabase
                w.execSQL("DELETE FROM identities WHERE length(addr) <> 64")
                w.execSQL("DELETE FROM sessions WHERE length(addr) <> 64")
                w.execSQL("DELETE FROM sender_keys WHERE length(addr) <> 64")
                w.execSQL("DELETE FROM kv WHERE k LIKE 'bundle.%' AND length(k) > 24")
            }

            id.ensurePreKeys(ctx)
            return id
        }

        fun parseBundle(json: String): PreKeyBundle {
            val o = JSONObject(json)
            val ik = IdentityKey(b64d(o.getString("ik")))
            val spk = ECPublicKey(b64d(o.getString("spk")))
            val kyb = KEMPublicKey(b64d(o.getString("kybPk")))
            val opkArr = o.optJSONArray("opk")
            if (opkArr != null && opkArr.length() > 0) {
                val e = opkArr.getJSONObject(0)
                return PreKeyBundle(
                    o.getInt("rid"), o.getInt("dev"),
                    e.getInt("id"), ECPublicKey(b64d(e.getString("pk"))),
                    o.getInt("spkId"), spk, b64d(o.getString("spkSig")),
                    ik,
                    o.getInt("kybId"), kyb, b64d(o.getString("kybSig"))
                )
            }
            return PreKeyBundle(
                o.getInt("rid"), o.getInt("dev"),
                PreKeyBundle.NULL_PRE_KEY_ID, null,
                o.getInt("spkId"), spk, b64d(o.getString("spkSig")),
                ik,
                o.getInt("kybId"), kyb, b64d(o.getString("kybSig"))
            )
        }

        fun parseInvite(s: String): Invite {
            require(s.startsWith("LCS1:")) { "邀请串格式错误" }
            val o = JSONObject(String(b64d(s.removePrefix("LCS1:")), Charsets.UTF_8))
            return Invite(
                ikB64 = o.getString("ik"),
                mailbox = o.getString("mb"),
                registrationId = o.getInt("rid"),
                deviceId = o.getInt("dev"),
                name = o.optString("n", ""),
            )
        }
    }

    data class Invite(
        val ikB64: String,
        val mailbox: String,
        val registrationId: Int,
        val deviceId: Int,
        val name: String = "",
    )
}

internal fun b64(b: ByteArray): String =
    android.util.Base64.encodeToString(b, android.util.Base64.NO_WRAP)

internal fun b64d(s: String): ByteArray =
    android.util.Base64.decode(s, android.util.Base64.NO_WRAP)

internal fun hex(b: ByteArray): String {
    val sb = StringBuilder(b.size * 2)
    for (x in b) sb.append(String.format("%02x", x))
    return sb.toString()
}
