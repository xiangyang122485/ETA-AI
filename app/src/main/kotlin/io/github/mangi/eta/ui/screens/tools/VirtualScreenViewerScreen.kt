package io.github.mangi.eta.ui.screens.tools

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Outline
import android.graphics.SurfaceTexture
import android.os.SystemClock
import android.view.Display
import android.view.TextureView
import android.view.View
import android.view.ViewOutlineProvider
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.Send
import androidx.compose.material.icons.outlined.Block
import androidx.compose.material.icons.outlined.Keyboard
import androidx.compose.material.icons.outlined.TouchApp
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import io.github.mangi.eta.R
import io.github.mangi.eta.agent.display.AdbDisplayState
import io.github.mangi.eta.agent.display.MirrorActionActor
import io.github.mangi.eta.agent.display.MirrorActionEntry
import io.github.mangi.eta.agent.display.MirrorActionLog
import io.github.mangi.eta.agent.display.MirrorFramePace
import io.github.mangi.eta.agent.display.MirrorNav
import io.github.mangi.eta.agent.display.MirrorNavController
import io.github.mangi.eta.agent.display.MirrorScreenTarget
import io.github.mangi.eta.agent.display.MirrorStreamState
import io.github.mangi.eta.agent.display.MirrorSurfaceSession
import io.github.mangi.eta.agent.display.MirrorTextController
import io.github.mangi.eta.agent.display.MirrorTouchController
import io.github.mangi.eta.agent.display.MirrorViewPicture
import io.github.mangi.eta.agent.display.MirrorViewerStatus
import io.github.mangi.eta.agent.display.MirrorViewerStatusOf
import io.github.mangi.eta.agent.display.VirtualDisplayIdentity
import io.github.mangi.eta.agent.display.VirtualScreenCapture
import io.github.mangi.eta.agent.display.VirtualScreenCoordinator
import io.github.mangi.eta.agent.overlay.toolDisplayName
import io.github.mangi.eta.core.AndroidAgentLogger
import io.github.mangi.eta.ui.components.EtaTextButton
import io.github.mangi.eta.ui.components.PageScaffold
import io.github.mangi.eta.ui.components.StatusError
import io.github.mangi.eta.ui.components.StatusIdle
import io.github.mangi.eta.ui.components.StatusRunning
import io.github.mangi.eta.ui.components.StatusSuccess
import io.github.mangi.eta.ui.layout.horizontalCutoutPadding
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.DropdownEntry
import top.yukonga.miuix.kmp.basic.DropdownItem
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.IconButton
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextField
import top.yukonga.miuix.kmp.menu.OverlayIconDropdownMenu
import top.yukonga.miuix.kmp.overlay.OverlayBottomSheet
import top.yukonga.miuix.kmp.theme.MiuixTheme

/**
 * 代理那块屏的实时画面。
 *
 * 存在的理由很具体：代理在虚拟屏上干活时，光效、悬浮球、点击涟漪和结果卡片都落在那块屏上，
 * 用户在自己的主屏上一样都看不见——没有这一页，整轮运行就是"听着响、看不见"。
 *
 * 画面优先由无障碍按屏号截屏（不占 adb、不 fork，节拍从 150ms 起，撞系统那道全局截图上限就退让，
 * 见 [MirrorFramePace]）；它给不出画面才退回 `screencap -d` 那条抓屏命令，而这条连接代理的动作也要用，
 * 所以那一头故意放慢节拍。
 * 这一页要回答的是"它现在在干什么"，不是逐帧回放。撞上限没排上的那一帧**留着上一张**并在下面说一句：
 * 每掉一帧就把画面换成提示，用户看到的就是闪烁（18:54 真机第一次跑就是这样）。
 * 只有"这块屏没了/屏号换了"才清空画面——继续贴一块已经不存在的屏的旧帧才是骗人。
 *
 * 版面照参考版（`base(1).apk` 的 `VirtualScreenViewerActivity`）改过一次（他 2026-10-26 19:45 要求"跟着它做"）：
 * 画面不再是一个固定比例的小取景框，而是吃掉顶栏与状态行之外的全部剩余高度，图按 `ContentScale.Fit`
 * 居中留边；能动的开关挪到顶栏；状态从"一整组卡片文字"收成一颗胶囊加一行细节。
 * 这样整页不滚动——他要上下滑才能看到状态行、而那一起步又被当成滑动注进虚拟屏的死结就没了
 * （19:09 他的原话：画面太大、滑不动、看不到全貌）。
 *
 * 画面是可以直接操作的：点、长按、划都按屏号送回**这一帧拍自的那块屏**（见 [MirrorTouchController]），
 * 任务栈一步都不动——所以代理不会被中断，用户也不用等应用重建。
 * 不想碰的时候顶栏那颗图标切到「仅查看」，手势检测器整个不挂上去。
 */
@Composable
internal fun VirtualScreenViewerScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    val display by VirtualScreenCoordinator.displayState.collectAsState()
    val settings by VirtualScreenCoordinator.settingsState.collectAsState()
    // 胶囊小窗模式：这一页一帧都不显示，画面只出现在点开胶囊后的后台画布。
    val capsuleMode = settings.usesCapsuleWindow
    val latestCapsuleMode by rememberUpdatedState(capsuleMode)
    val touchEnabled by VirtualScreenCoordinator.mirrorTouchState.collectAsState()
    val stream by VirtualScreenCoordinator.mirrorStreamState.collectAsState()
    val streamLive = stream == MirrorStreamState.LIVE && !capsuleMode
    var frame by remember { mutableStateOf<VirtualScreenCapture.Frame?>(null) }
    var transientMiss by remember { mutableStateOf<String?>(null) }
    // 这块屏上现在有没有它自己的 App；null = 这一眼判不出来（没有无障碍）。
    // 它是"挂不挂面"和"贴不贴画面"的总开关：2026-10-27 12:39 那一屏递归就是空屏时面还挂着、
    // 画面还在贴——屏里最后一个 App 走后，系统把整块主屏合成到这块屏上，而这一页正长在主屏上。
    var contentPresent by remember { mutableStateOf<Boolean?>(null) }
    var nowEpochMs by remember { mutableLongStateOf(System.currentTimeMillis()) }
    var boxSize by remember { mutableStateOf(IntSize.Zero) }
    var showActionLog by remember { mutableStateOf(false) }
    var showInputPanel by remember { mutableStateOf(false) }
    var draftText by remember { mutableStateOf("") }
    // 这一页交给设备侧的那块面：视图重建/离页时要原路收回，不能留一块没人认领的输出面。
    val surfaceSession = remember { MirrorSurfaceSession() }

    // 这一页在不在前台。不在前台时两件事同时停下来：面交回设备侧（不再往一块看不见的面上推
    // 60 帧），取帧与窗口轮询整条停掉（那道人人都要过的截图门这时全让给代理）。
    // 回来时面自己重新挂上——账本里的屏、画面、操作记录都不受影响。
    val lifecycleOwner = LocalLifecycleOwner.current
    var pageResumed by remember {
        mutableStateOf(lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED))
    }
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> {
                    pageResumed = true
                    AndroidAgentLogger.info("Mirror viewer resumed")
                }
                Lifecycle.Event.ON_PAUSE -> {
                    pageResumed = false
                    // 交回之前先记一笔"当时挂着没有"：没挂过也走 detach（幂等），但日志只照实说。
                    val wasAttached = surfaceSession.token != null
                    surfaceSession.detach()
                    AndroidAgentLogger.info("Mirror viewer paused surface_attached=$wasAttached")
                }
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    // 在页登记：映射屏这一档不搬任务，降载那套"等他看完再关屏"不会启动，靠这一对登记把
    // 「用完即弃」的收尾关屏推迟到他离开这一页（见 VirtualScreenCoordinator.openMirrorViewer）。
    DisposableEffect(Unit) {
        VirtualScreenCoordinator.openMirrorViewer()
        onDispose {
            // 两种收尾都要能兜住：视图先销毁（onSurfaceTextureDestroyed）或页面先走，顺序不保证。
            // detach 自己幂等：已经交回去的那一次什么都不做。
            surfaceSession.detach()
            VirtualScreenCoordinator.closeMirrorViewer()
        }
    }

    // 状态胶囊和那两颗菜单项判的是"心跳离此刻多久"（窗口 8 秒），可账本原本只有看门狗每 15 秒读一次、
    // 没有轮次在跑时更是干脆不读——于是活着的持有者会被判成「持有者失联」（他 22:30 撞到的那一条）。
    // 谁在看谁保鲜：节拍对齐设备侧写账本的 2 秒，页面一关就一条都不发。
    LaunchedEffect(Unit) {
        while (true) {
            VirtualScreenCoordinator.refreshForViewer()
            delay(LEDGER_REFRESH_MS)
        }
    }

    // 状态胶囊只判"账本时间戳离现在多久"（窗口 8 秒），秒级刷新就够。这件事以前挂在取帧循环里，
    // 推流时也 250ms 一拍地改状态——页面跟着重组，一秒四次，而画面一个字都没变。
    LaunchedEffect(Unit) {
        while (true) {
            if (pageResumed) nowEpochMs = System.currentTimeMillis()
            delay(STATUS_TICK_MS)
        }
    }

    LaunchedEffect(Unit) {
        val retiring = ArrayDeque<RetiredFrame>()
        var paceMs = MirrorFramePace.BASE_INTERVAL_MS
        var cleanStreak = 0
        var observedIdentity: VirtualDisplayIdentity? = null
        // 空屏收尾只有这一份：把画面换成"这块屏上没有 App"，旧帧照老规矩等安全回收。
        fun clearForEmpty(displayId: Int, identity: VirtualDisplayIdentity?) {
            val previous = frame
            transientMiss = null
            frame = VirtualScreenCapture.Frame(
                displayId,
                null,
                VirtualScreenCapture.ERROR_EMPTY,
                identity = identity,
            )
            previous?.bitmap?.let { retiring.addLast(RetiredFrame(it, SystemClock.elapsedRealtime())) }
            recycleSettledFrames(retiring)
        }
        // 包名是"回到应用主页"要用的那份记忆：只记在当前账本那块屏名下，换屏/换一代持有者就作废
        // （屏号会被系统复用，只按号记会让新屏继承上一世的 App）。
        fun rememberAppPackage(displayId: Int, packageName: String?) {
            if (packageName.isNullOrBlank()) return
            val ledger = VirtualScreenCoordinator.displayState.value ?: return
            if (ledger.displayId != displayId) return
            VirtualScreenCoordinator.noteContentPackage(displayId, ledger.pid, packageName)
        }
        while (true) {
            // 胶囊小窗模式：画面已经交给后台画布，这一页不取帧也不挂面——
            // 两边同时跑会抢同一道全局截图门和同一块推流面。
            if (latestCapsuleMode) {
                delay(PAUSED_POLL_MS)
                continue
            }
            // 不在前台：一帧都不取、窗口也不问。截图门是全局一份账，页面看不见的时候没理由占它；
            // 面也已经在 ON_PAUSE 交回设备侧了，这里只剩"等回来"。
            if (!pageResumed) {
                delay(PAUSED_POLL_MS)
                continue
            }
            // 画面只认账本屏号：设备上若有别的 eta-vd 屏（探针/残留），按名字挑第一块会镜像错屏。
            val ledgerState = VirtualScreenCoordinator.displayState.value
            val ledgerIdentity = VirtualScreenCoordinator.identityFor(ledgerState)
            if (ledgerIdentity != observedIdentity) {
                observedIdentity = ledgerIdentity
                contentPresent = null
                transientMiss = null
                surfaceSession.detach()
                frame?.bitmap?.let { retiring.addLast(RetiredFrame(it, SystemClock.elapsedRealtime())) }
                recycleSettledFrames(retiring)
                frame = VirtualScreenCapture.Frame(
                    ledgerState?.displayId ?: Display.DEFAULT_DISPLAY,
                    null,
                    VirtualScreenCapture.ERROR_NO_DISPLAY,
                    identity = ledgerIdentity,
                )
            }
            val ledgerDisplayId = ledgerState?.displayId
            // 画面已经由设备侧直接合成到这一页的面上：取帧这条路整条停掉——不只是省一点开销，
            // 系统那道截图门是全局一份账，停掉这一头就是把门完整让给代理。
            // 只有 LIVE 才停；ATTACHING/FAILED 一律继续走下面这条"慢但有"的路。
            if (VirtualScreenCoordinator.mirrorStreamState.value == MirrorStreamState.LIVE) {
                // 推流在走也要问一句"这块屏上还有没有 App"：屏里最后一个 App 一走，系统就会把整块
                // 主屏合成到这一页的面上，而这一页正长在主屏上——照下去就是一层套一层（12:39 那一屏，
                // 两张截图里里外外的时钟都是同一秒）。认出来就立刻把面交回去，退回"逐帧 + 空态"。
                when (
                    val content = withContext(Dispatchers.IO) {
                        VirtualScreenCapture.contentState(
                            context,
                            ledgerDisplayId,
                            ledgerIdentity,
                        )
                    }
                ) {
                    is VirtualScreenCapture.ContentState.Present -> {
                        val identityNow = VirtualScreenCoordinator.identityFor(VirtualScreenCoordinator.displayState.value)
                        if (content.identity == null || content.identity != identityNow) continue
                        contentPresent = true
                        // 推流这一档拿不到帧，屏里是哪个 App 只能靠这一眼问出来。
                        rememberAppPackage(content.displayId, content.packageName)
                    }
                    is VirtualScreenCapture.ContentState.Absent -> {
                        // 异步查询回来时可能已经换了一代持有者：旧一代的 Absent 不许收掉新一面。
                        val stateNow = VirtualScreenCoordinator.displayState.value
                        val identityNow = VirtualScreenCoordinator.identityFor(stateNow)
                        if (content.identity == null || content.identity != identityNow) continue
                        val displayIdNow = stateNow?.displayId ?: -1
                        contentPresent = false
                        surfaceSession.detach()
                        clearForEmpty(displayIdNow, identityNow)
                        AndroidAgentLogger.info(
                            "Mirror viewer empty: no app window on display=$displayIdNow; surface released",
                        )
                    }
                    // 判不出来（无障碍掉了）：未知不等于有 App，立刻收面，避免空屏把主屏递归合成进来。
                    VirtualScreenCapture.ContentState.Unknown -> {
                        contentPresent = null
                        surfaceSession.detach()
                    }
                }
                delay(STREAM_CONTENT_POLL_MS)
                continue
            }
            val captured = withContext(Dispatchers.IO) {
                VirtualScreenCapture.capture(
                    context,
                    ledgerDisplayId,
                    expectedIdentity = ledgerIdentity,
                )
            }
            val identityAfterCapture = VirtualScreenCoordinator.identityFor(VirtualScreenCoordinator.displayState.value)
            if (captured.identity != identityAfterCapture) {
                captured.bitmap?.takeUnless { it.isRecycled }?.recycle()
                continue
            }
            // 包名跟着帧走：窗口在但画面被限流时它照样有值，这一份记忆不该跟着一起掉。
            rememberAppPackage(captured.displayId, captured.appPackage)
            // 这一帧顺带回答"屏里还有没有 App"：有图就是有，EMPTY 就是没有；限流、没屏这些原因
            // 都不改结论——它们说的是"这一帧没拿到"，不是"屏里没东西"。
            when {
                captured.bitmap != null -> contentPresent = true
                captured.error == VirtualScreenCapture.ERROR_EMPTY -> {
                    contentPresent = false
                    // 面要是还挂着也收回来：空屏挂着面，就是让主屏往这一页里流。
                    surfaceSession.detach()
                }
                captured.error == VirtualScreenCapture.ERROR_NO_DISPLAY -> contentPresent = null
                captured.error == VirtualScreenCapture.ERROR_NO_ACCESSIBILITY -> {
                    contentPresent = null
                    surfaceSession.detach()
                }
            }
            val previous = frame
            // 没排上的那一帧**不许把画面抽掉**：真机第一次跑这一页量到的是十次里五次被限流
            // （18:54，`throttled=5 taken=5`），旧写法每次都换成一句提示，用户看到的就是 2–3Hz 的闪烁。
            // 留着上一张不是骗人——屏还在、就是这一帧没排上；只有"这块屏没了"才清空，
            // 继续贴一块已经不存在的屏的旧帧才是假画面。屏号换了同样要清空。
            // 空屏同样要清空：屏里的 App 走了，那张旧帧上的界面已经不在屏上了。
            val holdLast = captured.bitmap == null && previous?.bitmap != null &&
                captured.displayId == previous.displayId &&
                captured.identity == previous.identity &&
                captured.error != VirtualScreenCapture.ERROR_NO_DISPLAY &&
                captured.error != VirtualScreenCapture.ERROR_EMPTY
            // 空屏每 250ms 重新确认一次；同一块屏、一样是空的，就不再写一次状态。
            // 写这一下会让整页跟着重组，而画面没有任何变化。
            val sameEmpty = repeatedEmptyFrame(previous, captured)
            if (sameEmpty) {
                transientMiss = null
            } else if (holdLast) {
                transientMiss = captured.error
            } else {
                transientMiss = null
                frame = captured
                // 旧帧先记时刻再等回收：刚被取代的那一张可能还在 Compose 的渲染队列里，
                // 回收正在画的位图是直接崩溃（"trying to use a recycled bitmap"），而这页面对用户不该有崩溃的机会。
                previous?.bitmap?.let { retiring.addLast(RetiredFrame(it, SystemClock.elapsedRealtime())) }
                recycleSettledFrames(retiring)
            }
            // 空屏时按自己这一档问：屏里一有 App 就要立刻把面挂回去，不该等取帧那套慢慢退让的节拍。
            if (captured.error == VirtualScreenCapture.ERROR_EMPTY) {
                paceMs = MirrorFramePace.BASE_INTERVAL_MS
                cleanStreak = 0
                delay(STREAM_CONTENT_POLL_MS)
                continue
            }
            // 节拍跟着实际那条路走：无障碍截屏不占 adb，可以追到 150ms；抓屏兜底那一头必须慢，
            // 一次 fork 一条命令，跟代理抢同一条连接。
            // 无障碍那一头还要跟着系统那道全局截图门退让——代理 observe_screen 过的是同一道门，
            // 掉一帧只是画面慢一点，代理丢一张截图是看不见界面。
            val throttled = captured.error == VirtualScreenCapture.ERROR_THROTTLED
            val nextPace = if (captured.source == VirtualScreenCapture.SOURCE_ACCESSIBILITY) {
                cleanStreak = if (throttled) 0 else cleanStreak + 1
                MirrorFramePace.next(paceMs, throttled = throttled, cleanStreak = cleanStreak)
            } else {
                cleanStreak = 0
                MirrorFramePace.BASE_INTERVAL_MS
            }
            // 只在"让路"和"追到底"这两端记一行：中间那几档一级级往回追是常态，
            // 每档都记一次的话，看画面这三分钟能刷出六百行，把别的日志全淹了（19:07 实测）。
            if (nextPace > paceMs || (nextPace == MirrorFramePace.BASE_INTERVAL_MS && paceMs > nextPace)) {
                AndroidAgentLogger.info("Mirror viewer pace=${paceMs}ms -> ${nextPace}ms")
            }
            paceMs = nextPace
            delay(
                if (captured.source == VirtualScreenCapture.SOURCE_ACCESSIBILITY) {
                    paceMs
                } else {
                    SCREENCAP_FRAME_INTERVAL_MS
                },
            )
        }
    }

    val scope = rememberCoroutineScope()
    // 触点按哪块屏、哪个尺寸换算：推流在走时画面来自那块面，尺寸是账本里这块屏声明的宽高；
    // 否则来自最新一帧位图。两种来源都带着"这幅画面拍自哪块屏"，屏号一对不上就一笔都不派发
    // （见 [MirrorTouchController]）——推流这一档没有位图，但"不许点错屏"这条一步都不松。
    val currentFrame = frame
    val currentIdentity = display?.let { VirtualScreenCoordinator.identityFor(it) }
    // 空屏时一帧都不贴、一笔都不派发：屏里没有 App，任何画面和触点都落不到东西上。
    val empty = contentPresent == false
    val picture = when {
        empty -> null

        streamLive && display != null && display!!.width > 0 && display!!.height > 0 ->
            MirrorViewPicture(display!!.displayId, display!!.width, display!!.height, currentIdentity)

        else -> currentFrame?.bitmap?.let {
            MirrorViewPicture(currentFrame.displayId, it.width, it.height, currentFrame.identity)
        }
    }
    val hasPicture = !empty && (currentFrame?.bitmap != null || streamLive)
    // pointerInput 的那段 lambda 只在 touchEnabled 变化时重启，直接读 `picture` 会一直用第一次组合时的那一份。
    // 画面从逐帧截图切到推流时（或者反过来），送到手里的还是旧尺寸，触点就会整体偏一截。
    val latestPicture by rememberUpdatedState(picture)
    // 拖动中离开这一页时，那条指针协程是被直接取消的，`onDragCancel` 不一定会来。
    // 手里这一条必须在这里兜住：补一个抬手，不能把"手指按住"永远留在那块屏上。
    val activeDrag = remember { java.util.concurrent.atomic.AtomicReference<MirrorTouchController.Drag?>(null) }
    DisposableEffect(Unit) {
        onDispose { activeDrag.getAndSet(null)?.cancel() }
    }
    val inject = { x: Float, y: Float, holdMs: Long ->
        scope.launch {
            MirrorTouchController.tap(
                context = context,
                picture = latestPicture,
                box = MirrorTouchController.Box(boxSize.width.toFloat(), boxSize.height.toFloat()),
                touchX = x,
                touchY = y,
                holdMs = holdMs,
                // 长按与点击是同一条派发，只是按住多久；记录里要分开写，不然他看不出自己按长了。
                action = if (holdMs >= LONG_PRESS_HOLD_MS) "long_press" else "tap",
            )
        }
    }
    // 取景框就是"剩余空间"整块：图在里面居中留边，落在黑边上的那一下由 MirrorTouchMapping
    // 判成画面外、安静不送（不夹到边缘——那会点到用户根本没想点的控件）。
    val status = MirrorViewerStatusOf.of(display, nowEpochMs, hasPicture, empty)
    // 取景框的比例：优先这块屏自己声明的宽高（账本 720×1600），没有账本才退回用第一帧的比例。
    // 不许跟着"这一帧多大"走——帧会随状态栏/输入法在不在差几个像素，那就是他看到的抖动。
    val frameRatio = display?.let { if (it.width > 0 && it.height > 0) it.width.toFloat() / it.height else null }
        ?: frame?.bitmap?.let { it.width.toFloat() / it.height }
        ?: FALLBACK_FRAME_RATIO
    // 「操作记录」按"号 + 持有者 pid"筛：号会被复用，只比号的话上一世那几条会原样出现在新屏的列表里。
    // 这里读账本不做心跳是否过期的判断——持有者刚失联时，他更需要的正是"它死之前都干了什么"。
    val actionLogTarget = display
        ?.takeIf { it.isHolding && it.displayId >= 0 }
        ?.let { MirrorScreenTarget(it.displayId, it.pid) }
    // 顶栏菜单里的两个动作只认账本上这块屏，而且当场复核心跳：号一旦落到 0（主屏）就整项不可点。
    // 为什么不复用画面那一帧的屏号——导航不需要坐标，用户可能在画面还没到的时候就要按"返回"救场。
    // 降载（park）那一档也不给：App 那时已经被搬到主屏，带屏号的命令落不到它身上，
    // 菜单要是照常可点，按下去只会记一条失败——不如照实灰着（和 MirrorNavController 的判据一致）。
    val navDisplay = display
        ?.takeIf {
            it.isHolding && it.displayId > 0 && it.isAlive(nowEpochMs) &&
                !VirtualScreenCoordinator.isParkedOn(it.displayId)
        }
    // 屏里最近认出来的那个 App：包名从窗口信息读回，按"号 + 持有者 pid"记着（见 VirtualScreenCoordinator）。
    // 空屏时它也还在——那正是"代理把应用导航丢了、要把它捞回来"的时候。
    val appHomePackage = navDisplay?.let {
        VirtualScreenCoordinator.contentPackage(it.displayId, it.pid)
    }
    val appHomeLabel = remember(appHomePackage) { appHomePackage?.let { appLabel(context, it) } }
    // 不受「仅查看」管：那一档关掉的是**画面上的手势**（怕误触），菜单里这一下是明确的、
    // 离开画面的一次点击，再要用户先去开触控才能按，等于又给了一颗看着像死的按钮。
    val navEnabled = navDisplay != null
    val sendNav: (MirrorNav) -> Unit = { nav ->
        navDisplay?.let { target ->
            scope.launch {
                MirrorNavController.send(
                    context = context,
                    displayId = target.displayId,
                    nav = nav,
                    appPackage = if (nav == MirrorNav.APP_HOME) appHomePackage else null,
                    expectedIdentity = currentIdentity,
                )
            }
        }
    }

    PageScaffold(
        // 顶栏不写标题（他 2026-10-26 21:50：这一页整页就是一块屏，"虚拟屏实时画面"这行字是多余的）；
        // 路由名还留在 AppRoute 的标签里，返回栈和读屏仍叫得出这一页。
        title = "",
        onBack = onBack,
        // 这一页的主视觉就是那块屏：顶栏用紧凑档，不然空着的大标题那一行白吃掉约 55dp 画面高度。
        compactTitle = true,
        navigationExtra = {
            // 状态跟着返回键走（他 2026-10-26 21:35 照参考版提的要求）：点它展开「操作记录」，
            // 所以这一颗既是状态也是历史入口，页面下方不再重复摆一条状态胶囊。
            StatusChip(
                status = status,
                capsuleMode = capsuleMode,
                onClick = { showActionLog = true },
            )
        },
        actions = {
            // 参考版顶栏就这两颗：一颗切"能不能点"，一颗开"写字进去"的面板。顺序也照它。
            IconButton(onClick = { showInputPanel = !showInputPanel }) {
                Icon(
                    imageVector = Icons.Outlined.Keyboard,
                    contentDescription = stringResource(R.string.virtual_screen_viewer_input_label),
                    tint = if (showInputPanel) {
                        MiuixTheme.colorScheme.primary
                    } else {
                        MiuixTheme.colorScheme.onSurface
                    },
                )
            }
            IconButton(onClick = { VirtualScreenCoordinator.setMirrorTouchEnabled(!touchEnabled) }) {
                Icon(
                    imageVector = if (touchEnabled) Icons.Outlined.TouchApp else Icons.Outlined.Block,
                    contentDescription = stringResource(
                        if (touchEnabled) {
                            R.string.virtual_screen_viewer_touch_on
                        } else {
                            R.string.virtual_screen_viewer_touch_off
                        },
                    ),
                    tint = MiuixTheme.colorScheme.onSurface,
                )
            }
            // 第三颗是这一页自己的菜单：返回、回到应用主页。原来那排三颗安卓老键整排删了
            // （2026-10-27 他定）：真机上只有返回有效，主页把主屏桌面提到前台，最近任务从没出过卡片。
            // 这两颗都只发带屏号的命令，不走无障碍的全局动作——那个不分屏，落点由系统的焦点窗口决定。
            OverlayIconDropdownMenu(
                entry = DropdownEntry(
                    items = listOf(
                        DropdownItem(
                            text = stringResource(R.string.virtual_screen_viewer_nav_back),
                            enabled = navEnabled,
                            onClick = { sendNav(MirrorNav.BACK) },
                        ),
                        DropdownItem(
                            text = appHomeLabel
                                ?.let { stringResource(R.string.virtual_screen_viewer_app_home_named, it) }
                                ?: stringResource(R.string.virtual_screen_viewer_nav_app_home),
                            enabled = navEnabled && appHomePackage != null,
                            onClick = { sendNav(MirrorNav.APP_HOME) },
                        ),
                    ),
                ),
            ) {
                Icon(
                    imageVector = Icons.Rounded.MoreVert,
                    contentDescription = stringResource(R.string.virtual_screen_viewer_more_actions),
                    tint = MiuixTheme.colorScheme.onSurface,
                )
            }
        },
    ) { paddingValues, scrollBehavior, sidePadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .horizontalCutoutPadding()
                .padding(top = paddingValues.calculateTopPadding())
                .padding(horizontal = sidePadding)
                .nestedScroll(scrollBehavior.nestedScrollConnection)
                .navigationBarsPadding(),
        ) {
            val screenShape = RoundedCornerShape(FRAME_CORNER_DP.dp)
            // 画面那个矩形只认这块屏自己声明的宽高比，不认"这一帧有多大"：逐帧截出来的图会随状态栏、
            // 导航栏、输入法在不在差上几个像素，拿帧的比例去撑框就是他看到的"画面一直在轻微变大变小"
            // （2026-10-26 21:50 实拍）。空态也占同一个矩形，所以有没有画面之间同样不跳。
            val screenBox = Modifier
                .aspectRatio(frameRatio, matchHeightConstraintsFirst = true)
                .clip(screenShape)
                .background(
                    if (hasPicture) {
                        MiuixTheme.colorScheme.onSecondaryContainer.copy(alpha = 0.08f)
                    } else {
                        Color.Transparent
                    },
                )
                .then(
                    if (hasPicture) {
                        Modifier
                    } else {
                        Modifier.border(FRAME_STROKE_DP.dp, MiuixTheme.colorScheme.outline, screenShape)
                    },
                )
                .onSizeChanged { boxSize = it }
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
                contentAlignment = Alignment.Center,
            ) {
                Box(
                    modifier = if (touchEnabled) {
                        screenBox
                            .pointerInput(touchEnabled) {
                                detectTapGestures(
                                    onTap = { inject(it.x, it.y, TAP_HOLD_MS) },
                                    onLongPress = { inject(it.x, it.y, LONG_PRESS_HOLD_MS) },
                                )
                            }
                            .pointerInput(touchEnabled) {
                                // 拖动是**连续**送回去的：越过触摸阈值就开一条拖动，之后每一帧都把
                                // 手指位置喂进去，抬手才收尾。以前是"抬手后把整条路线回放一遍"，
                                // 画面要等他松手才动，用起来根本不跟手（而且松手那一下还会再弹一次）。
                                var drag: MirrorTouchController.Drag? = null
                                detectDragGestures(
                                    onDragStart = {
                                        drag = MirrorTouchController.beginDrag(
                                            context = context,
                                            picture = latestPicture,
                                            box = MirrorTouchController.Box(
                                                boxSize.width.toFloat(),
                                                boxSize.height.toFloat(),
                                            ),
                                            touchX = it.x,
                                            touchY = it.y,
                                        )
                                        activeDrag.set(drag)
                                    },
                                    onDrag = { change, _ ->
                                        // 只交最新位置，派发由那条手势自己的节拍跑：
                                        // 界面这里掉一帧，不该把整串拖动手势断在半路。
                                        drag?.move(change.position.x, change.position.y)
                                    },
                                    onDragEnd = {
                                        drag?.end()
                                        drag = null
                                        activeDrag.set(null)
                                    },
                                    onDragCancel = {
                                        drag?.cancel()
                                        drag = null
                                        activeDrag.set(null)
                                    },
                                )
                            }
                    } else {
                        screenBox
                    },
                    contentAlignment = Alignment.Center,
                ) {
                    val bitmap = frame?.bitmap
                    // 推流 LIVE 时这张旧帧不画：上面那层 TextureView 已经不透明地盖住整块框，
                    // 底下再画一遍半屏位图是纯浪费（每一笔重组都会重画它）。推流一断，这一张立刻回来兜底。
                    if (bitmap != null && !streamLive) {
                        Image(
                            bitmap = bitmap.asImageBitmap(),
                            contentDescription = stringResource(
                                if (touchEnabled) {
                                    R.string.virtual_screen_viewer_frame_touchable
                                } else {
                                    R.string.virtual_screen_viewer_frame_description
                                },
                            ),
                            // 必须铺满取景框，不能只 fillMaxWidth：帧是按 1/2 采样解出来的，位图的"原始尺寸"
                            // 只有屏幕的一半大，而 Image 的 `fillMaxWidth()` 只撑宽不撑高——高度回落到原始值之后，
                            // ContentScale.Fit 又按高度把宽度缩回去，整帧就只剩中间一小条（用户 2026-10-25 实拍）。
                            modifier = Modifier.matchParentSize(),
                            contentScale = ContentScale.Fit,
                        )
                    }
                    // 推流那一档的画面就落在这块面上：设备侧把虚拟屏的输出直接合成过来，
                    // 不再经过系统那道截图门。视图从进页到离页一直挂着（持有者已经把输出面换成了它，
                    // 中途抽掉等于把代理那块屏的出画面拔了），只有真正 LIVE 时才可见——
                    // ATTACHING/FAILED 时它完全透明，下面照旧显示逐帧截屏。
                    // 空屏时面已经交回设备侧（见 contentPresent），这一层不再挂面。
                    MirrorSurfaceView(
                        session = surfaceSession,
                        display = display,
                        live = streamLive,
                        contentPresent = contentPresent,
                        resumed = pageResumed,
                        enabled = !capsuleMode,
                        modifier = Modifier.matchParentSize(),
                    )
                    if (!hasPicture) {
                        EmptyScreenContent(
                            status = status,
                            missLine = frame.describeMiss(),
                            appHomeLabel = appHomeLabel,
                            capsuleMode = capsuleMode,
                            // 空屏时它就是救场键：屏里没有 App、画面一片空，按一下把那个 App 的启动页
                            // 重新开回这块屏（同一个屏号，不搬任务、不打扰代理）。
                            onAppHome = if (status == MirrorViewerStatus.EMPTY && navEnabled && appHomePackage != null) {
                                { sendNav(MirrorNav.APP_HOME) }
                            } else {
                                null
                            },
                        )
                    }
                }
            }
            if (showInputPanel) {
                InputPanel(
                    text = draftText,
                    onTextChange = { draftText = it.take(MirrorTextController.MAX_CHARS) },
                    onSend = {
                        val pending = draftText
                        if (pending.isNotEmpty()) {
                            scope.launch {
                                MirrorTextController.insert(
                                    context = context,
                                    displayId = picture?.displayId,
                                    text = pending,
                                    expectedIdentity = picture?.identity,
                                )
                            }
                        }
                    },
                )
            }
        }
    }

    ActionLogSheet(
        show = showActionLog,
        target = actionLogTarget,
        onDismiss = { showActionLog = false },
    )
}

/**
 * 把这一页的 TextureView 面交给设备侧持有者，让虚拟屏的输出直接合成到这里。
 *
 * 为什么值得多这一条路：逐帧截屏走的是系统那道全局截图门（代理的 observe_screen 过的是同一道门），
 * 节拍只能到 150ms 起、还常被限流。换成输出面之后，画面由系统合成器直接给，一帧都不再占那道门。
 *
 * 视图从进页到离页一直挂着，不跟着账本"此刻有没有屏"增删：持有者已经把虚拟屏的输出面换成了
 * 这块面，页面中途把它抽掉就等于把代理那块屏的出画面拔了。面只在三种情况下挂上去/交回去：
 * 拿到账本里这块屏的尺寸时（[MirrorSurfaceSession.attach]）、发现屏里没有 App 时、以及页面退到
 * 后台时（看不见的面上没必要再推 60 帧）；离页销毁时收尾。回到前台会自己重新挂上。
 *
 * 面挂上了不等于画面在动——是不是真的推流只认这一页收到过的帧（见
 * [VirtualScreenCoordinator.mirrorStreamState]）。没到 LIVE 之前这一层几乎全透明，页面照旧显示截屏；
 * 之所以不写 0，是因为取帧发生在绘制里，整层被跳过会把自己锁死在"等第一帧"上。
 */
@Composable
private fun MirrorSurfaceView(
    session: MirrorSurfaceSession,
    display: AdbDisplayState?,
    live: Boolean,
    contentPresent: Boolean?,
    resumed: Boolean,
    enabled: Boolean,
    modifier: Modifier = Modifier,
) {
    // 视图的显隐直接改 View 的 alpha：AndroidView 是真正的子 View，Compose 的 alpha 修饰符管不到它。
    var texture by remember { mutableStateOf<SurfaceTexture?>(null) }
    val latestDisplay by rememberUpdatedState(display)
    // 账本里有这块屏、而且它自己声明过宽高：这才是能把面挂出去的时刻。
    // 不要求心跳新鲜：心跳过期时推流会自己退回截屏，而把已挂好的面抽掉反而会拔掉出画面。
    val attachable = display != null && display.isHolding && display.width > 0 && display.height > 0
    // 空屏不许挂面：屏里没有 App 的时候，系统把整块主屏合成到这块面上（见
    // AgentDisplayTarget.hasApplicationWindow），观看页又长在主屏上——挂上去就是让这一页照自己。
    // 只有明确知道"屏里有 App"才会把面挂回去；判不出来（null，没有无障碍）就收面，避免递归合成。
    val contentKnownPresent = contentPresent == true
    AndroidView(
        modifier = modifier,
        factory = { context ->
            TextureView(context).apply {
                // 圆角要落在 View 自己身上：Compose 的 clip 管不到 AndroidView 这种真子 View，
                // 不裁的话推流画面四个直角会盖在取景框的圆角外面。
                val cornerRadius = FRAME_CORNER_DP * resources.displayMetrics.density
                outlineProvider = object : ViewOutlineProvider() {
                    override fun getOutline(view: View, outline: Outline) {
                        outline.setRoundRect(0, 0, view.width, view.height, cornerRadius)
                    }
                }
                clipToOutline = true
                // 这一层只负责显示：手势要落到外面那个取景框上（按屏号换算后派发），
                // 这个 View 自己一旦参与触摸就变成两块画面的手感。
                isClickable = false
                isFocusable = false
                surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                    override fun onSurfaceTextureAvailable(
                        surfaceTexture: SurfaceTexture,
                        width: Int,
                        height: Int,
                    ) {
                        texture = surfaceTexture
                    }

                    override fun onSurfaceTextureSizeChanged(
                        surfaceTexture: SurfaceTexture,
                        width: Int,
                        height: Int,
                    ) = Unit

                    override fun onSurfaceTextureUpdated(surfaceTexture: SurfaceTexture) {
                        // 这一层每收到一帧真实画面就走一次。账本说"换上了"只证明 binder 没抛；
                        // 合成器只在内容变化时出帧，所以 LIVE 只能等这里的第一帧。
                        VirtualScreenCoordinator.noteMirrorFrame(session.token)
                    }

                    override fun onSurfaceTextureDestroyed(surfaceTexture: SurfaceTexture): Boolean {
                        texture = null
                        // 先作废令牌、通知持有者换回它自己的空面，再放开这块面（见 MirrorSurfaceSession.detach）。
                        session.detach()
                        return true
                    }
                }
            }
        },
        update = { view -> view.alpha = if (live) 1f else STREAM_IDLE_ALPHA },
    )
    // 页先开、屏后到（账本每 2 秒才读一次），或者持有者换了一代：面都要跟着重新挂上去。
    // 同一块面、同一尺寸重复走到这里是常事，[MirrorSurfaceSession.attach] 自己会跳过。
    // 空屏或未知状态（contentKnownPresent 为 false）时这里一次都不挂；屏里重新有 App 之后它自己会把面挂回来。
    // 页面退到后台时也不挂：ON_PAUSE 已经把面交回去了，回来（resumed 变 true）再挂。
    LaunchedEffect(
        attachable,
        contentKnownPresent,
        resumed,
        enabled,
        display?.displayId,
        display?.pid,
        display?.width,
        display?.height,
        texture,
    ) {
        val surfaceTexture = texture ?: return@LaunchedEffect
        val target = latestDisplay
        val identity = target?.let { VirtualScreenCoordinator.identityFor(it) }
        if (!enabled || !attachable || !contentKnownPresent || !resumed || identity == null) {
            session.detach()
            return@LaunchedEffect
        }
        session.attach(surfaceTexture, target.width, target.height, identity)
    }
}

/**
 * 顶栏那颗状态胶囊：点子 + 一个短词，底色与字色都跟着态色走；「就绪」用的就是全站那套成功绿。
 *
 * 位置是他 2026-10-26 21:35 点名的（紧挨返回键），因为打开这一页第一眼要找的就是"这块屏在不在"。
 * 点它仍然展开「操作记录」——收起状态和展开历史是同一件事的两层，页面下方不再重复摆一条状态。
 */
@Composable
private fun StatusChip(
    status: MirrorViewerStatus,
    capsuleMode: Boolean = false,
    onClick: () -> Unit,
) {
    // 胶囊模式只改文案，不改结论：屏不在或取帧失败时不能继续显示成功绿。
    val accent = status.accentColor()
    Row(
        modifier = Modifier
            .clip(RoundedCornerShape(CAPSULE_CORNER_DP.dp))
            .background(accent.copy(alpha = CAPSULE_BACKGROUND_ALPHA))
            .clickable(onClick = onClick)
            .padding(horizontal = CHIP_PADDING_HORIZONTAL_DP.dp, vertical = CHIP_PADDING_VERTICAL_DP.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = Modifier
                .size(DOT_SIZE_DP.dp)
                .clip(CircleShape)
                .background(accent),
        )
        Text(
            text = if (capsuleMode) {
                stringResource(R.string.virtual_screen_viewer_capsule_title)
            } else {
                stringResource(status.labelRes())
            },
            style = MiuixTheme.textStyles.body2,
            color = accent,
            modifier = Modifier.padding(start = 6.dp),
        )
    }
}

/**
 * 空态的内容：状态词 + 一行说明，摆在和真画面一模一样的那块矩形里（轮廓由外层描）。
 *
 * 为什么空态要和画面同尺寸——他 2026-10-26 21:50 的要求：没任务时那个小框就该是"这块屏的位置"，
 * 任务一来画面在原位长出来，不是另一个东西挤掉它。
 * 状态词在框里和顶栏各写一遍不是重复记账：两处读的都是同一个 [MirrorViewerStatus]。
 * 下面那行只在"根本没有屏"时才给引导语：屏在、画面还没到手时，该说的是这一帧为什么没到。
 *
 * [onAppHome] 那一颗只在空屏时给（见调用点）：屏里没有 App，这一页才有"把上次那个 App 重新开回来"
 * 这件可做的事；这是同一件救场在画面消失处的入口，和顶栏菜单里那一项走的是同一条命令。
 */
@Composable
private fun EmptyScreenContent(
    status: MirrorViewerStatus,
    missLine: String,
    appHomeLabel: String?,
    onAppHome: (() -> Unit)?,
    capsuleMode: Boolean = false,
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = EMPTY_STATE_PADDING_DP.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Text(
            text = if (capsuleMode) {
                stringResource(R.string.virtual_screen_viewer_capsule_title)
            } else {
                stringResource(status.labelRes())
            },
            style = MiuixTheme.textStyles.body1,
        )
        Text(
            text = if (capsuleMode) {
                stringResource(R.string.virtual_screen_viewer_capsule_hint)
            } else {
                when (status) {
                    MirrorViewerStatus.NO_DISPLAY,
                    MirrorViewerStatus.STOPPED,
                    -> stringResource(R.string.virtual_screen_viewer_empty_hint)

                    else -> missLine
                }
            },
            style = MiuixTheme.textStyles.body2,
            color = MiuixTheme.colorScheme.onSurfaceVariantActions,
            textAlign = TextAlign.Center,
            modifier = Modifier.padding(top = 10.dp),
        )
        if (onAppHome != null) {
            EtaTextButton(
                text = appHomeLabel
                    ?.let { stringResource(R.string.virtual_screen_viewer_app_home_named, it) }
                    ?: stringResource(R.string.virtual_screen_viewer_nav_app_home),
                onClick = onAppHome,
                modifier = Modifier.padding(top = EMPTY_HOME_BUTTON_TOP_DP.dp),
            )
        }
    }
}

/** 「操作记录」：这一页期间落在这块屏上的动作，最新在最前，最多 [MirrorActionLog.MAX_ENTRIES] 条。 */
@Composable
private fun ActionLogSheet(
    show: Boolean,
    target: MirrorScreenTarget?,
    onDismiss: () -> Unit,
) {
    val all by MirrorActionLog.state.collectAsState()
    val entries = all.filter { it.target == target }
    OverlayBottomSheet(
        show = show,
        title = stringResource(R.string.virtual_screen_viewer_log_title),
        onDismissRequest = onDismiss,
        insideMargin = DpSize(0.dp, 0.dp),
    ) {
        Column(
            modifier = Modifier
                .heightIn(max = ACTION_LOG_MAX_HEIGHT_DP.dp)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp)
                .padding(bottom = 16.dp),
        ) {
            if (entries.isEmpty()) {
                Text(
                    text = stringResource(R.string.virtual_screen_viewer_log_empty),
                    style = MiuixTheme.textStyles.body2,
                    color = MiuixTheme.colorScheme.onSurfaceVariantActions,
                    modifier = Modifier.padding(top = 12.dp),
                )
            }
            entries.forEach { entry ->
                ActionLogRow(entry)
            }
        }
    }
}

/** 一行 = 动作名 + 时间，右边是"谁动的 + 成没成"。落点屏不写：这一页只列这块屏的，号写在标题里没有信息量。 */
@Composable
private fun ActionLogRow(entry: MirrorActionEntry) {
    val actor = stringResource(
        if (entry.actor == MirrorActionActor.AI) {
            R.string.virtual_screen_viewer_log_ai
        } else {
            R.string.virtual_screen_viewer_log_manual
        },
    )
    val verdict = stringResource(
        if (entry.ok) R.string.virtual_screen_viewer_log_ok else R.string.virtual_screen_viewer_log_fail,
    )
    Column(modifier = Modifier.padding(top = ACTION_LOG_ROW_GAP_DP.dp)) {
        // 菜单里那两颗记的是动作名（back/app_home），工具名那张表里没有它们，先换成本页的标签。
        Text(
            text = MirrorNav.ofActionName(entry.action)?.let { stringResource(it.labelRes) }
                ?: toolDisplayName(entry.action),
            style = MiuixTheme.textStyles.body1,
        )
        Text(
            text = "$actor · ${formatActionTime(entry.atEpochMs)} · $verdict",
            style = MiuixTheme.textStyles.body2,
            color = MiuixTheme.colorScheme.onSurfaceVariantActions,
        )
    }
}

private fun formatActionTime(atEpochMs: Long): String =
    // 每次现取 Locale：静态缓存在运行期切换语言后仍按旧区域排版；SimpleDateFormat 本身也不是线程安全的。
    SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date(atEpochMs))

/**
 * 菜单和空态那颗按钮上要念的 App 名。
 *
 * 读不到（应用在这期间被卸载/换了用户）就返回 null，调用点退回通用文案——按钮照样管用，
 * 只是不点名；这里不许因为一个名字把整项动作藏掉。
 */
private fun appLabel(context: Context, packageName: String): String? = runCatching {
    val pm = context.packageManager
    pm.getApplicationLabel(pm.getApplicationInfo(packageName, 0)).toString()
}.getOrNull()?.takeIf { it.isNotBlank() }

/** 写字那一笔的面板：一个输入框 + 一颗发送。字送没送进去看「操作记录」，不清空他的草稿。 */
@Composable
private fun InputPanel(
    text: String,
    onTextChange: (String) -> Unit,
    onSend: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        TextField(
            value = text,
            onValueChange = onTextChange,
            label = stringResource(R.string.virtual_screen_viewer_input_label),
            useLabelAsPlaceholder = true,
            singleLine = true,
            modifier = Modifier.weight(1f),
        )
        IconButton(onClick = onSend, enabled = text.isNotEmpty()) {
            Icon(
                imageVector = Icons.AutoMirrored.Outlined.Send,
                contentDescription = stringResource(R.string.virtual_screen_viewer_input_send),
                tint = MiuixTheme.colorScheme.onSurface,
            )
        }
    }
}

/** 态色一律用全站的语义状态色：他说这一页"跟全局材质不统一"，而别处"好了/在跑/坏了"就是这几色。 */
@Composable
private fun MirrorViewerStatus.accentColor(): Color = when (this) {
    MirrorViewerStatus.READY -> StatusSuccess
    MirrorViewerStatus.CONNECTING -> StatusRunning
    MirrorViewerStatus.LOST_HOLDER -> StatusError
    MirrorViewerStatus.NO_DISPLAY,
    MirrorViewerStatus.STOPPED,
    MirrorViewerStatus.EMPTY,
    -> StatusIdle
}

@Composable
private fun MirrorViewerStatus.labelRes(): Int = when (this) {
    MirrorViewerStatus.NO_DISPLAY -> R.string.virtual_screen_state_no_display
    MirrorViewerStatus.STOPPED -> R.string.virtual_screen_state_stopped
    MirrorViewerStatus.LOST_HOLDER -> R.string.virtual_screen_state_lost_holder
    MirrorViewerStatus.EMPTY -> R.string.virtual_screen_state_empty
    MirrorViewerStatus.CONNECTING -> R.string.virtual_screen_state_connecting
    MirrorViewerStatus.READY -> R.string.virtual_screen_state_ready
}

/** 这一帧没拿到的那几句：空态里只写画面本身的状态，不替设备侧的黑话背书。 */
@Composable
private fun String?.describeError(): String = when (this) {
    null -> stringResource(R.string.virtual_screen_viewer_capturing)
    VirtualScreenCapture.ERROR_NO_DISPLAY -> stringResource(R.string.virtual_screen_viewer_no_display)
    VirtualScreenCapture.ERROR_NO_STABLE_ID -> stringResource(R.string.virtual_screen_viewer_no_stable_id)
    // 撞上限是"这一帧没排上"，不是这条路坏了：页面这么说，用户才知道画面还会自己续上。
    VirtualScreenCapture.ERROR_THROTTLED -> stringResource(R.string.virtual_screen_viewer_throttled)
    // 空屏不是故障：代理还没打开应用，或者应用刚退出去。说清"这里现在没东西"就够。
    VirtualScreenCapture.ERROR_EMPTY -> stringResource(R.string.virtual_screen_viewer_empty_screen)
    else -> stringResource(R.string.virtual_screen_viewer_frame_failed, this)
}

@Composable
private fun VirtualScreenCapture.Frame?.describeMiss(): String = (this?.error).describeError()

/** 被新帧取代、还没到回收条件的旧帧。 */
private class RetiredFrame(val bitmap: Bitmap, val retiredAtMs: Long)

/**
 * 从队首数出"可以放手"的张数：只认已经被足够多新帧取代、并且闲够了一段时间的旧帧。
 *
 * 两个条件都要，是因为它们挡的是两种不同的事故——只按张数会漏掉"页面卡住不再取帧、
 * 队首其实刚被取代"的情形，只按时间又会在连拍时攒下一整排整屏图。
 * 队列按取代时间递增，所以从队首连着数即可。
 */
internal fun settledRecycleCount(retiredAtMs: List<Long>, nowMs: Long): Int {
    var count = 0
    while (count < retiredAtMs.size &&
        retiredAtMs.size - 1 - count >= RECYCLE_AFTER_NEWER_FRAMES &&
        nowMs - retiredAtMs[count] >= RECYCLE_SETTLE_MS
    ) {
        count++
    }
    return count
}

private fun recycleSettledFrames(retiring: ArrayDeque<RetiredFrame>) {
    val count = settledRecycleCount(retiring.map { it.retiredAtMs }, SystemClock.elapsedRealtime())
    repeat(count) {
        val retired = retiring.removeFirst()
        if (!retired.bitmap.isRecycled) retired.bitmap.recycle()
    }
}

/**
 * 空屏那一次确认要不要写进界面状态。
 *
 * 空屏是每 250ms 重新确认一次的；同一块屏、上一条也是空的、没有图，说明这次确认没有带来任何新信息，
 * 就不写——写了整页会跟着重组，而画面一个字都没变。换屏号、换原因（比如从"没屏"变成"空屏"）、
 * 或者上一条还贴着一张图，都必须写：那一刻画面确实要变（清掉旧图 / 换成新屏的空态）。
 */
internal fun repeatedEmptyFrame(
    previous: VirtualScreenCapture.Frame?,
    captured: VirtualScreenCapture.Frame,
): Boolean = captured.error == VirtualScreenCapture.ERROR_EMPTY &&
    previous != null &&
    previous.error == VirtualScreenCapture.ERROR_EMPTY &&
    previous.bitmap == null &&
    previous.displayId == captured.displayId &&
    previous.identity == captured.identity

/**
 * 退回抓屏时的一次抓取要一条 adb 命令，而代理的动作走同一条连接：1.5 秒一帧是"看得见在干什么"和
 * "不把代理的路占住"之间目前唯一量过的折中。
 */
private const val SCREENCAP_FRAME_INTERVAL_MS = 1_500L

/**
 * 推流在走、以及空屏时取帧循环的呼吸节拍。
 *
 * 推流那一头什么都不用做，但也不能睡死过去——设备侧一旦掉回 sink，要在这个间隔内被看见并恢复逐帧截屏。
 * 空屏那一头要盯的是"屏里什么时候又出现 App"：屏里的最后一个 App 一走系统就开始把主屏合成过来，
 * 这个间隔就是他能看到那一层的时长，所以取 250ms——一轮 binder 窗口查询，不 fork、不占截图门。
 */
private const val STREAM_CONTENT_POLL_MS = 250L

/** 页面不在前台时的呼吸节拍：只等"回来"，一件正事都不做（见 ON_PAUSE 那一段）。 */
private const val PAUSED_POLL_MS = 1_000L

/** 状态胶囊的刷新节拍：它只判 8 秒的账本心跳窗口，秒级足够。 */
private const val STATUS_TICK_MS = 1_000L

/**
 * 还没到 LIVE 时推流那一层的不透明度。
 *
 * 不写 0：TextureView 取帧发生在**绘制**里，整层被跳过就永远等不到第一帧，而第一帧正是进入
 * LIVE 的条件——那会变成一个自己锁死自己的环。2% 在白底页面上看不出来，也不影响下面那张截屏。
 */
private const val STREAM_IDLE_ALPHA = 0.02f

/** 账本刷新节拍：设备侧每 2 秒重写一次 `status`，读得更勤只是把同一份账本再看一遍。 */
private const val LEDGER_REFRESH_MS = 2_000L

/** 空态那两行字离画面边缘的留白。 */
private const val EMPTY_STATE_PADDING_DP = 24

/** 取景框（画面与空态共用）的圆角与空态描边。 */
private const val FRAME_CORNER_DP = 20
private const val FRAME_STROKE_DP = 2f

/** 账本还没写宽高时用的兜底比例（9:20 的竖屏）：只在这一页还没读到屏的声明尺寸时生效。 */
private const val FALLBACK_FRAME_RATIO = 0.45f

/** 状态胶囊那颗点子（参考版同一颗是 5dp）。 */
private const val DOT_SIZE_DP = 5

/** 胶囊的圆角、内边距和底色透明度：底色=态色 0.1 alpha，字色同态色。 */
private const val CAPSULE_CORNER_DP = 50
private const val CHIP_PADDING_HORIZONTAL_DP = 10
private const val CHIP_PADDING_VERTICAL_DP = 5
private const val CAPSULE_BACKGROUND_ALPHA = 0.1f

/** 「操作记录」那一屏的容量与行距，同样照参考版：最高 400dp、行距 14dp。 */
private const val ACTION_LOG_MAX_HEIGHT_DP = 400
private const val ACTION_LOG_ROW_GAP_DP = 14

/** 空态里那颗「回到…主页」离说明文字的空隙：太贴会读成同一段话。 */
private const val EMPTY_HOME_BUTTON_TOP_DP = 18

/**
 * 点与长按在同一条派发里就是"手指按住多久"：50ms 是应用认的最小点击，600ms 超过系统的长按阈值
 * 但不至于被读成一次慢滑。真机上以应用回读为准（晨测项）。
 */
private const val TAP_HOLD_MS = 50L
private const val LONG_PRESS_HOLD_MS = 600L

/**
 * 旧帧要被 [RECYCLE_AFTER_NEWER_FRAMES] 张新帧取代、并且闲过 [RECYCLE_SETTLE_MS] 才回收：
 * Compose 最多把画面压在最近两三帧上，这两个条件一起才是"绝不可能还在被画"的下界；
 * 而一张都不放手的上限由张数兜住，连拍时不会攒出几十 MB。
 */
internal const val RECYCLE_AFTER_NEWER_FRAMES = 3
internal const val RECYCLE_SETTLE_MS = 600L