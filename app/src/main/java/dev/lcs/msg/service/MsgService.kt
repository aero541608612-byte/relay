package dev.lcs.msg.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import dev.lcs.msg.MainActivity
import dev.lcs.msg.R
import dev.lcs.msg.crypto.Identity
import dev.lcs.msg.crypto.b64
import dev.lcs.msg.data.Repo
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * 前台服务：维持对自身信箱的长连接，并把上线动作（发布目录 / 补发未确认 / 补拉积压）
 * 全部串起来。这是"长离线后重新上线能补齐历史"的执行入口。
 */
class MsgService : Service() {

    companion object {
        const val CH_SERVICE = "lcs.service"
        const val CH_MSG = "lcs.msg"
        const val NOTI_ID_SERVICE = 1001

        fun start(ctx: Context) {
            val i = Intent(ctx, MsgService::class.java)
            if (Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(i) else ctx.startService(i)
        }

        fun stop(ctx: Context) {
            ctx.stopService(Intent(ctx, MsgService::class.java))
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var subJob: Job? = null
    private lateinit var repo: Repo

    override fun onCreate() {
        super.onCreate()
        repo = Repo.get(this)
        createChannels()
        startForeground(NOTI_ID_SERVICE, buildServiceNotification())
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        boot()
        return START_STICKY
    }

    private fun boot() {
        if (subJob?.isActive == true) return
        subJob = scope.launch {
            // 锁着（含应急模式）时直接不启动任何链路：
            // 身份读不出来，硬跑只会持续抛异常。
            val r0 = Repo.get(this@MsgService)
            if (dev.lcs.msg.data.AppLock.isEnabled(r0) && !dev.lcs.msg.data.AppLock.isUnlocked()) {
                android.util.Log.i("LCSCRYPT", "服务已跳过启动：应用锁定中")
                return@launch
            }
            dev.lcs.msg.crypto.IdentityState.init(this@MsgService)
            val me = Identity.get(this@MsgService)
            val myTopic = repo.msgTopic(me.mailbox)
            android.util.Log.i(
                "LCSADD",
                "本机 mailbox=${me.mailbox} 申请信箱=${repo.reqTopicOf(me.mailbox)}"
            )

            // 1) 先把两条接收通道架起来。
            //    ntfy 的发布在 429 时会退避到 90 秒，如果放在前面会堵死订阅，
            //    表现为「App 起来了但一直收不到消息」。所以接收优先，发布全部后台化。
            runCatching {
                // 订阅所有联系人的在线频道：订阅免费，状态由 retained 消息实时推送
                val watch = repo.contacts()
                    .filter { it.mailbox.isNotEmpty() }
                    .map { dev.lcs.msg.net.MqttChannel.presenceTopicOf(it.mailbox) }

                repo.mqtt.start(
                    clientIdSeed = me.mailbox,
                    topic = myTopic,
                    presenceTopic = dev.lcs.msg.net.MqttChannel.presenceTopicOf(me.mailbox),
                    watchTopics = watch,
                    extraMessageTopics = listOf(repo.reqTopicOf(me.mailbox)),
                    onMessage = { body ->
                        val fresh = runCatching { repo.onEnvelope(body) }.getOrDefault(false)
                        if (fresh) {
                            notifyLatest()
                        } else {
                            // 普通消息管线没吃下 = 可能是好友/群邀请（ECIES 信封），
                            // 立刻补拉一次申请信箱，不必等 30 秒轮询。
                            scope.launch {
                                runCatching { repo.pollAddRequests(me.mailbox) }
                            }
                        }
                    },
                    onPresence = { topic, online ->
                        repo.onPeerPresence(topic, online)
                    },
                )
            }
            repo.ntfy.subscribe(
                scope = scope,
                topic = myTopic,
                sinceId = null,
                onMessage = { id, body ->
                    android.util.Log.i("LCSRX", "onMessage 进入 ${body.length}B")
                    try {
                        val fresh = repo.onEnvelope(body)
                        repo.setLastRelayId(id)
                        if (fresh) notifyLatest()
                    } catch (e: Throwable) {
                        android.util.Log.w("LCSRX", "onEnvelope 异常", e)
                    }
                },
                onLastId = { id -> repo.setLastRelayId(id) },
            )

            // 2) 以下全部并行后台执行，任一失败或退避都不影响接收
            launch {
                runCatching { android.util.Log.i("LCSTEST", "bundle publish=${repo.publishBundle()}") }
            }
            launch {
                runCatching {
                    dev.lcs.msg.data.Db.get(this@MsgService).writableDatabase.execSQL("VACUUM")
                    android.util.Log.i("LCSTEST", "vacuum done")
                }
            }
            launch {
                runCatching { repo.resendPending() }
            }
            launch {
                // 不信任历史游标：游标指向已过期条目时会让 poll/订阅都从空洞处起步。
                runCatching {
                    repo.ntfy.pollOnce(myTopic, null).forEach { (id, body) ->
                        repo.onEnvelope(body)
                        repo.setLastRelayId(id)
                    }
                }
            }

            // 新增联系人时补订阅其在线频道
            repo.onWantPresence = { mailbox ->
                if (mailbox.isNotEmpty()) {
                    runCatching { repo.mqtt.watch(dev.lcs.msg.net.MqttChannel.presenceTopicOf(mailbox)) }
                }
            }

            // 新建/加入群后立即订阅，无需重启
            repo.onGroupCreated = { g ->
                runCatching {
                    repo.ntfy.subscribe(
                        scope = scope,
                        topic = g.topic,
                        sinceId = null,
                        onMessage = { _, body ->
                            val fresh = runCatching { repo.onEnvelope(body) }.getOrDefault(false)
                            if (fresh) notifyLatest()
                        },
                        onLastId = { },
                    )
                    android.util.Log.i("LCSTEST", "订阅新群 ${g.name}")
                }
            }

            // 3.6) 为每个已加入的群订阅其 topic（每条群一条长连接）
            runCatching {
                repo.groups().forEach { g ->
                    repo.ntfy.subscribe(
                        scope = scope,
                        topic = g.topic,
                        sinceId = null,
                        onMessage = { _, body ->
                            val fresh = runCatching { repo.onEnvelope(body) }.getOrDefault(false)
                            if (fresh) notifyLatest()
                        },
                        onLastId = { },
                    )
                    android.util.Log.i("LCSTEST", "订阅群 ${g.name}")
                }
            }

            // 批量队列的快速冲刷：5 秒一次，压缩离线消息的延迟
            launch {
                while (isActive) {
                    delay(5_000L)
                    runCatching { repo.flushAllBatches() }
                }
            }

            // 上线先对齐一次群状态，再进入周期拉取
            launch {
                if (dev.lcs.msg.data.AppLock.isUnlocked()) {
                    runCatching { repo.pullGroupStates() }
                    runCatching { repo.healGhostContacts() }   // 清掉历史残留的临时联系人
                    runCatching { repo.publishBundle() }   // 先把自己的公钥目录发出去
                    runCatching { repo.publishProfile() }
                    kotlinx.coroutines.delay(3_000L)
                    runCatching { repo.pullProfiles() }
                }
            }

            SelfTest.start(this@MsgService, repo, scope)

            // 5) 周期性兜底：每 30 秒清理到期消息，每 5 分钟补发未确认并刷新目录
            var tick = 0
            while (isActive) {
                delay(10_000L)
                tick++
                // 锁已启用但用户还没输密码：数据用密码密钥加密，
                // 此刻任何写入都会用错密钥，直接跳过整轮。
                if (dev.lcs.msg.data.AppLock.isEnabled(repo) && !dev.lcs.msg.data.AppLock.isUnlocked()) {
                    continue
                }
                runCatching {
                    val gone = repo.purgeExpired()
                    if (gone > 0) android.util.Log.i("LCSTEST", "定时清理清理 $gone 条")
                }
                if (tick % 30 == 0) {
                    runCatching { repo.resendPending() }
                }
                // 目录内容很少变化，30 分钟足够；对端拉不到时会清缓存重试兜住
                // SSE 在部分网络/实例上会静默不推送，这里每 3 分钟补拉一次兜底
                if (tick % 18 == 0) {
                    runCatching {
                        val now = System.currentTimeMillis()
                        val lastRx = repo.kvGetLong("net.rx")
                        // 用「最后收到消息的时刻」做水位：离线 10 分钟就补 10 分钟，
                        // 之前写死 5 分钟窗口，断开久了历史全漏。
                        val since = if (lastRx > 0L && lastRx < now) {
                            ((lastRx / 1000L) - 60L).coerceAtLeast(now / 1000L - 43_200L)
                        } else {
                            now / 1000L - 43_200L
                        }.toString()
                        val n = repo.ntfy.pollOnce(myTopic, since).size
                        if (n > 0) {
                            repo.kvPutLong("net.rx", now)
                            android.util.Log.i("LCSTEST", "兜底拉取 $n 条（since=$since）")
                        }
                    }
                }
                // 未确认消息回补：把对方没确认的再送一遍，把 12 小时窗口拉长到 24 小时
                if (tick % 180 == 0) {
                    runCatching { repo.resendUnacked() }
                }
                if (tick % 180 == 0) {
                    runCatching { repo.publishBundle() }
                }
                if (tick % 2 == 0) {
                    // 保活：MQTT 断了主动重连；整条链路静默太久则重启通道
                    runCatching { repo.mqtt.ensureAlive() }
                    val lastRx = repo.kvGetLong("net.rx")
                    val now = System.currentTimeMillis()
                    if (lastRx > 0 && now - lastRx > 20 * 60_000L && !repo.mqtt.isConnected()) {
                        android.util.Log.w("LCSTEST", "链路静默 20 分钟且 MQTT 断开，重启通道")
                        runCatching { repo.mqtt.stop() }
                        runCatching {
                            repo.mqtt.start(
                                clientIdSeed = me.mailbox,
                                topic = myTopic,
                                presenceTopic = dev.lcs.msg.net.MqttChannel.presenceTopicOf(me.mailbox),
                                watchTopics = repo.contacts().filter { it.mailbox.isNotEmpty() }
                                    .map { dev.lcs.msg.net.MqttChannel.presenceTopicOf(it.mailbox) },
                                onMessage = { body -> runCatching { repo.onEnvelope(body) } },
                            )
                        }
                    }
                    // 心跳刷新：把当前通道状态写进 kv，界面只读本地，不再发探测请求
                    runCatching {
                        repo.kvPutLong(
                            "net.up",
                            if (repo.mqtt.isConnected()) 1L else 0L
                        )
                        repo.kvPutLong("net.seen", System.currentTimeMillis())
                    }
                }
                // 群状态快照：每 10 分钟对齐一次，补上离线期间错过的变更
                if (tick % 6 == 0) {
                    // tick 10 秒，tick%6 = 每 1 分钟拉一次身份快照
                    runCatching { repo.pullProfiles() }
                    // 群成员可能不是好友，单独拉一轮
                    runCatching { repo.pullGroupMembers() }
                }
                if (tick % 60 == 0) {
                    runCatching { repo.pullGroupStates() }
                }
                // 待审批的入群申请：群主离线时靠补发保证送达
                if (tick % 18 == 0) {
                    runCatching { repo.retryPendingJoins() }
                }
                // 每 6 小时重发一次自己的快照，抵消 ntfy 的 12 小时缓存过期
                if (tick % 2160 == 0) {
                    runCatching { repo.publishProfile() }
                }
                // 群主每 3 小时重发一次快照，保证成员 12 小时内上线一定能拉到
                if (tick % 1080 == 0) {
                    runCatching { repo.republishOwnedGroups() }
                }
                // 好友申请：有推送时立即触发，这里作为兜底每 10 秒一次
                if (tick % 1 == 0) runCatching {
                    val n = repo.pollAddRequests(me.mailbox)
                    if (n > 0) {
                        android.util.Log.i("LCSTEST", "拉取到 $n 条添加请求")
                    } else if (tick % 60 == 0) {
                        // 每 10 分钟打一次心跳，方便确认通道是否活着
                        android.util.Log.i(
                            "LCSADD",
                            "申请轮询 mailbox=${me.mailbox.take(8)}… topic=${repo.reqTopicOf(me.mailbox).take(20)}… 0 条"
                        )
                    }
                }
                if (tick % 12 == 0) {
                    runCatching {
                        val n = repo.pingAll()
                        if (n > 0) android.util.Log.i("LCSRX", "存活探测 $n 个联系人")
                    }
                }
                if (tick % 360 == 0) {
                    runCatching { repo.trimImageCache() }
                }
                // 低频压实：把 secure_delete 留下的空洞真正回收
                if (repo.compactionDue()) {
                    runCatching {
                        dev.lcs.msg.data.Db.get(this@MsgService).writableDatabase.execSQL("VACUUM")
                        android.util.Log.i("LCSTEST", "hourly vacuum")
                    }
                }
            }
        }
    }

    private fun notifyLatest() {
        val repo = Repo.get(this)
        if (dev.lcs.msg.data.AppLock.isEnabled(repo) && !dev.lcs.msg.data.AppLock.isUnlocked()) return

        val inc = repo.lastIncoming ?: return
        // 正停在这个会话且在前台：不打扰
        if (repo.activeChat == inc.first && isForeground()) return

        val nm = getSystemService(NotificationManager::class.java)
        val pi = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val text = inc.third.ifEmpty { "发来一条消息" }
        // 通知头像：群聊用群头像，一对一用对方头像
        val avatarBmp = runCatching {
            val cid = if (inc.first.startsWith("g:")) inc.first
                      else repo.contact(inc.first)?.id
            if (cid == null) null
            else {
                val bytes = repo.loadAvatar(cid) ?: repo.loadThumb(cid)
                bytes?.let { android.graphics.BitmapFactory.decodeByteArray(it, 0, it.size) }
            }
        }.getOrNull()

        val n = NotificationCompat.Builder(this, CH_MSG)
            .setSmallIcon(dev.lcs.msg.R.mipmap.ic_launcher)
            .apply { if (avatarBmp != null) setLargeIcon(avatarBmp) }
            .setContentTitle(inc.second)
            .setContentText(text.take(60))
            .setStyle(NotificationCompat.BigTextStyle().bigText(text.take(200)))
            .setAutoCancel(true)
            .setContentIntent(pi)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setDefaults(NotificationCompat.DEFAULT_ALL)
            .build()
        runCatching { nm.notify(NOTI_ID_SERVICE + 1, n) }
            .onFailure { android.util.Log.w("LCSTEST", "通知失败：${it.message}") }
    }

    /** App 是否在前台（前台时不需要横幅打扰）。 */
    private fun isForeground(): Boolean = runCatching {
        val am = getSystemService(android.app.ActivityManager::class.java)
        am.runningAppProcesses?.any {
            it.processName == packageName &&
                it.importance == android.app.ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND
        } ?: false
    }.getOrDefault(false)

    private fun buildServiceNotification(): Notification {
        val pi = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        return NotificationCompat.Builder(this, CH_SERVICE)
            .setSmallIcon(dev.lcs.msg.R.mipmap.ic_launcher)
            .setContentTitle("Relay 运行中")
            .setContentText("加密消息通道已连接")
            .setOngoing(true)
            .setContentIntent(pi)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
    }

    private fun createChannels() {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CH_SERVICE, "Relay 后台连接", NotificationManager.IMPORTANCE_LOW)
        )
        nm.createNotificationChannel(
            NotificationChannel(CH_MSG, "消息", NotificationManager.IMPORTANCE_HIGH).apply {
                enableVibration(true)
                setShowBadge(true)
            }
        )
    }

    override fun onDestroy() {
        runCatching { repo.mqtt.stop() }
        subJob?.cancel()
        scope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
