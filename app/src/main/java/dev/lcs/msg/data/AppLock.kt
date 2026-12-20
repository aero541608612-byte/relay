package dev.lcs.msg.data

import android.util.Base64
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/**
 * 启动锁：密码不落盘，只用 PBKDF2 派生的密钥去解开一把随机主密钥。
 *
 * 存储：
 *   lock.enabled  = 1
 *   lock.salt     = 16B base64
 *   lock.wrap     = [12B iv][GCM(KEK, masterKey)]
 *   lock.duress   = 同理，用应急密码包装的是另一把「备用主密钥」
 *
 * 密码错 → 解不开 → 拿不到 masterKey → 数据库字段全部不可读。
 */
object AppLock {

    private const val ITER = 200_000
    private const val KEY_BITS = 256
    private const val TAG_BITS = 128

    @Volatile private var master: ByteArray? = null
    @Volatile private var duressMode = false

    private fun prefs(r: Repo): android.content.SharedPreferences =
        r.appCtx.getSharedPreferences("relay_lock", android.content.Context.MODE_PRIVATE)

    /** 已失败次数（持久化：杀进程也逃不掉）。 */
    fun failCount(r: Repo): Int = runCatching { prefs(r).getInt("fails", 0) }.getOrDefault(0)

    /** 冷却截止时刻（持久化：杀进程也逃不掉）。 */
    fun lockUntil(r: Repo): Long = runCatching { prefs(r).getLong("lockUntil", 0L) }.getOrDefault(0L)

    fun bumpFail(r: Repo): Int {
        val n = failCount(r) + 1
        val waitMs = minOf(60_000L, 1_000L * (1L shl (n - 1).coerceAtMost(6)))
        prefs(r).edit()
            .putInt("fails", n)
            .putLong("lockUntil", System.currentTimeMillis() + waitMs)
            .apply()
        return n
    }

    fun clearFail(r: Repo) {
        prefs(r).edit().putInt("fails", 0).putLong("lockUntil", 0L).apply()
    }

    /** 距冷却结束还有多少毫秒，0 表示可以输入。 */
    fun cooldownLeft(r: Repo): Long =
        maxOf(0L, lockUntil(r) - System.currentTimeMillis())

    private fun getLockStr(r: Repo, key: String): String? {
        val p = runCatching { prefs(r).getString(key, null) }.getOrNull()
        if (p != null) return p
        // 兼容早期版本：曾经写在加密 kv 里（只在已解锁时能读到）
        return runCatching { r.kvGetStr(key) }.getOrNull()?.also {
            runCatching { prefs(r).edit().putString(key, it).apply() }
        }
    }

    private fun putLockStr(r: Repo, key: String, v: String) {
        runCatching { prefs(r).edit().putString(key, v).commit() }
        runCatching { r.kvPutStr(key, "") }
    }

    fun isEnabled(r: Repo): Boolean {
        // 明文标志：不依赖加密链路，重启后一定读得到
        val p = runCatching { prefs(r).getBoolean("enabled", false) }.getOrDefault(false)
        android.util.Log.i("LCSCRYPT", "isEnabled prefs=$p")
        if (p) return true
        // 兼容旧版本：曾经写在加密 kv 里
        val legacy = runCatching { r.kvGetLong("lock.enabled") > 0L }.getOrDefault(false)
        if (legacy) {
            runCatching { prefs(r).edit().putBoolean("enabled", true).commit() }
        android.util.Log.i("LCSCRYPT", "已写入 prefs enabled=true")
            return true
        }
        return false
    }
    /** 真正可用的解锁状态：应急模式不算。 */
    fun isUnlocked(): Boolean = master != null && !duressMode

    /** 是否有会话密钥（含应急模式的备用密钥）。 */
    fun hasKey(): Boolean = master != null
    fun isDuress(): Boolean = duressMode

    /** 当前用于解密字段的主密钥；未解锁时返回 null。 */
    fun masterKey(): ByteArray? = master

    fun lock() {
        master?.fill(0)
        master = null
        duressMode = false
    }

    private fun derive(pass: String, salt: ByteArray, iter: Int = ITER): ByteArray {
        val spec = PBEKeySpec(pass.toCharArray(), salt, iter, KEY_BITS)
        val f = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
        return f.generateSecret(spec).encoded.also { spec.clearPassword() }
    }

    /** 首次设置密码：主密钥直接由密码派生，并把它迁移进数据加密链路。 */
    fun setup(r: Repo, pass: String, duress: String): Boolean = runCatching {
        // 相同密码会让 unlock 永远先命中正常分支，应急模式形同失效
        require(duress.isBlank() || duress != pass) { "应急密码不能与正常密码相同" }
        val salt = ByteArray(16).also { SecureRandom().nextBytes(it) }

        // 主密钥随机生成（不可由密码推导），密码只用来包装它。
        // 这样清理时扔掉 salt+wrap 就等于让密文永久不可解。
        val mk = ByteArray(32).also { SecureRandom().nextBytes(it) }
        val dk = ByteArray(32).also { SecureRandom().nextBytes(it) }

        // 先把现有数据从 KeyStore 密钥迁到密码密钥；失败就不启用锁
        // 数据库和文件必须一次性读完再切密钥，否则后读到的那个数据源会全部解不开
        if (!KeyMigration.migrateAll(r.appDb, r.appCtx.filesDir, mk)) {
            android.util.Log.e("LCSCRYPT", "迁移失败，未启用启动锁")
            return@runCatching false
        }
        FieldCrypto.setSessionKey(mk)

        putLockStr(r, "ver", "2")     // 2 = 随机主密钥 + 密码包装
        putLockStr(r, "salt", Base64.encodeToString(salt, Base64.NO_WRAP))
        putLockStr(r, "wrap", Base64.encodeToString(wrap(derive(pass, salt), mk), Base64.NO_WRAP))
        putLockStr(
            r, "duress",
            if (duress.isNotBlank()) Base64.encodeToString(wrap(derive(duress, salt), dk), Base64.NO_WRAP)
            else ""
        )
        r.kvPutLong("lock.enabled", 1L)
        runCatching { prefs(r).edit().putBoolean("enabled", true).commit() }
        android.util.Log.i("LCSCRYPT", "已写入 prefs enabled=true")
        // 记住会话密钥，让用户马上看到锁屏并用新密码验证一次
        master = mk
        duressMode = false
        android.util.Log.i("LCSCRYPT", "启动锁已启用：salt=${salt.size}B wrap=${r.kvGetStr("lock.wrap")?.length ?: 0}B")
        true
    }.getOrDefault(false)

    /**
     * 本地重置：删除全部本地数据。
     * 输应急密码时调用 —— 让本地数据不可恢复。
     * 调用后进程必须重启，界面上就是一个全新的空应用。
     */
    fun panicWipe(r: Repo): Boolean {
        val ctx = r.appCtx
        return runCatching {
            master?.fill(0)
            master = null
            duressMode = false
            // 关键：连 KeyStore 里的别名一起删。只删数据库文件的话，
            // 残留在闪存上的密文块还能用这把密钥解开；密钥没了才是真的解不开。
            FieldCrypto.destroyKey()

            // 0. 先关闭数据库连接：否则删掉文件后仍有句柄，后续任何访问都会崩
            runCatching { Db.closeAndReset() }

            // 1. 数据库（含 -wal / -shm / -journal）：先覆零再删，减少闪存残留
            val dbPath = java.io.File(ctx.applicationInfo.dataDir, "databases/lcs.db").absolutePath
            listOf(dbPath, "$dbPath-wal", "$dbPath-shm", "$dbPath-journal").forEach {
                SecureErase.wipe(java.io.File(it))
            }
            // 2. 图片、头像、任何缓存
            listOf("imgs", "avatars").forEach { d ->
                java.io.File(ctx.filesDir, d).listFiles()?.forEach { SecureErase.wipe(it) }
            }
            ctx.cacheDir?.listFiles()?.forEach { SecureErase.wipeTree(it) }
            // 3. 锁本身：先清 prefs，再把它的 XML 文件覆零删掉
            runCatching { ctx.getSharedPreferences("relay_lock", 0).edit().clear().commit() }
            runCatching {
                SecureErase.wipe(
                    java.io.File(ctx.applicationInfo.dataDir, "shared_prefs/relay_lock.xml")
                )
            }
            // 4. 外部私有目录里的诊断日志
            runCatching {
                ctx.getExternalFilesDir(null)?.listFiles()?.forEach { SecureErase.wipeTree(it) }
            }
            // 5. 尽力让闪存控制器回收已删块（普通应用无权限时静默失败）
            runCatching { SecureErase.fstrim(ctx.applicationInfo.dataDir) }
            runCatching { SecureErase.fstrim(ctx.filesDir.absolutePath) }
            // 关键一步：密钥本身随进程消失，密文即使被恢复也无法解密
            master?.fill(0)
            master = null
            android.util.Log.i("LCSCRYPT", "本地重置完成（密钥已抛弃）")
            true
        }.getOrDefault(false)
    }

    /** 解锁。返回 true=正常，false=密码错。应急密码解开的是备用密钥。 */
    fun unlock(r: Repo, pass: String): Boolean {
        val saltB64 = getLockStr(r, "salt") ?: return false
        val salt = runCatching { Base64.decode(saltB64, Base64.NO_WRAP) }.getOrNull() ?: return false
        val kek = derive(pass, salt)

        // 先试正常密码
        getLockStr(r, "wrap")?.takeIf { it.isNotEmpty() }?.let { w ->
            val mk = runCatching {
                unwrap(kek, Base64.decode(w, Base64.NO_WRAP))
            }.getOrNull()
            if (mk != null) {
                master = mk
                FieldCrypto.setSessionKey(mk)   // 之后所有字段都用这把解
                duressMode = false
                return true
            }
        }
        // 再试应急密码
        getLockStr(r, "duress")?.takeIf { it.isNotEmpty() }?.let { w ->
            val dk = runCatching {
                unwrap(kek, Base64.decode(w, Base64.NO_WRAP))
            }.getOrNull()
            if (dk != null) {
                master = dk
                FieldCrypto.setSessionKey(dk)
                duressMode = true
                return true
            }
        }
        return false
    }

    /** 修改密码（需要先解锁）。 */
    fun changePassword(r: Repo, oldPass: String, newPass: String, newDuress: String): Boolean {
        if (newDuress.isNotBlank() && newDuress == newPass) return false
        if (newPass == oldPass) return false      // 新旧密码不能相同
        if (!unlock(r, oldPass)) return false
        val mk = master ?: return false
        return runCatching {
            val salt = ByteArray(16).also { SecureRandom().nextBytes(it) }
            putLockStr(r, "ver", "2")     // 2 = 随机主密钥 + 密码包装
        putLockStr(r, "salt", Base64.encodeToString(salt, Base64.NO_WRAP))
            putLockStr(r, "wrap", Base64.encodeToString(wrap(derive(newPass, salt), mk), Base64.NO_WRAP))
            putLockStr(
                r, "duress",
                if (newDuress.isNotBlank()) {
                    val dk2 = ByteArray(32).also { SecureRandom().nextBytes(it) }
                    Base64.encodeToString(wrap(derive(newDuress, salt), dk2), Base64.NO_WRAP)
                } else ""
            )
            android.util.Log.i("LCSCRYPT", "启动密码已修改")
            true
        }.getOrDefault(false)
    }

    /** 关闭启动锁（需要先解锁）。 */
    fun disable(r: Repo, pass: String): Boolean {
        if (!unlock(r, pass)) return false
        // 关键：先把数据迁回 KeyStore 密钥，再关锁。
        // 否则下次启动 sessionKey 为 null，数据用 KeyStore 密钥解不开 → 全部空白。
        if (!KeyMigration.migrateBackToKeystore(r.appDb, r.appCtx.filesDir)) {
            android.util.Log.e("LCSCRYPT", "取消密码失败：迁回 KeyStore 出错")
            return false
        }
        r.kvPutLong("lock.enabled", 0L)
        prefs(r).edit().putBoolean("enabled", false).apply()
        putLockStr(r, "wrap", "")
        putLockStr(r, "duress", "")
        putLockStr(r, "salt", "")
        // 迁移已完成，密码密钥不再需要
        master?.fill(0)
        master = null
        duressMode = false
        FieldCrypto.setSessionKey(null)
        android.util.Log.i("LCSCRYPT", "启动密码已取消，数据已迁回 KeyStore")
        return true
    }

    // ---- 内部 ----

    private fun wrap(kek: ByteArray, plain: ByteArray): ByteArray {
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.ENCRYPT_MODE, SecretKeySpec(kek, "AES"))
        return c.iv + c.doFinal(plain)
    }

    private fun unwrap(kek: ByteArray, blob: ByteArray): ByteArray {
        require(blob.size > 12)
        val iv = blob.copyOfRange(0, 12)
        val ct = blob.copyOfRange(12, blob.size)
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.DECRYPT_MODE, SecretKeySpec(kek, "AES"), GCMParameterSpec(TAG_BITS, iv))
        return c.doFinal(ct)
    }
}
