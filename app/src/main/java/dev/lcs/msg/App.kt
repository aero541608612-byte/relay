package dev.lcs.msg

import android.app.Application
import dev.lcs.msg.crypto.Identity
import dev.lcs.msg.crypto.IdentityState
import kotlin.concurrent.thread

class App : Application() {
    override fun onCreate() {
        super.onCreate()
        // 首启即生成身份密钥（Keystore 内），避免首次进界面时才卡顿
        thread(name = "id-init", isDaemon = true) {
            runCatching {
                IdentityState.init(this)
                Identity.get(this)
                // 这时还没有 UI，直接读库把实例地址装进内存配置
                runCatching {
                    val r = dev.lcs.msg.data.Repo.get(this)
                    r.loadServerConfig()
                }
            }
        }
    }
}
