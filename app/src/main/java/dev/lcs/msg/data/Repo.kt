package dev.lcs.msg.data

import android.content.Context
import dev.lcs.msg.crypto.Identity
import dev.lcs.msg.crypto.SignalStore
import dev.lcs.msg.crypto.b64
import dev.lcs.msg.crypto.Sealed
import dev.lcs.msg.crypto.b64d
import dev.lcs.msg.net.Envelope
import dev.lcs.msg.net.NtfyClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject
import org.signal.libsignal.protocol.SignalProtocolAddress
import org.signal.libsignal.protocol.message.CiphertextMessage
import org.signal.libsignal.protocol.message.PreKeySignalMessage
import org.signal.libsignal.protocol.message.SignalMessage
import java.security.MessageDigest
import java.util.UUID

data class Contact(
    val id: String,
    /** 我给他设的备注（只在本机生效，不会改到对方）。 */
    val name: String,
    /** 对方自己的昵称，会随他改名更新。 */
    val nickname: String = "",
    val uid: String,        // 对方身份公钥 base64
    val mailbox: String,    // 对方信箱
    val tag: String,        // 对方 sender tag
    var outSeq: Long,
    var lastRecv: Long,
    /** 只为群消息建档的影子联系人：不进联系人列表，但数据层照常可用。 */
    val groupOnly: Boolean = false,
)

data class Msg(
    val rid: Long,
    val cid: String,
    val outgoing: Boolean,
    val state: Int,          // 0=待发 1=已发未确认 2=已确认 3=已收
    val seq: Long,
    val ctType: Int,
    val ct: String,
    val ts: Long,
    val text: String,
    val burnAt: Long = 0L,
    val sender: String = "",
    val mid: String = "",
    val fileName: String = "",
    val fileSize: Long = 0L,
    val fileUrl: String? = null,
    val fileKey: String? = null,
    val fileIv: String? = null,
    val imgUrl: String? = null,
    val imgKey: String? = null,
    val imgIv: String? = null,
    val imgSize: Int = 0,
) {
    val isImage: Boolean get() = imgUrl != null
    val delivered: Boolean get() = state == 2 || state == 3
    val expiring: Boolean get() = burnAt > 0
}

/**
 * 业务仓库：联系人、消息、收发。
 *
 * 设计要点：
 *  - 明文只在内存里出现，落库前整体交给 [FieldCrypto]；
 *  - 收消息走 [rxMutex] 串行，棘轮状态不允许并发修改；
 *  - 发出的消息先落库为 state=0，publish 成功才置 1，收到对端 ACK 才置 2，
 *    因此"发出去但对方没收到"的消息在本地始终可追、可重发。
 */
class Repo private constructor(private val ctx: Context) {

    /** 供 AppLock 等内部组件使用（同一进程，不外泄）。 */
    val appCtx: Context get() = ctx

    /** 供密钥迁移使用。 */
    val appDb: Db get() = db


    companion object {
        @Volatile
        private var inst: Repo? = null

        /**
         * 全局单例。
         *
         * 之前 UI 和前台服务各自 new 了一个 Repo，导致 mqtt/ntfy 各有一份连接状态：
         * 服务那边真的连着，UI 查自己那份永远是「未连接」——顶部胶囊因此长期显示灰色。
         */
        fun get(ctx: Context): Repo = inst ?: synchronized(this) {
            inst ?: Repo(ctx.applicationContext).also { inst = it }
        }

        /** 每分钟发送上限。 */
        const val RATE_LIMIT = 30
        /** 批量打包阈值。 */
        const val BATCH_MAX = 5
        /** 相同内容的重复抑制窗口。 */
        /** 防误触重复发送：只拦 2 秒内的完全重复，正常连发不受影响。 */
        const val DUP_WINDOW_MS = 2_000L

        private const val DIR_PREFIX = "lcs-dir-"
        private const val MSG_PREFIX = "lcs-msg-"
    }

    private val db get() = Db.get(ctx)
    private val store get() = SignalStore.get(ctx)
    private val me get() = Identity.get(ctx)

    private val rxMutex = Mutex()
    private val txMutex = Mutex()

    /** 发送限流：滑动窗口，每分钟最多 [RATE_LIMIT] 条。 */
    private val sendStamps = ArrayDeque<Long>()
    private var lastText: String? = null
    private var lastTextAt = 0L

    /** 已处理信封的 mid，避免全量补拉时反复尝试解密。 */
    private val seenMids = object : LinkedHashMap<String, Boolean>(512, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Boolean>?): Boolean =
            size > 512
    }

    val ntfy = NtfyClient()

    /** MQTT 备用通道，ntfy 被限流时顶上。 */
    val mqtt = dev.lcs.msg.net.MqttChannel()

    /** 新建/加入群后的回调，由服务层挂上「订阅该群 topic」的动作。 */
    var onGroupCreated: ((Group) -> Unit)? = null

    /**
     * 双通道发送：任一成功即视为送达中继。
     * 内容本身已端到端加密，公共 broker 只见到密文。
     */
    /**
     * 关键控制帧（ACK / 邀请 / 添加请求）走的通道：双发，宁可多耗配额也要快。
     */
    suspend fun transmit(topic: String, body: String): Boolean = coroutineScope {
        // 超时按体积缩放：小请求 6 秒，1KB 以上每多 1KB 加 2 秒，上限 20 秒
        val kb = (body.length / 1024).coerceAtLeast(0)
        val deadline = (6_000L + kb * 2_000L).coerceAtMost(20_000L)
        // 两路并行：ntfy 触发退避时不应阻塞 MQTT 投递
        val a = async {
            try {
                val r = ntfy.publish(topic, body)
                if (!r) android.util.Log.w("LCSNET", "transmit: ntfy 返回 false (len=${body.length})")
                r
            } catch (e: Exception) {
                android.util.Log.w("LCSNET", "transmit: ntfy 异常 ${e.javaClass.simpleName}: ${e.message}")
                false
            }
        }
        val b = async {
            try {
                mqtt.publish(topic, body)
            } catch (e: Exception) {
                android.util.Log.w("LCSMQTT", "transmit: mqtt 异常 ${e.javaClass.simpleName}: ${e.message}")
                false
            }
        }
        val ok = kotlinx.coroutines.withTimeoutOrNull(deadline) { a.await() || b.await() }
        if (ok == null) {
            android.util.Log.w("LCSNET", "transmit 超时 ${deadline}ms len=${body.length}")
            return@coroutineScope false
        }
        ok
    }

    // ---------------- 批量投递 ----------------
    //
    // 普通消息不再逐条打 ntfy：
    //   1) 立即走 MQTT（实时，不占 ntfy 配额）
    //   2) 同时入持久化队列，攒够 5 条或 15 秒后打包成一条 ntfy 消息
    //   3) MQTT 明确失败时立刻打包，退化为逐条
    //
    // 队列落库（kv），进程被杀也不会丢。

    private val batchMutex = Mutex()

    /** key 里直接编码 topic（hex），重启后也能反查出目标 topic。 */
    private fun batchKey(topic: String) =
        "bq." + topic.toByteArray(Charsets.UTF_8).joinToString("") { String.format("%02x", it) }

    private fun topicOfKey(key: String): String? = runCatching {
        val hex = key.removePrefix("bq.")
        val bytes = ByteArray(hex.length / 2) { i ->
            hex.substring(i * 2, i * 2 + 2).toInt(16).toByte()
        }
        String(bytes, Charsets.UTF_8)
    }.getOrNull()

    private fun loadQueue(topic: String): MutableList<String> {
        val raw = db.readableDatabase.rawQuery("SELECT v FROM kv WHERE k=?", arrayOf(batchKey(topic))).use {
            if (it.moveToFirst()) FieldCrypto.decStr(it.getBlob(0)) else null
        } ?: return mutableListOf()
        return runCatching {
            val arr = org.json.JSONArray(raw)
            val out = mutableListOf<String>()
            for (i in 0 until arr.length()) out.add(arr.getString(i))
            out
        }.getOrDefault(mutableListOf())
    }

    private fun saveQueue(topic: String, q: List<String>) {
        val arr = org.json.JSONArray()
        q.forEach { arr.put(it) }
        db.writableDatabase.execSQL(
            "INSERT OR REPLACE INTO kv(k,v) VALUES(?,?)",
            arrayOf(batchKey(topic), FieldCrypto.encStr(arr.toString()))
        )
    }

    /** 普通消息投递：MQTT 实时 + ntfy 批量。 */
    suspend fun transmitBatched(topic: String, body: String): Boolean {
        val live = runCatching { mqtt.publish(topic, body) }.getOrDefault(false)
        dev.lcs.msg.Diag.log("TX", "$topic mqtt=$live")

        batchMutex.withLock {
            val q = loadQueue(topic)
            q.add(body)
            if (q.size >= BATCH_MAX || !live) {
                // 攒满，或 MQTT 没成功（对方离线 / broker 断线）→ 立刻落中继
                if (flushLocked(topic, q)) {
                    db.writableDatabase.execSQL("DELETE FROM kv WHERE k=?", arrayOf(batchKey(topic)))
                    return true
                }
                saveQueue(topic, q)
                return live
            }
            saveQueue(topic, q)
        }
        return true
    }

    /** 到期强制打包（由服务定时调用）。 */
    suspend fun flushAllBatches() {
        batchMutex.withLock {
            val topics = ArrayList<String>()
            db.readableDatabase.rawQuery("SELECT k FROM kv WHERE k LIKE 'bq.%'", null).use {
                while (it.moveToNext()) topics.add(it.getString(0))
            }
            topics.forEach { key ->
                val topic = topicOfKey(key) ?: return@forEach
                val q = loadQueue(topic)
                if (q.isEmpty()) {
                    // 空队列：直接清掉 key，避免每次 flush 都扫到它
                    db.writableDatabase.execSQL("DELETE FROM kv WHERE k=?", arrayOf(key))
                    return@forEach
                }
                if (flushLocked(topic, q)) {
                    db.writableDatabase.execSQL("DELETE FROM kv WHERE k=?", arrayOf(key))
                }
            }
        }
    }

    private suspend fun flushLocked(topic: String, q: List<String>): Boolean {
        if (q.isEmpty()) return true
        val arr = org.json.JSONArray()
        q.forEach { arr.put(it) }
        val body = JSONObject().put("b", arr).toString()
        // 打包后可能超过单条上限，超过就按 2 条一批重发
        if (body.toByteArray().size > 3600 && q.size > 1) {
            val mid = q.size / 2
            return flushLocked(topic, q.subList(0, mid)) && flushLocked(topic, q.subList(mid, q.size))
        }
        val ok = runCatching { ntfy.publishOnce(topic, body) }.getOrDefault(false)
        android.util.Log.i("LCSRX", "flush ${q.size} 条 → ${topic.take(24)}… ok=$ok size=${body.length}")
        return ok
    }



    // ---------------- topic ----------------

    fun dirTopic(uidB64: String): String {
        val h = MessageDigest.getInstance("SHA-256")
            .digest(("dir|" + uidB64).toByteArray(Charsets.UTF_8))
        return DIR_PREFIX + h.copyOfRange(0, 16).joinToString("") { String.format("%02x", it) }
    }

    fun msgTopic(mailbox: String): String = MSG_PREFIX + mailbox

    // ---------------- 目录 ----------------

    /** 发布本机目录条目（公钥材料 + 信箱）。内容本身无密可解，故不额外加密。 */
    suspend fun publishBundle(): Boolean =
        ntfy.publish(dirTopic(b64(me.identityKey().serialize())), me.bundleJson(ctx))

    /** 拉取对端目录条目；只取最新一条，带 10 分钟缓存以节省中继配额。 */
    /**
     * 拿到对方最新的信箱。
     * 对方重装后 mailbox 会变，本地记录不跟着刷新就会一直发到已经不存在的 topic。
     */
    private suspend fun freshContact(c: Contact): Contact {
        val json = runCatching { fetchBundle(c.uid, forceRefresh = true) }.getOrNull()
            ?: return c
        val mb = runCatching { JSONObject(json).optString("mb", "") }.getOrDefault("")
        if (mb.isEmpty() || mb == c.mailbox) return c
        val nc = c.copy(mailbox = mb)
        runCatching { upsertContact(nc) }
        android.util.Log.i("LCSRX", "信箱已刷新 ${displayName(c)}：${c.mailbox.take(8)} → ${mb.take(8)}")
        return nc
    }

    suspend fun fetchBundle(uidB64: String, forceRefresh: Boolean = false): String? {
        val cacheKey = "bundle." + MessageDigest.getInstance("SHA-256")
            .digest(uidB64.toByteArray(Charsets.UTF_8))
            .copyOfRange(0, 16).joinToString("") { String.format("%02x", it) }
        val now = System.currentTimeMillis()
        val cached = db.readableDatabase
            .rawQuery("SELECT v FROM kv WHERE k=?", arrayOf(cacheKey)).use {
                if (it.moveToFirst()) FieldCrypto.decStr(it.getBlob(0)) else null
            }
        if (!forceRefresh && cached != null) {
            val o = runCatching { JSONObject(cached) }.getOrNull()
            val ts = o?.optLong("_ts", 0L) ?: 0L
            if (now - ts < 10 * 60_000L) return o?.optString("_j")
        }
        val list = ntfy.pollOnce(dirTopic(uidB64), null)
        val json = list.lastOrNull()?.second
            ?: return cached?.let { runCatching { JSONObject(it).optString("_j") }.getOrNull() }
        val wrapped = JSONObject().put("_j", json).put("_ts", now).toString()
        db.writableDatabase.execSQL(
            "INSERT OR REPLACE INTO kv(k,v) VALUES(?,?)",
            arrayOf(cacheKey, FieldCrypto.encStr(wrapped))
        )
        return json
    }

    // ---------------- 联系人 ----------------

    /** 应急模式：假装是新装的空应用。 */
    private fun duress(): Boolean = AppLock.isDuress()

    /** 锁已启用但还没解锁：此时数据用密码密钥加密，读出来会失败，直接当空库。 */
    private fun locked(): Boolean =
        AppLock.isEnabled(this) && !AppLock.isUnlocked()

    /** 未解锁或应急模式：对外表现为空库。 */
    private fun blank(): Boolean = duress() || locked()

    /** 应急模式下任何"看起来像有数据"的接口都返回空。 */
    private fun duressBlank(): Boolean = duress()

    fun contacts(): List<Contact> {
        if (blank()) return emptyList()
        val out = ArrayList<Contact>()
        db.readableDatabase.rawQuery("SELECT id,body FROM contacts", null).use { c ->
            while (c.moveToNext()) out.add(decodeContact(c.getString(0), c.getBlob(1)))
        }
        return out
    }

    fun contact(id: String): Contact? {
        if (blank()) return null
        return contact0(id)
    }

    private fun contact0(id: String): Contact? =
        db.readableDatabase.rawQuery("SELECT id,body FROM contacts WHERE id=?", arrayOf(id)).use {
            if (it.moveToFirst()) decodeContact(it.getString(0), it.getBlob(1)) else null
        }

    fun contactByTag(tag: String): Contact? = contacts().firstOrNull { it.tag == tag }

    /** 界面显示名：有备注就「备注（昵称）」，否则只显示昵称。 */
    fun displayName(c: Contact): String {
        val nk = c.nickname
        val placeholder = nk.isEmpty() || nk.startsWith("新联系人") || nk.startsWith("用户")
        return when {
            // 备注优先；昵称还是占位名时不拼括号，避免「备注（用户3F2A）」
            c.name.isNotEmpty() && !placeholder && c.name != nk -> "${c.name}（$nk）"
            c.name.isNotEmpty() -> c.name
            nk.isNotEmpty() -> nk
            else -> "未知"
        }
    }

    fun contactByUid(uidB64: String): Contact? = contacts().firstOrNull { it.uid == uidB64 }

    fun upsertContact(c: Contact) {
        val body = JSONObject()
            .put("n", c.name)
            .put("nk", c.nickname)
            .put("u", c.uid)
            .put("mb", c.mailbox)
            .put("tag", c.tag)
            .put("os", c.outSeq)
            .put("lr", c.lastRecv)
            .put("go", if (c.groupOnly) 1 else 0)
            .toString()
        db.writableDatabase.execSQL(
            "INSERT OR REPLACE INTO contacts(id,body) VALUES(?,?)",
            arrayOf(c.id, FieldCrypto.encStr(body))
        )
    }

    private fun decodeContact(id: String, blob: ByteArray): Contact {
        val o = JSONObject(FieldCrypto.decStr(blob))
        val rawName = o.optString("n", "未知")
        val nk = o.optString("nk", "")
        return Contact(
            id = id,
            // 旧数据没有 nk：name 里存的是显示名，迁移成「昵称」，备注留空
            name = if (nk.isEmpty()) "" else rawName,
            nickname = if (nk.isEmpty()) rawName else nk,
            uid = o.getString("u"),
            mailbox = o.getString("mb"),
            tag = o.optString("tag", Envelope.tagOf(o.getString("u"))),
            groupOnly = o.optInt("go", 0) == 1,
            outSeq = o.optLong("os", 0),
            lastRecv = o.optLong("lr", 0),
        )
    }

    data class AddResult(val contact: Contact, val requestSent: Boolean)

    /**
     * 通过邀请串添加联系人，并自动向对方发一条加密的添加请求。
     *
     * 注意：即使本地已存在该联系人，也要再发一次请求——对方可能从未收到过，
     * 或者此前走的是「收到消息自动建档」的分支而没有请求记录。
     * 同一联系人 60 秒内只发一次，避免重复刷。
     */
    /** 扫码添加：立刻双向建档，不需要对方再点确认。 */
    suspend fun addByQr(inviteStr: String): AddResult {
        // 用户主动扫码 = 明确想加回来，清掉阻止标记
        runCatching {
            val inv = Identity.parseInvite(inviteStr)
            db.writableDatabase.execSQL(
                "DELETE FROM kv WHERE k=?", arrayOf("blocked." + inv.ikB64.take(16))
            )
        }
        // 顺序很重要：必须先写标记，再走添加流程，
        // 否则 sendAddRequest 读不到 auto 标记，对方还是会收到「待确认申请」。
        runCatching {
            val inv = Identity.parseInvite(inviteStr)
            kvPutLong("qr." + inv.ikB64.take(16), System.currentTimeMillis())
        }
        return addByInvite(inviteStr, immediate = true)
    }

    suspend fun addByInvite(inviteStr: String, immediate: Boolean = false): AddResult {
        val raw = inviteStr.trim()
        require(raw.length in 1..2048) { "邀请内容过长" }
        val inv = Identity.parseInvite(raw)
        if (inv.ikB64 == b64(me.identityKey().serialize())) {
            throw IllegalStateException("不能添加自己")
        }
        // 用户主动添加 = 明确要重新建立关系，清掉阻止标记
        db.writableDatabase.execSQL(
            "DELETE FROM kv WHERE k=?", arrayOf("blocked." + inv.ikB64.take(16))
        )

        // 主动添加 = 解除屏蔽，之后对方加你也会通过

        // 宽松模式：本地立即建档，保证立刻可发消息；同时发请求通知对方。
        // 「对方是否已确认」单独用 kv 记录，界面上明确标注未确认状态。
        contactByUid(inv.ikB64)?.let { ex ->
            if (ex.groupOnly) {
                // 之前只是群里的影子记录：升级成正式联系人，并继续走加好友流程
                upsertContact(ex.copy(mailbox = inv.mailbox.ifEmpty { ex.mailbox }, groupOnly = false))
                android.util.Log.i("LCSRX", "群成员升级为联系人：${displayName(ex)}")
            } else {
                return AddResult(ex, false)
            }
        }

        val nick = inv.name.ifEmpty { "新联系人 " + inv.ikB64.takeLast(4) }
        val c = Contact(
            id = UUID.randomUUID().toString().replace("-", "").substring(0, 16),
            name = "",
            nickname = nick,
            uid = inv.ikB64,
            mailbox = inv.mailbox,
            tag = Envelope.tagOf(inv.ikB64),
            outSeq = System.currentTimeMillis() / 1000L,
            lastRecv = 0,
        )
        upsertContact(c)
        // 建档后异步预热会话：用户第一次发消息时就不用再等握手
        CoroutineScope(Dispatchers.IO).launch {
            runCatching { ensureSession(c) }
                .onSuccess { android.util.Log.i("LCSRX", "会话预热成功：${c.name}") }
                .onFailure { android.util.Log.w("LCSRX", "会话预热失败：${c.name}") }
        }
        if (immediate) {
            // 当面扫码：立刻建档，但「已确认」要等对方回执，
            // 否则对方没加你时也显示已确认，那是假的。
            // 请求在后台发：界面立刻返回，不等网络
            CoroutineScope(Dispatchers.IO).launch {
                runCatching {
                    sendAddRequest(inv.ikB64, inv.mailbox, myName().ifEmpty { "用户" + b64(me.identityKey().serialize()).takeLast(4) })
                }
            }
            val ok = true
            android.util.Log.i("LCSRX", "扫码建档 → ${inv.ikB64.take(12)}… 通知=$ok")
            // 通知没发出去（断线等）：留一条待重发，tick 会重试
            if (!ok) saveOutReq(OutReq(inv.ikB64, inv.mailbox, c.nickname, System.currentTimeMillis()))
            return AddResult(c, ok)
        }
        saveOutReq(OutReq(inv.ikB64, inv.mailbox, nick, System.currentTimeMillis()))

        val now = System.currentTimeMillis()
        val lastSent = kvGetLong("reqsent." + inv.ikB64.take(16))
        val sent = if (now - lastSent > 3_000L) {
            // 请求在后台发：界面立刻返回，不等网络
            CoroutineScope(Dispatchers.IO).launch {
                runCatching {
                    sendAddRequest(inv.ikB64, inv.mailbox, myName().ifEmpty { "用户" + b64(me.identityKey().serialize()).takeLast(4) })
                }
            }
            val ok = true
            if (ok) kvPutLong("reqsent." + inv.ikB64.take(16), now)
            android.util.Log.i(
                "LCSRX",
                "addByInvite → ${inv.ikB64.take(12)}… 请求=$ok 当面=$immediate"
            )
            if (!ok) {
                android.util.Log.w("LCSRX", "添加请求未送达，留在待重发队列")
            }
            ok
        } else false

        return AddResult(c, sent)
    }

    // ---------------- 会话 ----------------

    private fun addr(uidB64: String) = SignalProtocolAddress(uidB64, 1)

    /** 确保与对端已有会话；没有则用其目录条目做 X3DH 初始化。 */
    private suspend fun ensureSession(c: Contact): Boolean {
        val a = addr(c.uid)
        if (store.containsSession(a)) return true

        // 三次尝试、间隔 2 秒：对端可能刚启动还没发布目录，
        // 立刻判失败会让「前几个联系人一直发不出去」。
        var lastErr = ""
        for (attempt in 0..2) {
            if (attempt > 0) kotlinx.coroutines.delay(2_000L)
            val bundleJson = fetchBundle(c.uid, forceRefresh = attempt > 0)
            if (bundleJson == null) {
                lastErr = "目录为空"
                android.util.Log.w("LCSRX", "拉目录失败（第 ${attempt + 1} 次）：${c.uid.take(12)}…")
                continue
            }
            try {
                val bundle = Identity.parseBundle(bundleJson)

                // 目录条目里的身份公钥必须与邀请串一致，否则视为投毒
                val bundleIk = b64(bundle.identityKey.serialize())
                if (bundleIk != c.uid) {
                    android.util.Log.w("LCSRX", "目录身份与邀请串不符，拒绝建会话")
                    return false
                }

                org.signal.libsignal.protocol.SessionBuilder(store, a).process(bundle)
                return true
            } catch (e: Exception) {
                android.util.Log.w(
                    "LCSRX",
                    "建会话失败（第 ${attempt + 1} 次）：${e.javaClass.simpleName}: ${e.message}"
                )
                lastErr = "${e.javaClass.simpleName}: ${e.message}"
                clearBundleCache(c.uid)
            }
        }
        android.util.Log.w("LCSRX", "建会话最终失败 ${c.uid.take(12)}… 原因=$lastErr")
        return false
    }

    private fun clearBundleCache(uidB64: String) {
        val cacheKey = "bundle." + MessageDigest.getInstance("SHA-256")
            .digest(uidB64.toByteArray(Charsets.UTF_8))
            .copyOfRange(0, 16).joinToString("") { String.format("%02x", it) }
        db.writableDatabase.execSQL("DELETE FROM kv WHERE k=?", arrayOf(cacheKey))
    }

    // ---------------- 发送 ----------------

    suspend fun sendText(contactId: String, text: String): Result<Msg> = txMutex.withLock {
        withContext(Dispatchers.IO) {
            try {
                val now = System.currentTimeMillis()

                // 限流：一分钟内最多 RATE_LIMIT 条
                while (sendStamps.isNotEmpty() && now - sendStamps.first() > 60_000L) {
                    sendStamps.removeFirst()
                }
                if (sendStamps.size >= RATE_LIMIT) {
                    return@withContext Result.failure(
                        IllegalStateException("发送过快：每分钟最多 $RATE_LIMIT 条，请稍后再试")
                    )
                }

                // 重复抑制：20 秒内相同内容不再发送
                if (text == lastText && now - lastTextAt < DUP_WINDOW_MS) {
                    return@withContext Result.failure(
                        IllegalStateException("20 秒内不能重复发送相同内容")
                    )
                }

                val c = contact(contactId) ?: return@withContext Result.failure(IllegalStateException("联系人不存在"))
                if (c.mailbox.isEmpty()) {
                    return@withContext Result.failure(IllegalStateException("缺少对端信箱，请重新粘贴对方的邀请串"))
                }
                if (!ensureSession(c)) {
                    return@withContext Result.failure(IllegalStateException("会话未建立：对端目录不可达"))
                }
                val a = addr(c.uid)
                val cipher = org.signal.libsignal.protocol.SessionCipher(store, a)
                val ct = cipher.encrypt(text.toByteArray(Charsets.UTF_8))
                val seq = c.outSeq + 1
                c.outSeq = seq
                upsertContact(c)

                val ctB64 = b64(ct.serialize())
                val ts = System.currentTimeMillis()
                val mid = UUID.randomUUID().toString()

                val ttl = getBurnTtl(c.id)
                val burnAt = if (ttl > 0) ts + ttl * 1000L else 0L
                val rid = insertMessage(
                    c.id, outgoing = true, state = 0, seq = seq,
                    ctType = ct.type, ct = ctB64, ts = ts, text = text, burnAt = burnAt
                )

                val env = Envelope(
                    kind = Envelope.Kind.MSG,
                    senderTag = Envelope.tagOf(b64(me.identityKey().serialize())),
                    seq = seq,
                    ctType = ct.type,
                    ciphertext = ctB64,
                    mid = mid,
                )
                val ok = transmitBatched(msgTopic(c.mailbox), env.toJson())
                updateState(rid, if (ok) 1 else 0)
                if (ok) {
                    sendStamps.addLast(now)
                    lastText = text
                    lastTextAt = now
                }
                Result.success(
                    getMessage(rid) ?: Msg(rid, c.id, true, 0, 0, 0, "", now, "", 0L, "", "")
                )
            } catch (e: Exception) {
                Result.failure(e)
            }
        }
    }

    /**
     * 发送图片：压缩 → 加密 → 上传附件 → 发一条带附件信息的普通消息。
     * 附件本身不含明文，密钥随 Signal 通道分发。
     */
    suspend fun sendImage(contactId: String, raw: ByteArray): Result<Msg> = txMutex.withLock {
        withContext(Dispatchers.IO) {
            try {
                val now = System.currentTimeMillis()
                while (sendStamps.isNotEmpty() && now - sendStamps.first() > 60_000L) sendStamps.removeFirst()
                if (sendStamps.size >= RATE_LIMIT) {
                    return@withContext Result.failure(IllegalStateException("发送过快：每分钟最多 $RATE_LIMIT 条"))
                }

                val c = contact(contactId) ?: return@withContext Result.failure(IllegalStateException("联系人不存在"))
                if (c.mailbox.isEmpty()) {
                    return@withContext Result.failure(IllegalStateException("缺少对端信箱"))
                }
                if (!ensureSession(c)) {
                    return@withContext Result.failure(IllegalStateException("会话未建立：对端目录不可达"))
                }

                android.util.Log.i("LCSIMG", "原图 ${raw.size} 字节")
                val jpeg = ImageBox.compress(raw)
                if (jpeg == null) {
                    android.util.Log.w("LCSIMG", "压缩/解码失败")
                    return@withContext Result.failure(
                        IllegalStateException("无法解码这张图片（可能是不支持的格式或过大）")
                    )
                }
                android.util.Log.i("LCSIMG", "压缩后 ${jpeg.size} 字节")
                val sealed = ImageBox.seal(jpeg)
                    ?: return@withContext Result.failure(IllegalStateException("加密失败"))

                val blobUrl = dev.lcs.msg.net.Blob.upload("lcs-blob-" + c.mailbox, sealed.cipher)
                if (blobUrl == null) {
                    android.util.Log.w("LCSIMG", "附件上传失败（密文 ${sealed.cipher.size} 字节）")
                    return@withContext Result.failure(IllegalStateException("附件上传失败（ntfy 附件通道）"))
                }
                android.util.Log.i("LCSIMG", "附件已上传 $blobUrl")

                val img = ImageBox.encode(blobUrl, sealed.keyB64, sealed.ivB64, jpeg.size)
                val body = "\u0001IMG"     // 占位正文，UI 只认 img 字段
                val r = sendPayload(c, body, img, now)
                // 本地立刻缓存原图，否则自己这边也显示不出图
                r.getOrNull()?.let { saveImageCache(it.rid, jpeg) }
                r
            } catch (e: Exception) {
                Result.failure(e)
            }
        }
    }

    /** 发送文件（一对一）。上限 10MB，超过直接拒绝。 */
    suspend fun sendFile(contactId: String, uri: android.net.Uri): Result<Msg> =
        withContext(Dispatchers.IO) {
            runCatching {
                val c = contact(contactId) ?: return@withContext Result.failure(
                    IllegalStateException("联系人不存在")
                )
                val (name, bytes) = readUriFile(uri) ?: return@withContext Result.failure(
                    IllegalStateException("读取文件失败")
                )
                if (bytes.size > 10 * 1024 * 1024) {
                    return@withContext Result.failure(
                        IllegalStateException("文件超过 10MB 上限")
                    )
                }
                val sealed = ImageBox.seal(bytes) ?: return@withContext Result.failure(
                    IllegalStateException("加密失败")
                )
                uploadPercent = 0
                val url = try {
                    dev.lcs.msg.net.Blob.upload("lcs-blob-f-" + c.mailbox, sealed.cipher) { done, total ->
                        if (total > 0) uploadPercent = ((done * 100) / total).toInt()
                    }
                } finally {
                    uploadPercent = -1
                } ?: return@withContext Result.failure(
                    IllegalStateException("附件上传失败（文件较大时可能超时）")
                )
                val fileObj = JSONObject()
                    .put("n", name)
                    .put("s", bytes.size.toLong())
                    .put("u", url)
                    .put("k", sealed.keyB64)
                    .put("i", sealed.ivB64)
                sendPayloadFile(c, fileObj, System.currentTimeMillis())
            }.getOrElse { Result.failure(it) }
        }

    /** 下载并解密一条文件消息，返回明文字节。 */
    fun downloadFileMsg(url: String, key: String, iv: String): ByteArray? {
        downloadPercent = 0
        val blob = try {
            dev.lcs.msg.net.Blob.download(url) { done, total ->
                if (total > 0) downloadPercent = ((done * 100) / total).toInt()
            }
        } finally {
            downloadPercent = -1
        } ?: return null
        return ImageBox.open(blob, key, iv)
    }

    /** 读取用户的文件 Uri，返回（文件名, 字节）。 */
    fun readUriFile(uri: android.net.Uri): Pair<String, ByteArray>? = runCatching {
        val resolver = appCtx.contentResolver
        var name = "file"
        resolver.query(uri, null, null, null, null)?.use { c ->
            val idx = c.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
            if (idx >= 0 && c.moveToFirst()) name = c.getString(idx) ?: "file"
        }
        val bytes = resolver.openInputStream(uri)?.use { it.readBytes() }
        if (bytes == null) null else (name to bytes)
    }.getOrNull()

    private suspend fun sendPayloadFile(
        c: Contact, fileObj: JSONObject, now: Long,
    ): Result<Msg> {
        val a = addr(c.uid)
        val cipher = org.signal.libsignal.protocol.SessionCipher(store, a)
        val payloadObj = JSONObject().put("t", "\u0001FILE").put("file", fileObj)
        val ct = cipher.encrypt(payloadObj.toString().toByteArray(Charsets.UTF_8))
        val seq = c.outSeq + 1
        c.outSeq = seq
        upsertContact(c)
        val env = Envelope(
            kind = Envelope.Kind.MSG,
            senderTag = Envelope.tagOf(b64(me.identityKey().serialize())),
            seq = seq,
            ctType = ct.type,
            ciphertext = b64(ct.serialize()),
            mid = UUID.randomUUID().toString(),
        )
        val ok = transmitBatched(msgTopic(c.mailbox), env.toJson())
        val rid = insertMessage(
            c.id, outgoing = true, state = if (ok) 1 else 0, seq = seq,
            ctType = 0, ct = "", ts = now, text = "\u0001FILE",
            file = fileObj, mid = env.mid,
        )
        return if (rid > 0) {
            Result.success(
                getMessage(rid) ?: Msg(rid, c.id, true, 0, 0, 0, "", now, "", 0L, "", "")
            )
        } else Result.failure(IllegalStateException("落库失败"))
    }

    /** 发送文件（群聊）：附件上传一次，成员各发一条。 */
    suspend fun sendGroupFile(gid: String, uri: android.net.Uri): Result<Unit> =
        withContext(Dispatchers.IO) {
            runCatching {
                val g = group(gid) ?: return@withContext Result.failure(
                    IllegalStateException("群不存在")
                )
                val myUidF = b64(me.identityKey().serialize())
                if (myUidF in g.muted) {
                    return@withContext Result.failure(
                        IllegalStateException("你已被群主禁言，无法发言")
                    )
                }
                val (name, bytes) = readUriFile(uri) ?: return@withContext Result.failure(
                    IllegalStateException("读取文件失败")
                )
                if (bytes.size > 10 * 1024 * 1024) {
                    return@withContext Result.failure(
                        IllegalStateException("文件超过 10MB 上限")
                    )
                }
                val sealed = ImageBox.seal(bytes) ?: return@withContext Result.failure(
                    IllegalStateException("加密失败")
                )
                uploadPercent = 0
                val url = try {
                    dev.lcs.msg.net.Blob.upload("lcs-blob-gf-" + g.gid, sealed.cipher) { done, total ->
                        if (total > 0) uploadPercent = ((done * 100) / total).toInt()
                    }
                } finally {
                    uploadPercent = -1
                } ?: return@withContext Result.failure(
                    IllegalStateException("附件上传失败（文件较大时可能超时）")
                )
                val fileObj = JSONObject()
                    .put("n", name).put("s", bytes.size.toLong())
                    .put("u", url).put("k", sealed.keyB64).put("i", sealed.ivB64)

                var delivered = 0
                g.members.filter { it.uid != myUidF }.forEach { m ->
                    val c = contactByUid(m.uid) ?: return@forEach
                    if (runCatching { sendGroupFileTo(c, g, fileObj) }.getOrDefault(false)) {
                        delivered++
                    }
                }
                insertMessage(
                    "g:$gid", outgoing = true, state = if (delivered > 0) 2 else 0, seq = 0,
                    ctType = 0, ct = "", ts = System.currentTimeMillis(),
                    text = "\u0001FILE", file = fileObj,
                    sender = myName().ifEmpty { "我" },
                )
                if (delivered == 0) Result.failure(IllegalStateException("没有任何成员送达"))
                else Result.success(Unit)
            }.getOrElse { Result.failure(it) }
        }

    private suspend fun sendGroupFileTo(c: Contact, g: Group, fileObj: JSONObject): Boolean {
        if (!ensureSession(c)) return false
        val payload = JSONObject()
            .put("ctl", "group-msg")
            .put("gid", g.gid)
            .put("text", "\u0001FILE")
            .put("from", myName().ifEmpty { "成员" })
            .put("file", fileObj)
            .put("ts", System.currentTimeMillis())
            .toString()
        val a = addr(c.uid)
        val cipher = org.signal.libsignal.protocol.SessionCipher(store, a)
        val ct = cipher.encrypt(payload.toByteArray(Charsets.UTF_8))
        val env = Envelope(
            kind = Envelope.Kind.MSG,
            senderTag = Envelope.tagOf(b64(me.identityKey().serialize())),
            seq = 0,
            ctType = ct.type,
            ciphertext = b64(ct.serialize()),
            mid = UUID.randomUUID().toString(),
        )
        return transmitBatched(msgTopic(c.mailbox), env.toJson())
    }

    /** 统一的消息封装与投递，文本与图片共用。 */
    private suspend fun sendPayload(
        c: Contact, text: String, img: JSONObject?, now: Long,
    ): Result<Msg> {
        val a = addr(c.uid)
        val cipher = org.signal.libsignal.protocol.SessionCipher(store, a)
        // 图片元数据必须放进加密载荷，否则对方只收到一段占位文本
        val payloadObj = JSONObject().put("t", text)
        if (img != null) payloadObj.put("img", img)
        val ct = cipher.encrypt(payloadObj.toString().toByteArray(Charsets.UTF_8))
        val seq = c.outSeq + 1
        c.outSeq = seq
        upsertContact(c)

        val ctB64 = b64(ct.serialize())
        val ts = now
        val mid = UUID.randomUUID().toString()
        val ttl = getBurnTtl(c.id)
        val burnAt = if (ttl > 0) ts + ttl * 1000L else 0L

        val rid = insertMessage(
            c.id, outgoing = true, state = 0, seq = seq,
            ctType = ct.type, ct = ctB64, ts = ts, text = text, burnAt = burnAt, img = img
        )

        val env = Envelope(
            kind = Envelope.Kind.MSG,
            senderTag = Envelope.tagOf(b64(me.identityKey().serialize())),
            seq = seq,
            ctType = ct.type,
            ciphertext = ctB64,
            mid = mid,
        )
        val ok = transmit(msgTopic(c.mailbox), env.toJson())
        updateState(rid, if (ok) 1 else 0)
        if (ok) {
            sendStamps.addLast(now)
            lastText = text
            lastTextAt = now
        }
        return Result.success(
            getMessage(rid) ?: Msg(rid, c.id, true, 0, 0, 0, "", now, "", 0L, "", "")
        )
    }

    /** 把所有"已发未确认"的消息重新投递（对端长离线后上线、或自身曾发布失败）。 */
    /**
     * 把「发出去但对方没确认」的消息重新送一遍。
     * 用 ECIES 单独密封（不动 Signal 的 ratchet），接收侧靠 mid 去重，
     * 所以重复送不会造成重复显示。
     */
    suspend fun resendUnacked(): Int = withContext(Dispatchers.IO) {
        if (blank()) return@withContext 0
        var sent = 0
        val cutoff = System.currentTimeMillis() - 24 * 3600_000L
        // 游标：上一轮发到哪了，下一轮从这里继续，避免总是重复发同 20 条
        var cursor = kvGetLong("resend.cursor")
        val rows = ArrayList<Triple<Long, String, String>>()
        runCatching {
            db.readableDatabase.rawQuery(
                "SELECT rid,cid,mid FROM messages WHERE dir=0 AND state!=1 AND ts>? AND rid>? ORDER BY rid ASC LIMIT 20",
                arrayOf(cutoff.toString(), cursor.toString())
            ).use { c ->
                while (c.moveToNext()) rows.add(Triple(c.getLong(0), c.getString(1), c.getString(2)))
            }
        }
        // 查到尾巴了就回到开头，保证积压多时也能整体循环
        if (rows.isEmpty() && cursor > 0L) {
            kvPutLong("resend.cursor", 0L)
            cursor = 0L
            runCatching {
                db.readableDatabase.rawQuery(
                    "SELECT rid,cid,mid FROM messages WHERE dir=0 AND state!=1 AND ts>? ORDER BY rid ASC LIMIT 20",
                    arrayOf(cutoff.toString())
                ).use { c ->
                    while (c.moveToNext()) rows.add(Triple(c.getLong(0), c.getString(1), c.getString(2)))
                }
            }
        }
        rows.forEach { (rid, cid, mid) ->
            if (mid.isEmpty()) return@forEach
            val c = contact(cid) ?: return@forEach
            if (isPeerDeleted(cid)) return@forEach      // 对方删了我，别再发
            val m = getMessage(rid) ?: return@forEach
            if (m.text.isEmpty() && m.imgUrl == null && m.fileUrl == null) return@forEach
            runCatching {
                val payload = JSONObject().put("t", m.text)
                if (m.imgUrl != null) {
                    payload.put(
                        "img",
                        JSONObject().put("u", m.imgUrl).put("k", m.imgKey ?: "")
                            .put("i", m.imgIv ?: "").put("s", m.imgSize)
                    )
                }
                if (m.fileUrl != null) {
                    payload.put(
                        "file",
                        JSONObject()
                            .put("n", m.fileName).put("s", m.fileSize)
                            .put("u", m.fileUrl).put("k", m.fileKey ?: "")
                            .put("i", m.fileIv ?: "")
                    )
                }
                if (!ensureSession(c)) return@runCatching
                val cipher = org.signal.libsignal.protocol.SessionCipher(store, addr(c.uid))
                val ct = cipher.encrypt(payload.toString().toByteArray(Charsets.UTF_8))
                val env = Envelope(
                    kind = Envelope.Kind.MSG,
                    senderTag = Envelope.tagOf(b64(me.identityKey().serialize())),
                    seq = 0,
                    ctType = ct.type,
                    ciphertext = b64(ct.serialize()),
                    mid = mid,          // 保持原 mid：接收侧靠它去重，不会重复显示
                )
                if (transmitBatched(msgTopic(c.mailbox), env.toJson())) sent++
            }
        }
        if (rows.isNotEmpty()) kvPutLong("resend.cursor", rows.last().first)
        if (sent > 0) android.util.Log.i("LCSRX", "回补未确认消息 $sent 条（游标到 ${rows.lastOrNull()?.first}）")
        sent
    }

    suspend fun resendPending(): Int = withContext(Dispatchers.IO) {
        var n = 0
        val rows = db.readableDatabase.rawQuery(
            "SELECT rid,cid,payload FROM messages WHERE dir=0 AND state IN (0,1) ORDER BY rid",
            null
        )
        val list = ArrayList<Triple<Long, String, ByteArray>>()
        rows.use { while (it.moveToNext()) list.add(Triple(it.getLong(0), it.getString(1), it.getBlob(2))) }
        var sentThisRound = 0
        for ((rid, cid, payload) in list) {
            // 单轮最多重发 10 条：避免积压几十条时一次性打爆限流
            if (sentThisRound >= 10) break
            val c = contact(cid) ?: continue
            val o = JSONObject(FieldCrypto.decStr(payload))
            // 超过 7 天还发不出去：放弃重试，标成失败，否则会永远卡在「待发送」
            val ts = o.optLong("ts", 0L)
            if (ts > 0L && System.currentTimeMillis() - ts > 7L * 24 * 3600_000L) {
                updateState(rid, 4)
                android.util.Log.w("LCSRX", "消息超 7 天未送达，放弃 rid=$rid")
                continue
            }
            val env = Envelope(
                kind = Envelope.Kind.MSG,
                senderTag = Envelope.tagOf(b64(me.identityKey().serialize())),
                seq = o.optLong("q"),
                ctType = o.optInt("t"),
                ciphertext = o.getString("c"),
                mid = o.optString("m", UUID.randomUUID().toString()),
            )
            if (transmit(msgTopic(c.mailbox), env.toJson())) {
                updateState(rid, 1)
                sentThisRound++
                n++
            }
        }
        n
    }

    // ---------------- 接收 ----------------

    
/** 只从解密载荷里取控制类型名，用于日志；绝不把正文写进 logcat。 */
private fun ctlNameOf(payload: String): String {
    if (!payload.startsWith("{")) return "<msg>"
    return runCatching {
        JSONObject(payload).optString("ctl", "<msg>").take(24)
    }.getOrDefault("<msg>")
}

/** 处理一条从自己信箱取到的信封。返回是否产生了新消息。 */
    suspend fun onEnvelope(raw: String): Boolean {
        // 批量包：逐条递归处理，任一条成功即视为有新内容
        val probe = runCatching { JSONObject(raw) }.getOrNull()
        if (probe != null && probe.has("b")) {
            val arr = runCatching { probe.getJSONArray("b") }.getOrNull() ?: return false
            var any = false
            for (i in 0 until arr.length()) {
                if (onEnvelope(arr.getString(i))) any = true
            }
            return any
        }
        return onEnvelopeOne(raw)
    }

    private suspend fun onEnvelopeOne(raw: String): Boolean = rxMutex.withLock {
        android.util.Log.i("LCSRX", "onEnvelopeOne 进入 len=${raw.length}")
        withContext(Dispatchers.IO) {
            val env = Envelope.parse(raw) ?: run {
                android.util.Log.w("LCSRX", "信封解析失败: ${raw.take(60)}")
                return@withContext false
            }
            // 只查重，不在这里写入：解密失败（例如棘轮暂时不可用）时必须允许后续重试
            if (env.mid.isNotEmpty()) {
                synchronized(seenMids) {
                    if (seenMids.containsKey(env.mid)) {
                        android.util.Log.i("LCSRX", "mid 已处理过，跳过 ${env.mid.take(8)}")
                        return@withContext false
                    }
                }
            }
            fun markSeen() {
                if (env.mid.isNotEmpty()) synchronized(seenMids) { seenMids[env.mid] = true }
            }
            android.util.Log.i("LCSRX", "收到信封 kind=${env.kind} tag=${env.senderTag.take(8)} seq=${env.seq}")
            if (env.kind == Envelope.Kind.REQ) {
                val plain = Sealed.open(env.ciphertext)
                if (plain == null) {
                    android.util.Log.w("LCSRX", "添加请求无法解开（非发给本机）")
                    return@withContext false
                }
                runCatching {
                    val o = JSONObject(String(plain, Charsets.UTF_8))
                    // 入群申请走同一个信箱：不需要预先建立 Signal 会话，一定能收到
                    if (o.optString("ctl") == "group-join-request") {
                        val gidR = o.optString("gid")
                        val uidR = o.optString("uid")
                        val gR = group(gidR)
                        if (gR != null && isOwner(gR) && !gR.members.any { it.uid == uidR }) {
                            val rejR = kvGetLong("gjr.$gidR.$uidR")
                            val recent = rejR > 0L && System.currentTimeMillis() - rejR < 3600_000L
                            if (!recent) {
                                val tsR = o.optLong("ts", System.currentTimeMillis())
                                val exR = pendingJoinRequests(gidR).firstOrNull { it.uid == uidR }
                                if (exR == null || exR.ts < tsR) {
                                    saveJoinReq(
                                        JoinReq(
                                            gid = gidR,
                                            uid = uidR,
                                            name = o.optString("n", "申请者"),
                                            mailbox = o.optString("mb", ""),
                                            ts = tsR,
                                            code = o.optString("code", ""),
                                        )
                                    )
                                    pendingJoinNotice = "${o.optString("n", "有人")} 申请加入「${gR.name}」"
                                    bumpUi()
                                    android.util.Log.i(
                                "LCSGRP",
                                "ECIES 收到入群申请 uid=${uidR.take(12)} → ${gR.name} gid=$gidR " +
                                "我是否群主=${isOwner(gR)} 已在群=${gR.members.any { it.uid == uidR }}"
                            )
                                }
                            }
                        } else {
                            android.util.Log.w(
                                "LCSGRP",
                                "入群申请被忽略 gid=$gidR 群存在=${group(gidR) != null} " +
                                "是群主=${group(gidR)?.let { isOwner(it) }} " +
                                "已在群=${group(gidR)?.members?.any { it.uid == o.optString("uid") }}"
                            )
                        }
                        return@withContext false
                    }
                    // 群邀请：走 ECIES 请求信箱，收到后存进待接受列表
                    if (o.optString("ctl") == "group-invite") {
                        val gidI = o.optString("gid")
                        if (gidI.isNotEmpty() && group(gidI) == null) {
                            val arrI = o.optJSONArray("members")
                            val memI = ArrayList<Group.Member>()
                            if (arrI != null) {
                                for (i in 0 until arrI.length()) {
                                    val m = arrI.optJSONObject(i) ?: continue
                                    val u = m.optString("u")
                                    if (u.isNotEmpty()) {
                                        memI.add(Group.Member(u, m.optString("n", "成员")))
                                    }
                                }
                            }
                            saveGroupInvite(
                                GroupInvite(
                                    gid = gidI,
                                    name = o.optString("name", "群聊"),
                                    topic = o.optString("topic", "lcs-grp-$gidI"),
                                    members = memI,
                                    fromName = o.optString("from", "群主"),
                                    skdmB64 = "",
                                    ts = o.optLong("sq", System.currentTimeMillis()),
                                    ownerUid = o.optString("owner", ""),
                                )
                            )
                            bumpUi()
                            android.util.Log.i("LCSGRP", "ECIES 收到群邀请：${o.optString("name")} gid=$gidI")
                        }
                        return@withContext false
                    }
                    // 对方告诉我「你被删了」：ECIES 通道，不依赖会话
                    if (o.optString("ctl") == "deleted") {
                        val who = o.optString("uid", "")
                        val cc = contactByUid(who)
                        if (cc != null) {
                            markPeerDeleted(cc.id)
                        }
                        pendingDeleteNotice = "对方已将你删除，需要重新添加才能继续聊天"
                        bumpUi()
                        android.util.Log.i("LCSRX", "ECIES 收到删除通知 uid=${who.take(12)}")
                        return@withContext false
                    }
                    // 群主同意 / 拒绝：同样走这里，保证必达
                    val ctlR2 = o.optString("ctl")
                    if (ctlR2 == "group-join-approve" || ctlR2 == "group-join-reject") {
                        val ctlObj = o
                        handleGroupCtl(
                            contactByUid(o.optString("owner", "")) ?: run {
                                // 群主可能还不是联系人：用申请人自己构造一个占位不现实，
                                // 直接就地处理，不走联系人校验
                                return@withContext handleJoinReplyDirect(ctlObj)
                            },
                            ctlObj
                        )
                        return@withContext false
                    }
                    val req = PendingReq(
                        uid = o.getString("uid"),
                        mailbox = o.optString("mb", ""),
                        name = o.optString("n", "新联系人"),
                        bundle = o.optString("b", ""),
                        ts = o.optLong("ts", 0),
                    )
                    savePending(req)
                    markSeen()
                    android.util.Log.i("LCSRX", "收到添加请求：${req.uid.take(12)}…")
                }
                return@withContext false
            }

            if (env.kind == Envelope.Kind.ACCEPT) {
                val plain = Sealed.open(env.ciphertext)
                if (plain == null) {
                    android.util.Log.w("LCSRX", "接受回执无法解开")
                    return@withContext false
                }
                runCatching {
                    val o = JSONObject(String(plain, Charsets.UTF_8))
                    val peerUid = o.getString("uid")
                    val peerMb = o.getString("mb")
                    val peerName = o.optString("n", "").ifEmpty { "新联系人 " + peerUid.takeLast(4) }

                    if (contactByUid(peerUid) == null) {
                        contactByUid(peerUid)
                        onWantPresence?.invoke(peerMb)
                        upsertContact(
                            Contact(
                                id = UUID.randomUUID().toString().replace("-", "").substring(0, 16),
                                name = "",
                                nickname = peerName,
                                uid = peerUid,
                                mailbox = peerMb,
                                tag = Envelope.tagOf(peerUid),
                                outSeq = System.currentTimeMillis() / 1000L,
                                lastRecv = 0,
                            )
                        )
                    }
                    dropOutReq(peerUid)
                    kvPutLong("seen." + peerUid.hashCode(), System.currentTimeMillis())
                    android.util.Log.i("LCSRX", "对方已接受，建档：$peerName")
                }
                return@withContext false
            }

            if (env.kind == Envelope.Kind.PING) {
                val pc = contactByTag(env.senderTag)
                if (pc != null) {
                    touchSeen(pc.id)
                    // 昵称同步：只在本地仍是「自动生成的名字」时才采用对方昵称，
                    // 手动改过的备注优先级更高，不会被覆盖。
                    if (env.ciphertext.isNotBlank() && pc.name.startsWith("新联系人")) {
                        upsertContact(pc.copy(name = env.ciphertext.take(30)))
                        android.util.Log.i("LCSRX", "对方昵称同步为 ${env.ciphertext.take(30)}")
                    }
                }
                return@withContext false
            }

            // 信封里没有发送者身份，只能靠标签匹配已建档的联系人。
            // 未匹配到说明对方从未与我交换过邀请串——直接丢弃，不猜测身份。
            val c: Contact = contactByTag(env.senderTag) ?: run {
                // 可能是我删掉的人：查墓碑，回一句通知，让他知道被删了
                val tomb = runCatching { kvGetStr("tomb." + env.senderTag) }.getOrNull()
                if (tomb != null) {
                    runCatching {
                        val o = JSONObject(tomb)
                        val ts = o.optLong("ts", 0L)
                        if (System.currentTimeMillis() - ts < 24 * 3600_000L) {
                            val uid = o.optString("uid")
                            val mb = o.optString("mb")
                            if (uid.isNotEmpty() && mb.isNotEmpty()) {
                                CoroutineScope(Dispatchers.IO).launch {
                                    runCatching { sendDeletedNotice(uid, mb) }
                                }
                            }
                        }
                    }
                    android.util.Log.i("LCSRX", "墓碑命中，已回复删除通知 tag=${env.senderTag.take(8)}")
                } else {
                    android.util.Log.w(
                        "LCSRX",
                        "未知标签 ${env.senderTag.take(8)}，无对应联系人，丢弃（需先交换邀请串）"
                    )
                }
                return@withContext false
            }

            kvPutLong("net.rx", System.currentTimeMillis())
            touchSeen(c.id)
            if (env.kind == Envelope.Kind.GROUP) {
                // 旧版 Sender Key 群消息已停用
                return@withContext false
            }
            if (env.kind == Envelope.Kind.ACK) {
                markSeen()
                markDeliveredUpTo(c, env.seq)
                return@withContext false
            }

            // 只按「清理水位」过滤，不按 lastRecv 过滤。
            // lastRecv 是已收到的最大序号，中继不保证顺序：若 3/4 晚于 5 到达，
            // 用 lastRecv 过滤会把它们当成重复丢掉——那是真实的消息丢失。
            if (env.seq > 0 && isDeleted(c.id, env.seq)) {
                return@withContext false
            }
            val clearAt = getClearWatermark(c.id)
            if (env.seq > 0 && clearAt > 0 && env.seq <= clearAt) {
                android.util.Log.i("LCSRX", "seq=${env.seq} 不高于清理水位 $clearAt，丢弃")
                return@withContext false
            }

            try {
                val a = addr(c.uid)
                val cipher = org.signal.libsignal.protocol.SessionCipher(store, a)
                val plain: ByteArray = if (env.ctType == CiphertextMessage.PREKEY_TYPE.toInt()) {
                    cipher.decrypt(PreKeySignalMessage(b64d(env.ciphertext)))
                } else {
                    cipher.decrypt(SignalMessage(b64d(env.ciphertext)))
                }
                val rawText = String(plain, Charsets.UTF_8)
                var text = rawText
                var recvImg: JSONObject? = null
                var recvFile: JSONObject? = null
                if (rawText.startsWith("{")) {
                    runCatching {
                        val po = JSONObject(rawText)
                        text = po.optString("t", rawText)
                        recvImg = po.optJSONObject("img")
                        recvFile = po.optJSONObject("file")     // ← 之前漏了
                    }
                }
                markSeen()
                if (text.length < 200 && text.contains("ctl")) {
                    android.util.Log.i("LCSRX", "解密后 ctl=${ctlNameOf(text)}")
                }

                // 控制指令走加密通道下发，必须由会话密钥认证
                val ctl = runCatching { JSONObject(text) }.getOrNull()
                if (ctl != null && ctl.optString("ctl").startsWith("group-")) {
                    handleGroupCtl(c, ctl)
                    return@withContext false
                }
                if (ctl != null && ctl.optString("ctl") == "deleted") {
                    markPeerDeleted(c.id)
                    pendingDeleteNotice = "对方已将你删除，需要重新添加才能继续聊天"
                    android.util.Log.i("LCSRX", "对方删除了你：${c.name}")
                    return@withContext false
                }
                if (ctl != null && ctl.optString("ctl") == "avatar") {
                    onAvatarPart(c, ctl)
                    return@withContext false
                }
                if (ctl != null && ctl.optString("ctl") == "rename") {
                    val newName = ctl.optString("n", "").take(30)
                    // 只有用户没手动改过备注时才跟着变
                    if (newName.isNotEmpty()) {
                        // 只更新「对方昵称」，本机备注不受影响
                        upsertContact(c.copy(nickname = newName))
                        // 群成员表里的名字也同步
                        groups().forEach { g ->
                            val idx = g.members.indexOfFirst { it.uid == c.uid }
                            if (idx >= 0 && g.members[idx].name != newName) {
                                val nm2 = g.members.toMutableList()
                                nm2[idx] = Group.Member(c.uid, newName)
                                saveGroup(g.copy(members = nm2))
                            }
                        }
                        android.util.Log.i("LCSRX", "对方昵称更新：$newName")
                    }
                    return@withContext false
                }
                if (ctl != null && ctl.optString("ctl") == "profile-sync") {
                    // 对方更新了头像/昵称：立刻拉一次快照，并且这条不能落库
                    val fromUid = ctl.optString("fm", c.uid)
                    kotlinx.coroutines.CoroutineScope(Dispatchers.IO).launch {
                        runCatching {
                            val items = ntfy.pollOnce(profileTopic(fromUid), null)
                            val best = items.mapNotNull { (_, body) ->
                                runCatching { JSONObject(body) }.getOrNull()
                            }.maxByOrNull { it.optLong("ts", 0L) } ?: return@launch
                            val u = best.optString("u", "")
                            if (u.isNotEmpty() && u != fromUid) return@launch
                            val cc = contactByUid(fromUid) ?: return@launch
                            val nk = best.optString("n", "").trim()
                            if (nk.isNotEmpty() && nk != cc.nickname && !nk.startsWith("用户")) {
                                upsertContact(cc.copy(nickname = nk))
                            }
                            val av = best.optString("a", "")
                            if (av.isNotEmpty()) {
                                val bytes = runCatching {
                                    android.util.Base64.decode(av, android.util.Base64.NO_WRAP)
                                }.getOrNull()
                                if (bytes != null && bytes.isNotEmpty()) saveThumb(cc.id, bytes)
                            }
                            bumpUi()
                            android.util.Log.i("LCSPROF", "收到同步通知，已更新 ${displayName(cc)}")
                        }
                    }
                    return@withContext false
                }
                if (ctl != null && ctl.optString("ctl") == "confirm") {
                    setConfirmed(c.id, true)
                    android.util.Log.i("LCSRX", "对方已确认：${c.name}")
                    return@withContext false
                }
                if (ctl != null && ctl.optString("ctl") == "recall") {
                    val q = ctl.optLong("q", 0L)
                    if (q > 0) {
                        val set = deletedSet(c.id)
                        set.add(q)
                        saveDeletedSet(c.id, set)
                        db.writableDatabase.execSQL(
                            "DELETE FROM messages WHERE cid=? AND seq=? AND dir=1",
                            arrayOf(c.id, q)
                        )
                        android.util.Log.i("LCSRX", "对端撤回 seq=$q")
                    }
                    return@withContext false
                }

                val ts = System.currentTimeMillis()

                val ttl = getBurnTtl(c.id)
                val burnAt = if (ttl > 0) ts + ttl * 1000L else 0L
                val ridNew = insertMessage(
                    c.id, outgoing = false, state = 3, seq = env.seq,
                    ctType = env.ctType, ct = env.ciphertext, ts = ts, text = text,
                    burnAt = burnAt, img = recvImg, mid = env.mid, file = recvFile
                )
                // -1 表示这封信已经收过（重启后靠数据库去重）
                if (ridNew < 0) {
                    android.util.Log.i("LCSRX", "重复信封（数据库去重）mid=${env.mid.take(8)}")
                    return@withContext false
                }

                if (activeChat != c.id) bumpUnread(c.id)
                lastIncoming = Triple(c.id, displayName(c), text)
                // 带图消息：后台把附件拉回来解密缓存
                val imgObj = recvImg
                if (imgObj != null) {
                    val rid2 = ridNew
                    if (rid2 > 0) {
                        CoroutineScope(Dispatchers.IO).launch {
                            runCatching {
                                val url = imgObj.optString("u")
                                val k = imgObj.optString("k")
                                val iv = imgObj.optString("i")
                                if (url.isEmpty()) {
                                    android.util.Log.w("LCSIMG", "图片缺少 URL rid=$rid2")
                                    return@runCatching
                                }
                                val blob = dev.lcs.msg.net.Blob.download(url)
                                if (blob == null) {
                                    android.util.Log.w("LCSIMG", "附件下载失败 rid=$rid2 url=${url.take(60)}")
                                    return@runCatching
                                }
                                val jpeg = ImageBox.open(blob, k, iv)
                                if (jpeg == null) {
                                    android.util.Log.w("LCSIMG", "图片解密失败 rid=$rid2 blob=${blob.size}B")
                                    return@runCatching
                                }
                                saveImageCache(rid2, jpeg)
                                android.util.Log.i("LCSIMG", "收到图片 ${jpeg.size}B rid=$rid2")
                            }.onFailure {
                                android.util.Log.e("LCSIMG", "图片处理异常 rid=$rid2：${it.message}")
                            }
                        }
                    }
                }
                if (env.seq > c.lastRecv) {
                    c.lastRecv = env.seq
                    upsertContact(c)
                }
                // 回 ACK，让对端把本地记录标记为已送达
                sendAck(c, c.lastRecv)
                true
            } catch (e: org.signal.libsignal.protocol.DuplicateMessageException) {
                android.util.Log.i("LCSRX", "重复消息，忽略")
                false
            } catch (e: org.signal.libsignal.protocol.UntrustedIdentityException) {
                // 对端换了设备/重装：身份公钥变了，此前比对过的安全码已失效
                android.util.Log.w("LCSRX", "对端身份已变更，拒绝解密：${c.uid.take(12)}…")
                setVerified(c.id, false)
                kvPutLong("idwarn." + c.id, System.currentTimeMillis())
                false
            } catch (e: Exception) {
                android.util.Log.w("LCSRX", "解密失败 ${e.javaClass.simpleName}: ${e.message}")
                false
            }
        }
    }

    private suspend fun sendAck(c: Contact, upto: Long) {
        if (upto <= 0 || c.mailbox.isEmpty()) return
        val env = Envelope(
            kind = Envelope.Kind.ACK,
            senderTag = Envelope.tagOf(b64(me.identityKey().serialize())),
            seq = upto,
            ctType = 0,
            ciphertext = "",
            mid = UUID.randomUUID().toString(),
        )
        // ACK 也要能跨离线送达（回 ACK 时对方可能已下线），
        // 所以走 ntfy；但通过批量队列与普通消息合并，不额外占请求数。
        val ok = transmitBatched(msgTopic(c.mailbox), env.toJson())
        android.util.Log.i("LCSRX", "ACK upto=$upto publish=$ok")
    }

    private fun markDeliveredUpTo(c: Contact, upto: Long) {
        // 只把「序号不超过对端已确认位置」的消息标记为送达。
        // 之前无条件全表更新，会把我方尚未到达的后续消息也谎报成已送达。
        if (upto <= 0) return
        db.writableDatabase.execSQL(
            "UPDATE messages SET state=2 WHERE cid=? AND dir=0 AND state=1 AND seq > 0 AND seq <= ?",
            arrayOf(c.id, upto)
        )
    }

    // ---------------- 存储 ----------------

    private fun insertMessage(
        cid: String, outgoing: Boolean, state: Int, seq: Long,
        ctType: Int, ct: String, ts: Long, text: String, burnAt: Long = 0L,
        img: JSONObject? = null, mid: String = "", sender: String = "",
        file: JSONObject? = null,
    ): Long {
        val payload = JSONObject()
            .put("q", seq)
            .put("t", ctType)
            .put("c", ct)
            .put("ts", ts)
            .put("p", text)
            .put("m", UUID.randomUUID().toString())
            .apply { if (img != null) put("img", img) }
            .apply { if (file != null) put("file", file) }
            .toString()
        val cv = android.content.ContentValues()
        cv.put("cid", cid)
        cv.put("dir", if (outgoing) 0 else 1)
        cv.put("state", state)
        cv.put("burn_at", burnAt)
        cv.put("seq", seq)
        if (mid.isNotEmpty()) cv.put("mid", mid)
        if (sender.isNotEmpty()) cv.put("sender", sender)
        cv.put("payload", FieldCrypto.encStr(payload))
        // 唯一索引冲突（同一封信重复处理）会返回 -1，调用方据此跳过后续处理
        return db.writableDatabase.insertWithOnConflict(
            "messages", null, cv, android.database.sqlite.SQLiteDatabase.CONFLICT_IGNORE
        )
    }

    private fun updateState(rid: Long, state: Int) {
        db.writableDatabase.execSQL("UPDATE messages SET state=? WHERE rid=?", arrayOf(state, rid))
    }

    fun getMessage(rid: Long): Msg? =
        db.readableDatabase.rawQuery(
            "SELECT rid,cid,dir,state,payload,burn_at,sender,mid FROM messages WHERE rid=?", arrayOf(rid.toString())
        ).use { if (it.moveToFirst()) decodeMsg(it) else null }

    fun messages(cid: String, limit: Int = 300): List<Msg> {
        if (blank()) return emptyList()
        val out = ArrayList<Msg>()
        db.readableDatabase.rawQuery(
            "SELECT rid,cid,dir,state,payload,burn_at,sender,mid FROM messages WHERE cid=? ORDER BY rid DESC LIMIT ?",
            arrayOf(cid, limit.toString())
        ).use { while (it.moveToNext()) out.add(decodeMsg(it)) }
        out.reverse()
        return out
    }

    private fun decodeMsg(c: android.database.Cursor): Msg {
        val o = JSONObject(FieldCrypto.decStr(c.getBlob(4)))
        return Msg(
            rid = c.getLong(0),
            cid = c.getString(1),
            outgoing = c.getInt(2) == 0,
            state = c.getInt(3),
            seq = o.optLong("q"),
            ctType = o.optInt("t"),
            ct = o.optString("c", ""),
            ts = o.optLong("ts"),
            text = o.optString("p", ""),
            burnAt = c.getLong(5),
            sender = runCatching { c.getString(6) ?: "" }.getOrDefault(""),
            mid = runCatching { c.getString(7) ?: "" }.getOrDefault(""),
            imgUrl = o.optJSONObject("img")?.optString("u"),
            imgKey = o.optJSONObject("img")?.optString("k"),
            imgIv = o.optJSONObject("img")?.optString("i"),
            imgSize = o.optJSONObject("img")?.optInt("s") ?: 0,
            fileName = o.optJSONObject("file")?.optString("n", "") ?: "",
            fileSize = o.optJSONObject("file")?.optLong("s", 0L) ?: 0L,
            fileUrl = o.optJSONObject("file")?.optString("u"),
            fileKey = o.optJSONObject("file")?.optString("k"),
            fileIv = o.optJSONObject("file")?.optString("i"),
        )
    }

    /**
     * 清空全部本地消息并物理压实。
     *
     * 关键设计：**不清除 sessions（棘轮状态）与 contacts.lastRecv 水位**。
     * 因此中继缓存里残留的旧消息在补拉时会因为 seq <= lastRecv 被直接丢弃，
     * 棘轮也会把已解过的消息判为重复——"清理后不再回溯"由此成立。
     */
    fun clearAllMessages(): Int {
        val n = db.readableDatabase.rawQuery("SELECT COUNT(*) FROM messages", null).use {
            if (it.moveToFirst()) it.getInt(0) else 0
        }
        // 清理前先给每个会话记下「已收到的最大序号」作为水位，
        // 之后中继缓存重放的旧消息一律挡在门外。
        contacts().forEach { setClearWatermark(it.id, it.lastRecv) }
        // 图片缓存同样属于消息内容：和消息一起清掉并覆零
        runCatching {
            java.io.File(ctx.filesDir, "imgs").listFiles()?.forEach { SecureErase.wipe(it) }
        }
        db.writableDatabase.execSQL("DELETE FROM messages")
        runCatching {
            // WAL 里可能残留已删除的旧页，先合并并截断，再压缩主库
            db.writableDatabase.rawQuery("PRAGMA wal_checkpoint(TRUNCATE)", null).use { it.moveToFirst() }
            db.writableDatabase.execSQL("VACUUM")
        }
        return n
    }

    /** 只清空某个会话的消息，水位同样保留。 */
    fun clearMessages(cid: String): Int {
        val n = db.readableDatabase.rawQuery(
            "SELECT COUNT(*) FROM messages WHERE cid=?", arrayOf(cid)
        ).use { if (it.moveToFirst()) it.getInt(0) else 0 }
        contact(cid)?.let { setClearWatermark(cid, it.lastRecv) }
        dropMessagesFor(cid)
        runCatching {
            // WAL 里可能残留已删除的旧页，先合并并截断，再压缩主库
            db.writableDatabase.rawQuery("PRAGMA wal_checkpoint(TRUNCATE)", null).use { it.moveToFirst() }
            db.writableDatabase.execSQL("VACUUM")
        }
        return n
    }

    // ---------------- 单向添加（需对方确认） ----------------

    data class PendingReq(
        val uid: String,
        val mailbox: String,
        val name: String,
        val bundle: String,
        val ts: Long,
    )

    private fun reqKey(uid: String): String =
        "req." + java.security.MessageDigest.getInstance("SHA-256")
            .digest(uid.toByteArray(Charsets.UTF_8))
            .copyOfRange(0, 12).joinToString("") { String.format("%02x", it) }

    fun pendingRequests(): List<PendingReq> {
        if (blank()) return emptyList()
        val out = ArrayList<PendingReq>()
        db.readableDatabase.rawQuery("SELECT v FROM kv WHERE k LIKE 'req.%'", null).use { c ->
            while (c.moveToNext()) {
                runCatching {
                    val o = JSONObject(FieldCrypto.decStr(c.getBlob(0)))
                    out.add(
                        PendingReq(
                            uid = o.getString("uid"),
                            mailbox = o.getString("mb"),
                            name = o.optString("n", "新联系人"),
                            bundle = o.getString("b"),
                            ts = o.optLong("ts", 0),
                        )
                    )
                }
            }
        }
        return out.sortedByDescending { it.ts }
    }

    private fun dropPending(uid: String) {
        db.writableDatabase.execSQL("DELETE FROM kv WHERE k=?", arrayOf(reqKey(uid)))
    }

    private fun savePending(req: PendingReq) {
        val body = JSONObject()
            .put("uid", req.uid).put("mb", req.mailbox)
            .put("n", req.name).put("b", req.bundle).put("ts", req.ts)
            .toString()
        db.writableDatabase.execSQL(
            "INSERT OR REPLACE INTO kv(k,v) VALUES(?,?)",
            arrayOf(reqKey(req.uid), FieldCrypto.encStr(body))
        )
    }

    fun rejectRequest(uid: String) {
        dropPending(uid)
        db.writableDatabase.execSQL("DELETE FROM kv WHERE k=?", arrayOf(reqKey(uid)))
    }

    /**
     * 接受添加请求：建档 → 用请求里带的 bundle 立刻完成 X3DH → 发一条确认消息。
     * 对端收到这条能解密的消息，就证明双方身份绑定成功。
     */
    private val acceptLock = Any()

    suspend fun acceptRequest(uid: String): Result<Contact> = withContext(Dispatchers.IO) {
        try {
            synchronized(acceptLock) {
                contactByUid(uid)?.let {
                    dropPending(uid)
                    android.util.Log.i("LCSRX", "已在联系人里，忽略重复接受：${it.nickname}")
                    return@withContext Result.success(it)
                }
            }
            val req = pendingRequests().firstOrNull { it.uid == uid }
                ?: return@withContext Result.failure(IllegalStateException("请求已失效"))

            val c = Contact(
                id = UUID.randomUUID().toString().replace("-", "").substring(0, 16),
                name = "",
                nickname = req.name,
                uid = req.uid,
                mailbox = req.mailbox,
                tag = Envelope.tagOf(req.uid),
                outSeq = 0,
                lastRecv = 0,
            )
            upsertContact(c)
            onWantPresence?.invoke(c.mailbox)

            // 直接按邀请串里的身份去拉对端目录并建会话（内部会校验身份一致）
            if (!ensureSession(c)) {
                android.util.Log.w("LCSRX", "接受请求后建会话失败：目录不可达")
            }

            rejectRequest(uid)

            // 回一条 ECIES 加密的接受回执：对方此时还没有我的联系人记录，
            // 只能用他自己的身份私钥解开，据此建档。
            runCatching {
                val payload = JSONObject()
                    .put("uid", b64(me.identityKey().serialize()))
                    .put("mb", me.mailbox)
                    .put("n", myName().ifEmpty { c.name })
                    .toString()
                val sealed = Sealed.seal(uid, payload.toByteArray(Charsets.UTF_8))
                if (sealed != null) {
                    transmit(
                        reqTopicOf(c.mailbox),
                        Envelope(
                            kind = Envelope.Kind.ACCEPT,
                            senderTag = "",
                            seq = 0, ctType = 0,
                            ciphertext = sealed,
                            mid = UUID.randomUUID().toString(),
                        ).toJson()
                    )
                }
            }
            // 请求只处理一次，否则每次轮询都会重复"接受"并重复建档
            dropPending(uid)
            // 我点了接受，这就是「已确认」；再回一条 REQ 让对方也变已确认
            setConfirmed(c.id, true)
            runCatching {
                sendAddRequest(
                    uid, req.mailbox,
                    myName().ifEmpty { "用户" + b64(me.identityKey().serialize()).takeLast(4) },
                    isAck = true,
                )
            }
            sendText(c.id, "已接受你的添加请求")
            Result.success(c)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    /** 向已知道身份公钥与信箱的对端发送加密的添加请求。 */
    /** 通过 ECIES 直接告诉对方「你被删了」，不依赖 Signal 会话。 */
    private suspend fun sendDeletedNotice(peerUid: String, peerMailbox: String) {
        runCatching {
            val payload = JSONObject()
                .put("ctl", "deleted")
                .put("uid", b64(me.identityKey().serialize()))
                .put("fm", b64(me.identityKey().serialize()))
                .put("sq", System.currentTimeMillis())
                .put("n", myName().ifEmpty { "" })
                .toString()
            val sealed = Sealed.seal(peerUid, payload.toByteArray(Charsets.UTF_8)) ?: return@runCatching
            val env = Envelope(
                kind = Envelope.Kind.REQ,
                senderTag = "",
                seq = 0,
                ctType = 0,
                ciphertext = sealed,
                mid = UUID.randomUUID().toString(),
            )
            transmit(reqTopicOf(peerMailbox), env.toJson())
            android.util.Log.i("LCSRX", "已回复删除通知 → ${peerUid.take(12)}")
        }
    }

    suspend fun sendAddRequest(
        peerUid: String,
        peerMailbox: String,
        displayName: String,
        isAck: Boolean = false,
    ): Boolean =
        withContext(Dispatchers.IO) {
            try {
                // 只带最小信息：身份公钥 + 信箱 + 昵称。
                // prekey bundle 有 3~4 KB，塞进来会让整个信封超过 ntfy 单条上限，
                // 对方接受后会自己去拉目录，不需要在这里传。
                // 扫码标记：30 分钟内有效
                val qrAt = kvGetLong("qr." + peerUid.take(16))
                val auto = qrAt > 0L && System.currentTimeMillis() - qrAt < 30 * 60_000L
                val payload = JSONObject()
                    .put("uid", b64(me.identityKey().serialize()))
                    .put("mb", me.mailbox)
                    .put("n", displayName)
                    .put("auto", if (auto) 1 else 0)
                    .put("ts", System.currentTimeMillis())
                    // sq：单调递增的请求序号，接收方据此去重，不再靠时间窗口
                    .put("sq", System.currentTimeMillis())
                    // ack=1 表示这是「回执」，对方收到后只确认、不再回执，天然打断循环
                    .put("ack", if (isAck) 1 else 0)
                    .toString()
                val sealed = Sealed.seal(peerUid, payload.toByteArray(Charsets.UTF_8))
                if (sealed == null) {
                    android.util.Log.w("LCSRX", "sendAddRequest: 密封失败 uid=${peerUid.take(12)}…")
                    return@withContext false
                }
                val env = Envelope(
                    kind = Envelope.Kind.REQ,
                    senderTag = "",
                    seq = 0,
                    ctType = 0,
                    ciphertext = sealed,
                    mid = UUID.randomUUID().toString(),
                )
                // 同步双发：这里的返回值必须代表「确实送到中继」，不能是「已入队」。
                // 添加好友是低频操作，可靠性优先于省配额。
                val json = env.toJson()
                // 发到「请求信箱」而不是消息信箱：对方用主动轮询拉取，
                // 不依赖 SSE 推送，也不会和消息处理共用同一把锁。
                val ok = transmit(reqTopicOf(peerMailbox), json)
                android.util.Log.i(
                    "LCSADD",
                    "发送申请 → topic=${reqTopicOf(peerMailbox)} ok=$ok"
                )
                android.util.Log.i(
                    "LCSRX",
                    "sendAddRequest → ${peerUid.take(12)}… size=${json.toByteArray().size}B delivered=$ok"
                )
                ok
            } catch (e: Exception) {
                android.util.Log.w("LCSRX", "sendAddRequest 异常 ${e.javaClass.simpleName}: ${e.message}")
                false
            }
        }

    // ---------------- 清理水位 ----------------

    // ---------------- 删除与撤回 ----------------

    /** 已删除/已撤回的序号集合，防止中继重放把它们拉回来。 */
    private fun deletedSet(cid: String): MutableSet<Long> {
        val raw = db.readableDatabase.rawQuery("SELECT v FROM kv WHERE k=?", arrayOf("del.$cid")).use {
            if (it.moveToFirst()) FieldCrypto.decStr(it.getBlob(0)) else null
        } ?: return mutableSetOf()
        return runCatching {
            val arr = org.json.JSONArray(raw)
            val set = mutableSetOf<Long>()
            for (i in 0 until arr.length()) set.add(arr.getLong(i))
            set
        }.getOrDefault(mutableSetOf())
    }

    private fun saveDeletedSet(cid: String, set: Set<Long>) {
        val arr = org.json.JSONArray()
        set.forEach { arr.put(it) }
        db.writableDatabase.execSQL(
            "INSERT OR REPLACE INTO kv(k,v) VALUES(?,?)",
            arrayOf("del.$cid", FieldCrypto.encStr(arr.toString()))
        )
    }

    fun isDeleted(cid: String, seq: Long): Boolean = deletedSet(cid).contains(seq)

    /** 只删本地，不动对端。 */
    /**
     * 立即截断 WAL：把刚删掉的内容从 -wal 文件里拿掉。
     * 异步做（删除是在 UI 回调里调用的），并发写入抢锁时重试几次。
     */
    private fun truncateWalSoon() {
        CoroutineScope(Dispatchers.IO).launch {
            repeat(4) { attempt ->
                val busy = runCatching {
                    db.writableDatabase.rawQuery("PRAGMA wal_checkpoint(TRUNCATE)", null).use { c ->
                        if (c.moveToFirst()) c.getInt(0) else 1
                    }
                }.getOrDefault(1)
                if (busy == 0) return@launch
                kotlinx.coroutines.delay(250L * (attempt + 1))
            }
        }
    }

    fun deleteMessageLocal(rid: Long): Boolean {
        val m = getMessage(rid) ?: return false
        val set = deletedSet(m.cid)
        set.add(m.seq)
        saveDeletedSet(m.cid, set)
        db.writableDatabase.execSQL("DELETE FROM messages WHERE rid=?", arrayOf(rid))
        dropImageCache(rid)
        truncateWalSoon()
        return true
    }

    /**
     * 撤回：两分钟内有效。
     *
     * 走**普通加密消息**而不是明文控制帧——否则任何知道 senderTag 的人都能伪造一条
     * 「删除第 N 条」的请求。现在这条指令必须用会话密钥加密，天然带认证。
     */
    suspend fun recallMessage(rid: Long): Result<Unit> = withContext(Dispatchers.IO) {
        val m = getMessage(rid) ?: return@withContext Result.failure(IllegalStateException("消息不存在"))
        if (!m.outgoing) return@withContext Result.failure(IllegalStateException("只能撤回自己发送的消息"))
        if (System.currentTimeMillis() - m.ts > 120_000L) {
            return@withContext Result.failure(IllegalStateException("超过 2 分钟，无法撤回"))
        }
        val c = contact(m.cid) ?: return@withContext Result.failure(IllegalStateException("联系人不存在"))
        try {
            val a = addr(c.uid)
            val cipher = org.signal.libsignal.protocol.SessionCipher(store, a)
            val payload = JSONObject().put("ctl", "recall").put("q", m.seq).toString()
            val ct = cipher.encrypt(payload.toByteArray(Charsets.UTF_8))
            val env = Envelope(
                kind = Envelope.Kind.MSG,
                senderTag = Envelope.tagOf(b64(me.identityKey().serialize())),
                seq = 0,
                ctType = ct.type,
                ciphertext = b64(ct.serialize()),
                mid = UUID.randomUUID().toString(),
            )
            val ok = transmit(msgTopic(c.mailbox), env.toJson())
            if (!ok) return@withContext Result.failure(IllegalStateException("撤回请求发送失败，对方可能仍保留该消息"))
            deleteMessageLocal(rid)
            Result.success(Unit)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    // ---------------- 头像（密文落盘 + 分片同步） ----------------

    /** 头像分片接收缓冲：cid → (序号 → 分片) */
    private val avatarParts = HashMap<String, MutableMap<Int, String>>()

    /** 把自己的头像分片发给所有联系人（每片 ~2.8KB，避开 ntfy 单条上限）。 */
    /**
     * 头像同步：只更新自己的身份快照（48×48 缩略图，单条消息）。
     * 大图不再逐人推送 —— 那是 N×3 条 ECIES，慢且没必要。
     */
    suspend fun shareAvatarFast(): Int = withContext(Dispatchers.IO) {
        val ok = publishProfile()
        if (!ok) {
            android.util.Log.w("LCSPROF", "头像快照更新失败")
            return@withContext 0
        }
        // 主动提醒联系人立刻拉：否则要等他们下一轮 1 分钟的轮询
        var pinged = 0
        contacts().forEach { c ->
            runCatching {
                val body = JSONObject()
                    .put("ctl", "profile-sync")
                    .put("fm", b64(me.identityKey().serialize()))
                    .put("sq", System.currentTimeMillis())
                    .toString()
                sendControl(c, body)
                pinged++
            }
        }
        android.util.Log.i("LCSPROF", "头像快照已更新，通知 $pinged 位联系人")
        pinged.coerceAtLeast(1)
    }

    suspend fun shareMyAvatar(): Int = withContext(Dispatchers.IO) {
        val myUid = b64(me.identityKey().serialize())
        val av = loadAvatar(myUid) ?: return@withContext 0
        val b64 = android.util.Base64.encodeToString(av, android.util.Base64.NO_WRAP)
        // ntfy 单条上限 4096 字节，3500 是留足信封开销后的安全值
        val chunk = 3500
        val total = (b64.length + chunk - 1) / chunk
        val targets = contacts()
        if (targets.isEmpty()) return@withContext 0

        // 并行发给每个联系人：原来串行时 3 个联系人要等 9 次加密往返
        val results = coroutineScope {
            targets.map { c ->
                async(Dispatchers.IO) {
                    runCatching {
                        for (i in 0 until total) {
                            val piece = b64.substring(i * chunk, minOf((i + 1) * chunk, b64.length))
                            val bodyObj = JSONObject().put("ctl", "avatar")
                                .put("p", i).put("t", total).put("d", piece)
                                .put("fm", myUid)
                                .put("fb", me.mailbox)
                            val sealedAv = Sealed.seal(c.uid, bodyObj.toString().toByteArray(Charsets.UTF_8))
                                ?: continue
                            transmit(
                                reqTopicOf(c.mailbox),
                                Envelope(
                                    kind = Envelope.Kind.REQ,
                                    senderTag = "",
                                    seq = 0,
                                    ctType = 0,
                                    ciphertext = sealedAv,
                                    mid = UUID.randomUUID().toString(),
                                ).toJson()
                            )
                        }
                        true
                    }.getOrDefault(false)
                }
            }.awaitAll()
        }
        val ok = results.count { it }
        android.util.Log.i("LCSRX", "头像同步 → $ok/${targets.size}（$total 片）")
        // 记下这次同步的时间，tick 会用更长的窗口重试没送达的人
        kvPutLong("avatar.synced", System.currentTimeMillis())
        ok
    }

    /** 收到一个头像分片，齐了就落盘。 */
    private fun onAvatarPart(c: Contact, ctl: JSONObject) {
        val p = ctl.optInt("p", -1)
        val t = ctl.optInt("t", 0)
        val d = ctl.optString("d", "")
        if (p < 0 || t <= 0 || d.isEmpty()) return
        val m = avatarParts.getOrPut(c.id) { HashMap() }
        m[p] = d
        if (m.size < t) return
        val sb = StringBuilder()
        for (i in 0 until t) sb.append(m[i] ?: return)
        avatarParts.remove(c.id)
        runCatching {
            val bytes = android.util.Base64.decode(sb.toString(), android.util.Base64.NO_WRAP)
            saveAvatar(c.id, bytes)
            android.util.Log.i("LCSRX", "收到 ${c.name} 的头像（${bytes.size}B）")
        }
    }

    private fun avatarFile(cid: String) = java.io.File(ctx.filesDir, "avatars/$cid.bin")

    fun loadAvatar(cid: String): ByteArray? {
        val f = avatarFile(cid)
        if (!f.exists()) return null
        return runCatching { FieldCrypto.dec(f.readBytes()) }.getOrNull()
    }

    fun saveAvatar(cid: String, jpeg: ByteArray) {
        runCatching {
            val f = avatarFile(cid)
            f.parentFile?.mkdirs()
            f.writeBytes(FieldCrypto.enc(jpeg))
            bumpUi()
        }
    }

    fun dropAvatar(cid: String) {
        runCatching { SecureErase.wipe(avatarFile(cid)) }
        runCatching { SecureErase.wipe(thumbFile(cid)) }
    }

    // ---------------- 图片缓存（密文落盘） ----------------

    private fun imgFile(rid: Long) = java.io.File(ctx.filesDir, "imgs/$rid.bin")

    fun loadImageCache(rid: Long): ByteArray? {
        val f = imgFile(rid)
        if (!f.exists()) return null
        val r = runCatching { FieldCrypto.dec(f.readBytes()) }
        if (r.isFailure) {
            // 密钥不匹配（迁移残留）：删掉这个坏缓存，让上层重新下载
            android.util.Log.w("LCSIMG", "图片缓存解不开 rid=$rid：${r.exceptionOrNull()?.message}")
            runCatching { SecureErase.wipe(f) }
            return null
        }
        return r.getOrNull()
    }

    fun saveImageCache(rid: Long, jpeg: ByteArray) {
        runCatching {
            val f = imgFile(rid)
            f.parentFile?.mkdirs()
            f.writeBytes(FieldCrypto.enc(jpeg))
        }
    }

    /** 图片缓存总量上限 200MB，超出后按最后访问时间清理最旧的。 */
    fun trimImageCache(maxBytes: Long = 200L * 1024 * 1024) {
        runCatching {
            val dir = java.io.File(ctx.filesDir, "imgs")
            val files = dir.listFiles()?.filter { it.isFile } ?: return
            var total = files.sumOf { it.length() }
            if (total <= maxBytes) return
            // 最旧的先删，直到降到上限的 80%
            files.sortedBy { it.lastModified() }.forEach { f ->
                if (total <= maxBytes * 8 / 10) return@forEach
                val len = f.length()
                if (SecureErase.wipe(f)) total -= len
            }
            android.util.Log.i("LCSIMG", "缓存清理后剩余 ${total / 1024 / 1024}MB")
        }
    }

    /**
     * 补全旧群消息的发送者名字。
     * 升级前的消息 sender=''，mid 形如 "g|<gid>|<uid前12位>|<ts>"，据此回查成员表。
     */
    fun backfillGroupSenders(): Int {
        var fixed = 0
        val rows = ArrayList<Pair<Long, String>>()
        runCatching<Unit> {
            val cur = db.readableDatabase.rawQuery(
                "SELECT rid, mid FROM messages WHERE cid LIKE 'g:%' AND sender=''", null
            )
            cur.use { c ->
                while (c.moveToNext()) rows.add(c.getLong(0) to c.getString(1))
            }
        }
        if (rows.isEmpty()) return 0
        for ((rid, mid) in rows) {
            runCatching {
                val parts = mid.split("|")
                if (parts.size < 4) return@runCatching
                val gid = parts[1]
                val uidPrefix = parts[2]
                val g = group(gid) ?: return@runCatching
                val name = if (uidPrefix == "me") myName().ifEmpty { "我" }
                else g.members.firstOrNull { it.uid.take(12) == uidPrefix }?.name ?: ""
                if (name.isEmpty()) return@runCatching
                db.writableDatabase.execSQL(
                    "UPDATE messages SET sender=? WHERE rid=?", arrayOf(name, rid)
                )
                fixed++
            }
        }
        if (fixed > 0) android.util.Log.i("LCSGRP", "补全 $fixed 条旧群消息的发送者")
        return fixed
    }

    fun dropImageCache(rid: Long) {
        runCatching { SecureErase.wipe(imgFile(rid)) }
    }

    // ---------------- 中继实例 ----------------

    /** 启动时把持久化的实例地址装进 NtfyConfig。 */
    fun loadServerConfig() {
        val saved = db.readableDatabase.rawQuery("SELECT v FROM kv WHERE k=?", arrayOf("net.srv")).use {
            if (it.moveToFirst()) FieldCrypto.decStr(it.getBlob(0)) else ""
        }
        val url = dev.lcs.msg.net.NtfyConfig.normalize(saved)
            ?: dev.lcs.msg.net.NtfyClient.DEFAULT_INSTANCE
        dev.lcs.msg.net.NtfyConfig.instance = url
        android.util.Log.i("LCSNET", "实例 = $url")
    }

    fun currentServer(): String = dev.lcs.msg.net.NtfyConfig.instance

    fun setServer(raw: String): Boolean {
        val url = dev.lcs.msg.net.NtfyConfig.normalize(raw) ?: return false
        db.writableDatabase.execSQL(
            "INSERT OR REPLACE INTO kv(k,v) VALUES(?,?)",
            arrayOf("net.srv", FieldCrypto.encStr(url))
        )
        dev.lcs.msg.net.NtfyConfig.instance = url
        return true
    }

    // ---------------- 我方发出的待确认请求 ----------------

    data class OutReq(val uid: String, val mailbox: String, val name: String, val ts: Long)

    private fun outKey(uid: String) = "out." + MessageDigest.getInstance("SHA-256")
        .digest(uid.toByteArray(Charsets.UTF_8))
        .copyOfRange(0, 12).joinToString("") { String.format("%02x", it) }

    fun outgoingRequests(): List<OutReq> {
        if (blank()) return emptyList()
        val out = ArrayList<OutReq>()
        val now = System.currentTimeMillis()
        val expired = ArrayList<String>()
        db.readableDatabase.rawQuery("SELECT v FROM kv WHERE k LIKE 'out.%'", null).use { c ->
            while (c.moveToNext()) {
                runCatching {
                    val o = JSONObject(FieldCrypto.decStr(c.getBlob(0)))
                    val t = o.optLong("t", 0L)
                    val u = o.getString("u")
                    // 超过 7 天还没被接受：清掉，否则首页会永远显示「等待对方接受」
                    if (t > 0L && now - t > 7L * 24 * 3600_000L) {
                        expired.add(u)
                        return@runCatching
                    }
                    out.add(
                        OutReq(
                            uid = u,
                            mailbox = o.getString("m"),
                            name = o.optString("n", ""),
                            ts = t,
                        )
                    )
                }
            }
        }
        expired.forEach { u ->
            runCatching {
                db.writableDatabase.execSQL("DELETE FROM kv WHERE k=?", arrayOf(outKey(u)))
            }
        }
        return out.sortedByDescending { it.ts }
    }

    private fun saveOutReq(r: OutReq) {
        val body = JSONObject().put("u", r.uid).put("m", r.mailbox)
            .put("n", r.name).put("t", r.ts).toString()
        db.writableDatabase.execSQL(
            "INSERT OR REPLACE INTO kv(k,v) VALUES(?,?)",
            arrayOf(outKey(r.uid), FieldCrypto.encStr(body))
        )
    }

    /** 某人的「添加请求信箱」：别人向你发请求时投递到这里。 */
    fun reqTopicOf(mailbox: String) = "lcs-addreq-" + mailbox

    /** 主动拉取投给自己的添加请求（不依赖推送）。 */
    suspend fun pollAddRequests(myMailbox: String, since: String? = null): Int =
        withContext(Dispatchers.IO) {
            if (myMailbox.isEmpty()) return@withContext 0
            // 只取最近 10 分钟内的请求：全量拉会把同一请求反复处理，
            // 界面上看起来就像「重复的申请」。
            // 默认拉最近 12 小时：ntfy 缓存上限就是 12 小时，
            // 用 10 分钟窗口会让离线一段时间的对方永远收不到头像和请求
            val sinceArg = since ?: run {
                val last = kvGetLong("addreq.at")
                val now = System.currentTimeMillis() / 1000L
                // 有上次记录就只看这之后（多留 120 秒重叠，防止边界漏）；
                // 首次或长时间未运行则回看 12 小时（ntfy 缓存上限）
                if (last > 0L && now - last < 43_200L) (last - 120L).toString()
                else (now - 43_200L).toString()
            }
            var n = 0
            runCatching {
                val polled = ntfy.pollOnce(reqTopicOf(myMailbox), sinceArg)
                if (polled.isNotEmpty() || System.currentTimeMillis() % 20 < 2) {
                    android.util.Log.i(
                        "LCSADD",
                        "poll mb=${myMailbox.take(8)} since=$sinceArg 拉到=${polled.size}"
                    )
                }
                if (polled.isNotEmpty()) {
                    kvPutLong("addreq.at", System.currentTimeMillis() / 1000L)
                }
                polled.forEach { (_, body) ->
                    val env = Envelope.parse(body) ?: return@forEach
                    if (env.kind != Envelope.Kind.REQ && env.kind != Envelope.Kind.ACCEPT) {
                        // 兼容：也接受普通信封
                    }
                    val plain = Sealed.open(env.ciphertext) ?: return@forEach
                    val o = runCatching { JSONObject(String(plain, Charsets.UTF_8)) }.getOrNull()
                        ?: return@forEach
                    android.util.Log.i(
                        "LCSADD",
                        "解密成功 ctl=${o.optString("ctl", "<无>")} gid=${o.optString("gid", "").take(8)}"
                    )

                    // ECIES 发来的群邀请：走控制消息处理
                    val ctlType = o.optString("ctl", "")
                    // 控制消息也按 sq 去重：否则 ntfy 缓存里的旧通知会被反复重放，
                    // 表现为「已删除/被移出群聊」的提示不停地弹
                    if (ctlType.isNotEmpty()) {
                        val csq = o.optLong("sq", 0L)
                        val cfrom = o.optString("fm", o.optString("uid", ""))
                        if (csq > 0L && cfrom.isNotEmpty()) {
                            val ck = "ctlsq." + cfrom.take(16)
                            val lastC = kvGetLong(ck)
                            if (csq <= lastC) return@forEach
                            kvPutLong(ck, csq)
                        }
                    }
                    if (ctlType == "avatar") {
                        val fromUid = o.optString("fm", "")
                        var ac = contactByUid(fromUid)
                        if (ac == null) {
                            val fmb = o.optString("fb", "")
                            if (fromUid.isNotEmpty() && fmb.isNotEmpty()) {
                                ac = Contact(
                                    id = UUID.randomUUID().toString().replace("-", "").substring(0, 16),
                                    name = "",
                                    nickname = "联系人",
                                    uid = fromUid,
                                    mailbox = fmb,
                                    tag = Envelope.tagOf(fromUid),
                                    outSeq = System.currentTimeMillis() / 1000L,
                                    lastRecv = 0,
                                )
                                upsertContact(ac)
                            }
                        }
                        ac?.let { onAvatarPart(it, o) }
                        n++
                        return@forEach
                    }
                    if (ctlType.startsWith("group-") || ctlType == "deleted") {
                        val fromUid = o.optString("fm", o.optString("uid", ""))
                        val fromMb = o.optString("fb", o.optString("mb", ""))
                        // 群邀请可能来自还没建档的人：先补一个联系人，否则无法回执
                        var fc = contactByUid(fromUid)
                        if (fc == null && fromUid.isNotEmpty() && fromMb.isNotEmpty()) {
                            fc = Contact(
                                id = UUID.randomUUID().toString().replace("-", "").substring(0, 16),
                                name = "",
                                nickname = o.optString("from", "")
                                    .ifEmpty { o.optString("n", "") }
                                    .ifEmpty { "群成员" },
                                uid = fromUid,
                                mailbox = fromMb,
                                tag = Envelope.tagOf(fromUid),
                                outSeq = System.currentTimeMillis() / 1000L,
                                lastRecv = 0,
                                groupOnly = true,      // 群邀请/审批的临时记录不进联系人列表
                            )
                            upsertContact(fc)
                        }
                        if (fc != null) {
                            handleGroupCtl(fc, o)
                            n++
                        }
                        return@forEach
                    }

                    val uid = o.optString("uid", "")
                    if (uid.isEmpty()) return@forEach

                    // 请求序号去重：只有比上次更大的序号才处理
                    val sq = o.optLong("sq", 0L)
                    if (sq > 0L) {
                        val lastSq = kvGetLong("lastsq." + uid.take(16))
                        if (sq <= lastSq) {
                            android.util.Log.i(
                                "LCSADD",
                                "水位拦截 sq=$sq ≤ lastSq=$lastSq uid=${uid.take(12)}"
                            )
                            return@forEach
                        }
                        kvPutLong("lastsq." + uid.take(16), sq)
                    }
                    val isAck = o.optInt("ack", 0) == 1

                    // 对方主动联系：解除「他删过我」的标记，恢复正常收发
                    contactByUid(uid)?.let { old ->
                        runCatching {
                            db.writableDatabase.execSQL(
                                "DELETE FROM kv WHERE k=?", arrayOf("pdel." + old.id)
                            )
                        }
                    }
                    // 已经建档的人发来 REQ：说明他也加了我 → 直接确认
                    if (env.kind != Envelope.Kind.ACCEPT) {
                        val mine = contactByUid(uid)
                        if (mine != null) {
                            val newName2 = o.optString("n", "").take(12)
                            if (newName2.isNotEmpty() && mine.nickname.startsWith("新联系人")) {
                                upsertContact(mine.copy(nickname = newName2))
                            }
                            setConfirmed(mine.id, true)
                            // 对方发来普通请求 → 回一条回执；本身是回执则不再回
                            val ackMb2 = mine.mailbox
                            if (ackMb2.isNotEmpty() && !isAck) {
                                runCatching {
                                    sendAddRequest(
                                        uid, ackMb2,
                                        myName().ifEmpty { "用户" + b64(me.identityKey().serialize()).takeLast(4) },
                                        isAck = true,
                                    )
                                }
                            }
                            android.util.Log.i("LCSRX", "已建档的人发来请求，直接确认：${mine.nickname}")
                            dropPending(uid)
                            n++
                            return@forEach
                        }
                    }

                    // 这是对方接受我的回执：此时才建档
                    if (env.kind == Envelope.Kind.ACCEPT) {
                        if (contactByUid(uid) == null) {
                            val peerMb = o.optString("mb", "")
                            val peerName = o.optString("n", "").ifEmpty { "新联系人 " + uid.takeLast(4) }
                            upsertContact(
                                Contact(
                                    id = UUID.randomUUID().toString().replace("-", "").substring(0, 16),
                                    name = "",
                                    nickname = peerName,
                                    uid = uid,
                                    mailbox = peerMb,
                                    tag = Envelope.tagOf(uid),
                                    outSeq = System.currentTimeMillis() / 1000L,
                                    lastRecv = 0,
                                )
                            )
                            onWantPresence?.invoke(peerMb)
                            android.util.Log.i("LCSRX", "对方已接受（轮询），建档：$peerName")
                        }
                        contactByUid(uid)?.let { old ->
                            // 占位名用对方的真实昵称替换
                            val newName = o.optString("n", "").take(12)
                            if (newName.isNotEmpty() && old.nickname.startsWith("新联系人")) {
                                upsertContact(old.copy(nickname = newName))
                            }
                            setConfirmed(old.id, true)
                            android.util.Log.i(
                                "LCSADD",
                                "确认成功：${old.nickname} isAck=$isAck ack标志已更新"
                            )
                            // 对方发来的是普通请求 → 回一条「回执」；
                            // 对方发来的本身就是回执 → 不再回，循环到此为止
                            val ackMb = contactByUid(uid)?.mailbox ?: ""
                            if (ackMb.isNotEmpty() && !isAck) {
                                runCatching {
                                    sendAddRequest(
                                        uid, ackMb,
                                        myName().ifEmpty { "用户" + b64(me.identityKey().serialize()).takeLast(4) },
                                        isAck = true,
                                    )
                                }
                            }
                        }
                        dropOutReq(uid)
                        n++
                        return@forEach
                    }

                    if (contactByUid(uid) != null) return@forEach

                    // 1 小时：主要防线是 lastsq（删除时顶到当时时刻，
                    // 缓存里的旧请求永远被 sq 去重跳过），
                    // 这里只需要挡住「删完立刻被同一个人反复刷」这一小段时间。
                    val blk = kvGetLong("blocked." + uid.take(16))
                    val isAuto = o.optInt("auto", 0) == 1
                    if (!isAuto && blk > 0L && System.currentTimeMillis() - blk < 300_000L) {
                        // 只挡 5 分钟内的重放；当面扫码（auto=1）直接放行
                        android.util.Log.i("LCSRX", "忽略刚删除者的请求：${o.optString("n", "")}")
                        return@forEach
                    }
                    if (isAuto && blk > 0L) {
                        // 对方扫码加回来 = 关系重建，清掉标记
                        runCatching {
                            db.writableDatabase.execSQL(
                                "DELETE FROM kv WHERE k=?", arrayOf("blocked." + uid.take(16))
                            )
                        }
                    }
                    // 当面扫码（auto=1）：直接建档，不需要用户再点确认
                    if (o.optInt("auto", 0) == 1) {
                        val peerMb2 = o.optString("mb", "")
                        val peerName2 = o.optString("n", "").ifEmpty { "新联系人 " + uid.takeLast(4) }
                        if (peerMb2.isNotEmpty() && contactByUid(uid) == null) {
                            val nc = Contact(
                                id = UUID.randomUUID().toString().replace("-", "").substring(0, 16),
                                name = "",
                                nickname = peerName2,
                                uid = uid,
                                mailbox = peerMb2,
                                tag = Envelope.tagOf(uid),
                                outSeq = System.currentTimeMillis() / 1000L,
                                lastRecv = 0,
                            )
                            upsertContact(nc)
                            setConfirmed(nc.id, true)
                            runCatching {
                                sendAddRequest(
                                    uid, peerMb2,
                                    myName().ifEmpty { "用户" + b64(me.identityKey().serialize()).takeLast(4) },
                                    isAck = true,
                                )
                            }
                            onWantPresence?.invoke(peerMb2)
                            n++
                            android.util.Log.i("LCSRX", "扫码请求，已直接建档：$peerName2")
                            return@forEach
                        }
                    }

                    // 不自动建档：折叠成「收到一则好友申请」，由用户决定是否接受
                    savePending(
                        PendingReq(
                            uid = uid,
                            mailbox = o.optString("mb", ""),
                            name = o.optString("n", "新联系人"),
                            bundle = "",
                            ts = o.optLong("ts", System.currentTimeMillis()),
                        )
                    )
                    n++
                    android.util.Log.i("LCSRX", "轮询到添加请求：${uid.take(12)}…")
                }
            }
            n
        }

    /** 重发一条已登记的待确认请求。 */
    suspend fun resendAddRequest(uid: String): Boolean = withContext(Dispatchers.IO) {
        val r = outgoingRequests().firstOrNull { it.uid == uid } ?: return@withContext false
        runCatching { sendAddRequest(r.uid, r.mailbox, r.name) }.getOrDefault(false)
    }

    fun dropOutReq(uid: String) {
        db.writableDatabase.execSQL("DELETE FROM kv WHERE k=?", arrayOf(outKey(uid)))
    }

    // ---------------- 邀请码 ----------------

    data class InviteCode(val code: String, val exp: Long, val burn: Int = 0)

    private fun codeKey(code: String): ByteArray =
        MessageDigest.getInstance("SHA-256").digest(("lcs-ic|" + code.uppercase()).toByteArray(Charsets.UTF_8))

    private fun codeTopic(code: String): String =
        "lcs-ic-" + MessageDigest.getInstance("SHA-256")
            .digest(code.uppercase().toByteArray(Charsets.UTF_8))
            .copyOfRange(0, 16).joinToString("") { String.format("%02x", it) }

    private fun icSeal(code: String, plain: ByteArray): ByteArray? = try {
        val key = codeKey(code)
        val c = javax.crypto.Cipher.getInstance("AES/GCM/NoPadding")
        c.init(javax.crypto.Cipher.ENCRYPT_MODE, javax.crypto.spec.SecretKeySpec(key, "AES"))
        c.iv + c.doFinal(plain)
    } catch (e: Exception) {
        null
    }

    private fun icOpen(code: String, blob: ByteArray): ByteArray? = try {
        val key = codeKey(code)
        val iv = blob.copyOfRange(0, 12)
        val ct = blob.copyOfRange(12, blob.size)
        val c = javax.crypto.Cipher.getInstance("AES/GCM/NoPadding")
        c.init(
            javax.crypto.Cipher.DECRYPT_MODE,
            javax.crypto.spec.SecretKeySpec(key, "AES"),
            javax.crypto.spec.GCMParameterSpec(128, iv)
        )
        c.doFinal(ct)
    } catch (e: Exception) {
        null
    }

    /** 生成邀请码：8 位，凭码可在中继上解密出邀请串，到期即失效。 */
    /**
     * 生成邀请码：**纯本地、不联网**，毫秒级返回。
     * 数据要靠 [publishInviteCode] 推到中继后，别人才能兑换。
     */
    fun createInviteCode(hours: Int, burnSec: Int = 0): InviteCode {
        val alphabet = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789"
        val rnd = java.security.SecureRandom()
        val code = (1..8).map { alphabet[rnd.nextInt(alphabet.length)] }.joinToString("")
        val exp = System.currentTimeMillis() + hours * 3600_000L
        // 记下来，便于稍后重试发布
        db.writableDatabase.execSQL(
            "INSERT OR REPLACE INTO kv(k,v) VALUES(?,?)",
            arrayOf("icp.$code", FieldCrypto.encStr("$exp|$burnSec"))
        )
        return InviteCode(code, exp, burnSec)
    }

    /** 列出本地已生成且未过期的邀请码。 */
    fun activeInviteCodes(): List<InviteCode> {
        val out = ArrayList<InviteCode>()
        val now = System.currentTimeMillis()
        db.readableDatabase.rawQuery("SELECT k,v FROM kv WHERE k LIKE 'icp.%'", null).use { c ->
            while (c.moveToNext()) {
                val code = c.getString(0).removePrefix("icp.")
                val raw = FieldCrypto.decStr(c.getBlob(1))
                val exp = raw.substringBefore('|').toLongOrNull() ?: 0L
                val burn = raw.substringAfter('|', "0").toIntOrNull() ?: 0
                if (exp > now) out.add(InviteCode(code, exp, burn))
            }
        }
        return out.sortedByDescending { it.exp }
    }

    /** 把某个已生成的码推到中继。 */
    suspend fun publishInviteCode(code: String): Boolean = withContext(Dispatchers.IO) {
        try {
            val raw = db.readableDatabase.rawQuery("SELECT v FROM kv WHERE k=?", arrayOf("icp.$code")).use {
                if (it.moveToFirst()) FieldCrypto.decStr(it.getBlob(0)) else ""
            }
            val exp = raw.substringBefore('|').toLongOrNull() ?: 0L
            val burn = raw.substringAfter('|', "0").toIntOrNull() ?: 0
            if (exp <= 0L) return@withContext false

            val inv = me.invite(myName())
            val payload = JSONObject()
                .put("inv", inv)
                .put("exp", exp)
                .put("burn", burn)
                .put("ts", System.currentTimeMillis())
                .toString()
            val sealed = icSeal(code, payload.toByteArray(Charsets.UTF_8))
                ?: return@withContext false

            // 单次投递：失败立刻返回，让界面能马上给出反馈
            val ok = ntfy.publishOnce(codeTopic(code), b64(sealed))
            if (ok) {
                runCatching {
                    kvPutStr("icinst." + code.uppercase(), ntfy.currentInstance())
                }
            }
            android.util.Log.i("LCSIC", "发布 $code → $ok (inv ${inv.length}B)")
            ok
        } catch (e: Exception) {
            android.util.Log.w("LCSIC", "发布异常 ${e.javaClass.simpleName}: ${e.message}")
            false
        }
    }

    /** 清空一个邀请码的 topic：一次性码兑换后调用，让它立刻失效。 */
    suspend fun burnInviteCode(code: String) {
        val c = code.trim().uppercase()
        // 用发布时那个实例去删：切换过实例的话打错地方等于没删
        val inst = runCatching { kvGetStr("icinst.$c") }.getOrNull()
        runCatching { ntfy.deleteTopic(codeTopic(c), inst) }
        runCatching { db.writableDatabase.execSQL("DELETE FROM kv WHERE k=?", arrayOf("icp.$c")) }
    }

    /** 用邀请码换取邀请串并建档。 */
    suspend fun redeemInviteCode(code: String): AddResult = withContext(Dispatchers.IO) {
        val clean = code.trim().uppercase()
        require(clean.length == 8) { "邀请码应为 8 位" }
        val topic = codeTopic(clean)
        val items = ntfy.pollOnce(topic, null)
        android.util.Log.i("LCSIC", "兑换 $clean → $topic 拉到 ${items.size} 条")
        if (items.isEmpty()) throw IllegalStateException("邀请码不存在或已过期（对方可能发布失败）")
        // 同一个码可能被发布过多次，以最后一次发布的过期时间为准；
        // 否则早期发布的长效码会让已经过期的码继续可用。
        var bestInv = ""
        var bestExp = 0L
        var bestBurn = 0
        for ((_, body) in items) {
            val plain = icOpen(clean, b64d(body)) ?: continue
            val o = runCatching { JSONObject(String(plain, Charsets.UTF_8)) }.getOrNull() ?: continue
            val e = o.optLong("exp", 0L)
            if (e > bestExp) {
                bestExp = e
                bestInv = o.optString("inv", "")
                bestBurn = o.optInt("burn", 0)
            }
        }
        if (bestInv.isEmpty()) throw IllegalStateException("邀请码无效")
        if (bestExp < System.currentTimeMillis()) {
            android.util.Log.i("LCSIC", "兑换拒绝：exp=$bestExp now=${System.currentTimeMillis()}")
            throw IllegalStateException("邀请码已过期")
        }
        recordCodeUsed(clean)
        val added: AddResult = addByInvite(bestInv)
        if (bestBurn > 0) {
            setBurnTtl(added.contact.id, bestBurn)
            android.util.Log.i("LCSIC", "一次性连接：${added.contact.name} 定时清理 ${bestBurn}s")
        }
        return@withContext added
    }

    // ---------------- 群聊 ----------------

    data class Group(
        val gid: String,
        val name: String,
        val topic: String,
        val members: List<Member>,
        val ver: Long,
        /** 群主身份公钥；为空表示老群（无群主，任何人可管理）。 */
        val ownerUid: String = "",
        /** 被禁言的成员 uid；只有群主能改。 */
        val muted: List<String> = emptyList(),
    ) {
        data class Member(val uid: String, val name: String)
    }

    private fun grpKey(gid: String) = "grp.$gid"

    fun groups(): List<Group> {
        if (blank()) return emptyList()
        val out = ArrayList<Group>()
        db.readableDatabase.rawQuery("SELECT k,v FROM kv WHERE k LIKE 'grp.%'", null).use { c ->
            while (c.moveToNext()) {
                runCatching { out.add(decodeGroup(FieldCrypto.decStr(c.getBlob(1)))) }
            }
        }
        return out.sortedBy { it.name }
    }

    fun group(gid: String): Group? {
        if (gid.isEmpty()) return null
        val raw = db.readableDatabase.rawQuery("SELECT v FROM kv WHERE k=?", arrayOf(grpKey(gid))).use {
            if (it.moveToFirst()) FieldCrypto.decStr(it.getBlob(0)) else null
        } ?: return null
        return runCatching { decodeGroup(raw) }.getOrNull()
    }

    private fun decodeGroup(raw: String): Group {
        val o = JSONObject(raw)
        val arr = o.getJSONArray("m")
        val members = ArrayList<Group.Member>()
        for (i in 0 until arr.length()) {
            val m = arr.getJSONObject(i)
            members.add(Group.Member(m.getString("u"), m.optString("n", "")))
        }
        val muted = ArrayList<String>()
        o.optJSONArray("mu")?.let { a ->
            for (i in 0 until a.length()) muted.add(a.getString(i))
        }
        return Group(
            gid = o.getString("g"),
            name = o.optString("n", "群聊"),
            topic = o.getString("t"),
            members = members,
            ver = o.optLong("v", 1L),
            ownerUid = o.optString("o", ""),
            muted = muted,
        )
    }

    /**
     * 修复历史数据：早期版本没把 ownerUid 写进库，导致所有群读回来都是「无群主」。
     * 只对「群里有我」的群生效，且只在 ownerUid 确实为空时才补。
     */
    fun repairOwnerIfNeeded(): Int {
        var fixed = 0
        val myUid = runCatching { b64(me.identityKey().serialize()) }.getOrNull() ?: return 0
        groups().forEach { g ->
            if (g.ownerUid.isNotEmpty()) return@forEach
            // 判断依据：群状态快照的发布者是群主；本地没有这个信息时，
            // 退而求其次——如果我是唯一成员，基本可以确定是我建的。
            if (g.members.size == 1 && g.members[0].uid == myUid) {
                saveGroup(g.copy(ownerUid = myUid))
                fixed++
                android.util.Log.i("LCSGRP", "修复群主：${g.name}")
            }
        }
        return fixed
    }

    private fun saveGroup(g: Group) {
        val arr = org.json.JSONArray()
        g.members.forEach { arr.put(JSONObject().put("u", it.uid).put("n", it.name)) }
        val mutedArr = org.json.JSONArray()
        g.muted.forEach { mutedArr.put(it) }
        val body = JSONObject()
            .put("g", g.gid).put("n", g.name).put("t", g.topic)
            .put("m", arr).put("v", g.ver)
            .put("o", g.ownerUid)          // ← 之前漏了：读回来永远是空，等于所有群都「无群主」
            .put("mu", mutedArr).toString()
        db.writableDatabase.execSQL(
            "INSERT OR REPLACE INTO kv(k,v) VALUES(?,?)",
            arrayOf(grpKey(g.gid), FieldCrypto.encStr(body))
        )
    }

    /** 群主解散：通知全部成员清掉本地群，然后自己也删。 */
    suspend fun dissolveGroup(gid: String): Result<Unit> = withContext(Dispatchers.IO) {
        val g = group(gid) ?: return@withContext Result.failure(IllegalStateException("群不存在"))
        val myUid = runCatching { b64(me.identityKey().serialize()) }.getOrNull() ?: ""
        if (g.ownerUid.isNotEmpty() && g.ownerUid != myUid) {
            return@withContext Result.failure(IllegalStateException("只有群主可以解散"))
        }
        deleteGroup(gid)
        bumpUi()
        kotlinx.coroutines.CoroutineScope(Dispatchers.IO).launch {
            runCatching { broadcastGroupCtl(g, "group-kick", null, myUid) }
        }
        android.util.Log.i("LCSGRP", "已解散群「${g.name}」")
        Result.success(Unit)
    }

    fun deleteGroup(gid: String) {
        // 同时清掉这个群的旧邀请，否则下次点「加入」还能把人拉回去
        rejectGroupInvite(gid)
        // 群消息只清一次（原来按成员数循环清，既浪费又会重复触发 WAL 截断）
        dropMessagesFor("g:$gid")
        db.writableDatabase.execSQL("DELETE FROM kv WHERE k=?", arrayOf(grpKey(gid)))
        db.writableDatabase.execSQL("DELETE FROM kv WHERE k LIKE ?", arrayOf("gdel.$gid"))
        clearUnread("g:$gid")
    }

    /** libsignal 0.86 用 (地址, distributionId) 定位发送链，distributionId 由群 id 确定性派生。 */
    private fun distId(gid: String): java.util.UUID =
        java.util.UUID.nameUUIDFromBytes(("lcs-grp|" + gid).toByteArray(Charsets.UTF_8))

    /** 创建群：生成本机发送链，并邀请第一个成员。 */
    suspend fun createGroup(name: String, inviteeUids: List<String>): Result<Group> =
        withContext(Dispatchers.IO) {
            try {
                val targets = inviteeUids.distinct().mapNotNull { contactByUid(it) }
                if (targets.isEmpty()) {
                    return@withContext Result.failure(IllegalStateException("请至少选择一位联系人"))
                }
                android.util.Log.i("LCSGRP", "建群开始：${targets.map { it.name }}")

                val gid = UUID.randomUUID().toString().replace("-", "").substring(0, 16)
                val myUid = b64(me.identityKey().serialize())
                val myName = myName().ifEmpty { "我" }

                val g = Group(
                    gid = gid,
                    name = name.trim().take(12).ifEmpty { "新群聊" },
                    topic = "lcs-grp-" + UUID.randomUUID().toString().replace("-", ""),
                    members = listOf(Group.Member(myUid, myName)) +
                        targets.map { Group.Member(it.uid, it.name) },
                    ver = 1L,
                    ownerUid = myUid,
                )
                saveGroup(g)
                runCatching { onGroupCreated?.invoke(g) }

                // 逐个邀请；每个成员各自一条加密的 group-invite
                targets.forEach { t ->
                    runCatching { sendGroupInvite(t, g) }
                        .onFailure { android.util.Log.w("LCSGRP", "邀请失败 ${t.name}: ${it.message}") }
                }
                Result.success(g)
            } catch (e: Exception) {
                Result.failure(e)
            }
        }

    /** 往已有群里加人（当前成员之一发起即可）。 */
    suspend fun addGroupMember(gid: String, contactUid: String): Result<Group> =
        withContext(Dispatchers.IO) {
            val g = group(gid) ?: return@withContext Result.failure(IllegalStateException("群不存在"))
            val t = contactByUid(contactUid)
                ?: return@withContext Result.failure(IllegalStateException("联系人不存在"))
            if (g.members.any { it.uid == t.uid }) {
                return@withContext Result.failure(IllegalStateException("已在群里"))
            }
            // 只发邀请，不立即进群。对方接受后会发 group-join，
            // 那时才把他加进成员表并广播。
            val invited = g.copy(ver = g.ver + 1)
            runCatching { sendGroupInvite(t, invited) }
            // 记一条「已邀请」用于界面提示
            kvPutLong("ginvited." + gid + "." + t.uid, System.currentTimeMillis())
            android.util.Log.i("LCSGRP", "已邀请 ${displayName(t)} 入群 ${g.name}（等待对方确认）")
            Result.success(g)
        }

    /** 禁言 / 解禁（仅群主）。 */
    suspend fun setMuted(gid: String, uid: String, muted: Boolean): Result<Group> =
        withContext(Dispatchers.IO) {
            val g = group(gid) ?: return@withContext Result.failure(IllegalStateException("群不存在"))
            val myUid = b64(me.identityKey().serialize())
            requireOwner(g)?.let {
                return@withContext Result.failure(IllegalStateException(it))
            }
            val gg = g
            if (uid == myUid) {
                return@withContext Result.failure(IllegalStateException("不能禁言自己"))
            }
            val nl = if (muted) (gg.muted + uid).distinct() else gg.muted - uid
            val ng = gg.copy(muted = nl, ver = gg.ver + 1)
            saveGroup(ng)
            bumpUi()                                   // 本地立刻重绘，不等 800ms 轮询
            broadcastGroupCtl(ng, "group-mute", null)
            runCatching { publishGroupState(ng) }
            Result.success(ng)
        }

    // ---------------- 群邀请码（非好友也能入群） ----------------

    fun groupCodeTopic(code: String): String =
        "lcs-ginv-" + MessageDigest.getInstance("SHA-256")
            .digest(("lcs-ginv|" + code.uppercase()).toByteArray(Charsets.UTF_8))
            .copyOfRange(0, 16).joinToString("") { String.format("%02x", it) }

    /** 最近生成的群邀请码（含过期时间），最新的在前。 */
    fun recentGroupCodes(gid: String): List<Pair<String, Long>> {
        val out = ArrayList<Pair<String, Long>>()
        runCatching {
            val raw = db.readableDatabase.rawQuery(
                "SELECT v FROM kv WHERE k=?", arrayOf("gcodes.$gid")
            ).use { if (it.moveToFirst()) FieldCrypto.decStr(it.getBlob(0)) else "" }
            if (raw.isNotEmpty()) {
                val now = System.currentTimeMillis()
                raw.split("\n").forEach { line ->
                    val code = line.substringBefore('|')
                    val exp = line.substringAfter('|', "0").toLongOrNull() ?: 0L
                    // exp==0 是一次性码（未使用），也要列出来
                    if (code.length == 8 && (exp == 0L || exp > now)) out.add(code to exp)
                }
            }
        }
        return out.take(3)
    }

    private fun rememberGroupCode(gid: String, code: String, exp: Long) {
        runCatching {
            val old = db.readableDatabase.rawQuery(
                "SELECT v FROM kv WHERE k=?", arrayOf("gcodes.$gid")
            ).use { if (it.moveToFirst()) FieldCrypto.decStr(it.getBlob(0)) else "" }
            val now = System.currentTimeMillis()
            // 保留未过期的 + 新的，只留最近三条
            val kept = old.split("\n")
                .filter { it.isNotBlank() }
                .filter {
                    val e = it.substringAfter('|', "0").toLongOrNull() ?: 0L
                    e == 0L || e > now      // 一次性码（0）保留
                }
                .toMutableList()
            kept.add(0, "$code|$exp")
            val joined = kept.take(3).joinToString("\n")
            db.writableDatabase.execSQL(
                "INSERT OR REPLACE INTO kv(k,v) VALUES(?,?)",
                arrayOf("gcodes.$gid", FieldCrypto.encStr(joined))
            )
        }
    }

    /** 作废一个群邀请码：删掉它的 topic。 */
    suspend fun burnGroupCode(code: String): Boolean = withContext(Dispatchers.IO) {
        val c = code.trim().uppercase()
        if (c.length != 8) return@withContext false
        val ok = runCatching {
            ntfy.deleteTopic(groupCodeTopic(c), kvGetStr("gcinv.$c"))
        }.getOrDefault(false)
        db.writableDatabase.execSQL("DELETE FROM kv WHERE k=?", arrayOf("gcinv.$c"))
        android.util.Log.i("LCSGRP", "群邀请码 $c 已作废 ok=$ok")
        ok
    }

    suspend fun createGroupCode(gid: String, hours: Int = 6): String? = withContext(Dispatchers.IO) {
        val g = group(gid) ?: return@withContext null
        // 0 = 一次性：按 12 小时上限发布，兑换成功后由兑换方清空 topic
        // hours <= 0 表示「一次性」：exp 写 0，凭码方申请成功后立刻删掉 topic
        val effHours = if (hours <= 0) 0 else hours
        val alphabet = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789"
        val rnd = java.security.SecureRandom()
        val code = (1..8).map { alphabet[rnd.nextInt(alphabet.length)] }.joinToString("")
        val exp = if (effHours == 0) 0L else System.currentTimeMillis() + effHours * 3600_000L
        val membersArr = org.json.JSONArray()
        g.members.forEach { m -> membersArr.put(JSONObject().put("u", m.uid).put("n", m.name)) }
        val body = JSONObject()
            .put("gid", g.gid)
            .put("name", g.name)
            .put("exp", exp)
            .put("from", myName().ifEmpty { "群成员" })
            .put("uid", b64(me.identityKey().serialize()))
            .put("mb", me.mailbox)
            .put("owner", g.ownerUid.ifEmpty { b64(me.identityKey().serialize()) })
            .put("ver", g.ver)
            .put("members", membersArr)
            .put("ts", System.currentTimeMillis())
            .toString()
        val ok = runCatching { ntfy.publishOncePublic(groupCodeTopic(code), body) }.getOrDefault(false)
        android.util.Log.i("LCSGRP", "群邀请码 $code → $ok")
        if (ok) {
            // 记下发布用的实例：作废时必须删同一台，否则删不掉
            kvPutStr("gcinv.$code", ntfy.currentInstance())
            rememberGroupCode(gid, code, exp)
            code
        } else null
    }

    /** 用群邀请码加入：自动把群主加成联系人（否则群消息通道建不起来）。 */
    /**
     * 凭邀请码申请入群。只发申请，不建群。
     * 群主同意后通过 group-join-approve 下发完整名册才真正进群。
     */
    suspend fun requestJoinByCode(code: String): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            val clean = code.trim().uppercase()
            if (clean.length != 8) return@runCatching Result.failure(
                IllegalStateException("群邀请码应为 8 位")
            )
            val items = runCatching { ntfy.pollOnce(groupCodeTopic(clean), null) }
                .getOrDefault(emptyList())
            if (items.isEmpty()) return@runCatching Result.failure(
                IllegalStateException("群邀请码不存在或已过期")
            )
            val o = runCatching { JSONObject(items.last().second) }.getOrNull()
                ?: return@runCatching Result.failure(IllegalStateException("群邀请码无效"))
            val expAt = o.optLong("exp", 0L)
            if (expAt > 0L && expAt < System.currentTimeMillis()) {
                return@runCatching Result.failure(IllegalStateException("群邀请码已过期"))
            }
            val gid = o.optString("gid")
            val ownerUid = o.optString("owner").ifEmpty { o.optString("uid") }
            // 邀请码里的信箱可能是群主重装前的旧值，
            // 以公钥目录里的最新信箱为准，否则申请会发到已经不存在的 topic
            val mbFromCode = o.optString("mb")
            val ownerMb = runCatching {
                val dj = fetchBundle(ownerUid, forceRefresh = true)
                if (dj != null) JSONObject(dj).optString("mb", "").ifEmpty { mbFromCode }
                else mbFromCode
            }.getOrDefault(mbFromCode)
            val gname = o.optString("name", "群聊")
            if (gid.isEmpty() || ownerUid.isEmpty() || ownerMb.isEmpty()) {
                return@runCatching Result.failure(IllegalStateException("群邀请码内容不完整"))
            }
            if (group(gid) != null) return@runCatching Result.failure(
                IllegalStateException("你已在这个群里")
            )
            // 水位：退过这个群就不再被旧邀请拉回去
            val left = kvGetLong("gleft.$gid")
            val codeSq = o.optLong("ver", 0L)
            if (left > 0L && codeSq > 0L && left > codeSq) {
                return@runCatching Result.failure(
                    IllegalStateException("你之前退出了这个群，请让群主重新生成邀请码")
                )
            }
            if (myPendingJoin(gid)) return@runCatching Result.failure(
                IllegalStateException("已经申请过，等待群主同意")
            )

            val myMb = me.mailbox
            val myUidNow = b64(me.identityKey().serialize())
            // 走 ECIES 请求信箱：不依赖 Signal 会话，群主不在线也能留在中继缓存里
            val payload = JSONObject()
                .put("ctl", "group-join-request")
                .put("gid", gid)
                .put("uid", myUidNow)
                .put("n", myName().ifEmpty { "新成员" })
                .put("mb", myMb)
                .put("ts", System.currentTimeMillis())
                .put("code", if (expAt == 0L) clean else "")
                .put("from", myName().ifEmpty { "新成员" })
                .toString()
            val sealed = Sealed.seal(ownerUid, payload.toByteArray(Charsets.UTF_8))
                ?: return@runCatching Result.failure(
                    IllegalStateException("加密失败，请检查群邀请码")
                )
            val env = Envelope(
                kind = Envelope.Kind.REQ,
                senderTag = "",
                seq = 0,
                ctType = 0,
                ciphertext = sealed,
                mid = UUID.randomUUID().toString(),
            )
            val ok = transmit(reqTopicOf(ownerMb), env.toJson())
            if (!ok) {
                return@runCatching Result.failure(
                    IllegalStateException("申请发送失败，请检查网络或稍后重试")
                )
            }
            android.util.Log.i(
                "LCSGRP",
                "申请诊断 code=$clean gid=$gid ownerUid=${ownerUid.take(12)} " +
                "mbFromCode=${mbFromCode.take(8)} ownerMb=${ownerMb.take(8)} " +
                "目标topic=${reqTopicOf(ownerMb).take(28)}"
            )

            setMyPendingJoin(gid, true, gname)
            kvPutStr("greq.owner.$gid", ownerUid)
            // 一次性码的作废由群主执行（码发布在群主的实例上，本机删不掉）
            bumpUi()
            android.util.Log.i("LCSGRP", "已申请加入「$gname」，等待群主同意")
            Result.success(gid)
        }.getOrElse { Result.failure(it) }
    }

    /**
     * 重发等待中的入群申请。
     * 群主长期离线时，ntfy 12 小时缓存会过期；这里每半小时补发一次，
     * 累计 24 次（12 小时）后放弃并提示。
     */
    /** 被拒绝的申请（gid → 群名, 原因, 时刻）。 */
    fun myRejectedJoins(): List<Triple<String, String, String>> {
        if (blank()) return emptyList()
        val out = ArrayList<Triple<String, String, String>>()
        runCatching {
            db.readableDatabase.rawQuery(
                "SELECT k FROM kv WHERE k LIKE 'gjr.mine.%'", null
            ).use { c ->
                while (c.moveToNext()) {
                    val gid = c.getString(0).removePrefix("gjr.mine.")
                    val raw = kvGetStr("gjr.mine.$gid") ?: return@use
                    runCatching {
                        val o = JSONObject(raw)
                        out.add(
                            Triple(
                                gid,
                                o.optString("n", "群聊"),
                                o.optString("r", "群主拒绝了你的申请")
                            )
                        )
                    }
                }
            }
        }
        return out
    }

    fun clearRejectedJoin(gid: String) {
        db.writableDatabase.execSQL("DELETE FROM kv WHERE k=?", arrayOf("gjr.mine.$gid"))
        bumpUi()
    }

    /**
     * 自愈：老版本为了走 Signal 会话，在建群申请时给群主建了一条未确认联系人。
     * 这类记录不是用户主动加的，一律标成 groupOnly 从列表里藏起来。
     */
    fun healGhostContacts(): Int {
        if (blank()) return 0
        var fixed = 0
        runCatching {
            contacts().forEach { c ->
                if (c.groupOnly) return@forEach
                if (isConfirmed(c.id)) return@forEach
                if (hasOutgoingReq(c.uid)) return@forEach
                if (hasIncomingReq(c.uid)) return@forEach
                // 未确认、也没在等对方、也不是对方在等你 → 是历史残留
                upsertContact(c.copy(groupOnly = true))
                fixed++
                android.util.Log.i("LCSRX", "自愈：隐藏残留联系人 ${displayName(c)}")
            }
        }
        if (fixed > 0) bumpUi()
        return fixed
    }

    private fun hasIncomingReq(uid: String): Boolean =
        runCatching { pendingRequests().any { it.uid == uid } }.getOrDefault(false)

    suspend fun retryPendingJoins(): Int = withContext(Dispatchers.IO) {
        if (blank()) return@withContext 0
        var sent = 0
        val now = System.currentTimeMillis()
        myPendingJoinList().forEach { j ->
            val age = now - j.ts
            if (age > 12 * 3600_000L || j.tries >= 24) {
                // 超过 12 小时或重试 24 次：放弃
                setMyPendingJoin(j.gid, false)
                groupRejectedNotice = "申请加入「${j.name}」超时未响应，请让群主重新生成邀请码"
                bumpUi()
                return@forEach
            }
            // 每 30 分钟补发一次
            val due = j.ts + (j.tries + 1).toLong() * 30 * 60_000L
            if (now < due) return@forEach
            val ownerUid = kvGetStr("greq.owner.${j.gid}") ?: return@forEach
            val owner = contactByUid(ownerUid) ?: return@forEach
            runCatching {
                sendControl(
                    owner,
                    JSONObject()
                        .put("ctl", "group-join-request")
                        .put("gid", j.gid)
                        .put("n", myName().ifEmpty { "新成员" })
                        .put("mb", me.mailbox)
                        .put("ts", now)              // 新时间戳，群主侧据此覆盖
                        .toString()
                )
                saveMyJoin(j.copy(tries = j.tries + 1))
                sent++
                android.util.Log.i("LCSGRP", "重发入群申请「${j.name}」第 ${j.tries + 1} 次")
            }
        }
        sent
    }

    /** 被拒绝后重新申请（群主改主意时用）。 */
    suspend fun reapplyJoin(gid: String, code: String): Result<String> = withContext(Dispatchers.IO) {
        clearRejectedJoin(gid)
        requestJoinByCode(code)
    }

    /** 撤回自己的入群申请。 */
    suspend fun cancelJoinRequest(gid: String): Unit = withContext(Dispatchers.IO) {
        setMyPendingJoin(gid, false)
        bumpUi()
    }

    /** 在群里给某个成员发好友申请。 */
    suspend fun addFriendFromGroup(gid: String, memberUid: String): Result<String> =
        withContext(Dispatchers.IO) {
            runCatching {
                val g = group(gid) ?: return@runCatching Result.failure(
                    IllegalStateException("群不存在")
                )
                val myUid = b64(me.identityKey().serialize())
                if (memberUid == myUid) return@runCatching Result.failure(
                    IllegalStateException("不能加自己")
                )
                val c = contactByUid(memberUid) ?: return@runCatching Result.failure(
                    IllegalStateException("还没有他的信箱，请先在群里收发一次消息")
                )
                if (c.mailbox.isEmpty()) return@runCatching Result.failure(
                    IllegalStateException("缺少对方信箱")
                )
                val name = g.members.firstOrNull { it.uid == memberUid }?.name ?: c.nickname
                if (isConfirmed(c.id)) return@runCatching Result.failure(
                    IllegalStateException("已经是好友了")
                )
                if (hasOutgoingReq(memberUid)) return@runCatching Result.failure(
                    IllegalStateException("已经发过申请，等待对方同意")
                )
                saveOutReq(OutReq(memberUid, c.mailbox, name, System.currentTimeMillis()))
                CoroutineScope(Dispatchers.IO).launch {
                    runCatching {
                        sendAddRequest(
                            memberUid, c.mailbox,
                            myName().ifEmpty {
                                "用户" + b64(me.identityKey().serialize()).takeLast(4)
                            }
                        )
                    }
                }
                bumpUi()
                android.util.Log.i("LCSRX", "群内加好友：$name")
                Result.success(name)
            }.getOrElse { Result.failure(it) }
        }

    /** 群主改群名：本地 + 广播 + 快照。 */
    suspend fun renameGroup(gid: String, newName: String): Result<Group> =
        withContext(Dispatchers.IO) {
            runCatching {
                val g = group(gid) ?: return@runCatching Result.failure(
                    IllegalStateException("群不存在")
                )
                requireOwner(g)?.let {
                    return@runCatching Result.failure(IllegalStateException(it))
                }
                val nm = newName.trim().take(12)
                if (nm.isEmpty()) return@runCatching Result.failure(
                    IllegalStateException("群名不能为空")
                )
                val ng = g.copy(name = nm, ver = g.ver + 1)
                saveGroup(ng)
                bumpUi()
                // 后台广播，不阻塞界面
                kotlinx.coroutines.CoroutineScope(Dispatchers.IO).launch {
                    runCatching { broadcastGroupCtl(ng, "group-rename", null) }
                    runCatching { publishGroupState(ng) }
                }
                android.util.Log.i("LCSGRP", "群名改为「$nm」")
                Result.success(ng)
            }.getOrElse { Result.failure(it) }
        }

    /** 群主设群头像（存本地，成员通过头像同步拉取）。 */
    suspend fun setGroupAvatar(gid: String, raw: ByteArray): Result<Unit> =
        withContext(Dispatchers.IO) {
            runCatching {
                val g = group(gid) ?: return@runCatching Result.failure(
                    IllegalStateException("群不存在")
                )
                requireOwner(g)?.let {
                    return@runCatching Result.failure(IllegalStateException(it))
                }
                android.util.Log.i("LCSIMG", "群头像原图 ${raw.size}B")
                val jpeg = ImageBox.compress(raw) ?: return@runCatching Result.failure(
                    IllegalStateException("无法解码这张图片")
                )
                android.util.Log.i("LCSIMG", "群头像压缩后 ${jpeg.size}B")
                saveAvatar("g:$gid", jpeg)
                val back = loadAvatar("g:$gid")
                android.util.Log.i("LCSIMG", "群头像写入校验 ${back?.size ?: -1}B")
                if (back == null) return@runCatching Result.failure(
                    IllegalStateException("头像保存失败")
                )
                // 缩略图是同步给其他成员的唯一载体，生成失败就没有头像可传
                val thumb = makeThumb(jpeg)
                if (thumb == null) {
                    android.util.Log.w("LCSIMG", "群头像缩略图生成失败（${jpeg.size}B）")
                } else {
                    saveThumb("g:$gid", thumb)
                    android.util.Log.i("LCSIMG", "群头像缩略图 ${thumb.size}B 已保存")
                }
                val ng = g.copy(ver = g.ver + 1)
                saveGroup(ng)
                bumpUi()
                kotlinx.coroutines.CoroutineScope(Dispatchers.IO).launch {
                    runCatching { publishGroupState(ng) }
                }
                android.util.Log.i("LCSGRP", "群头像已更新 ${jpeg.size}B")
                Result.success(Unit)
            }.getOrElse { Result.failure(it) }
        }

    /** 群主同意某人入群。 */
    suspend fun approveJoin(gid: String, uid: String): Result<Group> = withContext(Dispatchers.IO) {
        runCatching {
            val g = group(gid) ?: return@runCatching Result.failure(
                IllegalStateException("群不存在")
            )
            requireOwner(g)?.let {
                return@runCatching Result.failure(IllegalStateException(it))
            }
            val req = pendingJoinRequests(gid).firstOrNull { it.uid == uid }
                ?: return@runCatching Result.failure(IllegalStateException("申请已失效"))
            if (g.members.any { it.uid == uid }) {
                dropJoinReq(gid, uid)
                return@runCatching Result.success(g)
            }
            // 给申请人建影子联系人（含 mailbox），否则发不出去
            if (contactByUid(uid) == null) {
                upsertContact(
                    Contact(
                        id = UUID.randomUUID().toString().replace("-", "").substring(0, 16),
                        name = "",
                        nickname = req.name,
                        uid = uid,
                        mailbox = req.mailbox,
                        tag = Envelope.tagOf(uid),
                        outSeq = System.currentTimeMillis() / 1000L,
                        lastRecv = 0,
                        groupOnly = true,      // 只是群成员，不进联系人列表
                    )
                )
            }
            val ng = g.copy(
                members = g.members + Group.Member(uid, req.name),
                ver = g.ver + 1,
            )
            saveGroup(ng)
            dropJoinReq(gid, uid)
            db.writableDatabase.execSQL("DELETE FROM kv WHERE k=?", arrayOf("gjr.$gid.$uid"))
            // 给申请人发完整名册（含所有人的 mailbox）
            val target = contactByUid(uid)?.let { freshContact(it) }
            if (target != null) {
                val arr = org.json.JSONArray()
                ng.members.forEach { m ->
                    val mc = contactByUid(m.uid)
                    // 名字优先取联系人的实时昵称，避免把 Group.Member 里的历史脏名字传出去
                    val nm = mc?.let { displayName(it) }?.takeIf { it.isNotBlank() } ?: m.name
                    arr.put(
                        JSONObject().put("u", m.uid).put("n", nm)
                            .put("mb", mc?.mailbox ?: "")
                    )
                }
                runCatching {
                    val pj = JSONObject()
                        .put("ctl", "group-join-approve")
                        .put("gid", gid)
                        .put("name", ng.name)
                        .put("topic", ng.topic)
                        .put("ver", ng.ver)
                        .put("owner", ng.ownerUid)
                        .put("members", arr)
                        .put("fm", b64(me.identityKey().serialize()))   // 发送者 uid
                        .put("fb", me.mailbox)                          // 发送者信箱
                        .put("from", myName().ifEmpty { "群主" })
                        .toString()
                    val sealedAp = Sealed.seal(uid, pj.toByteArray(Charsets.UTF_8))
                    if (sealedAp != null) {
                        val eAp = Envelope(
                            kind = Envelope.Kind.REQ,
                            senderTag = "",
                            seq = 0,
                            ctType = 0,
                            ciphertext = sealedAp,
                            mid = UUID.randomUUID().toString(),
                        )
                        transmit(reqTopicOf(target.mailbox), eAp.toJson())
                        android.util.Log.i("LCSGRP", "已发出入群通过(ECIES) → ${reqTopicOf(target.mailbox)}")
                    }
                }
            }
            // 通知老成员
            // 一次性码：同意后由群主删掉（本机才有删除权）
            val oneShot = req.code
            if (oneShot.isNotEmpty()) {
                runCatching { burnGroupCode(oneShot) }
            }
            runCatching { broadcastGroupCtl(ng, "group-add", target) }
            runCatching { publishGroupState(ng) }
            insertMessage(
                "g:$gid", outgoing = false, state = 3, seq = 0,
                ctType = 0, ct = "", ts = System.currentTimeMillis(),
                text = "⟨系统⟩ ${req.name} 加入了群聊（现 ${ng.members.size} 人）",
                mid = "sys|$gid|join|" + uid.take(12) + "|" + System.currentTimeMillis(),
            )
            bumpUi()
            android.util.Log.i("LCSGRP", "已同意 ${req.name} 入群「${ng.name}」")
            Result.success(ng)
        }.getOrElse { Result.failure(it) }
    }

    /** 群主拒绝某人入群。 */
    suspend fun rejectJoin(gid: String, uid: String): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            val g = group(gid) ?: return@runCatching Result.failure(
                IllegalStateException("群不存在")
            )
            requireOwner(g)?.let {
                return@runCatching Result.failure(IllegalStateException(it))
            }
            val req = pendingJoinRequests(gid).firstOrNull { it.uid == uid }
            dropJoinReq(gid, uid)
            kvPutLong("gjr.$gid.$uid", System.currentTimeMillis())
            // 即使申请记录已被清理（例如超过 12 小时自动作废），
            // 也要把拒绝送达，否则对方永远停在"等待中"
            val targetRaw = contactByUid(uid) ?: req?.let { contactByUid(it.uid) }
            val target = targetRaw?.let { freshContact(it) }
            if (target == null) {
                android.util.Log.w("LCSGRP", "拒绝入群但找不到对方联系人 uid=${uid.take(12)}")
            } else {
                // 走 ECIES 请求信箱：不依赖会话，必达
                runCatching {
                    val pj = JSONObject()
                        .put("ctl", "group-join-reject")
                        .put("gid", gid)
                        .put("reason", "群主拒绝了你的申请")
                        .put("fm", b64(me.identityKey().serialize()))
                        .put("fb", me.mailbox)
                        .put("from", myName().ifEmpty { "群主" })
                        .toString()
                    val sealed = Sealed.seal(uid, pj.toByteArray(Charsets.UTF_8))
                    if (sealed != null) {
                        val e = Envelope(
                            kind = Envelope.Kind.REQ,
                            senderTag = "",
                            seq = 0,
                            ctType = 0,
                            ciphertext = sealed,
                            mid = UUID.randomUUID().toString(),
                        )
                        transmit(reqTopicOf(target.mailbox), e.toJson())
                    }
                }.onFailure {
                    android.util.Log.w("LCSGRP", "拒绝通知发送失败：${it.message}")
                }
                android.util.Log.i("LCSGRP", "已拒绝 ${displayName(target)} 入群")
            }
            bumpUi()
            Result.success(Unit)
        }.getOrElse { Result.failure(it) }
    }

    suspend fun joinGroupByCode(code: String): Result<Group> = withContext(Dispatchers.IO) {
        val clean = code.trim().uppercase()
        if (clean.length != 8) return@withContext Result.failure(IllegalStateException("群邀请码应为 8 位"))
        val items = runCatching { ntfy.pollOnce(groupCodeTopic(clean), null) }.getOrDefault(emptyList())
        if (items.isEmpty()) {
            return@withContext Result.failure(IllegalStateException("群邀请码不存在或已过期"))
        }
        val o = runCatching { JSONObject(items.last().second) }.getOrNull()
            ?: return@withContext Result.failure(IllegalStateException("群邀请码无效"))
        if (o.optLong("exp", 0L) < System.currentTimeMillis()) {
            return@withContext Result.failure(IllegalStateException("群邀请码已过期"))
        }
        val gid = o.optString("gid")
        val inviterUid = o.optString("uid")
        val inviterMb = o.optString("mb")
        if (gid.isEmpty() || inviterUid.isEmpty() || inviterMb.isEmpty()) {
            return@withContext Result.failure(IllegalStateException("群邀请码内容不完整"))
        }
        if (group(gid) != null) {
            return@withContext Result.failure(IllegalStateException("你已在这个群里"))
        }
        // 群消息走一对一会话，所以必须先把邀请人建档
        val inviter = contactByUid(inviterUid) ?: run {
            val nc = Contact(
                id = UUID.randomUUID().toString().replace("-", "").substring(0, 16),
                name = "",
                nickname = o.optString("from", "群主"),
                uid = inviterUid,
                mailbox = inviterMb,
                tag = Envelope.tagOf(inviterUid),
                outSeq = System.currentTimeMillis() / 1000L,
                lastRecv = 0,
            )
            upsertContact(nc)
            // 不要伪装成已确认：这是群邀请带出来的临时联系，
            // 对方还没同意过好友关系，界面上要如实显示「未确认」
            setConfirmed(nc.id, false)
            runCatching {
                sendAddRequest(inviterUid, inviterMb, myName().ifEmpty { "用户" + b64(me.identityKey().serialize()).takeLast(4) })
            }
            nc
        }
        // 邀请码里带了完整成员表，直接用，避免「只看得到群主」
        val memArr = o.optJSONArray("members")
        val memList = ArrayList<Group.Member>()
        if (memArr != null) {
            for (i in 0 until memArr.length()) {
                val m = memArr.getJSONObject(i)
                val u = m.optString("u")
                if (u.isNotEmpty()) memList.add(Group.Member(u, m.optString("n", "成员")))
            }
        }
        val myUidHere = b64(me.identityKey().serialize())
        if (memList.none { it.uid == myUidHere }) memList.add(Group.Member(myUidHere, myName()))
        if (memList.none { it.uid == inviterUid }) memList.add(Group.Member(inviterUid, inviter.nickname))
        val g = Group(
            gid = gid,
            name = o.optString("name", "群聊"),
            topic = "lcs-grp-$gid",
            members = memList,
            ver = o.optLong("ver", 1L),
            ownerUid = o.optString("owner", inviterUid),
        )
        db.writableDatabase.execSQL("DELETE FROM kv WHERE k=?", arrayOf("gleft.$gid"))
        saveGroup(g)
        runCatching { onGroupCreated?.invoke(g) }
        // 告诉对方「我进来了」，让他把我加进成员表并广播
        runCatching {
            sendControl(
                inviter,
                JSONObject().put("ctl", "group-join")
                    .put("gid", gid)
                    .put("n", myName().ifEmpty { "新成员" })
                    .put("ic", 1)                     // 凭邀请码加入
                    .put("sq", System.currentTimeMillis())
                    .toString()
            )
        }
        runCatching { pullGroupStates() }
        android.util.Log.i("LCSGRP", "凭邀请码加入「${g.name}」成员=${g.members.size}")
        Result.success(g)
    }

    // ---------------- 入群申请（凭邀请码） ----------------

    /** 一条入群申请。 */
    data class JoinReq(
        val gid: String,
        val uid: String,
        val name: String,
        val mailbox: String,
        val ts: Long,
        val code: String = "",
    )

    private fun greqKey(gid: String, uid: String) = "greq.$gid.$uid"

    /** 群主侧：待审批的申请列表。 */
    fun pendingJoinRequests(gid: String): List<JoinReq> {
        if (blank()) return emptyList()
        val out = ArrayList<JoinReq>()
        runCatching {
            db.readableDatabase.rawQuery(
                "SELECT k,v FROM kv WHERE k LIKE ?", arrayOf("greq.$gid.%")
            ).use { c ->
                while (c.moveToNext()) {
                    val raw = runCatching { FieldCrypto.decStr(c.getBlob(1)) }.getOrDefault("")
                    if (raw.isEmpty()) continue
                    runCatching {
                        val o = JSONObject(raw)
                        out.add(
                            JoinReq(
                                gid = gid,
                                uid = o.optString("u"),
                                name = o.optString("n", "申请者"),
                                mailbox = o.optString("mb"),
                                ts = o.optLong("ts", 0L),
                                code = o.optString("code", ""),
                            )
                        )
                    }
                }
            }
        }
        return out.sortedByDescending { it.ts }
    }

    private fun saveJoinReq(r: JoinReq) {
        val body = JSONObject()
            .put("u", r.uid).put("n", r.name).put("mb", r.mailbox).put("ts", r.ts)
            .put("code", r.code)
            .toString()
        db.writableDatabase.execSQL(
            "INSERT OR REPLACE INTO kv(k,v) VALUES(?,?)",
            arrayOf(greqKey(r.gid, r.uid), FieldCrypto.encStr(body))
        )
    }

    private fun dropJoinReq(gid: String, uid: String) {
        db.writableDatabase.execSQL(
            "DELETE FROM kv WHERE k=?", arrayOf(greqKey(gid, uid))
        )
    }

    /** 我这边是否在等某个群的审批。 */
    fun myPendingJoin(gid: String): Boolean = kvGetStr("greq.mine.$gid") != null

    /** 等待中的申请：(gid, 群名, 申请时刻, 已重试次数)。 */
    data class MyJoin(val gid: String, val name: String, val ts: Long, val tries: Int)

    fun myJoinState(gid: String): MyJoin? {
        val raw = kvGetStr("greq.mine.$gid") ?: return null
        return runCatching {
            val o = JSONObject(raw)
            MyJoin(gid, o.optString("n", "群聊"), o.optLong("ts", 0L), o.optInt("tries", 0))
        }.getOrNull()
    }

    fun myPendingJoinList(): List<MyJoin> {
        if (blank()) return emptyList()
        val out = ArrayList<MyJoin>()
        runCatching {
            db.readableDatabase.rawQuery(
                "SELECT k FROM kv WHERE k LIKE 'greq.mine.%'", null
            ).use { c ->
                while (c.moveToNext()) {
                    val gid = c.getString(0).removePrefix("greq.mine.")
                    myJoinState(gid)?.let { out.add(it) }
                }
            }
        }
        return out
    }

    private fun saveMyJoin(j: MyJoin) {
        kvPutStr(
            "greq.mine.${j.gid}",
            JSONObject().put("n", j.name).put("ts", j.ts).put("tries", j.tries).toString()
        )
    }

    fun setMyPendingJoin(gid: String, on: Boolean, name: String = "群聊") {
        if (on) saveMyJoin(MyJoin(gid, name, System.currentTimeMillis(), 0))
        else db.writableDatabase.execSQL("DELETE FROM kv WHERE k=?", arrayOf("greq.mine.$gid"))
    }

    /** 我申请过、正在等的群（gid → 群名）。 */
    fun myPendingJoins(): List<Pair<String, String>> {
        if (blank()) return emptyList()
        val out = ArrayList<Pair<String, String>>()
        runCatching {
            db.readableDatabase.rawQuery(
                "SELECT k,v FROM kv WHERE k LIKE 'greq.mine.%'", null
            ).use { c ->
                while (c.moveToNext()) {
                    val gid = c.getString(0).removePrefix("greq.mine.")
                    val name = runCatching {
                        FieldCrypto.decStr(c.getBlob(1)).let {
                            if (it.startsWith("{")) JSONObject(it).optString("n", "") else ""
                        }
                    }.getOrDefault("")
                    out.add(gid to name.ifEmpty { "群聊" })
                }
            }
        }
        return out
    }

    /** 群状态快照 topic：只有群主发布，所有成员上线时拉取。 */
    fun stateTopic(gid: String) = "lcs-gstate-" + gid

    /** 群主在每次成员/权限变更后发布一次快照。 */
    suspend fun publishGroupState(g: Group): Boolean = withContext(Dispatchers.IO) {
        val myUid = b64(me.identityKey().serialize())
        if (g.ownerUid.isNotEmpty() && g.ownerUid != myUid) return@withContext false
        val body = JSONObject()
            .put("gid", g.gid)
            .put("name", g.name)
            .put("topic", g.topic)
            .put("ver", g.ver)
            .put("owner", g.ownerUid)
            .put("ts", System.currentTimeMillis())
            .put("members", org.json.JSONArray().apply {
                g.members.forEach { put(JSONObject().put("u", it.uid).put("n", it.name)) }
            })
            .put("muted", org.json.JSONArray().apply { g.muted.forEach { put(it) } })
        // 群头像：48×48 thumb 约 1.5KB；快照超 3800B 时放弃带头像，保证成员表能发出去
        val gThumb = loadThumb("g:${g.gid}")
        val withAv = gThumb?.let {
            body.put("av", android.util.Base64.encodeToString(it, android.util.Base64.NO_WRAP))
        }
        val finalBody = if ((withAv?.toString()?.toByteArray()?.size ?: 0) > 3_800) {
            body.remove("av")
            body.toString()
        } else {
            withAv?.toString() ?: body.toString()
        }
        val ok = runCatching { ntfy.publishOnce(stateTopic(g.gid), finalBody) }.getOrDefault(false)
        android.util.Log.i("LCSGRP", "群快照发布 gid=${g.gid} ver=${g.ver} ok=$ok")
        ok
    }

    /**
     * 拉取群快照并对齐本地状态。
     * 返回新加入的群（之前本地没有的），供 UI 提示。
     */
    suspend fun pullGroupStates(): List<Group> = withContext(Dispatchers.IO) {
        val added = ArrayList<Group>()
        // 兜底：群主可能已经同意，但 approve 消息丢了。
        // 直接看群快照里有没有我——有就补建群。
        runCatching {
            val myUidChk = b64(me.identityKey().serialize())
            myPendingJoinList().forEach { pj ->
                if (group(pj.gid) != null) return@forEach
                val items = ntfy.pollOnce(stateTopic(pj.gid), null)
                val latest = items.lastOrNull()?.second ?: return@forEach
                val o = runCatching { JSONObject(latest) }.getOrNull() ?: return@forEach
                val arr = o.optJSONArray("members") ?: return@forEach
                var mine = false
                val memList = ArrayList<Group.Member>()
                for (i in 0 until arr.length()) {
                    val m = arr.optJSONObject(i) ?: continue
                    val u = m.optString("u")
                    if (u.isEmpty()) continue
                    memList.add(Group.Member(u, m.optString("n", "成员")))
                    if (u == myUidChk) mine = true
                }
                if (!mine) return@forEach
                val g = Group(
                    gid = pj.gid,
                    name = o.optString("name", pj.name),
                    topic = o.optString("topic", "lcs-grp-${pj.gid}"),
                    members = memList,
                    ver = o.optLong("ver", 1L),
                    ownerUid = o.optString("owner", ""),
                )
                db.writableDatabase.execSQL("DELETE FROM kv WHERE k=?", arrayOf("gleft.${pj.gid}"))
                saveGroup(g)
                setMyPendingJoin(pj.gid, false)
                added.add(g)
                bumpUi()
                android.util.Log.i("LCSGRP", "快照兜底建群：${g.name} 成员=${memList.size}")
            }
        }
        groups().forEach { g ->
            runCatching {
                val items = ntfy.pollOnce(stateTopic(g.gid), null)
                val latest = items.lastOrNull()?.second ?: return@forEach
                val o = runCatching { JSONObject(latest) }.getOrNull() ?: return@forEach
                val ver = o.optLong("ver", 0L)
                val snapOwnerNow = o.optString("owner", "")
                // ownerUid 为空的群，允许同版本覆盖一次，把群主补回来
                val needOwnerFix = g.ownerUid.isEmpty() && snapOwnerNow.isNotEmpty()
                if (ver <= g.ver && !needOwnerFix) return@forEach

                val arr = o.optJSONArray("members") ?: return@forEach
                val members = ArrayList<Group.Member>()
                for (i in 0 until arr.length()) {
                    val m = arr.getJSONObject(i)
                    members.add(Group.Member(m.optString("u"), m.optString("n", "成员")))
                }
                val mutedArr = o.optJSONArray("muted")
                val muted = ArrayList<String>()
                if (mutedArr != null) for (i in 0 until mutedArr.length()) muted.add(mutedArr.getString(i))

                val myUid = b64(me.identityKey().serialize())
                // 快照里没有我 = 已被移出
                if (members.none { it.uid == myUid }) {
                    deleteGroup(g.gid)
                    db.writableDatabase.execSQL("DELETE FROM messages WHERE cid=?", arrayOf("g:${g.gid}"))
                    pendingKickNotice = "你已被移出群聊「${g.name}」，本地记录已清除"
                    android.util.Log.i("LCSGRP", "快照显示已被移出「${g.name}」，本地已清除")
                    return@forEach
                }
                val avB64 = o.optString("av", "")
                if (avB64.isNotEmpty()) {
                    runCatching {
                        val bytes = android.util.Base64.decode(avB64, android.util.Base64.NO_WRAP)
                        if (bytes.isNotEmpty()) saveThumb("g:${g.gid}", bytes)
                    }
                }
                val ng = g.copy(
                    name = o.optString("name", g.name),
                    topic = o.optString("topic", g.topic),
                    members = members,
                    ver = ver,
                    ownerUid = o.optString("owner", g.ownerUid),
                    muted = muted,
                )
                saveGroup(ng)
                android.util.Log.i("LCSGRP", "快照对齐「${ng.name}」ver=$ver ${members.size}人")
            }
        }
        added
    }

    /** 群主周期性地重发自己所有群的快照，避免成员长期离线后拉不到。 */
    suspend fun republishOwnedGroups(): Int = withContext(Dispatchers.IO) {
        val myUid = b64(me.identityKey().serialize())
        var n = 0
        groups().forEach { g ->
            if (g.ownerUid.isEmpty() || g.ownerUid == myUid) {
                if (runCatching { publishGroupState(g) }.getOrDefault(false)) n++
            }
        }
        if (n > 0) android.util.Log.i("LCSGRP", "重发群快照 $n 个")
        n
    }

    /** 最近一次转让群主的时间（用于冷却）。 */
    fun lastTransferAt(gid: String): Long = kvGetLong("gtransfer.$gid")

    suspend fun transferOwner(gid: String, newOwnerUid: String): Result<Group> =
        withContext(Dispatchers.IO) {
            val g = group(gid) ?: return@withContext Result.failure(IllegalStateException("群不存在"))
            val myUid = b64(me.identityKey().serialize())
            if (g.ownerUid.isEmpty() || g.ownerUid != myUid) {
                return@withContext Result.failure(IllegalStateException("只有群主可以转让"))
            }
            if (g.members.none { it.uid == newOwnerUid }) {
                return@withContext Result.failure(IllegalStateException("对方不在群里"))
            }
            val last = lastTransferAt(gid)
            val now = System.currentTimeMillis()
            // 24 小时冷却，防止盗号后反复转移
            if (last > 0 && now - last < 24 * 3600_000L) {
                val left = (24 * 3600_000L - (now - last)) / 3600_000L
                return@withContext Result.failure(
                    IllegalStateException("转让冷却中，还需 ${left + 1} 小时")
                )
            }
            val ng = g.copy(ownerUid = newOwnerUid, ver = g.ver + 1)
            saveGroup(ng)
            kvPutLong("gtransfer.$gid", now)
            broadcastGroupCtl(ng, "group-transfer", null, newOwnerUid)
            runCatching { publishGroupState(ng) }
            android.util.Log.i("LCSGRP", "已转让群主 → $newOwnerUid")
            Result.success(ng)
        }

    /** 其他成员收到转让后的提示，UI 取走即清。 */
    @Volatile
    var pendingTransferNotice: String? = null

    /** 对方删除你的提示，UI 取走即清。 */
    @Volatile
    var pendingDeleteNotice: String? = null

    /** 对方是否已把你删除（true 时禁止发送）。 */
    /** 我是不是这个群的群主。 */
    fun isOwner(g: Group): Boolean {
        val me0 = b64(me.identityKey().serialize())
        return g.ownerUid.isNotEmpty() && g.ownerUid == me0
    }

    /** 某个成员是否可以被管理（群主不能被移除或禁言）。 */
    /**
     * 群主校验。老群（ownerUid 为空）一律拒绝：
     * 以前的「谁先操作谁认领」会让任意成员抢到群主权限。
     */
    private fun requireOwner(g: Group): String? {
        val myUid = b64(me.identityKey().serialize())
        if (g.ownerUid.isEmpty()) return "该群没有群主，无法执行此操作"
        if (g.ownerUid != myUid) return "只有群主可以执行此操作"
        return null
    }

    fun canManage(g: Group, memberUid: String): Boolean {
        if (!isOwner(g)) return false
        return memberUid != g.ownerUid
    }

    fun isPeerDeleted(cid: String): Boolean = kvGetLong("pdel.$cid") > 0L
    fun markPeerDeleted(cid: String) { kvPutLong("pdel.$cid", System.currentTimeMillis()) }

    /** 被移出群聊的提示，UI 取走即清。 */
    @Volatile
    var pendingKickNotice: String? = null

    /** 禁言/解禁提示，UI 取走即清。 */
    @Volatile
    var pendingMuteNotice: String? = null

    /** 有新的入群申请（群主侧）。 */
    @Volatile
    var pendingJoinNotice: String? = null

    /** 我的入群申请通过了。 */
    @Volatile
    var groupApprovedNotice: String? = null

    /** 我的入群申请被拒了。 */
    @Volatile
    var groupRejectedNotice: String? = null

    /** 退出群聊：本地删除，并通知其余成员把自己从名单里去掉。 */
    suspend fun leaveGroup(gid: String): Result<Unit> = withContext(Dispatchers.IO) {
        val g = group(gid) ?: return@withContext Result.failure(IllegalStateException("群不存在"))
        val myUid = b64(me.identityKey().serialize())
        // 群主必须先转让或解散，否则群会失去管理者
        if (g.ownerUid.isNotEmpty() && g.ownerUid == myUid && g.members.size > 1) {
            return@withContext Result.failure(
                IllegalStateException("你是群主，请先转让群主或解散群聊")
            )
        }
        val snapshot = g.copy(members = g.members.filterNot { it.uid == myUid }, ver = g.ver + 1)
        deleteGroup(gid)
        // 通知别人是后台事，不能让用户等着
        kotlinx.coroutines.CoroutineScope(Dispatchers.IO).launch {
            runCatching {
                broadcastGroupCtl(snapshot, "group-remove", null, myUid)
            }.onFailure { android.util.Log.w("LCSGRP", "退群广播失败：${it.message}") }
        }
        // 记录退群时刻作为水位：只挡住「退群之前发出的」旧邀请，
        // 群主之后重新邀请会带更大的 sq，能正常进来。
        kvPutLong("gleft." + gid, System.currentTimeMillis())
        android.util.Log.i("LCSGRP", "已退出群 ${g.name}")
        Result.success(Unit)
    }

    /** 移除成员（仅记录，不强制对方退出）。 */
    suspend fun removeGroupMember(gid: String, uid: String): Result<Group> =
        withContext(Dispatchers.IO) {
            val g = group(gid) ?: return@withContext Result.failure(IllegalStateException("群不存在"))
            val myUid0 = b64(me.identityKey().serialize())
            if (uid == myUid0) {
                return@withContext Result.failure(IllegalStateException("退出群聊请用「退出」，不要移除自己"))
            }
            if (g.ownerUid.isNotEmpty() && uid == g.ownerUid) {
                return@withContext Result.failure(IllegalStateException("不能移除群主"))
            }
            requireOwner(g)?.let {
                return@withContext Result.failure(IllegalStateException(it))
            }
            val g3 = g
            val ng = g3.copy(
                members = g3.members.filterNot { it.uid == uid },
                ver = g3.ver + 1,
            )
            saveGroup(ng)
            broadcastGroupCtl(ng, "group-remove", null, uid)
            runCatching { publishGroupState(ng) }
            // 额外给被踢者单独发一条「请清理本地群数据」
            contactByUid(uid)?.let { kicked ->
                runCatching {
                    sendControl(
                        kicked,
                        JSONObject()
                            .put("ctl", "group-kick")
                            .put("gid", gid)
                            .put("name", g.name)
                            .toString()
                    )
                }
            }
            Result.success(ng)
        }

    /** 告诉对方「我已经把你加进来了」，让对方立刻摆脱未确认状态。 */
    private suspend fun sendConfirm(target: Contact) {
        runCatching {
            sendControl(
                target,
                JSONObject()
                    .put("ctl", "confirm")
                    .put("name", myName())
                    .toString()
            )
        }
    }

    /** 发一条加密的控制消息（不落库）。 */
    private suspend fun sendControl(target: Contact, payloadJson: String) {
        if (!ensureSession(target)) {
            android.util.Log.w("LCSGRP", "控制消息未能建立会话：${target.name}")
            return
        }
        val a = addr(target.uid)
        val cipher = org.signal.libsignal.protocol.SessionCipher(store, a)
        val ct = cipher.encrypt(payloadJson.toByteArray(Charsets.UTF_8))
        val env = Envelope(
            kind = Envelope.Kind.MSG,
            senderTag = Envelope.tagOf(b64(me.identityKey().serialize())),
            seq = 0,
            ctType = ct.type,
            ciphertext = b64(ct.serialize()),
            mid = UUID.randomUUID().toString(),
        )
        transmit(msgTopic(target.mailbox), env.toJson())
    }

    /** 把成员变更广播给群里每个人。 */
    /** 把完整成员名册（uid + 名字 + mailbox）加密发给某个成员。 */
    private suspend fun sendRosterTo(target: Contact, g: Group) {
        val arr = org.json.JSONArray()
        g.members.forEach { m ->
            val mc = contactByUid(m.uid)
            arr.put(
                JSONObject()
                    .put("u", m.uid)
                    .put("n", m.name)
                    .put("mb", mc?.mailbox ?: "")
            )
        }
        val body = JSONObject()
            .put("ctl", "group-roster")
            .put("gid", g.gid)
            .put("members", arr)
            .toString()
        sendControl(target, body)
        android.util.Log.i("LCSGRP", "已发名册给 ${displayName(target)}：${g.members.size} 人")
    }

    private suspend fun broadcastGroupCtl(
        g: Group,
        ctl: String,
        added: Contact?,
        removedUid: String? = null,
    ) {
        val myUid = b64(me.identityKey().serialize())
        val uids = g.members.map { it.uid }.filter { it != myUid }.toMutableList()
        // 被移除的人已经不在 members 里了，必须单独补上，
        // 否则他收不到「你被踢了」，本地群状态永远停在旧版本
        if (!removedUid.isNullOrEmpty() && removedUid != myUid && removedUid !in uids) {
            uids.add(removedUid)
        }
        val targets = getContactsByUids(uids)
        if (targets.isEmpty()) return

        val membersArr = org.json.JSONArray()
        g.members.forEach { membersArr.put(JSONObject().put("u", it.uid).put("n", it.name)) }
        val mutedArr = org.json.JSONArray()
        g.muted.forEach { mutedArr.put(it) }

        // 并行下发：串行时每个成员都要单独 ensureSession，人多时非常慢
        kotlinx.coroutines.coroutineScope {
            targets.map { c ->
                async(Dispatchers.IO) {
                    runCatching {
                        val body = JSONObject()
                            .put("ctl", ctl)
                            .put("gid", g.gid)
                            .put("ver", g.ver)
                            .put("name", g.name)
                            .put("topic", g.topic)
                            .put("members", membersArr)
                            .put("owner", g.ownerUid)
                            .put("muted", mutedArr)
                        if (added != null) {
                            body.put("au", added.uid).put("an", added.name).put("am", added.mailbox)
                        }
                        if (removedUid != null) {
                            if (ctl == "group-transfer") body.put("newOwner", removedUid)
                            else body.put("ru", removedUid)
                        }
                        sendControl(c, body.toString())
                    }.onFailure {
                        android.util.Log.w("LCSGRP", "广播 $ctl → ${c.name} 失败：${it.message}")
                    }
                }
            }.awaitAll()
        }
    }

    private fun getContactsByUids(uids: List<String>): List<Contact> =
        uids.mapNotNull { contactByUid(it) }

    // ---------------- 群邀请（需对方同意） ----------------

    data class GroupInvite(
        val gid: String,
        val name: String,
        val topic: String,
        val members: List<Group.Member>,
        val fromName: String,
        val skdmB64: String,
        val ts: Long,
        val ownerUid: String = "",
    )

    private fun ginvKey(gid: String) = "ginv.$gid"

    fun groupInvites(): List<GroupInvite> {
        if (blank()) return emptyList()
        val out = ArrayList<GroupInvite>()
        val joined = runCatching { groups().map { it.gid }.toSet() }.getOrDefault(emptySet())
        db.readableDatabase.rawQuery("SELECT v FROM kv WHERE k LIKE 'ginv.%'", null).use { c ->
            while (c.moveToNext()) {
                runCatching {
                    val o = JSONObject(FieldCrypto.decStr(c.getBlob(0)))
                    val arr = o.optJSONArray("members") ?: return@runCatching
                    val ms = ArrayList<Group.Member>()
                    for (i in 0 until arr.length()) {
                        val m = arr.getJSONObject(i)
                        ms.add(Group.Member(m.optString("u"), m.optString("n", "成员")))
                    }
                    val gid0 = o.getString("gid")
                    if (gid0 in joined) return@runCatching   // 已经在群里，不再提示
                    out.add(
                        GroupInvite(
                            gid = o.getString("gid"),
                            name = o.optString("name", "群聊"),
                            topic = o.optString("topic", ""),
                            members = ms,
                            fromName = o.optString("from", "对方"),
                            skdmB64 = o.optString("skdm", ""),
                            ts = o.optLong("ts", 0L),
                            ownerUid = o.optString("owner", ""),
                        )
                    )
                }
            }
        }
        return out.sortedByDescending { it.ts }
    }

    private fun saveGroupInvite(inv: GroupInvite) {
        val arr = org.json.JSONArray()
        inv.members.forEach { arr.put(JSONObject().put("u", it.uid).put("n", it.name)) }
        val body = JSONObject()
            .put("gid", inv.gid).put("name", inv.name).put("topic", inv.topic)
            .put("members", arr).put("from", inv.fromName)
            .put("skdm", inv.skdmB64).put("ts", inv.ts)
            .put("owner", inv.ownerUid)
            .toString()
        db.writableDatabase.execSQL(
            "INSERT OR REPLACE INTO kv(k,v) VALUES(?,?)",
            arrayOf(ginvKey(inv.gid), FieldCrypto.encStr(body))
        )
        bumpUi()
    }

    fun rejectGroupInvite(gid: String) {
        db.writableDatabase.execSQL("DELETE FROM kv WHERE k=?", arrayOf(ginvKey(gid)))
    }

    /** 接受群邀请：应用发送链密钥、落库、订阅。 */
    suspend fun acceptGroupInvite(gid: String): Result<Group> = withContext(Dispatchers.IO) {
        val inv = groupInvites().firstOrNull { it.gid == gid }
            ?: return@withContext Result.failure(IllegalStateException("邀请已失效"))
        try {
            val myUidA = b64(me.identityKey().serialize())
            val memA = inv.members.toMutableList()
            if (memA.none { it.uid == myUidA }) memA.add(Group.Member(myUidA, myName()))
            val g = Group(
                gid = gid,
                name = inv.name,
                topic = inv.topic,
                members = memA,
                ver = 1L,
                ownerUid = inv.ownerUid,
            )
            db.writableDatabase.execSQL("DELETE FROM kv WHERE k=?", arrayOf("gleft.$gid"))
            saveGroup(g)
            runCatching { onGroupCreated?.invoke(g) }
            rejectGroupInvite(gid)
            // 通知群里所有人「我进来了」，群主和成员才能更新人数
            val myUidA2 = b64(me.identityKey().serialize())
            runCatching {
                val inviter = inv.members.firstOrNull { it.uid != myUidA2 }
                    ?.let { contactByUid(it.uid) }
                inviter?.let { c ->
                    sendControl(
                        c,
                        JSONObject().put("ctl", "group-join")
                            .put("gid", gid)
                            .put("n", myName().ifEmpty { "新成员" })
                            .put("sq", System.currentTimeMillis())
                            .toString()
                    )
                }
            }
            android.util.Log.i("LCSGRP", "已接受群邀请 ${inv.name} ${inv.members.size}人，已通知群主")
            Result.success(g)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    /** 用一对一加密通道把群信息 + 本机 SKDM 送给某个成员。 */
    private suspend fun sendGroupInvite(targetIn: Contact, g: Group) {
        val target = freshContact(targetIn)
        // 先走 ECIES 密封箱：不需要预先建立会话，对方收到就能解
        val membersArrE = org.json.JSONArray()
        g.members.forEach {
            val mc = contactByUid(it.uid)
            val nm = mc?.let { c -> displayName(c) }?.takeIf { s2 -> s2.isNotBlank() } ?: it.name
            membersArrE.put(JSONObject().put("u", it.uid).put("n", nm))
        }
        val plainPayload = JSONObject()
            .put("ctl", "group-invite")
            .put("gid", g.gid)
            .put("name", g.name)
            .put("topic", g.topic)
            .put("members", membersArrE)
            .put("ver", g.ver)
            .put("owner", g.ownerUid)
            .put("from", myName().ifEmpty { "群主" })
            .put("fm", b64(me.identityKey().serialize()))
            .put("fb", me.mailbox)
            .put("sq", System.currentTimeMillis())
            .toString()
        val sealedInv = runCatching {
            Sealed.seal(target.uid, plainPayload.toByteArray(Charsets.UTF_8))
        }.getOrNull()
        if (sealedInv != null) {
            val env = Envelope(
                kind = Envelope.Kind.REQ,
                senderTag = "",
                seq = 0,
                ctType = 0,
                ciphertext = sealedInv,
                mid = UUID.randomUUID().toString(),
            )
            // 必须投到「请求信箱」：ECIES 的接收处理在 pollAddRequests 里
            val ok = transmit(reqTopicOf(target.mailbox), env.toJson())
            android.util.Log.i(
                "LCSGRP",
                "群邀请(ECIES) → ${displayName(target)} ok=$ok gid=${g.gid} topic=lcs-addreq-${target.mailbox.take(8)}"
            )
            dev.lcs.msg.Diag.log("GRP", "发邀请(ECIES) → ${displayName(target)} ok=$ok gid=${g.gid}")
            if (ok) return
        }
        if (!ensureSession(target)) {
            android.util.Log.w("LCSRX", "群邀请失败：ECIES 与加密会话都没成功")
            return
        }
        val membersArr = org.json.JSONArray()
        g.members.forEach { membersArr.put(JSONObject().put("u", it.uid).put("n", it.name)) }
        val payload = JSONObject()
            .put("ctl", "group-invite")
            .put("gid", g.gid)
            .put("name", g.name)
            .put("topic", g.topic)
            .put("members", membersArr)
            .put("ver", g.ver)
            .put("owner", g.ownerUid)
            .toString()

        val a = addr(target.uid)
        val cipher = org.signal.libsignal.protocol.SessionCipher(store, a)
        val ct = cipher.encrypt(payload.toByteArray(Charsets.UTF_8))
        val env = Envelope(
            kind = Envelope.Kind.MSG,
            senderTag = Envelope.tagOf(b64(me.identityKey().serialize())),
            seq = 0,
            ctType = ct.type,
            ciphertext = b64(ct.serialize()),
            mid = UUID.randomUUID().toString(),
        )
        val sent = transmit(msgTopic(target.mailbox), env.toJson())
        android.util.Log.i(
            "LCSGRP",
            "群邀请 → ${target.name} ok=$sent gid=${g.gid} ${g.members.size}人 " +
                "topic=lcs-msg-${target.mailbox.take(8)}…"
        )
        dev.lcs.msg.Diag.log(
            "GRP",
            "发邀请 → ${target.name} ok=$sent gid=${g.gid} topic=lcs-msg-${target.mailbox.take(8)}"
        )
    }

    /**
     * 发送群消息。
     *
     * 原本用 Sender Key（一次加密、一次投递），但 libsignal 0.86.5 的
     * GroupSessionBuilder.create() 并未把本机 Sender Key 落库，
     * GroupCipher.encrypt() 必然抛 InvalidSenderKeySessionException。
     *
     * 改为「逐成员用一对一会话加密分发」：
     *  - 3 人群 = 2 条密文，代价可接受
     *  - 成员变更天然生效，不需要重发任何密钥
     *  - 移除成员后就真的发不到他了
     */
    /**
     * 群发图片。
     * 附件只上传一次（所有成员指向同一个 URL），消息仍按成员逐条发——
     * 这样保持每个成员独立的前向保密，不必引入共享群密钥。
     */
    suspend fun sendGroupImage(gid: String, raw: ByteArray): Result<Unit> =
        withContext(Dispatchers.IO) {
            runCatching {
                val g = group(gid) ?: return@withContext Result.failure(
                    IllegalStateException("群不存在")
                )
                val myUidG = b64(me.identityKey().serialize())
                if (myUidG in g.muted) {
                    return@withContext Result.failure(
                        IllegalStateException("你已被群主禁言，无法发言")
                    )
                }
                val jpeg = ImageBox.compress(raw) ?: return@withContext Result.failure(
                    IllegalStateException("无法解码这张图片")
                )
                val sealed = ImageBox.seal(jpeg) ?: return@withContext Result.failure(
                    IllegalStateException("加密失败")
                )
                // 上传一次，所有人共用
                val blobUrl = dev.lcs.msg.net.Blob.upload(
                    "lcs-blob-g-" + g.gid, sealed.cipher
                ) ?: return@withContext Result.failure(
                    IllegalStateException("附件上传失败")
                )
                val img = ImageBox.encode(blobUrl, sealed.keyB64, sealed.ivB64, jpeg.size)
                android.util.Log.i(
                    "LCSIMG",
                    "群图已上传 url=${blobUrl.take(60)} cipher=${sealed.cipher.size}B jpeg=${jpeg.size}B"
                )

                val now = System.currentTimeMillis()
                var delivered = 0
                g.members.filter { it.uid != myUidG }.forEach { m ->
                    val c = contactByUid(m.uid) ?: return@forEach
                    if (runCatching { sendGroupImageTo(c, g, img) }.getOrDefault(false)) {
                        delivered++
                    }
                }
                // 本地先缓存，自己这边立刻能看
                val rid = insertMessage(
                    "g:$gid", outgoing = true, state = if (delivered > 0) 2 else 0, seq = 0,
                    ctType = 0, ct = "", ts = now,
                    text = "\u0001IMG",
                    img = img,
                    sender = myName().ifEmpty { "我" },
                )
                if (rid > 0) {
                    saveImageCache(rid, jpeg)
                    val okCache = loadImageCache(rid) != null
                    android.util.Log.i("LCSIMG", "群图本地缓存 rid=$rid ok=$okCache 送达=$delivered")
                } else {
                    android.util.Log.w("LCSIMG", "群图落库失败 rid=$rid")
                }
                if (delivered == 0) Result.failure(IllegalStateException("没有任何成员送达"))
                else Result.success(Unit)
            }.getOrElse { Result.failure(it) }
        }

    private suspend fun sendGroupImageTo(c: Contact, g: Group, img: JSONObject): Boolean {
        if (!ensureSession(c)) return false
        val payload = JSONObject()
            .put("ctl", "group-msg")
            .put("gid", g.gid)
            .put("text", "\u0001IMG")
            .put("from", myName().ifEmpty { "成员" })
            .put("img", img)
            .put("ts", System.currentTimeMillis())
            .toString()
        val a = addr(c.uid)
        val cipher = org.signal.libsignal.protocol.SessionCipher(store, a)
        val ct = cipher.encrypt(payload.toByteArray(Charsets.UTF_8))
        val env = Envelope(
            kind = Envelope.Kind.MSG,
            senderTag = Envelope.tagOf(b64(me.identityKey().serialize())),
            seq = 0,
            ctType = ct.type,
            ciphertext = b64(ct.serialize()),
            mid = UUID.randomUUID().toString(),
        )
        return transmitBatched(msgTopic(c.mailbox), env.toJson())
    }

    suspend fun sendGroup(gid: String, text: String): Result<Unit> = withContext(Dispatchers.IO) {
        try {
            val g = group(gid) ?: return@withContext Result.failure(IllegalStateException("群不存在"))
            val myUidS = b64(me.identityKey().serialize())
            if (myUidS in g.muted) {
                return@withContext Result.failure(
                    IllegalStateException("你已被群主禁言，无法发言")
                )
            }
            val now = System.currentTimeMillis()
            while (sendStamps.isNotEmpty() && now - sendStamps.first() > 60_000L) sendStamps.removeFirst()
            if (sendStamps.size >= RATE_LIMIT) {
                return@withContext Result.failure(IllegalStateException("发送过快：每分钟最多 $RATE_LIMIT 条"))
            }

            val myUid = b64(me.identityKey().serialize())
            val peers = g.members.filter { it.uid != myUid }
            if (peers.isEmpty()) {
                return@withContext Result.failure(IllegalStateException("群里没有其他成员"))
            }

            var delivered = 0
            peers.forEach { m ->
                val c = contactByUid(m.uid) ?: return@forEach
                val ok = runCatching { sendGroupText(c, g, text) }.getOrDefault(false)
                if (ok) delivered++
            }

            insertMessage(
                "g:$gid", outgoing = true, state = if (delivered > 0) 2 else 0, seq = 0,
                ctType = 0, ct = "", ts = now, text = text,
                sender = myName().ifEmpty { "我" },
            )
            sendStamps.addLast(now)
            android.util.Log.i("LCSGRP", "群消息 gid=$gid 送达 $delivered/${peers.size}")
            if (delivered == 0) {
                return@withContext Result.failure(IllegalStateException("没有任何成员送达"))
            }
            Result.success(Unit)
        } catch (e: Exception) {
            android.util.Log.w("LCSGRP", "sendGroup 异常 ${e.javaClass.simpleName}: ${e.message}")
            Result.failure(e)
        }
    }

    /** 用一对一会话把一个群消息投给某个成员。 */
    private suspend fun sendGroupText(target: Contact, g: Group, text: String): Boolean {
        if (!ensureSession(target)) {
            android.util.Log.w("LCSGRP", "群消息跳过 ${target.name}：会话未建立")
            return false
        }
        // 只带必要字段：成员表由 group-add/group-remove 单独同步，
        // 每条群消息都塞一遍会让载荷膨胀到 2-3KB。
        val payload = JSONObject()
            .put("ctl", "group-msg")
            .put("gid", g.gid)
            .put("text", text)
            .put("from", myName().ifEmpty { "成员" })
            .put("ts", System.currentTimeMillis())
            .toString()
        val a = addr(target.uid)
        val cipher = org.signal.libsignal.protocol.SessionCipher(store, a)
        val ct = cipher.encrypt(payload.toByteArray(Charsets.UTF_8))
        val env = Envelope(
            kind = Envelope.Kind.MSG,
            senderTag = Envelope.tagOf(b64(me.identityKey().serialize())),
            seq = 0,
            ctType = ct.type,
            ciphertext = b64(ct.serialize()),
            mid = UUID.randomUUID().toString(),
        )
        return transmitBatched(msgTopic(target.mailbox), env.toJson())
    }

    /** 只有群主能发起的群管理消息。 */
    private val GROUP_ADMIN_CTLS = setOf(
        "group-add", "group-remove", "group-kick",
        "group-mute", "group-transfer", "group-invite",
    )

    /** 处理群相关控制消息，返回 true 表示已消费。 */
    /** approve/reject 通过请求信箱到达：没有发送者联系人，直接就地应用。 */
    private suspend fun handleJoinReplyDirect(o: JSONObject): Boolean {
        val ctl = o.optString("ctl")
        val gid = o.optString("gid")
        return if (ctl == "group-join-approve") {
            val realOwner = o.optString("owner", "")
            if (group(gid) != null) {
                setMyPendingJoin(gid, false)
                return true
            }
            val arr = o.optJSONArray("members")
            val memList = ArrayList<Group.Member>()
            val mbMap = HashMap<String, String>()
            if (arr != null) {
                for (i in 0 until arr.length()) {
                    val m = arr.optJSONObject(i) ?: continue
                    val u = m.optString("u")
                    if (u.isEmpty()) continue
                    memList.add(Group.Member(u, m.optString("n", "成员")))
                    val mb = m.optString("mb")
                    if (mb.isNotEmpty()) mbMap[u] = mb
                }
            }
            val myUidA = b64(me.identityKey().serialize())
            if (memList.none { it.uid == myUidA }) memList.add(Group.Member(myUidA, myName()))
            val g = Group(
                gid = gid,
                name = o.optString("name", "群聊"),
                topic = o.optString("topic", "lcs-grp-$gid"),
                members = memList,
                ver = o.optLong("ver", 1L),
                ownerUid = realOwner,
            )
            db.writableDatabase.execSQL("DELETE FROM kv WHERE k=?", arrayOf("gleft.$gid"))
            saveGroup(g)
            setMyPendingJoin(gid, false)
            db.writableDatabase.execSQL("DELETE FROM kv WHERE k=?", arrayOf("gjr.mine.$gid"))
            var added = 0
            mbMap.forEach { (u, mb) ->
                if (u == myUidA) return@forEach
                val ex = contactByUid(u)
                if (ex == null) {
                    upsertContact(
                        Contact(
                            id = UUID.randomUUID().toString().replace("-", "").substring(0, 16),
                            name = "",
                            nickname = memList.firstOrNull { it.uid == u }?.name ?: "群成员",
                            uid = u, mailbox = mb, tag = Envelope.tagOf(u),
                            outSeq = System.currentTimeMillis() / 1000L,
                            lastRecv = 0, groupOnly = true,
                        )
                    )
                    added++
                } else if (ex.mailbox.isEmpty()) {
                    upsertContact(ex.copy(mailbox = mb))
                    added++
                }
            }
            runCatching { onGroupCreated?.invoke(g) }
            bumpUi()
            groupApprovedNotice = "已加入「${g.name}」（${g.members.size} 人）"
            android.util.Log.i("LCSGRP", "ECIES 入群通过：${g.name} 成员=${g.members.size} 补建=$added")
            // 立刻拉成员资料：否则群列表里全是默认头像和错名字
            CoroutineScope(Dispatchers.IO).launch {
                runCatching { pullProfiles() }
                runCatching { pullGroupMembers() }
                bumpUi()
            }
            true
        } else {
            val gname = myJoinState(gid)?.name ?: "群聊"
            setMyPendingJoin(gid, false)
            kvPutStr(
                "gjr.mine.$gid",
                JSONObject().put("n", gname)
                    .put("ts", System.currentTimeMillis())
                    .put("r", o.optString("reason", "群主拒绝了你的申请"))
                    .toString()
            )
            groupRejectedNotice = "「$gname」${o.optString("reason", "群主拒绝了你的申请")}"
            bumpUi()
            true
        }
    }

    private suspend fun handleGroupCtl(c: Contact, ctl: JSONObject): Boolean {
        android.util.Log.i("LCSGRP", "handleGroupCtl kind=${ctl.optString("ctl")} from=${displayName(c)}")
        // 统一权限闸门：群管理类消息只能由群主发起。
        // 之前只在 group-add/remove 里加过，group-kick 漏了 —— 任何成员一条消息就能把群删掉。
        val kind = ctl.optString("ctl")
        if (kind in GROUP_ADMIN_CTLS) {
            val gidCk = ctl.optString("gid")
            val gCk = group(gidCk)
            if (gCk != null && gCk.ownerUid.isNotEmpty() && c.uid != gCk.ownerUid) {
                android.util.Log.w(
                    "LCSGRP",
                    "拒绝非群主的 $kind：${displayName(c)} gid=$gidCk"
                )
                return true
            }
        }
        when (kind) {
            // 群消息：逐成员分发过来的
            "group-msg" -> {
                val gid = ctl.optString("gid")
                if (gid.isEmpty()) return true
                // 已被移除的成员仍持有 topic，必须按成员表拦掉他的消息
                val existingGroup = group(gid)
                if (existingGroup != null && existingGroup.members.none { it.uid == c.uid }) {
                    android.util.Log.w("LCSGRP", "丢弃非成员消息：${c.name}")
                    return true
                }
                if (existingGroup != null && existingGroup.muted.contains(c.uid)) {
                    android.util.Log.w("LCSGRP", "丢弃被禁言成员的消息：${c.name}")
                    return true
                }
                // 群不存在就丢弃：必须先接受群邀请才能入群，
                // 否则「发一条消息就把人拉进群」会绕过确认流程。
                if (group(gid) == null) {
                    android.util.Log.i("LCSGRP", "未入群，丢弃群消息 gid=$gid")
                    dev.lcs.msg.Diag.log("GRP", "丢弃群消息（未入群）gid=$gid from ${c.name}")
                    return true
                }
                val gts = ctl.optLong("ts", System.currentTimeMillis())
                // 群消息没有独立信封 id：用「群+发送者+时间戳」合成去重键。
                // MQTT 和 ntfy 是双通道，同一条消息会到两次；ntfy 缓存还会重放。
                val gmid = "g|$gid|" + c.uid.take(12) + "|$gts"
                val imgObjG = ctl.optJSONObject("img")
                val fileObjG = ctl.optJSONObject("file")
                val grid = insertMessage(
                    "g:$gid", outgoing = false, state = 3, seq = 0,
                    ctType = 0, ct = "", ts = gts,
                    text = ctl.optString("text", ""),
                    img = imgObjG,
                    file = fileObjG,
                    mid = gmid,
                    // 不信消息里的 from：那是发送方可控的字符串，可以冒充别人。
                    // 一律用本地联系人记录（Signal 会话绑定的身份）的名字。
                    sender = displayName(c),
                )
                if (grid < 0) {
                    android.util.Log.i("LCSGRP", "重复群消息，跳过 gid=$gid")
                    return true
                }
                // 带图群消息：后台把附件拉回来
                if (imgObjG != null && grid > 0) {
                    val ridG = grid
                    val urlG = imgObjG.optString("u")
                    val kG = imgObjG.optString("k")
                    val ivG = imgObjG.optString("i")
                    if (urlG.isNotEmpty()) {
                        CoroutineScope(Dispatchers.IO).launch {
                            runCatching {
                                val blob = dev.lcs.msg.net.Blob.download(urlG)
                                if (blob == null) {
                                    android.util.Log.w("LCSIMG", "群图下载失败 rid=$ridG")
                                    return@runCatching
                                }
                                val jpeg = ImageBox.open(blob, kG, ivG)
                                if (jpeg == null) {
                                    android.util.Log.w("LCSIMG", "群图解密失败 rid=$ridG")
                                    return@runCatching
                                }
                                saveImageCache(ridG, jpeg)
                                bumpUi()
                                android.util.Log.i("LCSIMG", "群图入库 ${jpeg.size}B rid=$ridG")
                            }.onFailure {
                                android.util.Log.e("LCSIMG", "群图异常 rid=$ridG：${it.message}")
                            }
                        }
                    }
                }
                if (activeChat != "g:$gid") bumpUnread("g:$gid")
                lastIncoming = Triple(
                    "g:$gid",
                    (ctl.optString("from", "").ifEmpty { c.name }) + " @ " + (group(gid)?.name ?: "群聊"),
                    ctl.optString("text", "")
                )
                android.util.Log.i("LCSGRP", "收到群消息 gid=$gid from ${c.name}")
                dev.lcs.msg.Diag.log("GRP", "收群消息 gid=$gid from ${c.name}")
                return true
            }
            // 被踢：清理本地群与消息（自愿执行，改过的客户端可以不遵守）
            "group-kick" -> {
                val gid = ctl.optString("gid")
                val nm = ctl.optString("name", "群聊")
                // 二次确认：即使闸门放行（老群 ownerUid 为空），也不能踢掉群主自己
                val gk = group(gid)
                val myUidK = runCatching { b64(me.identityKey().serialize()) }.getOrNull()
                if (gk != null && myUidK != null && gk.ownerUid == myUidK) {
                    android.util.Log.w("LCSGRP", "拒绝踢出群主自己 gid=$gid")
                    return true
                }
                if (gid.isNotEmpty()) {
                    deleteGroup(gid)
                    dropMessagesFor("g:$gid")
                    pendingKickNotice = "你已被移出群聊「$nm」，本地记录已清除"
                    android.util.Log.i("LCSGRP", "已被移出群「$nm」，本地数据已清除")
                }
                return true
            }
            // 有人凭邀请码申请入群：只有群主能收到，存进待审列表
            "group-join-request" -> {
                val gid = ctl.optString("gid")
                val g = group(gid) ?: return true
                if (!isOwner(g)) {
                    android.util.Log.w("LCSGRP", "非群主收到入群申请，忽略：${displayName(c)}")
                    return true
                }
                // 已在群里就不用申请
                if (g.members.any { it.uid == c.uid }) return true
                // 1 小时内拒绝过：挡住补发产生的"拒绝后又冒出来"，
                // 但别拦太久，群主改主意时对方还能重新申请
                val rejAt = kvGetLong("gjr.$gid.${c.uid}")
                if (rejAt > 0L && System.currentTimeMillis() - rejAt < 3600_000L) {
                    android.util.Log.i("LCSGRP", "已拒绝过，忽略重复申请：${displayName(c)}")
                    return true
                }
                val ts = ctl.optLong("ts", System.currentTimeMillis())
                // 防重放：同一人同一时刻只保留最新一条
                val exist = pendingJoinRequests(gid).firstOrNull { it.uid == c.uid }
                if (exist != null && exist.ts >= ts) return true
                saveJoinReq(
                    JoinReq(
                        gid = gid,
                        uid = c.uid,
                        name = ctl.optString("n", displayName(c)),
                        mailbox = ctl.optString("mb", c.mailbox),
                        ts = ts,
                        code = ctl.optString("code", ""),
                    )
                )
                pendingJoinNotice = "${ctl.optString("n", displayName(c))} 申请加入「${g.name}」"
                bumpUi()
                android.util.Log.i("LCSGRP", "收到入群申请：${displayName(c)} → ${g.name}")
                return true
            }
            // 群主同意了我的申请：这里才真正建群
            "group-join-approve" -> {
                val gid = ctl.optString("gid")
                android.util.Log.i("LCSGRP", "approve 分支进入 gid=$gid 本地已有群=${group(gid) != null}")
                if (gid.isEmpty()) return true
                if (group(gid) != null) {
                    setMyPendingJoin(gid, false)
                    android.util.Log.i("LCSGRP", "approve 跳过：群已存在")
                    return true
                }
                val expectOwner = kvGetStr("greq.owner.$gid") ?: ""
                // 群主可能是老群（ownerUid 为空），此时 realOwner 会退化成 c.uid
                val realOwner = ctl.optString("owner", "").ifEmpty { c.uid }
                if (expectOwner.isNotEmpty() && realOwner.isNotEmpty() && realOwner != expectOwner) {
                    android.util.Log.w(
                        "LCSGRP",
                        "审批来源与邀请码不符，忽略 gid=$gid expect=${expectOwner.take(8)} real=${realOwner.take(8)}"
                    )
                    return true
                }
                val arr = ctl.optJSONArray("members")
                val memList = ArrayList<Group.Member>()
                val mbMap = HashMap<String, String>()
                if (arr != null) {
                    for (i in 0 until arr.length()) {
                        val m = arr.optJSONObject(i) ?: continue
                        val u = m.optString("u")
                        if (u.isEmpty()) continue
                        memList.add(Group.Member(u, m.optString("n", "成员")))
                        val mb = m.optString("mb")
                        if (mb.isNotEmpty()) mbMap[u] = mb
                    }
                }
                val myUidA = b64(me.identityKey().serialize())
                if (memList.none { it.uid == myUidA }) {
                    memList.add(Group.Member(myUidA, myName()))
                }
                val g = Group(
                    gid = gid,
                    name = ctl.optString("name", "群聊"),
                    topic = ctl.optString("topic", "lcs-grp-$gid"),
                    members = memList,
                    ver = ctl.optLong("ver", 1L),
                    ownerUid = realOwner,
                )
                db.writableDatabase.execSQL("DELETE FROM kv WHERE k=?", arrayOf("gleft.$gid"))
                saveGroup(g)
                setMyPendingJoin(gid, false)
                // 进群了就清掉可能残留的「被拒绝」提示
                db.writableDatabase.execSQL("DELETE FROM kv WHERE k=?", arrayOf("gjr.mine.$gid"))
                // 给每个陌生成员建影子联系人（含 mailbox），否则群消息发不出去
                var added = 0
                mbMap.forEach { (u, mb) ->
                    if (u == myUidA) return@forEach
                    val ex = contactByUid(u)
                    if (ex == null) {
                        upsertContact(
                            Contact(
                                id = UUID.randomUUID().toString().replace("-", "").substring(0, 16),
                                name = "",
                                nickname = memList.firstOrNull { it.uid == u }?.name ?: "群成员",
                                uid = u,
                                mailbox = mb,
                                tag = Envelope.tagOf(u),
                                outSeq = System.currentTimeMillis() / 1000L,
                                lastRecv = 0,
                                groupOnly = true,
                            )
                        )
                        added++
                    } else if (ex.mailbox.isEmpty()) {
                        upsertContact(ex.copy(mailbox = mb))
                        added++
                    }
                }
                runCatching { onGroupCreated?.invoke(g) }
                bumpUi()
                groupApprovedNotice = "已加入「${g.name}」（${g.members.size} 人）"
                android.util.Log.i("LCSGRP", "入群申请通过：${g.name} 成员=${g.members.size} 补建信箱=$added")
                // 立刻拉成员资料：否则群列表里全是默认头像和错名字
                CoroutineScope(Dispatchers.IO).launch {
                    runCatching { pullProfiles() }
                    runCatching { pullGroupMembers() }
                    bumpUi()
                }
                return true
            }
            // 群主拒绝了我的申请
            "group-join-reject" -> {
                val gid = ctl.optString("gid")
                if (gid.isNotEmpty()) {
                    val gname = myJoinState(gid)?.name ?: "群聊"
                    setMyPendingJoin(gid, false)
                    // 持久化拒绝状态：即使弹窗错过，界面上也能看到
                    kvPutStr(
                        "gjr.mine.$gid",
                        JSONObject()
                            .put("n", gname)
                            .put("ts", System.currentTimeMillis())
                            .put("r", ctl.optString("reason", "群主拒绝了你的申请"))
                            .toString()
                    )
                    groupRejectedNotice = "「$gname」${ctl.optString("reason", "群主拒绝了你的申请")}"
                    bumpUi()
                }
                return true
            }
            "group-rename" -> {
                val gid = ctl.optString("gid")
                val g = group(gid) ?: return true
                if (g.ownerUid.isNotEmpty() && c.uid != g.ownerUid) {
                    android.util.Log.w("LCSGRP", "拒绝非群主改名：${displayName(c)}")
                    return true
                }
                val nm = ctl.optString("name", "").trim().take(12)
                if (nm.isNotEmpty() && nm != g.name) {
                    saveGroup(g.copy(name = nm, ver = ctl.optLong("ver", g.ver + 1)))
                    bumpUi()
                    android.util.Log.i("LCSGRP", "群名更新为「$nm」")
                }
                return true
            }
            "group-roster" -> {
                val gid = ctl.optString("gid")
                val gR = group(gid) ?: return true
                if (gR.ownerUid.isNotEmpty() && c.uid != gR.ownerUid) {
                    android.util.Log.w("LCSGRP", "拒绝非群主的名册：${displayName(c)}")
                    return true
                }
                val arr = ctl.optJSONArray("members") ?: return true
                var added = 0
                for (i in 0 until arr.length()) {
                    val m = arr.optJSONObject(i) ?: continue
                    val u = m.optString("u")
                    val mb = m.optString("mb")
                    if (u.isEmpty() || mb.isEmpty()) continue
                    val myUidR = runCatching { b64(me.identityKey().serialize()) }.getOrNull() ?: ""
                    if (u == myUidR) continue
                    val exist = contactByUid(u)
                    if (exist == null) {
                        // 群成员不是我的好友：建影子记录拿到信箱，但不进联系人列表
                        upsertContact(
                            Contact(
                                id = UUID.randomUUID().toString().replace("-", "").substring(0, 16),
                                name = "",
                                nickname = m.optString("n", "群成员"),
                                uid = u,
                                mailbox = mb,
                                tag = Envelope.tagOf(u),
                                outSeq = System.currentTimeMillis() / 1000L,
                                lastRecv = 0,
                                groupOnly = true,
                            )
                        )
                        added++
                    } else if (exist.mailbox.isEmpty()) {
                        upsertContact(exist.copy(mailbox = mb))
                        added++
                    }
                }
                bumpUi()
                android.util.Log.i("LCSGRP", "收到名册 gid=$gid，补建 $added 个成员信箱")
                return true
            }
            "group-mute" -> {
                val gid = ctl.optString("gid")
                val gm = group(gid) ?: return true
                val mutedArr = ctl.optJSONArray("muted")
                val newMuted = ArrayList<String>()
                if (mutedArr != null) {
                    for (i in 0 until mutedArr.length()) newMuted.add(mutedArr.getString(i))
                }
                if (newMuted.toSet() == gm.muted.toSet()) return true
                val myUidM = runCatching { b64(me.identityKey().serialize()) }.getOrNull() ?: ""
                val iAmMuted = myUidM in newMuted
                val wasMuted = myUidM in gm.muted
                saveGroup(gm.copy(muted = newMuted, ver = ctl.optLong("ver", gm.ver + 1)))
                bumpUi()
                if (iAmMuted && !wasMuted) {
                    pendingMuteNotice = "你已被群主禁言"
                } else if (!iAmMuted && wasMuted) {
                    pendingMuteNotice = "你已被解除禁言"
                }
                android.util.Log.i("LCSGRP", "禁言表更新 gid=$gid 共 ${newMuted.size} 人")
                return true
            }
            // 有人凭邀请码进来了：加进成员表并广播
            "group-join" -> {
                val gid = ctl.optString("gid")
                val g = group(gid) ?: return true
                if (g.members.any { it.uid == c.uid }) return true
                // 准入校验：要么我邀请过他，要么他带的是有效邀请码
                val invitedAt = kvGetLong("ginvited.$gid." + c.uid)
                val viaCode = ctl.optLong("ic", 0L) > 0L
                if (invitedAt <= 0L && !viaCode) {
                    android.util.Log.w(
                        "LCSGRP",
                        "拒绝未受邀入群：${displayName(c)} gid=$gid"
                    )
                    return true
                }
                kvPutLong("ginvited.$gid." + c.uid, 0L)   // 用掉就清
                val ng = g.copy(
                    members = g.members + Group.Member(c.uid, ctl.optString("n", c.name)),
                    ver = g.ver + 1,
                )
                saveGroup(ng)
                broadcastGroupCtl(ng, "group-add", c)
                runCatching { publishGroupState(ng) }
                // 落一条系统提示，群主不用去成员列表也能知道有人进来了
                val who = ctl.optString("n", "").ifEmpty { displayName(c) }
                insertMessage(
                    "g:$gid", outgoing = false, state = 3, seq = 0,
                    ctType = 0, ct = "", ts = System.currentTimeMillis(),
                    text = "⟨系统⟩ $who 加入了群聊（现 ${ng.members.size} 人）",
                    mid = "sys|$gid|join|" + c.uid.take(12) + "|" + System.currentTimeMillis(),
                )
                bumpUi()
                // 给新人单独回一份完整名册（含 mailbox），
                // 否则他只有我的信箱，跟其他成员根本建不了会话。
                runCatching { sendRosterTo(c, ng) }
                android.util.Log.i("LCSGRP", "$who 凭邀请码入群「${g.name}」")
                return true
            }
            // 群主转让：只有当前群主能发起
            "group-transfer" -> {
                val gid = ctl.optString("gid")
                val g = group(gid) ?: return true
                // c 的身份由 Signal 会话保证，无法伪造
                if (g.ownerUid.isNotEmpty() && c.uid != g.ownerUid) {
                    android.util.Log.w("LCSGRP", "非群主尝试转让，忽略：${c.name}")
                    return true
                }
                val newOwner = ctl.optString("newOwner")
                if (newOwner.isEmpty()) return true
                saveGroup(g.copy(ownerUid = newOwner, ver = ctl.optLong("ver", g.ver + 1)))
                val nm = g.members.firstOrNull { it.uid == newOwner }?.name ?: "新群主"
                android.util.Log.i("LCSGRP", "群主变更为 $nm")
                pendingTransferNotice = "「${g.name}」的群主已变更为 $nm"
                return true
            }
            // 成员变更：以版本号大的为准
            "group-add", "group-remove" -> {
                val gid = ctl.optString("gid")
                val ver = ctl.optLong("ver", 0L)
                val exist = group(gid)
                // 权限校验：成员变更只能由群主发起。
                // 老群 ownerUid 为空时放行一次（后面会自动认领）。
                if (exist != null && exist.ownerUid.isNotEmpty() && c.uid != exist.ownerUid) {
                    android.util.Log.w(
                        "LCSGRP",
                        "拒绝非群主的成员变更：${displayName(c)} gid=$gid"
                    )
                    return true
                }
                // 本地没有这个群：分两种情况
                //   a) 我自己在这个成员表里 → 是新入群通知，必须建档
                //   b) 我不在表里            → 我退群了，忽略（否则会被反复复活）
                if (exist == null) {
                    val myUidCheck = b64(me.identityKey().serialize())
                    val arrCheck = ctl.optJSONArray("members")
                    var iAmIn = false
                    if (arrCheck != null) {
                        for (i in 0 until arrCheck.length()) {
                            if (arrCheck.getJSONObject(i).optString("u") == myUidCheck) {
                                iAmIn = true; break
                            }
                        }
                    }
                    if (!iAmIn) {
                        android.util.Log.i("LCSGRP", "不在成员表内，忽略群变更 gid=$gid")
                        return true
                    }
                    android.util.Log.i("LCSGRP", "收到入群通知（本地无群），开始建档 gid=$gid")
                }
                if (exist != null && ver <= exist.ver) return true
                val arr = ctl.optJSONArray("members") ?: return true
                val members = ArrayList<Group.Member>()
                for (i in 0 until arr.length()) {
                    val o = arr.getJSONObject(i)
                    members.add(Group.Member(o.optString("u"), o.optString("n", "成员")))
                }
                val mutedArr = ctl.optJSONArray("muted")
                val mutedList = ArrayList<String>()
                if (mutedArr != null) for (i in 0 until mutedArr.length()) mutedList.add(mutedArr.getString(i))
                saveGroup(
                    Group(
                        gid = gid,
                        name = ctl.optString("name", exist?.name ?: "群聊"),
                        topic = ctl.optString("topic", exist?.topic ?: ""),
                        members = members,
                        ver = ver,
                        ownerUid = ctl.optString("owner", exist?.ownerUid ?: ""),
                        muted = mutedList,
                    )
                )
                val myUidNow = b64(me.identityKey().serialize())
                val iAmIn = members.any { it.uid == myUidNow }
                if (!iAmIn && ctl.optString("ctl") == "group-remove") {
                    // 我已被移出：删掉本地群，等群主重新邀请时重新入群
                    rejectGroupInvite(gid)
                    db.writableDatabase.execSQL("DELETE FROM kv WHERE k=?", arrayOf(grpKey(gid)))
                    dropMessagesFor("g:$gid")
                    clearUnread("g:$gid")
                    bumpUi()
                    pendingKickNotice = "你已被移出群聊"
                    android.util.Log.i("LCSGRP", "已被移出群 $gid，本地数据已清理")
                    return true
                }
                // 成员里可能有人还没建档（比如被邀请码带进来的陌生人）：
                // 没有 Contact 就发不出群消息，这里按 uid 补一个占位档，
                // 之后 pullProfiles 会把昵称和头像补全。
                val myUid2 = b64(me.identityKey().serialize())
                members.filter { it.uid != myUid2 }.forEach { m ->
                    if (contactByUid(m.uid) == null) {
                        runCatching {
                            upsertContact(
                                Contact(
                                    id = UUID.randomUUID().toString().replace("-", "").substring(0, 16),
                                    name = "",
                                    nickname = m.name.ifEmpty { "群成员" },
                                    uid = m.uid,
                                    mailbox = "",          // 等对方主动联系时补全
                                    tag = Envelope.tagOf(m.uid),
                                    outSeq = System.currentTimeMillis() / 1000L,
                                    lastRecv = 0,
                                )
                            )
                            android.util.Log.i("LCSGRP", "群成员补档：${m.name}")
                        }
                    }
                }
                android.util.Log.i("LCSGRP", "${ctl.optString("ctl")} gid=$gid ver=$ver ${members.size}人 静音${mutedList.size}人")
                return true
            }
            "group-invite" -> {
                val gid = ctl.getString("gid")
                val membersArr = ctl.optJSONArray("members")
                val members = ArrayList<Group.Member>()
                if (membersArr != null) {
                    for (i in 0 until membersArr.length()) {
                        val m = membersArr.getJSONObject(i)
                        members.add(Group.Member(m.optString("u"), m.optString("n", "")))
                    }
                }
                val gleftAt = kvGetLong("gleft." + gid)
                val invSq = ctl.optLong("sq", 0L)
                if (gleftAt > 0L && invSq > 0L && invSq <= gleftAt) {
                    android.util.Log.i("LCSGRP", "退群前的旧邀请（sq=$invSq ≤ $gleftAt），忽略")
                    return true
                }
                val inv = GroupInvite(
                    gid = gid,
                    name = ctl.optString("name", "群聊"),
                    topic = ctl.optString("topic", ""),
                    members = members,
                    fromName = ctl.optString("from", "").ifEmpty { displayName(c) },
                    skdmB64 = "",
                    ts = System.currentTimeMillis(),
                    ownerUid = ctl.optString("owner", ""),
                )
                saveGroupInvite(inv)
                android.util.Log.i("LCSGRP", "收到群邀请 ${inv.name} from ${displayName(c)}，等待确认")
                dev.lcs.msg.Diag.log("GRP", "收到邀请「${inv.name}」from ${c.name}")
                return true
            }
            "group-skdm" -> return true   // 旧协议残留，忽略
        }
        return false
    }

    // ---------------- 自己的昵称 ----------------

    fun myName(): String =
        db.readableDatabase.rawQuery("SELECT v FROM kv WHERE k=?", arrayOf("my.name")).use {
            if (it.moveToFirst()) FieldCrypto.decStr(it.getBlob(0)) else ""
        }

    fun setMyName(n: String) {
        db.writableDatabase.execSQL(
            "INSERT OR REPLACE INTO kv(k,v) VALUES(?,?)",
            arrayOf("my.name", FieldCrypto.encStr(n.trim().take(30)))
        )
    }

    // ---------------- 身份快照（昵称 + 小头像） ----------------

    /** 每个人一个公开 profile topic：昵称和小头像放在这里，谁都能拉。 */
    fun profileTopic(uid: String): String =
        "lcs-prof-" + MessageDigest.getInstance("SHA-256")
            .digest(uid.toByteArray(Charsets.UTF_8))
            .copyOfRange(0, 12).joinToString("") { String.format("%02x", it) }

    private fun thumbFile(cid: String) = java.io.File(ctx.filesDir, "avatars/$cid.thumb")

    /** 自己头像的存储键：身份公钥的 base64。 */
    fun myAvatarCid(): String = b64(me.identityKey().serialize())

    fun loadThumb(cid: String): ByteArray? {
        val f = thumbFile(cid)
        if (!f.exists()) return null
        return runCatching { FieldCrypto.dec(f.readBytes()) }.getOrNull()
    }

    fun saveThumb(cid: String, bytes: ByteArray) {
        runCatching {
            val f = thumbFile(cid)
            f.parentFile?.mkdirs()
            f.writeBytes(FieldCrypto.enc(bytes))
            bumpUi()
        }
    }

    /** 生成 48×48 的 WebP 缩略图（约 1–1.5 KB，base64 后仍远低于 ntfy 单条上限）。 */
    private fun makeThumb(src: ByteArray): ByteArray? = runCatching {
        val bmp = android.graphics.BitmapFactory.decodeByteArray(src, 0, src.size) ?: return@runCatching null
        val side = minOf(bmp.width, bmp.height)
        val square = android.graphics.Bitmap.createBitmap(
            bmp, (bmp.width - side) / 2, (bmp.height - side) / 2, side, side
        )
        val scaled = android.graphics.Bitmap.createScaledBitmap(square, 48, 48, true)
        val out = java.io.ByteArrayOutputStream()
        runCatching { scaled.compress(android.graphics.Bitmap.CompressFormat.WEBP_LOSSY, 70, out) }
        if (out.size() == 0) scaled.compress(android.graphics.Bitmap.CompressFormat.JPEG, 70, out)
        out.toByteArray().takeIf { it.isNotEmpty() }
    }.getOrNull()

    /** 发布自己的身份快照（明文：昵称和头像是给别人看的）。 */
    suspend fun publishProfile(): Boolean = withContext(Dispatchers.IO) {
        runCatching {
            val myUid = b64(me.identityKey().serialize())
            val thumb = loadAvatar(myUid)?.let { makeThumb(it) }
                ?: loadThumb(myUid)
            val body = JSONObject()
                .put("u", myUid)
                .put("n", myName())
                .put("a", if (thumb != null) android.util.Base64.encodeToString(thumb, android.util.Base64.NO_WRAP) else "")
                .put("ts", System.currentTimeMillis())
                .toString()
            val ok = ntfy.publishOnce(profileTopic(myUid), body)
            android.util.Log.i("LCSPROF", "发布身份快照 ok=$ok thumb=${thumb?.size ?: 0}B")
            ok
        }.getOrDefault(false)
    }

    /** 拉取所有联系人的身份快照并应用（昵称 + 缩略头像）。 */
    /**
     * 刷新区成员的身份快照。
     *
     * 群成员不一定是好友，但快照 topic 由 uid 哈希推导，任何人都能拉。
     * 所以 B 没加 C，也能拿到 C 的最新昵称和头像。
     */
    suspend fun pullGroupMembers() {
        withContext(Dispatchers.IO) {
            val myUid = b64(me.identityKey().serialize())
            groups().forEach { g ->
                var g2 = g
                var touched = false
                g.members.forEach { m ->
                    if (m.uid == myUid) return@forEach
                    val known = contactByUid(m.uid)
                    // 真联系人走 pullProfiles；影子联系人（只建了档的群成员）必须在这里拉
                    if (known != null && !known.groupOnly) return@forEach
                    runCatching {
                        val items = ntfy.pollOnce(profileTopic(m.uid), null)
                        if (items.isEmpty()) return@runCatching
                        val best = items.mapNotNull { (_, body) ->
                            runCatching { JSONObject(body) }.getOrNull()
                        }.maxByOrNull { it.optLong("ts", 0L) } ?: return@runCatching
                        val u = best.optString("u", "")
                        if (u.isNotEmpty() && u != m.uid) return@runCatching
                        // 头像：影子联系人只能从这里拿
                        val avB64 = best.optString("a", "")
                        if (avB64.isNotEmpty()) {
                            runCatching {
                                val bytes = android.util.Base64.decode(avB64, android.util.Base64.NO_WRAP)
                                if (bytes.isNotEmpty()) {
                                    saveThumb(m.uid, bytes)
                                    contactByUid(m.uid)?.let { saveThumb(it.id, bytes) }
                                }
                            }
                        }
                        val nk = best.optString("n", "").trim()
                        if (nk.isEmpty() || nk == m.name || nk.startsWith("用户")) return@runCatching
                        g2 = g2.copy(
                            members = g2.members.map {
                                if (it.uid == m.uid) it.copy(name = nk) else it
                            }
                        )
                        // 群成员名字更新了，影子联系人的昵称也要跟着变，
                        // 否则界面优先显示 displayName(联系人) 还是旧的
                        contactByUid(m.uid)?.let { cc ->
                            if (cc.nickname != nk) upsertContact(cc.copy(nickname = nk))
                        }
                        touched = true
                        android.util.Log.i("LCSPROF", "群成员昵称更新：$nk")
                    }
                }
                if (touched) {
                    saveGroup(g2)
                    bumpUi()
                }
            }
        }
    }

    /** 单独刷新一个联系人的身份快照（打开聊天时调用）。 */
    suspend fun refreshContactProfile(cid: String) {
        withContext(Dispatchers.IO) {
            runCatching {
                val c = contact(cid) ?: return@withContext
                val items = ntfy.pollOnce(profileTopic(c.uid), null)
                if (items.isEmpty()) return@withContext
                val best = items.mapNotNull { (_, body) ->
                    runCatching { JSONObject(body) }.getOrNull()
                }.maxByOrNull { it.optLong("ts", 0L) } ?: return@withContext
                val u = best.optString("u", "")
                if (u.isNotEmpty() && u != c.uid) return@withContext
                val nk = best.optString("n", "").trim()
                if (nk.isNotEmpty() && nk != c.nickname && !nk.startsWith("用户")) {
                    upsertContact(c.copy(nickname = nk))
                }
                val av = best.optString("a", "")
                if (av.isNotEmpty()) {
                    val bytes = runCatching {
                        android.util.Base64.decode(av, android.util.Base64.NO_WRAP)
                    }.getOrNull()
                    if (bytes != null && bytes.isNotEmpty()) {
                        saveThumb(c.id, bytes)
                        // 群成员列表用 uid 当 key，必须再存一份
                        if (c.uid.isNotEmpty() && c.uid != c.id) saveThumb(c.uid, bytes)
                    }
                }
                bumpUi()
            }
        }
    }

    suspend fun pullProfiles(): Int = withContext(Dispatchers.IO) {
        var n = 0
        contacts().forEach { c ->
            runCatching {
                val items = ntfy.pollOnce(profileTopic(c.uid), null)
                if (items.isEmpty()) return@forEach

                // 按 ts 取最新，不依赖 ntfy 的返回顺序（那边不保证排序）
                val best = items.mapNotNull { (_, body) ->
                    runCatching { JSONObject(body) }.getOrNull()
                }.maxByOrNull { it.optLong("ts", 0L) } ?: return@forEach

                // 身份校验：topic 是公开的，防别人往里写假快照
                val u = best.optString("u", "")
                if (u.isNotEmpty() && u != c.uid) {
                    android.util.Log.w("LCSPROF", "快照身份不符，丢弃：${c.nickname}")
                    return@forEach
                }

                // 时间水位：只接受比上次更新的快照，避免旧数据覆盖新数据
                val ts = best.optLong("ts", 0L)
                val lastTs = kvGetLong("profTs." + c.id)
                if (ts > 0L && ts <= lastTs) return@forEach
                if (ts > 0L) kvPutLong("profTs." + c.id, ts)

                var changed = false
                val nk = best.optString("n", "").trim()
                if (nk.isNotEmpty() && nk != c.nickname && !nk.startsWith("用户")) {
                    upsertContact(c.copy(nickname = nk))
                    changed = true
                }
                val av = best.optString("a", "")
                if (av.isNotEmpty() && loadAvatar(c.id) == null) {
                    val bytes = runCatching {
                        android.util.Base64.decode(av, android.util.Base64.NO_WRAP)
                    }.getOrNull()
                    if (bytes != null && bytes.isNotEmpty()) {
                        saveThumb(c.id, bytes)
                        // 群成员列表用 uid 当 key，必须再存一份
                        if (c.uid.isNotEmpty() && c.uid != c.id) saveThumb(c.uid, bytes)
                    }
                }
                if (changed) n++
            }
        }
        if (n > 0) android.util.Log.i("LCSPROF", "身份快照更新 $n 位联系人")
        n
    }

    // ---------------- 自检 ----------------

    /** 跑一遍关键链路，返回逐项结果。全程只读 + 一次临时发布。 */
    suspend fun selfCheck(): List<String> = withContext(Dispatchers.IO) {
        val out = ArrayList<String>()

        // 1) 身份
        runCatching {
            val ik = me.identityKey().serialize()
            out.add("身份: OK (${b64(ik).take(10)}…)")
        }.onFailure { out.add("身份: 失败 ${it.message}") }

        // 2) 通道
        out.add("MQTT: " + if (mqtt.isConnected()) "已连接" else "未连接")
        out.add("ntfy 实例: " + currentServer())

        // 3) 目录发布
        out.add("发布目录: " + if (publishBundle()) "OK" else "失败（可能是限流）")

        // 4) 邀请码闭环（生成 → 发布 → 拉回 → 解密）
        runCatching {
            val ic = createInviteCode(1)
            val pub = publishInviteCode(ic.code)
            if (!pub) {
                out.add("邀请码发布: 失败")
            } else {
                kotlinx.coroutines.delay(1_200)
                val items = ntfy.pollOnce(codeTopic(ic.code), null)
                val plain = items.lastOrNull()?.second?.let { b64d(it) }
                    ?.let { icOpen(ic.code, it) }
                if (plain == null) {
                    out.add("邀请码兑换: 失败（拉到 ${items.size} 条，解密不出来）")
                } else {
                    val o = JSONObject(String(plain, Charsets.UTF_8))
                    val inv = o.optString("inv", "")
                    out.add("邀请码兑换: OK（邀请串 ${inv.length}B）")
                }
            }
        }.onFailure { out.add("邀请码: 异常 ${it.message}") }

        // 5) 群邀请码闭环
        runCatching {
            val gs = groups()
            if (gs.isEmpty()) {
                out.add("群邀请码: 跳过（还没有群）")
            } else {
                val code = createGroupCode(gs.first().gid, 1)
                if (code == null) {
                    out.add("群邀请码发布: 失败")
                } else {
                    kotlinx.coroutines.delay(1_200)
                    val items = ntfy.pollOnce(groupCodeTopic(code), null)
                    out.add("群邀请码: OK（拉到 ${items.size} 条）")
                }
            }
        }.onFailure { out.add("群邀请码: 异常 ${it.message}") }

        // 6) 联系人状态
        val cs = contacts()
        out.add("联系人: ${cs.size} 个，已确认 ${cs.count { isConfirmed(it.id) }} 个")
        out.add("群聊: ${groups().size} 个，待确认邀请 ${groupInvites().size} 个")
        out.add("待处理好友申请: ${pendingRequests().size} 个")
        out
    }

    // ---------------- 外观 ----------------

    /** auto / light / dark */
    /** 是否允许截屏。默认允许；关掉后加 FLAG_SECURE。 */
    fun allowScreenshot(): Boolean =
        runCatching { appCtx.getSharedPreferences("relay_lock", 0)
            .getBoolean("allow_screenshot", true) }.getOrDefault(true)

    fun setAllowScreenshot(v: Boolean) {
        runCatching { appCtx.getSharedPreferences("relay_lock", 0)
            .edit().putBoolean("allow_screenshot", v).commit() }
    }

    fun uiTheme(): String {
        val v = db.readableDatabase.rawQuery("SELECT v FROM kv WHERE k=?", arrayOf("ui.theme")).use {
            if (it.moveToFirst()) FieldCrypto.decStr(it.getBlob(0)) else null
        }
        return if (v == "light" || v == "dark") v else "auto"
    }

    fun setUiTheme(v: String) {
        db.writableDatabase.execSQL(
            "INSERT OR REPLACE INTO kv(k,v) VALUES(?,?)",
            arrayOf("ui.theme", FieldCrypto.encStr(v))
        )
    }

    // ---------------- 好友确认状态 ----------------

    /**
     * 对方是否换过设备/重装过。
     *
     * 判断依据：本地记录的 uid（身份公钥）与目录里当前发布的不一致。
     * 重装后身份是全新的，但对方还以为自己是同一个人。
     */
    suspend fun peerLikelyReinstalled(c: Contact): Boolean = withContext(Dispatchers.IO) {
        val bundleJson = runCatching { fetchBundle(c.uid, forceRefresh = true) }.getOrNull()
            ?: return@withContext false
        runCatching {
            val bundle = Identity.parseBundle(bundleJson)
            val nowKey = b64(bundle.identityKey.serialize())
            nowKey != c.uid
        }.getOrDefault(false)
    }

    /** 我是不是这个群的群主（老群 ownerUid 为空时视为可认领）。 */
    /** 对方是否已确认这段好友关系（收到 ACCEPT 或被对方接受）。 */
    fun isConfirmed(cid: String): Boolean = kvGetLong("cf.$cid") > 0L

    /** 我是否给这个人发过添加请求（用于区分「等待对方」和「对方请求你」）。 */
    fun hasOutgoingReq(uid: String): Boolean =
        outgoingRequests().any { it.uid == uid }

    fun setConfirmed(cid: String, v: Boolean) {
        kvPutLong("cf.$cid", if (v) 1L else 0L)
        bumpUi()
    }

    // ---------------- 邀请码使用历史 ----------------

    /** 记录我用过的邀请码（最多保留 3 条）。 */
    fun recordCodeUsed(code: String) {
        val arr = org.json.JSONArray()
        arr.put(code)
        activeUsedCodes().filter { it != code }.take(2).forEach { arr.put(it) }
        db.writableDatabase.execSQL(
            "INSERT OR REPLACE INTO kv(k,v) VALUES(?,?)",
            arrayOf("icused", FieldCrypto.encStr(arr.toString()))
        )
    }

    fun activeUsedCodes(): List<String> {
        val raw = db.readableDatabase.rawQuery("SELECT v FROM kv WHERE k=?", arrayOf("icused")).use {
            if (it.moveToFirst()) FieldCrypto.decStr(it.getBlob(0)) else null
        } ?: return emptyList()
        return runCatching {
            val arr = org.json.JSONArray(raw)
            (0 until arr.length()).map { arr.getString(it) }
        }.getOrDefault(emptyList())
    }

    // ---------------- 在线状态 ----------------

    /** 最近一次收到该联系人任何信封的时间。 */
    /** UI 刷新信号：用 Compose 的 mutableStateOf，否则界面收不到变化。 */
    val uiVer = androidx.compose.runtime.mutableStateOf(0)
    val uiVersion: Int get() = uiVer.value

    fun bumpUi() { uiVer.value = uiVer.value + 1 }

    /** 文件上传进度：0..100，-1 表示没在传。UI 直接读这个。 */
    @Volatile
    var uploadPercent: Int = -1

    /** 文件下载进度：0..100，-1 表示没在下载。 */
    @Volatile
    var downloadPercent: Int = -1

    /** 最近一条新收到的消息（cid, 显示名, 内容），供通知栏直接使用。 */
    @Volatile
    var lastIncoming: Triple<String, String, String>? = null

    /** 当前正在看的会话（cid 或 "g:<gid>"），收到消息时不累计未读。 */
    @Volatile
    var activeChat: String? = null

    fun lastSeen(cid: String): Long = kvGetLong("seen.$cid")

    /** 未读计数（联系人用 cid，群用 "g:<gid>"）。 */
    fun unread(cid: String): Int = kvGetLong("unread.$cid").toInt()
    fun clearUnread(cid: String) { kvPutLong("unread.$cid", 0L) }
    private fun bumpUnread(cid: String) { kvPutLong("unread.$cid", kvGetLong("unread.$cid") + 1) }

    private fun touchSeen(cid: String) = kvPutLong("seen.$cid", System.currentTimeMillis())

    /** 是否检测到对端身份变更（用于提示重新核对安全码）。 */
    fun identityWarned(cid: String): Boolean = kvGetLong("idwarn.$cid") > 0L

    fun clearIdentityWarn(cid: String) {
        db.writableDatabase.execSQL("DELETE FROM kv WHERE k=?", arrayOf("idwarn.$cid"))
    }

    /**
     * 在线判定阈值：探测是分批的，联系人多时单个人的探测间隔会变长，
     * 阈值必须跟着放大，否则会一直显示离线。
     */
    fun onlineWindowMs(): Long {
        val n = contacts().count { it.mailbox.isNotEmpty() }
        val perRound = 5
        val rounds = ((n + perRound - 1) / perRound).coerceAtLeast(1)
        val cycleMs = rounds * 120_000L          // 每人多久被探一次
        return maxOf(600_000L, (cycleMs * 1.6).toLong())
    }

    /** 收到某联系人的在线频道状态。 */
    fun onPeerPresence(topic: String, online: Boolean) {
        val mailbox = topic.removePrefix(dev.lcs.msg.net.MqttChannel.PRESENCE_PREFIX)
        val c = contacts().firstOrNull { it.mailbox == mailbox } ?: return
        if (online) {
            kvPutLong("seen." + c.id, System.currentTimeMillis())
        } else {
            // 断线把状态推到很早以前，界面立刻显示离线
            kvPutLong("seen." + c.id, 0L)
        }
    }

    /** 供服务层调用：订阅某个联系人的在线频道。 */
    var onWantPresence: ((String) -> Unit)? = null

    /** 新增联系人后补订阅其在线频道。 */
    fun presenceTopicFor(c: Contact): String? =
        if (c.mailbox.isEmpty()) null
        else dev.lcs.msg.net.MqttChannel.presenceTopicOf(c.mailbox)

    fun presenceEnabled(): Boolean =
        db.readableDatabase.rawQuery("SELECT v FROM kv WHERE k=?", arrayOf("presence.on")).use {
            if (it.moveToFirst()) FieldCrypto.decStr(it.getBlob(0)) != "0" else true
        }

    fun setPresenceEnabled(on: Boolean) {
        db.writableDatabase.execSQL(
            "INSERT OR REPLACE INTO kv(k,v) VALUES(?,?)",
            arrayOf("presence.on", FieldCrypto.encStr(if (on) "1" else "0"))
        )
    }

    /**
     * 存活探测。为避免联系人多了以后打爆每分钟 10 条的发送上限，
     * 每轮只探测 5 个，用游标轮询推进，保证每个人最终都会被打到。
     */
    suspend fun pingAll(limit: Int = 5): Int = withContext(Dispatchers.IO) {
        if (!presenceEnabled()) return@withContext 0
        val all = contacts().filter { it.mailbox.isNotEmpty() }.sortedBy { it.id }
        if (all.isEmpty()) return@withContext 0

        val cursor = kvGetLong("ping.cursor").toInt().coerceAtLeast(0) % all.size
        val targets = (0 until minOf(limit, all.size)).map { all[(cursor + it) % all.size] }
        kvPutLong("ping.cursor", ((cursor + targets.size) % all.size).toLong())

        var n = 0
        val tag = Envelope.tagOf(b64(me.identityKey().serialize()))
        val nick = myName()
        targets.forEach { c ->
            val env = Envelope(
                kind = Envelope.Kind.PING,
                senderTag = tag,
                seq = 0,
                ctType = 0,
                ciphertext = if (nick.isEmpty()) "" else nick,
                mid = UUID.randomUUID().toString(),
            )
            // 存活探测不需要历史，只走 MQTT：ntfy 的配额留给真正需要持久化的消息
            if (runCatching { mqtt.publish(msgTopic(c.mailbox), env.toJson()) }.getOrDefault(false)) n++
        }
        n
    }

    // ---------------- 删除联系人 ----------------

    /** 删除某会话的全部消息，并同步清理这些消息的图片缓存文件。 */
    private fun dropMessagesFor(cid: String) {
        // 先收集 rid 再关 cursor，避免「读中写」把库锁住
        val rids = ArrayList<Long>()
        runCatching {
            db.readableDatabase.rawQuery(
                "SELECT rid FROM messages WHERE cid=?", arrayOf(cid)
            ).use { c -> while (c.moveToNext()) rids.add(c.getLong(0)) }
        }
        rids.forEach { dropImageCache(it) }
        db.writableDatabase.execSQL("DELETE FROM messages WHERE cid=?", arrayOf(cid))
        truncateWalSoon()
    }

    fun deleteContact(cid: String): Boolean {
        var uid: String? = null
        runCatching { uid = contact(cid)?.uid }
        // 先清图片缓存文件，否则会成为孤儿占空间
        runCatching {
            db.readableDatabase.rawQuery("SELECT rid FROM messages WHERE cid=?", arrayOf(cid)).use {
                while (it.moveToNext()) dropImageCache(it.getLong(0))
            }
        }
        dropAvatar(cid)
        // 群成员列表用 uid 当 key 存过一份缩略图，这里也要一并清掉
        uid?.let { u -> runCatching { SecureErase.wipe(thumbFile(u)) } }
        // 先通知对方「我删了你」，否则他那边会一直显示已发送
        val peer = contact(cid)
        if (peer != null) {
            val myUidNow = b64(me.identityKey().serialize())
            CoroutineScope(Dispatchers.IO).launch {
                // 走 ECIES 请求信箱，对方离线也能在缓存里等到
                runCatching { sendDeletedNotice(peer.uid, peer.mailbox) }
                android.util.Log.i("LCSRX", "已通知 ${peer.name}：你被删除")
            }
        }

        // 墓碑：记住对方的 tag 和信箱，24 小时内收到他的消息就能回一句"你已被删除"
        peer?.let { p ->
            runCatching {
                kvPutStr(
                    "tomb." + p.tag,
                    JSONObject().put("uid", p.uid).put("mb", p.mailbox)
                        .put("ts", System.currentTimeMillis()).toString()
                )
            }
        }
        // 同一个 uid 可能有多条记录（正式 + 群影子），全删干净
        runCatching {
            if (uid != null) {
                val extra = contacts().filter { it.uid == uid && it.id != cid }
                extra.forEach { ex ->
                    dropMessagesFor(ex.id)
                    db.writableDatabase.execSQL("DELETE FROM contacts WHERE id=?", arrayOf(ex.id))
                    db.writableDatabase.execSQL("DELETE FROM kv WHERE k=?", arrayOf("cf.${ex.id}"))
                    android.util.Log.i("LCSRX", "顺带清掉同 uid 的影子记录 ${ex.id}")
                }
            }
        }
        dropMessagesFor(cid)
        db.writableDatabase.execSQL("DELETE FROM contacts WHERE id=?", arrayOf(cid))
        // 一次性清掉所有以该会话为后缀的键，避免残留永久累积
        listOf("seen", "reqsent", "rename", "del", "clr", "burn", "idwarn", "cf", "ack")
            .forEach { prefix ->
                db.writableDatabase.execSQL("DELETE FROM kv WHERE k=?", arrayOf("$prefix.$cid"))
            }
        // 按 uid 记账的键也要清，否则对方一发包就会被重新建档
        peer?.uid?.let { u ->
            db.writableDatabase.execSQL("DELETE FROM kv WHERE k=?", arrayOf(reqKey(u)))
            db.writableDatabase.execSQL("DELETE FROM kv WHERE k=?", arrayOf(outKey(u)))
            db.writableDatabase.execSQL("DELETE FROM kv WHERE k=?", arrayOf("ack." + u.take(16)))
            db.writableDatabase.execSQL("DELETE FROM kv WHERE k=?", arrayOf("qr." + u.take(16)))
            db.writableDatabase.execSQL("DELETE FROM kv WHERE k=?", arrayOf("pdel." + cid))
            // 把水位顶到当前时刻：ntfy 缓存里 12 小时内的旧请求序号都比它小，
            // 拉回来也会被 sq 去重直接跳过，不会再凭空建档。
            db.writableDatabase.execSQL(
                "INSERT OR REPLACE INTO kv(k,v) VALUES(?,?)",
                arrayOf("lastsq." + u.take(16), FieldCrypto.encStr(System.currentTimeMillis().toString()))
            )
            // 注意：lastsq 和 blocked 必须保留。
            // 它们是防止「删掉的人被 ntfy 缓存里的旧请求复活」的锁，
            // 清了就等于把 12 小时内的历史请求全部重放一遍。
            db.writableDatabase.execSQL("DELETE FROM kv WHERE k=?", arrayOf("profTs." + cid))
        }
        uid?.let { u ->
            val k = SignalStore.key(addr(u))
            db.writableDatabase.execSQL("DELETE FROM sessions WHERE addr=?", arrayOf(k))
            db.writableDatabase.execSQL("DELETE FROM identities WHERE addr=?", arrayOf(k))
        }
        peer?.uid?.let { u ->
            // 阻止名单：删除后 30 天内不再自动接受这个人的添加请求
            kvPutLong("blocked." + u.take(16), System.currentTimeMillis())
        }
        runCatching {
            // WAL 里可能残留已删除的旧页，先合并并截断，再压缩主库
            db.writableDatabase.rawQuery("PRAGMA wal_checkpoint(TRUNCATE)", null).use { it.moveToFirst() }
            db.writableDatabase.execSQL("VACUUM")
        }
        return true
    }

    fun kvGetStr(key: String): String? =
        db.readableDatabase.rawQuery("SELECT v FROM kv WHERE k=?", arrayOf(key)).use {
            if (it.moveToFirst()) FieldCrypto.decStr(it.getBlob(0)) else null
        }

    fun kvPutStr(key: String, v: String) {
        db.writableDatabase.execSQL(
            "INSERT OR REPLACE INTO kv(k,v) VALUES(?,?)",
            arrayOf(key, FieldCrypto.encStr(v))
        )
    }

    fun kvGetLong(key: String): Long =
        db.readableDatabase.rawQuery("SELECT v FROM kv WHERE k=?", arrayOf(key)).use {
            if (it.moveToFirst()) FieldCrypto.decStr(it.getBlob(0)).toLongOrNull() ?: 0L else 0L
        }

    fun kvPutLong(key: String, v: Long) {
        db.writableDatabase.execSQL(
            "INSERT OR REPLACE INTO kv(k,v) VALUES(?,?)",
            arrayOf(key, FieldCrypto.encStr(v.toString()))
        )
    }

    fun getClearWatermark(cid: String): Long =
        db.readableDatabase.rawQuery("SELECT v FROM kv WHERE k=?", arrayOf("clr.$cid")).use {
            if (it.moveToFirst()) FieldCrypto.decStr(it.getBlob(0)).toLongOrNull() ?: 0L else 0L
        }

    private fun setClearWatermark(cid: String, v: Long) {
        db.writableDatabase.execSQL(
            "INSERT OR REPLACE INTO kv(k,v) VALUES(?,?)",
            arrayOf("clr.$cid", FieldCrypto.encStr(v.toString()))
        )
    }

    // ---------------- 定时清理（按联系人生效） ----------------

    /** 0 = 关闭；>0 = 该会话消息落库后多少秒自动清理。未单独设置时回落到全局默认。 */
    fun getBurnTtl(cid: String? = null): Int {
        if (cid != null) {
            val v = db.readableDatabase.rawQuery("SELECT v FROM kv WHERE k=?", arrayOf("burn.$cid")).use {
                if (it.moveToFirst()) FieldCrypto.decStr(it.getBlob(0)) else null
            }
            if (v != null) return v.toIntOrNull() ?: 0
        }
        return db.readableDatabase.rawQuery("SELECT v FROM kv WHERE k=?", arrayOf("burn.ttl")).use {
            if (it.moveToFirst()) FieldCrypto.decStr(it.getBlob(0)).toIntOrNull() ?: 0 else 0
        }
    }

    fun setBurnTtl(cid: String?, sec: Int) {
        val key = if (cid != null) "burn.$cid" else "burn.ttl"
        db.writableDatabase.execSQL(
            "INSERT OR REPLACE INTO kv(k,v) VALUES(?,?)",
            arrayOf(key, FieldCrypto.encStr(sec.toString()))
        )
    }

    /** 清理所有到期消息，返回删除条数。调用方负责触发 VACUUM。 */
    fun purgeExpired(): Int {
        val now = System.currentTimeMillis()
        val n = db.readableDatabase.rawQuery(
            "SELECT COUNT(*) FROM messages WHERE burn_at > 0 AND burn_at <= ?",
            arrayOf(now.toString())
        ).use { if (it.moveToFirst()) it.getInt(0) else 0 }
        if (n > 0) {
            // 先删这些消息对应的图片文件：只删数据库行会让密文永久残留在磁盘
            runCatching {
                db.readableDatabase.rawQuery(
                    "SELECT rid FROM messages WHERE burn_at > 0 AND burn_at <= ?",
                    arrayOf(now.toString())
                ).use { c ->
                    while (c.moveToNext()) dropImageCache(c.getLong(0))
                }
            }
            db.writableDatabase.execSQL(
                "DELETE FROM messages WHERE burn_at > 0 AND burn_at <= ?", arrayOf(now)
            )
            // 不在这里 VACUUM：secure_delete 已保证字节被抹零，
            // 而 VACUUM 会重建整库，消息集中过期时会被反复触发。
            // 空间回收交给 compactionDue() 控制的低频压实。
        }
        return n
    }

    /** 是否需要做一次全库压实（默认 1 小时一次）。 */
    fun compactionDue(now: Long = System.currentTimeMillis()): Boolean {
        val last = db.readableDatabase.rawQuery("SELECT v FROM kv WHERE k=?", arrayOf("vac.at")).use {
            if (it.moveToFirst()) FieldCrypto.decStr(it.getBlob(0)).toLongOrNull() ?: 0L else 0L
        }
        if (now - last < 3_600_000L) return false
        db.writableDatabase.execSQL(
            "INSERT OR REPLACE INTO kv(k,v) VALUES(?,?)",
            arrayOf("vac.at", FieldCrypto.encStr(now.toString()))
        )
        return true
    }

    data class RenameResult(val ok: Boolean, val message: String)

    /** 15 个汉字 / 30 个英文字符，英文按半字计。 */
    fun charWeight(s: String): Int {
        var w = 0
        for (ch in s) w += if (ch.code > 0x7F) 2 else 1
        return w
    }
    fun fitsName(s: String): Boolean = charWeight(s) <= 30

    /** 联系人备注：不限次数、不限时间。 */
    fun renameContact(cid: String, newName: String): RenameResult {
        val c = contact(cid) ?: return RenameResult(false, "联系人不存在")
        val clean = newName.trim()
        if (clean.isEmpty()) return RenameResult(false, "名字不能为空")
        if (!fitsName(clean)) return RenameResult(false, "最多 15 个汉字（英文算半个）")
        upsertContact(c.copy(name = clean))   // 只改本机备注
        return RenameResult(true, "备注已更新")
    }

    /** 把自己的新昵称告诉所有联系人（他们没设备注时就能看到新名字）。 */
    suspend fun broadcastName(): Int = withContext(Dispatchers.IO) {
        val nm = myName()
        if (nm.isEmpty()) return@withContext 0
        var n = 0
        contacts().forEach { c ->
            runCatching {
                sendControl(c, JSONObject().put("ctl", "rename").put("n", nm).toString())
                n++
            }
        }
        // 顺带把自己在群成员表里的名字更新，并广播
        val myUid = b64(me.identityKey().serialize())
        groups().forEach { g ->
            val idx = g.members.indexOfFirst { it.uid == myUid }
            if (idx >= 0 && g.members[idx].name != nm) {
                val newMembers = g.members.toMutableList()
                newMembers[idx] = Group.Member(myUid, nm)
                val ng = g.copy(members = newMembers, ver = g.ver + 1)
                saveGroup(ng)
                runCatching { broadcastGroupCtl(ng, "group-add", null) }
            }
        }
        android.util.Log.i("LCSRX", "昵称广播 → $n/${contacts().size}")
        n
    }

    /** 自己的昵称：一天只能改一次。 */
    fun renameSelf(newName: String): RenameResult {
        val clean = newName.trim()
        if (clean.isEmpty()) return RenameResult(false, "昵称不能为空")
        if (!fitsName(clean)) return RenameResult(false, "最多 15 个汉字（英文算半个）")
        val last = kvGetLong("rename.self")
        val now = System.currentTimeMillis()
        if (last > 0 && now - last < 24 * 3600_000L) {
            val leftMin = (24 * 3600_000L - (now - last)) / 60_000L
            return RenameResult(false, "一天只能改一次，还需 ${leftMin / 60} 小时 ${leftMin % 60} 分钟")
        }
        setMyName(clean)
        kvPutLong("rename.self", now)
        CoroutineScope(Dispatchers.IO).launch { runCatching { publishProfile() } }
        return RenameResult(true, "已改名")
    }

    /** 安全码是否已由用户人工确认。 */
    fun isVerified(cid: String): Boolean =
        db.readableDatabase.rawQuery("SELECT v FROM kv WHERE k=?", arrayOf("sn.$cid")).use {
            it.moveToFirst() && FieldCrypto.decStr(it.getBlob(0)) == "1"
        }

    fun setVerified(cid: String, ok: Boolean) {
        db.writableDatabase.execSQL(
            "INSERT OR REPLACE INTO kv(k,v) VALUES(?,?)",
            arrayOf("sn.$cid", FieldCrypto.encStr(if (ok) "1" else "0"))
        )
    }

    /** 已收到的最后一条中继消息 id，用于 ?since= 续拉。 */
    fun lastRelayId(): String? =
        db.readableDatabase.rawQuery("SELECT v FROM kv WHERE k=?", arrayOf("relay.last")).use {
            if (it.moveToFirst()) FieldCrypto.decStr(it.getBlob(0)) else null
        }

    fun setLastRelayId(id: String) {
        db.writableDatabase.execSQL(
            "INSERT OR REPLACE INTO kv(k,v) VALUES(?,?)",
            arrayOf("relay.last", FieldCrypto.encStr(id))
        )
    }
}
