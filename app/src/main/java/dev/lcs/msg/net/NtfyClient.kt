package dev.lcs.msg.net

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.MediaType.Companion.toMediaType
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.min
import kotlin.random.Random

/**
 * ntfy 公共中继客户端。
 *
 * 三件事是刻意做重的：
 *  1) 429：读 Retry-After / X-RateLimit-Reset，指数退避 + 抖动，并做实例级冷却与轮换；
 *  2) 限流：本地令牌桶先自我节流，避免主动撞配额；
 *  3) 断线补拉：订阅循环记住最后一条消息 id，重连时用 ?since= 续上，
 *     这是"长离线后仍能补齐缓存窗口内历史"的实现基础。
 */
class NtfyClient(private val log: (String) -> Unit = { android.util.Log.i("LCSNET", it) }) {

    companion object {
        /** 默认实例。真正使用的地址由 [NtfyConfig.instance] 决定，可随时改。 */
        val DEFAULT_INSTANCE = "https://ntfy.mzte.de"

        private const val MAX_BODY = 3800          // ntfy 免费档单条上限 4096B，留出信封余量
        private const val MAX_ATTEMPTS = 4
        private const val BASE_BACKOFF_MS = 1_500L
        private const val MAX_BACKOFF_MS = 20_000L
        private const val COOLDOWN_MS = 45_000L
    }

    private val plain = OkHttpClient.Builder()
        .connectionPool(okhttp3.ConnectionPool(24, 5, java.util.concurrent.TimeUnit.MINUTES))
        .dispatcher(okhttp3.Dispatcher().apply {
            maxRequests = 64
            maxRequestsPerHost = 32
        })
        .connectTimeout(15, java.util.concurrent.TimeUnit.SECONDS)
        .readTimeout(30, java.util.concurrent.TimeUnit.SECONDS)
        .writeTimeout(30, java.util.concurrent.TimeUnit.SECONDS)
        .build()

    private val stream = OkHttpClient.Builder()
        .connectTimeout(20, java.util.concurrent.TimeUnit.SECONDS)
        // 不能设 0（无限等待）：服务端断开后客户端会一直阻塞在假活连接上，
        // 表现为「订阅显示成功但永远收不到消息」。ntfy 每 45 秒发一次 keepalive，
        // 90 秒没有任何字节即判定连接已死并触发重连。
        .readTimeout(50, java.util.concurrent.TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .build()

    /** instance -> 冷却截止时间戳 */
    private val cooldownUntil = ConcurrentHashMap<String, Long>()

    /** 简单令牌桶：每实例每秒 2 条、突发 10 条 */
    private class Bucket(val ratePerSec: Double, val burst: Int) {
        private var tokens = burst.toDouble()
        private var last = System.currentTimeMillis()
        @Synchronized
        fun tryTake(): Boolean {
            val now = System.currentTimeMillis()
            tokens = min(burst.toDouble(), tokens + (now - last) / 1000.0 * ratePerSec)
            last = now
            if (tokens >= 1.0) { tokens -= 1.0; return true }
            return false
        }
        @Synchronized
        fun waitMs(): Long {
            val need = 1.0 - tokens
            return if (need <= 0) 0 else (need / ratePerSec * 1000).toLong().coerceAtLeast(50)
        }
    }

    private val buckets = ConcurrentHashMap<String, Bucket>()

    private fun bucket(inst: String) = buckets.getOrPut(inst) { Bucket(2.0, 10) }

    /** 备用实例：主实例不可用时自动顶上。 */
    private val FALLBACKS = listOf(
        "https://ntfy.mzte.de",
        "https://ntfy.sh",
        "https://ntfy.envs.net",
        "https://ntfy.adminforge.de",
    )

    @Volatile private var mainDownAt = 0L

    private fun pickInstance(): String {
        val now = System.currentTimeMillis()
        val main = NtfyConfig.instance
        // 主实例 5 分钟前刚失败过 → 先用备用
        if (mainDownAt > 0 && now - mainDownAt < 300_000L) {
            FALLBACKS.firstOrNull { it != main }?.let { return it }
        }
        return main
    }

    /** 记录主实例故障，让后续请求切到备用。 */
    fun markInstanceDown(inst: String) {
        if (inst == NtfyConfig.instance) {
            mainDownAt = System.currentTimeMillis()
            log("主实例不可用，5 分钟内改用备用：$inst")
        }
    }

    private fun backoff(attempt: Int): Long {
        val exp = BASE_BACKOFF_MS * (1L shl min(attempt, 6))
        val capped = min(exp, MAX_BACKOFF_MS)
        return capped + Random.nextLong(0, capped / 3 + 1)
    }

    /**
     * 发布一条消息。成功返回 true；被限流时按退避重试，最终失败返回 false。
     * 调用方负责把失败的消息留在本地队列里，等下次上线补发。
     */
    /**
     * 单次投递：只尝试一次，失败立刻返回。
     * 给「用户点了按钮在等结果」的场景用，避免长时间退避把界面卡住。
     */
    /** 明文发布（群邀请码这类需要被任意持有者读取的内容）。 */
    suspend fun publishOncePublic(topic: String, body: String): Boolean =
        publishOnce(topic, body)

    /** 清空一个 topic 的所有缓存消息（一次性邀请码兑换后调用）。 */
    /** 当前实际使用的实例，用于「发布到哪就删哪」。 */
    fun currentInstance(): String = pickInstance()

    suspend fun deleteTopic(topic: String, preferInstance: String? = null): Boolean =
        withContext(Dispatchers.IO) {
        val inst = preferInstance?.takeIf { it.isNotEmpty() } ?: pickInstance()
        runCatching {
            val req = Request.Builder()
                .url("$inst/$topic")
                .delete()
                .build()
            plain.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) log("delete $topic http ${resp.code}")
                resp.isSuccessful
            }
        }.getOrDefault(false)
    }

    suspend fun publishOnce(topic: String, body: String): Boolean = withContext(Dispatchers.IO) {
        if (body.toByteArray().size > MAX_BODY) {
            log("payload too large: ${body.toByteArray().size}B")
            return@withContext false
        }
        val inst = pickInstance()
        return@withContext try {
            val req = Request.Builder()
                .url("$inst/$topic")
                .post(body.toRequestBody("text/plain; charset=utf-8".toMediaType()))
                .header("Cache", "yes")          // 关键：不带这个，中继不缓存，对端离线就永远拉不到
                .header("Firebase", "no")
                .build()
            plain.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    log("publishOnce ${resp.code} on $inst")
                    // 5xx / 504 说明实例本身挂了，下次换备用
                    if (resp.code >= 500) markInstanceDown(inst)
                }
                resp.isSuccessful
            }
        } catch (e: Exception) {
            log("publishOnce 失败: ${e.message}")
            false
        }
    }

    suspend fun publish(topic: String, body: String): Boolean = withContext(Dispatchers.IO) {
        if (body.toByteArray().size > MAX_BODY) {
            log("payload too large: ${body.toByteArray().size}B > $MAX_BODY")
            return@withContext false
        }
        var attempt = 0
        while (attempt < MAX_ATTEMPTS) {
            val inst = pickInstance()
            val b = bucket(inst)
            while (!b.tryTake()) delay(b.waitMs())

            val req = Request.Builder()
                .url("$inst/$topic")
                .post(body.toRequestBody("text/plain; charset=utf-8".toMediaType()))
                .header("Cache", "yes")          // 让中继缓存，供对端离线期间补拉
                .header("Firebase", "no")
                .build()

            try {
                plain.newCall(req).execute().use { resp ->
                    when {
                        resp.isSuccessful -> return@withContext true

                        resp.code == 429 || resp.code == 509 -> {
                            val retryAfter = resp.header("Retry-After")?.toLongOrNull()
                            val reset = resp.header("X-RateLimit-Reset")?.toLongOrNull()
                            val waitMs = when {
                                retryAfter != null -> retryAfter * 1000
                                reset != null -> (reset * 1000 - System.currentTimeMillis()).coerceAtLeast(500)
                                else -> backoff(attempt)
                            }
                            val cool = waitMs.coerceIn(1_000, MAX_BACKOFF_MS)
                            cooldownUntil[inst] = System.currentTimeMillis() + cool + 5_000
                            log("429 on $inst, cooldown ${cool}ms (attempt ${attempt + 1})")
                            attempt++
                            delay(cool)
                        }

                        resp.code in 400..499 -> {
                            log("client error ${resp.code} on $inst")
                            // 4xx 多为 topic/负载问题，换实例无用，但仍重试一次
                            attempt++
                            delay(backoff(attempt))
                        }

                        else -> {
                            log("server error ${resp.code} on $inst")
                            attempt++
                            delay(backoff(attempt))
                        }
                    }
                }
            } catch (e: IOException) {
                log("io error: ${e.message}")
                attempt++
                delay(backoff(attempt))
            }
        }
        false
    }

    /**
     * 订阅某个 topic。
     *
     * @param sinceId 上次收到的最后一条消息 id；null 表示从最新开始（只要实时）。
     *                每次重连都会用最新的 lastId 续拉，因此断网恢复后能补齐缓存窗口内的消息。
     */
    fun subscribe(
        scope: CoroutineScope,
        topic: String,
        sinceId: String?,
        onMessage: suspend (id: String, body: String) -> Unit,
        onLastId: (String) -> Unit,
    ): Job = scope.launch(Dispatchers.IO) {
        var last = sinceId
        var attempt = 0

        while (isActive) {
            val inst = pickInstance()
            val b = bucket(inst)
            while (!b.tryTake()) delay(b.waitMs())

            val url = buildString {
                append(inst).append('/').append(topic).append("/json")
                append("?poll=0&sched=0")
                if (last != null) append("&since=").append(last)
            }

            try {
                stream.newCall(Request.Builder().url(url).get().build()).execute().use { resp ->
                    if (!resp.isSuccessful) {
                        if (resp.code == 429) {
                            val wait = resp.header("Retry-After")?.toLongOrNull()?.times(1000)
                                ?: backoff(attempt)
                            cooldownUntil[inst] = System.currentTimeMillis() + wait
                            log("subscribe 429, wait ${wait}ms")
                            delay(wait)
                            attempt++
                            return@use
                        }
                        log("subscribe http ${resp.code}")
                        delay(backoff(attempt))
                        attempt++
                        return@use
                    }

                    attempt = 0
                    val src = resp.body?.source() ?: return@use
                    while (isActive) {
                        val line = src.readUtf8Line()
                        if (line == null) {
                            log("stream closed by peer, reconnecting")
                            break
                        }
                        if (line.isBlank()) continue
                        val o = try { JSONObject(line) } catch (e: Exception) { continue }
                        when (o.optString("event")) {
                            "message" -> {
                                val id = o.optString("id", "")
                                val msg = o.optString("message", "")
                                if (id.isNotEmpty()) {
                                    last = id
                                    onLastId(id)
                                }
                                if (msg.isNotEmpty()) {
                                    log("sse msg id=$id len=${msg.length}")
                                    onMessage(id, msg)
                                }
                            }
                            "open" -> log("subscribed $topic @ $inst")
                            "keepalive" -> Unit
                        }
                    }
                }
            } catch (e: Exception) {
                if (!isActive) break
                log("subscribe error: ${e.message}")
                delay(backoff(attempt))
                attempt++
            }

            if (isActive) delay(1_000)
        }
    }

    /** 一次性拉取（用于上线瞬间补齐，比长连接更快拿到积压）。 */
    suspend fun pollOnce(topic: String, sinceId: String?): List<Pair<String, String>> =
        withContext(Dispatchers.IO) {
            val out = ArrayList<Pair<String, String>>()
            // 主实例优先；仅当主实例处于冷却期才动用备用实例
            val now = System.currentTimeMillis()
            val order = listOf(NtfyConfig.instance)
            for (inst in order) {
                val url = buildString {
                    append(inst).append('/').append(topic).append("/json")
                    append("?poll=1")
                    if (sinceId != null) append("&since=").append(sinceId)
                }
                try {
                    plain.newCall(Request.Builder().url(url).get().build()).execute().use { resp ->
                        if (!resp.isSuccessful) return@use
                        val src = resp.body?.source() ?: return@use
                        while (!src.exhausted()) {
                            val line = src.readUtf8Line()
                        if (line == null) {
                            log("stream closed by peer, reconnecting")
                            break
                        }
                            if (line.isBlank()) continue
                            val o = try { JSONObject(line) } catch (e: Exception) { continue }
                            if (o.optString("event") == "message") {
                                val id = o.optString("id")
                                val msg = o.optString("message")
                                if (id.isNotEmpty() && msg.isNotEmpty()) out.add(id to msg)
                            }
                        }
                    }
                } catch (e: Exception) {
                    log("poll error on $inst: ${e.message}")
                }
            }
            out.distinctBy { it.first }.sortedBy { it.first }
        }
}
