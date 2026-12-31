package io.github.mangi.eta.ui.screens.plugins

import io.github.mangi.eta.plugin.EtapMarketplaceRemoteClient
import io.github.mangi.eta.plugin.EtapNpmPackageReference
import io.github.mangi.eta.plugin.EtapRegistryCandidate
import io.github.mangi.eta.plugin.EtapRegistryCatalog
import io.github.mangi.eta.plugin.EtapRegistryCatalogCache
import io.github.mangi.eta.plugin.EtapRegistryCatalogDocument
import io.github.mangi.eta.plugin.EtapRegistrySource
import java.security.MessageDigest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Eta 自有插件市场的默认目录与展示元数据。
 *
 * 目录与插件包全部托管在开源仓库，APK 不再内置目录或包副本；打开市场时拉取远程目录并写入本地缓存，
 * 离线时只读取上次同步的缓存目录，安装或更新时按目录声明的 SHA-256 校验远程包。
 */
internal object EtaPluginMarketDefaults {
    const val CATALOG_URL = "https://raw.githubusercontent.com/xiangyang122485/ETA-AI/market/samples/plugins/registry.json"
    val CATEGORIES = listOf("全部", "图像", "效率", "搜索", "语音", "扩展")
    val catalogSource = EtapRegistrySource("remote", CATALOG_URL, "Eta")

    data class MarketGuide(
        val category: String,
        val tags: List<String>,
        val highlights: List<String>,
        val tryPrompt: String? = null,
        val setupHint: String = "",
    )

    private val guides: Map<String, MarketGuide> = mapOf(
        "eta.pollinations.image" to MarketGuide(
            category = "图像",
            tags = listOf("生图", "免 Key", "多模态"),
            highlights = listOf(
                "用自然语言生成图片，结果直接显示在聊天正文里",
                "免 Key 即可使用，也可以填入自己的 Pollinations API Key",
                "附带生图 Skill，帮助模型选择尺寸、模型和提示词",
            ),
            tryPrompt = "帮我生成一张新疆雪山脚下的日出照片，横版 16:9",
            setupHint = "安装后到插件管理启用，并授予网络、生图、密钥和工具能力；需要自己的 Key 时在插件设置中填写。",
        ),
        "eta.text.checklist" to MarketGuide(
            category = "效率",
            tags = listOf("Markdown", "清单", "效率"),
            highlights = listOf(
                "检查一段 Markdown 里还有哪些任务没有勾选",
                "顺手提取文档标题大纲，便于整理会议记录和待办",
                "只读取你提供的文本，不修改原文件",
            ),
            tryPrompt = "帮我检查下面这份会议纪要里还没完成的待办，并列出标题大纲：",
            setupHint = "安装后到插件管理启用，并授予 Agent 工具和技能能力即可使用。",
        ),
        "demo.wikipedia.search" to MarketGuide(
            category = "搜索",
            tags = listOf("搜索", "百科", "联网"),
            highlights = listOf(
                "为联网搜索增加维基百科搜索源",
                "适合快速查证人物、地点、概念和事件背景",
                "按需调用公开百科接口，不需要额外 API Key",
            ),
            tryPrompt = "用维基百科查一下喀纳斯湖的位置、面积和形成原因",
            setupHint = "安装并启用后，在联网搜索设置里选择维基百科搜索源。",
        ),
        "demo.jina.reader" to MarketGuide(
            category = "搜索",
            tags = listOf("网页读取", "Markdown", "联网"),
            highlights = listOf(
                "把网页转换成干净的 Markdown 正文",
                "减少广告和导航干扰，方便模型总结长文章",
                "需要联网，不需要额外 API Key",
            ),
            tryPrompt = "用 Jina Reader 读取这个网页并总结重点：",
            setupHint = "安装并启用后，在网页读取设置里选择 Jina Reader。",
        ),
        "eta.chat.suggestions.demo" to MarketGuide(
            category = "效率",
            tags = listOf("界面", "快捷建议", "效率"),
            highlights = listOf(
                "在空聊天页加入一键建议卡片",
                "内置“帮我规划今天”“总结一段笔记”等示例",
                "只贡献声明式文案，不执行脚本",
            ),
            tryPrompt = null,
            setupHint = "安装并启用后，回到聊天首页即可看到快捷建议卡片。",
        ),
        "demo.compaction.local" to MarketGuide(
            category = "效率",
            tags = listOf("上下文压缩", "本地规则", "省 Token"),
            highlights = listOf(
                "为上下文压缩提供本地规则摘要器",
                "不额外请求模型，适合作为省 Token 的兜底方案",
                "长对话接近上下文上限时自动生效",
            ),
            tryPrompt = null,
            setupHint = "安装并启用后，在上下文压缩中选用“本地规则摘要”。",
        ),
        "eta.connector.demo" to MarketGuide(
            category = "扩展",
            tags = listOf("MCP", "连接器", "示例"),
            highlights = listOf(
                "向连接器目录贡献示例条目和推荐关键词",
                "展示第三方插件如何扩展 MCP 连接器目录",
                "需要连接器与网络能力",
            ),
            tryPrompt = null,
            setupHint = "安装并启用后，在连接器推荐或连接器目录中查看示例条目。",
        ),
        "demo.groq.asr" to MarketGuide(
            category = "语音",
            tags = listOf("语音识别", "Whisper", "需 Key"),
            highlights = listOf(
                "接入 Groq Whisper 语音转写",
                "可以把语音消息转换成文字交给模型处理",
                "需要自备 Groq API Key，在插件设置中填写",
            ),
            tryPrompt = "把这段语音转成文字：",
            setupHint = "安装并启用后，在插件设置里填写 Groq API Key，再在语音识别设置里选择该提供方。",
        ),
    )

    private val defaultGuide = MarketGuide(
        category = "扩展",
        tags = listOf("插件"),
        highlights = listOf("安装并启用后，按插件清单声明向宿主贡献能力"),
        setupHint = "安装后到插件管理查看详情，授予所需能力并打开开关。",
    )

    fun guideFor(pluginId: String): MarketGuide = guides[pluginId] ?: defaultGuide

    fun categoryOf(pluginId: String): String = guideFor(pluginId).category

    /** 按插件包名、插件 ID 或展示名在目录中匹配候选，供「远程安装」输入框复用。 */
    fun findCandidate(catalog: EtapRegistryCatalog?, reference: String): EtapRegistryCandidate? {
        val raw = reference.trim()
        if (raw.isEmpty()) return null
        val withoutNpm = raw.removePrefix("npm:").trim()
        val normalized = raw.lowercase().replace(Regex("\\s+"), "-")
        return catalog?.candidates?.firstOrNull { candidate ->
            candidate.pluginId.equals(raw, ignoreCase = true) ||
                candidate.name.equals(raw, ignoreCase = true) ||
                candidate.pluginId.replace('.', '-').equals(normalized, ignoreCase = true) ||
                candidate.name.lowercase().replace(Regex("\\s+"), "-") == normalized ||
                (candidate.effectiveArchiveSource.kind == "npm" && runCatching {
                    val packageName = EtapNpmPackageReference.parse(candidate.effectiveArchiveSource.reference).packageName
                    packageName.equals(raw, ignoreCase = true) ||
                        packageName.equals(withoutNpm, ignoreCase = true) ||
                        packageName.substringAfterLast('/').equals(normalized, ignoreCase = true)
                }.getOrDefault(false))
        }
    }

    fun filterCandidates(
        catalog: EtapRegistryCatalog?,
        query: String,
        category: String,
    ): List<EtapRegistryCandidate> {
        val candidates = catalog?.candidates.orEmpty()
        val needle = query.trim()
        return candidates.filter { candidate ->
            if (category != "全部" && categoryOf(candidate.pluginId) != category) return@filter false
            if (needle.isEmpty()) return@filter true
            val guide = guideFor(candidate.pluginId)
            (candidate.name.contains(needle, ignoreCase = true) ||
                candidate.pluginId.contains(needle, ignoreCase = true) ||
                candidate.summary.contains(needle, ignoreCase = true) ||
                guide.tags.any { it.contains(needle, ignoreCase = true) } ||
                guide.category.contains(needle, ignoreCase = true))
        }
    }

    /**
     * 从远程目录声明的来源下载插件包并校验 SHA-256（支持 HTTPS 直链与 npm 来源）。
     * 只有摘要一致的包才会被返回，后续还会经过 manifest 与安装前审查。
     */
    suspend fun loadCandidateArchive(
        candidate: EtapRegistryCandidate,
        client: EtapMarketplaceRemoteClient,
    ): ByteArray = withContext(Dispatchers.IO) {
        client.fetchArchive(candidate)
    }

    suspend fun loadRemoteCatalog(
        client: EtapMarketplaceRemoteClient,
        cache: EtapRegistryCatalogCache,
    ): EtapRegistryCatalogDocument = withContext(Dispatchers.IO) {
        var lastFailure: Throwable? = null
        for (baseReference in registryIndexFetchOrder(CATALOG_URL, emptyList())) {
            val reference = if (baseReference.startsWith("https://raw.githubusercontent.com/")) {
                "$baseReference?t=${System.currentTimeMillis()}"
            } else {
                baseReference
            }
            val document = runCatching {
                client.fetchCatalogDocument(catalogSource, reference)
            }.getOrElse {
                lastFailure = it
                continue
            }
            runCatching { cache.write(CATALOG_URL, document) }
            return@withContext document
        }
        throw lastFailure ?: IllegalStateException("REGISTRY_CATALOG_UNAVAILABLE")
    }

    fun sha256(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256")
        .digest(bytes)
        .joinToString("") { "%02x".format(it.toInt() and 0xff) }

    fun shortDigest(digest: String): String =
        if (digest.length <= 16) digest else digest.take(8) + "…" + digest.takeLast(8)
}