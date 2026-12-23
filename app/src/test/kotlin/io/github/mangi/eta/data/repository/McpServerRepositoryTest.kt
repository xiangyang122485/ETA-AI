package io.github.mangi.eta.data.repository

import android.app.Application
import android.content.Context
import io.github.mangi.eta.data.db.EtaDatabase
import io.github.mangi.eta.data.db.toDomain
import io.github.mangi.eta.data.db.toEntity
import io.github.mangi.eta.data.model.McpAuthorizationType
import io.github.mangi.eta.data.model.McpProcessHost
import io.github.mangi.eta.data.model.McpProtocolMode
import io.github.mangi.eta.data.model.McpServerSetting
import io.github.mangi.eta.data.model.McpToolDefinition
import io.github.mangi.eta.data.model.McpTransportKind
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * stdio 服务器换了连接方式以后，缓存的工具目录不能再当成当前目录用。
 *
 * 工具目录只在连接成功时刷新；连接方式一改，旧目录描述的就是另一台服务器。
 * 环境变量与凭据的读写要过 Android 密钥库，本机测试环境里没有那把钥匙，
 * 那两件事只能在真机上核对。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class McpServerRepositoryTest {
    private lateinit var context: Context

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        clearDatabase()
        McpServerRepository.init(context)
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
    fun keepingTheConnectionKeepsTheCachedCatalog() {
        runBlocking {
            val added = McpServerRepository.add(stdioServer("catalog-kept"), bearerToken = "")
            val cached = cacheOf(added)
            McpServerRepository.update(cached)

            val stored = requireNotNull(McpServerRepository.serverById(added.id))
            assertEquals(McpProtocolMode.LEGACY, stored.lastProtocolVersion)
            assertEquals(cached.toolsExpireAt, stored.toolsExpireAt)
        }
    }

    @Test
    fun editingTheLaunchCommandInvalidatesTheCachedCatalog() {
        runBlocking {
            val added = McpServerRepository.add(stdioServer("catalog-command"), bearerToken = "")
            val cached = cacheOf(added)
            McpServerRepository.update(cached)

            McpServerRepository.update(
                requireNotNull(McpServerRepository.serverById(added.id)).copy(command = "python3 -m demo_two"),
            )

            val stored = requireNotNull(McpServerRepository.serverById(added.id))
            assertEquals("python3 -m demo_two", stored.command)
            assertNull(stored.lastProtocolVersion)
            assertNull(stored.toolsExpireAt)
            assertEquals(cached.tools, stored.tools)
        }
    }

    @Test
    fun switchingTransportToHttpInvalidatesTheCachedCatalog() {
        runBlocking {
            val added = McpServerRepository.add(stdioServer("catalog-switch"), bearerToken = "")
            McpServerRepository.update(cacheOf(added))

            McpServerRepository.update(
                requireNotNull(McpServerRepository.serverById(added.id)).copy(
                    transport = McpTransportKind.HTTP,
                    command = "",
                    url = "https://example.com/mcp",
                    authorizationType = McpAuthorizationType.BEARER,
                ),
            )

            val stored = requireNotNull(McpServerRepository.serverById(added.id))
            assertEquals(McpTransportKind.HTTP, stored.transport)
            assertNull(stored.lastProtocolVersion)
            assertNull(stored.toolsExpireAt)
        }
    }

    /**
     * 同一条命令行在两个运行环境里指向的不是同一个可执行文件，所以换宿主等于换服务器：
     * 旧环境采回来的目录不能再当成当前目录。
     */
    @Test
    fun switchingProcessHostInvalidatesTheCachedCatalog() {
        runBlocking {
            val added = McpServerRepository.add(stdioServer("catalog-host"), bearerToken = "")
            McpServerRepository.update(cacheOf(added))

            McpServerRepository.update(
                requireNotNull(McpServerRepository.serverById(added.id)).copy(processHost = McpProcessHost.LINUX),
            )

            val stored = requireNotNull(McpServerRepository.serverById(added.id))
            assertEquals(McpProcessHost.LINUX, stored.processHost)
            assertNull(stored.lastProtocolVersion)
            assertNull(stored.toolsExpireAt)
        }
    }

    /**
     * 内置服务器（Outlook / Graph）没有可连的远程端点；读回时若被压成 http，
     * 运行时就会去连 SSE，报「SSE 端点没有返回事件流」。
     */
    @Test
    fun builtinTransportSurvivesDatabaseRoundTrip() {
        runBlocking {
            val added = McpServerRepository.add(
                McpServerSetting(
                    id = "",
                    name = "builtin-roundtrip",
                    url = "https://graph.microsoft.com/v1.0",
                    transport = McpTransportKind.BUILTIN,
                    protocolMode = McpProtocolMode.LEGACY,
                    authorizationType = McpAuthorizationType.NONE,
                ),
                bearerToken = "",
            )

            val stored = requireNotNull(McpServerRepository.serverById(added.id))
            assertEquals(McpTransportKind.BUILTIN, stored.transport)
        }
    }

    /** 旧版本曾把 Outlook 存成 http；Graph 根地址读回时按内置处理，避免再去连 SSE。 */
    @Test
    fun legacyGraphEndpointReadsBackAsBuiltin() {
        runBlocking {
            val added = McpServerRepository.add(
                McpServerSetting(
                    id = "",
                    name = "legacy-outlook",
                    url = "https://graph.microsoft.com/v1.0",
                    transport = McpTransportKind.HTTP,
                    protocolMode = McpProtocolMode.LEGACY,
                    authorizationType = McpAuthorizationType.NONE,
                ),
                bearerToken = "",
            )

            val stored = requireNotNull(McpServerRepository.serverById(added.id))
            assertEquals(McpTransportKind.BUILTIN, stored.transport)
        }
    }

    @Test
    fun enablingOrDisablingAToolKeepsTheCachedCatalog() {
        runBlocking {
            val added = McpServerRepository.add(stdioServer("catalog-tools"), bearerToken = "")
            val cached = cacheOf(added).copy(enabledToolNames = emptySet())
            McpServerRepository.update(cached)

            McpServerRepository.setToolEnabled(added.id, "read_calendar", enabled = true)

            val stored = requireNotNull(McpServerRepository.serverById(added.id))
            assertEquals(setOf("read_calendar"), stored.enabledToolNames)
            assertEquals(McpProtocolMode.LEGACY, stored.lastProtocolVersion)
            assertEquals(cached.toolsExpireAt, stored.toolsExpireAt)
        }
    }

    private fun cacheOf(server: McpServerSetting): McpServerSetting = server.copy(
        tools = listOf(McpToolDefinition(name = "read_calendar", inputSchemaJson = """{"type":"object"}""")),
        enabledToolNames = setOf("read_calendar"),
        lastProtocolVersion = McpProtocolMode.LEGACY,
        toolsExpireAt = System.currentTimeMillis() + TimeUnit.MINUTES.toMillis(10),
    )

    @Test
    fun discoveryResultDoesNotOverwriteConcurrentEdits() {
        runBlocking {
            val added = McpServerRepository.add(stdioServer("catalog-concurrent"), bearerToken = "")
            // 发现是在联网前拍的配置快照上算出来的；等待期间用户改了名字和命令。
            val staleSnapshot = cacheOf(added).copy(name = "发现时的旧名字", command = "python3 -m demo_two")
            McpServerRepository.update(
                requireNotNull(McpServerRepository.serverById(added.id)).copy(
                    name = "用户改的名字",
                    command = "python3 -m demo_two",
                ),
            )

            McpServerRepository.updateDiscovery(staleSnapshot)

            val stored = requireNotNull(McpServerRepository.serverById(added.id))
            assertEquals("用户改的名字", stored.name)
            assertEquals("python3 -m demo_two", stored.command)
            assertEquals(staleSnapshot.tools, stored.tools)
            assertEquals(McpProtocolMode.LEGACY, stored.lastProtocolVersion)
            assertEquals(staleSnapshot.toolsExpireAt, stored.toolsExpireAt)
        }
    }

    @Test
    fun urlKeyParameterNameIsKeptWhileTheValueStaysOutOfReach() {
        // 数据库里只存参数名；密钥本身由 Keystore 密文承载，地址保持干净。
        val setting = stdioServer("url-key-shape").copy(
            transport = McpTransportKind.HTTP,
            command = "",
            url = "https://mcp.amap.com/mcp",
            authorizationType = McpAuthorizationType.URL_KEY,
            urlKeyParam = "key",
        )
        val entity = setting.toEntity()
        assertEquals("key", entity.urlKeyParam)
        assertEquals("https://mcp.amap.com/mcp", entity.url)
        assertEquals("key", entity.toDomain().urlKeyParam)
        assertEquals(McpAuthorizationType.URL_KEY, entity.toDomain().authorizationType)
    }

    @Test
    fun legacyUrlKeyAddressesAreSanitizedBeforeStorage() {
        val legacy = stdioServer("url-key-legacy").copy(
            transport = McpTransportKind.HTTP,
            command = "",
            url = "https://mcp.amap.com/mcp?key=plain&lang=zh",
            authorizationType = McpAuthorizationType.URL_KEY,
            urlKeyParam = "key",
        )
        assertEquals(
            "https://mcp.amap.com/mcp?lang=zh",
            legacy.withSanitizedUrlKey().url,
        )
        // 地址本就没有该参数时原样返回，别让 OkHttp 的正常化改写地址。
        val clean = legacy.copy(url = "https://mcp.amap.com/mcp")
        assertEquals(clean.url, clean.withSanitizedUrlKey().url)
        // 其他鉴权档不动地址。
        val bearer = legacy.copy(authorizationType = McpAuthorizationType.BEARER)
        assertEquals(bearer.url, bearer.withSanitizedUrlKey().url)
    }

    @Test(expected = IllegalArgumentException::class)
    fun urlKeyEntryWithoutAValueIsRejectedBeforeAnythingIsWritten() {
        runBlocking {
            McpServerRepository.add(
                stdioServer("url-key-missing-value").copy(
                    transport = McpTransportKind.HTTP,
                    command = "",
                    url = "https://mcp.amap.com/mcp",
                    authorizationType = McpAuthorizationType.URL_KEY,
                    urlKeyParam = "key",
                ),
                bearerToken = "",
            )
        }
    }

    @Test(expected = IllegalArgumentException::class)
    fun switchingToUrlKeyWithoutANewValueIsRejected() {
        runBlocking {
            val added = McpServerRepository.add(stdioServer("url-key-switch"), bearerToken = "")
            McpServerRepository.update(
                requireNotNull(McpServerRepository.serverById(added.id)).copy(
                    transport = McpTransportKind.HTTP,
                    command = "",
                    url = "https://mcp.amap.com/mcp",
                    authorizationType = McpAuthorizationType.URL_KEY,
                    urlKeyParam = "key",
                ),
            )
        }
    }

    @Test(expected = IllegalArgumentException::class)
    fun urlKeyValueCannotBeSlippedIntoAnotherAuthorizationMode() {
        runBlocking {
            val added = McpServerRepository.add(stdioServer("url-key-wrong-mode"), bearerToken = "")
            McpServerRepository.update(
                requireNotNull(McpServerRepository.serverById(added.id)).copy(urlKeyParam = "key"),
                urlKey = "secret",
            )
        }
    }

    @Test(expected = IllegalArgumentException::class)
    fun addingTheSameConnectorTwiceIsRejected() {
        runBlocking {
            McpServerRepository.add(stdioServer("duplicate-one").copy(name = "Demo"), bearerToken = "")
            McpServerRepository.add(stdioServer("duplicate-two").copy(name = "Demo"), bearerToken = "")
        }
    }

    @Test
    fun theSameCommandUnderAnotherNameIsAllowed() {
        // 第二个账号靠改名区分；同名同命令才是误加的重复条目。
        runBlocking {
            McpServerRepository.add(stdioServer("named-one"), bearerToken = "")
            val second = McpServerRepository.add(
                stdioServer("named-two").copy(name = "Demo 第二账号"),
                bearerToken = "",
            )
            assertEquals("Demo 第二账号", second.name)
            assertEquals("Demo 第二账号", McpServerRepository.serverById(second.id)?.name)
        }
    }

    private fun stdioServer(id: String): McpServerSetting = McpServerSetting(
        id = id,
        // 用 id 当名字：测试库在方法之间不一定清空，同名会被重复检查挡住。
        name = id,
        url = "",
        transport = McpTransportKind.STDIO,
        command = "python3 -m demo_one",
        protocolMode = McpProtocolMode.AUTO,
        authorizationType = McpAuthorizationType.NONE,
    )
}
