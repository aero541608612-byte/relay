package dev.lcs.msg.data

import android.util.Log
import org.json.JSONObject

/**
 * 把数据库里所有加密列从「KeyStore 密钥」迁移到「密码派生密钥」。
 *
 * 步骤：
 *   1. 用旧密钥把每个加密列读成明文，暂存在内存
 *   2. 切换 FieldCrypto 的会话密钥
 *   3. 用新密钥整表重写（单事务，失败回滚）
 *
 * 空库时是空操作，不会碰任何数据。
 */
object KeyMigration {

    private const val TAG = "LCSMIGRATE"

    /** 表名 → 加密列名（其余列不加密，原样保留） */
    private val TABLES: List<Pair<String, List<String>>> = listOf(
        "kv" to listOf("v"),
        "identities" to listOf("rec"),
        "prekeys" to listOf("rec"),
        "signed_prekeys" to listOf("rec"),
        "kyber_prekeys" to listOf("rec"),
        "sessions" to listOf("rec"),
        "sender_keys" to listOf("rec"),
        "contacts" to listOf("body"),
        "messages" to listOf("payload"),
    )

    /**
     * 用 [newKey] 重新加密全部数据。必须在旧密钥可用（sessionKey 未切换）时调用。
     * 返回 true 表示全部成功；任何一步失败都不会留下半迁移状态。
     */
    /**
     * 数据库与文件必须一次性迁完：
     * 一旦先切了密钥，另一个数据源就会用新密钥去解旧密文，全部失败。
     */
    /**
     * 把数据从「密码密钥」迁回「KeyStore 密钥」。
     * 取消启动密码时必须做这一步，否则下次启动 sessionKey 为 null，
     * 字段会退回用 KeyStore 密钥解密 —— 而数据是用密码密钥加密的，全部读不出。
     */
    fun migrateBackToKeystore(db: Db, filesDir: java.io.File): Boolean {
        val dbRows = readDb(db) ?: return false
        val files = readFiles(filesDir) ?: return false
        // 切回 KeyStore 密钥（sessionKey = null 即回到 KeyStore）
        val oldKey = FieldCrypto.takeSessionKey()
        FieldCrypto.setSessionKey(null)
        val okDb = writeDb(db, dbRows)
        val okFiles = if (okDb) writeFiles(files) else false
        if (!okDb || !okFiles) {
            // 失败：恢复密码密钥，数据仍是可读的
            FieldCrypto.setSessionKey(oldKey)
            Log.e(TAG, "迁回 KeyStore 失败，已回滚")
            return false
        }
        files.second.forEach { runCatching { it.delete() } }
        Log.i(TAG, "已迁回 KeyStore：${dbRows.size} 表，${files.first.size} 文件")
        return true
    }

    fun migrateAll(db: Db, filesDir: java.io.File, newKey: ByteArray): Boolean {
        // 1) 旧密钥读数据库
        val dbRows = readDb(db) ?: return false
        // 2) 旧密钥读缓存文件
        val files = readFiles(filesDir) ?: return false
        // 3) 切密钥
        val old = FieldCrypto.hasSessionKey()
        FieldCrypto.setSessionKey(newKey)
        // 4) 写回
        if (!writeDb(db, dbRows)) {
            if (!old) FieldCrypto.setSessionKey(null)
            return false
        }
        if (!writeFiles(files)) {
            if (!old) FieldCrypto.setSessionKey(null)
            return false
        }
        files.second.forEach { runCatching { it.delete() } }
        Log.i(
            TAG,
            "全量迁移完成：数据库 ${dbRows.size} 表，文件 ${files.first.size} 个，丢弃损坏 ${files.second.size} 个"
        )
        return true
    }

    // ---------- 内部：读 ----------

    private fun readDb(db: Db): HashMap<String, MutableList<Row>>? {
        val plain = HashMap<String, MutableList<Row>>()
        try {
            for ((table, cols) in TABLES) {
                val list = ArrayList<Row>()
                db.readableDatabase.rawQuery("SELECT rowid, * FROM $table", null).use { c ->
                    while (c.moveToNext()) {
                        val rowid = c.getLong(0)
                        val vals = HashMap<String, ByteArray?>()
                        for (col in cols) {
                            val idx = c.getColumnIndex(col)
                            if (idx < 0) continue
                            val blob = if (c.isNull(idx)) null else c.getBlob(idx)
                            vals[col] = blob?.let { b -> runCatching { FieldCrypto.dec(b) }.getOrNull() }
                        }
                        list.add(Row(rowid, vals))
                    }
                }
                plain[table] = list
            }
            return plain
        } catch (e: Exception) {
            Log.e(TAG, "数据库读取失败：${e.message}")
            return null
        }
    }

    private fun readFiles(filesDir: java.io.File): Pair<List<Pair<java.io.File, ByteArray>>, List<java.io.File>>? {
        val ok = ArrayList<Pair<java.io.File, ByteArray>>()
        val bad = ArrayList<java.io.File>()
        try {
            for (d in listOf("imgs", "avatars")) {
                val dir = java.io.File(filesDir, d)
                if (!dir.isDirectory) continue
                dir.listFiles()?.forEach { f ->
                    if (!f.isFile) return@forEach
                    // 迁移过程中的临时文件不参与（.new 是新内容、.old 是备份）
                    if (f.name.endsWith(".new") || f.name.endsWith(".old")) return@forEach
                    val plain = runCatching { FieldCrypto.dec(f.readBytes()) }.getOrNull()
                    if (plain == null) bad.add(f) else ok.add(f to plain)
                }
            }
            return ok to bad
        } catch (e: Exception) {
            Log.e(TAG, "文件读取失败：${e.message}")
            return null
        }
    }

    // ---------- 内部：写 ----------

    private fun writeDb(db: Db, plain: HashMap<String, MutableList<Row>>): Boolean {
        val wdb = db.writableDatabase
        wdb.beginTransaction()
        return try {
            for ((table, cols) in TABLES) {
                val rows = plain[table] ?: continue
                for (r in rows) {
                    val cv = android.content.ContentValues()
                    for (col in cols) {
                        val p = r.vals[col]
                        if (p == null) cv.putNull(col) else cv.put(col, FieldCrypto.enc(p))
                    }
                    val n = wdb.update(table, cv, "rowid=?", arrayOf(r.rowid.toString()))
                    if (n != 1) throw IllegalStateException("$table rowid=${r.rowid} 更新失败")
                }
            }
            wdb.setTransactionSuccessful()
            true
        } catch (e: Exception) {
            Log.e(TAG, "数据库写入失败，已回滚：${e.message}")
            false
        } finally {
            runCatching { wdb.endTransaction() }
        }
    }

    private fun writeFiles(snapshot: Pair<List<Pair<java.io.File, ByteArray>>, List<java.io.File>>): Boolean {
        // 两步走：先把所有新内容写成 .new，全部成功后再统一替换。
        // 直接就地覆盖的话，中途失败会留下「一部分新密钥、一部分旧密钥」，
        // 那些用旧密钥的读不出来，会在下一轮被当损坏删掉——数据就真没了。
        val staged = ArrayList<Pair<java.io.File, java.io.File>>()   // .new → 目标
        for ((f, plain) in snapshot.first) {
            val tmp = java.io.File(f.parentFile, f.name + ".new")
            val r = runCatching { tmp.writeBytes(FieldCrypto.enc(plain)) }
            if (r.isFailure) {
                Log.e(TAG, "暂存 ${f.name} 失败：${r.exceptionOrNull()?.message}")
                staged.forEach { (t, _) -> runCatching { t.delete() } }
                return false
            }
            staged.add(tmp to f)
        }
        // 全部暂存成功，开始替换；替换失败就回滚未替换的
        val done = ArrayList<java.io.File>()
        for ((tmp, dst) in staged) {
            val backup = java.io.File(dst.parentFile, dst.name + ".old")
            runCatching { if (backup.exists()) backup.delete() }
            runCatching { dst.renameTo(backup) }
            if (!tmp.renameTo(dst)) {
                Log.e(TAG, "替换 ${dst.name} 失败，回滚")
                // 回滚已经替换过的
                done.forEach { d ->
                    val b = java.io.File(d.parentFile, d.name + ".old")
                    runCatching { d.delete() }
                    runCatching { b.renameTo(d) }
                }
                staged.forEach { (t, _) -> runCatching { t.delete() } }
                return false
            }
            done.add(dst)
        }
        // 成功：清掉备份
        done.forEach { d ->
            runCatching { java.io.File(d.parentFile, d.name + ".old").delete() }
        }
        return true
    }

    // ---------- 旧的单步接口保留，内部转到全量版本 ----------

    @Deprecated("用 migrateAll")
    fun migrate(db: Db, newKey: ByteArray): Boolean {
        val plain = HashMap<String, MutableList<Row>>()

        // ---- 1. 用旧密钥读出全部明文 ----
        try {
            for ((table, cols) in TABLES) {
                val list = ArrayList<Row>()
                db.readableDatabase.rawQuery("SELECT rowid, * FROM $table", null).use { c ->
                    while (c.moveToNext()) {
                        val rowid = c.getLong(0)
                        val vals = HashMap<String, ByteArray?>()
                        for (col in cols) {
                            val idx = c.getColumnIndex(col)
                            if (idx < 0) continue
                            val blob = if (c.isNull(idx)) null else c.getBlob(idx)
                            vals[col] = blob?.let { runCatching { FieldCrypto.dec(it) }.getOrNull() }
                        }
                        list.add(Row(rowid, vals))
                    }
                }
                plain[table] = list
            }
        } catch (e: Exception) {
            Log.e(TAG, "读取阶段失败，未做任何修改：${e.message}")
            return false
        }

        // ---- 2. 切换密钥 ----
        val old = FieldCrypto.hasSessionKey()
        FieldCrypto.setSessionKey(newKey)

        // ---- 3. 单事务重写 ----
        val wdb = db.writableDatabase
        wdb.beginTransaction()
        try {
            for ((table, cols) in TABLES) {
                val rows = plain[table] ?: continue
                for (r in rows) {
                    val cv = android.content.ContentValues()
                    for (col in cols) {
                        val p = r.vals[col]
                        if (p == null) cv.putNull(col) else cv.put(col, FieldCrypto.enc(p))
                    }
                    val n = wdb.update(table, cv, "rowid=?", arrayOf(r.rowid.toString()))
                    if (n != 1) throw IllegalStateException("$table rowid=${r.rowid} 更新失败")
                }
            }
            wdb.setTransactionSuccessful()
            Log.i(TAG, "迁移完成，共 ${plain.values.sumOf { it.size }} 行")
            return true
        } catch (e: Exception) {
            Log.e(TAG, "重写失败，事务已回滚：${e.message}")
            // 回滚后数据仍是旧密钥加密的，切回旧模式
            if (!old) FieldCrypto.setSessionKey(null)
            return false
        } finally {
            runCatching { wdb.endTransaction() }
        }
    }

    private class Row(val rowid: Long, val vals: Map<String, ByteArray?>)

    /**
     * 迁移文件系统里的加密缓存（图片、头像、缩略图）。
     * 这些文件同样用 FieldCrypto 加密，不同步迁移会导致旧图全部打不开。
     */
    fun migrateFiles(filesDir: java.io.File, newKey: ByteArray): Boolean {
        val dirs = listOf("imgs", "avatars")
        // 阶段 1：用旧密钥读出全部明文
        val snapshot = ArrayList<Pair<java.io.File, ByteArray>>()
        val unrecoverable = ArrayList<java.io.File>()
        try {
            for (d in dirs) {
                val dir = java.io.File(filesDir, d)
                if (!dir.isDirectory) continue
                dir.listFiles()?.forEach { f ->
                    if (!f.isFile) return@forEach
                    // 迁移过程中的临时文件不参与（.new 是新内容、.old 是备份）
                    if (f.name.endsWith(".new") || f.name.endsWith(".old")) return@forEach
                    val plain = runCatching { FieldCrypto.dec(f.readBytes()) }.getOrNull()
                    if (plain == null) {
                        // 旧密钥也解不开：文件已损坏，删掉让上层重新下载，
                        // 否则会永远停在「图片下载中」。
                        unrecoverable.add(f)
                    } else {
                        snapshot.add(f to plain)
                    }
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "读取缓存文件失败：${e.message}")
            return false
        }

        // 阶段 2：切密钥后用新密钥写回
        val old = FieldCrypto.hasSessionKey()
        FieldCrypto.setSessionKey(newKey)
        var okAll = true
        for ((f, plain) in snapshot) {
            val r = runCatching { f.writeBytes(FieldCrypto.enc(plain)) }
            if (r.isFailure) {
                Log.e(TAG, "重写 ${f.name} 失败：${r.exceptionOrNull()?.message}")
                okAll = false
                break
            }
        }
        if (!okAll && !old) {
            FieldCrypto.setSessionKey(null)
            return false
        }
        // 迁移成功后才清理坏文件
        unrecoverable.forEach { runCatching { it.delete() } }
        Log.i(TAG, "缓存文件迁移完成：${snapshot.size} 个，丢弃损坏 ${unrecoverable.size} 个")
        return true
    }

    // ---------------- 自检 ----------------

    /**
     * 验证当前密钥能解开所有加密列，且没有一条残留旧密钥的数据。
     * 只读，不改任何东西。
     */
    fun verify(db: Db): Pair<Boolean, String> {
        var ok = 0
        var bad = 0
        val badTables = ArrayList<String>()
        for ((table, cols) in TABLES) {
            var tableBad = 0
            db.readableDatabase.rawQuery("SELECT * FROM $table", null).use { c ->
                while (c.moveToNext()) {
                    for (col in cols) {
                        val idx = c.getColumnIndex(col)
                        if (idx < 0 || c.isNull(idx)) continue
                        val blob = c.getBlob(idx)
                        if (runCatching { FieldCrypto.dec(blob) }.isSuccess) ok++ else {
                            bad++; tableBad++
                        }
                    }
                }
            }
            if (tableBad > 0) badTables.add("$table($tableBad)")
        }
        val msg = "可解 $ok 项，失败 $bad 项" +
            if (badTables.isEmpty()) "" else "（${badTables.joinToString()}）"
        return (bad == 0) to msg
    }
}
