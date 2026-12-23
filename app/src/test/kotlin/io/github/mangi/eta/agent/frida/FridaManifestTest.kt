package io.github.mangi.eta.agent.frida

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 换包名之前必须把相对组件名展开成旧包名下的全名，否则克隆运行时会去新包名里找类。
 * application 一级的 `appComponentFactory`/`manageSpaceActivity`/`zygotePreloadName` 与组件上的
 * `android:name` 一样支持 `.Foo` 写法，都必须一起展开。
 */
class FridaManifestTest {

    private val source = """
        <?xml version="1.0" encoding="utf-8"?>
        <manifest xmlns:android="http://schemas.android.com/apk/res/android" package="com.example.app">
            <permission android:name="com.example.app.permission.C2D"/>
            <uses-permission android:name="com.example.app.permission.C2D"/>
            <application
                android:name=".App"
                android:appComponentFactory=".MyFactory"
                android:manageSpaceActivity=".ManageActivity"
                android:zygotePreloadName=".Zygote"
                android:backupAgent=".Backup">
                <activity android:name=".MainActivity" android:parentActivityName=".Parent"/>
                <provider
                    android:name=".DataProvider"
                    android:authorities="com.example.app.data"
                    android:exported="false"/>
            </application>
        </manifest>
    """.trimIndent()

    @Test
    fun relativeClassAttributesAreExpandedBeforeRenamingThePackage() {
        val result = FridaManifest.rewrite(source, "com.example.app.eta.frida.test")
        val text = result.text

        assertEquals("com.example.app", result.originalPackage)
        assertEquals("com.example.app.eta.frida.test", result.targetPackage)
        assertEquals(8, result.expandedNames)
        assertTrue("application 的类名也要展开", text.contains("android:name=\"com.example.app.App\""))
        assertTrue(text.contains("android:appComponentFactory=\"com.example.app.MyFactory\""))
        assertTrue(text.contains("android:manageSpaceActivity=\"com.example.app.ManageActivity\""))
        assertTrue(text.contains("android:zygotePreloadName=\"com.example.app.Zygote\""))
        assertTrue(text.contains("android:backupAgent=\"com.example.app.Backup\""))
        assertTrue(text.contains("android:name=\"com.example.app.MainActivity\""))
        assertTrue(text.contains("android:parentActivityName=\"com.example.app.Parent\""))
        assertTrue(text.contains("android:name=\"com.example.app.DataProvider\""))
        assertTrue("authority 要与新包名一起换掉", text.contains("android:authorities=\"com.example.app.eta.frida.test.data\""))
        assertTrue("自定义权限换到新包名前缀", text.contains("android:name=\"com.example.app.eta.frida.test.permission.C2D\""))
        assertTrue(text.contains("package=\"com.example.app.eta.frida.test\""))
    }

    @Test
    fun cloneGetsProviderNetworkPermissionAndMissingExtractionDisabled() {
        val text = FridaManifest.rewrite(source, "com.example.app.eta.frida.test").text
        assertTrue("要补上网权限", text.contains("android.permission.INTERNET"))
        assertTrue("要补上局域网权限", text.contains("android.permission.ACCESS_LOCAL_NETWORK"))
        assertTrue(text.contains("android:extractNativeLibs=\"false\""))
        assertTrue(
            "引导 provider 要挂进 application",
            text.contains("android:name=\"${FridaManifest.PROVIDER_CLASS}\""),
        )
        assertTrue(text.contains("android:authorities=\"com.example.app.eta.frida.test.eta.frida\""))
    }
}
