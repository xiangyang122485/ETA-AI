package io.github.mangi.eta.ui.components.chat

import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Test
import top.yukonga.miuix.kmp.basic.PopupPositionProvider

class InputPopupPositionProviderTest {
    @Test
    fun calculatePosition_alignsToWindowEndAboveInputContainer() {
        val result = InputPopupPositionProvider(
            inputContainerTopPx = 1_800,
            windowHorizontalInsetPx = 40,
        ).calculatePosition(
            anchorBounds = IntRect(left = 400, top = 1_850, right = 500, bottom = 1_900),
            windowBounds = IntRect(left = 0, top = 72, right = 1_080, bottom = 2_200),
            layoutDirection = LayoutDirection.Ltr,
            popupContentSize = IntSize(width = 300, height = 600),
            popupMargin = IntRect(left = 0, top = 24, right = 0, bottom = 24),
            alignment = PopupPositionProvider.Align.TopEnd,
        )

        assertEquals(740, result.x)
        assertEquals(1_176, result.y)
    }

    @Test
    fun calculatePosition_clampsToSafeWindowBounds() {
        val result = InputPopupPositionProvider(inputContainerTopPx = 300).calculatePosition(
            anchorBounds = IntRect(left = 80, top = 320, right = 160, bottom = 360),
            windowBounds = IntRect(left = 24, top = 72, right = 1_056, bottom = 2_200),
            layoutDirection = LayoutDirection.Ltr,
            popupContentSize = IntSize(width = 400, height = 500),
            popupMargin = IntRect(left = 0, top = 24, right = 0, bottom = 24),
            alignment = PopupPositionProvider.Align.TopEnd,
        )

        assertEquals(24, result.x)
        assertEquals(96, result.y)
    }

    @Test
    fun calculateInputBarPopupLayout_placesPanelBottomOnInputContainerBottom() {
        val density = 3f
        val layout = calculateInputBarPopupLayout(
            inputContainerTopPx = 2_700f,
            inputContainerBottomPx = 2_910f,
            anchorTopPx = 2_820f,
            anchorBottomPx = 2_910f,
            measuredHeightPx = 600f,
            statusBarTopPx = 120f,
            windowBottomPx = 3_000f,
            safeMarginPx = 36f,
            marginPx = 24f,
            density = density,
        )

        // 目标底边 = 输入容器底边 2910；gap = 2910 - 2820 = 90px = 30dp
        assertEquals(30.dp, layout.gap)
        val computedBottom = 2_820f + layout.gap.value * density
        assertEquals(2_910f, computedBottom, 0.01f)
        assertEquals(416.dp, layout.maxHeight)
    }

    @Test
    fun calculateInputBarPopupLayout_followsInputContainerWhenKeyboardOpen() {
        val density = 3f
        val anchorTop = 1_620f
        val measuredHeight = 600f
        val layout = calculateInputBarPopupLayout(
            inputContainerTopPx = 1_500f,
            inputContainerBottomPx = 1_710f,
            anchorTopPx = anchorTop,
            anchorBottomPx = 1_710f,
            measuredHeightPx = measuredHeight,
            statusBarTopPx = 120f,
            windowBottomPx = 3_000f,
            safeMarginPx = 36f,
            marginPx = 24f,
            density = density,
        )

        // 开键盘时目标底边跟随输入容器底边 1710，面板从 1710 向上展开到 1110
        assertEquals(30.dp, layout.gap)
        val computedTop = anchorTop + layout.gap.value * density - measuredHeight
        assertEquals(1_110f, computedTop, 0.01f)
        assertEquals(1_710f, computedTop + measuredHeight, 0.01f)
    }
}
