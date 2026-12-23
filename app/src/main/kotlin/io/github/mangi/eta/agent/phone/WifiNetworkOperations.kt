package io.github.mangi.eta.agent.phone

import io.github.mangi.eta.agent.tool.DeviceListPaging
import java.util.concurrent.TimeUnit
import org.json.JSONObject

/**
 * 附近 Wi-Fi 的扫描、连接与删除，全部走 uid 2000 的 `cmd wifi`。
 *
 * 口令只作为子进程参数传递，不写进返回结果、异常文案或任何持久化位置；
 * 返回里的 SSID 属于环境信息，调用方按敏感结果处理。
 * `cmd wifi` 的输出可能回显网络名，所以失败一律给固定文案，不把原始输出透出去。
 */
internal class WifiNetworkOperations(
    /** 真机上就是 `/system/bin/cmd wifi …`；测试里换成剧本化的假实现。 */
    private val runner: (List<String>, Long) -> WifiNetworkOperations.CommandResult = ::runWifiCommand,
    private val settleMillis: Long = 1_500L,
) {
    internal data class CommandResult(val exitCode: Int, val output: String)

    fun execute(tool: String, args: JSONObject): JSONObject =
        when (tool) {
            "scan_wifi" -> scan(args)
            "connect_wifi" -> connect(args)
            "forget_wifi" -> forget(args)
            else -> PhoneOperation.failure("UNKNOWN_TOOL", "未知 Wi-Fi 操作")
        }

    private fun scan(args: JSONObject): JSONObject {
        // 先校验再碰系统：非法的 offset 不该先触发一次扫描（扫描会短暂占用 Wi-Fi 射频）。
        val window =
            DeviceListPaging.Window(
                offset = PhoneOperation.integer(args, "offset", 0, DeviceListPaging.MAX_OFFSET.toLong(), 0).toInt(),
                limit = PhoneOperation.integer(args, "limit", 1, 50, 20).toInt(),
            )
        val refresh = PhoneOperation.boolean(args, "refresh", true)
        var fresh = false
        if (refresh) {
            val started = command("start-scan")
            fresh = started.exitCode == 0 && !started.output.contains("error", true) &&
                !started.output.contains("exception", true)
            if (fresh) Thread.sleep(settleMillis)
        }
        val listed = command("list-scan-results")
        if (listed.exitCode != 0 || listed.output.isBlank())
            PhoneOperation.error("WIFI_SCAN_FAILED", "系统没有返回扫描结果；请确认 Wi-Fi 已打开")
        val saved = savedNetworks()
        val bySsid = LinkedHashMap<String, JSONObject>()
        SCAN_LINE.findAll(listed.output).forEach { match ->
            val ssid = match.groupValues[5].trim()
            if (ssid.isEmpty()) return@forEach
            val rssi = match.groupValues[3].toIntOrNull() ?: return@forEach
            val frequency = match.groupValues[2].toIntOrNull() ?: 0
            val previous = bySsid[ssid]
            if (previous != null && previous.optInt("rssi_dbm") >= rssi) return@forEach
            bySsid[ssid] =
                JSONObject()
                    .put("ssid", ssid)
                    .put("rssi_dbm", rssi)
                    .put("frequency_mhz", frequency)
                    .put("band", band(frequency))
                    .put("security", security(match.groupValues[6]))
                    .also { if (saved != null) it.put("saved", ssid in saved) }
        }
        // 有输出但一行都没认出来，和"附近确实没有网络"是两件事：前者只能说明我们读不懂这份输出。
        // 系统自己说"没有结果"才算空列表，这是我们读到了它的结论。
        if (bySsid.isEmpty() && !NO_RESULTS.containsMatchIn(listed.output))
            return PhoneOperation.failure(
                "WIFI_SCAN_UNRECOGNIZED",
                "系统返回了扫描结果，但这一份里没有任何一行认得出网络名和信号强度；" +
                    "这不能说明附近没有 Wi-Fi，请换 network_info 复查",
            )
        val ranked = bySsid.values.sortedByDescending { it.optInt("rssi_dbm") }
        val items = ranked.drop(window.offset).take(window.limit)
        val notice =
            listOfNotNull(
                if (!fresh) "这次没有触发新扫描，结果可能来自上一次扫描" else null,
                if (saved == null) "已保存的网络列表这次读不到，所以这批结果里没有标出哪些是已保存的" else null,
                // 扫描结果本身随电波变化：翻页时若又扫了一次，两页可能对不上同一批网络。
                if (fresh && window.offset > 0)
                    "翻页时又触发了一次新扫描，这一页和上一页可能不是同一批网络；要在同一份结果上翻页，请带 refresh=false" else null,
            )
        return DeviceListPaging.page("scan_wifi", PhoneOperation.safeList(items), window, ranked.size > window.offset + items.size)
            .put("total", ranked.size)
            .put("fresh", fresh)
            .put("pagination_consistency", "live_scan")
            .also { if (notice.isNotEmpty()) it.put("notice", notice.joinToString("；")) }
    }

    private fun connect(args: JSONObject): JSONObject {
        val ssid = PhoneOperation.text(args, "ssid", true, 64)!!
        val security = PhoneOperation.text(args, "security", true, 10)!!
        if (security !in SECURITY)
            PhoneOperation.error("INVALID_ARGUMENT", "security 必须是 open、owe、wpa2、wpa3 或 wep")
        val password = PhoneOperation.text(args, "password", false, 64)?.takeUnless { it.isBlank() }
        val secured = security in setOf("wpa2", "wpa3", "wep")
        if (secured && password == null)
            PhoneOperation.error("INVALID_ARGUMENT", "该加密方式必须提供 password")
        if (!secured && password != null)
            PhoneOperation.error("INVALID_ARGUMENT", "开放网络不需要 password")
        val hidden = PhoneOperation.boolean(args, "hidden", false)
        // 用十六进制传 SSID：名称以减号开头或含空格时不会被 cmd 当成参数。
        val hexSsid = ssid.toByteArray(Charsets.UTF_8).joinToString("") { "%02x".format(it) }
        val parts =
            buildList {
                add("connect-network")
                add(hexSsid)
                add(security)
                password?.let(::add)
                if (hidden) add("-h")
                add("-x")
            }
        val result = command(*parts.toTypedArray(), timeoutMillis = 30_000)
        val rejected =
            result.exitCode != 0 ||
                result.output.contains("error", true) ||
                result.output.contains("exception", true) ||
                result.output.contains("failed", true)
        if (rejected)
            return PhoneOperation.failure(
                "WIFI_CONNECT_REJECTED",
                "系统没有接受这次连接请求；请核对网络名称、加密方式和密码",
            )
        val connected = awaitConnected(ssid, 15_000)
        return PhoneOperation.ok("connect_wifi")
            .put("ssid", ssid)
            .put("connected", connected)
            .put("verified", connected)
            .put("status", if (connected) "verified" else "submitted")
            .also {
                if (!connected)
                    it.put("notice", "连接请求已提交，但 15 秒内没有确认连上；先用 network_info 复查，不要盲目重复提交")
            }
    }

    private fun forget(args: JSONObject): JSONObject {
        val ssid = PhoneOperation.text(args, "ssid", true, 64)!!
        // 删除是动他手机上的网络配置：读不到已保存列表时既不能说"没这个网络"，也不能说"已删除"。
        val saved = savedNetworks()
        if (saved == null)
            return PhoneOperation.failure(
                "WIFI_NETWORKS_UNREADABLE",
                "已保存的网络列表这次读不到，所以既没找到这个网络、也没有动任何东西；" +
                    "这不代表手机里没有这个网络，请先复查 Wi-Fi 是否打开再试",
            )
        val id =
            saved[ssid]
                ?: return PhoneOperation.ok("forget_wifi")
                    .put("ssid", ssid)
                    .put("forgotten", false)
                    .put("message", "已保存的网络列表里没有找到这个网络")
        command("forget-network", id.toString())
        val after = savedNetworks()
        if (after == null)
            return PhoneOperation.failure("WIFI_FORGET_UNCONFIRMED", "删除请求已提交，但复查已保存网络时又读不到列表，不能确认是否已删除")
                .put("ssid", ssid)
                .put("forgotten", false)
        val gone = ssid !in after
        return PhoneOperation.changed("forget_wifi", gone)
            .put("ssid", ssid)
            .put("forgotten", gone)
    }

    private fun awaitConnected(ssid: String, timeoutMillis: Long): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMillis
        while (System.currentTimeMillis() < deadline) {
            val status = command("status", timeoutMillis = 4_000)
            if (status.exitCode == 0 && connectedTo(status.output, ssid)) return true
            Thread.sleep(800)
        }
        return false
    }

    private fun connectedTo(status: String, ssid: String): Boolean =
        status.lineSequence().any { line ->
            CONNECTED_LINE.find(line)?.groupValues?.get(1)?.trim() == ssid
        }

    /** 读不到给 null，不给空表：空表是"这台手机没有已保存网络"这句确定话的根据。 */
    private fun savedNetworks(): Map<String, Long>? {
        val listed = command("list-networks")
        if (listed.exitCode != 0 || listed.output.isBlank()) return null
        val map = LinkedHashMap<String, Long>()
        NETWORK_LINE.findAll(listed.output).forEach { match ->
            val name = match.groupValues[2].trim()
            val id = match.groupValues[1].toLongOrNull() ?: return@forEach
            if (name.isNotEmpty() && name !in map) map[name] = id
        }
        return map
    }

    private fun command(vararg parts: String, timeoutMillis: Long = 15_000): CommandResult =
        runner(parts.toList(), timeoutMillis)

    private fun band(frequency: Int): String =
        when {
            frequency >= 5925 -> "6GHz"
            frequency >= 4900 -> "5GHz"
            frequency >= 2400 -> "2.4GHz"
            else -> "unknown"
        }

    private fun security(flags: String): String {
        val text = flags.uppercase()
        return when {
            "OWE" in text -> "owe"
            "SAE" in text -> "wpa3"
            "RSN" in text || "WPA2" in text -> "wpa2"
            "WEP" in text -> "wep"
            "WPA" in text -> "wpa"
            else -> "open"
        }
    }

    private companion object {
        val SECURITY = setOf("open", "owe", "wpa2", "wpa3", "wep")

        /**
         * 一行扫描结果：
         * `BSSID  Frequency  RSSI  Age(sec)  SSID  Flags`
         * SSID 可以带空格，所以只能从末尾的方括号标记往前切。
         */
        val SCAN_LINE =
            Regex(
                """^\s*(\S+)\s+(\d+)\s+(-?\d+)(?:\([^)]*\))?\s+([\d.]+)\s+(.*?)\s*((?:\[[^]]+\])+)\s*$""",
                RegexOption.MULTILINE,
            )

        /** `Network Id  SSID  Security type`，同一个 SSID 会按 wpa2/wpa3 各列一行。 */
        val NETWORK_LINE =
            Regex("""^\s*(\d+)\s+(.+?)\s+([a-z0-9-]+\^?)\s*$""", RegexOption.MULTILINE)

        /** 系统自己说"这次没有结果"——这是读到了结论，跟我们读不懂输出不是一回事。 */
        val NO_RESULTS = Regex("""no\s+(wifi\s+)?scan\s+results?""", RegexOption.IGNORE_CASE)

        val CONNECTED_LINE = Regex("""is connected to\s+"?(.+?)"?\s*$""", RegexOption.IGNORE_CASE)
    }
}

/** uid 2000 下 `cmd wifi` 的直接子进程；stdout 与 stderr 合并，失败一律由调用方换成固定文案。 */
private fun runWifiCommand(parts: List<String>, timeoutMillis: Long): WifiNetworkOperations.CommandResult {
    val process =
        ProcessBuilder(listOf("/system/bin/cmd", "wifi") + parts)
            .redirectErrorStream(true)
            .start()
    try {
        // 父进程这一端三条管道各是一个 fd：cmd wifi 不读 stdin，超时那条路也不许留着不读就不管。
        runCatching { process.outputStream.close() }
        if (!process.waitFor(timeoutMillis, TimeUnit.MILLISECONDS)) {
            process.destroyForcibly()
            process.waitFor(1, TimeUnit.SECONDS)
            return WifiNetworkOperations.CommandResult(-1, "")
        }
        val output = process.inputStream.use { it.readBytes().toString(Charsets.UTF_8) }
        return WifiNetworkOperations.CommandResult(process.exitValue(), output)
    } finally {
        runCatching { process.inputStream.close() }
        runCatching { process.errorStream.close() }
    }
}
