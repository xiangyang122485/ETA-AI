package io.github.mangi.eta.agent.display

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import android.os.Binder
import android.os.Bundle
import android.os.Process
import android.view.Surface
import io.github.mangi.eta.agent.device.RootAccess

/**
 * 把观看页那块 [Surface] 交给设备侧持有者。
 *
 * 为什么需要它：虚拟屏的出画面只能由**建屏那一侧**换（`setVirtualDisplaySurface` 要的是建屏时的回调
 * 令牌），而建屏的是 shell 身份起的 app_process；画面却是在 App 的 `TextureView` 上。两边跨进程，
 * 面本身是 Parcelable，缺的只是一个"可信的交付时刻"——这个 provider 就是那一刻。
 *
 * 安全口径两条，缺一不可：
 * 1. **只认 shell（uid 2000）或已授权的 root（uid 0）**。持有者只可能是这两者之一；别的一律当没听见，
 *    连令牌都不问。root 本来就有全机权限，放行它不扩大攻击面。
 * 2. **令牌**（[MirrorSurfaceBroker]）：只交出"页面此刻正在显示的那一块"，页面一关就作废。
 * 这条 provider 因此不带 `android:permission`——shell 不持有我们的签名级权限，而 uid 与令牌
 * 已经把可交付的集合收到"这一页、这一块面"。
 *
 * `ping` 是给"adb 到底能不能 call 进这个 App"留的一条只读探针（HANDOFF §九 醒后清单第 5 条）。
 */
class VirtualScreenSurfaceProvider : ContentProvider() {

    override fun onCreate(): Boolean = true

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle? {
        if (method == METHOD_PING) {
            // 探针只给 adb shell / root 用；pid/uid 也没必要向任意第三方应用暴露。
            if (!trustedCaller()) return null
            return Bundle().apply {
                putInt(KEY_PID, Process.myPid())
                putInt(KEY_UID, Process.myUid())
            }
        }
        if (method != METHOD_SURFACE) return null
        if (!trustedCaller()) return null
        val offer = MirrorSurfaceBroker.find(arg.orEmpty()) ?: return null
        return Bundle().apply {
            putParcelable(KEY_SURFACE, offer.surface)
            putInt(KEY_WIDTH, offer.width)
            putInt(KEY_HEIGHT, offer.height)
        }
    }

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?,
    ): Cursor? = null

    override fun getType(uri: Uri): String? = null

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null

    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0

    override fun update(
        uri: Uri,
        values: ContentValues?,
        selection: String?,
        selectionArgs: Array<out String>?,
    ): Int = 0

    companion object {
        /** 持有者按"App 包名 + 这个后缀"找过来，两边不用各自写死一份完整 authority。 */
        const val AUTHORITY_SUFFIX = ".hostsurface"

        const val METHOD_SURFACE = "surface"
        const val METHOD_PING = "ping"

        const val KEY_SURFACE = "surface"
        const val KEY_WIDTH = "width"
        const val KEY_HEIGHT = "height"
        const val KEY_PID = "pid"
        const val KEY_UID = "uid"

        /** 持有者只可能是 shell 或已授权的 root；`Process.SHELL_UID` 是隐藏常量，这里写同一份。 */
        private const val SHELL_UID = 2000

        /** 有 root 时持有者以 uid 0 起来；只有在用户已授权 root 的这台机器上才认它。 */
        private fun trustedCaller(): Boolean {
            val uid = Binder.getCallingUid()
            return uid == SHELL_UID || (uid == Process.ROOT_UID && RootAccess.isGranted)
        }
    }
}
