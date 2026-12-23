package io.github.mangi.eta.agent.phone

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import io.github.mangi.eta.agent.model.catalog.AgentDeviceToolCatalog
import io.github.mangi.eta.agent.tool.AgentConsolidatedTools

/**
 * `cmd wifi` 三条工具的判据测试。
 *
 * 这里最要紧的一条不是"能不能解析"，而是**读不到的时候它说什么**：
 * 已保存列表读失败却回"系统里没有保存这个网络"，或删除后复查失败却回 `forgotten=true`，
 * 都是把"我不知道"讲成一句确定话——而删除是真的会动他手机上的网络配置。
 *
 * 扫描行与已保存行按 `SCAN_LINE` / `NETWORK_LINE` 的写法合成（真机 2026-10-28 12:05 实测过这几条工具出真数据，
 * 但原始输出没留档），所以这些测试钉的是我们的解析契约，不是"系统一定这么打印"。
 */
class WifiNetworkOperationsTest {
    @Test
    fun scanRowsAreRankedAndMarkedAgainstTheSavedList() {
        val result = wifi { parts -> scriptedOk(parts) }.execute("scan_wifi", JSONObject())
        assertTrue(result.toString(), result.getBoolean("ok"))
        val items = result.getJSONArray("items")
        assertEquals(2, items.length())
        // 强信号在前；同名多 BSSID 只留信号最好的一条。
        assertEquals("HomeWifi", items.getJSONObject(0).getString("ssid"))
        assertEquals(-40, items.getJSONObject(0).getInt("rssi_dbm"))
        assertEquals("5GHz", items.getJSONObject(0).getString("band"))
        assertEquals("wpa2", items.getJSONObject(0).getString("security"))
        assertTrue(items.getJSONObject(0).getBoolean("saved"))
        assertFalse(items.getJSONObject(1).getBoolean("saved"))
    }

    @Test
    fun forgetWifiNeverClaimsAbsenceWhenTheSavedListCannotBeRead() {
        // exit != 0：`cmd wifi list-networks` 这一路根本没读到东西。
        val result = wifi { cmd(1, "") }.execute("forget_wifi", JSONObject().put("ssid", "HomeWifi"))
        assertFalse("读不到已保存列表时不许报 ok", result.getBoolean("ok"))
        assertEquals("WIFI_NETWORKS_UNREADABLE", result.getString("code"))
        assertFalse(result.getString("message"), result.getString("message").contains("没有保存这个网络"))
    }

    @Test
    fun forgetWifiDoesNotClaimSuccessWhenTheFollowUpReadFails() {
        var listCalls = 0
        val tools = wifi { parts ->
            when (parts.first()) {
                "list-networks" -> {
                    listCalls++
                    if (listCalls == 1) cmd(0, SAVED_ROW) else cmd(1, "")
                }
                else -> cmd(0, "")
            }
        }
        val result = tools.execute("forget_wifi", JSONObject().put("ssid", "HomeWifi"))
        assertEquals(2, listCalls)
        assertFalse("删除已经提交，复查又没读到——只能报未确认", result.getBoolean("ok"))
        assertFalse(result.getBoolean("forgotten"))
        assertTrue(result.getString("message"), result.getString("message").contains("不能确认"))
    }

    @Test
    fun scanResultsWeCannotParseAreNotReportedAsNoNetworks() {
        // 有输出、但一行都没认出来（例如少了 Age 那一列）：这不能回成"附近没有 Wi-Fi"。
        val tools = wifi { parts ->
            when (parts.first()) {
                "start-scan" -> cmd(0, "Start scan operation")
                "list-scan-results" -> cmd(0, "  a1:b2:c3:d4:e5:f6  2437  -47  HomeWifi  [WPA2-PSK]")
                else -> cmd(0, SAVED_ROW)
            }
        }
        val result = tools.execute("scan_wifi", JSONObject())
        assertFalse("认不出行时必须报错，不许给空的 ok", result.getBoolean("ok"))
        assertEquals("WIFI_SCAN_UNRECOGNIZED", result.getString("code"))
    }

    @Test
    fun scanDropsTheSavedFlagWhenTheNetworkListCannotBeRead() {
        val tools = wifi { parts ->
            when (parts.first()) {
                "list-networks" -> cmd(1, "")
                else -> cmd(0, scanRows())
            }
        }
        val result = tools.execute("scan_wifi", JSONObject())
        assertTrue(result.toString(), result.getBoolean("ok"))
        val first = result.getJSONArray("items").getJSONObject(0)
        assertEquals("HomeWifi", first.getString("ssid"))
        assertFalse("读不到已保存列表时不许把 saved 当成 false 讲出去：$first", first.has("saved"))
        assertTrue(result.getString("notice"), result.getString("notice").contains("已保存"))
    }

    private fun wifi(runner: (List<String>) -> WifiNetworkOperations.CommandResult) =
        WifiNetworkOperations(runner = { parts, _ -> runner(parts) }, settleMillis = 0L)

    /** 剧本：`list-networks` 命中 HomeWifi，其余命令一律成功且有输出。 */
    private fun scriptedOk(parts: List<String>): WifiNetworkOperations.CommandResult =
        when (parts.first()) {
            "list-networks" -> cmd(0, SAVED_ROW)
            else -> cmd(0, scanRows())
        }

    private fun cmd(exitCode: Int, output: String) = WifiNetworkOperations.CommandResult(exitCode, output)

    // ---------------------------------------------------------------- 翻页（#138）

    /** 扫描结果按信号强度排好再切页：拼起来正好全集各一次，末页没有游标。 */
    @Test
    fun scanPagesWalkTheRankedListWithoutRepeatingRows() {
        val tools = wifi { parts ->
            when (parts.first()) {
                "list-networks" -> cmd(1, "")
                else -> cmd(0, sixRows())
            }
        }

        val first = tools.execute("scan_wifi", JSONObject().put("limit", 2))
        assertTrue(first.toString(), first.getBoolean("ok"))
        assertEquals(6, first.getInt("total"))
        assertEquals(2, first.getInt("count"))
        assertEquals(0, first.getInt("offset"))
        assertTrue(first.getBoolean("has_more"))
        assertEquals(2, first.getInt("next_offset"))
        assertEquals("live_scan", first.getString("pagination_consistency"))
        assertEquals(listOf("Net1", "Net2"), names(first))

        val second = tools.execute("scan_wifi", JSONObject().put("limit", 2).put("offset", first.getInt("next_offset")))
        assertEquals(2, second.getInt("offset"))
        assertEquals(6, second.getInt("total"))
        assertEquals(listOf("Net3", "Net4"), names(second))
        assertTrue(
            "翻页时又扫了一次，却没告诉模型两页可能对不上：${second.optString("notice")}",
            second.getString("notice").contains("refresh=false"),
        )

        val third = tools.execute("scan_wifi", JSONObject().put("limit", 2).put("offset", second.getInt("next_offset")))
        assertEquals(listOf("Net5", "Net6"), names(third))
        assertFalse("末页不该再给游标", third.getBoolean("has_more"))
        assertFalse(third.has("next_offset"))
        assertEquals(6, (names(first) + names(second) + names(third)).toSet().size)
    }

    @Test
    fun scanPastTheEndIsAnEmptyPageWithoutACursor() {
        val tools = wifi { parts ->
            when (parts.first()) {
                "list-networks" -> cmd(1, "")
                else -> cmd(0, scanRows())
            }
        }
        val result = tools.execute("scan_wifi", JSONObject().put("offset", 99))
        assertTrue(result.toString(), result.getBoolean("ok"))
        assertEquals(0, result.getInt("count"))
        assertEquals("越界页也要照报总数，不能冒充附近就这些网络", 2, result.getInt("total"))
        assertFalse(result.getBoolean("has_more"))
        assertFalse(result.has("next_offset"))
    }

    /** 非法 offset 在触发扫描/读系统之前就要拒；扫描会动射频，不能拿它当参数校验的代价。 */
    @Test
    fun scanRejectsUnusableOffsetsBeforeTouchingTheSystem() {
        val tools =
            WifiNetworkOperations(
                runner = { _, _ -> throw AssertionError("非法 offset 不该触发任何 cmd wifi 命令") },
                settleMillis = 0L,
            )
        for (bad in listOf<Any>("abc", -1, 10001, 1.5)) {
            val failure =
                runCatching { tools.execute("scan_wifi", JSONObject().put("offset", bad)) }
                    .exceptionOrNull() as? PhoneOperationFailure
            assertEquals("$bad 应当被拒", "INVALID_ARGUMENT", failure?.code)
        }
    }

    /** 分页不是内部实现细节：目录里必须把"怎么接着读"讲清楚。 */
    @Test
    fun theCatalogTellsTheModelHowToContinueReading() {
        for (name in listOf("scan_wifi", "wifi_credentials")) {
            val entry = function(name)
            val text = entry.getString("description")
            assertTrue("$name 的描述没教模型怎么接着读：$text", "next_offset" in text)
            val properties = entry.getJSONObject("parameters").getJSONObject("properties")
            assertTrue("$name 的 schema 没有 offset：$properties", properties.has("offset"))
        }
        val scan = function("scan_wifi").getString("description")
        assertTrue("扫描结果会随电波变化，目录里得讲明翻页的前提：$scan", "refresh=false" in scan)
    }

    private fun names(page: JSONObject): List<String> =
        page.getJSONArray("items").let { items -> (0 until items.length()).map { items.getJSONObject(it).getString("ssid") } }

    private fun function(name: String): JSONObject {
        val tools = org.json.JSONArray()
        AgentDeviceToolCatalog.appendTo(
            tools,
            directTools = true,
            sensitiveReadTools = true,
            sensitiveActionTools = true,
        )
        val functions = (0 until tools.length()).map { tools.getJSONObject(it).getJSONObject("function") }
        functions.firstOrNull { it.optString("name") == name }?.let { return it }
        val parent = AgentConsolidatedTools.parentOf(name)?.name
        return functions.firstOrNull { it.optString("name") == parent }
            ?: error("目录里没有 $name 这条工具")
    }

    private companion object {
        /** 同名 AP 两条 BSSID（-40 / -63）加一条别的网络：用来钉住去重与排序。 */
        fun scanRows() =
            "  a1:b2:c3:d4:e5:f6  5210  -63  1.2  HomeWifi  [WPA2-PSK-CCMP][ESS]\n" +
                "  a1:b2:c3:d4:e5:f7  5210  -40  1.1  HomeWifi  [WPA2-PSK-CCMP][ESS]\n" +
                "  b2:c3:d4:e5:f6:a7  2437  -70  2.0  Cafe Guest  [WPA2-PSK-CCMP][ESS]\n"

        /** 六个互不重名的网络，信号从 -30 递减到 -80。 */
        fun sixRows() =
            (1..6).joinToString("") { index ->
                "  a1:b2:c3:d4:e5:${index.toString().padStart(2, '0')}  2437  ${-20 - index * 10}  1.0  Net$index  [WPA2-PSK-CCMP][ESS]\n"
            }

        /** `Network Id  SSID  Security type`。 */
        const val SAVED_ROW = "  3  HomeWifi  wpa2-psk^"
    }
}
