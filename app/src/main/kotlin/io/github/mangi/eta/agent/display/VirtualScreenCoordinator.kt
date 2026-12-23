package io.github.mangi.eta.agent.display

import android.content.Context
import android.content.SharedPreferences
import android.os.SystemClock
import android.view.Display
import io.github.mangi.eta.agent.accessibility.AgentAccessibilityService
import io.github.mangi.eta.agent.accessibility.AgentDisplayTarget
import io.github.mangi.eta.agent.accessibility.PackageWindowVisibility
import io.github.mangi.eta.EtaApp
import io.github.mangi.eta.agent.adb.AdbAccess
import io.github.mangi.eta.agent.device.PrivilegedShell
import io.github.mangi.eta.agent.device.RootAccess
import io.github.mangi.eta.agent.device.AndroidDisplaySizeParser
import io.github.mangi.eta.config.Prefs
import io.github.mangi.eta.core.AndroidAgentLogger
import io.github.mangi.eta.data.model.VirtualScreenSettings
import io.github.mangi.eta.data.repository.VirtualScreenSettingsRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.locks.ReentrantLock

/**
 * 虚拟屏的策略层：什么时候建、多久没被用到该关、界面读什么。
 *
 * 设备侧原语在 [AdbDisplayHolder]（建/续/停/读状态，全部走 Eta 自己的 adb 会话），
 * 判据在 [VirtualScreenPolicy]，这一层只负责把两者接起来并把它们挪出热路径。四条规矩：
 *
 * 1. **按需建，不定时建**。只有一次代理运行开始才建屏。开关打开但没人干活时，这块屏不该占着
 *    他的手机——手机是他的日常设备，不是我们的实验台。
 * 2. **用到才续期**。依据是"这块屏上真的发生了一次观察或动作"（见 [onDisplayInUse]），不是心跳。
 * 3. **没屏没人用就一条 adb 都不发**。[AdbAccess.execute] 在未连接时会触发重连尝试，
 *    所以看门狗只在自己确实在跟踪一块屏、或确实有运行在跑时才去读状态。
 * 4. **adb 不许堵在代理的路上**。热路径只做内存判断，命令发到后台单发协程；`AdbAccess` 是
 *    单连接串行的，续期宁可排队也不能占用调用线程。
 */
internal object VirtualScreenCoordinator {

    /** 状态刷新节拍：设备侧心跳 2s，这里慢得多也够用——界面要的是"还剩多久"，不是逐秒倒数。 */
    private const val WATCHDOG_INTERVAL_MS = 15_000L

    /** 热路径自检的最短间隔：只防"一次动作几十棵树把 adb 打满"，不参与续期判据。 */
    private const val ACTIVITY_FLOOR_MS = 15_000L

    private const val GEOMETRY_TIMEOUT_MS = 5_000L

    /** 上一块屏还没被系统摘掉时的重试：两次补试刚好覆盖 SurfaceFlinger 的收尾，又不会把建屏拖长。 */
    private const val DISPLAY_REPLACE_ATTEMPTS = 3
    private const val DISPLAY_REPLACE_INTERVAL_MS = 1_500L

    /** 降载期间跟看账本的节拍：设备侧那一头 500ms 判一次"他走了没有"，这头慢三拍足够。 */
    private const val PARK_TRACK_INTERVAL_MS = 1_500L

    /**
     * 观看页离页之后补做收尾关屏前的沉降：转屏与 Activity 重建是"先销毁再重建"，
     * 那一瞬间人数归零不代表他真的走了。四百毫秒比任何一次重建议子的收尾都长。
     */
    private const val VIEWER_CLOSE_SETTLE_MS = 400L

    private const val PARK_WAITING_NOTICE = "正在打开虚拟屏中"

    private const val PARK_FAILED_NOTICE = "设备侧未回读到迁移结果，任务仍在虚拟屏内"

    /**
     * 一条动作卡死时的兜底：到这还没收尾就照搬。
     *
     * 屏上的动作都自带超时（手势回调、取树、启动 App 都有上限），正常不会走到这里；留这条是因为
     * 用户点「打开虚拟屏」之后，搬运不能被一条卡死的动作无限期挡住。八秒比任何一条动作自己的
     * 超时都长，所以它只在"真的卡住了"时才响。
     */
    private const val PARK_STUCK_ACTION_MAX_MS = 8_000L

    /**
     * 等一整批动作跑完的上限。
     *
     * 模型常把"按 1、2、3、4、5"发成一批十个动作；在批次中间搬走，等于把它的这一笔计划撕成两半。
     * 所以搬运默认等到批次结束，只有这一批迟迟不结束（超过三秒）才在下一个动作的边界切开，
     * 批里剩下的调用由 [coordinateEpoch] 拦下，不会带着旧坐标打到新屏上。
     */
    private const val PARK_CUT_BATCH_MAX_MS = 3_000L

    /** 代理等搬运落定的轮询节拍：25ms 足够贴合一次搬运的数百毫秒，又不会空转。 */
    private const val PARK_SETTLE_POLL_MS = 25L

    /**
     * 锁被别人占着时的补试：一趟搬运从发命令、回读到等 App 画出窗口，最长两秒出头，
     * 十次两百五十毫秒刚好覆盖；再多就交给 [PARK_STUCK_ACTION_MAX_MS] 那条兜底。
     */
    private const val PARK_RETRY_ATTEMPTS = 10
    private const val PARK_RETRY_INTERVAL_MS = 250L

    /**
     * 搬成之后再等 App 在主屏上真的画出窗口的上限。
     *
     * `park ok` 只证明任务栈换了屏，Activity 还在重建；这一刻取树可能拿到空窗。代理恢复的
     * 第一步几乎一定是 observe_screen，这口气由搬运这一侧等完，比让模型看见一屏空白再自己重试便宜。
     */
    private const val PARK_APP_VISIBLE_TIMEOUT_MS = 1_500L
    private const val PARK_APP_VISIBLE_POLL_MS = 60L

    private val settings = MutableStateFlow(VirtualScreenSettings())
    private val display = MutableStateFlow<AdbDisplayState?>(null)
    private val notice = MutableStateFlow("")
    private val mirrorTouch = MutableStateFlow(true)
    private val mirrorStream = MutableStateFlow(MirrorStreamState.OFF)

    /** 观看页画面走哪条路；见 [MirrorStreamState]。 */
    val mirrorStreamState: StateFlow<MirrorStreamState> = mirrorStream.asStateFlow()

    /** 换面回执的等待窗口：设备侧主循环 150ms 一拍，2.5 秒是十几倍余量。 */
    private const val STREAM_ATTACH_TIMEOUT_MS = 2_500L
    private const val STREAM_ATTACH_POLL_MS = 200L

    /** 换面失败之后的重试：最多三次、每次隔六秒；期间页面一直走逐帧截屏，不干等。 */
    private const val STREAM_RETRY_MAX = 3
    private const val STREAM_RETRY_INTERVAL_MS = 6_000L

    /** 推流帧率的采样窗口：五秒一条日志，够看清"动起来时"的真实帧率又不刷屏。 */
    private const val STREAM_FPS_WINDOW_MS = 5_000L

    private var streamAttempts = 0
    private var streamToken = ""
    private var streamIdentity: VirtualDisplayIdentity? = null
    private var streamLastAttemptMs = 0L
    private val streamCommandMutex = Mutex()

    /**
     * 当前的这块面上真到过帧没有。
     *
     * 账本的 `surface:stream` 只证明换面那个 binder 调用没抛；合成器只在内容变化时出帧，
     * 所以"换上了但一帧都没有"是常态（空屏、静止的 App）。LIVE 必须等这一条，否则页面会在
     * 没有任何画面的情况下停掉截屏兜底，变成一块黑框。
     *
     * `@Volatile`：写在界面线程（TextureView 的帧回调），读在设备侧账本的读取协程里。
     */
    @Volatile
    private var streamFrameSeen = false

    /**
     * 推流的帧率账本：这块面上一秒真进了多少帧。
     *
     * 写只发生在界面线程的帧回调里，所以不用锁。静止画面本来就不出帧，这一行不是健康检查，
     * 是"画面动起来时这条路实际能到多少帧"的实测值（换面/失败时不记）。
     */
    private var streamWindowFrames = 0
    private var streamWindowStartMs = 0L

    /**
     * 上一轮重试对着哪个持有者（`pid:屏号`）。
     *
     * 重试次数只该限制"同一个持有者连续没成"：换了一代持有者（一轮运行结束、新的一轮建了新屏）
     * 就是全新的一次机会，否则这一页开得久一点，四次失败之后它就永远停在逐帧截屏上了。
     */
    private var streamAttemptTarget = ""

    /** 给设置页与工具返回值读的现状；`displayState == null` 表示设备侧此刻没有屏。 */
    val settingsState: StateFlow<VirtualScreenSettings> = settings.asStateFlow()
    val displayState: StateFlow<AdbDisplayState?> = display.asStateFlow()

    private val identityLock = Any()
    private var identityOwnerPid = -1
    private var identityDisplayId = -1
    private var identityGeneration = 0L

    fun identityFor(state: AdbDisplayState?): VirtualDisplayIdentity? {
        if (state == null) {
            synchronized(identityLock) {
                identityOwnerPid = -1
                identityDisplayId = -1
            }
            return null
        }
        return synchronized(identityLock) {
            if (identityOwnerPid != state.pid || identityDisplayId != state.displayId) {
                identityOwnerPid = state.pid
                identityDisplayId = state.displayId
                identityGeneration++
            }
            VirtualDisplayIdentity(state.pid, state.displayId, identityGeneration)
        }
    }

    /**
     * 虚拟屏总开关。
     *
     * 开关打开时，代理的光效、涟漪与点击都只属于虚拟屏：即便这块屏此刻还没建好、
     * 或一时判不出可用，也不得退回物理主屏去画、去打。
     */
    fun isFeatureEnabled(): Boolean = settings.value.enabled

    /** 最近一次不如预期的原因（adb 没开、尺寸读不到、建屏失败）。成功时清空，不留着吓用户。 */
    val noticeState: StateFlow<String> = notice.asStateFlow()

    /**
     * 观看页的触点要不要送回虚拟屏。默认开——对着画面点本来就是这一页存在的理由。
     *
     * 放在这里而不是页面的 `remember`：他关掉页面去看别处、再回来时不该悄悄回到"能点"的状态，
     * 那一档要认的是"我现在只想看"这个决定，不是这一次打开。
     * 参考版（`base(1).apk` 的 `VirtualScreenViewerActivity`）同一条也是页面级开关，
     * 文案就是「触控已开启 / 仅查看」两态。
     */
    val mirrorTouchState: StateFlow<Boolean> = mirrorTouch.asStateFlow()

    fun setMirrorTouchEnabled(enabled: Boolean) {
        mirrorTouch.value = enabled
    }

    /** 虚拟屏开关此刻是不是开着；关着时工具侧的行为必须和今天逐字一致。 */
    val featureEnabled: Boolean get() = settings.value.enabled

    /**
     * 虚拟屏总开关的唯一写入口（设置页的「启用虚拟屏」）。
     *
     * 一次选择要落到两处：DataStore 那份决定 ADB 屏建不建；上游画布路由（根 / LSPosed）
     * 读的是 [Prefs.Keys.AGENT_VIRTUAL_DISPLAY_ENABLED] 这个 SharedPreferences 键，
     * 镜像过去它才知道用户已经把这条能力关掉。两处不一致时，设置页说"关"而上游仍按默认值放行。
     * 同步写失败就整次不生效，界面保持旧值，不让两边各说各话。
     */
    fun setFeatureEnabled(enabled: Boolean) {
        val prefs = Prefs.localAgentPreferences()
        if (prefs != null && !writeUpstreamCanvasFlag(prefs, enabled)) return
        scope?.launch { VirtualScreenSettingsRepository.update { it.copy(enabled = enabled) } }
    }

    /** 设置页的值是事实源；上游那份只在真的不一致时写，避免每次启动都多一次磁盘提交。 */
    private fun mirrorUpstreamCanvasFlag(enabled: Boolean) {
        val prefs = Prefs.localAgentPreferences() ?: return
        val default = Prefs.Keys.BOOLEAN_DEFAULTS[Prefs.Keys.AGENT_VIRTUAL_DISPLAY_ENABLED] ?: true
        if (prefs.getBoolean(Prefs.Keys.AGENT_VIRTUAL_DISPLAY_ENABLED, default) == enabled) return
        writeUpstreamCanvasFlag(prefs, enabled)
    }

    private fun writeUpstreamCanvasFlag(prefs: SharedPreferences, enabled: Boolean): Boolean {
        val written = runCatching {
            prefs.edit().putBoolean(Prefs.Keys.AGENT_VIRTUAL_DISPLAY_ENABLED, enabled).commit()
        }.getOrDefault(false)
        if (written) Prefs.reconcileAgentPreferences(EtaApp.serviceInstance)
        return written
    }

    /**
     * 屏里的 App 此刻正被降载到主屏上给用户看。
     *
     * 这时候再开一个新 App 就是两块画面：代理的观察和动作都跟着降载那个走，新开的那个它看不见，
     * 用户却会看到自己的屏幕被换掉。工具侧据此直接拒绝，不白等建屏。
     */
    val parkedNow: Boolean get() = display.value?.parked == true

    /**
     * 某个工具要用代理屏、屏却不在：踢一次建屏。
     *
     * 会建屏的时机仍然只有"真的有人要用它"；一条工具调用就是最硬的证据。这条只负责把命令
     * 丢进后台，等屏是不是等到了由调用方自己看设备（见 ShellDeviceController.awaitAgentDisplayId）。
     */
    fun requestEnsureForTool() = requestEnsure("tool-launch")

    private var scope: CoroutineScope? = null
    private var appContext: Context? = null
    private val ensureLock = Mutex()

    /**
     * 搬运自己的那把锁，故意不与 [ensureLock] 共用：它会被代理线程以 `tryLock` 方式碰一下，
     * 那一条线程上任何等待都是在让代理的动作变慢，而排队的降载晚一个边界做完全没关系。
     */
    private val parkLock = ReentrantLock()

    @Volatile
    private var runActive = false

    private var runGeneration = 0L

    @Volatile
    private var lastActivityCheckEpochMs = 0L

    @Volatile
    private var renewInFlight = false

    @Volatile
    private var ensureInFlight = false

    @Volatile
    private var parkTracking = false

    @Volatile
    private var closing = false

    /**
     * 用户点了「打开虚拟屏」，而这一轮正好结束：关屏要等他把那个 App 看完。
     *
     * 「用完即弃」是他的默认设定，可点这一下是更明确的意愿。屏一关，他正看着的 App 要么被
     * 搬回屏里再沉到主屏底部（等于消失），要么根本没来得及搬出去。等设备侧把 App 收回屏里
     * （他离开主屏，或到达降载上限）再关，两个意愿都不违背。
     */
    @Volatile
    private var closeAfterUnpark = false

    /**
     * 映射屏观看页在页数量；>0 就是"有人正看着这块屏的画面"。
     *
     * 降载那一档有 [closeAfterUnpark] 替他等，映射屏这一档一个任务都不搬，那套等待压根不会启动：
     * 运行一结束「用完即弃」就把他正看着的画面抽掉，屏里的 App 还会被沉到主屏任务栈底部——
     * 在他眼里就是"看着看着没了"。点开设屏页比默认档更明确，同一条道理该给它同样的等待。
     */
    @Volatile
    private var mirrorViewers = 0

    /**
     * 映射屏上用户注入的手势次数，攒着等下一次工具结果带给代理。
     *
     * 只报数、不拦动作：映射屏这一档屏号没变、坐标口径也没变，[coordinateEpoch] 那条判据根本不成立，
     * 照迁移那样把整批调用拒掉才是真的打断代理。这里给的是它自己永远看不出来的那一条事实——
     * 画面在他两次观察之间被人动过。
     */
    private val pendingMirrorTouches = AtomicInteger(0)

    /** 一次映射屏手势已被系统受理（[detail] 只进日志：受理不等于界面真的动了，落点得留档可查）。 */
    fun noteMirrorTouch(displayId: Int, detail: String) {
        val pending = pendingMirrorTouches.incrementAndGet()
        AndroidAgentLogger.info("Virtual display mirror touch display=$displayId pending=$pending $detail")
    }

    /** 有没有还没报给代理的用户操作；只看不取，取走要等这段说明真的送出去了。 */
    fun peekMirrorTouches(): Int = pendingMirrorTouches.get()

    /** 取走并清零：一次只说一遍，留着会让后面每一轮都以为界面刚被人动过。 */
    fun takeMirrorTouches(): Int = pendingMirrorTouches.getAndSet(0)

    /**
     * 这块屏上最近出现过的应用包名，键 = 屏号 + 持有者 pid。
     *
     * 观看页的「回到应用主页」要用它：屏空下来之后，窗口里已经问不出"刚才那个 App 是谁"了，
     * 但用户最需要救场的正是那一刻。键里带 pid 是因为屏号会被复用——只按号记的话，
     * 新一块屏会继承上一块屏的"应用"，按下去就开到别人的页面上。只在内存里：进程一死，
     * 这块屏也就没了，没有跨进程留存的必要。
     */
    private val contentPackages = mutableMapOf<String, String>()

    /** 记下"这块屏上现在是哪个 App"；包名读不到（窗口在但 root 拿不到）时什么都不写。 */
    fun noteContentPackage(displayId: Int, pid: Int, packageName: String?) {
        if (displayId <= 0 || pid <= 0 || packageName.isNullOrBlank()) return
        synchronized(contentPackages) { contentPackages["$displayId:$pid"] = packageName }
    }

    /** 这块屏上最近认出来的 App；从没认出来过就是 null。 */
    fun contentPackage(displayId: Int, pid: Int): String? =
        synchronized(contentPackages) { contentPackages["$displayId:$pid"] }

    /**
     * 本轮刚刚亲手建了一块屏，还没告诉代理（他 2026-10-26 22:20 的要求：ADB 模式下建屏这件事
     * 要在代理的回答里看得见，好跟普通无障碍模式下的 GUI 操作区分开）。
     *
     * 只记"亲手建的"：认领一块上一轮留下来的屏不算建屏，报一次"正在创建虚拟屏"就是假话。
     */
    private val displayJustCreated = AtomicBoolean(false)

    /** 建屏命令此刻还在路上：这一段就是用户看到的"界面像卡住了"，值得让代理说一句。 */
    fun peekDisplayCreating(): Boolean = ensureInFlight

    /** 取走"刚建好"这一次通知：同样是一次只说一遍。 */
    fun takeDisplayCreatedNotice(): Boolean = displayJustCreated.getAndSet(false)

    /**
     * 工具结果里那一格 `display_phase` 的取值，给代理一句可以说给用户听的事实：
     * `creating`＝建屏命令还在路上（用户此刻看到的"没反应"就是它）；`created`＝这块屏是刚刚亲手建出来的；
     * `held`＝屏早就在，这一轮只是接着用；`off`＝没有屏也不在建。
     */
    fun displayPhase(): String = when {
        peekDisplayCreating() -> "creating"
        takeDisplayCreatedNotice() -> "created"
        display.value?.isHolding == true -> "held"
        else -> "off"
    }

    /**
     * 「打开虚拟屏」的协作握手。三件事共用这一把锁：在途屏上动作计数、排队标记、阶段。
     *
     * 为什么不让代理停在 `runController.pause()` 那种检查点上：那套暂停会连模型流一起卡住
     * （SSE 读取里也有检查点），思考会被掐断；而用户要的恰恰是"想完这一步、别动手、等我搬完"。
     * 这里只在**动作边界**等，模型请求一次都不碰。
     */
    private val handshakeLock = Any()

    /** 代理手上正在进行的"会落到屏上"的动作数（取树、手势、输入、启屏）。只有它是 0 才允许当场搬。 */
    private var displayActionsInFlight = 0

    /** 用户点了「打开虚拟屏」但还在等代理收尾：搬运排到那一次动作结束之后，见 [endDisplayAction]。 */
    @Volatile
    private var parkPending = false

    /** 点下「打开虚拟屏」的时刻，用来判断"这一批动作是不是该切了"，见 [PARK_CUT_BATCH_MAX_MS]。 */
    @Volatile
    private var parkRequestedAtMs = 0L

    /**
     * 还开着的批次：运行标识 → 这一批还剩几条没跑完。空 = 没有批次。
     *
     * 搬运默认等到批次结束：模型可能把"按一串键"发成一批十个点击，在中间搬走等于把这一笔计划
     * 撕成两半。批次由 `AgentLoop` 在整批执行前后告知，见 [beginToolBatch] / [endToolBatch]。
     *
     * 按运行分开（多会话 3.3.4，同时在跑的运行上限 8）：两批动作会交错进行，共用一个计数器会把
     * 某一批中间那一步当成"最后一步"（少回一份完整节点树，模型就在没看清界面的情况下继续猜），
     * 也会把已经跑完的批次记成还开着（搬运一直等不到干净边界）。
     */
    private val toolBatches = mutableMapOf<String, Int>()
    private val toolBatchGenerations = mutableMapOf<String, Long>()

    fun toolBatchGeneration(runId: String): Long = synchronized(handshakeLock) {
        toolBatchGenerations[runId] ?: 0L
    }

    fun releaseToolRun(runId: String) {
        endToolBatch(runId)
        synchronized(handshakeLock) { toolBatchGenerations.remove(runId) }
    }

    /**
     * 第几批工具调用：每开始新的一批就 +1。代理层用它把"这条回复里剩下的调用"一次判死——
     * 同一批出自同一份旧观察，模型又只有在这一批结果全部回去之后才看得到新界面。
     */
    @Volatile
    var toolBatchGeneration = 0L
        private set

    @Volatile
    private var parkPhase = ParkPhase.IDLE

    /** 搬完后留给代理下一次工具调用的交接说明；只发一次，见 [takeParkHandoff]。 */
    private val pendingHandoff = AtomicReference<ParkHandoff?>(null)

    /**
     * 应用正停在用户主屏上、这一轮还活着：任务要停在两次动作之间等他点「继续」或「结束」。
     *
     * 谁开的这一趟都算——他自己点「打开虚拟屏」，还是代理请求、他在确认框里批的。落地的效果一样：
     * 那块屏上此刻有他的手指，代理再动手就是当着他的面乱点（他 2026-10-27 上午实测到的正是这一条：
     * 搬过去了，代理照旧在主屏上连点）。停在这里而不是把"该收手"写成一句话指望模型自觉：
     * 结果不递回去，它就发不出下一步。
     */
    @Volatile
    private var handoverOpen = false

    /** 这一趟交接是谁起的：true = 代理请求（`return_to_main_screen`），false = 用户点菜单。 */
    @Volatile
    private var handoverByAgent = false

    /**
     * 第几趟交接：从"没在等"变成"在等"的那一下 +1，同一趟交接期间不变。
     *
     * 多会话（3.3.4，同时在跑的运行上限 8）之后，同一块主屏上可能同时停着好几趟运行。交接卡按代号
     * 只发一张：代号相同就是同一趟交接，后来的运行并进同一张卡，他点一次「继续」全部放行。
     * 一人一张的话他会看到几张一模一样的卡，而点一次只解一架。
     */
    @Volatile
    var handoverEpisode = 0L
        private set

    @Volatile
    var endedHandoverEpisode = -1L
        private set

    /** 哪一趟交接已经发过回屏命令了：只有第一个答复的人敲 socket，其余的跟着等同一份结果。 */
    private var handoverResumeClaimedEpisode = -1L
    private val handoverResumeLock = Mutex()
    private var handoverResumeResult = false
    private val unparkRequests = AtomicInteger(0)

    /**
     * 搬运代号：每**开始**一次屏间迁移就 +1，代理工具用它判断自己手里的坐标还算不算数。
     *
     * 为什么必须在搬运开始的那一刻加、而不是等回执：迁移本身要几百毫秒，这期间模型可能已经把下一步
     * 动作发出来了。等回执才改代号的版本里，那一步用的是迁移前那块屏的坐标，却没人拦它——
     * 虚拟屏与主屏的 App 布局并不重合（23:07 那两轮实测：同一台计算器，屏内点的 y 落在 1374/2022，
     * 搬到主屏之后模型重新观察打的却是 1536/2184），照旧坐标打过去就是点错地方。
     * 先改代号，最坏是这一步被拒、让模型重看一屏；绝不让它打到看不见的屏上。
     */
    @Volatile
    var coordinateEpoch = 0L
        private set

    /**
     * 声明"从这一刻起，之前观察到的屏幕坐标与节点序号不再作数"。
     *
     * 屏与屏之间同一个 App 的布局并不重合（实测同一台计算器：虚拟屏里 y=1374/2022，搬到主屏后
     * y=1536/2184），所以只要任务在两块屏之间挪过，旧观察打过去就是点错地方。这里只改代号、不发命令：
     * 谁在搬运，谁在搬运**开始**的那一刻调它——等回执就晚了，那期间模型已经能把下一步发出去。
     * 工具层比对代号，作废的那一步返回 `DISPLAY_MOVED` 并要求重新观察。
     */
    fun invalidateCoordinateFrame(reason: String) {
        val epoch = synchronized(handshakeLock) { ++coordinateEpoch }
        AndroidAgentLogger.info(
            "Virtual display coordinate frame invalidated reason=$reason epoch=$epoch",
        )
    }

    fun initialize(context: Context) {
        if (scope != null) return
        appContext = context.applicationContext
        val created = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        scope = created
        created.launch {
            VirtualScreenSettingsRepository.settingsFlow().collect { latest ->
                val changed = latest != settings.value
                settings.value = latest
                if (changed) enforceSettings()
                // 上游画布路由只看 SharedPreferences；旧版顶层开关留下的值与这一页不一致时，
                // 以这一页为准把上游那份对齐（首次启动也会走到这里）。
                mirrorUpstreamCanvasFlag(latest.enabled)
            }
        }
        created.launch {
            runCatching { reconcileOnStartup() }
                .onFailure { throwable ->
                    AndroidAgentLogger.warn(
                        "Virtual display startup reconcile skipped: type=${throwable.javaClass.simpleName}",
                    )
                }
        }
        created.launch {
            while (true) {
                runCatching { enforceSettings() }
                    .onFailure { throwable ->
                        AndroidAgentLogger.warn(
                            "Virtual display watchdog skipped: type=${throwable.javaClass.simpleName}",
                        )
                    }
                delay(WATCHDOG_INTERVAL_MS)
            }
        }
    }

    /**
     * 一次运行开始：这是"该建屏"的唯一信号。
     *
     * 降载中还挂着的那个 App 顺手搬回去：`parked` 还成立时 `peek` 按没有屏处理，这一轮的动作会打到
     * 用户主屏上那个 App 上。这条只能异步发（调用方是服务启动线程，不能在上面敲 socket），所以
     * 最坏有一秒左右的窗口代理还在主屏上干活，回执一到就跟着 App 回到虚拟屏。
     */
    fun onRunStarted() {
        synchronized(handshakeLock) {
            runGeneration++
            runActive = true
        }
        // 新一轮要用屏：上一轮留下的"等他看完再关"到此作废。
        closeAfterUnpark = false
        // 上一轮结束前留下的交接说明不能带进新的一轮：新的一轮会重新观察，旧说明只会误导。
        pendingHandoff.set(null)
        // 上一轮停在「等他点继续」上没等到答复就结束的：那一趟等待随那一轮一起作废，
        // 新一轮是他自己起的，不该开局就又被一张卡拦住。App 真要回来，下面那条 unpark 会处理。
        handoverOpen = false
        handoverByAgent = false
        // 同理，上一轮攒下的"用户动过手"也不作数：新一轮的第一次观察本来就在那之后。
        pendingMirrorTouches.set(0)
        synchronized(handshakeLock) {
            parkPending = false
            parkRequestedAtMs = 0L
            toolBatches.clear()
            toolBatchGenerations.clear()
            // 上一轮排着但没搬的班必须在这里收掉：留着 WAITING_AGENT 会让下一轮每一步动作都先白等一轮。
            // 真正在落地的搬运不动它，它自己收尾时会把相位放回 IDLE。
            if (parkPhase != ParkPhase.MOVING) parkPhase = ParkPhase.IDLE
        }
        if (parkedDisplayId() != null) requestUnpark("run-start")
        if (settings.value.enabled) requestEnsure("run-start")
    }

    /**
     * 一次运行结束松开引用，接下来看用户选的是哪一档。
     *
     * 「用完即弃」（保留时长为 0）意味着这次运行一结束屏就该没了，所以在这里直接收；其余档位
     * 交给闲置窗口——他把时长调到 10 分钟通常是要在屏上继续做 GUI 操作，我们在这一刻替他抽掉屏
     * 就是帮倒忙。开关已经被关掉的场合也一起收：那是用户明确不许留屏。
     *
     * 排队中的降载只在屏还要留下的时候补做：运行刚结束就是最干净的动作边界，这时候代理手里没有
     * 半成品动作。用完即弃那一档不能直接把它丢掉——用户点「打开虚拟屏」就是在说"我要看这个 App"，
     * 那一下比"用完即弃"更明确；先让搬运落地，等他离开主屏再关屏（见 [closeAfterUnpark]）。
     */
    fun onRunFinished() {
        runActive = false
        val parkState = synchronized(handshakeLock) {
            val queued = parkPending
            val moving = parkPhase == ParkPhase.MOVING
            parkPending = false
            parkRequestedAtMs = 0L
            // 批次可能因为取消/异常没走到 endToolBatch；这里清空，别让下一轮无法当场搬。
            toolBatches.clear()
            toolBatchGenerations.clear()
            // 排着队没搬的班到此为止；正在落地的搬运不动它，它收尾时自己会放回 IDLE。
            if (parkPhase != ParkPhase.MOVING) parkPhase = ParkPhase.IDLE
            queued to moving
        }
        val parkWasQueued = parkState.first
        // 这一轮已经结束，交接说明没有收件人了；留着只会让下一轮开头多一句过时的话。
        pendingHandoff.set(null)
        // 停在交接里等答复的那一趟随这一轮一起结束（走到这里说明它没等到，或被取消）。
        // 屏不跟着毁：下面那一档看到 `parked` 会把关屏推到 App 回到屏里之后，他主屏上的东西不受影响。
        handoverOpen = false
        val current = settings.value
        if (!current.enabled) {
            // 用户明确关了虚拟屏：无论搬不搬，屏都不该留。
            closeAfterUnpark = false
            requestClose()
            return
        }
        if (VirtualScreenPolicy.isDiscardAfterRun(current)) {
            if (parkWasQueued || parkState.second) {
                closeAfterUnpark = true
                // 运行结束本身就是最干净的动作边界：用户这一下点得晚，就在这一刻补做。
                if (parkWasQueued) scope?.launch { tryMoveOut() }
                return
            }
            if (display.value?.parked == true) {
                // 账本说还在降载中。跟一眼设备（他可能刚离开主屏、App 已经自己回屏了）：
                // 真的还在看就等它收回来再关，已经收回来了 trackPark 会立刻把这屏关掉。
                closeAfterUnpark = true
                trackPark()
                return
            }
            if (mirrorViewers > 0) {
                // 映射屏那一档没有搬运可等，看着画面的人只有这一页自己知道什么时候走：
                // 等 closeMirrorViewer 收到最后一位再关。
                closeAfterUnpark = true
                return
            }
            closeAfterUnpark = false
            requestClose()
            return
        }
        if (parkWasQueued) scope?.launch { tryMoveOut() }
    }

    /**
     * 这块屏上的 App 此刻是不是被降载到了用户主屏上。[AgentDisplayTarget.peek] 用它决定"有没有屏"。
     *
     * 认的是账本里的屏号而不是"有没有降载"这件事本身：账本旧了、或者那块屏已经换成别的了，
     * 都不能继续把现在的屏当降载中的屏——那会把代理的动作留在主屏上出不去。
     */
    fun isParkedOn(displayId: Int): Boolean = parkedDisplayId() == displayId

    private fun parkedDisplayId(): Int? = display.value?.let { if (it.parked) it.displayId else null }

    /**
     * 「打开虚拟屏」按设置分派：映射屏只看，打开屏真搬。
     *
     * 三种结论是给界面分流的，不是给它读细节的：`MAPPED`/`UNAVAILABLE` 都退回小窗页（那一页自己会
     * 说清楚是"设置成只看"还是"现在没屏"），`PARKED` 什么都不用做，`QUEUED` 只该说一句"等这一步做完"。
     *
     * [forceMove] 是给代理那条「请求回主屏」用的：他已经在确认框里亲手批过一次"把这个 App 交给我"，
     * 这时"映射屏只看"那条设置不能再替他否决自己的请求（他 2026-10-27 上午实测就是卡在这里——批了、
     * 没反应）。设置只管他自己点菜单时想要哪一种。
     */
    suspend fun openFromMenu(forceMove: Boolean = false): ParkOutcome = withContext(Dispatchers.IO) {
        if (!forceMove && !settings.value.opensOnMainScreen) return@withContext ParkOutcome.MAPPED
        // 收尾关屏正在路上：屏马上就没，这一趟搬运注定失败，还会让他先白等一层"正在打开"。
        if (closing) return@withContext ParkOutcome.UNAVAILABLE
        // 谁起的这一趟决定后面两张说明怎么写：代理请求的那一趟，搬完就该收手等他；
        // 他自己点菜单那一趟，本来就是他把 App 拿过去看。
        handoverByAgent = forceMove
        val state = AdbDisplayHolder.readState()
        display.value = state
        when {
            state == null || !state.isAlive() -> ParkOutcome.UNAVAILABLE
            state.parked -> {
                // App 早就在他主屏上了：这一轮要动的是他手上的东西，照样停在这里等他答复。
                if (runActive) openHandover("menu-already-parked")
                trackPark()
                ParkOutcome.PARKED
            }
            // 代理正在跑：手上没有在途动作、也没有一批没跑完的动作，就当场搬（多半在等模型，
            // 思考一点不打断）；否则排到边界——绝不在一次手势、一棵树或一批连点的中途搬走那块屏。
            //
            // 代理自己请求的那一趟（[forceMove]）不等批次：那一批动作出自同一份旧观察，搬走之后
            // 代号会把它们全部拦下（`DISPLAY_MOVED`），这正是他要的结果——他已经批准"把这个 App
            // 交给我"，剩下的连点本来就该作废。排队反而会让"停下来等他"晚一批才生效。
            runActive -> {
                val moveNow = synchronized(handshakeLock) {
                    parkPending = true
                    parkRequestedAtMs = SystemClock.elapsedRealtime()
                    if (displayActionsInFlight == 0 && (toolBatches.isEmpty() || forceMove)) {
                        true
                    } else {
                        // 别把正在落地的搬运打成"排队"：那一趟收尾时会自己补发这一次。
                        if (parkPhase != ParkPhase.MOVING) parkPhase = ParkPhase.WAITING_AGENT
                        false
                    }
                }
                if (moveNow) {
                    when (tryMoveOut()) {
                        MoveOutcome.MOVED -> return@withContext ParkOutcome.PARKED
                        MoveOutcome.NOTHING_TO_MOVE -> return@withContext ParkOutcome.EMPTY
                        // 真搬失败了（没屏、没回执）：notice 里已经有原因，别用"正在打开"盖掉它。
                        MoveOutcome.FAILED -> return@withContext ParkOutcome.UNAVAILABLE
                        // 另一次搬运正占着锁（连点了两下）：等它收尾再补这一下，别把这次点击丢了。
                        MoveOutcome.BUSY -> requestMoveOut()
                    }
                }
                // 不管是排在一批动作后面，还是在等另一趟搬运，都得有个到点的兜底，
                // 否则那个排队标记会一直挂着，代理之后每一步动作都要先白等一轮。
                scheduleParkFallback()
                notice.value = PARK_WAITING_NOTICE
                ParkOutcome.QUEUED
            }
            else -> when (tryMoveOut()) {
                MoveOutcome.MOVED -> ParkOutcome.PARKED
                MoveOutcome.NOTHING_TO_MOVE -> ParkOutcome.EMPTY
                else -> ParkOutcome.UNAVAILABLE
            }
        }
    }

    /**
     * 观看页进页登记。与 [closeMirrorViewer] 成对，由那一页的 `DisposableEffect` 调用。
     *
     * 只管"有没有人在看"这一件事，不发命令、不建屏：取帧那条路本来就会经
     * [AgentDisplayTarget.find] 报一次"这块屏正被用上"，续期跟着它走（见 VirtualScreenCapture）。
     */
    fun openMirrorViewer() {
        mirrorViewers++
        AndroidAgentLogger.info("Virtual display mirror viewers=$mirrorViewers")
    }

    /**
     * 观看页离页登记；最后一位走掉时，欠他的那次收尾关屏才补上。
     *
     * 计数而不是布尔：连着进两次页面（返回又进去）会交叠，布尔在第一次 onDispose 就把还在看的那位
     * 算成了离开。
     */
    fun closeMirrorViewer() {
        if (mirrorViewers > 0) mirrorViewers--
        AndroidAgentLogger.info("Virtual display mirror viewers=$mirrorViewers")
        if (mirrorViewers > 0) return
        val created = scope ?: return
        created.launch {
            delay(VIEWER_CLOSE_SETTLE_MS)
            finishDeferredClose()
        }
    }

    /**
     * 观看页把一块面挂上了：请设备侧把虚拟屏的出画面换到这块面上。
     *
     * 换面成没成只认账本的 `surface`：命令写进去只证明被受理（与"建屏回执"同一条口径）。
     * 任何一步没成都不抛，`FAILED` 交给页面——页面接着走逐帧截屏，兜底不许静默失效。
     */
    fun beginMirrorStream(token: String, identity: VirtualDisplayIdentity) {
        if (!isIdentityCurrent(identity)) {
            AndroidAgentLogger.debug { "Mirror stream offer ignored stale identity=$identity" }
            return
        }
        // 新令牌（新的一块面）或者上一次已经明确收工（页面重开）：重试次数重新算，
        // 否则上一页用掉的四次机会会让这一页一次都不再试。
        if (streamToken != token || streamIdentity != identity || mirrorStream.value == MirrorStreamState.OFF) {
            streamToken = token
            streamIdentity = identity
            streamAttempts = 0
            streamAttemptTarget = ""
            streamFrameSeen = false
            streamWindowFrames = 0
            streamWindowStartMs = 0L
        }
        if (streamAttempts >= STREAM_RETRY_MAX + 1) return
        streamAttempts++
        streamLastAttemptMs = System.currentTimeMillis()
        mirrorStream.value = MirrorStreamState.ATTACHING
        val created = scope ?: run {
            mirrorStream.value = MirrorStreamState.FAILED
            return
        }
        created.launch(Dispatchers.IO) {
            streamCommandMutex.withLock {
                if (!isStreamCurrent(token, identity)) return@withLock
                val written = AdbDisplayHolder.offerSurface(token)
                if (!isStreamCurrent(token, identity)) return@withLock
                if (!written) {
                    AndroidAgentLogger.info("Mirror stream offer not written")
                    mirrorStream.value = MirrorStreamState.FAILED
                    return@withLock
                }
                val deadline = System.currentTimeMillis() + STREAM_ATTACH_TIMEOUT_MS
                while (System.currentTimeMillis() < deadline) {
                    val read = AdbDisplayHolder.readStateReported()
                    if (!isStreamCurrent(token, identity)) return@withLock
                    if (read is AdbDisplayRead.Known) {
                        if (read.state.pid != identity.ownerPid || read.state.displayId != identity.displayId) {
                            return@withLock
                        }
                        display.value = read.state
                        when (read.state.surface) {
                            AdbDisplayState.SURFACE_STREAM -> {
                                AndroidAgentLogger.info(
                                    "Mirror stream attached display=${read.state.displayId}; waiting for first frame",
                                )
                                return@withLock
                            }
                            AdbDisplayState.SURFACE_FAILED -> {
                                AndroidAgentLogger.info("Mirror stream failed: ${read.state.surfaceError}")
                                mirrorStream.value = MirrorStreamState.FAILED
                                return@withLock
                            }
                        }
                    }
                    delay(STREAM_ATTACH_POLL_MS)
                }
                AndroidAgentLogger.info("Mirror stream attach timed out")
                mirrorStream.value = MirrorStreamState.FAILED
            }
        }
    }

    /**
     * 观看页那块面上真到了一帧。这是"画面在过来"的唯一实证，[MirrorStreamState.LIVE] 只认它。
     *
     * 令牌要跟上：页面重建/转屏时新旧两块面会交叠，旧面晚到的最后一帧不许把新页面标成 LIVE。
     */
    fun noteMirrorFrame(token: String?) {
        if (token == null || token != streamToken) return
        val identity = streamIdentity ?: return
        if (!isIdentityCurrent(identity)) return
        if (MirrorSurfaceBroker.current()?.token != token) return
        streamFrameSeen = true
        if (mirrorStream.value != MirrorStreamState.LIVE) {
            streamAttempts = 0
            mirrorStream.value = MirrorStreamState.LIVE
            AndroidAgentLogger.info(
                "Mirror stream live (first frame) after=${System.currentTimeMillis() - streamLastAttemptMs}ms",
            )
            streamWindowFrames = 0
            streamWindowStartMs = 0L
        }
        // 帧率账本：每 5 秒一条。静止画面不出帧是正常的（合成器只在内容变化时给帧），
        // 所以这行只回答"动起来时实际到了多少帧"，不拿来判活。
        val now = SystemClock.elapsedRealtime()
        if (streamWindowStartMs == 0L) streamWindowStartMs = now
        streamWindowFrames++
        val span = now - streamWindowStartMs
        if (span >= STREAM_FPS_WINDOW_MS) {
            AndroidAgentLogger.info(
                "Mirror stream frames=$streamWindowFrames span_ms=$span " +
                    "fps=${streamWindowFrames * 1000 / span} display=${display.value?.displayId}",
            )
            streamWindowFrames = 0
            streamWindowStartMs = now
        }
    }

    /**
     * 页面走了：让屏回到"只给代理用"。
     *
     * 只有"这一条还是当前挂出去的那块面"才发命令——转屏/重建时新旧两代页面会交叠，
     * 晚到的那一次清理不许把新页面的画面抹掉。
     */
    fun endMirrorStream(token: String) {
        if (!MirrorSurfaceBroker.clear(token)) return
        streamToken = ""
        streamIdentity = null
        streamFrameSeen = false
        streamWindowFrames = 0
        streamWindowStartMs = 0L
        mirrorStream.value = MirrorStreamState.OFF
        val created = scope ?: return
        created.launch(Dispatchers.IO) {
            streamCommandMutex.withLock {
                // 新一代已经先挂上了：旧一代的晚到清理绝不能把新一代的输出面收走。
                if (streamToken.isNotEmpty()) return@withLock
                AdbDisplayHolder.dropSurface()
            }
        }
    }

    private fun isStreamCurrent(token: String, identity: VirtualDisplayIdentity): Boolean =
        streamToken == token && streamIdentity == identity &&
            MirrorSurfaceBroker.current()?.token == token && isIdentityCurrent(identity)

    private fun isIdentityCurrent(identity: VirtualDisplayIdentity): Boolean {
        val state = display.value ?: return false
        return state.isHolding && state.isAlive() && !state.parked &&
            state.pid == identity.ownerPid && state.displayId == identity.displayId &&
            VirtualScreenCoordinator.identityFor(state) == identity
    }

    /**
     * 账本说 `surface:stream` 时，推流这条路才算活着——**以设备侧回读为准**：
     * 持有者退出、换过一代持有者、或者它自己换回去了，这一页都要立刻退回逐帧截屏。
     * 反过来，失败之后隔一阵再试一次：换面这一下可能只是赶上了 App 忙。
     */
    private fun reconcileMirrorStream(state: AdbDisplayState) {
        val offer = MirrorSurfaceBroker.current()
        val identity = offer?.identity
        val sameIdentity = identity != null && state.pid == identity.ownerPid &&
            state.displayId == identity.displayId && identityFor(state) == identity
        // 心跳也要在：持有者死了之后账本最后一行仍是 `surface:stream`，可那块画面上一个字节都不会再更新。
        // 只认"屏还说在推流"不够，得是"推流的那个还活着"。
        val live = sameIdentity && state.surface == AdbDisplayState.SURFACE_STREAM &&
            state.isAlive() && !state.parked
        if (live) {
            // 设备侧说在推流只能把状态带到 ATTACHING 为止：真正有没有画面，只认这一页收到过帧。
            if (mirrorStream.value != MirrorStreamState.LIVE && streamFrameSeen && streamToken == offer?.token) {
                streamAttempts = 0
                mirrorStream.value = MirrorStreamState.LIVE
            }
            return
        }
        if (mirrorStream.value == MirrorStreamState.LIVE) {
            AndroidAgentLogger.info("Mirror stream ended by device: surface=${state.surface}")
            mirrorStream.value = MirrorStreamState.FAILED
        } else if (mirrorStream.value == MirrorStreamState.ATTACHING &&
            System.currentTimeMillis() - streamLastAttemptMs > STREAM_ATTACH_TIMEOUT_MS
        ) {
            // 面挂出去之后设备侧又换回去了，或者持有者换了一代：ATTACHING 不许无限挂着，
            // 交回逐帧截屏并按重试规则再试。
            AndroidAgentLogger.info("Mirror stream attach lost: surface=${state.surface}")
            mirrorStream.value = MirrorStreamState.FAILED
        }
        if (mirrorStream.value != MirrorStreamState.FAILED) return
        if (!state.isAlive() || !state.isHolding || state.parked) return
        val target = "${state.pid}:${state.displayId}"
        if (target != streamAttemptTarget) {
            streamAttemptTarget = target
            streamAttempts = 0
        }
        if (streamAttempts > STREAM_RETRY_MAX) return
        if (System.currentTimeMillis() - streamLastAttemptMs < STREAM_RETRY_INTERVAL_MS) return
        val current = MirrorSurfaceBroker.current() ?: return
        if (current.identity.ownerPid != state.pid || current.identity.displayId != state.displayId) return
        beginMirrorStream(current.token, current.identity)
    }

    /**
     * 代理侧：一次"会落到屏上"的动作开始前调用。搬运正在落定时先等它（有上限），再把自己记为在途。
     *
     * 挡在动作**前面**而不是在模型请求里，是有意的：模型这一轮可以照常想完、照常把工具调用发出来，
     * 只是那一步不会在搬运中途落到屏上。等完搬运之后，旧观察的坐标由 `displayMoveGuard` 在派发前拒掉，
     * 所以不存在"点到一半"的中间态。
     */
    fun beginDisplayAction(timeoutMs: Long): Boolean {
        val startedAt = SystemClock.elapsedRealtime()
        val deadline = startedAt + timeoutMs
        while (true) {
            synchronized(handshakeLock) {
                if (!parkBlocksAction()) {
                    displayActionsInFlight++
                    // 只有真被搬运挡住过才落盘：平时这一段是 0 毫秒，写下来只会刷满诊断文件。
                    val waited = SystemClock.elapsedRealtime() - startedAt
                    if (waited > 0L) {
                        AndroidAgentLogger.info(
                            "Virtual display action waited for park settle: waited_ms=$waited " +
                                "budget_ms=$timeoutMs",
                        )
                    }
                    return true
                }
            }
            if (SystemClock.elapsedRealtime() >= deadline) {
                AndroidAgentLogger.warn("Virtual display settle timed out after ${timeoutMs}ms; action not dispatched")
                return false
            }
            Thread.sleep(PARK_SETTLE_POLL_MS)
        }
    }

    /**
     * 这一步动作要不要先等搬运。调用方必须持有 [handshakeLock]。
     *
     * 只在两种时候等：搬运已经在落地（[ParkPhase.MOVING]），或者它已经排到"没有在途动作、没有批次"
     * 的空当上、马上就会发——后者就是"点下与动作开始撞在同一瞬间"的那条缝。
     *
     * **批次里不等**：`parkPending` 排在批次后面时，这一批剩下的动作必须照常跑完（它们本来就是对
     * 同一块屏算好的坐标），等在每一个动作前面只会让这一批拖成几十秒。
     */
    private fun parkBlocksAction(): Boolean =
        closing || (settings.value.enabled && ensureInFlight) ||
            parkPhase == ParkPhase.MOVING || unparkRequests.get() > 0 ||
            (parkPending && displayActionsInFlight == 0 && toolBatches.isEmpty())

    /**
     * 代理侧：一次屏上动作收尾。正好是用户点了「打开虚拟屏」、而搬运在等这次动作的时候，就在这里发搬运。
     *
     * 一批动作还没跑完就先不搬（见 [PARK_CUT_BATCH_MAX_MS]）：这批坐标本来就是对同一份观察算出来的，
     * 让它们在原屏上跑完，落点全对；中途搬走才是把它们撕成两半。只有等过了上限才在动作边界切开，
     * 批里剩下的调用交给 [coordinateEpoch] 拦下。
     *
     * 发在后台协程里：代理线程只负责报一句"我下屏了"，不替搬运的数百毫秒买单。
     */
    fun endDisplayAction() {
        val moveNow = synchronized(handshakeLock) {
            if (displayActionsInFlight > 0) displayActionsInFlight--
            parkPending && displayActionsInFlight == 0 && batchMayYield()
        }
        if (moveNow) requestMoveOut()
    }

    /**
     * 代理侧：模型一口气发来的那一批工具调用开始执行。
     *
     * 只在整批前后报一声，不逐条介入：批次是模型的一次完整计划，搬运等它跑完再动那块屏。
     * [runId] 是这一批的主人——同时在跑的好几趟各有各的批次，互不顶掉。
     */
    fun beginToolBatch(runId: String, toolCount: Int = 1) {
        synchronized(handshakeLock) {
            toolBatches[runId] = toolCount.coerceAtLeast(1)
            toolBatchGeneration++
            toolBatchGenerations[runId] = toolBatchGeneration
        }
    }

    /** 代理侧：这一批里又跑完了一条。只用于判断"是不是最后一条"。 */
    fun noteToolCompleted(runId: String) {
        synchronized(handshakeLock) {
            val remaining = toolBatches[runId] ?: return
            if (remaining > 0) toolBatches[runId] = remaining - 1
        }
    }

    /**
     * 这一条是不是它那一批的最后一条。拿不到批次信息时按"是"处理：
     * 多回一份节点只是多花点 token，少回一份却会让模型在没看清界面的情况下继续猜。
     */
    fun lastToolInBatch(runId: String): Boolean = synchronized(handshakeLock) {
        (toolBatches[runId] ?: return true) <= 1
    }

    /**
     * 代理侧：这批工具调用跑完了。搬运要是还排着队，这里就是最干净的动作边界。
     */
    fun endToolBatch(runId: String) {
        val moveNow = synchronized(handshakeLock) {
            toolBatches.remove(runId)
            parkPending && toolBatches.isEmpty() && displayActionsInFlight == 0
        }
        if (moveNow) requestMoveOut()
    }

    /**
     * 批次能不能在这一下让出去：所有运行都没有开着的批次，或者用户已经等过了 [PARK_CUT_BATCH_MAX_MS]。
     * 调用方必须持有 [handshakeLock]。
     */
    private fun batchMayYield(): Boolean =
        toolBatches.isEmpty() ||
            SystemClock.elapsedRealtime() - parkRequestedAtMs >= PARK_CUT_BATCH_MAX_MS

    /**
     * 搬运落地后交给代理的下一次工具调用：App 到了主屏、可能被系统重建、被拦下的那一步要重看。
     *
     * 只发一次——再往后界面已经稳定，重复提醒只会每轮多花一段上下文。
     */
    fun peekParkHandoff(): ParkHandoff? = pendingHandoff.get()

    fun takeParkHandoff(): ParkHandoff? = pendingHandoff.getAndSet(null)

    /**
     * 交接还开着吗：应用仍在用户主屏上，且这一轮还活着。
     *
     * 三个条件缺一不可——`handoverOpen` 只说"搬出去过"，屏可能已经被设备侧收回去了（他离开主屏），
     * 那时候代理该照常干活；运行也可能已经在他答复之前就结束（取消/失败），那已经没有收件人。
     */
    fun handoverIsOpen(): Boolean = handoverOpen && runActive && display.value?.parked == true

    /**
     * 交接开张：把"应用正停在用户主屏上、等他答复"这件事立起来，并给这一趟发一个代号。
     *
     * 只在从"没在等"变成"在等"的那一下换代号。同一趟交接期间反复调用（例如他又点了一次「打开虚拟屏」，
     * 或搬运失败重搬）沿用旧代号，等待卡就不会在屏幕上长出一排一模一样的。
     */
    private fun openHandover(reason: String) {
        val opened = synchronized(handshakeLock) {
            val opened = !handoverOpen
            handoverOpen = true
            if (opened) {
                handoverEpisode++
                handoverResumeClaimedEpisode = -1L
                handoverResumeResult = false
            }
            opened
        }
        AndroidAgentLogger.info(
            "Virtual display handover ${if (opened) "opened" else "reopened"} " +
                "episode=$handoverEpisode reason=$reason by=${if (handoverByAgent) "agent" else "menu"} " +
                "package=${display.value?.parkPackage.orEmpty().take(40)}",
        )
    }

    /** 这一趟是谁起的，用于等待卡上那句"是你要回来的还是他要过去的"。 */
    fun handoverByAgentRequest(): Boolean = handoverByAgent

    /** 等待卡的正文：只说这一趟停下来等的到底是什么。 */
    fun handoverDetail(): String {
        val app = display.value?.parkPackage.orEmpty().takeIf { it.isNotBlank() }
        return if (handoverByAgent) {
            "代理已将${app?.let { "「$it」" } ?: "该应用"}切换到主屏，本轮操作已暂停，等待用户答复。" +
                "「继续」= 应用回到虚拟屏，代理从暂停处继续执行；「结束」= 用户确认该步骤已完成，本轮按完成收尾。"
        } else {
            "用户刚把${app?.let { "「$it」" } ?: "该应用"}切换到主屏，代理已暂停本轮操作，等待用户答复。" +
                "「继续」= 应用回到虚拟屏，代理从暂停处继续执行；「结束」= 用户确认该步骤已完成，本轮按完成收尾。"
        }
    }

    // 同一趟答复共享回执；旧答复和读失败都不能解除新的交接。
    suspend fun resumeHandover(episode: Long): Boolean = withContext(Dispatchers.IO) {
        handoverResumeLock.withLock {
            val claimed = synchronized(handshakeLock) {
                if (episode != handoverEpisode || !runActive) return@withContext false
                if (handoverResumeClaimedEpisode == episode) true
                else {
                    if (!handoverOpen) return@withContext false
                    handoverResumeClaimedEpisode = episode
                    handoverResumeResult = false
                    false
                }
            }
            if (claimed) return@withContext handoverResumeResult
            val returned = unpark("handover-resume")
            synchronized(handshakeLock) {
                if (episode != handoverEpisode || !runActive) return@withContext false
                handoverResumeResult = returned
                if (returned) handoverOpen = false
            }
            AndroidAgentLogger.info("Virtual display handover resume episode=$episode returned=$returned")
            returned
        }
    }

    /**
     * 他点了「结束」= 在他看来这件事做完了。交接关掉、应用留在他那块屏上，屏也不去动它。
     *
     * 这里不发取消、也不让屏跟着没：那一套会把他手上的应用沉到主屏任务栈底部。给代理的那句
     * "按完成收尾"由调用方递，它说完这一轮正常结束，`onRunFinished` 看到 `parked` 会把关屏推到
     * 应用回到屏里之后。
     *
     * 必须真的把 [handoverOpen] 关掉：同一趟交接里几趟运行都收到「结束」，谁先到谁关，后面的空跑——
     * 不关的话代理在本轮结束前再发一次任何调用（哪怕只是写一条记忆）又会撞开一张一模一样的卡，
     * 他已经答过了。
     */
    fun endHandover(episode: Long = handoverEpisode) {
        synchronized(handshakeLock) {
            if (episode != handoverEpisode || !handoverOpen) return
            handoverOpen = false
            endedHandoverEpisode = episode
            pendingHandoff.set(null)
            handoverResumeClaimedEpisode = episode
            handoverResumeResult = false
        }
        AndroidAgentLogger.info("Virtual display handover ended by=user episode=$episode")
    }

    /**
     * 观察边界上的兜底：用户点「打开屏」的那一瞬间恰好有一次动作在途，而那一次动作就是取树——
     * 搬完再取，手里这份树从一开始就属于新屏，不会有半份旧坐标。
     *
     * 主路径是 [endDisplayAction]：在途动作一收尾就发搬运，不等"下一次观察"。留下这一条覆盖
     * "点下与动作开始撞在同一瞬间"的窗口——那种时候 [beginDisplayAction] 已经把我们记成在途，
     * [endDisplayAction] 要等这次取树结束才发搬运，而这条能在取树之前就地搬完。
     *
     * 批次里不切：一次 observe 之后往往跟着同一批算好的点击，在取树前搬走等于把整批作废。
     */
    fun flushPendingPark(toolName: String) {
        if (!parkPending || toolName !in PARK_SAFE_BOUNDARIES) return
        val mayMove = synchronized(handshakeLock) {
            parkPending && displayActionsInFlight == 0 && batchMayYield()
        }
        if (mayMove) tryMoveOut()
    }

    /** 只有取回当前界面节点树的调用才是安全接缝；动作类（含带坐标的）与只返回布尔的 wait_* 都不算。 */
    private val PARK_SAFE_BOUNDARIES = setOf("observe_screen")

    /**
     * 排队一直没落地时的兜底：到点照搬。
     *
     * 正常路径上，[endDisplayAction] / [endToolBatch] 会在动作或批次收尾时先一步搬走；走到这里只有三种
     * 可能——一条动作卡死超过了所有动作自己的超时、一批调用迟迟不结束、或者另一趟搬运把锁占了太久。
     * 三种都不能让用户对着「正在打开虚拟屏中」无限等下去，所以到点就搬；批里剩下的调用由代号拦下。
     */
    private fun scheduleParkFallback() {
        val created = scope ?: return
        created.launch {
            delay(PARK_STUCK_ACTION_MAX_MS)
            val stillWaiting = synchronized(handshakeLock) { parkPending }
            if (!stillWaiting) return@launch
            AndroidAgentLogger.warn(
                "Virtual display park forced after ${PARK_STUCK_ACTION_MAX_MS}ms: " +
                    "action or tool batch never finished",
            )
            requestMoveOut()
        }
    }

    /** 发一次搬运；锁被别人占着就隔一小会儿再试，见 [PARK_RETRY_INTERVAL_MS]。 */
    private fun requestMoveOut() {
        val created = scope ?: return
        created.launch {
            repeat(PARK_RETRY_ATTEMPTS) {
                val outcome = runCatching { tryMoveOut() }.getOrNull()
                if (outcome != MoveOutcome.BUSY) return@launch
                delay(PARK_RETRY_INTERVAL_MS)
            }
            AndroidAgentLogger.warn("Virtual display park gave up waiting for the park lock")
        }
    }

    /** 搬一次，并把结果写成设备侧回读到的事实。见 [MoveOutcome]。 */
    private fun tryMoveOut(): MoveOutcome {
        if (!parkLock.tryLock()) return MoveOutcome.BUSY
        try {
            synchronized(handshakeLock) {
                parkPending = false
                parkPhase = ParkPhase.MOVING
            }
            // 排队期间可能已经被另一次搬运搬完了（用户连点两下、或运行结束那条路径抢先）：
            // 再搬一次只会让幕布重新盖上再揭开，在他眼里就是又闪了一下。
            if (display.value?.parked == true) return MoveOutcome.MOVED
            invalidateCoordinateFrame("park")
            return moveOutLocked().also { outcome ->
                // 这一轮已经结束、屏本来就该关：搬成了就等用户看完再关（trackPark 收尾），
                // 没搬成就没有理由再留着屏。
                if (outcome != MoveOutcome.MOVED) finishDeferredClose()
            }
        } finally {
            val moveAgain = synchronized(handshakeLock) {
                parkPhase = ParkPhase.IDLE
                // 连点两下：第二次点击落在这趟搬运持锁的期间，它自己那一下只会撞上 BUSY。
                // 这里替它补发一次——刚搬完的话这一次直接读到 parked，不发任何命令；
                // 不补的话那个排队标记会一直挂着，之后每一步动作都要先白等一轮。
                parkPending && displayActionsInFlight == 0 && batchMayYield()
            }
            parkLock.unlock()
            if (moveAgain) requestMoveOut()
        }
    }

    private fun moveOutLocked(): MoveOutcome {
        if (appContext == null) return MoveOutcome.FAILED
        // 排队期间屏可能被闲置窗口收掉了：搬之前再看一眼账本，别把一条命令发给已经没有的持有者。
        val before = AdbDisplayHolder.readState()
        display.value = before
        if (before == null || !before.isAlive()) {
            notice.value = "虚拟屏已释放，无可迁移任务"
            return MoveOutcome.FAILED
        }
        // 打开屏这条路不再盖幕布：以前那层是把虚拟屏的旧画面整屏铺上去再硬切掉，用户看到的
        // "闪"就是这张他从没实时看到过的画面。改成让系统自己的 App 启动动画接管，一镜到底。
        val receipt = runCatching { AdbDisplayHolder.park() }.getOrNull()
        display.value = receipt
        val parked = receipt?.parked == true
        // 屏里一个 App 都没有：这不是故障，是"代理还在想、什么都还没拉起来"。和搬不动分开报，
        // 界面才会在第一次点击时说一句实话，而不是把他带去看那块空屏。
        val empty = !parked && receipt?.parkEmpty == true
        if (parked) trackPark()
        // 运行已经结束、设置又是"用完即弃"：他看完离开主屏（设备侧会自己把 App 收回屏里）就把屏收掉。
        if (parked && !runActive && VirtualScreenPolicy.isDiscardAfterRun(settings.value)) {
            closeAfterUnpark = true
        }
        // 交给代理下一次工具调用的交接说明：跨屏搬运会让系统重建 App 的 Activity，这一点代理自己
        // 看不出来（树是新的、进程还是同一个），不说清楚它会把"界面回到初始页"当成自己点错了。
        // 等到窗口真的可见再放行，代理恢复后的第一屏就是 App 自己，不会是一屏空白。
        if (parked && runActive) {
            val packageName = receipt.parkPackage.orEmpty()
            awaitParkedAppVisible(packageName)
            // 交接开张：从这一刻起，所有还活着的运行下一条工具调用先停在两次动作之间，
            // 等他点「继续」（App 交回屏里，代理接着做）或「结束」（这一轮就此收尾）。
            openHandover(if (handoverByAgent) "agent-request" else "menu")
            pendingHandoff.set(
                ParkHandoff(
                    displayId = Display.DEFAULT_DISPLAY,
                    packageName = packageName,
                    // 没有任务号时交 -1，与搬回那一条（notifyMovedBack）同一个口径：
                    // 持有者缺这个字段时是 0，而 0 会被当成一个真实任务号发给代理。
                    taskId = receipt.parkTask.takeIf { it > 0 } ?: -1,
                    byAgent = handoverByAgent,
                ),
            )
        }
        notice.value = when {
            parked -> ""
            empty -> "该屏上还没有应用，需要先启动一个应用"
            else -> receipt?.parkError?.takeIf { it.isNotBlank() }
                ?: PARK_FAILED_NOTICE
        }
        AndroidAgentLogger.info(
            "Virtual display action=park ok=$parked empty=$empty display=${before.displayId} " +
                "task=${receipt?.parkTask ?: -1} package=${receipt?.parkPackage.orEmpty()} " +
                "epoch=$coordinateEpoch note=${notice.value.take(60)}",
        )
        return when {
            parked -> MoveOutcome.MOVED
            empty -> MoveOutcome.NOTHING_TO_MOVE
            else -> MoveOutcome.FAILED
        }
    }

    /**
     * 等降载出去的 App 在主屏上真的可见；等到就立刻返回，等不到只记一条日志。
     *
     * 只是"让代理恢复得干净一点"，不改变搬运结果：窗口一直不出现时调用方照样往下走，
     * 由代理自己 observe_screen 发现异常——比在这里把一条已经成功的搬运判成失败诚实。
     */
    private fun awaitParkedAppVisible(packageName: String) {
        if (packageName.isBlank()) return
        val deadline = SystemClock.elapsedRealtime() + PARK_APP_VISIBLE_TIMEOUT_MS
        while (true) {
            val visible =
                AgentAccessibilityService.current()?.packageWindowVisibility(packageName) ==
                    PackageWindowVisibility.VISIBLE
            if (visible) return
            if (SystemClock.elapsedRealtime() >= deadline) break
            Thread.sleep(PARK_APP_VISIBLE_POLL_MS)
        }
        AndroidAgentLogger.warn(
            "Virtual display park app not visible within ${PARK_APP_VISIBLE_TIMEOUT_MS}ms " +
                "package=${packageName.take(40)}",
        )
    }

    private fun requestUnpark(reason: String) {
        val created = scope ?: return
        unparkRequests.incrementAndGet()
        created.launch {
            try {
                unpark(reason)
            } finally {
                unparkRequests.decrementAndGet()
            }
        }
    }

    private fun unpark(reason: String): Boolean {
        parkLock.lock()
        try {
            synchronized(handshakeLock) { parkPhase = ParkPhase.MOVING }
            val previous = display.value ?: return false
            if (!previous.parked) return previous.isAlive()
            invalidateCoordinateFrame("unpark:$reason")
            val receipt = runCatching { AdbDisplayHolder.unpark() }.getOrNull()
            val sameDisplay = receipt != null && receipt.pid == previous.pid &&
                receipt.displayId == previous.displayId
            if (sameDisplay) display.value = receipt
            val returned = sameDisplay && receipt.isAlive() == true &&
                !receipt.parked && receipt.parkError.isBlank()
            if (returned && runActive) notifyMovedBack(checkNotNull(receipt), previous)
            AndroidAgentLogger.info(
                "Virtual display action=unpark reason=$reason ok=$returned epoch=$coordinateEpoch",
            )
            return returned
        } finally {
            synchronized(handshakeLock) { parkPhase = ParkPhase.IDLE }
            parkLock.unlock()
        }
    }

    /** 搬回虚拟屏的交接说明；同一时间只留一条，重复的搬运不刷屏。 */
    private fun notifyMovedBack(state: AdbDisplayState, previous: AdbDisplayState?) {
        val pending = pendingHandoff.get()
        if (pending?.movedBack == true && pending.displayId == state.displayId) return
        pendingHandoff.set(
            ParkHandoff(
                displayId = state.displayId,
                packageName = state.parkPackage.ifBlank { previous?.parkPackage.orEmpty() },
                taskId = state.parkTask.takeIf { it > 0 } ?: previous?.parkTask ?: -1,
                movedBack = true,
            ),
        )
    }

    /**
     * 降载期间跟着看一眼账本。
     *
     * "用户走了、App 自己搬回屏里"这件事发生在设备侧，App 这头只能靠回读知道；不跟着刷的话
     * `parked` 会在 App 早已回到虚拟屏之后还挂着 true，代理的动作和光效就全留在主屏上出不去。
     * 1.5 秒一条 `cat`，只在真降载时跑，账本一说不降载了就退。
     */
    private fun trackPark() {
        if (parkTracking) return
        val created = scope ?: return
        parkTracking = true
        created.launch {
            try {
                while (true) {
                    val read = withContext(Dispatchers.IO) { AdbDisplayHolder.readStateReported() }
                    if (!acceptTrackedParkRead(read)) break
                    delay(PARK_TRACK_INTERVAL_MS)
                }
            } finally {
                parkTracking = false
                // 设备侧把 App 收回屏里了（用户离开主屏、或到达降载上限）：这时候才轮到收屏。
                finishDeferredClose()
            }
        }
    }

    private fun acceptTrackedParkRead(read: AdbDisplayRead): Boolean {
        val previous = display.value
        val state = when (read) {
            AdbDisplayRead.Unknown -> return true
            AdbDisplayRead.Absent -> {
                display.value = null
                return false
            }
            is AdbDisplayRead.Known -> read.state
        }
        display.value = state
        if (state.isHolding && state.parked) return true
        if (runActive && state.isAlive() && !state.parked && previous?.parked == true &&
            state.pid == previous.pid && state.displayId == previous.displayId
        ) {
            notifyMovedBack(state, previous)
            AndroidAgentLogger.info("Virtual display action=unpark-by-device display=${state.displayId} epoch=$coordinateEpoch")
        }
        return false
    }

    /**
     * 目标屏刚刚被真的用上（取到了一棵树，或在它上面做了一次动作）。
     *
     * 这条从无障碍取树的公共路径上来，所以这里一次 adb 都不发：只比时间戳、看本地快照、
     * 需要时把命令丢进后台。顺带承担两件事——持有者中途死了要在下一次运行时补建；
     * 开关已经关了却还有一块屏（上一世留下的）要收掉。
     */
    fun onDisplayInUse(foundDisplayId: Int) {
        val now = System.currentTimeMillis()
        if (now - lastActivityCheckEpochMs < ACTIVITY_FLOOR_MS) return
        lastActivityCheckEpochMs = now
        val current = settings.value
        if (!current.enabled) {
            if (!runActive) requestClose()
            return
        }
        val state = display.value
        if (state == null || !state.isHolding || state.displayId != foundDisplayId) {
            // 我们正站在调用方刚取到树的那块屏上，屏一定在；对不上只可能是账本旧了或持有者换过。
            // 这里只把账本对齐，续期留给下一次用屏——节流保证了它不会连环发；账本对齐后仍然没屏，
            // 那才是真的要重建（持有者被杀、adb 换过设备），补建走 runActive 这条路。
            scope?.launch {
                // 读不出结论就一条都不改：调用方刚从这块屏上取到树，屏一定在。把账本清成"没屏"再补建，
                // 补建会撞上这块还在用的屏，报给用户的就成了"这块屏不是本功能创建的"。
                when (val read = AdbDisplayHolder.readStateReported()) {
                    AdbDisplayRead.Unknown -> Unit
                    is AdbDisplayRead.Known -> {
                        display.value = read.state
                        if (!read.state.isAlive() && runActive) requestEnsure("ledger-stale")
                    }
                    AdbDisplayRead.Absent -> {
                        display.value = null
                        if (runActive) requestEnsure("ledger-stale")
                    }
                }
            }
            return
        }
        if (!VirtualScreenPolicy.needsRenew(state, current, now)) return
        renew(state, current)
    }

    /**
     * 设置页的「立即关闭」；返回设备侧是否确认收屏。
     *
     * 关完之后还要看一眼设备上是否**另有**一块 eta-vd 屏：那块不是我们建的，我们既没有它的 pid
     * 也没有它的命令通道，硬说"已关闭"就是对用户撒谎。屏号与关之前相同的那些不算——那是
     * release 之后 SurfaceFlinger 还没摘掉瞬态，不该报成失败。
     *
     * 持有者顶回关闭（屏里的 App 搬不出去）是第三种结果：把设备侧给的原因原样递到界面上，
     * 这时候屏还在，用户随时能自己进去把那个 App 收掉。
     */
    suspend fun closeNow(): Boolean = closeDisplay(null)

    private suspend fun closeDisplay(expectedRunGeneration: Long?): Boolean = withContext(Dispatchers.IO) {
        ensureLock.withLock {
            // 关屏不能插进一趟搬运中间：stop 会把 App 搬回屏里再沉到主屏底部，夹在"搬出去"里
            // 就是把他正在看的那个 App 弄丢。锁序固定 ensureLock → parkLock，与搬运侧不交叉。
            parkLock.lock()
            try {
                synchronized(handshakeLock) {
                    if (expectedRunGeneration != null &&
                        (runGeneration != expectedRunGeneration || runActive || mirrorViewers > 0 ||
                            (settings.value.enabled && display.value?.parked == true))
                    ) return@withContext false
                    closing = true
                    closeAfterUnpark = false
                }
                val before = display.value ?: AdbDisplayHolder.readState()
                val stopped = AdbDisplayHolder.stop()
                val after = AdbDisplayHolder.readState()
                display.value = after
                val leftover = appContext?.let { AgentDisplayTarget.peekIgnoringPark(it) }
                val stray = leftover != null && leftover.displayId != before?.displayId
                notice.value = when {
                    stray -> "还有一块 ${AgentDisplayTarget.displayName(leftover) ?: "eta-vd"}" +
                        "（${leftover.displayId} 号屏）不是本功能创建的，Eta 无法关闭，需要在 adb 中处理其持有者"
                    after?.sinkRefused == true ->
                        "该屏上的应用无法移出，本次未关闭屏幕：" + after.error.ifBlank { "设备侧未给出原因" }
                    // 持有者走正常收尾流程、却在最后一步被框架拒了：屏还在，而它已经没有活着的
                    // 持有者，App 这侧再递命令也没人收——这句是这种情况下唯一诚实的说法。
                    after?.releaseFailed?.isNotBlank() == true ->
                        "持有者退出时未能关闭该屏（" + after.releaseFailed + "）：当前已无存活的持有者，" +
                            "Eta 后续命令无人接收，需要在 adb 中处理"
                    !stopped -> "虚拟屏未确认关闭，可在 adb 终端中结束持有者进程"
                    else -> ""
                }
                stopped && !stray
            } finally {
                closing = false
                parkLock.unlock()
            }
        }
    }

    /** 主动刷新一次设备侧状态（进设置页时调用，不等看门狗的节拍）。 */
    suspend fun refresh() {
        display.value = readStateOnIo()
    }

    /**
     * 观看页的保鲜刷新：只在设备侧**说出点什么**的时候改快照。
     *
     * [refresh] 把"命令没跑成"和"确实没屏"都写成 null，那在设置页无所谓，在这一页等于拿一次
     * adb 抖动换一次闪屏。屏真的被收尾时持有者会写下 `state:"stopped"`（22:31 的账本就是这样），
     * 所以"读到没有"走的是 Known 那一条，不靠读失败兜。
     *
     * adb 没连着时一条都不发：未连接状态下的读会触发一次重连尝试，而这一页可能开着好几分钟。
     */
    suspend fun refreshForViewer() {
        if (!RootAccess.isGranted && !AdbAccess.isConnected) return
        when (val read = withContext(Dispatchers.IO) { AdbDisplayHolder.readStateReported() }) {
            is AdbDisplayRead.Known -> {
                display.value = read.state
                reconcileMirrorStream(read.state)
            }
            AdbDisplayRead.Absent -> {
                display.value = null
                if (mirrorStream.value == MirrorStreamState.LIVE) {
                    mirrorStream.value = MirrorStreamState.FAILED
                }
            }
            AdbDisplayRead.Unknown -> Unit
        }
        // 谁在看谁续期：这一页开着就是"有人看着"。推流时取帧那条上报整条停着，不补这一下，
        // 看着看着屏就会被闲置策略收掉；退到后台（面已交回、这一页还在）也照样续——
        // 那和以前"推流一直挂着"时的续期行为一致，不因为省电悄悄改掉屏的寿数。
        display.value?.takeIf { it.isHolding && it.isAlive() }?.let { onDisplayInUse(it.displayId) }
    }

    /**
     * 设备侧读一条状态文件都要走 socket，而设置页的 `LaunchedEffect` 与按钮回调跑在主线程上。
     * 这一层是唯一的收口：从这里进来的调用方都不用自己记得切线程，否则就是主屏上的一次闪退。
     */
    private suspend fun readStateOnIo(): AdbDisplayState? = withContext(Dispatchers.IO) {
        AdbDisplayHolder.readState()
    }

    private fun requestEnsure(reason: String) {
        if (ensureInFlight) return
        val created = scope ?: return
        ensureInFlight = true
        created.launch {
            try {
                ensure(reason)
            } finally {
                ensureInFlight = false
            }
        }
    }

    private fun requestClose() {
        val created = scope ?: return
        val generation = synchronized(handshakeLock) { runGeneration }
        created.launch { closeDisplay(generation) }
    }

    /**
     * 「用完即弃」那一档把关屏推迟到了他看完之后：真该关了才关。
     *
     * 搬成功时由 [trackPark] 在设备侧把 App 收回屏里的那一刻调用；搬失败时由搬运自己调用
     * ——没有搬成，屏就没有留下来的理由。映射屏那一档由 [closeMirrorViewer] 在最后一位离页时调用。
     * 正在跑新一轮时一律不动。
     */
    private fun finishDeferredClose() {
        if (!closeAfterUnpark || runActive) return
        val state = display.value ?: return
        if (state.parked || !state.isAlive()) return
        // 观看页还开着就继续欠着：这一趟是自动收屏，不是他按了「立即关闭」。
        if (mirrorViewers > 0) return
        requestClose()
    }

    /**
     * 把屏建出来或认领已有的那块。
     *
     * 串行：两次并发 ensure 会建出两块 eta-vd 屏，而 `AgentDisplayTarget.find()` 只按顺序挑第一块，
     * 代理的落点就变成随机的——这是这套东西最贵的一种坏法，所以宁可排队。
     */
    private suspend fun ensure(reason: String): AdbDisplayState? = ensureLock.withLock {
        val context = appContext ?: return@withLock null
        val current = settings.value
        if (!current.enabled) {
            notice.value = ""
            return@withLock display.value
        }
        if (!PrivilegedShell.available) {
            notice.value = "虚拟屏需要 root 或 adb 执行身份（在系统增强里启用其中之一）"
            return@withLock null
        }
        val geometry = readGeometry(current.resolutionScalePercent)
        if (geometry == null) return@withLock null
        // 刚埋掉的那块屏还在 SurfaceFlinger 里挂着时 start 会报 DISPLAY_REPLACING：这不是失败，
        // 是"再等它一下"。只在这一种码上重试——等看门狗下一拍就是十几秒的真空档（10-26 实测）。
        var outcome = AdbDisplayHolder.start(
            context = context,
            width = geometry.width,
            height = geometry.height,
            densityDpi = geometry.densityDpi,
            holdSeconds = VirtualScreenPolicy.effectiveHoldSeconds(current),
        )
        var attempt = 1
        while (outcome.errorCode == "DISPLAY_REPLACING" && attempt < DISPLAY_REPLACE_ATTEMPTS) {
            delay(DISPLAY_REPLACE_INTERVAL_MS)
            outcome = AdbDisplayHolder.start(
                context = context,
                width = geometry.width,
                height = geometry.height,
                densityDpi = geometry.densityDpi,
                holdSeconds = VirtualScreenPolicy.effectiveHoldSeconds(current),
            )
            attempt++
        }
        display.value = outcome.state ?: AdbDisplayHolder.readState()
        notice.value = if (outcome.ok) "" else outcome.error
        // 只报"亲手建出来的"那一次：认领上一轮留下的屏不算创建。
        displayJustCreated.set(outcome.ok && outcome.launched)
        AndroidAgentLogger.info(
            "Virtual display action=ensure reason=$reason ok=${outcome.ok} launched=${outcome.launched} " +
                "display=${outcome.state?.displayId ?: -1} " +
                "hold=${VirtualScreenPolicy.effectiveHoldSeconds(current)} code=${outcome.errorCode}",
        )
        outcome.state
    }

    /**
     * 尺寸与密度取自主屏：坐标口径要和 `input`、`screencap` 一致，否则代理点的位置和用户看到的对不上。
     *
     * 判据只认"命令本身通不通"：`AdbAccess.isConnected` 是上一次连接的快照，冷启动那一刻多半是
     * false，可 `execute` 会自己把会话拉起来——拿快照当闸门就会让第一次建屏无故失败。
     * 读不到就把原因如实写进 notice 并拒绝建屏，宁可不建也不建一块坐标会算歪的屏。
     */
    private fun readGeometry(scalePercent: Int): AdbDisplayGeometry? {
        val sizeResult = PrivilegedShell.execute("wm size", GEOMETRY_TIMEOUT_MS, 512)
        if (!sizeResult.ok) {
            notice.value = "建屏前读主屏尺寸失败：${sizeResult.errorCode} ${sizeResult.stderr.take(80)}"
            return null
        }
        val densityResult = PrivilegedShell.execute("wm density", GEOMETRY_TIMEOUT_MS, 512)
        if (!densityResult.ok) {
            notice.value = "建屏前读主屏密度失败：${densityResult.errorCode} ${densityResult.stderr.take(80)}"
            return null
        }
        val geometry = VirtualScreenPolicy.geometryOrNull(
            AndroidDisplaySizeParser.parse(sizeResult.stdout),
            Regex("""(?m)^\s*(?:Override|Physical) density:\s*(\d+)\s*$""")
                .find(densityResult.stdout)
                ?.groupValues?.get(1)?.toIntOrNull(),
            scalePercent = scalePercent,
        )
        if (geometry == null) {
            notice.value = "未读到主屏尺寸与密度，本次不创建虚拟屏：缺少这两项时坐标换算会偏移"
        }
        return geometry
    }

    private fun renew(state: AdbDisplayState, current: VirtualScreenSettings) {
        if (renewInFlight) return
        val created = scope ?: return
        renewInFlight = true
        val holdSeconds = VirtualScreenPolicy.effectiveHoldSeconds(current)
        created.launch {
            try {
                if (AdbDisplayHolder.extend(holdSeconds)) {
                    // 乐观推满窗口：设备侧要到下一轮轮询（2s）才真的换 deadline，这 2 秒里若不推，
                    // 每次动作都会再发一条命令出去。推的只许是时间——期间屏换过一代就原样不动，
                    // 见 VirtualScreenPolicy.applyRenewedDeadline。
                    display.update {
                        VirtualScreenPolicy.applyRenewedDeadline(
                            ledger = it,
                            extended = state,
                            deadlineEpochMs = AdbDisplayHost.deadlineFor(holdSeconds, System.currentTimeMillis()),
                        )
                    }
                } else {
                    notice.value = "虚拟屏续期没发出去，adb 可能已经断开"
                }
            } finally {
                renewInFlight = false
            }
        }
    }

    /** 看门狗与设置变更共用的那一条收敛：先按开关对齐屏，再刷新在跟踪的那块屏的状态。 */
    private suspend fun enforceSettings() {
        val current = settings.value
        if (VirtualScreenPolicy.reconcile(display.value, current.enabled) == AdbDisplayReconcile.CLOSE) closeNow()
        if (!current.enabled) return
        // 没人在用、账本上也没屏：不去敲 adb，未连接时那会触发一次重连尝试。
        if (!runActive && display.value?.isAlive() != true) return
        // 同一条口径：读不出结论时保持原状。这里原来用 readState()，一次 adb 抖动就把账本写成"没屏"，
        // 界面跟着闪一下空状态，运行中的那一轮还会去补建。
        when (val read = AdbDisplayHolder.readStateReported()) {
            AdbDisplayRead.Unknown -> return
            AdbDisplayRead.Absent -> display.value = null
            is AdbDisplayRead.Known -> display.value = read.state
        }
        if (display.value?.isAlive() == true) return
        if (runActive) ensure("watchdog")
    }

    /**
     * 开机把账本和设备侧对齐一次。
     *
     * 账本只在内存里，进程一死就清零。屏虽然跟主人绑死、半秒内会自己走，但"半秒"和"我们不知道它
     * 还在不在"是两回事：上一次版本留下的屏、PC 侧手工起的探针都不认主人，界面上却必须照实说。
     * 这里多发一条 `cat`，换来的是"屏号是真的"和"关了开关就真没有屏"这两句承诺；
     * 其余时间仍然遵守"没屏没人用就一条 adb 都不发"。
     *
     * 设置直接读仓库，不等 Flow 落到 [settings] 快照：那两条的先后次序不固定，而 CLOSE 判据
     * 用的就是"用户存的开关"，读错了等于当着他的面把屏留下或把屏收了。
     */
    private suspend fun reconcileOnStartup() {
        if (!PrivilegedShell.available) return
        val state = AdbDisplayHolder.readState() ?: return
        val current = runCatching { VirtualScreenSettingsRepository.settings() }.getOrNull() ?: settings.value
        val action = VirtualScreenPolicy.reconcile(state, current.enabled)
        if (action == AdbDisplayReconcile.NONE) return
        display.value = state
        val outcome = if (action == AdbDisplayReconcile.CLOSE) {
            if (closeNow()) "closed" else "close_failed"
        } else {
            "adopted"
        }
        AndroidAgentLogger.info(
            "Virtual display action=reconcile reason=startup result=$outcome display=${state.displayId} " +
                "remainingSec=${state.remainingMillis() / 1000}",
        )
    }
}

/** 「打开虚拟屏」协作握手的阶段；`IDLE` 之外的两态都意味着"正在打开虚拟屏中"。 */
private enum class ParkPhase { IDLE, WAITING_AGENT, MOVING }

/** [VirtualScreenCoordinator.tryMoveOut] 的四种结局：搬成了 / 屏里没 App / 另一次搬运占着锁 / 真没搬成。 */
private enum class MoveOutcome { MOVED, NOTHING_TO_MOVE, BUSY, FAILED }

/**
 * 搬运落地后交给代理的说明，只带"它自己看不出来"的事实。
 *
 * 代理看不出 Activity 被重建：树是新的、进程还是同一个，界面却回到初始页。不说明的话，它会把
 * 用户打开屏这个动作当成"App 自己跳走了"，然后重复已经做过的输入。
 */
internal data class ParkHandoff(
    val displayId: Int,
    val packageName: String,
    val taskId: Int,
    /** true = 用户离开主屏后自动搬回虚拟屏；false = 用户点开观看页搬去主屏。 */
    val movedBack: Boolean = false,
    /** 搬去主屏这一趟是代理自己请求的（`return_to_main_screen`）还是用户点菜单起的：两句话不一样。 */
    val byAgent: Boolean = false,
)

/** [VirtualScreenPolicy.reconcile] 的三种结论，见那里的判据说明。 */
internal enum class AdbDisplayReconcile { NONE, ADOPT, CLOSE }

/**
 * [VirtualScreenCoordinator.openFromMenu] 的五种结论。
 *
 * 界面只需要按这个分流，不需要知道设备侧那一串细节：`MAPPED` 与 `UNAVAILABLE` 都走小窗页，
 * 那一页自己会把"设置成只看画面"和"此刻根本没有屏"说成两句不同的话；`EMPTY` 是一句提示，
 * 不该把他带去看一块空屏。
 */
internal enum class ParkOutcome {
    /** App 已经在主屏上了（这次点之前就在，或者刚搬成）。 */
    PARKED,

    /** 代理正在跑，搬运排在它的动作边界或这批动作之后——不是失败，是要等。 */
    QUEUED,

    /** 设置选的是映射屏：只看画面，一个字节都不动。 */
    MAPPED,

    /** 屏在，但里面还没有任何 App：代理还没拉起东西，等它开了再点。 */
    EMPTY,

    /** 搬不成：没屏、没回执、或上一次搬运还占着锁。 */
    UNAVAILABLE,
}

