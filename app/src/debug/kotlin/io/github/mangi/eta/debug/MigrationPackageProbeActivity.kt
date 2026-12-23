package io.github.mangi.eta.debug

import android.app.Activity
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import io.github.mangi.eta.data.datastore.SettingsDataStore
import io.github.mangi.eta.data.db.ConversationEntity
import io.github.mangi.eta.data.db.ConversationMessageEntity
import io.github.mangi.eta.data.db.ConversationPlanEntity
import io.github.mangi.eta.data.db.EtaDatabase
import io.github.mangi.eta.data.db.McpServerEntity
import io.github.mangi.eta.data.db.ScheduledTaskEntity
import io.github.mangi.eta.data.repository.McpSecretStore
import io.github.mangi.eta.data.repository.migration.EtaMigrationException
import io.github.mangi.eta.data.repository.migration.EtaMigrationRepository
import java.io.ByteArrayInputStream
import java.io.File
import kotlinx.coroutines.runBlocking

/**
 * 完整迁移包在真机上的闭环验收：只跑在自己这个包（`io.github.mangi.eta.dev`）里，
 * 前置条件是本包**没有任何对话**——有就整段拒绝，免得把谁的数据清了。
 *
 * 顺序刻意是先负路径再正路径：
 * 导出（带口令）→ 清空 → 不带口令导入必须被拒 → 错口令必须被拒（两次都要求数据原样）
 * → 正确口令导入 → 逐项读回对话、计划、定时任务、MCP 停用态、技能/知识文件、偏好设置。
 *
 * am start -n io.github.mangi.eta.dev/io.github.mangi.eta.debug.MigrationPackageProbeActivity
 */
class MigrationPackageProbeActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Thread {
            val marker = System.nanoTime().toString()
            val report = StringBuilder("marker=$marker status=running\n")
            val ok = runCatching { probe(report) }.fold(
                onSuccess = { it },
                onFailure = {
                    report.appendLine("crashed=${it.javaClass.simpleName} msg=${it.message}")
                    report.append(Log.getStackTraceString(it))
                    false
                },
            )
            report.insert(0, "marker=$marker outcome=completed ok=$ok\n")
            val file = File(filesDir, OUT_FILE)
            runCatching { file.writeText(report.toString()) }
            Log.i(TAG, "marker=$marker ok=$ok")
            finish()
        }.start()
    }

    private fun probe(report: StringBuilder): Boolean = runBlocking {
        val startedAt = SystemClock.elapsedRealtime()
        val app = applicationContext
        val database = EtaDatabase.get(app)
        fun line(text: String) {
            report.appendLine("t=${SystemClock.elapsedRealtime() - startedAt}ms $text")
        }
        val failures = mutableListOf<String>()
        fun check(label: String, actual: Any?, expected: Any?) {
            val pass = actual == expected
            if (!pass) failures += label
            line("check $label pass=$pass actual=$actual expected=$expected")
        }

        if (database.conversationDao().messages().isNotEmpty()) {
            line("ABORT 本包已有对话，拒绝写入/清空")
            return@runBlocking false
        }

        val conversation = ConversationEntity(
            id = "probe-conversation",
            title = "迁移探针会话",
            thinkingEnabled = false,
            createdAt = 1L,
            updatedAt = 2L,
        )
        database.conversationDao().replaceAll(
            conversations = listOf(conversation),
            messages = listOf(
                ConversationMessageEntity(
                    id = "probe-message",
                    conversationId = conversation.id,
                    sortIndex = 0,
                    type = "user",
                    content = "迁移探针消息",
                ),
            ),
            contextCheckpoints = emptyList(),
            state = null,
        )
        database.conversationPlanDao().upsert(
            ConversationPlanEntity("probe-conversation", "{\"steps\":[{\"title\":\"复跑\"}]}", 5L),
        )
        database.scheduledTaskDao().upsertTask(
            ScheduledTaskEntity(
                id = "probe-task",
                name = "迁移探针提醒",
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
                id = "probe-mcp",
                name = "迁移探针服务",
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
        // 第二台故意不给令牌：导入后它必须停用，第一台带着令牌则必须原样可用。
        database.mcpServerDao().insert(
            database.mcpServerDao().servers().single().copy(id = "probe-mcp-bare", name = "迁移探针无令牌"),
        )
        val mcpSecrets = McpSecretStore(app)
        mcpSecrets.setBearerToken("probe-mcp", "probe-token-123")
        File(app.filesDir, "skills/probe-skill").mkdirs()
        File(app.filesDir, "skills/probe-skill/SKILL.md").writeText("# probe skill")
        File(app.filesDir, "knowledge").mkdirs()
        File(app.filesDir, "knowledge/probe-knowledge.txt").writeText("迁移探针知识")
        SettingsDataStore.setMemoryEnabled(false)

        val packageFile = File(app.filesDir, "migration-probe.zip")
        val exported = packageFile.outputStream().buffered().use { output ->
            EtaMigrationRepository.export(app, output, passphrase = PASSPHRASE)
        }
        line(
            "export bytes=${packageFile.length()} hasSecrets=${exported.hasSecrets} " +
                "conversations=${exported.counts.conversations} tasks=${exported.counts.scheduledTasks} " +
                "plans=${exported.counts.plans} mcp=${exported.counts.mcpServers} " +
                "skills=${exported.counts.skills} files=${exported.counts.fileBytes}",
        )
        check("export.hasSecrets", exported.hasSecrets, true)
        check("export.conversations", exported.counts.conversations, 1)

        val manifest = packageFile.inputStream().buffered().use { EtaMigrationRepository.inspect(app, it) }
        check("manifest.format", manifest.format, "eta-migration")
        check("manifest.version", manifest.version, 1)

        database.conversationDao().replaceAll(emptyList(), emptyList(), emptyList(), null)
        database.scheduledTaskDao().allTasks().forEach { database.scheduledTaskDao().deleteTask(it.id) }
        database.mcpServerDao().deleteAll()
        File(app.filesDir, "skills").deleteRecursively()
        File(app.filesDir, "knowledge").deleteRecursively()
        SettingsDataStore.setMemoryEnabled(true)
        check("wipe.messages", database.conversationDao().messages().size, 0)
        check("wipe.memoryEnabled", SettingsDataStore.settings().memoryEnabled, true)

        suspend fun importWith(passphrase: String?): String = try {
            packageFile.inputStream().buffered().use {
                EtaMigrationRepository.import(app, it, passphrase)
            }
            "ok"
        } catch (failure: EtaMigrationException) {
            failure.code
        }

        check("import.missingPassphrase", importWith(null), "migration_passphrase_required")
        check("import.missingKeptData", database.conversationDao().messages().size, 0)
        check("import.wrongPassphrase", importWith("WrongPass9"), "wrong_passphrase")
        check("import.wrongKeptData", database.conversationDao().messages().size, 0)

        check("import.correctPassphrase", importWith(PASSPHRASE), "ok")
        check(
            "restore.message",
            database.conversationDao().messages().singleOrNull()?.content,
            "迁移探针消息",
        )
        check(
            "restore.plan",
            database.conversationPlanDao().byConversation("probe-conversation")?.planJson,
            "{\"steps\":[{\"title\":\"复跑\"}]}",
        )
        val task = database.scheduledTaskDao().allTasks().singleOrNull()
        check("restore.taskName", task?.name, "迁移探针提醒")
        check("restore.taskLastRunCleared", task?.lastRunAt, null)
        check("restore.taskRearmed", task?.nextRunAt != null, true)
        val restoredServers = database.mcpServerDao().servers().associateBy { it.id }
        // 带着令牌的那台要连带 Keystore 密文一起过到新机（口令区解密后重新加密写入）。
        check("restore.mcpToken", mcpSecrets.bearerToken("probe-mcp"), "probe-token-123")
        check("restore.mcpEnabled", restoredServers["probe-mcp"]?.enabled, true)
        // 包里没有令牌的那台必须停用，等用户补上再连。
        check("restore.mcpBareDisabled", restoredServers["probe-mcp-bare"]?.enabled, false)
        check(
            "restore.skillFile",
            File(app.filesDir, "skills/probe-skill/SKILL.md").takeIf { it.isFile }?.readText(),
            "# probe skill",
        )
        check(
            "restore.knowledgeFile",
            File(app.filesDir, "knowledge/probe-knowledge.txt").takeIf { it.isFile }?.readText(),
            "迁移探针知识",
        )
        check("restore.memoryEnabled", SettingsDataStore.settings().memoryEnabled, false)

        packageFile.delete()
        line("cleanup removed=${!packageFile.exists()}")
        line("failures=${failures.size} ${failures.joinToString(",")}")
        failures.isEmpty()
    }

    private companion object {
        const val TAG = "EtaMigrationProbe"
        const val OUT_FILE = "migration-probe.txt"
        const val PASSPHRASE = "ProbePass1"
    }
}
