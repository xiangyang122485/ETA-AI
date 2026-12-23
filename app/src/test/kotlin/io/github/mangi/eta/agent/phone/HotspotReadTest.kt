package io.github.mangi.eta.agent.phone

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * `get_hotspot` 的两个"读不到"判据。
 *
 * 热点这条是**活路径**（2026-10-28 实测：读取可用，开关被系统拒 error 14）。它有两处独立的读：
 * 开关状态走 TetheringManager 回调（2 秒内没来回调就是 null），配置走 SoftApConfiguration 反射
 * （整条读不到时返回 null）。装机版把后一种塌成"结果里没有名称和口令"，前一种只留下一个没有解释的 `ok=false`。
 */
class HotspotReadTest {
    @Test
    fun aStateWeNeverGotIsExplainedInsteadOfABareNo() {
        val result = HotspotRead.report(null, configuration())
        assertFalse(result.toString(), result.getBoolean("ok"))
        // 裸 ok=false 会被模型读成"热点是关的"：必须带 code 和一句"这不代表是关的"。
        assertEquals("HOTSPOT_STATE_UNREADABLE", result.optString("code"))
        assertTrue(result.optString("message"), result.optString("message").contains("不代表热点是关的"))
    }

    @Test
    fun aConfigurationWeCouldNotReadIsNotReportedAsAnUnnamedHotspot() {
        val result = HotspotRead.report(true, null)
        // 开关状态是真读到了的，所以 ok 仍为真——这里欠的只有"这几项这次没读到"那句话。
        assertTrue(result.toString(), result.getBoolean("ok"))
        assertTrue(result.getBoolean("enabled"))
        assertFalse(result.has("ssid"))
        val notice = result.optString("notice")
        assertTrue("配置读不到时必须说明是没读到：$result", notice.contains("读不到"))
        assertTrue(notice, notice.contains("不代表"))
    }

    @Test
    fun aFullReadCopiesEveryFieldIntoTheResult() {
        val result = HotspotRead.report(false, configuration())
        assertTrue(result.toString(), result.getBoolean("ok"))
        assertFalse(result.getBoolean("enabled"))
        assertEquals("SyntheticAp", result.getString("ssid"))
        assertEquals(2, result.getInt("band"))
        assertEquals(4, result.getInt("security"))
        assertFalse(result.getBoolean("hidden"))
        assertEquals(JSONObject.NULL, result.get("password"))
        // 读全了就不该再挂一句"读不到"，免得模型以为结果不完整。
        assertFalse(result.has("notice"))
    }

    /**
     * 频段与加密是整数档位。#149 这一族的判据：给数字的同一张结果里必须给对照，
     * 而且对照要用本机 SDK 查得到的常量，不许照记忆抄表（勿扰那次就是把两档抄反）。
     */
    @Test
    fun everyCodeWeRecogniseArrivesWithItsName() {
        listOf(
            1 to "2.4GHz",
            2 to "5GHz",
            4 to "6GHz",
            8 to "60GHz",
        ).forEach { (band, expected) ->
            assertEquals("band=$band 的档位名不符", expected, HotspotRead.bandName(band))
            assertEquals(expected, HotspotRead.report(true, configuration(band = band)).getString("band_name"))
        }
        listOf(
            0 to "开放（无密码）",
            1 to "WPA2-Personal",
            2 to "WPA3-Personal 过渡",
            3 to "WPA3-Personal",
            4 to "OWE 过渡",
            5 to "OWE",
        ).forEach { (security, expected) ->
            assertTrue(
                "security=$security 的档位名应当含「$expected」",
                HotspotRead.securityName(security)?.contains(expected) == true,
            )
        }
        val note = HotspotRead.report(true, configuration()).optString("hotspot_code_note")
        assertTrue("结果带档位编号时必须有对照说明：$note", note.contains("SoftApConfiguration"))
    }

    /** 认不出来的档位只留数字：编一张没在这台机上验过的表，比少给一列贵得多。 */
    @Test
    fun aCodeWeDoNotRecogniseGetsNoInventedName() {
        listOf(null, 0, 3, 16).forEach { band ->
            assertNull("band=$band 不该被翻译成频段名", HotspotRead.bandName(band))
        }
        listOf(null, 6, 7).forEach { security ->
            assertNull("security=$security 不该被翻译成加密方式名", HotspotRead.securityName(security))
        }
        val result = HotspotRead.report(true, configuration(band = 0))
        assertFalse(result.has("band_name"))
        // 数字仍然照给（不许删列），只是不翻译；说明里要讲清"没有 _name 不代表值非法"。
        assertEquals(0, result.getInt("band"))
        assertTrue(result.optString("hotspot_code_note").contains("不代表取值非法"))
    }

    @Test
    fun withheldCredentialsKeepTheSwitchStateAndSayWhy() {
        val result = HotspotRead.withholdCredentials(HotspotRead.report(true, configuration()))
        assertTrue(result.toString(), result.getBoolean("ok"))
        // 开关状态不是敏感信息：扣掉的只有名称与口令这一组。
        assertTrue(result.getBoolean("enabled"))
        listOf("ssid", "password", "band", "band_name", "security", "security_name", "hidden").forEach { key ->
            assertFalse("$key 不能留在结果里：$result", result.has(key))
        }
        // 扣了数字却留下翻译过来的名字，等于换个说法把同一件事漏出去。
        assertFalse(result.has("hotspot_code_note"))
        assertTrue(result.getBoolean("credentials_withheld"))
        assertTrue(result.optString("notice"), result.optString("notice").contains("允许读取敏感设备信息"))
    }

    @Test
    fun withholdingDoesNotDisguiseAFailureAsAWithheldConfiguration() {
        val failure = JSONObject(HotspotRead.report(null, null).toString())
        val result = HotspotRead.withholdCredentials(failure)
        assertEquals("HOTSPOT_STATE_UNREADABLE", result.optString("code"))
        assertTrue(result.optString("message").contains("不代表热点是关的"))
        assertFalse(result.has("credentials_withheld"))
    }

    /** 全合成值：不写任何真实 SSID 或口令。 */
    private fun configuration(band: Int = 2) =
        JSONObject()
            .put("ssid", "SyntheticAp")
            .put("password", JSONObject.NULL)
            .put("band", band)
            .put("security", 4)
            .put("hidden", false)
}
