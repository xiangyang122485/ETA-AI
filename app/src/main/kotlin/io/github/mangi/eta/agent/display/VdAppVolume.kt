package io.github.mangi.eta.agent.display

import java.lang.reflect.Method

/**
 * 虚拟屏里的 App 静音：用 vivo 自己的「应用音量单独调节」，把屏内 App 的媒体音量压到 0。
 *
 * 为什么不用 AudioPolicy 的自定义策略改道：注册一条 RENDER mix——不管按 UID 还是按 usage 匹配——
 * 都会让主屏正在播声音的 App 反复拆重建音轨、外放通道反复重挂，用户听见断续和"咔哒"电流声
 * （2026-10-25 两种匹配方式各测一次，都是他当场听出来的）。这条路线是纯音量参数，不动路由：
 * 2026-10-25 16:09 实测同一条 AudioTrack 的增益 −28dB → −inf → −28dB，轨 id / session / port 全程不变。
 *
 * **参数形态必须剥掉表名，这是唯一一处"返回值骗人"的坑。** vivo 的
 * `FeatureVolume.setAppMediaVolToNative` 先 `substring("VIVO_MEDIA_VOL_INDIVIDUAL:".length)` 再拼
 * `"appMediaVol_" + 那张表`，所以 native 认的是 `appMediaVol_<包>=<0..10>`。带上表名下发（照
 * settings 里那张表的写法抄）会被 native 当成一个不存在的包名：rc 照样 0，增益纹丝不动。
 * 上面那张 A/B/A 表就是把这两种写法各发一次量出来的。
 *
 * **不能凭返回值判断压住了没有。** rc=0 只代表音频服务收下了请求：自带音乐（`com.android.bbkmusic`）
 * 他自己用 vivo 面板拉到 0 也照放——能上原子岛的那批 App 不受「应用音量单独调节」管。所以每次下发之后
 * 都去 `dumpsys media.audio_flinger` 量这个 uid 有没有仍在出声的媒体轨（[probe]）：量不到才算 silent，
 * 量到 finite 增益就是 leaky，包名查不到 uid 或 dump 读不到就维持上一轮并如实报 pending。
 * 宁可报 leaky/pending，也不许报"已静音"。
 *
 * **只管媒体流**：屏里 App 的按键音那类 `ASSISTANCE_SONIFICATION` 走系统提示音通道，vivo 没有
 * 按 App 的非媒体音量接口（`com.vivo.media.FeatureVolume` 里只有 `getAppMediaVolume` /
 * `setMediaVolumeForApp` / `setAppMediaVolToNative` 这一组媒体接口），实测设 0 设 10 那条轨增益不动。
 *
 * 参数只存在于音频服务的内存里，不随本进程死亡回收：宿主正常退出必撤（[stop]）。
 *
 * **撤是"把值推回去"，不是"删条目"**：native 那张表按包名合并（面板调一个 App 不会清掉别的 App），
 * 框架侧也没有删除单条的接口，所以出屏时推的是**他自己在声音助手里存的那档值**，他没存过的推 10
 * （10 是刻度顶，实测与"没有这条目"一样不衰减）。裸参数名 `appMediaVol_` 不是恢复命令，别指望它。
 */
internal class VdAppVolume private constructor(private val setParameters: Method) {

    private var pushed = LinkedHashSet<String>()

    /** 包名 → uid。判"压住了没有"要用，一个包查一次就缓存住。 */
    private val uids = HashMap<String, Int>()

    /** 上一轮实测出来的"仍在出声"和"没能确认"的包。读不到 dump 时保持上一轮。 */
    private var leaking = emptySet<String>()

    private var unconfirmed = emptySet<String>()

    private var probed = false

    @Volatile
    private var stopped = false

    /**
     * `off`=这条能力在本机搭不起来，`idle`=屏里没有 App，`silent`=实测过、屏内媒体轨都没出声，
     * `leaky`=至少有一个 App 正带着可听见的媒体轨待在屏里，`pending`=发过但还没实测出来。
     * 没实测过之前不冒充 silent。
     */
    val stateLabel: String
        get() =
            when {
                stopped -> "off"
                pushed.isEmpty() -> "idle"
                leaking.isNotEmpty() -> "leaky"
                !probed || unconfirmed.isNotEmpty() -> "pending"
                else -> "silent"
            }

    val mutedPackages: List<String>
        get() = pushed.toList()

    /** 此刻压着的包 → 各自该恢复到的档：落给进程外看门狗，宿主被信号杀掉时由它推回。 */
    fun snapshot(): Map<String, String> = pushed.associateWith { restoreValueOf(it) }

    /** 给状态文件看的明细：压不住的是哪些，还没法确认的是哪些。 */
    val detailLabel: String
        get() {
            if (pushed.isEmpty()) return ""
            val leak = if (leaking.isEmpty()) "" else "leak:" + leaking.joinToString("+")
            val unknown = if (unconfirmed.isEmpty()) "" else "unconfirmed:" + unconfirmed.joinToString("+")
            return listOf(leak, unknown).filter { it.isNotEmpty() }.joinToString(" ")
        }

    /**
     * 屏里换人了就把手势对齐：新进屏的压 0，出屏的按他原来那档推回去。
     *
     * 逐条下发而不是整张表——面板就是这么发的，一次一条，native 按包名合并。
     * 返回"这一轮真的动过"，宿主据此决定要不要立刻补一次实测。
     * 某一条推失败就不把它记进 [pushed]：下一轮还会算出差异重试，而不是把"以为静音了"当成"真的静音了"。
     */
    fun reconcile(packages: Set<String>): Boolean {
        if (stopped) return false
        val wanted = packages.filterTo(LinkedHashSet()) { it.contains('.') }
        val toMute = wanted - pushed
        val toRelease = pushed - wanted
        if (toMute.isEmpty() && toRelease.isEmpty()) return false
        resolveUids(toMute)
        var changed = false
        for (pkg in toMute) if (push(pkg, MUTED)) {
            pushed += pkg
            changed = true
        }
        for (pkg in toRelease) if (push(pkg, restoreValueOf(pkg))) {
            pushed -= pkg
            changed = true
        }
        if (changed) probed = false
        return changed
    }

    /**
     * 量一次：屏里这批 App 有没有正在出声的媒体轨。
     *
     * 读不到 dump 就什么都不改——把"读不到"当成"静音成功"正是这次要避免的谎报。
     */
    fun probe() {
        if (stopped || pushed.isEmpty()) return
        val audible = audibleMediaUids() ?: return
        val stillLoud = LinkedHashSet<String>()
        val notSure = LinkedHashSet<String>()
        for (pkg in pushed) {
            val uid = uids[pkg] ?: run { notSure += pkg; continue }
            if (uid in audible) stillLoud += pkg
        }
        leaking = stillLoud
        unconfirmed = notSure
        probed = true
    }

    /**
     * 撤干净。进程退出路径上必须走到，否则 App 被沉回主屏之后还是哑的。
     *
     * 返回**没撤掉**的那些包名：这份静音只活在音频服务的内存里，本进程一死再没人会推第二次，
     * 所以他主屏上那个 App 会一直不出声而没人知道是谁干的。调用方要把这几个名字落进状态与日志。
     */
    fun stop(): List<String> {
        if (stopped) return emptyList()
        stopped = true
        val targets = pushed.toList()
        pushed = LinkedHashSet()
        val unrestored = targets.filterNot { push(it, restoreValueOf(it)) }
        if (unrestored.isNotEmpty()) {
            println("[audio] RESTORE FAILED ${unrestored.joinToString("+")}：这几档静音设置仍保留在音频服务中，本进程退出后不会被自动撤销")
        }
        return unrestored
    }

    private fun push(pkg: String, value: String): Boolean =
        runCatching { (setParameters.invoke(null, "$PARAMETER$pkg=$value") as? Int) ?: -1 }
            .fold(
                onSuccess = { rc ->
                    println("[audio] $pkg=$value rc=$rc")
                    rc == 0
                },
                onFailure = {
                    println("[audio] push $pkg=$value failed ${it.javaClass.simpleName} ${it.message}")
                    false
                },
            )

    /**
     * 此刻有哪些 uid 正带着"能听见的媒体轨"（活动中的 STREAM_MUSIC，且增益不是 −inf）。
     *
     * 增益列是唯一算数的证据：参数返回值 rc=0 只说明服务收下了请求。
     * 读不到 dump 返回 null，调用方必须沿用上一轮结论。
     */
    private fun audibleMediaUids(): Set<Int>? {
        val text =
            runCatching {
                // stderr 必须并进 stdout：dumpsys 常往 stderr 写警告，管道缓冲写满后它就不退了，
                // 而 stdout 永不 EOF，下面这句 readText() 会一直挂着（同文件 savedTable 已经这么并过）。
                val process = ProcessBuilder("dumpsys", "media.audio_flinger")
                    .redirectErrorStream(true)
                    .start()
                // 宿主进程按节拍一直 fork：父进程这一端的 stdin 不写就得当场交回，不然每轮留一个 fd 挂到 GC。
                runCatching { process.outputStream.close() }
                val output = process.inputStream.bufferedReader().use { it.readText() }
                if (process.waitFor() != 0) null else output
            }.getOrNull() ?: return null
        val found = LinkedHashSet<Int>()
        var rows = 0
        for (line in text.lineSequence()) {
            val match = TRACK_ROW.find(line) ?: continue
            rows += 1
            val (_, active, _, uid, rest) = match.destructured
            if (active != "yes") continue
            val columns = rest.trim().split(WHITESPACE)
            // session, port, S, flags, format, channelMask, sampleRate, streamType, usage, contentType, 增益
            if (columns.size < GAIN_INDEX + 1) continue
            if (columns[STREAM_INDEX] != STREAM_MUSIC) continue
            if (columns[GAIN_INDEX] == SILENT_GAIN) continue
            uid.toIntOrNull()?.let(found::add)
        }
        // 一行轨道都没认出来：要么这台机的表头形态和这条正则不一样，要么此刻真的一条轨都没开。
        // 前者会把"没验过"洗成"实测全静音"——正是这份结论最不该出现的样子，所以按没读到处理，
        // 沿用上一轮结论并在 host.log 留下这句，改版把格式换掉时看得见。
        if (rows == 0) {
            println("[audio] dump read but no track row matched")
            return null
        }
        return found
    }

    /** 包名对应的 uid；查不到就先挂到 `unconfirmed`，不把它算成 leaky 也不算成 silent。 */
    private fun resolveUids(packages: Set<String>) {
        val missing = packages.filter { it !in uids }
        if (missing.isEmpty()) return
        val listing =
            runCatching {
                val process = ProcessBuilder("pm", "list", "packages", "-U")
                    .redirectErrorStream(true)
                    .start()
                runCatching { process.outputStream.close() }
                val output = process.inputStream.bufferedReader().use { it.readText() }
                if (process.waitFor() != 0) null else output
            }.getOrNull() ?: return
        for (line in listing.lineSequence()) {
            val match = PACKAGE_ROW.find(line) ?: continue
            val (pkg, uid) = match.destructured
            if (pkg in missing) uid.toIntOrNull()?.let { uids[pkg] = it }
        }
    }

    /**
     * 出屏该恢复成哪一档：他自己在声音助手里存过就还他那一档，没存过就给刻度顶（不衰减）。
     *
     * native 那张表没有"删掉某一条"的接口，框架侧也只用 put，所以只能推值。
     */
    private fun restoreValueOf(pkg: String): String = savedTable()[pkg] ?: UNATTENUATED

    /**
     * 读用户自己在「声音助手 → 应用音量单独调节」里存的表。
     *
     * 宿主进程里没有 Context，反射也拿不到 settings 服务（Stub 类不在 boot classpath），所以直接
     * fork 一个 `settings get`——只在恢复某个包的那一档时查，一次几十毫秒，不在热路径上。
     * 读不到就当没存过：恢复成刻度顶。
     */
    private fun savedTable(): Map<String, String> =
        runCatching {
            val process = ProcessBuilder("settings", "get", "system", SAVED_KEY)
                .redirectErrorStream(true)
                .start()
            runCatching { process.outputStream.close() }
            val text = process.inputStream.bufferedReader().use { it.readText() }.trim()
            val code = process.waitFor()
            if (code != 0) error("settings get rc=$code out=${text.take(60)}")
            // 他从没动过这个面板时值是 "null"，那是一张空表，不是读失败——不该为它写一行错误日志。
            if (text.isEmpty() || text == "null") return@runCatching emptyMap()
            require(text.startsWith("$TABLE:")) { "unexpected value ${text.take(60)}" }
            text.substring(TABLE.length + 1)
                .split(';')
                .mapNotNull { entry ->
                    val parts = entry.split('=', limit = 2)
                    if (parts.size == 2 && parts[0].contains('.')) parts[0] to parts[1] else null
                }
                .toMap()
        }.getOrElse {
            println("[audio] saved table unreadable ${it.javaClass.simpleName} ${it.message}")
            emptyMap()
        }

    companion object {
        /**
         * vivo 下发给 native 的参数前缀。后面直接跟 `<包>=<值>`，**不带表名**——
         * `VIVO_MEDIA_VOL_INDIVIDUAL:` 是 settings 里那张持久表的键，native 侧会被当成包名的一部分。
         */
        private const val PARAMETER = "appMediaVol_"

        /** 持久表的名字，只在解析 `app_individual_mediavol_saved_string` 时用。 */
        private const val TABLE = "VIVO_MEDIA_VOL_INDIVIDUAL"

        /** 用户自己那张表的存处，格式是 `<表名>:<包>=<0..10>;`。 */
        private const val SAVED_KEY = "app_individual_mediavol_saved_string"

        /** 刻度 0–10：0 即静音，10 即完全不衰减（实测与"表里没这条目"等效）。 */
        private const val MUTED = "0"
        private const val UNATTENUATED = "10"

        private val WHITESPACE = Regex("\\s+")

        /** AudioFlinger 的音轨行：轨号、是否活动、进程/uid，后面跟着一串固定顺序的列。 */
        private val TRACK_ROW = Regex("""^\s*(\d+)\s+(yes|no)\s+(\d+)/\s*(\d+)\s+(.*)$""")

        /** `pm list packages -U` 的行：`package:<包名> uid:<数字>`。 */
        private val PACKAGE_ROW = Regex("""^package:([^\s]+) uid:(\d+)""")

        private const val STREAM_INDEX = 7
        private const val GAIN_INDEX = 10
        private const val STREAM_MUSIC = "3"
        private const val SILENT_GAIN = "-inf"

        /**
         * 搭不起来返回 null，虚拟屏照常建：缺音频静音是功能缺一块，不是屏不能显示。
         *
         * `AudioSystem.setParameters` 是 hidden API，靠宿主启动时装好的豁免过反射。
         */
        fun start(): VdAppVolume? =
            runCatching {
                val method =
                    Class.forName("android.media.AudioSystem")
                        .getMethod("setParameters", String::class.java)
                VdAppVolume(method)
            }.getOrElse {
                println("[audio] unavailable ${it.javaClass.simpleName} ${it.message}")
                null
            }
    }
}
