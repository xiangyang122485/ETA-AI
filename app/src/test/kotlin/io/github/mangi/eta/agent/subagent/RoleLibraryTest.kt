package io.github.mangi.eta.agent.subagent

import android.app.Application
import io.github.mangi.eta.agent.scheduler.ScheduledTaskRunContext
import io.github.mangi.eta.data.model.ScheduledTaskCapabilities
import io.github.mangi.eta.data.model.ScheduledTaskDeliveryMode
import io.github.mangi.eta.data.model.ScheduledTaskSessionMode
import io.github.mangi.eta.data.model.ScheduledTaskTriggerSource
import java.nio.file.Files
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class RoleLibraryTest {
    private fun tempDir(): java.io.File =
        Files.createTempDirectory("eta-role-library-test").toFile()

    @Test
    fun roleFrontmatterPopulatesDisplayFields() {
        val dir = tempDir()
        try {
            val file = java.io.File(dir, "engineering-code-reviewer.md")
            file.writeText(
                """
                ---
                name: engineering-code-reviewer
                roleName: "代码审查员"
                group: "工程部"
                emoji: "👀"
                source: "翻译"
                description: "专业代码审查专家"
                ---

                你是代码审查员，请给出可操作的修改建议。
                """.trimIndent(),
                Charsets.UTF_8,
            )
            val profile = requireNotNull(SubagentProfileCatalog.parseProfileFile(file))
            assertEquals("engineering-code-reviewer", profile.name)
            assertEquals("代码审查员", profile.roleName)
            assertEquals("工程部", profile.group)
            assertEquals("👀", profile.emoji)
            assertEquals("代码审查员", profile.displayName)
            assertTrue(profile.matchesQuery("审查"))
            assertTrue(profile.matchesQuery("工程"))
            assertTrue(profile.matchesQuery("code-reviewer"))
            assertFalse(profile.matchesQuery("法务"))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun deletedRoleIsRecordedSoSeedingWillNotRestoreIt() {
        val dir = tempDir()
        try {
            val file = java.io.File(dir, "role-to-delete.md")
            file.writeText(
                """
                ---
                name: role-to-delete
                roleName: "临时角色"
                group: "测试部"
                description: "删除标记测试"
                ---

                正文
                """.trimIndent(),
                Charsets.UTF_8,
            )
            assertTrue(SubagentProfileCatalog.deleteCustomProfile("role-to-delete", dir))
            assertEquals(setOf("role-to-delete"), RoleLibraryStore.load(dir))
            // 重复删除不重复记录；未知 id 也能安全合并。
            RoleLibraryStore.recordDeleted(dir, "role-to-delete")
            RoleLibraryStore.recordDeleted(dir, "another-role")
            assertEquals(setOf("another-role", "role-to-delete"), RoleLibraryStore.load(dir))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun toolSchemaAggregatesLibraryRolesInsteadOfListingAll() {
        val libraryRoles = listOf(
            sampleLibraryProfile("engineering-code-reviewer", "代码审查员", "工程部"),
            sampleLibraryProfile("engineering-backend-architect", "后端架构师", "工程部"),
            sampleLibraryProfile("legal-contract-reviewer", "合同审查员", "法务部"),
        )
        val schema = AgentSubagentToolCatalog.schema(
            SubagentProfile.BUILTIN_PROFILES + libraryRoles,
        ).toString()
        assertTrue(schema.contains("Role library (3 expert roles"))
        assertTrue(schema.contains("工程部 2"))
        assertTrue(schema.contains("法务部 1"))
        // 单个角色名不能逐条写进工具描述，否则 328 条会把每次请求都撑大。
        assertFalse(schema.contains("engineering-code-reviewer"))
        assertTrue(schema.contains("subagent_profile"))
        assertTrue(schema.contains("explore"))
    }

    @Test
    fun scheduledRunContextCarriesRoleId() {
        val context = ScheduledTaskRunContext(
            taskId = "task-1",
            taskName = "早报",
            runId = "run-1",
            triggerSource = ScheduledTaskTriggerSource.SCHEDULE,
            deliveryMode = ScheduledTaskDeliveryMode.ALWAYS,
            sessionMode = ScheduledTaskSessionMode.ISOLATED,
            capabilities = ScheduledTaskCapabilities(),
            memo = "",
            scheduledForAt = null,
            startedAt = 1_000L,
            roleId = "engineering-code-reviewer",
        )
        val decoded = ScheduledTaskRunContext.fromAdapterPayload(context.toAdapterPayload())
        assertEquals("engineering-code-reviewer", decoded?.roleId)
        val withoutRole = context.copy(roleId = null)
        assertNull(ScheduledTaskRunContext.fromAdapterPayload(withoutRole.toAdapterPayload())?.roleId)
    }

    @Test
    fun seederFillsMissingRolesButNeverOverwritesExistingFiles() = runBlocking {
        val context = RuntimeEnvironment.getApplication() as Application
        val dir = tempDir()
        try {
            val sentinel = java.io.File(dir, "chief-executive-officer.md")
            // 目录不存在时先建，验证种子不会覆盖用户已编辑的同名文件。
            dir.mkdirs()
            sentinel.writeText("用户自己改过的内容", Charsets.UTF_8)
            assertNotNull(RoleLibraryCatalog.find(context, "chief-executive-officer"))

            // 取证：逐项确认清单与角色正文都能从 assets 读到，否则补种数量对不上时无法判断是哪一环。
            val manifestRaw = context.assets.open("agents/manifest.json")
                .bufferedReader(Charsets.UTF_8).use { it.readText() }
            assertTrue(manifestRaw.contains("\"roles\""))
            val roleRaw = context.assets.open("agents/chief-financial-officer.md")
                .use { it.readBytes() }
            assertTrue(roleRaw.isNotEmpty())

            assertTrue(RoleLibrarySeeder.seedForTest(context, dir))

            assertEquals("用户自己改过的内容", sentinel.readText(Charsets.UTF_8))
            val seeded = dir.listFiles().orEmpty().filter { it.name.endsWith(".md") }
            assertEquals(RoleLibraryCatalog.entries(context).size, seeded.size)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun editingLibraryRoleKeepsDepartmentMetadata() {
        val dir = tempDir()
        try {
            val file = java.io.File(dir, "engineering-code-reviewer.md")
            file.writeText(
                """
                ---
                name: engineering-code-reviewer
                roleName: "代码审查员"
                group: "工程部"
                emoji: "👀"
                description: "专业代码审查专家"
                ---

                你是代码审查员，请给出可操作的修改建议。
                """.trimIndent(),
                Charsets.UTF_8,
            )
            val parsed = requireNotNull(SubagentProfileCatalog.parseProfileFile(file))
            val saved = SubagentProfileCatalog.saveCustomProfile(
                name = parsed.name,
                description = "新的简介",
                prompt = "新的指令",
                whenToUse = parsed.whenToUse,
                tools = listOf("read_file"),
                disallowedTools = listOf("terminal"),
                roleName = parsed.roleName,
                group = parsed.group,
                emoji = parsed.emoji,
                agentsDir = dir,
            )
            // 编辑只改配置：部门、中文名、emoji 原样回写，否则条目会从智能体商店分组里消失。
            assertEquals("工程部", saved.group)
            assertEquals("代码审查员", saved.roleName)
            assertEquals("👀", saved.emoji)
            assertEquals(setOf("read_file"), saved.explicitTools)
            assertEquals(setOf("terminal"), saved.disallowedTools)
            assertEquals("新的简介", saved.summary)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun roleConfigRoundTripsThroughFrontmatter() {
        val dir = tempDir()
        try {
            SubagentProfileCatalog.saveCustomProfile(
                name = "bound-role",
                description = "绑定配置测试",
                prompt = "按绑定配置工作。",
                roleName = "绑定角色",
                group = "测试部",
                modelId = "model-db-id",
                skillIds = listOf("skill-a", "skill-b"),
                mcpServers = listOf("github"),
                disabledCapabilities = listOf("terminal", "sensitiveAction"),
                agentsDir = dir,
            )
            val parsed = requireNotNull(
                SubagentProfileCatalog.parseProfileFile(java.io.File(dir, "bound-role.md")),
            )
            assertEquals("model-db-id", parsed.modelId)
            assertEquals(setOf("skill-a", "skill-b"), parsed.skillIds)
            assertEquals(setOf("github"), parsed.mcpServers)
            assertEquals(setOf("terminal", "sensitiveAction"), parsed.disabledCapabilities)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun conversationRoleOnlyNarrowsToolsAndCapabilities() {
        val unbound = sampleLibraryProfile("role-open", "开放角色", "测试部")
        assertTrue(unbound.conversationAllowsTool("read_file"))
        assertTrue(unbound.conversationAllowsTool("terminal"))
        assertTrue(unbound.allowsCapability("terminal"))
        assertTrue(unbound.allowsSkill("anything"))
        assertTrue(unbound.allowsMcpServer("anything"))

        val narrowed = unbound.copy(
            explicitTools = setOf("read_file"),
            disallowedTools = setOf("web_search"),
            skillIds = setOf("skill-a"),
            mcpServers = setOf("github"),
            disabledCapabilities = setOf("terminal"),
        )
        assertTrue(narrowed.conversationAllowsTool("read_file"))
        assertFalse(narrowed.conversationAllowsTool("terminal"))
        assertFalse(narrowed.conversationAllowsTool("web_search"))
        assertFalse(narrowed.allowsCapability("terminal"))
        assertTrue(narrowed.allowsCapability("browser"))
        assertTrue(narrowed.allowsSkill("skill-a"))
        assertFalse(narrowed.allowsSkill("skill-b"))
        assertTrue(narrowed.allowsMcpServer("github"))
        assertFalse(narrowed.allowsMcpServer("filesystem"))
    }

    @Test
    fun wildcardToolsKeepConversationPermissions() {
        val wildcard = sampleLibraryProfile("role-star", "通配角色", "测试部")
        assertTrue(wildcard.conversationAllowsTool("terminal"))
        assertTrue(wildcard.conversationAllowsTool("read_file"))
    }

    @Test
    fun roleGuidanceDeclaresRoleIdentity() {
        val profile = sampleLibraryProfile("bound-role", "绑定角色", "测试部")
        val guidance = requireNotNull(RoleBindingRunContext.guidanceFor(profile))
        assertTrue(guidance.contains("绑定角色"))
        assertTrue(guidance.contains("自我介绍"))
        assertNull(RoleBindingRunContext.guidanceFor(profile.copy(builtin = true)))
    }

    private fun sampleLibraryProfile(name: String, roleName: String, group: String) = SubagentProfile(
        name = name,
        summary = "$roleName 简介",
        whenToUse = "需要 $roleName 时",
        toolHighlights = listOf("read_file"),
        roleInstruction = "你是 $roleName。",
        builtin = false,
        explicitTools = setOf("*"),
        group = group,
        roleName = roleName,
    )
}
