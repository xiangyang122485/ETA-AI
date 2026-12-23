package io.github.mangi.eta.agent.device

import android.os.Build
import android.os.ProfilingTrigger
import android.service.voice.VoiceInteractionService
import android.view.accessibility.AccessibilityEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Android 17（API 37）平台面在离机沙箱里的可证伪核对。
 * 只验平台类的形状（成员存在与否、按 API 档位分派），不验 ART 的反射执法——沙箱跑在 JVM 上，
 * 3.9 那类"反射改 static final 会不会抛 IllegalAccessException"在这里测不出来。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37], application = android.app.Application::class)
class Android17PlatformSurfaceTest {

    @Test
    fun sandboxReportsTheApiLevelItWasPinnedTo() {
        assertEquals(37, Build.VERSION.SDK_INT)
    }

    @Test
    @Config(sdk = [34])
    fun theSameClassCanStillRunOnTheOldestSupportedDevice() {
        assertEquals(34, Build.VERSION.SDK_INT)
    }

    /**
     * 实测到的编码：主版本号 × 100000，所以 36.0 是 3600000 而不是 36。
     * 谁写 `SDK_INT_FULL >= 36` 会永远为真（差五个数量级），要判 36.1 这一档必须按这个量纲写。
     */
    @Test
    @Config(sdk = [36])
    fun sdkIntFullIsAlreadyReadableOnAndroid16() {
        assertEquals(3600000, readSdkIntFullDirectly())
    }

    @Test
    fun sdkIntFullIsReadableOnAndroid17() {
        assertEquals(3700000, readSdkIntFullDirectly())
    }

    /** §八十四 那条 bug 的成因，在这里当场复现一次而不是只写进注释。 */
    @Test
    @Config(sdk = [34])
    fun sdkIntFullThrowsOnTheOldestSupportedDevice() {
        val error = assertThrows(NoSuchFieldError::class.java) { readSdkIntFullDirectly() }
        assertTrue("异常没点名 SDK_INT_FULL：${error.message}", error.message.orEmpty().contains("SDK_INT_FULL"))
    }

    @Test
    fun textChangeSurfaceFromDocSection4Point1ExistsOnAndroid17() {
        val clazz = AccessibilityEvent::class.java
        clazz.getDeclaredMethod("getTextChangeTypes")
        clazz.getDeclaredMethod("setTextChangeTypes", Int::class.javaPrimitiveType)
        TEXT_CHANGE_FIELDS.forEach { name -> clazz.getDeclaredField(name) }
    }

    @Test
    @Config(sdk = [34])
    fun textChangeSurfaceIsAbsentBeforeAndroid17() {
        val clazz = AccessibilityEvent::class.java
        assertThrows(NoSuchMethodException::class.java) { clazz.getDeclaredMethod("getTextChangeTypes") }
        TEXT_CHANGE_FIELDS.forEach { name ->
            assertThrows(NoSuchFieldException::class.java) { clazz.getDeclaredField(name) }
        }
    }

    /**
     * `EtaVoiceInteractionService.onReady()` 用 `SDK_INT >= 37` 收口，但平台侧这条方法其实是 36.1 加的。
     * 这两条差分说明保守档位为什么必须保守：36 的镜像里根本没有这个方法，
     * 谁把闸门改成 `>= 36`，在那台 36.0 机器上就是 `NoSuchMethodError`。
     */
    @Test
    fun invocationEffectMethodExistsOnAndroid17() {
        VoiceInteractionService::class.java
            .getDeclaredMethod("setInvocationEffectEnabled", Boolean::class.javaPrimitiveType)
    }

    @Test
    @Config(sdk = [36])
    fun invocationEffectMethodIsAbsentOnAndroid16() {
        assertThrows(NoSuchMethodException::class.java) {
            VoiceInteractionService::class.java
                .getDeclaredMethod("setInvocationEffectEnabled", Boolean::class.javaPrimitiveType)
        }
    }

    private fun readSdkIntFullDirectly(): Int = Build.VERSION.SDK_INT_FULL

    /**
     * 文档 4.2 的触发器常量在 stub 里都带值（`TRIGGER_TYPE_OOM = 7` 那一族），编译期内联，
     * 所以 34 的沙箱读它们不碰 `ProfilingTrigger` 这个类也不会报错——真正的闸门是类本身，见下一条。
     */
    @Test
    @Config(sdk = [34])
    fun profilingTriggerConstantsAreInlinedSoTheyDoNotTouchTheClass() {
        assertEquals(7, ProfilingTrigger.TRIGGER_TYPE_OOM)
        assertEquals(10, ProfilingTrigger.TRIGGER_TYPE_COLD_START)
        assertEquals(8, ProfilingTrigger.TRIGGER_TYPE_ANOMALY)
    }

    /**
     * api-versions.xml 的 `since` 记的是"公开 API 从这一档起"，不是"类二进制从这一档才存在"：
     * `ProfilingTrigger` 标 36，但 34 的沙箱里 `Class.forName` 照样拿得到（隐藏类本来就在镜像里）。
     * 不是沙箱串档——同一文件里 `SDK_INT_FULL` 和 `getTextChangeTypes` 在 34 上都当场缺失，
     * 已经证明每个档位用的是自己那份平台包。
     * 结论：那张真值表能判"公开引用要不要守档位"，不能判"反射摸不摸得到"。
     */
    @Test
    @Config(sdk = [34])
    fun aClassMarkedPublicSince36IsStillPresentAsAHiddenClassOn34() {
        assertEquals("android.os.ProfilingTrigger", Class.forName("android.os.ProfilingTrigger").name)
    }

    /**
     * 文档 4.3 的 `JobDebugInfo` 在 37 的框架镜像里根本不存在——比"公开 stub 里没有"更强一档：
     * Robolectric 那份 android-all 连隐藏类都带（上一条就是证据），所以这格是"整个类都没有"。
     * 剩下的口子只有厂商 ROM 自己加。
     */
    @Test
    fun jobDebugInfoIsAbsentFromTheAndroid17FrameworkImage() {
        assertThrows(ClassNotFoundException::class.java) { Class.forName("android.app.job.JobDebugInfo") }
    }

    private companion object {
        val TEXT_CHANGE_FIELDS = listOf(
            "TEXT_CHANGE_TYPE_UNDEFINED",
            "TEXT_CHANGE_TYPE_IN_COMPOSITION",
            "TEXT_CHANGE_TYPE_COMMITTED_BY_IME",
            "TEXT_CHANGE_TYPE_CONVERSION_SUGGESTION_SELECTED_BY_IME",
        )
    }
}
