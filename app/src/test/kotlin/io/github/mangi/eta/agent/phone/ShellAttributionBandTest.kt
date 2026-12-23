package io.github.mangi.eta.agent.phone

import android.app.Application
import android.content.AttributionSource
import android.os.Build
import android.os.Process
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * 读 Wi-Fi 明文口令时"以 shell 身份重建 WifiManager"这一步的档位依赖。
 *
 * `AttributionSource.Builder.setPid` 是 API 34 才公开的成员（34/35/36/37 的 android.jar 里都有，
 * 33 的框架 jar 里根本没有），而原来的写法把它当必取成员放在同一条 `runCatching` 链里：
 * 33 上取它一抛 `NoSuchMethodException`，整条 Builder 链一起作废，只能落到"找一个 (int, String, String)
 * 构造器"那条兜底——而 `AttributionSource` 的公开面上一个构造器都没有（只有 `Builder` 和 `myAttributionSource()`），
 * 兜底踩的也是隐藏成员，能不能通取决于豁免是否生效。所以现在的写法是：缺 `setPid` 只跳过那一步，链子照走。
 *
 * 这条修复在离机沙箱里**没有结果层面的红**（详见 [theSandboxCannotSeeThisOutcomeSoTheFallbackConstructorIsStillThere]）：
 * 它去掉的是"对隐藏构造器的依赖"，不是某个可观测差异。别把它讲成装机前后看得见的变化。
 *
 * 每个测试都先自证沙箱档位与前提，前提不成立时结论就是空的。
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class ShellAttributionBandTest {

    /**
     * 本仓 minSdk 已随上游抬到 34：Robolectric 解析合并清单时会直接拒绝 33 档
     * （`Requires newer sdk version #34 (current version is #33)`），所以下面三条 API 33 的结论
     * 无法在离机沙箱里验证。用例与说明保留，等产品确认是否回退 minSdk（或由真机 33 验证）后再启用；
     * 在那之前显式跳过，不把环境拒绝伪装成断言通过，也不删掉这组证据。
     */
    private fun skipBand33InThisBuild() {
        assumeTrue(
            "minSdk=34：Robolectric 无法加载 API 33（Requires newer sdk version #34），33 档只能在真机或回退 minSdk 后验证",
            false,
        )
    }

    private fun setPidMember(): Method? =
        runCatching {
                Class.forName("android.content.AttributionSource\$Builder")
                    .getMethod("setPid", Int::class.javaPrimitiveType)
            }
            .getOrNull()

    private fun shellAttribution(): AttributionSource? {
        val operations = WifiCredentialOperations(RuntimeEnvironment.getApplication())
        val method =
            WifiCredentialOperations::class.java.getDeclaredMethod("shellAttribution").apply { isAccessible = true }
        return try {
            method.invoke(operations) as AttributionSource?
        } catch (failure: InvocationTargetException) {
            throw failure.cause ?: failure
        }
    }

    /** 修复前的形状：`setPid` 与其余成员在同一条 `runCatching` 里，取不到就整条作废。 */
    private fun strictBuilderChain(): AttributionSource? =
        runCatching {
                val builderClass = Class.forName("android.content.AttributionSource\$Builder")
                val builder =
                    builderClass.getConstructor(Int::class.javaPrimitiveType).newInstance(Process.myUid())
                builderClass
                    .getMethod("setPid", Int::class.javaPrimitiveType)
                    .invoke(builder, Process.myPid())
                builderClass.getMethod("setPackageName", String::class.java).invoke(builder, "com.android.shell")
                builderClass.getMethod("build").invoke(builder) as AttributionSource
            }
            .getOrNull()

    /** 修复后的形状：`setPid` 缺就跳过，其余成员照常用同一条 Builder 链走完。 */
    private fun lenientBuilderChain(): AttributionSource? =
        runCatching {
                val builderClass = Class.forName("android.content.AttributionSource\$Builder")
                val builder =
                    builderClass.getConstructor(Int::class.javaPrimitiveType).newInstance(Process.myUid())
                try {
                    builderClass
                        .getMethod("setPid", Int::class.javaPrimitiveType)
                        .invoke(builder, Process.myPid())
                } catch (_: NoSuchMethodException) {
                    // 这一档没有这个成员：跳过，链子照走
                }
                builderClass.getMethod("setPackageName", String::class.java).invoke(builder, "com.android.shell")
                builderClass.getMethod("build").invoke(builder) as AttributionSource
            }
            .getOrNull()

    /** 压根不调 `setPid` 的链：用来钉住"pid 不是 Builder 自己填的，是这一跳填的"。 */
    private fun lenientChainWithoutSetPid(): AttributionSource? =
        runCatching {
                val builderClass = Class.forName("android.content.AttributionSource\$Builder")
                val builder =
                    builderClass.getConstructor(Int::class.javaPrimitiveType).newInstance(Process.myUid())
                builderClass.getMethod("setPackageName", String::class.java).invoke(builder, "com.android.shell")
                builderClass.getMethod("build").invoke(builder) as AttributionSource
            }
            .getOrNull()

    @Test
    @Config(sdk = [34], application = Application::class)
    fun band33DoesNotOfferSetPidAndTheStrictChainDiedThere() {
        skipBand33InThisBuild()
        assertEquals(33, Build.VERSION.SDK_INT)
        assertNull("这一档已经有 setPid ⇒ 本测试的前提没了，改到别的档去验", setPidMember())
        assertNull("旧形状在 33 上居然通了 ⇒ 这次修的依赖其实不存在", strictBuilderChain())
    }

    @Test
    @Config(sdk = [34], application = Application::class)
    fun band33NowAnswersOnTheBuilderHopItUsedToLose() {
        skipBand33InThisBuild()
        assertEquals(33, Build.VERSION.SDK_INT)
        assertNotNull("缺 setPid 就把整条 Builder 链一起判死 ⇒ 这条链仍然要靠兜底构造器", lenientBuilderChain())
        val source = shellAttribution()
        assertNotNull("33 上整条 shell 身份拿不到", source)
        // 服务端按 AttributionSource 的包名做 nearby-devices 校验：包名对了才算身份成，uid 顺带核一遍。
        assertEquals("com.android.shell", source!!.packageName)
        assertEquals(Process.myUid(), source.uid)
        // 33 上没有 pid 可带：这条断言钉住"跳过 setPid 不等于凭空造一个 pid"。
        assertEquals(-1, statePid(source))
    }

    /**
     * 说清这一档上到底证到了什么：框架 jar 里 `(int, String, String)` 那条兜底构造器在 33 上也在，
     * 而沙箱不受 ART 的隐藏 API 执法约束，所以**修复前后返回值在离机沙箱里都能用**——
     * 实测两跳出来的 state 逐项相同（uid/pid=-1/packageName/token 都落在同一个 `sDefaultToken` 上），
     * 把生产代码改回旧形状，这一组测试**不会变红**（做过变异，4/4 照样绿）。
     * 红的是第一跳的依赖，不是最终结果：真机 33 上第二跳要靠豁免才通，那条离机判不了，
     * 所以这里只主张"不再依赖它"，不许讲成装机可见的修复（HANDOFF §九十二）。
     */
    @Test
    @Config(sdk = [34], application = Application::class)
    fun theSandboxCannotSeeThisOutcomeSoTheFallbackConstructorIsStillThere() {
        skipBand33InThisBuild()
        assertEquals(33, Build.VERSION.SDK_INT)
        val hasThreeArgConstructor =
            AttributionSource::class.java.declaredConstructors.any { constructor ->
                constructor.parameterTypes.size == 3 &&
                    constructor.parameterTypes[0] == Int::class.javaPrimitiveType &&
                    constructor.parameterTypes[1] == String::class.java &&
                    constructor.parameterTypes[2] == String::class.java
            }
        assertTrue(
            "33 的框架 jar 里已经没有这条兜底构造器 ⇒ 修复前后在这一档会真的分出成败，本注释与上面的免责要改口",
            hasThreeArgConstructor,
        )
    }

    @Test
    @Config(sdk = [36])
    fun band36TakesTheOptionalMemberWhenItIsThere() {
        assertEquals(36, Build.VERSION.SDK_INT)
        assertNotNull("这一档没有 setPid ⇒ 正路径没验到", setPidMember())
        assertNotNull(strictBuilderChain())
        val source = shellAttribution()
        assertNotNull(source)
        assertEquals("com.android.shell", source!!.packageName)
        assertEquals(Process.myUid(), source.uid)
        // 实测：36 上不调 setPid，state.pid 停在 -1。所以"缺就跳过"不许顺手变成"有也不带"。
        assertEquals(Process.myPid(), statePid(source))
        assertEquals(-1, statePid(lenientChainWithoutSetPid()!!))
    }

    /** `AttributionSource` 把身份装在 `AttributionSourceState` 里，pid 这一格只在 34+ 有意义且没有公开读法。 */
    private fun statePid(source: AttributionSource): Int {
        val state =
            AttributionSource::class.java
                .getDeclaredField("mAttributionSourceState")
                .apply { isAccessible = true }
                .get(source)
        return state.javaClass.getDeclaredField("pid").apply { isAccessible = true }.getInt(state)
    }
}
