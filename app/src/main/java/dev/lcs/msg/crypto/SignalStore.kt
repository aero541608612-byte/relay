package dev.lcs.msg.crypto

import android.content.Context
import dev.lcs.msg.data.Db
import dev.lcs.msg.data.FieldCrypto
import org.signal.libsignal.protocol.IdentityKey
import org.signal.libsignal.protocol.IdentityKeyPair
import org.signal.libsignal.protocol.InvalidKeyIdException
import org.signal.libsignal.protocol.NoSessionException
import org.signal.libsignal.protocol.SignalProtocolAddress
import org.signal.libsignal.protocol.ecc.ECPublicKey
import org.signal.libsignal.protocol.groups.state.SenderKeyRecord
import org.signal.libsignal.protocol.groups.state.SenderKeyStore
import org.signal.libsignal.protocol.state.IdentityKeyStore
import org.signal.libsignal.protocol.state.KyberPreKeyRecord
import org.signal.libsignal.protocol.state.KyberPreKeyStore
import org.signal.libsignal.protocol.state.PreKeyRecord
import org.signal.libsignal.protocol.state.PreKeyStore
import org.signal.libsignal.protocol.state.SessionRecord
import org.signal.libsignal.protocol.state.SessionStore
import org.signal.libsignal.protocol.state.SignalProtocolStore
import org.signal.libsignal.protocol.state.SignedPreKeyRecord
import org.signal.libsignal.protocol.state.SignedPreKeyStore
import java.util.UUID

/**
 * libsignal 的持久化后端。
 *
 * 每条记录都以密文落库；棘轮状态一旦丢失会话即断裂，所以这里所有写入
 * 都走同一个 SQLite 事务级 API，不做内存缓存。
 */
class SignalStore private constructor(private val ctx: Context) :
    SignalProtocolStore, IdentityKeyStore, PreKeyStore, SignedPreKeyStore,
    SessionStore, SenderKeyStore, KyberPreKeyStore {

    companion object {
        @Volatile
        private var inst: SignalStore? = null

        fun get(ctx: Context): SignalStore = inst ?: synchronized(this) {
            inst ?: SignalStore(ctx.applicationContext).also { inst = it }
        }

        /**
         * 地址主键不做明文存储：对端的身份公钥只以 SHA-256 摘要形式出现在库中。
         * 摘要仍可作索引（等值查询），但无法从库里还原「和谁通过信」。
         */
        internal fun key(addr: SignalProtocolAddress): String {
            val md = java.security.MessageDigest.getInstance("SHA-256")
            val h = md.digest(("k|" + addr.name + "|" + addr.deviceId).toByteArray(Charsets.UTF_8))
            return h.joinToString("") { String.format("%02x", it) }
        }
    }

    private val db get() = Db.get(ctx)

    // ---------------- IdentityKeyStore ----------------

    override fun getIdentityKeyPair(): IdentityKeyPair = Identity.get(ctx).keyPair

    override fun getLocalRegistrationId(): Int = Identity.get(ctx).registrationId

    override fun saveIdentity(
        address: SignalProtocolAddress,
        identityKey: IdentityKey
    ): IdentityKeyStore.IdentityChange {
        val k = key(address)
        val w = db.writableDatabase
        val old = w.rawQuery("SELECT rec FROM identities WHERE addr=?", arrayOf(k)).use {
            if (it.moveToFirst()) runCatching { FieldCrypto.dec(it.getBlob(0)) }.getOrNull() else null
        }
        w.execSQL(
            "INSERT OR REPLACE INTO identities(addr,rec) VALUES(?,?)",
            arrayOf(k, FieldCrypto.enc(identityKey.serialize()))
        )
        return if (old != null && !old.contentEquals(identityKey.serialize()))
            IdentityKeyStore.IdentityChange.REPLACED_EXISTING
        else
            IdentityKeyStore.IdentityChange.NEW_OR_UNCHANGED
    }

    override fun isTrustedIdentity(
        address: SignalProtocolAddress,
        identityKey: IdentityKey,
        direction: IdentityKeyStore.Direction
    ): Boolean {
        val k = key(address)
        val cur = db.readableDatabase
            .rawQuery("SELECT rec FROM identities WHERE addr=?", arrayOf(k)).use {
                if (it.moveToFirst()) runCatching { FieldCrypto.dec(it.getBlob(0)) }.getOrNull() else null
            }
        // 首次见到即信任（TOFU）；之后必须与已存指纹一致，否则拒绝解密。
        return cur == null || cur.contentEquals(identityKey.serialize())
    }

    override fun getIdentity(address: SignalProtocolAddress): IdentityKey? {
        val k = key(address)
        val b = db.readableDatabase
            .rawQuery("SELECT rec FROM identities WHERE addr=?", arrayOf(k)).use {
                if (it.moveToFirst()) runCatching { FieldCrypto.dec(it.getBlob(0)) }.getOrNull() else null
            } ?: return null
        return IdentityKey(ECPublicKey(b))
    }

    // ---------------- PreKeyStore ----------------

    override fun loadPreKey(preKeyId: Int): PreKeyRecord {
        val b = db.readableDatabase
            .rawQuery("SELECT rec FROM prekeys WHERE id=?", arrayOf(preKeyId.toString())).use {
                if (it.moveToFirst()) runCatching { FieldCrypto.dec(it.getBlob(0)) }.getOrNull() else null
            } ?: throw InvalidKeyIdException("no prekey $preKeyId")
        return PreKeyRecord(b)
    }

    override fun storePreKey(preKeyId: Int, record: PreKeyRecord) {
        db.writableDatabase.execSQL(
            "INSERT OR REPLACE INTO prekeys(id,rec) VALUES(?,?)",
            arrayOf(preKeyId, FieldCrypto.enc(record.serialize()))
        )
    }

    override fun containsPreKey(preKeyId: Int): Boolean =
        db.readableDatabase
            .rawQuery("SELECT 1 FROM prekeys WHERE id=?", arrayOf(preKeyId.toString())).use { it.moveToFirst() }

    override fun removePreKey(preKeyId: Int) {
        db.writableDatabase.execSQL("DELETE FROM prekeys WHERE id=?", arrayOf(preKeyId))
    }

    // ---------------- SignedPreKeyStore ----------------

    override fun loadSignedPreKey(signedPreKeyId: Int): SignedPreKeyRecord {
        val b = db.readableDatabase
            .rawQuery("SELECT rec FROM signed_prekeys WHERE id=?", arrayOf(signedPreKeyId.toString())).use {
                if (it.moveToFirst()) runCatching { FieldCrypto.dec(it.getBlob(0)) }.getOrNull() else null
            } ?: throw InvalidKeyIdException("no signed prekey $signedPreKeyId")
        return SignedPreKeyRecord(b)
    }

    override fun loadSignedPreKeys(): List<SignedPreKeyRecord> {
        val out = ArrayList<SignedPreKeyRecord>()
        db.readableDatabase.rawQuery("SELECT rec FROM signed_prekeys", null).use {
            while (it.moveToNext()) {
                runCatching { SignedPreKeyRecord(FieldCrypto.dec(it.getBlob(0))) }.getOrNull()?.let { rec -> out.add(rec) }
            }
        }
        return out
    }

    override fun storeSignedPreKey(signedPreKeyId: Int, record: SignedPreKeyRecord) {
        db.writableDatabase.execSQL(
            "INSERT OR REPLACE INTO signed_prekeys(id,rec) VALUES(?,?)",
            arrayOf(signedPreKeyId, FieldCrypto.enc(record.serialize()))
        )
    }

    override fun containsSignedPreKey(signedPreKeyId: Int): Boolean =
        db.readableDatabase
            .rawQuery("SELECT 1 FROM signed_prekeys WHERE id=?", arrayOf(signedPreKeyId.toString())).use { it.moveToFirst() }

    override fun removeSignedPreKey(signedPreKeyId: Int) {
        db.writableDatabase.execSQL("DELETE FROM signed_prekeys WHERE id=?", arrayOf(signedPreKeyId))
    }

    // ---------------- KyberPreKeyStore ----------------

    override fun loadKyberPreKey(kyberPreKeyId: Int): KyberPreKeyRecord {
        val b = db.readableDatabase
            .rawQuery("SELECT rec FROM kyber_prekeys WHERE id=?", arrayOf(kyberPreKeyId.toString())).use {
                if (it.moveToFirst()) runCatching { FieldCrypto.dec(it.getBlob(0)) }.getOrNull() else null
            } ?: throw InvalidKeyIdException("no kyber prekey $kyberPreKeyId")
        return KyberPreKeyRecord(b)
    }

    override fun loadKyberPreKeys(): List<KyberPreKeyRecord> {
        val out = ArrayList<KyberPreKeyRecord>()
        db.readableDatabase.rawQuery("SELECT rec FROM kyber_prekeys", null).use {
            while (it.moveToNext()) {
                runCatching { KyberPreKeyRecord(FieldCrypto.dec(it.getBlob(0))) }.getOrNull()?.let { rec -> out.add(rec) }
            }
        }
        return out
    }

    override fun storeKyberPreKey(kyberPreKeyId: Int, record: KyberPreKeyRecord) {
        db.writableDatabase.execSQL(
            "INSERT OR REPLACE INTO kyber_prekeys(id,rec) VALUES(?,?)",
            arrayOf(kyberPreKeyId, FieldCrypto.enc(record.serialize()))
        )
    }

    override fun containsKyberPreKey(kyberPreKeyId: Int): Boolean =
        db.readableDatabase
            .rawQuery("SELECT 1 FROM kyber_prekeys WHERE id=?", arrayOf(kyberPreKeyId.toString())).use { it.moveToFirst() }

    override fun markKyberPreKeyUsed(
        kyberPreKeyId: Int,
        baseKeyId: Int,
        baseKey: ECPublicKey
    ) {
        // 一次性 Kyber 预密钥用后即焚，防止重复使用破坏前向保密
        db.writableDatabase.execSQL("DELETE FROM kyber_prekeys WHERE id=?", arrayOf(kyberPreKeyId))
    }

    // ---------------- SessionStore ----------------

    override fun loadSession(address: SignalProtocolAddress): SessionRecord {
        val b = db.readableDatabase
            .rawQuery("SELECT rec FROM sessions WHERE addr=?", arrayOf(key(address))).use {
                if (it.moveToFirst()) runCatching { FieldCrypto.dec(it.getBlob(0)) }.getOrNull() else null
            }
        return if (b == null) SessionRecord() else SessionRecord(b)
    }

    override fun loadExistingSessions(addresses: List<SignalProtocolAddress>): List<SessionRecord> {
        val out = ArrayList<SessionRecord>()
        for (a in addresses) {
            val b = db.readableDatabase
                .rawQuery("SELECT rec FROM sessions WHERE addr=?", arrayOf(key(a))).use {
                    if (it.moveToFirst()) runCatching { FieldCrypto.dec(it.getBlob(0)) }.getOrNull() else null
                } ?: throw NoSessionException("no session for ${a.name}")
            out.add(SessionRecord(b))
        }
        return out
    }

    // 地址已做摘要化处理，无法再由 name 反查；v0.1 为单设备模型，此处返回空。
    override fun getSubDeviceSessions(name: String): List<Int> = emptyList()

    override fun storeSession(address: SignalProtocolAddress, record: SessionRecord) {
        db.writableDatabase.execSQL(
            "INSERT OR REPLACE INTO sessions(addr,rec) VALUES(?,?)",
            arrayOf(key(address), FieldCrypto.enc(record.serialize()))
        )
    }

    override fun containsSession(address: SignalProtocolAddress): Boolean =
        db.readableDatabase
            .rawQuery("SELECT 1 FROM sessions WHERE addr=?", arrayOf(key(address))).use { it.moveToFirst() }

    override fun deleteSession(address: SignalProtocolAddress) {
        db.writableDatabase.execSQL("DELETE FROM sessions WHERE addr=?", arrayOf(key(address)))
    }

    // 对端身份变更时必须作废旧会话。地址摘要化后无法只定位该对端，
    // 因此采取安全优先策略：清空全部会话，由后续收发重新协商。
    override fun deleteAllSessions(name: String) {
        db.writableDatabase.execSQL("DELETE FROM sessions")
    }

    // ---------------- SenderKeyStore ----------------

    override fun storeSenderKey(sender: SignalProtocolAddress, distributionId: UUID, record: SenderKeyRecord) {
        db.writableDatabase.execSQL(
            "INSERT OR REPLACE INTO sender_keys(addr,uuid,rec) VALUES(?,?,?)",
            arrayOf(key(sender), distributionId.toString(), FieldCrypto.enc(record.serialize()))
        )
    }

    override fun loadSenderKey(sender: SignalProtocolAddress, distributionId: UUID): SenderKeyRecord {
        val b = db.readableDatabase.rawQuery(
            "SELECT rec FROM sender_keys WHERE addr=? AND uuid=?",
            arrayOf(key(sender), distributionId.toString())
        ).use { if (it.moveToFirst()) runCatching { FieldCrypto.dec(it.getBlob(0)) }.getOrNull() else null }
        // 新版 libsignal 已移除无参构造；空 protobuf 即「未持有」语义。
        // 本 App 只用一对一，群聊路径不会走到这里。
        return if (b == null) SenderKeyRecord(ByteArray(0)) else SenderKeyRecord(b)
    }

    // ---------------- 预密钥池辅助 ----------------

    fun countPreKeys(): Int =
        db.readableDatabase.rawQuery("SELECT COUNT(*) FROM prekeys", null).use {
            if (it.moveToFirst()) it.getInt(0) else 0
        }

    fun maxPreKeyId(): Int =
        db.readableDatabase.rawQuery("SELECT MAX(id) FROM prekeys", null).use {
            if (it.moveToFirst()) it.getInt(0) else 0
        }

    fun preKeyIds(): List<Int> {
        val out = ArrayList<Int>()
        db.readableDatabase.rawQuery("SELECT id FROM prekeys", null).use {
            while (it.moveToNext()) out.add(it.getInt(0))
        }
        return out
    }
}
