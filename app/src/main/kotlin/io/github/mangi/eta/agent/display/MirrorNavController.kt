package io.github.mangi.eta.agent.display

import android.content.Context
import androidx.annotation.StringRes
import io.github.mangi.eta.R
import io.github.mangi.eta.agent.accessibility.AgentDisplayTarget
import io.github.mangi.eta.agent.device.PrivilegedShell
import io.github.mangi.eta.agent.adb.AdbSession
import io.github.mangi.eta.agent.device.DeviceToolContract
import io.github.mangi.eta.core.AndroidAgentLogger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * 观看页顶栏菜单里的两个动作：返回、回到应用主页。
 *
 * 存在的理由很具体——代理把屏里的应用跳到不知道哪里去了，用户在这一页上要能把它捞回来。
 * 「回到应用主页」用的是那个 App 自己的启动页（启动 App 看到的那一页），不是系统桌面：
 * 虚拟屏没有自己的桌面，2026-10-27 实测 `am start … category.HOME` 只会把**主屏**已有的桌面任务
 * 提到前台（系统回 `current task has been brought to the front`，他按完被送回主屏），所以那条路删了。
 * 最近任务同样删掉：187 在这块没有任务界面的屏上没有卡片可出，还有被系统全局截走、动到主屏的风险。
 *
 * 两颗都不走无障碍的"全局动作"：`performGlobalAction` **不分屏**，它作用在系统当前的焦点窗口上——
 * 也就是用户自己的主屏。只有带屏号的命令能锁死落点：`input -d <屏号> keyevent 4` 与
 * `am start --display <屏号> -n <包名/启动页组件>`（和代理把应用开到那块屏用的是同一条写法）。
 * 代价是这两颗都依赖 adb：那条身份没开就按不了，页面照实说，不会悄悄换一条不分屏的路。
 *
 * "共用同一条连接"不等于"会打断代理"：这一条 adb 连接是多路的，每条命令各开一路、按包 id 分流
 * （见 `AdbClient.streams`），一条几十毫秒的命令既不排在代理那一轮后面、也不把它挤掉。
 * 真会占住连接的是长流命令（录像那种），这一页不发那种。
 */
internal object MirrorNavController {

    /** 发出去之后的结论。界面按这些标记选文案，不自己猜为什么没动。 */
    internal enum class Outcome {
        SENT,

        /** 这块屏已经不在了，或者号对不上——宁可不发。 */
        NO_DISPLAY,

        /** 这台机器的 `input` 不认按屏号发送：返回发不出去，也不会发给主屏。 */
        INPUT_NOT_SCOPED,

        /** 还没认出屏里是哪个 App（屏已空、也从没见过它），或者这个 App 没有可启动的页面——没得回到主页。 */
        NO_APP,

        /** adb 执行身份没开，或连不上。 */
        NO_ADB,

        /** 命令发出去了，系统回非零或超时。 */
        REJECTED,
    }

    internal data class Result(val outcome: Outcome, val detail: String = "")

    /**
     * 发一次导航。[displayId] 由调用方从页面此刻的账本给出；发之前还要当场复核这块屏还在不在。
     * [appPackage] 只在 [MirrorNav.APP_HOME] 时用，是观看页记住的那个"屏里最近的应用"。
     *
     * 判据三条同时成立才发：号是正数（主屏号 0 在 [MirrorNavCommands] 里再挡一次）、
     * 账本说这块屏还持有且心跳没过、系统此刻认这块屏还在并且号一致（[livesHere]）。
     */
    suspend fun send(
        context: Context,
        displayId: Int,
        nav: MirrorNav,
        appPackage: String? = null,
        expectedIdentity: VirtualDisplayIdentity? = null,
    ): Result = withContext(Dispatchers.IO) {
        if (!livesHere(context, displayId, expectedIdentity)) return@withContext fail(nav, displayId, Outcome.NO_DISPLAY)
        if (!PrivilegedShell.available) return@withContext fail(nav, displayId, Outcome.NO_ADB)
        // 返回要走 `input -d`，得先确认这台机器的 input 认这个开关；回到主页走 am start，本来就带屏号。
        if (nav == MirrorNav.BACK && !scopedInputSupported()) {
            return@withContext fail(nav, displayId, Outcome.INPUT_NOT_SCOPED)
        }
        val command = when (nav) {
            MirrorNav.BACK -> MirrorNavCommands.inputKeyEvent(displayId, MirrorNavCommands.KEYCODE_BACK)
            MirrorNav.APP_HOME -> MirrorNavCommands.appHome(
                displayId,
                appPackage?.takeIf { it.isNotBlank() }?.let { launcherComponent(context, it) }.orEmpty(),
            )
        } ?: return@withContext fail(
            nav,
            displayId,
            if (nav == MirrorNav.APP_HOME) Outcome.NO_APP else Outcome.NO_DISPLAY,
        )
        if (!livesHere(context, displayId, expectedIdentity)) {
            return@withContext fail(nav, displayId, Outcome.NO_DISPLAY)
        }
        val result = PrivilegedShell.execute(command, COMMAND_TIMEOUT_MS)
        val brief = result.brief()
        AndroidAgentLogger.info(
            "Mirror viewer nav display=$displayId name=${nav.actionName} command=$command $brief",
        )
        record(nav, displayId, ok = result.ok, brief)
        Result(if (result.ok) Outcome.SENT else Outcome.REJECTED, brief)
    }

    /** 屏还在不在、是不是我们认下的那一块。主屏（0 号）永远不算。 */
    private fun livesHere(
        context: Context,
        displayId: Int,
        expectedIdentity: VirtualDisplayIdentity?,
    ): Boolean {
        if (displayId <= MirrorNavCommands.MAIN_DISPLAY) return false
        val ledger = VirtualScreenCoordinator.displayState.value ?: return false
        if (!ledger.isHolding || ledger.displayId != displayId) return false
        if (!ledger.isAlive(System.currentTimeMillis()) || ledger.parked) return false
        if (expectedIdentity != null && VirtualScreenCoordinator.identityFor(ledger) != expectedIdentity) return false
        return AgentDisplayTarget.findById(context, displayId, expectedIdentity) != null
    }

    /**
     * 这台机器的 `input` 认不认 `-d`：空跑一次不带参数的 `input`，只看它打出来的用法文本。
     *
     * 一次都不注入——没有子命令的 `input` 只会报错退出。量过一次就记住：这是设备属性，不会中途变。
     */
    private fun scopedInputSupported(): Boolean {
        scopedInputCache?.let { return it }
        val probe = PrivilegedShell.execute(SCOPED_INPUT_PROBE, PROBE_TIMEOUT_MS)
        val supported = MirrorNavCommands.supportsDisplayOption("${probe.stdout}\n${probe.stderr}\n${probe.errorCode}")
        // 只有这条探针真的在设备上跑完并回了退出码，才配记成"这台机器的属性"。
        // adb 断开时 stdout 是空的、错误码里不含 -d，判出来的 false 一旦缓存下来，
        // 这一页的按键从此恒走「不支持按屏号发送」那条路，而机器其实是支持的——只能重启应用才会再量一次。
        if (MirrorNavCommands.isAuthoritativeProbe(probe.exitCode, probe.errorCode, probe.timedOut)) {
            scopedInputCache = supported
        } else {
            AndroidAgentLogger.info("Mirror viewer scoped-input probe skipped code=${probe.errorCode} exit=${probe.exitCode}")
        }
        AndroidAgentLogger.info("Mirror viewer scoped-input probe supported=$supported")
        return supported
    }

    /**
     * 受理不等于生效，所以两处留痕：日志带命令与退出码（醒后要和画面对起来看），
     * 「操作记录」记一行"手动操作 · 成|败"；只有系统受理的那一笔才给代理加一次"这块屏被人动过"的计数。
     */
    private fun record(nav: MirrorNav, displayId: Int, ok: Boolean, detail: String) {
        MirrorActionLog.record(MirrorActionActor.MANUAL, nav.actionName, ok, mirrorScreenTargetFor(displayId))
        if (ok) VirtualScreenCoordinator.noteMirrorTouch(displayId, "nav=${nav.actionName}")
    }

    private fun fail(nav: MirrorNav, displayId: Int, outcome: Outcome): Result {
        AndroidAgentLogger.debug { "Mirror viewer nav not sent name=${nav.actionName} display=$displayId outcome=$outcome" }
        record(nav, displayId, ok = false, outcome.name)
        return Result(outcome)
    }

    /**
     * 屏里那个 App 的启动页组件，写法与代理 `launch_app` 完全一致（同一个 `getLaunchIntentForPackage`）。
     *
     * 为什么非要绕这一步去拿组件、而不是直接发一条"MAIN + LAUNCHER + `-p 包名`"的隐式意图：
     * 2026-10-27 14:44 在设备本地实测（探屏 237/238，主屏焦点全程没动过），第三方 App 的启动页
     * intent filter 里通常只有 MAIN+LAUNCHER、没有 CATEGORY_DEFAULT，而 `startActivity` 这一侧的隐式
     * 解析要求 filter 含 DEFAULT——于是 `am start … -p tv.danmaku.bili` 直接回
     * `Error: Activity not started, unable to resolve Intent`、exit=1，那颗按钮按下去就是没反应
     * （14:31 他连按三次全中这条）。同一个包换成 `-n tv.danmaku.bili/.MainActivityV2` 就是 exit=0，
     * 任务也确实落在带屏号的那块屏上（`dumpsys activity activities` 里 `d237`/`d238`）。
     * 系统 App（Settings）的 filter 里有 DEFAULT，所以它隐式也能过——差别不在机器，在写法。
     */
    private fun launcherComponent(context: Context, packageName: String): String? = runCatching {
        context.packageManager.getLaunchIntentForPackage(packageName)?.component?.flattenToShortString()
    }.getOrNull()

    /**
     * 一行能念完的结局。剔回显、截断这些都在 [MirrorNavCommands.commandBrief] 那条纯函数里——
     * 这里不许再放任何"类加载时就编译正则"之类的东西：2026-10-27 14:54 我加的 `AM_INTENT_ECHO`
     * 就是这样一个对象级常量，安卓这套 ICU 正则不认它里面的裸花括号，于是这个类一被加载就
     * `ExceptionInInitializerError`，他一按「回到应用主页」整个 App 直接闪退。
     */
    private fun AdbSession.Result.brief(): String =
        MirrorNavCommands.commandBrief(exitCode, timedOut, errorCode, "$stdout$stderr")

    private const val COMMAND_TIMEOUT_MS = 2_500L
    private const val PROBE_TIMEOUT_MS = 1_500L
    private const val SCOPED_INPUT_PROBE = "input"

    /** 探测结论按进程存活期缓存：同一台机器上不会变。 */
    private var scopedInputCache: Boolean? = null
}

/**
 * 菜单里的两个动作。声明顺序就是菜单里的顺序（他 2026-10-27 定：返回、回到应用主页）。
 *
 * 原来的三颗安卓老键（最近任务/主页/返回）在 13:39 那一版之后被整排删掉：真机上只有返回有效
 * （13:28:43 按完 318ms 屏里就空了），主页把主屏桌面提到前台，最近任务从没出过卡片。
 * 2026-10-27 他的原话：「我倾向于将这三个导航键全删了，然后我们自己做全新的交互逻辑。」
 */
internal enum class MirrorNav(
    val actionName: String,
    @StringRes val labelRes: Int,
) {
    BACK("back", R.string.virtual_screen_viewer_nav_back),
    APP_HOME("app_home", R.string.virtual_screen_viewer_nav_app_home),
    ;

    /** 「操作记录」里的动作名换回这一颗；认不出就返回 null，那行照旧按工具名显示。 */
    companion object {
        fun ofActionName(name: String): MirrorNav? = entries.firstOrNull { it.actionName == name }
    }
}

/**
 * 导航命令怎么拼——纯字符串。单测钉的就是这几条：号 <= 0 一律不发，主屏不许被碰，包名不合法也不发。
 */
internal object MirrorNavCommands {

    /** 主屏号。虚拟屏号在这台机器上总是正数（实测 69、157、160、185、232），所以 `<= 0` 就等于"不是那块屏"。 */
    const val MAIN_DISPLAY = 0

    const val KEYCODE_BACK = 4

    /**
     * `NEW_TASK | CLEAR_TOP`：目标 App 已经在屏里跑着时，把它启动页以上的页面清掉、回到启动页；
     * 不在了就把它整个拉到这块屏上。这正是"启动 App 看到的那一页"。
     */
    const val APP_HOME_FLAGS = 0x14000000

    /** `am` 的 `-f` 十进制十六进制都认；写十六进制，和 Android 文档里那两个 flag 常量对得上。 */
    private val APP_HOME_FLAGS_HEX = "0x" + APP_HOME_FLAGS.toString(16)

    /**
     * 组件名（`包名/类名`）的形状白名单。它来自 `getLaunchIntentForPackage`，仍然只按字符合法性放行：
     * 引号、分号、空格一个都不许进来，`$`（内部类）允许但整条会被单引号包住，落不到 shell 的解释上。
     */
    private val COMPONENT = Regex("[A-Za-z0-9_.]+/[A-Za-z0-9_.$]+")

    fun inputKeyEvent(displayId: Int, keyCode: Int): String? {
        if (displayId <= MAIN_DISPLAY) return null
        return "input -d $displayId keyevent $keyCode"
    }

    /**
     * 回到那个 App 自己的启动页。[component] 必须是 `包名/类名`——隐式意图那条写法已经实测走不通
     * （见 [MirrorNavController] 的 launcherComponent），所以这里只认显式组件，不给它退回去。
     */
    fun appHome(displayId: Int, component: String): String? {
        if (displayId <= MAIN_DISPLAY) return null
        if (!COMPONENT.matches(component)) return null
        return "am start --display $displayId -f $APP_HOME_FLAGS_HEX -n ${DeviceToolContract.quote(component)}"
    }

    /**
     * 这台机器的 `input` 认不认按屏号发送，判据只有用法文本里有没有那个开关。
     *
     * 判错的方向是有讲究的：判成"不认"只是这一页少一颗键，判成"认"而实际不认就会发出一条
     * 落点不由我们决定的命令。所以宁可漏判。
     */
    fun supportsDisplayOption(output: String): Boolean =
        output.contains("-d") || output.contains("--display")

    /**
     * 这一次用法探测的结论能不能代表这台机器。
     *
     * 判据只看命令本身有没有在设备上跑完并回了退出码：连接断开、超时都拿不到退出码，那时
     * stdout 是空的，[supportsDisplayOption] 必然判成"不认"——那是我们的通道问题，不是这台机器的属性。
     * 这种结论必须重量，不许记下来。
     */
    fun isAuthoritativeProbe(
        exitCode: Int,
        errorCode: String,
        timedOut: Boolean,
    ): Boolean = exitCode >= 0 && errorCode.isBlank() && !timedOut

    /**
     * 一行能念完的命令回执：退出码 + 超时/错误码 + 前 [BRIEF_OUTPUT_CHARS] 字输出。
     *
     * 先按行剔掉 `am` 那句"把整条 Intent 原样回显一遍"的开场白（`Starting: Intent {…}`，八九十个字）：
     * 14:31 那三次失败在日志里只剩 `exit=1 out=Starting: Intent {…`，真正的 `Error:` 被预算挤掉了，
     * 我因此差点靠猜改代码。剔掉回显不是为了短，是为了下次一眼看见原因。
     *
     * 这一头刻意不用正则：这类"对象级常量里编译一个正则"的写法，一旦编译不过就是类加载即抛
     * `ExceptionInInitializerError`，用户按下去直接闪退（真发生过，见 [MirrorNavController]）。
     * 纯字符串按行比前缀，单测喂得进来。
     */
    fun commandBrief(exitCode: Int, timedOut: Boolean, errorCode: String, output: String): String {
        val kept = output.lineSequence()
            .map(String::trim)
            .filterNot { line -> line.isEmpty() || AM_ECHO_PREFIXES.any(line::startsWith) }
            .joinToString(" ")
            .take(BRIEF_OUTPUT_CHARS)
        return buildString {
            append("exit=").append(exitCode)
            if (timedOut) append(" timeout")
            if (errorCode.isNotBlank()) append(" code=").append(errorCode)
            if (kept.isNotEmpty()) append(" out=").append(kept)
        }
    }

    /** `am` 的开场白：这两句后面跟的是它自己回显的参数，不是结论。 */
    private val AM_ECHO_PREFIXES = listOf("Starting: Intent", "Starting: activity")

    /** 日志一行的预算：再长就不是一行能念完的东西了。 */
    const val BRIEF_OUTPUT_CHARS = 120
}
