package io.github.mangi.eta.agent.terminal

import io.github.mangi.eta.core.DeviceLocalTime
import java.io.File
import org.json.JSONArray
import org.json.JSONObject

/**
 * eta-apt / eta-apk 每次执行留下的一行记录。
 *
 * 字段顺序与两个 guest 脚本里的 printf 一一对应：时间（epoch 秒）、工具、动作、镜像、退出码、
 * 耗时（秒）、请求的包、解析到的已装版本、已装占用（KB，取不到时为空）。
 */
internal data class LinuxPackageInstallRecord(
    val timestampSeconds: Long,
    val tool: String,
    val action: String,
    val source: String,
    val exitCode: Int,
    val elapsedSeconds: Long,
    val packages: List<String>,
    val resolved: List<String>,
    val installedSizeKb: Long?,
) {
    fun toJson(): JSONObject = JSONObject()
        .put("time", timestampSeconds)
        .put("time_local", DeviceLocalTime.of(timestampSeconds, DeviceLocalTime.Unit.SECONDS))
        .put("tool", tool)
        .put("action", action)
        .put("source", source)
        .put("exit_code", exitCode)
        .put("succeeded", exitCode == 0)
        .put("elapsed_seconds", elapsedSeconds)
        .put("packages", JSONArray(packages))
        .put("resolved", JSONArray(resolved))
        .put("installed_size_kb", installedSizeKb ?: JSONObject.NULL)
}

internal object LinuxPackageInstallLog {
    /** guest 内路径；两个助手脚本写的就是这一份。rootfs 在 App 私有目录下，读取不需要进 guest。 */
    const val GUEST_PATH = "/var/log/eta-packages.tsv"

    const val RECENT_LIMIT = 10

    /** 最近 [limit] 条，新的在前；文件不存在或读失败都当作没有记录。 */
    fun recent(rootfs: File, limit: Int = RECENT_LIMIT): List<LinuxPackageInstallRecord> {
        val file = File(rootfs, GUEST_PATH.trimStart('/'))
        if (!file.isFile) return emptyList()
        val lines = runCatching { file.readLines() }.getOrDefault(emptyList())
        return lines.asSequence()
            .mapNotNull(::parseLine)
            .toList()
            .takeLast(limit.coerceAtLeast(1))
            .asReversed()
    }

    fun recentJson(rootfs: File, limit: Int = RECENT_LIMIT): JSONArray =
        JSONArray(recent(rootfs, limit).map { it.toJson() })

    /** 一行不以制表符分成九列、或时间/退出码不是数字，都当坏行丢掉——脚本写到一半被杀会留下半行。 */
    fun parseLine(line: String): LinuxPackageInstallRecord? {
        val fields = line.trimEnd('\r', '\n').split('\t')
        if (fields.size < 9) return null
        val timestamp = fields[0].trim().toLongOrNull() ?: return null
        val exitCode = fields[4].trim().toIntOrNull() ?: return null
        return LinuxPackageInstallRecord(
            timestampSeconds = timestamp,
            tool = fields[1].trim(),
            action = fields[2].trim(),
            source = fields[3].trim(),
            exitCode = exitCode,
            elapsedSeconds = fields[5].trim().toLongOrNull() ?: 0L,
            packages = fields[6].trim().split(' ').filter { it.isNotBlank() },
            resolved = fields[7].trim().split(',').filter { it.isNotBlank() },
            installedSizeKb = fields[8].trim().toLongOrNull(),
        )
    }
}
