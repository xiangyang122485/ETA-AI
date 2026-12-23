package io.github.mangi.eta.agent.overlay

import android.app.Notification
import android.os.Build

/**
 * 把一张需要用户看见的通知接到系统的 Live Update（原子岛）通道上。
 *
 * 提升判据（本机 OriginOS 现查）：声明提升意图、常驻、有标题，且样式必须是
 * ProgressStyle/MetricStyle 或完全不设样式——BigTextStyle 能拿到提升标记也不会转岛，
 * 所以这里统一换成 ProgressStyle；BigTextStyle 只留给不支持提升的系统版本。
 * 请求提升用标准 extra，因为 setRequestPromotedOngoing() 到 API 36.1 才公开；
 * 停留时长交给系统计时，进程被回收也不会留下摘不掉的常驻卡。
 */
internal fun Notification.Builder.promoteLiveUpdate(
    shortCriticalText: String,
    bigText: CharSequence? = null,
    dwellMs: Long? = null,
): Notification.Builder {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.BAKLAVA) {
        if (bigText != null) setStyle(Notification.BigTextStyle().bigText(bigText))
        return this
    }
    setStyle(Notification.ProgressStyle().setProgressIndeterminate(true))
    setOngoing(true)
    setShortCriticalText(shortCriticalText)
    dwellMs?.let(::setTimeoutAfter)
    extras.putBoolean("android.requestPromotedOngoing", true)
    return this
}
