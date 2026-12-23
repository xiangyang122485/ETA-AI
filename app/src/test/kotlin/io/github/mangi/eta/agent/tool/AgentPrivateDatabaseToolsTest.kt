package io.github.mangi.eta.agent.tool

import android.app.Application
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import io.github.mangi.eta.agent.device.BoundedRootCommandExecutor
import io.github.mangi.eta.agent.device.PrivilegedCommandChannel
import io.github.mangi.eta.core.AndroidAgentLogger
import java.io.File
import java.io.IOException
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import io.github.mangi.eta.agent.tool.personal.AgentPrivateDatabaseTools

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class AgentPrivateDatabaseToolsTest {
    private val context: Context = RuntimeEnvironment.getApplication()

    @After
    fun cleanup() {
        snapshots().forEach { it.delete() }
    }

    @Test
    fun snapshotExceptionRemovesAllPartialFiles() {
        val channel = PartialSnapshotChannel(throws = true)
        BoundedRootCommandExecutor(AndroidAgentLogger, rootAvailable = { false }, channel = channel).use { executor ->
            runCatching { AgentPrivateDatabaseTools(context, executor).execute("list_alarms", JSONObject()) }
            assertEquals(4, channel.createdFiles)
            assertTrue("创建阶段抛异常也必须删除主库与三个附属文件", snapshots().isEmpty())
        }
    }

    @Test
    fun snapshotExceptionStillUsesAlarmFallback() {
        val channel = PartialSnapshotChannel(throws = true)
        BoundedRootCommandExecutor(AndroidAgentLogger, rootAvailable = { false }, channel = channel).use { executor ->
            val result = AgentPrivateDatabaseTools(context, executor).execute("list_alarms", JSONObject())!!
            assertEquals(1, channel.fallbackCalls)
            assertTrue(result.sensitive)
            assertEquals("dumpsys_alarm", JSONObject(result.content).getString("backend"))
            assertTrue(snapshots().isEmpty())
        }
    }

    @Test
    fun failedCommandCleansFilesAndUsesFallback() {
        val channel = PartialSnapshotChannel(throws = false)
        BoundedRootCommandExecutor(AndroidAgentLogger, rootAvailable = { false }, channel = channel).use { executor ->
            val result = AgentPrivateDatabaseTools(context, executor).execute("list_alarms", JSONObject())!!
            assertEquals(1, channel.fallbackCalls)
            assertEquals("dumpsys_alarm", JSONObject(result.content).getString("backend"))
            assertTrue(snapshots().isEmpty())
        }
    }

    /**
     * 快照这一步的四种卡点要在结果里分得开。
     *
     * 兜底那条话术讲的是"这份库只存在于某个厂商"，可真正的原因也可能是文件太大、是指向别处的链接、
     * 或通道根本没回执。并成一句"读不到"，模型就只能照着最不像的那条解释给用户（同 #160 那一族）。
     */
    @Test
    fun snapshotFailureCarriesItsRealReasonIntoTheFallback() {
        BoundedRootCommandExecutor(
            AndroidAgentLogger,
            rootAvailable = { false },
            channel = ExitCodeChannel(21),
        ).use { executor ->
            val result = JSONObject(AgentPrivateDatabaseTools(context, executor).execute("search_clipboard_history", JSONObject())!!.content)
            assertEquals("CLIPBOARD_HISTORY_UNAVAILABLE", result.getString("code"))
            val reason = result.getString("source_read_reason")
            assertTrue("退出码 21 要说成本机没有这个文件：$reason", reason.contains("本机不存在"))
        }
        BoundedRootCommandExecutor(
            AndroidAgentLogger,
            rootAvailable = { false },
            channel = ExitCodeChannel(23),
        ).use { executor ->
            val reason = JSONObject(AgentPrivateDatabaseTools(context, executor).execute("search_clipboard_history", JSONObject())!!.content)
                .getString("source_read_reason")
            assertTrue("超过上限要说成太大，而不是文件不存在：$reason", reason.contains("MB 上限"))
        }
    }

    /** 厂商健康库里读不到的指标要按原因点名，不能让 summary 少个键就被读成"这位用户没有这项数据"。 */
    @Test
    fun healthSummaryNamesTheMetricsItCouldNotRead() {
        val file = File(context.cacheDir, "seed-health.db").also { it.delete() }
        SQLiteDatabase.openOrCreateDatabase(file, null).use { seed ->
            seed.execSQL("CREATE TABLE steps_record_table (end_time INTEGER, count INTEGER)")
            seed.execSQL("INSERT INTO steps_record_table VALUES (?, 1200)", arrayOf((System.currentTimeMillis() - 60_000).toString()))
            // 表在、列在、窗口内没有记录：这条属于"读到但没有"，不进 unreadable。
            seed.execSQL("CREATE TABLE sleep_session_record_table (start_time INTEGER, end_time INTEGER)")
            seed.execSQL("CREATE TABLE weight_record_table (time INTEGER, weight INTEGER)")
        }
        BoundedRootCommandExecutor(AndroidAgentLogger, rootAvailable = { false }, channel = SnapshotChannel(file)).use { executor ->
            val result = JSONObject(AgentPrivateDatabaseTools(context, executor).execute("get_health_summary", JSONObject())!!.content)
            val summary = result.getJSONObject("summary")
            assertEquals(1200, summary.getJSONObject("steps").getInt("count"))
            assertEquals("表读得到、窗口内没有记录要照 0 报出去", 0, summary.getJSONObject("sleep").getInt("sessions"))
            assertFalse("没有记录不等于读到了体重", summary.has("latest_weight_kg"))
            val unreadable = result.getJSONObject("metrics_unreadable")
            listOf("exercise", "heart_rate", "latest_oxygen_saturation").forEach {
                assertTrue("读不到的指标没被点名：$unreadable", unreadable.has(it))
            }
            assertTrue("点名了却没给解释", result.getString("metrics_unreadable_note").contains("没读到"))
            assertEquals(
                "列齐而窗口内没有记录的这条要走『没有记录』那张表：$result",
                "latest_weight_kg",
                result.getJSONArray("metrics_without_records").getString(0),
            )
            assertTrue(result.getString("metrics_without_records_note").contains("窗口内没有任何记录"))
        }
        file.delete()
    }

    private fun snapshots(): List<File> = context.cacheDir.listFiles().orEmpty().filter {
        it.name.startsWith("eta-private-data-")
    }

    /**
     * 走真正那条「特权通道把 alarms.db 拷成快照 → 只读打开」的路。
     *
     * 断言全部钉在只有 DB 支路才给得出的字段上（hour、query 命中的标签）：一旦快照没建起来、
     * 落到 dumpsys 兜底，count 会是 0，这条测试会当场响，而不是假绿。
     */
    @Test
    fun databaseAlarmsHonorTheFiltersAndOffsetTheSchemaAdvertises() {
        val source = seededAlarmDatabase()
        BoundedRootCommandExecutor(AndroidAgentLogger, rootAvailable = { false }, channel = SnapshotChannel(source)).use { executor ->
            val tool = AgentPrivateDatabaseTools(context, executor)
            val first = JSONObject(tool.execute("list_alarms", JSONObject().put("limit", 2))!!.content)
            assertEquals(2, first.getInt("count"))
            assertEquals(7, first.getJSONArray("items").getJSONObject(0).getInt("hour"))
            assertTrue("DB 支路也必须告诉模型后面还有", first.optBoolean("has_more"))
            assertEquals(2, first.getInt("next_offset"))

            val last = JSONObject(tool.execute("list_alarms", JSONObject().put("limit", 2).put("offset", 2))!!.content)
            assertEquals(2, last.getInt("count"))
            assertEquals(21, last.getJSONArray("items").getJSONObject(1).getInt("hour"))
            assertFalse("读完的最后一页不许留一个绕回去的游标", last.has("next_offset"))

            // enabled_only 从单条 selection 改成拼接后，这两条保证停用那条仍被默认挡在外面。
            assertEquals(4, JSONObject(tool.execute("list_alarms", JSONObject())!!.content).getInt("count"))
            val all = JSONObject(tool.execute("list_alarms", JSONObject().put("enabled_only", false))!!.content)
            assertEquals(5, all.getInt("count"))
            assertEquals(1, JSONObject(tool.execute("list_alarms", JSONObject().put("hour", 18))!!.content).getInt("count"))
            val wildcard = JSONObject(
                tool.execute(
                    "list_alarms",
                    JSONObject().put("query", "100%_").put("enabled_only", false),
                )!!.content,
            )
            assertEquals("LIKE 的通配符没被转义时，'100A' 那条会被当成命中", 1, wildcard.getInt("count"))
            assertEquals(18, wildcard.getJSONArray("items").getJSONObject(0).getInt("hour"))
            assertEquals(
                "INVALID_ARGUMENT",
                JSONObject(tool.execute("list_alarms", JSONObject().put("offset", -1))!!.content).getString("code"),
            )
        }
    }

    /** 真库里没有标签字段时，按关键词筛选要说"做不到"，不能回一个空列表冒充"没搜到"。 */
    @Test
    fun keywordFilterWithoutLabelColumnSaysUnsupportedInsteadOfEmpty() {
        val source = File(context.cacheDir, "seed-no-message.db").also { it.delete() }
        SQLiteDatabase.openOrCreateDatabase(source, null).use { seed ->
            seed.execSQL("CREATE TABLE alarms (_id INTEGER PRIMARY KEY, hour INTEGER, minutes INTEGER, enabled INTEGER, alarmtime INTEGER)")
            seed.execSQL("INSERT INTO alarms VALUES (1, 7, 30, 1, 1000)")
        }
        BoundedRootCommandExecutor(AndroidAgentLogger, rootAvailable = { false }, channel = SnapshotChannel(source)).use { executor ->
            val result = JSONObject(AgentPrivateDatabaseTools(context, executor).execute("list_alarms", JSONObject().put("query", "起床"))!!.content)
            assertFalse(result.optBoolean("ok"))
            assertEquals("CLOCK_FILTER_UNSUPPORTED", result.getString("code"))
            // 不带 query 时同一条路照常读得到，说明失败只属于这个筛选项。
            assertEquals(1, JSONObject(AgentPrivateDatabaseTools(context, executor).execute("list_alarms", JSONObject())!!.content).getInt("count"))
        }
        source.delete()
    }

    private fun seededAlarmDatabase(): File {
        val file = File(context.cacheDir, "seed-alarms.db").also { it.delete() }
        SQLiteDatabase.openOrCreateDatabase(file, null).use { seed ->
            seed.execSQL(
                "CREATE TABLE alarms (_id INTEGER PRIMARY KEY, hour INTEGER, minutes INTEGER, " +
                    "enabled INTEGER, alarmtime INTEGER, message TEXT)",
            )
            // 按 enabled DESC, alarmtime ASC 排：7:30、9:00、18:45、21:15，最后才是停用的那条。
            seed.execSQL("INSERT INTO alarms VALUES (1, 7, 30, 1, 1000, '起床')")
            seed.execSQL("INSERT INTO alarms VALUES (2, 9, 0, 1, 1001, '上班')")
            seed.execSQL("INSERT INTO alarms VALUES (3, 18, 45, 1, 1002, '健身 100%_')")
            seed.execSQL("INSERT INTO alarms VALUES (4, 21, 15, 1, 1004, 'Wake UP')")
            // 标签里带 100A：只有把关键词里的 % 和 _ 当成通配符时，它才会冒充 "100%_" 的命中。
            seed.execSQL("INSERT INTO alarms VALUES (5, 6, 0, 0, 1003, '100A')")
        }
        return file
    }

    /** 只按退出码回应快照命令：造得出"这台机器上没有这份文件""太大"这类具体卡点。 */
    private class ExitCodeChannel(private val code: Int) : PrivilegedCommandChannel {
        override val name = "synthetic-exit-code"

        override fun run(
            command: String,
            timeoutMillis: Long,
            maxOutputBytes: Int,
            input: ByteArray?,
        ): BoundedRootCommandExecutor.Result = BoundedRootCommandExecutor.Result(code, "", "", false, false)
    }

    /** 把真 SQLite 文件放到工具要读的那个快照路径上，剩下的逻辑一行都不换。 */
    private class SnapshotChannel(private val source: File) : PrivilegedCommandChannel {
        override val name = "synthetic-snapshot"

        override fun run(command: String, timeoutMillis: Long, maxOutputBytes: Int, input: ByteArray?): BoundedRootCommandExecutor.Result {
            val destination = SNAPSHOT_COPY.find(command)?.groupValues?.get(1)
                ?: return BoundedRootCommandExecutor.Result.failed("SYNTHETIC_NO_SNAPSHOT")
            source.copyTo(File(destination), overwrite = true)
            return BoundedRootCommandExecutor.Result(0, "", "", false, false)
        }

        private companion object {
            // createSnapshot 的固定串：第一条 `cp '<源>' '<快照>'` 拷的是主库，快照路径就是工具随后只读打开的那个文件。
            val SNAPSHOT_COPY = Regex("cp '[^']+' '([^']+)'")
        }
    }

    private inner class PartialSnapshotChannel(private val throws: Boolean) : PrivilegedCommandChannel {
        override val name = "synthetic-test"
        var createdFiles = 0
        var fallbackCalls = 0

        override fun run(command: String, timeoutMillis: Long, maxOutputBytes: Int, input: ByteArray?): BoundedRootCommandExecutor.Result {
            if (command.startsWith("dumpsys alarm")) {
                fallbackCalls++
                return BoundedRootCommandExecutor.Result(0, "", "", false, false)
            }
            val snapshot = snapshots().single { it.extension == "db" }
            listOf("", "-wal", "-shm", "-journal").forEach {
                File(snapshot.absolutePath + it).writeBytes(byteArrayOf(1, 2, 3))
                createdFiles++
            }
            if (throws) throw IOException("synthetic copy failure")
            return BoundedRootCommandExecutor.Result.failed("SYNTHETIC_COPY_FAILURE")
        }
    }
}
