package io.github.mangi.eta.agent.phone

import android.net.wifi.WifiConfiguration
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * 已保存网络列表的分页（#138）。
 *
 * 真机上这条链要换 shell 身份去读特权列表，离机搭不出来；分页这一段是纯列表变换，
 * 所以从注入点直接喂 `WifiConfiguration`，只钉「去重之后切页」的契约——
 * 顺序是系统返回顺序，`total` 是筛过、去重过的总数，游标按它走。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class WifiCredentialPagingTest {

    @Test
    fun savedNetworksWalkPagesWithATotal() {
        val tools = credentials((1..5).map { network("Net$it") })

        val first = tools.read(JSONObject().put("limit", 2))
        assertTrue(first.toString(), first.getBoolean("ok"))
        assertEquals(5, first.getInt("total"))
        assertEquals(0, first.getInt("offset"))
        assertEquals(listOf("Net1", "Net2"), names(first))
        assertEquals(2, first.getInt("next_offset"))

        val second = tools.read(JSONObject().put("limit", 2).put("offset", first.getInt("next_offset")))
        assertEquals(2, second.getInt("offset"))
        assertEquals(listOf("Net3", "Net4"), names(second))
        assertEquals("total 不随这一页缩水", 5, second.getInt("total"))
        assertTrue(second.getBoolean("has_more"))

        val third = tools.read(JSONObject().put("limit", 2).put("offset", second.getInt("next_offset")))
        assertEquals(listOf("Net5"), names(third))
        assertFalse("末页不该再给游标", third.getBoolean("has_more"))
        assertFalse(third.has("next_offset"))
        assertEquals(5, (names(first) + names(second) + names(third)).toSet().size)
    }

    @Test
    fun duplicateSsidsCollapseBeforeThePageIsCut() {
        val tools =
            credentials(
                listOf(network("Home"), network("Home"), network("Home", password = "other"), network("Cafe")),
            )
        val first = tools.read(JSONObject().put("limit", 1))
        assertEquals("同名网络在切页之前就该合并，否则翻页会看到重复项", 2, first.getInt("total"))
        assertEquals(listOf("Home"), names(first))
        assertEquals(1, first.getInt("next_offset"))

        val second = tools.read(JSONObject().put("offset", 1))
        assertEquals(listOf("Cafe"), names(second))
        assertFalse(second.getBoolean("has_more"))
    }

    @Test
    fun pastTheEndIsAnEmptyPageWithoutACursor() {
        val tools = credentials((1..3).map { network("Net$it") })
        val result = tools.read(JSONObject().put("offset", 99))
        assertTrue(result.toString(), result.getBoolean("ok"))
        assertEquals(0, result.getInt("count"))
        assertEquals("越界页也要照报总数，不能冒充手机里就这些网络", 3, result.getInt("total"))
        assertFalse(result.getBoolean("has_more"))
        assertFalse(result.has("next_offset"))
    }

    @Test
    fun unusableOffsetsAreRejectedBeforeThePrivilegedRead() {
        val tools =
            WifiCredentialOperations(
                RuntimeEnvironment.getApplication(),
                configured = { throw AssertionError("非法 offset 不该触发特权网络读取") },
            )
        for (bad in listOf<Any>("abc", -1, 10001, 1.5)) {
            val failure =
                runCatching { tools.read(JSONObject().put("offset", bad)) }.exceptionOrNull() as? PhoneOperationFailure
            assertEquals("$bad 应当被拒", "INVALID_ARGUMENT", failure?.code)
        }
    }

    private fun credentials(networks: List<WifiConfiguration>) =
        WifiCredentialOperations(RuntimeEnvironment.getApplication(), configured = { networks })

    private fun network(name: String, password: String = "pw-$name") =
        WifiConfiguration().apply {
            SSID = "\"$name\""
            preSharedKey = "\"$password\""
        }

    private fun names(page: JSONObject): List<String> =
        page.getJSONArray("items").let { items -> (0 until items.length()).map { items.getJSONObject(it).getString("ssid") } }
}
