package dev.lcs.msg.service

import android.content.Context
import android.util.Log
import dev.lcs.msg.BuildConfig
import dev.lcs.msg.crypto.Identity
import dev.lcs.msg.data.Repo
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * 调试期自动互通自检：同机安装 dev.lcs.msg 与 dev.lcs.msg.probe 两个包，
 * 各自发布邀请串到固定的配对 topic，互相发现后自动完成 X3DH、发送与解密，
 * 结果只写 logcat（tag=LCSTEST），供验收"收发链路可用"。
 */
internal object SelfTest {
    private const val TAG = "LCSTEST"

    fun start(ctx: Context, repo: Repo, scope: CoroutineScope) {
        if (!BuildConfig.DEBUG) return
        val slot = if (ctx.packageName.endsWith(".probe")) "b" else "a"
        val peerSlot = if (slot == "a") "b" else "a"

        // 配对 topic 带上启动时的时间桶，避免复用历史缓存里的旧邀请串
        val bucket = java.text.SimpleDateFormat("MMdd", java.util.Locale.US)
            .format(java.util.Date())

        scope.launch(Dispatchers.IO) {
            val me = Identity.get(ctx)
            Log.i(TAG, "启动 slot=$slot uid=${me.uid.take(20)}… mailbox=${me.mailbox}")

            var sentOk = false
            var lastCount = -1
            var first = true

            while (isActive) {
                delay(if (first) 5_000 else 15_000)
                first = false
                runCatching {
                    repo.ntfy.publish("lcs-pair-$slot-$bucket", me.invite())

                    // 只取本次启动前后 60 秒内发布的邀请串：
                    // 公共 topic 有 12 小时缓存，取全量会拿到上一轮的旧身份
                    val since = ((System.currentTimeMillis() / 1000L) - 60L).toString()
                    val peer = repo.ntfy.pollOnce("lcs-pair-$peerSlot-$bucket", since).lastOrNull()?.second
                    if (peer == null) {
                        Log.i(TAG, "[$slot] 等待对端邀请串…")
                        return@runCatching
                    }

                    val peerUid = Identity.parseInvite(peer).ikB64

                    // 配对只在还没有联系人时做一次；已有联系人时跳过配对，
                    // 继续往下走发消息流程（否则整条自检会被堵死）。
                    var c = repo.contactByUid(peerUid)
                    if (c == null && repo.contacts().isEmpty()) {
                        Log.i(TAG, "[$slot] 发现对端 ${peerUid.take(20)}…")
                        repo.addByInvite(peer)
                        c = repo.contactByUid(peerUid)
                        // 顺手接受投给自己的请求，让两边都能建档
                        repo.pendingRequests().forEach { req ->
                            if (req.uid != me.uid) {
                                val ar = repo.acceptRequest(req.uid)
                                Log.i(TAG, "[$slot] 自动接受 ${req.uid.take(12)}… → ${ar.isSuccess}")
                            }
                        }
                    }
                    if (c == null) return@runCatching

                    if (!sentOk) {
                        val stamp = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.US)
                            .format(java.util.Date())
                        val r = repo.sendText(c.id, "hello from $slot @ $stamp")
                        if (r.isSuccess) {
                            sentOk = true
                            Log.i(TAG, "[$slot] 发送成功 seq=${r.getOrNull()?.seq}")
                        } else {
                            Log.w(TAG, "[$slot] 发送失败 ${r.exceptionOrNull()?.message}")
                        }
                    }

                    // 自动接受对方的添加请求，便于无人值守联调
                    repo.pendingRequests().forEach { req ->
                        if (req.uid != me.uid) {
                            val r = repo.acceptRequest(req.uid)
                            Log.i(TAG, "[$slot] 自动接受 ${req.uid.take(12)}… → ${r.isSuccess}")
                        }
                    }

                    // ---- 群聊自检：a 建群并把 b 拉进来，双方各发一条 ----
                    runCatching {
                        // 测试模式：清掉历史配对，避免旧记录干扰
                        runCatching {
                            repo.contacts().forEach { old ->
                                if (old.uid != c.uid) repo.deleteContact(old.id)
                            }
                        }
                        val mine = repo.groups()
                        val g = mine.firstOrNull { it.name == "自检群" }
                            ?: if (slot == "a") {
                                repo.createGroup("自检群", listOf(c.uid)).getOrNull()
                            } else null   // B 不自动接受：走「申请 + 群主审批」
                        if (g != null) {
                            // 群消息只在群存在后发一次
                            val gmsgs = repo.messages("g:" + g.gid)
                            if (gmsgs.isEmpty()) {
                                val r = repo.sendGroup(g.gid, "群消息 from $slot")
                                Log.i(TAG, "[$slot] 群发送 → ${r.isSuccess} 成员=${g.members.size}")
                            }
                            Log.i(TAG, "[$slot] 群「${g.name}」${g.members.size}人 消息=${gmsgs.size}")
                            gmsgs.forEach {
                                Log.i(TAG, "[$slot]   群#${it.rid} ${if (it.outgoing) "发" else "收"} ${it.text}")
                            }
                        } else {
                            Log.i(TAG, "[$slot] 尚无群")
                        }
                    }.onFailure { Log.w(TAG, "[$slot] 群自检异常 ${it.message}") }

                    // ── 审批入群链路验证 ──────────────────────
                    runCatching {
                        if (slot == "a") {
                            // A：用自检群，先把 b 移出去，这样他必须走申请
                            var ag = repo.groups().firstOrNull { it.name == "自检群" }
                            if (ag != null && ag.members.any { it.uid == c.uid }) {
                                repo.removeGroupMember(ag.gid, c.uid)
                                ag = repo.group(ag.gid)
                                Log.i(TAG, "[a] 已把 b 移出群，现在 ${ag?.members?.size ?: 0} 人")
                            }
                            if (ag != null) {
                                val pend = repo.pendingJoinRequests(ag.gid)
                                Log.i(TAG, "[a] 审批群 待审=${pend.size} 成员=${ag.members.size}")
                                if (pend.isEmpty()) {
                                    val code = repo.createGroupCode(ag.gid, 0)
                                    if (code != null) {
                                        repo.ntfy.publish(
                                            "lcs-acode-$slot-$bucket",
                                            org.json.JSONObject()
                                                .put("c", code)
                                                .put("ts", System.currentTimeMillis())
                                                .toString()
                                        )
                                        Log.i(TAG, "[a] 已发布审批邀请码 $code ts=${System.currentTimeMillis()}")
                                    }
                                } else {
                                    pend.forEach { r ->
                                        val ar = repo.approveJoin(ag.gid, r.uid)
                                        Log.i(TAG, "[a] 同意 ${r.name} → ${ar.isSuccess} ${ar.exceptionOrNull()?.message ?: ""}")
                                    }
                                }
                            }
                        } else {
                            // B：只看「是否在等审批」，不看本地有没有旧群记录
                            val my = repo.myPendingJoinList()
                            if (my.isNotEmpty()) {
                                Log.i(TAG, "[b] 等待审批中 ${my.map { it.name + "/tries=" + it.tries }}")
                            } else {
                                val code = repo.ntfy
                                    .pollOnce("lcs-acode-$peerSlot-$bucket", null)
                                    .mapNotNull { (_, body) ->
                                        runCatching { org.json.JSONObject(body) }.getOrNull()
                                    }
                                    .maxByOrNull { it.optLong("ts", 0L) }
                                    ?.takeIf { it.optLong("ts", 0L) > System.currentTimeMillis() - 300_000L }
                                    ?.optString("c")
                                    ?.takeIf { it.length == 8 }
                                if (code == null) {
                                    Log.i(TAG, "[b] 还没有邀请码")
                                } else {
                                    val r = repo.requestJoinByCode(code)
                                    Log.i(
                                        TAG,
                                        "[b] 申请入群($code) → ${r.isSuccess} ${r.exceptionOrNull()?.message ?: r.getOrNull()}"
                                    )
                                }
                            }
                        }
                    }.onFailure { Log.w(TAG, "审批自检异常 ${it.message}") }

                    val msgs = repo.messages(c.id)
                    if (msgs.size != lastCount) {
                        lastCount = msgs.size
                        Log.i(TAG, "[$slot] 本地共 ${msgs.size} 条：")
                        msgs.forEach {
                            Log.i(
                                TAG,
                                "[$slot]   #${it.rid} ${if (it.outgoing) "发送" else "收到"} " +
                                    "state=${it.state} seq=${it.seq} text=${it.text}"
                            )
                        }
                    }
                }.onFailure { Log.w(TAG, "[$slot] 循环异常 ${it.message}") }
            }
        }
    }
}
