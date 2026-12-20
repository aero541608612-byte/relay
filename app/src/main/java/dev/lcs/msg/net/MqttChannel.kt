package dev.lcs.msg.net

import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.eclipse.paho.client.mqttv3.IMqttDeliveryToken
import org.eclipse.paho.client.mqttv3.MqttCallbackExtended
import org.eclipse.paho.client.mqttv3.MqttClient
import org.eclipse.paho.client.mqttv3.MqttConnectOptions
import org.eclipse.paho.client.mqttv3.MqttMessage
import org.eclipse.paho.client.mqttv3.persist.MemoryPersistence
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

/**
 * MQTT 备用通道。
 *
 * 定位：**只做实时**。公共 broker 不保证持久化、会重启、会踢连接，
 * 所以历史补拉仍然只依赖 ntfy；这里负责在 ntfy 被 429 时让消息照样能发出去、
 * 并且多一条实时接收路径。
 *
 * 安全性：topic 是 128 bit 随机信箱，报文是端到端密文，
 * broker 既不知道内容也无法关联身份，与走 ntfy 的暴露面一致。
 */
class MqttChannel {

    companion object {
        private const val TAG = "LCSMQTT"

        /** 公共 broker，按顺序尝试。8883 = MQTT over TLS。 */
        /**
         * 候选 broker，按顺序尝试。
         * 8883 (MQTT over TLS) 在部分热点/校园网里会被拦，
         * 所以补上走 WebSocket 的入口（8084/8083），它们更容易穿过受限网络。
         */
        private val BROKERS = listOf(
            "ssl://broker.emqx.io:8883",
            "wss://broker.emqx.io:8084/mqtt",
            "ws://broker.emqx.io:8083/mqtt",
            "ssl://broker.hivemq.com:8883",   // 备用：公共实例时好时坏
        )

        /** 发布用 QoS 0：不等待 PUBACK，避免 broker 慢时阻塞整条发送链路。
         *  订阅仍用 QoS 1，保证至少一次送达。 */
        private const val QOS = 1
        private const val QOS_PUB = 0
        /** 在线状态 topic 前缀。 */
        const val PRESENCE_PREFIX = "lcs-pres-"

        fun presenceTopicOf(mailbox: String) = PRESENCE_PREFIX + mailbox
    }

    private var client: MqttClient? = null
    private val connected = AtomicBoolean(false)
    private var currentBroker = 0

    fun isConnected(): Boolean = connected.get()

    /** 连接并订阅。回调收到的报文交给 [onMessage]。 */
    fun start(
        clientIdSeed: String,
        topic: String,
        /** 自己的在线频道：连接时发 retained 在线，断线时 broker 代发离线 will。 */
        presenceTopic: String? = null,
        /** 需要跟踪在线的联系人频道。 */
        watchTopics: List<String> = emptyList(),
        /** 额外订阅的消息 topic（好友/群邀请），到货即回调 onMessage。 */
        extraMessageTopics: List<String> = emptyList(),
        onMessage: (String) -> Unit,
        onPresence: (String, Boolean) -> Unit = { _, _ -> },
    ) {
        if (client != null) return
        Thread({
            var attempt = 0
            while (attempt < 12) {
                val broker = BROKERS[(currentBroker + attempt) % BROKERS.size]
                try {
                    val c = MqttClient(
                        broker,
                        "lcs-" + clientIdSeed.take(8) + "-" + UUID.randomUUID().toString().take(8),
                        MemoryPersistence()
                    )
                    val opts = MqttConnectOptions().apply {
                        isAutomaticReconnect = true
                        isCleanSession = true          // 公共 broker 不支持持久会话
                        connectionTimeout = 15
                        keepAliveInterval = 30
                        maxInflight = 10
                        // 断线由 broker 代发"离线"，retained 让后来订阅的人立刻知道状态
                        if (presenceTopic != null) {
                            setWill(
                                presenceTopic,
                                """{"s":0}""".toByteArray(),
                                1,
                                true
                            )
                        }
                    }
                    c.setCallback(object : MqttCallbackExtended {
                        override fun connectComplete(reconnect: Boolean, serverURI: String?) {
                            connected.set(true)
                            Log.i(TAG, "connected $serverURI reconnect=$reconnect watch=${watchTopics.size}")
                            runCatching { c.subscribe(topic, QOS) }
                            extraMessageTopics.forEach { et ->
                                runCatching { c.subscribe(et, QOS) }
                            }
                            // 上线：发 retained 在线状态
                            if (presenceTopic != null) {
                                runCatching {
                                    c.publish(
                                        presenceTopic,
                                        MqttMessage("""{"s":1}""".toByteArray()).apply {
                                            qos = 1
                                            isRetained = true
                                        }
                                    )
                                }
                            }
                            watchTopics.forEach { t ->
                                runCatching { c.subscribe(t, QOS) }
                            }
                        }

                        override fun connectionLost(cause: Throwable?) {
                            connected.set(false)
                            Log.w(TAG, "connection lost: ${cause?.message}")
                        }

                        override fun messageArrived(t: String?, m: MqttMessage?) {
                            val body = m?.payload?.toString(Charsets.UTF_8) ?: return
                            if (body.isBlank()) return
                            if (t != null && t.startsWith(PRESENCE_PREFIX)) {
                                onPresence(t, body.contains(""""s":1"""))
                            } else {
                                onMessage(body)
                            }
                        }

                        override fun deliveryComplete(token: IMqttDeliveryToken?) = Unit
                    })
                    c.connect(opts)
                    client = c
                    return@Thread
                } catch (e: Exception) {
                    val reason = e.cause?.let { "${e.javaClass.simpleName}/${it.javaClass.simpleName}: ${it.message}" }
                        ?: "${e.javaClass.simpleName}: ${e.message}"
                    Log.w(TAG, "broker[$attempt] $broker 失败 → $reason")
                    attempt++
                    currentBroker = (currentBroker + 1) % BROKERS.size
                    Thread.sleep(3_000L * attempt)
                }
            }
            Log.w(TAG, "所有 broker 均不可达，仅保留 ntfy 通道")
        }, "mqtt-conn").start()
    }

    /** 长时间后台后 Paho 的自动重连会失效，这里做一次主动探测与重连。 */
    fun ensureAlive() {
        val c = client ?: return
        if (connected.get() && c.isConnected) return
        runCatching {
            if (!c.isConnected) {
                Log.i(TAG, "ensureAlive: 尝试重连")
                c.reconnect()
            }
        }.onFailure { Log.w(TAG, "ensureAlive 重连失败: ${it.message}") }
    }

    /** 运行期追加订阅（新联系人加入时用）。 */
    fun watch(topic: String) {
        val c = client ?: return
        if (!connected.get() || !c.isConnected) return
        runCatching { c.subscribe(topic, QOS) }
    }

    suspend fun publish(topic: String, body: String): Boolean = withContext(Dispatchers.IO) {
        val c = client ?: return@withContext false
        if (!connected.get() || !c.isConnected) return@withContext false
        try {
            c.publish(topic, MqttMessage(body.toByteArray(Charsets.UTF_8)).apply {
                qos = QOS_PUB
                isRetained = false
            })
            true
        } catch (e: Exception) {
            Log.w(TAG, "publish 失败: ${e.message}")
            false
        }
    }

    fun stop() {
        runCatching { client?.disconnect() }
        runCatching { client?.close() }
        client = null
        connected.set(false)
    }
}
