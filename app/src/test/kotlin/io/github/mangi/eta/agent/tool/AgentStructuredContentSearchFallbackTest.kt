package io.github.mangi.eta.agent.tool

import android.content.Context
import io.github.mangi.eta.core.AgentLogger
import io.github.mangi.eta.agent.device.BoundedRootCommandExecutor
import io.github.mangi.eta.agent.device.PrivilegedCommandChannel
import io.github.mangi.eta.agent.phone.PhoneCommandMain
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import io.github.mangi.eta.agent.tool.device.AgentStructuredDeviceTools

/**
 * `match=content` 这条检索在 vivo 上的归属判定。
 *
 * 内容索引只有 ColorOS 那一套 DMP provider 提供；本机没有它时，整条调用不能就地失败——
 * 那会被模型读成"这些图片里没有你要的内容"，而真正能用的按文件名匹配一次都没跑。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class AgentStructuredContentSearchFallbackTest {
    private val context: Context
        get() = RuntimeEnvironment.getApplication()

    @Test
    fun missingContentIndexFallsBackToNameMatchAndLabelsIt() {
        val channel = FakeChannel()
        val harness = harness(channel)
        try {
            val result = JSONObject(
                requireNotNull(
                    harness.tools.execute(
                        "search_media",
                        JSONObject().put("query", "发票").put("match", "content"),
                    ),
                ).content,
            )
            assertTrue("内容索引缺失时应退回文件名匹配，实际回的是：$result", result.getBoolean("ok"))
            assertEquals(1, result.getJSONArray("items").length())
            assertEquals("发票.pdf", result.getJSONArray("items").getJSONObject(0).getString("_display_name"))
            assertEquals("unavailable", result.getString("content_index"))
            assertEquals("DMP_RESOURCE_UNAVAILABLE", result.getString("fallback_reason"))
            assertTrue("退回结果必须写清匹配口径", result.getString("notice").contains("文件名"))
            assertEquals(1, channel.phoneCalls)
        } finally {
            harness.root.close()
        }
    }

    @Test
    fun channelFailureIsNotSubstitutedByNameMatch() {
        val channel = FakeChannel(indexErrorCode = "ADB_UNREACHABLE")
        val harness = harness(channel)
        try {
            val result = JSONObject(
                requireNotNull(
                    harness.tools.execute(
                        "search_media",
                        JSONObject().put("query", "发票").put("match", "content"),
                    ),
                ).content,
            )
            assertFalse(result.getBoolean("ok"))
            assertEquals("ADB_UNREACHABLE", result.getString("code"))
            // 通道只是这次没连上：既不冒充"索引不存在"，也不悄悄换成按文件名给的另一种答案。
            assertEquals(0, channel.phoneCalls)
        } finally {
            harness.root.close()
        }
    }

    @Test
    fun nameMatchAloneNeverTouchesTheContentIndex() {
        val channel = FakeChannel()
        val harness = harness(channel)
        try {
            val result = JSONObject(
                requireNotNull(harness.tools.execute("search_media", JSONObject().put("query", "发票"))).content,
            )
            assertTrue(result.toString(), result.getBoolean("ok"))
            assertEquals(0, channel.indexCalls)
            assertEquals(1, channel.phoneCalls)
        } finally {
            harness.root.close()
        }
    }

    @Test
    fun filesSearchFallsBackTheSameWay() {
        val channel = FakeChannel()
        val harness = harness(channel)
        try {
            val result = JSONObject(
                requireNotNull(
                    harness.tools.execute(
                        "search_files",
                        JSONObject().put("query", "合同").put("match", "content"),
                    ),
                ).content,
            )
            assertTrue("文件内容索引缺失时同样要退回名匹配：$result", result.getBoolean("ok"))
            assertEquals("DMP_RESOURCE_UNAVAILABLE", result.getString("fallback_reason"))
        } finally {
            harness.root.close()
        }
    }

    private class Harness(
        val root: BoundedRootCommandExecutor,
        val tools: AgentStructuredDeviceTools,
    )

    private fun harness(channel: FakeChannel): Harness {
        val root = BoundedRootCommandExecutor(NoOpLogger, rootAvailable = { true }, channel = channel)
        return Harness(
            root,
            AgentStructuredDeviceTools(
                context = context,
                logger = NoOpLogger,
                root = root,
                rootAvailable = { true },
                colorOs = { false },
            ),
        )
    }

    private class FakeChannel(
        private val indexErrorCode: String = "",
    ) : PrivilegedCommandChannel {
        var indexCalls = 0
        var phoneCalls = 0

        override val name: String get() = "adb"

        override fun run(
            command: String,
            timeoutMillis: Long,
            maxOutputBytes: Int,
            input: ByteArray?,
        ): BoundedRootCommandExecutor.Result = when {
            command.contains(DMP_AUTHORITY) -> {
                indexCalls++
                if (indexErrorCode.isNotBlank()) {
                    BoundedRootCommandExecutor.Result(-1, "", "", false, false, errorCode = indexErrorCode)
                } else {
                    // 本机（vivo）实测就是这句：provider 根本不存在，退出码仍是 0。
                    BoundedRootCommandExecutor.Result(0, "", MISSING_PROVIDER, false, false)
                }
            }
            command.contains("PhoneCommandMain") -> {
                phoneCalls++
                val payload = JSONObject()
                    .put("ok", true)
                    .put("items", JSONArray(listOf(JSONObject().put("_id", "7").put("_display_name", "发票.pdf"))))
                    .put("count", 1)
                BoundedRootCommandExecutor.Result(0, PhoneCommandMain.MARKER + payload, "", false, false)
            }
            else -> BoundedRootCommandExecutor.Result(0, "", "", false, false)
        }
    }

    private object NoOpLogger : AgentLogger {
        override fun debug(message: () -> String) = Unit
        override fun info(message: String) = Unit
        override fun warn(message: String) = Unit
        override fun error(message: String, throwable: Throwable?) = Unit
    }

    private companion object {
        const val MISSING_PROVIDER =
            "Error while accessing provider:com.oplus.oss.provider.PersonalizationProvider\n" +
                "java.lang.IllegalStateException: Could not find provider: " +
                "com.oplus.oss.provider.PersonalizationProvider"
        const val DMP_AUTHORITY = "com.oplus.oss.provider.PersonalizationProvider"
    }
}
