package io.github.mangi.eta.ui.components.chat

/** 用户多图消息在气泡内采用的拼贴样式。 */
internal enum class UserImageCollageStyle {
    Pair,
    Triptych,
    Grid,
}

/**
 * 多图消息的纯布局计划，便于在无 Compose 环境下测试边界。
 *
 * - 2 张：并排双图；
 * - 3 张：左侧大图 + 右侧上下两小图；
 * - 4 张及以上：2×2 拼贴，仅展示前 4 张，余量显示在右下角角标中。
 */
internal data class UserImageCollagePlan(
    val style: UserImageCollageStyle,
    val visibleCount: Int,
    val columns: Int,
    val rows: Int,
    val hiddenCount: Int,
)

internal fun planUserImageCollage(count: Int): UserImageCollagePlan {
    require(count >= 2) { "collage requires at least 2 images" }
    return when (count) {
        2 -> UserImageCollagePlan(
            style = UserImageCollageStyle.Pair,
            visibleCount = 2,
            columns = 2,
            rows = 1,
            hiddenCount = 0,
        )
        3 -> UserImageCollagePlan(
            style = UserImageCollageStyle.Triptych,
            visibleCount = 3,
            columns = 2,
            rows = 2,
            hiddenCount = 0,
        )
        else -> UserImageCollagePlan(
            style = UserImageCollageStyle.Grid,
            visibleCount = 4,
            columns = 2,
            rows = 2,
            hiddenCount = (count - 4).coerceAtLeast(0),
        )
    }
}
