package io.github.mangi.eta.data.repository

import android.content.Context
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

@RunWith(RobolectricTestRunner::class)
class NotificationHistoryRepositoryTest {
    private lateinit var context: Context
    private lateinit var repository: NotificationHistoryRepository

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        context.deleteDatabase("eta_notification_history.db")
        repository = NotificationHistoryRepository(context)
    }

    @After
    fun tearDown() {
        context.deleteDatabase("eta_notification_history.db")
    }

    @Test
    fun `query and package filters only return matching notification`() {
        val now = System.currentTimeMillis()
        repository.record("one", "com.example.food", "订单配送中", "骑手即将送达", null, now)
        repository.record("two", "com.example.chat", "新消息", "今晚见", null, now - 1)

        val result = JSONObject(repository.search("骑手", "com.example.food", 24, 20))

        assertEquals(1, result.getInt("count"))
        assertEquals("com.example.food", result.getJSONArray("items").getJSONObject(0).getString("package_name"))
    }

    @Test
    fun `same notification key replaces prior content and expired records are excluded`() {
        val now = System.currentTimeMillis()
        repository.record("same", "com.example.food", "旧状态", null, null, now - 1)
        repository.record("same", "com.example.food", "已送达", null, null, now)
        repository.record("expired", "com.example.food", "很久以前", null, null, now - 8L * 24 * 60 * 60 * 1_000)

        val serialized = repository.search("", "", 168, 20)
        val result = JSONObject(serialized)

        assertEquals(1, result.getInt("count"))
        assertFalse(serialized.contains("旧状态"))
        assertFalse(serialized.contains("很久以前"))
    }

    @Test
    fun `paging walk returns every record exactly once and ends without a cursor`() {
        val now = System.currentTimeMillis()
        repeat(5) { index ->
            repository.record(
                "page-$index", "com.example.synthetic", "合成标题 $index", null, null, now - index * 1_000L,
            )
        }

        val first = JSONObject(repository.search("", "", 168, 2))
        assertEquals(2, first.getInt("count"))
        assertEquals(0, first.getInt("offset"))
        assertTrue(first.getBoolean("has_more"))
        assertTrue(first.getBoolean("truncated"))
        assertEquals(2, first.getInt("next_offset"))

        val second = JSONObject(repository.search("", "", 168, 2, first.getInt("next_offset")))
        assertEquals(2, second.getInt("count"))
        assertEquals(2, second.getInt("offset"))
        assertEquals(4, second.getInt("next_offset"))

        val third = JSONObject(repository.search("", "", 168, 2, second.getInt("next_offset")))
        assertEquals(1, third.getInt("count"))
        assertFalse(third.getBoolean("has_more"))
        assertFalse(third.getBoolean("truncated"))
        assertFalse(third.has("next_offset"))

        val walked = listOf(first, second, third).flatMap { page ->
            val items = page.getJSONArray("items")
            (0 until items.length()).map { items.getJSONObject(it).getString("title") }
        }
        // 三页拼起来必须正好是全部记录、每条一次；offset 若被忽略，第二页会原样重放第一页。
        assertEquals(listOf("合成标题 0", "合成标题 1", "合成标题 2", "合成标题 3", "合成标题 4"), walked)
    }

    @Test
    fun `offset past the end is an empty last page without a cursor`() {
        repository.record("only", "com.example.synthetic", "唯一一条", null, null, System.currentTimeMillis())

        val result = JSONObject(repository.search("", "", 24, 20, 5))

        assertTrue(result.getBoolean("ok"))
        assertEquals(0, result.getInt("count"))
        assertFalse(result.getBoolean("has_more"))
        assertFalse(result.has("next_offset"))
    }

    @Test
    fun `negative offset is rejected instead of silently acting as zero`() {
        repository.record("only", "com.example.synthetic", "唯一一条", null, null, System.currentTimeMillis())

        val result = JSONObject(repository.search("", "", 24, 20, -1))

        assertFalse(result.getBoolean("ok"))
        assertEquals("INVALID_ARGUMENT", result.getString("code"))
        assertFalse("被拒的结果里不许夹带条目：$result", result.has("items"))
    }
}
