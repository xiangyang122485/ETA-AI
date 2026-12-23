package io.github.mangi.eta.agent.display

import android.view.Surface
import java.security.SecureRandom

/**
 * 观看页交给设备侧持有者的那块取景面。
 *
 * 持有者（shell 身份的 app_process）要把虚拟屏的出画面换成这一页的 `TextureView` 面，才能不经过
 * 截屏门、也不经过编码就拿到 60 帧级的画面（参考版 `base(1).apk` 走的就是这条路）。面和令牌的对应
 * 关系放在这里，provider 只负责在**持有者带着令牌来问**的时候把它交出去。
 *
 * 令牌每次进页重新生成、离页即作废：provider 必须是 exported 的（shell 身份才 call 得进来），
 * 它能拿走的唯一东西就是"页面此刻正在显示的那块面"，而这块面在页面关掉之后没有任何意义。
 * 调用方还必须是 shell（见 [VirtualScreenSurfaceProvider]），两道锁一起用。
 */
internal object MirrorSurfaceBroker {

    internal data class Offer(
        val token: String,
        val surface: Surface,
        val width: Int,
        val height: Int,
        val identity: VirtualDisplayIdentity,
    )

    private val random = SecureRandom()
    private val lock = Any()
    private var offer: Offer? = null

    /**
     * 登记一块新面。同一块面重复登记沿用原令牌：推流失败重试时换的只是"什么时候再问一次"，
     * 不该让持有者那边认的令牌跟着变。
     */
    fun offer(
        surface: Surface,
        width: Int,
        height: Int,
        identity: VirtualDisplayIdentity,
    ): Offer = synchronized(lock) {
        offer?.takeIf {
            it.surface === surface && it.width == width && it.height == height && it.identity == identity
        } ?: Offer(newToken(), surface, width, height, identity).also { offer = it }
    }

    /** provider 用：令牌对不上就是"外面来的客人"，一个字都不给。 */
    fun find(token: String): Offer? = synchronized(lock) { offer?.takeIf { it.token == token } }

    /** 当前这一份（不看令牌），给"还要不要重试"这类判断用。 */
    fun current(): Offer? = synchronized(lock) { offer }

    /**
     * 只作废自己那一条：转屏/重建时新旧两代页面会交叠，晚到的那一次清理不许把新的抹掉。
     * 返回 true = 这一条确实是当前那份，调用方才该去通知持有者"收回画面"。
     */
    fun clear(token: String): Boolean = synchronized(lock) {
        if (offer?.token != token) return false
        offer = null
        true
    }

    private fun newToken(): String {
        val bytes = ByteArray(16)
        random.nextBytes(bytes)
        return bytes.joinToString("") { "%02x".format(it) }
    }
}
