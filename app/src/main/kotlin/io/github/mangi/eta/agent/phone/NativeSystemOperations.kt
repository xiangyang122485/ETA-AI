package io.github.mangi.eta.agent.phone

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioManager
import android.net.TetheringInterface
import android.net.TetheringManager
import android.net.wifi.SoftApConfiguration
import android.net.wifi.WifiManager
import android.os.Build
import io.github.mangi.eta.agent.tool.device.DeviceMutationResult
import java.lang.reflect.InvocationTargetException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import org.json.JSONObject

internal class NativeSystemOperations(
    private val context: Context,
    private val userId: Int,
    private val onMutation: () -> Unit,
) {
    fun execute(tool: String, args: JSONObject): JSONObject =
        when (tool) {
            "get_mobile_data",
            "set_mobile_data" -> mobileData(tool, args)
            "get_night_light",
            "set_night_light" -> colorDisplayShape { nightLight(tool, args) }
            "set_sound_mode" -> sound(args)
            "get_hotspot",
            "set_hotspot" -> hotspot(tool, args)
            else -> PhoneOperation.failure("UNKNOWN_TOOL", "未知系统操作")
        }

    // 移动数据只经 PhoneCommandMain 在 uid 0 的 system Context 中执行，App 进程不直接调用；
    // 权限被拒时由 PhoneOperations 统一映射为 PHONE_ACCESS_DENIED。
    @SuppressLint("MissingPermission")
    @Suppress("DEPRECATION")
    private fun mobileData(tool: String, args: JSONObject): JSONObject {
        val subscription = android.telephony.SubscriptionManager.getDefaultDataSubscriptionId()
        if (!android.telephony.SubscriptionManager.isValidSubscriptionId(subscription))
            PhoneOperation.error("MOBILE_DATA_UNAVAILABLE", "没有可用的默认数据 SIM 卡")
        val manager =
            context
                .getSystemService(android.telephony.TelephonyManager::class.java)
                .createForSubscriptionId(subscription)
        val before = manager.isDataEnabled
        if (tool == "get_mobile_data")
            return PhoneOperation.ok(tool)
                .put("enabled", before)
                .put("subscription_id", subscription)
        val expected = PhoneOperation.boolean(args, "enabled")
        if (before != expected) {
            onMutation()
            manager.isDataEnabled = expected
        }
        return DeviceMutationResult.observed(
                "set_device_state",
                userId,
                "default_data_subscription",
                before,
                manager.isDataEnabled,
                expected,
                true,
            )
            .put("target", "mobile_data")
            .put("subscription_id", subscription)
    }

    private fun nightLight(tool: String, args: JSONObject): JSONObject {
        val type = Class.forName("android.hardware.display.ColorDisplayManager")
        val available =
            type.getMethod("isNightDisplayAvailable", Context::class.java).invoke(null, context)
                as Boolean
        if (!available) PhoneOperation.error("DEVICE_UNSUPPORTED", "此设备未提供标准护眼模式接口")
        val manager =
            context.getSystemService("color_display")
                ?: PhoneOperation.error("DEVICE_UNSUPPORTED", "护眼服务不可用")
        val read = type.getMethod("isNightDisplayActivated")
        val before = read.invoke(manager) as Boolean
        if (tool == "get_night_light") return PhoneOperation.ok(tool).put("enabled", before)
        val expected = PhoneOperation.boolean(args, "enabled")
        var accepted = true
        if (before != expected) {
            onMutation()
            accepted =
                type
                    .getMethod("setNightDisplayActivated", Boolean::class.javaPrimitiveType)
                    .invoke(manager, expected) as Boolean
        }
        return DeviceMutationResult.observed(
                "set_device_state",
                userId,
                "app_user",
                before,
                read.invoke(manager),
                expected,
                accepted,
            )
            .put("target", "night_light")
    }

    private fun sound(args: JSONObject): JSONObject {
        val mode = PhoneOperation.text(args, "mode", true, 20)
        val expected =
            when (mode) {
                "normal" -> AudioManager.RINGER_MODE_NORMAL
                "silent" -> AudioManager.RINGER_MODE_SILENT
                "vibrate" -> AudioManager.RINGER_MODE_VIBRATE
                else -> PhoneOperation.error("INVALID_ARGUMENT", "响铃模式无效")
            }
        val audio =
            context.getSystemService(AudioManager::class.java)
                ?: PhoneOperation.error("AUDIO_UNAVAILABLE", "音频服务不可用")
        val before = audio.ringerMode
        if (before != expected) {
            onMutation()
            audio.ringerMode = expected
        }
        return DeviceMutationResult.observed(
                "set_sound_mode",
                userId,
                "device",
                before,
                audio.ringerMode,
                expected,
                true,
            )
            .put("mode", mode)
    }

    private fun tetherErrorName(error: Int) =
        when (error) {
            1 -> "UNKNOWN_IFACE"
            2 -> "SERVICE_UNAVAIL"
            3 -> "UNSUPPORTED"
            4 -> "UNAVAIL_IFACE"
            5 -> "INTERNAL_ERROR"
            6 -> "TETHER_IFACE_ERROR"
            7 -> "UNTETHER_IFACE_ERROR"
            8 -> "ENABLE_FORWARDING_ERROR"
            9 -> "DISABLE_FORWARDING_ERROR"
            10 -> "IFACE_CFG_ERROR"
            11 -> "PROVISIONING_FAILED"
            12 -> "DHCPSERVER_ERROR"
            13 -> "ENTITLEMENT_UNKNOWN"
            14 -> "NO_CHANGE_TETHERING_PERMISSION"
            15 -> "NO_ACCESS_TETHERING_PERMISSION"
            16 -> "UNKNOWN_TYPE"
            17 -> "UNKNOWN_REQUEST"
            18 -> "DUPLICATE_REQUEST"
            else -> "ERROR_$error"
        }

    private fun tetherErrorMessage(error: Int, enable: Boolean): String {
        val action = if (enable) "开启" else "关闭"
        return when (error) {
            14, 15 -> "系统拒绝了当前执行身份（adb）的${action}热点请求，热点没有改变；需要时请在系统界面手动$action"
            13, 11 -> "热点${action}未通过运营商权益校验，热点没有改变"
            3 -> "当前系统不支持通过接口${action}热点"
            18 -> "已有相同热点请求在进行，先读取状态再决定"
            else -> "热点${action}请求被系统拒绝（错误码 $error），热点没有改变"
        }
    }

    private fun hotspot(tool: String, args: JSONObject): JSONObject {
        if (Build.VERSION.SDK_INT < 36)
            PhoneOperation.error("DEVICE_UNSUPPORTED", "当前系统未提供兼容的热点控制接口")
        val expected = if (tool == "set_hotspot") PhoneOperation.boolean(args, "enabled") else null
        val manager =
            context.getSystemService(TetheringManager::class.java)
                ?: PhoneOperation.error("HOTSPOT_UNAVAILABLE", "热点服务不可用")
        val executor = Executor { it.run() }
        val current = AtomicReference<Boolean?>(null)
        val initial = CountDownLatch(1)
        val event =
            object : TetheringManager.TetheringEventCallback {
                override fun onTetheredInterfacesChanged(interfaces: Set<TetheringInterface>) {
                    current.set(interfaces.any { it.type == TetheringManager.TETHERING_WIFI })
                    initial.countDown()
                }
            }
        manager.registerTetheringEventCallback(executor, event)
        try {
            initial.await(2, TimeUnit.SECONDS)
            val before = current.get()
            if (expected == null) return HotspotRead.report(before, softApConfiguration())
            if (before == expected)
                return DeviceMutationResult.observed(
                    tool,
                    userId,
                    "device",
                    before,
                    before,
                    expected,
                    true,
                )
            val request =
                TetheringManager.TetheringRequest.Builder(TetheringManager.TETHERING_WIFI).build()
            val done = CountDownLatch(1)
            val accepted = AtomicReference<Boolean?>(null)
            val failure = AtomicReference<Int?>(null)
            onMutation()
            if (expected)
                manager.startTethering(
                    request,
                    executor,
                    object : TetheringManager.StartTetheringCallback {
                        override fun onTetheringStarted() {
                            accepted.set(true)
                            done.countDown()
                        }

                        override fun onTetheringFailed(error: Int) {
                            failure.set(error)
                            accepted.set(false)
                            done.countDown()
                        }
                    },
                )
            else
                manager.stopTethering(
                    request,
                    executor,
                    object : TetheringManager.StopTetheringCallback {
                        override fun onStopTetheringSucceeded() {
                            accepted.set(true)
                            done.countDown()
                        }

                        override fun onStopTetheringFailed(error: Int) {
                            failure.set(error)
                            accepted.set(false)
                            done.countDown()
                        }
                    },
                )
            done.await(5, TimeUnit.SECONDS)
            repeat(10) {
                if (current.get() != expected && !Thread.currentThread().isInterrupted)
                    Thread.sleep(100)
            }
            val failureCode = failure.get()
            val result =
                DeviceMutationResult.observed(
                        tool,
                        userId,
                        "device",
                        before,
                        current.get(),
                        expected,
                        accepted.get() == true,
                    )
                    .put("tether_error", failureCode ?: JSONObject.NULL)
            if (failureCode != null) {
                // 系统同步回了失败码就说明这次请求没落地，不能再说"可能已执行"。
                result
                    .put("tether_error_name", tetherErrorName(failureCode))
                    .put("message", tetherErrorMessage(failureCode, expected))
                    .put("code", if (failureCode == 14 || failureCode == 15) "HOTSPOT_PERMISSION_DENIED" else "HOTSPOT_FAILED")
                    .put("status", "failed")
                    .put("verified", false)
                    .put("ok", false)
            }
            return result
        } finally {
            manager.unregisterTetheringEventCallback(event)
        }
    }

    /**
     * 读本机热点配置（名称、口令、频段、加密）。
     *
     * SoftApConfiguration 是 @SystemApi，编译期不可见；uid 2000 实测读得出来，
     * 前提只是给本进程豁免隐藏 API。口令是明文，调用方负责不把它写进任何持久化位置。
     */
    private fun softApConfiguration(): JSONObject? =
        runCatching {
                PhoneOperation.exemptHiddenApis()
                val wifi =
                    context.getSystemService(Context.WIFI_SERVICE) as? WifiManager
                        ?: return null
                val config =
                    WifiManager::class.java
                        .getMethod("getSoftApConfiguration")
                        .invoke(wifi)
                        ?: return null
                val type = config.javaClass
                JSONObject()
                    .put("ssid", value(type, config, "getSsid") ?: JSONObject.NULL)
                    .put("password", value(type, config, "getPassphrase") ?: JSONObject.NULL)
                    .put("band", value(type, config, "getBand") ?: JSONObject.NULL)
                    .put("security", value(type, config, "getSecurityType") ?: JSONObject.NULL)
                    .put("hidden", value(type, config, "isHiddenSsid") ?: JSONObject.NULL)
            }
            .getOrNull()

    private fun value(type: Class<*>, target: Any, method: String): Any? =
        runCatching { type.getMethod(method).invoke(target) }
            .getOrNull()
            ?.takeUnless { it is String && (it.isBlank() || it == "*") }
}

/**
 * `get_hotspot` 的读取结果拼装。
 *
 * 抽出来只为有一条能写判据测试的地方：`NativeSystemOperations` 本身要靠系统服务、反射和回调闩锁，
 * 单测进不去。
 */
internal object HotspotRead {
    /** 热点配置里属于"敏感设备信息"的那几项：名称会暴露他在哪，口令是网络凭据。 */
    private val CREDENTIAL_KEYS =
        listOf("ssid", "password", "band", "band_name", "security", "security_name", "hidden")

    /**
     * 「允许读取敏感设备信息」关着时，只留开关状态，把热点名称与口令扣下。
     *
     * 和 `get_current_context` 同一个口径：这不是一条全有或全无的读取，"热点开着没有"是状态、
     * "热点叫什么、口令是什么"是敏感信息，扣掉后者仍答得出前者。失败结果（没读到开关状态、
     * 缺通道）不含这几项，原样返回。
     */
    fun withholdCredentials(result: JSONObject): JSONObject {
        if (!result.optBoolean("ok")) return result
        val removed = CREDENTIAL_KEYS.filter { result.has(it) }
        if (removed.isEmpty()) return result
        removed.forEach { result.remove(it) }
        // 对照说明只为 band/security 这两列存在；列扣掉了还留着表，等于告诉模型"这里本来有档位数字"。
        result.remove("hotspot_code_note")
        return result
            .put("credentials_withheld", true)
            .put(
                "notice",
                "热点名称、口令、频段与加密属于敏感设备信息，「允许读取敏感设备信息」关着，" +
                    "这次只回了开关状态；需要这几项请先在设置里打开该开关再读",
            )
    }

    fun report(enabled: Boolean?, config: JSONObject?): JSONObject {
        // 开关状态是两条独立读取里的一条：回调没回来只能说"这次没读到"，不能塌成"热点是关的"。
        if (enabled == null)
            return PhoneOperation.failure(
                "HOTSPOT_STATE_UNREADABLE",
                "系统这次没有回热点开关状态（注册回调后 2 秒内没有结果）；" +
                    "这不代表热点是关的，也不是操作失败，请过几秒再读一次",
            )
        val result = PhoneOperation.ok("get_hotspot").put("enabled", enabled)
        if (config == null)
            return result.put(
                "notice",
                "热点配置这次读不到，所以结果里没有名称、口令、频段、加密和是否隐藏这几项；" +
                    "这不代表热点没有设置名称或口令，要这几项请重新读一次或打开热点设置页核对",
            )
        for (key in config.keys()) result.put(key, config.get(key))
        val band = config.opt("band") as? Int
        val security = config.opt("security") as? Int
        bandName(band)?.let { result.put("band_name", it) }
        securityName(security)?.let { result.put("security_name", it) }
        if (band != null || security != null) result.put("hotspot_code_note", CODE_NOTE)
        return result
    }

    /**
     * 频段档位名。数字出自本机 SDK 的 `SoftApConfiguration` 公开常量
     * （android-36 `javap -constants` 实测：BAND_2GHZ=1、BAND_5GHZ=2、BAND_6GHZ=4、BAND_60GHZ=8）；
     * BAND_UNKNOWN/BAND_ANY 在这一版是隐藏成员、查不到定义，所以 0 与认不出的值只给数字不给名字。
     */
    fun bandName(band: Int?): String? = when (band) {
        SoftApConfiguration.BAND_2GHZ -> "2.4GHz"
        SoftApConfiguration.BAND_5GHZ -> "5GHz"
        SoftApConfiguration.BAND_6GHZ -> "6GHz"
        SoftApConfiguration.BAND_60GHZ -> "60GHz"
        else -> null
    }

    /** 加密方式档位名，同一批 javap 实测：OPEN=0、WPA2_PSK=1、WPA3_SAE_TRANSITION=2、WPA3_SAE=3、WPA3_OWE_TRANSITION=4、WPA3_OWE=5。 */
    fun securityName(security: Int?): String? = when (security) {
        SoftApConfiguration.SECURITY_TYPE_OPEN -> "开放（无密码）"
        SoftApConfiguration.SECURITY_TYPE_WPA2_PSK -> "WPA2-Personal"
        SoftApConfiguration.SECURITY_TYPE_WPA3_SAE_TRANSITION -> "WPA3-Personal 过渡（WPA2 与 WPA3 混用）"
        SoftApConfiguration.SECURITY_TYPE_WPA3_SAE -> "WPA3-Personal"
        SoftApConfiguration.SECURITY_TYPE_WPA3_OWE_TRANSITION -> "OWE 过渡"
        SoftApConfiguration.SECURITY_TYPE_WPA3_OWE -> "OWE（开放网络增强加密）"
        else -> null
    }

    private val CODE_NOTE =
        "band 与 security 是系统 SoftApConfiguration 的档位编号，存在对应定义的才给出 _name 列：" +
            "band 1=2.4GHz、2=5GHz、4=6GHz、8=60GHz；" +
            "security 0=开放无密码、1=WPA2-Personal、2=WPA3 过渡、3=WPA3-Personal、4=OWE 过渡、5=OWE。" +
            "缺少 _name 列仅表示该档位在本机 SDK 中未给出名称定义，不代表取值非法。"
}

/**
 * 护眼模式这条链的形状翻译。
 *
 * 缺类/缺方法＝**这台设备没有标准护眼接口**，不是"整条原生应用操作通道起不来"；
 * 让它原样抛出去会被 `PhoneOperations` 的通用 catch 收成一句"应用接口执行或结果读取失败"，
 * 归因错位比报错贵——它会把人引去重启一条本来好着的通道（HANDOFF §九十(十)、§九十二）。
 * 被系统真的拒绝（`InvocationTargetException` 包着 SecurityException/RemoteException）时
 * 把真因摊开重抛，好让现有的 `PHONE_ACCESS_DENIED` 映射认得它。
 *
 * 只翻译这三种形状，其余异常原样出去：这条守卫不许把别处的真 bug 洗成"设备不支持"。
 * `internal` 只为让守卫测试能直接喂这三种异常——沙箱里 `ColorDisplayManager` 永远存在，
 * 走真链路造不出"缺类"这一态。
 */
internal fun <T> colorDisplayShape(block: () -> T): T =
    try {
        block()
    } catch (failure: PhoneOperationFailure) {
        throw failure
    } catch (_: ClassNotFoundException) {
        PhoneOperation.error("DEVICE_UNSUPPORTED", "此设备未提供标准护眼模式接口")
    } catch (failure: NoSuchMethodException) {
        PhoneOperation.error("DEVICE_UNSUPPORTED", "此设备未提供标准护眼模式接口（缺 ${failure.message.orEmpty()}）")
    } catch (failure: InvocationTargetException) {
        throw failure.cause ?: failure
    }
