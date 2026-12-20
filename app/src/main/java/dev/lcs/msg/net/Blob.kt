package dev.lcs.msg.net

import android.util.Log
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/**
 * ntfy 附件通道：把加密后的图片 PUT 上去，拿回一个可下载的 url。
 *
 * 实测：单文件 500 KB 可上传，1 MB 会超时；附件保留 3 小时（消息是 12 小时）。
 * 附件内容本身已用随机密钥加密，url 即使泄露也只能拿到密文。
 */
object Blob {

    private const val TAG = "LCSBLOB"
    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .writeTimeout(60, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .build()

    /** 上传到独立 blob topic，避免附件消息混进消息流。返回 url。 */
    /** 附件专用客户端：读写超时放宽到 5 分钟，否则几 MB 的文件必然超时。 */
    private val slow = OkHttpClient.Builder()
        .connectTimeout(30, java.util.concurrent.TimeUnit.SECONDS)
        .writeTimeout(300, java.util.concurrent.TimeUnit.SECONDS)
        .readTimeout(300, java.util.concurrent.TimeUnit.SECONDS)
        .build()

    fun upload(
        topic: String,
        bytes: ByteArray,
        onProgress: ((Long, Long) -> Unit)? = null,
    ): String? = try {
        val total = bytes.size.toLong()
        val body = bytes.toRequestBody("application/octet-stream".toMediaType())
        val counting = if (onProgress == null) body else object : okhttp3.RequestBody() {
            override fun contentType() = body.contentType()
            override fun contentLength() = total
            override fun writeTo(sink: okio.BufferedSink) {
                var sent = 0L
                val chunk = 16 * 1024
                var off = 0
                while (off < bytes.size) {
                    val n = minOf(chunk, bytes.size - off)
                    sink.write(bytes, off, n)
                    off += n
                    sent += n
                    runCatching { onProgress(sent, total) }
                }
            }
        }
        val req = Request.Builder()
            .url("${NtfyConfig.instance}/$topic")
            .put(counting)
            .header("Filename", "lcs.img")
            .build()
        slow.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) {
                Log.w(TAG, "upload http ${resp.code}")
                return null
            }
            val body = resp.body?.string() ?: return null
            JSONObject(body).optJSONObject("attachment")?.optString("url")
        }
    } catch (e: Exception) {
        Log.w(TAG, "upload 失败: ${e.message}")
        null
    }

    /** 测一次到中继的往返耗时（毫秒），失败返回 -1。 */
    fun measureRtt(): Long = try {
        val req = Request.Builder().url("${NtfyConfig.instance}/").head().build()
        val t0 = System.currentTimeMillis()
        client.newCall(req).execute().use { it.isSuccessful }
        System.currentTimeMillis() - t0
    } catch (e: Exception) {
        -1L
    }

    fun download(url: String, onProgress: ((Long, Long) -> Unit)? = null): ByteArray? = try {
        val req = Request.Builder().url(url).get().build()
        slow.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) {
                Log.w(TAG, "download http ${resp.code}")
                return null
            }
            val body = resp.body ?: return null
            val total = body.contentLength()
            val out = java.io.ByteArrayOutputStream(
                if (total > 0) total.toInt() else 32 * 1024
            )
            body.byteStream().use { input ->
                val buf = ByteArray(64 * 1024)
                var got = 0L
                while (true) {
                    val n = input.read(buf)
                    if (n <= 0) break
                    out.write(buf, 0, n)
                    got += n
                    runCatching { onProgress?.invoke(got, total) }
                }
            }
            out.toByteArray()
        }
    } catch (e: Exception) {
        Log.w(TAG, "download 失败: ${e.message}")
        null
    }
}
