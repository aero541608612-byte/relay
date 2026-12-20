package dev.lcs.msg.data

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper

/**
 * 落盘结构。除自增主键、会话内本地 id、方向、投递状态这些纯协议控制量外，
 * 所有承载用户数据或密钥材料的列都是 BLOB 密文（见 [FieldCrypto]）。
 * 时间戳也加密，列表顺序依赖 AUTOINCREMENT 的单调性。
 */
class Db private constructor(ctx: Context) : SQLiteOpenHelper(ctx, NAME, null, VERSION) {

    companion object {
        private const val NAME = "lcs.db"
        private const val VERSION = 5

        @Volatile
        private var inst: Db? = null

        fun get(ctx: Context): Db = inst ?: synchronized(this) {
            inst ?: Db(ctx.applicationContext).also { inst = it }
        }

        /** 关闭连接并清空单例：清理流程必须先调这个，否则删库后仍持有句柄会崩。 */
        fun closeAndReset() {
            synchronized(this) {
                runCatching { inst?.close() }
                inst = null
            }
        }
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE kv (k TEXT PRIMARY KEY, v BLOB)")
        db.execSQL("CREATE TABLE identities (addr TEXT PRIMARY KEY, rec BLOB)")
        db.execSQL("CREATE TABLE prekeys (id INTEGER PRIMARY KEY, rec BLOB)")
        db.execSQL("CREATE TABLE signed_prekeys (id INTEGER PRIMARY KEY, rec BLOB)")
        db.execSQL("CREATE TABLE kyber_prekeys (id INTEGER PRIMARY KEY, rec BLOB)")
        db.execSQL("CREATE TABLE sessions (addr TEXT PRIMARY KEY, rec BLOB)")
        db.execSQL("CREATE TABLE sender_keys (addr TEXT, uuid TEXT, rec BLOB, PRIMARY KEY(addr, uuid))")
        db.execSQL("CREATE TABLE contacts (id TEXT PRIMARY KEY, body BLOB)")
        db.execSQL(
            "CREATE TABLE messages (" +
                "rid INTEGER PRIMARY KEY AUTOINCREMENT," +
                "cid TEXT NOT NULL," +
                "dir INTEGER NOT NULL," +          // 0=发出 1=收到
                "state INTEGER NOT NULL," +        // 0=待发 1=已发未确认 2=已确认 3=已收
                "burn_at INTEGER NOT NULL DEFAULT 0," + // 0=永久，>0=到期时间戳（毫秒）
                "seq INTEGER NOT NULL DEFAULT 0," +      // 明文，仅用于 ACK 范围更新与排序
                "mid TEXT NOT NULL DEFAULT ''," +        // 信封 id，用于跨重启去重
                "sender TEXT NOT NULL DEFAULT ''," +     // 群消息的发送者显示名
                "payload BLOB NOT NULL)"
        )
        db.execSQL("CREATE INDEX idx_msg_cid ON messages(cid, rid)")
        db.execSQL("CREATE INDEX idx_msg_state ON messages(state)")
        runCatching {
            db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS idx_msg_mid ON messages(cid, mid) WHERE mid != ''")
        }
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 2) {
            db.execSQL("ALTER TABLE messages ADD COLUMN burn_at INTEGER NOT NULL DEFAULT 0")
        }
        if (oldVersion < 3) {
            db.execSQL("ALTER TABLE messages ADD COLUMN seq INTEGER NOT NULL DEFAULT 0")
            // 老数据没有明文 seq，视为历史已送达，避免永远卡在「已发未确认」
            db.execSQL("UPDATE messages SET state=2 WHERE state=1")
        }
        if (oldVersion < 5) {
            db.execSQL("ALTER TABLE messages ADD COLUMN sender TEXT NOT NULL DEFAULT ''")
        }
        if (oldVersion < 4) {
            // 去重从内存搬到数据库：重启后不会重复插入同一封信
            db.execSQL("ALTER TABLE messages ADD COLUMN mid TEXT NOT NULL DEFAULT ''")
            runCatching {
                db.execSQL(
                    "CREATE UNIQUE INDEX IF NOT EXISTS idx_msg_mid ON messages(cid, mid) WHERE mid != ''"
                )
            }
        }
    }

    override fun onConfigure(db: SQLiteDatabase) {
        db.setForeignKeyConstraintsEnabled(true)
        // 关键：SQLite 默认只把被删页标记为空闲，旧字节仍留在文件里。
        // secure_delete 让删除与更新真正抹零，配合 VACUUM 压实空洞。
        runCatching { db.execSQL("PRAGMA secure_delete = ON") }
        runCatching { db.rawQuery("PRAGMA secure_delete", null).use { it.moveToFirst() } }
    }
}
