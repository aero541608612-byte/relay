package dev.lcs.msg.crypto

import android.content.Context

/**
 * 让不依赖 Android Context 的底层组件（如 [Sealed]）也能拿到本机身份。
 * 由 Application 在启动时装配一次。
 */
object IdentityState {
    @Volatile
    private var identity: Identity? = null

    fun init(ctx: Context) {
        identity ?: synchronized(this) {
            identity ?: Identity.get(ctx).also { identity = it }
        }
    }

    fun current(): Identity =
        identity ?: error("IdentityState 未初始化")
}
