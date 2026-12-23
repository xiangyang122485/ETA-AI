package io.github.mangi.eta.agent.tool

import android.content.ComponentName
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowPackageManager

/**
 * 这条守卫钉的是他 2026-10-28 提的那件事：**把本机系统应用的包名提供给代理**。
 *
 * 原来 `search_apps` 只枚举 `MAIN/LAUNCHER`，而 vivo 的时钟（`com.android.BBKClock`）、便签唤醒方
 * 和各类 provider 都没有启动图标——`include_system=true` 也照样查不到它们，
 * 于是代理永远拿不到"指名组件"要用的包名。这里钉住两半：
 * - `include_system=true` 必须给出没有启动图标的系统包，并如实标出它 `has_launcher=false`；
 * - `include_system=false` 不许把它们塞进来（代理那一档想的是"打开它"）。
 *
 * Robolectric 4.17 的两个坑（本机实测，别再照抄旧写法）：
 * - `addPackage(PackageInfo, PackageStats)` 和 `addPackageNoDefaults` 都不会把包注册进
 *   `getInstalledApplications` 的结果，只有 `addPackage(PackageInfo)` / `installPackage` 会；
 * - `addIntentFilterForActivity` 必须在 `addPackage` **之后**调用：先挂过滤器再注册包，
 *   包能列出来、但 `queryIntentActivities` 永远照不到它。
 * 两条任一写错，测试会红在"查不到"上——正是我们最不该当成"这台机没装"的那种错。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class InstalledAppListTest {
    @Test
    fun systemPackagesWithoutALauncherIconReachTheAgentOnlyWhenItAsksForThem() {
        val clock = installedAppList().searchable(includeSystem = true).firstOrNull { it.packageName == CLOCK }
        assertTrue("include_system=true 必须查得到没有启动图标的系统包（代理要靠它的包名指名组件）", clock != null)
        assertTrue("vivo 时钟是系统包", clock!!.isSystemApp)
        assertFalse("这条包没有启动图标，不许谎报成可启动", clock.hasLauncher)
        assertEquals("读不到标签时至少要把包名本身给代理", CLOCK, clock.appName)
    }

    @Test
    fun withoutTheFlagOnlyLaunchableAppsAreOffered() {
        val names = installedAppList().searchable(includeSystem = false).map { it.packageName }.toSet()
        assertTrue("有启动图标的普通应用照常给", NOTES in names)
        assertFalse("没有启动图标的系统包不该出现在这一档（给了也打不开）", CLOCK in names)
    }

    @Test
    fun launchableAppsAlsoAppearWhenTheAgentAsksForTheFullList() {
        val notes = installedAppList().searchable(includeSystem = true).firstOrNull { it.packageName == NOTES }
        assertTrue("完整列表里也要有普通应用", notes != null)
        assertTrue("它确实有启动图标", notes!!.hasLauncher)
        assertFalse("它是用户装的，不是系统包", notes.isSystemApp)
    }

    private fun installedAppList(): InstalledAppList {
        val packageManager = RuntimeEnvironment.getApplication().packageManager
        val shadow = shadowOf(packageManager)
        install(shadow, CLOCK, system = true, launcher = false)
        install(shadow, NOTES, system = false, launcher = true)
        return InstalledAppList(packageManager)
    }

    private fun install(
        shadow: ShadowPackageManager,
        packageName: String,
        system: Boolean,
        launcher: Boolean,
    ) {
        val applicationInfo =
            ApplicationInfo().apply {
                this.packageName = packageName
                nonLocalizedLabel = packageName
                sourceDir = File("/tmp/$packageName.apk").absolutePath
                dataDir = File("/tmp/$packageName").absolutePath
                flags = if (system) ApplicationInfo.FLAG_SYSTEM else 0
            }
        shadow.addPackage(
            PackageInfo().apply {
                this.packageName = packageName
                this.applicationInfo = applicationInfo
                versionCode = 1
                versionName = "1.0"
            }
        )
        if (launcher) {
            val component = ComponentName(packageName, "$packageName.MainActivity")
            shadow.addActivityIfNotPresent(component)
            shadow.addIntentFilterForActivity(
                component,
                IntentFilter(Intent.ACTION_MAIN).apply { addCategory(Intent.CATEGORY_LAUNCHER) },
            )
        }
    }

    private companion object {
        /** 逐字取自本机：vivo 时钟的真实包名，它在桌面里没有独立图标入口时也必须查得到。 */
        const val CLOCK = "com.android.BBKClock"
        const val NOTES = "com.example.notes"
    }
}
