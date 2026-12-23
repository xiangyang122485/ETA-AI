package io.github.mangi.eta.agent.model

import io.github.mangi.eta.agent.memory.AgentMemoryContext
import io.github.mangi.eta.agent.skill.SkillContext
import org.junit.Assert.assertTrue
import org.junit.Test
import io.github.mangi.eta.agent.model.catalog.AgentToolCatalog
import io.github.mangi.eta.agent.model.provider.AgentModelClient

/**
 * 请求前缀是首包延迟的主要成本：未命中上游缓存时整段先预填（实测约 3.5k token/秒）。
 *
 * 预算按 token 计：中文约 1 token/字，其余按 4 字符/token 折算。工具说明已改英文后字符数
 * 会上升而 token 下降，只看字符数会误判；数字先量清再收紧，不许凭感觉放宽。
 */
class PromptPrefixBudgetTest {

    @Test
    fun systemPromptStaysUnderBudget() {
        val contents = systemContents()
        val chars = contents.sumOf { it.length }
        val tokens = contents.sumOf { estimatedTokens(it) }
        println("system prompt chars: $chars tokens~$tokens")
        assertTrue("系统提示约 $tokens token（$chars 字符），先量清代价再放宽", tokens <= 8_000)
    }

    @Test
    fun fullCatalogStaysUnderBudget() {
        val tools = AgentToolCatalog.build(
            terminalTools = true,
            browserTools = true,
            knowledgeTools = true,
            memoryTools = true,
            cloudDriveTools = true,
            evolutionTools = true,
        )
        val text = tools.toString()
        val tokens = estimatedTokens(text)
        val cjk = text.count { it.code in 0x4E00..0x9FFF || it.code in 0x3400..0x4DBF }
        println("catalog full: tools=${tools.length()} chars=${text.length} cjk=$cjk tokens~$tokens")
        assertTrue("完整目录约 $tokens token（${text.length} 字符），超过冷启动可承受的预填", tokens <= 36_000)
    }

    /** 逐工具体量：前缀预算是按"每次请求都重发"计的，先找出真正的大头再动刀。 */
    @Test
    fun catalogPerToolSizesAreVisible() {
        val full = AgentToolCatalog.build(
            terminalTools = true,
            browserTools = true,
            knowledgeTools = true,
            memoryTools = true,
            cloudDriveTools = true,
            evolutionTools = true,
        )
        val sizes = (0 until full.length()).map { index ->
            val tool = full.getJSONObject(index)
            val name = tool.getJSONObject("function").getString("name")
            name to tool.toString().length
        }.sortedByDescending { it.second }
        println("catalog per-tool (total=${full.toString().length}):")
        sizes.forEach { (name, chars) -> println("  $name=$chars") }
        // 重建成本本身也是账：改目录输入快照前，这里每轮都在重建整份对象树。
        val assembleStartedAt = System.nanoTime()
        val rebuilt = AgentToolCatalog.build(
            terminalTools = true,
            browserTools = true,
            knowledgeTools = true,
            memoryTools = true,
            cloudDriveTools = true,
            evolutionTools = true,
        )
        val assembledAt = System.nanoTime()
        rebuilt.toString()
        val serializedAt = System.nanoTime()
        println(
            "catalog assemble_ms=${(assembledAt - assembleStartedAt) / 1_000_000} " +
                "serialize_ms=${(serializedAt - assembledAt) / 1_000_000}",
        )
        assertTrue(sizes.isNotEmpty())
    }

    private fun estimatedTokens(text: String): Int {
        var cjk = 0
        var other = 0
        for (ch in text) {
            if (ch.code in 0x4E00..0x9FFF || ch.code in 0x3400..0x4DBF) cjk++ else other++
        }
        return cjk + (other + 3) / 4
    }

    private fun systemContents(): List<String> {
        val messages = AgentPromptBuilder.buildSystemMessages(
            config = AgentModelClient.ModelConfig(
                baseUrl = "https://example.invalid/v1",
                apiKey = "test-key",
                model = "test-model",
                systemPrompt = "",
                terminalTools = true,
                browserTools = true,
            ),
            skillContext = SkillContext.EMPTY,
            memoryContext = AgentMemoryContext.DISABLED,
            privilegedAvailable = false,
        )
        return (0 until messages.length()).map { messages.getJSONObject(it).getString("content") }
    }
}
