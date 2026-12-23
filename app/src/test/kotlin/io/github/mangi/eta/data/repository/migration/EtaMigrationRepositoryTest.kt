package io.github.mangi.eta.data.repository.migration

import android.app.Application
import io.github.mangi.eta.data.datastore.SettingsDataStore
import io.github.mangi.eta.data.db.ConversationEntity
import io.github.mangi.eta.data.db.ConversationMessageEntity
import io.github.mangi.eta.data.db.ConversationPlanEntity
import io.github.mangi.eta.data.db.EtaDatabase
import io.github.mangi.eta.data.db.McpServerEntity
import io.github.mangi.eta.data.db.ScheduledTaskEntity
import io.github.mangi.eta.data.repository.AgentMemoryRepository
import io.github.mangi.eta.data.repository.ProviderRepository
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class EtaMigrationRepositoryTest {
    private val context = RuntimeEnvironment.getApplication()

    @Before
    fun setUp() {
        dropConscryptProvider()
        clearDatabase()
        SettingsDataStore.init(context)
        runBlocking {
            SettingsDataStore.setSelection(null, null)
            SettingsDataStore.setOfficialModelCatalogRevision(0)
        }
        ProviderRepository.init(context)
        AgentMemoryRepository.init(context)
    }

    @After
    fun tearDown() {
        clearDatabase()
    }

    private fun clearDatabase() {
        EtaDatabase.closeForTests()
        if (context.getDatabasePath("eta.db").exists()) check(context.deleteDatabase("eta.db"))
    }

    @Test
    fun exportsAndRestoresConversationsTasksPlansMcpAndFiles() = runBlocking {
        seedData()

        val output = ByteArrayOutputStream()
        val summary = EtaMigrationRepository.export(context, output, passphrase = null)
        assertEquals(1, summary.counts.conversations)
        assertEquals(1, summary.counts.scheduledTasks)
        assertEquals(1, summary.counts.plans)
        assertEquals(1, summary.counts.mcpServers)
        assertFalse(summary.hasSecrets)

        val packageBytes = output.toByteArray()
        val manifest = EtaMigrationRepository.inspect(context, ByteArrayInputStream(packageBytes))
        assertEquals(EtaMigrationFormat.FORMAT, manifest.format)
        assertEquals(EtaMigrationFormat.VERSION, manifest.version)
        assertEquals(1, manifest.counts.conversations)

        wipeData()

        val imported = EtaMigrationRepository.import(
            context,
            ByteArrayInputStream(packageBytes),
            passphrase = null,
        )
        assertEquals(1, imported.counts.conversations)

        val database = EtaDatabase.get(context)
        assertEquals(
            "迁移消息",
            database.conversationDao().messages().single().content,
        )
        val plan = requireNotNull(database.conversationPlanDao().byConversation("migration-conversation"))
        assertEquals("{\"steps\":[]}", plan.planJson)
        assertEquals(5L, plan.updatedAt)

        val task = database.scheduledTaskDao().allTasks().single()
        assertEquals("喝水提醒", task.name)
        assertEquals("migration-task", task.id)
        assertNull(task.lastRunAt)
        assertNull(task.lastStatus)

        // 包里没带 MCP 凭据，需要令牌的服务器导入后必须是停用态，等用户补上再连。
        val server = database.mcpServerDao().servers().single()
        assertEquals("migration-mcp", server.id)
        assertFalse(server.enabled)

        assertEquals("# demo skill", File(context.filesDir, "skills/demo/SKILL.md").readText())
        assertEquals("原始知识条目", File(context.filesDir, "knowledge/raw.txt").readText())
    }

    @Test
    fun importWithSecretsRejectsMissingOrWrongPassphraseBeforeTouchingData() = runBlocking {
        seedData()
        val output = ByteArrayOutputStream()
        val exported = EtaMigrationRepository.export(context, output, passphrase = "Passw0rd!")
        assertTrue(exported.hasSecrets)
        val packageBytes = output.toByteArray()

        assertEquals(
            "migration_passphrase_required",
            migrationFailureCode {
                EtaMigrationRepository.import(context, ByteArrayInputStream(packageBytes), passphrase = null)
            },
        )
        assertEquals(
            "wrong_passphrase",
            migrationFailureCode {
                EtaMigrationRepository.import(context, ByteArrayInputStream(packageBytes), passphrase = "WrongPass9")
            },
        )

        val database = EtaDatabase.get(context)
        assertEquals("迁移消息", database.conversationDao().messages().single().content)
        assertNotNull(database.conversationPlanDao().byConversation("migration-conversation"))
        assertTrue(File(context.filesDir, "skills/demo/SKILL.md").isFile)
    }

    @Test
    fun rejectsNewerVersionAndForeignPackages() = runBlocking {
        val newer = manifestPackage(version = 99, format = "eta-migration")
        assertEquals(
            "migration_package_newer",
            migrationFailureCode {
                EtaMigrationRepository.import(context, ByteArrayInputStream(newer), null)
            },
        )

        val foreign = manifestPackage(version = 1, format = "other-backup")
        assertEquals(
            "migration_package_unknown",
            migrationFailureCode {
                EtaMigrationRepository.import(context, ByteArrayInputStream(foreign), null)
            },
        )
    }

    private suspend fun migrationFailureCode(block: suspend () -> Unit): String {
        try {
            block()
        } catch (failure: EtaMigrationException) {
            return failure.code
        }
        throw AssertionError("Expected EtaMigrationException")
    }

    private suspend fun seedData() {
        val database = EtaDatabase.get(context)
        val conversation = ConversationEntity(
            id = "migration-conversation",
            title = "迁移会话",
            thinkingEnabled = false,
            createdAt = 1L,
            updatedAt = 2L,
        )
        database.conversationDao().replaceAll(
            conversations = listOf(conversation),
            messages = listOf(
                ConversationMessageEntity(
                    id = "migration-message",
                    conversationId = conversation.id,
                    sortIndex = 0,
                    type = "user",
                    content = "迁移消息",
                ),
            ),
            contextCheckpoints = emptyList(),
            state = null,
        )
        database.conversationPlanDao().upsert(
            ConversationPlanEntity("migration-conversation", "{\"steps\":[]}", 5L),
        )
        database.scheduledTaskDao().upsertTask(
            ScheduledTaskEntity(
                id = "migration-task",
                name = "喝水提醒",
                prompt = "提醒我喝水",
                enabled = true,
                triggerKind = "daily",
                scheduleJson = "{\"kind\":\"daily\",\"hour\":9,\"minute\":0}",
                misfirePolicy = "run_once_within_window",
                misfireWindowMinutes = 180,
                quietHoursJson = "{\"enabled\":false,\"startHour\":23,\"startMinute\":0,\"endHour\":7,\"endMinute\":30}",
                deliveryMode = "always",
                showRunningNotification = false,
                sessionMode = "isolated",
                dedicatedConversationKey = null,
                modelId = null,
                reasoningEffort = null,
                capabilitiesJson = "{\"browserTools\":true,\"deviceReadTools\":true," +
                    "\"deviceActionTools\":false,\"terminalTools\":true,\"mcpTools\":true,\"guiTools\":false}",
                timeoutSeconds = 300,
                memo = "",
                memoUpdatedAt = 0L,
                nextRunAt = 123L,
                lastRunAt = 99L,
                lastStatus = "delivered",
                lastSummary = "",
                consecutiveFailures = 0,
                autoDisabledReason = null,
                createdAt = 10L,
                updatedAt = 11L,
            ),
        )
        database.mcpServerDao().insert(
            McpServerEntity(
                id = "migration-mcp",
                name = "带令牌的服务",
                url = "https://example.com/mcp",
                transport = "http",
                command = "",
                processHost = "native",
                enabled = true,
                protocolMode = "auto",
                authorizationType = "bearer",
                customHeaderNamesJson = "[]",
                urlKeyParam = "",
                toolsJson = "[]",
                enabledToolNamesJson = "[]",
                createdAt = 20L,
                sortOrder = 0,
                lastRefreshedAt = null,
                lastProtocolVersion = null,
                toolsExpireAt = null,
            ),
        )
        File(context.filesDir, "skills/demo").mkdirs()
        File(context.filesDir, "skills/demo/SKILL.md").writeText("# demo skill")
        File(context.filesDir, "knowledge").mkdirs()
        File(context.filesDir, "knowledge/raw.txt").writeText("原始知识条目")
    }

    private suspend fun wipeData() {
        val database = EtaDatabase.get(context)
        database.conversationDao().replaceAll(
            conversations = emptyList(),
            messages = emptyList(),
            contextCheckpoints = emptyList(),
            state = null,
        )
        database.scheduledTaskDao().allTasks().forEach { database.scheduledTaskDao().deleteTask(it.id) }
        database.mcpServerDao().deleteAll()
        File(context.filesDir, "skills").deleteRecursively()
        File(context.filesDir, "knowledge").deleteRecursively()
        assertFalse(File(context.filesDir, "skills/demo/SKILL.md").exists())
    }

    private fun manifestPackage(version: Int, format: String): ByteArray {
        val manifest = """
            {"format":"$format","version":$version,"exportedAt":0,"appVersion":"test",
             "sourceFilesDir":"/tmp","hasSecrets":false,"counts":{}}
        """.trimIndent()
        val output = ByteArrayOutputStream()
        EtaMigrationArchive.Writer(output).use { writer ->
            writer.putBytes(EtaMigrationFormat.MANIFEST_ENTRY, manifest.toByteArray())
        }
        return output.toByteArray()
    }
}
