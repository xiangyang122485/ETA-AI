package io.github.mangi.eta.agent.tool

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import io.github.mangi.eta.agent.device.BoundedRootCommandExecutor
import io.github.mangi.eta.agent.device.PrivilegedCommandChannel
import io.github.mangi.eta.agent.model.provider.AgentModelClient
import io.github.mangi.eta.agent.skill.SkillIndexService
import io.github.mangi.eta.core.AgentLogger
import io.github.mangi.eta.data.db.EtaDatabase
import java.io.File
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowPackageManager
import io.github.mangi.eta.agent.tool.device.AgentStructuredDeviceTools

/**
 * #140：列表类工具把结果截断了，模型手里却没有能接着读的口子。
 *
 * 这一批里两条内存匹配表（`search_apps`、`skills_list`）过去只认 `limit`：超出上限的匹配项
 * 既不出现、也没有 `has_more`，模型只能断言"一共就这些"。两条实时排名（`top_memory_apps`、
 * `top_storage_apps`）同样只回一屏。这里钉四件事，每条工具都过一遍：
 * - 第二页真是下一批，翻到底不再给游标；
 * - `total` 是过滤后的总数，不是这一页的条数；
 * - 非法 `offset`/`limit` 在干活之前就被拒（通道里什么都没准备，真去执行会直接抛）；
 * - `top_memory_apps` 的 `scan_truncated` 与"只给了前几页"分开讲：进程表本身没扫全时，
 *   哪怕这一页已经把行发完，`truncated` 也必须为 true。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class AgentListPagingTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private val context: Context get() = RuntimeEnvironment.getApplication()

    @Before
    fun setUp() {
        EtaDatabase.closeForTests()
        context.deleteDatabase("eta.db")
    }

    // ---------------------------------------------------------------- search_apps

    @Test
    fun searchAppsFindsSystemLauncherAppByDefault() {
        val shadow = shadowOf(context.packageManager)
        installApp(shadow, "com.android.settings", label = "设置", isSystem = true, withLauncher = true)
        installApp(shadow, "com.example.launcherclock", label = "时钟", isSystem = false, withLauncher = true)
        val tools = localTools()

        val settings = execute(tools, "search_apps", JSONObject().put("query", "设置"))
        assertEquals("带桌面图标的系统应用默认就该搜得到：$settings", listOf("com.android.settings"), packages(settings))
        assertFalse("默认档直接搜到了，不该扩档：$settings", settings.has("note"))
        assertFalse(settings.getBoolean("include_system"))

        val clock = execute(tools, "search_apps", JSONObject().put("query", "时钟"))
        assertEquals(listOf("com.example.launcherclock"), packages(clock))
        tools.close()
    }

    @Test
    fun searchAppsFallsBackToSystemPackagesWithoutLauncher() {
        val shadow = shadowOf(context.packageManager)
        installApp(shadow, "com.android.BBKClock", label = "闹钟", isSystem = true, withLauncher = false)
        val tools = localTools()

        val found = execute(tools, "search_apps", JSONObject().put("query", "闹钟"))
        assertEquals("默认档零匹配要自动扩到系统包：$found", listOf("com.android.BBKClock"), packages(found))
        assertTrue("扩档了必须标出来：$found", found.getBoolean("include_system"))
        assertTrue("扩档原因要写给模型看：$found", found.getString("note").contains("include_system=true"))
        tools.close()
    }

    @Test
    fun searchAppsWalksEveryMatchOnce() {
        val shadow = shadowOf(context.packageManager)
        (1..5).forEach { index ->
            installLauncherApp(shadow, "com.example.pagingapp$index")
        }
        val tools = localTools()

        val first = execute(tools, "search_apps", JSONObject().put("query", "pagingapp").put("limit", 2))
        assertEquals("total 是匹配总数，不是这一页的条数：$first", 5, first.getInt("total"))
        assertEquals(2, first.getInt("count"))
        assertEquals(0, first.getInt("offset"))
        assertEquals(listOf("com.example.pagingapp1", "com.example.pagingapp2"), packages(first))
        assertTrue("后面还有三条，必须给续读口子：$first", first.getBoolean("has_more"))
        assertTrue(first.getBoolean("truncated"))
        assertEquals(2, first.getInt("next_offset"))

        val second = execute(tools, "search_apps", JSONObject().put("query", "pagingapp").put("limit", 2).put("offset", first.getInt("next_offset")))
        assertEquals(listOf("com.example.pagingapp3", "com.example.pagingapp4"), packages(second))
        assertEquals(5, second.getInt("total"))
        assertEquals(4, second.getInt("next_offset"))

        val third = execute(tools, "search_apps", JSONObject().put("query", "pagingapp").put("offset", second.getInt("next_offset")))
        assertEquals(listOf("com.example.pagingapp5"), packages(third))
        assertFalse("翻到底就不该再有游标：$third", third.getBoolean("has_more"))
        assertFalse(third.getBoolean("truncated"))
        assertFalse("到底时不许留一个 next_offset 让模型继续翻：$third", third.has("next_offset"))

        val union = packages(first) + packages(second) + packages(third)
        assertEquals("翻页出现重复或丢行：$union", 5, union.toSet().size)
        tools.close()
    }

    @Test
    fun searchAppsRejectsPagingArgumentsItCannotHonor() {
        // 通道与包表都准备好了也没用：这些参数必须在数匹配表之前被拒。
        val tools = localTools()
        listOf(
            "offset" to -1,
            "offset" to DeviceListPaging.MAX_OFFSET + 1,
            "offset" to "2",
            "offset" to 2.5,
            "limit" to 0,
            "limit" to 21,
            "limit" to "2",
        ).forEach { (key, bad) ->
            val result = call(tools, "search_apps", JSONObject().put("query", "pagingapp").put(key, bad))
            assertFalse("$key=$bad 被当成合法值了：$result", result.getBoolean("ok"))
            assertEquals("$key=$bad", "INVALID_ARGUMENT", result.getString("code"))
            assertTrue("拒绝语要点名是哪个参数：$result", key in result.getString("message"))
        }
        tools.close()
    }

    // ---------------------------------------------------------------- skills_list

    @Test
    fun skillsListWalksEveryMatchOnce() {
        val skillsRoot = temporaryFolder.newFolder("skills")
        val expectedIds = (1..5).map { "page-skill-$it" }
        expectedIds.forEach { id -> writeSkill(skillsRoot, id) }
        val indexService = SkillIndexService(context, skillsRoot)
        indexService.listSkillsForManagement(forceRefresh = true)
        val tools = localTools(skillIndexService = indexService, availableSkillIds = expectedIds.toSet())

        val first = execute(tools, "skills_list", JSONObject().put("query", "page-skill").put("limit", 2))
        assertEquals("total 是匹配总数，不是这一页的条数：$first", 5, first.getInt("total"))
        assertEquals(2, first.getInt("count"))
        assertEquals(0, first.getInt("offset"))
        assertTrue(first.getBoolean("has_more"))
        assertEquals(2, first.getInt("next_offset"))

        val second = execute(tools, "skills_list", JSONObject().put("query", "page-skill").put("limit", 2).put("offset", first.getInt("next_offset")))
        assertEquals(2, second.getInt("count"))
        assertEquals(4, second.getInt("next_offset"))

        val third = execute(tools, "skills_list", JSONObject().put("query", "page-skill").put("offset", second.getInt("next_offset")))
        assertEquals(1, third.getInt("count"))
        assertEquals(5, third.getInt("total"))
        assertFalse("翻到底就不该再有游标：$third", third.getBoolean("has_more"))
        assertFalse(third.has("next_offset"))

        val union = ids(first) + ids(second) + ids(third)
        assertEquals("翻页出现重复或丢项：$union", 5, union.toSet().size)
        assertEquals("翻页拿到的 Skill 集合不对：$union", expectedIds.toSet(), union.toSet())

        val past = execute(tools, "skills_list", JSONObject().put("query", "page-skill").put("offset", 50))
        assertEquals(0, past.getInt("count"))
        assertEquals(5, past.getInt("total"))
        assertFalse(past.getBoolean("has_more"))

        val rejected = call(tools, "skills_list", JSONObject().put("offset", "2"))
        assertEquals("INVALID_ARGUMENT", rejected.getString("code"))
        val rejectedLimit = call(tools, "skills_list", JSONObject().put("limit", 201))
        assertEquals("INVALID_ARGUMENT", rejectedLimit.getString("code"))
        tools.close()
    }

    // ---------------------------------------------------------------- top_memory_apps

    @Test
    fun topMemoryAppsPagesTheRankingNewestSnapshotFirst() {
        val ps = buildString {
            append("PID RSS NAME\n")
            (1..12).forEach { index -> append("$index ${index * 100} com.example.p$index\n") }
        }
        val tools = deviceTools(Triple("ps -A -o PID,RSS,NAME", ps, false))

        val first = execute(tools, "top_memory_apps", JSONObject().put("limit", 5))
        assertEquals(12, first.getInt("total"))
        assertEquals(5, first.getInt("count"))
        assertEquals(0, first.getInt("offset"))
        assertEquals("排名要从大到小", listOf("com.example.p12", "com.example.p11", "com.example.p10", "com.example.p9", "com.example.p8"), processes(first))
        assertTrue(first.getBoolean("has_more"))
        assertEquals(5, first.getInt("next_offset"))
        assertFalse("进程表扫全了，scan_truncated 必须为 false：$first", first.getBoolean("scan_truncated"))
        assertEquals("live_snapshot", first.getString("pagination_consistency"))

        val second = execute(tools, "top_memory_apps", JSONObject().put("limit", 5).put("offset", first.getInt("next_offset")))
        assertEquals(listOf("com.example.p7", "com.example.p6", "com.example.p5", "com.example.p4", "com.example.p3"), processes(second))

        val third = execute(tools, "top_memory_apps", JSONObject().put("offset", second.getInt("next_offset")))
        assertEquals(listOf("com.example.p2", "com.example.p1"), processes(third))
        assertEquals(12, third.getInt("total"))
        assertFalse("翻到底就不该再有游标：$third", third.getBoolean("has_more"))
        assertFalse(third.has("next_offset"))

        val union = processes(first) + processes(second) + processes(third)
        assertEquals("翻页出现重复或丢进程：$union", 12, union.toSet().size)
    }

    @Test
    fun topMemoryAppsKeepsScanTruncationSeparateFromTheListCut() {
        // 进程表本身被读取上限截断：这一页已经把扫到的行发完，has_more=false，但排名是在半张表上算的。
        val ps = buildString {
            append("PID RSS NAME\n")
            (1..3).forEach { index -> append("$index ${index * 100} com.example.p$index\n") }
        }
        val tools = deviceTools(Triple("ps -A -o PID,RSS,NAME", ps, true))

        val page = execute(tools, "top_memory_apps", JSONObject().put("limit", 10))
        assertEquals(3, page.getInt("count"))
        assertEquals(3, page.getInt("total"))
        assertFalse("扫到的行都发完了，不该再给游标：$page", page.getBoolean("has_more"))
        assertFalse(page.has("next_offset"))
        assertTrue("表没扫全，必须单独说清：$page", page.getBoolean("scan_truncated"))
        assertTrue("表没扫全时整份结果就算被截：$page", page.getBoolean("truncated"))
    }

    @Test
    fun topMemoryAppsRejectsUnusablePagingArgumentsBeforeRunningAnything() {
        // 通道里没有准备任何输出：只要它真去跑 ps，CannedChannel 就会抛出来。
        val tools = deviceTools()

        listOf<Any>(-1, DeviceListPaging.MAX_OFFSET + 1, "2", 2.5).forEach { bad ->
            val result = call(tools, "top_memory_apps", JSONObject().put("offset", bad))
            assertFalse("offset=$bad 被当成合法值了：$result", result.getBoolean("ok"))
            assertEquals("INVALID_ARGUMENT", result.getString("code"))
        }
        val badLimit = call(tools, "top_memory_apps", JSONObject().put("limit", 31))
        assertEquals("INVALID_ARGUMENT", badLimit.getString("code"))
    }

    // ---------------------------------------------------------------- top_storage_apps

    @Test
    fun topStorageAppsPagesTheRankingAndStopsAtTheEnd() {
        val diskstats = listOf(
            "Package Names: [\"com.example.s1\",\"com.example.s2\",\"com.example.s3\"]",
            "App Sizes: [1000,3000,2000]",
            "App Data Sizes: [0,0,0]",
            "Cache Sizes: [0,0,0]",
        ).joinToString("\n")
        val tools = deviceTools(Triple("dumpsys diskstats", diskstats, false))

        val first = execute(tools, "top_storage_apps", JSONObject().put("limit", 2))
        assertEquals(3, first.getInt("total"))
        assertEquals(2, first.getInt("count"))
        assertEquals(listOf("com.example.s2", "com.example.s3"), storagePackages(first))
        assertTrue(first.getBoolean("has_more"))
        assertEquals(2, first.getInt("next_offset"))
        assertEquals("live_snapshot", first.getString("pagination_consistency"))

        val second = execute(tools, "top_storage_apps", JSONObject().put("offset", 2))
        assertEquals(listOf("com.example.s1"), storagePackages(second))
        assertEquals(3, second.getInt("total"))
        assertFalse(second.getBoolean("has_more"))
        assertFalse(second.has("next_offset"))

        val past = execute(tools, "top_storage_apps", JSONObject().put("offset", 100))
        assertEquals(0, past.getInt("count"))
        assertEquals(3, past.getInt("total"))
        assertFalse(past.getBoolean("has_more"))

        val rejected = call(tools, "top_storage_apps", JSONObject().put("limit", 0))
        assertEquals("INVALID_ARGUMENT", rejected.getString("code"))
    }

    // ---------------------------------------------------------------- 组装

    private fun localTools(
        skillIndexService: SkillIndexService? = null,
        availableSkillIds: Set<String> = emptySet(),
    ): AgentLocalTools =
        AgentLocalTools(
            context = context,
            logger = NoOpLogger,
            deviceDirectToolsEnabled = { true },
            deviceSensitiveReadToolsEnabled = { true },
            deviceSensitiveActionToolsEnabled = { true },
            skillIndexService = skillIndexService,
            runAvailableSkillIds = availableSkillIds,
            rootAvailable = { false },
            privilegedAvailable = { false },
        )

    private fun deviceTools(vararg canned: Triple<String, String, Boolean>): AgentStructuredDeviceTools {
        val root =
            BoundedRootCommandExecutor(
                NoOpLogger,
                rootAvailable = { false },
                channel = CannedChannel(canned.toList()),
            )
        return AgentStructuredDeviceTools(
            context = context,
            logger = NoOpLogger,
            root = root,
            rootAvailable = { false },
            colorOs = { false },
        )
    }

    private fun installLauncherApp(shadow: ShadowPackageManager, packageName: String) {
        installApp(shadow, packageName, label = packageName, isSystem = false, withLauncher = true)
    }

    private fun installApp(
        shadow: ShadowPackageManager,
        packageName: String,
        label: String,
        isSystem: Boolean,
        withLauncher: Boolean,
    ) {
        val applicationInfo =
            ApplicationInfo().apply {
                this.packageName = packageName
                nonLocalizedLabel = label
                sourceDir = File("/tmp/$packageName.apk").absolutePath
                dataDir = File("/tmp/$packageName").absolutePath
                if (isSystem) flags = ApplicationInfo.FLAG_SYSTEM
            }
        shadow.addPackage(
            PackageInfo().apply {
                this.packageName = packageName
                this.applicationInfo = applicationInfo
                versionCode = 1
                versionName = "1.0"
            }
        )
        if (!withLauncher) return
        val component = ComponentName(packageName, "$packageName.MainActivity")
        shadow.addActivityIfNotPresent(component)
        shadow.addIntentFilterForActivity(
            component,
            IntentFilter(Intent.ACTION_MAIN).apply { addCategory(Intent.CATEGORY_LAUNCHER) },
        )
    }

    private fun writeSkill(skillsRoot: File, id: String) {
        val root = File(skillsRoot, id).also { it.mkdirs() }
        File(root, "SKILL.md").writeText(
            """
            ---
            name: $id
            description: Paging fixture skill $id.
            ---

            # $id
            """.trimIndent(),
        )
    }

    private fun execute(tools: AgentLocalTools, name: String, args: JSONObject): JSONObject =
        call(tools, name, args).also { assertTrue("$name 没有成功返回：$it", it.optBoolean("ok")) }

    private fun call(tools: AgentLocalTools, name: String, args: JSONObject): JSONObject =
        JSONObject(tools.execute(AgentModelClient.ToolCall("call-$name", name, args.toString())).content)

    private fun execute(tools: AgentStructuredDeviceTools, name: String, args: JSONObject): JSONObject =
        call(tools, name, args).also { assertTrue("$name 没有成功返回：$it", it.optBoolean("ok")) }

    private fun call(tools: AgentStructuredDeviceTools, name: String, args: JSONObject): JSONObject =
        JSONObject(requireNotNull(tools.execute(name, args)).content)

    private fun packages(json: JSONObject): List<String> =
        (0 until json.getJSONArray("apps").length())
            .map { json.getJSONArray("apps").getJSONObject(it).getString("package_name") }

    private fun ids(json: JSONObject): List<String> =
        (0 until json.getJSONArray("items").length())
            .map { json.getJSONArray("items").getJSONObject(it).getString("id") }

    private fun processes(json: JSONObject): List<String> =
        (0 until json.getJSONArray("items").length())
            .map { json.getJSONArray("items").getJSONObject(it).getString("process") }

    private fun storagePackages(json: JSONObject): List<String> =
        (0 until json.getJSONArray("items").length())
            .map { json.getJSONArray("items").getJSONObject(it).getString("package_name") }

    private class CannedChannel(
        private val canned: List<Triple<String, String, Boolean>>,
    ) : PrivilegedCommandChannel {
        override val name: String get() = "canned"

        override fun run(
            command: String,
            timeoutMillis: Long,
            maxOutputBytes: Int,
            input: ByteArray?,
        ): BoundedRootCommandExecutor.Result {
            val hit = canned.firstOrNull { (needle, _, _) -> needle in command }
                ?: throw AssertionError("探针没有为这条命令准备输出：$command")
            return BoundedRootCommandExecutor.Result(0, hit.second, "", false, hit.third)
        }
    }

    private object NoOpLogger : AgentLogger {
        override fun debug(message: () -> String) = Unit
        override fun info(message: String) = Unit
        override fun warn(message: String) = Unit
        override fun error(message: String, throwable: Throwable?) = Unit
    }
}
