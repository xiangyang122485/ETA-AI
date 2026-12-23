package io.github.mangi.eta.agent.phone

import android.content.AttributionSource
import android.content.Context
import android.content.ContextWrapper
import android.net.wifi.WifiConfiguration
import android.net.wifi.WifiManager
import io.github.mangi.eta.agent.tool.DeviceListPaging
import java.util.Locale
import org.json.JSONArray
import org.json.JSONObject

/**
 * 读本机已保存网络的明文 PSK，只在 uid 2000 的 PhoneCommandMain 里执行。
 *
 * `getPrivilegedConfiguredNetworks()` 的服务端实现按 AttributionSource 的包名做 nearby-devices 校验，
 * 而 systemMain 的上下文自称 `android`、uid 却是 2000，校验失败后服务端吞掉异常返回 null。
 * 所以必须换一个自称 `com.android.shell` 的上下文重建 WifiManager；这是唯一缺的一步，不是权限不够。
 */
internal class WifiCredentialOperations(
    private val context: Context,
    /** 测试注入点；真机上为 null，走下面的特权读取。 */
    private val configured: (() -> List<WifiConfiguration>)? = null,
) {

    fun read(args: JSONObject): JSONObject {
        PhoneOperation.exemptHiddenApis()
        val requestedSsid = args.optString("ssid").trim().trim('"')
        // 先校验再读系统：非法的 offset 不该触发一次特权查询。
        val window =
            DeviceListPaging.Window(
                offset = PhoneOperation.integer(args, "offset", 0, DeviceListPaging.MAX_OFFSET.toLong(), 0).toInt(),
                limit = PhoneOperation.integer(args, "limit", 1, 50, 20).toInt(),
            )
        val matched =
            networks()
                .mapNotNull { config ->
                    val ssid = textField(config, "SSID")?.trim('"') ?: return@mapNotNull null
                    val raw = textField(config, "preSharedKey")
                    val password = raw?.trim('"')?.takeUnless { it.isEmpty() || it == "*" }
                    JSONObject().put("ssid", ssid).put("password", password ?: JSONObject.NULL)
                }
                .filter { requestedSsid.isBlank() || it.optString("ssid").equals(requestedSsid, true) }
                .distinctBy { it.optString("ssid").lowercase(Locale.ROOT) }
        val items = matched.drop(window.offset).take(window.limit)
        return DeviceListPaging.page("wifi_credentials", JSONArray(items), window, matched.size > window.offset + items.size)
            .put("total", matched.size)
    }

    private fun networks(): List<WifiConfiguration> = configured?.invoke() ?: readNetworks()

    private fun readNetworks(): List<WifiConfiguration> {
        val wifi =
            context.getSystemService(Context.WIFI_SERVICE) as? WifiManager
                ?: PhoneOperation.error("WIFI_UNAVAILABLE", "Wi-Fi 服务不可用")
        val manager = rebindAsShell(wifi)
        val method =
            runCatching { WifiManager::class.java.getMethod("getPrivilegedConfiguredNetworks") }
                .getOrNull()
                ?: PhoneOperation.error("WIFI_CREDENTIALS_UNAVAILABLE", "此系统没有读取已保存网络的特权接口")
        val list =
            runCatching {
                    method.invoke(manager) as? List<*>
                        ?: PhoneOperation.error("WIFI_CREDENTIALS_REFUSED", "系统拒绝了特权网络查询")
                }
                .getOrElse { failure ->
                    val cause = (failure as? java.lang.reflect.InvocationTargetException)?.cause ?: failure
                    if (cause is PhoneOperationFailure) throw cause
                    PhoneOperation.error(
                        "WIFI_CREDENTIALS_REFUSED",
                        "特权网络查询未完成（${cause.javaClass.simpleName}）",
                    )
                }
        return list.filterIsInstance<WifiConfiguration>()
    }

    private fun rebindAsShell(wifi: WifiManager): WifiManager {
        val attribution =
            shellAttribution()
                ?: throw wifiIdentityFailure("身份链那一跳：Builder 和兜底构造器都没交出 AttributionSource")
        val shim =
            object : ContextWrapper(context) {
                override fun getOpPackageName(): String = SHELL_PACKAGE

                override fun getPackageName(): String = SHELL_PACKAGE

                override fun getAttributionSource(): AttributionSource = attribution
            }
        val service =
            runCatching { serviceField.get(wifi) }.getOrNull()
                ?: throw wifiIdentityFailure("取 Wi-Fi 服务句柄那一跳：WifiManager 里没有可读的 mService 字段")
        var shaped = 0
        for (constructor in WifiManager::class.java.declaredConstructors) {
            val types = constructor.parameterTypes
            if (types.size < 2 || types[0] != Context::class.java) continue
            shaped++
            val values = arrayOfNulls<Any?>(types.size)
            values[0] = shim
            for (index in 1 until types.size) {
                values[index] = if (types[index].isInstance(service)) service else null
            }
            val rebuilt =
                runCatching {
                        constructor.isAccessible = true
                        constructor.newInstance(*values) as? WifiManager
                    }
                    .getOrNull()
            if (rebuilt != null) return rebuilt
        }
        throw wifiIdentityFailure("重建那一跳：形状对得上的构造器有 $shaped 个，逐个 newInstance 都没交出 WifiManager")
    }

    private fun shellAttribution(): AttributionSource? =
        runCatching {
                val uid = android.os.Process.myUid()
                val builderClass = Class.forName("android.content.AttributionSource\$Builder")
                val builder = builderClass.getConstructor(Int::class.javaPrimitiveType).newInstance(uid)
                // setPid 是 API 34 才公开的成员：33 的框架 jar 里根本没有它，按名字取它会把整条 Builder 链一起打断，
                // 只剩下面那条 (int, String, String) 兜底构造器——而 AttributionSource 的公开面一个构造器都没有，
                // 那一跳能不能通取决于隐藏 API 豁免是否生效，这条离机判不了（沙箱实测：33 上两跳出来的 state 完全相同）。
                // 服务端只按 AttributionSource 的包名做 nearby-devices 校验，pid 不是这道校验的必要条件
                // （剪贴板那条只用 setPackageName 就实测通），缺就跳过，别因此判死整条身份。
                // 有这个成员的档位照旧带上：实测不调 setPid 时 AttributionSourceState.pid 停在 -1。
                // 只放过"这个档位压根没有该成员"；真调用了却失败，仍按原样让整条链落到下面的兜底。
                try {
                    builderClass.getMethod("setPid", Int::class.javaPrimitiveType)
                        .invoke(builder, android.os.Process.myPid())
                } catch (_: NoSuchMethodException) {
                    // API 33：没有 setPid，Builder 照常 build
                }
                builderClass.getMethod("setPackageName", String::class.java)
                    .invoke(builder, SHELL_PACKAGE)
                builderClass.getMethod("build").invoke(builder) as AttributionSource
            }
            .getOrNull()
            ?: runCatching {
                val constructor =
                    AttributionSource::class.java.declaredConstructors.firstOrNull {
                        val types = it.parameterTypes
                        types.size == 3 &&
                            types[0] == Int::class.javaPrimitiveType &&
                            types[1] == String::class.java &&
                            types[2] == String::class.java
                    } ?: return null
                constructor.isAccessible = true
                constructor.newInstance(android.os.Process.myUid(), SHELL_PACKAGE, null)
                    as AttributionSource
            }
            .getOrNull()

    private fun textField(config: WifiConfiguration, name: String): String? =
        runCatching { config.javaClass.getField(name).get(config) as? String }.getOrNull()

    private val serviceField by lazy {
        WifiManager::class.java.getDeclaredField("mService").apply { isAccessible = true }
    }

    private companion object {
        const val SHELL_PACKAGE = "com.android.shell"
    }
}

/**
 * 换 shell 身份这条链有三个落点（身份链／取服务句柄／重建），失败原因各不相同，所以每个落点自己说清停在哪一跳。
 *
 * 全塌成一句"无法以 shell 身份重建 Wi-Fi 管理器"时，读的人分不清是**档位**（33 没有
 * `Builder.setPid`，见 [WifiCredentialOperations.shellAttribution] 那段）、是**字段形状**
 * （这一档的 WifiManager 不叫 `mService`）、还是**构造器形状**（ROM 改了私有构造器的参数表）——
 * 而这三件事的下一步动作完全不同（§九十 就是靠这一点才判出 33 上的真因在身份链）。
 * 错误码保持不变：`WIFI_IDENTITY_FAILED` 在模型侧的映射不动，只是那句话多带一个落点。
 */
internal fun wifiIdentityFailure(hop: String): Nothing =
    PhoneOperation.error("WIFI_IDENTITY_FAILED", "无法以 shell 身份重建 Wi-Fi 管理器（停在 $hop）")

