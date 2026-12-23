package io.github.mangi.eta.agent.tool

import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowUsageStatsManager
import io.github.mangi.eta.agent.tool.personal.AgentPersonalContextTools

/**
 * #137：`recent_app_activity` 与 `app_usage_summary` 过去只认 `limit`、不认 `offset`：
 * 目录里也没有续读口子，模型想看到第 21 条应用只能自己改 `limit` 重来，超出上限就永远看不到。
 *
 * 这里钉四件事：第二页真是下一批（不是重放第一页）、`total` 是过滤后的总数而不是这一页的条数、
 * 翻到底不再给 `next_offset`、非法 `offset` 在查系统之前就被拒。
 * 两条工具的排序口径不同（时间新→旧 / 前台时长多→少），各自都验一遍。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class AgentUsagePagingTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private val tools by lazy { AgentPersonalContextTools(context) }

    private val usage get() = context.getSystemService(UsageStatsManager::class.java)
    private val shadowUsage: ShadowUsageStatsManager get() = shadowOf(usage)

    // ---------------------------------------------------------------- recent_app_activity

    @Test
    fun recentAppActivityWalksPagesNewestFirst() {
        val now = System.currentTimeMillis()
        addActivity("com.example.old", "OldActivity", now - 3_000)
        addActivity("com.example.middle", "MiddleActivity", now - 2_000)
        addActivity("com.example.new", "NewActivity", now - 1_000)
        // 暂停事件不该出现在活动列表里；它最"新"，一旦漏筛就会挤掉真正的第一条。
        shadowUsage.addEvent(
            event("com.example.new", "NewActivity", now - 500, UsageEvents.Event.ACTIVITY_PAUSED),
        )

        val first = execute("recent_app_activity", JSONObject().put("limit", 2))
        assertEquals("total 是过滤后总数，不能等同这一页的条数：$first", 3, first.getInt("total"))
        assertEquals(listOf("com.example.new", "com.example.middle"), packages(first))
        assertEquals(0, first.getInt("offset"))
        assertTrue("后面还有一条，必须给续读口子：$first", first.getBoolean("has_more"))
        assertEquals(2, first.getInt("next_offset"))

        val second =
            execute(
                "recent_app_activity",
                JSONObject().put("limit", 2).put("offset", first.getInt("next_offset")),
            )
        assertEquals(listOf("com.example.old"), packages(second))
        assertEquals(3, second.getInt("total"))
        assertFalse("翻到底就不该再有游标：$second", second.getBoolean("has_more"))
        assertFalse(second.has("next_offset"))

        val union = packages(first) + packages(second)
        assertEquals("翻页出现重复或丢行：$union", 3, union.toSet().size)
        assertTrue("活动类名丢了：$first", first.getJSONArray("items").getJSONObject(0).getString("activity") == "NewActivity")
        assertEquals(24, first.getInt("window_hours"))
    }

    @Test
    fun recentAppActivityPagesWithinThePackageFilter() {
        val now = System.currentTimeMillis()
        addActivity("com.example.keep", "OneActivity", now - 3_000)
        addActivity("com.example.skip", "OtherActivity", now - 2_000)
        addActivity("com.example.keep", "TwoActivity", now - 1_000)

        val first = execute("recent_app_activity", JSONObject().put("limit", 1).put("package_name", "com.example.keep"))
        assertEquals("total 是筛选后的总数：$first", 2, first.getInt("total"))
        assertEquals(listOf("com.example.keep"), packages(first))
        assertEquals("TwoActivity", first.getJSONArray("items").getJSONObject(0).getString("activity"))

        val second = execute("recent_app_activity", JSONObject().put("limit", 1).put("offset", 1).put("package_name", "com.example.keep"))
        assertEquals(listOf("com.example.keep"), packages(second))
        assertEquals("OneActivity", second.getJSONArray("items").getJSONObject(0).getString("activity"))
        assertFalse(second.getBoolean("has_more"))
    }

    @Test
    fun recentAppActivityRejectsUnusableOffsetsBeforeTouchingTheSystem() {
        listOf<Any>("abc", -1, DeviceListPaging.MAX_OFFSET + 1).forEach { bad ->
            val result = call("recent_app_activity", JSONObject().put("offset", bad))
            assertFalse("offset=$bad 被当成合法值了：$result", result.getBoolean("ok"))
            assertEquals("INVALID_ARGUMENT", result.getString("code"))
            assertTrue("拒绝语要告诉模型怎么接着翻：$result", result.getString("message").contains("offset"))
        }
    }

    // ---------------------------------------------------------------- app_usage_summary

    @Test
    fun appUsageSummaryPagesByForegroundTime() {
        val now = System.currentTimeMillis()
        addUsage("com.example.ten", 1_000, now)
        addUsage("com.example.thirty", 3_000, now)
        addUsage("com.example.twenty", 2_000, now)
        // 前台 0 ms 的不该占名额，也不该进 total。
        addUsage("com.example.idle", 0, now)

        val first = execute("app_usage_summary", JSONObject().put("limit", 2))
        assertEquals(3, first.getInt("total"))
        assertEquals(listOf("com.example.thirty", "com.example.twenty"), packages(first))
        assertTrue(first.getBoolean("has_more"))
        assertEquals(2, first.getInt("next_offset"))

        val second = execute("app_usage_summary", JSONObject().put("limit", 2).put("offset", 2))
        assertEquals(listOf("com.example.ten"), packages(second))
        assertFalse(second.getBoolean("has_more"))
        assertFalse(second.has("next_offset"))
        assertEquals(1_000L, second.getJSONArray("items").getJSONObject(0).getLong("foreground_ms"))
    }

    @Test
    fun appUsageSummaryPastTheEndIsAnEmptyPageWithoutACursor() {
        addUsage("com.example.only", 5_000, System.currentTimeMillis())

        val result = execute("app_usage_summary", JSONObject().put("offset", 10))
        assertEquals(0, result.getInt("count"))
        assertEquals(1, result.getInt("total"))
        assertFalse(result.getBoolean("has_more"))
        assertFalse(result.has("next_offset"))
    }

    @Test
    fun appUsageSummaryRejectsUnusableOffsets() {
        listOf<Any>("abc", -1, DeviceListPaging.MAX_OFFSET + 1).forEach { bad ->
            val result = call("app_usage_summary", JSONObject().put("offset", bad))
            assertFalse("offset=$bad 被当成合法值了：$result", result.getBoolean("ok"))
            assertEquals("INVALID_ARGUMENT", result.getString("code"))
        }
    }

    // ---------------------------------------------------------------- 组装

    private fun addActivity(packageName: String, activity: String, timestamp: Long) {
        shadowUsage.addEvent(
            event(packageName, activity, timestamp, UsageEvents.Event.ACTIVITY_RESUMED),
        )
    }

    private fun event(packageName: String, activity: String, timestamp: Long, type: Int) =
        ShadowUsageStatsManager.EventBuilder
            .buildEvent()
            .setPackage(packageName)
            .setClass(activity)
            .setTimeStamp(timestamp)
            .setEventType(type)
            .build()

    private fun addUsage(packageName: String, foregroundMs: Long, now: Long) {
        shadowUsage.addUsageStats(
            UsageStatsManager.INTERVAL_DAILY,
            ShadowUsageStatsManager.UsageStatsBuilder
                .newBuilder()
                .setPackageName(packageName)
                .setFirstTimeStamp(now - 1_000)
                .setLastTimeStamp(now)
                .setLastTimeUsed(now)
                .setTotalTimeInForeground(foregroundMs)
                .build(),
        )
    }

    private fun packages(json: JSONObject): List<String> =
        (0 until json.getJSONArray("items").length())
            .map { json.getJSONArray("items").getJSONObject(it).getString("package_name") }

    private fun execute(name: String, args: JSONObject): JSONObject =
        call(name, args).also { assertTrue("$name 没有成功返回：$it", it.optBoolean("ok")) }

    private fun call(name: String, args: JSONObject): JSONObject =
        JSONObject(requireNotNull(tools.execute(name, args)).content)
}
