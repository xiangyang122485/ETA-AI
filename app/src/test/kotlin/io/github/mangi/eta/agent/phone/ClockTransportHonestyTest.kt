package io.github.mangi.eta.agent.phone

import android.content.ContentProviderOperation
import android.content.ContentProviderResult
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import android.os.Bundle
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * 时钟接口**接通与否**和**它答没答话**是两件事，`可能已执行` 只能用于后者。
 *
 * 装机版在 `ClockOperations.call()` 里先标记"这轮动了写"、再去调 provider；`com.oplus.alarmclock.ai`
 * 这个 authority 只在 ColorOS 的机器上存在，本机（vivo）根本没有，调用还没发出去就返回 null，
 * 于是 `PhoneOperations` 那段通用兜底会把 `CLOCK_UNAVAILABLE` 覆盖成
 * "操作可能已执行，但未能确认完整结果；请先查询状态，不要重复创建"——**什么都没发生过，却让模型去核对多出来的闹钟**。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ClockTransportHonestyTest {
    private val context
        get() = RuntimeEnvironment.getApplication()

    @Test
    fun aProviderWeNeverReachedIsNotReportedAsAMaybeExecutedWrite() {
        val result =
            PhoneOperations.execute(
                context,
                "set_alarm",
                JSONObject().put("hour", 9).put("minute", 0),
                access = Provider(reachable = false),
            )
        assertEquals("CLOCK_UNAVAILABLE", result.getString("code"))
        assertNotEquals("unconfirmed", result.optString("status"))
        assertFalse(result.toString(), result.has("verified"))
    }

    /** 反面对照：provider 答了话但没给状态时，那句"操作可能已执行"必须留着——这条护栏不许我削掉。 */
    @Test
    fun aProviderThatAnsweredWithoutStatusStillSaysTheWriteMayHaveLanded() {
        val result =
            PhoneOperations.execute(
                context,
                "set_alarm",
                JSONObject().put("hour", 9).put("minute", 0),
                access = Provider(reachable = true),
            )
        assertEquals("CLOCK_RESULT_UNCONFIRMED", result.getString("code"))
        assertEquals("unconfirmed", result.getString("status"))
        assertFalse(result.getBoolean("verified"))
    }

    /**
     * `content://…com.oplus.alarmclock.ai` 在这台机上不存在：`reachable=false` 就是调用还没发出去就拿到 null；
     * `reachable=true` 是接口接通了、回了话，但回的内容里没有 `result` 字段。
     */
    private class Provider(private val reachable: Boolean) : PhoneProviderAccess {
        override val callerPackage = "com.android.shell"

        override fun query(
            uri: Uri,
            columns: Array<String>,
            selection: String?,
            args: Array<String>?,
            sort: String?,
        ): Cursor? = null

        override fun insert(uri: Uri, values: ContentValues): Uri? = null

        override fun delete(uri: Uri, selection: String?, args: Array<String>?): Int = 0

        override fun call(uri: Uri, method: String, arg: String?, extras: Bundle): Bundle? =
            if (reachable) Bundle() else null

        override fun applyBatch(
            authority: String,
            operations: ArrayList<ContentProviderOperation>,
        ): Array<ContentProviderResult> = emptyArray()
    }

}
