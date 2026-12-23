package io.github.mangi.eta.agent.model.format

import io.github.mangi.eta.agent.device.DeviceLocationProvider
import io.github.mangi.eta.agent.tool.device.DeviceContextTool
import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

class AgentDeviceResultFormatterTest {
    @Test
    fun currentContextShowsTheDeviceTimeOffsetAndTheAgeOfItsLastLocation() {
        val json = JSONObject("""
            {"datetime":"2026-10-28T21:35:42+08:00","timezone":"Asia/Shanghai",
             "location":{"latitude":31.23041,"longitude":121.4737,"age_s":42}}
        """)
        val fresh = AgentDeviceResultFormatter.summarize("get_current_context", json)!!
        assertEquals("2026-10-28 21:35 +08:00 · 最近位置（42 秒前）", fresh)
        // 这一行会落进会话库的 result_summary。经纬度只留给本轮工具结果，摘要只报"有没有、多新鲜"。
        assertFalse(fresh, fresh.contains("31.23041"))
        assertFalse(fresh, fresh.contains("121.4737"))
        json.getJSONObject("location").put("age_s", 172800)
        assertEquals("2026-10-28 21:35 +08:00 · 最近位置（2 天前）",
            AgentDeviceResultFormatter.summarize("get_current_context", json))
        json.getJSONObject("location").remove("age_s")
        assertEquals("2026-10-28 21:35 +08:00 · 最近位置",
            AgentDeviceResultFormatter.summarize("get_current_context", json))
    }

    @Test
    fun unavailableLocationDoesNotHideValidTimeOrInventCoordinates() {
        val statuses = mapOf(
            "permission_required" to "位置未授权",
            "background_permission_required" to "后台位置未授权",
            "location_disabled" to "系统定位已关闭",
            "sensitive_reads_disabled" to "位置未读取（敏感读取已关闭）",
            "unavailable" to "暂无最近位置",
        )
        statuses.forEach { (status, label) ->
            val json = JSONObject().put("datetime", "2026-10-28T08:30:00-05:00")
                .put("location", JSONObject().put("status", status))
            assertEquals("2026-10-28 08:30 -05:00 · $label", AgentDeviceResultFormatter.summarize("get_current_context", json))
        }
        assertEquals("2026-10-28 08:30 -05:00 · 位置不可用", AgentDeviceResultFormatter.summarize("get_current_context", JSONObject(
            """{"datetime":"2026-10-28T08:30:00-05:00","location":{"latitude":91,"longitude":120}}""",
        )))
        assertNull(AgentDeviceResultFormatter.summarize("get_current_context", JSONObject("""{"datetime":"private-invalid-time"}""")))
    }

    /**
     * #148：`get_current_context` 的 `datetime` 改成本家写法之后，用户看得见的那一行摘要必须跟着读得回来。
     *
     * 这里喂的是 `DeviceContextTool` 真正发出来的那份 JSON，不是手抄样本——两边各改一边就是这一族的形状。
     * 旧写法也要继续读得回来：已经躺在会话库里的行改不回来，摘要一断，那行历史就空了。
     */
    @Test
    fun theFoldedRowReadsWhatWeEmitNowAndWhatOlderRowsAlreadyHold() {
        val produced = JSONObject(
            DeviceContextTool.current(
                clock = Clock.fixed(Instant.parse("2026-10-28T13:35:42Z"), ZoneId.of("Asia/Shanghai")),
                location = DeviceLocationProvider.Result.Unavailable("permission_required"),
            ),
        )

        assertEquals(
            "出口发的这一份要能出摘要（先看它确实是本家写法）：$produced",
            "2026-10-28 21:35:42 +08:00",
            produced.getString("datetime"),
        )
        assertEquals(
            "本家写法折出来的行",
            "2026-10-28 21:35 +08:00 · 位置未授权",
            AgentDeviceResultFormatter.summarize("get_current_context", produced),
        )
        assertEquals(
            "旧行里的 ISO 写法改不回来，摘要得继续读",
            "2026-10-28 21:35 +08:00 · 位置未授权",
            AgentDeviceResultFormatter.summarize(
                "get_current_context",
                JSONObject()
                    .put("datetime", "2026-10-28T21:35:42+08:00")
                    .put("location", JSONObject().put("status", "permission_required")),
            ),
        )
    }

    @Test
    fun booleanChangesKeepUnknownAndUnchangedStatesDistinct() {
        assertEquals("自动旋转：关闭 → 开启", summarize("set_device_state", """{"target":"auto_rotate","before":false,"after":true}"""))
        assertEquals("手电筒：保持关闭", summarize("set_flashlight", """{"before":false,"after":false}"""))
        assertEquals("个人热点：已开启", summarize("set_hotspot", """{"before":null,"after":true}"""))
        assertNull(summarize("set_device_state", """{"target":"private-target","after":true}"""))
        assertNull(summarize("set_flashlight", """{"after":"false"}"""))
        assertNull(summarize("set_flashlight", """{"expected":true}"""))
        assertNull(summarize("set_flashlight", """{"verified":false,"after":true}"""))
        assertNull(summarize("set_flashlight", """{"verified":"true","after":true}"""))
        assertNull(summarize("set_flashlight", """{"status":"unconfirmed","after":true}"""))
    }

    @Test
    fun volumeUsesActualLevelsAndFallsBackWhenScaleIsUnavailable() {
        assertEquals("媒体音量：33% → 53%", summarize("set_volume", """{"stream":"media","before":5,"after":8,"min_level":0,"max_level":15,"percent":50}"""))
        assertEquals("通话音量：0% → 50%", summarize("set_volume", """{"stream":"voice_call","before":1,"after":3,"min_level":1,"max_level":5}"""))
        assertEquals("铃声音量：2 档 → 4 档", summarize("set_volume", """{"stream":"ring","before":2,"after":4}"""))
        assertEquals("系统音量：保持 0 档", summarize("set_volume", """{"stream":"system","before":0,"after":0,"min_level":0,"max_level":0}"""))
        assertEquals("媒体音量：已设为 50%", summarize("set_volume", """{"stream":"media","before":500,"after":501,"min_level":0,"max_level":1000}"""))
        assertNull(summarize("set_volume", """{"stream":"media","percent":50,"level":7}"""))
    }

    @Test
    fun numericChangesUseReadbackUnitsAndTreatMissingPreviousValuesAsUnknown() {
        assertEquals("亮度：30% → 59.5%", summarize("set_brightness", """{"before":30,"after":59.5,"expected":60}"""))
        assertEquals("自动息屏：30 秒 → 2 分钟", summarize("set_screen_timeout", """{"before":30000,"after":120000}"""))
        assertEquals("自动息屏：已设为 45 秒", summarize("set_screen_timeout", """{"before":-1,"after":45000}"""))
        assertNull(summarize("set_screen_timeout", """{"after":-1}"""))
        assertNull(summarize("set_brightness", """{"actual_percent":60,"expected":60}"""))
        assertEquals("响铃模式：正常 → 振动", summarize("set_sound_mode", """{"before":2,"after":1,"mode":"silent"}"""))
        // 勿扰的 before/after 现在是系统 currentInterruptionFilter（本机 android-36 javap：1=全部放开、2=优先事项、
        // 3=全部静音、4=仅闹钟、0=未知）。以前照 zen_mode 那张表翻译，2 与 3 正好相反：
        // 折叠行写得越像证据越有害，因为用户看不出这是两套编号。
        assertEquals("勿扰模式：关闭 → 仅闹钟", summarize("set_do_not_disturb", """{"before":1,"after":4}"""))
        assertEquals("勿扰模式：优先事项 → 全部静音", summarize("set_do_not_disturb", """{"before":2,"after":3}"""))
        // 认不出来的档位（0=未知、厂商自定义）只说"已设为"，不编一个档位名出来。
        assertEquals("勿扰模式：已设为全部静音", summarize("set_do_not_disturb", """{"before":0,"after":3}"""))
        assertNull(summarize("set_do_not_disturb", """{"after":99}"""))
    }

    @Test
    fun settingSummariesExposeOnlyKnownSafeKeysAndNeverArbitraryValues() {
        assertEquals("自动亮度：关闭 → 开启", summarize("set_setting", """{"namespace":"system","key":"screen_brightness_mode","before":"0","after":"1"}"""))
        assertEquals("自动息屏：15 秒 → 1 分钟", summarize("set_setting", """{"namespace":"system","key":"screen_off_timeout","before":"15000","after":"60000"}"""))
        assertEquals("省电模式：关闭 → 开启", summarize("set_setting", """{"namespace":"global","key":"low_power","before":"0","after":"1"}"""))
        // 走 set_setting 直接改 zen_mode 时，读回的是系统另一套内部编号（android.jar 里没有公开常量，
        // 本机实测 2=全部静音、3=仅闹钟，和公开档位 3/4 的顺序正好相反）：
        // 只报改没改，一个字都不翻译。宁可少一句摘要，不能给一条看着确定的错结论。
        assertEquals("勿扰设置已修改", summarize("set_setting", """{"namespace":"global","key":"zen_mode","before":"0","after":"2"}"""))
        assertEquals("勿扰设置未变化", summarize("set_setting", """{"namespace":"global","key":"zen_mode","before":"3","after":"3"}"""))
        assertEquals("系统设置已修改", summarize("set_setting", """{"namespace":"secure","key":"secret-key","before":"old-secret","after":"new-secret"}"""))
        assertEquals("系统设置未变化", summarize("set_setting", """{"namespace":"global","key":"private-key","before":"secret","after":"secret"}"""))
        assertEquals("系统设置已修改", summarize("set_setting", """{"namespace":"secure","key":"screen_brightness_mode","before":"secret-one","after":"secret-two"}"""))
        assertNull(summarize("set_setting", """{"namespace":"system","key":"accelerometer_rotation","after":"secret"}"""))
    }

    @Test
    fun applicationAndMediaSummariesDoNotInventRunningOrPlaybackState() {
        assertEquals("已停止应用 com.example.app", summarize("app_state_control", """{"package_name":"com.example.app","action":"force_stop","state_field":"stopped","before":false,"after":true}"""))
        assertEquals("已挂起应用 com.example.app", summarize("app_state_control", """{"package_name":"com.example.app","action":"suspend","state_field":"suspended","before":false,"after":true}"""))
        assertEquals("后台运行：系统默认 → 限制后台", summarize("app_state_control", """{"package_name":"com.example.app","action":"restrict_background","state_field":"background_mode","before":"default","after":"ignore"}"""))
        assertEquals("后台运行：保持限制后台", summarize("app_state_control", """{"package_name":"com.example.app","action":"restrict_background","state_field":"background_mode","before":"ignore","after":"ignore"}"""))
        assertNull("读回不是三个档位时不许编一条摘要", summarize("app_state_control", """{"action":"allow_background","state_field":"background_mode","after":"private-mode"}"""))
        assertNull("background_mode 的摘要不许走布尔那条路", summarize("app_state_control", """{"action":"allow_background","state_field":"enabled","after":true}"""))
        assertEquals("已冻结应用", summarize("app_state_control", """{"package_name":"private\nbody","action":"freeze","state_field":"enabled","before":true,"after":false}"""))
        assertNull(summarize("app_state_control", """{"action":"force_stop","state_field":"enabled","after":true}"""))
        val longPackage = "com.example." + "a".repeat(80)
        val summary = summarize("app_state_control", JSONObject().put("package_name", longPackage)
            .put("action", "unfreeze").put("state_field", "enabled").put("before", false).put("after", true).toString())!!
        assertFalse(summary.contains(longPackage))
        assertEquals("已解冻应用 ${longPackage.take(59)}…", summary)
        assertEquals("已发送暂停指令", summarize("media_control", """{"action":"pause"}"""))
        assertNull(summarize("media_control", """{"action":"private-action"}"""))
    }

    @Test
    fun deviceReadSummariesUseStrictPublicFieldsWithoutNetworkNames() {
        assertEquals("蓝牙：开启", summarize("get_device_state", """{"target":"bluetooth","enabled":true}"""))
        assertEquals("手电筒：关闭", summarize("get_flashlight", """{"enabled":false}"""))
        assertEquals("Wi-Fi / VPN：已连接互联网", summarize("network_info", """{"connected":true,"validated":true,"transports":["wifi","vpn","private-network"],"ssid":"private-ssid"}"""))
        assertEquals("移动网络：已连接，互联网未验证", summarize("network_info", """{"connected":true,"validated":false,"transports":["cellular"]}"""))
        assertEquals("网络：未连接", summarize("network_info", """{"connected":false,"validated":false,"transports":[]}"""))
        assertEquals("电量 73% · 正在充电", summarize("device_status", """{"battery_percent":73,"charging":true}"""))
        assertEquals("最近位置：31.23041, 121.4737（42 秒前）", summarize("get_current_location", """{"latitude":31.23041,"longitude":121.4737,"age_ms":42000}"""))
        assertEquals("已读取设备环境", summarize("get_device_environment", """{"interactive":true}"""))
        assertNull(summarize("network_info", """{"connected":"true","validated":true,"transports":[]}"""))
        assertNull(summarize("device_status", """{"battery_percent":-1,"charging":true}"""))
        assertNull(summarize("device_status", """{"battery_percent":73}"""))
        assertNull(summarize("get_hotspot", """{"enabled":"false"}"""))
    }

    private fun summarize(toolName: String, fields: String): String? {
        val json = JSONObject(fields)
        if (!json.has("ok")) json.put("ok", true)
        if (!json.has("verified")) json.put("verified", true)
        return AgentDeviceResultFormatter.summarize(toolName, json)
    }
}
