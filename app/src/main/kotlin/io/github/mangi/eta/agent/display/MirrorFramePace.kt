package io.github.mangi.eta.agent.display

/**
 * 映射屏取帧的节拍：撞上限就退，画面顺了再一步步追回去。
 *
 * 系统给无障碍截图设的最小间隔是**全局一份账**——观看页这一路（`takeScreenshot(displayId)`）和代理
 * `observe_screen` 那一路（`takeScreenshotOfWindow`）过的是同一道门。固定 150ms 连拍等于拿我们自己的
 * 观看节奏把这道门占住，代理那一张就可能撞在上限上拿不到：他丢一帧只是画面慢一点，代理丢一张截图
 * 是看不见界面，两者不等价，所以这一头让路。
 *
 * 退避只做"少要几帧"这一件事，不换路：撞上限不许退回 adb 抓屏，那条理由在
 * [VirtualScreenCapture.capture] 里写得很清楚。
 */
internal object MirrorFramePace {

    /** 手感下界：再快也只是在系统那道门外面排队。真机上这道门允许到多快，由这台机器说了算。 */
    const val BASE_INTERVAL_MS = 150L

    /**
     * 退避上界：与抓屏兜底那一档同量级。再大就不是"让路"而是"不看了"，
     * 而这个页面的全部意义是让他看得见代理正在干什么。
     */
    const val MAX_INTERVAL_MS = 1_200L

    /**
     * 要连着拿到这么多帧，才允许往下快一档。
     *
     * 2026-10-26 18:54 真机第一次跑这一页，量到的是 150ms 请求、约一半被弹回：
     * `throttled=5 taken=5 span_ms=2383`。当时"拿到一帧就立刻减半"，节拍在 150↔300 之间来回抖，
     * 每一轮抖动都稳定地扔掉一帧——所以加速必须用"连着成功"来换，不能一帧好就冲回去。
     */
    const val RECOVER_STREAK = 8

    /** 往下加速每次只挪这么多：加法加速、乘法让路，收敛到这道门真正允许的间隔附近就不再大跳。 */
    private const val RECOVER_STEP_MS = 50L

    /**
     * 下一帧等多久。
     *
     * 撞上限就翻倍（到顶为止）——那一刻系统刚说过"太快"，最便宜的应对是立刻慢下来；
     * 拿到画面先数连着成功，凑够 [RECOVER_STREAK] 才降 [RECOVER_STEP_MS]，一路退到 [BASE_INTERVAL_MS] 为止。
     *
     * [cleanStreak] 是调用方数出来的"当前这一档连着成功了几帧"，撞一次上限就得归零。
     */
    fun next(currentMs: Long, throttled: Boolean, cleanStreak: Int): Long =
        if (throttled) {
            (currentMs * 2).coerceIn(BASE_INTERVAL_MS, MAX_INTERVAL_MS)
        } else if (currentMs <= BASE_INTERVAL_MS || cleanStreak < RECOVER_STREAK) {
            currentMs.coerceIn(BASE_INTERVAL_MS, MAX_INTERVAL_MS)
        } else {
            (currentMs - RECOVER_STEP_MS).coerceAtLeast(BASE_INTERVAL_MS)
        }
}
