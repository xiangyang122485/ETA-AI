package io.github.mangi.eta.ui.navigation

import android.app.Application
import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.BroadcastFrameClock
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Recomposer
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.unit.dp
import java.time.Duration
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import top.yukonga.miuix.kmp.nav.core.NavDisplay
import top.yukonga.miuix.kmp.nav.core.navBackStackOf
import top.yukonga.miuix.kmp.nav.transition.NavSwipeDirection

/**
 * 物理触摸（MotionEvent）层面的导航回归。
 *
 * 边界：这套手写 Robolectric 夹具驱动不了 Compose 的动画帧时钟，程序化滑入在这里会直接
 * 吸附到终点（逐帧诊断证实 homeLeft/settings.left 恒为 0），离机无法复现“滑入进行中”或
 * “导航后立即”的触点仲裁（新页面需 >2 帧才布局，时序不受本夹具控制）。真正的“动画中/
 * 导航后立即首击被吞”需要官方 Compose 测试时钟（ui-test-junit4，本机缓存没有）或真机取证。
 * 这里只覆盖夹具能诚实判定的一条：静止页一次物理点击即导航。
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [36])
@LooperMode(LooperMode.Mode.PAUSED)
class AgentNavigationTouchTest {
    private var frameClock: BroadcastFrameClock? = null

    @Test
    fun settledPagesNavigateWithOnePhysicalTap() = withNavigation { activity, navigator, buttons, clicks ->
        tap(activity, buttons.getValue(AppRoute.Home).boundsInWindow().center)
        assertEquals(listOf(AppRoute.Home), clicks)
        advance(activity, 650)
        assertEquals(AppRoute.Settings, navigator.current())
        // 全量跑时这一页偶尔在 650 ms 内还没布局出来（挑依赖 navigationevent 1.2.0 的帧时序），
        // 隔离跑不复现；点按本身不依赖等待，改成等它出现再点。
        settle(activity, buttons, AppRoute.Settings)
        tap(activity, buttons.getValue(AppRoute.Settings).boundsInWindow().center)
        assertEquals(listOf(AppRoute.Home, AppRoute.Settings), clicks)
        advance(activity, 650)
        assertEquals(AppRoute.AppearanceSettings, navigator.current())
    }

    private fun settle(activity: ComponentActivity, buttons: Map<AppRoute, LayoutCoordinates>, route: AppRoute) {
        // 过渡层的帧时序在整包跑时会更挤：每帧显式 requestLayout 并给足 10 秒虚拟时间。
        repeat(600) {
            if (route in buttons) return
            activity.window.decorView.requestLayout()
            advance(activity, 16)
        }
        error("$route 页 2 秒内没有布局出来，已拿到的是 ${buttons.keys}")
    }

    private fun withNavigation(
        block: (ComponentActivity, AgentNavigator, Map<AppRoute, LayoutCoordinates>, List<AppRoute>) -> Unit,
    ) {
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup().visible()
        val activity = controller.get()
        val navigator = AgentNavigator(navBackStackOf(AppRoute.Home))
        val buttons = mutableMapOf<AppRoute, LayoutCoordinates>()
        val clicks = mutableListOf<AppRoute>()
        // 自建 Recomposer + BroadcastFrameClock：过渡动画逐帧推进，不依赖系统帧时钟
        // （整包运行时它可能已被其它测试占用，新页面会永远不布局）。
        val clock = BroadcastFrameClock()
        frameClock = clock
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate + clock)
        val recomposer = Recomposer(scope.coroutineContext)
        try {
            scope.launch { recomposer.runRecomposeAndApplyChanges() }
            val view = ComposeView(activity)
            view.setParentCompositionContext(recomposer)
            view.setContent {
                NavDisplay(backStack = navigator.backStack, onBack = { navigator.pop() }) {
                    entry<AppRoute.Home>(swipeDismiss = NavSwipeDirection.LeftToRight) {
                        PageButton(AppRoute.Home, buttons) {
                            clicks += AppRoute.Home
                            navigator.push(AppRoute.Settings)
                        }
                    }
                    entry<AppRoute.Settings>(swipeDismiss = NavSwipeDirection.LeftToRight) {
                        PageButton(AppRoute.Settings, buttons) {
                            clicks += AppRoute.Settings
                            navigator.push(AppRoute.AppearanceSettings)
                        }
                    }
                    entry<AppRoute.AppearanceSettings>(swipeDismiss = NavSwipeDirection.LeftToRight) {
                        Box(Modifier.fillMaxSize().background(Color.White))
                    }
                }
            }
            activity.setContentView(view)
            advance(activity, 100)
            block(activity, navigator, buttons, clicks)
        } finally {
            frameClock = null
            recomposer.cancel()
            scope.cancel()
            controller.pause().stop().destroy()
        }
    }

    @Composable
    private fun PageButton(
        route: AppRoute,
        buttons: MutableMap<AppRoute, LayoutCoordinates>,
        onClick: () -> Unit,
    ) {
        Box(Modifier.fillMaxSize().background(Color.White).padding(top = 100.dp)) {
            Box(
                Modifier.fillMaxWidth().height(64.dp)
                    .onGloballyPositioned { buttons[route] = it }
                    .background(Color.Gray)
                    .clickable(onClick = onClick),
            )
        }
    }

    private fun advance(activity: ComponentActivity, millis: Long) {
        val looper = shadowOf(Looper.getMainLooper())
        looper.idle()
        repeat(((millis + 15) / 16).toInt()) {
            Snapshot.sendApplyNotifications()
            looper.idle()
            // 帧时钟由测试显式推进，避免整包运行时受系统 Choreographer 状态影响。
            frameClock?.sendFrame(SystemClock.uptimeMillis() * 1_000_000L)
            val decor = activity.window.decorView
            decor.measure(
                View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(2400, View.MeasureSpec.EXACTLY),
            )
            decor.layout(0, 0, 1080, 2400)
            looper.idleFor(Duration.ofMillis(16))
        }
    }

    private fun tap(activity: ComponentActivity, point: Offset) {
        val downTime = SystemClock.uptimeMillis()
        dispatch(activity, MotionEvent.ACTION_DOWN, point, downTime)
        advance(activity, 16)
        dispatch(activity, MotionEvent.ACTION_UP, point, downTime)
        advance(activity, 16)
    }

    private fun dispatch(activity: ComponentActivity, action: Int, point: Offset, downTime: Long) {
        val event = MotionEvent.obtain(downTime, SystemClock.uptimeMillis(), action, point.x, point.y, 0)
        try {
            activity.dispatchTouchEvent(event)
        } finally {
            event.recycle()
        }
    }
}
