package io.github.mangi.eta.agent.display

import android.content.Context
import android.view.accessibility.AccessibilityWindowInfo
import io.github.mangi.eta.agent.accessibility.AgentAccessibilityService
import io.github.mangi.eta.agent.accessibility.AgentDisplayTarget
import io.github.mangi.eta.core.AndroidAgentLogger
import org.json.JSONObject

/**
 * 终端命令的屏侧观察：命令照原样跑，跑完只看一件事——代理那块屏和屏上的应用还在不在。
 *
 * 起因是一轮真实失败：模型用终端下了 `am force-stop` / `am display move-stack` / `am start --display 0`，
 * 把自己正要操作的那个 App 停掉并搬到别的屏，接下来的观察自然是空的，它就一路猜下去。
 * 这里不做拦截：拦命令要么按字符串猜（误伤正常命令），要么在 PATH 上做手脚（换个绝对路径就绕过）。
 * 真正缺的是**看得见的事实**——无障碍那侧本来就能按屏号读到窗口清单，一次 binder 调用，不 fork、不占 adb，
 * 所以把结论作为 display_note 附在命令结果里，让模型立刻知道「对象没了」并改走 launch_app。
 *
 * 只补一句、不改 ok 字段：命令成功与否由命令自己说了算，屏侧的账是另一件事。
 */
internal object AgentShellDisplayWatch {

    /**
     * 一块屏在某一刻的样子：屏号 + 屏上应用窗口的个数，外加最多两个包名。
     *
     * 判据用窗口**个数**而不是包名集合：`AccessibilityWindowInfo` 身上没有包名，包名要再取一次窗口根节点，
     * 那种读取偶发为空——拿它当「应用没了」的依据就会误报。个数是这份清单自己给的，最便宜也最稳。
     */
    internal data class Reading(val displayId: Int, val appWindows: Int, val packages: Set<String>)

    /** 命令后判出来的两种情况。其余（换了个应用、又多开一个）都算正常，不出声。 */
    internal enum class Verdict { DISPLAY_GONE, APPS_GONE }

    /** 命令前的快照；没有屏、或无障碍服务不在就不给，宁可不提醒也不瞎报。 */
    fun snapshot(context: Context): Reading? = read(context)

    /**
     * 把屏侧结论补进命令结果。命令前没有快照、这一轮**没有证据**、或结果不是 JSON，都原样返回——
     * 一句提醒不该把工具输出弄成读不懂的样子。「屏整块不在了」不算没证据，那是这条最该报的事。
     */
    fun note(context: Context, result: String, before: Reading?): String {
        if (before == null) return result
        val after = read(context)
        // 读不到有两种，只有一种该出声：这块屏真的不在设备上了（正是这条最该报的事——代理用终端把
        // 自己的屏关掉/搬走），和这一轮没有证据（无障碍服务不在、清单读不出、或只是他息了屏）。
        if (after == null && AgentDisplayTarget.peekInstalled(context) != null) return result
        val parked = after?.let { VirtualScreenCoordinator.isParkedOn(it.displayId) } ?: false
        val verdict = verdict(before, after, parked) ?: return result
        val payload = runCatching { JSONObject(result) }.getOrNull() ?: return result
        payload.put("display_watch", verdict.name.lowercase())
        payload.put("display_note", message(verdict, before, after))
        AndroidAgentLogger.info(
            "Shell display watch verdict=$verdict display=${after?.displayId ?: before.displayId} " +
                "windows=${before.appWindows}->${after?.appWindows ?: -1} before=${before.packages.joinToString("+")}",
        )
        return payload.toString()
    }

    /**
     * 判定本身，抽成纯函数好单独测。[after] 为 null 就是「屏整块没了」。
     *
     * [parked] 是用户点开「打开虚拟屏」把应用临时搬到主屏的那段：那时屏上没有应用是设计如此，
     * 报出来只会让模型误以为是自己把对象弄没了。
     */
    internal fun verdict(
        before: Reading,
        after: Reading?,
        parked: Boolean,
    ): Verdict? = when {
        after == null || after.displayId != before.displayId -> Verdict.DISPLAY_GONE
        parked || before.appWindows == 0 || after.appWindows > 0 -> null
        else -> Verdict.APPS_GONE
    }

    /** [after] 为 null = 这块屏整块不在了，那句只能说命令前那块屏的号。 */
    private fun message(verdict: Verdict, before: Reading, after: Reading?): String {
        val gone = before.packages.joinToString("、").ifBlank { "${before.appWindows} 个应用窗口" }
        return when (verdict) {
            Verdict.DISPLAY_GONE ->
                "该命令执行后，代理屏 display=${before.displayId} 已不存在（屏幕被关闭，或其持有者已退出）。" +
                    "命令本身未被撤回；该屏上已无可操作对象。" +
                    "不要使用终端建屏、关屏或转移任务：需要重新打开目标应用时使用 launch_app，然后 observe_screen。"
            Verdict.APPS_GONE ->
                "该命令执行后，代理屏 display=${after?.displayId ?: before.displayId} 上的应用窗口全部消失（命令前为 $gone）。" +
                    "强制停止应用、把任务转移到其他屏、清理后台均会产生该结果。命令本身未被撤回；" +
                    "请用 launch_app 重新打开目标应用并 observe_screen，不要追加终端命令尝试恢复。"
        }
    }

    /** null = 这一轮没有证据（没有屏、无障碍服务不在、清单读不出来）。 */
    private fun read(context: Context): Reading? {
        val display = AgentDisplayTarget.peekIgnoringPark(context) ?: return null
        val service = AgentAccessibilityService.current() ?: return null
        val windows = runCatching {
            AgentDisplayTarget.windowsOn(service, display.displayId)
                .filter { it.type == AccessibilityWindowInfo.TYPE_APPLICATION }
        }.getOrNull() ?: return null
        return Reading(display.displayId, windows.size, packagesOf(windows))
    }

    /** 只给人看的那句当面向用；最多取两个根节点，不为一句提醒多花 binder 调用。 */
    private fun packagesOf(
        windows: List<AccessibilityWindowInfo>,
    ): Set<String> = windows.take(2).mapNotNull { window ->
        runCatching { window.root?.packageName?.toString()?.trim() }.getOrNull()?.takeIf { it.isNotEmpty() }
    }.toSet()
}
