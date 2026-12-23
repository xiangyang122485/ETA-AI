package io.github.mangi.eta.agent.tool

import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager

/**
 * `search_apps` 的应用来源。
 *
 * 只查 `MAIN/LAUNCHER` 会漏掉整片系统包：本机（vivo 测试机）的时钟 `com.android.BBKClock`、
 * 便签唤醒方、各类 provider 与系统服务都没有启动图标。代理要"指名组件"撞私有入口时，
 * 需要的恰恰是这些包名——看不见就等于把它挡在模型眼前。
 *
 * 所以按 `include_system` 分档，而不是永远列全：
 * - false 只看有启动图标的，代理的意图通常是"打开它"，没图标的包名给了也打不开；
 * - true 走完整已安装列表，并标出哪一条真有启动图标（`has_launcher`）。
 */
internal class InstalledAppList(private val packageManager: PackageManager) {
    data class Entry(
        val packageName: String,
        val appName: String,
        val isSystemApp: Boolean,
        val hasLauncher: Boolean,
    )

    fun searchable(includeSystem: Boolean): List<Entry> =
        if (includeSystem) allApps() else launcherApps()

    /** 一个包可能有多个启动入口，按包名去重，保留第一个读到的名字。 */
    private fun launcherApps(): List<Entry> {
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val byPackage = LinkedHashMap<String, Entry>()
        packageManager
            .queryIntentActivities(intent, PackageManager.ResolveInfoFlags.of(0L))
            .forEach { resolve ->
                val applicationInfo = resolve.activityInfo?.applicationInfo ?: return@forEach
                val packageName = applicationInfo.packageName ?: return@forEach
                if (packageName in byPackage) return@forEach
                val label = runCatching { resolve.loadLabel(packageManager).toString().trim() }.getOrNull()
                byPackage[packageName] = entry(packageName, applicationInfo, label, hasLauncher = true)
            }
        return byPackage.values.toList()
    }

    private fun allApps(): List<Entry> {
        val launchers = launcherApps().mapTo(mutableSetOf()) { it.packageName }
        val byPackage = LinkedHashMap<String, Entry>()
        packageManager
            .getInstalledApplications(PackageManager.ApplicationInfoFlags.of(0L))
            .forEach { applicationInfo ->
                val packageName = applicationInfo.packageName ?: return@forEach
                if (packageName in byPackage) return@forEach
                val label =
                    runCatching { packageManager.getApplicationLabel(applicationInfo).toString().trim() }.getOrNull()
                byPackage[packageName] =
                    entry(packageName, applicationInfo, label, hasLauncher = packageName in launchers)
            }
        return byPackage.values.toList()
    }

    private fun entry(
        packageName: String,
        applicationInfo: ApplicationInfo,
        appName: String?,
        hasLauncher: Boolean,
    ): Entry = Entry(
        packageName = packageName,
        appName = appName?.takeIf { it.isNotBlank() } ?: packageName,
        isSystemApp = applicationInfo.flags and ApplicationInfo.FLAG_SYSTEM != 0,
        hasLauncher = hasLauncher,
    )
}
