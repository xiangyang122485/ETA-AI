package io.github.mangi.eta.agent.accessibility

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.graphics.Point
import android.hardware.display.DisplayManager
import android.view.Display
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import io.github.mangi.eta.agent.display.AdbDisplayState
import io.github.mangi.eta.agent.display.VirtualDisplayIdentity
import io.github.mangi.eta.agent.display.VirtualScreenCoordinator

/**
 * adb 侧虚拟屏的接入点。
 *
 * 之所以要按 displayId 取树，是在真机上量出来的：`AccessibilityService.getWindows()` 在这台
 * Android 16 上只返回 0 号屏——即使虚拟屏正在渲染、`mCurrentFocus` 就是它。跨屏的公开入口是
 * `getWindowsOnAllDisplays()`（API 33，返回 `SparseArray<displayId → 窗口列表>`）。
 *
 * 只认名字前缀 [NAME_PREFIX] 的屏：HDMI、无线投屏、 vivo 平行视窗同样满足「非默认且已开启」，
 * 默认接管它们会让代理静默地把动作打在用户正在用的那块屏上。屏名来自隐藏方法 `Display.getName()`，
 * 只能反射——读不到就按不匹配处理。
 */
internal object AgentDisplayTarget {

    /** 建屏方（测试期的 app_process 建屏脚本，以及以后 Eta 自己建屏时）都要遵守的命名约定。 */
    const val NAME_PREFIX = "eta-vd"

    /**
     * 当前可代理的虚拟屏；没有就返回 null，调用方一切行为退回默认屏语义。
     *
     * 认屏顺序：**账本屏号优先**，账本没有持有者时才退回"第一块名字像 eta-vd 的屏"。
     * 2026-11-22 真机确认：设备上只要同时挂着一块游离的 eta-vd*（测试探针、上一代残留），
     * "第一块"就可能不是我们这块——画面镜像错屏、触点被判 STALE_DISPLAY、导航打到别处。
     * 账本是这套流程自己写的记录，比名字可靠；名字只用来兜住探针/旧版建出来的屏。
     *
     * 找到屏顺手报给策略层一次：这里是"这块屏真的在被用"的最便宜的取证点，闲置续期靠它，
     * 不做心跳。回调本身只比时间戳，一次 adb 都不发（见 VirtualScreenCoordinator）。
     */
    fun find(context: Context): Display? {
        val state = VirtualScreenCoordinator.displayState.value
            ?: return uniqueVd(context)?.also { VirtualScreenCoordinator.onDisplayInUse(it.displayId) }
        return ledgerDisplay(context, state)?.also { VirtualScreenCoordinator.onDisplayInUse(it.displayId) }
    }

    /**
     * 账本说"正在持有"的那块屏。
     *
     * 降载中不算：那时 App 已经搬到主屏，代理的工作面就是主屏；把降载屏当成目标会把动作打回
     * 一块用户已经不在看的屏上。
     */
    private fun ledgerDisplay(context: Context, state: AdbDisplayState): Display? {
        if (!state.isHolding || !state.isAlive()) return null
        if (VirtualScreenCoordinator.isParkedOn(state.displayId)) return null
        return displayById(context, state.displayId, requireOn = true)
    }

    /**
     * 按屏号认回我们那块屏：画面、触点、导航都带着"这幅画面拍自哪块屏"的屏号，用这一条而不是
     * [find] 的"第一块名字像 eta-vd 的屏"。设备上可能同时存在别的 eta-vd 屏（测试探针、上一代
     * 没退干净的残留），[find] 会把动作派到另一块屏上，用户看到的就是"画面在、点不动"。
     *
     * 屏号被系统复用后名字不再是约定前缀的，一律不算——宁可不认，也不把动作打到别处。
     */
    fun findById(
        context: Context,
        displayId: Int,
        expectedIdentity: VirtualDisplayIdentity? = null,
    ): Display? {
        val state = VirtualScreenCoordinator.displayState.value ?: return null
        if (!state.isHolding || !state.isAlive() || state.displayId != displayId) return null
        if (VirtualScreenCoordinator.isParkedOn(displayId)) return null
        val identity = VirtualScreenCoordinator.identityFor(state)
        if (expectedIdentity != null && identity != expectedIdentity) return null
        return displayById(context, displayId, requireOn = true)
            ?.also { VirtualScreenCoordinator.onDisplayInUse(it.displayId) }
    }

    /** [findById] 的不续期版本；[requireOn] 的口径与 [peekInstalled] 相同。 */
    fun peekById(context: Context, displayId: Int, requireOn: Boolean = true): Display? =
        displayById(context, displayId, requireOn)

    /** 只看不报：判断"设备上有没有 eta-vd 屏"时不能把自己当成一次"屏被用上"，否则会绕回建屏流程。 */
    fun peek(context: Context): Display? =
        peekIgnoringPark(context)?.takeUnless { display -> VirtualScreenCoordinator.isParkedOn(display.displayId) }

    /**
     * 不看降载状态的那份原样读法。
     *
     * 凡是"设备上到底有没有这块屏"的判据都得用它：降载中的屏依然实实在在挂在那里，
     * 按 [peek] 的口径把它当没有，会把"再来建第二块"和"关完之后还剩一块"这两件事都放行。
     */
    fun peekIgnoringPark(context: Context): Display? = firstVd(context, requireOn = true)

    /**
     * 亮不亮都算的那一份：只回答"这块屏还在不在设备上"。
     *
     * [peekIgnoringPark] 要求 `STATE_ON`，那是"代理现在能用它"的口径；拿它回答"屏没了还是只是息屏"
     * 会把后者读成屏没了。判断屏真没的一定要用这一条。
     */
    fun peekInstalled(context: Context): Display? = firstVd(context, requireOn = false)

    /**
     * 代理屏还在设备上，但已经被系统随熄屏一起打灭了。
     *
     * 这一句挡的是"静默换目标"：[peek] 的判据是 `STATE_ON`（它回答的是"代理现在能用哪块屏"），
     * 屏一灭就认不出它，调用方按"没有代理屏"退回默认屏——眼睛落到用户正锁着的主屏、手也跟着打过去。
     * 2026-10-27 实测：黑屏 20 秒与 60 秒两次，生产的取树从「计算器 34 个节点」变成「0 号屏 systemui
     * 3–4 个节点」，而手势和 `screencap` 的屏号同时变回 0。
     *
     * 降载中的屏不算：那时 App 本来就在主屏上、代理的工作面就是主屏，不是摸黑。
     */
    fun isDark(context: Context): Boolean {
        val installed = peekInstalled(context) ?: return false
        return agentDisplayIsDark(
            installed = true,
            stateOn = installed.state == Display.STATE_ON,
            parked = VirtualScreenCoordinator.isParkedOn(installed.displayId),
        )
    }

    private fun firstVd(context: Context, requireOn: Boolean): Display? = runCatching {
        val manager = context.getSystemService(DisplayManager::class.java) ?: return@runCatching null
        manager.displays.firstOrNull { display ->
            display.displayId != Display.DEFAULT_DISPLAY &&
                (!requireOn || display.state == Display.STATE_ON) &&
                displayName(display)?.startsWith(NAME_PREFIX) == true
        }
    }.getOrNull()

    /**
     * 兜底认屏：**只有设备上恰好一块 eta-vd 屏**时才认，多块一律返回 null。
     *
     * 这条兜底本来就是给「账本没写、但确实是唯一一块探针屏」用的。设备上同时挂着两块及以上时
     * （残留、另一个安装、崩溃重建的旧屏），按「第一块」猜就会把观测/动作派到别的屏上；
     * 宁可当作没有代理屏，也不猜。
     */
    private fun uniqueVd(context: Context): Display? = runCatching {
        val manager = context.getSystemService(DisplayManager::class.java) ?: return@runCatching null
        manager.displays.filter { display ->
            display.displayId != Display.DEFAULT_DISPLAY &&
                display.state == Display.STATE_ON &&
                displayName(display)?.startsWith(NAME_PREFIX) == true
        }.singleOrNull()
    }.getOrNull()

    private fun displayById(context: Context, displayId: Int, requireOn: Boolean): Display? = runCatching {
        if (displayId == Display.DEFAULT_DISPLAY) return@runCatching null
        val manager = context.getSystemService(DisplayManager::class.java) ?: return@runCatching null
        manager.getDisplay(displayId)?.takeIf { display ->
            display.isValid &&
                (!requireOn || display.state == Display.STATE_ON) &&
                displayName(display)?.startsWith(NAME_PREFIX) == true
        }
    }.getOrNull()

    fun displayName(display: Display): String? = runCatching {
        Display::class.java.getMethod("getName").invoke(display) as? String
    }.getOrNull()

    /**
     * 浮层挂载点：有代理屏就挂到那块屏，没有就挂默认屏。
     *
     * 点击涟漪画的是"动作落点"，挂到 0 号屏会把虚拟屏坐标伪装成对用户主屏的点击；
     * 副屏上下文建不出来时返回 null，调用方宁可不画，也不画到用户屏上。
     *
     * 降载那一头是同一句话的另一半：屏里的 App 被搬到主屏之后，`peek` 按没有屏处理，涟漪和胶囊
     * 就跟着回到主屏——动作落在哪块屏，这些东西就该出现在哪块屏。
     */
    fun overlayTarget(context: Context): Pair<Context, Int>? {
        val featureEnabled = VirtualScreenCoordinator.isFeatureEnabled()
        // 开关关着：本来就不该有代理屏，涟漪画主屏是正确的。
        if (!featureEnabled) return context to Display.DEFAULT_DISPLAY
        // 开关开着：代理屏这一眼判不出可用（还没建好、息屏、降载）时，宁可不画，
        // 也绝不退回主屏——虚拟屏上的坐标不能画到用户正在看的屏幕上。
        val display = peek(context) ?: return null
        if (display.displayId == Display.DEFAULT_DISPLAY) return null
        val displayContext = runCatching { context.createDisplayContext(display) }.getOrNull()
            ?: return null
        return displayContext to display.displayId
    }

    /**
     * 目标屏自己的活动窗口根：该屏聚焦的应用窗口 → 该屏活跃窗口 → 该屏任意应用窗口。
     *
     * 取不到就返回 null，调用方**不得**回落到默认屏：那等于把代理的动作打到用户正在看的屏幕上。
     */
    fun rootIn(service: AccessibilityService, displayId: Int): AccessibilityNodeInfo? {
        val windows = windowsOn(service, displayId)
        val application = windows.filter { it.type == AccessibilityWindowInfo.TYPE_APPLICATION }
        val window = application.firstOrNull { it.isFocused }
            ?: windows.firstOrNull { it.isActive }
            ?: application.firstOrNull()
            ?: return null
        return runCatching { window.root }.getOrNull()
    }

    fun windowsOn(service: AccessibilityService, displayId: Int): List<AccessibilityWindowInfo> =
        runCatching { service.windowsOnAllDisplays.get(displayId).orEmpty() }.getOrNull().orEmpty()

    /**
     * 这块屏上有没有它自己的应用窗口。
     *
     * 这是「这块屏此刻有没有画面」的判据：窗口按屏登记，`TYPE_APPLICATION` 只可能来自搬进这块屏的
     * App——我们自己的光效、胶囊是无障碍覆盖层，不属这一型；桌面窗口在主屏上，也不会混进来。
     *
     * 为什么非要问这一句：2026-10-27 实测，这块屏的输出面被换成观看页那块面之后，屏里最后一个 App
     * 一退出，系统就把**整块主屏**合成到这块屏上（`screencap -d` 拿到 661083 字节的整屏主画面，
     * 带状态栏和导航栏）。观看页正长在主屏上，于是它把自己拍进了自己，一层套一层（12:39 他撞到的那一屏）。
     * 空屏必须被认成空屏，不能拿系统的合成结果当画面。
     */
    fun hasApplicationWindow(service: AccessibilityService, displayId: Int): Boolean =
        applicationWindowOf(service, displayId) != null

    /**
     * 这块屏上那个应用窗口，聚焦的优先。
     *
     * 只要窗口类型对就算"有 App"——包名可以读不到（root 节点偶尔拿不到），但窗口在就是窗口在，
     * 不能因为读不到包名把一块有画面的屏判成空屏。
     */
    fun applicationWindowOf(service: AccessibilityService, displayId: Int): AccessibilityWindowInfo? {
        val application = windowsOn(service, displayId)
            .filter { it.type == AccessibilityWindowInfo.TYPE_APPLICATION }
        return application.firstOrNull { it.isFocused } ?: application.firstOrNull()
    }

    /** 窗口所属的包名；读不到就是 null，调用方只拿它当"认不认识这个 App"，不当"有没有窗口"。 */
    fun packageNameOf(window: AccessibilityWindowInfo): String? =
        runCatching { window.root?.packageName?.toString() }.getOrNull()?.takeIf { it.isNotBlank() }

    /** 所有屏上的窗口，供「这个包的窗口还在不在」这类判断用——只看 0 号屏会把副屏上的应用读成已退出。 */
    fun allWindows(service: AccessibilityService): List<AccessibilityWindowInfo> = runCatching {
        val byDisplay = service.windowsOnAllDisplays
        (0 until byDisplay.size()).flatMap { byDisplay.valueAt(it).orEmpty() }
    }.getOrDefault(service.windows.orEmpty())

    /**
     * 目标屏的像素尺寸。用 `getRealSize` 而不是 `width/height`：后者是「可放应用」的尺寸，
     * 会扣掉系统装饰区，而节点 bounds 与截图都是整屏坐标，两者必须同一口径。
     */
    fun size(display: Display): Pair<Int, Int>? = runCatching {
        val point = Point()
        @Suppress("DEPRECATION")
        display.getRealSize(point)
        if (point.x > 0 && point.y > 0) point.x to point.y
        else if (display.width > 0 && display.height > 0) display.width to display.height
        else null
    }.getOrNull()
}

/**
 * [AgentDisplayTarget.isDark] 的纯判据，单测直接喂三个布尔。
 *
 * 没建屏（虚拟屏关闭）与降载中都必须保持今天的行为：那两种情况下代理的工作面本来就是主屏，
 * 把它们判成"摸黑"会让正常用法里的动作被无端拦掉。
 */
internal fun agentDisplayIsDark(installed: Boolean, stateOn: Boolean, parked: Boolean): Boolean =
    installed && !parked && !stateOn

