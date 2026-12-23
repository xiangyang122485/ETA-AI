package io.github.mangi.eta.agent.display

import android.os.Binder
import java.lang.reflect.Constructor
import java.lang.reflect.Method

/**
 * 关屏前把屏里的 App「沉到主屏任务栈最底下」：进程不动、不冒到主屏、不抢焦点。
 *
 * 为什么必须做这一步：屏一 release，挂在它上面的 task 会被 ATMS 搬到 0 号屏并置成 `visible=true`，
 * 顺手把主屏焦点和软键盘目标一起带走（实测 1.8 秒内发生，用户正在看的界面被盖掉）。验收的两条要求
 * ——「进程不能自毁」「不能跳转到主屏」——用 `kill` 或 `am stack remove` 都只能满足一条，只能搬。
 *
 * 为什么在持有者里做而不是在 App 里做：这套 API 全程要求 `MANAGE_ACTIVITY_TASKS`，而它只发给 shell(2000)，
 * App 身份（uid 10xxx）一条都过不了。[AdbDisplayHost] 正是那个 shell 身份的进程，而且它是这块屏的创建者，
 * 「谁建的屏，谁负责把屏上的东西安置干净」在这里刚好落成同一段代码。
 *
 * 具体做法：
 * 2026-10-24 已在本机（vivo 测试机 / Android 16）用 shell 身份逐步实测通过：中转根 10ms 建出、
 * 按 `launchCookies` 认出，单个 WCT 把任务落到 `displayId=0 visible=false`，主屏 `mCurrentFocus`
 * 全程不变，App 进程 pid 不变，最后 `deleteRootTask` 收干净。
 *
 * 两条不能改的规矩：
 * - **绝不 register/unregister organizer**。注册了就去接管主屏的窗口层级，失败时能把用户屏幕搞黑；
 *   我们只靠自己那份 launch cookie 认中转根。
 * - **两跳 reparent 必须在同一个事务里**。第一跳（→中转根）负责把任务的 display 变成 0，
 *   第二跳（→null）的 `null` 按"任务当前所在屏"解析；分成两笔就只是在主屏上换个位置。
 */
internal object AdbTaskHandoff {

    /** 一次搬运的三种结果。`Failed` 的 detail 只放阶段名与异常类型，绝不放 Intent 载荷。 */
    sealed class Sink {
        /** 屏上本来就没有任务：什么都不用搬，直接 release。 */
        data object NothingToMove : Sink()

        /**
         * 全部落到 0 号屏最底部，带任务号，好写进 status 让人核对。
         *
         * [stagingLeftover] 是中转根没删掉的原始异常，空 = 删干净了。这一条**不算失败**：
         * 任务已经不在里面了，落点是对的；把它折进 [Failed] 会让用户主动要求的关屏被顶回去五分钟，
         * 而界面只能说"屏里的 App 搬不出去"——那句在这种时刻是假话。
         */
        data class Moved(val taskIds: List<Int>, val stagingLeftover: String = "") : Sink()

        /** 搬不动或搬到一半失败：调用方必须当作"没安置好"，因为任务可能已经被 hide 过。 */
        data class Failed(val detail: String) : Sink()
    }

    /** 为什么这次要收屏。能不能拒绝取决于"是谁要求的"，不取决于搬得动搬不动。 */
    enum class ReleaseReason {
        /** App 或用户主动要求关闭——这一条可以拒绝。 */
        COMMAND_STOP,

        /** 保活窗口到期。 */
        DEADLINE_EXPIRED,

        /** Eta 进程没了，屏必须跟着没。 */
        OWNER_GONE,
    }

    enum class Action { RELEASE, REFUSE }

    /**
     * 「不行就不关屏」的确切上限：只有**主动要求的关闭**在搬不动时才拒绝。
     *
     * 到期与主人死亡没有第二个选项——屏必须有活着的持有者，持有者一退出屏就归零，这时候不搬也得 release。
     * 所以那条承诺能做成的形态是"把这一次关闭顶回去，并如实说清为什么顶回去"。
     */
    fun releaseAction(reason: ReleaseReason, sink: Sink): Action =
        if (sink is Sink.Failed && reason == ReleaseReason.COMMAND_STOP) Action.REFUSE else Action.RELEASE

    /** 拒绝关闭之后再多守一会儿的窗口：够用户看见提示并决定怎么办，又不至于把屏焊死在别人手机上。 */
    const val REFUSE_HOLD_MS = 5L * 60L * 1_000L

    /**
     * 把 `displayId` 上的根任务逐个沉到 0 号屏最底部。
     *
     * 全程不抛异常：任何一步在 shell 身份下被拒（权限、隐藏 API 形态对不上、事务被驳回）都收成
     * [Sink.Failed]，由调用方决定拒绝收屏还是照常收屏。这条承诺是结构上的而不是逐句核对出来的——
     * 持有者一崩，它建的屏跟着没，屏里的 App 就被翻回主屏，正是这一步要防的事；所以连"搬运自己抛了"
     * 这种写错代码的场合都得变成一个结果，不能让它把进程带走。
     */
    fun sinkTasksOff(displayId: Int): Sink =
        runCatching { relocateRoots(displayId) }.getOrElse { Sink.Failed("搬运没跑起来：${it.describe()}") }

    /**
     * 这块屏上此刻有哪些 App（ATMS 根的 `topActivity` 包名，读不到退回 `realActivity`/`baseActivity`）。
     *
     * 要包名而不是 UID 是因为 vivo 的按 App 音量接口收的就是包名（见 [VdAppVolume]）。
     *
     * 返回 null 表示这一轮没读到——调用方必须沿用上一轮结论，而不是把静音全撤了：一次读失败
     * 不该让屏里的 App 突然出声。空集合才是"屏上确实没有 App"。
     *
     * 只认根任务：`getAllRootTaskInfos` 报的就是根，`parentTaskId` 那条只是把嵌在屏里的子任务
     * 排除在外（它们的音频由所属根任务带着）。
     */
    fun displayPackages(displayId: Int): Set<String>? =
        rootsOn(displayId)?.mapNotNull { root -> root.packageName.takeIf { it.isNotBlank() } }?.toSet()

    /**
     * 一块屏上「此刻摆在最上面」的那个根任务。降载要用它拿任务号。
     *
     * 不能按清单顺序猜：`getAllRootTaskInfos` 的顺序在这台机上不随搬运变化。判据先用 `isVisible`，
     * 再按最近活动时间排；两个都读不到就返回 null——搬错任务等于把他的另一个 App 甩到主屏上。
     */
    fun topRootTask(displayId: Int): Root? = rootsOn(displayId)?.let(::topOf)

    /**
     * 清单里「此刻摆在最上面」的那一个的判据。
     *
     * 单独暴露是为了让调用方自己先分辨 [rootsOn] 的 null（没读到）和空清单（真没有），
     * 而不是把两种都当成"屏里没 App"：那会劝用户白等，也会把一次读失败记成空屏结论。
     *
     * 两个判据一个都读不到时也返回 null，并且**调用方要说"读不出"而不是"空屏"**：
     * `visible` 与 `lastActiveTime` 都在 `maxWithOrNull` 里退化成同一个平值，那样的比较结果就是
     * 清单顺序，而清单顺序在这台机上不随搬运变化——按它搬会把用户的另一个 App 甩到他主屏上。
     */
    fun topOf(roots: List<Root>): Root? {
        val candidates = roots.filter { it.packageName.isNotBlank() }
        if (candidates.isEmpty()) return null
        val decidable = candidates.any { it.visible != null } || candidates.any { it.lastActiveEpochMs > 0L }
        if (!decidable) return null
        return candidates.maxWithOrNull(
            compareBy<Root> { if (it.visible == true) 1 else 0 }.thenBy { it.lastActiveEpochMs },
        )
    }

    /** 按任务号回读它现在在哪块屏、还看不看得见。清单里没有这个任务时返回 null。 */
    fun root(taskId: Int): Root? =
        runCatching { roots().mapNotNull { readRoot(it) }.firstOrNull { it.taskId == taskId } }.getOrNull()

    /**
     * 这块屏上的全部根任务；读不到返回 null（调用方必须沿用上一轮结论，不能当成"屏上没东西"）。
     *
     * 公开它就是为了把这两种情况分开：空清单才是"这个包名不在这块屏上"，null 只能说明清单没读出来。
     * [readRoot] 单个任务读不出来时只能给 null，所以"系统报有任务、我们一个都没读成"也必须算 null：
     * 当成空清单，[displayPackages] 会给调用方"屏里没有 App"，静音就在这种时刻被撤掉，而 App 还在屏里出声。
     */
    fun rootsOn(displayId: Int): List<Root>? = runCatching {
        val tasks = roots()
        val roots = tasks.mapNotNull { readRoot(it) }
        if (tasks.isNotEmpty() && roots.isEmpty()) return@runCatching null
        val placed = roots.filter { it.displayId >= 0 }
        if (roots.isNotEmpty() && placed.isEmpty()) return@runCatching null
        placed.filter { it.displayId == displayId }
    }.getOrNull()

    private fun readRoot(task: Any): Root? {
        val taskId = runCatching { intOf(task, "taskId") }.getOrDefault(-1)
        if (taskId <= 0) return null
        // 只认根：嵌在屏里的子任务的落点、可见性都由所属根带着（与 displayPackages 同一条口径）。
        if (runCatching { intOf(task, "parentTaskId") }.getOrDefault(-1) != -1) return null
        return Root(
            taskId = taskId,
            packageName = packageNameOf(task).orEmpty(),
            displayId = runCatching { intOf(task, "displayId") }.getOrDefault(-1),
            // 这台机上两个名字都在（RootTaskInfo.visible / TaskInfo.isVisible），值是一样的，
            // 但认哪个都可能被改版改掉，所以按顺序试；都读不到就是 null，不许当成"看不见"。
            visible = booleanOf(task, "isVisible") ?: booleanOf(task, "visible"),
            lastActiveEpochMs = runCatching { anyField(task, "lastActiveTime") as? Long }.getOrNull() ?: 0L,
        )
    }

    private fun booleanOf(task: Any, name: String): Boolean? =
        runCatching { anyField(task, name) as? Boolean }.getOrNull()

    /**
     * 根任务的现场快照。`visible=null` 与 `visible=false` 是两回事：前者是"读不到"，
     * 只能沿用别的判据，后者才是"确实不在这块屏上摆着"。
     */
    data class Root(
        val taskId: Int,
        val packageName: String,
        val displayId: Int,
        val visible: Boolean?,
        val lastActiveEpochMs: Long,
    )

    private fun packageNameOf(task: Any): String? =
        listOf("topActivity", "realActivity", "baseActivity")
            .asSequence()
            .mapNotNull { name ->
                val component = runCatching { anyField(task, name) }.getOrNull() ?: return@mapNotNull null
                runCatching {
                    component.javaClass.getMethod("getPackageName").invoke(component) as? String
                }.getOrNull()
            }
            .firstOrNull()

    private fun relocateRoots(displayId: Int): Sink {
        if (displayId <= 0) return Sink.NothingToMove
        val targets = runCatching {
            roots().filter { task -> intOf(task, "displayId") == displayId && intOf(task, "parentTaskId") == -1 }
        }.getOrElse { return Sink.Failed("读任务清单被拒：${it.describe()}") }
        if (targets.isEmpty()) return Sink.NothingToMove

        val api = runCatching { Api.resolve() }.getOrElse { return Sink.Failed("系统接口对不上：${it.describe()}") }
        val knownBefore = runCatching { roots().map { intOf(it, "taskId") } }.getOrDefault(emptyList()).toSet()
        val cookie = Binder()
        runCatching { api.createRootTask(cookie) }
            .onFailure { return Sink.Failed("建中转根被拒：${it.describe()}") }
        val staging = waitForStagingRoot(cookie, knownBefore)
            ?: return Sink.Failed("中转根建出来了但按 cookie 认不出来，不敢拿别的容器当落点")
        val stagingToken = runCatching { anyField(staging, "token") ?: error("字段为空") }
            .getOrElse { return Sink.Failed("中转根没有窗口令牌：${it.describe()}") }

        val moved = mutableListOf<Int>()
        for (target in targets) {
            val taskId = runCatching { intOf(target, "taskId") }.getOrElse { continue }
            // 每个任务重新取一次令牌：上一个搬完之后系统侧记录可能已经换过，拿旧的会撞到过期令牌。
            val fresh = runCatching { roots().firstOrNull { intOf(it, "taskId") == taskId } ?: target }
                .getOrDefault(target)
            val token = runCatching { anyField(fresh, "token") ?: error("字段为空") }.getOrElse {
                api.deleteQuietly(stagingToken)
                return Sink.Failed("task=$taskId 取不到窗口令牌：${it.describe()}；已搬 $moved")
            }
            // 先 hide 再搬：这一刻任务还挂在原屏上、只是不可见不可聚焦，主屏没有任何东西可抢。
            runCatching { api.hide(token) }.onFailure {
                api.deleteQuietly(stagingToken)
                return Sink.Failed("task=$taskId 先隐藏就被拒：${it.describe()}；已搬 $moved")
            }
            runCatching { api.sinkToBottom(token, stagingToken) }.onFailure {
                // 回滚成"看得见、能聚焦"，任务留在原屏：宁可屏还挂着、用户在屏上看得见它，
                // 也不要留一个既看不见又搬不走的孤儿。
                runCatching { api.reveal(token) }
                api.deleteQuietly(stagingToken)
                return Sink.Failed("task=$taskId 沉底事务被拒：${it.describe()}；已搬 $moved")
            }
            moved += taskId
        }
        // 中转根删不掉不影响任务落点（它们已经不在里面了），但必须记一笔，别让它变成幽灵容器。
        val deletion = runCatching { api.deleteRootTask(stagingToken) }.exceptionOrNull()
        return if (deletion == null) Sink.Moved(moved) else Sink.Moved(moved, deletion.describe())
    }

    /** 按 cookie 认出我们刚建的那块空中转根；认不出来就返回 null，绝不拿别人的容器当落点。 */
    private fun waitForStagingRoot(cookie: Binder, knownBefore: Set<Int>): Any? {
        repeat(20) {
            val candidates = runCatching {
                roots().filter { task ->
                    val cookies = runCatching { anyField(task, "launchCookies") }.getOrNull() as? List<*>
                    cookies != null && cookies.contains(cookie)
                }
            }.getOrDefault(emptyList())
            if (candidates.size > 1) return null
            if (candidates.size == 1) {
                val task = candidates.first()
                val id = runCatching { intOf(task, "taskId") }.getOrDefault(-1)
                if (id in knownBefore) return null
                // 改版那条重证（StagingRootGuard.checkRoot）里最值钱的两条：它必须是 0 号屏上的根容器。
                // 不是的话说明这块 ROM 把 cookie 挂到了别处，拿它当落点会把 App 搬进未知的层级里。
                val shapeOk = runCatching {
                    intOf(task, "displayId") == 0 && intOf(task, "parentTaskId") == -1
                }.getOrDefault(false)
                return if (shapeOk) task else null
            }
            Thread.sleep(100L)
        }
        return null
    }

    private fun roots(): List<Any> {
        val manager = Class.forName("android.app.ActivityTaskManager").getMethod("getService").invoke(null)
        val contract = Class.forName("android.app.IActivityTaskManager")
        return (contract.getMethod("getAllRootTaskInfos").invoke(manager) as? List<*>).orEmpty().filterNotNull()
    }

    private fun intOf(task: Any, name: String): Int = anyField(task, name) as Int

    private fun anyField(task: Any, name: String): Any? {
        var type: Class<*>? = task.javaClass
        while (type != null) {
            val field = type.declaredFields.firstOrNull { it.name == name }
            if (field != null) {
                field.isAccessible = true
                return field.get(task)
            }
            type = type.superclass
        }
        throw NoSuchFieldException(name)
    }

    private fun Throwable.describe(): String =
        ((javaClass.simpleName ?: "Throwable") + ":" + (message ?: "")).take(120).replace('\n', ' ')

    /**
     * 窗口容器接界的反射封装。构造阶段一次解析完所有方法，第一个副作用之前就把签名钉死，
     * 免得出错时任务层级已经被动过。
     */
    private class Api private constructor(
        private val organizer: Any,
        private val organizerClass: Class<*>,
        private val transactionType: Class<*>,
        private val containerToken: Class<*>,
        private val createMethod: Method,
        private val createArity: Int,
    ) {
        private val transactionCtor: Constructor<*> = transactionType.getConstructor()
        private val deleteMethod = organizerClass.getMethod("deleteRootTask", containerToken)
        private val childrenMethod = organizerClass.getMethod("getChildTasks", containerToken, IntArray::class.java)
        private val applyMethod = organizerClass.getMethod("applyTransaction", transactionType)
        private val setHidden =
            transactionType.getMethod("setHidden", containerToken, Boolean::class.javaPrimitiveType)
        private val setFocusable =
            transactionType.getMethod("setFocusable", containerToken, Boolean::class.javaPrimitiveType)
        private val reparent = transactionType.getMethod(
            "reparent",
            containerToken,
            containerToken,
            Boolean::class.javaPrimitiveType,
        )
        private val reorder =
            transactionType.getMethod("reorder", containerToken, Boolean::class.javaPrimitiveType)

        companion object {
            fun resolve(): Api {
                val organizerClass = Class.forName("android.window.TaskOrganizer")
                val transactionType = Class.forName("android.window.WindowContainerTransaction")
                val containerToken = Class.forName("android.window.WindowContainerToken")
                val binderType = Class.forName("android.os.IBinder")
                // 这台机实测有两种形态：(int,int,IBinder) 与 (int,int,IBinder,boolean)。
                // 尾巴上的布尔一律填 false——那是 removeWithTaskOrganizer，不是 onTop；
                // 位置靠 reorder(false) 往下压，而不是靠建根时摆到顶上。
                val create = organizerClass.methods.firstOrNull { candidate ->
                    val params = candidate.parameterTypes
                    if (candidate.name != "createRootTask" || params.size < 3) return@firstOrNull false
                    if (params[0] != Int::class.javaPrimitiveType || params[1] != Int::class.javaPrimitiveType) {
                        return@firstOrNull false
                    }
                    if (params[2] != binderType) return@firstOrNull false
                    (3 until params.size).all { params[it] == Boolean::class.javaPrimitiveType }
                } ?: throw NoSuchMethodException("createRootTask")
                // 空构造一个事务只为验签名，不动任何层级；organizer 只建一个实例，全程复用它。
                transactionType.getConstructor().newInstance()
                return Api(
                    organizer = organizerClass.getConstructor().newInstance(),
                    organizerClass = organizerClass,
                    transactionType = transactionType,
                    containerToken = containerToken,
                    createMethod = create,
                    createArity = create.parameterTypes.size,
                )
            }
        }

        fun createRootTask(cookie: Binder) {
            val arguments = arrayOfNulls<Any>(createArity)
            arguments[0] = 0 // display 0：中转根要建在主屏的默认层级里，任务才能落进主屏的堆叠顺序。
            arguments[1] = 1 // WINDOWING_MODE_FULLSCREEN
            arguments[2] = cookie
            for (index in 3 until createArity) arguments[index] = false
            createMethod.invoke(organizer, *arguments)
        }

        fun hide(token: Any) = applyOnce { change ->
            setHidden.invoke(change, token, true)
            setFocusable.invoke(change, token, false)
        }

        fun reveal(token: Any) = applyOnce { change ->
            setHidden.invoke(change, token, false)
            setFocusable.invoke(change, token, true)
        }

        /** 一个事务里做完：取消隐藏 → 跳进中转根（换到 0 号屏）→ 跳回默认层级 → 压到最底。 */
        fun sinkToBottom(token: Any, stagingToken: Any) = applyOnce { change ->
            setHidden.invoke(change, token, false)
            setFocusable.invoke(change, token, true)
            reparent.invoke(change, *arrayOf<Any?>(token, stagingToken, false))
            reparent.invoke(change, *arrayOf<Any?>(token, null, false))
            reorder.invoke(change, token, false)
        }

        /** 只删"我们按 cookie 认出来的那一块"，而且它必须已经空了。 */
        fun deleteRootTask(token: Any) {
            val children = childrenMethod.invoke(organizer, token, null) as? List<*>
            if (children != null && children.isNotEmpty()) {
                throw IllegalStateException("中转根里还剩 ${children.size} 个任务，删了就把它们一起带走")
            }
            if (deleteMethod.invoke(organizer, token) != true) throw IllegalStateException("deleteRootTask 没回 true")
        }

        fun deleteQuietly(token: Any) {
            runCatching { deleteRootTask(token) }
        }

        private inline fun applyOnce(build: (Any) -> Unit) {
            val change = transactionCtor.newInstance()
            build(change)
            applyMethod.invoke(organizer, change)
        }
    }
}
