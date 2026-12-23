package io.github.mangi.eta.agent.mcp

import android.app.Application
import android.content.Context
import io.github.mangi.eta.data.db.EtaDatabase
import io.github.mangi.eta.data.model.McpProtocolMode
import io.github.mangi.eta.data.model.McpServerSetting
import io.github.mangi.eta.data.model.McpToolDefinition
import io.github.mangi.eta.data.repository.McpServerRepository
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * 刷新目录失败不等于这台服务器没有工具：上次同步下来的目录本轮照常可用，
 * 失败原因写回设置页那一行。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class McpRunSnapshotFallbackTest {
    private lateinit var context: Context

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        clearDatabase()
        McpServerRepository.init(context)
        // Robolectric 的 eta.db 文件删不掉（deleteDatabase 返回 false），同一类里换着用例跑时
        // 库里的服务器会留下来；用仓库接口清空才是确定性的隔离。
        runBlocking {
            McpServerRepository.servers().forEach { McpServerRepository.delete(it.id) }
        }
    }

    @org.junit.After
    fun tearDown() {
        clearDatabase()
    }

    private fun clearDatabase() {
        EtaDatabase.closeForTests()
        if (context.getDatabasePath("eta.db").exists()) check(context.deleteDatabase("eta.db"))
    }

    @Test
    fun anUnreachableServerKeepsTheToolsItSyncedLastTime() = runBlocking {
        val serverId = addExpiredServer("cached", tools = listOf("alpha", "beta"))

        val snapshot = McpRunSnapshot.load(discover = { _, _, _, _ -> throw IOException("后台不可达") })

        assertEquals(listOf("alpha", "beta"), snapshot.tools.map { it.definition.name })
        assertNotNull(snapshot.resolve(McpRunSnapshot.modelToolName(serverId, "alpha")))
        val stored = requireNotNull(McpServerRepository.serverById(serverId))
        assertEquals("后台不可达", stored.lastSyncError)
        assertNotNull(stored.lastSyncErrorAt)
        assertEquals(2, stored.tools.size)
    }

    @Test
    fun aServerThatNeverSyncedIsSkippedButTheReasonIsRecorded() = runBlocking {
        val added = McpServerRepository.add(httpServer("fresh"), bearerToken = "")

        val snapshot = McpRunSnapshot.load(discover = { _, _, _, _ -> throw IOException("后台不可达") })

        assertEquals(0, snapshot.tools.size)
        assertEquals(
            "后台不可达",
            requireNotNull(McpServerRepository.serverById(added.id)).lastSyncError,
        )
    }

    @Test
    fun aSuccessfulRefreshClearsTheRecordedFailure() = runBlocking {
        val serverId = addExpiredServer("recovered", tools = listOf("alpha"))
        McpServerRepository.recordSyncFailure(serverId, "旧的失败")
        assertNotNull(requireNotNull(McpServerRepository.serverById(serverId)).lastSyncError)

        val snapshot = McpRunSnapshot.load(discover = { server, _, _, _ ->
            server.copy(
                tools = listOf(tool("gamma")),
                enabledToolNames = setOf("gamma"),
                toolsExpireAt = Long.MAX_VALUE,
                lastRefreshedAt = 2L,
                lastSyncError = null,
                lastSyncErrorAt = null,
            )
        })

        assertEquals(listOf("gamma"), snapshot.tools.map { it.definition.name })
        val stored = requireNotNull(McpServerRepository.serverById(serverId))
        assertNull(stored.lastSyncError)
        assertNull(stored.lastSyncErrorAt)
    }

    @Test
    fun usageNotesCoverOnlyServersWhoseToolsAreAvailable() = runBlocking {
        val documented = addExpiredServer("documented", tools = listOf("alpha"))
        McpServerRepository.update(
            requireNotNull(McpServerRepository.serverById(documented)).copy(
                serverInstructions = "先用 alpha 检索，再读取具体条目。",
            ),
        )
        addExpiredServer("undocumented", tools = listOf("beta"))

        val snapshot = McpRunSnapshot.load(discover = { server, _, _, _ ->
            server.copy(toolsExpireAt = Long.MAX_VALUE, lastRefreshedAt = 2L)
        })

        assertEquals(
            listOf(McpServerUsageNote("documented", "先用 alpha 检索，再读取具体条目。")),
            snapshot.usageNotes,
        )
    }

    @Test
    fun everyCachedToolIsKeptWithoutAPerRoundCap() = runBlocking {
        addExpiredServer("big", (1..70).map { "tool$it" })
        addExpiredServer("small", listOf("whoami"))

        val snapshot = McpRunSnapshot.load(discover = { _, _, _, _ -> throw IOException("后台不可达") })

        // 早先 64 条上限会让后面的服务器整台消失；现在快照里有几个工具就留几个。
        assertEquals(71, snapshot.tools.size)
        assertTrue(snapshot.tools.any { it.server.name == "small" && it.definition.name == "whoami" })
        assertTrue(snapshot.idleServers.isEmpty())
    }

    @Test
    fun aHundredPlusToolsServerKeepsEveryTool() = runBlocking {
        val names = (1..136).map { "gitee_tool_$it" }
        addExpiredServer("gitee", names)

        val snapshot = McpRunSnapshot.load(discover = { _, _, _, _ -> throw IOException("后台不可达") })

        assertEquals(136, snapshot.tools.size)
        assertEquals(names.toSet(), snapshot.tools.mapTo(mutableSetOf()) { it.definition.name })
    }

    @Test
    fun aLargeCatalogIsModelVisibleThroughTheDirectoryAndUsageNote() = runBlocking {
        addExpiredServer("gitee", (1..136).map { "gitee_tool_$it" })

        val snapshot = McpRunSnapshot.load(discover = { _, _, _, _ -> throw IOException("后台不可达") })
        val catalog = org.json.JSONArray().also(snapshot::appendModelTools)
        val catalogNames = (0 until catalog.length()).map { index ->
            catalog.getJSONObject(index).getJSONObject("function").getString("name")
        }

        assertEquals(
            setOf(McpRunSnapshot.DIRECTORY_LIST_TOOL, McpRunSnapshot.DIRECTORY_CALL_TOOL),
            catalogNames.toSet(),
        )
        assertTrue(snapshot.tools.none { it.modelName in catalogNames })
        val note = requireNotNull(snapshot.usageNotes.firstOrNull { it.serverName == "gitee" })
        assertTrue(note.instructions.contains("mcp_tools"))
        val hint = requireNotNull(snapshot.unavailableToolHint(snapshot.tools.first().modelName))
        assertTrue(hint.contains("mcp_call"))
    }

    @Test
    fun aServerThatNeverSyncedIsReportedAsIdle() = runBlocking {
        McpServerRepository.add(httpServer("never"), bearerToken = "")

        val snapshot = McpRunSnapshot.load(discover = { _, _, _, _ -> throw IOException("后台不可达") })

        assertEquals(listOf("never"), snapshot.idleServers)
        val hint = requireNotNull(snapshot.unavailableToolHint("mcp_never_whoami_0badf00d"))
        assertTrue(hint.contains("never"))
    }

    @Test
    fun timedOutDiscoveryInterruptsItsWorkerAndKeepsTheRunFallback() = runBlocking {
        addExpiredServer("interrupt", tools = emptyList())
        val started = CountDownLatch(1)
        val interrupted = CountDownLatch(1)

        val snapshot = McpRunSnapshot.load(waitForRefresh = false, discover = { server, _, _, _ ->
            started.countDown()
            try {
                while (true) Thread.sleep(10_000)
            } catch (failure: InterruptedException) {
                interrupted.countDown()
                throw failure
            }
            @Suppress("UNREACHABLE_CODE")
            server
        })

        assertTrue("discovery did not start", started.await(1, TimeUnit.SECONDS))
        assertEquals(listOf("interrupt"), snapshot.idleServers)
        assertTrue("timed out worker was not interrupted", interrupted.await(1, TimeUnit.SECONDS))
    }

    @Test
    fun expiredServersAreDiscoveredInParallelInsteadOfOneByOne() = runBlocking {
        addExpiredServer("one", listOf("alpha"))
        addExpiredServer("two", listOf("beta"))
        val active = AtomicInteger()
        val peak = AtomicInteger()

        val snapshot = McpRunSnapshot.load(discover = { server, _, _, _ ->
            val running = active.incrementAndGet()
            peak.updateAndGet { previous -> maxOf(previous, running) }
            try {
                Thread.sleep(120)
            } finally {
                active.decrementAndGet()
            }
            server.copy(
                tools = listOf(tool("gamma")),
                enabledToolNames = setOf("gamma"),
                toolsExpireAt = Long.MAX_VALUE,
                lastRefreshedAt = 2L,
            )
        })

        assertEquals(2, snapshot.tools.size)
        assertTrue("并发峰值=$peak", peak.get() >= 2)
    }

    private suspend fun addExpiredServer(name: String, tools: List<String>): String {
        val added = McpServerRepository.add(httpServer(name), bearerToken = "")
        McpServerRepository.update(
            added.copy(
                tools = tools.map(::tool),
                enabledToolNames = tools.toSet(),
                // 已经过期的目录会让下一轮重新连一次服务器。
                lastProtocolVersion = McpProtocolMode.LATEST,
                toolsExpireAt = 0L,
                lastRefreshedAt = 1L,
            ),
        )
        return added.id
    }

    private fun httpServer(name: String) = McpServerSetting(
        id = "server-$name",
        name = name,
        url = "http://127.0.0.1:8787/mcp",
    )

    private fun tool(name: String) = McpToolDefinition(name = name, inputSchemaJson = "{}")
}
