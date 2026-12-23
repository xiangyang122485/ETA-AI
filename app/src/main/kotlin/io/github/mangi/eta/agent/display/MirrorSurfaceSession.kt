package io.github.mangi.eta.agent.display

import android.graphics.SurfaceTexture
import android.view.Surface
import io.github.mangi.eta.core.AndroidAgentLogger

/**
 * 交给设备侧持有者的那块取景面，以及持有者来取面时对的暗号。
 *
 * 观看页和小窗共用这一份：一个进程里同一时刻只该有一块面挂出去（[MirrorSurfaceBroker] 只保存一份），
 * 谁最后登记谁生效，销毁时必须原路 [detach]，不能留一块没人认领的输出面。
 *
 * [attach] 的"同面同尺寸就跳过"不是省事：账本每 2 秒刷新一次，每次都写一条 `surface <令牌>` 命令
 * 是白占代理那条 adb 连接。失败后的重试由 [VirtualScreenCoordinator] 按设备侧回读自己安排。
 */
internal class MirrorSurfaceSession {
    var surface: Surface? = null
        private set
    var token: String? = null
        private set
    private var width = 0
    private var height = 0
    private var identity: VirtualDisplayIdentity? = null

    fun attach(texture: SurfaceTexture, width: Int, height: Int, identity: VirtualDisplayIdentity) {
        if (surface != null && this.identity == identity && this.width == width && this.height == height) return
        detach()
        texture.setDefaultBufferSize(width, height)
        val created = Surface(texture)
        val offered = MirrorSurfaceBroker.offer(created, width, height, identity)
        surface = created
        token = offered.token
        this.width = width
        this.height = height
        this.identity = identity
        AndroidAgentLogger.info("Mirror surface offered size=${width}x$height identity=$identity")
        VirtualScreenCoordinator.beginMirrorStream(offered.token, identity)
    }

    /** 先让 broker 作废这一份（provider 从此取不到这块面），再放开它，最后请持有者换回自己的空面。 */
    fun detach() {
        val held = token
        token = null
        held?.let { VirtualScreenCoordinator.endMirrorStream(it) }
        surface?.release()
        surface = null
        width = 0
        height = 0
        identity = null
    }
}
