package io.github.mangi.eta.data.model

import kotlinx.serialization.Serializable

/**
 * 「空闲自动清理」滑条的四档（分钟）。`0` = **用完即弃**：一次代理运行结束就把屏收掉。
 *
 * 0 是默认档，因为这块屏是给代理干活用的，不是给用户当第二块显示器用的；要留着做 GUI 操作的人
 * 自己往右挑。中间不做任何偷偷的换算——把它夹成一个有限时长就是对用户说了假话。
 */
val VIRTUAL_SCREEN_IDLE_MINUTES = intArrayOf(0, 10, 20, 60)

const val DEFAULT_VIRTUAL_SCREEN_IDLE_MINUTES = 0

/**
 * 「打开虚拟屏」这一项的两种做法。
 *
 * - [VIRTUAL_SCREEN_OPEN_MODE_MAP]（映射屏）：App 一步都不搬，主屏只显示它的画面。这条路**结构上不可能
 *   打断代理**——任务没动、屏没换，所以它是默认档。
 * - [VIRTUAL_SCREEN_OPEN_MODE_PARK]（打开屏）：把屏里那个 App 真搬到主屏，给的是能点的真像素。
 *   代理正在跑时先等它手上这一次屏上动作收尾再搬，代理的模型请求不被打断；旧坐标由迁移代号作废，
 *   搬完再把"App 到了主屏、可能被重建"交给它，见 `VirtualScreenCoordinator.beginDisplayAction`。
 * - [VIRTUAL_SCREEN_OPEN_MODE_CAPSULE]（胶囊小窗）：观看页一帧都不显示，画面交给点击胶囊展开的后台画布；
 *   推流面与逐帧截帧都只在画布里工作，避免两处同时挂面互相抢。
 */
const val VIRTUAL_SCREEN_OPEN_MODE_MAP = "map"
const val VIRTUAL_SCREEN_OPEN_MODE_PARK = "park"
const val VIRTUAL_SCREEN_OPEN_MODE_CAPSULE = "capsule"

const val DEFAULT_VIRTUAL_SCREEN_OPEN_MODE = VIRTUAL_SCREEN_OPEN_MODE_MAP

/**
 * 虚拟屏相对主屏的缩放（百分比）。
 *
 * 三档都是**同一个 dp 尺寸**——像素和密度一起等比缩，屏里 App 的排版、代理看到的控件相对位置
 * 都不变。变的只有像素多少，而这一档对我们是有实意义的：画面是逐帧截全屏位图来的，单帧 40–60ms
 * 就是按 1080×2400 量的（10-26 19:07 实测），缩一档画面就更跟手；代价是屏里的小字更糊，
 * 代理读图时看得清看不清要重新验。参考版那一行写的是"分辨率"，我们真正能给用户的是这个取舍。
 */
val VIRTUAL_SCREEN_RESOLUTION_SCALES = intArrayOf(100, 75, 50)

const val DEFAULT_VIRTUAL_SCREEN_RESOLUTION_SCALE = 100

@Serializable
data class VirtualScreenSettings(
    val enabled: Boolean = false,
    val idleTimeoutMinutes: Int = DEFAULT_VIRTUAL_SCREEN_IDLE_MINUTES,
    val openMode: String = VIRTUAL_SCREEN_OPEN_MODE_MAP,
    val resolutionScalePercent: Int = DEFAULT_VIRTUAL_SCREEN_RESOLUTION_SCALE,
    /**
     * 代理能不能把任务搬回主屏（或往主屏注入事件）。
     *
     * 默认开：这是代理本来就会的能力，关掉它等于削掉一条路，所以要用户自己表态。关掉之后审批档位
     * 是"直接不执行"而不是"问了再拒"——用户明确撤掉的能力不该再占用一次弹窗。
     * 只管代理的工具调用；用户自己在「打开虚拟屏」那一项上的搬运不受这条影响。
     */
    val allowMainScreenReturn: Boolean = true,

    /**
     * Root 息屏执行：仅 Root 执行身份可用，ADB/User 下界面置灰。
     * 开启后运行期间物理屏幕会熄灭但系统逻辑保持唤醒，虚拟屏与 GUI 持续可用。
     */
    val allowScreenOffExecution: Boolean = false,
) {
    fun normalized(): VirtualScreenSettings = copy(
        idleTimeoutMinutes = normalizeVirtualScreenIdleMinutes(idleTimeoutMinutes),
        openMode = normalizeVirtualScreenOpenMode(openMode),
        resolutionScalePercent = normalizeVirtualScreenResolutionScale(resolutionScalePercent),
    )

    /**
     * 交给设备侧持有者的保活秒数。
     *
     * 0 **不是**"永不关闭"，是「用完即弃」——运行期间另有 `VirtualScreenPolicy.IN_RUN_MINIMUM_HOLD_SECONDS`
     * 兜底（不然一边用一边把屏抽掉），运行一结束就收。
     */
    val holdSeconds: Int get() = normalized().idleTimeoutMinutes * 60

    /** 菜单那一项要不要真的搬屏；false 就退回"只看画面"。 */
    val opensOnMainScreen: Boolean get() = normalized().openMode == VIRTUAL_SCREEN_OPEN_MODE_PARK

    /** 画面是交给胶囊展开的后台画布，还是留在观看页；两者只能有一处挂面。 */
    val usesCapsuleWindow: Boolean get() = normalized().openMode == VIRTUAL_SCREEN_OPEN_MODE_CAPSULE
}

fun normalizeVirtualScreenIdleMinutes(value: Int): Int =
    if (VIRTUAL_SCREEN_IDLE_MINUTES.contains(value)) value else DEFAULT_VIRTUAL_SCREEN_IDLE_MINUTES

fun normalizeVirtualScreenOpenMode(value: String): String =
    if (value == VIRTUAL_SCREEN_OPEN_MODE_PARK || value == VIRTUAL_SCREEN_OPEN_MODE_CAPSULE) {
        value
    } else {
        VIRTUAL_SCREEN_OPEN_MODE_MAP
    }

fun normalizeVirtualScreenResolutionScale(value: Int): Int =
    if (VIRTUAL_SCREEN_RESOLUTION_SCALES.contains(value)) value else DEFAULT_VIRTUAL_SCREEN_RESOLUTION_SCALE
