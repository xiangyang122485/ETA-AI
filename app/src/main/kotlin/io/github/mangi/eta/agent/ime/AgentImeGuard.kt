package io.github.mangi.eta.agent.ime

import android.content.Context
import android.os.SystemClock
import android.provider.Settings
import io.github.mangi.eta.agent.accessibility.AgentAccessibilityService
import io.github.mangi.eta.agent.accessibility.AgentDisplayTarget
import io.github.mangi.eta.agent.adb.AdbAccess
import io.github.mangi.eta.config.Prefs
import io.github.mangi.eta.core.AgentLogger
import java.util.concurrent.Executors

/**
 * 兜底路径：**只有当代理屏拿不到 `VIRTUAL_DISPLAY_FLAG_STEAL_TOP_FOCUS_DISABLED`(1<<16) 时才需要它**。
 *
 * 那个 flag（API 34 起才有）在 vivo 测试机 / Android 16 上实测足以让虚拟屏彻底不参与输入法仲裁：
 * 副屏输入框 `focused=true`，而 IMMS 的 `mServedView` / `mCurTokenDisplayId` 全程留在 0 号屏，
 * 主屏键盘一个采样点都没变。所以点击路径上原本调 [ensureSelected] 的那道闸已经删掉了——
 * 抢座位这件事本身会把用户自己的键盘摘走 5 秒多（IME 窗口连 token 一起重建），
 * 它治的那个问题在带 flag 的屏上根本不存在。
 *
 * 但**没有 flag 的屏上这个问题是真的**：虚拟屏里的输入框一拿焦点，输入法窗口固定挂在 0 号屏
 * （`mDisplayIdToShowIme` 恒为 0），而 Compose 文本框被点到的那一刻直接调
 * `InputMethodManager.showSoftInput`，App 侧拦不住——那种情况下唯一不碰主屏的办法，
 * 是让当时被选中的输入法本身不出图，也就是 [AgentImeService]。
 *
 * 两条腿：
 * - 代理要碰输入框前调 [ensureSelected]，把隐形键盘顶上去；
 * - 隐形键盘一旦发现"要键盘的窗口不在代理屏上"（也就是用户在自己主屏打字）就 [handBack]，
 *   立刻把键盘还给用户的默认输入法。
 *
 * 换输入法只有 shell uid 能做，所以整条链路要求 adb 执行身份；拿不到就什么都不做，退回今天的行为。
 *
 * 现在生产侧没有任何调用方（只有 debug 探针会走），这是刻意的：留着它是因为换一台 ROM
 * 就可能退回上面那个问题，而重新接线的成本远低于现在删干净、将来再重写的成本。
 */
internal object AgentImeGuard {

    private const val COMMAND_TIMEOUT_MS = 15_000L

    /**
     * 切换失败后隔这么久才再试。
     *
     * 不能太长：冷却期内代理的动作会被判成 [AgentImeSeat.Failed]，输入框就点不动了；
     * 也不能太短：一次失败尝试最坏要付满 [COMMAND_TIMEOUT_MS] 的 adb 超时。
     */
    private const val RETRY_COOLDOWN_MS = 10_000L

    private const val DEFAULT_INPUT_METHOD = "default_input_method"

    /** 用户自己的输入法。凡是读到"不是我们的"那一个，就当成他的选择存下来，让位时按它还原。 */
    private const val KEY_USER_IME = "agent_ime_user_ime"

    private const val SELECTED_POLL_TIMES = 6
    private const val SELECTED_POLL_INTERVAL_MS = 120L

    /**
     * 坐上位的多久之内，"有人要键盘"算重放而不是用户的新动作。
     *
     * 实测重放在 123ms / 284ms 各来一次；再长就不该继续压——压太久会让用户真的那一下拿不到键盘。
     */
    private const val REPLAY_WINDOW_MS = 1_500L

    @Volatile
    private var nextRetryAtElapsedMs = 0L

    /** 坐上输入法位的那一刻，用来认出紧随其后的那一次「重放」请求。 */
    @Volatile
    private var seatedAtElapsedMs = 0L

    private val executor = Executors.newSingleThreadExecutor { task ->
        Thread(task, "eta-ime-guard").apply { isDaemon = true }
    }

    fun imeId(context: Context): String =
        "${context.packageName}/${AgentImeService::class.java.name}"

    fun currentIme(context: Context): String? = runCatching {
        Settings.Secure.getString(context.contentResolver, DEFAULT_INPUT_METHOD)
    }.getOrNull()

    fun isOurs(context: Context): Boolean = currentIme(context) == imeId(context)

    /**
     * IMMS 把我们这个输入法绑起来的那一刻。
     *
     * 重放窗口必须从这里算，不能只从 [ensureSelected] 算：座位也可能是 PC 侧一条 `ime set` 换过来的，
     * 那种情况下守护自己不知道"刚坐上去"这件事，就会被重放自己踢下来。
     */
    fun markSeated() {
        seatedAtElapsedMs = SystemClock.elapsedRealtime()
    }

    /**
     * 代理即将在代理屏上让输入框拿焦点：先占住输入法位，别让键盘弹到用户主屏。
     *
     * 阻塞——调用方必须在子线程。已经占住时只是一次本地读，不产生 adb 往返。
     * 返回值是给调用方的裁决：[AgentImeSeat.Failed] 意味着这一下点下去键盘就会出现在用户主屏上。
     */
    fun ensureSelected(context: Context, logger: AgentLogger): AgentImeSeat {
        if (!canGuard(context)) return AgentImeSeat.Unavailable
        val id = imeId(context)
        if (currentIme(context) == id) return AgentImeSeat.Held
        val now = System.currentTimeMillis()
        // 冷却只挡"重复切换"，不装作防泄漏还在：冷却期如实返回 Failed，
        // 否则这几十秒里代理每点一次输入框就把真键盘送到用户屏幕上。
        if (now < nextRetryAtElapsedMs) return AgentImeSeat.Failed
        rememberUserIme(context, id)
        val enable = run("ime enable $id")
        val result = if (enable.ok) run("ime set -t $id") else enable
        // 只信读回来的值：这台 ROM 上 shell 改系统设置会被 vivo 的安全钩子静默吞掉，命令照样返回 0。
        if (result.ok && awaitsSelected(context, id)) {
            // 只记"真的换成功"的那一刻：已坐位时不刷新，否则这个窗口会被反复滑动、永远压住让位。
            markSeated()
            return AgentImeSeat.Held
        }
        nextRetryAtElapsedMs = now + RETRY_COOLDOWN_MS
        logger.warn(
            "输入法隔离未生效，稍后重试 code=${result.code} detail=${result.detail}" +
                " now=${currentIme(context)}",
        )
        return AgentImeSeat.Failed
    }

    /**
     * 用户在自己那块屏上要键盘：把位置还给他的输入法。异步，输入法主线程不能等 adb。
     *
     * [askedAtElapsedMs] 由调用方在"被问到要不要出键盘"那一刻取，量出来才是用户实际白等的时长：
     * 让位要走两次 adb 往返，这段窗口里他点的那一下是拿不到键盘的。
     *
     * 刚坐上位的那一次请求**不是**用户的新动作，而是 IMMS 把新输入法绑到"当前目标"上的重放
     * （实测主屏 Qoder 聊天框那一次是 123ms、284ms 各来一遍）。这时候让位等于自己把自己踢下来，
     * 于是键盘照样弹到主屏——比不做还糟。所以重放只压掉、不让位。
     */
    fun handBack(context: Context, logger: AgentLogger, askedAtElapsedMs: Long) {
        if (!isOurs(context)) return
        if (askedAtElapsedMs - seatedAtElapsedMs < REPLAY_WINDOW_MS) return
        val userIme = storedUserIme(context) ?: return
        executor.execute {
            val enable = run("ime enable $userIme")
            val result = if (enable.ok) run("ime set $userIme") else enable
            val waitedMs = SystemClock.elapsedRealtime() - askedAtElapsedMs
            if (!result.ok || !awaitsSelected(context, userIme)) {
                logger.warn(
                    "输入法让位失败 code=${result.code} detail=${result.detail}" +
                        " now=${currentIme(context)} waitedMs=$waitedMs",
                )
            } else {
                logger.info("输入法已让位给用户 ime=$userIme waitedMs=$waitedMs")
            }
        }
    }

    /**
     * 要键盘的那个包是不是正开在代理屏上。判断不了就算不是——宁可把键盘还给用户，
     * 也不能让用户打字时拿到一个不出图的输入法。
     *
     * 包名只能从窗口根节点读：`AccessibilityWindowInfo` 没有公开的 `getPackageName()`。
     */
    fun isAgentDisplayEditor(context: Context, packageName: String?): Boolean {
        if (packageName.isNullOrBlank()) return false
        val display = AgentDisplayTarget.find(context) ?: return false
        val service = AgentAccessibilityService.current() ?: return false
        return AgentDisplayTarget.windowsOn(service, display.displayId).any { window ->
            runCatching { window.root?.packageName?.toString() }.getOrNull() == packageName
        }
    }

    /**
     * 占位的前提是"认得出这键盘是谁要的"，而认屏靠的是无障碍的跨屏窗口表。
     * 无障碍没连上时无奈退回今天的行为：宁可让键盘照旧弹出来，也不能每点一次都把用户的输入法
     * 顶上去又立刻换回来——那条路既拦不住泄漏，又每次都多付两次 adb 往返。
     */
    private fun canGuard(context: Context): Boolean =
        Prefs.isEnabled(Prefs.Keys.AGENT_IME_ISOLATION) &&
            AdbAccess.isEnabled &&
            AgentAccessibilityService.current() != null &&
            AgentDisplayTarget.find(context) != null

    /**
     * 轮询到 [expected] 真出现在系统里为止。
     *
     * 这里必须等：`ime` 命令的成功返回不代表写进去了——同一批实验里 `settings put`、`appops set`、
     * `pm grant` 都返回 0 却什么都没改。没等到的那一次就是把键盘留在用户主屏上的一次。
     */
    private fun awaitsSelected(context: Context, expected: String): Boolean {
        repeat(SELECTED_POLL_TIMES) {
            if (currentIme(context) == expected) return true
            Thread.sleep(SELECTED_POLL_INTERVAL_MS)
        }
        return currentIme(context) == expected
    }

    private fun rememberUserIme(context: Context, ours: String) {
        val current = currentIme(context) ?: return
        if (current == ours) return
        Prefs.initLocal(context)
        runCatching {
            Prefs.localAgentPreferences()?.edit()?.putString(KEY_USER_IME, current)?.apply()
        }
    }

    private fun storedUserIme(context: Context): String? {
        Prefs.initLocal(context)
        val stored = runCatching {
            Prefs.localAgentPreferences()?.getString(KEY_USER_IME, null)
        }.getOrNull()
        // 本地记的那一个可能已被卸载或禁用；以系统当前启用列表为准，退回实时读到的值。
        return stored?.takeIf { it.isNotBlank() && it != imeId(context) }
    }

    private fun run(command: String): AgentImeOutcome = runCatching {
        val result = AdbAccess.execute(command, timeoutMillis = COMMAND_TIMEOUT_MS)
        val echo = result.stdout.ifBlank { result.stderr }
        AgentImeOutcome(
            ok = result.ok,
            code = if (result.ok) "" else result.errorCode.ifBlank { "IME_EXIT_${result.exitCode}" },
            detail = echo.trim().take(200),
        )
    }.getOrElse { throwable ->
        AgentImeOutcome(false, "IME_SHELL_THROWN", throwable.message.orEmpty())
    }
}

/** 一次 shell 动作的结局；[detail] 只留命令回显的前 200 字，够定位不撑爆日志。 */
internal data class AgentImeOutcome(val ok: Boolean, val code: String, val detail: String)

/** 占位裁决。[Failed] 是唯一要求调用方放弃动作的一种——另外两种都照常执行。 */
internal enum class AgentImeSeat {
    /** 键盘位在我们手上：让输入框拿焦点也不会往用户主屏弹键盘。 */
    Held,

    /** 隔离没启用（开关关了、没 adb 身份、没代理屏、无障碍没连）：无从裁决，退回今天的行为。 */
    Unavailable,

    /** 该占位却没占上（切换失败，或还在失败冷却里）：这一下点输入框就是真键盘上主屏。 */
    Failed,
}
